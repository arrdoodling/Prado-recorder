package app.rmrcar.recorder

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Parsing of ELM327 replies and standard OBD-II PIDs (same rules as the web app). */
object Obd {
    private val ERR = listOf(
        "NO DATA", "ERROR", "UNABLE", "STOPPED", "CAN ERROR", "BUS ERROR", "BUS BUSY",
        "FB ERROR", "DATA ERROR", "?", "ACT ALERT", "LV RESET"
    )
    private val WS = Regex("\\s")
    private val HEX = Regex("[0-9A-Fa-f]+")
    private val FRAME = Regex("^\\s*([0-9A-Fa-f]):\\s*(.*)$")

    class Pid(val key: String, val n: Int, val f: (List<Int>) -> Double)

    val PIDS: Map<Int, Pid> = mapOf(
        0x04 to Pid("load", 1) { it[0] * 100.0 / 255 },
        0x05 to Pid("cool", 1) { it[0] - 40.0 },
        0x0C to Pid("rpm", 2) { (it[0] * 256 + it[1]) / 4.0 },
        0x0D to Pid("spd", 1) { it[0].toDouble() },
        0x0F to Pid("iat", 1) { it[0] - 40.0 },
        0x10 to Pid("maf", 2) { (it[0] * 256 + it[1]) / 100.0 },
        0x11 to Pid("thr", 1) { it[0] * 100.0 / 255 },
        0x2F to Pid("fuel", 1) { it[0] * 100.0 / 255 },
        0x42 to Pid("volt", 2) { (it[0] * 256 + it[1]) / 1000.0 }
    )

    val DTC_HINTS = mapOf(
        "P0171" to "System too lean, bank 1", "P0174" to "System too lean, bank 2",
        "P0300" to "Random/multiple cylinder misfire", "P0301" to "Cylinder 1 misfire",
        "P0302" to "Cylinder 2 misfire", "P0303" to "Cylinder 3 misfire", "P0304" to "Cylinder 4 misfire",
        "P0305" to "Cylinder 5 misfire", "P0306" to "Cylinder 6 misfire",
        "P0420" to "Catalyst efficiency low, bank 1", "P0430" to "Catalyst efficiency low, bank 2",
        "P0128" to "Thermostat / coolant temperature", "P0101" to "Mass air flow sensor"
    )

    fun hex2(n: Int): String = n.toString(16).uppercase().padStart(2, '0')

    fun clean(raw: String, cmd: String): List<String> =
        raw.replace(">", "").split(Regex("[\r\n]+")).map { it.trim() }.filter {
            it.isNotEmpty() &&
                it.replace(WS, "").uppercase() != cmd.replace(WS, "").uppercase() &&
                !it.uppercase().startsWith("SEARCHING") && !it.uppercase().startsWith("BUS INIT")
        }

    fun isErr(ls: List<String>): Boolean =
        ls.isEmpty() || ls.any { l -> ERR.any { e -> l.uppercase().startsWith(e) } }

    fun bytes(line: String): List<Int>? {
        val s = line.replace(WS, "")
        if (s.isEmpty() || s.length % 2 != 0 || !HEX.matches(s)) return null
        return (0 until s.length / 2).map { s.substring(it * 2, it * 2 + 2).toInt(16) }
    }

    fun msgs(ls: List<String>): List<MutableList<Int>> {
        val out = mutableListOf<MutableList<Int>>()
        for (l in ls) {
            val m = FRAME.find(l)
            if (m != null) {
                val b = bytes(m.groupValues[2]) ?: continue
                if (m.groupValues[1] == "0" || out.isEmpty()) out.add(b.toMutableList()) else out.last().addAll(b)
            } else {
                val b = bytes(l)
                if (b != null) out.add(b.toMutableList())
            }
        }
        return out
    }

    fun m01(ls: List<String>, pid: Int): List<Int>? {
        for (m in msgs(ls)) if (m.size >= 2 && m[0] == 0x41 && m[1] == pid) return m.subList(2, m.size)
        return null
    }

    fun dtc(a: Int, b: Int): String =
        "PCBU"[(a shr 6) and 3].toString() + ((a shr 4) and 3) + (a and 15).toString(16).uppercase() + hex2(b)

    fun readPid(l: ElmLink, pid: Int): Double? {
        val p = PIDS[pid] ?: return null
        val ls = l.query("01" + hex2(pid))
        if (isErr(ls)) return null
        val d = m01(ls, pid) ?: return null
        if (d.size < p.n) return null
        val v = p.f(d)
        return if (v.isFinite()) v else null
    }

    fun supported(l: ElmLink): Set<Int> {
        val s = mutableSetOf<Int>()
        for (base in listOf(0x00, 0x20, 0x40, 0x60)) {
            if (base != 0 && !s.contains(base)) break
            val d = m01(l.query("01" + hex2(base)), base)
            if (d == null || d.size < 4) break
            for (i in 0 until 32) if ((d[i shr 3] and (0x80 shr (i and 7))) != 0) s.add(base + i + 1)
        }
        return s
    }

    fun readDtcs(l: ElmLink, mode: String, isCan: Boolean): List<String> {
        val id = if (mode == "03") 0x43 else 0x47
        val ls = l.query(mode, 6000)
        if (isErr(ls)) return emptyList()
        val out = mutableListOf<String>()
        for (m in msgs(ls)) {
            if (m.isEmpty() || m[0] != id) continue
            val body = if (isCan) m.drop(2) else m.drop(1)
            var j = 0
            while (j + 1 < body.size) {
                if (body[j] != 0 || body[j + 1] != 0) {
                    val c = dtc(body[j], body[j + 1])
                    if (!out.contains(c)) out.add(c)
                }
                j += 2
            }
        }
        return out
    }

    fun milOn(l: ElmLink): Boolean? {
        val d = m01(l.query("0101"), 0x01) ?: return null
        if (d.isEmpty()) return null
        return (d[0] and 0x80) != 0
    }
}

/**
 * ELM327 over Bluetooth Low Energy. The Vgate iCar Pro BLE uses service 18F0 with
 * notify characteristic 2AF0 and write characteristic 2AF1; other common layouts are tried too.
 */
@SuppressLint("MissingPermission")
class ElmLink(private val ctx: Context, private val device: BluetoothDevice) {
    companion object {
        private fun u16(x: String): UUID = UUID.fromString("0000$x-0000-1000-8000-00805f9b34fb")
        val SERVICES: List<UUID> = listOf(
            u16("18f0"), UUID.fromString("e7810a71-73ae-499d-8c15-faa9aef0c3f2"), u16("fff0"), u16("ffe0")
        )
        val CCCD: UUID = u16("2902")
    }

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private val buf = StringBuilder()
    private val lock = java.lang.Object()
    private val qlock = Any()
    private val ready = CountDownLatch(1)
    @Volatile var connected = false
        private set
    @Volatile private var failed = false
    var isCan = false

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (e: Exception) { }
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false
                failed = true
                ready.countDown()
                synchronized(lock) { lock.notifyAll() }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            var notify: BluetoothGattCharacteristic? = null
            var write: BluetoothGattCharacteristic? = null
            for (su in SERVICES) {
                val svc = g.getService(su) ?: continue
                val chars = svc.characteristics
                val canNotify = { c: BluetoothGattCharacteristic ->
                    (c.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
                }
                val canWrite = { c: BluetoothGattCharacteristic ->
                    (c.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                }
                val both = chars.firstOrNull { canNotify(it) && canWrite(it) }
                if (both != null) { notify = both; write = both; break }
                val n = chars.firstOrNull { canNotify(it) }
                val w = chars.firstOrNull { canWrite(it) && !canNotify(it) } ?: chars.firstOrNull { canWrite(it) }
                if (n != null && w != null) { notify = n; write = w; break }
            }
            if (notify == null || write == null) {
                failed = true
                ready.countDown()
                return
            }
            writeChar = write
            g.setCharacteristicNotification(notify, true)
            val d = notify.getDescriptor(CCCD)
            if (d == null) {
                connected = true
                ready.countDown()
                return
            }
            val v = if ((notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(d, v)
            } else {
                @Suppress("DEPRECATION")
                d.value = v
                @Suppress("DEPRECATION")
                g.writeDescriptor(d)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            connected = true
            ready.countDown()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            append(value)
        }

        @Deprecated("Used on Android 12 and older")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val v = c.value ?: return
            append(v)
        }
    }

    private fun append(v: ByteArray) {
        synchronized(lock) {
            buf.append(String(v, Charsets.US_ASCII))
            if (buf.indexOf(">") >= 0) lock.notifyAll()
        }
    }

    /**
     * Connects and waits until the data channel is ready. With [auto] = true Android waits in the
     * background until the adapter appears (car switched on), which costs almost no battery.
     */
    fun connect(auto: Boolean, cancelled: () -> Boolean): Boolean {
        gatt = device.connectGatt(ctx, auto, cb, BluetoothDevice.TRANSPORT_LE)
        while (!cancelled()) {
            if (ready.await(1, TimeUnit.SECONDS)) return connected && !failed
        }
        return false
    }

    fun query(cmd: String, timeout: Long = 4000): List<String> = synchronized(qlock) { queryInner(cmd, timeout) }

    private fun queryInner(cmd: String, timeout: Long): List<String> {
        val g = gatt ?: return emptyList()
        val ch = writeChar ?: return emptyList()
        if (!connected) return emptyList()
        synchronized(lock) { buf.setLength(0) }
        val bytes = (cmd + "\r").toByteArray(Charsets.US_ASCII)
        val type = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(ch, bytes, type)
            } else {
                ch.writeType = type
                @Suppress("DEPRECATION")
                ch.value = bytes
                @Suppress("DEPRECATION")
                g.writeCharacteristic(ch)
            }
        } catch (e: Exception) {
            return emptyList()
        }
        val end = System.currentTimeMillis() + timeout
        synchronized(lock) {
            while (buf.indexOf(">") < 0 && connected) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
            return Obd.clean(buf.toString(), cmd)
        }
    }

    fun close() {
        connected = false
        try { gatt?.disconnect() } catch (e: Exception) { }
        try { gatt?.close() } catch (e: Exception) { }
        gatt = null
        synchronized(lock) { lock.notifyAll() }
    }
}

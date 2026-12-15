package app.rmrcar.recorder

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Runs in the background all the time (with a small notification). Android connects to the
 * adapter by itself when the car is switched on; a trip starts when the engine runs and is
 * saved 15 seconds after it stops. Trips are queued on the phone and uploaded when online.
 */
@SuppressLint("MissingPermission")
class RecorderService : Service() {
    companion object {
        @Volatile var state = "Stopped"
        @Volatile var lastTrip = ""
        @Volatile var running = false
        @Volatile var live = ""
        @Volatile var instance: RecorderService? = null
        @Volatile var ready = false
        @Volatile var protocol = ""
        @Volatile var isCan = false
        private val bridgeEx = Executors.newSingleThreadExecutor()

        /** Snapshot for the dashboard inside the app. */
        fun statusJson(ctx: Context): String {
            val s = instance
            val p = Prefs(ctx)
            val o = JSONObject()
                .put("running", running).put("state", state).put("connected", s != null && ready)
                .put("protocol", protocol).put("isCan", isCan)
                .put("pending", TripStore.pending(ctx).size).put("upload", Uploader.lastResult)
                .put("deviceName", p.deviceName).put("car", p.car).put("email", p.email ?: "")
                .put("adapter", p.adapterName ?: "").put("lastTrip", lastTrip)
            val lv = JSONObject()
            if (s != null) for ((k, v) in s.S) lv.put(k, v)
            o.put("live", lv)
            val t = s?.trip
            o.put("recording", t != null)
            if (t != null) o.put("trip", JSONObject().put("start", t.start).put("dist", t.dist).put("fuel", t.fuel))
            return o.toString()
        }

        /** Lets the dashboard send its own OBD commands (health check, clear codes) over the live link. */
        fun bridgeQuery(cmd: String, timeout: Long, cb: (List<String>) -> Unit) {
            bridgeEx.execute {
                val l = instance?.link
                val res = try { if (l != null && ready && l.connected) l.query(cmd, timeout) else emptyList() } catch (e: Exception) { emptyList() }
                cb(res)
            }
        }
        private const val CH_STATUS = "status"
        private const val CH_ALERT = "alerts"
        private const val CH_TRIP = "trips"
        private const val NOTIF_ID = 1
        private const val LPH = 3600.0 / (14.7 * 745)

        fun start(ctx: Context) {
            val i = Intent(ctx, RecorderService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, RecorderService::class.java))
        }
    }

    internal class Trip(val id: String, val start: Long) {
        var last = start
        var lastSample = 0L
        var lastGeo = 0L
        var dist = 0.0
        var fuel = 0.0
        var moving = 0.0
        var idle = 0.0
        val samples = ArrayList<Array<Double?>>()
        val route = ArrayList<DoubleArray>()
        val alerts = ArrayList<Pair<Long, String>>()
    }

    private lateinit var prefs: Prefs
    private var worker: Thread? = null
    @Volatile private var stopping = false
    @Volatile internal var link: ElmLink? = null
    private var wake: PowerManager.WakeLock? = null
    internal val S = ConcurrentHashMap<String, Double>()
    private fun put(k: String, v: Double?) { if (v == null) S.remove(k) else S[k] = v }
    @Volatile internal var trip: Trip? = null
    private var sup: Set<Int> = emptySet()
    private var locThread: HandlerThread? = null
    private var locListener: LocationListener? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private var lastNotif = 0L
    private val held = HashMap<String, Long>()
    private val fired = HashMap<String, Long>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        instance = this
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_STATUS, "Recorder status", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_ALERT, "Car warnings", NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(true) })
        nm.createNotificationChannel(NotificationChannel(CH_TRIP, "Saved trips", NotificationManager.IMPORTANCE_DEFAULT))
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { Uploader.kick(this@RecorderService) }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCb = cb
        } catch (e: Exception) { }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!goForeground("Starting…")) {
            state = "Missing permissions – open the app"
            stopSelf()
            return START_NOT_STICKY
        }
        if (worker == null) {
            stopping = false
            running = true
            worker = Thread({ runLoop() }, "prado-recorder").also { it.start() }
        }
        Uploader.kick(this)
        return START_STICKY
    }

    override fun onDestroy() {
        stopping = true
        running = false
        worker?.interrupt()
        worker = null
        link?.close()
        endTrip()
        stopLocation()
        releaseWake()
        try { netCb?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } } catch (e: Exception) { }
        state = "Stopped"
        ready = false
        instance = null
        super.onDestroy()
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun bgLocationOk(): Boolean =
        granted(Manifest.permission.ACCESS_FINE_LOCATION) &&
            (Build.VERSION.SDK_INT < 29 || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION))

    private fun goForeground(text: String): Boolean {
        val n = buildStatus(text)
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                if (bgLocationOk()) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                startForeground(NOTIF_ID, n, types)
            } else startForeground(NOTIF_ID, n)
            true
        } catch (e: Exception) { false }
    }

    private fun buildStatus(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CH_STATUS)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Prado Recorder")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    private fun setState(s: String) {
        state = s
        notifyStatus(s, true)
    }

    private fun notifyStatus(text: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotif < 5000) return
        lastNotif = now
        try { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildStatus(text)) } catch (e: Exception) { }
    }

    private fun notifyUser(channel: String, id: Int, title: String, text: String) {
        val pi = PendingIntent.getActivity(this, id, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, channel)
            .setSmallIcon(if (channel == CH_ALERT) android.R.drawable.stat_sys_warning else android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try { getSystemService(NotificationManager::class.java).notify(id, n) } catch (e: Exception) { }
    }

    private fun acquireWake() {
        if (wake == null) {
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "prado:recording").apply { setReferenceCounted(false) }
        }
        wake?.acquire(6 * 60 * 60 * 1000L)
    }

    private fun releaseWake() {
        try { if (wake?.isHeld == true) wake?.release() } catch (e: Exception) { }
    }

    // ---------------------------------------------------------------- main loop

    private fun runLoop() {
        var lastUpload = 0L
        while (!stopping) {
            try {
                if (System.currentTimeMillis() - lastUpload > 10 * 60 * 1000) { Uploader.kick(this); lastUpload = System.currentTimeMillis() }
                val addr = prefs.adapterAddress
                val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                if (addr == null) { setState("Choose your adapter in the app"); Thread.sleep(15000); continue }
                if (bt == null || !bt.isEnabled) { setState("Bluetooth is off"); Thread.sleep(15000); continue }
                setState("Waiting for the car")
                val l = ElmLink(this, bt.getRemoteDevice(addr))
                link = l
                val ok = l.connect(true) { stopping }
                if (ok) {
                    setState("Connected – talking to the car")
                    session(l)
                }
                l.close()
                link = null
                endTrip()
                S.clear()
                live = ""
                Thread.sleep(3000)
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                setState("Problem: ${e.message ?: e.javaClass.simpleName} – retrying")
                try { Thread.sleep(10000) } catch (x: InterruptedException) { break }
            }
        }
    }

    private fun session(l: ElmLink) {
        acquireWake()
        try {
            l.query("ATZ", 3000)
            Thread.sleep(1000)
            for (c in listOf("ATE0", "ATL0", "ATS1", "ATH0", "ATAT1", "ATSP0")) l.query(c)
            var ok = !Obd.isErr(l.query("0100", 15000))
            if (!ok) {
                setState("Adapter connected – waiting for the ignition")
                while (l.connected && !stopping) {
                    Thread.sleep(10000)
                    if (!Obd.isErr(l.query("0100", 15000))) { ok = true; break }
                }
            }
            if (!ok) return
            val dpn = (l.query("ATDPN").firstOrNull() ?: "").uppercase().removePrefix("A")
            l.isCan = dpn in setOf("6", "7", "8", "9")
            isCan = l.isCan
            protocol = l.query("ATDP").firstOrNull() ?: ""
            sup = Obd.supported(l)
            setState("Connected")
            ready = true
            pollLoop(l)
        } finally {
            ready = false
            releaseWake()
        }
    }

    private fun pollLoop(l: ElmLink) {
        val fast = listOf(0x0D, 0x0C, 0x10, 0x11, 0x04).filter { sup.contains(it) }
        val slow = listOf(0x05, 0x42, 0x0F, 0x2F).filter { sup.contains(it) }
        var n = 0
        var lastOn = 0L
        var lastCodes = 0L
        var base: MutableSet<String>? = null
        var baseMil: Boolean? = null
        while (l.connected && !stopping) {
            for (p in fast) put(Obd.PIDS[p]!!.key, Obd.readPid(l, p))
            if (n % 5 == 0) for (p in slow) put(Obd.PIDS[p]!!.key, Obd.readPid(l, p))
            n++
            val now = System.currentTimeMillis()
            val on = (S["rpm"] ?: 0.0) > 400
            if (on) lastOn = now
            if (on && trip == null) startTrip()
            if (!on && trip != null && now - lastOn > 15000) endTrip()
            tick()
            if (prefs.alerts) checkAlerts(on)
            if (prefs.alerts && on && now - lastCodes > (if (base == null) 8000 else 120000)) {
                lastCodes = now
                val codes = Obd.readDtcs(l, "03", l.isCan) + Obd.readDtcs(l, "07", l.isCan)
                val mil = Obd.milOn(l)
                val known = base
                if (known == null) { base = codes.toMutableSet(); baseMil = mil == true }
                else {
                    val fresh = codes.filter { !known.contains(it) }
                    known.addAll(fresh)
                    if (mil == true && baseMil != true) { baseMil = true; alert("mil", "Check-engine light on", "Run a health check in the app when parked. If the engine shakes or the light flashes, get it checked soon.") }
                    if (fresh.isNotEmpty()) alert("dtc" + fresh.joinToString(), "New fault code", fresh.joinToString("\n") { "$it: " + (Obd.DTC_HINTS[it] ?: "look this code up for a 1GR-FE") })
                }
            }
            val t = trip
            live = "${fmt0(S["spd"])} km/h · ${fmt0(S["rpm"])} rpm · ${fmt0(S["cool"])} °C · ${S["volt"]?.let { String.format("%.1f", it) } ?: "–"} V"
            if (t != null) {
                val mins = (now - t.start) / 60000
                notifyStatus("Recording · ${String.format("%.1f", t.dist)} km · $mins min")
            } else notifyStatus("Connected – engine off")
            Thread.sleep(if (on || trip != null) 150 else 3000)
        }
    }

    private fun fmt0(v: Double?) = v?.let { Math.round(it).toString() } ?: "–"

    // ---------------------------------------------------------------- warnings

    private fun alert(key: String, title: String, text: String) {
        val now = System.currentTimeMillis()
        val last = fired[key]
        if (last != null && now - last < 30 * 60 * 1000) return
        fired[key] = now
        trip?.let { synchronized(it) { it.alerts.add(Pair((now - it.start) / 1000, title)) } }
        notifyUser(CH_ALERT, 100 + (abs(key.hashCode()) % 800), title, text)
    }

    private fun heldFor(key: String, cond: Boolean, secs: Int): Boolean {
        if (!cond) { held.remove(key); return false }
        val since = held.getOrPut(key) { System.currentTimeMillis() }
        return System.currentTimeMillis() - since >= secs * 1000L
    }

    private fun checkAlerts(on: Boolean) {
        val cool = S["cool"]
        val volt = S["volt"]
        if (heldFor("cool", cool != null && cool >= 105, 10))
            alert("cool", "Engine overheating", "Coolant is ${Math.round(cool!!)} °C. Pull over when safe, switch off the AC and let the engine cool. Never open the radiator cap while hot.")
        if (heldFor("vlow", on && volt != null && volt < 12.8, 30))
            alert("vlow", "Charging problem", "Voltage is ${String.format("%.1f", volt)} V with the engine running – the alternator or belt may not be charging.")
        if (heldFor("vhigh", volt != null && volt > 15.2, 15))
            alert("vhigh", "Over-charging", "Voltage is ${String.format("%.1f", volt)} V – possible regulator fault.")
    }

    // ---------------------------------------------------------------- trips

    private fun r(v: Double?, d: Int): Double? {
        if (v == null || !v.isFinite()) return null
        var m = 1.0
        repeat(d) { m *= 10 }
        return (v * m).roundToLong() / m
    }

    private fun startTrip() {
        val now = System.currentTimeMillis()
        trip = Trip(java.lang.Long.toString(now, 36) + "-" + prefs.deviceId, now)
        startLocation()
        setState("Recording trip")
    }

    private fun tick() {
        val t = trip ?: return
        val now = System.currentTimeMillis()
        val dt = min(5.0, (now - t.last) / 1000.0)
        t.last = now
        val spd = S["spd"] ?: 0.0
        t.dist += spd * dt / 3600
        S["maf"]?.let { t.fuel += it * LPH * dt / 3600 }
        if (spd > 0) t.moving += dt else if ((S["rpm"] ?: 0.0) > 300) t.idle += dt
        if (now - t.lastSample >= 1000) {
            t.lastSample = now
            synchronized(t) {
                t.samples.add(arrayOf(
                    r((now - t.start) / 1000.0, 1), r(S["spd"], 1), r(S["rpm"], 0), r(S["cool"], 1),
                    r(S["volt"], 2), S["maf"]?.let { r(it * LPH, 2) }, r(S["thr"], 1), r(S["load"], 1)
                ))
            }
        }
    }

    @Synchronized
    private fun endTrip() {
        val t = trip ?: return
        trip = null
        stopLocation()
        if (t.samples.size < 3 || t.dist < 0.2) { setState("Connected"); return }
        val now = System.currentTimeMillis()
        val dur = (now - t.start) / 1000.0
        fun col(i: Int) = t.samples.mapNotNull { it[i] }
        val idlePct = if (dur > 0) t.idle / dur * 100 else 0.0
        var samples: List<Array<Double?>> = t.samples
        if (samples.size > 2400) { val k = (samples.size + 2399) / 2400; samples = samples.filterIndexed { i, _ -> i % k == 0 } }
        // smooth-driving score, same rules as the web app
        var hA = 0; var hB = 0; var inA = false; var inB = false
        for (i in 1 until samples.size) {
            val a = samples[i - 1]; val b = samples[i]
            val sa = a[1]; val sb = b[1]; val ta = a[0]; val tb = b[0]
            if (sa == null || sb == null || ta == null || tb == null) continue
            val dts = tb - ta
            if (dts < 0.8 || dts > 3) { inA = false; inB = false; continue }
            val acc = (sb - sa) / dts
            if (acc >= 12) { if (!inA) hA++; inA = true } else inA = false
            if (acc <= -15) { if (!inB) hB++; inB = true } else inB = false
        }
        val per10 = (hA + hB) / max(t.dist, 3.0) * 10
        val score = Math.round(max(0.0, min(100.0, 100 - 8 * per10 - 0.4 * max(0.0, idlePct - 15)))).toInt()
        val sum = JSONObject()
            .put("dur", dur).put("dist", t.dist).put("fuel", t.fuel)
            .put("l100", if (t.dist >= 0.5) t.fuel / t.dist * 100 else JSONObject.NULL)
            .put("avg", if (t.moving > 0) t.dist / (t.moving / 3600) else JSONObject.NULL)
            .put("maxSpd", col(1).maxOrNull() ?: 0.0).put("maxRpm", col(2).maxOrNull() ?: 0.0)
            .put("maxCool", col(3).maxOrNull() ?: JSONObject.NULL)
            .put("vMin", col(4).minOrNull() ?: JSONObject.NULL).put("vMax", col(4).maxOrNull() ?: JSONObject.NULL)
            .put("idle", t.idle).put("idlePct", idlePct).put("alerts", t.alerts.size)
            .put("score", score).put("hA", hA).put("hB", hB)
        val num = { d: Double? -> if (d == null) "" else if (d == Math.floor(d) && abs(d) < 1e12) d.toLong().toString() else d.toString() }
        val sampleStr = samples.joinToString(";") { row -> row.joinToString(",") { num(it) } }
        val routeStr = synchronized(t) { t.route.joinToString(";") { "${it[0]},${it[1]}" } }
        val alerts = JSONArray()
        for (a in t.alerts) alerts.put(JSONObject().put("t", a.first).put("title", a.second))
        val doc = JSONObject()
            .put("id", t.id).put("start", t.start).put("demo", false)
            .put("car", prefs.car).put("by", prefs.deviceName).put("src", "android")
            .put("sum", sum).put("samples", sampleStr).put("route", routeStr).put("alerts", alerts)
        TripStore.save(this, doc)
        lastTrip = "${String.format("%.1f", t.dist)} km · ${Math.round(dur / 60)} min · saved ${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(now))}"
        notifyUser(CH_TRIP, 2, "Trip saved", "${String.format("%.1f", t.dist)} km in ${Math.round(dur / 60)} min – it will upload when there's internet.")
        setState("Connected")
        Uploader.kick(this)
    }

    // ---------------------------------------------------------------- GPS route

    private fun startLocation() {
        if (!prefs.route || !bgLocationOk()) return
        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) return
            val th = HandlerThread("prado-gps").also { it.start() }
            val lis = object : LocationListener {
                override fun onLocationChanged(loc: Location) {
                    val t = trip ?: return
                    val pt = doubleArrayOf(r(loc.latitude, 5)!!, r(loc.longitude, 5)!!)
                    val now = System.currentTimeMillis()
                    synchronized(t) {
                        val last = t.route.lastOrNull()
                        val far = last == null || hypot((pt[1] - last[1]) * 111320 * cos(last[0] * Math.PI / 180), (pt[0] - last[0]) * 111320) > 25
                        if (t.route.size < 4000 && (far || now - t.lastGeo > 15000)) { t.route.add(pt); t.lastGeo = now }
                    }
                }
                @Deprecated("old API")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 10f, lis, th.looper)
            locThread = th
            locListener = lis
        } catch (e: Exception) { }
    }

    private fun stopLocation() {
        try {
            locListener?.let { (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(it) }
        } catch (e: Exception) { }
        locListener = null
        locThread?.quitSafely()
        locThread = null
    }
}

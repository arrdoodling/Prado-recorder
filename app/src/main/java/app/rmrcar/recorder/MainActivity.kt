package app.rmrcar.recorder

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** One simple screen: setup checklist, status, and links to the dashboard. */
@SuppressLint("MissingPermission", "SetTextI18n")
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var statusTv: TextView
    private lateinit var liveTv: TextView
    private lateinit var checkTv: TextView
    private lateinit var accountTv: TextView
    private lateinit var adapterTv: TextView
    private lateinit var toggleBtn: Button
    private val dark get() = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
    private val bg get() = if (dark) Color.BLACK else Color.rgb(242, 242, 247)
    private val card get() = if (dark) Color.rgb(28, 28, 30) else Color.WHITE
    private val ink get() = if (dark) Color.WHITE else Color.BLACK
    private val ink2 get() = if (dark) Color.rgb(152, 152, 159) else Color.rgb(110, 110, 115)
    private val red = Color.rgb(255, 59, 48)
    private val blue = Color.rgb(10, 132, 255)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.statusBarColor = bg
        if (!dark && Build.VERSION.SDK_INT >= 23) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(20), dp(16), dp(32)) }
        val scroll = ScrollView(this).apply { setBackgroundColor(bg); addView(root) }
        setContentView(scroll)

        root.addView(text("Prado Recorder", 30f, ink, bold = true))
        root.addView(text("Records every drive in the background and sends it to your Prado app.", 15f, ink2).apply { setPadding(0, dp(4), 0, dp(12)) })

        val st = cardBox(root)
        statusTv = text("", 22f, ink, bold = true); st.addView(statusTv)
        liveTv = text("", 15f, ink2).apply { setPadding(0, dp(4), 0, 0) }; st.addView(liveTv)
        toggleBtn = button("", red, filled = true) { toggle() }; st.addView(toggleBtn)

        section(root, "Set up – do these once")
        val c1 = cardBox(root)
        checkTv = text("", 15f, ink2); c1.addView(checkTv)
        c1.addView(button("1. Allow Bluetooth, location and notifications", blue) { askPermissions() })
        c1.addView(button("2. Allow running in the background", blue) { askBattery() })
        adapterTv = text("", 15f, ink2).apply { setPadding(0, dp(10), 0, 0) }; c1.addView(adapterTv)
        c1.addView(button("3. Choose the OBD adapter", blue) { pickAdapter() })

        section(root, "Account")
        val c2 = cardBox(root)
        accountTv = text("", 15f, ink2); c2.addView(accountTv)
        val site = field("App address", prefs.site, InputType.TYPE_TEXT_VARIATION_URI); c2.addView(site)
        val email = field("Email", prefs.email ?: "", InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS); c2.addView(email)
        val pass = field("Password", "", InputType.TYPE_TEXT_VARIATION_PASSWORD); c2.addView(pass)
        c2.addView(button("Sign in", blue) {
            val s = site.text.toString(); val e = email.text.toString(); val p = pass.text.toString()
            if (e.isBlank() || p.isBlank()) { toast("Type the email and password you use in the Prado app"); return@button }
            accountTv.text = "Signing in…"
            Thread {
                val err = try { Cloud.signIn(prefs, s, e, p) } catch (x: Exception) { "No internet connection" }
                ui.post { pass.setText(""); toast(err ?: "Signed in"); refresh(); if (err == null) Uploader.kick(this) }
            }.start()
        })
        c2.addView(button("Sign out", ink2) { Cloud.signOut(prefs); refresh() })
        c2.addView(text("Use the same email and password as the web app (Settings → Cloud sync). If this email normally signs in with Google, use \"Forgot password\" there once to give it a password.", 13f, ink2).apply { setPadding(0, dp(8), 0, 0) })

        section(root, "This phone")
        val c3 = cardBox(root)
        val name = field("Name shown on trips", prefs.deviceName, InputType.TYPE_CLASS_TEXT); c3.addView(name)
        val car = field("Car", prefs.car, InputType.TYPE_CLASS_TEXT); c3.addView(car)
        c3.addView(button("Save", blue) { prefs.deviceName = name.text.toString().ifBlank { "Android phone" }; prefs.car = car.text.toString().ifBlank { "Prado" }; toast("Saved") })
        c3.addView(switch("Record the route with GPS", prefs.route) { prefs.route = it })
        c3.addView(switch("Warn about overheating, charging and fault codes", prefs.alerts) { prefs.alerts = it })

        section(root, "More")
        val c4 = cardBox(root)
        c4.addView(button("Upload trips now", blue) { Uploader.kick(this); toast("Uploading…") })
        c4.addView(button("Open the Prado app (dashboard)", blue) { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://" + prefs.site))) })

        if (prefs.enabled && ready()) RecorderService.start(this)
    }

    override fun onResume() {
        super.onResume()
        refresh()
        ui.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(ticker)
    }

    private val ticker = object : Runnable {
        override fun run() { refreshStatus(); ui.postDelayed(this, 1000) }
    }

    // ---------------------------------------------------------------- state

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    private fun btOk() = Build.VERSION.SDK_INT < 31 || (granted(Manifest.permission.BLUETOOTH_CONNECT) && granted(Manifest.permission.BLUETOOTH_SCAN))
    private fun locOk() = granted(Manifest.permission.ACCESS_FINE_LOCATION)
    private fun bgLocOk() = locOk() && (Build.VERSION.SDK_INT < 29 || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
    private fun notifOk() = Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)
    private fun batteryOk() = (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
    private fun ready() = btOk() && prefs.adapterAddress != null

    private fun refresh() {
        val mark = { ok: Boolean -> if (ok) "✓" else "✗" }
        checkTv.text = "${mark(btOk())} Bluetooth\n${mark(locOk())} Location${if (locOk() && !bgLocOk()) " (choose \"Allow all the time\" for routes)" else if (bgLocOk()) " – all the time" else ""}\n${mark(notifOk())} Notifications\n${mark(batteryOk())} Runs in the background"
        adapterTv.text = "Adapter: " + (prefs.adapterName?.let { "$it (${prefs.adapterAddress})" } ?: "not chosen yet")
        accountTv.text = prefs.email?.let { "Signed in as $it" } ?: "Not signed in – trips are saved on this phone until you sign in."
        refreshStatus()
    }

    private fun refreshStatus() {
        val pending = TripStore.pending(this).size
        statusTv.text = if (RecorderService.running) RecorderService.state else if (!ready()) "Finish the setup below" else "Recorder is off"
        val lines = mutableListOf<String>()
        if (RecorderService.live.isNotEmpty()) lines.add(RecorderService.live)
        if (RecorderService.lastTrip.isNotEmpty()) lines.add("Last trip: " + RecorderService.lastTrip)
        lines.add(if (pending > 0) "$pending trip(s) waiting to upload" + (Uploader.lastResult.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: "") else Uploader.lastResult.ifEmpty { "Nothing waiting to upload" })
        liveTv.text = lines.joinToString("\n")
        toggleBtn.text = if (RecorderService.running) "Stop recorder" else "Start recorder"
    }

    private fun toggle() {
        if (RecorderService.running) {
            prefs.enabled = false
            RecorderService.stop(this)
        } else {
            if (!ready()) { toast("Finish steps 1 and 3 first"); return }
            prefs.enabled = true
            RecorderService.start(this)
        }
        ui.postDelayed({ refresh() }, 400)
    }

    // ---------------------------------------------------------------- permissions

    private fun askPermissions() {
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) { need.add(Manifest.permission.BLUETOOTH_SCAN); need.add(Manifest.permission.BLUETOOTH_CONNECT) }
        need.add(Manifest.permission.ACCESS_FINE_LOCATION); need.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = need.filter { !granted(it) }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
        else askBackgroundLocation()
    }

    private fun askBackgroundLocation() {
        if (Build.VERSION.SDK_INT >= 29 && locOk() && !granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            AlertDialog.Builder(this)
                .setTitle("Route recording")
                .setMessage("To record the route while the phone is locked, choose \"Allow all the time\" on the next screen.")
                .setPositiveButton("Continue") { _, _ -> requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 2) }
                .setNegativeButton("Skip", null)
                .show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
        if (requestCode == 1) askBackgroundLocation()
        if (RecorderService.running) { RecorderService.stop(this); ui.postDelayed({ RecorderService.start(this) }, 500) }
    }

    @SuppressLint("BatteryLife")
    private fun askBattery() {
        if (batteryOk()) { toast("Already allowed"); return }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    // ---------------------------------------------------------------- adapter picker

    private fun pickAdapter() {
        if (!btOk() || !locOk()) { toast("Do step 1 first"); askPermissions(); return }
        val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (bt == null || !bt.isEnabled) { toast("Turn Bluetooth on first"); return }
        val scanner = bt.bluetoothLeScanner ?: run { toast("This device can't scan for Bluetooth LE"); return }
        val found = LinkedHashMap<String, String>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d: BluetoothDevice = result.device
                val n = result.scanRecord?.deviceName ?: d.name ?: return
                found[d.address] = n
            }
        }
        val dlg = AlertDialog.Builder(this).setTitle("Looking for the adapter…").setMessage("Start the engine and keep the phone near the car. Close any other OBD app.").setCancelable(false).show()
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
        ui.postDelayed({
            try { scanner.stopScan(cb) } catch (e: Exception) { }
            dlg.dismiss()
            if (found.isEmpty()) { toast("No Bluetooth devices found – is the engine on?"); return@postDelayed }
            val entries = found.entries.sortedBy { e ->
                val n = e.value.lowercase()
                if (n.contains("vlink") || n.contains("obd") || n.contains("vgate") || n.contains("icar")) 0 else 1
            }
            AlertDialog.Builder(this)
                .setTitle("Which one is your adapter? (usually IOS-Vlink)")
                .setItems(entries.map { "${it.value}\n${it.key}" }.toTypedArray()) { _, i ->
                    prefs.adapterAddress = entries[i].key
                    prefs.adapterName = entries[i].value
                    refresh()
                    toast("Adapter saved")
                    if (prefs.enabled) { RecorderService.stop(this); ui.postDelayed({ RecorderService.start(this) }, 500) }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }, 10000)
    }

    // ---------------------------------------------------------------- tiny UI kit

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun section(root: LinearLayout, title: String) {
        root.addView(text(title, 15f, ink2, bold = true).apply { setPadding(dp(4), dp(20), 0, dp(8)) })
    }

    private fun cardBox(root: LinearLayout): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply { setColor(card); cornerRadius = dp(14).toFloat() }
        }
        root.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })
        return c
    }

    private fun button(label: String, color: Int, filled: Boolean = false, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.textSize = 16f
        b.gravity = Gravity.CENTER
        b.setTextColor(if (filled) Color.WHITE else color)
        b.background = GradientDrawable().apply {
            setColor(if (filled) color else if (dark) Color.rgb(44, 44, 46) else Color.rgb(238, 238, 242))
            cornerRadius = dp(12).toFloat()
        }
        b.setOnClickListener { onClick() }
        b.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply { topMargin = dp(10) }
        return b
    }

    private fun field(hint: String, value: String, type: Int): EditText = EditText(this).apply {
        this.hint = hint
        setText(value)
        inputType = InputType.TYPE_CLASS_TEXT or type
        setTextColor(ink)
        setHintTextColor(ink2)
        textSize = 16f
    }

    private fun switch(label: String, on: Boolean, change: (Boolean) -> Unit): Switch = Switch(this).apply {
        text = label
        isChecked = on
        setTextColor(ink)
        textSize = 15f
        setPadding(0, dp(12), 0, dp(4))
        setOnCheckedChangeListener { _, v -> change(v) }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val p = Prefs(context)
        if (p.enabled && p.adapterAddress != null) {
            try { RecorderService.start(context) } catch (e: Exception) { }
        }
    }
}

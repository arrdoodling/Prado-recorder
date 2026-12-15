package app.rmrcar.recorder

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject

/** The full Prado app (the web dashboard) running inside the Android app, connected to the recorder. */
class MainActivity : Activity() {
    lateinit var web: WebView
    private lateinit var prefs: Prefs

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val bar = if (dark) Color.BLACK else Color.rgb(242, 242, 247)
        window.statusBarColor = bar
        window.navigationBarColor = bar
        @Suppress("DEPRECATION")
        if (!dark) window.decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
            (if (Build.VERSION.SDK_INT >= 26) android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)

        web = WebView(this)
        web.setBackgroundColor(bar)
        setContentView(web)
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        @Suppress("DEPRECATION")
        s.databaseEnabled = true
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.userAgentString = s.userAgentString + " PradoApp/1"
        web.addJavascriptInterface(Bridge(this), "PradoNative")
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host ?: return false
                if (host == prefs.site || host.endsWith(".firebaseapp.com") || host.endsWith(".googleapis.com")) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, request.url)) } catch (e: Exception) { }
                return true
            }
        }
        if (savedInstanceState != null) web.restoreState(savedInstanceState) else web.loadUrl("https://" + prefs.site)

        if (!setupDone()) startActivity(Intent(this, SetupActivity::class.java))
        else if (prefs.enabled) RecorderService.start(this)
    }

    private fun setupDone(): Boolean {
        val bt = Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        return bt && prefs.adapterAddress != null
    }

    override fun onResume() {
        super.onResume()
        if (setupDone() && prefs.enabled && !RecorderService.running) RecorderService.start(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    @Deprecated("Back handling for all Android versions")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }
}

/** What the dashboard page can ask the app for. */
class Bridge(private val act: MainActivity) {
    @JavascriptInterface
    fun status(): String = RecorderService.statusJson(act)

    @JavascriptInterface
    fun query(id: Int, cmd: String, timeout: Int) {
        RecorderService.bridgeQuery(cmd, timeout.toLong()) { lines ->
            val js = "window.__pradoCb&&window.__pradoCb($id," + JSONObject.quote(JSONArray(lines).toString()) + ")"
            act.runOnUiThread { act.web.evaluateJavascript(js, null) }
        }
    }

    @JavascriptInterface
    fun openSettings() {
        act.runOnUiThread { act.startActivity(Intent(act, SetupActivity::class.java)) }
    }

    @JavascriptInterface
    fun setAuth(json: String) {
        val p = Prefs(act)
        if (json.isBlank()) { Cloud.signOut(p); return }
        val o = JSONObject(json)
        p.apiKey = o.getString("apiKey")
        p.projectId = o.getString("projectId")
        p.email = o.optString("email")
        val rt = o.getString("refreshToken")
        if (p.refreshToken != rt) { p.refreshToken = rt; p.idToken = null; p.idTokenExp = 0 }
        Uploader.kick(act)
    }

    @JavascriptInterface
    fun setDevice(name: String, car: String) {
        val p = Prefs(act)
        if (name.isNotBlank()) p.deviceName = name
        if (car.isNotBlank()) p.car = car
    }

    @JavascriptInterface
    fun version(): String = try { act.packageManager.getPackageInfo(act.packageName, 0).versionName ?: "" } catch (e: Exception) { "" }
}

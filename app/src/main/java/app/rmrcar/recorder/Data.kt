package app.rmrcar.recorder

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

class Prefs(ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("prado", Context.MODE_PRIVATE)
    private fun s(k: String, v: String?) = p.edit().putString(k, v).apply()

    var adapterAddress: String? get() = p.getString("addr", null); set(v) = s("addr", v)
    var adapterName: String? get() = p.getString("addrName", null); set(v) = s("addrName", v)
    var site: String get() = p.getString("site", "rmrcar.web.app")!!; set(v) = s("site", v)
    var apiKey: String? get() = p.getString("apiKey", null); set(v) = s("apiKey", v)
    var projectId: String? get() = p.getString("projectId", null); set(v) = s("projectId", v)
    var email: String? get() = p.getString("email", null); set(v) = s("email", v)
    var refreshToken: String? get() = p.getString("refresh", null); set(v) = s("refresh", v)
    var idToken: String? get() = p.getString("idToken", null); set(v) = s("idToken", v)
    var idTokenExp: Long get() = p.getLong("idExp", 0); set(v) = p.edit().putLong("idExp", v).apply()
    var deviceName: String get() = p.getString("devName", "Android phone")!!; set(v) = s("devName", v)
    var car: String get() = p.getString("car", "Prado")!!; set(v) = s("car", v)
    var route: Boolean get() = p.getBoolean("route", true); set(v) = p.edit().putBoolean("route", v).apply()
    var alerts: Boolean get() = p.getBoolean("alerts", true); set(v) = p.edit().putBoolean("alerts", v).apply()
    var enabled: Boolean get() = p.getBoolean("enabled", true); set(v) = p.edit().putBoolean("enabled", v).apply()
    val deviceId: String
        get() {
            var id = p.getString("devId", null)
            if (id == null) {
                id = (1..4).map { "abcdefghijklmnopqrstuvwxyz0123456789".random() }.joinToString("")
                s("devId", id)
            }
            return id
        }
}

/** Finished trips waiting to be uploaded, stored as files so nothing is lost offline. */
object TripStore {
    private fun dir(ctx: Context, name: String) = File(ctx.filesDir, name).apply { mkdirs() }

    fun save(ctx: Context, doc: JSONObject) {
        val f = File(dir(ctx, "pending"), doc.getString("id") + ".json")
        f.writeText(doc.toString())
    }

    fun pending(ctx: Context): List<File> =
        (dir(ctx, "pending").listFiles()?.filter { it.name.endsWith(".json") } ?: emptyList()).sortedBy { it.name }

    fun markSent(ctx: Context, f: File) {
        val sent = dir(ctx, "sent")
        f.renameTo(File(sent, f.name))
        val all = sent.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        all.drop(30).forEach { it.delete() }
    }
}

/** Firebase over plain HTTPS (no Google Play services needed, so it also works on head units). */
object Cloud {
    class Res(val code: Int, val body: String)

    private fun http(method: String, url: String, body: String?, type: String = "application/json", token: String? = null): Res {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        if (method == "PATCH") {
            c.requestMethod = "POST"
            c.setRequestProperty("X-HTTP-Method-Override", "PATCH")
        } else c.requestMethod = method
        if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", type)
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        return Res(code, text)
    }

    private fun errMsg(r: Res): String = try {
        JSONObject(r.body).getJSONObject("error").getString("message")
    } catch (e: Exception) { "HTTP ${r.code}" }

    /** Signs in with email + password. Returns null on success, or a message to show. */
    fun signIn(prefs: Prefs, site: String, email: String, password: String): String? {
        val host = site.trim().removePrefix("https://").removePrefix("http://").trimEnd('/')
        val cfgRes = try { http("GET", "https://$host/__/firebase/init.json", null) } catch (e: Exception) { return "Couldn't reach $host – check the address and internet." }
        if (cfgRes.code != 200) return "Couldn't read the app settings from $host."
        val cfg = JSONObject(cfgRes.body)
        val key = cfg.getString("apiKey")
        val pid = cfg.getString("projectId")
        val body = JSONObject().put("email", email.trim()).put("password", password).put("returnSecureToken", true).toString()
        val r = http("POST", "https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=$key", body)
        if (r.code != 200) {
            val m = errMsg(r)
            return when {
                m.contains("INVALID") || m.contains("PASSWORD") || m.contains("EMAIL_NOT_FOUND") -> "Wrong email or password. If this email normally signs in with Google, use \"Forgot password\" in the web app once to give it a password."
                m.contains("TOO_MANY") -> "Too many attempts – wait a few minutes."
                else -> "Sign-in failed: $m"
            }
        }
        val j = JSONObject(r.body)
        prefs.site = host
        prefs.apiKey = key
        prefs.projectId = pid
        prefs.email = j.getString("email")
        prefs.refreshToken = j.getString("refreshToken")
        prefs.idToken = j.getString("idToken")
        prefs.idTokenExp = System.currentTimeMillis() + (j.optString("expiresIn", "3600").toLong() - 120) * 1000
        val look = http("POST", "https://identitytoolkit.googleapis.com/v1/accounts:lookup?key=$key", JSONObject().put("idToken", prefs.idToken).toString())
        val verified = try { JSONObject(look.body).getJSONArray("users").getJSONObject(0).optBoolean("emailVerified", false) } catch (e: Exception) { true }
        return if (verified) null else "Signed in, but this email isn't verified yet – open the verification email, then sign in here again."
    }

    fun signOut(prefs: Prefs) {
        prefs.refreshToken = null
        prefs.idToken = null
        prefs.email = null
    }

    fun idToken(prefs: Prefs): String? {
        val cached = prefs.idToken
        if (cached != null && System.currentTimeMillis() < prefs.idTokenExp) return cached
        val rt = prefs.refreshToken ?: return null
        val key = prefs.apiKey ?: return null
        val r = http(
            "POST", "https://securetoken.googleapis.com/v1/token?key=$key",
            "grant_type=refresh_token&refresh_token=" + URLEncoder.encode(rt, "UTF-8"),
            "application/x-www-form-urlencoded"
        )
        if (r.code != 200) return null
        val j = JSONObject(r.body)
        prefs.idToken = j.getString("id_token")
        prefs.refreshToken = j.getString("refresh_token")
        prefs.idTokenExp = System.currentTimeMillis() + (j.optString("expires_in", "3600").toLong() - 120) * 1000
        return prefs.idToken
    }

    private fun enc(v: Any?): JSONObject = when (v) {
        null, JSONObject.NULL -> JSONObject().put("nullValue", JSONObject.NULL)
        is Boolean -> JSONObject().put("booleanValue", v)
        is Int -> JSONObject().put("integerValue", v.toString())
        is Long -> JSONObject().put("integerValue", v.toString())
        is Number -> {
            val d = v.toDouble()
            if (!d.isFinite()) JSONObject().put("nullValue", JSONObject.NULL) else JSONObject().put("doubleValue", d)
        }
        is String -> JSONObject().put("stringValue", v)
        is JSONObject -> JSONObject().put("mapValue", JSONObject().put("fields", fields(v)))
        is JSONArray -> {
            val arr = JSONArray()
            for (i in 0 until v.length()) arr.put(enc(v.opt(i)))
            JSONObject().put("arrayValue", JSONObject().put("values", arr))
        }
        else -> JSONObject().put("stringValue", v.toString())
    }

    private fun fields(o: JSONObject): JSONObject {
        val f = JSONObject()
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            f.put(k, enc(o.opt(k)))
        }
        return f
    }

    fun putDoc(prefs: Prefs, token: String, coll: String, id: String, doc: JSONObject): Res {
        val pid = prefs.projectId ?: return Res(0, "no project")
        val url = "https://firestore.googleapis.com/v1/projects/$pid/databases/(default)/documents/$coll/" + URLEncoder.encode(id, "UTF-8")
        return http("PATCH", url, JSONObject().put("fields", fields(doc)).toString(), token = token)
    }
}

object Uploader {
    private val ex = Executors.newSingleThreadExecutor()
    @Volatile var lastResult = ""

    fun kick(ctx: Context) {
        val app = ctx.applicationContext
        ex.execute {
            try { run(app) } catch (e: Exception) { lastResult = "Upload will retry: ${e.message ?: "no connection"}" }
        }
    }

    private fun run(ctx: Context) {
        val prefs = Prefs(ctx)
        val files = TripStore.pending(ctx)
        if (files.isEmpty()) { lastResult = "All trips uploaded"; return }
        if (prefs.refreshToken == null) { lastResult = "${files.size} trip(s) saved – sign in to upload"; return }
        val token = Cloud.idToken(prefs)
        if (token == null) { lastResult = "${files.size} trip(s) waiting for internet"; return }
        var ok = 0
        for (f in files) {
            val doc = JSONObject(f.readText())
            val r = Cloud.putDoc(prefs, token, "trips", doc.getString("id"), doc)
            when {
                r.code in 200..299 -> { TripStore.markSent(ctx, f); ok++ }
                r.code == 403 -> { lastResult = "Upload refused – this email must be on the allowed list and verified"; return }
                r.code == 401 -> { prefs.idTokenExp = 0; lastResult = "Sign-in expired – will retry"; return }
                else -> { lastResult = "Upload failed (${r.code}) – will retry"; return }
            }
        }
        lastResult = "Uploaded $ok trip(s)"
    }
}

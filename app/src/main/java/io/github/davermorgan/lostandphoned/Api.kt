package io.github.davermorgan.lostandphoned

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class ApiError(val code: Int, message: String) : IOException(message)

/** Talks to the garage server. This phone's key says which garage and job it has. */
class Api private constructor(private val app: Context) {

    companion object {
        const val TRACKER = "tracker"
        const val VIEWER = "viewer"

        @Volatile private var instance: Api? = null
        fun get(c: Context): Api = instance ?: synchronized(this) {
            instance ?: Api(c.applicationContext).also { instance = it }
        }
    }

    private val prefs = app.getSharedPreferences("garage", Context.MODE_PRIVATE)
    private val bundled: String by lazy {
        try {
            JSONObject(app.assets.open("server.json").bufferedReader().use { it.readText() }).optString("server")
        } catch (e: Exception) {
            ""
        }
    }

    var server: String
        get() = prefs.getString("server", "")!!.ifEmpty { bundled }.trim().trimEnd('/')
        set(v) = prefs.edit().putString("server", v.trim()).apply()
    val token: String get() = prefs.getString("token", "")!!
    val role: String get() = prefs.getString("role", "")!!
    /** The garage's name on a main phone, or the vehicle's name on a tracker. */
    var name: String
        get() = prefs.getString("name", "")!!
        set(v) = prefs.edit().putString("name", v).apply()
    /** Kept until the owner says they've saved it, so a crash can't lose it. */
    var recovery: String
        get() = prefs.getString("recovery", "")!!
        set(v) = prefs.edit().putString("recovery", v).apply()
    var tracking: Boolean
        get() = prefs.getBoolean("tracking", false)
        set(v) = prefs.edit().putBoolean("tracking", v).apply()

    fun joined(r: JSONObject, name: String) {
        prefs.edit().putString("token", r.getString("token")).putString("role", r.getString("role"))
            .putString("name", r.optString("name", name)).putString("recovery", r.optString("recovery")).apply()
    }

    /** Forgets the garage, along with anything saved for it. */
    fun leave() {
        val address = prefs.getString("server", "")
        prefs.edit().clear().putString("server", address).apply()
        app.getSharedPreferences("tracker", Context.MODE_PRIVATE).edit().clear().apply()
        app.getSharedPreferences("alerts", Context.MODE_PRIVATE).edit().clear().apply()
        // Not "use": this class only became closeable that way in Android 10.
        val outbox = Outbox(app)
        outbox.clear()
        outbox.close()
    }

    fun get(path: String): JSONObject = call("GET", path, null)
    fun post(path: String, body: JSONObject): JSONObject = call("POST", path, body)

    private fun call(method: String, path: String, body: JSONObject?): JSONObject {
        val c = URL("$server/v1/$path").openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 25_000
        c.requestMethod = method
        if (token.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $token")
        try {
            if (body != null) {
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            val json = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw ApiError(if (code < 400) 502 else code, "That doesn't look like a Lost & Phoned server ($code)")
            }
            if (code >= 400) throw ApiError(code, json.optString("error", "Server error $code"))
            return json
        } catch (e: ApiError) {
            throw e
        } catch (e: IOException) {
            c.disconnect()
            throw IOException("No connection (${e.javaClass.simpleName})")
        }
    }
}

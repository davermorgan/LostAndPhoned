package io.github.davermorgan.lostandphoned

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class CloudError(val code: Int, message: String) : IOException(message)

/**
 * Firebase Authentication and Realtime Database over their public HTTPS APIs.
 * Google's own library no longer runs on phones older than Android 7.
 */
class Cloud private constructor(private val app: Context) {

    companion object {
        @Volatile private var instance: Cloud? = null
        fun get(c: Context): Cloud = instance ?: synchronized(this) {
            instance ?: Cloud(c.applicationContext).also { instance = it }
        }
    }

    private val prefs: SharedPreferences = app.getSharedPreferences("cloud", Context.MODE_PRIVATE)
    private val bundled: JSONObject by lazy {
        try {
            JSONObject(app.assets.open("firebase.json").bufferedReader().use { it.readText() })
        } catch (e: Exception) {
            JSONObject()
        }
    }

    private var idToken = ""
    private var tokenDies = 0L

    val apiKey: String get() = prefs.getString("apiKey", "")!!.ifEmpty { bundled.optString("apiKey") }
    val db: String get() = prefs.getString("db", "")!!.ifEmpty { bundled.optString("databaseUrl") }.trimEnd('/')
    val uid: String get() = prefs.getString("uid", "")!!
    val email: String get() = prefs.getString("email", "")!!
    val signedIn: Boolean get() = prefs.getString("refresh", "")!!.isNotEmpty()

    fun setProject(key: String, url: String) {
        prefs.edit().putString("apiKey", key.trim()).putString("db", url.trim()).apply()
    }

    fun signIn(email: String, password: String, create: Boolean) {
        val verb = if (create) "signUp" else "signInWithPassword"
        val body = JSONObject().put("email", email).put("password", password).put("returnSecureToken", true)
        val r = JSONObject(
            http("POST", "https://identitytoolkit.googleapis.com/v1/accounts:$verb?key=${Uri.encode(apiKey)}",
                body.toString(), "application/json")
        )
        synchronized(this) {
            idToken = r.getString("idToken")
            tokenDies = SystemClock.elapsedRealtime() + (r.getLong("expiresIn") - 300) * 1000
            prefs.edit().putString("refresh", r.getString("refreshToken"))
                .putString("uid", r.getString("localId")).putString("email", email).apply()
        }
    }

    fun signOut() = synchronized(this) {
        idToken = ""
        tokenDies = 0
        prefs.edit().remove("refresh").remove("uid").remove("email").apply()
    }

    fun token(force: Boolean = false): String = synchronized(this) {
        if (!force && idToken.isNotEmpty() && SystemClock.elapsedRealtime() < tokenDies) return idToken
        val refresh = prefs.getString("refresh", "")!!
        if (refresh.isEmpty()) throw CloudError(401, "Not signed in")
        val r = JSONObject(
            http("POST", "https://securetoken.googleapis.com/v1/token?key=${Uri.encode(apiKey)}",
                "grant_type=refresh_token&refresh_token=${Uri.encode(refresh)}",
                "application/x-www-form-urlencoded")
        )
        idToken = r.getString("id_token")
        tokenDies = SystemClock.elapsedRealtime() + (r.getLong("expires_in") - 300) * 1000
        prefs.edit().putString("refresh", r.getString("refresh_token")).apply()
        idToken
    }

    /** [path] is relative to this user's own data. Extra [query] values must already be URL-encoded. */
    fun url(path: String, query: String = ""): String {
        val p = if (path.isEmpty()) "" else "/$path"
        val q = if (query.isEmpty()) "" else "&$query"
        return "$db/users/$uid$p.json?auth=${Uri.encode(token())}$q"
    }

    fun read(path: String, query: String = ""): String = retryAuth { http("GET", url(path, query), null, null) }

    /** Atomic update of several locations at once; keys may contain slashes. */
    fun update(path: String, values: JSONObject) {
        retryAuth { http("PATCH", url(path, "print=silent"), values.toString(), "application/json") }
    }

    private fun <T> retryAuth(block: () -> T): T = try {
        block()
    } catch (e: CloudError) {
        if (e.code != 401) throw e
        token(force = true)
        block()
    }

    private fun http(method: String, url: String, body: String?, type: String?): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 25_000
        // Old Android versions reject PATCH outright, and Firebase accepts this header instead.
        c.requestMethod = if (method == "PATCH") "POST" else method
        if (method == "PATCH") c.setRequestProperty("X-HTTP-Method-Override", "PATCH")
        try {
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                c.doOutput = true
                c.setRequestProperty("Content-Type", type)
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            val code = c.responseCode
            if (code !in 200..299) {
                val err = c.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                throw CloudError(code, explain(code, err))
            }
            return c.inputStream?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (e: CloudError) {
            throw e
        } catch (e: IOException) {
            c.disconnect()
            // Never let the address through: it carries the sign-in token.
            throw IOException("No connection (${e.javaClass.simpleName})")
        }
    }

    private fun explain(code: Int, body: String): String {
        val raw = try {
            val e = JSONObject(body).opt("error")
            if (e is JSONObject) e.optString("message") else e?.toString() ?: ""
        } catch (e: Exception) {
            ""
        }
        return when {
            raw.startsWith("INVALID_LOGIN_CREDENTIALS") || raw.startsWith("INVALID_PASSWORD") ||
                raw.startsWith("EMAIL_NOT_FOUND") -> "That email and password don't match an account."
            raw.startsWith("EMAIL_EXISTS") -> "That email already has an account. Use Sign in instead."
            raw.startsWith("WEAK_PASSWORD") -> "Choose a password with at least 6 characters."
            raw.startsWith("INVALID_EMAIL") -> "That doesn't look like an email address."
            raw.startsWith("OPERATION_NOT_ALLOWED") || raw.startsWith("PASSWORD_LOGIN_DISABLED") ||
                raw.startsWith("CONFIGURATION_NOT_FOUND") -> "Turn on Email/Password sign-in in the Firebase console first."
            raw.startsWith("ADMIN_ONLY_OPERATION") -> "New accounts are switched off in the Firebase console."
            raw.contains("API key not valid") || raw.contains("API_KEY_INVALID") -> "The Firebase API key isn't right."
            raw.isNotEmpty() -> "$raw ($code)"
            else -> "Firebase answered with error $code"
        }
    }

    /**
     * Follows a location with Firebase's event stream. Blocks until the connection
     * ends, and calls [onEvent] with the event name and data (null for a keep-alive).
     */
    fun stream(path: String, query: String, opened: (HttpURLConnection) -> Unit, onEvent: (String, String) -> Unit) {
        val c = URL(url(path, query)).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 75_000 // Firebase sends a keep-alive every 30 seconds
        c.setRequestProperty("Accept", "text/event-stream")
        opened(c)
        try {
            val code = c.responseCode
            if (code == 401) token(force = true)
            if (code != 200) throw CloudError(code, "Stream refused ($code)")
            val r: BufferedReader = c.inputStream.bufferedReader()
            var event = ""
            while (true) {
                val line = r.readLine() ?: return
                when {
                    line.startsWith("event:") -> event = line.substring(6).trim()
                    line.startsWith("data:") -> {
                        if (event == "auth_revoked") {
                            token(force = true)
                            return
                        }
                        if (event == "cancel") throw CloudError(403, "Access denied by database rules")
                        onEvent(event, line.substring(5).trim())
                    }
                }
            }
        } finally {
            c.disconnect()
        }
    }
}

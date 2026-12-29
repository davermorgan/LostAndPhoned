package io.github.davermorgan.lostandphoned

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.ByteArrayInputStream

/** The map, trips, zones and alerts on your own phone. The screens are in assets/viewer. */
class ViewerActivity : Activity() {

    companion object {
        // Google reserves this host for files bundled in an app, so it can't clash with a real site.
        private const val HOST = "appassets.androidplatform.net"
        private const val HOME = "https://$HOST/viewer/index.html"
    }

    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            textZoom = 100
            // OpenStreetMap asks apps to identify themselves.
            userAgentString = "$userAgentString LostAndPhoned/$packageName"
        }
        web.addJavascriptInterface(Bridge(), "LP")
        web.webViewClient = Client()
        setContentView(web)
        web.loadUrl(HOME)

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        AlertService.start(this)
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        web.evaluateJavascript("window.lpResume && lpResume()", null)
    }

    override fun onPause() {
        web.evaluateJavascript("window.lpPause && lpPause()", null)
        web.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Still the only back handler on old Android versions")
    override fun onBackPressed() {
        web.evaluateJavascript("window.lpBack ? lpBack() : false") { if (it != "true") finish() }
    }

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
            if (r.url.host != HOST) return null
            val path = r.url.path.orEmpty().trimStart('/')
            val type = when (path.substringAfterLast('.')) {
                "html" -> "text/html"
                "js" -> "application/javascript"
                "css" -> "text/css"
                "png" -> "image/png"
                "svg" -> "image/svg+xml"
                else -> "application/octet-stream"
            }
            return try {
                require(path.startsWith("viewer/") && ".." !in path)
                WebResourceResponse(type, "utf-8", assets.open(path))
            } catch (e: Exception) {
                WebResourceResponse("text/plain", "utf-8", 404, "Not found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
        }

        // Only the bundled page may load here, because it can reach the bridge below.
        @Deprecated("Used on Android 5 and 6")
        override fun shouldOverrideUrlLoading(v: WebView, url: String): Boolean {
            if (Uri.parse(url).host == HOST) return false
            open(url)
            return true
        }

        override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
            if (r.url.host == HOST) return false
            open(r.url.toString())
            return true
        }
    }

    private fun open(url: String) {
        val u = Uri.parse(url)
        if (u.scheme != "https" && u.scheme != "geo") return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, u))
        } catch (e: Exception) {
            if (u.scheme == "geo") {
                val at = u.schemeSpecificPart.substringBefore('?')
                open("https://www.openstreetmap.org/?mlat=${at.substringBefore(',')}&mlon=${at.substringAfter(',')}")
            }
        }
    }

    @Suppress("unused")
    private inner class Bridge {
        @JavascriptInterface
        fun info(): String {
            val c = Cloud.get(this@ViewerActivity)
            return JSONObject().put("db", c.db).put("uid", c.uid).put("email", c.email)
                .put("battery", ignoringBattery(this@ViewerActivity)).toString()
        }

        /** Returns "" when a sign-in token can't be fetched, for example with no signal. */
        @JavascriptInterface
        fun token(force: Boolean): String = try {
            Cloud.get(this@ViewerActivity).token(force)
        } catch (e: Exception) {
            ""
        }

        @JavascriptInterface
        fun directions(lat: Double, lng: Double) = runOnUiThread {
            open("geo:$lat,$lng?q=$lat,$lng(${Uri.encode("Vehicle")})")
        }

        @JavascriptInterface
        fun allowBackground() = runOnUiThread { askBattery(this@ViewerActivity) }

        @JavascriptInterface
        fun signOut() = runOnUiThread { leave(true) }

        @JavascriptInterface
        fun changeRole() = runOnUiThread { leave(false) }
    }

    private fun leave(signOut: Boolean) {
        stopService(Intent(this, AlertService::class.java))
        Role.set(this, Role.NONE)
        getSharedPreferences("alerts", MODE_PRIVATE).edit().clear().apply()
        if (signOut) Cloud.get(this).signOut()
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}

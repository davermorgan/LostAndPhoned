package io.github.davermorgan.lostandphoned

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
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
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

/** Sign-in, choosing what this phone is for, and the tracker's status screen. */
class MainActivity : Activity() {

    private val ink = 0xFF1D2433.toInt()
    private val soft = 0xFF5C6474.toInt()
    private val red = 0xFFC4202E.toInt()
    private val green = 0xFF1F7A4D.toInt()

    private val cloud by lazy { Cloud.get(this) }
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var column: LinearLayout
    private var refresh: Runnable? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(32))
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(column)
        })
    }

    override fun onResume() {
        super.onResume()
        show()
    }

    override fun onPause() {
        super.onPause()
        refresh?.let { ui.removeCallbacks(it) }
    }

    private fun show() {
        refresh?.let { ui.removeCallbacks(it) }
        refresh = null
        if (cloud.signedIn && Role.get(this) == Role.VIEWER) {
            startActivity(Intent(this, ViewerActivity::class.java))
            finish()
            return
        }
        column.removeAllViews()
        title("Lost & Phoned")
        when {
            !cloud.signedIn -> signInScreen()
            Role.get(this) == Role.TRACKER -> trackerScreen()
            else -> roleScreen()
        }
    }

    // ---- sign in ----

    private fun signInScreen() {
        text("Turn your old phone into a car tracker. Use the same account on both phones.")
        val needProject = cloud.apiKey.isEmpty() || cloud.db.isEmpty()
        val key = field("Firebase API key", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, cloud.apiKey)
        val db = field("Database address (https://…)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, cloud.db)
        val email = field("Email", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, "")
        val pass = field("Password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, "")
        if (!needProject) {
            key.visibility = View.GONE
            db.visibility = View.GONE
        }
        val message = text("").apply { setTextColor(red) }

        fun go(create: Boolean) {
            val k = key.text.toString().trim()
            val d = db.text.toString().trim()
            val e = email.text.toString().trim()
            val p = pass.text.toString()
            message.text = when {
                k.isEmpty() -> "Enter the Firebase API key."
                !d.startsWith("https://") -> "The database address should start with https://"
                e.isEmpty() || p.isEmpty() -> "Enter an email and password."
                else -> ""
            }
            if (message.text.isNotEmpty()) return
            if (needProject || key.visibility == View.VISIBLE) cloud.setProject(k, d)
            message.text = "Connecting…"
            thread {
                val problem = try {
                    cloud.signIn(e, p, create)
                    cloud.read("live/seen") // proves the address and access rules work
                    null
                } catch (x: CloudError) {
                    if (cloud.signedIn) {
                        cloud.signOut()
                        "Signed in, but the database refused: ${x.message}. Check its address and rules."
                    } else x.message
                } catch (x: Exception) {
                    cloud.signOut()
                    x.message ?: "Something went wrong."
                }
                runOnUiThread { if (problem == null) show() else message.text = problem }
            }
        }
        button("Sign in", red) { go(false) }
        button("Create account", ink) { go(true) }
        if (!needProject) link("Change Firebase project") {
            key.visibility = View.VISIBLE
            db.visibility = View.VISIBLE
        }
    }

    // ---- role ----

    private fun roleScreen() {
        text("What is this phone for?")
        button("It stays in the vehicle", red) {
            Role.set(this, Role.TRACKER)
            show()
        }
        button("It's my own phone", ink) {
            Role.set(this, Role.VIEWER)
            show()
        }
        link("Sign out") { signOut() }
    }

    private fun signOut() {
        stopService(Intent(this, TrackerService::class.java))
        Role.setTracking(this, false)
        Role.set(this, Role.NONE)
        cloud.signOut()
        show()
    }

    // ---- tracker ----

    private fun trackerScreen() {
        val on = Role.trackingOn(this)
        val head = text("").apply { textSize = 24f; typeface = Typeface.DEFAULT_BOLD }
        val detail = text("")
        val todo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(todo)
        button(if (on) "Stop tracking" else "Start tracking", if (on) ink else red) {
            if (on) confirm("Stop tracking?", "You won't get any alerts until it's started again.") {
                Role.setTracking(this, false)
                stopService(Intent(this, TrackerService::class.java))
                show()
            } else startTracking()
        }
        text("Signed in as ${cloud.email}")
        link("Change what this phone is for") {
            confirm("Change this phone's job?", "Tracking will stop.") {
                Role.setTracking(this, false)
                stopService(Intent(this, TrackerService::class.java))
                Role.set(this, Role.NONE)
                show()
            }
        }
        link("Sign out") { confirm("Sign out?", "Tracking will stop.") { signOut() } }

        var shown: List<String>? = null
        refresh = object : Runnable {
            override fun run() {
                val live = on && TrackerService.running
                head.text = if (live) "Tracking" else if (on) "Not running" else "Tracking is off"
                head.setTextColor(if (live) green else if (on) red else ink)
                detail.text = if (!on) "Plug this phone in, then start tracking." else listOf(
                    TrackerService.status,
                    "Last GPS reading: ${ago(TrackerService.lastFixAt)}",
                    "Last sent: ${ago(TrackerService.lastSent)}",
                    "Waiting to send: ${TrackerService.queued}",
                ).joinToString("\n")
                val items = checks()
                if (items.map { it.first } != shown) {
                    shown = items.map { it.first }
                    todo.removeAllViews()
                    for ((label, action) in items) todo.addView(makeButton(label, 0xFF8A5A00.toInt(), action), margins())
                }
                ui.postDelayed(this, 2000)
            }
        }.also { it.run() }

        if (on && !TrackerService.running && canLocate()) startServiceCompat(this, Intent(this, TrackerService::class.java))
    }

    private fun startTracking() {
        if (!canLocate()) {
            askLocation()
            return
        }
        Role.setTracking(this, true)
        startServiceCompat(this, Intent(this, TrackerService::class.java))
        show()
    }

    /** Settings that would quietly stop a tracker from working. */
    private fun checks(): List<Pair<String, () -> Unit>> {
        val out = ArrayList<Pair<String, () -> Unit>>()
        if (!canLocate()) out += "Fix: allow location access" to { askLocation() }
        else if (Build.VERSION.SDK_INT >= 29 && !has(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            out += "Fix: allow location all the time" to {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 2)
            }
        }
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            out += "Fix: turn on GPS" to { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
        }
        if (!ignoringBattery(this)) out += "Fix: let it run in the background" to { askBattery(this) }
        return out
    }

    private fun has(p: String) = Build.VERSION.SDK_INT < 23 || checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    private fun canLocate() = has(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun askLocation() {
        if (Build.VERSION.SDK_INT < 23) return
        val asked = getPreferences(MODE_PRIVATE)
        // After two refusals Android ignores the request, so go to the settings page instead.
        if (asked.getInt("asked", 0) >= 2 && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            return
        }
        asked.edit().putInt("asked", asked.getInt("asked", 0) + 1).apply()
        val want = arrayListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) want += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions(want.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (code == 1 && canLocate()) startTracking()
        else if (code == 2 && has(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) show()
    }

    // ---- building blocks ----

    private fun title(s: String) = column.addView(TextView(this).apply {
        text = s
        textSize = 30f
        setTextColor(red)
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        setPadding(0, 0, 0, dp(12))
    })

    private fun text(s: String): TextView = TextView(this).apply {
        text = s
        textSize = 16f
        setTextColor(soft)
        setLineSpacing(dp(4).toFloat(), 1f)
    }.also { column.addView(it, margins()) }

    private fun field(label: String, type: Int, value: String): EditText = EditText(this).apply {
        hint = label
        inputType = type
        setText(value)
        textSize = 17f
        setTextColor(ink)
        minHeight = dp(52)
    }.also { column.addView(it, margins()) }

    private fun button(s: String, color: Int, action: () -> Unit) =
        column.addView(makeButton(s, color, action), margins())

    private fun makeButton(s: String, color: Int, action: () -> Unit) = Button(this).apply {
        text = s
        isAllCaps = false
        textSize = 17f
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply { setColor(color); cornerRadius = dp(10).toFloat() }
        minHeight = dp(54)
        stateListAnimator = null
        setOnClickListener { action() }
    }

    private fun link(s: String, action: () -> Unit) = column.addView(TextView(this).apply {
        text = s
        textSize = 16f
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setTextColor(ink)
        paint.isUnderlineText = true
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
    }, margins())

    private fun margins() = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }

    private fun confirm(title: String, body: String, yes: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(body)
            .setPositiveButton("Yes") { _, _ -> yes() }.setNegativeButton("Cancel", null).show()
    }

    private fun ago(t: Long): String {
        if (t == 0L) return "none yet"
        val s = (System.currentTimeMillis() - t) / 1000
        return if (s < 60) "just now" else if (s < 3600) "${s / 60} min ago" else "${s / 3600} h ago"
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}

fun ignoringBattery(c: Context): Boolean = Build.VERSION.SDK_INT < 23 ||
    (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(c.packageName)

@SuppressLint("BatteryLife")
fun askBattery(c: Context) {
    if (Build.VERSION.SDK_INT < 23) return
    try {
        c.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${c.packageName}")))
    } catch (e: Exception) {
        c.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }
}

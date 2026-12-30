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
import org.json.JSONObject
import kotlin.concurrent.thread

/** Joining a garage, and the tracker's status screen. */
class MainActivity : Activity() {

    private val ink = 0xFF1D2433.toInt()
    private val soft = 0xFF5C6474.toInt()
    private val red = 0xFFC4202E.toInt()
    private val green = 0xFF1F7A4D.toInt()

    private val api by lazy { Api.get(this) }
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
        if (api.role == Api.VIEWER && api.recovery.isEmpty()) {
            startActivity(Intent(this, ViewerActivity::class.java))
            finish()
            return
        }
        column.removeAllViews()
        title("Lost & Phoned")
        when {
            api.recovery.isNotEmpty() -> recoveryScreen()
            api.role == Api.TRACKER -> trackerScreen()
            else -> joinScreen()
        }
    }

    // ---- joining ----

    private val plain = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    private val words = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS

    private fun clear() {
        column.removeAllViews()
        title("Lost & Phoned")
    }

    private fun serverField(): EditText = field("Server address (https://…)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, api.server)
        .apply { if (api.server.isNotEmpty()) visibility = View.GONE }

    /** The code decides whether this phone becomes a tracker or a main phone. */
    private fun joinScreen() {
        text("Enter the code from a phone that's already in the garage.")
        val code = field("Code", plain or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS, "").apply { textSize = 24f }
        val name = field("Your name", words, "").apply { visibility = View.GONE }
        val server = serverField()
        val message = text("").apply { setTextColor(red) }
        button("Join", red) {
            if (code.text.isBlank()) message.text = "Enter a code."
            else ask(server, message, "join", JSONObject().put("code", code.text.toString()).put("person", name.text.toString())) { r ->
                if (r.optBoolean("needName")) {
                    name.visibility = View.VISIBLE
                    name.requestFocus()
                    message.text = "Add your name, so the garage knows who you are."
                } else {
                    api.joined(r, "")
                    show()
                }
            }
        }
        link("Start a new garage") { startScreen() }
        link("I have a recovery code") { recoverScreen() }
        if (api.server.isNotEmpty()) link("Change server") { server.visibility = View.VISIBLE }
    }

    private fun startScreen() {
        clear()
        text("Do this on your own phone, not the one that stays in a vehicle.")
        val garage = field("Garage name, like Home", words, "")
        val name = field("Your name", words, "")
        val setup = field("Setup code from your server", plain or InputType.TYPE_TEXT_VARIATION_PASSWORD, "")
        val server = serverField()
        val message = text("").apply { setTextColor(red) }
        button("Start garage", red) {
            if (garage.text.isBlank() || name.text.isBlank() || setup.text.isBlank()) message.text = "Fill in every box."
            else ask(server, message, "garages", JSONObject().put("name", garage.text.toString())
                .put("person", name.text.toString()).put("setup", setup.text.toString())) { r ->
                api.joined(r, garage.text.toString().trim())
                show()
            }
        }
        link("Back") { show() }
    }

    /** [lostCode] uses the server's setup code instead, for someone with no recovery code. */
    private fun recoverScreen(lostCode: Boolean = false) {
        clear()
        text("This makes this phone the owner's phone. The owner's old phone is removed, and your vehicles and trips are kept.")
        val first = if (lostCode) field("Garage name", words, "")
        else field("Recovery code", plain or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS, "")
        val setup = field("Setup code from your server", plain or InputType.TYPE_TEXT_VARIATION_PASSWORD, "")
        if (!lostCode) setup.visibility = View.GONE
        val name = field("Your name", words, "")
        val server = serverField()
        val message = text("").apply { setTextColor(red) }
        button("Recover garage", red) {
            if (first.text.isBlank() || name.text.isBlank() || (lostCode && setup.text.isBlank())) message.text = "Fill in every box."
            else {
                val body = JSONObject().put("person", name.text.toString())
                if (lostCode) body.put("name", first.text.toString()).put("setup", setup.text.toString())
                else body.put("code", first.text.toString())
                ask(server, message, "recover", body) { r ->
                    api.joined(r, "")
                    show()
                }
            }
        }
        if (!lostCode) link("I've lost my recovery code") { recoverScreen(true) }
        else text("You can set a new setup code from your Cloudflare account.")
        link("Back") { show() }
    }

    private fun recoveryScreen() {
        text("Save your recovery code").apply { textSize = 24f; typeface = Typeface.DEFAULT_BOLD; setTextColor(ink) }
        text("If you lose this phone, this is how you get your garage back. Keep it somewhere that isn't this phone, like a password manager or on paper. It won't be shown again.")
        text(api.recovery).apply {
            textSize = 22f
            typeface = Typeface.MONOSPACE
            setTextColor(ink)
            setTextIsSelectable(true)
        }
        button("Send it somewhere safe", red) { shareText(this, "Lost & Phoned recovery code for ${api.name}: ${api.recovery}") }
        button("I've saved it", ink) {
            confirm("Saved somewhere safe?", "You can make a new recovery code later, but only from this phone.") {
                api.recovery = ""
                show()
            }
        }
    }

    private fun ask(server: EditText, message: TextView, path: String, body: JSONObject, done: (JSONObject) -> Unit) {
        val address = server.text.toString().trim()
        if (!address.startsWith("https://")) {
            message.text = "The server address should start with https://"
            server.visibility = View.VISIBLE
            return
        }
        if (address != api.server) api.server = address
        message.text = "Connecting…"
        thread {
            val result = try {
                api.post(path, body)
            } catch (e: Exception) {
                runOnUiThread { message.text = e.message ?: "Something went wrong." }
                return@thread
            }
            runOnUiThread {
                message.text = ""
                if (!isFinishing) done(result)
            }
        }
    }

    // ---- tracker ----

    private fun trackerScreen() {
        val on = api.tracking
        text(api.name).apply { textSize = 20f; setTextColor(ink) }
        val head = text("").apply { textSize = 24f; typeface = Typeface.DEFAULT_BOLD }
        val detail = text("")
        val todo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(todo)
        button(if (on) "Stop tracking" else "Start tracking", if (on) ink else red) {
            if (on) confirm("Stop tracking?", "You won't get any alerts until it's started again.") {
                api.tracking = false
                stopService(Intent(this, TrackerService::class.java))
                show()
            } else startTracking()
        }
        link("Unpair this phone") {
            confirm("Unpair this phone?", "Tracking stops, and you'll need a new code to pair it again. Trips already sent are kept.") {
                stopService(Intent(this, TrackerService::class.java))
                api.leave()
                show()
            }
        }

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
        api.tracking = true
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

fun shareText(c: Context, text: String) {
    c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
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

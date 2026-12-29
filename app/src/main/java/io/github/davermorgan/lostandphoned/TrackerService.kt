package io.github.davermorgan.lostandphoned

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** Runs on the phone in the vehicle. Reads GPS, decides on alerts, and sends everything to the garage. */
class TrackerService : Service(), LocationListener {

    companion object {
        private const val TAG = "LP-Tracker"
        private const val NOTE = 1
        private const val TICK_MS = 15_000L
        private const val FAST_MS = 8_000L
        /** Checking more often catches the start of a trip sooner, but costs battery. */
        private const val PARKED_PLUGGED_MS = 20_000L
        private const val PARKED_BATTERY_MS = 60_000L
        /** Each check-in also brings back the latest zones, guard and limits. */
        private const val CHECK_IN_MS = 60_000L

        /** Read by the tracker screen. */
        @Volatile var status = "Starting"
        @Volatile var lastSent = 0L
        @Volatile var lastFixAt = 0L
        @Volatile var queued = 0
        @Volatile var running = false
    }

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var api: Api
    private lateinit var outbox: Outbox
    private lateinit var locations: LocationManager
    private var wake: PowerManager.WakeLock? = null
    private val net = Executors.newSingleThreadExecutor()
    private val sending = AtomicBoolean(false)

    private val engine = Engine { t ->
        val c = Calendar.getInstance()
        c.timeInMillis = t
        c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
    }

    @Volatile private var rules = Rules()
    @Volatile private var last: Fix? = null
    @Volatile private var lastCheckIn = 0L
    @Volatile private var unpaired = false
    private var lastStored: Fix? = null
    private var interval = 0L
    private var battery = -1
    private var charging = false
    private var urgent = false
    private var lastNote = ""

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("WakelockTimeout")
    override fun onCreate() {
        super.onCreate()
        val note = Notify.builder(this, Notify.ONGOING).setContentTitle("Tracking this vehicle").setOngoing(true).build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            else startForeground(NOTE, note)
        } catch (e: Exception) {
            // Android 14+ refuses this at boot without "Allow all the time" location access.
            Log.e(TAG, "Could not start in the foreground", e)
            status = "Open the app and allow location access all the time"
            stopSelf()
            return
        }
        running = true
        api = Api.get(this)
        outbox = Outbox(this)
        locations = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val p = getSharedPreferences("tracker", MODE_PRIVATE)
        engine.restore(p.all.filterValues { it is String }.mapValues { it.value as String }.filterKeys { it != "rules" })
        p.getString("rules", null)?.let { rules = parseRules(it) }

        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lostandphoned:tracker").apply { acquire() }
        thread = HandlerThread("tracker").apply { start() }
        handler = Handler(thread.looper)
        handler.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        status = "Stopped"
        if (::thread.isInitialized) {
            try {
                locations.removeUpdates(this)
            } catch (e: Exception) {
                Log.w(TAG, "removeUpdates", e)
            }
            handler.removeCallbacksAndMessages(null)
            thread.quitSafely()
        }
        net.shutdown()
        wake?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private val tick = object : Runnable {
        override fun run() {
            try {
                readPower()
                listen(wantedInterval())
                send()
                refreshNote()
            } catch (e: Exception) {
                Log.e(TAG, "tick", e)
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    // ---- readings ----

    private fun wantedInterval() = when {
        engine.wantsFast -> FAST_MS
        charging -> PARKED_PLUGGED_MS
        else -> PARKED_BATTERY_MS
    }

    private fun listen(want: Long) {
        if (want == interval) return
        if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            status = "Location permission is missing"
            return
        }
        locations.removeUpdates(this)
        val have = locations.allProviders
        if (LocationManager.GPS_PROVIDER in have) {
            locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, want, 0f, this, thread.looper)
        }
        // A rough position from masts and Wi-Fi beats none, such as in an underground car park.
        if (LocationManager.NETWORK_PROVIDER in have) {
            locations.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 60_000, 0f, this, thread.looper)
        }
        interval = want
    }

    override fun onLocationChanged(l: Location) {
        val gps = l.provider == LocationManager.GPS_PROVIDER
        val now = System.currentTimeMillis()
        // Some old GPS chips report dates about 20 years out, so check against the phone's clock.
        val t = if (abs(now - l.time) < 10 * 60_000) l.time else now
        val fix = Fix(
            t, l.latitude, l.longitude,
            if (l.hasAccuracy()) l.accuracy else 100f,
            if (gps && l.hasSpeed()) l.speed else -1f,
            if (l.hasBearing()) l.bearing else 0f,
            gps
        )
        val prev = last
        if (!gps && prev != null && prev.gps && now - prev.t < 3 * 60_000) return

        last = fix
        lastFixAt = now
        val wasMoving = engine.moving
        val alerts = engine.onFix(fix, rules)
        alerts.forEach(::queueAlert)

        val changed = engine.moving != wasMoving
        if (gps && fix.acc <= 50f && (engine.moving || changed)) {
            val s = lastStored
            if (changed || s == null || distanceM(s.lat, s.lng, fix.lat, fix.lng) > 12) {
                lastStored = fix
                outbox.add("points", JSONObject().put("t", fix.t)
                    .put("a", round(fix.lat, 1e6)).put("o", round(fix.lng, 1e6))
                    .put("s", round(maxOf(0f, fix.speed).toDouble(), 10.0)))
            }
        }
        if (changed || alerts.isNotEmpty()) {
            saveEngine()
            urgent = true
            send()
        }
        listen(wantedInterval())
    }

    // These have default bodies only from Android 11, so older phones crash without them.
    @Deprecated("Required on old Android versions")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun readPower() {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        battery = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale
        charging = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val alerts = engine.onPower(System.currentTimeMillis(), battery, charging, rules)
        if (alerts.isNotEmpty()) {
            alerts.forEach(::queueAlert)
            urgent = true
        }
        saveEngine()
    }

    private fun queueAlert(a: Alert) {
        val j = JSONObject().put("type", a.type).put("text", a.text).put("t", a.t)
        if (a.lat != null && a.lng != null) j.put("a", round(a.lat, 1e6)).put("o", round(a.lng, 1e6))
        outbox.add("alerts", j)
    }

    private var saved: Map<String, String> = emptyMap()
    private fun saveEngine() {
        val m = engine.save()
        if (m == saved) return
        saved = m
        val p = getSharedPreferences("tracker", MODE_PRIVATE)
        val e = p.edit()
        for (k in p.all.keys) if (k != "rules" && k !in m) e.remove(k)
        for ((k, v) in m) e.putString(k, v)
        e.apply()
    }

    // ---- sending ----

    private fun send() {
        if (unpaired) return
        val now = SystemClock.elapsedRealtime()
        queued = outbox.size()
        if (!urgent && queued == 0 && lastCheckIn != 0L && now - lastCheckIn < CHECK_IN_MS) return
        if (!sending.compareAndSet(false, true)) return
        val live = liveJson()
        urgent = false
        try {
            net.execute {
                try {
                    upload(live)
                    status = "Working"
                } catch (e: ApiError) {
                    Log.w(TAG, "Server: ${e.code} ${e.message}")
                    if (e.code == 401) unpaired = true
                    status = e.message ?: "Server error"
                } catch (e: Exception) {
                    Log.w(TAG, "send: ${e.message}")
                    status = "No connection. Saving readings to send later."
                } finally {
                    sending.set(false)
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            sending.set(false)
        }
    }

    private fun liveJson(): JSONObject {
        val j = JSONObject()
            .put("moving", engine.moving).put("since", engine.stateSince)
            .put("batt", battery).put("chg", charging)
            .put("gpsOn", locations.isProviderEnabled(LocationManager.GPS_PROVIDER))
        last?.let {
            j.put("a", round(it.lat, 1e6)).put("o", round(it.lng, 1e6)).put("acc", it.acc.toInt())
                .put("s", round(maxOf(0f, it.speed).toDouble(), 10.0)).put("b", it.bearing.toInt()).put("t", it.t)
        }
        return j
    }

    private fun upload(live: JSONObject) {
        while (true) {
            val batch = outbox.next()
            val body = JSONObject().put("live", live)
            if (batch != null) body.put("points", batch.points).put("alerts", batch.alerts)
            val reply = try {
                api.post("report", body)
            } catch (e: ApiError) {
                // The server will never accept this batch, so don't let it block the queue forever.
                if (e.code == 400 && batch != null) outbox.done(batch)
                throw e
            }
            batch?.let { outbox.done(it) }
            lastCheckIn = SystemClock.elapsedRealtime()
            lastSent = System.currentTimeMillis()
            queued = outbox.size()
            val raw = reply.getJSONObject("config").toString()
            rules = parseRules(raw)
            getSharedPreferences("tracker", MODE_PRIVATE).edit().putString("rules", raw).apply()
            api.name = reply.optString("name", api.name)
            if (queued == 0) return
        }
    }

    // ---- bits ----

    private fun refreshNote() {
        val text = when {
            unpaired -> "Unpaired. Get a new code from your main phone."
            engine.moving -> "Moving"
            last == null -> "Waiting for GPS"
            else -> "Parked"
        } + if (queued > 0) ", $queued waiting to send" else ""
        if (text == lastNote) return
        lastNote = text
        val n = Notify.builder(this, Notify.ONGOING).setContentTitle("Tracking this vehicle")
            .setContentText(text).setOngoing(true).build()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTE, n)
    }

    private fun round(v: Double, by: Double) = Math.round(v * by) / by
}

fun parseRules(raw: String): Rules {
    val d = Rules()
    if (raw.isBlank() || raw.trim() == "null") return d
    return try {
        val j = JSONObject(raw)
        val zones = ArrayList<Zone>()
        j.optJSONObject("zones")?.let { zs ->
            for (id in zs.keys()) {
                val z = zs.optJSONObject(id) ?: continue
                if (!z.has("a") || !z.has("o")) continue
                zones += Zone(id, z.optString("name", "zone"), z.getDouble("a"), z.getDouble("o"),
                    z.optDouble("r", 200.0), z.optBoolean("exit", true), z.optBoolean("enter", false))
            }
        }
        val auto = j.optBoolean("guardAuto", false)
        Rules(
            zones = zones,
            guard = j.optBoolean("guard", d.guard),
            guardFrom = if (auto) minutes(j.optString("guardFrom")) else -1,
            guardTo = if (auto) minutes(j.optString("guardTo")) else -1,
            speedLimitMph = j.optInt("speedLimit", d.speedLimitMph),
            lowBattery = j.optInt("lowBattery", d.lowBattery),
            powerAlert = j.optBoolean("powerAlert", d.powerAlert),
        )
    } catch (e: Exception) {
        Log.w("LP-Tracker", "Bad settings", e)
        d
    }
}

private fun minutes(hhmm: String): Int {
    val p = hhmm.split(":")
    val h = p.getOrNull(0)?.toIntOrNull() ?: return -1
    val m = p.getOrNull(1)?.toIntOrNull() ?: return -1
    return h * 60 + m
}

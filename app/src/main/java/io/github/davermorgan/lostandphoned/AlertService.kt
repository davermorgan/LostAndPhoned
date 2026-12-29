package io.github.davermorgan.lostandphoned

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import kotlin.concurrent.thread

/** Runs on your own phone. Keeps a connection open to Firebase and shows alerts as they arrive. */
class AlertService : Service() {

    companion object {
        private const val TAG = "LP-Alerts"
        private const val NOTE = 2
        private const val OFFLINE_NOTE = 3
        private const val CHECK_MS = 5 * 60_000L
        private const val DAY = 24 * 3600_000L
        const val ACTION_CHECK = "check"

        fun start(c: Context) {
            try {
                startServiceCompat(c, Intent(c, AlertService::class.java).setAction(ACTION_CHECK))
            } catch (e: Exception) {
                Log.w(TAG, "Could not start", e)
            }
        }

        /** A nudge every 15 minutes, in case Android has frozen the connection. */
        fun schedule(c: Context) {
            val pi = PendingIntent.getBroadcast(
                c, 0, Intent(c, WakeReceiver::class.java).setAction(ACTION_CHECK),
                PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
            )
            val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val at = SystemClock.elapsedRealtime() + 15 * 60_000
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            else am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        }
    }

    @Volatile private var alive = true
    @Volatile private var conn: HttpURLConnection? = null
    @Volatile private var lastByte = 0L
    @Volatile private var lastCheck = 0L
    private val lock = Object()
    private lateinit var cloud: Cloud
    private val prefs by lazy { getSharedPreferences("alerts", MODE_PRIVATE) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val n = Notify.builder(this, Notify.ONGOING).setContentTitle("Watching your vehicle").setOngoing(true).build()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTE, n)
        } catch (e: Exception) {
            Log.e(TAG, "Could not start in the foreground", e)
            alive = false
            stopSelf()
            return
        }
        cloud = Cloud.get(this)
        thread(name = "alerts") { loop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!alive) return START_NOT_STICKY
        schedule(this)
        // Hold the phone awake briefly so a dead connection can be spotted and rebuilt.
        (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lostandphoned:check").acquire(20_000)
        thread {
            if (lastByte != 0L && SystemClock.elapsedRealtime() - lastByte > 80_000) conn?.disconnect()
            synchronized(lock) { lock.notifyAll() }
            checkOffline()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        alive = false
        synchronized(lock) { lock.notifyAll() }
        thread { conn?.disconnect() }
        super.onDestroy()
    }

    private fun loop() {
        var wait = 2_000L
        while (alive) {
            val began = SystemClock.elapsedRealtime()
            try {
                val from = Uri.encode("\"${System.currentTimeMillis() - 2 * DAY}\"")
                cloud.stream("alerts", "orderBy=${Uri.encode("\"\$key\"")}&startAt=$from", {
                    conn = it
                    lastByte = SystemClock.elapsedRealtime()
                }) { event, data ->
                    lastByte = SystemClock.elapsedRealtime()
                    if (event == "put" || event == "patch") receive(data)
                    if (lastByte - lastCheck > CHECK_MS) checkOffline()
                }
            } catch (e: Exception) {
                Log.i(TAG, "Stream ended: ${e.message}")
            }
            if (SystemClock.elapsedRealtime() - began > 60_000) wait = 2_000
            if (alive) synchronized(lock) { lock.wait(wait) }
            wait = (wait * 2).coerceAtMost(5 * 60_000)
        }
    }

    private fun receive(raw: String) {
        val msg = JSONObject(raw)
        val path = msg.getString("path").trim('/')
        val found = LinkedHashMap<String, JSONObject>()
        val data = msg.optJSONObject("data")
        if (path.isEmpty()) data?.keys()?.forEach { k -> data.optJSONObject(k)?.let { found[k] = it } }
        else if (!path.contains('/') && data != null) found[path] = data

        val first = !prefs.contains("seen")
        val seen = HashSet(prefs.getStringSet("seen", emptySet())!!)
        for (k in found.keys.sorted()) {
            if (!seen.add(k)) continue
            val a = found[k]!!
            // The first connection only catches up: old alerts are in the app's list.
            if (!first) Notify.alert(this, k.hashCode(), a.optString("text", "Vehicle alert"), detail(a), a.optLong("t"))
        }
        val cutoff = System.currentTimeMillis() - 4 * DAY
        seen.retainAll { (it.substringBefore('-').toLongOrNull() ?: 0) > cutoff }
        prefs.edit().putStringSet("seen", seen).apply()
    }

    private fun detail(a: JSONObject) = when (a.optString("type")) {
        "move" -> "Movement guard is on. Tap to see where it is."
        "power" -> "The charger may have been unplugged, or the vehicle battery is flat."
        else -> "Tap to see it on the map."
    }

    @Synchronized
    private fun checkOffline() {
        lastCheck = SystemClock.elapsedRealtime()
        try {
            val seen = cloud.read("live/seen").trim().toLongOrNull() ?: return
            val limit = cloud.read("config/offlineMins").trim().toIntOrNull() ?: 20
            if (limit <= 0) return
            val quiet = System.currentTimeMillis() - seen
            val told = prefs.getBoolean("offline", false)
            if (quiet > limit * 60_000L && !told) {
                prefs.edit().putBoolean("offline", true).apply()
                Notify.alert(this, OFFLINE_NOTE, "Tracker has gone quiet",
                    "Nothing heard for ${quiet / 60_000} minutes. It may have no signal, or be switched off.", seen)
            } else if (quiet <= limit * 60_000L && told) {
                prefs.edit().putBoolean("offline", false).apply()
                Notify.alert(this, OFFLINE_NOTE, "Tracker is back", "It's reporting again.", System.currentTimeMillis())
            }
        } catch (e: Exception) {
            // This phone may be the one that's offline, so say nothing about the tracker.
            Log.i(TAG, "Offline check skipped: ${e.message}")
        }
    }
}

/** Restarts whichever job this phone does after a reboot, an app update, or the regular nudge. */
class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (!Cloud.get(c).signedIn) return
        when (Role.get(c)) {
            Role.TRACKER -> if (Role.trackingOn(c)) try {
                startServiceCompat(c, Intent(c, TrackerService::class.java))
            } catch (e: Exception) {
                Log.w("LP-Wake", "Could not start tracker", e)
            }
            Role.VIEWER -> {
                AlertService.schedule(c)
                AlertService.start(c)
            }
        }
    }
}

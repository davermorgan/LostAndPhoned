package io.github.davermorgan.lostandphoned

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import kotlin.concurrent.thread

/** Runs on a main phone. Keeps a line open to the server and shows alerts as they arrive. */
class AlertService : Service() {

    companion object {
        private const val TAG = "LP-Alerts"
        private const val NOTE = 2
        private const val GONE_NOTE = 3
        private const val NUDGE_MS = 10 * 60_000L
        const val ACTION_CHECK = "check"

        fun start(c: Context) {
            try {
                startServiceCompat(c, Intent(c, AlertService::class.java).setAction(ACTION_CHECK))
            } catch (e: Exception) {
                Log.w(TAG, "Could not start", e)
            }
        }

        /** A regular nudge, in case the network has silently dropped the line. */
        fun schedule(c: Context) {
            val pi = PendingIntent.getBroadcast(
                c, 0, Intent(c, WakeReceiver::class.java).setAction(ACTION_CHECK),
                PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
            )
            val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val at = SystemClock.elapsedRealtime() + NUDGE_MS
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            else am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        }
    }

    @Volatile private var alive = true
    @Volatile private var line: LiveSocket? = null
    private val lock = Object()
    private lateinit var api: Api
    private val prefs by lazy { getSharedPreferences("alerts", MODE_PRIVATE) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val n = Notify.builder(this, Notify.ONGOING).setContentTitle("Watching your garage").setOngoing(true).build()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTE, n)
        } catch (e: Exception) {
            Log.e(TAG, "Could not start in the foreground", e)
            alive = false
            stopSelf()
            return
        }
        api = Api.get(this)
        thread(name = "alerts") { loop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!alive) return START_NOT_STICKY
        schedule(this)
        // Hold the phone awake briefly, so a dead line can be spotted and rebuilt.
        (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lostandphoned:check").acquire(25_000)
        thread(name = "nudge") {
            val l = line
            if (l == null) synchronized(lock) { lock.notifyAll() }
            else {
                val asked = System.nanoTime()
                try {
                    l.ping()
                    Thread.sleep(8_000)
                } catch (e: Exception) {
                    Log.i(TAG, "Line is down: ${e.message}")
                }
                if (l.heardAt - asked < 0) l.close()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        alive = false
        synchronized(lock) { lock.notifyAll() }
        line?.let { l -> thread { l.close() } }
        super.onDestroy()
    }

    private fun loop() {
        var wait = 2_000L
        while (alive) {
            val began = SystemClock.elapsedRealtime()
            val l = LiveSocket(api.server, "/v1/ws", api.token)
            try {
                l.open()
                line = l
                if (!alive) l.close()
                // The line is open first, so nothing can slip between catching up and listening.
                catchUp()
                l.listen { receive(it) }
            } catch (e: LiveSocket.Refused) {
                if (e.code == 401) gone()
            } catch (e: ApiError) {
                if (e.code == 401) gone()
            } catch (e: Exception) {
                Log.i(TAG, "Line ended: ${e.message}")
            } finally {
                line = null
                l.close()
            }
            if (SystemClock.elapsedRealtime() - began > 60_000) wait = 2_000
            if (alive) synchronized(lock) { lock.wait(wait) }
            wait = (wait * 2).coerceAtMost(5 * 60_000)
        }
    }

    private fun catchUp() {
        // The first time, just note where the list ends: old alerts are in the app.
        if (!prefs.contains("last")) {
            prefs.edit().putLong("last", api.get("alerts").getLong("last")).apply()
            return
        }
        while (true) {
            val list = api.get("alerts?after=${prefs.getLong("last", 0)}").getJSONArray("alerts")
            for (i in 0 until list.length()) show(list.getJSONObject(i))
            if (list.length() < 100) return
        }
    }

    private fun receive(raw: String) {
        val m = JSONObject(raw)
        when (m.optString("k")) {
            "alert" -> show(m.getJSONObject("a"))
            "gone" -> gone()
        }
    }

    private fun show(a: JSONObject) {
        val id = a.getLong("id")
        if (id <= prefs.getLong("last", 0)) return
        prefs.edit().putLong("last", id).apply()
        if (a.optBoolean("notify", true)) {
            Notify.alert(this, 100 + (id % 100_000).toInt(), a.optString("vehicle", "Vehicle"), a.optString("text"), a.optLong("t"))
        }
    }

    private fun gone() {
        if (!alive) return
        alive = false
        Notify.alert(this, GONE_NOTE, "This phone has left the garage", "You won't get any more alerts here. Join again with a new code.", System.currentTimeMillis())
        api.leave()
        stopSelf()
    }
}

/** Restarts this phone's job after a reboot, an app update, or the regular nudge. */
class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val api = Api.get(c)
        when (api.role) {
            Api.TRACKER -> if (api.tracking) try {
                startServiceCompat(c, Intent(c, TrackerService::class.java))
            } catch (e: Exception) {
                Log.w("LP-Wake", "Could not start tracker", e)
            }
            Api.VIEWER -> AlertService.start(c)
        }
    }
}

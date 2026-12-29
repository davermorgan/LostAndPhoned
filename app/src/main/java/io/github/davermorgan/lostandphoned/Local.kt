package io.github.davermorgan.lostandphoned

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import org.json.JSONObject

/** Which job this phone does. */
object Role {
    const val NONE = ""
    const val TRACKER = "tracker"
    const val VIEWER = "viewer"

    fun get(c: Context): String = prefs(c).getString("role", NONE)!!
    fun set(c: Context, role: String) = prefs(c).edit().putString("role", role).apply()
    fun trackingOn(c: Context) = prefs(c).getBoolean("tracking", false)
    fun setTracking(c: Context, on: Boolean) = prefs(c).edit().putBoolean("tracking", on).apply()

    private fun prefs(c: Context) = c.getSharedPreferences("app", Context.MODE_PRIVATE)
}

/** Readings waiting to be sent, kept on disk so a dead spot or reboot loses nothing. */
class Outbox(c: Context) : SQLiteOpenHelper(c, "outbox.db", null, 1) {
    class Batch(val lastId: Long, val values: JSONObject)

    override fun onCreate(db: SQLiteDatabase) =
        db.execSQL("CREATE TABLE q (id INTEGER PRIMARY KEY AUTOINCREMENT, path TEXT NOT NULL, json TEXT NOT NULL)")

    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) {}

    fun add(path: String, json: JSONObject) {
        val db = writableDatabase
        val id = db.insert("q", null, ContentValues().apply {
            put("path", path)
            put("json", json.toString())
        })
        // About three weeks of driving for an hour a day. Alerts are never dropped.
        if (id % 500 == 0L) db.delete("q", "id < ? AND path LIKE 'points/%'", arrayOf((id - 50_000).toString()))
    }

    fun size(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM q", null).use { it.moveToFirst(); it.getInt(0) }

    fun next(limit: Int = 200): Batch? {
        val values = JSONObject()
        var last = -1L
        readableDatabase.rawQuery("SELECT id, path, json FROM q ORDER BY id LIMIT $limit", null).use {
            while (it.moveToNext()) {
                last = it.getLong(0)
                values.put(it.getString(1), JSONObject(it.getString(2)))
            }
        }
        return if (last < 0) null else Batch(last, values)
    }

    fun done(b: Batch) {
        writableDatabase.delete("q", "id <= ?", arrayOf(b.lastId.toString()))
    }

    fun clear() {
        writableDatabase.delete("q", null, null)
    }
}

object Notify {
    const val ONGOING = "ongoing"
    const val ALERTS = "alerts"

    fun channels(c: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(ONGOING, "Running in the background", NotificationManager.IMPORTANCE_MIN))
        nm.createNotificationChannel(NotificationChannel(ALERTS, "Vehicle alerts", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
        })
    }

    @Suppress("DEPRECATION")
    fun builder(c: Context, channel: String): Notification.Builder {
        channels(c)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, channel) else Notification.Builder(c)
        val open = PendingIntent.getActivity(
            c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        )
        b.setSmallIcon(R.drawable.ic_stat).setContentIntent(open).setColor(0xFFC4202E.toInt())
        if (Build.VERSION.SDK_INT < 26) {
            if (channel == ALERTS) b.setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL)
            else b.setPriority(Notification.PRIORITY_MIN)
        }
        return b
    }

    @SuppressLint("MissingPermission")
    fun alert(c: Context, id: Int, title: String, text: String, at: Long) {
        val n = builder(c, ALERTS).setContentTitle(title).setContentText(text)
            .setWhen(at).setShowWhen(true).setAutoCancel(true)
            .setCategory(Notification.CATEGORY_ALARM)
            .setStyle(Notification.BigTextStyle().bigText(text)).build()
        (c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(id, n)
    }
}

fun startServiceCompat(c: Context, i: Intent) {
    if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
}

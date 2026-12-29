package io.github.davermorgan.lostandphoned

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One position reading. Speed is metres per second, or negative when unknown. */
data class Fix(
    val t: Long,
    val lat: Double,
    val lng: Double,
    val acc: Float,
    val speed: Float = -1f,
    val bearing: Float = 0f,
    val gps: Boolean = true,
)

data class Zone(
    val id: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    val radius: Double,
    val onExit: Boolean = true,
    val onEnter: Boolean = false,
)

data class Rules(
    val zones: List<Zone> = emptyList(),
    val guard: Boolean = false,
    /** Automatic guard window, minutes after local midnight; -1 means off. */
    val guardFrom: Int = -1,
    val guardTo: Int = -1,
    val speedLimitMph: Int = 0,
    val lowBattery: Int = 20,
    val powerAlert: Boolean = true,
    val keepDays: Int = 60,
) {
    fun guardedAt(minuteOfDay: Int): Boolean {
        if (guard) return true
        if (guardFrom < 0 || guardTo < 0 || guardFrom == guardTo) return false
        return if (guardFrom < guardTo) minuteOfDay in guardFrom until guardTo
        else minuteOfDay >= guardFrom || minuteOfDay < guardTo
    }
}

data class Alert(val type: String, val text: String, val t: Long, val lat: Double?, val lng: Double?)

fun distanceM(aLat: Double, aLng: Double, bLat: Double, bLng: Double): Double {
    val rad = Math.PI / 180
    val dLat = (bLat - aLat) * rad
    val dLng = (bLng - aLng) * rad
    val h = sin(dLat / 2) * sin(dLat / 2) +
        cos(aLat * rad) * cos(bLat * rad) * sin(dLng / 2) * sin(dLng / 2)
    return 2 * 6_371_000.0 * asin(min(1.0, sqrt(h)))
}

/**
 * Turns position and power readings into parked/moving state and alerts.
 * It has no Android dependencies, so it can be unit tested. Nothing alerts on
 * a single reading, because GPS regularly throws out one bad position.
 */
class Engine(private val minuteOfDay: (Long) -> Int) {

    companion object {
        const val MPH = 2.23694f
        const val PARK_AFTER_MS = 4 * 60_000L
        private const val CONFIRM = 2
        private const val POWER_LOSS_MS = 60_000L
        private const val SPEED_REPEAT_MS = 5 * 60_000L
    }

    var moving = false; private set
    var stateSince = 0L; private set
    /** True when the next readings should arrive quickly, to confirm or follow movement. */
    val wantsFast get() = moving || moveEvidence > 0 || zoneEvidence.isNotEmpty()

    private var anchorLat = Double.NaN
    private var anchorLng = Double.NaN
    private var moveEvidence = 0
    private var stillLat = 0.0
    private var stillLng = 0.0
    private var stillSince = 0L

    private val inside = HashMap<String, Boolean>()
    private val zoneEvidence = HashMap<String, Int>()

    private var overCount = 0
    private var speeding = false
    private var lastSpeedAlert = 0L

    private var batteryLow = false
    private var wasCharging = false
    private var unpluggedAt = 0L
    private var lastFix: Fix? = null

    fun onFix(f: Fix, rules: Rules): List<Alert> {
        val out = ArrayList<Alert>()
        if (f.gps && f.acc <= 50f) {
            motion(f, rules, out)
            speed(f, rules, out)
        }
        if (f.acc <= 100f) {
            zones(f, rules, out)
            lastFix = f
        }
        return out
    }

    private fun motion(f: Fix, rules: Rules, out: MutableList<Alert>) {
        if (anchorLat.isNaN()) {
            park(f)
            return
        }
        if (!moving) {
            val d = distanceM(anchorLat, anchorLng, f.lat, f.lng)
            val moved = d > max(100.0, 3.0 * f.acc) || (f.speed >= 3f && d > 25)
            moveEvidence = if (moved) moveEvidence + 1 else 0
            if (moveEvidence >= CONFIRM) {
                moving = true
                stateSince = f.t
                moveEvidence = 0
                still(f)
                if (rules.guardedAt(minuteOfDay(f.t))) {
                    out += Alert("move", "Your vehicle is moving", f.t, f.lat, f.lng)
                }
            }
        } else {
            val d = distanceM(stillLat, stillLng, f.lat, f.lng)
            if (d > 40 || f.speed > 2f) still(f)
            else if (f.t - stillSince >= PARK_AFTER_MS) park(f)
        }
    }

    private fun park(f: Fix) {
        moving = false
        moveEvidence = 0
        stateSince = f.t
        anchorLat = f.lat
        anchorLng = f.lng
    }

    private fun still(f: Fix) {
        stillLat = f.lat
        stillLng = f.lng
        stillSince = f.t
    }

    private fun zones(f: Fix, rules: Rules, out: MutableList<Alert>) {
        val live = HashSet<String>()
        for (z in rules.zones) {
            // Moving or resizing a zone starts it afresh rather than raising an alert.
            val key = "${z.id}|${z.lat}|${z.lng}|${z.radius}"
            live += key
            val d = distanceM(z.lat, z.lng, f.lat, f.lng)
            val now = when {
                d + f.acc <= z.radius -> true
                d - f.acc >= z.radius -> false
                else -> null // too close to the edge to be sure
            }
            val was = inside[key]
            if (was == null) {
                inside[key] = now ?: (d <= z.radius)
                continue
            }
            if (now == null) continue
            if (now == was) {
                zoneEvidence.remove(key)
                continue
            }
            val n = (zoneEvidence[key] ?: 0) + 1
            if (n < CONFIRM) {
                zoneEvidence[key] = n
                continue
            }
            zoneEvidence.remove(key)
            inside[key] = now
            if (now && z.onEnter) out += Alert("enter", "Arrived at ${z.name}", f.t, f.lat, f.lng)
            if (!now && z.onExit) out += Alert("exit", "Left ${z.name}", f.t, f.lat, f.lng)
        }
        inside.keys.retainAll(live)
        zoneEvidence.keys.retainAll(live)
    }

    private fun speed(f: Fix, rules: Rules, out: MutableList<Alert>) {
        if (rules.speedLimitMph <= 0 || f.speed < 0) {
            overCount = 0
            speeding = false
            return
        }
        val mph = f.speed * MPH
        if (mph > rules.speedLimitMph) {
            overCount++
            if (overCount >= CONFIRM && !speeding) {
                speeding = true
                if (f.t - lastSpeedAlert >= SPEED_REPEAT_MS) {
                    lastSpeedAlert = f.t
                    out += Alert("speed", "Doing ${mph.toInt()} mph (limit ${rules.speedLimitMph})", f.t, f.lat, f.lng)
                }
            }
        } else {
            overCount = 0
            if (mph < rules.speedLimitMph - 5) speeding = false
        }
    }

    fun onPower(t: Long, percent: Int, charging: Boolean, rules: Rules): List<Alert> {
        val out = ArrayList<Alert>()
        val at = lastFix
        if (charging) {
            wasCharging = true
            unpluggedAt = 0
        } else if (wasCharging) {
            // Starting the engine can drop the supply for a moment, so wait it out.
            if (unpluggedAt == 0L) unpluggedAt = t
            else if (t - unpluggedAt >= POWER_LOSS_MS) {
                wasCharging = false
                unpluggedAt = 0
                if (rules.powerAlert) out += Alert("power", "Tracker lost power, running on battery ($percent%)", t, at?.lat, at?.lng)
            }
        }
        if (!charging && percent in 0..rules.lowBattery && rules.lowBattery > 0) {
            if (!batteryLow) {
                batteryLow = true
                out += Alert("battery", "Tracker battery is at $percent%", t, at?.lat, at?.lng)
            }
        } else if (charging && percent > rules.lowBattery + 5) batteryLow = false
        return out
    }

    /** State worth keeping across a restart, so a reboot can't hide a theft or repeat an alert. */
    fun save(): Map<String, String> {
        val m = HashMap<String, String>()
        m["moving"] = moving.toString()
        m["since"] = stateSince.toString()
        if (!anchorLat.isNaN()) {
            m["aLat"] = anchorLat.toString()
            m["aLng"] = anchorLng.toString()
        }
        m["sLat"] = stillLat.toString()
        m["sLng"] = stillLng.toString()
        m["sT"] = stillSince.toString()
        m["batteryLow"] = batteryLow.toString()
        m["wasCharging"] = wasCharging.toString()
        for ((k, v) in inside) m["z:$k"] = v.toString()
        return m
    }

    fun restore(m: Map<String, String>) {
        moving = m["moving"].toBoolean()
        stateSince = m["since"]?.toLongOrNull() ?: 0
        anchorLat = m["aLat"]?.toDoubleOrNull() ?: Double.NaN
        anchorLng = m["aLng"]?.toDoubleOrNull() ?: Double.NaN
        stillLat = m["sLat"]?.toDoubleOrNull() ?: 0.0
        stillLng = m["sLng"]?.toDoubleOrNull() ?: 0.0
        stillSince = m["sT"]?.toLongOrNull() ?: 0
        batteryLow = m["batteryLow"].toBoolean()
        wasCharging = m["wasCharging"].toBoolean()
        for ((k, v) in m) if (k.startsWith("z:")) inside[k.substring(2)] = v.toBoolean()
    }
}

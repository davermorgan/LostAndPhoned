package io.github.davermorgan.lostandphoned

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineTest {
    private val home = 51.5 to -0.12
    private var t = 1_000_000_000L
    private var minute = 12 * 60
    private val e = Engine { minute }

    /** A position [north] metres north of home, [after] seconds later. */
    private fun fix(north: Double, speed: Float = 0f, acc: Float = 8f, after: Int = 10): Fix {
        t += after * 1000L
        return Fix(t, home.first + north / 111_195.0, home.second, acc, speed)
    }

    private fun types(vararg fixes: Fix, rules: Rules) = fixes.flatMap { e.onFix(it, rules) }.map { it.type }
    private val guard = Rules(guard = true)
    private val zone = Rules(zones = listOf(Zone("h", "Home", 51.5, -0.12, 200.0, onExit = true, onEnter = true)))

    @Test fun distanceIsRight() = assertEquals(111_195.0, distanceM(51.0, 0.0, 52.0, 0.0), 50.0)

    @Test fun guardAlertsOnceWhenDrivenAway() {
        assertEquals(emptyList<String>(), types(fix(0.0), rules = guard))
        assertEquals(listOf("move"), types(fix(60.0, 8f), fix(140.0, 9f), fix(230.0, 9f), fix(400.0, 12f), rules = guard))
        assertTrue(e.moving)
    }

    @Test fun guardCatchesSlowTowWithoutSpeed() {
        types(fix(0.0), rules = guard)
        assertEquals(listOf("move"), types(fix(110.0, -1f), fix(125.0, -1f), rules = guard))
    }

    @Test fun singleGpsJumpIsIgnored() {
        types(fix(0.0), rules = guard)
        assertEquals(emptyList<String>(), types(fix(900.0), fix(3.0), fix(800.0, 20f), fix(1.0), rules = guard))
        assertFalse(e.moving)
    }

    @Test fun driftAndPoorFixesDoNotAlert() {
        types(fix(0.0), rules = guard)
        assertEquals(emptyList<String>(), types(fix(70.0, 0.4f, 30f), fix(75.0, 0.3f, 30f), fix(400.0, 0f, 300f), fix(420.0, 0f, 300f), rules = guard))
    }

    @Test fun noMoveAlertWhenGuardIsOff() {
        types(fix(0.0), rules = Rules())
        assertEquals(emptyList<String>(), types(fix(60.0, 8f), fix(140.0, 9f), rules = Rules()))
        assertTrue(e.moving)
    }

    @Test fun parksAfterFourMinutesButNotAtLights() {
        types(fix(0.0), fix(60.0, 8f), fix(140.0, 9f), rules = Rules())
        repeat(12) { types(fix(150.0), rules = Rules()) }
        assertTrue(e.moving)
        repeat(20) { types(fix(150.0), rules = Rules()) }
        assertFalse(e.moving)
        assertEquals(listOf("move"), types(fix(210.0, 8f), fix(300.0, 9f), rules = guard))
    }

    @Test fun zoneExitThenEnter() {
        assertEquals(emptyList<String>(), types(fix(0.0), rules = zone))
        assertEquals(listOf("exit"), types(fix(195.0), fix(260.0), fix(300.0), fix(900.0), rules = zone))
        assertEquals(listOf("enter"), types(fix(100.0), fix(50.0), fix(0.0), rules = zone))
    }

    @Test fun zoneEdgeDoesNotFlap() {
        types(fix(0.0), rules = zone)
        val out = (0 until 40).flatMap { types(fix(if (it % 2 == 0) 196.0 else 204.0), rules = zone) }
        assertEquals(emptyList<String>(), out)
    }

    @Test fun editingAZoneDoesNotAlert() {
        types(fix(0.0), rules = zone)
        val moved = Rules(zones = listOf(zone.zones[0].copy(lat = 51.6)))
        assertEquals(emptyList<String>(), types(fix(0.0), fix(0.0), fix(0.0), rules = moved))
    }

    @Test fun speedAlertsOncePerSpell() {
        val r = Rules(speedLimitMph = 70)
        types(fix(0.0), rules = r)
        val fast = 80 / Engine.MPH
        val ok = 60 / Engine.MPH
        assertEquals(emptyList<String>(), types(fix(300.0, fast), fix(600.0, ok), rules = r))
        assertEquals(listOf("speed"), types(fix(900.0, fast), fix(1300.0, fast), fix(1700.0, fast), rules = r))
        assertEquals(emptyList<String>(), types(fix(2000.0, ok), fix(2300.0, fast), fix(2600.0, fast), rules = r))
    }

    @Test fun powerLossWaitsOutEngineStart() {
        val r = Rules()
        fun p(s: Int, pct: Int, chg: Boolean) = e.onPower(s * 1000L, pct, chg, r).map { it.type }
        assertEquals(emptyList<String>(), p(1, 90, true) + p(20, 90, false) + p(35, 90, true))
        assertEquals(listOf("power"), p(50, 90, false) + p(80, 90, false) + p(115, 90, false) + p(200, 88, false))
        assertEquals(listOf("battery"), p(900, 20, false) + p(950, 19, false))
    }

    @Test fun guardWindowCrossesMidnight() {
        val r = Rules(guardFrom = 22 * 60, guardTo = 7 * 60)
        assertTrue(r.guardedAt(23 * 60)); assertTrue(r.guardedAt(3 * 60))
        assertFalse(r.guardedAt(7 * 60)); assertFalse(r.guardedAt(12 * 60))
    }

    @Test fun movementDuringARebootIsStillCaught() {
        types(fix(0.0), rules = zone)
        val after = Engine { minute }.apply { restore(e.save()) }
        val out = listOf(fix(5000.0, 0f, 8f, 600), fix(5000.0), fix(5000.0)).flatMap { after.onFix(it, zone.copy(guard = true)) }.map { it.type }
        assertEquals(setOf("move", "exit"), out.toSet())
        assertEquals(2, out.size)
    }
}

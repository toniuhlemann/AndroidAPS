package app.aaps.fuse.core.controller

import app.aaps.fuse.core.controller.EarlySupply.MealInput
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * K1 WITH A TIME ALONE, and F08 (Codex review 01.12.2026).
 *
 * An absorption time ALONE (no carbs) also makes an account "from an input": `MealCourse.byInput` is
 * "carbs known OR stretch != 1". Then K1 measures the observation against the scale times the stretched curve. Only
 * "no time" and exactly 120 min (stretch 1) stay on the old path. The meal dialog offers the time in half hours, so
 * 90, 150 and 180 min switch the path and 120 min does not.
 *
 * This test PINS the behavior of the K1 commit; it does not judge it and it changes nothing. A change of this edge
 * (F08) must make the test fail on purpose. Made-up values: curve corners 1/2/3/4 U (end 4 U), time-of-day scale 1.5
 * or 0.75, observation at minute 46.
 */
class K1ZeitangabeTest {

    private val t0 = 1_700_000_000_000L
    private val wirkung: (Double) -> Double = { t -> EarlySupply.orefActionFraction(t, 45.0, 540.0) }
    private val alle = EarlySupply.Switches(true, true, true, true)
    private val grund = requireNotNull(EarlySupply.Settings.of(1.0, 0.5, 20.0, 0.5, 1.5, 3.0, 10))
    private val alter = 46.0

    private fun konto(eingabe: MealInput, tageszeit: Double): Pair<ExpectationAccount.State, ExpectationAccount.Curve> {
        val werte = requireNotNull(ExpectationAccount.Curve.ausEckwerten(1.0, 2.0, 3.0, 4.0)).values()
        val params = requireNotNull(ExpectationAccount.Params.of(werte, 120, 75.0, 0, 0.3))
        val kurve = requireNotNull(ExpectationAccount.Curve.of(werte))
        val s = ExpectationAccount.armEarly(
            authId = t0, windowEndTs = t0 + 300 * 60_000L, params = params, settings = grund.forMeal(tageszeit, eingabe, kurve),
            switches = alle, startStable = true, nowTs = t0, bgMgdl = 100.0, isfMgdlPerU = 50.0, unitAction = wirkung,
        )
        return s to kurve
    }

    /** One cycle at [alter] with the observation already counted; the first portion is done. */
    private fun schritt(s0: ExpectationAccount.State, observedU: Double): ExpectationAccount.Evaluation {
        val now = t0 + (alter * 60_000).toLong()
        val s = s0.copy(initialDone = true, disturbanceU = observedU, disturbanceValid = true, lastObsTs = now, lastBgMgdl = 100.0)
        val early = ExpectationAccount.EarlyInputs(iobU = 0.0, freeIobU = 0.0, existingActionU = { 0.0 }, unitAction = wirkung)
        return ExpectationAccount.step(
            s,
            ExpectationAccount.Inputs(
                nowTs = now, ageMin = alter, bgMgdl = 100.0, targetMgdl = 100.0, isfMgdlPerU = 50.0, iobTotalU = 0.0,
                activityUPerMin = 0.0, paused = false, stableNow = true, early = early,
            ),
        ).second
    }

    /** The observation that is [anteil] of what this account itself expects at [alter] (scale times its own curve). */
    private fun beobachtet(s: ExpectationAccount.State, anteil: Double) = anteil * s.phi0 * s.curve()!!.at(alter)

    private fun angerechnetU(e: ExpectationAccount.Evaluation, kurve: ExpectationAccount.Curve) = e.early!!.guardScale * kurve.endU

    @Test
    fun `a time alone switches to the input path - except no time and 120 min`() {
        for ((zeit, eingabe) in listOf(0 to false, 120 to false, 90 to true, 150 to true, 180 to true)) {
            val (s, _) = konto(MealInput(0.0, zeit), tageszeit = 1.5)
            assertEquals(eingabe, s.byInput) { "time $zeit min" }
            assertEquals(1.5, s.phi0, 1e-12) { "time $zeit min: without carbs the scale stays the set one" }
        }
    }

    @Test
    fun `F08 - the same share of the own expectation is credited differently on both sides of 120 min`() {
        // 50 % of the own expectation, time-of-day scale 1.5
        val (alt, kurveAlt) = konto(MealInput(0.0, 120), tageszeit = 1.5)
        val (neu, kurveNeu) = konto(MealInput(0.0, 150), tageszeit = 1.5)
        val eAlt = schritt(alt, beobachtet(alt, 0.5))
        val eNeu = schritt(neu, beobachtet(neu, 0.5))
        // old path (120 min): observation against the curve without the scale, guard credit capped at the curve
        assertEquals(1.0, eAlt.early!!.guardScale, 1e-12)
        assertEquals(4.0, angerechnetU(eAlt, kurveAlt), 1e-9)
        assertEquals(1.125, eAlt.early!!.scaleEff, 1e-12)
        // input path (150 min) with K1: observation against scale times the stretched curve
        assertEquals(0.75, eNeu.early!!.guardScale, 1e-12)
        assertEquals(3.0, angerechnetU(eNeu, kurveNeu), 1e-9)
        assertEquals(0.75, eNeu.early!!.scaleEff, 1e-12)
    }

    @Test
    fun `F08 - with a scale under 1 the input path credits more than the old path`() {
        // the meal comes as its own expectation says (100 %), time-of-day scale 0.75
        val (alt, kurveAlt) = konto(MealInput(0.0, 120), tageszeit = 0.75)
        val (neu, kurveNeu) = konto(MealInput(0.0, 150), tageszeit = 0.75)
        val eAlt = schritt(alt, beobachtet(alt, 1.0))
        val eNeu = schritt(neu, beobachtet(neu, 1.0))
        assertEquals(0.5625, eAlt.early!!.guardScale, 1e-12) { "old path: scale times scale" }
        assertEquals(0.75, eNeu.early!!.guardScale, 1e-12) { "input path: the whole set scale" }
        assertTrue(angerechnetU(eNeu, kurveNeu) > angerechnetU(eAlt, kurveAlt))
    }

    @Test
    fun `a time alone never raises the budget above the old path`() {
        val (alt, _) = konto(MealInput(0.0, 120), tageszeit = 1.5)
        for (zeit in listOf(60, 90, 150, 180, 240, 300)) {
            val (neu, _) = konto(MealInput(0.0, zeit), tageszeit = 1.5)
            assertTrue(neu.a0U <= alt.a0U + 1e-9) { "time $zeit min: budget ${neu.a0U} above the old ${alt.a0U}" }
        }
    }
}

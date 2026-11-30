package app.aaps.fuse.core.controller

import app.aaps.fuse.core.controller.EarlySupply.MealInput
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * K1 (Codex 30.11.2026): ONE announced meal must be confirmed the same, however it is split into the standard curve and
 * the scale. The same meal of 6 U over 180 min as curve A (corners 1/2/3/4 U) times 1.5 and as curve B (2/4/6/8 U) times
 * 0.75, with the same observation. The account measures the observation against the announced meal (scale times curve).
 * Before the fix it measured against the curve alone: split A credited the whole meal (6.00 U), split B 3.83 U, for the
 * same observation. Made-up values.
 */
class ConfirmationNormalisationTest {

    private val t0 = 1_700_000_000_000L
    private val wirkung: (Double) -> Double = { t -> EarlySupply.orefActionFraction(t, 45.0, 540.0) }
    private val alle = EarlySupply.Switches(true, true, true, true)
    private val grund = requireNotNull(EarlySupply.Settings.of(1.0, 0.5, 20.0, 0.5, 1.5, 3.0, 10))
    private val alter = 46.0

    private fun konto(
        ecken: DoubleArray, eingabe: MealInput, tageszeit: Double? = null,
    ): Pair<ExpectationAccount.State, ExpectationAccount.Curve> {
        val werte = requireNotNull(ExpectationAccount.Curve.ausEckwerten(ecken[0], ecken[1], ecken[2], ecken[3])).values()
        val params = requireNotNull(ExpectationAccount.Params.of(werte, 120, 75.0, 0, 0.3))
        val kurve = requireNotNull(ExpectationAccount.Curve.of(werte))
        val settings = grund.forMeal(tageszeit, eingabe, kurve)
        val s = ExpectationAccount.armEarly(
            authId = t0, windowEndTs = t0 + 180 * 60_000L, params = params, settings = settings, switches = alle,
            startStable = true, nowTs = t0, bgMgdl = 100.0, isfMgdlPerU = 50.0, unitAction = wirkung,
        )
        return s to kurve
    }

    /** One cycle at [ageMin] with the observation [observedU] already counted; the first portion is done. */
    private fun schritt(s0: ExpectationAccount.State, ageMin: Double, observedU: Double): ExpectationAccount.Evaluation {
        val now = t0 + (ageMin * 60_000).toLong()
        val s = s0.copy(initialDone = true, disturbanceU = observedU, disturbanceValid = true, lastObsTs = now, lastBgMgdl = 100.0)
        val early = ExpectationAccount.EarlyInputs(iobU = 0.0, freeIobU = 0.0, existingActionU = { 0.0 }, unitAction = wirkung)
        return ExpectationAccount.step(
            s,
            ExpectationAccount.Inputs(
                nowTs = now, ageMin = ageMin, bgMgdl = 100.0, targetMgdl = 100.0, isfMgdlPerU = 50.0, iobTotalU = 0.0,
                activityUPerMin = 0.0, paused = false, stableNow = true, early = early,
            ),
        ).second
    }

    /** The future meal the guard credits [U]: guard scale times the curve's end value. */
    private fun angerechnet(e: ExpectationAccount.Evaluation, kurve: ExpectationAccount.Curve) = e.early!!.guardScale * kurve.endU

    private val meal = MealInput.of(carbsG = 60, icGPerU = 10.0, absorptionMin = 180)

    @Test
    fun `the same announced meal in two splits is confirmed the same`() {
        val (a, kurveA) = konto(doubleArrayOf(1.0, 2.0, 3.0, 4.0), meal)
        val (b, kurveB) = konto(doubleArrayOf(2.0, 4.0, 6.0, 8.0), meal)
        // the same meal: scale times curve end, and the same budget
        assertEquals(a.phi0 * kurveA.endU, b.phi0 * kurveB.endU, 1e-9)
        assertEquals(a.a0U, b.a0U, 1e-9)
        assertTrue(a.byInput && b.byInput)
        assertTrue(a.phi0 > 1.0 && b.phi0 < 1.0)
        // seen at minute 46: 85 % of what the announced meal makes one expect by then
        val erwartet = a.phi0 * a.curve()!!.at(alter)
        assertEquals(erwartet, b.phi0 * b.curve()!!.at(alter), 1e-9)
        val beobachtet = 0.85 * erwartet

        val evalA = schritt(a, alter, beobachtet)
        val evalB = schritt(b, alter, beobachtet)
        // both credit 85 % of the announced meal, and ask for the same insulin
        assertEquals(0.85 * a.phi0 * kurveA.endU, angerechnet(evalA, kurveA), 1e-9)
        assertEquals(angerechnet(evalA, kurveA), angerechnet(evalB, kurveB), 1e-9)
        assertEquals(evalA.early!!.scaleEff * kurveA.endU, evalB.early!!.scaleEff * kurveB.endU, 1e-9)
        assertEquals(evalA.early!!.demandU, evalB.early!!.demandU, 1e-9)

        // The old measure (the observation against the account's curve alone, without the scale) credits the two splits
        // differently - 6.00 and 3.83 U. This is the defect the account must not show again.
        val altA = EarlySupply.confirmedGuardScaleToBooked(a.phi0, alter, beobachtet, true, a.curve()!!) * kurveA.endU
        val altB = EarlySupply.confirmedGuardScaleToBooked(b.phi0, alter, beobachtet, true, b.curve()!!) * kurveB.endU
        assertEquals(a.phi0 * kurveA.endU, altA, 1e-9)
        assertEquals(0.85 * b.phi0 * b.phi0 * kurveB.endU, altB, 1e-9)
        assertTrue(abs(altA - altB) > 1.0) { "old measure: A $altA B $altB" }
        println(
            "K1-RECHENTEST;alt A=%.3f B=%.3f;konto A=%.3f B=%.3f XA=%.3f XB=%.3f".format(
                altA, altB, angerechnet(evalA, kurveA), angerechnet(evalB, kurveB), evalA.early!!.demandU, evalB.early!!.demandU,
            ),
        )
    }

    @Test
    fun `seen more than announced - both splits credit the whole meal, never more`() {
        val (a, kurveA) = konto(doubleArrayOf(1.0, 2.0, 3.0, 4.0), meal)
        val (b, kurveB) = konto(doubleArrayOf(2.0, 4.0, 6.0, 8.0), meal)
        val mehr = 1.1 * a.phi0 * a.curve()!!.at(alter)
        assertEquals(a.phi0 * kurveA.endU, angerechnet(schritt(a, alter, mehr), kurveA), 1e-9)
        assertEquals(b.phi0 * kurveB.endU, angerechnet(schritt(b, alter, mehr), kurveB), 1e-9)
        assertEquals(a.phi0, schritt(a, alter, mehr).early!!.scaleEff, 1e-12)
        assertEquals(b.phi0, schritt(b, alter, mehr).early!!.scaleEff, 1e-12)
    }

    @Test
    fun `a smaller announced meal that comes as announced is credited in full`() {
        // scale under 1: the meal is smaller than the curve. Before the fix it was credited only scale times scale.
        val (b, kurveB) = konto(doubleArrayOf(2.0, 4.0, 6.0, 8.0), meal)
        val wieAngesagt = b.phi0 * b.curve()!!.at(alter)
        val e = schritt(b, alter, wieAngesagt)
        assertEquals(b.phi0, e.early!!.guardScale, 1e-12)
        assertEquals(b.phi0, e.early!!.scaleEff, 1e-12)
    }

    @Test
    fun `an account without an input is measured as before`() {
        // a time-of-day scale over 1, so that the old and the new measure would differ
        val (a, kurveA) = konto(doubleArrayOf(1.0, 2.0, 3.0, 4.0), MealInput.NONE, tageszeit = 1.5)
        assertTrue(!a.byInput)
        assertEquals(1.5, a.phi0, 1e-12)
        val beobachtet = 0.6 * a.curve()!!.at(alter)
        val e = schritt(a, alter, beobachtet)
        assertEquals(EarlySupply.effectiveScale(a.phi0, alter, beobachtet, true, a.curve()!!), e.early!!.scaleEff, 0.0)
        assertEquals(EarlySupply.confirmedGuardScale(a.phi0, alter, beobachtet, true, a.curve()!!), e.early!!.guardScale, 0.0)
        // and the new measure would have given less here - the test can tell the two apart
        assertTrue(e.early!!.scaleEff > EarlySupply.effectiveScale(a.phi0, alter, beobachtet / a.phi0, true, a.curve()!!) + 0.1)
    }
}

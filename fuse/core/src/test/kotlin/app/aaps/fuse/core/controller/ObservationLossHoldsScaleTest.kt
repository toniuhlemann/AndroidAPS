package app.aaps.fuse.core.controller

import app.aaps.fuse.core.controller.EarlySupply.MealInput
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * F02-B (Codex 05.12.2026): THE LOSS OF THE OBSERVATION ALONE MUST NOT GIVE MORE EXPECTED MEAL.
 *
 * The account makes its scale smaller when the meal shows less than expected. Before the fix, a lost observation (a gap
 * in the readings of more than 10 min, or one unusable value) gave the full booked scale back for the rest of the meal -
 * a lost observation never comes back. Now the account holds the scale of the last valid observation.
 *
 * The loss is made by the account itself here ([ExpectationAccount.step] with real readings), not by setting the state.
 * Made-up values: curve corners 1/2/3/4 U (1 U per 30 min), scale 1.5, ISF 50, glucose 100 at the marker, no insulin
 * activity - so the observation is `(glucose - 100) / 50` U.
 */
class ObservationLossHoldsScaleTest {

    private val t0 = 1_700_000_000_000L
    private val minute = 60_000L
    private val wirkung: (Double) -> Double = { t -> EarlySupply.orefActionFraction(t, 45.0, 540.0) }
    private val alle = EarlySupply.Switches(true, true, true, true)
    private val isf = 50.0
    private val bg0 = 100.0

    /** An account booked [gebuchtUmMin] minutes after the marker; without a meal input the time-of-day scale is 1.5. */
    private fun konto(
        eingabe: MealInput = MealInput.NONE, tageszeit: Double? = 1.5, ecken: DoubleArray = doubleArrayOf(1.0, 2.0, 3.0, 4.0),
        nachschlagAnteil: Double = 0.0, bgAmMarker: Double = bg0, gebuchtUmMin: Int = 0,
    ): ExpectationAccount.State {
        val werte = requireNotNull(ExpectationAccount.Curve.ausEckwerten(ecken[0], ecken[1], ecken[2], ecken[3])).values()
        val params = requireNotNull(ExpectationAccount.Params.of(werte, 120, 75.0, 0, 0.3))
        val kurve = requireNotNull(ExpectationAccount.Curve.of(werte))
        val grund = requireNotNull(EarlySupply.Settings.of(1.0, 0.5, 20.0, 0.5, 1.5, 3.0, 10, nachschlagAnteil))
        return ExpectationAccount.armEarly(
            authId = t0, windowEndTs = t0 + 300 * minute, params = params, settings = grund.forMeal(tageszeit, eingabe, kurve),
            switches = alle, startStable = true, nowTs = t0 + gebuchtUmMin * minute, bgMgdl = bgAmMarker, isfMgdlPerU = isf,
            unitAction = wirkung,
        )
    }

    /** The reading that makes the observation [dU] (no insulin activity). */
    private fun bgFuer(dU: Double) = bg0 + dU * isf

    /** What the adaptation measures the observation against at [min]: the curve, for a meal input the announced meal. */
    private fun bezugU(s: ExpectationAccount.State, min: Double) =
        if (s.byInput) s.phi0 * s.curve()!!.at(min) else s.curve()!!.at(min)

    /** One cycle [min] minutes after the marker with the reading [bg]. */
    private fun zyklus(
        s: ExpectationAccount.State, min: Double, bg: Double, rising: Boolean = false, isfJetzt: Double = isf,
        activity: Double = 0.0,
    ): Pair<ExpectationAccount.State, ExpectationAccount.Evaluation> {
        val now = t0 + (min * minute).toLong()
        val early = ExpectationAccount.EarlyInputs(iobU = 0.0, freeIobU = 0.0, existingActionU = { 0.0 }, unitAction = wirkung)
        return ExpectationAccount.step(
            s,
            ExpectationAccount.Inputs(
                nowTs = now, ageMin = min, bgMgdl = bg, targetMgdl = bg0, isfMgdlPerU = isfJetzt, iobTotalU = 0.0,
                activityUPerMin = activity, paused = false, stableNow = true, rising = rising, early = early,
            ),
        )
    }

    /** A meal that shows the part [anteil] of what the account measures against, in cycles of 5 min up to [bisMin]. */
    private fun lauf(
        s0: ExpectationAccount.State, anteil: Double, bisMin: Int,
    ): Pair<ExpectationAccount.State, ExpectationAccount.Evaluation> {
        var s = s0
        var e: ExpectationAccount.Evaluation? = null
        for (m in 5..bisMin step 5) {
            val r = zyklus(s, m.toDouble(), bgFuer(anteil * bezugU(s0, m.toDouble())))
            s = r.first
            e = r.second
        }
        return s to requireNotNull(e)
    }

    /** The demand of the early supply for [scale] at [min], with no insulin on board - as the cycles here ask for it. */
    private fun bedarf(kurve: ExpectationAccount.Curve, min: Double, scale: Double) =
        EarlySupply.demandU(kurve, 120, min, scale, 0.0, 0.0, { 0.0 }, wirkung)

    @Test
    fun `a gap in the readings loses the observation - the scale stays where the last valid observation left it`() {
        val s0 = konto()
        assertEquals(1.5, s0.phi0, 1e-12)
        val (vor, eVor) = lauf(s0, anteil = 0.6, bisMin = 40)
        assertTrue(vor.disturbanceValid)
        assertEquals(0L, vor.obsValidUntilTs) { "nothing is noted while the observation is valid" }
        assertEquals(0.9, eVor.early!!.scaleEff, 1e-12) { "60 % of the curve showed: 1.5 x 0.6" }

        // 15 minutes without a reading - more than the account bridges
        val (nach, eNach) = zyklus(vor, 55.0, bgFuer(3.0))
        assertFalse(nach.disturbanceValid)
        assertEquals(t0 + 40 * minute, nach.obsValidUntilTs) { "the time of the last valid observation" }
        assertEquals(t0 + 55 * minute, nach.lastObsTs) { "the observation time itself moves on, as before" }
        assertEquals(vor.disturbanceU, nach.disturbanceU, 0.0)
        assertEquals(eVor.early!!.scaleEff, eNach.early!!.scaleEff, 0.0) { "held - not the full booked 1.5" }
        // confirmed at +30 before the loss: the account is not frozen and goes on giving portions - the scale decides
        assertFalse(nach.frozen)
        assertTrue(eNach.restEffU > 0.0)
        // the demand is the one of the held scale: 60 % of what the full booked scale asks for (the defect before)
        val kurve = s0.curve()!!
        assertEquals(bedarf(kurve, 55.0, eVor.early!!.scaleEff), eNach.early!!.demandU, 0.0)
        assertEquals(0.6 * bedarf(kurve, 55.0, s0.phi0), eNach.early!!.demandU, 1e-9)
        assertTrue(eNach.early!!.demandU < bedarf(kurve, 55.0, s0.phi0))

        // it stays so for the rest of the meal, whatever the readings do
        var s = nach
        for (m in 60..110 step 5) {
            val (weiter, e) = zyklus(s, m.toDouble(), bgFuer(3.0 + m / 10.0))
            assertFalse(weiter.disturbanceValid) { "minute $m" }
            assertEquals(eVor.early!!.scaleEff, e.early!!.scaleEff, 0.0) { "minute $m" }
            assertEquals(t0 + 40 * minute, weiter.obsValidUntilTs) { "minute $m" }
            assertEquals(vor.disturbanceU, weiter.disturbanceU, 0.0) { "minute $m" }
            s = weiter
        }
    }

    @Test
    fun `an unusable reading loses the observation the same way`() {
        val faelle = listOf("no reading", "no ISF", "no insulin activity")
        for (name in faelle) {
            val (vor, eVor) = lauf(konto(), 0.6, 40)
            val (nach, eNach) = when (name) {
                "no reading" -> zyklus(vor, 45.0, Double.NaN)
                "no ISF" -> zyklus(vor, 45.0, bgFuer(1.0), isfJetzt = 0.0)
                else -> zyklus(vor, 45.0, bgFuer(1.0), activity = Double.NaN)
            }
            assertFalse(nach.disturbanceValid) { name }
            assertEquals(t0 + 40 * minute, nach.obsValidUntilTs) { name }
            assertEquals(eVor.early!!.scaleEff, eNach.early!!.scaleEff, 0.0) { name }
            // the readings are fine again: a lost observation does not come back, and the scale stays held
            val (spaeter, eSpaeter) = zyklus(nach, 50.0, bgFuer(1.2))
            assertFalse(spaeter.disturbanceValid) { name }
            assertEquals(t0 + 40 * minute, spaeter.obsValidUntilTs) { name }
            assertEquals(eVor.early!!.scaleEff, eSpaeter.early!!.scaleEff, 0.0) { name }
        }
    }

    @Test
    fun `lost before the adaptation begins - the booked scale and the check at +30, as before`() {
        val (vor, _) = lauf(konto(), 0.6, 10)
        val (nach, e25) = zyklus(vor, 25.0, bgFuer(0.5))
        assertFalse(nach.disturbanceValid)
        assertEquals(t0 + 10 * minute, nach.obsValidUntilTs)
        assertEquals(1.5, e25.early!!.scaleEff, 0.0) { "before minute 20 nothing was adapted - there is nothing to hold" }
        val (mit30, e30) = zyklus(nach, 30.0, bgFuer(0.6))
        assertTrue(mit30.frozen) { "not confirmed at +30: the rest is frozen" }
        assertEquals(0.0, e30.restEffU, 0.0)
        assertEquals("FROZEN", e30.status)
        assertEquals(1.5, e30.early!!.scaleEff, 0.0)
    }

    @Test
    fun `the whole meal showed at the loss - the booked scale stays, nothing showed - no expected meal`() {
        val s0 = konto()
        val (voll, eVoll) = lauf(s0, 1.2, 40)
        assertEquals(1.5, eVoll.early!!.scaleEff, 1e-12)
        assertEquals(1.5, zyklus(voll, 55.0, bgFuer(0.0)).second.early!!.scaleEff, 0.0)

        val (nichts, eNichts) = lauf(s0, 0.0, 40)
        assertEquals(0.0, eNichts.early!!.scaleEff, 0.0)
        val (_, e) = zyklus(nichts, 55.0, bgFuer(4.0))
        assertEquals(0.0, e.early!!.scaleEff, 0.0) { "a jump after the loss is not an observation" }
        assertEquals(0.0, e.early!!.demandU, 0.0)

        val (faellt, _) = lauf(s0, -0.5, 40)
        assertTrue(faellt.disturbanceU < 0.0)
        assertEquals(0.0, zyklus(faellt, 55.0, bgFuer(0.0)).second.early!!.scaleEff, 0.0)
    }

    @Test
    fun `an account from a meal input holds the confirmed part of the announced meal - the same in two splits`() {
        // K1: the same meal of 6 U over 180 min as curve 1/2/3/4 U times 1.5 and as curve 2/4/6/8 U times 0.75
        val meal = MealInput.of(carbsG = 60, icGPerU = 10.0, absorptionMin = 180)
        val a = konto(meal, tageszeit = null)
        val b = konto(meal, tageszeit = null, ecken = doubleArrayOf(2.0, 4.0, 6.0, 8.0))
        assertTrue(a.byInput && b.byInput)
        assertEquals(1.5, a.phi0, 1e-12)
        assertEquals(0.75, b.phi0, 1e-12)
        val (aVor, eA) = lauf(a, 0.85, 45)
        val (bVor, eB) = lauf(b, 0.85, 45)
        assertEquals(0.85 * 1.5, eA.early!!.scaleEff, 1e-9)
        assertEquals(0.85 * 0.75, eB.early!!.scaleEff, 1e-9)

        val (aNach, eANach) = zyklus(aVor, 60.0, bgFuer(5.0))
        val (bNach, eBNach) = zyklus(bVor, 60.0, bgFuer(5.0))
        assertFalse(aNach.disturbanceValid)
        assertFalse(bNach.disturbanceValid)
        assertEquals(eA.early!!.scaleEff, eANach.early!!.scaleEff, 0.0) { "85 % of the announced meal stay, not the whole" }
        assertEquals(eB.early!!.scaleEff, eBNach.early!!.scaleEff, 0.0)
        // the same announced meal is held the same in both splits: scale times curve end, and the same demand
        assertEquals(eANach.early!!.scaleEff * a.curve()!!.endU, eBNach.early!!.scaleEff * b.curve()!!.endU, 1e-9)
        assertEquals(eANach.early!!.demandU, eBNach.early!!.demandU, 1e-9)
        assertTrue(eANach.early!!.demandU > 0.0)
    }

    @Test
    fun `guard credit and top-up give nothing without a valid observation - as before`() {
        val s0 = konto(nachschlagAnteil = 0.5)
        val (vor, eVor) = lauf(s0, 1.8, 40)
        assertTrue(eVor.early!!.guardScale > 0.0)
        assertTrue(vor.topUpU > 0.0) { "the meal showed more than booked: a top-up is open" }
        val (nach, eNach) = zyklus(vor, 55.0, bgFuer(6.0))
        assertFalse(nach.disturbanceValid)
        assertEquals(0.0, eNach.early!!.guardScale, 0.0) { "the guard credits no meal without a valid observation" }
        assertEquals(vor.topUpU, nach.topUpU, 0.0) { "the top-up does not grow on a jump that was not observed" }
        assertEquals(1.5, eNach.early!!.scaleEff, 0.0) { "the whole meal had shown: the booked scale, never more" }
    }

    @Test
    fun `frozen at +30 after a loss - a rising meal still gets a portion, now on the held scale`() {
        val s0 = konto()
        val (vor, eVor) = lauf(s0, 0.5, 20)
        assertEquals(0.75, eVor.early!!.scaleEff, 1e-12) { "half of the curve showed at minute 20" }
        // a gap of 14 min that ends after +30
        val (nach, e34) = zyklus(vor, 34.0, bgFuer(0.4))
        assertFalse(nach.disturbanceValid)
        assertTrue(nach.frozen) { "without a valid observation the check at +30 freezes the rest - unchanged" }
        assertEquals(0.0, e34.restEffU, 0.0)
        val (_, steigt) = zyklus(vor, 34.0, bgFuer(0.4), rising = true)
        assertTrue(steigt.restEffU > 0.0) { "rising passes the freeze - unchanged" }
        assertEquals(eVor.early!!.scaleEff, steigt.early!!.scaleEff, 0.0) { "the portion is asked for on the held scale, not on 1.5" }
        assertEquals(0.5 * bedarf(s0.curve()!!, 34.0, 1.5), steigt.early!!.demandU, 1e-9)
    }

    @Test
    fun `whenever the observation is lost, the scale is the last valid one - never above the booked scale`() {
        val s0 = konto()
        val kurve = s0.curve()!!
        for (anteil in listOf(0.0, 0.1, 0.35, 0.6, 0.99, 1.0, 1.4)) for (bis in listOf(5, 15, 20, 25, 40, 80, 100)) {
            val (vor, eVor) = lauf(s0, anteil, bis)
            var s = zyklus(vor, bis + 11.0, bgFuer(2.0)).first
            assertFalse(s.disturbanceValid)
            for (m in (bis + 15)..119 step 7) {
                val name = "part $anteil, valid until minute $bis, minute $m"
                val (weiter, e) = zyklus(s, m.toDouble(), bgFuer(2.0 + m / 20.0))
                // before minute 20 the last valid scale is the booked one
                assertEquals(eVor.early!!.scaleEff, e.early!!.scaleEff, 0.0) { name }
                assertTrue(e.early!!.scaleEff <= s0.phi0) { name }
                assertTrue(e.early!!.demandU <= bedarf(kurve, m.toDouble(), s0.phi0) + 1e-12) { name }
                s = weiter
            }
        }
    }

    @Test
    fun `the time is noted once - later gaps and readings do not move it`() {
        val (vor, eVor) = lauf(konto(), 0.6, 40)
        var s = zyklus(vor, 52.0, bgFuer(1.0)).first
        assertEquals(t0 + 40 * minute, s.obsValidUntilTs)
        for (m in listOf(53.0, 58.0, 75.0, 76.0, 110.0)) {
            val (weiter, e) = zyklus(s, m, bgFuer(1.0))
            assertEquals(t0 + 40 * minute, weiter.obsValidUntilTs) { "minute $m" }
            assertEquals(t0 + (m * minute).toLong(), weiter.lastObsTs) { "minute $m" }
            assertEquals(eVor.early!!.scaleEff, e.early!!.scaleEff, 0.0) { "minute $m" }
            s = weiter
        }
        // a second evaluation on the same time changes nothing either
        val (gleich, e) = zyklus(s, 110.0, bgFuer(1.0))
        assertEquals(s, gleich)
        assertEquals(eVor.early!!.scaleEff, e.early!!.scaleEff, 0.0)
    }

    @Test
    fun `an account that lost the observation in an older build holds the scale at its last stored time - never higher`() {
        val (vor, eVor) = lauf(konto(), 0.6, 40)
        // the older build did not note the time: it went on to minute 50 with the full booked scale
        val alt = vor.copy(disturbanceValid = false, lastObsTs = t0 + 50 * minute, obsValidUntilTs = 0L)
        val (nach, e) = zyklus(alt, 55.0, bgFuer(1.0))
        assertEquals(t0 + 50 * minute, nach.obsValidUntilTs) { "the last stored time is noted, once" }
        assertEquals(1.5 * vor.disturbanceU / alt.curve()!!.at(50.0), e.early!!.scaleEff, 1e-12)
        assertTrue(e.early!!.scaleEff < eVor.early!!.scaleEff) { "later than the true time: lower, never higher" }
        // the same when the first cycle of the new build brings no new observation time
        val (_, eGleich) = zyklus(alt, 50.0, bgFuer(1.0))
        assertEquals(e.early!!.scaleEff, eGleich.early!!.scaleEff, 0.0)
        val (weiter, eWeiter) = zyklus(nach, 60.0, bgFuer(1.0))
        assertEquals(t0 + 50 * minute, weiter.obsValidUntilTs)
        assertEquals(e.early!!.scaleEff, eWeiter.early!!.scaleEff, 0.0)
    }

    @Test
    fun `an observation that was never valid keeps the booked scale - as before`() {
        // booked at the marker, and booked late (25 min after the marker, as when the insulin model was missing)
        for (gebuchtUm in listOf(0, 25)) {
            val s0 = konto(bgAmMarker = Double.NaN, gebuchtUmMin = gebuchtUm)
            assertFalse(s0.disturbanceValid)
            assertEquals(t0, s0.obsValidUntilTs) { "never valid: the marker time is noted" }
            var s = s0
            for (m in (gebuchtUm + 5)..60 step 5) {
                val name = "booked at minute $gebuchtUm, minute $m"
                val (weiter, e) = zyklus(s, m.toDouble(), bgFuer(m / 30.0))
                assertFalse(weiter.disturbanceValid) { name }
                assertEquals(t0, weiter.obsValidUntilTs) { name }
                assertEquals(1.5, e.early!!.scaleEff, 0.0) { name }
                if (m >= 30) assertTrue(weiter.frozen) { "$name: the check at +30 freezes it" }
                s = weiter
            }
        }
    }

    @Test
    fun `while the observation is valid nothing changes - the scale follows the observation up and down`() {
        val s0 = konto()
        var s = s0
        for ((m, anteil) in listOf(5 to 0.2, 10 to 0.2, 15 to 0.5, 20 to 0.5, 25 to 0.3, 30 to 0.8, 35 to 0.4, 40 to 1.1)) {
            val (weiter, e) = zyklus(s, m.toDouble(), bgFuer(anteil * bezugU(s0, m.toDouble())))
            assertTrue(weiter.disturbanceValid) { "minute $m" }
            assertEquals(0L, weiter.obsValidUntilTs) { "minute $m" }
            assertEquals(
                EarlySupply.effectiveScale(s0.phi0, m.toDouble(), weiter.disturbanceU, true, s0.curve()!!),
                e.early!!.scaleEff, 0.0,
            ) { "minute $m" }
            s = weiter
        }
    }
}

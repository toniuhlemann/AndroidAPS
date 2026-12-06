package app.aaps.fuse.plugin.ledger

import app.aaps.fuse.core.controller.EarlySupply
import app.aaps.fuse.core.controller.EarlySupply.MealInput
import app.aaps.fuse.core.controller.ExpectationAccount
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * K1 AT A VERSION CHANGE (Codex review 01.12.2026, F10): an account that is RUNNING when the new build starts.
 *
 * K1 changes no stored field: the observation D stays in its own units (insulin units of the real meal) and must
 * NOT be converted on load - dividing it by the scale there would correct twice. What changes is only how the next
 * step reads it: an account from an input measures D against the announced meal (scale times its curve).
 *
 * Each case writes a running account with the real codec, reads it back (as the new build does after the update),
 * checks that nothing was lost or converted, and checks the FIRST step of the new build: budget, use and portions
 * stay, and the new reading is the expected one - also where it gives MORE than before (scale under 1). Made-up
 * values: curve corners 1/2/3/4 U (end 4 U), IC 10 g/U, ISF 50, observation at minute 46.
 */
class K1UebergangTest {

    private val t0 = 1_786_000_000_000L
    private val min = 60_000L
    private val wirkung: (Double) -> Double = { t -> EarlySupply.orefActionFraction(t, 45.0, 540.0) }
    private val alle = EarlySupply.Switches(true, true, true, true)
    private val alter = 46.0
    private val jetzt = t0 + (alter * min).toLong()

    /** A running account at minute 46: first portion and one more booked, released, checked at +30. */
    private fun laufend(
        eingabe: MealInput, tageszeit: Double = 1.0, nachschlagAnteil: Double = 0.0,
    ): Pair<ExpectationAccount.State, ExpectationAccount.Curve> {
        val werte = requireNotNull(ExpectationAccount.Curve.ausEckwerten(1.0, 2.0, 3.0, 4.0)).values()
        val params = requireNotNull(ExpectationAccount.Params.of(werte, 120, 75.0, 0, 0.3))
        val kurve = requireNotNull(ExpectationAccount.Curve.of(werte))
        val grund = requireNotNull(EarlySupply.Settings.of(1.0, 0.5, 20.0, 0.5, 1.5, 3.0, 10, nachschlagAnteil))
        val s = ExpectationAccount.armEarly(
            authId = t0, windowEndTs = t0 + 300 * min, params = params, settings = grund.forMeal(tageszeit, eingabe, kurve),
            switches = alle, startStable = true, nowTs = t0, bgMgdl = 100.0, isfMgdlPerU = 50.0, unitAction = wirkung,
        )
        return s.copy(
            initialDone = true, released = true, releaseChecked = true, bookedU = 2.0,
            portions = listOf(EarlySupply.Portion(t0 + 20 * min, 1.5), EarlySupply.Portion(t0 + 40 * min, 0.5)),
            lastObsTs = jetzt, lastBgMgdl = 100.0,
        ) to kurve
    }

    /** D as [anteil] of what this account itself expects at minute 46 (scale times its own curve). */
    private fun dAnteil(s: ExpectationAccount.State, anteil: Double) = anteil * s.phi0 * s.curve()!!.at(alter)

    /** Write with the real codec, read back as the new build does. Nothing may be dropped, converted or lost. */
    private fun ueberDasUpdate(s: ExpectationAccount.State): ExpectationAccount.State {
        val json = LedgerCodec.encodeEpisodes(EpisodeBudgets().also { it.expectation = s })
        val zurueck = LedgerCodec.decodeEpisodes(json)
        assertFalse(zurueck.expectationDropped) { "the running account was dropped on load" }
        val k = zurueck.expectation!!
        assertEquals(s, k) { "the running account changed on load" }
        assertEquals(s.disturbanceU, k.disturbanceU, 0.0) { "D was converted on load - K1 needs none" }
        return k
    }

    /** The first step of the new build, at the minute the account was written (no new observation). */
    private fun ersterSchritt(
        s: ExpectationAccount.State, ageMin: Double = alter, rising: Boolean = false, stable: Boolean = true,
    ): Pair<ExpectationAccount.State, ExpectationAccount.Evaluation> {
        val now = t0 + (ageMin * min).toLong()
        val early = ExpectationAccount.EarlyInputs(iobU = 0.0, freeIobU = 0.0, existingActionU = { 0.0 }, unitAction = wirkung)
        return ExpectationAccount.step(
            s.copy(lastObsTs = now),
            ExpectationAccount.Inputs(
                nowTs = now, ageMin = ageMin, bgMgdl = 100.0, targetMgdl = 100.0, isfMgdlPerU = 50.0, iobTotalU = 0.0,
                activityUPerMin = 0.0, paused = false, stableNow = stable, rising = rising, early = early,
            ),
        )
    }

    /** What the account held before K1 for the same D: the observation against the curve without the scale. */
    private fun vorK1(s: ExpectationAccount.State) =
        EarlySupply.confirmedGuardScaleToBooked(s.phi0, alter, s.disturbanceU, s.disturbanceValid, s.curve()!!)

    @Test
    fun `scale above 1 - the running account is read against the announced meal from the first step on`() {
        val (s0, _) = laufend(MealInput.of(60, 10.0, 180))
        assertEquals(1.5, s0.phi0, 1e-12)
        val s = ueberDasUpdate(s0.copy(disturbanceU = dAnteil(s0, 0.85), disturbanceValid = true))
        val (nach, e) = ersterSchritt(s)
        assertEquals(1.5 * 0.85, e.early!!.guardScale, 1e-9) { "K1: 85 % of the announced meal" }
        assertEquals(1.5, vorK1(s), 1e-9) { "before K1 the same D counted as the whole meal" }
        assertEquals(1.5 * 0.85, e.early!!.scaleEff, 1e-9)
        // budget, use and portions stay - no fresh budget, nothing booked by the step itself
        assertEquals(s.a0U, nach.a0U, 0.0)
        assertEquals(s.bookedU, nach.bookedU, 0.0)
        assertEquals(s.portions, nach.portions)
    }

    @Test
    fun `scale under 1 - after the update the running account gets MORE credit than before`() {
        val (s0, _) = laufend(MealInput.of(30, 10.0, 180))
        assertEquals(0.75, s0.phi0, 1e-12)
        val s = ueberDasUpdate(s0.copy(disturbanceU = dAnteil(s0, 1.0), disturbanceValid = true))
        val (_, e) = ersterSchritt(s)
        assertEquals(0.75, e.early!!.guardScale, 1e-9) { "K1: the whole announced meal" }
        assertEquals(0.5625, vorK1(s), 1e-9) { "before K1: scale times scale" }
        assertTrue(e.early!!.guardScale > vorK1(s))
    }

    @Test
    fun `a time alone - the running account is on the input path and K1 applies`() {
        val (s0, _) = laufend(MealInput.of(0, null, 150), tageszeit = 1.5)
        assertTrue(s0.byInput) { "F08: a time alone (not 120 min) is an input" }
        val s = ueberDasUpdate(s0.copy(disturbanceU = dAnteil(s0, 0.5), disturbanceValid = true))
        val (_, e) = ersterSchritt(s)
        assertEquals(0.75, e.early!!.guardScale, 1e-9) { "K1: half of the own expectation" }
        assertEquals(1.125, vorK1(s), 1e-9) { "before K1: D against the curve alone, times the scale" }
    }

    @Test
    fun `before minute 20 nothing is credited and the scale is the booked one - K1 does not matter yet`() {
        val (s0, _) = laufend(MealInput.of(60, 10.0, 180))
        val s = ueberDasUpdate(s0.copy(disturbanceU = 0.4, disturbanceValid = true, lastObsTs = t0 + 15 * min))
        val (_, e) = ersterSchritt(s, ageMin = 15.0)
        assertEquals(0.0, e.early!!.guardScale, 0.0)
        assertEquals(1.5, e.early!!.scaleEff, 0.0)
    }

    /**
     * The state a low leaves behind: the low cycle locks the account AND takes the release back (see
     * `ExpectationAccount.step`). A state with the lock and the release at the same time never exists.
     */
    @Test
    fun `after a low the lock is kept over the update - no credit, no portion - and falls by itself as before`() {
        val (s0, _) = laufend(MealInput.of(60, 10.0, 180))
        val s = ueberDasUpdate(
            s0.copy(
                disturbanceU = dAnteil(s0, 0.85), disturbanceValid = true, released = false,
                earlyLowLocked = true, earlyLowLockSinceTs = t0 + 40 * min, earlyAfterLow = true,
            ),
        )
        // not stable, not rising: the lock stays, nothing is credited, nothing flows
        val (nach, e) = ersterSchritt(s, stable = false)
        assertTrue(nach.earlyLowLocked)
        assertEquals(0.0, e.early!!.guardScale, 0.0)
        assertEquals(0.0, e.restEffU, 0.0)
        assertEquals("LOCKED_BY_LOW", e.status)
        // stable again: the release comes back and the lock falls by itself (Toni 22.10.) - the same rule as before the update
        val (frei, _) = ersterSchritt(s, stable = true)
        assertTrue(frei.released)
        assertFalse(frei.earlyLowLocked)
        assertTrue(frei.earlyAfterLow) { "the account still knows that a low happened" }
    }

    @Test
    fun `a frozen account stays frozen over the update - only rising lets a portion pass (unchanged by K1)`() {
        val (s0, _) = laufend(MealInput.of(60, 10.0, 180))
        val s = ueberDasUpdate(s0.copy(disturbanceU = dAnteil(s0, 0.1), disturbanceValid = true, frozen = true))
        val (_, ruhig) = ersterSchritt(s, rising = false)
        assertEquals(0.0, ruhig.restEffU, 0.0)
        assertEquals("FROZEN", ruhig.status)
        val (_, steigt) = ersterSchritt(s, rising = true)
        assertTrue(steigt.restEffU > 0.0) { "rising passes the freeze - the F02 path, as before K1" }
    }

    @Test
    fun `an invalid observation stays invalid over the update - the scale is held, no guard credit (F02-B)`() {
        val (s0, _) = laufend(MealInput.of(60, 10.0, 180))
        // The account lost its observation in the build before the update. That build did not note until when the
        // observation was valid, so the stored account comes without that time.
        val s = ueberDasUpdate(s0.copy(disturbanceU = dAnteil(s0, 0.1), disturbanceValid = false))
        assertEquals(0L, s.obsValidUntilTs)
        val (nach, e) = ersterSchritt(s)
        assertFalse(nach.disturbanceValid)
        // Before F02-B the demand fell back to the full booked scale 1.5 here. Now the account holds the scale at its
        // last stored time: the stored observation is 10 % of the announced meal.
        assertEquals(0.15, e.early!!.scaleEff, 1e-9) { "held at 10 % of the booked scale 1.5" }
        assertEquals(0.0, e.early!!.guardScale, 0.0) { "the guard credits nothing" }
    }

    @Test
    fun `a used-up account stays used up over the update`() {
        val (s0, _) = laufend(MealInput.of(60, 10.0, 180))
        val s = ueberDasUpdate(s0.copy(disturbanceU = dAnteil(s0, 0.85), disturbanceValid = true, bookedU = s0.a0U))
        val (nach, e) = ersterSchritt(s)
        assertEquals(0.0, e.restEffU, 0.0)
        assertEquals("BUDGET_USED", e.status)
        assertEquals(s.a0U, nach.bookedU, 0.0)
    }

    @Test
    fun `an open top-up stays over the update and keeps its room`() {
        val (s0, _) = laufend(MealInput.of(60, 10.0, 180), nachschlagAnteil = 0.5)
        val s = ueberDasUpdate(s0.copy(disturbanceU = dAnteil(s0, 0.85), disturbanceValid = true, topUpU = 1.0))
        val (nach, _) = ersterSchritt(s)
        assertEquals(1.0, nach.topUpU, 1e-12)
        assertEquals(s.a0U + 1.0 - s.bookedU, nach.restU, 1e-9)
    }
}

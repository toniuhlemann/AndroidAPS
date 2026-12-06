package app.aaps.fuse.core.controller

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * F01 (Codex review 01.12.2026): when does a TBR request mean more insulin than no request? The publication gate
 * withholds exactly these TBRs when the ledger is not durable or holds. Rate AND duration count (second review the
 * same day): without the request the running TBR goes on until its end, then the profile basal. A real lowering, a
 * zero TBR and the end of a raised TBR must not count - they are the protective direction. Made-up values: profile
 * basal 0.8 U/h, pump step 0.05 U/h (tolerance 0.025 U/h).
 */
class TbrRaisesDeliveryTest {

    private val profil = 0.8
    private val step = 0.05

    /** No other stored profile: the pump keeps the profile of now. */
    private val keins: (Int) -> List<TbrActuation.PlannedProfile>? = { emptyList() }

    /** Another stored profile that gives [basal] U/h and can be in force from [minute] on. */
    private fun ab(minute: Int, basal: Double) = TbrActuation.PlannedProfile(minute) { basal }

    private fun geplant(vararg andere: TbrActuation.PlannedProfile): (Int) -> List<TbrActuation.PlannedProfile>? = { andere.toList() }

    /**
     * [pumpBasal]: the base basal the pump reports; without a value here the pump runs the profile basal. [geplant]:
     * the other stored profiles (review of the third version); without a value here there is none.
     */
    private fun raises(
        current: TbrActuation.Current?, rate: Double?, dauer: Int?, profilBasal: Double = profil, schritt: Double = step,
        pumpBasal: Double = profilBasal, geplant: (Int) -> List<TbrActuation.PlannedProfile>? = keins,
    ) = TbrActuation.raisesDelivery(current, rate, dauer, { profilBasal }, pumpBasal, schritt, geplant)

    /** With a profile basal that changes over the next minutes. */
    private fun raisesMitProfil(
        current: TbrActuation.Current?, rate: Double, dauer: Int, pumpBasal: Double? = null,
        geplant: (Int) -> List<TbrActuation.PlannedProfile>? = keins, profilJeMinute: (Int) -> Double,
    ) = TbrActuation.raisesDelivery(current, rate, dauer, profilJeMinute, pumpBasal ?: profilJeMinute(0), step, geplant)

    private val nichts: TbrActuation.Current? = null
    private val laeuftNull = TbrActuation.Current(0.0, 20)
    private val laeuftAbgesenkt = TbrActuation.Current(0.4, 20)
    private val laeuftErhoeht = TbrActuation.Current(1.6, 20)

    @Test
    fun `no request raises nothing`() {
        assertEquals(false, raises(nichts, null, null))
        assertEquals(false, raises(laeuftErhoeht, null, null))
        // also when the numbers around would be unusable: no request is no request
        assertEquals(false, raises(nichts, null, null, profilBasal = Double.NaN))
    }

    @Test
    fun `nothing running - only a rate above the profile basal raises`() {
        assertEquals(true, raises(nichts, 1.6, 30))
        assertEquals(false, raises(nichts, 0.8, 30))
        assertEquals(false, raises(nichts, 0.4, 30))
        assertEquals(false, raises(nichts, 0.0, 30))
        // a cancel without a running TBR changes nothing
        assertEquals(false, raises(nichts, 0.0, 0))
    }

    @Test
    fun `a zero TBR runs - ending or stepping up raises, keeping it does not`() {
        assertEquals(true, raises(laeuftNull, 0.0, 0)) { "the cancel ends the protective zero" }
        assertEquals(true, raises(laeuftNull, 0.4, 30)) { "a partial step up from zero" }
        assertEquals(true, raises(laeuftNull, 0.8, 30))
        assertEquals(true, raises(laeuftNull, 1.6, 30))
        assertEquals(false, raises(laeuftNull, 0.0, 30)) { "extending the zero is protective" }
    }

    @Test
    fun `a lowered TBR runs - going back up raises`() {
        assertEquals(true, raises(laeuftAbgesenkt, 0.0, 0))
        assertEquals(true, raises(laeuftAbgesenkt, 0.8, 30))
        assertEquals(false, raises(laeuftAbgesenkt, 0.4, 30))
        assertEquals(false, raises(laeuftAbgesenkt, 0.2, 30))
    }

    @Test
    fun `a raised TBR runs - ending it is protective, renewing it raises`() {
        assertEquals(false, raises(laeuftErhoeht, 0.0, 0)) { "the cancel ends the raise" }
        assertEquals(false, raises(laeuftErhoeht, 0.8, 30))
        assertEquals(false, raises(laeuftErhoeht, 0.0, 30))
        assertEquals(true, raises(laeuftErhoeht, 1.6, 30)) { "renewing keeps the pump above the profile basal 10 minutes longer" }
        assertEquals(true, raises(laeuftErhoeht, 2.4, 30))
    }

    /** Second review, case 1: 1.6 U/h runs 20 more minutes, 1.2 U/h is asked for. Before, any rate above the profile basal counted. */
    @Test
    fun `lowering a running raise is not more insulin - with the same, a shorter or the usual 30 minutes`() {
        assertEquals(false, raises(laeuftErhoeht, 1.2, 20)) { "the same duration: lower in every minute" }
        assertEquals(false, raises(laeuftErhoeht, 1.2, 30)) { "30 minutes: 1.2 for 30 gives less than 1.6 for 20 and then 0.8" }
        assertEquals(false, raises(TbrActuation.Current(1.6, 60), 1.2, 30)) { "shortening a raise" }
        assertEquals(false, raises(TbrActuation.Current(1.6, 15), 1.2, 30)) { "the same total - within the tolerance" }
    }

    /** Second review, case 2: 0.4 U/h runs 30 more minutes, 0.4 U/h for 10 minutes is asked for. */
    @Test
    fun `a shorter TBR at the same or a lower rate is more insulin - the pump goes back to the higher profile basal earlier`() {
        val laeuftAbgesenkt30 = TbrActuation.Current(0.4, 30)
        assertEquals(true, raises(laeuftAbgesenkt30, 0.4, 10)) { "20 minutes 0.8 instead of 0.4" }
        assertEquals(true, raises(laeuftAbgesenkt30, 0.3, 10)) { "a lower rate does not make up for it" }
        assertEquals(false, raises(laeuftAbgesenkt30, 0.4, 30)) { "the same TBR again is not more" }
        assertEquals(true, raises(TbrActuation.Current(0.0, 30), 0.0, 10)) { "a shorter zero" }
        assertEquals(true, raises(TbrActuation.Current(0.0, 60), 0.0, 30)) { "a 30-minute zero cuts a longer running zero short" }
        assertEquals(false, raises(TbrActuation.Current(0.0, 10), 0.0, 30)) { "a longer zero is protective" }
    }

    @Test
    fun `a short burst above the running rate is more insulin, even when it gives less in total`() {
        assertEquals(true, raises(TbrActuation.Current(1.6, 30), 2.0, 5))
    }

    @Test
    fun `a lowering with a long extension above the profile basal is more insulin when it gives more in total`() {
        // 1.2 for 30 = 0.60 U against 1.6 for 5 and then 0.8 for 25 = 0.47 U
        assertEquals(true, raises(TbrActuation.Current(1.6, 5), 1.2, 30))
    }

    @Test
    fun `the profile basal of each minute counts`() {
        val faellt: (Int) -> Double = { m -> if (m < 10) 0.8 else 0.4 }
        assertEquals(true, raisesMitProfil(nichts, 0.6, 30, profilJeMinute = faellt)) { "0.6 lies above the coming profile basal of 0.4" }
        assertEquals(false, raisesMitProfil(nichts, 0.6, 30) { 0.8 })
        val steigt: (Int) -> Double = { m -> if (m < 20) 0.8 else 1.2 }
        assertEquals(false, raisesMitProfil(laeuftErhoeht, 0.8, 30, profilJeMinute = steigt))
        // As sent, a TBR at the old profile rate holds it past a falling profile basal - that counts as more, although
        // AAPS would send a cancel. The worse reading counts.
        val faelltBald: (Int) -> Double = { m -> if (m < 5) 0.8 else 0.5 }
        assertEquals(true, raisesMitProfil(TbrActuation.Current(1.6, 5), 0.8, 30, profilJeMinute = faelltBald))
    }

    /**
     * Review of the second version, counter-probe 1 (`profile_1_pump_base_08`): the profile basal is 1.0 U/h, the pump
     * reports 0.8 U/h. 0.76 U/h runs 20 more minutes, 0.755 U/h for 30 minutes is asked for. AAPS compares with the
     * base basal of the PUMP: |0.755 - 0.8| is less than one pump step, so it sends a cancel and the pump goes back to
     * 0.8 U/h - more than the running 0.76. Before, the cancel was judged against the profile basal and the request
     * went out.
     */
    @Test
    fun `the base basal of the pump decides the AAPS cancel - not the profile basal`() {
        assertEquals(true, raises(TbrActuation.Current(0.76, 20), 0.755, 30, profilBasal = 1.0, pumpBasal = 0.8)) { "counter-probe 1" }
        // the same when profile and pump differ only by the rounding of the pump (0.80 against 0.82)
        assertEquals(true, raises(TbrActuation.Current(0.78, 20), 0.78, 30, profilBasal = 0.80, pumpBasal = 0.82))
        // and the other way round: near the PROFILE basal but far from the pump basal, AAPS sets the TBR as sent
        assertEquals(false, raises(laeuftErhoeht, 0.8, 30, profilBasal = 0.8, pumpBasal = 1.0)) { "a real lowering" }
    }

    @Test
    fun `what the pump runs without a TBR is its own base basal`() {
        // 1.0 U/h runs; against the profile basal of 0.8 the cancel looks like a lowering - but the pump goes back to
        // ITS basal of 1.2 U/h
        assertEquals(true, raises(TbrActuation.Current(1.0, 20), 0.0, 0, profilBasal = 0.8, pumpBasal = 1.2))
        // a rate between the two: more than the pump runs (0.6), less than the profile says (0.8)
        assertEquals(true, raises(nichts, 0.7, 30, profilBasal = 0.8, pumpBasal = 0.6)) { "above the basal of the pump" }
        assertEquals(true, raises(nichts, 0.7, 30, profilBasal = 0.6, pumpBasal = 0.8)) { "the pump may take the profile over at any moment" }
        assertEquals(false, raises(nichts, 0.5, 30, profilBasal = 0.8, pumpBasal = 0.6)) { "below both" }
        // a base basal that is not readable falls back to the profile basal
        assertEquals(true, raises(nichts, 1.6, 30, pumpBasal = Double.NaN))
        assertEquals(false, raises(laeuftErhoeht, 0.79, 30, pumpBasal = Double.NaN))
        assertEquals(false, raises(nichts, 0.4, 30, pumpBasal = 0.0))
    }

    /**
     * Review of the second version, counter-probe 2 (`percent50_profile_falls`): a 50 percent TBR runs 60 more minutes;
     * the profile basal is 1.6 U/h for 5 more minutes, then 0.4 U/h. So the TBR gives 0.8 U/h now and 0.2 U/h after
     * that - 0.250 U in the hour. 0.6 U/h for 30 minutes and then the basal gives 0.500 U. Before, the running TBR
     * counted as a fixed 0.8 U/h and the request looked like a lowering.
     */
    @Test
    fun `a running percent TBR follows the basal of each minute`() {
        val faellt: (Int) -> Double = { m -> if (m < 5) 1.6 else 0.4 }
        val prozent50 = TbrActuation.Current(0.8, 60, percentOfBasal = 50.0)
        assertEquals(true, raisesMitProfil(prozent50, 0.6, 30, profilJeMinute = faellt)) { "counter-probe 2" }
        assertEquals(false, raisesMitProfil(TbrActuation.Current(0.8, 60), 0.6, 30, profilJeMinute = faellt)) {
            "an ABSOLUTE 0.8 U/h keeps its rate - there 0.6 U/h is a lowering"
        }
        // the same rate as now is more as soon as the percent TBR falls with the basal
        assertEquals(true, raisesMitProfil(prozent50, 0.8, 60, profilJeMinute = faellt))
        // a rising basal: the percent TBR rises with it, so its rate of now is not more
        val steigt: (Int) -> Double = { m -> if (m < 10) 0.8 else 1.6 }
        val prozent50Tief = TbrActuation.Current(0.4, 60, percentOfBasal = 50.0)
        assertEquals(false, raisesMitProfil(prozent50Tief, 0.4, 60, profilJeMinute = steigt))
        assertEquals(true, raisesMitProfil(prozent50Tief, 0.6, 60, profilJeMinute = steigt)) { "above it in the first minutes" }
        // the percentage is taken of what the PUMP runs
        assertEquals(true, raises(TbrActuation.Current(0.4, 30, percentOfBasal = 50.0), 0.4, 30, profilBasal = 0.8, pumpBasal = 0.6)) {
            "50 percent of the pump basal 0.6 is 0.3 U/h"
        }
    }

    @Test
    fun `AAPS turns a rate near the profile basal into a cancel - that reading counts too`() {
        // as sent 0.755 is not above the running 0.76; AAPS sends a cancel (less than one step from 0.8) and the pump
        // goes back to 0.8 at once
        assertEquals(true, raises(TbrActuation.Current(0.76, 20), 0.755, 30))
        assertEquals(false, raises(laeuftErhoeht, 0.79, 30)) { "the cancel of a raise is a lowering in both readings" }
        assertEquals(false, raises(nichts, 0.79, 30)) { "nothing runs: AAPS keeps the profile basal" }
    }

    @Test
    fun `half a pump step is the tolerance`() {
        assertEquals(false, raises(nichts, 0.82, 30))
        assertEquals(true, raises(nichts, 0.83, 30))
        assertEquals(false, raises(TbrActuation.Current(0.0, 20), 0.02, 30))
        assertEquals(true, raises(TbrActuation.Current(0.0, 20), 0.03, 30))
    }

    @Test
    fun `unusable numbers cannot be decided`() {
        assertNull(raises(nichts, 1.6, 30, profilBasal = Double.NaN))
        assertNull(raises(nichts, 1.6, 30, profilBasal = -0.1))
        assertNull(raises(nichts, 1.6, 30, schritt = 0.0))
        assertNull(raises(nichts, Double.NaN, 30))
        assertNull(raises(nichts, -0.1, 30))
        assertNull(raises(nichts, 1.6, -1))
        assertNull(raises(TbrActuation.Current(Double.NaN, 20), 0.0, 30))
        assertNull(raises(TbrActuation.Current(0.4, -1), 0.0, 30))
        assertNull(raisesMitProfil(laeuftErhoeht, 1.2, 30) { m -> if (m == 25) Double.NaN else 0.8 }) { "one unusable minute" }
        assertNull(raises(TbrActuation.Current(0.4, 20, percentOfBasal = Double.NaN), 0.0, 30))
        assertNull(raises(TbrActuation.Current(0.4, 20, percentOfBasal = -50.0), 0.0, 30))
    }

    // ---- Review of the third version: stored profile switches that end or begin in the compared time ----

    /**
     * The probe of the review (`temporary_profile_end_missing`): a raised temporary profile gives 1.6 U/h and ends in
     * 5 minutes; after it the basal is 0.8 U/h. 1.2 U/h for 30 minutes is asked for. Against the profile of now it
     * looks like a lowering. But without it the pump gives 0.467 U in the half hour, with it 0.600 U. Before, the
     * basal of every later minute was asked from the profile of now, and the request went out.
     */
    @Test
    fun `a temporary profile ends in the compared time - the basal after its end counts`() {
        val endetIn5 = geplant(ab(5, 0.8))
        assertEquals(false, raises(nichts, 1.2, 30, profilBasal = 1.6)) { "what the third version saw: 1.6 U/h for all 30 minutes" }
        assertEquals(true, raises(nichts, 1.2, 30, profilBasal = 1.6, geplant = endetIn5)) { "the probe of the review" }
        // 0.467 U against 0.600 U, as the review counted it
        assertEquals(0.467, (1.6 * 5 + 0.8 * 25) / 60.0, 5e-4)
        assertEquals(0.600, 1.2 * 30 / 60.0, 1e-9)
        // what is never above the basal of any minute still goes out: a real lowering, the zero TBR, the end of a raise
        assertEquals(false, raises(nichts, 0.8, 30, profilBasal = 1.6, geplant = endetIn5))
        assertEquals(false, raises(nichts, 0.4, 30, profilBasal = 1.6, geplant = endetIn5))
        assertEquals(false, raises(nichts, 0.0, 30, profilBasal = 1.6, geplant = endetIn5))
        assertEquals(false, raises(TbrActuation.Current(2.4, 20), 0.0, 0, profilBasal = 1.6, geplant = endetIn5))
        assertEquals(false, raises(TbrActuation.Current(2.4, 20), 0.8, 30, profilBasal = 1.6, geplant = endetIn5))
    }

    @Test
    fun `a lowered temporary profile ends - a rate above the basal of now stays more insulin`() {
        // 0.4 U/h for 5 more minutes, then 0.8 U/h. AAPS sets the profile later, so the pump may keep 0.4 U/h for longer
        val endetIn5 = geplant(ab(5, 0.8))
        assertEquals(true, raises(nichts, 0.6, 30, profilBasal = 0.4, geplant = endetIn5))
        assertEquals(false, raises(nichts, 0.4, 30, profilBasal = 0.4, geplant = endetIn5))
        assertEquals(false, raises(nichts, 0.2, 30, profilBasal = 0.4, geplant = endetIn5))
    }

    @Test
    fun `a stored switch the pump has not taken over yet counts from now`() {
        // the raised temporary profile is over: the pump still runs its 1.6 U/h, the stored switch says 0.8 U/h
        val ausstehend = geplant(ab(0, 0.8))
        assertEquals(true, raises(nichts, 1.2, 30, profilBasal = 1.6, geplant = ausstehend))
        assertEquals(false, raises(nichts, 0.8, 30, profilBasal = 1.6, geplant = ausstehend))
        // 2.4 U/h runs 5 more minutes. Going down to the OLD basal for 30 minutes holds 1.6 U/h for 25 minutes in
        // which the pump would run 0.8 U/h
        val laeuft = TbrActuation.Current(2.4, 5)
        assertEquals(false, raises(laeuft, 1.6, 30, profilBasal = 1.6)) { "against the profile of now" }
        assertEquals(true, raises(laeuft, 1.6, 30, profilBasal = 1.6, geplant = ausstehend))
        assertEquals(false, raises(laeuft, 0.0, 0, profilBasal = 1.6, geplant = ausstehend)) { "the cancel of the raise goes out" }
    }

    @Test
    fun `the other profile counts from its first minute on - not before`() {
        // 1.2 U/h: 0.4 U/h below the old basal until the end, 0.4 U/h above the new one after it. The sum decides
        assertEquals(true, raises(nichts, 1.2, 30, profilBasal = 1.6, geplant = geplant(ab(14, 0.8)))) { "14 minutes below, 16 above" }
        assertEquals(false, raises(nichts, 1.2, 30, profilBasal = 1.6, geplant = geplant(ab(15, 0.8)))) { "15 below, 15 above" }
        assertEquals(false, raises(nichts, 1.2, 30, profilBasal = 1.6, geplant = geplant(ab(28, 0.8)))) { "a late end" }
        // an end after the compared time changes nothing
        assertEquals(false, raises(nichts, 1.2, 30, profilBasal = 1.6, geplant = geplant(ab(30, 0.8))))
        assertEquals(false, raises(nichts, 1.2, 30, profilBasal = 1.6, geplant = geplant(ab(45, 0.8))))
    }

    @Test
    fun `a shorter TBR - the pump may go back to the higher basal of the other profile`() {
        // 0.3 U/h runs 20 more minutes, the same rate for 10 minutes is asked for. The basal of now (0.2 U/h) lies
        // below the running TBR, so going back early looks like less. But the other profile gives 0.8 U/h
        val laeuft = TbrActuation.Current(0.3, 20)
        assertEquals(false, raises(laeuft, 0.3, 10, profilBasal = 0.2))
        assertEquals(true, raises(laeuft, 0.3, 10, profilBasal = 0.2, geplant = geplant(ab(5, 0.8))))
        assertEquals(false, raises(laeuft, 0.3, 10, profilBasal = 0.2, geplant = geplant(ab(20, 0.8)))) { "it begins when the running TBR is over" }
    }

    @Test
    fun `ending a raise is more insulin when the basal of the other profile lies above the raise`() {
        // 2.0 U/h runs 20 more minutes over a basal of 1.6 U/h; a profile with 2.4 U/h begins in 5 minutes
        val laeuft = TbrActuation.Current(2.0, 20)
        val hoeheres = geplant(ab(5, 2.4))
        assertEquals(false, raises(laeuft, 0.0, 0, profilBasal = 1.6)) { "against the profile of now the cancel is a lowering" }
        assertEquals(true, raises(laeuft, 0.0, 0, profilBasal = 1.6, geplant = hoeheres))
        // AAPS turns 1.58 U/h into a cancel (less than one step from the pump basal 1.6) - the same then
        assertEquals(false, raises(laeuft, 1.58, 30, profilBasal = 1.6))
        assertEquals(true, raises(laeuft, 1.58, 30, profilBasal = 1.6, geplant = hoeheres)) { "the AAPS cancel reading" }
        // far from the pump basal AAPS sets the TBR as sent: 1.2 U/h stays below every basal
        assertEquals(false, raises(laeuft, 1.2, 30, profilBasal = 1.6, geplant = hoeheres))
    }

    @Test
    fun `a running percent TBR follows the basal of the other profile too`() {
        // a 50 percent TBR runs 30 more minutes: 0.8 U/h in the raised temporary profile (1.6 U/h), 0.4 U/h after its end
        val prozent50 = TbrActuation.Current(0.8, 30, percentOfBasal = 50.0)
        val endetIn5 = geplant(ab(5, 0.8))
        assertEquals(false, raises(prozent50, 0.6, 30, profilBasal = 1.6))
        assertEquals(true, raises(prozent50, 0.6, 30, profilBasal = 1.6, geplant = endetIn5))
        assertEquals(false, raises(prozent50, 0.4, 30, profilBasal = 1.6, geplant = endetIn5))
        // a higher rate in a minute in which the running TBR would still run counts also when the total is less: the
        // other profile (0.4 U/h, so 0.2 U/h for the TBR) begins in 25 minutes
        assertEquals(true, raises(prozent50, 0.6, 30, profilBasal = 1.6, geplant = geplant(ab(25, 0.4)))) {
            "0.4 U/h above it in the last 5 minutes, 0.2 U/h below it in the 25 before"
        }
    }

    /**
     * Nobody knows in which minute the pump changes. Two profiles: the profile of now gives 1.5 U/h for 10 minutes and
     * then 0.75 U/h; the other one gives 1.25 U/h for 20 minutes and then 0.5 U/h. 1.0 U/h for 30 minutes gives the
     * same as either profile alone (0.500 U), and at no time more. But a pump that changes after 20 minutes runs 1.5,
     * 0.75 and then 0.5 U/h - 0.458 U, and the request gives more.
     *
     * (The fourth version showed this with two profiles that cross, 0.5/1.5 U/h and 1.5/0.5 U/h. There the profile of
     * now alone gives more in the first 15 minutes. Since the review of the fourth version that counts as more by
     * itself - see `less insulin later does not pay for more insulin before`.)
     */
    @Test
    fun `the change can come in any minute - each minute counts with the worse basal`() {
        val jetzt: (Int) -> Double = { m -> if (m < 10) 1.5 else 0.75 }
        val anderes = TbrActuation.PlannedProfile(0) { m -> if (m < 20) 1.25 else 0.5 }
        assertEquals(false, raisesMitProfil(nichts, 1.0, 30, profilJeMinute = jetzt)) { "the profile of now alone" }
        assertEquals(false, raisesMitProfil(nichts, 1.0, 30) { m -> anderes.basalUPerH(m) }) { "the other profile alone" }
        assertEquals(true, raisesMitProfil(nichts, 1.0, 30, geplant = { listOf(anderes) }, profilJeMinute = jetzt))
        // the pump changes after 20 minutes: 0.458 U without the request, 0.500 U with it
        assertEquals(0.458, (0 until 30).sumOf { m -> if (m < 20) jetzt(m) else anderes.basalUPerH(m) } / 60.0, 5e-4)
    }

    @Test
    fun `more than one other profile - each from its own first minute`() {
        // the temporary profile (1.6 U/h) ends in 5 minutes (0.8 U/h after it), and a later switch (0.2 U/h) begins in 10
        val eins = geplant(ab(5, 0.8))
        val beide = geplant(ab(5, 0.8), ab(10, 0.2))
        assertEquals(false, raises(nichts, 0.8, 30, profilBasal = 1.6, geplant = eins))
        assertEquals(true, raises(nichts, 0.8, 30, profilBasal = 1.6, geplant = beide)) { "0.6 U/h above the last one for 20 minutes" }
        assertEquals(false, raises(nichts, 0.2, 30, profilBasal = 1.6, geplant = beide)) { "never above any of them" }
    }

    @Test
    fun `stored switches that cannot be read cannot be decided - but more insulin stays more insulin`() {
        val nichtLesbar: (Int) -> List<TbrActuation.PlannedProfile>? = { null }
        assertNull(raises(nichts, 0.4, 30, geplant = nichtLesbar)) { "a lowering against the profile of now - what comes after it is not known" }
        assertNull(raises(nichts, 0.0, 30, geplant = nichtLesbar)) { "the gate lets a zero TBR with a duration out on `null`" }
        assertEquals(true, raises(nichts, 1.6, 30, geplant = nichtLesbar)) { "more insulin with the profile of now" }
        assertEquals(false, raises(nichts, null, null, geplant = nichtLesbar)) { "no request" }
        assertEquals(false, raises(nichts, 0.0, 0, geplant = nichtLesbar)) { "a cancel while nothing runs: nothing to compare" }
        // an unusable basal of the other profile
        assertNull(raises(nichts, 0.4, 30, geplant = geplant(ab(5, Double.NaN))))
        assertNull(raises(nichts, 0.4, 30, geplant = geplant(ab(5, -0.1))))
        assertEquals(false, raises(nichts, 0.4, 30, geplant = geplant(ab(30, Double.NaN)))) { "it begins after the compared time" }
    }

    @Test
    fun `the stored switches are asked only while the answer is open - for the minutes compared`() {
        val gefragt = mutableListOf<Int>()
        val zaehlt: (Int) -> List<TbrActuation.PlannedProfile>? = { n -> gefragt += n; emptyList() }
        raises(nichts, null, null, geplant = zaehlt) // no request
        raises(nichts, 1.6, 30, geplant = zaehlt) // more insulin already
        raises(nichts, 0.0, 0, geplant = zaehlt) // nothing to compare
        raises(nichts, 1.6, 30, profilBasal = Double.NaN, geplant = zaehlt) // cannot be decided already
        assertEquals(emptyList<Int>(), gefragt)
        raises(nichts, 0.4, 30, geplant = zaehlt)
        raises(TbrActuation.Current(1.6, 45), 0.4, 30, geplant = zaehlt)
        assertEquals(listOf(30, 45), gefragt) { "up to the later end of the two TBRs" }
    }

    // ---- Review of the fourth version: the TBR can end early - by the end of no minute may it have given more ----

    /**
     * The counter-probe of the review (`F01V4Probe`: `driver_cancels_at_profile_change`): the basal is 0.8 U/h for 10
     * more minutes and 1.6 U/h after that; a stored profile switch with 3.2 U/h begins in 10 minutes. 1.2 U/h for 30
     * minutes is asked for. Over the whole half hour it gives less than no request, with every basal. But the Medtrum
     * driver cancels a running TBR when it sets the other profile in the pump (`MedtrumService.updateBasalsInPump`).
     * Then the TBR ends after 10 minutes, and by then it has given 0.067 U more: 1.267 U instead of 1.200 U in the half
     * hour, as the review counted it. Before, only the whole time counted, and the request went out.
     */
    @Test
    fun `the counter-probe of the review of the fourth version - the driver cancels the TBR when it sets another profile`() {
        val steigtIn10: (Int) -> Double = { m -> if (m < 10) 0.8 else 1.6 }
        val wechselIn10 = geplant(ab(10, 3.2))
        assertEquals(true, raisesMitProfil(nichts, 1.2, 30, geplant = wechselIn10, profilJeMinute = steigtIn10)) { "the counter-probe of the review" }
        // as the review counted it, with the driver cancel after 10 minutes: no request 1.200 U, request 1.267 U
        val ohne = (0.8 * 10 + 3.2 * 20) / 60.0
        val mit = (1.2 * 10 + 3.2 * 20) / 60.0
        assertEquals(1.200000, ohne, 5e-7)
        assertEquals(1.266667, mit, 5e-7)
        assertEquals(0.066667, mit - ohne, 5e-7)
        // what the fourth version counted: the whole half hour, each minute with the basal that makes the request look
        // worst - 0.4 U/h more for 10 minutes, then at least 0.4 U/h less for 20. Less in total, so it went out
        val mehrGanzeZeit = (0 until 30).sumOf { m -> if (m < 10) 1.2 - 0.8 else maxOf(1.2 - 1.6, 1.2 - 3.2) }
        assertEquals(-4.0, mehrGanzeZeit, 1e-9)
        // the rule does not need the stored switch: a profile switch the user starts in a few minutes ends the TBR the
        // same way, and so does the next cycle
        assertEquals(true, raisesMitProfil(nichts, 1.2, 30, profilJeMinute = steigtIn10))
        // what is never above the basal of a minute still goes out: the basal of now, a real lowering, the zero TBR
        assertEquals(false, raisesMitProfil(nichts, 0.8, 30, geplant = wechselIn10, profilJeMinute = steigtIn10))
        assertEquals(false, raisesMitProfil(nichts, 0.4, 30, geplant = wechselIn10, profilJeMinute = steigtIn10))
        assertEquals(false, raisesMitProfil(nichts, 0.0, 30, geplant = wechselIn10, profilJeMinute = steigtIn10))
        assertEquals(false, raisesMitProfil(laeuftErhoeht, 1.2, 30, geplant = wechselIn10, profilJeMinute = steigtIn10)) {
            "lowering a running raise"
        }
    }

    @Test
    fun `less insulin later does not pay for more insulin before - less insulin first pays for more after it`() {
        // 1.0 U/h for 30 minutes over a basal of 0.5 U/h that rises to 1.5 U/h after 15 minutes: the same in the half
        // hour (0.500 U), but 0.125 U more in the first quarter of an hour
        val steigt: (Int) -> Double = { m -> if (m < 15) 0.5 else 1.5 }
        assertEquals(true, raisesMitProfil(nichts, 1.0, 30, profilJeMinute = steigt))
        assertEquals(0.125, (1.0 - 0.5) * 15 / 60.0, 1e-9)
        // the other way round - first 1.5 U/h, then 0.5 U/h: the same in the half hour, and at no time more
        val faellt: (Int) -> Double = { m -> if (m < 15) 1.5 else 0.5 }
        assertEquals(false, raisesMitProfil(nichts, 1.0, 30, profilJeMinute = faellt))
        // the basal falls one minute earlier: 14 minutes less and 16 minutes more - more in the half hour, as before
        assertEquals(true, raisesMitProfil(nichts, 1.0, 30) { m -> if (m < 14) 1.5 else 0.5 })
    }

    @Test
    fun `one minute above the basal is enough - and the tolerance holds in every minute`() {
        // the basal rises after ONE minute: 1.2 U/h lies above the 0.8 U/h of this one minute
        assertEquals(true, raisesMitProfil(nichts, 1.2, 30) { m -> if (m < 1) 0.8 else 1.6 })
        // from now on the basal is 1.6 U/h: a lowering
        assertEquals(false, raisesMitProfil(nichts, 1.2, 30) { 1.6 })
        // less than half a pump step above the basal is not more - in no minute
        val steigtIn10: (Int) -> Double = { m -> if (m < 10) 0.8 else 1.6 }
        assertEquals(false, raisesMitProfil(nichts, 0.82, 30, profilJeMinute = steigtIn10))
        assertEquals(true, raisesMitProfil(nichts, 0.83, 30, profilJeMinute = steigtIn10))
    }

    @Test
    fun `a running TBR - what the request saves first must cover what it gives more after it`() {
        // 1.6 U/h runs over a basal of 0.8 U/h that rises to 2.4 U/h in 12 minutes. 1.2 U/h for 30 minutes is asked
        // for: 0.4 U/h less while the running TBR would still run, 0.4 U/h more from its end until the basal rises,
        // and far less after that
        val steigtIn12: (Int) -> Double = { m -> if (m < 12) 0.8 else 2.4 }
        assertEquals(true, raisesMitProfil(TbrActuation.Current(1.6, 5), 1.2, 30, profilJeMinute = steigtIn12)) {
            "5 minutes less, then 7 minutes more - more by then, although it is far less in the half hour"
        }
        assertEquals(false, raisesMitProfil(TbrActuation.Current(1.6, 7), 1.2, 30, profilJeMinute = steigtIn12)) {
            "7 minutes less cover the 5 minutes more"
        }
        assertEquals(false, raisesMitProfil(TbrActuation.Current(1.6, 6), 1.2, 30, profilJeMinute = steigtIn12)) {
            "6 minutes less and 6 minutes more - the same by then"
        }
    }

    @Test
    fun `another profile that lies under the request first and over it later - more insulin too`() {
        // the pump runs 1.6 U/h and 1.2 U/h is asked for - a lowering. A stored switch the pump has not taken over yet
        // gives 0.8 U/h for 10 more minutes and 3.0 U/h after that. With it the request lies 0.4 U/h above the basal for
        // 10 minutes and far below it after them: less in the half hour, but more in the first 10 minutes
        val erstTief = TbrActuation.PlannedProfile(0) { m -> if (m < 10) 0.8 else 3.0 }
        assertEquals(false, raises(nichts, 1.2, 30, profilBasal = 1.6)) { "against the profile of now" }
        assertEquals(true, raises(nichts, 1.2, 30, profilBasal = 1.6, geplant = { listOf(erstTief) }))
        // the other way round - first 3.0 U/h, and 0.8 U/h from minute 15 on: 15 minutes less, then 15 minutes more
        val erstHoch = TbrActuation.PlannedProfile(0) { m -> if (m < 15) 3.0 else 0.8 }
        assertEquals(false, raises(nichts, 1.2, 30, profilBasal = 1.6, geplant = { listOf(erstHoch) }))
    }
}

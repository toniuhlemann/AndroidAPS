package app.aaps.fuse.plugin.ledger

import app.aaps.fuse.core.controller.EarlySupply
import app.aaps.fuse.core.controller.EarlySupply.MealInput
import app.aaps.fuse.core.controller.ExpectationAccount
import app.aaps.fuse.core.controller.InterventionStamp
import app.aaps.fuse.core.ledger.LedgerState
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * F02-B OVER A RESTART (Codex 05.12.2026): after a loss of the observation the account holds the scale of the last
 * valid observation. The time of that observation is part of the stored account - without it a restarted process
 * could not tell where the scale was held.
 *
 * Each case drives a running account with real cycles ([ExpectationAccount.step]), sends it through the real codec
 * (as a restart does) and compares with the same run without a restart. Made-up values: curve corners 1/2/3/4 U,
 * scale 1.5, ISF 50, glucose 100 at the marker, no insulin activity - so the observation is `(glucose - 100) / 50` U.
 */
class ObservationLossRestartTest {

    private val t0 = 1_786_000_000_000L
    private val min = 60_000L
    private val wirkung: (Double) -> Double = { t -> EarlySupply.orefActionFraction(t, 45.0, 540.0) }
    private val alle = EarlySupply.Switches(true, true, true, true)
    private val isf = 50.0
    private val bg0 = 100.0

    private fun konto(
        eingabe: MealInput = MealInput.NONE, tageszeit: Double? = 1.5, bgAmMarker: Double = bg0,
    ): ExpectationAccount.State {
        val werte = requireNotNull(ExpectationAccount.Curve.ausEckwerten(1.0, 2.0, 3.0, 4.0)).values()
        val params = requireNotNull(ExpectationAccount.Params.of(werte, 120, 75.0, 0, 0.3))
        val kurve = requireNotNull(ExpectationAccount.Curve.of(werte))
        val grund = requireNotNull(EarlySupply.Settings.of(1.0, 0.5, 20.0, 0.5, 1.5, 3.0, 10))
        return ExpectationAccount.armEarly(
            authId = t0, windowEndTs = t0 + 300 * min, params = params, settings = grund.forMeal(tageszeit, eingabe, kurve),
            switches = alle, startStable = true, nowTs = t0, bgMgdl = bgAmMarker, isfMgdlPerU = isf, unitAction = wirkung,
        )
    }

    private fun bgFuer(dU: Double) = bg0 + dU * isf

    /** What the adaptation measures the observation against at [minute]: the curve, for a meal input the announced meal. */
    private fun bezugU(s: ExpectationAccount.State, minute: Double) =
        if (s.byInput) s.phi0 * s.curve()!!.at(minute) else s.curve()!!.at(minute)

    private fun zyklus(
        s: ExpectationAccount.State, minute: Double, bg: Double,
    ): Pair<ExpectationAccount.State, ExpectationAccount.Evaluation> {
        val now = t0 + (minute * min).toLong()
        val early = ExpectationAccount.EarlyInputs(iobU = 0.0, freeIobU = 0.0, existingActionU = { 0.0 }, unitAction = wirkung)
        return ExpectationAccount.step(
            s,
            ExpectationAccount.Inputs(
                nowTs = now, ageMin = minute, bgMgdl = bg, targetMgdl = bg0, isfMgdlPerU = isf, iobTotalU = 0.0,
                activityUPerMin = 0.0, paused = false, stableNow = true, early = early,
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

    private fun episoden(k: ExpectationAccount.State?) = EpisodeBudgets().also { it.expectation = k }

    private fun datei(k: ExpectationAccount.State): JSONObject = LedgerCodec.encodeEpisodes(episoden(k)).getJSONObject("earlySupply")

    /** A restart: the account is written with the real codec and read back. Nothing may be dropped or changed. */
    private fun neustart(s: ExpectationAccount.State): ExpectationAccount.State {
        val zurueck = LedgerCodec.decodeEpisodes(LedgerCodec.encodeEpisodes(episoden(s)))
        assertFalse(zurueck.expectationDropped) { "the running account was dropped on load" }
        assertEquals(s, zurueck.expectation) { "the running account changed on load" }
        return zurueck.expectation!!
    }

    @Test
    fun `the time is in the file only after a loss - an account with a valid observation is written as before`() {
        val (vor, _) = lauf(konto(), 0.6, 40)
        val gueltig = datei(vor)
        assertFalse(gueltig.has("obsValidUntilTs"))
        val (nach, _) = zyklus(vor, 55.0, bgFuer(3.0))
        val verloren = datei(nach)
        assertEquals(t0 + 40 * min, verloren.getLong("obsValidUntilTs"))
        // the file of the lost account has this one key more, nothing else is new
        assertEquals(gueltig.keys().asSequence().toSet() + "obsValidUntilTs", verloren.keys().asSequence().toSet())
    }

    @Test
    fun `a restart after the loss changes nothing - the scale stays held, cycle by cycle`() {
        for (eingabe in listOf(MealInput.NONE, MealInput.of(60, 10.0, 180))) {
            val s0 = if (eingabe.isEmpty) konto() else konto(eingabe, tageszeit = null)
            val (vor, eVor) = lauf(s0, 0.6, 40)
            assertEquals(0.9, eVor.early!!.scaleEff, 1e-9)
            var ohne = zyklus(vor, 55.0, bgFuer(3.0)).first
            assertFalse(ohne.disturbanceValid)
            var mit = neustart(ohne)
            for (m in 60..110 step 5) {
                val name = "input ${!eingabe.isEmpty}, minute $m"
                val a = zyklus(ohne, m.toDouble(), bgFuer(3.0 + m / 10.0))
                val b = zyklus(mit, m.toDouble(), bgFuer(3.0 + m / 10.0))
                assertEquals(a.first, b.first) { name }
                assertEquals(a.second, b.second) { name }
                assertEquals(eVor.early!!.scaleEff, b.second.early!!.scaleEff, 0.0) { "$name: not held" }
                assertTrue(b.second.early!!.scaleEff < s0.phi0) { name }
                ohne = a.first
                // a restart after every cycle
                mit = neustart(b.first)
            }
        }
    }

    @Test
    fun `a restart during the gap changes nothing - the first cycle after it holds the scale of before the gap`() {
        val (vor, eVor) = lauf(konto(), 0.6, 40)
        // the process stops after minute 40 and comes back at minute 55: the stored account still has a valid observation
        val wieder = neustart(vor)
        assertFalse(datei(vor).has("obsValidUntilTs"))
        val a = zyklus(vor, 55.0, bgFuer(3.0))
        val b = zyklus(wieder, 55.0, bgFuer(3.0))
        assertEquals(a.first, b.first)
        assertEquals(a.second, b.second)
        assertFalse(b.first.disturbanceValid)
        assertEquals(t0 + 40 * min, b.first.obsValidUntilTs)
        assertEquals(eVor.early!!.scaleEff, b.second.early!!.scaleEff, 0.0)
    }

    @Test
    fun `an account that lost the observation in an older build has no time in the file - held at its last stored time`() {
        val (vor, eVor) = lauf(konto(), 0.6, 40)
        val (verloren, _) = zyklus(vor, 55.0, bgFuer(3.0))
        // what an older build writes for the same account: the same file without the key
        val json = LedgerCodec.encodeEpisodes(episoden(verloren))
        json.getJSONObject("earlySupply").remove("obsValidUntilTs")
        val geladen = LedgerCodec.decodeEpisodes(json)
        assertFalse(geladen.expectationDropped)
        val alt = geladen.expectation!!
        assertEquals(verloren.copy(obsValidUntilTs = 0L), alt)

        val (nach, e) = zyklus(alt, 60.0, bgFuer(3.5))
        assertEquals(t0 + 55 * min, nach.obsValidUntilTs) { "the last stored time is noted" }
        assertEquals(1.5 * verloren.disturbanceU / alt.curve()!!.at(55.0), e.early!!.scaleEff, 1e-12)
        assertTrue(e.early!!.scaleEff < eVor.early!!.scaleEff) { "never higher than the scale of the true last observation" }
        // from then on the time is in the file, and the next restart changes nothing
        assertEquals(t0 + 55 * min, datei(nach).getLong("obsValidUntilTs"))
        val (_, eWieder) = zyklus(neustart(nach), 65.0, bgFuer(3.5))
        assertEquals(e.early!!.scaleEff, eWieder.early!!.scaleEff, 0.0)
    }

    @Test
    fun `a time that does not fit drops the account - the rest of the file stays valid`() {
        val (vor, _) = lauf(konto(), 0.6, 40)
        val (verloren, _) = zyklus(vor, 55.0, bgFuer(3.0))
        // 0 before the marker, 1 after the last observation time, 2 zero, 3 negative, 4 with a valid observation,
        // 5 not a number
        val faelle = listOf<(JSONObject) -> Unit>(
            { it.put("obsValidUntilTs", t0 - 1) },
            { it.put("obsValidUntilTs", t0 + 55 * min + 1) },
            { it.put("obsValidUntilTs", 0L) },
            { it.put("obsValidUntilTs", -5L) },
            { it.put("disturbanceValid", true) },
            { it.put("obsValidUntilTs", "x") },
        )
        for ((i, kaputt) in faelle.withIndex()) {
            val json = LedgerCodec.encodeEpisodes(episoden(verloren))
            kaputt(json.getJSONObject("earlySupply"))
            val zurueck = LedgerCodec.decodeEpisodes(json)
            assertNull(zurueck.expectation, "case $i")
            assertTrue(zurueck.expectationDropped, "case $i")
            assertEquals(t0, zurueck.expectationDroppedAuthId, "case $i")
        }
        // the two ends of the allowed range are fine: the marker time and the last observation time
        for (grenze in listOf(t0, t0 + 55 * min)) {
            val json = LedgerCodec.encodeEpisodes(episoden(verloren))
            json.getJSONObject("earlySupply").put("obsValidUntilTs", grenze)
            assertEquals(verloren.copy(obsValidUntilTs = grenze), LedgerCodec.decodeEpisodes(json).expectation)
        }
    }

    @Test
    fun `an account whose observation was never valid goes through the file and keeps the booked scale`() {
        val s0 = konto(bgAmMarker = Double.NaN)
        assertFalse(s0.disturbanceValid)
        assertEquals(t0, datei(s0).getLong("obsValidUntilTs")) { "never valid: the marker time" }
        val wieder = neustart(s0)
        val (nach, e) = zyklus(wieder, 25.0, bgFuer(0.5))
        assertEquals(t0, nach.obsValidUntilTs)
        assertEquals(1.5, e.early!!.scaleEff, 0.0)
        assertEquals(1.5, zyklus(neustart(nach), 45.0, bgFuer(1.0)).second.early!!.scaleEff, 0.0)
    }

    @Test
    fun `the lost account goes through the whole ledger file`() {
        val (vor, _) = lauf(konto(), 0.6, 40)
        val (verloren, _) = zyklus(vor, 55.0, bgFuer(3.0))
        val e = episoden(verloren)
        val ganz = LedgerCodec.encode(LedgerState(), e, 3L, InterventionStamp("test-epoche", 1L))
        val zurueck = LedgerCodec.decode(JSONObject(ganz.toString()))
        assertEquals(verloren, zurueck.episodes.expectation)
        assertEquals(t0 + 40 * min, zurueck.episodes.expectation!!.obsValidUntilTs)
    }
}

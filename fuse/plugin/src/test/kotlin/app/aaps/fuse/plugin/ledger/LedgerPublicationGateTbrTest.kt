package app.aaps.fuse.plugin.ledger

import app.aaps.core.data.model.BS
import app.aaps.core.data.model.IDs
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.aps.APSResult
import app.aaps.core.interfaces.aps.RT
import app.aaps.fuse.core.controller.InterventionStamp
import app.aaps.fuse.core.controller.TbrActuation
import app.aaps.fuse.core.util.Sha
import app.aaps.fuse.plugin.testICfg
import app.aaps.shared.tests.TestBaseWithProfile
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * F01 (Codex review 01.12.2026): when the ledger is not durable, a ledger step throws, or the ledger holds, the
 * published result must not raise the basal delivery - with or without SMB. Before the fix the gate kept every TBR
 * field on every path, and without SMB it returned before it even looked at the failed persist: a raised TBR (for
 * example from the slow channel) left the gate although the ledger was not on disk.
 *
 * Checked up to the APSResult that AAPS really gets (`APSResult.with`), against the real store with an unwritable
 * directory. A TBR that never means more insulin than no TBR (a real lowering, the end of a raised TBR, a zero TBR
 * that does not cut a longer running zero short) must leave unchanged on every path.
 *
 * Second review the same day: the judgement must look at the DURATION too - a lowering of a running raise was held
 * back, and a shorter TBR at the same low rate (after which the pump goes back to the higher profile basal earlier)
 * went out. The judgement here therefore comes from the same function the runner calls
 * (`TbrActuation.raisesDelivery`), with the running TBR of each case; what may leave is written by hand. Made-up
 * values: profile basal 0.8 U/h, pump step 0.05 U/h.
 */
class LedgerPublicationGateTbrTest : TestBaseWithProfile() {

    private val t0 = 1_700_000_000_000L

    private enum class Weg { OK, PERSIST_FAILED, EVENTS_THROW, LATE_HOLD, NO_TREATMENT_VIEW }

    /**
     * A TBR of the RT and what runs at the pump ([laufend], `null` = nothing). [darfRaus], written by hand: may it leave
     * a withholding path? [raises] is the runner's judgement from the same function the runner calls. [unbekannt] = the
     * runner could not decide (no profile): the judgement is `null`, and only a zero TBR with a duration may leave.
     */
    private data class Tbr(
        val name: String, val laufend: TbrActuation.Current?, val rate: Double?, val dauer: Int?, val darfRaus: Boolean,
        val unbekannt: Boolean = false,
        /** The profile basal of each minute and the base basal the pump reports - they can differ (review of the second version). */
        val profil: (Int) -> Double = { 0.8 },
        val pumpBasal: Double = 0.8,
        /**
         * The other stored profiles the pump can change to (review of the third version): a temporary profile switch
         * that ends, or a switch the pump has not taken over yet. `null` = the stored switches cannot be read; then the
         * judgement is `null` like with [unbekannt], but it comes out of the real function.
         */
        val geplant: List<TbrActuation.PlannedProfile>? = emptyList(),
    ) {
        val raises: Boolean? get() = if (unbekannt) null else TbrActuation.raisesDelivery(laufend, rate, dauer, profil, pumpBasal, 0.05) { geplant }
    }

    /** A raised temporary profile gives 1.6 U/h and ends in 5 minutes; after it the basal is 0.8 U/h. */
    private val endetIn5 = listOf(TbrActuation.PlannedProfile(5) { 0.8 })

    /** The raised temporary profile is over, but the pump still runs its 1.6 U/h. */
    private val ausstehend = listOf(TbrActuation.PlannedProfile(0) { 0.8 })

    /** The basal is 0.8 U/h for 10 more minutes and 1.6 U/h after that (review of the fourth version). */
    private val steigtIn10: (Int) -> Double = { m -> if (m < 10) 0.8 else 1.6 }

    /** A stored profile switch with 3.2 U/h begins in 10 minutes. The Medtrum driver cancels a running TBR when it sets it in the pump. */
    private val wechselIn10 = listOf(TbrActuation.PlannedProfile(10) { 3.2 })

    private val tbrs = listOf(
        Tbr("no TBR", null, null, null, true),
        Tbr("zero TBR", null, 0.0, 30, true),
        Tbr("below profile", null, 0.4, 30, true),
        Tbr("profile rate", null, 0.8, 30, true),
        Tbr("above profile", null, 1.6, 30, false),
        Tbr("cancel of a running raise", TbrActuation.Current(1.6, 20), 0.0, 0, true),
        Tbr("cancel of a running zero", TbrActuation.Current(0.0, 20), 0.0, 0, false),
        Tbr("step up from a running zero", TbrActuation.Current(0.0, 20), 0.4, 30, false),
        Tbr("lowering a running raise, same duration", TbrActuation.Current(1.6, 20), 1.2, 20, true),
        Tbr("lowering a running raise, 30 minutes", TbrActuation.Current(1.6, 20), 1.2, 30, true),
        Tbr("renewing a running raise", TbrActuation.Current(1.6, 20), 1.6, 30, false),
        Tbr("same low rate, shorter", TbrActuation.Current(0.4, 30), 0.4, 10, false),
        Tbr("shorter zero", TbrActuation.Current(0.0, 30), 0.0, 10, false),
        Tbr("30-minute zero over a longer running zero", TbrActuation.Current(0.0, 60), 0.0, 30, false),
        Tbr("longer zero", TbrActuation.Current(0.0, 10), 0.0, 30, true),
        Tbr("short burst above a running raise", TbrActuation.Current(1.6, 30), 2.0, 5, false),
        Tbr("lowering with a long extension above profile", TbrActuation.Current(1.6, 5), 1.2, 30, false),
        Tbr("near profile, AAPS cancels a running lower TBR", TbrActuation.Current(0.76, 20), 0.755, 30, false),
        // review of the second version: profile basal and pump basal differ; a running percent TBR
        Tbr(
            "counter-probe 1: near the PUMP basal (0.8), profile basal 1.0", TbrActuation.Current(0.76, 20), 0.755, 30, false,
            profil = { 1.0 }, pumpBasal = 0.8,
        ),
        Tbr("cancel while the pump basal lies above the running TBR", TbrActuation.Current(1.0, 20), 0.0, 0, false, pumpBasal = 1.2),
        Tbr("lowering to the profile rate, pump basal higher", TbrActuation.Current(1.6, 20), 0.8, 30, true, pumpBasal = 1.0),
        Tbr(
            "counter-probe 2: 50 percent TBR runs, the profile basal falls", TbrActuation.Current(0.8, 60, percentOfBasal = 50.0), 0.6, 30, false,
            profil = { m -> if (m < 5) 1.6 else 0.4 }, pumpBasal = 1.6,
        ),
        Tbr(
            "absolute 0.8 runs, the profile basal falls", TbrActuation.Current(0.8, 60), 0.6, 30, true,
            profil = { m -> if (m < 5) 1.6 else 0.4 }, pumpBasal = 1.6,
        ),
        // review of the third version: a stored profile switch ends in the compared time, or the pump has not taken it over
        Tbr(
            "probe 3: the temporary profile ends in 5 minutes, between the two basal rates", null, 1.2, 30, false,
            profil = { 1.6 }, pumpBasal = 1.6, geplant = endetIn5,
        ),
        Tbr("the temporary profile ends, below both basal rates", null, 0.4, 30, true, profil = { 1.6 }, pumpBasal = 1.6, geplant = endetIn5),
        Tbr("the temporary profile ends, zero TBR", null, 0.0, 30, true, profil = { 1.6 }, pumpBasal = 1.6, geplant = endetIn5),
        Tbr(
            "the temporary profile ends, cancel of a running raise", TbrActuation.Current(2.4, 20), 0.0, 0, true,
            profil = { 1.6 }, pumpBasal = 1.6, geplant = endetIn5,
        ),
        Tbr(
            "the switch is not taken over yet, between the two basal rates", null, 1.2, 30, false,
            profil = { 1.6 }, pumpBasal = 1.6, geplant = ausstehend,
        ),
        // review of the fourth version: the TBR can end early - by the end of no minute may it have given more
        Tbr(
            "counter-probe 4: above the basal of now, the basal rises in 10 minutes and a stored switch begins then", null, 1.2, 30, false,
            profil = steigtIn10, pumpBasal = 0.8, geplant = wechselIn10,
        ),
        Tbr("above the basal of now before the basal rises, no stored switch", null, 1.2, 30, false, profil = steigtIn10, pumpBasal = 0.8),
        Tbr("at the basal of now before the basal rises", null, 0.8, 30, true, profil = steigtIn10, pumpBasal = 0.8, geplant = wechselIn10),
        Tbr("zero TBR before the basal rises", null, 0.0, 30, true, profil = steigtIn10, pumpBasal = 0.8, geplant = wechselIn10),
        Tbr(
            "lowering a running raise before the basal rises", TbrActuation.Current(1.6, 20), 1.2, 30, true,
            profil = steigtIn10, pumpBasal = 0.8, geplant = wechselIn10,
        ),
        Tbr("stored switches not readable, lowering", null, 0.4, 30, false, geplant = null),
        Tbr("stored switches not readable, zero TBR", null, 0.0, 30, true, geplant = null),
        Tbr("unknown, above profile", null, 1.6, 30, false, unbekannt = true),
        Tbr("unknown, zero TBR", null, 0.0, 30, true, unbekannt = true),
        Tbr("unknown, cancel", null, 0.0, 0, false, unbekannt = true),
    )

    private fun rt(units: Double?, tbr: Tbr) = RT(
        algorithm = APSResult.Algorithm.FUSE,
        timestamp = t0,
        reason = StringBuilder("FUSE test"),
        rate = tbr.rate,
        duration = tbr.dauer,
        units = units,
        deliverAt = units?.let { t0 },
    )

    private fun adapter(dir: File): FuseLedgerAdapter = FuseLedgerAdapter().also { it.loadOnce(dir, "epoch-a", t0) }

    /** A path the store cannot write to: a file instead of a directory as parent. */
    private fun unwritableDir(parent: File): File {
        val blockiert = File(parent, "datei-statt-verzeichnis")
        blockiert.writeText("x")
        return File(blockiert, "unter")
    }

    private fun smb(ts: Long, amount: Double, pumpId: Long) = BS(
        timestamp = ts,
        amount = amount,
        type = BS.Type.SMB,
        ids = IDs(pumpType = PumpType.GENERIC_AAPS, pumpSerial = "vs", pumpId = pumpId),
        iCfg = testICfg(),
    )

    /** The same hold as in the G2 test: a proven fact disappears from the full view (MISSING_ACCOUNTED_TREATMENT). */
    private fun haltErzeugen(a: FuseLedgerAdapter) {
        val b = smb(t0 + 5_000L, 0.30, pumpId = 4711L)
        a.onPublished("p1", 0.30, t0, 0L, 0.05, PumpType.GENERIC_AAPS.name, Sha.of("vs"))
        a.bindIdentities(listOf(b))
        a.onCycleSnapshot(listOf(LedgerFacts.fact(b)), LedgerFacts.snapshotHash(listOf(b)), t0 + 60_000L)
        a.onCycleSnapshot(emptyList(), LedgerFacts.snapshotHash(emptyList()), t0 + 120_000L)
    }

    private fun lauf(dir: File, weg: Weg, mitSmb: Boolean, tbr: Tbr): LedgerPublicationGate.Outcome {
        val a = adapter(dir)
        val units = if (mitSmb) 0.30 else null
        val ziel = if (weg == Weg.PERSIST_FAILED) unwritableDir(dir) else dir
        val expected =
            if (weg == Weg.NO_TREATMENT_VIEW) LedgerPublicationGate.Commitment.None(LedgerPublicationGate.REASON_TREATMENT_VIEW_UNAVAILABLE)
            else LedgerPublicationGate.Commitment.Proposal("p1")
        val events: () -> Unit = when (weg) {
            Weg.EVENTS_THROW      -> { { error("ledger step explodiert") } }
            Weg.LATE_HOLD         -> { { haltErzeugen(a) } }
            Weg.NO_TREATMENT_VIEW -> { {} }
            else                  -> { { if (mitSmb) a.onPublished("p1", 0.30, t0, 0L, 0.05) } }
        }
        val out = LedgerPublicationGate.publish(
            rt = rt(units, tbr), adapter = a, dir = ziel, expected = expected,
            published = InterventionStamp.Published(smbU = units, tbrChanged = true),
            tbrRaisesDelivery = tbr.raises,
            events = events,
        )
        if (weg == Weg.LATE_HOLD) assertTrue(a.view().hold) { "test setup: the ledger does not hold" }
        return out
    }

    /** What the fix promises for the TBR: every TBR leaves a path that is not withholding; else only the ones that may. */
    private fun tbrBleibt(weg: Weg, tbr: Tbr): Boolean = when (weg) {
        Weg.OK, Weg.NO_TREATMENT_VIEW -> true
        Weg.PERSIST_FAILED, Weg.EVENTS_THROW, Weg.LATE_HOLD -> tbr.rate == null || tbr.darfRaus
    }

    @Test
    fun `the runner's judgement agrees with what may leave - rate and duration`() {
        assertAll(
            "judgement",
            tbrs.filter { !it.unbekannt }.map { tbr ->
                Executable {
                    // stored switches that cannot be read: the real function cannot decide either
                    if (tbr.geplant == null) assertNull(tbr.raises) { "${tbr.name}: cannot be decided" }
                    else assertEquals(!tbr.darfRaus, tbr.raises) { "${tbr.name}: judgement of the runner" }
                }
            },
        )
    }

    @Test
    fun `matrix - no raised TBR leaves a withholding path, protective TBRs always leave, up to the APSResult`(@TempDir root: File) {
        val pruefungen = mutableListOf<Executable>()
        var n = 0
        for (weg in Weg.entries) for (mitSmb in listOf(true, false)) for (tbr in tbrs) {
            val dir = File(root, "z${n++}").also { it.mkdirs() }
            val out = lauf(dir, weg, mitSmb, tbr)
            val ergebnis = apsResultProvider().with(out.rt)
            val name = "$weg / ${if (mitSmb) "with SMB" else "no SMB"} / ${tbr.name}"
            val bleibt = tbrBleibt(weg, tbr)
            val smbBleibt = mitSmb && weg == Weg.OK
            pruefungen += Executable {
                if (tbr.rate != null && bleibt) {
                    assertTrue(ergebnis.isTempBasalRequested) { "$name: the TBR must reach AAPS" }
                    assertEquals(tbr.rate, ergebnis.rate, 1e-12) { "$name: rate" }
                    assertEquals(tbr.dauer, ergebnis.duration) { "$name: duration" }
                } else {
                    assertFalse(ergebnis.isTempBasalRequested) { "$name: no TBR may reach AAPS (rate=${out.rt.rate})" }
                }
                assertEquals(if (smbBleibt) 0.30 else 0.0, ergebnis.smb, 1e-12) { "$name: SMB" }
                val zurueckgehalten = tbr.rate != null && !bleibt
                assertEquals(zurueckgehalten, out.rt.reason.contains(LedgerPublicationGate.REASON_TBR_RAISE_WITHHELD)) {
                    "$name: reason=${out.rt.reason}"
                }
                assertEquals(weg != Weg.PERSIST_FAILED, out.sealed) { "$name: sealed" }
                // allowed = the RT left the gate unchanged
                assertEquals(!zurueckgehalten && !(mitSmb && weg != Weg.OK), out.allowed) { "$name: allowed" }
            }
        }
        assertAll("F01 matrix", pruefungen)
    }

    @Test
    fun `repeated persist failures withhold the raise every time and the hold stays`(@TempDir dir: File) {
        val a = adapter(dir)
        val erhoeht = tbrs.first { it.name == "above profile" }
        repeat(3) { i ->
            val out = LedgerPublicationGate.publish(
                rt(null, erhoeht), a, unwritableDir(File(dir, "r$i").also { it.mkdirs() }), LedgerPublicationGate.Commitment.Proposal("p$i"),
                published = InterventionStamp.Published(smbU = null, tbrChanged = true), tbrRaisesDelivery = true, events = {},
            )
            assertNull(out.rt.rate, "cycle $i: the raise went out")
            assertNull(out.rt.duration)
            assertFalse(apsResultProvider().with(out.rt).isTempBasalRequested)
            assertFalse(out.sealed)
            assertEquals("${LedgerPublicationGate.REASON_TBR_RAISE_WITHHELD}:${FuseLedgerAdapter.HOLD_REASON_PERSIST_FAILED}", out.reason)
            assertTrue(a.view().hold)
            assertTrue(a.persistFailed)
        }
    }

    @Test
    fun `after a persist failure the recovery cycle still withholds, the next one publishes the raise again`(@TempDir dir: File) {
        val a = adapter(dir)
        val erhoeht = tbrs.first { it.name == "above profile" }
        fun zyklus(ziel: File) = LedgerPublicationGate.publish(
            rt(null, erhoeht), a, ziel, LedgerPublicationGate.Commitment.Proposal("p"),
            published = InterventionStamp.Published(smbU = null, tbrChanged = true), tbrRaisesDelivery = true, events = {},
        )
        // 1: the persist fails - withheld, the hold is set
        val eins = zyklus(unwritableDir(dir))
        assertNull(eins.rt.rate)
        assertTrue(a.persistFailed)
        // 2: the disk works again - the hold from cycle 1 stands BEFORE this persist, so the raise is still withheld
        // (the runner saw the same hold at the start of the cycle); the persist clears it
        val zwei = zyklus(dir)
        assertNull(zwei.rt.rate)
        assertTrue(zwei.sealed)
        assertTrue(zwei.reason!!.contains(LedgerPublicationGate.REASON_LATE_HOLD)) { "reason=${zwei.reason}" }
        assertTrue(zwei.reason!!.contains(FuseLedgerAdapter.HOLD_REASON_PERSIST_FAILED)) { "reason=${zwei.reason}" }
        assertFalse(a.persistFailed)
        assertFalse(a.view().hold)
        // 3: durable and no hold - the raise goes out unchanged
        val drei = zyklus(dir)
        assertTrue(drei.allowed)
        assertNull(drei.reason)
        assertEquals(1.6, drei.rt.rate!!, 1e-12)
        assertTrue(apsResultProvider().with(drei.rt).isTempBasalRequested)
    }

    @Test
    fun `restart after a persist failure - nothing of the failed cycle is on disk and nothing raised went out`(@TempDir dir: File) {
        val a = adapter(dir)
        val erhoeht = tbrs.first { it.name == "above profile" }
        // 0: a normal cycle books and persists p0
        val null0 = LedgerPublicationGate.publish(
            rt(0.30, erhoeht), a, dir, LedgerPublicationGate.Commitment.Proposal("p0"),
            published = InterventionStamp.Published(smbU = 0.30, tbrChanged = true), tbrRaisesDelivery = true,
            events = { a.onPublished("p0", 0.30, t0, 0L, 0.05) },
        )
        assertTrue(null0.allowed)
        assertEquals(1.6, null0.rt.rate!!, 1e-12)
        // 1: the persist fails - SMB and raise are withheld
        val eins = LedgerPublicationGate.publish(
            rt(0.30, erhoeht), a, unwritableDir(dir), LedgerPublicationGate.Commitment.Proposal("p1"),
            published = InterventionStamp.Published(smbU = 0.30, tbrChanged = true), tbrRaisesDelivery = true,
            events = { a.onPublished("p1", 0.30, t0 + 60_000L, 0L, 0.05) },
        )
        assertNull(eins.rt.units)
        assertNull(eins.rt.rate)
        val ergebnisEins = apsResultProvider().with(eins.rt)
        assertFalse(ergebnisEins.isTempBasalRequested)
        assertEquals(0.0, ergebnisEins.smb, 1e-12)
        // the process dies here; a new process loads the last durable generation
        val b = adapter(dir)
        assertTrue(b.hasOpenProposal("p0")) { "the durable row is back" }
        assertFalse(b.hasOpenProposal("p1")) { "the failed cycle never reached the disk - and nothing of it went out" }
        assertFalse(b.view().hold) { "the failed persist is not carried over a restart" }
        // 2: the new process works normally
        val zwei = LedgerPublicationGate.publish(
            rt(null, erhoeht), b, dir, LedgerPublicationGate.Commitment.Proposal("p2"),
            published = InterventionStamp.Published(smbU = null, tbrChanged = true), tbrRaisesDelivery = true, events = {},
        )
        assertTrue(zwei.allowed)
        assertEquals(1.6, zwei.rt.rate!!, 1e-12)
    }

    @Test
    fun `ending a running raise still goes out on a failed persist`(@TempDir dir: File) {
        val a = adapter(dir)
        val abbruch = tbrs.first { it.name == "cancel of a running raise" }
        val out = LedgerPublicationGate.publish(
            rt(null, abbruch), a, unwritableDir(dir), LedgerPublicationGate.Commitment.Proposal("p"),
            published = InterventionStamp.Published(smbU = null, tbrChanged = true), tbrRaisesDelivery = false, events = {},
        )
        val ergebnis = apsResultProvider().with(out.rt)
        assertTrue(ergebnis.isTempBasalRequested)
        assertEquals(0, ergebnis.duration) { "duration 0 = cancel" }
        assertTrue(out.allowed)
        assertTrue(a.view().hold) { "and the next cycles stay held" }
    }

    /**
     * The two cases of the second review, on a failed persist without SMB, up to the APSResult:
     * 1. 1.6 U/h runs 20 more minutes, 1.2 U/h for 20 minutes is asked for - a real lowering; it must go out.
     * 2. 0.4 U/h runs 30 more minutes, 0.4 U/h for 10 minutes is asked for - the pump would go back to the higher
     *    profile basal 20 minutes earlier; it must be withheld.
     */
    @Test
    fun `the two cases of the second review - the lowering goes out, the shorter low TBR is withheld`(@TempDir dir: File) {
        val absenkung = tbrs.first { it.name == "lowering a running raise, same duration" }
        val kuerzer = tbrs.first { it.name == "same low rate, shorter" }
        assertEquals(false, absenkung.raises)
        assertEquals(true, kuerzer.raises)
        fun mitFehlschlag(tbr: Tbr, unter: String) = LedgerPublicationGate.publish(
            rt(null, tbr), adapter(File(dir, unter).also { it.mkdirs() }), unwritableDir(File(dir, "$unter-x").also { it.mkdirs() }),
            LedgerPublicationGate.Commitment.Proposal("p"),
            published = InterventionStamp.Published(smbU = null, tbrChanged = true), tbrRaisesDelivery = tbr.raises, events = {},
        )
        val eins = apsResultProvider().with(mitFehlschlag(absenkung, "eins").rt)
        assertTrue(eins.isTempBasalRequested) { "the lowering must reach AAPS" }
        assertEquals(1.2, eins.rate, 1e-12)
        assertEquals(20, eins.duration)
        val zweiOut = mitFehlschlag(kuerzer, "zwei")
        assertFalse(apsResultProvider().with(zweiOut.rt).isTempBasalRequested) { "the shorter low TBR must not reach AAPS" }
        assertTrue(zweiOut.rt.reason.contains(LedgerPublicationGate.REASON_TBR_RAISE_WITHHELD))
    }

    /**
     * The two counter-probes of the review of the second version (`F01V2Probe`: `profile_1_pump_base_08` and
     * `percent50_profile_falls`), on a failed persist without SMB, up to the APSResult. Both went out before:
     * 1. the profile basal is 1.0 U/h and the pump reports 0.8 U/h; 0.76 U/h runs, 0.755 U/h is asked for. AAPS cancels
     *    against the base basal of the PUMP, and the pump goes back to 0.8 U/h.
     * 2. a 50 percent TBR runs 60 more minutes and the profile basal falls from 1.6 to 0.4 U/h in 5 minutes; 0.6 U/h
     *    for 30 minutes is asked for - 0.500 U instead of 0.250 U in the hour.
     */
    @Test
    fun `the two counter-probes of the review of the second version are withheld`(@TempDir dir: File) {
        val pumpenbasal = tbrs.first { it.name.startsWith("counter-probe 1") }
        val prozent = tbrs.first { it.name.startsWith("counter-probe 2") }
        // what the second version judged: against the profile basal alone, and the running TBR as a fixed rate
        val keins: (Int) -> List<TbrActuation.PlannedProfile>? = { emptyList() }
        assertEquals(false, TbrActuation.raisesDelivery(pumpenbasal.laufend, 0.755, 30, pumpenbasal.profil, Double.NaN, 0.05, keins)) {
            "without the pump basal the probe is not the one of the review"
        }
        assertEquals(false, TbrActuation.raisesDelivery(TbrActuation.Current(0.8, 60), 0.6, 30, prozent.profil, 1.6, 0.05, keins)) {
            "as a fixed rate the probe is not the one of the review"
        }
        // 0.250 U against 0.500 U, as the review counted it
        val ohne = (0 until 60).sumOf { m -> prozent.profil(m) * 0.5 } / 60.0
        val mit = (0 until 60).sumOf { m -> if (m < 30) 0.6 else prozent.profil(m) } / 60.0
        assertEquals(0.250, ohne, 1e-9)
        assertEquals(0.500, mit, 1e-9)
        for ((i, tbr) in listOf(pumpenbasal, prozent).withIndex()) {
            assertEquals(true, tbr.raises) { tbr.name }
            val out = LedgerPublicationGate.publish(
                rt(null, tbr), adapter(File(dir, "a$i").also { it.mkdirs() }), unwritableDir(File(dir, "x$i").also { it.mkdirs() }),
                LedgerPublicationGate.Commitment.Proposal("p"),
                published = InterventionStamp.Published(smbU = null, tbrChanged = true), tbrRaisesDelivery = tbr.raises, events = {},
            )
            assertFalse(apsResultProvider().with(out.rt).isTempBasalRequested) { "${tbr.name}: must not reach AAPS" }
            assertTrue(out.rt.reason.contains(LedgerPublicationGate.REASON_TBR_RAISE_WITHHELD)) { tbr.name }
        }
    }

    /**
     * The probe of the review of the third version (`F01V3Probe`: `temporary_profile_end_missing`), on a failed persist
     * without SMB, up to the APSResult: a raised temporary profile gives 1.6 U/h for 5 more minutes, after it the basal
     * is 0.8 U/h. 1.2 U/h for 30 minutes is asked for - 0.600 U instead of 0.467 U in the half hour. It went out
     * before, because the basal of every later minute came from the profile of now. A real lowering below both basal
     * rates must still go out, and so must a zero TBR when the stored switches cannot be read.
     */
    @Test
    fun `the probe of the review of the third version is withheld - a real lowering still goes out`(@TempDir dir: File) {
        val probe = tbrs.first { it.name.startsWith("probe 3") }
        val absenkung = tbrs.first { it.name == "the temporary profile ends, below both basal rates" }
        val unlesbarAbsenkung = tbrs.first { it.name == "stored switches not readable, lowering" }
        val unlesbarNull = tbrs.first { it.name == "stored switches not readable, zero TBR" }
        // what the third version judged: the profile of now for all 30 minutes
        assertEquals(false, TbrActuation.raisesDelivery(probe.laufend, probe.rate, probe.dauer, probe.profil, probe.pumpBasal, 0.05) { emptyList() }) {
            "without the stored switch the probe is not the one of the review"
        }
        // 0.467 U against 0.600 U, as the review counted it
        assertEquals(0.467, (0 until 30).sumOf { m -> if (m < 5) 1.6 else 0.8 } / 60.0, 5e-4)
        assertEquals(0.600, 1.2 * 30 / 60.0, 1e-9)
        assertEquals(true, probe.raises)
        assertEquals(false, absenkung.raises)
        assertNull(unlesbarAbsenkung.raises)
        assertNull(unlesbarNull.raises)
        fun mitFehlschlag(tbr: Tbr, unter: String) = LedgerPublicationGate.publish(
            rt(null, tbr), adapter(File(dir, unter).also { it.mkdirs() }), unwritableDir(File(dir, "$unter-x").also { it.mkdirs() }),
            LedgerPublicationGate.Commitment.Proposal("p"),
            published = InterventionStamp.Published(smbU = null, tbrChanged = true), tbrRaisesDelivery = tbr.raises, events = {},
        )
        for ((i, tbr) in listOf(probe, unlesbarAbsenkung).withIndex()) {
            val out = mitFehlschlag(tbr, "zurueck$i")
            assertFalse(apsResultProvider().with(out.rt).isTempBasalRequested) { "${tbr.name}: must not reach AAPS" }
            assertTrue(out.rt.reason.contains(LedgerPublicationGate.REASON_TBR_RAISE_WITHHELD)) { tbr.name }
        }
        val gesenkt = apsResultProvider().with(mitFehlschlag(absenkung, "absenkung").rt)
        assertTrue(gesenkt.isTempBasalRequested) { "the lowering must reach AAPS" }
        assertEquals(0.4, gesenkt.rate, 1e-12)
        assertEquals(30, gesenkt.duration)
        val schutzNull = apsResultProvider().with(mitFehlschlag(unlesbarNull, "null").rt)
        assertTrue(schutzNull.isTempBasalRequested) { "the zero TBR must reach AAPS" }
        assertEquals(0.0, schutzNull.rate, 1e-12)
        assertEquals(30, schutzNull.duration)
    }

    /**
     * The counter-probe of the review of the fourth version (`F01V4Probe`: `driver_cancels_at_profile_change`), on a
     * failed persist without SMB, up to the APSResult: the basal is 0.8 U/h for 10 more minutes and 1.6 U/h after that,
     * and a stored profile switch with 3.2 U/h begins in 10 minutes. 1.2 U/h for 30 minutes is asked for. Over the half
     * hour it gives less than no request with every basal, so it went out before. But the Medtrum driver cancels a
     * running TBR when it sets the other profile in the pump: then the TBR ends after 10 minutes and has given 0.067 U
     * more (1.267 U instead of 1.200 U in the half hour). The same request without a stored switch is withheld too - a
     * TBR can end early for other reasons. A request that is never above the basal of a minute must still go out.
     */
    @Test
    fun `the counter-probe of the review of the fourth version is withheld - a real lowering still goes out`(@TempDir dir: File) {
        val probe = tbrs.first { it.name.startsWith("counter-probe 4") }
        val ohneWechsel = tbrs.first { it.name == "above the basal of now before the basal rises, no stored switch" }
        val absenkung = tbrs.first { it.name == "lowering a running raise before the basal rises" }
        val nullTbr = tbrs.first { it.name == "zero TBR before the basal rises" }
        // 1.200 U against 1.267 U, as the review counted it: the TBR ends when the other profile is set after 10 minutes
        val ohne = (0 until 30).sumOf { m -> if (m < 10) probe.profil(m) else 3.2 } / 60.0
        val mit = (0 until 30).sumOf { m -> if (m < 10) 1.2 else 3.2 } / 60.0
        assertEquals(1.200000, ohne, 5e-7)
        assertEquals(1.266667, mit, 5e-7)
        // what the fourth version counted: the whole half hour, each minute with the basal that makes the request look
        // worst. That is less in total - so the request went out
        val mehrGanzeZeit = (0 until 30).sumOf { m -> if (m < 10) 1.2 - probe.profil(m) else maxOf(1.2 - probe.profil(m), 1.2 - 3.2) }
        assertTrue(mehrGanzeZeit < 0.0) { "test setup: over the whole time the probe must give less, sum=$mehrGanzeZeit" }
        assertEquals(true, probe.raises)
        assertEquals(true, ohneWechsel.raises) { "the rule does not need the stored switch" }
        assertEquals(false, absenkung.raises)
        assertEquals(false, nullTbr.raises)
        fun mitFehlschlag(tbr: Tbr, unter: String) = LedgerPublicationGate.publish(
            rt(null, tbr), adapter(File(dir, unter).also { it.mkdirs() }), unwritableDir(File(dir, "$unter-x").also { it.mkdirs() }),
            LedgerPublicationGate.Commitment.Proposal("p"),
            published = InterventionStamp.Published(smbU = null, tbrChanged = true), tbrRaisesDelivery = tbr.raises, events = {},
        )
        for ((i, tbr) in listOf(probe, ohneWechsel).withIndex()) {
            val out = mitFehlschlag(tbr, "zurueck$i")
            assertFalse(out.sealed) { "${tbr.name}: test setup - the persist must fail" }
            assertNull(out.rt.rate) { "${tbr.name}: rate" }
            assertNull(out.rt.duration) { "${tbr.name}: duration" }
            assertFalse(apsResultProvider().with(out.rt).isTempBasalRequested) { "${tbr.name}: must not reach AAPS" }
            assertTrue(out.rt.reason.contains(LedgerPublicationGate.REASON_TBR_RAISE_WITHHELD)) { tbr.name }
        }
        val gesenkt = apsResultProvider().with(mitFehlschlag(absenkung, "absenkung").rt)
        assertTrue(gesenkt.isTempBasalRequested) { "the lowering must reach AAPS" }
        assertEquals(1.2, gesenkt.rate, 1e-12)
        assertEquals(30, gesenkt.duration)
        val schutzNull = apsResultProvider().with(mitFehlschlag(nullTbr, "null").rt)
        assertTrue(schutzNull.isTempBasalRequested) { "the zero TBR must reach AAPS" }
        assertEquals(0.0, schutzNull.rate, 1e-12)
        assertEquals(30, schutzNull.duration)
    }
}

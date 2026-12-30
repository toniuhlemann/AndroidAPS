package app.aaps.fuse.plugin.ledger

import app.aaps.fuse.core.controller.InterventionStamp
import app.aaps.core.data.model.BS
import app.aaps.core.data.model.IDs
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.aps.APSResult
import app.aaps.core.interfaces.aps.RT
import app.aaps.fuse.core.util.Sha
import app.aaps.fuse.plugin.testICfg
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * PUBLIKATIONS-GATING (Audit 2d273cb, REG-01a): kein Pfad darf bei
 * nicht-durablem Ledger positive units publizieren. Getestet gegen den
 * ECHTEN Store mit einem unbeschreibbaren Verzeichnis - der Store-Test
 * allein beweist nur `false`, nicht die gesperrte Publikation (Codex 4.4).
 */
class LedgerPublicationGateTest {

    private val t0 = 1_700_000_000_000L

    /** RT mit SMB UND Safety-TBR (Null-Temp) - genau die Kombination, bei
     *  der das Gating nur die eine Haelfte entfernen darf. */
    private fun rtWithSmb() = RT(
        algorithm = APSResult.Algorithm.FUSE,
        timestamp = t0,
        reason = StringBuilder("FUSE test"),
        rate = 0.0,
        duration = 30,
        units = 0.30,
        deliverAt = t0,
        smbAllowed = true,
    )

    private fun loadedAdapter(dir: File): FuseLedgerAdapter =
        FuseLedgerAdapter().also { it.loadOnce(dir, "epoch-a", t0) }

    /** Ein Pfad, in den der Store nicht schreiben kann: Datei statt
     *  Verzeichnis als Elternteil. */
    private fun unwritableDir(parent: File): File {
        val blockiert = File(parent, "datei-statt-verzeichnis")
        blockiert.writeText("x")
        return File(blockiert, "unter")
    }

    /** Der Regelfall: dieser Zyklus bucht "p1". */
    private val bucht = LedgerPublicationGate.Commitment.Proposal("p1")

    @Test
    fun `erfolgreicher Persist publiziert die units unveraendert`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val rt = rtWithSmb()
        val out = LedgerPublicationGate.publish(rt, a, dir, bucht, published = InterventionStamp.Published(smbU = null, tbrChanged = false), tbrRaisesDelivery = false, events = {
            a.onPublished("p1", 0.30, t0, 0L, 0.05)
        })
        assertEquals(0.30, out.rt.units!!, 1e-12)
        assertEquals(t0, out.rt.deliverAt)
        assertEquals(true, out.rt.smbAllowed)
        assertFalse(out.rt.reason.contains(FuseLedgerAdapter.HOLD_REASON_PERSIST_FAILED))
        // Der Vorschlag steht in der Datei, BEVOR das RT zurueckkommt.
        assertTrue(File(dir, FuseLedgerStore.FILE_NAME).exists())
        assertFalse(a.view().hold)
    }

    /**
     * L3 (Gegenproben-Audit 09.08.2026): PERSIST-VOR-PUBLIKATION IST EIN
     * DATEIVERTRAG, KEINE DATEIEXISTENZ.
     *
     * Vorher pruefte jeder Test dieser Klasse nur `File(...).exists()`. Die
     * Datei existiert aber schon, wenn irgendein frueherer Zyklus geschrieben
     * hat - sie beweist nicht, dass DIESER Vorschlag mit DIESER Menge drin
     * steht. Zoege ein Refactoring den Persist vor den Events-Block, wuerde
     * eine Generation OHNE die frische Zeile geschrieben, ein Prozesstod
     * danach startete formal sauber ohne Hold, und derselbe Betrag wuerde
     * erneut finanziert - genau der Pfad, gegen den dieses Gate gebaut ist.
     *
     * Dieser Test liest die Datei zurueck und faellt bei vertauschter
     * Reihenfolge, weil die Zeile dann fehlt.
     */
    @Test
    fun `nach der Publikation steht die Zeile mit ihrer Menge in der Datei`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val out = LedgerPublicationGate.publish(rtWithSmb(), a, dir, bucht, published = InterventionStamp.Published(smbU = null, tbrChanged = false), tbrRaisesDelivery = false, events = {
            a.onPublished("p1", 0.30, t0, 0L, 0.05)
        })
        assertEquals(0.30, out.rt.units!!, 1e-12) { "Ausgangslage: die Menge ging hinaus" }

        val roh = File(dir, FuseLedgerStore.FILE_NAME).readText()
        val decoded = LedgerCodec.decode(org.json.JSONObject(roh))

        val zeile = decoded.state.entries["p1"]
        assertNotNull(zeile) {
            "die publizierte Zeile MUSS in der geschriebenen Generation stehen - " +
                "sonst wurde persistiert, bevor sie gebucht war"
        }
        assertEquals(0.30, zeile!!.grossLiabilityU, 1e-12) {
            "und zwar mit ihrer Menge, nicht nur als leere Huelle"
        }
        assertTrue(decoded.revision > 0L) { "die Generation muss mitgeschrieben sein" }
    }

    @Test
    fun `Persist-Fehlschlag entfernt units und deliverAt, TBR und Grund bleiben`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val out = LedgerPublicationGate.publish(rtWithSmb(), a, unwritableDir(dir), bucht, published = InterventionStamp.Published(smbU = null, tbrChanged = false), tbrRaisesDelivery = false, events = {
            a.onPublished("p1", 0.30, t0, 0L, 0.05)
        })
        assertNull(out.rt.units)
        assertNull(out.rt.deliverAt)
        // Nur Anzeige (SMB-Dreieck von AAPS): dieser Zyklus gibt keinen SMB hinaus.
        assertEquals(false, out.rt.smbAllowed)
        // Die Safety-TBR darf NICHT mit verloren gehen.
        assertEquals(0.0, out.rt.rate!!, 1e-12)
        assertEquals(30, out.rt.duration)
        assertTrue(out.rt.reason.endsWith(" | " + FuseLedgerAdapter.HOLD_REASON_PERSIST_FAILED))
        // Sticky: kuenftige Zyklen sind ueber view().hold zu, bis der
        // Ledger wieder durabel ist.
        assertTrue(a.view().hold)
        assertEquals(FuseLedgerAdapter.HOLD_REASON_PERSIST_FAILED, a.view().holdReason)
        // Die Verbindlichkeit bleibt im Speicher stehen (konservativ) -
        // publiziert wurde sie nur nicht.
        assertEquals(0.30, a.view().transportCommitmentU, 1e-12)
    }

    @Test
    fun `Wurf in den Ledger-Schritten entfernt units auch bei erfolgreichem Persist`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        var gesehen: Throwable? = null
        val out = LedgerPublicationGate.publish(
            rtWithSmb(), a, dir, bucht,
            published = InterventionStamp.Published(smbU = null, tbrChanged = false),
            tbrRaisesDelivery = false,
            events = { error("ledger step explodiert") },
            onError = { gesehen = it },
        )
        assertNull(out.rt.units)
        assertNull(out.rt.deliverAt)
        assertTrue(out.rt.reason.endsWith(FuseLedgerAdapter.HOLD_REASON_PERSIST_FAILED))
        assertNotNull(gesehen)
        // Der Persist lief trotzdem: der letzte konsistente Stand liegt auf
        // Platte, und weil er durabel ist, sperrt NUR dieser Zyklus.
        assertTrue(File(dir, FuseLedgerStore.FILE_NAME).exists())
        assertFalse(a.view().hold)
    }

    // ---- G2 (Codex-Adjudication bae885f1): Hold im SELBEN Zyklus ----------

    private fun smb(ts: Long, amount: Double, pumpId: Long) = BS(
        timestamp = ts,
        amount = amount,
        type = BS.Type.SMB,
        ids = IDs(pumpType = PumpType.GENERIC_AAPS, pumpSerial = "vs", pumpId = pumpId),
        iCfg = testICfg(),
    )

    /**
     * DER G2-Repro: die Reconciliation entdeckt WAEHREND der Events einen
     * Hold (hier MISSING_ACCOUNTED_TREATMENT - der zuvor nachgewiesene Fakt
     * fehlt in der neuen Vollsicht), der Persist gelingt - und das Gate gab
     * das positive RT trotzdem unveraendert zurueck. Der Hold griff erst im
     * NAECHSTEN Zyklus, also eine Dosis zu spaet.
     */
    @Test
    fun `G2 ein waehrend der Events entdeckter Hold strippt den SMB im selben Zyklus`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val b = smb(t0 + 5_000L, 0.30, pumpId = 4711L)
        val out = LedgerPublicationGate.publish(rtWithSmb(), a, dir, bucht, published = InterventionStamp.Published(smbU = null, tbrChanged = false), tbrRaisesDelivery = false, events = {
            a.onPublished("p1", 0.30, t0, 0L, 0.05, PumpType.GENERIC_AAPS.name, Sha.of("vs"))
            a.bindIdentities(listOf(b))
            // Erst nachgewiesen ...
            a.onCycleSnapshot(listOf(LedgerFacts.fact(b)), LedgerFacts.snapshotHash(listOf(b)), t0 + 60_000L)
            // ... dann aus der Vollsicht verschwunden: MISSING_ACCOUNTED_TREATMENT.
            a.onCycleSnapshot(emptyList(), LedgerFacts.snapshotHash(emptyList()), t0 + 120_000L)
        })
        assertTrue(a.view().hold, "der Ledger haelt nicht - Testaufbau falsch")
        assertNull(out.rt.units, "der SMB wurde trotz Hold publiziert")
        assertNull(out.rt.deliverAt)
        // Die Safety-TBR bleibt, wie bei den anderen Strip-Pfaden.
        assertEquals(0.0, out.rt.rate!!, 1e-12)
        assertEquals(30, out.rt.duration)
        assertTrue(out.rt.reason.contains(LedgerPublicationGate.REASON_LATE_HOLD), "reason=${out.rt.reason}")
        // Der Persist selbst war erfolgreich - es ist KEIN Persist-Fehlschlag.
        assertFalse(a.persistFailed)
    }

    @Test
    fun `RT ohne units bleibt unveraendert aber ein Persist-Fehlschlag sperrt kuenftige Zyklen`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val rt = RT(
            algorithm = APSResult.Algorithm.FUSE,
            timestamp = t0,
            reason = StringBuilder("FUSE test"),
            rate = 0.0,
            duration = 30,
        )
        // Ohne units zieht das Gate den Commitment gar nicht heran.
        val out = LedgerPublicationGate.publish(rt, a, unwritableDir(dir), bucht, published = InterventionStamp.Published(smbU = null, tbrChanged = false), tbrRaisesDelivery = false, events = {})
        // Nichts zu entfernen - dasselbe Objekt kommt zurueck ...
        assertSame(rt, out.rt)
        assertEquals(0.0, out.rt.rate!!, 1e-12)
        // ... aber der naechste Zyklus ist ueber den Hold gedeckelt.
        assertTrue(a.view().hold)
        assertEquals(FuseLedgerAdapter.HOLD_REASON_PERSIST_FAILED, a.view().holdReason)
    }

    // ---- B0a: die Haftung muss ENTSTANDEN sein, nicht nur beabsichtigt ----

    /**
     * DER KERN VON B0a. Ereignisse und Persist laufen fehlerfrei - es entsteht
     * nur keine Zeile. Vorher schloss das Gate aus "kein Fehler" auf "Haftung
     * gebucht" und gab die Menge frei. Ein SMB waere hinausgegangen, dessen
     * Verbindlichkeit in keinem Buch steht.
     */
    @Test
    fun `ohne gebuchtes Proposal gehen keine units hinaus`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val out = LedgerPublicationGate.publish(rtWithSmb(), a, dir, bucht, published = InterventionStamp.Published(smbU = null, tbrChanged = false), tbrRaisesDelivery = false, events = { /* nichts gebucht */ })

        assertNull(out.rt.units, "units ohne jede gebuchte Haftung publiziert")
        assertNull(out.rt.deliverAt)
        // Safety-TBR bleibt - wie bei jedem anderen Strip-Pfad.
        assertEquals(0.0, out.rt.rate!!, 1e-12)
        assertEquals(30, out.rt.duration)
        assertTrue(out.rt.reason.contains(LedgerPublicationGate.REASON_PROPOSAL_MISSING), "reason=${out.rt.reason}")
        // Und es darf auch kein Phantom-Commitment entstanden sein.
        assertEquals(0.0, a.view().transportCommitmentU, 1e-12)
        assertFalse(a.view().hold, "ein fehlender Vorschlag ist kein Ledger-Hold")
    }

    /** Die Gegenprobe: eine ANDERE als die erwartete Zeile zaehlt nicht. */
    @Test
    fun `eine fremde gebuchte Zeile ersetzt die erwartete nicht`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val out = LedgerPublicationGate.publish(rtWithSmb(), a, dir, bucht, published = InterventionStamp.Published(smbU = null, tbrChanged = false), tbrRaisesDelivery = false, events = {
            a.onPublished("EIN-ANDERER", 0.30, t0, 0L, 0.05)
        })
        assertNull(out.rt.units)
        assertTrue(out.rt.reason.contains(LedgerPublicationGate.REASON_PROPOSAL_MISSING))
        // Die fremde Zeile haftet weiter - sie ist ja gebucht.
        assertEquals(0.30, a.view().transportCommitmentU, 1e-12)
    }

    /**
     * `Commitment.None`: der Aufrufer weiss selbst, dass er nichts buchen
     * kann (B0a: fehlende Behandlungs-Vollsicht). Dann darf keine Menge
     * hinausgehen, und der Grund muss der seine sein.
     */
    @Test
    fun `ein Zyklus ohne Buchungsabsicht publiziert keine units`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val out = LedgerPublicationGate.publish(
            rtWithSmb(), a, dir,
            LedgerPublicationGate.Commitment.None(LedgerPublicationGate.REASON_TREATMENT_VIEW_UNAVAILABLE),
            published = InterventionStamp.Published(smbU = null, tbrChanged = false),
            tbrRaisesDelivery = false,
            events = { /* bewusst kein onPublished */ },
        )
        assertNull(out.rt.units)
        assertNull(out.rt.deliverAt)
        assertEquals(0.0, out.rt.rate!!, 1e-12)
        assertEquals(30, out.rt.duration)
        assertTrue(
            out.rt.reason.endsWith(" | " + LedgerPublicationGate.REASON_TREATMENT_VIEW_UNAVAILABLE),
            "reason=${out.rt.reason}",
        )
        assertEquals(0.0, a.view().transportCommitmentU, 1e-12)
        assertFalse(a.view().hold)
        // Der Persist lief trotzdem - die Reconciliation dieses Zyklus gehoert
        // auf Platte, auch wenn nicht dosiert wird.
        assertTrue(File(dir, FuseLedgerStore.FILE_NAME).exists())
    }

    // ---- die Buchungsentscheidung des Zyklus (B0a) ------------------------

    /**
     * Die vier Kombinationen aus "Menge da?" und "Vollsicht da?".
     *
     * Nur EINE davon darf dosieren, und genau eine darf nicht buchen. Der
     * Livepfad leitet den events-Block aus demselben Ergebnis ab, damit die
     * beiden Bedingungen nicht auseinanderlaufen koennen.
     */
    @Test
    fun `ohne Vollsicht wird eine Menge nicht gebucht - mit Vollsicht schon`() {
        val mitMenge = 0.30
        assertEquals(
            LedgerPublicationGate.Commitment.Proposal("c1"),
            LedgerPublicationGate.commitmentOf(mitMenge, treatmentViewPresent = true, proposalId = "c1"),
        )
        assertEquals(
            LedgerPublicationGate.Commitment.None(LedgerPublicationGate.REASON_TREATMENT_VIEW_UNAVAILABLE),
            LedgerPublicationGate.commitmentOf(mitMenge, treatmentViewPresent = false, proposalId = "c1"),
        )
        // Ohne Menge ist die Vollsicht fuer die PUBLIKATION belanglos - es gibt
        // nichts zu schuetzen, und der Zyklus soll seine Reconciliation
        // trotzdem fahren duerfen.
        assertEquals(
            LedgerPublicationGate.Commitment.Proposal("c1"),
            LedgerPublicationGate.commitmentOf(null, treatmentViewPresent = true, proposalId = "c1"),
        )
        assertEquals(
            LedgerPublicationGate.Commitment.Proposal("c1"),
            LedgerPublicationGate.commitmentOf(null, treatmentViewPresent = false, proposalId = "c1"),
        )
    }

    /** Der Live-Fall end-to-end durch das Gate: Menge gerechnet, Vollsicht
     *  fehlt, nichts gebucht - keine Dosis, keine Haftung, TBR bleibt. */
    @Test
    fun `fehlende Vollsicht - Menge gerechnet, nichts publiziert, nichts gebucht`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val rt = rtWithSmb()
        val expected = LedgerPublicationGate.commitmentOf(rt.units, treatmentViewPresent = false, proposalId = "p1")
        val out = LedgerPublicationGate.publish(rt, a, dir, expected, published = InterventionStamp.Published(smbU = null, tbrChanged = false), tbrRaisesDelivery = false, events = {
            // Der Livepfad bucht in diesem Fall NICHT - abgeleitet aus `expected`.
            if (expected is LedgerPublicationGate.Commitment.Proposal) a.onPublished("p1", 0.30, t0, 0L, 0.05)
        })

        assertNull(out.rt.units)
        assertNull(out.rt.deliverAt)
        assertEquals(0.0, out.rt.rate!!, 1e-12)
        assertEquals(30, out.rt.duration)
        assertTrue(out.rt.reason.endsWith(" | " + LedgerPublicationGate.REASON_TREATMENT_VIEW_UNAVAILABLE))
        assertEquals(0.0, a.view().transportCommitmentU, 1e-12)
        assertFalse(a.hasOpenProposal("p1"), "es darf keine Zeile entstanden sein")
        assertFalse(a.view().hold, "eine fehlende Vollsicht ist kein Hold - der naechste Zyklus darf wieder")
    }

    /** Und die Gegenprobe mit Vollsicht: derselbe Aufbau dosiert. */
    @Test
    fun `vorhandene Vollsicht - dieselbe Menge geht hinaus und ist gebucht`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val rt = rtWithSmb()
        val expected = LedgerPublicationGate.commitmentOf(rt.units, treatmentViewPresent = true, proposalId = "p1")
        val out = LedgerPublicationGate.publish(rt, a, dir, expected, published = InterventionStamp.Published(smbU = null, tbrChanged = false), tbrRaisesDelivery = false, events = {
            if (expected is LedgerPublicationGate.Commitment.Proposal) a.onPublished("p1", 0.30, t0, 0L, 0.05)
        })

        assertEquals(0.30, out.rt.units!!, 1e-12)
        assertEquals(t0, out.rt.deliverAt)
        assertTrue(a.hasOpenProposal("p1"))
        assertEquals(0.30, a.view().transportCommitmentU, 1e-12)
    }

    // ---- B0c: der Befund als DATEN, und seine Rangfolge -------------------

    /**
     * Das Ergebnis muss ohne Textzerlegung auswertbar sein. Ein Grund, den
     * eine Auswertung aus dem `reason`-Text parsen muss, ist kein Zustand,
     * sondern eine Vermutung ueber einen.
     */
    @Test
    fun `das Gate liefert Freigabe und Grund als Daten`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val durch = LedgerPublicationGate.publish(rtWithSmb(), a, dir, bucht, published = InterventionStamp.Published(smbU = null, tbrChanged = false), tbrRaisesDelivery = false, events = {
            a.onPublished("p1", 0.30, t0, 0L, 0.05)
        })
        assertTrue(durch.allowed)
        assertNull(durch.reason)

        // Bewusst eine ANDERE Id: derselbe Adapter traegt "p1" jetzt, und ein
        // zweiter auf demselben Verzeichnis wuerde sie mitladen - der Test
        // waere dann aus dem falschen Grund gruen.
        val gestrippt = LedgerPublicationGate.publish(
            rtWithSmb(), a, dir, LedgerPublicationGate.Commitment.Proposal("nie-gebucht"),
            published = InterventionStamp.Published(smbU = null, tbrChanged = false), tbrRaisesDelivery = false, events = { },
        )
        assertFalse(gestrippt.allowed)
        assertTrue(gestrippt.reason!!.startsWith(LedgerPublicationGate.REASON_PROPOSAL_MISSING))
    }

    /** Ohne units gibt es nichts zu schuetzen - das ist `allowed` OHNE Grund. */
    @Test
    fun `ein Zyklus ohne Menge ist freigegeben und nennt keinen Grund`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val rt = RT(
            algorithm = APSResult.Algorithm.FUSE, timestamp = t0,
            reason = StringBuilder("FUSE test"), rate = 0.0, duration = 30,
        )
        val out = LedgerPublicationGate.publish(rt, a, dir, bucht, published = InterventionStamp.Published(smbU = null, tbrChanged = false), tbrRaisesDelivery = false, events = {})
        assertTrue(out.allowed)
        assertNull(out.reason)
    }

    /**
     * RANGFOLGE: treffen ein Persist-Fehlschlag UND eine fehlende Vollsicht
     * zusammen, gewinnt diagnostisch PERSIST_FAILED.
     *
     * Beide Wege entfernen dieselbe Menge - die Dosierung ist unberuehrt. Aber
     * der nicht durable Ledger ist der schwerwiegendere Befund: er sperrt ueber
     * `persistFailed` auch die FOLGEZYKLEN, waehrend die fehlende Vollsicht nur
     * diesen einen betrifft. Truege der Trail hier den harmloseren Grund, wuerde
     * eine Auswertung die Ursache der Folgesperren nicht finden.
     */
    @Test
    fun `Persist-Fehlschlag gewinnt gegen fehlende Vollsicht`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val ohneVollsicht = LedgerPublicationGate.Commitment.None(
            LedgerPublicationGate.REASON_TREATMENT_VIEW_UNAVAILABLE
        )
        val out = LedgerPublicationGate.publish(rtWithSmb(), a, unwritableDir(dir), ohneVollsicht, published = InterventionStamp.Published(smbU = null, tbrChanged = false), tbrRaisesDelivery = false, events = {})

        assertFalse(out.allowed)
        assertEquals(FuseLedgerAdapter.HOLD_REASON_PERSIST_FAILED, out.reason)
        // Die Menge ist so oder so weg - die Rangfolge aendert nur die Diagnose.
        assertNull(out.rt.units)
        assertEquals(0.0, out.rt.rate!!, 1e-12)
    }

    /** Und ohne Persist-Fehlschlag bleibt es beim Grund des Aufrufers. */
    @Test
    fun `ohne Persist-Fehlschlag nennt das Gate die fehlende Vollsicht`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val out = LedgerPublicationGate.publish(
            rtWithSmb(), a, dir,
            LedgerPublicationGate.Commitment.None(LedgerPublicationGate.REASON_TREATMENT_VIEW_UNAVAILABLE),
            published = InterventionStamp.Published(smbU = null, tbrChanged = false),
            tbrRaisesDelivery = false,
            events = {},
        )
        assertFalse(out.allowed)
        assertEquals(LedgerPublicationGate.REASON_TREATMENT_VIEW_UNAVAILABLE, out.reason)
    }

    @Test
    fun `hasOpenProposal kennt nur offene Zeilen`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        assertFalse(a.hasOpenProposal("p1"))
        a.onPublished("p1", 0.30, t0, 0L, 0.05, PumpType.GENERIC_AAPS.name, Sha.of("vs"))
        assertTrue(a.hasOpenProposal("p1"))

        // Nachgewiesen und geschlossen -> keine Haftung mehr, also auch kein
        // Freibrief fuer eine neue Menge.
        val b = smb(t0 + 5_000L, 0.30, pumpId = 4711L)
        a.bindIdentities(listOf(b))
        a.onCycleSnapshot(listOf(LedgerFacts.fact(b)), LedgerFacts.snapshotHash(listOf(b)), t0 + 60_000L)
        assertTrue(a.state.entries.getValue("p1").closed, "Testaufbau: die Zeile sollte geschlossen sein")
        assertFalse(a.hasOpenProposal("p1"))
    }

    // ---- Der Publikationsvertrag: stempeln VOR dem Versiegeln ------------

    /** Was in der DATEI steht - nicht, was das Objekt im Speicher behauptet. */
    private fun stempelAusDatei(dir: File): InterventionStamp? {
        val text = File(dir, "fuse_ledger.json").takeIf { it.isFile }?.readText() ?: return null
        val o = org.json.JSONObject(text)
        if (!o.has("interventionEpoch") || !o.has("interventionSequence")) return null
        return InterventionStamp(o.getString("interventionEpoch"), o.getLong("interventionSequence"))
    }

    private fun rtNurTbr() = RT(
        algorithm = APSResult.Algorithm.FUSE, timestamp = t0,
        reason = StringBuilder("FUSE test"), rate = 0.0, duration = 30,
    )

    /**
     * DER KERN DES VERTRAGS (Toni 18.08.): der erhoehte Stempel steht auf
     * PLATTE, bevor publish zurueckkehrt.
     *
     * Nicht "der Adapter hat ihn im Speicher" - genau das waere der Zustand,
     * den ein Prozesstod vernichtet. Der Test liest deshalb die DATEI.
     */
    @Test
    fun `der erhoehte Stempel steht in der Datei, bevor das RT zurueckkommt`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val vorher = a.interventionStamp
        val out = LedgerPublicationGate.publish(
            rtWithSmb(), a, dir, bucht,
            published = InterventionStamp.Published(smbU = 0.30, tbrChanged = false),
            tbrRaisesDelivery = false,
            events = { a.onPublished("p1", 0.30, t0, 0L, 0.05) },
        )
        assertEquals(0.30, out.rt.units!!, 1e-12, "die Menge geht hinaus")
        val ausDatei = stempelAusDatei(dir)
        assertEquals(vorher.epochId, ausDatei?.epochId, "dieselbe Epoche")
        assertEquals(
            vorher.sequence + 1, ausDatei?.sequence,
            "der erhoehte Stand ist DURABEL, nicht nur im Speicher",
        )
    }

    /**
     * DIE TBR-ACHSE WIRD EBENSO GESTEMPELT.
     *
     * Ein Zyklus ohne SMB verlaesst das Gate ueber einen eigenen, frueheren
     * Rueckgabepfad (`rt.units == null`). Ohne eigenen Stempel waere genau
     * die Basalaenderung der ungezaehlte Eingriff - und sie ist die
     * haeufigere.
     */
    @Test
    fun `auch ein reiner TBR-Zyklus stempelt durabel`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val vorher = a.interventionStamp
        LedgerPublicationGate.publish(
            rtNurTbr(), a, dir, LedgerPublicationGate.Commitment.None("kein Bolus"),
            published = InterventionStamp.Published(smbU = 0.0, tbrChanged = true),
            tbrRaisesDelivery = false,
            events = { },
        )
        assertEquals(vorher.sequence + 1, stempelAusDatei(dir)?.sequence, "die TBR zaehlt")
    }

    /** Und der ruhige Zyklus zaehlt NICHT - sonst gaebe es nie eine Strecke
     *  ohne Eingriff und damit nie lambda-Nachweis. */
    @Test
    fun `ein Zyklus ohne Wirkung laesst den Stempel stehen`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val vorher = a.interventionStamp
        LedgerPublicationGate.publish(
            rtNurTbr(), a, dir, LedgerPublicationGate.Commitment.None("kein Bolus"),
            published = InterventionStamp.Published(smbU = 0.0, tbrChanged = false),
            tbrRaisesDelivery = false,
            events = { },
        )
        assertEquals(vorher.sequence, stempelAusDatei(dir)?.sequence)
    }

    /**
     * DAS VORAB-URTEIL SPART DEN SCHRITT, WENN NICHTS HINAUSGEHT.
     *
     * Faellt der SMB an einem vorab bekannten Grund weg und aendert sich auch
     * die TBR nicht, darf der Stempel nicht steigen. Sonst kostete ein
     * laenger stehender Hold in JEDEM Zyklus Nachweis, und es entstuende nie
     * eine auswertbare Strecke.
     */
    @Test
    fun `ein vorab gestrippter SMB ohne TBR-Aenderung zaehlt nicht`(@TempDir dir: File) {
        val a = loadedAdapter(dir)
        val vorher = a.interventionStamp
        val out = LedgerPublicationGate.publish(
            rtWithSmb(), a, dir, LedgerPublicationGate.Commitment.None("TREATMENT_VIEW_UNAVAILABLE"),
            published = InterventionStamp.Published(smbU = 0.30, tbrChanged = false),
            tbrRaisesDelivery = false,
            events = { },
        )
        assertNull(out.rt.units, "die Menge geht NICHT hinaus")
        assertEquals(vorher.sequence, stempelAusDatei(dir)?.sequence, "also kein Schritt")
    }

    // ---- Epochenwechsel: jeder Bruch eroeffnet einen neuen Lauf ----------

    /**
     * EINE GENERATION OHNE STEMPEL EROEFFNET EINE NEUE EPOCHE - nicht
     * Sequenz 0.
     *
     * Genau so sieht eine Datei aus, die zwischenzeitlich von einer aelteren
     * APK geschrieben wurde (der Rollback-Weg, wegen dem die Felder OPTIONAL
     * sind). Was in der Zwischenzeit dosiert wurde, weiss dann niemand - ein
     * frischer Epochenname sagt das, eine Null behauptete einen bekannten
     * Anfang.
     */
    @Test
    fun `eine Generation ohne Stempel eroeffnet eine neue Epoche`(@TempDir dir: File) {
        // Ein Lauf schreibt eine vollstaendige Generation ...
        val erst = loadedAdapter(dir)
        LedgerPublicationGate.publish(
            rtNurTbr(), erst, dir, LedgerPublicationGate.Commitment.None("x"),
            published = InterventionStamp.Published(smbU = 0.0, tbrChanged = true),
            tbrRaisesDelivery = false,
            events = { },
        )
        val alteEpoche = stempelAusDatei(dir)!!.epochId

        // ... die alte APK entfernt die beiden Felder beim naechsten Schreiben.
        val datei = File(dir, "fuse_ledger.json")
        val ohne = org.json.JSONObject(datei.readText())
            .also { it.remove("interventionEpoch"); it.remove("interventionSequence") }
        datei.writeText(ohne.toString())

        // Neustart mit der neuen APK.
        val neu = FuseLedgerAdapter().also { it.loadOnce(dir, "epoch-a", t0) }
        assertTrue(neu.interventionStamp.valid, "ein gueltiger Stempel muss entstehen")
        assertNotEquals(alteEpoche, neu.interventionStamp.epochId, "und zwar ein NEUER Lauf")
        assertEquals(0L, neu.interventionStamp.sequence, "der neue Lauf beginnt bei 0")
    }

    /** Eine LESBARE Generation MIT Stempel wird dagegen fortgesetzt - sonst
     *  gaebe es nach jedem Neustart nie eine auswertbare Strecke. */
    @Test
    fun `eine vollstaendige Generation setzt ihre Epoche fort`(@TempDir dir: File) {
        val erst = loadedAdapter(dir)
        LedgerPublicationGate.publish(
            rtNurTbr(), erst, dir, LedgerPublicationGate.Commitment.None("x"),
            published = InterventionStamp.Published(smbU = 0.0, tbrChanged = true),
            tbrRaisesDelivery = false,
            events = { },
        )
        val geschrieben = stempelAusDatei(dir)!!
        val neu = FuseLedgerAdapter().also { it.loadOnce(dir, "epoch-a", t0) }
        assertEquals(geschrieben, neu.interventionStamp, "Epoche UND Sequenz ueberleben")
    }
}

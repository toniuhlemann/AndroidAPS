package app.aaps.fuse.plugin

import app.aaps.fuse.core.controller.FuseController
import app.aaps.fuse.core.controller.MealBalance
import app.aaps.fuse.core.controller.PartialTbrOwnership
import app.aaps.fuse.core.controller.SlowCorrectionChannel
import app.aaps.fuse.core.controller.TbrPolicy
import kotlin.math.max
import kotlin.math.min

/**
 * EIN TBR-Pfad, nicht zwei.
 *
 * Der Regelkern liefert eine [FuseController.TbrAction], die TBR-Tabelle eine
 * [TbrPolicy.Outcome], und der RT-Bauer erwartet eine
 * [FuseController.TbrRequest]. Drei Sprachen fuer dieselbe Sache — und beide
 * Wege beantworten sie unterschiedlich:
 *
 *   FuseController.tbrRequest(CANCEL_TO_SCHEDULED, ...) -> Rate = Profilbasal
 *   TbrPolicy.decide(NO_POSITIVE, laufend positiv)      -> Rate 0, Dauer 0
 *
 * Die zweite Antwort ist die richtige (v0.2 §6): "zurueck auf Profilbasal" als
 * absolute Rate ist als Cancel nicht eindeutig, weil der Loop sie ueber die
 * Naehe zu `pump.baseBasalRate` interpretiert. Deshalb laeuft der TBR-Pfad
 * AUSSCHLIESSLICH ueber [TbrPolicy]; `FuseController.tbrRequest` wird im
 * Adapter nicht aufgerufen.
 */
object FuseTbrTranslator {

    /** Die Kategorie des Reglers wird zur Absicht der Tabelle. */
    fun intentOf(action: FuseController.TbrAction): TbrPolicy.Intent = when (action) {
        FuseController.TbrAction.ZERO_TEMP -> TbrPolicy.Intent.SAFETY_ZERO
        FuseController.TbrAction.PARTIAL_BASAL -> TbrPolicy.Intent.PARTIAL_BASAL
        // Beide bedeuten "nichts Positives mehr" — der Unterschied lag nur in
        // der v0.1-Kodierung des Abbruchs, die v0.2 ersetzt hat.
        FuseController.TbrAction.NO_NEW_POSITIVE,
        FuseController.TbrAction.CANCEL_TO_SCHEDULED -> TbrPolicy.Intent.NO_POSITIVE
        FuseController.TbrAction.KEEP_CURRENT -> TbrPolicy.Intent.KEEP
    }

    /**
     * Nur eine echte Anforderung wird zur TbrRequest.
     *
     * `NoRequest` und `ReadOnlyHold` ergeben beide `null` — aber sie sind NICHT
     * dasselbe: `ReadOnlyHold` traegt zusaetzlich Alarm und SMB-Sperre, und sein
     * Grund muss in `RT.reason` landen. Sonst wirkt ein blockiertes FUSE wie ein
     * defektes FUSE.
     */
    fun requestOf(outcome: TbrPolicy.Outcome): FuseController.TbrRequest? =
        (outcome as? TbrPolicy.Outcome.Request)?.let { FuseController.TbrRequest(it.rateUPerH, it.durationMin) }

    data class Result(
        val request: FuseController.TbrRequest?,
        /** Der Regler kennt `smbBlocked` nicht — ohne diese Uebertragung gaebe
         *  FUSE bei FAKE_EXTENDED, CORE_INPUT_INVALID, fehlendem Snapshot oder
         *  arbeitender Pumpe trotzdem einen SMB frei. */
        val decision: FuseController.Decision,
        val reason: String,
        val alarm: Boolean,
        /**
         * DER RIEGEL, DER HIER TATSAECHLICH GEGRIFFEN HAT - `NONE`, wenn
         * keiner griff. Ohne diese Weitergabe kennt der Runner nur den
         * Zustand VOR `applyBlock` und meldet "SMB frei" ueber einer
         * nachgelagert gesperrten Dosis.
         */
        val smbBlockCause: TbrPolicy.SmbBlockCause = TbrPolicy.SmbBlockCause.NONE,
        /** Der globale SMB-Schalter hat eine sonst freie Menge genommen (s. `smbSchalterAus` in [combine]). */
        val smbSwitchOff: Boolean = false,
    )

    /**
     * DAS FUENFTE TOR - und der Grund, warum es einen Grund braucht.
     *
     * Bis zum 11.08. stand hier `if (tbr.smbBlocked) smbU = 0.0`, und das eine
     * Bit trug SECHS verschiedene Ursachen. `MarkerAuthorisesRelease` oeffnete
     * darueber vier Tore im Regler - und diese Zeile nullte die Menge trotzdem,
     * weil der Schutz-Nullstrom bei Tief zwangslaeufig mitkommt. Die Einstellung
     * war wirkungslos, gemessen am Geraet: `block=NONE bind=primeRelease
     * floor>0 smb=0.0`.
     *
     * `smbBlocked = false` waere die falsche Reparatur gewesen: dasselbe Bit
     * schuetzt bei belegter Pumpe, fehlendem Sicherheits-Schnappschuss,
     * Kern-/Eingangsfehlern und `FAKE_EXTENDED`. Also drei Faelle statt zwei:
     *
     * 1. KEIN Block -> die ganze zertifizierte Menge.
     * 2. Block AUSSCHLIESSLICH wegen `SAFETY_ZERO`, und die Menge traegt eine
     *    ausdrueckliche manuelle Autorisierung -> nur DEREN Anteil.
     * 3. Jeder andere Grund -> 0 U. Ohne Ausnahme, auch mit Marker.
     *
     * Die Herkunft kommt aus [FuseController.Decision.markerAuthorizedU],
     * nicht aus `bindingLimit` und nicht aus einem Grundtext.
     */
    private fun applyBlock(
        decision: FuseController.Decision,
        cause: TbrPolicy.SmbBlockCause,
    ): FuseController.Decision = when {
        cause == TbrPolicy.SmbBlockCause.NONE                                    -> decision
        cause == TbrPolicy.SmbBlockCause.SAFETY_ZERO &&
            decision.markerAuthorizedU > 0.0                                  ->
            decision.copy(smbU = min(decision.smbU, decision.markerAuthorizedU))

        else                                                                     -> decision.copy(smbU = 0.0)
    }

    /**
     * Fuehrt beide Achsen zusammen: die Mengenentscheidung des Reglers und die
     * TBR-Entscheidung der Tabelle.
     */
    /**
     * DER NACHWEIS, dass der SCHUTZGRUND einer laufenden Null in DIESEM Zyklus
     * weg ist. Als reine Funktion, weil er sonst an zwei Aufrufstellen im
     * Runner auseinanderliefe.
     *
     * KEIN Kommentarbeweis, sondern ein STRUKTURARGUMENT ueber
     * [FuseController.decide]: die drei Bloecke unten sind ausschliesslich
     * UNTERHALB der Schutzpruefungen erreichbar - Health, SafetyHold,
     * PumpBusy, fehlende Bahn, Guard-Boden und Schwanz kehren alle VORHER
     * zurueck. Wer einen dieser drei Bloecke traegt, hat sie in DIESEM Zyklus
     * alle bestanden.
     *
     * DREI DINGE STEHEN BEWUSST NICHT IM NACHWEIS:
     *
     *  - der LEDGER-HOLD ist aus dem Block nicht ablesbar (LedgerHoldGate
     *    ueberschreibt ihn bei smbU <= 0 nicht) und kommt deshalb getrennt
     *    herein.
     *  - das REBOUND-FENSTER (Auflage aus einem Replay): dort ist der
     *    Guard formal frei, inhaltlich aber nicht - das aufgeblaehte r nach
     *    einem Tief ist genau der Grund, warum das Fenster existiert. Ein
     *    Abbruch faellt sonst in den ersten Zyklus nach dem SafetyHold,
     *    waehrend das Rebound-Totband noch jede Menge blockt.
     *  - `Block.NONE` (dosierender Zyklus - dort gilt der KEEP-Pfad und
     *    darueber C7a), CANDIDATE, BELOW_PUMP_INCREMENT, LEDGER_HOLD,
     *    NO_INPUT, HORIZON_MISSING.
     *
     * Das NACHT-Totband ist ausdruecklich NICHT ausgeschlossen: es traegt
     * NO_DEMAND, und genau dieser Fall ist der gemessene Anlass (Null
     * ueberdauert ihren Grund nachts regelmaessig deutlich).
     */
    fun reasonGone(
        decision: FuseController.Decision,
        ledgerHold: Boolean,
        reboundWindow: Boolean,
    ): Boolean = !ledgerHold && !reboundWindow && decision.block in GUARD_CHAIN_PASSED

    private val GUARD_CHAIN_PASSED = setOf(
        // B1 (Tonis Entscheid 29.08.): ein erschoepfter Exposure-Raum ist
        // kein Gefahrensignal - er beendet eine stehende Null wie
        // IOB_TH_REACHED, sofern Ledger/Rebound frei sind (dieselben
        // Bedingungen im Aufrufer).
        FuseController.Block.EXPOSURE_LIMIT,
        FuseController.Block.NO_DEMAND,
        FuseController.Block.MAX_IOB_REACHED,
        FuseController.Block.IOB_TH_REACHED,
    )


    fun combine(
        decision: FuseController.Decision,
        current: TbrPolicy.Current?,
        scheduledBasalUPerH: Double,
        cfg: TbrPolicy.Config,
        fault: TbrPolicy.FaultCode = TbrPolicy.FaultCode.NONE,
        pumpBusy: Boolean = false,
        /** Die fertige Teilbasal-Rate [U/h] aus BasalRecoverySearch;
         *  0 = keine Teilstufe (Default = bisheriges Verhalten). */
        partialRateUPerH: Double = 0.0,
        /** Abbruch der eigenen Teil-TBR in DIESEM Zyklus faellig?
         *  Entschieden in PartialTbrOwnership.advance. */
        endOwnPartial: Boolean = false,
        /** Lebt ein Nachweis der eigenen Teil-TBR? Dann SMB gesperrt. */
        ownPartialHeld: Boolean = false,
        /** Ist ein Setzkommando fuer die Teilrate unterdrueckt (offene
         *  Anforderung, Backoff, Versuchsdeckel)? */
        suppressPartialSet: Boolean = false,
        /** Laeuft eine BESTAETIGTE eigene Teilrate? */
        ownPartialConfirmed: Boolean = false,
        /** Darf der Abbruch "zurueck aufs Profil" in diesem Zyklus raus? */
        allowProfileCancel: Boolean = true,
        /** `pump.baseBasalRate` - die Basis, gegen die AAPS entscheidet. */
        pumpBaseBasalUPerH: Double = Double.NaN,
        /**
         * Die Teilstufe erzeugt in diesem Zyklus KEIN Kommando (Profil
         * laeuft, autoritativ keine TBR, kein eigener Vorgang). Dann faellt
         * der SMB-Riegel der Stufe weg - es gibt nichts zu verdraengen.
         * Alle uebrigen Tore bleiben unveraendert wirksam.
         */
        ohneAktion: Boolean = false,
        /** s. [reasonGone]. Default false = Verhalten wie vor dem 15.08. */
        protectionCleared: Boolean = false,
        /** Bisher erfolglose Abbruchversuche in Folge (Medtrum-Backoff). */
        endZeroAttempts: Int = 0,
        /** ZERO-LATCH (Toni 24.08. abends): die Null kommt NUR vom Latch,
         *  nicht aus einem Sicherheitsbefund DIESES Zyklus. Die Rate wird
         *  wie SAFETY_ZERO gesetzt/erneuert, aber der SMB-Anteil bleibt
         *  UNBERUEHRT - der Latch haelt ausschliesslich die Basalachse,
         *  der positive Insulinpfad ist strukturell unbeeinflusst. */
        latchZeroOnly: Boolean = false,
        /**
         * DER GLOBALE SMB-SCHALTER VON AAPS IST AUS (Toni): das Haekchen `BooleanKey.ApsUseSmb` oder eine laufende
         * Szene "SMB aus" (`SmbSwitch.inForce`). Dann gibt FUSE keine SMB, auch keine markerautorisierte. Die TBR-Achse bleibt, wie die Tabelle sie
         * stellt: der Schalter heisst "keine Boli", nicht "keine Basalsteuerung".
         */
        smbSchalterAus: Boolean = false,
    ): Result {
        val tbr = TbrPolicy.decide(
            intentOf(decision.tbr), current, scheduledBasalUPerH, cfg, fault, pumpBusy,
            protectionCleared = protectionCleared,
            partialRateUPerH = partialRateUPerH,
            endOwnPartial = endOwnPartial,
            ownPartialHeld = ownPartialHeld,
            suppressPartialSet = suppressPartialSet,
            ownPartialConfirmed = ownPartialConfirmed,
            allowProfileCancel = allowProfileCancel,
            pumpBaseBasalUPerH = pumpBaseBasalUPerH,
            ohneAktion = ohneAktion,
            endZeroAttempts = endZeroAttempts,
            // C8 UNABHAENGIG VOM INTENT (Toni 17.08.): seit das Fundament auch
            // in unsicherer Lage stehen bleibt, traegt der Intent die
            // Unsicherheit nicht mehr. Ohne diese Zeile gab ein Guard-Zyklus
            // unter FAKE_EXTENDED wieder Insulin frei (gemessen: ein kleiner SMB statt 0).
            //
            // Gelesen wird das TYPISIERTE Feld, nicht `decision.block`: der
            // Block ist hier laengst ueberschrieben - `finalVeto` setzt
            // CANDIDATE, MarkerFloor setzt NONE. Genau daran ist der erste
            // Anlauf dieses Fixes gescheitert.
            unsafeSituation = decision.unsafeSituation,
        )
        val wirksamerGrund =
            if (latchZeroOnly && tbr.smbBlockCause == TbrPolicy.SmbBlockCause.SAFETY_ZERO)
                TbrPolicy.SmbBlockCause.NONE
            else tbr.smbBlockCause
        val nachRiegel = applyBlock(decision, wirksamerGrund)
        // DER SMB-SCHALTER greift NACH allen Riegeln und VOR C7a: eine genullte Menge beendet keine Zurueckhaltung,
        // die TBR-Anforderung bleibt also, wie die Tabelle sie gestellt hat. Gemeldet wird er nur, wenn er wirklich
        // eine Menge genommen hat - sonst war ein anderer Riegel oder keiner der Grund.
        val schalterNimmt = smbSchalterAus && nachRiegel.smbU > 0.0
        val effective = if (schalterNimmt) nachRiegel.copy(smbU = 0.0) else nachRiegel
        // C7a — GEMEINSAMES ZERTIFIKAT (Codex-Adjudication H3, D-Tabelle C7).
        val ends = effective.smbU > 0.0 && endsWithholding(tbr.outcome, current, scheduledBasalUPerH, cfg)
        // C7c — DIE AUTORISIERUNG ZERTIFIZIERT BEIDE GEMEINSAM (Toni 17.08.).
        //
        // C7a hielt die laufende Null mit dem Argument, das Freigeben von
        // Basal sei "in keiner Pruefung enthalten". Unter einer aktiven
        // Mahlzeiten-/Absorptionslage kehrt sich das um: das Profilbasal IST
        // die autorisierte Grundlinie des Vertrags ("Profilbasal bleibt
        // erhalten"), und die Huelle wurde unter der Annahme bemessen, dass es
        // laeuft. Gemessen in einem echten Fall: die Huelle geliefert, ein Teil des Basals
        // per Null einbehalten - vorne Gas, hinten Bremse, netto weniger als die Huelle.
        //
        // Abbruch der Null und SMB verlassen den Zyklus deshalb als EINE
        // gemeinsam autorisierte Entscheidung. Der Traeger ist TYPISIERT -
        // die Marker-Menge ([FuseController.Decision.markerAuthorizedU] > 0)
        // oder die Basal-Grundregel ([FuseController.Decision
        // .basalFloorProtected], gestempelt vom BasalFloorGuard, der Nah-Tief,
        // gemessenes Tief und FAKE_EXTENDED bereits ausgeschlossen hat) -
        // nie ein Grundtext.
        //
        // WARUM DAS KEIN GEMESSENES TIEF beruehren kann, als
        // Strukturargument: einen Abbruch (Dauer 0) erzeugt die TBR-Tabelle
        // nur unter KEEP oder NO_POSITIVE - ein gemessenes Tief traegt
        // ZERO_TEMP, laeuft als SAFETY_ZERO und stellt nie einen Abbruch.
        // `endsWithholding` schuetzt zudem nur ZURUECKHALTUNGEN; fremde
        // Absenkungen bleiben unangetastet wie bisher (C7b).
        val authorized = effective.markerAuthorizedU > 0.0 || effective.basalFloorProtected
        val jointVeto = ends && !authorized
        val markerRelease = ends && authorized
        return Result(
            request = if (jointVeto) null else requestOf(tbr.outcome),
            decision = effective,
            reason = when {
                jointVeto     -> "$C7A_REASON|${tbr.reason}"
                markerRelease -> "$C7C_REASON|${tbr.reason}"
                else          -> tbr.reason
            },
            alarm = tbr.alarm,
            // C7A ist auch ein Riegel - er verwirft die TBR, aber die
            // Menge bleibt; nur wenn sie am Ende null ist, war ein Riegel
            // ursaechlich. Der Runner entscheidet das anhand von
            // `actuatedU`, hier steht nur, WELCHER griff.
            smbBlockCause = wirksamerGrund,
            smbSwitchOff = schalterNimmt,
        )
    }

    /**
     * Was der langsame Korrekturkanal aus dem Normalergebnis macht. [acted] = der Kanal bestimmt die TBR-Ausgabe;
     * [smbCutU] = so viel SMB lag ueber der gemeinsamen maxIOB-Grenze in einem Zyklus, in dem der Kanal keinen Platz
     * machen konnte.
     */
    data class SlowOverlay(val result: Result, val acted: Boolean, val smbCutU: Double = 0.0)

    /**
     * DER LANGSAME KORREKTURKANAL UEBER DEM NORMALERGEBNIS (Toni 20.10.2026).
     *
     * Der Kanal entscheidet NACH der normalen Kombination und nur, wenn er beteiligt ist - sonst bleibt das Ergebnis
     * unveraendert (ausgeschaltet bitgleich). Er bestimmt die TBR-Achse; die positive TBR laeuft wie das Profilbasal
     * nebenher, unterstuetzend oder als Ersatz, wenn der SMB gesperrt ist (Toni). Er darf, als einziger Weg, an Guard,
     * Schwanz und Exposition vorbei; die harten, gemessenen Sperren und maxIOB (mit dem SMB dieses Zyklus zuerst, die
     * TBR sinkt abgestuft) hat [app.aaps.fuse.core.controller.SlowCorrectionChannel] vorher geprueft.
     *
     *  1. Abbruch der eigenen Kanal-TBR faellig -> Abbruch (Rate 0, Dauer 0). Will der Normalpfad in diesem Zyklus
     *     eine Null setzen (z. B. Schutz-Null bei Tief), geht statt des Abbruchs diese Null hinaus: sie beendet die
     *     Kanal-TBR ebenso und schuetzt sofort.
     *  2. Kanal will laufen und darf setzen -> 30-min-TBR mit seiner Rate (neu, abgesenkt oder erneuert).
     *  3. Eigene Kanal-TBR laeuft, steht aus oder endet, ohne Kommando in diesem Zyklus -> KEIN TBR-Kommando des
     *     Normalpfads: der wuerde sie sonst als fremde positive TBR abbrechen (KEEP_CANCEL_POSITIVE) oder durch eine
     *     modellbedingte Null ersetzen. Einzige Ausnahme beim Beenden: eine gesetzte Null des Normalpfads darf hinaus.
     *
     * DER SMB - KEINE SPERRE, ABER EINE GEMEINSAME GRENZE, abgestimmt VOR beiden Kommandos dieses Zyklus. Bei 1 und 2
     * bleibt er unveraendert: die TBR ist neben ihm bemessen bzw. macht Platz, und `LoopPlugin` gibt den SMB nur ab,
     * wenn das TBR-Kommando desselben Laufs geklappt hat. Ohne Kanal-Kommando (3, belegte Pumpe) bleibt der geplante
     * Rest stehen - dann bekommt der SMB hoechstens [smbRaumU], den maxIOB-Spielraum daneben. Passt er hinein, bleibt
     * er ebenfalls unveraendert.
     */
    fun ueberlagereLangsamenKanal(
        normal: Result,
        want: Boolean,
        rateUPerH: Double,
        own: PartialTbrOwnership.Step,
        current: TbrPolicy.Current?,
        pumpBusy: Boolean,
        basalStepUPerH: Double,
        /** maxIOB minus IOB, Transport und geplanter Rest der Kanal-TBR [U] - gilt nur ohne Kanal-Kommando. */
        smbRaumU: Double,
        bolusStepU: Double,
    ): SlowOverlay {
        val endet = own.state.ending != null
        val normalNull = normal.request?.let { it.rateUPerH == 0.0 && it.durationMin > 0 } == true
        val smbNormal = normal.decision.smbU
        fun mit(request: FuseController.TbrRequest?, grund: String, kommando: Boolean): SlowOverlay {
            val smb = if (kommando) smbNormal else SlowCorrectionChannel.clampSmbU(smbNormal, smbRaumU, bolusStepU)
            return SlowOverlay(
                normal.copy(
                    request = request,
                    decision = if (smb == smbNormal) normal.decision else normal.decision.copy(smbU = smb),
                    reason = "$grund|${normal.reason}",
                    smbBlockCause = if (smbNormal > 0.0 && smb <= 0.0) TbrPolicy.SmbBlockCause.SLOW_CORRECTION
                    else normal.smbBlockCause,
                ),
                acted = true,
                smbCutU = max(0.0, smbNormal - smb),
            )
        }
        if (own.sendCancel)
            return when {
                pumpBusy   -> mit(null, SLOW_BUSY_REASON, kommando = false)
                normalNull -> mit(normal.request, SLOW_END_BY_ZERO_REASON, kommando = true)
                else       -> mit(FuseController.TbrRequest(0.0, 0), SLOW_END_REASON, kommando = true)
            }
        if (want && own.allowSet && SlowCorrectionChannel.needsCommand(
                rateUPerH, own.state.confirmedRunning?.rateUPerH, current?.remainingMin, basalStepUPerH,
            )
        )
            return if (pumpBusy) mit(null, SLOW_BUSY_REASON, kommando = false)
            else mit(FuseController.TbrRequest(rateUPerH, SlowCorrectionChannel.BLOCK_MIN), SLOW_SET_REASON, kommando = true)
        if (own.smbBlocked) {
            val nullErsetzt = endet && !pumpBusy && normalNull
            return mit(
                if (nullErsetzt) normal.request else null,
                if (nullErsetzt) SLOW_END_BY_ZERO_REASON else SLOW_HOLD_REASON,
                kommando = nullErsetzt,
            )
        }
        return SlowOverlay(normal, acted = false)
    }

    /**
     * DIE BASAL-RUECKNAHME DER RECHNER-MAHLZEIT UEBER DEM ERGEBNIS (Entwurf B, Toni 05.11.2026: Grundfunktion) - nach
     * der normalen Kombination und dem langsamen Kanal, und nur, wenn sie beteiligt ist; sonst bleibt das Ergebnis
     * unveraendert. Den Wunsch (Rate, Grenze je Befehl, nie unter einen Pumpenschritt) rechnet
     * [app.aaps.fuse.core.controller.MealBalance.withdrawal]; Schutz-Null, Null-Riegel, Teilstufe und Kanal gehen vor (der
     * Aufrufer wuenscht dann nichts). [SlowOverlay.acted] = die Ruecknahme bestimmt die TBR-Ausgabe.
     *
     *  1. Abbruch der eigenen Absenkung faellig -> Abbruch (Rate 0, Dauer 0). Setzt der Normalpfad eine Null, geht die
     *     hinaus - sie beendet die Absenkung ebenso und schuetzt sofort. Fliesst in diesem Zyklus ein SMB, bleibt die
     *     Absenkung stehen (wie C7a: eine Zurueckhaltung endet nie im selben Zyklus mit einem SMB); der Abbruch kommt im
     *     naechsten Zyklus, und ohne Erneuerung endet sie spaetestens mit ihrem Befehl.
     *  2. Ruecknahme gewuenscht und Setzen erlaubt -> 30-min-TBR mit ihrer Rate (neu, geaendert oder erneuert). Nie
     *     neben einem SMB.
     *  3. Eigene Absenkung laeuft, steht aus oder endet, ohne Kommando -> kein TBR-Kommando des Normalpfads, ausser
     *     einer Null.
     *
     * Den SMB fasst sie nie an. Das Ergebnis traegt dieselbe Form wie beim Kanal ([SlowOverlay], ohne SMB-Schnitt).
     */
    fun ueberlagereRuecknahme(
        normal: Result,
        want: Boolean,
        rateUPerH: Double,
        own: PartialTbrOwnership.Step,
        current: TbrPolicy.Current?,
        pumpBusy: Boolean,
        basalStepUPerH: Double,
    ): SlowOverlay {
        val normalNull = normal.request?.let { it.rateUPerH == 0.0 && it.durationMin > 0 } == true
        val smb = normal.decision.smbU > 0.0
        fun mit(request: FuseController.TbrRequest?, grund: String) =
            SlowOverlay(normal.copy(request = request, reason = "$grund|${normal.reason}"), acted = true)
        if (own.sendCancel)
            return when {
                normalNull -> mit(normal.request, WITHDRAWAL_END_BY_ZERO_REASON)
                pumpBusy -> mit(null, WITHDRAWAL_BUSY_REASON)
                smb -> mit(null, WITHDRAWAL_HOLD_SMB_REASON)
                else -> mit(FuseController.TbrRequest(0.0, 0), WITHDRAWAL_END_REASON)
            }
        if (want && own.allowSet && !smb && SlowCorrectionChannel.needsCommand(
                rateUPerH, own.state.confirmedRunning?.rateUPerH, current?.remainingMin, basalStepUPerH,
            )
        )
            return if (pumpBusy) mit(null, WITHDRAWAL_BUSY_REASON)
            else mit(FuseController.TbrRequest(rateUPerH, MealBalance.COMMAND_MIN), WITHDRAWAL_SET_REASON)
        if (own.smbBlocked)
            return if (normalNull) mit(normal.request, WITHDRAWAL_END_BY_ZERO_REASON) else mit(null, WITHDRAWAL_HOLD_REASON)
        return SlowOverlay(normal, acted = false)
    }

    /** Grund-Praefixe der Basal-Ruecknahme der Bilanz im RT und im Trail. */
    const val WITHDRAWAL_SET_REASON = "MEAL_WITHDRAWAL_SET"
    const val WITHDRAWAL_END_REASON = "MEAL_WITHDRAWAL_END"
    const val WITHDRAWAL_END_BY_ZERO_REASON = "MEAL_WITHDRAWAL_END_BY_ZERO"
    const val WITHDRAWAL_HOLD_REASON = "MEAL_WITHDRAWAL_HOLD"
    const val WITHDRAWAL_HOLD_SMB_REASON = "MEAL_WITHDRAWAL_HOLD_SMB"
    const val WITHDRAWAL_BUSY_REASON = "MEAL_WITHDRAWAL_PUMP_BUSY"

    /** Grund-Praefixe des langsamen Korrekturkanals im RT und im Trail. */
    const val SLOW_SET_REASON = "SLOW_CORRECTION_SET"
    const val SLOW_END_REASON = "SLOW_CORRECTION_END"
    const val SLOW_END_BY_ZERO_REASON = "SLOW_CORRECTION_END_BY_ZERO"
    const val SLOW_HOLD_REASON = "SLOW_CORRECTION_HOLD"
    const val SLOW_BUSY_REASON = "SLOW_CORRECTION_PUMP_BUSY"

    /** Endgrund, wenn allein der globale SMB-Schalter von AAPS die Menge genommen hat (Trail `smb.finalBlock`). */
    const val SMB_SWITCH_OFF_BLOCK = "SMB_SWITCH_OFF"

    /** Grund-Praefix des C7a-Vetos. Als Konstante, weil er im Trail gesucht
     *  wird: ohne ihn saehe der unterdrueckte Abbruch aus wie "es lief nichts". */
    const val C7A_REASON = "C7A_SMB_KEEPS_WITHHOLD"

    /** Grund-Praefix der marker-autorisierten gemeinsamen Freigabe: die Null
     *  endet UND der SMB laeuft, beides unter derselben Autorisierung. Im
     *  Trail unterscheidbar von einem Abbruch ohne parallelen SMB. */
    const val C7C_REASON = "C7C_MARKER_JOINT_RELEASE"

    /**
     * Wuerde diese TBR-Anforderung eine laufende ZURUECKHALTUNG beenden?
     *
     * DER BEFUND (Codex, "C7 combined-action counterexample"): der SMB wird
     * gegen eine Bahn geprueft, in der die aktuelle - oft FUSE-eigene -
     * Null-TBR steckt. Beendet die TBR-Achse diese Null im SELBEN Zyklus
     * (KEEP_CANCEL_STALE_ZERO), laeuft Profilbasal wieder an, das im Zeugnis
     * nicht enthalten war: zurueckgehaltene Zehntel-Einheiten sind ueber den ISF schnell
     * zweistellige mg/dl zusaetzliche modellierte Wirkung. Zeugnis und ausgefuehrte
     * Aktion beschreiben dann zwei verschiedene Zukuenfte.
     *
     * AUFLOESUNG (konservativ, nicht symmetrisch): beides darf nicht gelten,
     * also faellt der ABBRUCH weg und die Zurueckhaltung BLEIBT - der SMB
     * bleibt. Begruendung: der SMB ist die geprueftere Groesse (er hat die
     * Kandidaten- UND die finale Wirkungspruefung bestanden) und die
     * granularere (Pumpenschritt statt 30 min Profilbasal); das Freigeben von
     * Basal dagegen war in keiner Pruefung enthalten. Und die Richtung
     * stimmt: eine bestehende Zurueckhaltung stehen zu lassen kann Insulin
     * nur senken, nie erhoehen.
     *
     * Gleiche Bauart wie [app.aaps.fuse.core.controller.LedgerHoldGate]: die
     * lockere Achse wird an der Stelle verschaerft, an der beide Groessen
     * zusammenkommen - nicht in der TBR-Tabelle, die den SMB gar nicht kennt.
     *
     * Ein Abbruch OBERHALB des Profilbasals ist ausdruecklich nicht betroffen:
     * er senkt Insulin und gehoert zum selben konservativen Vertrag.
     */
    private fun endsWithholding(
        outcome: TbrPolicy.Outcome,
        current: TbrPolicy.Current?,
        scheduledBasalUPerH: Double,
        cfg: TbrPolicy.Config,
    ): Boolean {
        if (current == null) return false
        val req = outcome as? TbrPolicy.Outcome.Request ?: return false
        // Nur eine laufende Zurueckhaltung ist zu schuetzen.
        if (TbrPolicy.classify(current.absoluteRateUPerH, scheduledBasalUPerH, cfg.basalStepUPerH) == TbrPolicy.Direction.POSITIVE)
            return false
        // Beendet wird sie durch den Abbruch (Dauer 0) ODER durch eine
        // ANHEBUNG der laufenden Rate. Die Erneuerung derselben Null
        // (SAFETY_ZERO_RENEW: Rate 0, Dauer 30) ist keines von beidem.
        return req.durationMin <= 0 ||
            req.rateUPerH > current.absoluteRateUPerH + cfg.basalStepUPerH / 2.0
    }
}

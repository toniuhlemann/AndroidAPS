package app.aaps.fuse.plugin

import app.aaps.core.data.model.TE
import app.aaps.core.data.time.SystemTimeZone
import app.aaps.core.interfaces.constraints.ConstraintsChecker
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.iob.IobCobCalculator
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.profile.ProfileFunction
import app.aaps.core.interfaces.queue.Command
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.interfaces.utils.HardLimits
import app.aaps.core.interfaces.utils.MidnightTime
import app.aaps.core.keys.LongNonKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.objects.extensions.combine
import app.aaps.core.objects.extensions.convertedToAbsolute
import app.aaps.core.objects.extensions.plannedRemainingMinutes
import app.aaps.core.objects.extensions.round
import app.aaps.core.objects.extensions.target
import app.aaps.core.objects.profile.ProfileSealed
import app.aaps.core.data.model.BS
import app.aaps.core.data.model.ICfg
import app.aaps.core.data.model.PS
import app.aaps.core.data.model.iobCalc
import app.aaps.fuse.core.adapter.CoreInputGuard
import app.aaps.fuse.core.adapter.CycleAssembly
import app.aaps.fuse.core.controller.EarlySupply
import app.aaps.fuse.core.controller.ExpectationLedger
import app.aaps.fuse.core.controller.TbrActuation
import app.aaps.fuse.core.controller.EpisodeDeadline
import app.aaps.fuse.core.controller.FuseController
import app.aaps.fuse.core.controller.LedgerHoldGate
import app.aaps.fuse.core.controller.LowThreatGate
import app.aaps.fuse.core.controller.LivenessChannel
import app.aaps.fuse.core.controller.DeferredPrime
import app.aaps.fuse.core.controller.MarkerScope
import app.aaps.fuse.core.controller.MealReboundPhase
import app.aaps.fuse.core.controller.NightWindow
import app.aaps.fuse.core.controller.SubStepAccumulator
import app.aaps.fuse.core.ledger.AccountedTreatment
import app.aaps.fuse.plugin.ledger.FuseLedgerAdapter
import app.aaps.fuse.plugin.ledger.LedgerFacts
import app.aaps.fuse.plugin.ledger.OpenTransportItem
import app.aaps.fuse.plugin.ledger.TransportAufnahme
import app.aaps.fuse.plugin.ledger.TransportInclusion
import app.aaps.fuse.core.controller.IobThreshold
import app.aaps.fuse.core.controller.MarkerEpisode
import app.aaps.fuse.core.controller.MarkerReauthorization
import app.aaps.fuse.core.controller.MarkerEpisodeGate
import app.aaps.fuse.core.controller.TailLiability
import app.aaps.fuse.core.controller.TbrPolicy
import app.aaps.fuse.core.controller.TurnResponseShadow
import app.aaps.fuse.core.observer.SafetyReason
import app.aaps.fuse.core.observer.Health
import app.aaps.fuse.core.observer.ObserverStateMachine
import app.aaps.fuse.core.observer.ObserverStep
import app.aaps.fuse.core.signal.BgiAdjustedSeries
import app.aaps.fuse.core.signal.PairSlopeBand
import app.aaps.fuse.core.predictor.ActualTrajectoryFactory
import app.aaps.fuse.core.predictor.DriveDecayModel
import app.aaps.fuse.core.controller.CandidateGate
import app.aaps.fuse.core.controller.BasalRecoverySearch
import app.aaps.fuse.core.controller.PartialRecoveryGate
import app.aaps.fuse.core.controller.PartialTbrOwnership
import app.aaps.fuse.core.controller.SlowCorrectionChannel
import app.aaps.fuse.core.profile.ProfileSlots
import app.aaps.fuse.core.controller.CandidateSearch
import app.aaps.fuse.core.controller.EvidenceStock
import app.aaps.fuse.core.controller.MarkerFallback
import app.aaps.fuse.core.controller.MarkerFloor
import app.aaps.fuse.core.controller.CorrectionReversalGuard
import app.aaps.fuse.core.controller.DescentRecoveryLatch
import app.aaps.fuse.core.controller.PositiveCorrectionRearm
import app.aaps.fuse.core.controller.MeasuredDescentGate
import app.aaps.fuse.core.controller.OnsetChannel
import app.aaps.fuse.core.controller.PrimeRelease
import app.aaps.fuse.core.controller.ExpectationAccount
import app.aaps.fuse.core.controller.ECarbs
import app.aaps.fuse.core.controller.MealBalance
import app.aaps.fuse.plugin.ledger.EpisodeBudgets
import app.aaps.fuse.core.controller.InsulinEffectWatch
import app.aaps.fuse.core.insulin.KernelOutcome
import app.aaps.fuse.core.insulin.UnitInsulinKernel
import app.aaps.fuse.core.insulin.UnitInsulinKernelBuilder
import app.aaps.fuse.core.insulin.UnitInsulinSampler
import app.aaps.fuse.core.predictor.ConditionalDrive
import app.aaps.fuse.core.predictor.DriveDiscount
import app.aaps.fuse.core.predictor.DriveEstimate
import app.aaps.fuse.core.predictor.InsulinLineage
import app.aaps.fuse.core.predictor.InsulinModelProvenance
import app.aaps.fuse.core.predictor.PendingInsulinEffect
import app.aaps.fuse.core.predictor.PredictorInput
import app.aaps.fuse.core.predictor.PredictorOutcome
import app.aaps.fuse.core.predictor.PredictorResult
import app.aaps.fuse.core.predictor.TrajectoryCore
import app.aaps.fuse.core.predictor.minSafetyHorizonLowerOf
import app.aaps.fuse.core.predictor.minSafetyLowerOf
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Der Zyklus: AAPS hinein, Entscheidung heraus. Er entscheidet NICHTS selbst.
 *
 * Reihenfolge ist Absicht — Zustand vor Zahlen, und alles aus EINER
 * Momentaufnahme:
 *
 *   1  Signal  (q1 + rSigned, kausal aus der Rohreihe)
 *   2  Zustand (Observer: darf ueberhaupt gerechnet werden?)
 *   3  Bahn    (Predictor, verankert auf sourceTs)
 *   4  Menge   (Controller)
 *   5  Kanal   (TBR-Tabelle, inkl. smbBlocked)
 *
 * DAS IOB-ARRAY WIRD HIER SELBST GEBAUT und nicht von
 * `calculateIobArrayForSMB` geholt. Grund: jenes Array beginnt bei `now`, der
 * Predictor verankert aber auf `sourceTs` (der BG-Zeit). Ist der BG-Wert beim
 * Rechnen aelter als eine Minute — genau in den langsamen Zyklen —, liegt der
 * Arrayanfang HINTER dem Anker, und `TrajectoryCore` verwirft die ganze Bahn:
 * kein SMB, ohne dass jemand merkt warum. Ab `sourceTs` gebaut ist das Gate
 * strukturell erfuellt, und es kostet keinen Aufruf mehr — jenes Array rechnet
 * intern dieselbe Schleife.
 *
 * KEIN Zyklus wirft. Jeder Ausstieg traegt einen Namen und eine fail-closed
 * Entscheidung ([FuseController.noInput]); `LoopPlugin.invoke` hat kein `catch`,
 * eine Ausnahme von hier wuerde also den ganzen Loop-Durchlauf abbrechen.
 */
class FuseCycleRunner(
    private val iobCobCalculator: IobCobCalculator,
    private val profileFunction: ProfileFunction,
    private val activePlugin: ActivePlugin,
    private val constraintsChecker: ConstraintsChecker,
    private val commandQueue: CommandQueue,
    private val preferences: Preferences,
    private val persistenceLayer: PersistenceLayer,
    /** Audit R95 NEU-05: TBR-Sicht INKLUSIVE konvertierter Extended-Boli -
     *  die rohe TB-Tabelle sieht auf EB-fakenden Pumpen (Dana) eine laufende
     *  Abgabe nicht, die der Loop als activeTemp fuehrt. */
    private val processedTbrEbData: app.aaps.core.interfaces.db.ProcessedTbrEbData,
    private val dateUtil: DateUtil,
    /** Commitment-Ledger (Audit R95, Fix 3): liefert Hold + Transportmenge in
     *  den Zyklus und traegt die restartfesten Episodenbudgets. Geladen und
     *  persistiert wird er im Plugin - der Runner LIEST und BELASTET nur. */
    private val ledger: FuseLedgerAdapter,
    sessionId: String,
    /**
     * DER IN DIESEM PROZESS BEOBACHTETE MARKERDRUCK, 0 = keiner.
     *
     * OHNE DEFAULT, und das ist Absicht: ein Default `{ 0L }` waere zwar
     * fail-closed, aber er wuerde einen vergessenen Anschluss in Produktion
     * lautlos in "nie eine Evidenz-Episode" verwandeln. Lieber ein
     * Kompilierfehler an jeder Konstruktionsstelle.
     *
     * NICHT aus dem Marker-Ring lesen: der fuellt sich beim Warmstart aus dem
     * Trail nach, ein Druck von vor zwei Stunden saehe damit aus wie eben
     * beobachtet. Einzige zulaessige Quelle ist das Umschalten selbst.
     */
    private val markerPressObserved: () -> Long,
    /**
     * PRUEFARM DER VORREGISTRIERUNG E-034 - eine Uebersteuerung fuer den
     * Pruefstand, KEINE Einstellung (Pruefplan Abschnitt 4: "Pruefarme als
     * Uebersteuerung im Runner-Konstruktor, nicht als Schluessel"). Im
     * Produkt immer `null`.
     */
    private val pruefarm: Pruefarm? = null,
    /**
     * NUR FUER DEN PHASE-2-FENSTER-REPLAY (Toni/Codex 23.08.): ersetzt das
     * Theil-Sen-Fenster der Antriebs-Schaetzung. Am Geraet ist der Wert
     * konstruktionsbedingt null - er ist KEIN Preference und die
     * DI-Konstruktion kennt den Parameter nicht. Nur der Offline-Treiber
     * im Test-Scope setzt ihn (W10/W8-Gegenlaeufe auf aufgezeichneten
     * Tagen); der W18-Referenzlauf laesst ihn null und muss die
     * aufgezeichneten Entscheidungen reproduzieren (Validierungstor).
     */
    private val theilSenWindowMsOverride: Long? = null,
    /**
     * DIE SEGMENTGRENZE DIESES RUNNERS - unveraenderlich, injiziert
     * (Review Toni 25.08. abends). Der erste Wurf trug einen
     * prozessweiten Schalter; damit haetten sich zwei Matrixlaeufe im
     * selben Prozess denselben Wert geteilt. Jetzt erzeugt ein Replay je
     * Variante einen eigenen Runner.
     */
    private val gapPolicy: app.aaps.fuse.core.signal.GapPolicy =
        app.aaps.fuse.core.signal.GapPolicy.PRODUCTION,
    /**
     * DIE REIFEBEDINGUNG DIESES RUNNERS - unveraenderlich, injiziert
     * (Bauauftrag Toni 25.08. abends, dosierneutraler Reife-Replay).
     * Am Geraet ist das konstruktionsbedingt die Produktion; die
     * gelockten Konstanten in BgiAdjustedSeries bleiben unangetastet.
     */
    private val maturityPolicy: app.aaps.fuse.core.signal.MaturityPolicy =
        app.aaps.fuse.core.signal.MaturityPolicy.PRODUCTION,
    /**
     * DER WIEDEREINSTIEG NACH FUNKLUECKE - unveraenderlich, injiziert
     * (Bauauftrag Toni 25.08. abends). Er ersetzt NICHT die globale
     * Reife: die Lockerung gilt ausschliesslich nach einer eindeutig
     * identifizierten echten CGM-Funkluecke in einem begrenzten
     * Altersfenster, nie bei Kaltstart, Sensor-/Kalibrierwechsel oder
     * Eingangssprung. Am Geraet zusaetzlich per Schalter torgesteuert.
     */
    private val rejoinPolicy: app.aaps.fuse.core.signal.RejoinPolicy =
        app.aaps.fuse.core.signal.RejoinPolicy.OFF,
    /**
     * NUR FUER DEN PHASE-2-REPLAY (Toni 23.08. Abend): schaltet EINE
     * Trendregel des Turn-Shadows als ECHTE Dosierbahn scharf.
     *   "UP"       Mittelbahn-Anhebung bei bestaetigter Aufwaertswende
     *              (nur mean; Unterkante/Guard/Tail bleiben produktiv)
     *   "DOWN_P2"  Bedarfssenkung min(mean, fastDrive) nach ZWEI
     *   "DOWN_P3"  bzw. DREI zusammenhaengenden fastDrive-Rueckgaengen -
     *              exakt die Lane-Mathematik des ADAPTIVE-DOWN-Schattens.
     * Am Geraet ist der Wert konstruktionsbedingt null (kein Preference-
     * Weg, die DI-Konstruktion kennt den Parameter nicht) - dann ist der
     * Injektionsblock toter Code und `built` dasselbe Objekt wie ohne ihn.
     * Klassifikation und Streaks entstehen im Lauf selbst aus dem jeweils
     * gefahrenen Fenster; nichts wird aus Exporten uebernommen.
     */
    private val trendRuleOverride: String? = null,
    /**
     * DIE EINE EVIDENZ-KONFIGURATION DES ZYKLUS.
     *
     * Sie wurde bis zum 12.08. an drei Stellen frisch erzeugt - Markertor,
     * Kern und Export. Solange die Defaults gelten, faellt das nicht auf;
     * sobald ein Replay einen anderen Deckel einspeist, laufen sie
     * auseinander, und der Export beschreibt eine andere Regel als die, die
     * gelaufen ist. Eine Instanz, ein Deckel, drei Verbraucher.
     */
    private val evidenceConfig: EvidenceStock.Config = EvidenceStock.Config(),
    /**
     * DER PREDICTOR ALS PARAMETER - default die echte Funktion.
     *
     * Nicht fuer Bequemlichkeit: die Ablehnungen von [TrajectoryCore] sind aus
     * dem Testaufbau praktisch nicht ausloesbar. Ein unendlicher Wert wird vom
     * SIGNAL-Waechter frueher gefangen, die Aktivitaets- und Antriebsgrenzen
     * sind in Produktion gar nicht gesetzt (PredictorBounds-Defaults null), und
     * das IOB-Array deckt den Horizont per Konstruktion (Spanne = Horizont plus
     * 30 min Marge).
     *
     * Der predictorfreie Markerpfad haette damit nur seine VERWEIGERTE Seite
     * belegen koennen - und "auf ein seltenes Live-Ereignis warten" ist bei
     * einem Insulinpfad keine Testmethode. Ein Parameter mit echtem Default ist
     * der kleinste Eingriff, der die positive Seite pruefbar macht; im Betrieb
     * ist er bitgleich zu vorher.
     */
    private val predict: (PredictorInput) -> PredictorOutcome = TrajectoryCore::predict,
    /**
     * v4: DER SAMPLER DES EINHEITSKERNS - nur fuer den Pruefstand ueberschreibbar, wie [predict].
     *
     * Im Fork kam ein kaputtes Modell (NaN, nichtlinear) ueber ein gemocktes Insulin-Plugin in den Zyklus.
     * In v4 rechnet die Kurve aus der [ICfg] des Profils immer endlich; der verworfene Kern ist damit im
     * Betrieb nur noch ein Schutz, und ohne diese Naht waeren seine Pfade (Marker und Rueckfall ueberstimmen
     * ihn nicht) nicht mehr pruefbar. Im Betrieb bitgleich: der Default ist der Sampler selbst.
     */
    private val einheitsSampler: (ICfg, Long) -> UnitInsulinSampler = { iCfg, deliveryTs -> AapsUnitInsulinSampler(iCfg, deliveryTs) },
    /**
     * DIE LAUFENDE MAHLZEIT EINES VORGAENGER-RUNNERS IM SELBEN PROZESS (Ledger-Reparatur, Toni). Die Reparatur legt
     * eine leere Generation an - ohne Uebergabe ginge die Mahlzeit-Vollmacht verloren und der Marker galte als
     * vorgefunden. `null` = Prozessstart oder keine laufende Mahlzeit.
     */
    mahlzeitVorNeubau: MahlzeitUebergabe? = null,
) {

    /** Noch nicht angewandte Uebergabe des Vorgaenger-Runners, s. Konstruktor; einmal angewandt oder verworfen. */
    private var mahlzeitVorNeubau: MahlzeitUebergabe? = mahlzeitVorNeubau

    /**
     * Was ein Neubau des Runners im laufenden Prozess von der laufenden Mahlzeit wissen muss: der Marker, die Frist
     * seiner Mahlzeit-Vollmacht und ob fuer ihn schon ein Konto gebucht war (dann nie ein zweites, Toni: keine
     * Neubuchung unbekannten Budgets).
     */
    data class MahlzeitUebergabe(val markerTs: Long, val vollmachtBisTs: Long, val kontoGebuchtFuerAuth: Long)

    /** Die Uebergabe fuer einen Nachfolger im selben Prozess; `null` ohne laufende Mahlzeit-Vollmacht. */
    fun mahlzeitUebergabe(): MahlzeitUebergabe? {
        val e = ledger.episodes
        val pin = e.markerPowerPinnedFor
        if (pin <= 0L || e.markerPowerDeadlineTs <= pin) return null
        val gebucht = if (ekArmiertFuerAuth == pin || e.expectation?.authId == pin) pin else 0L
        return MahlzeitUebergabe(pin, e.markerPowerDeadlineTs, gebucht)
    }

    // BEIDE Verbraucher bekommen DIESELBE Politik - das ist die eine
    // Wahrheit, und sie ist hier sichtbar an genau einer Stelle.
    /** Die Stationen des Endpfads dieses Zyklus (Trailblock `upfrontChain`).
     *  Zu Beginn jedes Laufs geleert (KI-174), s. [run]. */
    private var upfrontChainThisCycle: UpfrontChain? = null

    /** Der globale SMB-Schalter von AAPS, wie er gilt (`SmbSwitch.inForce`: die laufende Szene, sonst das Haekchen
     *  `BooleanKey.ApsUseSmb`), fuer DIESEN Zyklus, gesetzt in [run]. Das Plugin
     *  liest ihn, nicht der Runner: die Pruefstaende stellen jeden AAPS-Schalter pauschal auf "aus" und rechnen so
     *  weiter mit SMB. */
    private var smbSchalterAnThisCycle: Boolean = true
    private var basalGrenzeThisCycle: (Double, Profile) -> Double = { rate, _ -> rate }

    /** Aufnahmenachweis und Transportmenge DIESES Zyklus fuer den Export. Wie
     *  die Sofortbatch-Kette am Zyklusanfang geleert (KI-174). */
    private var transportSichtThisCycle: TransportSicht? = null

    /**
     * Die Segmentidentitaet des VORZYKLUS fuer den Stabilitaetsnachweis.
     *
     * Sie ersetzt `upfrontLastQ1`, den prozesslokalen Einzelwert des alten
     * q1-Riegels. Der hatte eine Restart-Asymmetrie: nach einem Neustart war
     * er `null`, also galt "nicht gefallen", und das Tor stand fuer einen
     * Zyklus offen - waehrend der Ruhezaehler aus dem Ledger geerbt wurde.
     * Ein Segmentwechsel fuehrt jetzt zu UNDETERMINED und damit zu einer
     * Sperre, nicht zu einer Freigabe.
     *
     * Der Name ist historisch: der Nachweis gehoerte zum Sofortanteil. Seit
     * der Konsolidierung 2.0 lesen ihn der Liveness-Kanal und der Trail.
     */
    private var upfrontStabilitaetsEpoche: Long = 0L

    private val observer = ObserverStateMachine(
        p = app.aaps.fuse.core.observer.ObserverParams(rSegmentBreakMin = gapPolicy.rSegmentBreakMin),
        sessionId = sessionId,
    )
    private val signalSource = FuseSignalSource(iobCobCalculator, profileFunction, gapPolicy, maturityPolicy)

    /**
     * v4: die AAPS-Lesungen sind suspend, der Zyklus ist es NICHT - jede Lesung wartet hier, an derselben
     * Stelle wie im Fork.
     *
     * Warum nicht `suspend fun run()`: mit seinen vielen Haltepunkten wuerde die Zustandsmaschine des Zyklus
     * die 64-KB-Grenze einer JVM-Methode sprengen (am Build gesehen). Ihn dafuer in Phasen zu zerlegen,
     * haette die Lesereihenfolge veraendert - und die ist Vertrag (Zeuge vor jeder IOB-Lesung, Lesung 2 nach
     * allen IOB-Abfragen, C3-02). FusePlugin ruft den Zyklus auf einem IO-Thread, nie auf dem Hauptthread;
     * die Lesungen selbst laufen auf den Executoren von Room bzw. der Rechner und kehren dorthin zurueck.
     */
    private fun <T> lies(block: suspend () -> T): T = runBlocking { block() }

    companion object {
        /** Quelle der Insulindefinition in v4 (Fork: das aktive Insulin-Plugin). */
        const val INSULIN_SOURCE = "profile.iCfg"

        /** Die bindende Grenze, wenn die gemeinsame Bilanz der Rechner-Mahlzeit die Endmenge gesenkt hat. */
        const val MEAL_BALANCE_BINDING = "mealBalance"

        /** Die Basal-Ruecknahme der Bilanz sieht eine TBR, die nicht ihre ist: sie bleibt unberuehrt. */
        const val RUECK_FREMD = "FOREIGN_TBR"

        /** So weit haelt der langsame Kanal den q1-Verlauf [min] - mehr als die laengste Einstiegszeit. */
        const val SLOW_VERLAUF_MAX_MIN = 120

        /** Der Wert "vor der Einstiegszeit" darf so weit vom Sollzeitpunkt abweichen [min]; sonst kein Einstieg. */
        const val SLOW_EINSTIEG_TOLERANZ_MIN = 5

        /**
         * Grund-weg-Ausgang des Zero-Latch (Toni 03.11.2026): so weit [ms] duerfen zwei Zyklen auseinander liegen, ohne
         * dass die Zaehlung neu beginnt. Waehrend eines Bolus fallen Zyklen aus; mit den 90 s der anderen Zaehler riss
         * die Zaehlung genau dort ab. Eine laengere Pause zaehlt weiter nicht als Anschluss.
         */
        const val GRUND_WEG_ANSCHLUSS_MS = 300_000L

        /**
         * Grund-weg-Ausgang des Zero-Latch (Toni 03.11.2026): so weit [mg/dl] darf q1 gegen den Vorzyklus sinken und
         * trotzdem als "nicht fallend" zaehlen. Ein echtes Fallen zeigt die UKF-Rate, die weiter mindestens -0,03
         * verlangt ist.
         */
        const val GRUND_WEG_Q1_WACKLER_MGDL = 1.0

        /** Grund-weg-Ausgang: q1 zaehlt als nicht fallend, wenn es hoechstens [GRUND_WEG_Q1_WACKLER_MGDL] unter dem
         *  Vorzyklus liegt; ohne Vorzyklus immer. */
        fun grundWegQ1NichtFallend(q1: Double, vorQ1: Double): Boolean =
            vorQ1.isNaN() || q1 >= vorQ1 - GRUND_WEG_Q1_WACKLER_MGDL


        /**
         * Wie lange die Serienliste des Korrekturpfads Eintraege haelt
         * [ms] - bewusst laenger als das groesste einstellbare Fenster
         * (120 min), damit ein Hochstellen des Fensters keine Historie
         * findet, die schon weggeworfen wurde. Die Fensterung selbst
         * passiert beim Lesen.
         */
        const val CORRECTION_SERIES_KEEP_MS = 4L * 3_600_000L

        /**
         * Zusammenhaengende frische Zyklen bis zum Eintritt in die
         * Teilbasal-Stufe. Fest, nicht einstellbar: der Auftrag verlangt
         * einen festen Eintritt, damit im Rig-Vergleich nur der ANTEIL
         * variiert.
         */

        /**
         * Der Mahlzeitenstand als ABLEITUNG aus den Episodenbudgets.
         *
         * Als Funktion und nicht als Schnappschuss im Runner, weil die Zahlen
         * sich nach dem Runner noch AENDERN koennen: das Publikationsgate
         * laeuft spaeter und kann die Reservierung dieses Zyklus zurueckdrehen
         * (s. `EpisodeBudgets.pendingReservation`). Ein im Runner eingefrorener
         * Stand zeigte dann eine Menge, die es nicht mehr gibt - nicht im
         * naechsten Regelzyklus, aber im Trail und auf dem Schirm genau dieses
         * Zyklus. Das Plugin rechnet sie nach der Aufloesung neu, mit
         * DERSELBEN Funktion.
         *
         * T0-ANKER statt rollierender Fenster (Toni 08.08.): interessant ist
         * "wie viel stand nach 30/60 min ab Essensbeginn", nicht "letzte
         * 30 min" - die Werte wachsen bis zur Marke und frieren dann von
         * selbst ein.
         */
        /**
         * DIE HUELLENZAHLEN DIESES ZYKLUS - eine Funktion, zwei Aufrufer.
         *
         * Der Runner bildet sie VOR dem Publikations-Gate, das Plugin
         * danach noch einmal aus demselben Ledger - genau wie [mealStatsOf].
         * Wird die Reservierung vom Gate zurueckgedreht, sinken die Zaehler,
         * und die Anzeige DIESES Zyklus muss den gesunkenen Stand zeigen;
         * sonst meldet sie eine Menge verbraucht, die nie hinausging.
         *
         * Konsolidierung 2.0: das Mahlzeitenfundament ist entfallen - es gilt die Rechnung, die schon ohne
         * armiertes Fundament galt: die Huelle gegen `primeSpentU` (Verbrauch dieser Autorisierung im
         * Freigabefenster). Die Huelle ist die am Druck gepinnte Kredit-Huelle, sonst die eingestellte.
         */
        fun envelopeUseOf(
            episodes: app.aaps.fuse.plugin.ledger.EpisodeBudgets,
            livePrimeEnvelopeU: Double,
        ): HuellenStand = HuellenStand(
            envelopeU = episodes.creditEnvelopeU ?: livePrimeEnvelopeU,
            spentU = episodes.primeSpentU.coerceAtLeast(0.0),
        )

        /** Kredit-Huelle und ihr Verbrauch [U] - "verbucht" heisst an AAPS uebergeben, nicht pumpenbestaetigt. */
        data class HuellenStand(val envelopeU: Double, val spentU: Double)

        fun mealStatsOf(
            episodes: app.aaps.fuse.plugin.ledger.EpisodeBudgets,
            markerTs: Long,
            computeTs: Long,
        ): MealStats? = if (markerTs > 0 &&
            computeTs - markerTs <= (OnsetChannel.MARKER_WINDOW_MIN + 120) * 60_000L
        ) MealStats(
            sinceMin = ((computeTs - markerTs) / 60_000L).toInt(),
            totalU = episodes.mealDeliveries.sumOf { it.amountU },
            first30U = episodes.mealDeliveries.filter { it.ts - markerTs <= 30 * 60_000L }.sumOf { it.amountU },
            first60U = episodes.mealDeliveries.filter { it.ts - markerTs <= 60 * 60_000L }.sumOf { it.amountU },
        ) else null

        /**
         * Die Laufzeitpruefung der Konfiguration - EIGENE Funktion, damit sie
         * pruefbar ist.
         *
         * Sie stand als `.also { … }` in `readConfig()` und war damit nur ueber
         * einen vollstaendig gemockten Preference-Baum erreichbar. Ergebnis: sie
         * war ungetestet, und am 11.08. lief sie eine Stunde lang mit einer
         * Schranke, die legale Einstellungen abgewiesen haette (s. u.).
         */
        internal fun validate(it: Config) {
            // Die Preference-Grenzen gelten nur im Einstellungsdialog. Ein Wert aus
            // einem alten Import geht daran vorbei — deshalb hier nochmal, und zwar
            // werfend, damit der Guard daraus einen benannten Abbruch macht.
            require(it.smbRatio.isFinite() && it.smbRatio in FuseDoubleKey.SmbRatio.min..FuseDoubleKey.SmbRatio.max) { "smbRatio=${it.smbRatio}" }
            require(it.smbRatioRise.isFinite() && it.smbRatioRise in FuseDoubleKey.SmbRatioRise.min..FuseDoubleKey.SmbRatioRise.max) { "smbRatioRise=${it.smbRatioRise}" }
            // Audit R95 F-P1-05: der Zyklus prueft NOCHMAL, weil Import und
            // Migration am Einstellungsdialog vorbeikommen.
            //
            // ABER: die Schranke wird aus dem KEY abgeleitet, nicht danebengeschrieben.
            // Am 11.08. stand hier `primeEnvelopeU in 0.0..2.0` als Literal, waehrend
            // der Key auf 0.0..3.0 angehoben wurde. Folge: wer im Dialog 2,5 einstellt -
            // also genau das, wofuer die Anhebung gemacht war -, laesst `readConfig()`
            // in JEDEM Zyklus werfen. Der Guard macht daraus `abort("config: ...")`,
            // und FUSE gibt gar nichts mehr ab. Nicht nur keinen Prime: den ganzen
            // Regler, dauerhaft, ohne Dialogfehler und ohne Alarm - der einzige Hinweis
            // steht als `abortReason` im Trail.
            //
            // Eine Laufzeitgrenze, die STRENGER ist als der Dialog, verbietet legale
            // Einstellungen. Deshalb: wo ein Key die Grenze kennt, kommt sie von dort.
            require(it.riseRampLowR.isFinite() && it.riseRampLowR in FuseDoubleKey.RiseRampLowR.min..FuseDoubleKey.RiseRampLowR.max) { "riseRampLowR=${it.riseRampLowR}" }
            require(it.riseRampHighR.isFinite() && it.riseRampHighR in FuseDoubleKey.RiseRampHighR.min..FuseDoubleKey.RiseRampHighR.max) { "riseRampHighR=${it.riseRampHighR}" }
            require(it.riseRampHighR > it.riseRampLowR) { "riseRamp ${it.riseRampLowR}..${it.riseRampHighR} invertiert" }
            require(it.mealRunningMinR.isFinite() && it.mealRunningMinR in FuseDoubleKey.MealRunningMinR.min..FuseDoubleKey.MealRunningMinR.max) { "mealRunningMinR=${it.mealRunningMinR}" }
            require(it.mealRisingMinBgMgdl.isFinite() && it.mealRisingMinBgMgdl in FuseDoubleKey.MealRisingMinBgMgdl.min..FuseDoubleKey.MealRisingMinBgMgdl.max) { "mealRisingMinBgMgdl=${it.mealRisingMinBgMgdl}" }
            require(it.maxSmbU.isFinite() && it.maxSmbU in FuseDoubleKey.MaxSmbU.min..FuseDoubleKey.MaxSmbU.max) { "maxSmbU=${it.maxSmbU}" }
            require(it.guardFloorMgdl.isFinite() && it.guardFloorMgdl in FuseDoubleKey.GuardFloorMgdl.min..FuseDoubleKey.GuardFloorMgdl.max) { "guardFloorMgdl=${it.guardFloorMgdl}" }
            require(
                it.positiveDescentHorizonMin.isFinite() &&
                    it.positiveDescentHorizonMin in FuseDoubleKey.PositiveDescentHorizonMin.min..FuseDoubleKey.PositiveDescentHorizonMin.max
            ) { "positiveDescentHorizonMin=${it.positiveDescentHorizonMin}" }
            require(it.iobThPercent in FuseIntKey.IobThPercent.min..FuseIntKey.IobThPercent.max) { "iobThPercent=${it.iobThPercent}" }
            require(it.releaseHorizonMin in FuseIntKey.ReleaseHorizonMin.min..FuseIntKey.ReleaseHorizonMin.max) { "releaseHorizonMin=${it.releaseHorizonMin}" }
            // Gleiche Grenzen wie DriveDecayModel.ExponentialDecay - sonst wirft der
            // Kern bei einem Wert, den der Einstellungsdialog erlaubt hat.
            require(it.driveTauMin in FuseIntKey.DriveTauMin.min..FuseIntKey.DriveTauMin.max) { "driveTauMin=${it.driveTauMin}" }
            require(it.absorptionCreditWindowMin in FuseIntKey.AbsorptionCreditWindowMin.min..FuseIntKey.AbsorptionCreditWindowMin.max) { "absorptionCreditWindowMin=${it.absorptionCreditWindowMin}" }
            require(it.markerBoostMaxMin in FuseIntKey.MarkerBoostMaxMin.min..FuseIntKey.MarkerBoostMaxMin.max) { "markerBoostMaxMin=${it.markerBoostMaxMin}" }
            require(
                it.evidenceReboundOverrideMaxMin in
                    FuseIntKey.EvidenceReboundOverrideMaxMin.min..FuseIntKey.EvidenceReboundOverrideMaxMin.max
            ) { "evidenceReboundOverrideMaxMin=${it.evidenceReboundOverrideMaxMin}" }
            require(it.nightStartMin in 0..1439 && it.nightEndMin in 0..1439) { "nightWindow=${it.nightStartMin}..${it.nightEndMin}" }
            require(it.nightDeadbandMgdl.isFinite() && it.nightDeadbandMgdl in FuseDoubleKey.NightDeadbandMgdl.min..FuseDoubleKey.NightDeadbandMgdl.max) { "nightDeadbandMgdl=${it.nightDeadbandMgdl}" }
            require(it.reboundDeadbandMgdl.isFinite() && it.reboundDeadbandMgdl in FuseDoubleKey.ReboundDeadbandMgdl.min..FuseDoubleKey.ReboundDeadbandMgdl.max) { "reboundDeadbandMgdl=${it.reboundDeadbandMgdl}" }
            require(it.correctionDeadbandMgdl.isFinite() && it.correctionDeadbandMgdl in FuseDoubleKey.CorrectionDeadbandMgdl.min..FuseDoubleKey.CorrectionDeadbandMgdl.max) { "correctionDeadbandMgdl=${it.correctionDeadbandMgdl}" }
            require(it.reboundWindowMin in FuseIntKey.ReboundWindowMin.min..FuseIntKey.ReboundWindowMin.max) { "reboundWindowMin=${it.reboundWindowMin}" }
            require(it.driveLowerQuantilePct in PairSlopeBand.MIN_PCT..PairSlopeBand.MAX_PCT) {
                "driveLowerQuantile=${it.driveLowerQuantilePct}"
            }
            require(it.theilSenWindowMin in FuseIntKey.TheilSenWindowMin.min..FuseIntKey.TheilSenWindowMin.max) {
                "theilSenWindowMin=${it.theilSenWindowMin}"
            }
            require(it.zeroLatchCalmExitMin in FuseIntKey.ZeroLatchCalmExitMin.min..FuseIntKey.ZeroLatchCalmExitMin.max) { "zeroLatchCalmExitMin=${it.zeroLatchCalmExitMin}" }
            require(it.zeroLatchReasonGoneExitCycles in FuseIntKey.ZeroLatchReasonGoneExitCycles.min..FuseIntKey.ZeroLatchReasonGoneExitCycles.max) { "zeroLatchReasonGoneExitCycles=${it.zeroLatchReasonGoneExitCycles}" }
            require(it.zeroLatchCalmDistanceMgdl.isFinite() && it.zeroLatchCalmDistanceMgdl in FuseDoubleKey.ZeroLatchCalmDistanceMgdl.min..FuseDoubleKey.ZeroLatchCalmDistanceMgdl.max) { "zeroLatchCalmDistanceMgdl=${it.zeroLatchCalmDistanceMgdl}" }
            require(it.zeroLatchMaxBgMgdl.isFinite() && it.zeroLatchMaxBgMgdl in FuseDoubleKey.ZeroLatchMaxBgMgdl.min..FuseDoubleKey.ZeroLatchMaxBgMgdl.max) { "zeroLatchMaxBgMgdl=${it.zeroLatchMaxBgMgdl}" }
            require(it.tailFloorMgdl.isFinite() && it.tailFloorMgdl in FuseDoubleKey.TailFloorMgdl.min..FuseDoubleKey.TailFloorMgdl.max) { "tailFloorMgdl=${it.tailFloorMgdl}" }
            require(it.tailRecoveryU.isFinite() && it.tailRecoveryU in FuseDoubleKey.TailRecoveryU.min..FuseDoubleKey.TailRecoveryU.max) { "tailRecoveryU=${it.tailRecoveryU}" }
            require(it.bolusShareLambda.isFinite() && it.bolusShareLambda in FuseDoubleKey.BolusShareLambda.min..FuseDoubleKey.BolusShareLambda.max) { "bolusShareLambda=${it.bolusShareLambda}" }
            require(it.onsetEnvelopeU.isFinite() && it.onsetEnvelopeU in FuseDoubleKey.OnsetEnvelopeU.min..FuseDoubleKey.OnsetEnvelopeU.max) { "onsetEnvelopeU=${it.onsetEnvelopeU}" }
            require(it.primeEnvelopeU.isFinite() && it.primeEnvelopeU in FuseDoubleKey.PrimeEnvelopeU.min..FuseDoubleKey.PrimeEnvelopeU.max) { "primeEnvelopeU=${it.primeEnvelopeU}" }
            require(it.liabilityHorizonMin >= 30 && it.liabilityHorizonMin >= it.releaseHorizonMin && it.liabilityHorizonMin <= 360) {
                "liabilityHorizon=${it.liabilityHorizonMin} (releaseHorizon=${it.releaseHorizonMin}, UI 30..360)"
            }
            // P0 des Liveness-Bauvertrags: der Kanaldeckel ist eine tragende
            // Grenze - ein Unsinnswert (0 %, 500 %) darf nie stillschweigend
            // rechnen, sondern muss den Zyklus benannt abbrechen.
            require(it.livenessMealPowerMin in FuseIntKey.LivenessMealPowerMin.min..FuseIntKey.LivenessMealPowerMin.max) { "livenessMealPowerMin=${it.livenessMealPowerMin}" }
            // CENTRAL-ONLY (Legacy-Cleanup, Tonis Vertrag 29.08. nachts):
            // die vier Profilwerte sind die EINZIGE Dosierpolitik - immer
            // gesetzt (echte Defaults), immer im Rahmen, relational
            // fail-closed: K nie offener als M. Typisierte Ablehnung, nie
            // stiller Tausch.
            require(it.correctionExposureLimitU.isFinite() && it.correctionExposureLimitU in FuseDoubleKey.CorrectionExposureLimitU.min..FuseDoubleKey.CorrectionExposureLimitU.max) { "correctionExposureLimitU=${it.correctionExposureLimitU}" }
            require(it.mealExposureLimitU.isFinite() && it.mealExposureLimitU in FuseDoubleKey.MealExposureLimitU.min..FuseDoubleKey.MealExposureLimitU.max) { "mealExposureLimitU=${it.mealExposureLimitU}" }
            require(it.correctionDemandRatioCap.isFinite() && it.correctionDemandRatioCap in FuseDoubleKey.CorrectionDemandRatioCap.min..FuseDoubleKey.CorrectionDemandRatioCap.max) { "correctionDemandRatioCap=${it.correctionDemandRatioCap}" }
            require(it.mealDemandRatioCap.isFinite() && it.mealDemandRatioCap in FuseDoubleKey.MealDemandRatioCap.min..FuseDoubleKey.MealDemandRatioCap.max) { "mealDemandRatioCap=${it.mealDemandRatioCap}" }
            require(it.correctionExposureLimitU <= it.mealExposureLimitU) { "correctionExposureLimitU=${it.correctionExposureLimitU} > meal ${it.mealExposureLimitU}" }
            require(it.correctionDemandRatioCap <= it.mealDemandRatioCap) { "correctionDemandRatioCap=${it.correctionDemandRatioCap} > meal ${it.mealDemandRatioCap}" }
            require(it.livenessReArmMin in FuseIntKey.LivenessReArmMin.min..FuseIntKey.LivenessReArmMin.max) { "livenessReArmMin=${it.livenessReArmMin}" }
            require(it.livenessBgMinDayMgdl.isFinite() && it.livenessBgMinDayMgdl in FuseDoubleKey.LivenessBgMinDayMgdl.min..FuseDoubleKey.LivenessBgMinDayMgdl.max) { "livenessBgMinDayMgdl=${it.livenessBgMinDayMgdl}" }
            require(it.livenessBgMinNightMgdl.isFinite() && it.livenessBgMinNightMgdl in FuseDoubleKey.LivenessBgMinNightMgdl.min..FuseDoubleKey.LivenessBgMinNightMgdl.max) { "livenessBgMinNightMgdl=${it.livenessBgMinNightMgdl}" }
            require(it.livenessBgMinMarkerOnlyMgdl.isFinite() && it.livenessBgMinMarkerOnlyMgdl in FuseDoubleKey.LivenessBgMinMarkerOnlyMgdl.min..FuseDoubleKey.LivenessBgMinMarkerOnlyMgdl.max) { "livenessBgMinMarkerOnlyMgdl=${it.livenessBgMinMarkerOnlyMgdl}" }
        }

        /** Raster des selbst gebauten IOB-Arrays. 5 min wie in AAPS — feiner
         *  waere teurer, ohne dass der Predictor davon profitiert. */
        const val IOB_GRID_MS = 5 * 60_000L

        /** Reserve hinter dem Haftungshorizont, damit das Array-Ende-Gate nicht
         *  an einer Rundung scheitert. */
        const val IOB_MARGIN_MIN = 30

        /** Name des Schwanz-Vetos in `bindingLimit` (C4). */
        const val TAIL_VETO = "TAIL_LIABILITY"

        /** Rasterluft des Erwartungs-Lifts - dieselbe wie bei Prime (E-034). */
        const val EK_TICK_EPS = 1e-9

        /** A: die Quellen des Normalwegs - im Kontofenster bucht ihre Menge als normal, wenn der Normalbedarf sie trug. */
        val EK_NORMALWEG: Set<app.aaps.fuse.core.controller.ExposureGate.FinalSource> = setOf(
            app.aaps.fuse.core.controller.ExposureGate.FinalSource.NORMAL,
            app.aaps.fuse.core.controller.ExposureGate.FinalSource.NORMAL_SUBSTEP,
        )

        /** Name der Kontosperre aus dem Tieftor (Null-Tor) - Exportwert, nicht umbenennen. */
        const val SPERRE_TIEFTOR = "LOW_THREAT"

        /** KANDIDAT W (Pruefstand): so viele Minuten Vorgeschichte haelt die Wendeerkennung. */
        const val WENDE_VERLAUF_MIN = 30

        /** KANDIDAT W (Pruefstand): laengstens so viele Minuten zaehlt ein Zyklus fuer die Rate der Wendephase. */
        const val WENDE_ZYKLUS_MAX_MIN = 5.0

        // Konsolidierung 2.0: die Direktdosis-Familie (EK_DIREKTDOSIS, volle Kontobuchung) ist entfallen.

        /** Rundungsluft des Schwanz-Vetos [U]. Ein Spielraum von exakt 0 ist
         *  KEIN Vertragsbruch - er ist die Grenze, und die Menge wurde genau an
         *  ihr gewaehlt. */
        const val TAIL_VETO_EPS_U = 1e-9

        /**
         * KUERZEN STATT VERWERFEN: die groesste Menge in ganzen
         * Pumpenschritten UNTER [startU], die [besteht]; 0, wenn keine besteht.
         *
         * Die Kappe des Schwanzes rechnet "1 U kostet 1 U Spielraum". Die
         * Schlusspruefung rechnet dieselbe Menge mit ihrer Wirkung bis zum
         * Horizont (in mg/dl, mit dem ISF davor) UND ihrer Restwirkung danach -
         * liegt der ISF hinter dem Horizont tiefer, kostet 1 U mehr als 1 U
         * Spielraum. Eine auf die Kappe
         * zugeschnittene Menge fiel dann durch und wurde GANZ verworfen,
         * obwohl ein kleinerer Schritt dieselbe Pruefung bestand: im
         * Mahlzeitenanstieg ein erzwungener Nullzyklus nach dem anderen.
         *
         * Die Pruefung selbst bleibt die Instanz: jede Stufe geht durch
         * [besteht], keine Grenze wird abgeschaltet oder geschaetzt. Beide
         * Pruefungen (Guard-Bahn und Schwanz) werden mit kleinerer Menge nur
         * leichter, deshalb ist die erste bestehende Stufe von oben die
         * groesste.
         */
        internal fun groessteBestehendeMenge(startU: Double, schrittU: Double, besteht: (Double) -> Boolean): Double {
            if (!(startU > 0.0) || !(schrittU > 0.0) || !startU.isFinite() || !schrittU.isFinite()) return 0.0
            // startU selbst ist schon verworfen: erst der naechste ganze
            // Schritt darunter (dieselbe Rasterung wie die Freigabe).
            var n = kotlin.math.ceil(startU / schrittU - 1e-9).toLong() - 1
            while (n >= 1) {
                val u = Math.round(n * schrittU * 1_000_000.0) / 1_000_000.0
                if (besteht(u)) return u
                n--
            }
            return 0.0
        }

        /**
         * Wie weit der Lieferanker der Transportmenge zurueckreichen darf [min]
         * (C3).
         *
         * Anker ist der FRUEHESTE plausible Lieferzeitpunkt - konservativ ist
         * frueh, weil dann mehr Wirkung ins Bewertungsfenster faellt. Der
         * aelteste offene Vorschlag kann aber beliebig alt sein (eine Zeile
         * bleibt offen, bis sie bewiesen ist), und ein stundenalter Anker
         * verschoebe den Modelltraeger so weit, dass er das Fenster nicht mehr
         * deckt - der Zyklus fiele dann dauerhaft mit PENDING_MODEL_TOO_SHORT
         * aus.
         *
         * 30 min sind rund das Doppelte der GEMESSENEN Groesse: 765
         * Medtrum-SMBs, Sichtbarkeits-Latenz p99 175 s, MAX 854 s, maximaler
         * Pump-ID-Verzug 901 s.
         */
        const val TRANSPORT_ANCHOR_MAX_AGE_MIN = 30

        /** Lieferanker der synthetischen Dosis - s. [TRANSPORT_ANCHOR_MAX_AGE_MIN].
         *  Ohne offene Zeile ist `computeTs` die ehrliche Antwort: dann ist die
         *  Menge gerade erst publiziert worden. */
        internal fun transportAnchorTs(oldestOpenTs: Long?, computeTs: Long): Long =
            oldestOpenTs?.coerceIn(computeTs - TRANSPORT_ANCHOR_MAX_AGE_MIN * 60_000L, computeTs) ?: computeTs

        /**
         * DER SPAETESTE plausible Lieferzeitpunkt eines Postens (C3-01/G.1).
         *
         * Die reale Lieferzeit ist unbekannt; bekannt ist die SPANNE. Ihr
         * rechtes Ende ist `computeTs`: die Menge wurde kommandiert, und die
         * gemessene Sichtbarkeits-Latenz (765 Medtrum-SMBs: p99 175 s, MAX
         * 854 s) laeuft der Lieferung NACH, nicht voraus - eine Lieferung in
         * der Zukunft anzunehmen waere Spekulation, keine Konservativitaet.
         *
         * Fuer die RESTHAFTUNG am Horizont ist dieses Ende die pessimistische
         * Wahl: je spaeter geliefert, desto weniger Wirkung ist bis H
         * verbraucht, desto mehr haftet danach. Der FRUEHESTE Anker
         * ([transportAnchorTs]) bleibt der der BAHN - dort ist frueh
         * pessimistisch. Zwei Zwecke, zwei Enden derselben Spanne.
         */
        internal fun transportAnchorLatestTs(earliestTs: Long, computeTs: Long): Long =
            maxOf(earliestTs, computeTs)

        /**
         * Die Posten dieses Zyklus als EINZELNE Dosen (C3-01 + C3-02).
         *
         * Menge je Posten kommt aus dem Inclusion-Vertrag
         * ([TransportInclusion.modelledU]) und ist damit NIE kleiner als der
         * Ledgerwert; die beiden Anker spannen die plausible Lieferzeit auf.
         * Posten ohne Menge fallen weg - eine 0-U-Dosis in der Bahn haette
         * keine Wirkung, wuerde aber den Schwanz-Vermerk unnoetig auf
         * `transportBounded` ziehen.
         */
        // 2.0 (Stufe 1, K2): der Serien-Deckel der Variante 2 (serienHeadroom)
        // ist entfernt. Die Serienliste `correctionDeliveries` wird weiter
        // gebucht, damit der Zustand fuer den Rueckweg auf 1.x vollstaendig
        // bleibt; 2.0 liest sie nicht.
        internal fun transportDoses(
            items: List<OpenTransportItem>,
            witness: TransportInclusion.IobSnapshotWitness?,
            computeTs: Long,
            /** Nachgewiesen aufgenommene Mengen ungebuchter Posten (TransportAufnahme). */
            aufgenommen: Map<String, Double> = emptyMap(),
        ): List<TransportDose> = items.mapNotNull { item ->
            val u = TransportInclusion.modelledU(item, witness, aufgenommen[item.proposalId])
            if (!(u > 0.0)) null else {
                val earliest = transportAnchorTs(item.bestKnownTs, computeTs)
                TransportDose(item.proposalId, u, earliest, transportAnchorLatestTs(earliest, computeTs))
            }
        }

        /**
         * Die Restwirkung EINES Postens am Haftungshorizont (C4a je Posten).
         *
         * Genommen wird der Anker mit der GROESSEREN Restwirkung. Bei jedem
         * fallenden Modell ist das der spaete; die Maximumbildung steht
         * trotzdem da, weil die Aussage dann an der RECHNUNG haengt und nicht
         * an der Annahme, das Modell sei monoton.
         *
         * Ohne Einheitskern ist die Restwirkung UNBEKANNT (`null`), nicht 0 -
         * dann rechnet [TailLiability.Dose] mit der vollen Menge und der
         * Vermerk sagt `transportBounded`.
         */
        internal fun tailTransportDose(
            dose: TransportDose,
            kernel: UnitInsulinKernel?,
            liabilityHorizonTs: Long,
        ): TailLiability.Dose = TailLiability.Dose(
            amountU = dose.amountU,
            residualAtHU = kernel?.let { k ->
                maxOf(
                    KernelPendingInsulin(k, dose.amountU, dose.earliestTs).iobAt(liabilityHorizonTs),
                    KernelPendingInsulin(k, dose.amountU, dose.latestTs).iobAt(liabilityHorizonTs),
                )
            },
        )
    }

    /**
     * Stationen des Sofortbatch-Endpfads samt Ruhe-Telemetrie.
     *
     * Konsolidierung 2.0: Sofortanteil und Ruhe-Ausgang sind entfallen. Der
     * Block bleibt fuer den Trail (Feldnamen unveraendert); ihre Felder
     * (Ruhemodus, Zaehler, Gefahren, offene Menge, Ruhe-Mengen) stehen
     * neutral auf 0/null, die uebrigen Stationen rechnen wie bisher.
     */
    data class UpfrontChain(
        val recoveryMode: String?,
        /** Welche Behandlung der ruhige Pfad gewaehlt hat, sonst null. */
        val calmTreatment: String?,
        val recoveryStreak: Int,
        /**
         * Warum ein geladener Ruhezaehler verworfen wurde - typisiert.
         * Ein stilles "streak 0" liesse "nie beobachtet" und "durch
         * Konfigurationswechsel entwertet" ununterscheidbar.
         */
        val recoveryTrackReset: String?,
        val recoveryRequired: Int,
        val recoveryDenial: String?,
        val currentHazard: String?,
        /**
         * OB DAS HISTORISCHE REBOUND-FENSTER DIESE DIREKTDOSIS NOCH SPERRT.
         *
         * Zwei verschiedene Aussagen, die nicht verwechselt werden duerfen:
         * `state.reboundSuppressedByMarker` sagt, dass die HEURISTIK-Bremse
         * durch den Boost entwaffnet ist; dieses Feld sagt, ob die
         * ausdrueckliche Autorisierung DIESE Kette traegt. Die Anzeige hat
         * beides frueher in einen Satz gezogen und damit eine Freigabe
         * behauptet, die im Direktdosis-Pfad nicht galt.
         *
         * `null` = es lag ueberhaupt kein Rebound-Fenster an. Konsolidierung
         * 2.0: die Direktdosis-Autorisierung ist entfallen - bei anliegendem
         * Fenster steht das Feld deshalb auf false.
         */
        val reboundExemptByAuthority: Boolean?,
        /**
         * DER STABILITAETSNACHWEIS, wie er die Freigabe getragen oder
         * gehalten hat. Ohne diese Felder ist am Geraet nicht erkennbar,
         * welcher Abschnitt gerade sperrt und wie lange noch (Toni 28.08.).
         *
         * `stabilisation` ist der freigabewirksame Wert. `verdict` beschreibt
         * das groessere Fenster und kann davon abweichen - ein historischer
         * Rueckgang bis auf das heutige Niveau laesst es FALLING melden,
         * waehrend der juengste Abschnitt laengst innerhalb der Toleranz ist.
         */
        val stabilisation: String,
        val stabilityVerdict: String,
        val stabilityReason: String,
        /** Die TATSAECHLICH beobachtete Spanne des juengsten Abschnitts [min]. */
        val recentSpanMin: Double,
        /** Netto ueber den juengsten Abschnitt [mg/dl]. */
        val recentNetMgdl: Double,
        /** Groesster Rueckgang dort [mg/dl] und ueber welche Dauer. */
        val recentWorstDropMgdl: Double,
        val recentWorstDropSpanMin: Double,
        /** Was der bindende Abschnitt haette fallen duerfen [mg/dl]. */
        val allowedDropMgdl: Double,
        /** Der Vertrag als Zahl: welcher Dauerabfall passiert hoechstens. */
        val acceptedSustainedFallMgdlPerMin: Double,
        /** Wie viele Zyklen die Reihe rueckwirkend belegt. */
        val stabilityConfirmedCycles: Int,
        val guardDistanceMgdl: Double?,
        /**
         * Was der NORMALE Pfad vor jedem Sofortbatch-Hub verlangt [U].
         *
         * Getrennt von [beforeMarkerFloorU] gefuehrt, weil die beiden nur im
         * ruhigen Pfad zusammenfallen: sobald `liftUpfront` laeuft, traegt
         * `beforeMarkerFloorU` bereits die gehobene Batchmenge. Ohne diese
         * Spalte laesst sich nicht belegen, dass der ruhige Pfad den Bedarf
         * nicht ueberschritten hat.
         */
        val normalNeedBeforeMarkerFloorU: Double,
        /** Der noch offene Sofortanteil [U]. */
        val upfrontOpenU: Double,
        /**
         * Was der ruhige Pfad in DIESEM Zyklus hoechstens zugelassen haette
         * [U] - reine Beobachtung, kein Steuerwert. 0, solange der Modus
         * nicht CALM_RECOVERED ist.
         */
        val calmEligibleU: Double,
        /** Was der ruhige Pfad in den schrittweisen Pfad verschoben hat [U]. */
        val calmShiftedU: Double,
        /**
         * Was der bedarfsbegrenzte Ruhe-Kandidat zusaetzlich wirksam gemacht
         * hat [U] - reiner Bedarf, provenienzfrei, ohne Grant. 0, wenn er
         * nicht gegriffen hat.
         */
        val calmDemandU: Double,
        /** Warum der Endriegel genullt hat - typisiert. */
        val descentGateCause: String,
        /**
         * Der Grund, aus dem der gemeinsame Endcheck den bereits gemergten
         * Ruhe-Kandidaten doch verworfen hat; null, wenn er durchkam oder
         * gar nicht erst entstand.
         */
        val calmDeniedByFinalVerify: String?,
        /** Der autorisierte Grant dieses Zyklus [U], 0 wenn keiner. */
        val grantU: Double,
        val grantSource: String?,
        /** Menge VOR MarkerFloor (nach finalVerify). */
        val beforeMarkerFloorU: Double,
        /** Menge NACH MarkerFloor. */
        val afterMarkerFloorU: Double,
        /**
         * Wieviel MarkerFloor angehoben hat [U]. Die Kernzahl der
         * Sicherheitskante.
         *
         * PRAEZISIERT AM 28.08., weil hier eine inzwischen falsche Zusage
         * stand: "im ruhigen Pfad muss sie beweisbar 0 bleiben, weil dort gar
         * kein MEAL_UPFRONT-Grant entsteht". Das gilt fuer die
         * NICHT-dosierwirksamen Ruhemodi - DEMAND_LIMITED und
         * SHIFT_TO_DEFERRED stempeln keinen Grant, also greift der Boden
         * mangels `grant` gar nicht.
         *
         * Unter CALM_BATCH (Bauauftrag Toni 25.08. spaet) ist es anders und
         * MUSS es sein: dieser Modus erreicht `liftUpfront`, stempelt einen
         * MEAL_UPFRONT-Grant, und damit hat der Boden etwas, worauf er
         * zurueckfaellt. GEMESSEN in der Plateau-Endpfadprobe: `vorFloor 0,00
         * -> nachFloor 1,95`, waehrend der normale Pfad 0,00 verlangte. Die
         * gesamte freigegebene Menge stammt dort also aus dem Boden.
         *
         * Das ist der Vertrag vom 11.08. (Vetos duerfen den markerfinanzierten
         * Anteil senken, aber nicht unter ihn) und keine Umgehung. Es ist aber
         * auch genau die Form des gemessenen Abendfalls - deshalb steht die
         * Zahl hier im Export und wird in der Endpfadprobe ausdruecklich
         * behauptet, statt nebenbei zu passieren.
         */
        val markerFloorLiftU: Double,
        /** Menge NACH dem Endriegel (MeasuredDescentGate). */
        val afterDescentGateU: Double,
        /**
         * Die ANGEFORDERTE RT-Menge - und ausdruecklich NICHT "publiziert".
         *
         * Der Runner kennt die Publikation nicht: die Reihenfolge ist
         * `Runner -> Publikationsgate -> persistVerified -> resolveReservation`.
         * Hier stand "publishedU", und damit haette eine blosse Anforderung
         * in jeder Auswertung als abgegeben gegolten (Toni 25.08. spaet).
         * Die angenommene Menge ergaenzt das Plugin nach dem Gate.
         */
        val requestedRtU: Double,
    )

    data class Outcome(
        val decision: FuseController.Decision,
        val tbr: FuseController.TbrRequest?,
        /**
         * WAS DIE TBR DIESES ZYKLUS AN DER PUMPE TUT - aus EINER Lesung: ob die Pumpe danach anders faehrt
         * ([tbrChanged]) und (F01) ob sie die Basalabgabe hebt ([tbrRaisesDelivery]).
         *
         * Hier und nicht im Plugin gerechnet, weil hier BEIDES vorliegt: die
         * laufende Sicht (`currentTbr`) und die neue Anforderung. Ein zweiter
         * Lesevorgang im Plugin koennte sich mitten im Zyklus widersprechen -
         * davor warnt schon der Kommentar an `processedTbrEbData`.
         *
         * F01: ONE bundled field on purpose. This class is at the JVM limit for method parameters; one more single
         * field gave `ClassFormatError: Too many arguments in method signature` when the class was loaded.
         */
        val tbrUrteil: TbrUrteil,
        /**
         * DAS TYPISIERTE IobTotal DIESES ZYKLUS (Fixvertrag Toni 30.08.).
         *
         * Das Plugin uebernimmt es in `APSResult.iobData`, damit der
         * DeviceStatus den `openaps.iob`-Block traegt (netto/basaliob/
         * activity/time). Ohne ihn faellt Nightscout auf eine EIGENE
         * Rechnung aus den Bolus-Treatments zurueck (Befund: mehrere Einheiten bei
         * echtem Netto-IOB nahe null) und der Bolus-Assistent rechnet falsch.
         * KEINE zweite Semantik aus RT.IOB - genau das hier ist das im
         * Zyklus gerechnete, valid-geprueft Original. `null` = Abbruch,
         * bevor ein gueltiges IOB vorlag.
         */
        val iobTotal: app.aaps.core.interfaces.aps.IobTotal? = null,
        /**
         * DIE LAGE DIESES ZYKLUS fuer den Erwartungs-Ledger.
         *
         * Hier gebildet und nicht im Plugin nachgebaut: alle sechs Groessen
         * entstehen waehrend des Laufs, und eine zweite Herleitung aus
         * Teilinformationen waere eine driftende Wahrheit. `ledgerSealed`
         * bleibt offen - ob sich die Generation versiegeln liess, weiss erst
         * das Plugin nach dem Publikations-Gate.
         *
         * `null` heisst "dieser Pfad hat keine gebildet" und ergibt beim
         * Klassifizieren EXCLUDED - die sichere Richtung.
         */
        val expectationSituation: ExpectationLedger.Situation? = null,
        /**
         * KENNUNG DES REGELWERKS fuer den Erwartungs-Ledger.
         *
         * Bewusst DIESELBE, die der Export schon fuehrt
         * ([FuseStateJson.hashOf]) - versioniert ueber RULE_SET_VERSION und
         * seit Monaten gepflegt. Ein zweiter, eigener Hash waere eine zweite
         * Wahrheit ueber dieselbe Frage; die beiden liefen mit dem naechsten
         * Parameter auseinander, und niemand saehe welcher recht hat.
         *
         * Leer heisst "nicht bestimmbar" (nicht-endliche Werte in der
         * Konfiguration). Dann reiht der Recorder nichts ein - eine
         * Behauptung ohne bekanntes Regelwerk ist spaeter nicht vergleichbar.
         */
        val configGeneration: String = "",
        val prediction: PredictorResult?,
        /**
         * Die BREMSBAHN, sofern gerechnet (S0).
         *
         * Sie steht hier, weil der Guard gegen das Minimum ueber BEIDE Bahnen
         * entscheidet: stammt das Minimum aus der Bremse, erklaert die
         * Hub-Zerlegung der Hauptbahn den falschen Ort. Ohne dieses Feld
         * wuerde der Export genau den Fehler wiederholen, den die getrennten
         * Zeitindizes gerade beheben.
         */
        val restraint: PredictorResult? = null,
        /**
         * DOSIERNEUTRALER Tau-/Wende-Shadow. Keine Entscheidung liest dieses
         * Feld; es wird ausschliesslich in den FUSE-Trail exportiert.
         */
        val turnResponseShadow: TurnResponseShadow.Report? = null,
        /** Hat die Replay-Trendregel in DIESEM Zyklus die Bahn veraendert?
         *  Am Geraet konstruktionsbedingt immer false (Override ist null). */
        val trendRuleApplied: Boolean = false,
        /**
         * Die SICHERHEITSKANTE am Haftungshorizont, aus der der Schwanz sein
         * Budget rechnet - EINMAL ohne und einmal mit der Ankuendigung.
         *
         * Beide nebeneinander, weil ihre DIFFERENZ die Groesse ist, um die es
         * geht: sie beziffert, was die Zirkularitaet kostet. `conditional`
         * ist null, wenn kein Kredit lief oder der Schalter aus ist.
         */
        val tailLowerUnconditionalMgdl: Double? = null,
        val tailLowerConditionalMgdl: Double? = null,
        /** Je Bahn EINZELN, bedingt und unbedingt. Ohne sie war im
         *  Live-Trail nicht zu sehen, dass die Hebung der Hauptbahn von der
         *  unbedingten Bremsbahn vollstaendig kassiert wurde - die
         *  kombinierten Werte sahen schlicht gleich aus. */
        val tailLowerMainUncondMgdl: Double? = null,
        val tailLowerMainCondMgdl: Double? = null,
        val tailLowerRestraintUncondMgdl: Double? = null,
        val tailLowerRestraintCondMgdl: Double? = null,
        val sourceTs: Long?,
        val computeTs: Long,
        val health: Health?,
        val gate: FusePumpGate.Result,
        val reason: String,
        val alarm: Boolean,
        /** Nullbar heisst UNBEKANNT, nicht 0 — ein Zyklus, der am fehlenden
         *  Profil endet, kennt weder Ziel noch ISF. */
        val bgMgdl: Double?,
        val targetMgdl: Double?,
        /** Woher das Ziel kam: `TT` oder `profile`. Steht im `RT.reason`, damit
         *  im Nachhinein nie geraten werden muss, gegen welches Ziel FUSE
         *  gerechnet hat. */
        val targetSource: String?,
        /** Das Signal des Zyklus - auch auf den Abbruchpfaden NACH Schritt 1.
         *  Genau dort wird es gebraucht: direkt nach einem Sensorwechsel oder
         *  einer Kalibrierung liefert Theil-Sen mangels Punkten `null`, der
         *  Zyklus bricht ab, und ohne dieses Feld fehlte im Export ausgerechnet
         *  dann die Fenstergrenze, die den Abbruch erklaert. */
        val signal: FuseSignalSource.Signal?,
        /** Antriebsschaetzung inkl. Spreizung und Paaranzahl. Genau diese beiden
         *  Zahlen entscheiden nach dem ersten Lauf, ob das Quantil brauchbar
         *  gewaehlt war — deshalb gehoeren sie in den Grund, nicht ins Log. */
        val band: PairSlopeBand.Estimate?,
        /** Der angewandte Bolus-Deckungs-Abschlag. `null` nur auf Abbruchpfaden
         *  vor dem Bahnbau - im Erfolgsfall steht er IMMER da, auch bei
         *  lambda 0, damit "aus" von "alter Build ohne Abschlag" unterscheidbar
         *  bleibt. */
        val discount: DriveDiscount.Applied?,
        /** Zustand des Onset-Kanals dieses Zyklus. `null` nur auf
         *  Abbruchpfaden vor der Signalstufe. */
        val onset: OnsetChannel.Result?,
        /** Plan der Sofort-Freigabe dieses Zyklus. `null` nur auf
         *  Abbruchpfaden vor der Bahn. Konsolidierung 2.0: die Sofort-Freigabe
         *  ist entfallen, das Feld bleibt fuer den Trail und steht auf null. */
        val prime: PrimeRelease.Plan?,
        /** Ergebnis der Kandidatensuche. `null` = kein Vorschlag > 0 oder
         *  Abbruchpfad. */
        val candidate: CandidateSearch.Result?,
        /** Pruefer-Ausfall (z.B. KERNEL_*): Basis galt unveraendert. */
        val candidateGap: String?,
        /** Reine Rechenzeit dieses Zyklus [ms] - die Messgrundlage VOR jeder
         *  Akku-Optimierung (Kernel-Cache, inkrementelles Q1, Activity-Cache). */
        val computeDurationMs: Long?,
        /** Abgabe-Bilanz seit Marker-Druck - null ohne Marker. */
        val mealStats: MealStats?,
        // Konsolidierung 2.0: die Sicht aufs Mahlzeitenfundament (`mealFoundation`) und die manuelle Deckung nach
        // dem Marker (`manualBolusAfterMarkerU`) sind mit dem Fundament entfallen - der Export schreibt den Block mit
        // neutralen Werten (die Feldnamen bleiben, Abbau spaeter abgestimmt).
        /** Der SMB-Stand VOR der (entfallenen) Fundament-Anhebung [U] - reine Messung, die Normalentscheidung. */
        val preFoundationSmbU: Double = 0.0,
        /**
         * DIE URSACHE DER LAGE, gemessen VOR dem Fundament (Codex 19.08.).
         *
         * Beide Werte stammen aus DEMSELBEN Moment wie [preFoundationSmbU] -
         * Groessen aus verschiedenen Zeitpunkten zu paaren war in diesem
         * Projekt mehrfach die Fehlerquelle.
         */
        val preFoundationBlock: FuseController.Block = FuseController.Block.NONE,
        val preFoundationBindingLimit: String? = null,
        /** Was das Fundament ueber den normalen Vorschlag hinaus angehoben hat [U]. Konsolidierung 2.0: das Fundament
         *  ist entfallen - das Feld bleibt fuer Trail und Gleichwertigkeitsprobe und steht auf 0. */
        val foundationLiftU: Double = 0.0,
        /** PHASE-A-SOFORTANTEIL (iLet, Bauauftrag Toni 24.08.): der offene
         *  Boden VOR diesem Zyklus [U] (upfrontFloorU-Bilanz), die in DIESEM
         *  Zyklus als MEAL_UPFRONT angeforderte Menge [U] und der abgeleitete
         *  Zustand fuer Export/Viewer. Angefordert heisst NICHT publiziert
         *  oder pumpenbestaetigt - die Publikation entscheidet das Gate.
         *  Konsolidierung 2.0: der Sofortanteil ist entfallen, die fuenf
         *  Felder bleiben fuer den Trail und stehen auf 0/null. */
        val phaseAUpfrontPendingU: Double = 0.0,
        val phaseAUpfrontRequestedU: Double = 0.0,
        val phaseAUpfrontState: String? = null,
        /** Real in den schrittweisen Pfad uebertragen [U] - kumulativ. */
        val phaseAUpfrontTransferredU: Double = 0.0,
        /** Am Uebergang verfallen [U] - die Huelle nahm sie nicht mehr auf. */
        val phaseAUpfrontLapsedU: Double = 0.0,
        /** `null` = der Zyklus kam nicht bis zum Lesen der Einstellungen. Dann
         *  hat er auch keine Politik, und der Export sagt das statt eine zu
         *  erfinden. */
        val policy: Config?,
        /** Der REGLERZUSTAND dieses Zyklus, unveraendert wie er in `decide`
         *  ging. Als Referenz statt als neun einzelne Zahlen: so kann beim
         *  Erweitern kein Feld vergessen werden, und iobTH wird nicht ein
         *  zweites Mal gerechnet. */
        val state: FuseController.State?,
        /** Der Observer-Schritt. Traegt Phase, Health-Gruende und
         *  Safety-Gruende, die der Regler selbst nicht weitergibt. */
        val step: ObserverStep?,
        /** Die Regimegrenzen dieses Zyklus. Sie gehoeren in den Export, weil
         *  eine spaetere Nachrechnung sonst nicht weiss, welche Punkte
         *  ueberhaupt zu derselben Messreihe gehoeren. */
        val sensorEpoch: Long?,
        val calibrationEpoch: Long?,
        val isfMgdlPerU: Double?,
        val iobU: Double?,
        /** Basiswerte, die auch ein ABBRUCH-Zyklus kennt (Toni 08.08.: iobTH
         *  nie verstecken) - im Normalzyklus traegt sie der State, hier sind
         *  sie der Fallback fuer die Anzeige. */
        val iobThU: Double? = null,
        val maxIobU: Double? = null,
        /**
         * WELCHE Insulinkurve diese Zahlen erzeugt hat (Kontroll-Audit 09.08.).
         *
         * Ohne sie ist im Nachhinein nicht entscheidbar, ob zwei Zyklen
         * ueberhaupt vergleichbar sind: DIA und peak sind Profil-Eigenschaften
         * und koennen sich zwischen zwei Zeilen des Trails aendern, ohne dass
         * irgendetwas im Export das anzeigt. `null` auf Abbruchpfaden - dort
         * wurde keine Bahn gerechnet.
         */
        val insulinModel: app.aaps.fuse.core.predictor.InsulinModelProvenance? = null,
        /** Warum NICHT gerechnet wurde. `null` heisst: der Zyklus lief durch. */
        val abortReason: String?,
        /**
         * DIE STATIONEN DES SOFORTBATCH-ENDPFADS (Auflage Toni 25.08.).
         *
         * Ohne sie endet jede Kalibrierung bei "waere zulaessig gewesen" -
         * und genau dort war meine erste Deutung falsch: `MarkerFloor` hebt
         * einen typisierten Grant NACH dem `finalVerify` wieder auf die
         * autorisierte Menge an. Was der Guard-Boden geurteilt hat, sagt
         * also nichts darueber, was am Ende herauskommt.
         */
        val upfrontChain: UpfrontChain? = null,
        /** Aufnahmenachweis und Transportmenge dieses Zyklus (s.
         *  [TransportSicht]); `null` = vor dem Nachweis abgebrochen. */
        val transportSicht: TransportSicht? = null,
        /** Die WIRKSAME Segmentgrenze dieses Zyklus [ms] - s. GapPolicy. */
        val rSegmentBreakMs: Long = app.aaps.fuse.core.signal.GapPolicy.DEFAULT_R_SEGMENT_BREAK_MS,
        /** Die WIRKSAME Reifebedingung dieses Zyklus - s. MaturityPolicy. */
        val maturity: app.aaps.fuse.core.signal.MaturityPolicy =
            app.aaps.fuse.core.signal.MaturityPolicy.PRODUCTION,
        /** Die Bahn wurde verworfen. GETRENNT von [abortReason] gefuehrt, weil
         *  der Zyklus deswegen seit dem 11.08. nicht mehr zwingend endet. */
        val predictorRejected: Boolean = false,
        /** Welcher PredictorReason, als Name. Nicht als Bit: ARRAY_TOO_SHORT
         *  und MISSING_ISF_SLOT sind zwei sehr verschiedene Lagen, und nur
         *  eine davon ist ueberstimmbar. */
        val predictorReason: String? = null,
        /** Ob der predictorfreie Markerpfad diesen Zyklus getragen hat. */
        val markerFallbackUsed: Boolean = false,
        /** Identitaet der laufenden Evidenz-Episode; 0 = keine. */
        val evidenceEpisodeId: Long = 0L,
        /**
         * WARUM keine eroeffnet wurde, als Name aus
         * [MarkerEpisodeGate.Denial]; `null` = es gibt eine.
         *
         * Er gehoert in den Export UND in den Tab, weil genau EIN Fall sonst
         * unerklaerlich waere: nach einem Absturz zwischen Knopfdruck und
         * Ledger-Persist steht der Marker weiter auf "aktiv", und es gibt
         * trotzdem keinen Kredit. Ohne benannten Grund saehe das aus wie ein
         * kaputter Kanal.
         */
        val evidenceEpisodeDenial: String? = null,
        /**
         * DIE RECHENSPUR DES LOW-TORS (Toni 17.08., Auflage vor dem
         * Produktiv-Flash). `null` = in diesem Zyklus nicht ausgewertet
         * (Abbruchpfad); [LowThreatGate.Verdict.NONE] mit `denial` = geprueft
         * und abgelehnt. Die beiden auseinanderhalten zu koennen ist der
         * ganze Zweck: eine Null, die NICHT kam, sieht sonst aus wie ein
         * Zyklus ohne Befund.
         */
        val lowThreat: LowThreatGate.Result? = null,
        /**
         * Der Zusatzkredit dieser Episode ist ausdruecklich zurueckgenommen.
         *
         * Die Episode LAEUFT dabei weiter - Anker, Deckel und bezahlte Menge
         * bleiben stehen. Ohne dieses Feld waere "Episode aktiv" im Tab die
         * halbe Wahrheit und saehe aus wie eine laufende Lizenz.
         */
        val evidenceCreditRevoked: Boolean = false,
        /** Darf die Evidenz in DIESEM Zyklus das Rebound-Totband
         *  entwaffnen? Das Zyklusergebnis - Anzeige und Trail lesen es,
         *  statt das Markeralter nachzurechnen. */
        val evidenceMayOverrideRebound: Boolean = false,
        /** Darf die Evidenz in DIESEM Zyklus das Nacht-Totband entwaffnen?
         *  Kredit UND laufendes Mahlzeitfenster - das Zyklusergebnis fuer
         *  Anzeige und Trail. */
        val evidenceMayOverrideNight: Boolean = false,
        /** Gepinnter Ablauf des Sonderrechts [ms], 0 = keines. */
        val reboundOverrideDeadlineTs: Long = 0L,
        /** Warum es NICHT gilt - typisiert. null = es gilt. */
        val reboundOverrideDenial: String? = null,
        /** DAS GEMESSENE ABWAERTSRISIKO dieses Zyklus - der finale Riegel
         *  gegen neues positives Insulin. Getrennt vom Basalnutzen. */
        val descentRiskActive: Boolean = false,
        val descentRiskDenial: String? = null,
        val descentFallRatePerMin: Double? = null,
        val descentOvercoverageMgdl: Double? = null,
        val descentMinutesToFloor: Double? = null,
        /** RESTARTFESTE HYSTERESE hinter dem Rohsignal. `active` ist die
         *  dosierwirksame Wahrheit; Rohsignal und Grund bleiben daneben
         *  sichtbar, damit ein Replay Schliessen und Wiederfreigabe trennt. */
        val descentLatchActive: Boolean = false,
        val descentLatchReason: String? = null,
        val descentRecoveryCycles: Int = 0,
        // ---- Punkt 6: der Marker-Prime-Aufschub, vollstaendig im Trail ----
        // Konsolidierung 2.0: Rueckhalt, Huelle, Klemmung und Freigabe sind entfallen. Huellenrest, Klemmfelder,
        // Freigabe und ihr Grund bleiben fuer den Trail und stehen auf 0/null; der offene Betrag wird nicht mehr
        // gebucht (0 - ein aus einem aelteren Ledger geladener Rest verfaellt wie bisher). Pin, Frist, Horizont,
        // Verfall und die in diesem Zyklus gekappte Menge (withheldU) sind unveraendert.
        val deferredPrimeOpenU: Double = 0.0,
        /**
         * Der HUELLENREST dieses Zyklus [U] - gepinnte Huelle minus allem,
         * was seit dem Marker floss, INKLUSIVE manueller NORMAL-Boli.
         *
         * Er wird jeden Zyklus ausgewiesen, nicht nur bei einer Klemmung.
         * Der Grund ist gemessen: an einem Abend sank der Rest mit
         * einem manuellen Bolus fast vollstaendig, waehrend der Export sieben
         * Minuten lang weiter den alten Wert von `openU` zeigte - `clampToHull` laeuft
         * laut Vertrag erst NACH der naechsten Lieferung. Ohne diese Spalte
         * sieht dieses Fenster aus wie ein Bestand, den es nicht mehr gibt.
         */
        val deferredHullRemainingU: Double = 0.0,
        /**
         * Offener Aufschub vor der Klemmung DIESES Zyklus [U].
         *
         * Nicht "vor der letzten Klemmung": seit das Ereignis lokal in
         * [Buchung] entsteht, beschreibt es ausschliesslich den eigenen
         * Zyklus. 0 heisst "hier wurde nicht geklemmt", nicht
         * "zuletzt war der Bestand 0".
         */
        val deferredOpenBeforeClampU: Double = 0.0,
        /** Der Huellenrest ZUM ZEITPUNKT der Klemmung [U]. */
        val deferredClampHullAtClampU: Double = 0.0,
        /** Wieviel die Klemmung DIESES Zyklus weggenommen hat [U]. */
        val deferredClampReductionU: Double = 0.0,
        /** Wann geklemmt wurde; 0 = in diesem Zyklus nicht geklemmt. */
        val deferredClampTs: Long = 0L,
        /**
         * Warum geklemmt wurde. `MANUAL_BOLUS_COVERAGE` heisst: der
         * manuelle Bolus allein haette den Bestand schon nicht mehr
         * gedeckt - genau der gemessene Abendfall.
         */
        val deferredClampReason: String? = null,
        val deferredPrimePinnedForTs: Long = 0L,
        val deferredPrimeDeadlineTs: Long = 0L,
        val deferredPrimeHorizonMin: Int = 0,
        /** In DIESEM Zyklus zurueckgehalten / freigegeben. */
        val deferredPrimeWithheldU: Double = 0.0,
        val deferredPrimeReleasedU: Double = 0.0,
        /** Warum KEINE Freigabe (typisiert) - null, wenn freigegeben wurde
         *  oder die Frage sich in diesem Zyklus nicht stellte. */
        val deferredPrimeDenial: String? = null,
        val deferredPrimeLapseReason: String? = null,
        val deferredPrimeLapseU: Double = 0.0,
        val deferredPrimeLapseTs: Long = 0L,
        /** Liveness-Kanal: Lauf-Zustand, Kandidat und Hub DIESES Zyklus.
         *  `binding` nennt die Grenze, die den Kandidaten beschnitten hat -
         *  die strengste Grenze ist IMMER benannt (P0 des Bauvertrags). */
        val livenessActive: Boolean = false,
        val livenessStreak: Int = 0,
        val livenessCandidateU: Double = 0.0,
        /** Der ROHE Kanalbedarf `max(0, (releaseMean-target)/ISF)` (Codex
         *  22.08. spaet). null = die Bedarfsrechnung lief in diesem Zyklus
         *  nicht (Kanal aus, Riegel, nicht bewaffnet); 0.0 = gelaufen, kein
         *  positiver Bedarf. Der Viewer darf ihn NIE aus candidateU/ratio
         *  zurueckrechnen (maxSMB-Bindung ist nicht invertierbar). */
        val livenessNeedU: Double? = null,
        /** Die Mittelbahn, gegen die der Kanal gerechnet hat - NICHT immer
         *  dieselbe wie decision.predAtReleaseMgdl (min mit Bremsbahn). */
        val livenessReleaseMeanMgdl: Double? = null,
        /** MEAL | CORRECTION | EXCLUDED - Identitaet der Liveness-Haftung
         *  aus der persistierten Markerfrist (§6: NIE aus state.context).
         *  null = Kanal aus oder Stufe nicht erreicht. */
        val livenessProfile: String? = null,
        val livenessProfileReason: String? = null,
        val livenessSelectedRatioCap: Double? = null,
        val livenessSelectedIobCapPercent: Double? = null,
        val livenessProfileIobLimitU: Double? = null,
        /** Der Normalpfad-Anteil VOR `final = max(normal, live)`. */
        val livenessNormalSmbU: Double? = null,
        /** COVERAGE-VORBEREITUNG (dosierneutral): statische Korrektur-
         *  distanz (q1-Ziel)/ISF, Zustand UNAVAILABLE solange keine
         *  horizontkonsistente Deckungsgroesse existiert, gemessene
         *  Druckbedingung. effectiveInsulinCoverageU/coverageMarginU
         *  bleiben bewusst null - nichts wird geschaetzt. */
        val livenessStaticCorrectionNeedU: Double? = null,
        val livenessCoverageState: String? = null,
        /** Die DRUCKBEDINGUNG des Kanals (BG ueber Schwelle UND r >= 1) -
         *  bewusst NICHT disturbanceActive: eine Stoerung wird erst
         *  behauptet, wenn es eine modellkonsistente Groesse gibt. */
        val livenessPressureActive: Boolean? = null,
        val markerPowerPinnedFor: Long = 0L,
        /** Schritt B: die beim Druck eingefrorene Basalluecken-
         *  Lage - rein beobachtend (s. EpisodeBudgets.BasalGapLatch). */
        val basalGap: app.aaps.fuse.plugin.ledger.EpisodeBudgets.BasalGapLatch? = null,
        /** Laeuft in DIESEM Zyklus eine Null-TBR? null = Pfad ohne
         *  TBR-Bewertung (Abbruch/Fallback). */
        val currentZeroTbrActive: Boolean? = null,
        /** DAS LAUFENDE PROFILBASAL [U/h] dieses Zyklus - nicht der
         *  Marker-Schnappschuss in [basalGap]. Ohne dieses Feld ist jede
         *  Mengenbilanz ueber den Trail ein Modellfit; mit ihm ist sie
         *  eine Ablesung. */
        val scheduledBasalUph: Double? = null,
        /** Laufende bzw. zuletzt abgeschlossene Nullphasen-Bilanz - rein
         *  beobachtend (s. EpisodeBudgets.ZeroPhaseTally). */
        val zeroTally: app.aaps.fuse.plugin.ledger.EpisodeBudgets.ZeroPhaseTally? = null,
        val lastZeroTally: app.aaps.fuse.plugin.ledger.EpisodeBudgets.ZeroPhaseTally? = null,
        val markerPowerDeadlineTs: Long = 0L,
        /** ZERO-TBR-LATCH: verriegelte Null, Grund des Zyklus, Ruhe-
         *  Zaehler und ob der Latch die TBR dieses Zyklus uebersteuert hat
         *  (Basalachse; smbU bleibt per latchZeroOnly unberuehrt). */
        val zeroLatchActive: Boolean = false,
        val zeroLatchSinceTs: Long = 0L,
        val zeroLatchReason: String? = null,
        val zeroLatchCalmStreak: Int = 0,
        /** Variante 1: zusammenhaengende Zyklen mit weggefallenem Grund
         *  UND bestaetigter Erholung. Ohne dieses Feld ist im Trail nicht
         *  zu sehen, wie nah der Ausgang war - und ein Test kann den
         *  Zaehler nicht pruefen, sondern nur sein Ergebnis. */
        val zeroLatchReasonGoneStreak: Int = 0,
        /** Teilbasal-Stufe: laeuft sie, und wie weit ist der Eintritt? */
        val partialRecoveryActive: Boolean = false,
        val partialRecoveryStreak: Int = 0,
        /** DIE SUCHE SELBST, unabhaengig davon, ob die Stufe aktiv wurde:
         *  "Eintritt erfuellt, aber Datenluecke" (reject gesetzt) muss von
         *  "Guard erlaubt keine Rate" (reject null, limit KEINE_RATE)
         *  unterscheidbar sein - genau diese Unterscheidung fehlte bisher. */
        val partialRecoverySearchRateUPerH: Double? = null,
        val partialRecoverySearchReject: String? = null,
        val partialRecoverySearchLimit: String? = null,
        val partialRecoveryBindingOffsetMin: Int? = null,
        val partialRecoveryBaselineMinLowerMgdl: Double? = null,
        /**
         * DIE ANZEIGEFELDER DER TEILSTUFE (Viewer-Vertrag).
         *
         * Der Viewer trennt IST und ABSICHT: links die tatsaechlich
         * laufende Pumpenrate, rechts der FUSE-Zustand samt Zielrate. Eine
         * bloss ANGEFORDERTE Teilrate darf nie wie eine laufende aussehen -
         * deshalb ist die Zielrate ein eigenes Feld und der Zustand
         * typisiert.
         */
        val partialRecoveryTargetUPerH: Double? = null,
        val partialRecoveryPhase: String? = null,
        val partialRecoveryAction: String? = null,
        val partialRecoveryAttempts: Int = 0,
        val partialRecoveryMaxAttempts: Int = 0,
        val partialRecoveryEntryCycles: Int = 0,
        /** Die TATSAECHLICH laufende Pumpenrate dieses Zyklus - der IST
         *  neben der Absicht. `null` = keine TBR sichtbar. */
        val partialRecoveryObservedUPerH: Double? = null,
        val partialRecoveryObservedRemainingMin: Int? = null,
        /**
         * WOHER die beobachtete Rate stammt. `FAKE_EXTENDED` ist ein als
         * TBR gelesener Extended Bolus - FUSE darf ihn NICHT steuern.
         * Ohne dieses Feld saehe der Viewer eine laufende Rate und wuesste
         * nicht, dass sie ausserhalb der Reichweite liegt.
         */
        val partialRecoveryObservedSource: String? = null,
        /** Ist die Pumpensicht belastbar? `UNKNOWN` heisst: der IST-Wert
         *  ist KEINE Aussage. */
        val partialRecoveryView: String? = null,
        /** v29: Ausloese-Zaehler des Fall-Verdikts (2 aufeinanderfolgende
         *  qualifizierende Zyklen zuenden; Unterbrechung nullt). */
        val zeroLatchArmStreak: Int = 0,
        /** Korrekturpfad-Riegel (25.08.): die vollstaendigen Urteile beider
         *  Schutzlinien - null, wenn der Pfad sie nicht gerechnet hat
         *  (Fallback/Abort). */
        val correctionReversal: CorrectionReversalGuard.Result? = null,
        val correctionRearm: PositiveCorrectionRearm.Result? = null,
        /** Der ContextReason der autoritativen Klassifikation (Review-
         *  P0.2) - Diagnose, warum der Kontext (nicht) Korrektur war. */
        val correctionContextReason: String? = null,
        /** Die orthogonale MAHLZEITENBASIS derselben Klassifikation -
         *  worauf die Mahlzeit beruht (Beleg oder blosse Kinematik). Sie
         *  entscheidet zusammen mit dem Kontext ueber die Schutzfreigabe
         *  und ist NICHT aus dem Grund erschliessbar. */
        val correctionMealBasis: String? = null,
        /** Ob der Zyklus im REINEN Korrekturkontext lief (kein Marker,
         *  keine MEAL-Frist, keine Fundament-Phase). */
        val correctionContext: Boolean = false,
        val zeroLatchOverrode: Boolean = false,
        /** Die BASIS-Ratio des Kanals VOR dem Profildeckel (Toni 24.08.):
         *  im MEAL-Profil die R-Rampe, im CORRECTION-Profil die
         *  Korrektur-Ratio. Nur gesetzt, wenn die Kandidatenrechnung lief.
         *  Getrennt von state.smbRatioEffective, die das
         *  Normalpfad-Fenster gated - genau diese Differenz war der
         *  unsichtbare 0,15-Livefall. */
        val livenessBaseRatio: Double? = null,
        /** Die im Kanal WIRKSAME Ratio = min(baseRatio, Kontext-Cap des
         *  Dosierprofils - exportiert als selectedRatioCap). Nur gesetzt,
         *  wenn die Kandidatenrechnung lief; die Kappung ist offline
         *  vollstaendig nachrechenbar (Export von baseRatio, liveRatio,
         *  Cap). */
        val livenessLiveRatio: Double? = null,
        /** Die in DIESEM Zyklus wirksame Druck-Schwelle und ihre Quelle
         *  (DAY|NIGHT, v20) - fuer die Anzeige "Live wartet - BG 151/160". */
        val livenessBgMinEffectiveMgdl: Double? = null,
        val livenessBgMinSource: String? = null,
        /** Rest des STRENGSTEN Kanaldeckels [U] in diesem Zyklus - nur im
         *  aktiven Lauf gerechnet (null sonst). 0 = Deckel voll. */
        val livenessHeadroomU: Double? = null,
        val livenessLiftU: Double = 0.0,
        val livenessBinding: String? = null,
        val livenessDenial: String? = null,
        val livenessExit: String? = null,
        /** Rebound-Evidenz-Ausnahme. Konsolidierung 2.0: entfallen - die drei Felder bleiben fuer den Trail und
         *  stehen neutral (null/null/false). */
        val livenessReboundExceptionAllowed: Boolean? = null,
        val livenessReboundExceptionDenial: String? = null,
        val livenessReboundVetoLifted: Boolean = false,
        /** Frischer Evidenzzufluss dieses Zyklus [mg/dl] - Groesse b) des Vertrags. */
        val livenessEvidenceInflowMgdl: Double? = null,
        /** Stabilitaetsurteil der rohen Reihe - Groesse c) des Vertrags. */
        val livenessMeasuredStability: String? = null,
        /** Dosierneutraler Grund, warum der bewaffnete Kanal nichts hebt. */
        val livenessNoLiftReason: String? = null,
        /** Schattenrechnung vor den Toren (dosierneutral) - s. Runner. */
        val livenessShadowNeedU: Double? = null,
        val livenessShadowCandidateU: Double? = null,
        val livenessShadowHeadroomU: Double? = null,
        /** Halte-Anhebung im Liveness-Bedarf - s. [LivenessHoldDiagnosis]. Konsolidierung 2.0: entfallen, neutral. */
        val livenessHold: LivenessHoldDiagnosis = LivenessHoldDiagnosis(),
        /** Frueher adaptiver MEAL-Bedarf (H8) - s. [EarlyAdaptiveMealDiagnosis]. Konsolidierung 2.0: H8 ist
         *  entfallen; Horizonte, Antriebe und Kanalbahnen bleiben, die H8-Aussagen stehen neutral. */
        val earlyAdaptiveMeal: EarlyAdaptiveMealDiagnosis = EarlyAdaptiveMealDiagnosis(),
        /**
         * Verlustdiagnose und Buchungsausgang als EIN Parameter - s.
         * [LivenessBookingDiagnosis]. Die Einzelnamen stehen als abgeleitete
         * Eigenschaften im Klassenrumpf.
         */
        val livenessBookingDiagnosis: LivenessBookingDiagnosis = LivenessBookingDiagnosis(),
        /** Der TYPISIERTE Grund des Modell-Tors (CandidateSearch.Reject)
         *  dieses Zyklus - null, wenn die Integritaetskette bestanden ist.
         *  Nur im Hauptpfad gefuellt. */
        val livenessModelReject: String? = null,
        val livenessReArmUntilTs: Long = 0L,
        /** Sammel-Epoche der frueheren Prognose-Shadows (2.0: fest AUS) - damit
         *  "bewusst aus", "alter Build" und "neue Messreihe" im Trail
         *  unterscheidbar bleiben. */
        val forecastShadowEpochTs: Long = 0L,
        val descentLatchedAtTs: Long = 0L,
        /** KUMULATIV in dieser Episode publiziertes Insulin [U] - die
         *  Bezahlseite des Stoerungsbestands. Laeuft bis EXPIRED weiter,
         *  auch waehrend DORMANT und waehrend eines Widerrufs. */
        val evidenceCommittedU: Double = 0.0,
        /** Alter der Episode [min]; `null` = keine. Mit dem Deckel zusammen
         *  ergibt es die Viewer-Zeile "Episode 287 min, Deckel 360". */
        val evidenceEpisodeMin: Int? = null,
        /** Der Deckel DIESES Zyklus [min] - aus derselben Config-Instanz, die
         *  auch Tor und Kern gespeist hat. Ein zweites `Config()` im Export
         *  koennte bei einem Replay etwas anderes behaupten. */
        /** OHNE DEFAULT (Toni 12.08.): ein `EvidenceStock.Config()` hier waere
         *  die zweite versteckte Konstruktion gewesen - der Export haette bei
         *  einem Replay den Default gezeigt statt des gelaufenen Deckels. */
        val evidenceEpisodeCapMin: Int,
        /**
         * Phase, Bestand und Grund aus [EvidenceStock] - `null`, solange der
         * Kern nicht im Zyklus rechnet (Stufe 4).
         *
         * Nullbar statt vorbelegt, und das ist der Punkt: "DORMANT" oder 0,0
         * einzutragen waere eine Aussage ueber einen Kern, der gar nicht
         * laeuft - im Export nicht von einer echten Messung unterscheidbar.
         */
        val evidencePhase: String? = null,
        val evidenceStockMgdl: Double? = null,
        /** Diagnose: Buchungsabzug dieses Zyklus und Bestand ohne ihn [mg/dl]. */
        val evidenceDeductionMgdl: Double? = null,
        val evidenceStockBeforeDeductionMgdl: Double? = null,
        /** Diagnose: Rueckgang dieses Zyklus [mg/dl]. */
        val evidenceDeclineMgdl: Double? = null,
        /** Widerrufs-Revision der Episode + ob DIESER Zyklus einen legalen
         *  Widerruf-Rebase verbucht hat (Toni 29.08.; reine Beobachtung). */
        val evidenceCommitmentRevision: Long = 0L,
        val evidenceRevokeRebased: Boolean? = null,
        /** M2: der urspruengliche Normalpfad-Block VOR den autorisierten
         *  Boeden - die Groesse, die das Bewaffnungstor liest. null im
         *  Fallback-Pfad (dort gibt es keine Kandidatensuche). */
        val underlyingNormalBlock: String? = null,
        /** A1: der zentrale Dosierkontext (Bauauftrag §4) - je Zyklus
         *  unbedingt bestimmt, unabhaengig vom Liveness-Schalter. null nur
         *  im Abbruchzyklus (dort gibt es keine Entscheidung). */
        val dosingContextProfile: String? = null,
        val dosingContextReason: String? = null,
        val dosingContextAuthorizationId: Long? = null,
        val dosingContextAuthorizationExpiresAt: Long? = null,
        /** B1: typisierte Quellen-Provenienz der Endmenge + das Ergebnis
         *  der verbindlichen Endpruefung (null = Zyklus ohne Rechnung,
         *  z.B. Abbruch oder aeltere Trails). */
        val exposureFinalSource: String? = null,
        /** Punkt-2-Fix (Review 29.08. spaet): die letzte hebende ABSICHT vor
         *  der Endpruefung. [exposureFinalSource] ist NONE, wenn final
         *  nichts herausgeht - Anforderung und publizierte Menge werden nie
         *  vermischt. */
        val exposureRequestedSource: String? = null,
        /** Typisierter SMB-Status (SmbStatus): FREE|STOP|NO_DEMAND|UNKNOWN -
         *  Widget/Dashboard/Viewer raten NIE aus Reason-Texten. */
        val smbState: String? = null,
        val smbStopReason: String? = null,
        /** Endgueltige Anforderung VOR der Endpruefung [U]. */
        val smbRequestedU: Double? = null,
        /** Nach der Endpruefung [U]. */
        val smbCappedU: Double? = null,
        /** Publizierte Anforderung dieses Zyklus [U] (= decision.smbU). */
        val smbPublishedU: Double? = null,
        /**
         * DIE MENGE, DIE WIRKLICH HINAUSGEHT - nach `applyBlock` und nach
         * dem Pumpen-Gate. `smbPublishedU` traegt den Stand DAVOR und ist
         * damit eine Diagnose, keine Abgabe: eine nachgelagerte Sperre
         * (Teilstufe, C7a) senkt sie, ohne dass es dort sichtbar waere.
         * Genau diese Verwechslung liess "SMB FREI" ueber einer gesperrten
         * Dosis stehen.
         */
        val smbActuatedU: Double? = null,
        /**
         * DIE HUELLE DIESER AUTORISIERUNG UND IHR VERBRAUCH [U], NACH der Buchung dieses Zyklus und - im Export -
         * NACH dem Publikations-Gate. Beide Zahlen stammen aus [envelopeUseOf] (Konsolidierung 2.0: das
         * Mahlzeitenfundament ist entfallen; es gilt die Rechnung ohne Fundament).
         *
         * "VERBUCHT", nicht "abgegeben": an AAPS uebergeben, nicht von der
         * Pumpe bestaetigt.
         */
        val envelopeU: Double? = null,
        val envelopeSpentU: Double? = null,
        /**
         * Die eingestellte Huelle dieses Zyklus - nur, damit das Plugin nach dem Publikations-Gate DIESELBE Rechnung
         * noch einmal ausfuehren kann. Ohne gepinnte Kredit-Huelle ist sie die Huelle.
         */
        val envelopeCfgU: Double? = null,
        /**
         * DER LETZTE GRUND, AN DEM DIE MENGE GESCHEITERT IST - oder `null`,
         * wenn sie durchkam. Der SMB-Status wird VOR dem letzten Riegel
         * gebildet und meldete deshalb "frei", obwohl `applyBlock` die
         * Menge danach nullte. Diese Zahl macht den Unterschied sichtbar.
         */
        val smbFinalBlock: String? = null,
        /** Stand des globalen SMB-Schalters von AAPS in diesem Zyklus; `null` in Zyklen ohne SMB-Entscheidung. */
        val smbSwitchOn: Boolean? = null,
        val exposureGateBindet: Boolean? = null,
        val exposureGateBlocked: Boolean? = null,
        val exposureGateHeadroomU: Double? = null,
        val exposureGateEffectiveLimitU: Double? = null,
        val exposureGateContextLimitU: Double? = null,
        val exposureGateBinding: String? = null,
        /** A3 (Bauauftrag §8): die gemeinsame Expositionssicht als
         *  DIAGNOSE - alle Werte stammen aus ExposureView/State, der
         *  Exporter schreibt nur ab. null = Zyklus ohne Hauptpfad
         *  (Abbruch/Fallback) bzw. unbekannte Eingabe - nie eine
         *  erfundene 0. */
        val exposureOccupiedU: Double? = null,
        val exposurePendingU: Double? = null,
        val exposureCapIobU: Double? = null,
        val exposureBolusIobU: Double? = null,
        val exposureBasalIobU: Double? = null,
        val exposureStaticNeedU: Double? = null,
        val exposureCoveragePct: Double? = null,
        val exposureExcessU: Double? = null,
        val evidenceReason: String? = null,
        /** Der Kredit, der in DIESEM Zyklus die Sicherheitskante gehoben hat
         *  [mg/dl/min]. `null` = kein Evidenzkern gelaufen. */
        val evidenceCreditMgdlPerMin: Double? = null,
        /** Die Treatment-Vollsicht dieses Zyklus fuer den Ledger-Abgleich.
         *  `null` auf Abbruchpfaden UND wenn die Datenbankabfrage scheitert -
         *  dann gibt es diesen Zyklus keinen Abgleich, und offene Commitments
         *  bleiben konservativ stehen. Default, damit Abbruchpfade und Tests
         *  unveraendert konstruieren. */
        val treatmentView: TreatmentView? = null,
        /**
         * GEBUENDELT, NICHT ALS EINZELFELDER: `Outcome` steht an der JVM-Parametergrenze. Ein weiteres Einzelfeld ergibt
         * `ClassFormatError: Too many arguments in method signature` erst beim Laden der Klasse - der Compiler meldet
         * nichts, die Tests scheitern in der Discovery. Neue Bloecke kommen deshalb in [Bloecke].
         */
        val bloecke: Bloecke = Bloecke(),
    ) {
        /**
         * FAEHRT DIE PUMPE DANACH ANDERS ALS VORHER? `null` = nicht
         * beurteilbar; der Eingriffsstempel wertet das als Eingriff.
         */
        val tbrChanged: Boolean? get() = tbrUrteil.changed

        /**
         * F01 (Codex review 01.12.2026): does the TBR of this cycle mean more insulin than no TBR - rate AND duration,
         * against the running TBR and the profile basal of each minute (`TbrActuation.raisesDelivery`)? `null` = cannot
         * be decided. The publication gate withholds such a TBR when the ledger is not durable or holds.
         */
        val tbrRaisesDelivery: Boolean? get() = tbrUrteil.raisesDelivery

        /** E-034: der Konto-Zustand dieses Zyklus fuer den Export - `null` bei
         *  ausgeschaltetem Konto; dann steht im Trail kein Block. */
        val erwartungskonto: ErwartungskontoExport? get() = bloecke.erwartungskonto

        /** Der langsame Korrekturkanal in diesem Zyklus - `null`, wenn er aus ist und nichts von ihm laeuft. */
        val slowChannel: SlowChannelExport? get() = bloecke.slowChannel

        /** HCL Stufe 2: die Anrechnung der Mahlzeit aus dem Bolusrechner - `null` ohne Marker aus dem Bolusrechner. */
        val hcl: HclExport? get() = bloecke.hcl

        /** Die gemeinsame Bilanz der Rechner-Mahlzeit und ihre Basal-Ruecknahme - `null` ohne Episode und ohne Absenkung. */
        val mealBalance: MealBalanceExport? get() = bloecke.mealBalance

        /** Der Wirkungs-Waechter (Toni 04.11.2026) - `null` auf Abbruchpfaden. */
        val insulinEffect: InsulinEffectWatch.Result? get() = bloecke.wirkung

        /** Verlustursache der entfallenen Rebound-Evidenz-Ausnahme - Konsolidierung 2.0: neutral (null). */
        val livenessEvidenceLossCause: String? get() = livenessBookingDiagnosis.lossCause

        /** Gleichzeitige Gefahren, unabhaengig von der Torreihenfolge (null = Kanal aus). */
        val livenessConcurrentHazards: List<String>? get() = livenessBookingDiagnosis.concurrentHazards

        /** Konsolidierung 2.0: der buchungsbedingte Ausgang ohne neue Sperre ist entfallen - die drei Felder
         *  stehen neutral (false/false/null). */
        val livenessBookingWithoutCapturedHazard: Boolean get() = livenessBookingDiagnosis.bookingWithoutCapturedHazard

        val livenessBookingExitSkipReArm: Boolean get() = livenessBookingDiagnosis.exitSkipReArm

        val livenessBookingExitDenial: String? get() = livenessBookingDiagnosis.exitDenial
    }

    /**
     * VERLUSTDIAGNOSE UND BUCHUNGSAUSGANG EINES ZYKLUS, gebuendelt.
     *
     * WARUM EIN UNTEROBJEKT: [Outcome] stiess mit v52 an die JVM-Grenze von
     * 255 Konstruktorparametern ("Too many arguments in method signature" -
     * die Klasse liess sich nicht mehr laden). Dosierneutral.
     */
    data class LivenessBookingDiagnosis(
        val lossCause: String? = null,
        val concurrentHazards: List<String>? = null,
        val bookingWithoutCapturedHazard: Boolean = false,
        val exitSkipReArm: Boolean = false,
        val exitDenial: String? = null,
    )

    /**
     * HALTE-ANHEBUNG EINES ZYKLUS, gebuendelt wegen der 255-Parameter-Grenze von [Outcome]. Konsolidierung 2.0: die
     * Halte-Anhebung samt Messbestaetigung ist entfallen; der Block steht mit seinen Vorgaben im Trail (die
     * Feldnamen bleiben, Abbau spaeter abgestimmt).
     * `upliftMgdl` null = nicht ausgewertet (kein Kandidat gerechnet); der
     * exportierte `releaseMeanMgdl` bleibt die unangehobene Bahn, `needU`
     * enthaelt die Anhebung.
     */
    data class LivenessHoldDiagnosis(
        val upliftMgdl: Double? = null,
        /** Bestaetigende Messbloecke in Folge (Messbestaetigung der Halte-Anhebung). */
        val streak: Int = 0,
        val denial: String? = null,
        /** Warum die Messbestaetigung (noch) nicht traegt; null = bestaetigt oder Schalter aus. */
        val evidenceDenial: String? = null,
        /** Median des juengsten Messblocks [mg/dl]. */
        val evidenceBlockMedianMgdl: Double? = null,
    )

    /**
     * DIE ANTRIEBE UND BAHNEN DES LIVENESS-KANALS EINES ZYKLUS, gebuendelt wegen der Parametergrenze von [Outcome]
     * (der Trail-Block heisst nach dem entfallenen H8). Rein beschreibend. Konsolidierung 2.0: H8 und seine
     * Einstellung sind entfallen - Horizonte (0), [eligible], [selected], [denial], [markerAgeMin],
     * [earlyReleaseMeanMgdl] und [source] stehen neutral; die Feldnamen bleiben (Abbau spaeter abgestimmt).
     *
     * Es bleiben der Antrieb der Ratio-Rampe ([ratioDriveMgdlPerMin], W18; Onset hebt), die in diesem Zyklus gelesene
     * Rampe, die W10-Rate und UKF-Rate sowie die Bahnen und das Angebot des Kanals:
     * `productionReleaseMeanMgdl`/`effectiveReleaseMeanMgdl`/`candidateAfterHeadroomU` sind nur gesetzt, wenn der
     * Liveness-Kanal in diesem Zyklus einen Kandidaten gerechnet hat. Ob daraus eine Abgabe wurde, entscheiden danach
     * der Normalpfad-Vergleich und die Endpruefung - das steht in `liveness.liftU` und in der Entscheidung, nicht
     * hier. Im Abbruchzyklus ist [denial] [NOT_EVALUATED], alles Weitere bleibt leer.
     */
    data class EarlyAdaptiveMealDiagnosis(
        val configuredHorizonMin: Int = 0,
        val horizonMin: Int = 0,
        val eligible: Boolean = false,
        val selected: Boolean = false,
        val denial: String? = null,
        val markerAgeMin: Double? = null,
        val w10DriveMgdlPerMin: Double? = null,
        val ukfRatePerMin: Double? = null,
        val earlyReleaseMeanMgdl: Double? = null,
        val productionReleaseMeanMgdl: Double? = null,
        val effectiveReleaseMeanMgdl: Double? = null,
        val candidateAfterHeadroomU: Double? = null,
        val source: String? = null,
        /** Antrieb der Ratio-Rampe in diesem Zyklus (mit H8 W10, sonst W18; Onset hebt). */
        val ratioDriveMgdlPerMin: Double? = null,
        /** Die in DIESEM Zyklus gelesene Rampe (cfg, eine Lesung je Zyklus). */
        val riseRampLowR: Double? = null,
        val riseRampHighR: Double? = null,
    ) {
        companion object {
            /** Abbruchzyklus: H8 wurde nicht bewertet; die Horizonte stehen trotzdem da. */
            const val NOT_EVALUATED = "NOT_EVALUATED"
        }
    }

    /**
     * Vollsicht-Vertrag (R93-F3): ALLE gueltigen Boli des IOB-Fensters PLUS
     * jeder Fakt, der an eine offene Ledger-Zeile gebunden ist - auch wenn er
     * aus dem DIA-Fenster herausgealtert ist. "Fehlt in der Sicht" muss
     * LOESCHUNG heissen, nicht Alterung - sonst meldet die Reconciliation
     * vertragsgemaess, aber sachlich falsch MISSING_ACCOUNTED_TREATMENT und
     * haelt FUSE dauerhaft an.
     */
    data class TreatmentView(
        val boluses: List<BS>,
        val facts: List<AccountedTreatment>,
        val snapshotHash: String,
        /** Juengster Bolus der Sicht - geht als latestBolusTimestamp in den
         *  Vorschlag (C5-Guard der Bindung). 0 = keiner bekannt. */
        val latestBolusTs: Long,
        val diaHours: Double,
    )

    /**
     * @param pumpe der EINMAL je Zyklus erhobene Pumpensnapshot.
     *
     * Der Runner liest die Pumpe NICHT mehr selbst. Vorher tat er es an
     * zwei Stellen (Riegel und Bolusschritt), zusaetzlich zum Plugin - drei
     * Lesungen je Zyklus, obwohl ein Kommentar ausdruecklich EINE behauptete.
     * Wechselt die Pumpe dazwischen, kann der Riegel eine ECHTE Medtrum
     * durchlassen, waehrend die Ledgerzeile als emuliert gepinnt wird - und
     * damit ohne Patchpruefung bindet (Auditbefund 10.08.2026).
     */
    fun run(
        tempBasalFallback: Boolean,
        pumpe: FuseActivePump,
        smbSchalterAn: Boolean = true,
        /**
         * Die AAPS-Grenzen der Basalrate (Hard-Limit, Pumpe, Rasterabrundung), wie `LoopPlugin` sie vor dem
         * Einstellen anwendet - fuer den langsamen Korrekturkanal, der nur anfordern und buchen darf, was AAPS auch
         * wirklich einstellt. Das Plugin reicht `ConstraintsChecker.applyBasalConstraints` herein; Vorgabe = keine
         * Kappung (Rigs und Bank bleiben bitgleich, dort ist der Kanal ohnehin aus).
         */
        basalGrenze: (Double, Profile) -> Double = { rate, _ -> rate },
    ): Outcome {
        smbSchalterAnThisCycle = smbSchalterAn
        basalGrenzeThisCycle = basalGrenze
        // KI-174: die Sofortbatch-Kette gilt nur fuer DIESEN Zyklus. Der
        // Hauptpfad setzt sie neu; der praediktorfreie Markerpfad kehrt vorher
        // zurueck und exportierte ohne dieses Leeren die Kette des letzten
        // Hauptpfadzyklus (etwa dessen Grant). Nur Export - kein Dosierpfad
        // liest das Feld zurueck.
        upfrontChainThisCycle = null
        // Der langsame Kanal laeuft nur im Hauptpfad - Abbruch- und Rueckfallpfade exportieren keinen alten Stand.
        slowExportThisCycle = null
        mealBalanceExportThisCycle = null
        transportSichtThisCycle = null
        ekBuchungThisCycle = null
        ekZyklusThisCycle = null
        ekKontextAbweichungThisCycle = false
        val computeTs = dateUtil.now()
        val gate = pumpe.gate

        // ---- Marker und Evidenz-Episode: GANZ VORNE ------------------------
        //
        // Sie standen bis zum 12.08. mitten im Zyklus, hinter Profil, Signal
        // und Observer. Das war genau an der falschen Stelle: der
        // wahrscheinlichste Moment fuer `MARKER_EVENT_NOT_DURABLE` ist der
        // Neustart - und da bricht der Zyklus mangels Signalhistorie erst
        // einmal ab. Der Nutzer sah "ABBRUCH" und keinen Hinweis darauf, dass
        // sein Marker keine Episode hat und er zweimal druecken muss.
        //
        // Hier braucht es nur Uhr, Preference und Ledger; nichts davon haengt
        // an Signal oder Profil. Damit tragen ALLE Ausgaenge den Zustand,
        // auch die Abbrueche.
        // DERSELBE ABGLEICH WIE IM PLUGIN. Endete der Prozess zwischen dem
        // Widerruf im Ledger und dem Leeren der Preference, stuende hier ein
        // Marker, den es nicht mehr gibt - und der Runner haette ihn weiter
        // gelesen. Beide Leser rufen dieselbe Funktion, damit sie nicht zu
        // verschiedenen Antworten kommen.
        val markerTs = preferences.get(FuseLongKey.MealMarkerArmedTs)
            .takeIf { it > 0L && !MarkerReauthorization.widerrufen(
                it, ledger.episodes.markerAuth, ledger.episodes.markerRevocation,
            ) }
            ?: (preferences.get(FuseLongKey.MealMarkerStamp).takeIf { it > 0L }?.div(10L) ?: 0L)
        // Die Episoden-Wahl "ohne Vorschuss" (s. FuseOverviewSource.fuseMarkerToggle):
        // sie unterdrueckt NUR das markerfinanzierte Insulin (Sofort-Freigabe
        // und Erklaerungs-Kredit). Fenster, Rampen, Onset-Kanal und die
        // Totband-Oeffnung bleiben - die Mahlzeit ist ja erklaert. Ein
        // Altbestand-Stempel kennt die Wahl nicht und laeuft mit voller Huelle.
        val markerNoPrime = markerTs > 0L && preferences.get(FuseLongKey.MealMarkerNoPrime) != 0L
        // "Nur Erwartung" (Toni): das Erwartungskonto traegt die Mahlzeit. Seit der Konsolidierung gibt es keine
        // Direktdosis mehr - jeder Marker ohne "Nur Marker" ist "Nur Erwartung", auch ein Altbestand-Stempel ohne Wahl.
        // "Nur Marker" geht vor.
        val markerNurErwartung = markerTs > 0L && !markerNoPrime
        // "Snack" (Toni 24.10.): eine "Mahlzeit" mit dem kleineren Snack-Skalierer. Ein Altbestand-Stempel kennt
        // die Wahl nicht und laeuft als Mahlzeit.
        val markerSnack = markerNurErwartung && preferences.get(FuseLongKey.MealMarkerSnack) != 0L
        // MAHLZEIT-EINGABE (Toni 25.11.2026): KH-Menge und Absorptionszeit am Marker - nur bei der Wahl "Mahlzeit".
        // "Snack", "Nur Marker" und der Marker aus dem Bolusrechner (er ist ein "Nur Marker") tragen keine, ein
        // Altbestand-Stempel kennt sie nicht. Ohne Eingabe rechnet der Zyklus wie bisher.
        val markerEingabe = if (!markerNurErwartung || markerSnack) MarkerEingabe.KEINE else MarkerEingabe.lesen(preferences)
        // HCL STUFE 2 (Toni 25.10.2026): der Marker gehoert zu einer Rechnung des Bolusrechners - und ob sie mit einem
        // schon laufenden Marker zusammengefuehrt wurde. Beide leben und sterben mit dem Marker (FusePlugin).
        val markerHclCalcTs = if (markerTs > 0L) preferences.get(FuseLongKey.MealMarkerHclCalcTs).coerceAtLeast(0L) else 0L
        val markerHclMerged = markerHclCalcTs > 0L && preferences.get(FuseLongKey.MealMarkerHclMerged) != 0L
        val episodes = ledger.episodes
        // DER WIRKSAME EPISODENDECKEL (Toni 16.08., Fall 1 des Audit-Nachtrags).
        //
        // Ein frischer Markerdruck haelt die laufende Episode am Leben, statt
        // sie mitten in der zweiten Mahlzeit ablaufen zu lassen. BEIDE
        // Deckelpruefungen benutzen denselben Wert - das Tor unten (erben vs.
        // eroeffnen) und der Bestand in EvidenceStock. Zwei Deckel, die
        // auseinanderdriften, waeren die naechste Falle dieser Art.
        //
        // `episodes.evidenceEpisodeId` IST der Episodenbeginn (der Anker ist
        // der eroeffnende Markerzeitpunkt), deshalb geht er hier als
        // episodeStartTs hinein.
        val evidenceCapMs = EpisodeDeadline.effectiveCapMs(
            baseCapMs = evidenceConfig.maxEpisodeMin * 60_000L,
            episodeStartTs = episodes.evidenceEpisodeId,
            lastMarkerTs = markerTs,
        )
        val episodeGate = MarkerEpisodeGate.decide(
            nowMs = computeTs,
            markerTs = markerTs,
            ledgerEpisodeId = episodes.evidenceEpisodeId,
            lastConsumedMarkerTs = episodes.lastConsumedMarkerTs,
            observedPressTs = markerPressObserved(),
            capMs = evidenceCapMs,
            revokedPersisted = episodes.evidenceRevoked,
        )
        val evidenceEpisodeId = episodeGate.episodeId
        // Fuer die spaetere Armierung des Fundaments gemerkt: dort ist `cfg`
        // verfuegbar, hier noch nicht (s. die Armierungsstelle).
        val episodeOpenedThisCycle = episodeGate.opened
        // OPTION A (Toni 15.08.): ein waehrend der laufenden Episode
        // gedrueckter Marker wird sofort verbraucht - er darf nach dem
        // Deckelende des Vorgaengers keine stille Folgeepisode mehr
        // eroeffnen. Der 360-Deckel ist damit hart.
        episodeGate.consumeInheritedPressTs?.let {
            episodes.lastConsumedMarkerTs = maxOf(episodes.lastConsumedMarkerTs, it)
        }
        if (episodeGate.opened) {
            // SOFORT VERBRAUCHEN, nicht erst bei der ersten Dosis: sonst
            // eroeffnete ein Zyklus ohne Abgabe die Episode und ein spaeterer
            // Neustart faende den Anker unberuehrt vor.
            episodes.lastConsumedMarkerTs = maxOf(episodes.lastConsumedMarkerTs, markerTs)
            episodes.evidenceEpisodeId = evidenceEpisodeId
            episodes.evidenceCommittedU = 0.0
            // Summe und Widerrufs-Revision GEMEINSAM zuruecksetzen (Toni
            // 29.08.) - eine neue Episode erbt keine alte Revisionshistorie.
            episodes.evidenceCommitmentRevision = 0L
        }
        // WIDERRUF ZUERST FESTSCHREIBEN, dann weiterrechnen. Die Reihenfolge
        // ist die Zusicherung: der Stand steht im Ledger, bevor irgendein
        // Kanal dieses Zyklus ihn lesen koennte. Das UNBEDINGTE Versiegeln
        // ist Stufe 3; bis dahin traegt der zustandslose Teil der Regel den
        // Absturzfall (Preference auf 0 = zurueckgenommen, auch nach Neustart).
        episodes.evidenceRevoked = episodeGate.creditRevoked
        // ---- DIE RUECKNAHME BEENDET AUCH DAS SONDERRECHT (Toni, P0) ---------
        //
        // NUR BEIM AUSDRUECKLICHEN WIDERRUF, nicht beim blossen Ablauf des
        // 90-Minuten-Fensters. `episodeGate.creditRevoked` ist der typisierte
        // Pfad dafuer - der Ablauf laeuft ueber andere Gruende.
        // Konsolidierung 2.0: die Ruecksetzungen des Mahlzeitenfundaments (Autorisierung, Bezahlstaende, Uebertraege,
        // Sofortanteil) sind mit ihm entfallen; die am Druck gepinnte Kredit-Huelle endet hier wie bisher dessen
        // Autorisierung (danach gilt die eingestellte - ohne laufenden Marker liest sie niemand).
        if (episodeGate.creditRevoked) {
            // DER WIDERRUF LOESCHT AUCH DAS REBOUND-SONDERRECHT (Toni 19.08.).
            // Er ist ein ausdruecklicher menschlicher Widerruf der Mahlzeit -
            // dann darf die Evidenz erst recht kein Schutzband mehr
            // entwaffnen.
            episodes.markerReboundOverrideDeadlineTs = 0L
            episodes.markerReboundOverridePinnedFor = 0L
            episodes.creditEnvelopeU = null
        }
        val evidenceEpisodeMin = evidenceEpisodeId.takeIf { it > 0L }
            ?.let { ((computeTs - it) / 60_000L).toInt() }

        // Audit R95 F-P0-07: ein Abort liess eine LAUFENDE POSITIVE TBR bis zu
        // ihrem Ende weiterlaufen (fail-silent, war nur fuer VPUMP akzeptiert).
        //
        // C7c (Codex-Adjudication, K2 Punkt 10): die Regel steht seit
        // Fix-Pass 5 in [FuseAbortTbr] und NICHT mehr hier - eine Ausnahme,
        // die aus run() entkommt, wird erst in FusePlugin.invoke() gefangen
        // und braucht DENSELBEN Vertrag. Genau EINE Implementierung, keine
        // Kopie.
        fun abortTbr(
            ownSlowBlock: FuseAbortTbr.OwnSlowBlock? = null,
            kept: (() -> Unit)? = null,
        ): Pair<FuseController.TbrRequest?, Boolean> =
            lies { FuseAbortTbr.evaluate(processedTbrEbData, profileFunction, computeTs, ownSlowBlock, kept) }
                .let { it.request to it.alarm }

        // `prediction`/`restraint` mit Default null: drei Abbruchstellen liegen
        // NACH dem Bahnbau (bolusStep, iob unknown, state-Guard). Ohne sie
        // schrieb der Trail dort `hub: {main: null, restraint: null}`, obwohl
        // BEIDE Bahnen gerechnet waren - ein Verlust, der wie ein Nichtvorhandensein
        // aussieht.
        fun abort(
            reason: String,
            signal: FuseSignalSource.Signal? = null,
            policy: Config? = null,
            step: ObserverStep? = null,
            prediction: PredictorResult? = null,
            restraint: PredictorResult? = null,
            /**
             * Das EvidenceStock-Ergebnis, falls der Kern VOR diesem Abbruch
             * schon gerechnet hat. Ohne es behauptete der Trail auf den drei
             * Post-step-Abbruechen EVIDENCE_NOT_EVALUATED_THIS_CYCLE, obwohl
             * ausgewertet UND versiegelt wurde - und kontaminierte damit
             * genau die Zyklen, die eine Auswertung braucht (Befund 15.08.).
             */
            evidenz: EvidenceStock.Result? = null,
            /**
             * Candidate (cand/blind-anstieg): only the immature-trend abort passes this - FUSE's own running
             * slow-channel block may then stay instead of being cancelled ([FuseAbortTbr.keepsOwnSlowBlock]).
             */
            ownSlowBlock: FuseAbortTbr.OwnSlowBlock? = null,
        ): Outcome {
            // SUB-02 (Codex Fix-Pass-5-Closure): der Rest-Zaehler ist
            // aufgeschobene ABSICHT, kein Guthaben. Jeder Abbruch - Signal,
            // Profil, Config, Epoch, Kernel, Zeitachse - beendet den Kontext,
            // in dem die Absicht entstand. abort() ist der EINE Ausgang, an
            // dem alle diese Pfade vorbeikommen; hier zu verwerfen, deckt sie
            // alle ab, statt sie einzeln nachzupflegen.
            subStepCarryU = 0.0
            // E-034 (Codex-Befund P0 zu K5b): ein gemessenes Tief in einem
            // Abbruchzyklus bricht die Stabilitaetsstrecke und nimmt die
            // Freigabe des Vorgriffs beim naechsten vollen Kontoschritt DIESER
            // Autorisierung zurueck - sonst uebernaehme dieser nach der
            // Erholung die alte Freigabe ohne neue Strecke.
            // v2 (Bank N2, W3): auch VOR der Freigabe - das Tief sperrt dort die fruehe Versorgung; ohne den Vermerk
            // hinterliess ein Tief im Abbruch (Safety-Halt) keine Spur, und der Anstieg durch die Rescue-KH galt nach
            // der Freigabe als bestaetigte Mahlzeit. v1 bleibt unveraendert.
            if (step?.safetyReasons?.isNotEmpty() == true) {
                ekStabilSeit = null
                ekFolgeStabilSeit = null
                // Toni 22.10.: ebenso die Reihe steigender Messwerte - "steigt" zaehlt erst nach dem Tief neu.
                ekSteigt = ExpectationAccount.Rising()
                episodes.expectation?.takeIf { it.released || it.early != null }?.let { ekRuecknahmeOffenFuerAuth = it.authId }
            }
            // Codex 22.08.: ein Abbruchzyklus ist fuer den Liveness-Kanal
            // ein unbeobachteter Zyklus - ein aktiver Lauf endet hier.
            val livenessLostExit = livenessObservationLost(episodes, computeTs, policy?.livenessReArmMin)
            var ownBlockKept = false
            val (cancelTbr, tbrAlarm) = abortTbr(ownSlowBlock) { ownBlockKept = true }
            // The trail shows when the own block stayed - the reason keeps its old start, so readers of the prefix
            // still see an immature trend.
            val grund = if (ownBlockKept) "$reason|${FuseAbortTbr.KEEP_OWN_SLOW_BLOCK}" else reason
            // Auch ein Abbruch kennt die Basiswerte (Toni 08.08.: nie
            // verstecken) - jede Lesung einzeln tolerant, ein Abbruch darf an
            // der Anreicherung nicht scheitern.
            val maxIob = runCatching { lies { constraintsChecker.getMaxIOBAllowed() }.value() }.getOrNull()
            val iobTh = if (policy != null && maxIob != null)
                runCatching { IobThreshold.fromPercent(policy.iobThPercent.toDouble(), maxIob) }.getOrNull() else null
            val iobTotalAbbruch = runCatching {
                // Auch die reine ANZEIGE im Abbruchbericht darf keine
                // erfundene Null zeigen - null heisst hier "nicht bekannt".
                lies { profileFunction.getProfile(computeTs) }
                    ?.let { p -> lies { iobCobCalculator.calculateFromTreatmentsAndTemps(computeTs, p) } }
                    ?.takeIf { it.valid }
            }.getOrNull()
            val iob = iobTotalAbbruch?.iob
            // DER WIRKUNGS-WAECHTER LAEUFT AUCH IM ABBRUCH (Toni 20.11.2026). Bei hohen Werten und schnellem Anstieg
            // setzt der Sensor immer wieder gut zehn Minuten aus; danach reift das Signal neu, und jeder Zyklus endet
            // hier ("drive not estimable"). Genau dann stieg der Zucker trotz Insulin weiter - und der Waechter lief
            // nicht. Er braucht nur, was auch der Abbruch kennt: den Messwert, seine Steigung, die Insulinaktivitaet
            // und das IOB. Ohne Signal oder ohne gueltiges IOB bleibt alles, wie es ist. Er liest nur und
            // dosiert nichts. Ein Abbruch NACH dem Regellauf desselben Zyklus aendert nichts: derselbe Messwert zaehlt
            // im Waechter nicht doppelt.
            val wirkungAbbruch = if (signal != null && iobTotalAbbruch != null) InsulinEffectWatch.step(
                wirkungZustand,
                InsulinEffectWatch.Sample(
                    ts = signal.sourceTs,
                    observedRateMgdlPerMin = signal.ukfRatePerMin,
                    expectedFallMgdlPerMin = signal.activityAtAnchor * signal.isfAtAnchor,
                    iobU = InsulinEffectWatch.iobForWatch(iobTotalAbbruch.iob, iobTotalAbbruch.basaliob),
                    markerTs = markerTs,
                    bgMgdl = signal.rawBg,
                ),
            ).also { wirkungZustand = it.state } else null
            // F01: changed and raises from ONE reading of the running TBR.
            val tbrUrteilAbbruch = tbrAktuation(
                cancelTbr, computeTs, lies { profileFunction.getProfile(computeTs) }, null, pumpe.basalStepUPerH, pumpe.baseBasalRateUPerH,
            )
            return Outcome(
                decision = FuseController.noInput(grund), tbr = cancelTbr,
                bloecke = Bloecke(wirkung = wirkungAbbruch),
                // Dasselbe valid-geprueft gelesene IobTotal wie die
                // Abbruch-Anreicherung darueber - keine zweite Rechnung.
                iobTotal = iobTotalAbbruch,
                // Der Abbruchpfad hat keinen Regellauf, aber sehr wohl eine
                // TBR-Wirkung (FuseAbortTbr). Sie muss gestempelt werden wie
                // jede andere - sonst waere ausgerechnet der Notausgang der
                // ungezaehlte Eingriff.
                tbrUrteil = tbrUrteilAbbruch,
                prediction = prediction, restraint = restraint,
                sourceTs = signal?.sourceTs, computeTs = computeTs, health = step?.health, gate = gate,
                reason = grund, alarm = tbrAlarm, bgMgdl = signal?.q1, targetMgdl = null, targetSource = null,
                signal = signal, band = null, discount = null, onset = null, prime = null, candidate = null, candidateGap = null, policy = policy, state = null, step = step,
                sensorEpoch = null, calibrationEpoch = null,
                isfMgdlPerU = null, iobU = iob, iobThU = iobTh, maxIobU = maxIob, computeDurationMs = null, mealStats = null, abortReason = grund,
                // Typisierter Status auch im Abbruch: NO_INPUT = UNKNOWN -
                // die Anzeigeseite muss nichts aus abortReason raten.
                smbState = app.aaps.fuse.core.controller.SmbStatus.State.UNKNOWN.name, rSegmentBreakMs = gapPolicy.rSegmentBreakMs, maturity = maturityPolicy,
                livenessExit = livenessLostExit,
                livenessReArmUntilTs = episodes.livenessReArmUntilTs,
                // AUCH IM ABBRUCH. Nach einem Neustart ist der Abbruch der
                // WAHRSCHEINLICHE Ausgang, und genau dort muss der Nutzer
                // erfahren, dass sein Marker keine Episode hat.
                evidenceEpisodeId = evidenceEpisodeId,
                evidenceEpisodeDenial = episodeGate.denial?.name,
                evidenceCreditRevoked = episodeGate.creditRevoked,
                evidenceCommittedU = episodes.evidenceCommittedU,
                evidenceCommitmentRevision = episodes.evidenceCommitmentRevision,
                evidenceEpisodeMin = evidenceEpisodeMin,
                evidenceEpisodeCapMin = (evidenceCapMs / 60_000L).toInt(),
                evidencePhase = evidenz?.phase?.name,
                evidenceStockMgdl = evidenz?.state?.stockMgdl,
            evidenceDeductionMgdl = evidenz?.deductionMgdl,
            evidenceStockBeforeDeductionMgdl = evidenz?.stockBeforeDeductionMgdl,
            evidenceDeclineMgdl = evidenz?.declineMgdl,
                evidenceRevokeRebased = evidenz?.revokeRebased,
                evidenceReason = evidenz?.noInflow?.name,
                evidenceCreditMgdlPerMin = evidenz?.creditMgdlPerMin,
                // Der Abbruch fuehrt keinen Erholungszyklus aus, darf einen
                // bereits geschlossenen Riegel im Trail aber nicht als offen
                // darstellen. Zustand unveraendert, Runtime nur angezeigt.
                descentLatchActive = episodes.descentRecoveryLatch.active,
                descentLatchReason = if (episodes.descentRecoveryLatch.active) "ABORT_UNCHANGED" else null,
                descentRecoveryCycles = episodes.descentRecoveryRuntime.consecutiveRecoveryCycles,
                descentLatchedAtTs = episodes.descentRecoveryLatch.latchedAtTs,
                // Konsolidierung 2.0: H8 und seine Einstellung sind entfallen - die Horizonte stehen 0.
                earlyAdaptiveMeal = EarlyAdaptiveMealDiagnosis(denial = EarlyAdaptiveMealDiagnosis.NOT_EVALUATED),
            )
        }

        val profile = lies { profileFunction.getProfile(computeTs) } ?: return abort("no profile")
        // FUSE-VERTRAG 3 (v4): EINE Insulindefinition je Zyklus - die des Profils. Mit ihr rechnet der
        // Einheitskern, und sie muss die sein, mit der der Bolus-IOB jede Zeile im Wirkfenster rechnet
        // (v4 haengt die Definition an jede Bolus-Zeile). Ohne echte Definition (der Platzhalter einer
        // nicht gestempelten Zeile) oder mit einer anderen Kurve im Fenster waere jede berechnete Wirkung
        // erfunden -> technische Pause, wie ohne Profil.
        val iCfg = profile.iCfg
        if (!iCfg.isUsable) return abort("insulin definition unknown")
        insulinMischung(computeTs, iCfg)?.let { return abort(it) }
        // EIN Datenbank-Snapshot fuer die manuelle Deckung UND den spaeteren
        // Ledger-Abgleich. Zwei Abfragen koennten im selben Zyklus zwei
        // verschiedene Welten sehen. Lazy, damit fruehe Abbruchpfade keine
        // unnoetige DB-Arbeit erzeugen.
        // v4: buildTreatmentView liest suspendierend - `by lazy` kann das nicht, also ein lokales Merkfeld
        // mit derselben Wirkung (gelesen beim ersten Bedarf, danach dieselbe Sicht).
        var treatmentViewGelesen = false
        var treatmentViewWert: TreatmentView? = null
        fun treatmentView(): TreatmentView? {
            if (!treatmentViewGelesen) {
                treatmentViewGelesen = true
                treatmentViewWert = runCatching { buildTreatmentView(computeTs, iCfg.dia) }.getOrNull()
            }
            return treatmentViewWert
        }

        // Beide Epochen EINMAL je Zyklus. Sie begrenzen die Signalreihe UND
        // steuern die Health-Gruende des Observers - zwei verschiedene Lesungen
        // waeren zwei verschiedene Zustaende in derselben Momentaufnahme.
        val sensorEpoch = sensorEpoch()
        val calibrationEpoch = calibrationEpoch()

        // ---- 0 Zeuge -------------------------------------------------------
        // C3-02 (P0): DER ZEUGE MUSS HIER STEHEN, VOR DER SIGNALSTUFE.
        //
        // Der Vertrag in TransportInclusion behauptete, der Zeuge werde vor
        // dem ERSTEN calculateFromTreatmentsAndTemps gelesen. Das war als
        // Tatsachenaussage FALSCH: er stand vor dem ARRAYBAU, aber nach rund
        // 19 IOB-Aufrufen der Signalstufe (FuseSignalSource ruft je Rohpunkt
        // des Fensters auf). Der LETZTE dieser Aufrufe laeuft auf sourceTs -
        // und schreibt damit den iobTable-Eintrag am Schluessel
        // roundUpTime(sourceTs), also genau den, den der Arraybau spaeter
        // fuer Punkt 0 wieder liest. roundUpTime rundet auf die volle MINUTE
        // (AutosensDataStoreObject: (t/60000+1)*60000), der Schluessel liegt
        // also haeufig schon in der Vergangenheit und ist cachefaehig.
        //
        // Die schaedliche Folge sah so aus:
        //   t1  Signalstufe rechnet auf sourceTs und SCHREIBT den Eintrag
        //   t2  ein Bolus wird gebucht
        //   t3  der Zeuge sieht ihn -> der Posten faellt auf commitmentU
        //   t4  der Arraybau liest den Eintrag von t1 - ohne den Bolus
        // Die Menge verliess die Transport-Modellierung und fehlte zugleich
        // in Punkt 0.
        //
        // Vor der Signalstufe gilt dagegen per Konstruktion:
        //   Zeugeninhalt <= DB-Stand beim Schreiben des Eintrags.
        // Der Nachweis haengt jetzt an der REIHENFOLGE statt an einer
        // Behauptung ueber sie, und die Richtung ist konservativ - ein frueher
        // gelesener Zeuge sieht WENIGER, also bleiben MEHR Posten Transport.
        //
        // LESUNG 1 (03.10.2026, s. TransportAufnahme): EINE Bolus-Lesung an
        // dieser Stelle fuer zwei Zwecke - den Zeugen gebuchter Posten (C3-02,
        // unveraendert) und die vorlaeufige Zuordnung ungebuchter Posten.
        // Gelesen wird nur, wenn es etwas zu entscheiden gibt: eine Buchung
        // (wie vorher) oder ein ungebundener, fehlerfreier Posten.
        val transportItems = ledger.openTransportItems()
        val gebuchtDa = transportItems.any { it.accountedAmountU > 0.0 }
        val ungebundenDa = transportItems.any {
            it.accountedAmountU <= 0.0 && it.temporaryId == null && it.pumpId == null && it.fehlerfrei
        }
        val lesung1 = if (!gebuchtDa && !ungebundenDa) null
            else runCatching { zeugenLesung(computeTs, iCfg.dia) }.getOrNull()
        val iobWitness = if (!gebuchtDa) null else lesung1?.let { (from, boli) ->
            TransportInclusion.witnessOf(boli.map { LedgerFacts.fact(it) }, fromTs = from, readAtTs = computeTs)
        }
        // ZUORDNUNG, nicht Aufnahme: welcher Bolus zu welchem ungebuchten Posten
        // gehoert, mit DERSELBEN Funktion wie die Bindung des Ledgers. Ob seine
        // Menge in den benutzten IOB-Werten steckt, entscheidet erst der
        // Nachweis nach den IOB-Abfragen.
        val vorlaeufig: Map<String, BS> = if (!ungebundenDa) emptyMap()
            else lesung1?.let { (_, boli) -> runCatching { ledger.vorlaeufigeZuordnung(boli) }.getOrNull() }.orEmpty()

        // ---- 1 Signal ------------------------------------------------------
        // Der Schalter entscheidet nur EIN/AUS; die Parameter kommen aus
        // der injizierten, unveraenderlichen Politik. Damit kann eine
        // Einstellung die Frage nicht in ein anderes Regime verschieben.
        // EINE Lesung. Das Signal wird VOR readConfig() geholt, deshalb
        // steht sie hier - und readConfig() bekommt genau diesen Wert
        // uebergeben, damit er unveraendert ueber `Config` in Kennung und
        // policyValues eingeht. Zwei Lesungen koennten im selben Zyklus
        // auseinanderlaufen.
        val rejoinAnJetzt = preferences.get(FuseBooleanKey.SignalRejoinEnabled)
        val rejoinJetzt =
            if (rejoinAnJetzt) rejoinPolicy
            else app.aaps.fuse.core.signal.RejoinPolicy.OFF
        val signal = when (val s = lies { signalSource.read(sensorEpoch, calibrationEpoch, rejoinJetzt) }) {
            is FuseSignalSource.Outcome.Ok          -> s.signal
            is FuseSignalSource.Outcome.Unavailable -> return abort("signal: ${s.reason}")
        }

        // Zeitachsen-Tor (Fix-Pass 2 Nr. 5, REG-02): VOR observer.step - ein
        // akzeptierter Zukunfts-Punkt zog sonst lastAcceptedSourceTs vor und
        // sperrte danach jede REALE Reihe als out-of-order (Lockout bis zum
        // Aufholen). Jetzt sieht der Observer den Punkt gar nicht erst.
        app.aaps.fuse.core.signal.SignalTimeGate.futureReason(signal.sourceTs, computeTs)?.let {
            return abort(it, signal)
        }

        // ---- 2 Zustand -----------------------------------------------------
        val step = observer.step(
            CycleAssembly.observerInput(
                sourceTs = signal.sourceTs,
                computeTs = computeTs,
                // Die Sprungerkennung laeuft auf dem ROHWERT, nicht auf q1: ein
                // Kalibriersprung soll erkannt werden, BEVOR der Filter ihn
                // glaettet. q1 steht daneben in seinem eigenen Feld.
                signalInputBg = signal.rawBg,
                q1 = signal.q1,
                rSigned = signal.rSigned,
                sensorEpoch = sensorEpoch,
                // Der Kalibrierbeginn IST lesbar: `LongKey.FslCalibrationStart`
                // wird vom Fork in XdripSourcePlugin geschrieben. Hier stand
                // vorher hart 0L mit der Begruendung, es gebe kein solches
                // Ereignis — das war falsch und hat CALIBRATION_RESET und
                // CALIBRATION_BLIND stillgelegt. Folge waere gewesen: nach jeder
                // Kalibrierung filtert Q1 zwei Messregime als eine Reihe, ohne
                // dass ein Health-Grund das anzeigt.
                //
                // Default ist -1, nicht 0 — deshalb `takeIf { it > 0L }` und
                // nicht `coerceAtLeast`.
                calibrationEpoch = calibrationEpoch,
                activity = signal.activity,
                profileIsfValid = true,
                inputGap = false,
            )
        )

        // Audit R95 F-P0-03: der Observer lehnt Duplikate/out-of-order ab
        // (accepted=false), der Runner hat das ignoriert und mit demselben
        // Messpunkt erneut dosiert. Erreichbar ueber Bypass-Invokes
        // (TT-Events, Loop-Swipe, Neustart). Jetzt fail-closed: derselbe
        // sourceTs finanziert nie eine zweite positive Aktuation; der Abort
        // haelt die TBR-Sicherheit aufrecht (abortTbr).
        if (!step.accepted) return abort("signal duplicate/out-of-order (accepted=false)", signal, step = step)

        // FIX-PASS 3 Nr. 5 (Re-Audit 6.5): genau-einmal je Glukose-Epoch auch
        // UEBER Prozessgrenzen - der Observer-Speicher stirbt mit dem Prozess,
        // die Ledger-Datei nicht. Konsumiert wird beim AKZEPTIERTEN Step,
        // nicht erst bei der Dosis: auch ein spaeter abgebrochener Zyklus darf
        // nach Restart nicht erneut dosierfaehig werden.
        if (signal.sourceTs <= ledger.episodes.lastAcceptedSourceTs)
            return abort("signal epoch already consumed (restart dedupe)", signal, step = step)
        ledger.episodes.lastAcceptedSourceTs = signal.sourceTs

        // ---- 3 Bahn --------------------------------------------------------
        val cfg = when (val c = CoreInputGuard.build { readConfig(signalRejoinAn = rejoinAnJetzt) }) {
            is CoreInputGuard.Outcome.Built  -> c.value
            is CoreInputGuard.Outcome.Failed -> return abort("config: ${c.failure.detail}", signal, step = step)
        }


        // LEDGER-SICHT dieses Zyklus (Audit R95, Fix 3): was publiziert, aber
        // noch nicht im IOB nachgewiesen ist, ist KEIN freier Spielraum. Die
        // Transportmenge geht von BEIDEN Headrooms ab; ein Hold sperrt die
        // Suche und - nach dem Lift - die gesamte Menge.
        //
        // C3 (Codex-Adjudication bae885f1): sie wird HIER gelesen und nicht
        // mehr erst in Schritt 4, weil dieselbe Zahl jetzt schon in die BAHN
        // eingeht. Der Ledger wird im Zyklus nur gelesen, die Sicht ist also
        // dieselbe wie vorher.
        val ledgerView = ledger.view()

        // DER EINHEITSKERN, EINMAL JE ZYKLUS und gemerkt.
        //
        // Drei Verbraucher brauchen ihn: die Transportmenge in der Bahn (C3),
        // die Kandidatensuche und die finale Wirkungspruefung. Ein zweiter Bau
        // kostete ~540 Modellabfragen und koennte - bei einem Profilwechsel
        // zwischen den Aufrufen - ein ANDERES Modell liefern; dann waere die
        // gepruefte Bahn eine andere als die dosierte. Gebaut wird traege: ohne
        // Transportmenge und ohne positive Basis faellt der Aufwand weiterhin
        // ganz weg.
        fun buildKernel(): KernelOutcome =
            UnitInsulinKernelBuilder.build(
                sampler = einheitsSampler(iCfg, computeTs),
                deliveryTs = computeTs,
                model = insulinModel(iCfg),
                insulinPluginId = INSULIN_SOURCE,
            )

        var kernelTried = false
        var kernelCache: UnitInsulinKernel? = null
        var kernelReject: String? = null
        fun kernel(): UnitInsulinKernel? {
            if (!kernelTried) {
                kernelTried = true
                when (val k = buildKernel()) {
                    is KernelOutcome.Ok       -> kernelCache = k.kernel
                    is KernelOutcome.Rejected -> kernelReject = "KERNEL_" + k.reason.name
                }
            }
            return kernelCache
        }

        // C3: DIE TRANSPORTMENGE steht seit 03.10.2026 weiter unten, NACH den
        // IOB-Abfragen ("IOB-ABFRAGEN VOR DER TRANSPORTMENGE"): erst dann ist
        // entscheidbar, ob eine zugeordnete Lieferung in den benutzten Werten
        // steckt (TransportAufnahme).

        // ---- FENSTERWECHSEL = MODELLWECHSEL (Toni-Vertrag 23.08., Pkt. 5) --
        // Der Evidenz-Bestand wurde unter dem ALTEN Schaetzer verdient und
        // wird beim Wechsel nicht weiterverwendet: Schnitt wie bei SUSPENDED
        // (Bestand 0, Messbasis neu aufsetzen). Offene ERWARTUNGEN entwertet
        // der Ledger selbst - das Fenster steht ab v22 im Politik-Hash, der
        // die configGeneration jedes Eintrags ist (Denial.CONFIG_CHANGED).
        // Erstkontakt (Altdatei ohne Feld, Wert 0) schneidet NICHT: der
        // Bestand entstand unter dem bis dahin einzigen Fenster W18.
        if (episodes.theilSenWindowLastMin != cfg.theilSenWindowMin.toLong()) {
            if (episodes.theilSenWindowLastMin > 0L) {
                episodes.evidenceState = episodes.evidenceState.copy(stockMgdl = 0.0, rebaseRequired = true)
            }
            episodes.theilSenWindowLastMin = cfg.theilSenWindowMin.toLong()
        }

        // Mittel- UND Untergrenze aus DEMSELBEN Aufruf. Es darf keinen Zustand
        // "Mittel da, Band fehlt" geben: ein Rueckfall auf lower = mean wuerde
        // den Null-Abstand ausgerechnet bei der schlechtesten Datenlage still
        // wiederherstellen.
        val band = PairSlopeBand.estimate(
            signal.adjusted.points, signal.sourceTs, cfg.driveLowerQuantilePct,
            // Seit v22 kommt das Fenster aus der Einstellung (Toni-Vertrag
            // 23.08.); der Konstruktor-Override des Phase-2-Replay-Treibers
            // gewinnt weiterhin, am Geraet ist er konstruktionsbedingt null.
            windowMs = theilSenWindowMsOverride ?: (cfg.theilSenWindowMin * 60_000L),
            // DIESELBE Auswahl wie der Schaetzer in der Signalquelle - nicht
            // `maturityPolicy` und keine zweite Entscheidung. Liefe hier eine
            // andere Reife, truege der Trail ein r, das der Regler nicht
            // hatte (oder umgekehrt).
            maturity = signal.rejoin.maturity,
        )
            ?: return abort(
                "drive not estimable (${signal.samplesUsed} samples)", signal, cfg, step,
                // Candidate (cand/blind-anstieg): the channel's own block survives an immature trend - same threshold
                // the channel uses at this time of day; the rule itself is in FuseAbortTbr.
                ownSlowBlock = FuseAbortTbr.OwnSlowBlock(
                    own = slowOwnTbr,
                    basalStepUPerH = pumpe.basalStepUPerH,
                    q1Mgdl = signal.q1,
                    q1AgeMin = (computeTs - signal.sourceTs) / 60_000.0,
                    trendMgdlPerMin = signal.ukfRatePerMin,
                    thresholdMgdl = cfg.slowChannel.atTime(MidnightTime.secondsFromMidnight(signal.sourceTs, SystemTimeZone.current())).thresholdMgdl,
                ),
            )

        // Bolus-Aktivitaet am Anker - Eingang des Deckungs-Abschlags.
        // `calculateIobFromBolus()` rechnet auf `dateUtil.now()`, bis zu ~1 min
        // neben `sourceTs`. Fuer einen ABSCHLAG (keinen Bahnpunkt) ist der
        // Versatz zweitrangig; die Zahl steht im Export und ist nachpruefbar.
        if (signal.q1 < FuseController.REBOUND_LOW_MGDL) lastLowTs = signal.sourceTs
        val reboundRaw = lastLowTs > 0 &&
            signal.sourceTs - lastLowTs < cfg.reboundWindowMin * 60_000L

        // UNBEKANNT IST NICHT NULL (Codex Re-Audit 3b5cadbf, F1 - P0). Auch
        // diese Lesung laeuft ueber `calculateIobFromBolusToTime` und liefert
        // ohne aktuelles Profil ein genulltes, aber ENDLICHES Objekt. Die
        // spaetere Kappenlesung (Z. 759) faengt den Dauerfall, NICHT aber das
        // TOCTOU-Fenster: Profil hier kurz weg, bei der Kappenlesung wieder da
        // -> der Zyklus liefe mit einer erfundenen Bolusaktivitaet von 0
        // weiter. Diese Zahl speist den Deckungs-Abschlag; eine Null darin
        // laesst den Drive zu negativ erscheinen und ERHOEHT den Bedarf.
        // Richtung also nicht konservativ - deshalb fail-closed statt Fallback.
        val bolusIob = lies { iobCobCalculator.calculateIobFromBolus() }
        if (!bolusIob.valid) return abort("bolus iob unknown (no profile)", signal, cfg, step)
        val bolusActivityUPerMin = bolusIob.activity

        // Onset-Kanal: Ring pflegen (gleicher sourceTs ersetzt statt doppelt),
        // dann bewerten. Der Antrieb des Kanals ist der BGI-bereinigte
        // fastDrive, das Gate die rohe UKF-Rate - s. OnsetChannel.
        fastDrive(signal)?.let { fd ->
            if (onsetRing.lastOrNull()?.tsMs == signal.sourceTs) onsetRing.removeLast()
            onsetRing.addLast(OnsetChannel.Sample(signal.sourceTs, signal.ukfRatePerMin, fd))
            while (onsetRing.size > 10) onsetRing.removeFirst()
        }
        // Marker: Knopf im FUSE-Tab, verfaellt nach MARKER_WINDOW_MIN von
        // selbst. Er ist ZUSTAND und wird je Zyklus frisch gelesen - nie
        // gecached, damit ein Druck sofort im naechsten Zyklus wirkt.
        // EIN Marker, EINE Huelle (11.08.): der Knopf sagt WANN, nicht wieviel.
        // Der Altbestand-Stempel wird nur noch gelesen, falls `armedTs` leer
        // ist - der Fall tritt genau einmal auf, bei einem Marker, der beim
        // Update dieser Version gerade lief.
        // `markerTs` und `episodes` stehen am Kopf von run() - dort haengt
        // auch das Evidenz-Episodentor, damit Abbrueche seinen Grund tragen.
        // Hier steht nur noch der PRIME-Reset: ein neuer armedTs ist eine
        // neue Episode mit voller Huelle.
        // AKTIVITAET UND BUDGET SIND ZWEI DINGE (11.08.).
        //
        // Vorher war die Episode am `markerTs` festgemacht: eine Ruecknahme
        // nullte ihn, der naechste Druck erzeugte einen neuen - und damit eine
        // NEUE Episode mit voller Huelle. "Versehentlich druecken,
        // zuruecknehmen, richtig druecken" gab die ganze Huelle ein zweites
        // Mal, obendrauf auf das bereits Abgegebene. Genau die
        // Doppelfinanzierung, gegen die die Episodenbudgets existieren - und
        // sie wiegt schwer, seit der Marker bei gemessenem Tief dosieren darf.
        //
        // Jetzt laeuft die EPISODE weiter, solange das Fenster der letzten
        // Armierung nicht abgelaufen ist - unabhaengig davon, ob der Marker
        // gerade aktiv ist. Die Ruecknahme beendet die Aktivitaet, nicht die
        // Buchfuehrung.
        //
        // `primeArmedTs` ist persistent, die Regel ueberlebt also einen
        // Neustart.
        // VORGEZOGEN (Toni): der Episodenblock unten braucht die Groesse
        // schon. Konsolidierung 2.0: `manualMarkerAuthorized` (Einstellung an UND
        // Marker laeuft) ist mit Prime und Fundament ohne Leser entfallen.
        val mealMarkerActive = markerTs > 0 &&
            computeTs - markerTs in 0..(OnsetChannel.MARKER_WINDOW_MIN * 60_000L)

        val neueEpisode = MarkerEpisode.startsNewEpisode(
            armedTs = markerTs,
            episodeTs = episodes.primeArmedTs,
            nowMs = computeTs,
            windowMin = OnsetChannel.MARKER_WINDOW_MIN,
        )
        // ---- DIE NEUAUTORISIERUNG NACH EINEM ABBRUCH --------------------
        //
        // Die Fensterregel oben sagt "derselbe Marker, dieselbe Episode" -
        // richtig gegen doppeltes Druecken, aber sie traf auch die Folge
        // "abgebrochen, dann bewusst neu markiert". Danach fehlte die
        // Phase A ganz, und statt der Direktdosis liefen nur einzelne
        // Prime-SMBs.
        //
        // Die Bedingung steht in [MarkerReauthorization.neueHuelle] und
        // haengt an der KENNUNG der Autorisierung, nicht am Zeitstempel:
        // dieselbe Autorisierung erneut zu sehen - naechster Zyklus,
        // doppelter Rueckruf, App-Neustart - findet dieselbe Kennung vor
        // und oeffnet nichts.
        val neuNachWiderruf = MarkerReauthorization.neueHuelle(
            auth = episodes.markerAuth,
            fundamentBewaffnetFuer = episodes.foundationArmedByAuthId,
        )
        if (neueEpisode || neuNachWiderruf) {
            // Wirklich eine neue Episode: die vorige ist abgelaufen.
            episodes.primeArmedTs = markerTs
            episodes.primeSpentU = 0.0
            episodes.primeWindowStartTs = 0L

            // ---- DIE KREDIT-HUELLE AM DRUCK FESTHALTEN (Konsolidierung 2.0) ----
            //
            // Der Erklaerungskredit unterstellt kommende Absorption in Huellenhoehe. Er liest die Huelle, die beim
            // Druck galt - eine spaeter geaenderte Einstellung unterstellte eine andere Menge, als autorisiert wurde.
            // Bisher hielt das Mahlzeitenfundament diesen Wert (gepinntes Phase-A-Budget); es ist entfallen, die
            // Huelle steht jetzt selbst im Ledger. DERSELBE Armierungspunkt und DIESELBEN Bedingungen wie dort:
            // nur GENAU DIESER, in diesem Prozess beobachtete Druck pinnt (ein beim Warmstart vorgefundener Marker
            // nicht), nicht unter "Nur Marker" und nur eine Huelle > 0. Ohne Pin gilt die eingestellte Huelle -
            // wie bisher ohne armiertes Fundament.
            episodes.creditEnvelopeU = cfg.primeEnvelopeU.takeIf {
                markerPressObserved() == markerTs && markerTs > 0L && !markerNoPrime && it.isFinite() && it > 0.0
            }
            // Die Kennung MIT festhalten - sie ist die Wiederholungssperre:
            // derselbe Druck bewaffnet nur einmal.
            episodes.foundationArmedByAuthId = episodes.markerAuth?.id
            // Fix 7: neue Marker-Episode -> Wende-Latch der Sonderrechte neu.
            episodes.markerTurnTs = 0L
            episodes.markerRiseSeen = false
        }
        if (neueEpisode) {
            episodes.mealArmedTs = markerTs
            episodes.mealDeliveries.clear()
        }
        // DIE EPISODEN-IDENTITAET fuer den Stoerungsbestand (Stufe 1).
        //
        // Bewusst ENG gefasst: nur ein Markerdruck eroeffnet eine Episode. Ein
        // Anstieg ohne Ankuendigung bekommt vorerst keinen Bestand - ob er
        // einen bekommen soll, ist eine eigene Entscheidung und nicht
        // nebenbei zu treffen.
        //
        // LAENGER ALS `mealMarkerActive`: das Fenster der Sonderrechte endet
        // nach 90 Minuten, die Episode darf bis zum harten Deckel laufen. Der
        // gemessene Anlasslauf war nach 205 Minuten noch aktiv, mit einer
        // zweiten Welle ab T+120 - endete die Identitaet bei 90, begaenne dort
        // eine neue Episode mit frischem Deckel und frischem Zaehler.
        //
        // Es ist eine IDENTITAET, kein Zustand: der Wert bleibt derselbe,
        // auch wenn dazwischen nichts passiert - und auch, wenn der Marker
        // zwischendurch zurueckgenommen und neu gedrueckt wird.
        //
        // DER ANKER KOMMT AUS DEM LEDGER, nicht aus dem aktuellen
        // Markerzeitpunkt. Haenge er am aktuellen, erzeugte Ruecknahme plus
        // erneutes Druecken still eine neue Episode mit Zaehler 0, und
        // dieselbe Stoerung waere ein zweites Mal unbezahlt - genau die
        // Doppelfinanzierung, gegen die die Episodenbudgets ueberhaupt
        // existieren.
        //
        // GAS-VOR-BREMSE NUR FUER ERKLAERTES WISSEN (aus einem Fruehstueckstest):
        // das Rebound-Fenster schuetzt vor dem Jagen UNANGEKUENDIGTER Hypo-
        // Gegenesser. Ein gedrueckter Marker IST die Ankuendigung - er
        // entwaffnet die Heuristik-Bremse (Ratio-Deckel, Totband, tau-
        // Kuerzung). Guard-Floor, Freigabe-Tor und Huellen bleiben unberuehrt.
        // Fix 7 (Audit R95 NEU-01/02, Tonis Entscheid "bis zur Wende, max
        // 45 min"): die Marker-SONDERRECHTE (Rebound-Entwaffnung, Prior,
        // Marker-Zweig des Fensters) enden mit der nachhaltigen Wende oder
        // nach MarkerScope.BOOST_MAX_MIN - der gemessene Fruehstueckssturz
        // fiel sonst noch in die entwaffnete Zone. KONTEXT (Freigabe-Huelle,
        // Onset-Evidenz, Anzeige) behaelt die vollen 90 min.
        // Fix-Pass 2 Nr. 4 (NEU-BS-05): eine Wende zaehlt erst NACH einer
        // Anstiegsphase. Sonst verriegelte der Marker-Druck IM FALL (Essen
        // im Tief - genau der gemessene Fruehstuecksfall!) die Sonderrechte
        // sofort, und Gas-vor-Bremse waere genau dort tot, wofuer es
        // gebaut wurde.
        if (mealMarkerActive && !episodes.markerRiseSeen &&
            signal.ukfRatePerMin.isFinite() && signal.ukfRatePerMin >= cfg.riseRampLowR
        ) episodes.markerRiseSeen = true
        if (mealMarkerActive && episodes.markerRiseSeen && episodes.markerTurnTs == 0L &&
            signal.ukfRatePerMin.isFinite() && signal.ukfRatePerMin <= -cfg.riseRampLowR
        ) episodes.markerTurnTs = signal.sourceTs

        // Konsolidierung 2.0: die Direktdosis-Autorisierung (MealUpfrontAuthority) und ihr Rebound-Riegel sind mit
        // dem Mahlzeitenfundament entfallen - zuletzt lasen sie nur der Phase-A-Uebertrag und der Trail.

        // ---- NEUBAU IM LAUFENDEN PROZESS (Ledger-Reparatur, Toni) ----------
        // Die Reparatur legt eine leere Generation an. Toni: mitten in der Mahlzeit keine Neubuchung, Rueckfall mit
        // Meldung, die Vollmacht bleibt sichtbar. Der neue Runner uebernimmt deshalb Vollmacht und "Konto war
        // gebucht" vom alten - nur fuer DENSELBEN Marker, nur in der Frist und nur, wenn die Generation keine eigene
        // Vollmacht traegt. Danach greift die Regel wie nach einem verlorenen Konto (ACCOUNT_LOST).
        mahlzeitVorNeubau?.let { u ->
            mahlzeitVorNeubau = null
            if (markerTs == u.markerTs && !episodeGate.creditRevoked && computeTs < u.vollmachtBisTs &&
                episodes.markerPowerPinnedFor == 0L
            ) {
                episodes.markerPowerPinnedFor = u.markerTs
                episodes.markerPowerDeadlineTs = u.vollmachtBisTs
                markerPowerLastSeenTs = u.markerTs
                if (u.kontoGebuchtFuerAuth == u.markerTs) ekArmiertFuerAuth = u.markerTs
            }
        }

        // ---- ERWARTUNGSKONTO (Testkandidat E-034): GILT ES IN DIESEM ZYKLUS? --
        //
        // VOR allem, was der Marker in der Dosierung bewirkt (Sonderrechte, Onset-Kanal, Fenster, Kredit, Bahn):
        // gilt das Konto nicht, obwohl die Mahlzeit autorisiert ist, dosiert der Zyklus wie ohne Marker (Rueckfall,
        // unten). Der Dosierkontext steht erst weiter unten fest (Pin-Pflege); hier dieselbe Regel als Vorschau
        // OHNE Schreibzugriff. Unten wird sie gegen den echten Kontext geprueft. Konsolidierung 2.0: die Vorschau
        // steht auch ohne Konto (keine gueltige Kurve) - sonst waere dort der Rueckfall nicht erkennbar.
        val ekVorschau = ekKontextVorschau(
            computeTs, markerTs, episodeGate.creditRevoked, mahlzeitFensterMin(cfg, markerEingabe), episodes,
        )
        val ekGilt = cfg.expectationAccountEnabled && ekVorschau.mealAuthorized && run {
            val konto = episodes.expectation
            // Ein laufendes Konto DIESER Autorisierung - oder ein bewusster,
            // in diesem Prozess beobachteter Druck, der jetzt eines bucht.
            // NIE ZWEIMAL DIESELBE (Codex 11.10., Punkt 8): ist das Konto
            // einer in diesem Prozess schon gebuchten Autorisierung verloren
            // (verworfen, zurueckgesetzt), wird es nicht neu eroeffnet - die
            // Mahlzeit laeuft dann ausgewiesen auf dem heutigen Pfad.
            // DER DRUCK SELBST OEFFNET DAS KONTO (Konsolidierung, Toni: "Druck = Freigabe"): der Schalter
            // Marker-Autorisierung entscheidet nur noch ueber die Modell-Einwaende der Direktdosis, nicht darueber,
            // ob eine angekuendigte Mahlzeit ihr Konto bekommt.
            (konto != null && konto.authId == ekVorschau.authorizationId && computeTs < konto.windowEndTs) ||
                (mealMarkerActive && markerTs > 0 && ekVorschau.authorizationId == markerTs &&
                    markerPressObserved() == markerTs && konto?.authId != markerTs &&
                    ekArmiertFuerAuth != markerTs &&
                    // KEINE NEUBUCHUNG UNBEKANNTEN BUDGETS (Toni): hat diese Mahlzeit im Rueckfall schon Insulin
                    // bekommen, kennt ein jetzt gebuchtes Konto den Verbrauch nicht - dann bleibt es beim Rueckfall.
                    ekRueckfallGeliefertFuerAuth != markerTs &&
                    // Ein Budget braucht das Insulinmodell. Fehlt es, bucht dieser Zyklus nicht (Rueckfall, ohne
                    // Kern ohnehin ohne SMB); der naechste mit Modell holt die Buchung nach.
                    (!ekBuchungBrauchtModell(cfg, markerNurErwartung) || kernel() != null))
        }

        // ---- RUECKFALL OHNE KONTO (Toni) --------------------------------------
        //
        // "Wie ohne Marker" nur als begrenzter Rueckfall bei tatsaechlich fehlendem oder ungueltigem Konto: die
        // Mahlzeit ist angekuendigt und autorisiert (MEAL-Vollmacht), aber es gilt kein Konto - keines gebucht (Druck
        // in einem anderen Prozess, Insulinmodell fehlt), verloren, beim Laden verworfen, keine gueltige Kurve. Dann
        // dosiert der Zyklus WIE OHNE MARKER: dieselben Pfade und Grenzen wie eine Korrektur ohne Ankuendigung - kein
        // Erklaerungskredit, keine Marker-Sonderrechte (Rebound, Prior, Fenster), kein Marker im Onset-Kanal, keine
        // Evidenzepisode, keine Marker-Pins, die Korrekturgrenzen, kein praediktorfreier Markerpfad. Die Ankuendigung
        // bleibt sichtbar: Marker, Vollmacht, Pins, Evidenzepisode und Buchfuehrung laufen unveraendert weiter und
        // stehen im Trail, der Rueckfall mit Grund daneben (expectationAccount.fallback) und im FUSE-Bildschirm.
        // Nicht still in den Korrekturbetrieb: die Vollmacht wird NICHT umgeschrieben - nur die Dosierung liest
        // `dosier*` statt des Markers.
        val kontoRueckfall = ekVorschau.mealAuthorized && !ekGilt
        val dosierMarkerTs = if (kontoRueckfall) 0L else markerTs
        val dosierMealMarkerActive = mealMarkerActive && !kontoRueckfall
        val markerBoost = dosierMealMarkerActive &&
            MarkerScope.boostActive(markerTs, computeTs, episodes.markerTurnTs, cfg.markerBoostMaxMin)

        // REBOUND UND MAHLZEIT (E-034, Tonis Regel: "Das Rebound-Fenster darf
        // eine Mahlzeit nie blockieren"). Heute entwaffnet der Marker die
        // Heuristik-Bremse nur fuer die Sonderrechte - bis zur nachhaltigen
        // Wende, hoechstens markerBoostMaxMin. Liegt das juengste Tief dann
        // noch im Rebound-Fenster, greifen Totband, Ratio-Deckel und
        // tau-Kuerzung wieder und bremsen die laufende Mahlzeit. Gilt das
        // Erwartungskonto, bleibt das Fenster fuer das ganze gepinnte Fenster
        // entwaffnet; den Schutz nach einem Tief tragen dort die gemessenen
        // Sperren, die Pausen und die Stabilitaetsstrecke des Kontos und der
        // Guard fuer d_mess.
        // TONI (Konsolidierung 2.0): die Regel gilt auch im Rueckfall ohne Konto - solange die Mahlzeit-Vollmacht
        // laeuft, bremst das Rebound-Fenster die Dosierung nicht: weder Totband noch Ratio-Deckel, tau-Kuerzung,
        // Sub-Step-Riegel, Null-Ende oder Liveness-Tor. Gemessene Tiefs, Null-Tor und Tief-Sperre bleiben hart, alles
        // andere im Rueckfall bleibt wie ohne Marker.
        // TONI 27.11.2026: die Aufhebung durch das Konto gilt nur fuer die ANFANGSPHASE der Mahlzeit. Lag das juengste
        // Tief nach der Halbzeit der angenommenen Mahlzeitwirkung oder ist das Konto leer, gilt der Rebound-Schutz wieder
        // wie ohne Marker ([MealReboundPhase]). Gelesen wird das Konto DIESER Autorisierung aus dem Stand vor diesem
        // Zyklus; Nur Marker (Budget 0), Rueckfall und Sonderrechte am Anfang (markerBoost) bleiben unveraendert.
        val kontoDieserMahlzeit = episodes.expectation?.takeIf { ekGilt && it.authId == ekVorschau.authorizationId }
        val mealHalfTimeMin = kontoDieserMahlzeit?.curve()?.halfTimeMin()
        val reboundNachAnfangsphase = if (kontoDieserMahlzeit == null || !reboundRaw || markerBoost || pruefarm?.wieBisher == true) null else MealReboundPhase.rearmReason(
            markerTs = kontoDieserMahlzeit.authId,
            lastLowTs = lastLowTs,
            a0U = kontoDieserMahlzeit.a0U,
            restU = kontoDieserMahlzeit.restU,
            halfTimeMin = mealHalfTimeMin,
        )
        val reboundEntwaffnet = markerBoost || (ekGilt && reboundNachAnfangsphase == null) || kontoRueckfall
        val reboundWindow = reboundRaw && !reboundEntwaffnet
        val reboundSuppressedByMarker = reboundRaw && reboundEntwaffnet

        val onset = OnsetChannel.evaluate(
            OnsetChannel.Input(
                // E-034: im Mahlzeitkontext des Kontos ist der Onset-Kanal aus.
                enabled = cfg.onsetChannelEnabled && !ekGilt,
                samples = onsetRing.toList(),
                rSignedMgdlPerMin = band.mean,
                thresholdMgdlPerMin = cfg.riseRampLowR,
                q1Outlier = signal.q1Outlier,
                // Im Rueckfall ohne Konto wie ohne Marker.
                mealMarkerActive = dosierMealMarkerActive,
                envelopeU = cfg.onsetEnvelopeU,
                spentU = episodes.onsetSpentU,
            )
        )

        // DOSIERNEUTRALER WENDE-SHADOW (Toni 20.08.). Dieselben Samples wie
        // der Onset-Kanal, aber eine andere Frage: dreht der schnelle,
        // BGI-bereinigte Antrieb bereits nachhaltig gegen den traegen
        // 18-min-Antrieb? Das Ergebnis wird unten nur fuer parallele Bahnen
        // und den Export verwendet. Weder `state` noch `decision` lesen es.
        // ---- PROGNOSE-SAMMLER: in 2.0 entfernt (Stufe 1, K1) -------------
        // Tau-Matrix und ADAPTIVE-DOWN-Lanes gibt es nicht mehr; die
        // Wende-KLASSIFIKATION unten bleibt Produktionseingang (Liveness-Exit).
        // Die Sammel-Epoche bleibt fuer Export und Rueckweg auf 1.x: der Stand
        // ist fest AUS (0); sie wechselt nur, wenn ein Ledger aus 1.x AN trug.
        val forecastShadowEpochTs = run {
            if (episodes.forecastShadowLastState != 0L || episodes.forecastShadowEpochTs <= 0L) {
                episodes.forecastShadowLastState = 0L
                episodes.forecastShadowEpochTs = computeTs
            }
            episodes.forecastShadowEpochTs
        }
        val turnSamples = onsetRing.map {
            TurnResponseShadow.Sample(it.tsMs, it.ukfRatePerMin, it.fastDriveMgdlPerMin)
        }
        val turnClassification = TurnResponseShadow.classify(
            samples = turnSamples,
            slowDriveMgdlPerMin = band.mean,
            riseThresholdMgdlPerMin = cfg.riseRampLowR,
            signalHealthy = step.health == Health.READY,
            q1Outlier = signal.q1Outlier,
        )

        // FENSTER-TRIO: Marker ODER offene Onset-Episode ODER Kinematik
        // (r und schnelle Rate beide ueber der Rampen-Unterkante) oeffnen das
        // Mahlzeit-Fenster fuer 10 min rollierend; nachhaltige Wende schliesst.
        run {
            val ukfNow = signal.ukfRatePerMin
            val kinematic = signal.rSigned?.let { it >= cfg.riseRampLowR } == true &&
                ukfNow.isFinite() && ukfNow >= cfg.riseRampLowR
            if (markerBoost || onset.active || kinematic)
                mealWindowHoldUntil = signal.sourceTs + 10 * 60_000L
            if (ukfNow.isFinite() && ukfNow <= -cfg.riseRampLowR)
                mealWindowHoldUntil = signal.sourceTs
        }
        val mealWindow = signal.sourceTs < mealWindowHoldUntil

        // Fix 7: der Marker-PRIOR auf der unteren Bahn haengt an den
        // Sonderrechten (markerBoost), nicht am 90-min-Kontextfenster.
        // ERKLAERTE ABSORPTION (Toni 09.08.): der Marker erzeugt BEDARF auf der
        // Mittelbahn, ab Knopfdruck und ohne auf den Anstieg zu warten - im FCL
        // ist Warten strukturell zu spaet (Insulin ~20 min Anlauf, Carbs nicht).
        // Das Guard-Veto der prior-freien Bahn bleibt: bei vollem Insulinbuch
        // gibt es trotz Ankuendigung nichts. Der Kredit rechnet mit dem REST
        // der Freigabe-Huelle - was die Episode schon geliefert hat (Sofort-
        // Freigabe ODER Rampe), zieht ihn herunter: EINE Huelle fuer beide
        // Pfade, die Erklaerung verbraucht sich selbst.
        val mealDeliveredU = if (markerTs > 0) episodes.mealDeliveries.sumOf { it.amountU } else 0.0
        val declaredDrive = if (markerBoost) MarkerScope.declaredAbsorptionDriveMgdlPerMin(
            // "Ohne Vorschuss" heisst auch: kein Erklaerungs-Kredit. Der Kredit
            // unterstellt kommende Absorption in Huellenhoehe - genau die
            // Unterstellung, die der Druck abgewaehlt hat.
            // DIE AM DRUCK GEPINNTE Kredit-Huelle, nicht der Live-Wert (Toni): liest der Kredit eine spaeter
            // geaenderte Einstellung, unterstellt er eine andere Menge, als beim Markerdruck autorisiert wurde. Ohne
            // Pin gilt unveraendert der Live-Wert.
            envelopeU = if (markerNoPrime) 0.0
            else episodes.creditEnvelopeU ?: cfg.primeEnvelopeU,
            deliveredU = mealDeliveredU,
            isfMgdlPerU = profile.getIsfMgdlTimeFromMidnight(MidnightTime.secondsFromMidnight(signal.sourceTs, SystemTimeZone.current())),
            windowMin = cfg.absorptionCreditWindowMin.toDouble(),
        ) else 0.0

        // ---- IOB-ABFRAGEN VOR DER TRANSPORTMENGE (03.10.2026) --------------
        // Alle IOB-Werte, die die Transportverbraucher benutzen - die Arrays fuer
        // Bahn und Schwanz, das Gesamt-IOB fuer die Kappen -, werden JETZT
        // gelesen, vor Lesung 2. Erst danach entscheidet der Aufnahmenachweis,
        // ob eine zugeordnete Lieferung den Transport verlassen darf
        // (TransportAufnahme). Die Bolus-IOB oben speist nur den Abschlag.
        val iobArrays = when (val a = CoreInputGuard.build { fetchIobArrays(signal, cfg) }) {
            is CoreInputGuard.Outcome.Built  -> a.value ?: return abort("input incomplete", signal, cfg, step)
            is CoreInputGuard.Outcome.Failed -> return abort("input: ${a.failure.detail}", signal, cfg, step)
        }
        val iobTotalVorLesung2 = runCatching { lies { iobCobCalculator.calculateFromTreatmentsAndTemps(computeTs, profile) } }.getOrNull()
        // Aus dem Cache moeglich, wenn der Zeitschluessel vor der Wanduhr NACH dem
        // Aufruf liegt - dieselbe Bedingung wie in AAPS, konservativ spaet gelesen.
        val iobTotalCacheMoeglich = runCatching {
            iobCobCalculator.ads.roundUpTime(computeTs) < System.currentTimeMillis()
        }.getOrDefault(true)
        val aufnahme = transportAufnahme(vorlaeufig, transportItems, iobArrays, iobTotalVorLesung2, iobTotalCacheMoeglich, computeTs)

        // C3: DIE TRANSPORTMENGE ALS SYNTHETISCHE DOSIS.
        //
        // Bisher wurde sie nur von den Headrooms abgezogen. Das begrenzt, was
        // NOCH angefordert werden darf - es macht die Bahn aber nicht wahr:
        // gemessen (765 Medtrum-SMBs) liegt die Sichtbarkeits-Latenz bei p50
        // 15 s, p90 56 s, p99 175 s, MAX 854 s. In diesen 1 bis ~15 Zyklen
        // glaubten Guard und Schwanz, die Menge habe keine Zukunftswirkung.
        //
        // Ohne Kern gibt es keine synthetische Dosis - die Bahn ist dann zu
        // optimistisch. Das bleibt folgenlos, weil OHNE Kern ohnehin keine
        // positive Menge den Zyklus verlaesst (finalVeto -> MODEL_HORIZON_TOO_
        // SHORT); der Schwanz rechnet in diesem Fall mit der vollen Menge
        // (TailLiability.Dose ohne Restwirkung), statt sie zu vergessen.
        //
        // C3-01 (P0, Codex Fix-Pass-5-Closure G.2): JEDER OFFENE POSTEN
        // EINZELN. Vorher stand hier die SUMME am AELTESTEN offenen
        // Zeitstempel - fuer die Resthaftung am Horizont die unterschaetzende
        // Wahl (Codex' Gegenprobe: 0,2925 U getrennt gegen 0,2800 U
        // aggregiert). Menge und Anker kommen jetzt je Zeile aus dem Ledger.
        //
        // C3-02 (P0, G.3): und die Menge je Posten entscheidet der
        // INCLUSION-VERTRAG, nicht der Ledgerwert allein. Der Zeuge ist eine
        // Bolus-Lesung, die dem Bau der IOB-Arrays VORAUSGEHT (Lesung 1 vor
        // der Signalstufe; die Arrays holt fetchIobArrays direkt oben). Was der Zeuge
        // sah, war beim Arraybau in der Datenbank; was er nicht sah, ist
        // UNENTSCHEIDBAR und bleibt deshalb voll als Transport modelliert -
        // konservativ doppelt statt in keiner der beiden Sichten.
        //
        // Der Zeuge wird nur gelesen, wenn ueberhaupt eine Zeile eine Buchung
        // traegt; fuer ungebuchte Zeilen entscheidet der Aufnahmenachweis
        // (03.10.2026): ohne ihn bleiben sie voll Transport.
        val transport = transportDoses(transportItems, iobWitness, computeTs, aufnahme.aufgenommenU)
        // EINE Zahl fuer alle Verbraucher dieses Zyklus (Bahn, Headrooms,
        // Schwanz). Sie ist per Vertrag >= ledgerView.transportCommitmentU -
        // die Kappen koennen dadurch nur enger werden, nie weiter.
        val transportModelledU = transport.sumOf { it.amountU }
        transportSichtThisCycle = TransportSicht(aufnahme, transportModelledU)
        // DER GEPLANTE REST DER KANAL-TBR (Toni 20.10.2026): zeitabhaengig in Bahn und Schwanz, wie ein SMB auf dem
        // Transportweg - schon Abgegebenes steht im IOB und zaehlt nicht noch einmal. Ohne Kanal-TBR leer: bitgleich.
        // Bestaetigt laufender Block UND offene Anforderung, je Abschnitt der groessere Zusatz: eine unbestaetigte
        // Absenkung mindert die angenommene Restwirkung nicht - die alte, hoehere TBR kann ja weiterlaufen.
        val slowGeplant = SlowCorrectionChannel.plannedEnvelope(slowBloecke(slowOwnTbr), computeTs, profile.getBasal(computeTs))
        val slowGeplantU = slowGeplant.sumOf { it.second }
        // Der Kern wird weiterhin TRAEGE gebaut: ohne Posten faellt der Aufwand
        // (~540 Modellabfragen) ganz weg.
        val pending: List<PendingInsulinEffect> =
            if (transport.isEmpty() && slowGeplant.isEmpty()) emptyList()
            else kernel()?.let { k ->
                transport.map { KernelPendingInsulin(k, it.amountU, it.earliestTs) } +
                    slowGeplant.map { (ts, u) -> KernelPendingInsulin(k, u, ts) }
            } ?: emptyList()

        val builtVorTrend = when (val b = CoreInputGuard.build { buildPredictorInput(signal, profile, iCfg, cfg, band, bolusActivityUPerMin, if (onset.active) onset.driveMgdlPerMin else null, reboundWindow, markerBoost, declaredDrive, pending, iobArrays) }) {
            is CoreInputGuard.Outcome.Built  -> b.value ?: return abort("input incomplete", signal, cfg, step)
            is CoreInputGuard.Outcome.Failed -> return abort("input: ${b.failure.detail}", signal, cfg, step)
        }

        // ---- REPLAY-TRENDREGEL (Toni 23.08. Abend) ---------------------
        // Injiziert die Lane-Mathematik des Turn-Shadows als ECHTE Bahn:
        // UP hebt NUR die Mittelbahn auf max(mean, upwardMeanDrive) - die
        // Unterkante und damit Guard/Tail bleiben auf dem produktiven
        // Zeugnis, wie es der Shadow-Vertrag verlangt. DOWN_P2/P3 senken
        // die Mittelbahn auf min(mean, fastDrive) und ziehen untere und
        // prior-freie Kante mit (Bandordnung) - exakt die Formeln der
        // ADAPTIVE-DOWN-Lane inkl. ihres Tors (fast < slow, exponentieller
        // Produktiv-Tau vorhanden). Alles stromabwaerts - Prediction,
        // Guard, Tail, harte gemessene Riegel, Sub-Step, Wirkungspruefung,
        // Liveness - laeuft unveraendert auf der injizierten Bahn: die
        // Frage des Replays ist "was, WAERE das die Produktionsregel",
        // nicht die Schattenmessung mit produktivem Endriegel. Am Geraet
        // ist trendRuleOverride null und `built` referenzgleich.
        val trendDrive = when (trendRuleOverride) {
            null -> null
            "UP" -> {
                val up = turnClassification.upwardMeanDriveMgdlPerMin
                if (turnClassification.phase != TurnResponseShadow.Phase.TURNING_UP || up == null) null
                else builtVorTrend.input.drive.copy(
                    meanMgdlPerMin = maxOf(builtVorTrend.input.drive.meanMgdlPerMin, up),
                    uncertaintyMethodId = builtVorTrend.input.drive.uncertaintyMethodId + "+TURN_UP_LIVE",
                )
            }
            "DOWN_P2", "DOWN_P3" -> {
                val fast = fastDrive(signal)
                val tauDa = builtVorTrend.input.decay is DriveDecayModel.ExponentialDecay
                val streak = TurnResponseShadow.declineStreak(turnSamples)
                val noetig = if (trendRuleOverride == "DOWN_P3") 3 else 2
                if (fast == null || !tauDa || fast >= band.mean || streak < noetig) null
                else {
                    val gesenkt = minOf(builtVorTrend.input.drive.meanMgdlPerMin, fast)
                    builtVorTrend.input.drive.copy(
                        meanMgdlPerMin = gesenkt,
                        lowerMgdlPerMin = minOf(builtVorTrend.input.drive.lowerMgdlPerMin, gesenkt),
                        lowerPriorFreeMgdlPerMin = builtVorTrend.input.drive.lowerPriorFreeMgdlPerMin?.let { minOf(it, gesenkt) },
                        uncertaintyMethodId = builtVorTrend.input.drive.uncertaintyMethodId + "+TURN_DOWN_LIVE",
                    )
                }
            }
            else -> error("unbekannte Trendregel: $trendRuleOverride")
        }
        val built = trendDrive?.let {
            Built(builtVorTrend.input.copy(drive = it), builtVorTrend.iobAtH, builtVorTrend.isfTail, builtVorTrend.discount)
        } ?: builtVorTrend
        val trendAngewendet = built !== builtVorTrend

        // DER ABBRUCH IST AUFGESCHOBEN, NICHT AUFGEHOBEN (Tonis Auflage
        // 11.08.). Eine verworfene Trajektorie beendete den Zyklus hier -
        // also BEVOR `markerAuthorizedU` entstehen kann, und damit
        // ausserhalb der Reichweite des Bodens weiter unten. Dieselbe
        // Fehlerklasse wie der frueher bedingungslose Schwanz-Deckel, nur
        // eine Stufe frueher.
        //
        // KEIN pauschales Ueberspringen: die Ablehnung wird gemerkt, der
        // Zyklus laeuft bis hinter den Zustandsbau weiter (dort steht alles,
        // was ein Markerpfad braucht - Profil, ISF, IOB, Pumpenschritt,
        // Budgets), und DORT entscheidet [MarkerFallback], ob es einen
        // predictorfreien Pfad gibt. Gibt es keinen, wird derselbe Abbruch
        // nachgeholt.
        //
        // EIN Aufruf, zwei Sichten darauf: ein zweiter predict() waere eine
        // zweite Wahrheit ueber dieselbe Eingabe.
        val predicted = predict(built.input)
        val rejected = predicted as? PredictorOutcome.Rejected
        val predictionOrNull = (predicted as? PredictorOutcome.Ok)?.result

        // ZWEITE Bahn aus der schnellen Rate. Sie nutzt DASSELBE IOB-Array und
        // dieselben ISF-Slots — nur der Antrieb ist ein anderer. Der Aufwand ist
        // eine reine Arithmetikschleife ueber die Punkte, kein zusaetzlicher
        // Datenbankzugriff.
        //
        // FIX-PASS 4 Nr. 14 (Alt-Finding F-P1-01): eine AKTIVIERTE, aber nicht
        // berechenbare Sicherheitsbremse ist jetzt ein ABBRUCH, kein stilles
        // "bremst nicht" - sonst koennte schlechtere Signalqualitaet mehr
        // Insulin erlauben als gute (die Bremse waere weg, die Dosis groesser).
        // Der Ausfall ist ein Signalqualitaets-Befund und kostet einen Zyklus.
        // Ohne Hauptbahn keine Bremsbahn: sie ist DIESELBE Rechnung mit
        // einem anderen Antrieb und faellt aus demselben Grund. Ohne diese
        // Bedingung wuerde ihr eigener Abbruch-Zweig den aufgeschobenen
        // Markerpfad ueberholen und den Zyklus mit einem Grund beenden, der
        // die eigentliche Ursache verdeckt.
        //
        // 2.0 (Stufe 1, K3): die Bremsbahn ist fest an, der fruehere Schalter
        // FastRestraintEnabled wird nicht mehr gelesen.
        val restraint = if (rejected != null) null else
            (fastDrive(signal) ?: return abort("fast restraint enabled but drive not computable", signal, cfg, step)).let { fast ->
                val fi = built.input.copy(
                    // DERSELBE Abschlag wie auf der Hauptbahn: auch die schnelle
                    // Untergrenze darf den bolusgedeckten Stoerungsanteil nicht
                    // als gesichert fortschreiben.
                    drive = DriveEstimate(
                        fast, fast - built.discount.termMgdlPerMin, null,
                        // Das WIRKSAME Lambda, nicht das Grund-Lambda: sonst
                        // truege die Methodenkennung im Mahlzeitenfenster eine
                        // Zahl, die nicht gerechnet wurde.
                        DriveDiscount.methodId("UKF_RATE_RESTRAINT_V1", built.discount.lambda),
                    ),
                )
                (predict(fi) as? PredictorOutcome.Ok)?.result
                    ?: return abort("fast restraint enabled but trajectory rejected", signal, cfg, step)
            }

        // ---- 4 Menge -------------------------------------------------------
        // Aus dem Zyklus-Snapshot, nicht aus einer zweiten Lesung: sonst
        // koennte der Schritt einer ANDEREN Pumpe stammen als der Riegel.
        val bolusStep = pumpe.bolusStepU
        // 0.0 waere GEFAEHRLICHER als ein Block: floor(x/0)*0 ergibt NaN, und
        // NaN < 0.0 ist false — der Zyklus fiele durch statt zu sperren.
        if (!bolusStep.isFinite() || bolusStep <= 0.0) return abort("bolusStep=$bolusStep", signal, cfg, step, predictionOrNull, restraint)

        val maxIobU = lies { constraintsChecker.getMaxIOBAllowed() }.value()
        // Seit 03.10.2026 VOR Lesung 2 gelesen (s. IOB-ABFRAGEN) - dieselbe
        // Abfrage; hier bleibt die Gueltigkeitspruefung. Scheiterte sie oben,
        // entlastete der Aufnahmenachweis nichts, und es wird wie bisher gelesen.
        val iobTotal = iobTotalVorLesung2 ?: lies { iobCobCalculator.calculateFromTreatmentsAndTemps(computeTs, profile) }
        // UNBEKANNT IST NICHT NULL (Codex Combined Closure b6dbb490, P0). Aus
        // dieser Lesung kommen capIob, netIob und der Bolusanteil - also die
        // Groessen, an denen JEDE Mengenkappe haengt. Eine erfundene Null
        // macht hier aus "8 U Spielraum belegt" ein "8 U frei".
        if (!iobTotal.valid) return abort("iob unknown (no profile)", signal, cfg, step, predictionOrNull, restraint)
        val isf = profile.getIsfMgdlTimeFromMidnight(MidnightTime.secondsFromMidnight(signal.sourceTs, SystemTimeZone.current()))

        // DER WIRKUNGS-WAECHTER (Toni 04.11.2026): steigt der Zucker lange, obwohl laut Modell deutlich Insulin
        // wirken muesste, meldet das Plugin einen moeglichen Patch-Ausfall. Er liest nur und dosiert nichts; hier,
        // weil ab hier beide Pfade (Bahn und praediktorfreier Markerpfad) dasselbe Ergebnis mitnehmen.
        val wirkung = InsulinEffectWatch.step(
            wirkungZustand,
            InsulinEffectWatch.Sample(
                ts = signal.sourceTs,
                observedRateMgdlPerMin = signal.ukfRatePerMin,
                expectedFallMgdlPerMin = signal.activityAtAnchor * signal.isfAtAnchor,
                iobU = InsulinEffectWatch.iobForWatch(iobTotal.iob, iobTotal.basaliob),
                markerTs = markerTs,
                bgMgdl = signal.rawBg,
            ),
        )
        wirkungZustand = wirkung.state

        // FRUEH GERECHNET, WEIL BEIDE PFADE ES BRAUCHEN: der Fallback wird
        // weiter unten aufgerufen und muss denselben Riegel kennen.
        // DAS GEMESSENE ABWAERTSRISIKO - getrennt vom Basalnutzen
        // (Toni 19.08., P0). Es verbietet NEUES POSITIVES INSULIN und sagt
        // nichts ueber die TBR; die bleibt Sache des Nutzens weiter unten.
        //
        // Ein gemessenes Tief laeuft daran vorbei: es ist der schaerfere
        // Riegel (SAFETY_HOLD) und liegt vor dieser Frage.
        val descentRisk = LowThreatGate.measuredDescentRisk(
            signalHealthy = step.health == Health.READY,
            bgMgdl = signal.q1,
            fallRatePerMin = signal.ukfRatePerMin,
            bolusIobU = (iobTotal.iob - iobTotal.basaliob).takeIf { iobTotal.valid },
            isfMgdlPerU = isf,
            guardFloorMgdl = cfg.guardFloorMgdl,
            // NICHT das 120-minuetige TBR-Nutzenfenster. Ein Basalstopp kann
            // weit voraus sinnvoll sein; ein harter SMB-Endriegel muss eine
            // akute, gemessene Gefahr meinen. Die Kopplung hat einmal die
            // komplette Phase A eines Fruehstuecks gesperrt.
            horizonMin = cfg.positiveDescentHorizonMin,
        )
        val (target, targetSource) = activeTarget(profile, computeTs)

        // ---- MARKER-LEISTUNGSFRIST (Bauauftrag Toni 23.08. nachts) --------
        // Der Marker ist eine ZEITLICH BEGRENZTE Leistungsautorisierung des
        // Liveness-Kanals, keine Voraussetzung fuer Liveness insgesamt.
        // Gepinnt wird NUR ein im Prozess beobachteter Markerwechsel; ein
        // beim Warmstart bloss vorgefundener Marker ohne passende
        // persistierte Identitaet eroeffnet kein rueckwirkendes MEAL (§3).
        // Die Dauer wird beim Druck eingefroren. SEIT B2 STEHT DER BLOCK
        // HIER, vor der State-Konstruktion: seit B1 muss die Kontextgrenze
        // in die GRANT-BILDUNG (AuthorizedLift), seit B2 der Kontext-
        // Ratio-Cap in die Kappenliste des Reglers (State). Schreibstellen
        // der Pins existieren nur hier; episodeGate und markerTs stehen
        // weit oben. NICHT verhaltensidentisch fuer Fallback-/Abbruch-
        // Zyklen: die zweigten bisher ZWISCHEN alter und neuer Position ab
        // und liefen mit eingefrorenen Pins - jetzt pflegt auch ein
        // predictorfreier Zyklus die Frist (dieselben Werte, nur frueher:
        // die Deadline haengt allein an markerTs). Das ist die A1-Zusage
        // "derselbe zentrale Kontext auch im predictorfreien Pfad".
        // Schritt B: zykluslokales Signal "frischer Druck in DIESEM Zyklus" -
        // der Latch selbst wird erst nach der TBR-Lesung befuellt.
        var basalGapLatchPending = false
        if (episodeGate.creditRevoked || markerTs <= 0L) {
            // Ruecknahme loescht Identitaet und Frist SOFORT.
            episodes.markerPowerPinnedFor = 0L
            episodes.markerPowerDeadlineTs = 0L
            markerPowerLastSeenTs = 0L
        } else if (markerPowerLastSeenTs == -1L) {
            markerPowerLastSeenTs = markerTs
        } else if (markerTs != markerPowerLastSeenTs) {
            episodes.markerPowerPinnedFor = markerTs
            // MAHLZEIT-EINGABE: mit Absorptionszeit am Marker ist sie das Fenster ([mahlzeitFensterMin]) - dieselbe
            // Regel wie in der Vorschau oben.
            episodes.markerPowerDeadlineTs = markerTs + mahlzeitFensterMin(cfg, markerEingabe) * 60_000L
            markerPowerLastSeenTs = markerTs
            // Schritt B: der frisch beobachtete Druck friert die
            // Basalluecken-Lage ein - befuellt wird NACH der einen
            // TBR-Lesung dieses Zyklus (Ein-Sicht-Disziplin), s. unten.
            basalGapLatchPending = true
        }
        // ---- ZENTRALER DOSIERKONTEXT (Bauauftrag §4, Schritt A1) ---------
        // UNBEDINGT je Zyklus, unabhaengig vom Liveness-Schalter.
        // HALB OFFEN: exakt an der Deadline gilt bereits CORRECTION. Eine
        // laenger lebende Evidenzepisode verlaengert die Frist NICHT; die
        // persistierte Markerfrist ist autoritativ, nie state.context (§6).
        // Bit-identische Extraktion der bisherigen markerPowerActive-Regel.
        val dosingCtx = app.aaps.fuse.core.controller.DosingContext.decide(
            nowMs = computeTs,
            markerTs = markerTs,
            pinnedFor = episodes.markerPowerPinnedFor,
            deadlineTs = episodes.markerPowerDeadlineTs,
        )
        // RUECKFALL OHNE KONTO: die Dosierung liest den Kontext wie ohne Marker (CORRECTION). Die Vollmacht selbst
        // (`dosingCtx`: Pins, Frist, Konto, Buchung, Export) bleibt unveraendert und sichtbar.
        val dosierKontext = if (!kontoRueckfall) dosingCtx
        else app.aaps.fuse.core.controller.DosingContext.decide(computeTs, 0L, 0L, 0L)
        val markerPowerActive = dosierKontext.mealAuthorized
        // Konsolidierung 2.0: der fruehe adaptive MEAL-Bedarf (H8) ist entfallen - er wirkte nur noch im
        // Mahlzeitkontext ohne Konto (im Kontofenster war sein Horizont 0), und dort dosiert der Rueckfall wie ohne
        // Marker. Der Ratio-Antrieb ist die W18-Bahn; der Onset-Kanal hebt wie bisher.
        val ratioDrive = onset.driveMgdlPerMin?.takeIf { onset.active }
            ?.let { dd -> maxOf(signal.rSigned ?: dd, dd) } ?: signal.rSigned
        // Konsolidierung 2.0: die Halte-Anhebung samt Messbestaetigung ist aus demselben Grund entfallen (sie wirkte
        // nur im MEAL-Profil des Liveness-Kanals).
        // ---- B1: DIE KONTEXTGRENZE DIESES ZYKLUS -------------------------
        // MealExposureLimit unter gueltiger Vollmacht, sonst
        // CorrectionExposureLimit (CENTRAL-only: es gibt keinen anderen
        // Modus mehr; validate garantiert alle vier Werte). Im Rueckfall ohne
        // Konto die Korrekturgrenze (wie ohne Marker).
        val kontextExposureLimitU: Double =
            if (dosierKontext.mealAuthorized) cfg.mealExposureLimitU
            else cfg.correctionExposureLimitU

        // ---- B2: DER DEMAND-RATIO-CAP DIESES ZYKLUS ----------------------
        // MealDemandRatioCap unter gueltiger Vollmacht, sonst
        // CorrectionDemandRatioCap. Er begrenzt die BEDARFSRATE des
        // Normalpfads und des Liveness-Kanals; autorisierte Mengen werden von
        // ihm NIE umgedeutet (Invariante 5). Konsolidierung 2.0: er bleibt - im
        // Kontofenster begrenzt er den Normalweg, der dort mitlaeuft (Regel A,
        // Normalbedarf im Kontofenster). Im Rueckfall der Korrektur-Cap.
        val kontextDemandRatioCap: Double =
            if (dosierKontext.mealAuthorized) cfg.mealDemandRatioCap
            else cfg.correctionDemandRatioCap
        val state = when (
            val s = CoreInputGuard.build {
                FuseController.State(
                    health = step.health,
                    safetyHold = step.safetyReasons.isNotEmpty(),
                    phase = step.phase,
                    netIobU = iobTotal.iob,
                    bolusIobU = iobTotal.iob - iobTotal.basaliob,
                    basalIobU = iobTotal.basaliob,
                    // Wirft bei unsinnigem Prozentsatz — deshalb im Guard.
                    iobThU = IobThreshold.fromPercent(cfg.iobThPercent.toDouble(), maxIobU),
                    maxIobU = maxIobU,
                    targetMgdl = target,
                    isfMgdlPerU = isf,
                    smbRatioCorrection = cfg.smbRatio,
                    smbRatioRise = cfg.smbRatioRise,
                    // Bei aktivem Onset-Kanal laeuft die Rampe auf dem
                    // gehobenen Antrieb - sonst haette der Kanal die Bahn
                    // gehoben, aber die Ratio stuende noch auf Korrektur.
                    reboundWindow = reboundWindow,
                    // Rest des Fensters - reine Anzeigegroesse, siehe State.
                    // Sie haengt an `reboundRaw`, NICHT an `reboundWindow`: ein
                    // Marker entwaffnet die Bremse, laesst die Uhr aber laufen.
                    // Waere sie an `reboundWindow` gebunden, verschwaende die
                    // Restzeit beim Markerdruck und taeuschte ein beendetes
                    // Fenster vor.
                    reboundRestMin = if (reboundRaw)
                        ((lastLowTs + cfg.reboundWindowMin * 60_000L - signal.sourceTs) / 60_000L)
                            .toInt().coerceAtLeast(0)
                    else null,
                    // 2.0 (Stufe 1, K3): beide Totbaender sind fest an; die
                    // frueheren Schalter werden nicht mehr gelesen.
                    reboundDeadbandMgdl = cfg.reboundDeadbandMgdl,
                    nightWindow = NightWindow.isNight(
                        MidnightTime.secondsFromMidnight(signal.sourceTs, SystemTimeZone.current()), cfg.nightStartMin, cfg.nightEndMin
                    ),
                    nightDeadbandMgdl = cfg.nightDeadbandMgdl,
                    // KORREKTUR-TOTBAND (Kandidat, Toni 11.11.2026): nur ohne Mahlzeit-Vollmacht. Im Mahlzeitkontext
                    // (Marker-Frist) steht 0 - Mahlzeiten bleiben unberuehrt. Im Rueckfall ohne Konto gilt es wie ohne
                    // Marker.
                    correctionDeadbandMgdl = if (dosierKontext.mealAuthorized) 0.0 else cfg.correctionDeadbandMgdl,
                    markerBoost = markerBoost,
                    markerArmedTs = markerTs,
                    markerNoPrime = markerNoPrime,
                    markerExpectationOnly = markerNurErwartung,
                    markerSnack = markerSnack,
                    markerHclCalcTs = markerHclCalcTs,
                    markerHclMerged = markerHclMerged,
                    markerCarbsG = markerEingabe.carbsG,
                    markerCarbsInsulinU = markerEingabe.eingabe.carbsInsulinU,
                    markerAbsorptionMin = markerEingabe.eingabe.absorptionMin,
                    markerScanId = markerEingabe.scanId,
                    reboundSuppressedByMarker = reboundSuppressedByMarker,
                    reboundRearmAfterLow = reboundNachAnfangsphase?.name,
                    mealHalfTimeMin = mealHalfTimeMin,
                    mealWindow = mealWindow,
                    rSignedMgdlPerMin = ratioDrive,
                    riseRampLowRPerMin = cfg.riseRampLowR,
                    riseRampHighRPerMin = cfg.riseRampHighR,
                    pumpIncrementU = bolusStep,
                    maxSmbU = cfg.maxSmbU,
                    contextDemandRatioCap = kontextDemandRatioCap,
                    // pumpBusy gehoert NICHT in den Regler, sondern
                    // ausschliesslich in die TBR-Tabelle: dort unterdrueckt es
                    // die ANFORDERUNG, ohne den Sicherheitsgrund und seinen
                    // Alarm zu loeschen. Im Regler wuerde es stattdessen die
                    // ganze Bewertung ersetzen.
                    pumpBusy = false,
                )
            }
        ) {
            is CoreInputGuard.Outcome.Built  -> s.value
            is CoreInputGuard.Outcome.Failed -> return abort("state: ${s.failure.detail}", signal, cfg, step, predictionOrNull, restraint)
        }

        // DER BEWUSSTE MARKERDRUCK IST DIE AUTORISIERUNG (Toni): das
        // gemessene Tief ist KEINE Voraussetzung der Autorisierung. (Konsolidierung
        // 2.0: die Direktdosis-Familie, fuer die das galt, ist entfallen.)

        // Nur noch fuer die parallele Schutz-Null und den Warntext - NICHT
        // mehr als Bedingung der Autorisierung.
        val measuredLow = step.safetyReasons == setOf(SafetyReason.LOW)

        // DER RESTARTFESTE WIEDERFREIGABE-RIEGEL. Das Rohsignal darf sofort
        // schliessen. Oeffnen darf erst eine lueckenlos bestaetigte Wende:
        // drei gesunde, nicht-tiefe Zyklen mit UKF >= +0,20 mg/dl/min.
        // Nur der Latch-Zustand wird persistiert; eine halbe Erholungsserie
        // beginnt nach Prozessabriss bewusst von vorn.
        val descentLatch = DescentRecoveryLatch.advance(
            state = episodes.descentRecoveryLatch,
            runtime = episodes.descentRecoveryRuntime,
            riskActive = descentRisk.active,
            signalHealthy = step.health == Health.READY,
            measuredLow = step.safetyReasons.isNotEmpty(),
            fallRatePerMin = signal.ukfRatePerMin,
            sourceTs = signal.sourceTs,
        )
        episodes.descentRecoveryLatch = descentLatch.state
        episodes.descentRecoveryRuntime = descentLatch.runtime

        // Konsolidierung 2.0: Phase, Abwaerts-Uebertrag und manuelle Deckung des Mahlzeitenfundaments sind mit ihm
        // entfallen.

        // ---- STUFE 3: DER EVIDENZBESTAND RECHNET, ABER ZAHLT NOCH NICHT ----
        //
        // Der Kern laeuft ab hier in jedem Zyklus mit. Sein Kredit ist
        // ABSICHTLICH noch an nichts angeschlossen - `ConditionalDrive` bekommt
        // ihn erst in Stufe 4. Das ist keine stille Parallelspur: Phase,
        // Bestand und Grund stehen in jedem Datensatz, und der Zustand wird
        // versiegelt wie jede andere Buchfuehrung.
        //
        // Der Zustand wird HIER auf den Folgestand gesetzt, damit ihn der
        // Persist dieses Zyklus mitnimmt. Scheitert der, rollt das Plugin ihn
        // zurueck - `LedgerPublicationGate.Outcome.sealed` sagt das aus, und
        // die Ruecknahme-Adresse liegt im Plugin VOR `run()`, nicht im
        // Outcome: eine Ausnahme hinter dieser Zeile liefert kein Outcome.
        //
        // WAS DIESE STELLE NICHT LEISTET, und das gehoert genannt: ein Zyklus,
        // der VOR der Signalstufe abbricht (kein Profil, kein Signal, Epoche
        // verbraucht), erreicht sie gar nicht und versiegelt daher auch keine
        // neue Messinformation. Das ist vertretbar, aber nicht folgenlos:
        // - Neue Evidenz gibt es dort ohnehin nicht - ohne Signal kein
        //   Messpunkt, ohne Messpunkt kein Zufluss.
        // - Der WANDUHR-VERFALL wird dadurch nicht verloren, sondern nur
        //   aufgeschoben: er rechnet beim naechsten erreichten Zyklus die
        //   ganze verstrichene Zeit auf einmal ab (`lastDecayTs`).
        // Die frueher hier stehende Aussage "jeder Abbruchzyklus versiegelt"
        // war falsch (Toni 12.08.); richtig ist: jeder Zyklus PERSISTIERT, aber
        // nur die mit Signal tragen neue Evidenz hinein.
        val evidenzVorher = episodes.evidenceState
        // DAS INTERVALL AUS EINER EINZIGEN `adjust()`-AUSGABE.
        //
        // Beide Punkte stammen aus derselben Liste und damit aus demselben
        // Bezugssystem - das ist der ganze Punkt. `cumulativeBgi` startet je
        // Aufruf am Fensteranfang bei 0, und der wandert jede Minute; zwei
        // Werte aus zwei Zyklen zu subtrahieren ergab keine Stoerung, sondern
        // den Unterschied zweier Nullpunkte (Befund 12.08.).
        //
        // Fehlt der Anker in dieser Ausgabe - aus dem Fenster gelaufen oder
        // vor einem Segmentbruch -, entsteht KEIN Intervall, und der Kern
        // setzt nur die Basis neu. Die Liste ist bereits auf das juengste
        // lueckenfreie Segment beschnitten (FuseSignalSource: `windowStart`),
        // die Segmentbedingung ist damit erfuellt, ohne sie mitzuschleppen.
        val intervall = app.aaps.fuse.core.signal.BgiAdjustedSeries.AdjustedInterval.of(
            serie = signal.adjusted,
            ankerTs = episodes.evidenceState.lastAcceptedTs,
        )

        val evidenzEingabe = signal.adjusted.points.lastOrNull()?.let {
            EvidenceStock.Input(
                nowMs = computeTs,
                sourceTs = signal.sourceTs,
                // DERSELBE Deckel wie im Episodentor oben - nicht neu
                // gerechnet, sondern derselbe Wert weitergereicht.
                capMsOverride = evidenceCapMs,
                interval = intervall,
                driveLowerMgdlPerMin = band?.lower,
                healthReady = step.health == Health.READY,
                measuredLow = measuredLow,
                creditRevoked = episodeGate.creditRevoked,
                episodeId = evidenceEpisodeId,
                episodeCommittedU = episodes.evidenceCommittedU,
                // Die Widerrufs-Revision faehrt MIT der Summe - nur so
                // kann der Kern einen legalen Widerruf von verlorenem
                // Zustand unterscheiden (Toni).
                commitmentRevision = episodes.evidenceCommitmentRevision,
                isfMgdlPerU = isf,
                // Der geladene Zustand gilt, solange der Ledger nicht
                // haelt. Haelt er, ist die Buchfuehrung fraglich - und ein
                // Bestand aus fraglicher Buchfuehrung darf nichts erlauben.
                persistedStateKnown = !ledgerView.hold,
            )
        }
        val evidenz = evidenzEingabe?.let { EvidenceStock.step(prev = evidenzVorher, input = it, cfg = evidenceConfig) }
        evidenz?.let { episodes.evidenceState = it.state }

        // RUECKFALL OHNE KONTO: die Dosierung sieht KEINE Evidenzepisode - wie ohne Marker (dieselbe reine Rechnung
        // ohne Episode: kein Bestand, kein Kredit, Phase NONE). Bestand, Versiegelung und Bezahlung laufen oben
        // unveraendert weiter und stehen im Trail.
        val dosierEvidenz = if (!kontoRueckfall) evidenz
        else evidenzEingabe?.let { EvidenceStock.step(prev = evidenzVorher, input = it.copy(episodeId = 0L), cfg = evidenceConfig) }

        // ---- DER PREDICTORFREIE MARKERPFAD (Toni 11.08.) -------------------
        //
        // Er steht GENAU HIER und keine Zeile frueher: alles, was er verlangt,
        // ist an dieser Stelle bereits geprueft und in Reichweite -
        //
        //   Signal frisch und monoton   Health.READY (in MarkerFallback)
        //   gemessenes Tief             step.safetyReasons == {LOW}
        //   gueltiges Profil            oben, sonst waere abgebrochen
        //   gueltige ISF und IOB        iobTotal.valid + CoreInputGuard
        //   gueltiger Pumpenschritt     bolusStep-Pruefung oben
        //   Transportmenge verbucht     transportModelledU, s. MarkerFallback
        //
        // Was DANACH kommt, kommt weiterhin: Huellen- und IOB-Deckel in
        // AuthorizedLift, LedgerHoldGate, die
        // TBR-Tabelle, das Pumpen-Gate hier und das Publikations-Gate im
        // Plugin. Der Pfad ueberspringt die BAHN, keine Grenze.
        if (rejected != null) {
            val denial = MarkerFallback.denial(
                reason = rejected.reason,
                // BEIDE Bestandteile einzeln, obwohl `manualMarkerAuthorized`
                // ihr UND ist: die Ablehnungsgruende SETTING_OFF und NO_MARKER
                // sind im Export verschiedene Lagen, und ein zusammengefasstes
                // Bit haette sie ununterscheidbar gemacht.
                markerAuthorized = cfg.markerAuthorized,
                // Im Rueckfall ohne Konto wie ohne Marker: kein praediktorfreier Markerpfad.
                mealMarkerActive = dosierMealMarkerActive && dosierMarkerTs > 0,
                health = step.health,
                // DIE ZAHL, nicht ein Praedikat darueber. `isFinite()` stand hier
                // und war KEIN Beweis: 0,0 ist auch endlich, und ueber den Abzug
                // sagte es ohnehin nichts. Jetzt bekommt die Politik den Wert,
                // den auch der Lift bekommt - beide aus demselben Argument.
                transportCommitmentU = transportModelledU,
            )
            val warum = "predictor: ${rejected.reason} ${rejected.detail}"
            // Der Abbruch NENNT den verweigerten Fallback. Ohne diesen Zusatz
            // waere im Log ein nicht angebotener Pfad von einem abgelehnten
            // nicht zu unterscheiden.
            if (denial != null) return abort("$warum | noFallback=$denial", signal, cfg, step, evidenz = evidenz)

            // DER EINHEITSKERN MUSS TROTZDEM STEHEN (P0, 11.08.).
            //
            // Der Boden im Hauptpfad haengt an `kernelFinal != null` - aber
            // dieser Zweig kehrt VORHER zurueck und hatte `kernel()` nie
            // aufgerufen. Bei ARRAY_TOO_SHORT oder PENDING_MODEL_TOO_SHORT
            // haette der Marker also dosiert, ohne dass je geprueft wurde, ob
            // das aktive Insulinmodell ueberhaupt gueltig ist.
            //
            // Genau der Unterschied, auf dem der ganze Pfad beruht, war damit
            // unbewiesen: "die BAHN fehlt, das MODELL ist aber gueltig". Die
            // beiden ueberstimmbaren Gruende sagen etwas ueber die Reichweite
            // der Rechnung - nichts darueber, ob das Insulinmodell endliche,
            // lineare Werte liefert.
            if (kernel() == null)
                return abort("$warum | noFallback=${kernelReject ?: "KERNEL_UNAVAILABLE"}", signal, cfg, step, evidenz = evidenz)
            return markerFallbackCycle(
                rejected, warum, signal, step, cfg, state, profile, pumpe, tempBasalFallback,
                computeTs, markerTs, mealMarkerActive, measuredLow, descentRisk, descentLatch,
                treatmentView(), evidenceEpisodeId,
                episodeGate.denial?.name, episodeGate.creditRevoked, evidenz,
                isf, target, targetSource, iobTotal,
                maxIobU, transportModelledU, ledgerView, episodes, onset, band,
                built.discount, built.input.trajectory.model, sensorEpoch, calibrationEpoch, gate,
                ekGilt = ekGilt, ekVorschau = ekVorschau, markerNoPrime = markerNoPrime, markerSnack = markerSnack,
                markerHclCalcTs = markerHclCalcTs, markerHclMerged = markerHclMerged, markerEingabe = markerEingabe.eingabe,
            ).let { it.copy(bloecke = it.bloecke.copy(wirkung = wirkung)) }
        }
        // AB HIER ist die Bahn vorhanden. Einmal ausgepackt statt an dreissig
        // Stellen `!!` - der Zweig oben endet in einem return, aber das traegt
        // der Kompiler nicht durch eine so lange Funktion.
        val prediction = predictionOrNull
            ?: return abort("internal: prediction lost", signal, cfg, step, evidenz = evidenz)

        // Schwanzhaftung. C1/C2: pessimistisch ueber Haupt- UND Bremsbahn und
        // PRIOR-FREI - ein Marker-Prior darf kein Schwanzbudget erzeugen
        // (Codex H1/H2). Die Bahn traegt seit C3 ausserdem die Wirkung der
        // Transportmenge BIS zum Horizont.
        //
        // C4a: was von der Transportmenge NACH dem Horizont noch kommt, ist der
        // zweite Haftungsterm (R79-F4). Ohne Einheitskern ist die Restwirkung
        // unbekannt - dann rechnet TailLiability mit der VOLLEN Menge statt mit
        // 0. Ist nichts unterwegs, ist der Term exakt 0 und der Vermerk sagt
        // "gerechnet", nicht "geschaetzt".
        //
        // C3-01: die Restwirkungen werden JE POSTEN gerechnet und erst dann
        // summiert (TailLiability.sumOf). Und je Posten gilt der SPAETESTE
        // plausible Anker, wo er die groessere Restwirkung ergibt - fuer die
        // Haftung NACH H ist spaet die pessimistische Seite, waehrend die BAHN
        // oben am fruehesten Anker haengt. Zwei Enden derselben plausiblen
        // Lieferspanne, jedes dort, wo es sperrt (s. tailTransportDose).
        val liabilityHorizonTs = signal.sourceTs + cfg.liabilityHorizonMin * 60_000L

        // ---- DIE BEDINGTE BAHN (11.08.) --------------------------------
        //
        // Der Schwanz rechnet sein Budget aus der PRIOR-FREIEN Bahn, also aus
        // einem Verlauf ohne Kohlenhydrate. Er verbietet damit genau das
        // Insulin, das die angekuendigte Mahlzeit rechtfertigt - ein
        // Zirkelschluss, gemessen als 25 Minuten Sperre bei
        // steigendem BG.
        //
        // Die bedingte Bahn ist DIESELBE Rechnung mit EINER Aenderung: der
        // bereits vorhandene erklaerte Antrieb wirkt auch auf die
        // Sicherheitskante. Nichts sonst - Mittel- und Anzeigebahn bleiben
        // Punkt fuer Punkt unberuehrt (goldene Vektoren).
        //
        // DREI SCHRANKEN, alle schon da:
        //  1. der Kredit selbst schrumpft mit jeder Lieferung und ist bei
        //     voller Huelle null,
        //  2. er endet mit den Sonderrechten und frueher bei einer Wende,
        //  3. `priorFree <= lower` deckelt die Hebung auf die ANZEIGEBAHN -
        //     hoeher kommt die Sicherheitskante nie.
        //
        // Die UNBEDINGTE Bahn laeuft unveraendert weiter und bleibt die
        // Widerlegung: bleibt der Anstieg aus, faellt der Kredit, und der
        // Schwanz rechnet wieder gegen sie.
        // Die Hebung selbst liegt in `ConditionalDrive` - beide Bahnen
        // UNABHAENGIG, und dort auch begruendet. Zwei Anlaeufe sind hier an
        // if-Zweigen gescheitert: erst wurde nur die Hauptbahn gehoben (die
        // Bremse war die bindende, die Hebung verpuffte), dann haing die Bremse
        // an der Hauptbahn (stand die am Deckel, blieb die Bremse ungehoben).
        // ---- STUFE 4: DER EVIDENZKREDIT SPEIST DIE BAHNANNAHME ------------
        //
        // MAXIMUM, NICHT SUMME. Beide Groessen sind Aussagen ueber DIESELBE
        // Stoerung: die erklaerte Absorption ist die angekuendigte, der
        // Evidenzbestand die gemessene. Sie zu addieren hiesse, dieselbe
        // Mahlzeit zweimal zu unterstellen.
        //
        // ER GEHT NUR HIER EIN, nicht in `buildPredictorInput`. Dort wuerde er
        // den Antrieb der UNBEDINGTEN Bahn heben - und die ist die
        // Widerlegung: bleibt der Anstieg aus, faellt der Kredit, und der
        // Schwanz rechnet wieder gegen sie. Eine gehobene Widerlegung
        // widerlegt nichts.
        //
        // Was er NICHT tut: eine Dosis erzeugen. Er verschiebt die
        // Sicherheitskante; maxSMB, iobTH, maxIOB, Transportabzug,
        // Ledger-Hold, Modell-Health und Pumpengate greifen unveraendert
        // danach.
        val evidenzKredit = dosierEvidenz?.creditMgdlPerMin?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val bedingterKredit = maxOf(declaredDrive, evidenzKredit)

        // 2.0 (Stufe 1, K3): die bedingte Kante ist fest an, der fruehere
        // Schalter ConditionalTailEnabled wird nicht mehr gelesen.
        val lift = ConditionalDrive.of(
            mainDrive = built.input.drive,
            restraintMean = if (restraint == null) null else fastDrive(signal),
            restraintLower = if (restraint == null) null else
                fastDrive(signal)?.minus(built.discount.termMgdlPerMin),
            restraintMethodId = DriveDiscount.methodId("UKF_RATE_RESTRAINT_V1", built.discount.lambda),
            declaredDriveMgdlPerMin = bedingterKredit,
        )
        fun bahn(d: DriveEstimate?): PredictorResult? = d?.let {
            (TrajectoryCore.predict(built.input.copy(drive = it)) as? PredictorOutcome.Ok)?.result
        }
        val conditional = bahn(lift.main)
        val conditionalRestraint = bahn(lift.restraint)

        val tailLowerMainUncond = prediction.bgAtHorizonSafetyLower
        val tailLowerMainCond = conditional?.bgAtHorizonSafetyLower
        val tailLowerRestraintUncond = restraint?.bgAtHorizonSafetyLower
        val tailLowerRestraintCond = conditionalRestraint?.bgAtHorizonSafetyLower
        val tailLowerUnconditional = minSafetyHorizonLowerOf(prediction, restraint)
        // Die kombinierte bedingte Kante gibt es, sobald EINE der beiden
        // Bahnen gehoben wurde - nicht erst, wenn beide es sind. Jede Bahn,
        // die nicht gehoben werden konnte, geht unveraendert ein.
        val tailLowerConditional =
            if (conditional == null && conditionalRestraint == null) null
            else minSafetyHorizonLowerOf(
                conditional ?: prediction,
                conditionalRestraint ?: restraint,
            )

        val tailBase = TailLiability.Input(
            lowerBgAtH = tailLowerConditional ?: tailLowerUnconditional,
            existingIobAtH = built.iobAtH,
            isfTailMgdlPerU = built.isfTail,
            tailFloorMgdl = cfg.tailFloorMgdl,
            tailRecoveryU = cfg.tailRecoveryU,
            transport = TailLiability.sumOf(
                transport.map { tailTransportDose(it, kernel(), liabilityHorizonTs) } +
                    slowGeplant.map { (ts, u) ->
                        TailLiability.Dose(u, kernel()?.let { k -> KernelPendingInsulin(k, u, ts).iobAt(liabilityHorizonTs) })
                    }
            ),
        )
        // Der KAPPEN-Bericht: ohne Kandidat, denn der ist genau die Groesse, die
        // er begrenzen soll. Die finale Pruefung MIT beschlossener Menge steht
        // unten (C4b).
        val tail = if (!cfg.tailGuardEnabled) null else TailLiability.evaluate(tailBase)

        // DAS LOW-TOR, VOR der Entscheidung ausgewertet - damit die volle
        // Rechenspur auch dann im Trail steht, wenn das Tor ZU bleibt.
        val lowThreatResult = LowThreatGate.evaluate(
            measuredLow = measuredLow,
            // Ohne brauchbare Reihe gibt es keinen positiven Nachweis - und
            // ohne Nachweis keine Null. Das gemessene Tief laeuft ueber
            // `measuredLow` daran vorbei.
            signalHealthy = step.health == Health.READY,
            bgMgdl = signal.q1,
            // GEMESSEN, nicht gerechnet: der UKF-Zustand. Nicht `r` -
            // BGI-bereinigt, 18-min-Fenster, haengt an jedem Wendepunkt rund
            // sechs Minuten nach.
            fallRatePerMin = signal.ukfRatePerMin,
            // NUR der Bolusanteil. Das Netto-IOB traegt einen negativen
            // Basalanteil aus vorheriger Zurueckhaltung, und der wuerde die
            // Ueberdeckung genau dann verdecken, wenn ohnehin schon zu wenig
            // Basal lief - die Rueckkopplung, die dieses Tor beenden soll.
            bolusIobU = (iobTotal.iob - iobTotal.basaliob).takeIf { iobTotal.valid },
            isfMgdlPerU = isf,
            guardFloorMgdl = cfg.guardFloorMgdl,
            scheduledBasalUPerH = profile.getBasal(computeTs),
            // Der Wirkungsanteil kommt aus DEM Einheitskern dieses Zyklus,
            // nicht aus einer nachgebauten Formel - sonst driften die beiden
            // auseinander, sobald jemand das Insulinmodell wechselt. Ohne Kern
            // gibt es keine Nutzenrechnung und damit kein Tor.
            remainingEffect = kernel()?.let { k ->
                { min: Double -> 1.0 - k.iobAt(k.deliveryTs + (min * 60_000).toLong(), 1.0) }
            } ?: { 0.0 },
            minBenefitMgdl = cfg.lowGateMinBenefitMgdl,
            horizonMin = cfg.lowGateHorizonMin,
        )

        // ---- v29: ZWEI-ZYKLEN-ZUENDUNG DES FALL-VERDIKTS ------------------
        //
        // VOR decide, damit auch die ERSTE Zero-TBR wartet (Tonis Korrektur
        // 24.08. nacht: die erste Fassung verzoegerte nur den LATCH - der
        // einzelne Grenzzyklus setzte weiterhin sofort ZERO_TEMP, und der
        // Sensorzacken-Schutz war damit nur halb). Vertrag:
        //   1. Fallzyklus:  KEEP_CURRENT, Latch aus, Zaehler 1/2
        //   2. Fallzyklus:  ZERO_TEMP und Latch, 2/2
        //   MEASURED_LOW:   sofort beides
        // NUR bei eingeschaltetem Latch-Feature - ohne den Schalter bleibt
        // das bisherige Verhalten bitgleich (Zero sofort, Nutzenprobe
        // verwirft sie wie gehabt). Ein bereits AKTIVER Latch reicht das
        // Verdikt ungefiltert durch: Halten und "Null sofort beenden"
        // brauchen den echten Grund.
        val zeroFallVerdikt =
            lowThreatResult.verdict == LowThreatGate.Verdict.FALLING_WITH_BOLUS_OVERCOVERAGE
        val zeroLowVerdikt = lowThreatResult.verdict == LowThreatGate.Verdict.MEASURED_LOW
        if (cfg.zeroLatchEnabled) {
            val anschluss = zeroArmLastTs > 0L && signal.sourceTs > zeroArmLastTs &&
                signal.sourceTs - zeroArmLastTs <= 90_000L
            zeroArmStreak = if (zeroFallVerdikt) (if (anschluss) zeroArmStreak + 1 else 1) else 0
            zeroArmLastTs = signal.sourceTs
        } else {
            zeroArmStreak = 0
            zeroArmLastTs = 0L
        }
        val zeroVerdiktScharf = !cfg.zeroLatchEnabled || zeroLowVerdikt ||
            episodes.zeroLatch.active || (zeroFallVerdikt && zeroArmStreak >= 2)
        // Das WIRKSAME Verdikt der Dosierung; das ROHE Result bleibt
        // unveraendert im Trail (lowThreat-Block + armStreak machen die
        // Daempfung offline ablesbar: Verdikt FALLING + Streak 1 + KEEP).
        val lowThreatWirksam =
            if (zeroVerdiktScharf) lowThreatResult.verdict else LowThreatGate.Verdict.NONE

        // DIE FRIST AM MARKERWECHSEL FESTSCHREIBEN (Codex 19.08.).
        //
        // NICHT an `neueEpisode` gehaengt: ein ZWEITER Druck innerhalb der
        // laufenden 90-Minuten-Prime-Episode haette den Ablauf sonst nicht
        // erneuert, obwohl der Vertrag "seit dem LETZTEN Marker" sagt.
        // Ausgeloest wird das Pinnen ausschliesslich vom MARKERWECHSEL -
        // eine blosse Einstellungsaenderung aendert den Marker nicht und
        // darf ein abgelaufenes Privileg nicht wieder oeffnen.
        //
        // FAIL-CLOSED: nur ein Marker, den DIESER Prozess beobachtet hat,
        // pinnt. Ein beim Warmstart vorgefundener erzeugt kein
        // rueckwirkendes Sonderrecht.
        if (markerTs > 0L && markerTs <= computeTs &&
            markerTs != episodes.markerReboundOverridePinnedFor &&
            markerPressObserved() == markerTs
        ) {
            episodes.markerReboundOverridePinnedFor = markerTs
            episodes.markerReboundOverrideDeadlineTs =
                if (cfg.evidenceReboundOverrideMaxMin > 0)
                    markerTs + cfg.evidenceReboundOverrideMaxMin * 60_000L
                else 0L
        }

        // ---- DAS REBOUND-SONDERRECHT DER EVIDENZ -------------------------
        //
        // NUR DAS REBOUND-BAND, NICHT DIE NACHT. Beide liefen bis zum
        // 19.08. ueber dasselbe Signal; die Frist haette sonst ungewollt
        // auch das Nacht-Totband getroffen.
        //
        // FAIL-CLOSED: fehlender oder zukuenftiger Marker ergibt keine
        // Frist und damit kein Privileg - das Band bleibt scharf.
        // DIE FRIST GILT NUR FUER DEN DRUCK, ZU DEM SIE GEPINNT WURDE
        // (Codex 19.08.). Ohne den Identitaetsvergleich koennte Marker B
        // nach einem Warmstart oder einer externen Aenderung die noch
        // laufende Frist von Marker A erben, obwohl B in diesem Prozess
        // nie beobachtet wurde. Dieselbe Falle wie bei der Ledger-Bindung.
        // Im Rueckfall ohne Konto wie ohne Marker: keine Frist (der Pin selbst bleibt).
        val reboundOverrideDeadlineTs =
            if (dosierMarkerTs > 0L && dosierMarkerTs <= computeTs &&
                dosierMarkerTs == episodes.markerReboundOverridePinnedFor
            ) episodes.markerReboundOverrideDeadlineTs else 0L

        // ---- PUNKT 6: AUFSCHUB PINNEN / AUFRAEUMEN (Toni 22.08.) ---------
        //
        // DIESELBE Identitaetsdisziplin wie beim Rebound-Sonderrecht: gepinnt
        // wird nur ein in DIESEM Prozess beobachteter Druck. Horizont und
        // Frist frieren beim Pinnen ein (Vertrag 2). Ein neuer Marker laesst
        // einen offenen Rest des alten SICHTBAR verfallen; ein Widerruf und
        // das Ausschalten ebenso - nichts verschwindet stumm (Vertraege 8+10).
        if (!cfg.deferredPrimeEnabled) {
            if (episodes.deferredPrime.pinnedForMarkerTs > 0L)
                episodes.deferredPrime = DeferredPrime.lapse(
                    episodes.deferredPrime, DeferredPrime.LapseReason.DISABLED, computeTs,
                )
        } else if (markerTs > 0L && markerTs <= computeTs && markerPressObserved() == markerTs) {
            if (episodes.deferredPrime.pinnedForMarkerTs != markerTs) {
                episodes.deferredPrime = DeferredPrime.pin(
                    episodes.deferredPrime, markerTs,
                    horizonMin = cfg.markerPrimeDescentHorizonMin.toInt(),
                    endMin = cfg.deferredPrimeEndMin,
                )
            }
        } else if (episodes.deferredPrime.pinnedForMarkerTs > 0L && markerTs <= 0L) {
            // RUECKNAHME (Vertrag 8): der Marker selbst ist weg. Bewusst NICHT
            // an `creditRevoked` gekoppelt - das Flag entsteht auch als
            // Neustart-Artefakt und haette Budget und Frist entgegen
            // Replay-Fall 6 geraeumt.
            episodes.deferredPrime = DeferredPrime.lapse(
                episodes.deferredPrime, DeferredPrime.LapseReason.REVOKED, computeTs,
            )
        }
        val reboundOverrideErlaubt = NightWindow.evidenceMayOverrideRebound(
            evidenceCreditActive = evidenzKredit > 0.0,
            deadlineTs = reboundOverrideDeadlineTs,
            computeTs = computeTs,
        )
        val reboundOverrideDenial = NightWindow.reboundOverrideDenial(
            evidenceCreditActive = evidenzKredit > 0.0,
            deadlineTs = reboundOverrideDeadlineTs,
            computeTs = computeTs,
            markerTs = dosierMarkerTs,
            pinnedForTs = episodes.markerReboundOverridePinnedFor,
            revoked = episodeGate.creditRevoked,
        )
        // ---- E-034: KONTO BUCHEN UND FORTSCHREIBEN -----------------------
        //
        // Die Stabilitaetsstrecke laeuft bei eingeschaltetem Konto in JEDEM
        // Zyklus mit (nur im Speicher): am Marker entscheidet sie ueber
        // "stabil" oder "nach Tief". Gemessene Sperren und Fallen sind
        // dieselben wie die Kanalsperren; R_mess rechnet mit q1, dem
        // Geraete-IOB samt Transport und dem ISF dieses Zyklus.
        val ekZyklus: ErwartungskontoZyklus? = if (!cfg.expectationAccountEnabled) null else erwartungskontoZyklus(
            ekGilt = ekGilt, vorschau = ekVorschau, dosingCtx = dosingCtx, cfg = cfg, episodes = episodes,
            computeTs = computeTs,
            reboundNachAnfangsphase = reboundNachAnfangsphase,
            nurErwartung = markerNurErwartung,
            snack = markerSnack,
            eingabe = markerEingabe.eingabe,
            // E-034 v2: die Geraetegroessen der fruehen Versorgung - aus DEMSELBEN
            // Einheitskern und denselben IOB-Arrays wie Bahn und Kandidatensuche.
            fruehEingabenVon = {
                ekFruehEingaben(
                    kern = kernel(), iob = iobArrays, pending = pending, jetztTs = computeTs,
                    iobU = iobTotal.iob + transportModelledU, bgMgdl = signal.q1,
                    zielMgdl = state.targetMgdl, isfMgdlPerU = state.isfMgdlPerU,
                )
            },
            bgMgdl = signal.q1, targetMgdl = state.targetMgdl, isfMgdlPerU = state.isfMgdlPerU,
            iobTotalU = iobTotal.iob + transportModelledU, activityUPerMin = iobTotal.activity,
            // Gemessene Sperren: dieselben wie die des Kanals, dazu die beiden
            // Low-Befunde des Null-Tors - und das spaete Abwaertsrisiko des
            // Marker-Aufschubs, das sonst erst nach dem Regler bekannt waere
            // (Codex 11.10., Punkt 5: Sperre nach ANTEIL, auf allen Wegen).
            sperren = listOfNotNull(
                "SAFETY".takeIf { step.safetyReasons.isNotEmpty() },
                "DESCENT_RISK".takeIf { descentRisk.active },
                "DESCENT_RISK_MARKER".takeIf {
                    ekSpaetesAbwaertsrisiko(cfg, episodes, computeTs, markerTs, step, signal, iobTotal, isf)
                },
                "LATCH".takeIf { descentLatch.blocksPositive },
                SPERRE_TIEFTOR.takeIf { lowThreatResult.verdict != LowThreatGate.Verdict.NONE },
            ),
            // Toni: der Ueberdeckungsbefund haelt den Mahlzeitstart nur bei deutlichem Fallen auf (s. Parameter).
            tieftorNurUeberdeckung = lowThreatResult.verdict == LowThreatGate.Verdict.FALLING_WITH_BOLUS_OVERCOVERAGE,
            faellt = !signal.ukfRatePerMin.isFinite() || signal.ukfRatePerMin < LivenessChannel.UKF_FLOOR_MGDL_PER_MIN,
            ukfRateMgdlPerMin = signal.ukfRatePerMin,
            messTs = signal.sourceTs,
            technisch = listOfNotNull(
                "HEALTH".takeIf { step.health != Health.READY },
                "REJOIN".takeIf { signal.rejoin.active },
                // Direkt gelesen: der Reglerzustand traegt pumpBusy bewusst
                // immer false (es gehoert nur in die TBR-Tabelle) - ueber ihn
                // konnte diese Pause nie greifen.
                "PUMP_BUSY".takeIf { pumpBusy() },
                "LEDGER_HOLD".takeIf { ledgerView.hold },
            ),
            // K5: die gemessenen Tief-Befunde - Rohwert unter der Low-Grenze
            // (SAFETY LOW) oder das Null-Tor MEASURED_LOW.
            gemessenesTief = step.safetyReasons.isNotEmpty() ||
                lowThreatResult.verdict == LowThreatGate.Verdict.MEASURED_LOW,
            // SCHRITT 2 (Toni): die Mahlzeit laeuft - r (dasselbe wie in F.DRV) liegt ueber der Schwelle "Mahlzeit laeuft
            // ab r" (0 = die Rampen-Unterkante). Daraus auch die beobachtete Fortsetzung fuer den Kontobedarf (r / ISF,
            // Abklingen der Bahn).
            mahlzeitLaeuft = signal.rSigned?.let { it.isFinite() && it > 0.0 && it >= cfg.mahlzeitLaeuftAbR } == true,
            riegelHistorisch = MeasuredDescentGate.causeOf(descentLatch.blocksPositive, descentLatch.reason) ==
                MeasuredDescentGate.Cause.HISTORICAL_LATCH,
            fortsetzung = ekFortsetzung(signal.rSigned, state.isfMgdlPerU, cfg),
            rSigned = signal.rSigned,
            hclCalcTs = markerHclCalcTs,
            hclMerged = markerHclMerged,
        )
        ekZyklusThisCycle = ekZyklus
        // ---- DIE GEMEINSAME BILANZ DER RECHNER-MAHLZEIT (Entwurf B, Toni 05.11.2026: Grundfunktion) ----------------
        // G = (BG - Ziel + max(angekuendigter Rest x ISF, r x tau)) / ISF - (IOB + Transport): der SMB-Weg bekommt hoechstens
        // G minus den geplanten Kanal-Rest - in decide, im Teilschritt und auf die Endmenge -, der Kanal G als Luecke, und
        // bei G < 0 nach dem Anstieg nimmt FUSE Basal zurueck (unten nach dem Kanal). Ohne Rechner-Mahlzeit `null`: dann
        // rechnet der Zyklus bitgleich wie bisher.
        val bilanz = mahlzeitBilanz(
            cfg = cfg, episodes = episodes, markerTs = markerTs, hclCalcTs = markerHclCalcTs, hclMerged = markerHclMerged,
            z = ekZyklus, computeTs = computeTs, signal = signal, activityUPerMin = iobTotal.activity, state = state,
            transportU = transportModelledU, kanalPlanU = slowGeplantU, boli = { treatmentView()?.boluses },
        )
        // ---- DAS NACHT-SONDERRECHT DER EVIDENZ (Toni) ----------------------
        //
        // NUR IM MAHLZEITFENSTER. Danach ist ein Anstieg nachts wieder
        // unangekuendigt, auch wenn die Episode weiterlaeuft und Kredit ausweist
        // (Anlass: vorbeugendes Gegenessen Stunden nach dem Marker, s.
        // NightWindow.evidenceMayOverrideNight). Das Fenster ist das des Kontos
        // zum DOSIER-Marker - erst NACH der Kontobuchung oben gelesen, damit ein
        // eben gebuchtes Konto zaehlt. Im Rueckfall ohne Konto gibt es keins und
        // damit kein Recht.
        val nachtOverrideErlaubt = NightWindow.evidenceMayOverrideNight(
            evidenceCreditActive = evidenzKredit > 0.0,
            mealWindowEndTs = MahlzeitFenster.endeTs(episodes.expectation, dosierMarkerTs),
            computeTs = computeTs,
        )
        // Der Kontobedarf dieses Zyklus - fuer die Entscheidung UND fuer den langsamen Kanal (gemeinsamer Bedarf).
        val ekBedarfU = ekZyklus?.let { ExpectationAccount.deliverableU(it.eval) }
        // ---- HCL STUFE 2 (Toni 25.10.2026, Entwurf B): DIE MAHLZEIT AUS DEM BOLUSRECHNER BEI GUARD UND SCHWANZ ----
        //
        // Nach einem Rechner-Bolus traegt die Bahn viel IOB und keine KH - Guard und Schwanz sperrten damit jede
        // Antwort auf einen Anstieg, den der Bolus nicht deckt. Hier pruefen sie den normalen Anstiegsweg MIT der
        // bestaetigten Mahlzeit: dieselbe Rechnung wie G3/G4 der fruehen Versorgung, angerechnet nur, was sich zeigt
        // (ab +20 min, hoechstens beobachtet, hoechstens die Kurve). Der Bedarf bleibt auf der Bahn ohne Mahlzeit -
        // kein Rest bis KH/IC, kein zweites Einrechnen, kein zweiter IOB-Abzug. Nie bei einem Low-Befund, einem
        // gemessenen Tief, Abwaertsrisiko oder -riegel: die Null-TBR des Low-Tors und die Riegel bleiben, wie sie sind.
        // Ohne HCL-Marker oder mit Schalter aus `null` - dann rechnet der Zyklus bitgleich wie bisher.
        val hcl = hclAnrechnung(
            cfg = cfg, calcTs = markerHclCalcTs, merged = markerHclMerged, z = ekZyklus, computeTs = computeTs,
            prediction = prediction, restraint = restraint, tailBase = tailBase, tailAn = tail != null,
            lowThreat = lowThreatWirksam,
            gemessenGesperrt = step.safetyReasons.isNotEmpty() || descentRisk.active || descentLatch.blocksPositive,
            rSigned = signal.rSigned, isfFallback = state.isfMgdlPerU,
        )
        val hclBahnen = hcl?.bahnen
        val baseDecision = FuseController.decide(
            state, prediction,
            FuseController.Limits(guardFloorMgdl = cfg.guardFloorMgdl, releaseHorizonMin = cfg.releaseHorizonMin),
            // HCL Stufe 2: der Schwanz MIT der bestaetigten Mahlzeit, sonst wie bisher.
            if (hclBahnen != null) hclBahnen.tail else tail,
            restraint,
            // Fliessender Kredit entwaffnet das Nacht-Totband - eine
            // markereroeffnete Episode mit versiegelter unbezahlter Stoerung
            // ist keine unangekuendigte Abweichung. Abschluss-Audit 15.08.:
            // diese Zeile FEHLTE, der Default false verdeckte das - viele
            // Zyklen im 2-Tage-Trail blieben trotz Kredit im Totband.
            // Seit der Befristung zaehlt der Kredit nur im Mahlzeitfenster (oben).
            evidenceCreditActive = nachtOverrideErlaubt,
            evidenceMayOverrideRebound = reboundOverrideErlaubt,
            // DAS LOW-TOR (Toni 17.08.): der einzige Weg zu einer Zero-TBR.
            // Ohne positiven Low-Nachweis sperrt der Guard die MENGE, nicht
            // die Basisversorgung. Die volle Rechenspur steht in
            // `lowThreatResult` und geht in den Trail - eine Null, die NICHT
            // kam, waere sonst von einem Zyklus ohne Befund nicht zu
            // unterscheiden (Tonis Auflage vor dem Produktiv-Flash).
            lowThreat = lowThreatWirksam,
            onsetCapU = if (onset.active) onset.remainingU else null,
            // E-034: im Mahlzeitkontext des Kontos kommt der Bedarf aus dem Konto.
            expectationDemandU = ekBedarfU,
            // HCL Stufe 2: nur der Guard sieht die Mahlzeit, der Bedarf nicht.
            guardPrediction = hclBahnen?.prediction,
            guardRestraint = hclBahnen?.restraint,
            // Die gemeinsame Bilanz der Rechner-Mahlzeit: kein Weg verlangt mehr als G minus Kanal-Rest.
            balanceCapU = bilanz?.smbGrenzeU,
        )

        // KANDIDATENPRUEFUNG (Audit: schon eine kleine SMB senkt die Bahn
        // messbar, nach 120 min deutlich - der Baseline-Guard sieht das
        // strukturell nicht). Der Ratio-Pfad hat VORGESCHLAGEN; die Suche
        // prueft den Vorschlag MIT seiner Wirkung und darf ihn ueber
        // CandidateGate nur beschneiden. Kernel-/Technik-Ausfaelle lassen die
        // Basis hier zunaechst unveraendert (candidateGap im Export) - die
        // FINALE Wirkungspruefung nach dem Lift nullt sie dann fail-closed
        // (Fix-Pass 4 Nr. 4): unverifiziert verlaesst keine Menge den Zyklus.
        var candidateResult: CandidateSearch.Result? = null
        var candidateGap: String? = null
        // FIX 6b (Re-Audit c750169, 6.4): Band und Kernel-Bau stehen VOR der
        // Suche, weil auch die Sofort-Freigabe dieselbe Wirkungspruefung
        // braucht - gerade dann, wenn die Basis NO_DEMAND war und die Suche
        // deshalb nie lief.
        // ---- GEMEINSAME EXPOSITIONSSICHT (Bauauftrag §5, A2) -------------
        // EINE gemeinsame DEFINITION statt sechs Inline-Kopien (AuthorizedLift
        // baut sich seine Sicht aus denselben Eingaben selbst); exakt dieselbe
        // Ausdrucksreihenfolge wie zuvor (bitgleich, s. ExposureView-KDoc).
        val exposure = app.aaps.fuse.core.controller.ExposureView.of(
            iobThU = state.iobThU, maxIobU = state.maxIobU,
            capIobU = state.capIobU, transportU = transportModelledU,
        )
        // A3: die §8-Diagnose aus DERSELBEN Sicht (Bezugsgroessen: q1 am
        // Anker, aktuelles Ziel, ISF am Anker - s. ExposureView.coverage).
        val exposureCoverage = exposure.coverage(
            q1Mgdl = signal.q1, targetMgdl = state.targetMgdl, isfMgdlPerU = state.isfMgdlPerU,
        )
        val candidateBand = CandidateSearch.Band(
            releaseTargetLowMgdl = target - CandidateGate.RELEASE_LOW_MARGIN_MGDL,
            releaseTargetHighMgdl = target,
            demandDeadbandMgdl = CandidateGate.DEMAND_DEADBAND_MGDL,
            guardFloorMgdl = cfg.guardFloorMgdl,
            releaseHorizonMin = cfg.releaseHorizonMin,
            liabilityHorizonMin = cfg.liabilityHorizonMin,
        )
        // ---- DIE HOECHSTE TRAGBARE BASALRATE (Teilbasal-Rueckkehr) -----
        //
        // HIER, weil hier Bahn, Kern, ISF-Slots und Band beieinander
        // stehen - der Latch-Block weiter unten liest nur das Ergebnis.
        // Gerechnet wird nur, wenn die Stufe eingeschaltet ist; sonst
        // bleibt es bei 0 und die Tabelle rechnet bitgleich wie bisher.
        partialRateUPerH = 0.0
        partialReject = null
        // ALLE Diagnosen der Suche, nicht nur Rate und Reject (Review-P1):
        // sonst traegt ein Zyklus ohne Suche (Schalter aus, Kern fehlt) noch
        // Begrenzung, bindenden Punkt und Basisbahn der VORIGEN Suche in den
        // Trail - eine Diagnose, die zu einem anderen Zyklus gehoert.
        partialBindenderOffsetMin = null
        partialBegrenzung = null
        partialBaselineMinLower = Double.NaN
        if (cfg.partialRecoveryEnabled) {
            val pk = kernel()
            if (pk == null) partialReject = "KERNEL_MISSING"
            else {
                val dauer = TbrPolicy.Config(basalStepUPerH = pumpe.basalStepUPerH).defaultDurationMin
                // Das Profilbasal ueber das GANZE TBR-Fenster, minutenweise
                // abgetastet: faellt das Profil waehrend der TBR, muss der
                // Deckel dem folgen (Review-P1).
                //
                // AUF DER ZEITACHSE DER SUCHE, NICHT DER RECHNUNG.
                // Die Suche prueft das Fenster [Prognoseanker, Anker + TBR]
                // und verlangt dort lueckenlose Profilabdeckung. Der Anker
                // ist die SENSORZEIT (`signal.sourceTs`); die Rechnung laeuft
                // einige Sekunden spaeter. Das Grid begann frueher am
                // Rechenzeitpunkt - die Suche sah eine Luecke VOR dem ersten
                // Slot, meldete INVALID_INPUT und kam nie bis zur eigentlichen
                // Frage, welche Rate die Bahn traegt. Im Feld blieb die Stufe
                // damit ueber eine ganze Nullphase hinweg wirkungslos, obwohl
                // das Tor offen und der Eintritt erfuellt war. Das Rig sah es
                // nicht, weil dort Sensor- und Rechenzeit zusammenfielen.
                //
                // Die Lueckenpruefung bleibt; sie hat den Fehler ja gezeigt.
                val ankerTs = prediction.predictionAnchorTs
                val basalSlots = ProfileSlots.compressBasal(
                    LongArray(dauer + 1) { ankerTs + it * 60_000L },
                    DoubleArray(dauer + 1) { profile.getBasal(ankerTs + it * 60_000L) },
                    ankerTs + (dauer + 1) * 60_000L,
                )
                val rr = BasalRecoverySearch.hoechsteSichereRate(
                    prediction = prediction,
                    kernel = pk,
                    isfSlots = built.input.isfSlots,
                    band = candidateBand,
                    basalSlots = basalSlots,
                    basalStepUPerH = pumpe.basalStepUPerH,
                    tbrDurationMin = dauer,
                    // Vorerst der Haftungshorizont - dieselbe Strecke, gegen
                    // die auch ein SMB geprueft wird. Ob das der richtige
                    // Horizont ist, entscheidet der Rig-Vergleich; das
                    // Ergebnis weist mit bindenderOffsetMin aus, wo es
                    // tatsaechlich bindet.
                    pruefHorizontMin = cfg.liabilityHorizonMin,
                    restraint = restraint,
                )
                partialRateUPerH = rr.rateUPerH
                partialReject = rr.reject?.name
                partialBindenderOffsetMin = rr.bindenderOffsetMin
                partialBegrenzung = rr.begrenzung.name
                partialBaselineMinLower = rr.baselineMinLowerMgdl
            }
        }
        // Der Kern steht jetzt WEITER OBEN (C3) und wird hier nur abgerufen -
        // gebaut wird er beim ersten Verbraucher, gemerkt fuer alle weiteren.
        val vetted = if (baseDecision.smbU <= 0.0) baseDecision else {
            val k = kernel()
            if (k == null) {
                candidateGap = kernelReject
                baseDecision
            } else {
                candidateResult = CandidateSearch.search(
                    // HCL Stufe 2: die Bahn MIT der bestaetigten Mahlzeit. Die Suche prueft hier nur Guard und Grenzen -
                    // mit Anrechnung gilt immer das Konto, also ohne Zielband (targetChecks = false unten).
                    prediction = hclBahnen?.prediction ?: prediction,
                    kernel = k,
                    isfSlots = built.input.isfSlots,
                    // E-034: ohne Zielband-Pruefung im Mahlzeitkontext des Kontos.
                    band = if (ekZyklus != null) candidateBand.copy(targetChecks = false) else candidateBand,
                    caps = CandidateSearch.Caps(
                        // Budgetpolicy bis KC2-53 offen: maxSmb als
                        // neutraler Platzhalter, bindet nie unterhalb der
                        // echten Kappen. Der Ledger-Anteil kommt ueber die
                        // Headrooms herein (Vertrag der Suche): die noch
                        // nicht im IOB nachgewiesene Transportmenge zaehlt
                        // wie bereits vorhandenes Insulin.
                        remainingReleaseBudgetU = cfg.maxSmbU,
                        // C3-02: die MODELLIERTE Transportmenge, nicht der
                        // Ledgerwert - sie ist per Vertrag nie kleiner, die
                        // Headrooms koennen dadurch nur enger werden.
                        effectiveIobThHeadroomU = exposure.iobThHeadroomU,
                        // Tonis IOB-Referenz-Regel: Dosier-Grenzen auf
                        // capIob - negatives Basal-Delta ist kein Budget
                        // (steckt im capIob-Eingang der ExposureView).
                        effectiveMaxIobHeadroomU = exposure.maxIobHeadroomU,
                        pumpIncrementU = bolusStep,
                        maxSmbU = cfg.maxSmbU,
                    ),
                    ledgerHold = ledgerView.hold,
                    // C1 (Codex D/H1): die Bremsbahn wird MIT der
                    // Kandidatenwirkung geprueft, nicht nur ohne. Bisher
                    // sah nur der Baseline-Guard sie; Hauptbahn-lower 95 /
                    // Bremsbahn-lower 74 / Wirkung -5 / Boden 70 passierte.
                    restraint = if (hclBahnen != null) hclBahnen.restraint else restraint,
                )
                CandidateGate.apply(baseDecision, candidateResult, bolusStep)
            }
        }

        // Konsolidierung 2.0: der Plan der Sofort-Freigabe samt CLEARANCE-Verschiebung des Fensterstarts und der
        // Entscheidungssnapshot des Mahlzeitenfundaments sind entfallen - sie speisten zuletzt nur noch dessen
        // Uebergabeanker (Phase A/B).

        // ---- DER STABILITAETSNACHWEIS AUF DER GEMESSENEN REIHE ----------
        //
        // Er ersetzt die beiden Nulltoleranzen (UKF < 0 und "q1 gegenueber dem
        // Vorzyklus gefallen"), die an einem Fruehstueck die autorisierte Menge
        // minutenlang hielten, obwohl q1 praktisch flach lag.
        //
        // GUELTIGE VORGESCHICHTE ZAEHLT: die Reihe reicht ueber den
        // Markerzeitpunkt zurueck. War die Lage schon vorher stabil, traegt
        // der Nachweis im ERSTEN regulaeren Zyklus danach - es entsteht keine
        // neue Wartezeit.
        //
        // Konsolidierung 2.0: der Phase-A-Sofortanteil und sein Ruhe-Ausgang sind entfallen (Aufschub-Merker,
        // Ruhezaehler, Uebertrag in den Aufschub, Sofort-Lift). Der Nachweis bleibt an dieser Stelle und rechnet wie
        // bisher; ihn lesen der Liveness-Kanal und der Trail (upfrontChain).
        val upfrontStabilitaet = app.aaps.fuse.core.signal.GlucoseStability.evaluate(
            series = signal.measured,
            nowTs = signal.sourceTs,
            params = app.aaps.fuse.core.signal.GlucoseStability.Params(),
            priorEpochTs = upfrontStabilitaetsEpoche,
        )
        upfrontStabilitaetsEpoche = signal.measured.signalEpochTs

        // ---- M2 (Bauauftrag 7.5.2, Toni 29.08.): DER URSPRUENGLICHE ------
        // BLOCKGRUND DES NORMALPFADS, abgegriffen VOR der ersten
        // autorisierten Anhebung. Autorisierte Boeden (Upfront, Prime,
        // Foundation) und die MarkerFloor-Restauration ueberschreiben
        // `block` mit NONE - das Bewaffnungstor der Liveness las damit
        // "Normalpfad offen", waehrend der modellbasierte Bedarf GUARD/TAIL-
        // gedeckelt war. Gemessen an zwei Fruehstuecken je ein verlorener
        // Bewaffnungszyklus (kleinster Fundament-Lift, preFoundationBlock
        // GUARD_FLOOR, Denial NORMAL_PATH_OPEN bei erfuelltem Streak).
        // ZYKLUSLOKAL, nicht persistiert; `preFoundationBlock` bleibt als
        // eigene Messgroesse unveraendert (er misst VOR dem Fundament-Lift
        // und deckt Phase-A-Maskierungen nicht).
        val underlyingNormalBlock = vetted.block
        // KONSOLIDIERUNG (Toni): die Direktdosis-Familie (Sofortanteil, Prime, Aufschub-Freigabe, Ruhe) ist entfallen -
        // "sollte dennoch eine Direktdosis noetig sein, mache ich das manuell". Konsolidierung 2.0: Phase B des
        // Mahlzeitenfundaments ist ebenfalls entfallen - vor dem Konto steht unveraendert die Normalentscheidung.
        val liftedPrime = vetted
        val liftedVorKonto = liftedPrime
        // Der Stand VOR dem (entfallenen) Fundament bleibt als Messgroesse im Trail. DOSIERNEUTRAL.
        val preFoundationSmbU = liftedPrime.smbU
        val preFoundationBlock = liftedPrime.block
        val preFoundationBindingLimit = liftedPrime.bindingLimit
        // Konsolidierung 2.0: die v1-Guard-Ausnahme des Erwartungsanteils (Boden `ekBodenU`, eigener Lift, eigene
        // Endpruefung) ist entfallen. Konten ohne fruehe Versorgung bucht der Runner ohne Budget - dort war der Boden
        // immer 0; nur ein aus einem aelteren Ledger geladenes Konto mit Budget verliert sie (weniger Insulin).
        // ---- E-034 v2: DIE FRUEHE VERSORGUNG -------------------------------
        //
        // An der Stelle von Phase B (die im Kontozyklus aus ist). Der Boden:
        // was der Normalpfad MIT Guard vom gemessenen Anteil
        // freigab, plus der lieferbare Erwartungsanteil dieses Zyklus
        // (Anfangsportion bzw. weitere Portion, s. ExpectationAccount).
        // Welche Urteile die Portion heben darf, sagen G1/G2 (Anfang) bzw.
        // G3/G4 (weitere); JEDE Menge laeuft danach durch die Endpruefung der
        // fruehen Versorgung - G3/G4 heben nur, weil dort MIT der
        // angekuendigten Mahlzeit geprueft wird.
        val fruehZyklus = ekZyklus?.takeIf { it.eval.early != null && it.fruehSchalter != null && liftedVorKonto.grant == null }
        val fruehAnfang = fruehZyklus?.eval?.early?.initial == true
        val fruehGemessenFreiU = fruehZyklus?.let { kotlin.math.min(vetted.smbU, ExpectationAccount.measuredShareU(it.eval)) } ?: 0.0
        val fruehAnteilU = fruehZyklus?.let { ExpectationAccount.expectationShareU(it.eval) } ?: 0.0
        // TONI 22.10.: steigt die Mahlzeit, prueft der Schwanz die weitere Portion nicht - wie bei der Anfangsportion,
        // mit demselben Schalter G2. TONI 25.10.: den Guard prueft sie wieder, und zwar MIT der angekuendigten Mahlzeit
        // (wie G3, mit G1 auch bei G3 aus) - Geraetebefund: steigende Portionen kamen, obwohl der Guard mit Mahlzeit
        // die Unterschreitung schon sah. Ist G1 bzw. G2 aus, gilt fuer diesen Teil G3/G4 wie sonst.
        val fruehSteigt = !fruehAnfang && fruehZyklus?.mahlzeitSteigt == true
        // MAHLZEIT-EINGABE (Toni 25.11.2026): die Anfangsportion eines Kontos AUS EINER EINGABE wird nicht pauschal an
        // Guard und Spaetwirkung vorbei gehoben, sondern gegen den angekuendigten Verlauf dieser Mahlzeit gerechnet -
        // dieselbe Pruefung wie bei den weiteren Portionen (G3/G4), nur mit der ganzen gebuchten Hoehe statt des
        // bestaetigten Teils (auf der unbestaetigten Erwartung darf weiter allein die Anfangsportion bauen). So zaehlen
        // vorhandenes Insulin, die neue Menge und der Kanal je einmal, ueber Guard UND Spaetwirkung. Ohne Eingabe wie
        // bisher.
        val fruehAnfangNachVerlauf = fruehAnfang && fruehZyklus?.state?.byInput == true
        val fruehHebung = fruehZyklus?.fruehSchalter?.takeIf { fruehAnteilU > 0.0 }?.let { g ->
            if (fruehAnfang) app.aaps.fuse.core.controller.AuthorizedLift.EarlyLift(guardLift = g.initialLiftsGuard, tailLift = g.initialLiftsTail)
            else app.aaps.fuse.core.controller.AuthorizedLift.EarlyLift(
                guardLift = g.guardWithExpectation || (fruehSteigt && g.initialLiftsGuard),
                tailLift = g.tailWithExpectation || (fruehSteigt && g.initialLiftsTail),
            )
        }
        // Was die Portion nicht prueft: Guard bzw. Schwanz bei der Anfangsportion mit G1/G2 - bei der steigenden
        // weiteren Portion nur den Schwanz (G2). Die Anfangsportion aus einer Eingabe prueft beide, mit dem Verlauf.
        val fruehOhneGuard = fruehAnfang && !fruehAnfangNachVerlauf && fruehZyklus?.fruehSchalter?.initialLiftsGuard == true
        val fruehOhneSchwanz = ((fruehAnfang && !fruehAnfangNachVerlauf) || fruehSteigt) &&
            fruehZyklus?.fruehSchalter?.initialLiftsTail == true
        val fruehBodenU = if (fruehHebung != null) fruehGemessenFreiU + fruehAnteilU else 0.0
        // A: traegt der Normalbedarf schon mindestens diesen Boden, bleibt es seine Menge. Eine Anhebung gaebe es
        // nicht, aber ihr Grant buchte die Normalmenge gegen das Budget.
        val fruehNormalTraegt = liftedVorKonto.normalDemandInAccountWindow &&
            liftedVorKonto.smbU + EK_TICK_EPS >= fruehBodenU
        // G3/G4: Bahn und Schwanzkante MIT der angekuendigten Mahlzeit - nur
        // fuer weitere Portionen und nur, wenn der jeweilige Schalter gilt.
        // Angerechnet wird nur die BESTAETIGTE Erwartung (vor +20 min nichts,
        // danach beobachtet/erwartet, hoechstens die Kurve): die
        // Skalierbarkeit gibt Guard und Schwanz nichts frei, und auf die
        // unbestaetigte Erwartung darf nur die Anfangsportion bauen.
        val fruehKurve = fruehZyklus?.takeIf { fruehHebung != null && (!fruehAnfang || fruehAnfangNachVerlauf) }?.state?.curve()
        val fruehAlterAmAnkerMin = fruehZyklus?.let { (prediction.predictionAnchorTs - it.state.authId) / 60_000.0 } ?: 0.0
        // Die Anfangsportion aus einer Eingabe rechnet den angekuendigten Verlauf in der gebuchten Hoehe an (noch ist
        // nichts bestaetigt); jede weitere Portion den bestaetigten Teil ([ExpectationAccount.EarlyEvaluation.guardScale]).
        val fruehSkala = if (fruehAnfangNachVerlauf) fruehZyklus?.state?.phi0?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        else fruehZyklus?.eval?.early?.guardScale ?: 0.0
        val fruehIsf = fruehZyklus?.state?.isfAtMarkerMgdlPerU?.takeIf { it.isFinite() && it > 0.0 } ?: state.isfMgdlPerU
        val fruehHorizontMin = fruehZyklus?.state?.horizonMin ?: ExpectationAccount.MAX_HORIZON_MIN
        // SCHRITT 2 (Toni): laeuft die Mahlzeit, rechnen Guard und Schwanz jenseits des Kurvenendes dieselbe beobachtete
        // Fortsetzung an wie der Kontobedarf - sonst fordert das Konto Insulin, das die Pruefungen nie durchlassen
        // (Geraetebefund: zweite Welle einer Mahlzeit, Schwanz mit Erwartung negativ, waehrend die Mahlzeit sichtbar lief).
        // Nur bei laufender Mahlzeit (also nie nach einem Tief dieser Mahlzeit) und erst bestaetigt (s. Kern).
        // KANDIDAT W (Pruefstand): in der Wendephase auch unter der Schwelle - dieselbe Fortsetzung wie im Bedarf.
        val fruehFortsetzung = fruehZyklus?.takeIf { it.mahlzeitLaeuft }
            ?.let { ekFortsetzung(signal.rSigned, fruehIsf, cfg, ohneSchwelle = it.wende?.active == true) }
        val predictionMitErwartung = if (fruehKurve == null || fruehHebung?.guardLift != true) null
        else app.aaps.fuse.core.controller.EarlySupply.withExpectation(
            prediction, fruehAlterAmAnkerMin, fruehKurve, fruehHorizontMin, fruehSkala, fruehIsf, fruehFortsetzung,
        )
        val restraintMitErwartung = if (predictionMitErwartung == null) null
        else restraint?.let {
            app.aaps.fuse.core.controller.EarlySupply.withExpectation(
                it, fruehAlterAmAnkerMin, fruehKurve!!, fruehHorizontMin, fruehSkala, fruehIsf, fruehFortsetzung,
            )
        }
        val tailBaseMitErwartung = if (fruehKurve == null || fruehHebung?.tailLift != true) null
        else tailBase.copy(
            lowerBgAtH = app.aaps.fuse.core.controller.EarlySupply.tailLowerWithExpectation(
                tailBase.lowerBgAtH, prediction, fruehAlterAmAnkerMin, fruehKurve, fruehHorizontMin, fruehSkala, fruehIsf,
                fruehFortsetzung,
            ),
        )
        val tailMitErwartung = if (tail == null) null else tailBaseMitErwartung?.let { TailLiability.evaluate(it) }
        // NUR FUER GRAPH UND TRAIL (dosierneutral): die Untergrenze MIT der angekuendigten Mahlzeit in JEDEM Zyklus der
        // weiteren Portionen - auch in der Pause. Dieselbe Rechnung wie die Pruefung G3 oben; sonst saehe man sie nur,
        // wenn gerade eine Portion geprueft wurde.
        val fruehMitMahlzeitZ = ekZyklus?.takeIf { z -> z.eval.early?.initial == false && !z.eval.expired }
        val zKurve = fruehMitMahlzeitZ?.state?.curve()
        val zIsf = fruehMitMahlzeitZ?.state?.isfAtMarkerMgdlPerU?.takeIf { it.isFinite() && it > 0.0 } ?: state.isfMgdlPerU
        val zAlterMin = fruehMitMahlzeitZ?.let { (prediction.predictionAnchorTs - it.state.authId) / 60_000.0 } ?: 0.0
        val zSkala = fruehMitMahlzeitZ?.eval?.early?.guardScale ?: 0.0
        val zFortsetzung = fruehMitMahlzeitZ?.takeIf { it.mahlzeitLaeuft }
            ?.let { ekFortsetzung(signal.rSigned, zIsf, cfg, ohneSchwelle = it.wende?.active == true) }
        val fruehUntenMitMahlzeitMgdl: Double? = if (fruehMitMahlzeitZ == null || zKurve == null) null
        else app.aaps.fuse.core.controller.EarlySupply.withExpectation(
            prediction, zAlterMin, zKurve, fruehMitMahlzeitZ.state.horizonMin, zSkala, zIsf, zFortsetzung,
        ).minLowerBgPriorFree
        // Toni: die Bremse, die eine laufende Mahlzeit tatsaechlich haelt, ist oft der Schwanz MIT Mahlzeit - er gehoert
        // als eigene Linie in den Graphen. Dieselbe Rechnung wie G4 oben, nur fuer die Anzeige.
        val fruehSchwanzMitMahlzeit: TailLiability.Report? = if (tail == null || fruehMitMahlzeitZ == null || zKurve == null) null
        else TailLiability.evaluate(
            tailBase.copy(
                lowerBgAtH = app.aaps.fuse.core.controller.EarlySupply.tailLowerWithExpectation(
                    tailBase.lowerBgAtH, prediction, zAlterMin, zKurve, fruehMitMahlzeitZ.state.horizonMin, zSkala, zIsf,
                    zFortsetzung,
                ),
            ),
        )
        // Trail: was die beobachtete Fortsetzung am Horizont der Bahn zur erwarteten Mahlzeit beitraegt [mg/dl] - 0 ohne
        // laufende Mahlzeit oder vor der Bestaetigung. Dosierneutral.
        val fruehFortsetzungMgdl: Double? = if (fruehMitMahlzeitZ == null || zKurve == null) null else {
            val bis = prediction.points.lastOrNull()?.offsetMin?.toDouble()
            if (bis == null || zFortsetzung == null) 0.0
            else app.aaps.fuse.core.controller.EarlySupply.expectedRiseMgdl(
                zKurve, fruehMitMahlzeitZ.state.horizonMin, zAlterMin, bis, zSkala, zIsf, zFortsetzung,
            ) - app.aaps.fuse.core.controller.EarlySupply.expectedRiseMgdl(
                zKurve, fruehMitMahlzeitZ.state.horizonMin, zAlterMin, bis, zSkala, zIsf,
            )
        }
        val fruehSchwanzKappeU: Double? = when {
            // G2: die Markerautorisierung hebt den Schwanz der Anfangsportion - und der steigenden weiteren (Toni 22.10.).
            fruehOhneSchwanz -> null
            // G4: die Kappe ist der Spielraum MIT Erwartung - auch fuer die Anfangsportion aus einer Eingabe.
            (!fruehAnfang || fruehAnfangNachVerlauf) && tailMitErwartung != null -> tailMitErwartung.takeIf { it.usable }?.headroomU
            else -> tail?.takeIf { it.usable }?.headroomU
        }
        val lifted = when {
            fruehHebung != null && fruehBodenU > 0.0 && !fruehNormalTraegt -> app.aaps.fuse.core.controller.AuthorizedLift.lift(
                base = liftedVorKonto,
                source = app.aaps.fuse.core.controller.AuthorizedLift.Source.EXPECTATION,
                floorU = fruehBodenU,
                remainingU = fruehBodenU,
                state = state,
                authorized = true,
                tailHeadroomU = fruehSchwanzKappeU,
                transportCommitmentU = transportModelledU,
                contextExposureLimitU = kontextExposureLimitU,
                tickEps = EK_TICK_EPS,
                early = fruehHebung,
            )
            else -> liftedVorKonto
        }
        // FIX-PASS 4 Nr. 4 (Codex R4-04, Control-Audit-Invariante): KEINE
        // finale positive Dosis ohne erfolgreiche Wirkungspruefung. Das
        // verallgemeinert Fix 6b: nicht nur die Prime-Anhebung, JEDE finale
        // Menge > 0 muss verifyGuardFloor bestehen - damit ist auch der alte
        // Kernel-Ausfall-fail-open-Pfad (Basis passierte unverifiziert) tot.
        // Transiente Technik-Ausfaelle kosten genau einen 1-min-Zyklus.
        val kernelFinal = kernel()

        // C4b: DIE WIRKUNG DER BESCHLOSSENEN MENGE GEHOERT IN DIESELBE
        // GLEICHUNG WIE DIE HAFTUNG.
        //
        // Der Guard prueft bis liabilityHorizonMin (Default 120 min), das
        // Insulin wirkt bei langer DIA deutlich laenger - die zweite Wirkhaelfte bewertet nur der
        // Schwanz. Der kannte den Kandidaten bisher nicht (`noCandidate`), weil
        // der Aufrufer ihn erst nach der Wahl kennt. Geloest wird das mit ZWEI
        // BEWERTUNGEN DESSELBEN SCHWANZES statt einer zweiten API: oben die
        // Kappe fuer die Suche, hier die finale Pruefung der beschlossenen
        // Menge. Der Kandidat ist damit schlicht ein weiterer Term - die
        // Kopplung bleibt "TailLiability rechnet mit Zahlen".
        //
        // Die Wirkung selbst kommt aus der Kandidatensuche, wo die
        // Integrationsregel ohnehin steht; zwei Rechnungen fuer dieselbe
        // Groesse waeren zwei Wahrheiten.
        val candidateEffectAtHPerU = kernelFinal?.let {
            CandidateSearch.effectPerUAtLiabilityHorizon(prediction, it, built.input.isfSlots, candidateBand)
        }
        // E-034 v2: dieselbe Rechnung mit anderer Basis (Schwanz MIT
        // Erwartung, G4) - eine Formel, zwei Eingaben, keine zweite Wahrheit.
        fun tailAus(basis: TailLiability.Input, u: Double): TailLiability.Report? {
            if (tail == null) return null
            // Ohne berechenbare Wirkung ist die konservative Annahme, dass die
            // ganze Menge bis H auf die Bahn durchschlaegt UND am Horizont noch
            // haftet (Dose ohne Restwirkung) - NICHT, dass sie nichts tut.
            val drop = if (u <= 0.0) 0.0 else candidateEffectAtHPerU?.times(u) ?: (u * basis.isfTailMgdlPerU)
            return TailLiability.evaluate(
                basis.copy(
                    lowerBgAtH = basis.lowerBgAtH - drop,
                    candidate = TailLiability.Dose(
                        amountU = u,
                        residualAtHU = if (u > 0.0) kernelFinal?.iobAt(liabilityHorizonTs, u) else 0.0,
                    ),
                )
            )
        }
        // HCL Stufe 2: mit Anrechnung traegt der Schwanz MIT der bestaetigten Mahlzeit - Endpruefung und Bericht.
        fun tailWith(u: Double): TailLiability.Report? = tailAus(hclBahnen?.tailBase ?: tailBase, u)

        // C1/C2: DASSELBE Zeugnis wie in der Suche - beide Bahnen, prior-frei.
        // Das ist der Riegel, an dem KEINE positive Menge vorbeikommt: auch der
        // Ratio-Pfad bei Kernel-Ausfall und die Sofort-Freigabe laufen hier
        // durch. Ein optimistischerer Baseline-Guard weiter oben kann deshalb
        // keine Dosis mehr autorisieren, die hier durchfaellt.
        // C4: und er endet nicht am Haftungshorizont - was danach noch wirkt,
        // muss der Schwanz MIT dieser Menge tragen.
        fun finalVeto(u: Double): String? {
            if (kernelFinal == null) return CandidateSearch.Reject.MODEL_HORIZON_TOO_SHORT.name
            // KEIN SONDERZWEIG MEHR FUER DEN MARKER (11.08.). Der Riegel
            // prueft jede Menge, auch die autorisierte - geschuetzt wird
            // sie erst danach, durch den BODEN unten. Der Unterschied ist
            // nicht kosmetisch: der frueher hier stehende Sonderzweig hob
            // den Riegel fuer die GANZE Menge auf, also auch fuer den
            // Teil, der ueber die Autorisierung hinausgeht (Rest-Zaehler).
            // Autorisiert ist aber nur, was der Marker finanziert hat.
            // HCL Stufe 2: mit Anrechnung DIESELBE Pruefung auf den Bahnen MIT der bestaetigten Mahlzeit.
            CandidateSearch.verifyGuardFloor(
                hclBahnen?.prediction ?: prediction, kernelFinal, built.input.isfSlots, candidateBand, u,
                restraint = if (hclBahnen != null) hclBahnen.restraint else restraint,
            )?.let { return it.name }
            tailWith(u)?.takeIf { it.usable && it.headroomU < -TAIL_VETO_EPS_U }?.let { return TAIL_VETO }
            return null
        }
        // HCL Stufe 2: DIESELBE Endpruefung OHNE Anrechnung - nur fuer den Trail: welcher Teil der Endmenge allein
        // durch die Mahlzeitanrechnung frei wurde. Dazu gehoeren die beiden Sperren des Reglers vor jeder Menge.
        fun vetoOhneHcl(u: Double): String? {
            val k = kernelFinal ?: return CandidateSearch.Reject.MODEL_HORIZON_TOO_SHORT.name
            if (minSafetyLowerOf(prediction, restraint) < cfg.guardFloorMgdl) return CandidateSearch.Reject.GUARD_FLOOR.name
            if (tail != null && tail.usable && tail.headroomU <= 0.0) return TAIL_VETO
            CandidateSearch.verifyGuardFloor(prediction, k, built.input.isfSlots, candidateBand, u, restraint = restraint)
                ?.let { return it.name }
            tailAus(tailBase, u)?.takeIf { it.usable && it.headroomU < -TAIL_VETO_EPS_U }?.let { return TAIL_VETO }
            return null
        }
        // REST-ZAEHLER (Toni 09.08.): was die Pumpenschritt-Rasterung verwirft,
        // wird aufgeschoben statt vernichtet - sonst faellt jede Absicht unter
        // 0,05 U dauerhaft aus (insulinReq 0,24 x Ratio 0,15 = 0,036 U), und
        // FUSE hat keine positive TBR, die den Rest wie bei autoISF traegt.
        // Freigegeben wird immer nur EIN ganzer Schritt, und der geht unten
        // durch dieselbe Wirkungspruefung wie jede andere Menge.
        // (1) NUR RATIO-RESTE (Tonis Vertrag 09.08.): ein Rest, der aus einer
        // SICHERHEITSgrenze stammt (iobTH, maxIOB, Schwanz, Onset-Huelle,
        // Freigabebudget), ist kein aufgeschobener Bedarf, sondern eine
        // Absage - der darf nie gesammelt werden. Aufgeschoben wird
        // ausschliesslich, was die Ratio-Teilung selbst abgeschnitten hat.
        val ratioIsBinding = lifted.bindingLimit == "smbRatio"
        // (2) DER SCHRITT MUSS IN JEDE GRENZE PASSEN: `raw` lag unter dem
        // Pumpenschritt, also koennen andere Kappen zwischen `raw` und dem
        // Schritt liegen. Ein voller Schritt wird nur freigegeben, wenn ALLE
        // Mengengrenzen ihn tragen - sonst waere der Zaehler ein Weg an
        // Sicherheitskappen vorbei.
        val otherCapsU = minOf(
            cfg.maxSmbU,
            // B2: auch der Kontext-Cap traegt die Endsumme - sonst waere der
            // Rest-Zaehler ein Weg an der neuen Bedarfsgrenze vorbei. (Bindet
            // der Cap selbst, ist ratioIsBinding ohnehin false und der
            // Uebertrag wird verworfen - dieselbe Klasse wie maxSmb.)
            kontextDemandRatioCap?.let { (lifted.insulinReqU ?: 0.0) * it } ?: Double.MAX_VALUE,
            exposure.iobThHeadroomU,
            exposure.maxIobHeadroomU,
            // HCL Stufe 2: der Spielraum des Schwanzes MIT der bestaetigten Mahlzeit, wenn sie angerechnet wird.
            (if (hclBahnen != null) hclBahnen.tail else tail)?.takeIf { it.usable }?.headroomU ?: Double.MAX_VALUE,
            if (onset.active) onset.remainingU else Double.MAX_VALUE,
            // Die gemeinsame Bilanz der Rechner-Mahlzeit traegt auch die Endsumme mit dem Teilschritt.
            bilanz?.smbGrenzeU ?: Double.MAX_VALUE,
        )
        // SUB-01 (P0, Codex Fix-Pass-5-Closure): die Kappen muessen die
        // ENDSUMME tragen, nicht den Zusatzschritt allein. Vorher galt
        // "ein Schritt passt" - danach wurde aber lifted.smbU + Schritt
        // ausgegeben: bei Basis 0,05, Kappe 0,06 und Schritt 0,05 waren das
        // 0,10 U gegen eine 0,06er Kappe. finalVeto prueft nur die Bahn,
        // nicht die Mengenkappen - der Riegel muss hier sitzen.
        val subStepDiscard = ledgerView.hold || reboundWindow || !ratioIsBinding ||
            !otherCapsU.isFinite() || lifted.smbU + bolusStep > otherCapsU + 1e-12 ||
            (lifted.block != FuseController.Block.NONE && lifted.block != FuseController.Block.BELOW_PUMP_INCREMENT) ||
            (signal.ukfRatePerMin.isFinite() && signal.ukfRatePerMin < 0.0) ||
            !signal.ukfRatePerMin.isFinite() ||
            // `null` = nicht gerechnet (Frueh-Ausstieg, P1-4). Es wird wie 0
            // behandelt, also VERWORFEN - verhaltensgleich zum Zustand vor der
            // Nullbarkeit, und die konservative Richtung: ohne gerechneten
            // Bedarf gibt es keinen Grund, einen Rest weiterzutragen. Der Fall
            // ist ohnehin fast immer schon durch die Blockpruefung oben
            // erfasst; die Zeile bleibt als eigenstaendiger Riegel stehen.
            (lifted.insulinReqU ?: 0.0) <= 0.0
        // SUB-02 Rest (Codex Re-Review 603a15a): der Uebertrag braucht eine
        // HERKUNFT. Er ist eine Zusage, die unter BESTIMMTEN Bedingungen
        // entstanden ist - Ziel, Profil-ISF, Pumpenschritt, Mahlzeitenfenster,
        // Ratio. Aendert sich eine davon, war die Zusage fuer eine andere Lage
        // gedacht und darf die neue nicht mitfinanzieren. Ein Profilwechsel
        // mitten in der Nacht ist genau der Fall, in dem ein stehengebliebener
        // Rest still zu einem zusaetzlichen Schritt wird.
        val subStepContext = SubStepAccumulator.context(
            targetMgdl = state.targetMgdl,
            isfMgdlPerU = state.isfMgdlPerU,
            pumpIncrementU = bolusStep,
            smbRatio = cfg.smbRatio,
            smbRatioRise = cfg.smbRatioRise,
            maxSmbU = cfg.maxSmbU,
            // Im Rueckfall ohne Konto wie ohne Marker.
            mealWindow = dosierMealMarkerActive,
            maxIobU = state.maxIobU,
            iobThU = state.iobThU,
            markerTs = dosierMarkerTs,
            profileName = runCatching { lies { profileFunction.getProfileName() } }.getOrDefault("?"),
        )
        if (subStepCarryContext != null && subStepCarryContext != subStepContext) subStepCarryU = 0.0
        subStepCarryContext = subStepContext

        val subStep = SubStepAccumulator.step(
            carriedU = subStepCarryU,
            desiredU = lifted.desiredBeforeStepU,
            steppedU = lifted.smbU,
            pumpIncrementU = bolusStep,
            discard = subStepDiscard,
        )
        subStepCarryU = subStep.carryU
        val withCarry = if (subStep.releaseU <= 0.0) lifted else lifted.copy(
            smbU = lifted.smbU + subStep.releaseU,
            block = FuseController.Block.NONE,
            bindingLimit = lifted.bindingLimit + "|subStep",
            // S0: der Rest-Zaehler HEBT die Menge ueber die Kappe, die sie
            // gerastert hat - eine mitgefuehrte Kappenliste behauptete hier
            // eine Grenze, die gerade ueberschritten wurde.
            caps = emptyList(),
            capsStage = FuseController.STAGE_SUBSTEP,
        )

        val verifiedLift = if (withCarry.smbU <= 0.0) withCarry else {
            when {
                finalVeto(withCarry.smbU) == null -> withCarry
                // Anhebung fiel durch: zurueck auf die kleinere Basis, aber
                // nur, wenn AUCH sie das Zeugnis besteht.
                withCarry.smbU > vetted.smbU + 1e-9 && vetted.smbU > 0.0 && finalVeto(vetted.smbU) == null ->
                    vetted.copy(bindingLimit = vetted.bindingLimit + "|primeVeto:${finalVeto(withCarry.smbU)}")
                else -> {
                    // Die Wirkungspruefung hat die Menge verworfen - damit ist
                    // auch der aufgeschobene Rest nicht mehr gewollt (Tonis
                    // Vertrag: bei Nichtlieferung KEINE automatische Gutschrift).
                    subStepCarryU = 0.0
                    val grund = finalVeto(withCarry.smbU)
                    // KUERZEN STATT VERWERFEN: besteht ein kleinerer
                    // Pumpenschritt DIESELBE Pruefung, geht er hinaus statt null.
                    // Der Rest ist eine Absage aus einer Sicherheitsgrenze und
                    // wird nicht gesammelt (s. Rest-Zaehler oben).
                    val gekuerzt = groessteBestehendeMenge(withCarry.smbU, bolusStep) { finalVeto(it) == null }
                    if (gekuerzt > 0.0) withCarry.copy(
                        smbU = gekuerzt,
                        bindingLimit = withCarry.bindingLimit + "|finalShortened:$grund",
                    ) else withCarry.copy(
                        smbU = 0.0,
                        block = FuseController.Block.CANDIDATE,
                        bindingLimit = "finalVerify:$grund",
                        // E-034: derselbe Grund typisiert (Schwanz-Veto: kein
                        // Such-Grund, bleibt null = hart).
                        candidateReason = CandidateSearch.Reject.entries.firstOrNull { it.name == grund },
                    )
                }
            }
        }
        // Konsolidierung 2.0: die Endpruefung der v1-Guard-Ausnahme (`ekEndpruefung`) ist mit ihr entfallen.
        // E-034 v2: DIE ENDPRUEFUNG DER FRUEHEN VERSORGUNG - jede Menge, jede
        // Portion. Technische Integritaet immer. Guard: bei der Anfangsportion
        // mit G1 durch die Markerautorisierung gehoben, bei weiteren Portionen
        // mit G3 MIT Erwartung geprueft, sonst unveraendert. Schwanz dasselbe
        // mit G2/G4. Steigt die Mahlzeit, entfaellt fuer die weitere Portion
        // mit G2 der Schwanz (Toni 22.10.); den Guard prueft sie MIT Erwartung
        // (Toni 25.10.). Wiederhergestellt wird hoechstens der groesste
        // Pumpenschritt, der alles traegt.
        fun fruehEndpruefung(u: Double): String? {
            val k = kernelFinal ?: return CandidateSearch.Reject.MODEL_HORIZON_TOO_SHORT.name
            val h = fruehHebung ?: return null
            CandidateSearch.verifyTechnicalIntegrity(
                prediction, k, built.input.isfSlots, candidateBand, u, restraint = restraint,
            )?.let { return it.name }
            if (!fruehOhneGuard) {
                val mitErwartung = (!fruehAnfang || fruehAnfangNachVerlauf) && h.guardLift && predictionMitErwartung != null
                CandidateSearch.verifyGuardFloor(
                    if (mitErwartung) predictionMitErwartung!! else prediction, k, built.input.isfSlots, candidateBand, u,
                    restraint = if (mitErwartung) restraintMitErwartung else restraint,
                )?.let { return it.name }
            }
            if (!fruehOhneSchwanz) {
                val bericht = if ((!fruehAnfang || fruehAnfangNachVerlauf) && h.tailLift && tailBaseMitErwartung != null) tailAus(tailBaseMitErwartung, u)
                else tailWith(u)
                bericht?.takeIf { it.usable && it.headroomU < -TAIL_VETO_EPS_U }?.let { return TAIL_VETO }
            }
            return null
        }
        val fruehGilt = fruehHebung != null && fruehBodenU > 0.0 && !fruehNormalTraegt
        // Ein Erwartungs-Grant entsteht nur noch aus der fruehen Versorgung (genau dann gilt `fruehGilt`).
        fun kontoEndpruefung(u: Double): String? = fruehEndpruefung(u)
        val fruehEndgrund = lifted.grant?.takeIf { fruehGilt && it.source == app.aaps.fuse.core.controller.AuthorizedLift.Source.EXPECTATION }
            ?.let { fruehEndpruefung(it.amountU) }
        val bodenGrant = lifted.grant?.let { g ->
            if (g.source != app.aaps.fuse.core.controller.AuthorizedLift.Source.EXPECTATION || kontoEndpruefung(g.amountU) == null) g
            else app.aaps.fuse.core.controller.AuthorizedLift.AuthorizedGrant.of(
                groessteBestehendeMenge(g.amountU, bolusStep) { kontoEndpruefung(it) == null }, g.source,
            )
        }
        // DER BODEN DER MANUELLEN AUTORISIERUNG (Tonis Vertrag 11.08.).
        //
        // Modellbasierte Vetos duerfen den markerfinanzierten Anteil senken,
        // aber nicht unter ihn fallen. Als BODEN und nicht als weitere
        // uebersprungene Pruefung, und das aus einem gemessenen Grund: bei
        // uebersprungenen Pruefungen musste jede einzelne Stelle die
        // Ausnahme kennen - vier Tore waren so geoeffnet und ein fuenftes
        // nullte die Menge trotzdem. Ein Boden am Ende der Modellkette
        // kennt keine Stelle, die ihn vergessen koennte.
        //
        // WARUM ER NICHTS ERFINDEN KANN: `lifted.smbU` IST
        // `markerAuthorizedU` (beide sind `stepped` aus AuthorizedLift),
        // und diese Menge hat maxSmb, iobTH, maxIOB, Onset- und
        // Prime-Huelle sowie die Pumpenschritt-Rasterung bereits passiert.
        // Der Boden stellt also nur wieder her, was das Modell genommen hat.
        //
        // WAS ER AUSDRUECKLICH NICHT AUFHEBT: der Ledger-Hold kommt
        // unmittelbar danach, das Pumpen-Gate spaeter, und der Translator
        // laesst ihn nur bei SAFETY_ZERO durch. Ein Transportfehler nullt
        // weiterhin.
        // KEIN BODEN OHNE EINHEITSKERN (Toni 11.08., Randfall 2). Die
        // Rechnung steht als reine Funktion in [MarkerFloor] - der
        // schwer konstruierbare Fall "Basis groesser, danach Veto" ist dort
        // in einer Zeile pruefbar, statt im Runner gejagt zu werden.
        //
        // `finalVeto` gibt bei fehlendem Kern MODEL_HORIZON_TOO_SHORT zurueck,
        // und der Boden haette das ueberstimmt. Ein verworfener Kern ist aber
        // kein Guard-Urteil ueber die Zukunft, sondern ein
        // INTEGRITAETSbefund ueber das Insulinmodell selbst:
        // NON_FINITE_SAMPLE, NON_LINEAR_MODEL, negative Aktivitaet, IOB
        // ausserhalb des gueltigen Bereichs, nicht ausgelaufener
        // Modellschwanz. Der Einstellungstext sagt ausdruecklich, dass
        // unglaubwuerdige Messwerte NICHT ueberstimmt werden - dann muss der
        // Code es auch tun.
        //
        // Der predictorfreie Markerpfad ist etwas anderes und bleibt: dort
        // fehlt die BAHN aus zwei Reichweiten-Gruenden, nicht das Modell.
        val autorisiert = MarkerFloor.apply(
            verified = verifiedLift,
            grant = bodenGrant,
            kernelValid = kernelFinal != null,
        )

        // DIE PROZESSIERTE TBR-SICHT, VOR der Grundregel gelesen: sie braucht
        // die FAKE_EXTENDED-Erkennung, und der Translator unten dieselbe
        // Sicht - ZWEI Lesevorgaenge koennten sich mitten im Zyklus
        // widersprechen.
        val runningTbr = lies { processedTbrEbData.getTempBasalIncludingConvertedExtended(computeTs) }
        val currentTbr = runningTbr?.let {
            TbrPolicy.Current(
                // Prozent-TBR wird HIER absolut gemacht — der Kern sieht nie
                // beides in derselben Zahl.
                absoluteRateUPerH = it.convertedToAbsolute(computeTs, profile),
                remainingMin = it.plannedRemainingMinutes,
                sourceType = if (it.type == app.aaps.core.data.model.TB.Type.FAKE_EXTENDED) TbrPolicy.SourceType.FAKE_EXTENDED
                else TbrPolicy.SourceType.TEMP_BASAL,
                // F01: the percentage in its own field - only the judgement for the publication gate reads it.
                percentOfBasal = if (it.isAbsolute) null else it.rate,
            )
        }

        // ---- SCHRITT B: BASALLUECKEN-LATCH -------------------------------
        // REIN BEOBACHTEND (Vertrag: nie Headroom, kein Auto-Bolus, kein
        // Budget aus rueckwaerts laufendem Basal-IOB - im Dosierpfad liest
        // niemand diese Werte). Genau EINMAL je beobachtetem Druck, und
        // erst HIER, weil die eine TBR-Lesung des Zyklus (oben) gebraucht
        // wird - eine zweite Lesung verbietet die Ein-Sicht-Disziplin.
        if (basalGapLatchPending) {
            basalGapLatchPending = false
            val nullLaeuft = currentTbr != null &&
                TbrPolicy.isZeroRate(currentTbr.absoluteRateUPerH, pumpe.basalStepUPerH)
            // Nullphasen-Alter und ausgelassenes Basal aus der ECHTEN
            // TBR-/Profilhistorie; jede Unsicherheit wird typisiert null
            // (nie eine Schaetzung aus unvollstaendiger Historie).
            val phase = if (nullLaeuft) runCatching {
                val stepMs = 60_000L
                val von = computeTs - 6L * 3_600_000L
                // v4: EINE Lesung fuer den Bereich, Abfrage je Schritt (im Fork eine Map aus
                // ...ForRange mit denselben Schluesseln von..bis, Schritt 1 min). Ueberlappen sich TBRs,
                // nimmt v4 die zuletzt gestartete, der Fork die erste - der Wert ist rein beobachtend
                // (Basalluecken-Latch), keine Dosis haengt daran.
                val bereich = lies { processedTbrEbData.getTempBasalsIncludingConvertedExtended(von, computeTs) }
                val slices = (von until computeTs step stepMs).map { t ->
                    val tb = lies { bereich.at(t) }
                    val p = lies { profileFunction.getProfile(t) }
                    BasalGapRechner.Slice(
                        tsMs = t,
                        tbrAbsUph = if (tb != null && p != null) tb.convertedToAbsolute(t, p) else null,
                        profilUph = p?.getBasal(t),
                    )
                }
                BasalGapRechner.nullphase(slices, pumpe.basalStepUPerH, stepMs)
            }.getOrNull() else null
            episodes.basalGap = app.aaps.fuse.plugin.ledger.EpisodeBudgets.BasalGapLatch(
                pinnedFor = markerTs,
                preMarkerBasalIobU = iobTotal.basaliob,
                zeroTbrActive = nullLaeuft,
                zeroTbrAgeMin = phase?.ageMin,
                scheduledBasalUph = profile.getBasal(computeTs),
                omittedBasalU = phase?.omittedU,
            )
        }

        // DIE BASAL-GRUNDREGEL SITZT SEIT DEM 17.08. IM REGELKERN, nicht mehr
        // hier: [LowThreatGate] entscheidet VOR der Kategorie, ob eine
        // Zero-TBR ueberhaupt zulaessig ist, statt eine gesetzte Null
        // nachtraeglich zu heben. Der frueher hier stehende BasalFloorGuard
        // ist damit ersatzlos entfallen - er hob eine Null, die gar nicht
        // mehr entsteht.

        // HART NACH dem Lift (Audit R95, Fix 3): Ratio-Pfad (Kernel-Ausfall)
        // und Sofort-Freigabe laufen am LEDGER_HOLD-Reject der Suche vorbei -
        // ohne diesen Riegel waere der Hold genau ueber die Pfade umgehbar,
        // die ohne Wirkungspruefung dosieren.
        val held = LedgerHoldGate.apply(autorisiert, ledgerView.hold)
        // C4c: Anzeige, Export und RT-Grund bekommen den FINALEN Schwanzbericht -
        // den mit der Menge, die wirklich hinausgeht. Auch eine beschlossene
        // NULL ist eine Entscheidung und kein fehlender Term; erst damit steht
        // dort 3/3 statt 1/3. Er ersetzt nur den BERICHT, nie die Menge - die
        // hat der Riegel oben bereits entschieden.
        val vorRiegel = tailWith(held.smbU)?.let { held.copy(tail = it) } ?: held
        // ---- DER GEMEINSAME ENDRIEGEL: GEMESSENES ABWAERTSRISIKO --------
        //
        // ER SITZT HIER UND NICHT FRUEHER (Codex 19.08.): nach Prime- und
        // Fundament-Lift, nach `finalVerify` und nach `MarkerFloor`, aber
        // VOR der Publikation. Jeder frueher gesetzte Riegel koennte von
        // einem spaeteren Wiederherstellungspfad umgangen werden - genau so
        // ist der Abendfall entstanden.
        //
        // Damit gelten Hauptpfad, Fallback, Prime, Fundament und der
        // normale SMB-Pfad automatisch gleich; es gibt keine Stelle, an der
        // eine Autorisierung ihn noch aufheben koennte.
        //
        // NUR DIE MENGE, NICHT DIE TBR. Die Basalantwort bleibt
        // ausschliesslich Ergebnis der Nutzenpruefung - "Basal zurueckhalten
        // hilft nicht mehr" und "mehr Bolus ist sicher" sind zwei
        // verschiedene Aussagen, und ihre Vermischung war der Befund.
        //
        // Konsolidierung 2.0: die beiden Ausnahmen des Ruhe-Ausgangs (Sofortanteil-Batch am historischen Latch
        // vorbei, bedarfsbegrenzter Ruhe-Kandidat danach) sind entfallen - die ganze Entscheidung geht ohne Ausnahme
        // durch den Riegel.
        //
        // DIE ANFANGSPORTION AM ENDRIEGEL (Toni: "auch das Druecken des Markers ist meine Entscheidung" - wie ein
        // Pen-Bolus). Die offene Anfangsportion passiert den Abwaertsriegel: den alten (Gefahr vorbei, Hysterese laeuft)
        // wie ein aktuelles Abwaertsrisiko - fuer sie ersetzt das die fruehere Regel "niemals umgehbar". Aufgehalten
        // hat sie das Konto vorher nur bei gemessenem Tief, technischem Grund und Fallen ueber der eingestellten
        // Fallgrenze. Am Riegel bleiben ein gemessenes Tief und ein Signalfehler hart (MEASURED_LOW, OTHER). Hoechstens
        // die Menge der Anfangsportion; der Normalpfad geht wie bisher durch den Riegel.
        //
        // SCHRITT 2 (Toni): solange die Mahlzeit laeuft oder steigt (Toni 22.10.), passiert auch eine WEITERE Portion des
        // Kontos den ALTEN Riegel (Gefahr vorbei, Hysterese laeuft) - hoechstens ihre Menge. Fuer sie bleiben ein
        // aktuelles Abwaertsrisiko, ein gemessenes Tief und ein Signalfehler hart.
        val riegelUrsacheVorher = MeasuredDescentGate.causeOf(descentLatch.blocksPositive, descentLatch.reason)
        val anfangGrantU = bodenGrant
            ?.takeIf { fruehAnfang && it.source == app.aaps.fuse.core.controller.AuthorizedLift.Source.EXPECTATION }
            ?.amountU ?: 0.0
        val anfangAmRiegelVorbei = anfangGrantU > 0.0 && vorRiegel.smbU > 0.0 &&
            (riegelUrsacheVorher == MeasuredDescentGate.Cause.HISTORICAL_LATCH ||
                riegelUrsacheVorher == MeasuredDescentGate.Cause.CURRENT_DESCENT_RISK)
        val folgeGrantU = bodenGrant
            ?.takeIf {
                !fruehAnfang && (fruehZyklus?.mahlzeitLaeuft == true || fruehZyklus?.mahlzeitSteigt == true) &&
                    it.source == app.aaps.fuse.core.controller.AuthorizedLift.Source.EXPECTATION
            }
            ?.amountU ?: 0.0
        val folgeAmRiegelVorbei = !anfangAmRiegelVorbei && folgeGrantU > 0.0 && vorRiegel.smbU > 0.0 &&
            riegelUrsacheVorher == MeasuredDescentGate.Cause.HISTORICAL_LATCH
        val normalNachRiegel = when {
            anfangAmRiegelVorbei -> vorRiegel.copy(smbU = kotlin.math.min(vorRiegel.smbU, anfangGrantU))
            folgeAmRiegelVorbei -> vorRiegel.copy(smbU = kotlin.math.min(vorRiegel.smbU, folgeGrantU))
            else -> MeasuredDescentGate.apply(vorRiegel, descentLatch.blocksPositive)
        }
        // Fuer den Trail: was die Portion des Kontos am Riegel vorbei bekommen hat [U]; 0 = keine Ausnahme.
        val fruehAmRiegelVorbeiU = if (anfangAmRiegelVorbei || folgeAmRiegelVorbei) normalNachRiegel.smbU else 0.0

        // DER SCHWANZBERICHT GILT FUER DIE TATSAECHLICHE ENDMENGE.
        // `vorRiegel` traegt den Bericht zur ungeriegelten Menge; bleibt er
        // stehen, beschriebe er eine Menge, die es nicht gibt.
        val nachDescent =
            if (normalNachRiegel.smbU != vorRiegel.smbU)
                tailWith(normalNachRiegel.smbU)
                    ?.let { normalNachRiegel.copy(tail = it) } ?: normalNachRiegel
            else normalNachRiegel
        // DIE TYPISIERTE RIEGEL-URSACHE - fuer den Trail (`descentGateCause`).
        val riegelUrsache = MeasuredDescentGate.causeOf(
            descentLatch.blocksPositive, descentLatch.reason,
        )
        // HIER sind alle Stationen zugleich bekannt - eine spaetere Rekon-
        // struktion aus Einzelfeldern waere genau die Art Nachrechnung, die
        // schon einmal die falsche Geschichte erzaehlt hat.
        // Konsolidierung 2.0: die Felder des entfallenen Sofortanteils und Ruhe-Ausgangs stehen neutral (0/null) -
        // mit der Einstellung auch `recoveryRequired`; alle uebrigen Stationen rechnen wie bisher.
        upfrontChainThisCycle = UpfrontChain(
            recoveryMode = null,
            calmTreatment = null,
            recoveryStreak = 0,
            recoveryTrackReset = null,
            recoveryRequired = 0,
            recoveryDenial = null,
            currentHazard = null,
            // Nur wenn ueberhaupt ein Fenster anliegt, ist die Aussage
            // ueberhaupt eine - sonst gibt es nichts zu entwaffnen.
            // Konsolidierung 2.0: die Direktdosis-Autorisierung ist entfallen - es gibt nichts mehr, das sie traegt.
            reboundExemptByAuthority = false.takeIf { reboundRaw },
            stabilisation = upfrontStabilitaet.stabilisation.name,
            stabilityVerdict = upfrontStabilitaet.verdict.name,
            stabilityReason = upfrontStabilitaet.reason.name,
            // ALLE VIER AUS DERSELBEN BEWERTUNG DES JUENGSTEN ABSCHNITTS.
            // Hier standen Werte des GROSSEN Fensters: recentSpanMin bekam
            // dessen Spanne, recentNetMgdl den groessten Teilrueckgang statt
            // des Nettos, allowedDropMgdl die Grenze von dessen bindendem
            // Paar. Der Exporttest baute seine Werte von Hand und konnte das
            // nicht sehen (Toni 28.08.).
            recentSpanMin = upfrontStabilitaet.recentSpanMin,
            recentNetMgdl = upfrontStabilitaet.recentNetMgdl,
            recentWorstDropMgdl = upfrontStabilitaet.recentWorstDropMgdl,
            recentWorstDropSpanMin = upfrontStabilitaet.recentWorstDropSpanMin,
            allowedDropMgdl = upfrontStabilitaet.recentAllowedDropMgdl,
            acceptedSustainedFallMgdlPerMin =
                app.aaps.fuse.core.signal.GlucoseStability.Params().acceptedSustainedFallMgdlPerMin,
            stabilityConfirmedCycles = upfrontStabilitaet.confirmedCycles,
            guardDistanceMgdl = lowThreatResult.distanceToFloorMgdl,
            normalNeedBeforeMarkerFloorU = vetted.smbU,
            upfrontOpenU = 0.0,
            calmEligibleU = 0.0,
            calmShiftedU = 0.0,
            calmDemandU = 0.0,
            descentGateCause = riegelUrsache.name,
            calmDeniedByFinalVerify = null,
            grantU = lifted.grant?.amountU ?: 0.0,
            grantSource = lifted.grant?.source?.name,
            beforeMarkerFloorU = verifiedLift.smbU,
            afterMarkerFloorU = autorisiert.smbU,
            markerFloorLiftU = (autorisiert.smbU - verifiedLift.smbU).coerceAtLeast(0.0),
            afterDescentGateU = nachDescent.smbU,
            requestedRtU = nachDescent.smbU,
        )

        // ---- KORREKTURPFAD-RIEGEL (Bauauftrag Toni 25.08., nachgebessert
        //      nach dem Review vom 25.08. abends) -------------------------
        //
        // ZWEI getrennte, Default-AUS-Schutzlinien fuer den REINEN
        // Korrekturkontext - Pflichtfaelle: (1) Korrektur-SMBs
        // auf die Erholung eines Sensor-V (schnelle UKF-Erholung bei noch negativem robustem r);
        // (2) ein SMB in der ersten Minute nach der
        // Nachtband-Kante, direkt nach einer Stunde verriegelter Null.
        //
        // KONTEXT AUS DER AUTORITATIVEN FUNKTION (Review-P0.2): dieselbe
        // ExpectationLedger.classify, die den exportierten
        // ExpectationContext bestimmt - keine zweitgefuehrte
        // Rekonstruktion mehr. Das Ledger-Siegel kennt erst das Plugin
        // nach der Publikation; wie bei der Liveness-Kette deckt der
        // LEDGER_HOLD-Zustand dessen Ausfall (hold geht unten in die
        // Lage-Gesundheit ein), deshalb hier ledgerSealed = true.
        // NUR die SMB-Menge OHNE Marker-Grant wird genullt; TBR und alle
        // markerfinanzierten Anteile bleiben. Kein Carry. Der Zero-Latch
        // bleibt als zweite Schutzlinie unveraendert.
        // Im Rueckfall ohne Konto wie ohne Marker: ohne Marker und ohne Evidenzepisode.
        val kontextLage = ExpectationLedger.classify(
            ExpectationLedger.situationOf(
                mealMarkerActive = dosierMealMarkerActive,
                evidenceEpisodeId = if (kontoRueckfall) 0L else episodes.evidenceEpisodeId,
                evidencePhase = dosierEvidenz?.phase,
                onsetActive = onset.active,
                mealWindow = mealWindow,
                // Die Klassifikation sieht im Rueckfall das Rebound-Fenster wie ohne Marker: sonst machte die
                // Entwaffnung aus der Rebound-Lage einen Korrekturkontext mit Reversal-Riegel - mehr Bremse als ohne
                // Marker.
                reboundWindow = if (kontoRueckfall) reboundRaw else reboundWindow,
                signalHealthy = step.health == Health.READY,
                ledgerSealed = true,
            ),
        )
        // DIE SCHUTZFREIGABE (Tonis Nachforderung 25.08. abends) haengt an
        // ZWEI autoritativen Achsen, beide aus derselben Klassifikation -
        // hier wird NICHTS neu abgeleitet und NICHTS aus dem Grundtext
        // erschlossen:
        //
        //   Kontext CORRECTION            -> Schutz erlaubt
        //   Kontext MEAL, Basis KINEMATIC -> Schutz erlaubt (nur Verdacht:
        //                                    r/UKF ueber der Rampenkante,
        //                                    genau die V-Erholung)
        //   Basis MARKER_/EVIDENCE_CONF.  -> NIE (belegte Mahlzeit)
        //   Kontext EXCLUDED              -> NIE (keine auswertbare Lage)
        //
        // Der Unterschied zur Vorfassung ist der Vorfallskern: sie nahm
        // JEDES `MEAL` heraus und konnte den Pflichtfall deshalb konstruktiv
        // nicht verhindern. Die Basis wird SELBSTAENDIG bestimmt, damit
        // eine Evidenzepisode nicht hinter ONSET_ACTIVE/MEAL_WINDOW_OPEN
        // verschwindet (Maskierungsfall).
        val korrekturKontext = when {
            kontextLage.context == ExpectationLedger.ExpectationContext.EXCLUDED -> false
            kontextLage.mealBasis == ExpectationLedger.MealBasis.MARKER_CONFIRMED -> false
            kontextLage.mealBasis == ExpectationLedger.MealBasis.EVIDENCE_CONFIRMED -> false
            else -> true
        }
        val (revTrack, reversal) = CorrectionReversalGuard.advance(
            track = episodes.correctionReversal,
            enabled = cfg.reversalGuardEnabled,
            nowTs = signal.sourceTs,
            ukfNow = signal.ukfRatePerMin,
            rNow = signal.rSigned,
            korrekturKontext = korrekturKontext,
            fallThresholdUkf = cfg.reversalFallUkf,
            lookbackMin = cfg.reversalLookbackMin,
            reboundThresholdUkf = cfg.reversalReboundUkf,
            confirmCycles = cfg.reversalConfirmCycles,
        )
        episodes.correctionReversal = revTrack
        // Die NACHT-KANTE ankert im Uebergangszyklus selbst - aber NUR,
        // wenn der letzte Nachtzyklus bezifferten positiven Bedarf
        // AUSSCHLIESSLICH ueber das Nachtband unterdrueckt hat
        // (Review-P1.4): ein ruhiger Morgen traegt keinen pauschalen
        // Nachlauf. Die Zero-Latch-Loesung ankert beim Loesen in der
        // Latch-Stage (einen Zyklus versetzt - konservativ spaeter, nie
        // frueher). Der Merker ist prozesslokal: ein Neustart exakt auf
        // der Kante verliert den Anker - Fehlrichtung "Riegel fehlt".
        val nightJetzt = state.nightWindow
        if (lastNightWindow && !nightJetzt && lastNightSuppressedU > 0.0) {
            episodes.correctionRearm = PositiveCorrectionRearm.anker(
                episodes.correctionRearm, signal.sourceTs, PositiveCorrectionRearm.Source.NIGHT_END,
            )
        }
        lastNightWindow = nightJetzt
        // LAGE-GESUNDHEIT (Review-P0.3): der Aufwaertszaehler des
        // Nachlaufs zaehlt nur in gesunder, widerspruchsfreier Lage -
        // Signal READY, q1 nicht fallend, kein gemessenes Tief, kein
        // Abwaertsrisiko/-riegel, kein Rebound, kein Ledger-Hold. Der
        // q1-Vergleich hat einen EIGENEN Merker: zeroLatchLastQ1 gehoert
        // der Latch-Stage und traegt hier noch den Vorzykluswert.
        val korrQ1NichtFallend = korrLastQ1.isNaN() || signal.q1 >= korrLastQ1 - 0.01
        korrLastQ1 = signal.q1
        val korrLageGesund = step.health == Health.READY &&
            korrQ1NichtFallend &&
            !measuredLow &&
            !descentRisk.active &&
            !descentLatch.blocksPositive &&
            !reboundRaw &&
            !ledgerView.hold
        val (reTrack, rearm) = PositiveCorrectionRearm.advance(
            track = episodes.correctionRearm,
            enabled = cfg.correctionRearmEnabled,
            nowTs = signal.sourceTs,
            ukfNow = signal.ukfRatePerMin,
            korrekturKontext = korrekturKontext,
            holdMin = cfg.rearmHoldMin,
            confirmCycles = cfg.rearmConfirmCycles,
            upThresholdUkf = cfg.rearmUpUkf,
            lageGesund = korrLageGesund,
        )
        episodes.correctionRearm = reTrack
        val korrRiegelGrund = reversal.reason ?: rearm.reason
        val nachRiegel =
            if (korrRiegelGrund != null && nachDescent.smbU > 0.0 && nachDescent.grant == null)
                nachDescent.copy(
                    smbU = 0.0,
                    bindingLimit = nachDescent.bindingLimit + "|" + korrRiegelGrund,
                )
            else nachDescent

        // ---- PUNKT 6: DER MARKER-PRIME-AUFSCHUB (Toni 22.08.) ------------
        //
        // NACH dem 30er-Endriegel, VOR der Publikation - dieselbe Stelle,
        // an der keine Autorisierung mehr etwas heben kann.
        //
        //   ZURUECKHALTEN: ist der gepinnte lange Horizont verletzt
        //   (gemessen fallend, ueberdeckt, Boden nah), geht der
        //   MARKERFINANZIERTE Anteil nicht hinaus. Die reine Korrekturbasis
        //   behaelt den 30er-Riegel und bleibt unangetastet (Vertrag 1).
        //
        // Konsolidierung 2.0: die Buchung in den offenen Aufschub, seine Huelle und die Freigabe nach Erholung sind
        // entfallen - der gekappte Anteil geht nicht mehr spaeter hinaus. Pin, Frist, Horizont und Verfall bleiben,
        // ebenso die Kontopause DESCENT_RISK_MARKER und das Liveness-Tor unter risk60.
        episodes.deferredPrime = DeferredPrime.expireIfDue(episodes.deferredPrime, computeTs)
        // Im Rueckfall ohne Konto wie ohne Marker: der Pin bleibt, sein Schnitt nicht.
        val deferredPinnedActive = cfg.deferredPrimeEnabled &&
            episodes.deferredPrime.pinnedForMarkerTs > 0L &&
            episodes.deferredPrime.pinnedForMarkerTs == dosierMarkerTs
        val risk60 = if (!deferredPinnedActive) null else LowThreatGate.measuredDescentRisk(
            signalHealthy = step.health == Health.READY,
            bgMgdl = signal.q1,
            fallRatePerMin = signal.ukfRatePerMin,
            bolusIobU = (iobTotal.iob - iobTotal.basaliob).takeIf { iobTotal.valid },
            isfMgdlPerU = isf,
            guardFloorMgdl = cfg.guardFloorMgdl,
            horizonMin = episodes.deferredPrime.horizonMin.toDouble(),
        )
        // Die in DIESEM Zyklus gekappte markerfinanzierte Menge (Trail `withheldU`).
        var deferredWithheldU = 0.0
        // Toni (Anfangsportion = bewusstes Risiko wie ein Pen-Bolus): die offene ANFANGSPORTION des Kontos wartet nur bei
        // gemessenem Tief, technischem Grund und Fallen ueber der Fallgrenze - nicht auf ein Abwaertsrisiko, auch nicht auf
        // das lange des Marker-Aufschubs. Pause und Abwaertsriegel liessen sie schon durch; dieser Schnitt am Ende der
        // Kette nahm sie trotzdem weg (Geraetebefund: beim Druck bereit, als expectationDescentRisk gestrichen, solange
        // der Zucker leicht fiel). Weitere Portionen behalten den Schnitt.
        val anfangVorbeiAmAufschub = fruehAnfang &&
            nachRiegel.grant?.source == app.aaps.fuse.core.controller.AuthorizedLift.Source.EXPECTATION
        val nachAufschub = if (deferredPinnedActive && risk60?.active == true && nachRiegel.smbU > 0.0 && !anfangVorbeiAmAufschub) {
            // Der markerfinanzierte Anteil ist alles OBERHALB der reinen
            // Basis - und auch die Basis nur, wenn ihr Guard nicht selbst
            // vom Marker gehoben wurde (dann ist sie nicht "rein").
            val reineBasisU = if (vetted.smbU > 0.0 && !vetted.bindingLimit.contains("markerAuth"))
                kotlin.math.min(vetted.smbU, nachRiegel.smbU) else 0.0
            val markerFinanziertU = kotlin.math.max(0.0, nachRiegel.smbU - reineBasisU)
            if (markerFinanziertU <= 0.0) nachRiegel
            // E-034: der Erwartungsanteil ist keine Huelle. Unter gemessenem
            // Abwaertsrisiko faellt er weg - mit eigenem Grund und Block.
            else if (ekZyklus != null && nachRiegel.grant?.source == app.aaps.fuse.core.controller.AuthorizedLift.Source.EXPECTATION) {
                if (reineBasisU > 0.0) nachRiegel.copy(
                    smbU = reineBasisU,
                    bindingLimit = nachRiegel.bindingLimit + "|expectationDescentRisk",
                ) else nachRiegel.copy(
                    smbU = 0.0,
                    block = FuseController.Block.MEASURED_DESCENT_RISK,
                    bindingLimit = "expectationDescentRisk",
                    unsafeSituation = true,
                )
            } else {
                deferredWithheldU = markerFinanziertU
                if (reineBasisU > 0.0) nachRiegel.copy(
                    smbU = reineBasisU,
                    bindingLimit = nachRiegel.bindingLimit + "|deferredPrime",
                ) else nachRiegel.copy(
                    smbU = 0.0,
                    block = FuseController.Block.MARKER_PRIME_DEFERRED,
                    bindingLimit = "deferredPrime",
                    unsafeSituation = true,
                )
            }
        } else if (anfangVorbeiAmAufschub && deferredPinnedActive && risk60?.active == true && nachRiegel.smbU > 0.0)
            // Trail: die Anfangsportion ging am Schnitt vorbei - sonst saehe man nicht, dass er gegriffen haette.
            nachRiegel.copy(bindingLimit = nachRiegel.bindingLimit + "|initialPastDescentRisk")
        else nachRiegel
        // ---- DER LIVENESS-KANAL (Bauvertrag Toni + Codex 22.08.) ---------
        //
        // NACH dem Aufschub, VOR der Publikation - dieselbe Stelle wie die
        // beiden Endriegel. Der Kanal ist MENGENBASIERT (autoISF-Prinzip):
        // Guard-Unterkante und DIA-Schwanz sind hier weder Veto noch Kappe -
        // deren Fehlzertifikate SIND der gemessene Anlass (durchgehend falsche
        // Unterkanten in den Deadlock-Zyklen, weit unter dem real
        // eingetretenen 120-min-Minimum; die meisten Minuten ueber 180 waren
        // blockierte Minuten mit ERKANNTEM Bedarf). Was stattdessen traegt:
        //
        //   GEMESSENE Riegel absolut: Signal, Sicht, Hold, Rebound, Low,
        //   30er- und Marker-Horizont-Risiko, Latch, fallender UKF - jeder
        //   beendet einen aktiven Lauf und setzt die Re-Arm-Sperre.
        //
        //   MENGE statt Bahn: Kandidat aus der Mittelbahn (die IOB-Wirkung
        //   steckt bereits in der Praediktion - kein zweites "- iob"), durch
        //   effektive Ratio, maxSMB und den STRENGSTEN von drei benannten
        //   Deckeln (globales iobTH, Kanaldeckel, maxIOB) abzueglich capIob
        //   und Transporthaftung (P0-Deckelvertrag).
        //
        //   `max`, NIE Addition: der Kanal ersetzt den Saegezahn, er stapelt
        //   nicht auf ihn. KEIN Carry: was das Raster abschneidet, verfaellt -
        //   kein Nachhol-Burst nach einer Sperrphase.
        //
        // BEWUSST KEIN `finalVeto` fuer die Kanalmenge: der enthaelt den
        // Schwanz-Veto (`tailWith`) und die Guard-Zertifikate - genau die
        // Instanzen, deren Fehlurteil der Kanal beheben soll. Ihre Aufgabe
        // uebernehmen hier die gemessenen Riegel plus der Mengendeckel.
        // Die TECHNISCHE Haelfte der Pruefung bleibt aber Pflicht (Codex
        // 22.08.): ohne gebauten Einheitskern, der das Bewertungsfenster
        // deckt, dosiert auch dieser Kanal nicht (MODEL_UNAVAILABLE) -
        // fachlicher Bypass ja, technischer Blindflug nein.
        var livenessDenial: String? = null
        var livenessExit: String? = null
        var livenessModelReject: String? = null
        var livenessNeedU: Double? = null
        var livenessReleaseMeanMgdl: Double? = null
        var livenessBaseRatio: Double? = null
        var livenessLiveRatio: Double? = null
        var livenessBgMinEffective: Double? = null
        var livenessBgMinSource: String? = null
        var livenessHeadroomU: Double? = null
        var livenessCandidateU = 0.0
        var livenessLiftU = 0.0
        var livenessBinding: String? = null
        var livenessProfil: String? = null
        var livenessProfilGrund: String? = null
        var livenessSelectedRatioCap: Double? = null
        var livenessSelectedIobCapPct: Double? = null
        var livenessProfileIobLimitU: Double? = null
        var livenessStaticCorrectionNeedU: Double? = null
        var livenessCoverageState: String? = null
        var livenessPressureActive: Boolean? = null
        // Konsolidierung 2.0: die Rebound-Evidenz-Ausnahme ist entfallen; ihre Trail-Felder stehen neutral (null).
        var livenessEvidenceInflowMgdl: Double? = null
        var livenessMeasuredStability: String? = null
        var livenessNoLiftReason: String? = null
        // Schattenrechnung VOR den Toren (dosierneutral): Bedarf, Kandidat und
        // Deckelrest auch in Zyklen, die ein Tor vor der Kandidatenrechnung
        // beendet. null = keine Release-Bahn oder Kanal aus.
        var livenessShadowNeedU: Double? = null
        var livenessShadowCandidateU: Double? = null
        var livenessShadowHeadroomU: Double? = null
        // Gleichzeitige Gefahren, UNABHAENGIG von Tor- und Ablehnungsreihenfolge
        // erfasst (Tonis Review 14.09. spaet). null = Kanal aus.
        // Konsolidierung 2.0: Verlustursache, buchungsbedingter Ausgang und
        // Halte-Anhebung sind entfallen; ihre Trail-Felder stehen neutral.
        var livenessConcurrentHazards: List<String>? = null
        // Bahnen des Kanals. null = der Kanal hat in diesem Zyklus keinen
        // Kandidaten gerechnet. Konsolidierung 2.0: ohne H8 ist die wirksame
        // die produktive Bahn.
        var livenessProductionReleaseMeanMgdl: Double? = null
        var livenessEffectiveReleaseMeanMgdl: Double? = null
        var livenessCandidateAfterHeadroomU: Double? = null

        // Marker-Leistungsfrist + zentraler Dosierkontext: seit B2 VOR der
        // State-Konstruktion bestimmt (Kontextgrenze in der Grant-Bildung,
        // Kontext-Ratio-Cap in der Kappenliste des Reglers) - s. oben.
        val livenessNormalSmbU = nachAufschub.smbU
        // TONI 26.10.: "Nur Marker" laesst den Kanal an - ein Konto ohne Budget dosiert selbst nichts, und ohne Kanal
        // reagierte FUSE in diesem Fenster nur ueber den Normalweg (Guard ohne Mahlzeit) und den langsamen Kanal. Er
        // laeuft mit den Deckeln des Mahlzeitkontexts wie in 1.x. Ein Marker des Bolusrechners bleibt aus (dort ist
        // das Insulin schon gegeben), ebenso jedes Konto mit Budget (Mahlzeit, Snack).
        val kanalNurMarker = ekZyklus != null && markerNoPrime && markerHclCalcTs == 0L && ekZyklus.state.a0U <= 1e-9
        val decisionVorEndpruefung: FuseController.Decision = run {
            // E-034: im Mahlzeitkontext des Kontos ist der Kanal aus - Lauf und
            // Streak enden, bestehende Sperren bleiben. Im Korrekturkontext
            // (nach dem Fenster) laeuft er wie bisher. Ausnahme "Nur Marker" (s. oben).
            if (ekZyklus != null && !kanalNurMarker) {
                if (livenessActive) livenessExit = "EXPECTATION_ACCOUNT"
                livenessActive = false
                livenessStreak = 0
                livenessDenial = "EXPECTATION_ACCOUNT"
                return@run nachAufschub
            }
            if (!cfg.livenessChannelEnabled) {
                // AUS heisst aus: Lauf und Streak enden, aber eine bereits
                // gesetzte Sperre bleibt stehen (sie ist eine Zusage). Ein
                // dabei beendeter Lauf traegt sein Exit-Label (Audit 22.08.:
                // sonst endete er unbenannt).
                if (livenessActive) livenessExit = "DISABLED"
                livenessActive = false
                livenessStreak = 0
                livenessDenial = "DISABLED"
                return@run nachAufschub
            }
            // ---- PROFILWAHL (Bauauftrag §2): EIN Kanal, zwei Mengenprofile.
            // MEAL innerhalb der Markerfrist, CORRECTION sonst; EXCLUDED
            // setzt der harte Riegel unten. Alle uebrigen Schutzregeln
            // bleiben gemeinsam.
            // Seit A1 nur noch KONSUM der zentralen Entscheidung - die
            // Namen sind dieselben Woerter wie zuvor (Trail-kompatibel).
            // B2 + P1-Fix, CENTRAL-only: der Profil-Cap IST der
            // Kontext-Cap, und der Kanaldeckel IST die Kontextgrenze -
            // DERSELBE Raum wie die Endpruefung (min mit globalem iobTH und
            // maxIOB zieht headroomU unten, capIob + Transport belegen wie
            // ueberall). Die frueheren Liveness-Prozent-/Ratio-Deckel sind
            // mit dem LEGACY-Pfad entfernt.
            val profilRatioCap = kontextDemandRatioCap
            val kanalDeckelU = kontextExposureLimitU
            val kanalDeckelName =
                if (markerPowerActive) "mealExposureLimit"
                else "correctionExposureLimit"
            // Der Dosierkontext: im Rueckfall ohne Konto CORRECTION wie ohne Marker. Konsolidierung 2.0: ein
            // MEAL-Profil des Kanals gibt es praktisch nicht mehr - im Kontofenster ist der Kanal aus, im Rueckfall
            // laeuft er wie ohne Marker; die MEAL-Teile (Schwelle, Zyklenzahl, Rebound-Evidenz-Ausnahme,
            // Halte-Anhebung, H8) sind entfallen.
            livenessProfil = dosierKontext.profile.name
            livenessProfilGrund = dosierKontext.reason.name
            livenessSelectedRatioCap = profilRatioCap
            // Toni + Codex 22.08.: JEDE Aenderung an den drei
            // Kanal-Stellgroessen waehrend eines Laufs beendet ihn, und der
            // Streak beginnt unter der neuen Regel neu - auch Deckel und
            // Sperrzeit veraendern sonst einen bereits laufenden Kanal.
            // OHNE Sperre: das ist eine Bedienhandlung, kein gemessenes
            // Risiko.
            // Beide KONFIGURIERTEN Schwellen, nie die wirksame: ein
            // regulaerer Tag/Nacht-Wechsel ist KEIN CONFIG_CHANGED (v20).
            // CENTRAL-only: die Stellgroessen des Kanals sind die
            // Profilwerte (Z-Praefix aus der Migrationszeit beibehalten).
            // Konsolidierung 2.0: die MEAL-Teile (Schwelle, Zyklenzahl, Cap,
            // Grenze) stehen nicht mehr in der Kennung - der Kanal liest sie
            // nicht mehr. Die Kennung ist prozesslokal; ein Flash loest kein
            // CONFIG_CHANGED aus.
            val cfgRatioCorr = "Z" + cfg.correctionDemandRatioCap
            val cfgIobCorr = "Z" + cfg.correctionExposureLimitU
            val cfgJetzt = cfg.livenessBgMinDayMgdl.toString() + "|" +
                cfg.livenessBgMinNightMgdl + "|" +
                cfgRatioCorr + "|" + cfgIobCorr + "|" +
                cfg.livenessReArmMin + "|" +
                cfg.livenessBgMinMarkerOnlyMgdl
            // ERST gemerkt, ANGEWENDET erst nach den harten Riegeln (Audit
            // 22.08.): faellt die Aenderung mit einem gemessenen Riegel
            // zusammen, gewinnt der Riegel-Exit MIT Sperre - der sperrfreie
            // CONFIG_CHANGED-Ausgang darf ihn nicht verdraengen.
            val cfgGeaendert = livenessCfgSeen != null && livenessCfgSeen != cfgJetzt
            livenessCfgSeen = cfgJetzt
            // v20: getrennte Tag-/Nachtschwelle. DIESELBE autoritative
            // Nachtrechnung wie beim Totband - aber OHNE dessen Schalter:
            // die Schwelle darf nicht am Totband-Schalter haengen. Rebound
            // und gemessene Riegel bleiben davon unberuehrt.
            val nachtFenster = NightWindow.isNight(
                MidnightTime.secondsFromMidnight(signal.sourceTs, SystemTimeZone.current()), cfg.nightStartMin, cfg.nightEndMin,
            )
            val tagNachtMin = if (nachtFenster) cfg.livenessBgMinNightMgdl else cfg.livenessBgMinDayMgdl
            // Konsolidierung 2.0: die MEAL-Druckschwelle (M1) ist entfallen - es gilt Tag/Nacht. TONI 26.10.: im
            // Fenster von "Nur Marker" die eigene Schwelle, wenn gesetzt (0 = Tag/Nacht, unter 100 zaehlt wie 100).
            // Gemessene Riegel (Tief, Fallen, Rebound, Descent) stehen
            // unveraendert VOR der Druckpruefung.
            val nurMarkerMin = cfg.livenessBgMinMarkerOnlyMgdl.takeIf { kanalNurMarker && it > 0.0 }
                ?.let { kotlin.math.max(FuseDoubleKey.LivenessBgMinDayMgdl.min, it) }
            val bgMinWirksam = nurMarkerMin ?: tagNachtMin
            livenessBgMinEffective = bgMinWirksam
            livenessBgMinSource = when {
                nurMarkerMin != null -> "MARKER_ONLY"
                nachtFenster -> "NIGHT"
                else -> "DAY"
            }
            // ---- SCHATTEN-BEDARF VOR DEN TOREN (Toni 14.09., dosierneutral) --
            // DIESELBEN reinen Funktionen wie die Kandidatenrechnung unten, mit
            // denselben Zyklus-Eingaben - nur ohne Tore, ohne Zustand, ohne
            // Wirkung. Ohne sie steht in genau den gesperrten Zyklen, um die es
            // bei einer Sackgasse geht, "Bedarf unbekannt".
            prediction.points.firstOrNull { it.offsetMin == cfg.releaseHorizonMin }?.meanBg?.let { schattenRelease ->
                val schattenRatio = kotlin.math.min(
                    LivenessChannel.baseRatio(
                        smbRatioCorrection = state.smbRatioCorrection,
                        smbRatioRise = state.smbRatioRise,
                        rSignedMgdlPerMin = state.rSignedMgdlPerMin,
                        riseRampLowRPerMin = state.riseRampLowRPerMin,
                        riseRampHighRPerMin = state.riseRampHighRPerMin,
                    ),
                    profilRatioCap,
                )
                livenessShadowNeedU = kotlin.math.max(0.0, (schattenRelease - target) / isf)
                livenessShadowCandidateU = LivenessChannel.candidateU(
                    releaseMeanMgdl = schattenRelease, targetMgdl = target, isfMgdlPerU = isf,
                    smbRatio = schattenRatio, maxSmbU = cfg.maxSmbU,
                )
                livenessShadowHeadroomU = LivenessChannel.headroomU(
                    globalIobThU = state.iobThU, livenessCapU = kanalDeckelU, maxIobU = state.maxIobU,
                    capIobU = state.capIobU, transportU = transportModelledU,
                ).headroomU
            }
            fun sperren(grund: String): FuseController.Decision {
                livenessExit = grund
                livenessActive = false
                livenessStreak = 0
                // maxOf: eine stehende Sperre ist eine Zusage - sie wird
                // verlaengert, nie verkuerzt (Audit 22.08.).
                episodes.livenessReArmUntilTs = maxOf(
                    episodes.livenessReArmUntilTs,
                    computeTs + cfg.livenessReArmMin * 60_000L,
                )
                return nachAufschub
            }
            // Taktluecke (Audit 22.08.): mehr als drei Minuten ohne Zyklus
            // sind so unbeobachtet wie ein Abbruchzyklus - der Lauf endet,
            // die Bewaffnung wird neu verdient. BEWUSST OHNE Sperre: die
            // Medtrum-Zyklen strecken sich real bis 854 s (Lifecycle-
            // Messung), eine Sperre je Streckung entwertete den Kanal.
            if (livenessLastCycleTs > 0L &&
                computeTs - livenessLastCycleTs > 3 * 60_000L &&
                (livenessActive || livenessStreak > 0)
            ) {
                if (livenessActive) livenessExit = "CONTINUITY_GAP"
                livenessActive = false
                livenessStreak = 0
            }
            livenessLastCycleTs = computeTs
            // Die TECHNISCHE Modellpruefung, TYPISIERT (Codex-P0 22.08.):
            // dieselbe Integritaetskette wie in `finalVeto`
            // (verifyTechnicalIntegrity == verifyGuardFloor OHNE das
            // semantische Urteil, geteilte Implementierung), geprueft an
            // EINER Pumpenstufe. Nur GUARD_FLOOR und Schwanz bleiben im
            // Kanal ueberstimmbar; der Grund steht typisiert im Trail.
            livenessModelReject = if (kernelFinal == null)
                CandidateSearch.Reject.MODEL_HORIZON_TOO_SHORT.name
            else CandidateSearch.verifyTechnicalIntegrity(
                prediction, kernelFinal, built.input.isfSlots, candidateBand, bolusStep,
                restraint = restraint,
            )?.name
            // §5: ein Markerwechsel tauscht die Caps nie STILL in einem
            // laufenden Lauf - Lauf und Streak gehoeren eindeutig zu dem
            // Pin, unter dem sie begannen. Ende OHNE Sperre; die frische
            // Bewaffnung (drei Druckzyklen) ist die Hysterese. Der
            // FristABLAUF wechselt dagegen NAHTLOS auf die engeren
            // Correction-Caps (Profilwahl oben, je Zyklus): sicher, weil
            // die Validierung garantiert, dass CORRECTION nie offener ist -
            // kein Carry, keine weitere MEAL-Haftung, keine Luecke.
            if (livenessRunPinnedFor != episodes.markerPowerPinnedFor) {
                if (livenessActive || livenessStreak > 0) {
                    if (livenessActive) livenessExit = "MARKER_CHANGED"
                    livenessActive = false
                    livenessStreak = 0
                }
                livenessRunPinnedFor = episodes.markerPowerPinnedFor
            }
            // VOR den gemessenen Riegeln, mit Absicht: der Druckzyklus
            // selbst traegt den Evidenz-Rebase-Blip (EXCLUDED_LAGE) - ein
            // Markerdruck waehrend eines Laufs endete sonst als Riegel-Exit
            // MIT 10-min-Sperre, und die Mahlzeit wartete auf den Kanal.
            // Die Riegel selbst bleiben absolut: sie verhindern unten
            // weiterhin Bewaffnung und Hub dieses Zyklus.
            // Die GEMESSENEN Riegel - fuer Lauf UND Bewaffnung. Waehrend
            // eines Laufs beenden sie ihn MIT Sperre; davor verhindern sie
            // die Bewaffnung und setzen den Streak zurueck.
            // Konsolidierung 2.0: die Rebound-Evidenz-Ausnahme (Variante A) ist entfallen - sie setzte eine gueltige
            // MEAL-Vollmacht voraus und wirkte nur noch im Mahlzeitkontext ohne Konto. Am Tor gilt das bestehende
            // Sonderrecht (`reboundOverrideErlaubt`) allein.
            livenessEvidenceInflowMgdl = dosierEvidenz?.inflowMgdl
            livenessMeasuredStability = upfrontStabilitaet.verdict.name
            // Gleichzeitige Gefahren, unabhaengig von Tor- und Ablehnungsreihenfolge erfasst - rein beschreibend.
            // Konsolidierung 2.0: die Verlustursache (eigene Buchung oder Verfall) setzte die entfallene
            // Rebound-Evidenz-Ausnahme voraus und ist mit ihr entfallen.
            val gefahren = app.aaps.fuse.core.controller.EvidenceLossDiagnosis.hazards(
                app.aaps.fuse.core.controller.EvidenceLossDiagnosis.Observation(
                    signalHealthy = step.health == Health.READY,
                    ledgerHold = ledgerView.hold,
                    measuredLow = measuredLow,
                    descentRisk = descentRisk.active,
                    descentRiskMarker = risk60?.active == true,
                    latchBlocksPositive = descentLatch.blocksPositive,
                    ukfRatePerMin = signal.ukfRatePerMin,
                    ukfFloorPerMin = LivenessChannel.UKF_FLOOR_MGDL_PER_MIN,
                    measuredVerdict = upfrontStabilitaet.verdict,
                    declineMgdl = dosierEvidenz?.declineMgdl,
                    turningDown = turnClassification.phase == TurnResponseShadow.Phase.TURNING_DOWN,
                ),
            )
            livenessConcurrentHazards = gefahren.map { it.name }
            // DAS HARTE TOR, IN DREI TEILEN (Tonis Vertrag 15.09.): vor der
            // Rebound-Zeile, die Rebound-Zeile, danach. `hart` ist exakt die
            // bisherige `when`-Kette; getrennt, damit "gaebe es OHNE Rebound
            // eine andere Sperrursache?" eine eigene, unverdeckte Antwort hat.
            val hartVorRebound = when {
                step.health != Health.READY -> "SIGNAL_UNHEALTHY"
                treatmentView() == null -> "VIEW_UNREADABLE"
                livenessModelReject != null -> "MODEL_UNAVAILABLE"
                ledgerView.hold -> "LEDGER_HOLD"
                else -> null
            }
            // P1 v45 (Livefall): das ROHE Rebound-
            // Fenster sperrt den Kanal nur, wenn das markergebundene
            // Sonderrecht NICHT gilt - DIESELBE Wahrheit wie im Regler
            // (evidenceMayOverrideRebound), keine zweite Rechnung.
            // Vorher: Normalpfad per Evidenz entwaffnet und dann GUARD-
            // geschlossen, der Kanal las das Rohsignal und blieb
            // EXCLUDED/REBOUND_ACTIVE - serielle Blockade bei hohem q1,
            // steilem Anstieg und freiem MEAL-Headroom.
            // Konsolidierung 2.0: die Rebound-Evidenz-Ausnahme ist entfallen -
            // der Torausdruck ist wieder `reboundRaw && !override`; im Rueckfall
            // ohne Konto sperrt das Rebound-Fenster nicht (Toni: es blockiert
            // die Mahlzeit nicht, solange die Vollmacht laeuft).
            // TONI 26.10.: "Mahlzeitenanstieg hat immer Vorrang" - auch im Fenster von "Nur Marker" nicht, dort ist der
            // Kanal der Weg der Mahlzeit (Budget 0). Die eigenen Riegel unten (gemessenes Tief, Abwaertsrisiko, Riegel,
            // Fallen), die Mahlzeit-Deckel und die Schwelle "Nur Marker" bleiben.
            val reboundSperrt = reboundRaw && !reboundOverrideErlaubt && !kontoRueckfall && !kanalNurMarker
            val hartNachRebound = when {
                measuredLow -> "MEASURED_LOW"
                descentRisk.active -> "DESCENT_RISK"
                risk60?.active == true -> "DESCENT_RISK_MARKER"
                descentLatch.blocksPositive -> "LATCH_ACTIVE"
                // Korrekturpfad-Riegel (25.08.): im K-Profil sperren
                // V-Reversal und Freigabe-Nachlauf auch den Kanal - die
                // MEAL-Frist bleibt ausdruecklich frei (Mahlzeitenpfade
                // duerfen nicht pauschal betroffen sein).
                !markerPowerActive && reversal.blocks -> reversal.reason!!
                !markerPowerActive && rearm.blocks -> rearm.reason!!
                // Tonis Lagen-Vertrag: MEAL und CORRECTION duerfen, eine
                // EXCLUDED-Lage nie. Rebound und Signal decken die Riegel
                // oben; hier kommen die Evidenz-Ausschluesse dazu:
                // SUSPENDED (widerrufener Kredit, Segmentbruch, Tief) und
                // UNKNOWN (fragliche Buchfuehrung) sind weder Mahlzeit
                // noch Korrektur. `ledgerSealed` kennt erst das Plugin
                // nach der Publikation - dessen Ausfall deckt der
                // LEDGER_HOLD-Riegel.
                dosierEvidenz == null ||
                    dosierEvidenz.phase == EvidenceStock.Phase.SUSPENDED ||
                    dosierEvidenz.phase == EvidenceStock.Phase.UNKNOWN -> "EXCLUDED_LAGE"
                !signal.ukfRatePerMin.isFinite() ||
                    signal.ukfRatePerMin < LivenessChannel.UKF_FLOOR_MGDL_PER_MIN -> "FALLING"
                else -> null
            }
            val hart = hartVorRebound ?: (if (reboundSperrt) "REBOUND_ACTIVE" else hartNachRebound)
            // Manuelle Intervention - EINMAL gelesen, unten fuer Lauf-Ende und
            // Bewaffnungssperre verwendet, hier fuer den Buchungsausgang.
            // Safe-Call statt Smart-Cast: die Null ist oben ein harter Riegel
            // (VIEW_UNREADABLE), hierher kommt nur eine Sicht.
            val manualTs = treatmentView()?.boluses
                ?.filter { it.isValid && it.type == BS.Type.NORMAL }
                ?.maxOfOrNull { it.timestamp }
            // Konsolidierung 2.0: der buchungsbedingte Ausgang ohne neue Sperre (BookingExhaustionExit) ist entfallen -
            // er setzte die Rebound-Evidenz-Ausnahme mit erschoepftem Bestand voraus, also eine MEAL-Vollmacht ohne
            // Konto, und konnte nach dem Rueckfall wie ohne Marker nie mehr greifen.
            if (hart != null) {
                livenessProfil = "EXCLUDED"
                livenessProfilGrund = hart
                if (livenessActive) return@run sperren(hart)
                livenessStreak = 0
                livenessDenial = hart
                return@run nachAufschub
            }
            if (cfgGeaendert) {
                if (livenessActive) livenessExit = "CONFIG_CHANGED"
                livenessActive = false
                livenessStreak = 0
            }
            // Manuelle Intervention beendet den Lauf (Vertrag): ein
            // NORMAL-Bolus nach der Bewaffnung heisst, der Nutzer hat
            // uebernommen - der Kanal draengelt nicht daneben weiter.
            // `manualTs` ist oben vor dem Tor gelesen (eine Lesung je Zyklus).
            // Aktiver Lauf: massgeblich ist der BEGINN des Bewaffnungs-
            // Streaks, nicht der Bewaffnungsmoment - ein Bolus aus dem
            // Bewaffnungsfenster, der erst NACH der Bewaffnung in der Sicht
            // auftaucht (DB-Latenz), beendet den Lauf trotzdem (Audit
            // 22.08., Sichtbarkeitsrennen).
            if (livenessActive && manualTs != null && manualTs >= livenessStreakStartTs) {
                return@run sperren("MANUAL_INTERVENTION")
            }
            // Codex 22.08.: auch VOR der Bewaffnung hat der Nutzer mit
            // einem NORMAL-Bolus uebernommen. WANDUHR statt Streak-Fenster
            // (Audit 22.08.): ein Streak-Reset durch Riegel, Druckflackern
            // oder Config-Wechsel stempelte das Fenster sonst am Bolus
            // vorbei, und die Bewaffnung liefe drei Zyklen spaeter doch.
            // Die Sperre rechnet ab dem BOLUS und verkuerzt eine stehende
            // nie; sie ist damit von selbst neustartfest (die Boluse kommen
            // aus der Behandlungssicht).
            if (!livenessActive && manualTs != null &&
                manualTs + cfg.livenessReArmMin * 60_000L > computeTs
            ) {
                livenessDenial = "MANUAL_INTERVENTION"
                livenessStreak = 0
                episodes.livenessReArmUntilTs = maxOf(
                    episodes.livenessReArmUntilTs,
                    manualTs + cfg.livenessReArmMin * 60_000L,
                )
                return@run nachAufschub
            }
            // P2, seit v21 magnitudenSENSITIV (Codex 22.08. spaet):
            // `declineStreak >= 2` beendete auch bei 3,000 -> 2,995 -> 2,990
            // - eine normale Abflachung eines weiterhin starken Anstiegs
            // entwaffnete den Kanal fuer zehn Minuten. Jetzt gilt die
            // AUTORITATIVE bestaetigte Wende der Schatten-Klassifikation:
            // drei monoton fallende Werte UND kumulierte Abnahme >= 0,20
            // mg/dl/min (dieselbe belegte Schwelle, die ADAPTIVE traegt).
            // Gemessenes Fallen (FALLING), Low, Rebound, Descent-Risk
            // bleiben sofortige harte Exits; r < 1 endet weiter ohne Sperre.
            if (livenessActive && turnClassification.phase == TurnResponseShadow.Phase.TURNING_DOWN) {
                return@run sperren("TURN_EXIT")
            }
            // Druckbedingung: BG ueber der WIRKSAMEN Schwelle (Tag/Nacht)
            // UND r >= 1,0 - drei Zyklen in Folge
            // bewaffnen. Faellt der Druck waehrend eines Laufs weg, endet er
            // OHNE Sperre: die Wiederbewaffnung braucht ohnehin drei neue
            // Druckzyklen, das ist die Hysterese.
            // Konsolidierung 2.0: H8 (W10-Antrieb im frueh autorisierten Fenster) ist entfallen.
            val rSig = signal.rSigned
            val druck = signal.q1 > bgMinWirksam &&
                rSig != null && rSig.isFinite() && rSig >= LivenessChannel.R_MIN_MGDL_PER_MIN
            if (livenessActive && !druck) {
                livenessExit = "PRESSURE_GONE"
                livenessActive = false
                livenessStreak = 0
                return@run nachAufschub
            }
            if (druck) {
                if (livenessStreak == 0) livenessStreakStartTs = computeTs
                livenessStreak = minOf(livenessStreak + 1, 99)
            } else livenessStreak = 0
            if (!livenessActive) {
                when {
                    computeTs < episodes.livenessReArmUntilTs -> {
                        // v19 (Codex-Befund im Live-Trail):
                        // der Streak lief WAEHREND der Sperre weiter
                        // und der Kanal war nach Fristablauf sofort wieder
                        // scharf. Vertrag: die Sperre nullt den Streak jeden
                        // Zyklus - erst NACH Ablauf zaehlen drei frische
                        // Druckzyklen (1/3, 2/3, 3/3), dann bewaffnet er.
                        livenessStreak = 0
                        livenessDenial = "REARM_BLOCKED"
                        return@run nachAufschub
                    }
                    // Drei Druckzyklen bewaffnen. Konsolidierung 2.0: die
                    // MEAL-Zyklenzahl (M3) ist entfallen.
                    livenessStreak < LivenessChannel.ARM_STREAK -> {
                        livenessDenial = "NOT_CONFIRMED"
                        return@run nachAufschub
                    }
                    // P2 symmetrisch, seit v21 mit derselben Magnitude wie
                    // der Exit: solange eine BESTAETIGTE Wende steht, wird
                    // nicht neu bewaffnet.
                    turnClassification.phase == TurnResponseShadow.Phase.TURNING_DOWN -> {
                        livenessDenial = "TURN_STANDING"
                        return@run nachAufschub
                    }
                    // Bewaffnet wird nur GEGEN den Deadlock: der Normalpfad
                    // muss von Unterkante oder Schwanz gedeckelt sein. Ist er
                    // offen, gibt es nichts zu heben - und ein spaeterer
                    // Saegezahn-Zyklus (kleine Menge, Block NONE) erbt den
                    // Lauf aus dem Deadlock-Zyklus, in dem er begann.
                    //
                    // SEIT M2 (Toni 29.08.) zaehlt der URSPRUENGLICHE Grund
                    // VOR den autorisierten Boeden (`underlyingNormalBlock`),
                    // nicht der publizierte Block: ein 0,05-U-Foundation-
                    // Schritt (plus MarkerFloor-Restauration nach Guard-Veto)
                    // machte aus GUARD_FLOOR ein NONE und verzoegerte die
                    // Bewaffnung um genau den Streak-3-Zyklus - zweimal live
                    // gemessen. Alle orthogonalen Gefahren- und
                    // Integritaetstore stehen unveraendert VOR diesem Tor.
                    underlyingNormalBlock != FuseController.Block.GUARD_FLOOR &&
                        underlyingNormalBlock != FuseController.Block.TAIL -> {
                        livenessDenial = "NORMAL_PATH_OPEN"
                        return@run nachAufschub
                    }
                    else -> {
                        livenessActive = true
                        livenessArmTs = computeTs
                    }
                }
            }
            // AKTIV: Kandidat rechnen, `final = max(normal, live)`.
            val produktivesReleaseMean = prediction.points
                .firstOrNull { it.offsetMin == cfg.releaseHorizonMin }?.meanBg
                ?: return@run sperren("NO_RELEASE_MEAN")
            // Konsolidierung 2.0: die H8-Bahn ist entfallen - die Freigabe-Mittelbahn ist die produktive.
            val releaseMean = produktivesReleaseMean
            livenessProductionReleaseMeanMgdl = produktivesReleaseMean
            livenessEffectiveReleaseMeanMgdl = releaseMean
            // ---- BASIS-RATIO AUS DER RAMPE (Toni 24.08., v27-Korrektur) --
            // Nicht state.effectiveSmbRatio: die faellt ausserhalb des
            // Normalpfad-Mahlzeitfensters auf die Korrektur-Ratio zurueck,
            // und der Livefall (spaet nach dem Marker, steiler Anstieg, mealWindow false)
            // lief als "Live M" unsichtbar auf 0,15. BEIDE Profile rampen
            // (gleiche geteilte Mathematik, gleiche State-Eingaben); der
            // Unterschied MEAL/CORRECTION ist AUSSCHLIESSLICH der unten
            // angewendete Profildeckel - der K-Deckel ist die
            // Skalierungsgrenze der Korrektur, keine Obergrenze einer
            // festen 0,15 (v26-Irrtum, von Toni am selben Abend
            // korrigiert). Der Normalpfad liest weiter
            // state.effectiveSmbRatio und bleibt bitgleich.
            val baseRatio = LivenessChannel.baseRatio(
                smbRatioCorrection = state.smbRatioCorrection,
                smbRatioRise = state.smbRatioRise,
                rSignedMgdlPerMin = state.rSignedMgdlPerMin,
                riseRampLowRPerMin = state.riseRampLowRPerMin,
                riseRampHighRPerMin = state.riseRampHighRPerMin,
            )
            livenessBaseRatio = baseRatio
            // ---- RATIO-DECKEL, PROFILGEWAEHLT (Bauauftrag §4) -----------
            // liveRatio = min(Basis, Profil-Cap): der Deckel begrenzt NUR
            // die Geschwindigkeit dieses Kanals und wird ERST NACH der
            // Basisberechnung angewendet - 1,0 heisst weiterhin nur "kein
            // zusaetzlicher Deckel", nie Ratio 1,0.
            val liveRatio = kotlin.math.min(baseRatio, profilRatioCap)
            // Konsolidierung 2.0: die Halte-Anhebung (nur im MEAL-Profil) ist entfallen - der Bedarf rechnet mit der
            // Freigabe-Mittelbahn.
            val bedarfsMean = releaseMean
            val bedarfU = kotlin.math.max(0.0, (bedarfsMean - target) / isf)
            // ---- COVERAGE-VORBEREITUNG (Toni 23.08. nachts) --------------
            // HIER ist der Anschlusspunkt des spaeteren, AUSSCHLIESSLICH im
            // CORRECTION-Profil wirkenden Coverage-Riegels:
            //   Profil -> Bedarf/Kandidat -> technische Integritaet ->
            //   [CorrectionCoverageAssessment] -> Profil-Caps -> max(...)
            // CORRECTION_COVERED darf dann NUR den Liveness-Lift nullen; der
            // Normalpfad bleibt verfuegbar, und im MEAL-Profil sperrt
            // Coverage nie hart. BEWUSST KEIN insulinReq - IOB: insulinReq
            // stammt aus einer IOB-beeinflussten Prognose, ein weiterer
            // Abzug waere eine Doppelanrechnung. Solange keine gemeinsame,
            // horizontkonsistente Insulinwirkung vorliegt, wird NICHTS
            // geschaetzt: coverageState = UNAVAILABLE, effektive Deckung
            // und Marge bleiben null - exportiert wird nur die STATISCHE
            // Korrekturdistanz und die gemessene Druckbedingung. Die
            // Regel-Semantik entscheidet ein eigener Commit nach Auswertung.
            livenessStaticCorrectionNeedU = kotlin.math.max(0.0, (signal.q1 - target) / isf)
            livenessCoverageState = "UNAVAILABLE"
            // Review Toni 24.08.: `druck` (BG ueber Schwelle UND r >= 1) ist
            // die DRUCKBEDINGUNG des Kanals, KEINE nachgewiesene Stoerung -
            // als disturbanceActive haette das Feld waehrend fast jedes
            // Laufs true getragen und die spaetere Ueberdeckungsbremse
            // strukturell entwertet. disturbanceActive bleibt null, bis
            // eine echte, modellkonsistente Stoerungsgroesse existiert.
            livenessPressureActive = druck
            // Codex 22.08. spaet: der ROHE Kanalbedarf gehoert in den Export.
            // Ohne ihn stand im Viewer "Bedarf -", waehrend der Kanal eine Menge
            // anforderte (decision.insulinReqU ist im Deadlock null, und
            // candidateU/ratio ist bei maxSMB-Bindung nicht invertierbar).
            // null = Rechnung nicht ausgefuehrt; 0.0 = ausgefuehrt, kein
            // positiver Bedarf.
            livenessNeedU = bedarfU
            // Die exportierte Bahn bleibt die produktive (wie v53); die mit H8
            // gewaehlte Bahn steht getrennt in `earlyAdaptiveMeal`.
            livenessReleaseMeanMgdl = produktivesReleaseMean
            livenessLiveRatio = liveRatio
            livenessCandidateU = LivenessChannel.candidateU(
                releaseMeanMgdl = bedarfsMean,
                targetMgdl = target,
                isfMgdlPerU = isf,
                smbRatio = liveRatio,
                maxSmbU = cfg.maxSmbU,
            )
            livenessProfileIobLimitU = kanalDeckelU
            val head = LivenessChannel.headroomU(
                globalIobThU = state.iobThU,
                // Kanaldeckel = die Kontextgrenze des Dosierprofils
                // (P1-Fix); globales iobTH und maxIOB bleiben harte
                // Obergrenzen im selben min().
                livenessCapU = kanalDeckelU,
                maxIobU = state.maxIobU,
                capIobU = state.capIobU,
                transportU = transportModelledU,
            )
            // Der REST des Kanaldeckels gehoert in den Export (Toni 23.08.:
            // "iobTH voll" war am Geraet unsichtbar, und die SMB-Zeile soll
            // zeigen, wieviel der Kanal noch darf). Nie im Viewer
            // nachrechnen - das waere eine zweite Wahrheit ueber dieselbe
            // Groesse.
            livenessHeadroomU = head.headroomU
            val liveU = LivenessChannel.quantize(
                kotlin.math.min(livenessCandidateU, head.headroomU), bolusStep,
            )
            livenessCandidateAfterHeadroomU = liveU
            // Die bindende Grenze wird IMMER benannt (P0): erst die Deckel,
            // dann maxSMB, sonst war die Ratio selbst das Mass.
            livenessBinding = when {
                // P1-Fix: bindet der Kanaldeckel, traegt er im zentralen
                // Modus den Namen der Kontextgrenze - denselben wie am Gate.
                head.headroomU < livenessCandidateU - 1e-9 ->
                    if (head.binding == "livenessCap") kanalDeckelName else head.binding
                cfg.maxSmbU < liveRatio * bedarfU - 1e-9 -> "maxSmb"
                // Der Cap war das Mass, wenn er die Basis real gekappt hat -
                // sonst bleibt "smbRatio" die ehrliche Antwort.
                liveRatio < baseRatio - 1e-9 -> "demandRatioCap"
                else -> "smbRatio"
            }
            if (liveU <= nachAufschub.smbU + 1e-9) {
                // `max` heisst: der Kanal hebt nur, er ersetzt nie nach
                // unten - liefert der Normalpfad mehr, bleibt der Normalpfad.
                livenessDenial = if (liveU <= 0.0) "NO_HEADROOM" else "NORMAL_COVERS"
                // Dosierneutral: WARUM nichts gehoben wird (Bedarf, Raster,
                // Deckel, Normalpfad) - der Denial bleibt zeichengleich.
                livenessNoLiftReason = app.aaps.fuse.core.controller.LivenessNoLiftReason.of(
                    needU = bedarfU, candidateU = livenessCandidateU, headroomU = head.headroomU,
                    liveU = liveU, normalU = nachAufschub.smbU,
                )?.name
                return@run nachAufschub
            }
            livenessLiftU = liveU - nachAufschub.smbU
            nachAufschub.copy(
                smbU = liveU,
                block = FuseController.Block.NONE,
                bindingLimit = "liveness:" + livenessBinding,
                // Wie der Sub-Step: die Kanalmenge ging
                // ueber die Kappen, die die Basis gerastert haben.
                caps = emptyList(),
                capsStage = "liveness",
                // Die gemessenen Riegel sind zu diesem Zeitpunkt nachweislich
                // frei; ersetzt wurden allein die Modell-Vetos - deren Urteil
                // der Kanal begruendet verwirft.
                unsafeSituation = false,
            )
        }
        // ---- B1: DIE VERBINDLICHE ENDPRUEFUNG (Bauauftrag 5.1) ------------
        // Die LETZTE HEBENDE MENGENSTUFE: nach MarkerFloor, CALM, Aufschub-
        // Freigabe und Liveness-Merge - nach ihr veraendert keine Stufe die
        // Menge mehr nach oben. REINE Mengenpruefung (kein erneuter Guard/
        // Tail/finalVeto - sonst kehrte der Saegezahn zurueck, den der
        // Kanal per Vertrag umgeht). Sie laeuft in JEDEM Zyklus
        // (CENTRAL-only). Der Grant kann die Kappe
        // konstruktiv nicht reissen (AuthorizedLift traegt dieselbe Grenze
        // in der Grant-Bildung, gleiche Zyklus-Eingaben) - die Endpruefung
        // faengt die stufenuebergreifenden Hebungen (SubStep,
        // DeferredPrime-Release, Liveness).
        // ---- DER WIRKSAME BASALZUSTAND, BEVOR ER UEBER DEN BOLUS URTEILT --
        //
        // Diese Werte standen frueher ERST hinter der Latch-Uebersteuerung.
        // Dort nullte das Teilstufen-Flag den Bolus, und erst danach stellte
        // sich heraus, ob die Stufe ueberhaupt eine Basalaktion erzeugt. Eine
        // autorisierte Mahlzeitendosis konnte so ohne Basalgrund
        // verschwinden. Reihenfolge umgedreht: erst der Basalzustand, dann
        // die Bolusfrage.
        //
        // Die Pumpensicht wird TYPISIERT uebergeben: eine Sicht aus einer
        // Ersatzquelle sagt NICHTS ueber die laufende TBR und darf deshalb
        // weder bestaetigen noch loeschen.
        val tbrSicht = if (tempBasalFallback) PartialTbrOwnership.View.Unknown
        else PartialTbrOwnership.View.Authoritative(currentTbr)
        // ZWEI ZAHLEN, ZWEI FRAGEN (Review-P1):
        //  - der SICHERHEITSDECKEL ist min(Therapieprofil, Pumpenbasis) und
        //    begrenzt, was die Stufe ueberhaupt anfordern darf;
        //  - die AAPS-AKTIONSBASIS ist `pump.baseBasalRate` ALLEIN und
        //    entscheidet, ob daraus ein Setzen oder ein Abbruch wird.
        val aapsBasis = if (pumpe.baseBasalRateUPerH.isFinite() && pumpe.baseBasalRateUPerH > 0.0)
            pumpe.baseBasalRateUPerH else profile.getBasal(computeTs)
        val sicherheitsDeckel = minOf(profile.getBasal(computeTs), aapsBasis)
        // Geklemmt wird VOR der Klassifikation - sonst urteilt der Runner
        // ueber eine Rate, die die Tabelle so nie stellt.
        val wunschGeklemmt = partialRateUPerH.coerceIn(0.0, sicherheitsDeckel)
        // Traegt die Bahn schon das volle Profilbasal, laeuft autoritativ
        // keine TBR und steht kein eigener Vorgang offen? Dann entsteht in
        // diesem Zyklus KEIN Kommando - und damit auch nichts, wofuer der
        // Bolus weichen muesste. Die Bedingung steht in
        // [PartialTbrOwnership.ohneAktion] - eine Stelle, die auch der Test
        // ruft, damit hier keine zweite Fassung derselben Regel entsteht.
        val teilstufeOhneAktionMoeglich = PartialTbrOwnership.ohneAktion(
            wunschRateUPerH = wunschGeklemmt,
            aapsBasisUPerH = aapsBasis,
            basalStepUPerH = pumpe.basalStepUPerH,
            durationMin = TbrPolicy.Config(basalStepUPerH = pumpe.basalStepUPerH).defaultDurationMin,
            view = tbrSicht,
            state = episodes.ownPartialTbr,
        )
        var exposureGateResult: app.aaps.fuse.core.controller.ExposureGate.Result? = null
        val decisionVorBilanz =
            run {
                val g = app.aaps.fuse.core.controller.ExposureGate.pruefe(
                    requestedU = decisionVorEndpruefung.smbU,
                    // Im Rueckfall ohne Konto die Korrekturgrenze (wie ohne Marker).
                    mealAuthorized = dosierKontext.mealAuthorized,
                    correctionLimitU = cfg.correctionExposureLimitU,
                    mealLimitU = cfg.mealExposureLimitU,
                    iobThU = state.iobThU,
                    maxIobU = state.maxIobU,
                    capIobU = state.capIobU,
                    transportU = transportModelledU,
                    pumpIncrementU = bolusStep,
                )
                exposureGateResult = g
                when {
                    !g.bindet -> decisionVorEndpruefung
                    g.blocked -> decisionVorEndpruefung.copy(
                        smbU = 0.0,
                        block = FuseController.Block.EXPOSURE_LIMIT,
                        // Invariante 7: KEIN eigenstaendiges Zero - eine
                        // stehende SCHUTZ-Null bleibt, sonst gilt die
                        // Mengen-Antwort NO_NEW_POSITIVE (wie iobTH/maxIOB).
                        tbr = if (decisionVorEndpruefung.tbr == FuseController.TbrAction.ZERO_TEMP)
                            decisionVorEndpruefung.tbr
                        else FuseController.TbrAction.NO_NEW_POSITIVE,
                        bindingLimit = g.binding,
                        unsafeSituation = false,
                    )
                    else -> decisionVorEndpruefung.copy(
                        smbU = g.cappedU,
                        // TEILKAPPUNG: die Menge fliesst weiter, die Grenze
                        // wird BENANNT; Block bleibt der der Quelle.
                        bindingLimit = g.binding,
                    )
                }
            }
        // DIE GEMEINSAME BILANZ AUF DIE ENDMENGE (Entwurf B, Toni 05.11.2026): nach der Expositionspruefung kann nichts mehr
        // eine Menge anheben - hier traegt G minus Kanal-Rest die Endmenge, auf den Pumpenschritt abgerundet. Senkt nur.
        val decisionVorZeroLatch = bilanz?.smbGrenzeU?.let { grenze ->
            val erlaubtU = when {
                grenze <= 0.0 -> 0.0
                bolusStep > 0.0 -> floor(grenze / bolusStep + 1e-9) * bolusStep
                else -> grenze
            }
            if (decisionVorBilanz.smbU <= erlaubtU + 1e-12) null
            else decisionVorBilanz.copy(smbU = erlaubtU, bindingLimit = MEAL_BALANCE_BINDING)
        } ?: decisionVorBilanz
        // ---- ZERO-TBR-LATCH (Bauauftrag Toni 24.08. abends) ---------------
        // Befund: das Low-Tor eroeffnete binnen gut einer Stunde MEHRFACH
        // berechtigte Zero-TBRs, und der punktuelle Nutzenwert (benefit < 5)
        // warf sie jeweils binnen Minuten weg - ~79 min Profilbasal liefen
        // in einen vorhersehbaren, langsamen Fall bis in ein Tief. Der Latch
        // verriegelt eine EINMAL berechtigt eroeffnete Null fuer die Dauer
        // der Fall-Episode: riskActive ist das VERDIKT des Low-Tors (nicht
        // die Nutzenprobe); solange es positiv ist, haelt der Riegel
        // trivial, und faellt es auf NONE (BENEFIT_BELOW_THRESHOLD,
        // FLOOR_BEYOND_HORIZON, NOT_FALLING), beginnt die ERHOLUNGS-
        // pruefung statt des Abbruchs. Geloest wird ueber die GETEILTE
        // Descent-Erholungssemantik (UKF >= +0,20 UND roher q1 faellt
        // nicht weiter UND kein Descent-/Low-Risiko, drei lueckenlose
        // Zyklen, jeder Rueckfall nullt; nach bestaetigtem Observer-Tief
        // genuegt wie beim Descent-Latch EIN Zyklus) ODER den RUHE-AUSGANG
        // gegen die Zero-Falle (zeroLatchCalmExitMin Zyklen stabil nicht
        // fallend, q1 >= Boden + zeroLatchCalmDistanceMgdl, keine
        // Bolus-Ueberdeckung). NUR die Basalachse: der Override ersetzt
        // ausschliesslich die TbrAction; smbU/Block/Bindung bleiben
        // unangetastet, und der Translator laesst ueber latchZeroOnly den
        // SMB-Anteil ausdruecklich frei.
        var zeroLatchGrund: String? = null
        var zeroLatchUebersteuert = false
        val decision: FuseController.Decision = run {
            if (!cfg.zeroLatchEnabled) {
                // AUS heisst aus - auch ein persistierter Riegel wird
                // geleert, damit ein spaeteres Einschalten frisch beginnt.
                if (episodes.zeroLatch.active) episodes.zeroLatch = DescentRecoveryLatch.State()
                zeroLatchRuntime = DescentRecoveryLatch.Runtime()
                zeroCalmStreak = 0
                zeroArmStreak = 0
                zeroArmLastTs = 0L
                zeroLatchLastQ1 = Double.NaN
                // KI-179: AUCH DIE TEILSTUFE GEHOERT ZUM RIEGEL. Ihre Felder
                // werden nur unten im eingeschalteten Zweig neu berechnet;
                // ohne diese Zeilen blieb das Flag nach dem Ausschalten bis
                // zum naechsten Prozessstart auf dem letzten Wert stehen. Der
                // Lebenszyklus der eigenen Teil-TBR las es weiter - mit
                // stehendem Flag ging "zurueck aufs Profilbasal" hinaus und
                // beendete eine laufende Schutz-Null. Mit partialAktiv = false
                // greift das vorgesehene Ende (wantEnd, s. Lebenszyklus unten).
                partialStreak = 0
                partialLastTs = 0L
                partialAktiv = false
                teilstufeOhneAktion = false
                return@run decisionVorZeroLatch
            }
            val q1NichtFallend = zeroLatchLastQ1.isNaN() || signal.q1 >= zeroLatchLastQ1 - 0.01
            // Nur fuer den Grund-weg-Ausgang: ein kleiner Wackler zaehlt nicht als Fallen (Toni 03.11.2026).
            val q1KaumFallend = grundWegQ1NichtFallend(signal.q1, zeroLatchLastQ1)
            zeroLatchLastQ1 = signal.q1
            // Der AUSLOESE-Zaehler (v29) laeuft VOR decide - hier gilt nur
            // noch sein Ergebnis: das Risiko steht, wenn das Verdikt
            // SCHARF ist (Low sofort, Fall erst 2/2, aktiver Latch haelt).
            val latch = DescentRecoveryLatch.advance(
                state = episodes.zeroLatch,
                runtime = zeroLatchRuntime,
                riskActive = zeroVerdiktScharf && (zeroLowVerdikt || zeroFallVerdikt),
                signalHealthy = step.health == Health.READY,
                measuredLow = measuredLow,
                fallRatePerMin = signal.ukfRatePerMin,
                sourceTs = signal.sourceTs,
                extraRiskWait = descentRisk.active,
                rawNotFalling = q1NichtFallend,
            )
            // FREIGABE-NACHLAUF (25.08.): eine geloeste Verriegelung ankert
            // den PositiveCorrectionRearm - die Kante wirkt ab dem
            // NAECHSTEN Zyklus (konservativ spaeter, nie frueher).
            if (episodes.zeroLatch.active && !latch.state.active) {
                episodes.correctionRearm = PositiveCorrectionRearm.anker(
                    episodes.correctionRearm, signal.sourceTs,
                    PositiveCorrectionRearm.Source.ZERO_LATCH_RELEASED,
                )
            }
            // EINE NEUE PHASE BEGINNT BEI NULL - auch auf diesem Pfad.
            // Der `else`-Zweig unten faengt den Regelfall; hier steht die
            // zweite Sperre fuer den Uebergang inaktiv -> aktiv, damit
            // KEIN Zaehler aus einer frueheren Phase in die neue laeuft.
            if (!episodes.zeroLatch.active && latch.state.active) {
                zeroCalmStreak = 0
                zeroReasonGoneStreak = 0
            }
            val latchWarAktiv = episodes.zeroLatch.active
            episodes.zeroLatch = latch.state
            zeroLatchRuntime = latch.runtime
            zeroLatchGrund = latch.reason.name
            if (latch.state.active) {
                // RUHE-AUSGANG (Pfad 2): stabil, weit genug ueber dem Boden
                // und ohne Bolus-Ueberdeckung - sonst hielte ein dauerhaft
                // flacher BG die Null unbegrenzt ("Zero-Falle").
                val abstand = lowThreatResult.distanceToFloorMgdl
                val ueberdeckung = lowThreatResult.bolusIobU?.let { b ->
                    abstand?.let { b * isf - it }
                }
                val ruhig = step.health == Health.READY && !measuredLow && !descentRisk.active &&
                    signal.ukfRatePerMin.isFinite() && signal.ukfRatePerMin >= -0.03 &&
                    q1NichtFallend &&
                    abstand != null && abstand >= cfg.zeroLatchCalmDistanceMgdl &&
                    ueberdeckung != null && ueberdeckung <= 0.0
                // ZUSAMMENHAENGENDE Zyklen wie beim Erholungszaehler: eine
                // Luecke > 90 s darf keine Ruhe belegen (Tonis Review 24.08.
                // - der Schluessel zaehlt Zyklen, keine Wanduhrminuten).
                val anschluss = zeroCalmLastTs > 0L &&
                    signal.sourceTs > zeroCalmLastTs &&
                    signal.sourceTs - zeroCalmLastTs <= 90_000L
                // Der Grund-weg-Zaehler uebersteht eine kurze Zykluspause, etwa beim Bolus (Toni 03.11.2026).
                val anschlussGrundWeg = zeroCalmLastTs > 0L &&
                    signal.sourceTs > zeroCalmLastTs &&
                    signal.sourceTs - zeroCalmLastTs <= GRUND_WEG_ANSCHLUSS_MS
                zeroCalmStreak = if (ruhig) (if (anschluss) zeroCalmStreak + 1 else 1) else 0
                zeroCalmLastTs = signal.sourceTs
                // VARIANTE 1 - DER GRUND-WEG-AUSGANG (Default AUS).
                //
                // Er prueft, ob der AUSLOESER der Null noch besteht, statt
                // wie der Ruhe-Ausgang auf das vollstaendige Verschwinden
                // der Bolus-Ueberdeckung zu warten. Gemessen hat genau
                // diese Ueberdeckungs-Bedingung die Null nach dem Wegfall
                // des Grundes weitergehalten.
                //
                // ER GIBT KEIN INSULIN. Das Ende der Verriegelung stellt
                // hoechstens das Profilbasal wieder her; eine Rate darueber
                // existiert im ganzen Aktuationsraum nicht.
                val grundWeg = lowThreatResult.verdict == LowThreatGate.Verdict.NONE
                val erholungBestaetigt = step.health == Health.READY && !measuredLow &&
                    !descentRisk.active && signal.ukfRatePerMin.isFinite() &&
                    signal.ukfRatePerMin >= -0.03 && q1KaumFallend
                zeroReasonGoneStreak = if (grundWeg && erholungBestaetigt) {
                    if (anschlussGrundWeg) zeroReasonGoneStreak + 1 else 1
                } else 0
                val grundWegAusgang = cfg.zeroLatchReasonGoneExitCycles > 0 &&
                    zeroReasonGoneStreak >= cfg.zeroLatchReasonGoneExitCycles
                val ruheAusgang = zeroCalmStreak >= cfg.zeroLatchCalmExitMin
                // DER HOCH-AUSGANG (Toni 03.11.2026): auf oder ueber der BG-Grenze haelt die Verriegelung nicht. Die
                // Null steht dort nur, solange das Low-Tor selbst sie verlangt (Fall-Verdikt mit seiner
                // Zwei-Zyklen-Zuendung); faellt sein Grund weg, endet sie ueber "Null sofort beenden". Unter der
                // Grenze rastet der Riegel beim naechsten Verdikt wieder ein.
                val hochAusgang = cfg.zeroLatchMaxBgMgdl > 0.0 && signal.q1.isFinite() &&
                    signal.q1 >= cfg.zeroLatchMaxBgMgdl
                if (ruheAusgang || grundWegAusgang || hochAusgang) {
                    // Auch der Ruhe-Ausgang ist eine Freigabe-Kante. Der Hoch-Ausgang nur, wenn vorher wirklich
                    // verriegelt war: ueber der Grenze kann der Riegel im selben Zyklus einrasten und gleich wieder
                    // fallen - das ist keine Freigabe.
                    if (ruheAusgang || grundWegAusgang || latchWarAktiv) episodes.correctionRearm = PositiveCorrectionRearm.anker(
                        episodes.correctionRearm, signal.sourceTs,
                        PositiveCorrectionRearm.Source.ZERO_LATCH_RELEASED,
                    )
                    episodes.zeroLatch = DescentRecoveryLatch.State()
                    zeroLatchRuntime = DescentRecoveryLatch.Runtime()
                    // BEIDE Zaehler zurueck: der Latch ist weg, ein
                    // stehengebliebener Streak wuerde die naechste Phase
                    // sofort wieder oeffnen.
                    zeroCalmStreak = 0
                    zeroReasonGoneStreak = 0
                    // Der bisherige Ausgang behaelt seinen Namen, wenn er
                    // ohnehin getragen haette - sonst waere im Trail nicht
                    // zu sehen, ob die Variante ueberhaupt etwas geaendert
                    // hat.
                    zeroLatchGrund = when {
                        ruheAusgang -> "CALM_RECOVERED"
                        grundWegAusgang -> "REASON_GONE_RECOVERED"
                        else -> "HIGH_BG_RELEASED"
                    }
                }
            } else {
                // BEIDE Zaehler, nicht nur der Ruhe-Zaehler (Review-Befund).
                // Endet eine Phase auf einem anderen Pfad, stuende der
                // Grund-Weg-Zaehler sonst noch - und weil der Anschluss nur
                // 90 s Abstand verlangt, koennte die NAECHSTE Nullphase ihn
                // erben und im ersten geeigneten Zyklus sofort loesen.
                zeroCalmStreak = 0
                zeroReasonGoneStreak = 0
            }
            // ---- DER DRITTE AKTUATIONSZUSTAND: PARTIAL_RECOVERY ------
            //
            // Zwischen ZERO und RELEASED. Der Latch bleibt sicherheits-
            // wirksam aktiv; nur die AKTUATION wird von "gar kein Basal"
            // auf "ein Anteil des Profilbasals" gemildert. Die volle
            // Rueckkehr bleibt am strengeren Ruhe-Ausgang - diese Stufe
            // ersetzt ihn NICHT.
            //
            // Eintritt: N zusammenhaengende frische Zyklen ohne
            // Schutzgrund, mit gesundem Signal, ohne gemessenes Tief und
            // ohne Abwaertsrisiko. Bewusst OHNE q1NichtFallend - gerade der
            // milde Restabfall ist der Fall, fuer den die Teilstufe gebaut
            // ist - und seit der Mehrnaechte-Auswertung auch OHNE eigenes
            // UKF-Tor: das war die SCHAERFERE Flachheitsforderung neben dem
            // weggelassenen q1NichtFallend und schloss in einem grossen Teil der
            // Nullzyklen als EINZIGER Grund. Ein steiler Fall wird von
            // descentRisk, LowThreat und der Suche selbst gefangen; die
            // Begruendung steht bei [PartialRecoveryGate].
            //
            // Rueckfall: sobald eine dieser Bedingungen faellt, gilt im
            // SELBEN Zyklus wieder ZERO (der Streak wird genullt).
            //
            // Die Bedingung steht in [PartialRecoveryGate] - EINE Stelle,
            // die auch das Auswertungs-Rig ruft, damit dort nicht eine
            // zweite Fassung derselben Regel gemessen wird.
            // Die BOLUSUNABHAENGIGE Bodenannaeherung (Review-P1.2). Sie
            // schliesst die Luecke, die `measuredDescentRisk` laesst: das
            // verlangt ausdruecklich eine Bolusueberdeckung und sieht einen
            // steilen Fall ohne Bolus deshalb nicht. Bezugsgroesse ist
            // DERSELBE Nahhorizont wie beim gemessenen Abwaertsrisiko -
            // nicht das 120-min-Fenster.
            val bodenNah = PartialRecoveryGate.floorApproachBlocks(
                signalHealthy = step.health == Health.READY,
                bgMgdl = signal.q1,
                fallRatePerMin = signal.ukfRatePerMin,
                guardFloorMgdl = cfg.guardFloorMgdl,
                horizonMin = cfg.positiveDescentHorizonMin,
            )
            val partialMoeglich = PartialRecoveryGate.open(
                enabled = cfg.partialRecoveryEnabled,
                zeroLatchActive = episodes.zeroLatch.active,
                measuredLow = measuredLow,
                descentRiskActive = descentRisk.active,
                healthReady = step.health == Health.READY,
                verdictNone = lowThreatResult.verdict == LowThreatGate.Verdict.NONE,
                floorApproaching = bodenNah,
            )
            partialStreak = PartialRecoveryGate.streak(
                partialMoeglich, partialStreak, partialLastTs, signal.sourceTs)
            if (partialMoeglich) partialLastTs = signal.sourceTs
            // Ohne tragbare Rate gibt es keine Teilstufe - eine nicht
            // auswertbare Bahn oder ein auf 0 gerasteter Wert bedeutet:
            // es bleibt bei der Schutz-Null (fail-closed).
            partialAktiv = partialStreak >= PartialRecoveryGate.ENTRY_CYCLES &&
                partialRateUPerH > 0.0 && partialReject == null
            // KEINE AKTION, KEIN RIEGEL. Ist die Stufe zwar "aktiv", erzeugt
            // aber nachweislich kein Kommando (Profil laeuft bereits, keine
            // TBR, kein eigener Vorgang), dann gibt es nichts zu schuetzen -
            // und eine sonst zulaessige Mahlzeitendosis darf nicht allein am
            // Flag scheitern. Alle uebrigen Tore gelten unveraendert weiter.
            teilstufeOhneAktion = partialAktiv && teilstufeOhneAktionMoeglich
            if (episodes.zeroLatch.active &&
                decisionVorZeroLatch.tbr != FuseController.TbrAction.ZERO_TEMP
            ) {
                zeroLatchUebersteuert = true
                decisionVorZeroLatch.copy(
                    tbr = if (partialAktiv) FuseController.TbrAction.PARTIAL_BASAL
                    else FuseController.TbrAction.ZERO_TEMP,
                    // WAEHREND DER TEILSTUFE FLIESST KEIN SMB. Das ist
                    // nicht nur eine Sicherheitsauflage: die C7a-Pruefung
                    // im Translator verwirft eine ANHEBENDE TBR-
                    // Anforderung genau dann, wenn im selben Zyklus ein
                    // SMB positiv ist - ohne diese Nullung verschwaende
                    // die Teilbasal-Anforderung still.
                    // ENTFAELLT, WENN GAR KEINE ANFORDERUNG ENTSTEHT: wo
                    // kein Kommando hinausgeht, kann auch keines verschwinden
                    // (s. `teilstufeOhneAktion`).
                    smbU = if (partialAktiv && !teilstufeOhneAktion) 0.0
                    else decisionVorZeroLatch.smbU,
                )
            } else if (partialAktiv) {
                zeroLatchUebersteuert = true
                decisionVorZeroLatch.copy(
                    tbr = FuseController.TbrAction.PARTIAL_BASAL,
                    smbU = if (teilstufeOhneAktion) decisionVorZeroLatch.smbU else 0.0,
                )
            } else decisionVorZeroLatch
        }

        // Der Vorzyklus-Merker der Nachtband-Kante (Review-P1.4): nur ein
        // Nachtzyklus, dessen positiven Bedarf AUSSCHLIESSLICH das
        // Nachtband genullt hat (Binding exakt "nightDeadband",
        // insulinReq > 0), berechtigt die Kante zum Rearm-Anker.
        lastNightSuppressedU =
            if (state.nightWindow && decision.bindingLimit == "nightDeadband" &&
                (decision.insulinReqU ?: 0.0) > 0.0
            ) decision.insulinReqU ?: 0.0 else 0.0

        // 2.0 (Stufe 1, K1): ohne Prognose-Sammler traegt der Bericht nur noch
        // die Wende-Klassifikation.
        val turnResponseShadow = TurnResponseShadow.Report(turnClassification)
        // Konsolidierung 2.0: die Fortschreibung des Abwaerts-Uebertrags (Phase A) ist mit dem Fundament entfallen.

        val primeWindowOpen = mealMarkerActive && markerTs > 0 &&
            computeTs - maxOf(markerTs, episodes.primeWindowStartTs) < PrimeRelease.WINDOW_MIN * 60_000L &&
            computeTs - markerTs < PrimeRelease.WALL_CEILING_MIN * 60_000L

        // ---- 5 Kanal -------------------------------------------------------
        // Audit R95 NEU-05: die PROZESSIERTE Sicht inkl. konvertierter
        // Extended-Boli - erst damit ist der FAKE_EXTENDED-Vertrag der
        // TbrPolicy (nur lesen, nie ersetzen; C8-SMB-Sperre) erreichbar.
        // Gelesen wird sie OBEN vor der Basal-Grundregel - eine Sicht, ein
        // Zyklus.
        // ---- PHASE 1 DES LEBENSZYKLUS (Review-P1.1) ---------------------
        //
        // `tbrSicht`, `aapsBasis`, `sicherheitsDeckel` und `wunschGeklemmt`
        // stehen jetzt WEITER OBEN - der Basalzustand muss feststehen, bevor
        // das Teilstufen-Flag ueber den Bolus urteilt.
        val wunschIstProfil = partialAktiv && PartialTbrOwnership.klassifiziere(
            rateUPerH = wunschGeklemmt,
            durationMin = TbrPolicy.Config(basalStepUPerH = pumpe.basalStepUPerH).defaultDurationMin,
            scheduledBasalUPerH = aapsBasis,
            basalStepUPerH = pumpe.basalStepUPerH,
            ausgegeben = true,
        ) == PartialTbrOwnership.Wirkung.CANCEL_TO_PROFILE
        val ownStep = PartialTbrOwnership.advance(
            state = episodes.ownPartialTbr,
            view = tbrSicht,
            nowTs = computeTs,
            basalStepUPerH = pumpe.basalStepUPerH,
            wantProfile = wunschIstProfil,
            sicherheitsDeckelUPerH = sicherheitsDeckel,
            // Der WUNSCH dieses Zyklus - der Lebenszyklus entscheidet, ob
            // daraus ein Kommando werden darf. Ohne diese Sperre forderte
            // die Tabelle bei unsichtbarer TBR jede Minute erneut an, und
            // die Bestaetigungsfrist begann jedes Mal neu.
            wunschRate = if (partialAktiv) partialRateUPerH else null,
            // Die Teilstufe ist vorbei, sobald sie in diesem Zyklus nicht
            // mehr aktiv ist - egal ob durch Rueckfall, Latch-Freigabe oder
            // ausgeschalteten Schalter.
            wantEnd = !partialAktiv,
        )

        val combinedNormal = FuseTbrTranslator.combine(
            decision = decision,
            current = currentTbr,
            latchZeroOnly = zeroLatchUebersteuert,
            smbSchalterAus = !smbSchalterAnThisCycle,
            scheduledBasalUPerH = profile.getBasal(computeTs),
            // Der Anteil gilt NUR in der Teilstufe; sonst 0, und die
            // Tabelle rechnet dann bitgleich wie bisher.
            partialRateUPerH = if (partialAktiv) partialRateUPerH else 0.0,
            // DER LEBENSZYKLUS DER EIGENEN TEIL-TBR (Review-P1.1).
            //
            // ZWEIPHASIG, und die Reihenfolge ist der Punkt: erst wird der
            // Zustand fortgeschrieben (Bestaetigung, Frist, Backoff), DANN
            // fuehrt die Tabelle das Ergebnis aus. Umgekehrt haette der
            // Nachweis vom Ergebnis desselben Zyklus abgehangen, den er
            // mitbestimmt.
            endOwnPartial = ownStep.sendCancel,
            ownPartialHeld = ownStep.smbBlocked,
            // Ohne diese Weitergabe bliebe der Riegel im Translator stehen:
            // `applyBlock` nullt den SMB anhand des Blockgrundes, und den
            // setzt die Tabelle. Der Fix im Runner allein waere wirkungslos.
            ohneAktion = teilstufeOhneAktion,
            suppressPartialSet = !ownStep.allowSet,
            ownPartialConfirmed = ownStep.state.confirmedRunning != null,
            allowProfileCancel = ownStep.sendCancel,
            pumpBaseBasalUPerH = pumpe.baseBasalRateUPerH,
            cfg = TbrPolicy.Config(
                basalStepUPerH = pumpe.basalStepUPerH,
                // Toni 15.08.: die Null sofort verlassen, sobald ihr Grund weg
                // ist - sonst baut sich zuviel negatives Basal auf, und das
                // finanziert ueber die Bedarfsseite die Morgen-SMBs.
                endZeroWhenReasonGone = cfg.endZeroWhenReasonGone,
            ),
            fault = if (tempBasalFallback) TbrPolicy.FaultCode.TEMP_BASAL_FALLBACK else TbrPolicy.FaultCode.NONE,
            pumpBusy = pumpBusy(),
            // Der Nachweis wird HIER gefuehrt, weil nur hier alles drei
            // bekannt ist: der Block dieses Zyklus, der Ledger-Hold (den der
            // Block nicht mittraegt) und das Rebound-Fenster.
            protectionCleared = FuseTbrTranslator.reasonGone(decision, ledgerView.hold, state.reboundWindow),
            endZeroAttempts = endZeroFehlversuche,
        )

        // ---- LANGSAMER KORREKTURKANAL (Toni 20.10.2026) -----------------
        //
        // Er legt sich NACH der normalen Kombination darueber und nur, wenn er beteiligt ist
        // (FuseTbrTranslator.ueberlagereLangsamenKanal) - ausgeschaltet bleibt alles bitgleich. Einstieg und Stopp
        // kommen aus dem gemessenen Verlauf. Guard, Schwanz und Exposition zu ueberstimmen ist sein Zweck. Harte Sperren
        // sind gemessene Lagen und Technik, dazu seit 21.10. (Toni, mit dem Einstieg ohne Wartezeit): eine Schutz-Null
        // des Normalpfads - faellt der BG mit zu viel Bolus an Bord, endet der Kanal sofort und die Null geht hinaus -
        // und das Rebound- und Nacht-Totband, genau wie es fuer den SMB gilt.
        val slowBasal = profile.getBasal(computeTs)
        signal.q1.takeIf { it.isFinite() }?.let { q -> slowQ1Verlauf.addLast(signal.sourceTs to q) }
        while (slowQ1Verlauf.isNotEmpty() && signal.sourceTs - slowQ1Verlauf.first().first > SLOW_VERLAUF_MAX_MIN * 60_000L)
            slowQ1Verlauf.removeFirst()
        val slowZiel = signal.sourceTs - cfg.slowChannel.entryMin * 60_000L
        val slowEinstiegVorher = slowQ1Verlauf
            .filter { abs(it.first - slowZiel) <= SLOW_EINSTIEG_TOLERANZ_MIN * 60_000L }
            .minByOrNull { abs(it.first - slowZiel) }?.second
        // DIE TOTBAENDER WIE BEIM SMB (Toni 21.10.): Rebound- UND Nacht-Totband in genau der Rechnung des Reglers
        // (FuseController -> NightWindow.effectiveDeadbandMgdl) - dieselben Eingaben, dieselben Ausnahmen (Marker,
        // Evidenz im Rebound, Kredit im Mahlzeitfenster bei Nacht), derselbe Anker (q1, s. bgAtAnchor). Der groessere
        // Grund gilt; keine eigene, feste Nachtgrenze. Es sperrt Einstieg UND Fortsetzung - den SMB beruehrt es hier
        // nicht, der hat seine eigene, gleiche Pruefung im Regler.
        val slowBand = NightWindow.effectiveDeadbandMgdl(
            reboundWindow = state.reboundWindow,
            reboundDeadbandMgdl = state.reboundDeadbandMgdl,
            isNight = state.nightWindow,
            nightDeadbandMgdl = state.nightDeadbandMgdl,
            markerBoost = state.markerBoost,
            reboundOverrideByEvidence = reboundOverrideErlaubt,
            nightOverrideByEvidence = nachtOverrideErlaubt,
            // Das Korrektur-Totband gilt NUR fuer den SMB des Normalwegs. Der Kanal hat seine eigene Schwelle
            // (Einstellung "Kanal: Schwelle") und bleibt davon unberuehrt.
            correctionDeadbandMgdl = 0.0,
        )
        // Benannt wie im Regler (bindingLimit reboundDeadband / nightDeadband).
        val slowBandGrund =
            if (state.reboundWindow && slowBand == state.reboundDeadbandMgdl) "REBOUND_DEADBAND" else "NIGHT_DEADBAND"
        val slowHart = when {
            tempBasalFallback -> "TEMP_BASAL_FALLBACK"
            step.health != Health.READY -> "SIGNAL_NOT_READY"
            measuredLow -> "MEASURED_LOW"
            descentRisk.active -> "DESCENT_RISK"
            decision.tbr == FuseController.TbrAction.ZERO_TEMP -> "SAFETY_ZERO"
            slowBand > 0.0 && signal.q1 < state.targetMgdl + slowBand -> slowBandGrund
            ledgerView.hold -> "LEDGER_HOLD"
            currentTbr?.sourceType == TbrPolicy.SourceType.FAKE_EXTENDED -> "FAKE_EXTENDED"
            !gate.allowed -> "PUMP_GATE_CLOSED"
            else -> null
        }
        // Die Kanal-TBR, die die Pumpe JETZT als unsere fuehrt - nur aus belastbarer Sicht.
        val slowLauf = if (tbrSicht is PartialTbrOwnership.View.Authoritative)
            listOfNotNull(slowOwnTbr.pendingRequest, slowOwnTbr.confirmedRunning)
                .firstOrNull { PartialTbrOwnership.matches(it, currentTbr, computeTs, pumpe.basalStepUPerH) }
        else null
        // DER GEMEINSAME BEDARF VOR DEN SPERREN: dieselbe Formel wie im Regler, aus derselben Mittelbahn am
        // Freigabehorizont - IOB, Transport und der geplante Kanal-Rest stehen darin zeitabhaengig. null, wenn der
        // Zyklus vor der Bahn endete. TONI 03.11.2026: das Konto zaehlt hier nur, solange die Mahlzeit steigt
        // (FuseController.slowChannelDemandU) - sonst ging es in gesperrten Zyklen am Guard vorbei.
        val slowMahlzeitSteigt = ekZyklus?.mahlzeitSteigt == true
        val slowBedarfU = baseDecision.predAtReleaseMgdl?.let {
            FuseController.slowChannelDemandU(
                FuseController.normalDemandU(it, state.targetMgdl, state.isfMgdlPerU),
                FuseController.accountDemandU(ekBedarfU),
                mealRising = slowMahlzeitSteigt,
            )
        }
        // Fuer den Trail: der Kontobedarf, den der Kanal in diesem Zyklus nicht las, weil die Mahlzeit nicht steigt.
        val slowKontoGehaltenU = ekBedarfU?.takeIf { !slowMahlzeitSteigt && it.isFinite() && it > 0.0 }
        // TONI 27.10.2026: nachts (eigene Zeiten, ab Werk 22-6 Uhr) rechnet der Kanal mit dem Nachtfaktor als
        // Obergrenze, wenn einer gesetzt ist.
        val slowSekunden = MidnightTime.secondsFromMidnight(signal.sourceTs, SystemTimeZone.current())
        val slowEinstellung = cfg.slowChannel.atTime(slowSekunden)
        val slowSchritt = SlowCorrectionChannel.step(
            settings = slowEinstellung,
            input = SlowCorrectionChannel.Input(
                nowTs = computeTs,
                q1Mgdl = signal.q1,
                q1EntryAgoMgdl = slowEinstiegVorher,
                trendMgdlPerMin = signal.ukfRatePerMin,
                // DIESELBE Zahl wie die uebrigen Headrooms: zurueckgehaltenes Basal schafft keinen Spielraum
                // (capIobU), und ein SMB auf dem Transportweg zaehlt schon mit.
                iobU = state.capIobU + transportModelledU,
                maxIobU = state.maxIobU,
                scheduledBasalUPerH = slowBasal,
                basalStepUPerH = pumpe.basalStepUPerH,
                hardStop = slowHart,
                // Der SMB dieses Zyklus zaehlt zuerst - im Restbedarf und in maxIOB; die Kanal-TBR laeuft nebenher und
                // sinkt an der Grenze abgestuft; den SMB fasst der Kanal nie an.
                smbThisCycleU = combinedNormal.decision.smbU,
                demandU = slowBedarfU,
                plannedRemainderU = slowGeplantU,
                active = !slowOwnTbr.leer || slowOwnTbr.ending != null,
                // Auch eine laufende Basal-Ruecknahme der Bilanz ist ein eigener Basalvorgang: erst wenn sie beendet ist,
                // stellt der Kanal (beide zugleich gibt es nicht - die Ruecknahme braucht G < 0, der Kanal eine offene Luecke).
                otherOwnBasalActive = partialAktiv || !episodes.ownPartialTbr.leer || episodes.ownPartialTbr.ending != null ||
                    !episodes.mealWithdrawalTbr.leer || episodes.mealWithdrawalTbr.ending != null,
                runningRateUPerH = slowLauf?.rateUPerH,
                runningRemainingMin = slowLauf?.let { currentTbr?.remainingMin },
                // Die gemeinsame Bilanz der Rechner-Mahlzeit als Luecke: der Zusatz eines Blocks ist hoechstens G minus
                // den SMB dieses Zyklus. `null` ohne Rechner-Mahlzeit - dann wie bisher.
                coverageGapU = bilanz?.ergebnis?.balanceU,
            ),
            memory = slowMemory.let { m ->
                // Toni 26.10.: nach einem Neustart steht der Fall-Stopp nur noch im Ledger - zurueckholen, sonst stiege
                // der Kanal im Fall unter der gewoehnlichen Einstiegsregel wieder ein. Die Einstiegszeit beginnt wie
                // bisher neu (sichere Richtung); eine Luecke seit dem gespeicherten Zyklus beendet den Stopp im Schritt.
                if (m.lastTs == 0L && episodes.slowChannelFallStoppedTs > 0L)
                    m.copy(fallStopped = true, lastTs = episodes.slowChannelFallStoppedTs)
                else m
            },
        )
        slowMemory = slowSchritt.memory
        episodes.slowChannelFallStoppedTs = if (slowMemory.fallStopped) slowMemory.lastTs else 0L
        slowLedger = SlowCorrectionChannel.book(
            ledger = slowLedger,
            nowTs = computeTs,
            runningRateUPerH = slowLauf?.rateUPerH,
            runningSetAtTs = slowLauf?.setAtTs ?: 0L,
            runningRemainingMin = slowLauf?.let { currentTbr?.remainingMin },
            scheduledBasalUPerH = slowBasal,
            newEpisode = slowSchritt.reason == SlowCorrectionChannel.Reason.START,
        )
        // AAPS kappt jede Rate selbst (Hard-Limit, Pumpe, Rasterabrundung). Angefordert und als eigene Kennung
        // gebucht wird nur, was AAPS auch wirklich einstellt - sonst passte die Kennung nie zur Pumpe, und der
        // Lebenszyklus gaebe nach drei Versuchen auf.
        val slowRate = if (slowSchritt.want)
            runCatching { basalGrenzeThisCycle(slowSchritt.rateUPerH, profile) }.getOrDefault(slowSchritt.rateUPerH)
        else 0.0
        // Mindestens einen Basalschritt ueber dem Profilbasal UND ueber der Basis, mit der AAPS entscheidet: naeher
        // daran fuehrt LoopPlugin eine Rate als Abbruch aus, nicht als Setzen.
        val slowWill = slowSchritt.want && slowRate - maxOf(slowBasal, aapsBasis) >= pumpe.basalStepUPerH - 1e-9
        val slowOwnStep = PartialTbrOwnership.advance(
            state = slowOwnTbr,
            view = tbrSicht,
            nowTs = computeTs,
            basalStepUPerH = pumpe.basalStepUPerH,
            wunschRate = if (slowWill) slowRate else null,
            wantEnd = !slowWill,
        )
        // DIE GEMEINSAME GRENZE fuer Zyklen ohne Kanal-Kommando: maxIOB minus IOB, Transport und dem geplanten Rest der
        // Kanal-TBR nach diesem Fortschreiben - wieder die Huelle aus bestaetigtem Block und offener Anforderung: nur
        // tatsaechlich verfuegbarer Spielraum, solange die Pumpe eine Absenkung nicht zeigt.
        val slowRestU = SlowCorrectionChannel.plannedEnvelope(slowBloecke(slowOwnStep.state), computeTs, slowBasal).sumOf { it.second }
        val slowSmbRaumU = state.maxIobU - (state.capIobU + transportModelledU) - slowRestU
        val slowUeberlagert = FuseTbrTranslator.ueberlagereLangsamenKanal(
            normal = combinedNormal,
            want = slowWill,
            rateUPerH = slowRate,
            own = slowOwnStep,
            current = currentTbr,
            pumpBusy = pumpBusy(),
            basalStepUPerH = pumpe.basalStepUPerH,
            smbRaumU = slowSmbRaumU,
            bolusStepU = pumpe.bolusStepU,
        )
        // ---- DIE BASAL-RUECKNAHME DER RECHNER-MAHLZEIT (Entwurf B, Toni 05.11.2026: Grundfunktion) ------------------
        // Ist G < 0 und r unter der Rampen-Unterkante, nimmt FUSE Basal zurueck - ein KANDIDAT fuer "Anstieg vorbei", kein
        // belegtes Mahlzeitende: ein 30-min-Befehl, der hoechstens die Ueberdeckung nimmt und nie unter einen Pumpenschritt
        // geht ([MealBalance.withdrawal]). Die echte Null bleibt der Schutz-Null. Vorrang haben Schutz-Null, Null-Riegel
        // und Teilstufe, dann der langsame Kanal; eine fremde TBR bleibt unberuehrt. Ueber denselben Teil-TBR-Lebenszyklus
        // wie Teilstufe und Kanal, mit eigenem, restartfestem Nachweis.
        val rueckLauf = if (tbrSicht is PartialTbrOwnership.View.Authoritative)
            listOfNotNull(episodes.mealWithdrawalTbr.pendingRequest, episodes.mealWithdrawalTbr.confirmedRunning)
                .firstOrNull { PartialTbrOwnership.matches(it, currentTbr, computeTs, pumpe.basalStepUPerH) }
        else null
        val rueckSperre = when {
            tempBasalFallback -> "TEMP_BASAL_FALLBACK"
            step.health != Health.READY -> "SIGNAL_NOT_READY"
            ledgerView.hold -> "LEDGER_HOLD"
            !gate.allowed -> "PUMP_GATE_CLOSED"
            currentTbr != null && rueckLauf == null -> RUECK_FREMD
            else -> null
        }
        // Ist die Lage unklar (Sicht, Signal, Ledger, Pumpentor), wird gehalten statt beendet: eine laufende eigene
        // Absenkung laeuft bis zu ihrem Ende weiter - weniger Insulin, nie mehr -, neu gestellt wird nichts.
        val rueckHalten = rueckSperre != null && rueckSperre != RUECK_FREMD
        // ZWEI ZAHLEN, ZWEI FRAGEN - wie bei der Teilstufe: wie viel WIRKLICH wegfaellt, rechnet gegen die AAPS-Aktionsbasis
        // (`pump.baseBasalRate`, das gaebe die Pumpe ohne TBR ab); gestellt wird nur eine Rate, die mindestens einen
        // Pumpenschritt unter ihr UND unter dem Profilbasal liegt. Gegen das Profil allein gerechnet konnte eine
        // "Absenkung" bei niedrigerer Pumpenbasis ueber ihr liegen (mehr Insulin) und bei hoeherer mehr wegnehmen als die
        // Ueberdeckung.
        val rueckDecke = minOf(aapsBasis, slowBasal) - pumpe.basalStepUPerH + 1e-9
        val rueckWunsch = MealBalance.withdrawal(
            MealBalance.WithdrawalInput(
                balanceU = bilanz?.ergebnis?.balanceU,
                driveMgdlPerMin = signal.rSigned ?: Double.NaN,
                rampLowMgdlPerMin = cfg.riseRampLowR,
                channelActive = slowWill || slowUeberlagert.acted || !slowOwnStep.state.leer || slowOwnStep.state.ending != null,
                protectiveZeroActive = decision.tbr == FuseController.TbrAction.ZERO_TEMP || episodes.zeroLatch.active ||
                    partialAktiv || !ownStep.state.leer || ownStep.state.ending != null,
                scheduledBasalUPerH = aapsBasis,
                basalStepUPerH = pumpe.basalStepUPerH,
            ),
        )
        // Gestellt wird nur ohne Sperre und nur eine Rate, die AAPS auch als Absenkung ausfuehrt (unter seiner Basis) und
        // die auch unter dem Profilbasal liegt.
        val rueckGewollt = rueckWunsch.rateUPerH?.takeIf { rate ->
            rueckSperre == null && rate <= rueckDecke && PartialTbrOwnership.klassifiziere(
                rateUPerH = rate,
                durationMin = MealBalance.COMMAND_MIN,
                scheduledBasalUPerH = aapsBasis,
                basalStepUPerH = pumpe.basalStepUPerH,
                ausgegeben = true,
            ) == PartialTbrOwnership.Wirkung.SET_PARTIAL
        }
        // DER TAKT ([MealBalance.COMMAND_STEP_MIN]): laeuft schon eine eigene Absenkung, aendert sie ihre Rate erst im
        // geprueften Takt - sofort nur, wenn ihr restlicher Entzug ueber der Grenze laege oder sie keine Absenkung mehr ist
        // (die Basis hat sich geaendert). Das Ende geht immer sofort.
        val rueckRate = rueckGewollt?.let { wunsch ->
            val lauf = rueckLauf ?: return@let wunsch
            val seitBefehlMin = (computeTs - lauf.setAtTs) / 60_000.0
            val haeltGrenze = lauf.rateUPerH <= rueckDecke && MealBalance.holdsLimit(
                lauf.rateUPerH, (currentTbr?.remainingMin ?: 0).toDouble(), aapsBasis, rueckWunsch.limitU,
            )
            if (haeltGrenze && seitBefehlMin < MealBalance.COMMAND_STEP_MIN) lauf.rateUPerH else wunsch
        }
        val rueckOwnStep = PartialTbrOwnership.advance(
            state = episodes.mealWithdrawalTbr,
            view = tbrSicht,
            nowTs = computeTs,
            basalStepUPerH = pumpe.basalStepUPerH,
            wunschRate = rueckRate,
            wantEnd = rueckRate == null && !rueckHalten,
        )
        // Ein Kommando je Zyklus: hat der Kanal die Ausgabe bestimmt, bleibt die Ruecknahme in diesem Zyklus still.
        val rueckUeberlagert = if (slowUeberlagert.acted) FuseTbrTranslator.SlowOverlay(slowUeberlagert.result, acted = false)
        else FuseTbrTranslator.ueberlagereRuecknahme(
            normal = slowUeberlagert.result,
            want = rueckRate != null,
            rateUPerH = rueckRate ?: 0.0,
            own = rueckOwnStep,
            current = currentTbr,
            pumpBusy = pumpBusy(),
            basalStepUPerH = pumpe.basalStepUPerH,
        )
        val combined = rueckUeberlagert.result
        // Gebucht wird in BEIDEN Lebenszyklen nur, was wirklich hinausging: ein vom Kanal ersetztes oder
        // unterdruecktes Normalkommando darf die Teilbasal-Kennung nicht bewegen, und ein Normalkommando ist nie
        // eine Kanal-Kennung - ausser der durchgelassenen Null, die die Kanal-TBR beendet.
        val normalKommandoRaus = combined.request === combinedNormal.request
        slowOwnTbr = run {
            val req = combined.request
            val wirkung = PartialTbrOwnership.klassifiziere(
                rateUPerH = req?.rateUPerH,
                durationMin = req?.durationMin,
                scheduledBasalUPerH = aapsBasis,
                basalStepUPerH = pumpe.basalStepUPerH,
                ausgegeben = gate.allowed && req != null && slowUeberlagert.acted,
            )
            PartialTbrOwnership.buche(
                slowOwnStep.state, wirkung, req?.rateUPerH ?: 0.0, req?.durationMin ?: 0, computeTs, pumpe.basalStepUPerH,
            )
        }
        slowExportThisCycle = if (!cfg.slowChannel.enabled && slowOwnStep.state.leer && slowOwnStep.state.ending == null && !slowUeberlagert.acted) null
        else {
            SlowChannelExport(
                enabled = cfg.slowChannel.enabled,
                want = slowWill,
                reason = slowSchritt.reason.name,
                // Wollte der Kanal, aber die AAPS-Grenzen (etwa ein niedriges Max-Basal) liessen keinen ganzen
                // Basalschritt ueber dem Profil uebrig: benannt, sonst stuende START ohne Kommando im Trail.
                detail = if (slowSchritt.want && !slowWill) "AAPS_BASAL_LIMIT" else slowSchritt.detail,
                rateUPerH = slowRate,
                extraUPerH = max(0.0, slowRate - slowBasal),
                highForMin = slowSchritt.highForMin,
                stage = slowSchritt.stage,
                demandU = slowBedarfU,
                accountHeldU = slowKontoGehaltenU,
                plannedRemainderU = slowGeplantU,
                smbThisCycleU = combinedNormal.decision.smbU,
                phase = PartialTbrOwnership.anzeige(slowOwnStep.copy(state = slowOwnTbr)).name,
                acted = slowUeberlagert.acted,
                command = if (slowUeberlagert.acted) combined.reason.substringBefore('|') else null,
                smbCutU = slowUeberlagert.smbCutU,
                smbRoomU = slowSmbRaumU,
                reservedU = slowLedger.reservedU,
                deliveredU = slowLedger.deliveredU,
                cancelledU = slowLedger.cancelledU,
                factor = slowEinstellung.factor,
                thresholdMgdl = cfg.slowChannel.thresholdMgdl,
                entryMin = cfg.slowChannel.entryMin,
                factorSource = if (cfg.slowChannel.nightAt(slowSekunden)) "NIGHT" else "DAY",
            )
        }
        // Der Nachweis der Ruecknahme bucht wie die anderen nur, was sie selbst hinausgab - oder die durchgelassene Null,
        // die ihre Absenkung beendet.
        episodes.mealWithdrawalTbr = run {
            val req = combined.request
            val wirkung = PartialTbrOwnership.klassifiziere(
                rateUPerH = req?.rateUPerH,
                durationMin = req?.durationMin,
                scheduledBasalUPerH = aapsBasis,
                basalStepUPerH = pumpe.basalStepUPerH,
                ausgegeben = gate.allowed && req != null && rueckUeberlagert.acted,
            )
            PartialTbrOwnership.buche(
                rueckOwnStep.state, wirkung, req?.rateUPerH ?: 0.0, req?.durationMin ?: 0, computeTs, pumpe.basalStepUPerH,
            )
        }
        mealBalanceExportThisCycle = if (bilanz == null && rueckOwnStep.state.leer && rueckOwnStep.state.ending == null &&
            !rueckUeberlagert.acted
        ) null else MealBalanceExport(
            markerTs = episodes.mealBalance?.authId ?: 0L,
            minutesSinceMarker = bilanz?.minutenSeitMarker,
            balanceU = bilanz?.ergebnis?.balanceU,
            smbCapU = bilanz?.smbGrenzeU,
            smbBeforeCapU = decisionVorBilanz.smbU.takeIf { decisionVorZeroLatch.bindingLimit == MEAL_BALANCE_BINDING },
            announcedActive = bilanz?.ergebnis?.announcedActive == true,
            immediateRestU = bilanz?.ergebnis?.immediateRestU,
            eCarbsG = bilanz?.eCarbsG,
            eCarbsRestU = bilanz?.ergebnis?.eCarbsRestU,
            confirmation = bilanz?.ergebnis?.confirmation,
            weight = bilanz?.ergebnis?.weight,
            inheritedFrom = bilanz?.ergebnis?.earlier?.map { it.originAuthId }.orEmpty(),
            inheritedECarbsG = bilanz?.ergebnis?.earlier?.takeIf { it.isNotEmpty() }?.sumOf { it.eCarbsG },
            inheritedRestU = bilanz?.ergebnis?.earlier?.takeIf { it.isNotEmpty() }?.sumOf { it.restU },
            inheritedCountedU = bilanz?.ergebnis?.earlier?.takeIf { it.isNotEmpty() }?.sumOf { it.weight * it.restU },
            episodeIobU = bilanz?.episodeIobU,
            observedU = bilanz?.beobachtetU,
            withdrawalWantedUPerH = rueckWunsch.rateUPerH,
            withdrawalRateUPerH = rueckRate,
            withdrawalLimitU = rueckWunsch.limitU,
            overcoverageU = rueckWunsch.overcoverageU,
            withdrawalReason = rueckWunsch.reason?.name,
            withdrawalBlock = rueckSperre,
            phase = PartialTbrOwnership.anzeige(rueckOwnStep.copy(state = episodes.mealWithdrawalTbr)).name,
            acted = rueckUeberlagert.acted,
            command = if (rueckUeberlagert.acted) combined.reason.substringBefore('|') else null,
        )

        // BACKOFF FORTSCHREIBEN (Medtrum-Auflage). Der Erfolg eines Abbruchs
        // ist erst im NAECHSTEN Zyklus sichtbar - er steht in `current`, also
        // in der laufenden TBR, die AAPS uns liefert. Deshalb hier:
        //
        //  laeuft keine Null mehr  -> der Abbruch hat gewirkt, Zaehler zurueck
        //  Abbruch angefordert     -> hochzaehlen; wirkt er, faellt der
        //                             Zaehler im naechsten Zyklus von selbst
        //  sonst                   -> zuruecksetzen (die Lage hat sich
        //                             geaendert, ein alter Fehlversuch soll
        //                             den naechsten echten Anlauf nicht
        //                             blockieren)
        val laeuftNull = currentTbr?.let { TbrPolicy.isZeroRate(it.absoluteRateUPerH, pumpe.basalStepUPerH) } == true

        // ---- PHASE 2: BUCHEN, WAS TATSAECHLICH IN DIE QUEUE GING --------
        //
        // Nicht der Wunsch bewegt den Zustand, sondern das Kommando. Ein
        // unterdruecktes Duplikat aendert `setAtTs` deshalb NICHT - genau
        // daran haengt, dass die Bestaetigungsfrist ueberhaupt ablaufen
        // kann und CONFIRM_TIMEOUT je greift.
        var letzteWirkung: PartialTbrOwnership.Wirkung? = null
        episodes.ownPartialTbr = run {
            // Hat der langsame Kanal die Ausgabe bestimmt, ging das Normalkommando nicht hinaus (s. oben).
            val req = if (normalKommandoRaus) combined.request else null
            // DIE EFFEKTIVE WIRKUNG, nicht der Wunsch (Review-P0-2):
            //  - `gate.allowed` entscheidet, ob das Kommando ueberhaupt in
            //    die APSResult-Ausgabe kommt (FuseRtBuilder streicht es
            //    sonst) - ein gestrichener Wunsch darf nichts bewegen;
            //  - eine Rate innerhalb eines Basalschritts um das Profilbasal
            //    fuehrt LoopPlugin als ABBRUCH aus, nicht als Setzen. Die
            //    Guard-Suche liefert genau das haeufig, weil sie am
            //    Profilbasal gedeckelt ist.
            val wirkung = PartialTbrOwnership.klassifiziere(
                rateUPerH = req?.rateUPerH,
                durationMin = req?.durationMin,
                // DIESELBE Basis wie AAPS und wie die Tabelle - sonst
                // urteilen Klassifikation und Ausfuehrung verschieden.
                scheduledBasalUPerH = aapsBasis,
                basalStepUPerH = pumpe.basalStepUPerH,
                ausgegeben = gate.allowed && req != null,
            )
            letzteWirkung = wirkung.takeIf { it != PartialTbrOwnership.Wirkung.NO_REQUEST }
            PartialTbrOwnership.buche(
                ownStep.state, wirkung,
                req?.rateUPerH ?: 0.0, req?.durationMin ?: 0,
                computeTs, pumpe.basalStepUPerH,
            )
        }

        // ---- LAUFENDE NULLPHASEN-BILANZ (rein beobachtend) ---------------
        // Vertrag Punkt 1 des Recovery-Bauauftrags: waehrend JEDER Nullphase
        // das tatsaechlich ausgelassene Profilbasal erfassen - markerlos, mit
        // den drei Zeitklassen (gesamt / ohne Schutzgrund / ohne Grund und
        // nicht fallend). Kein Dosierpfad liest das; insbesondere ist
        // omittedU KEIN Budget - die fehlende Basalwirkung steht bereits im
        // negativen Basal-IOB, eine zweite Verwendung waere Doppelzaehlung.
        run {
            val grundLiegtAn = lowThreatResult.verdict != LowThreatGate.Verdict.NONE
            val neu = BasalGapRechner.zeroTally(
                vorher = episodes.zeroTally,
                nowTs = computeTs,
                zeroActive = laeuftNull,
                scheduledBasalUph = profile.getBasal(computeTs),
                reasonPresent = grundLiegtAn,
                fallRatePerMin = lowThreatResult.fallRatePerMin,
            )
            // Das ENDE der Phase konserviert die Bilanz: der interessante
            // Vergleich (wieviel lief ohne Grund) ist erst danach moeglich,
            // und der laufende Stand ist dann schon weg.
            if (neu == null) episodes.zeroTally?.let { episodes.lastZeroTally = it }
            episodes.zeroTally = neu
        }

        // KI-210: gezaehlt wird nur ein TATSAECHLICH ausgegebener Abbruch, und
        // der Deckel haelt fuer die laufende Null. Vorher setzte der
        // Backoff-Zyklus selbst den Zaehler zurueck (sein Grund ist nicht
        // END_ZERO_REASON) - danach folgten wieder volle Versuchsreihen; und
        // ein Zyklus mit belegter Pumpe zaehlte ueber den angehaengten
        // Grundtext ("PUMP_BUSY|...") als Versuch, obwohl kein Kommando
        // hinausging. Belegte Pumpe und Backoff lassen den Zaehler stehen; ein
        // anderer Grund beginnt wie bisher eine neue Folge, eine beendete Null
        // setzt ihn zurueck.
        endZeroFehlversuche = when {
            !laeuftNull -> 0
            combined.request != null && combined.reason.contains(TbrPolicy.END_ZERO_REASON) ->
                endZeroFehlversuche + 1
            combined.reason.contains(TbrPolicy.END_ZERO_REASON) ||
                combined.reason.contains(TbrPolicy.END_ZERO_BACKOFF_REASON) -> endZeroFehlversuche
            else -> 0
        }

        // GATE-WIRKSAME Menge (Audit R95, Fix 3): Huellen und Bilanz belasten
        // nur, was nach TBR-Tabelle (smbBlocked) UND Pumpen-Gate wirklich
        // hinausgeht. Vorher zaehlte der Vor-Combine-Wert - ein blockierter
        // Zyklus belastete die Huelle, ohne dass eine Einheit floss
        // (Zaehlfalle rowId, 06.08.).
        val actuatedU = if (gate.allowed) combined.decision.smbU else 0.0
        // HCL Stufe 2 (Codex): die Menge, die ALLEIN die Mahlzeitanrechnung freigab - die Endmenge abzueglich der
        // groessten, die Guard und Schwanz ohne Anrechnung getragen haetten. Nur Trail, dosierneutral.
        val hclNurDurchAnrechnungU = if (hclBahnen == null || actuatedU <= 0.0) 0.0 else {
            val ohneTragbarU = if (vetoOhneHcl(actuatedU) == null) actuatedU
            else groessteBestehendeMenge(actuatedU, bolusStep) { vetoOhneHcl(it) == null }
            kotlin.math.max(0.0, actuatedU - ohneTragbarU)
        }
        val buchung = buche(
            episodes, actuatedU, primeWindowOpen, onset.active, mealMarkerActive,
            mealPowerActive = dosingCtx.mealAuthorized, sourceTs = signal.sourceTs,
            evidenceEpisodeId = evidenceEpisodeId,
        )
        // KEINE NEUBUCHUNG UNBEKANNTEN BUDGETS (Toni): ist im Rueckfall ohne Konto Insulin hinausgegangen, bucht diese
        // Autorisierung kein Konto mehr - es kennte den Verbrauch nicht (s. `ekGilt`).
        if (kontoRueckfall && actuatedU > 0.0) ekRueckfallGeliefertFuerAuth = ekVorschau.authorizationId

        // RESERVIERT, NICHT ENDGUELTIG (11.08.). Oben ist gegen das PUMPEN-Gate
        // gebucht - das PUBLIKATIONS-Gate laeuft erst im Plugin und kann die
        // Menge noch entfernen (fehlende Vollsicht, Persistenzfehler,
        // Epochensperre). Bis dahin ist diese Belastung eine Reservierung.
        //
        // Sofort belasten und danach aufloesen, nicht umgekehrt: ein Absturz
        // zwischen hier und dem Gate laesst die Belastung stehen (konservativ),
        // waehrend eine nachgelagerte Buchung dann ganz entfiele - Budget frei,
        // Insulin draussen.
        episodes.pendingReservation =
            if (actuatedU > 0.0) app.aaps.fuse.plugin.ledger.EpisodeBudgets.Reservation(
                computeTs = computeTs,
                amountU = actuatedU,
                prime = primeWindowOpen,
                onset = onset.active,
                mealTs = if (buchung.mealGebucht) signal.sourceTs else 0L,
                correctionTs = if (buchung.korrekturGebucht) signal.sourceTs else 0L,
                // MIT DER AUTORISIERUNG: ein spaeter bewiesenes Nicht-Senden
                // aus einer widerrufenen Autorisierung darf die neue Huelle
                // nicht entlasten.
                authId = episodes.markerAuth?.id,
            ) else null
        val mealStats = mealStatsOf(episodes, markerTs, computeTs)

        val computeDurationMs = dateUtil.now() - computeTs
        // Punkt-2-/Status-Fix (Review 29.08. spaet): die ANGEFORDERTE
        // Quelle wird aus den VOR-Gate-Stufen abgeleitet (letzte hebende
        // Absicht); die finale Quelle unten nullt auf NONE, wenn final
        // nichts herausgeht. Der typisierte SMB-Status kommt aus SmbStatus
        // (reine Ableitung, when-ohne-else ueber Block).
        // Konsolidierung 2.0: die Quellen des Sofortanteils, der Ruhe-Pfade (MEAL_UPFRONT, CALM_BATCH,
        // CALM_DEMAND), der Sofort-Freigabe (PRIME) und der Aufschub-Freigabe (DEFERRED_RELEASE) sind entfallen.
        val exposureRequestedSourceWert = when {
            livenessLiftU > 0.0 -> app.aaps.fuse.core.controller.ExposureGate.FinalSource.LIVENESS
            decisionVorEndpruefung.grant != null && decisionVorEndpruefung.smbU > 0.0 ->
                when (decisionVorEndpruefung.grant!!.source) {
                    app.aaps.fuse.core.controller.AuthorizedLift.Source.EXPECTATION -> app.aaps.fuse.core.controller.ExposureGate.FinalSource.EXPECTATION
                }
            subStep.releaseU > 0.0 -> app.aaps.fuse.core.controller.ExposureGate.FinalSource.NORMAL_SUBSTEP
            decisionVorEndpruefung.smbU > 0.0 -> app.aaps.fuse.core.controller.ExposureGate.FinalSource.NORMAL
            else -> app.aaps.fuse.core.controller.ExposureGate.FinalSource.NONE
        }
        // ---- E-034: BUCHUNG IM ERWARTUNGSKONTO ---------------------------
        // Auf die gesendete Endmenge nach der Endpruefung. Die Menge teilt
        // sich in d_mess (bis max(0, R_mess)) und d_erw - nur d_erw
        // verbraucht (Konsolidierung 2.0: die voll buchende Direktdosis-Familie
        // ist entfallen). Die
        // Anteile stehen in der Reservierung, damit ein nie gesendeter Teil
        // storniert wird wie in den uebrigen Buechern.
        ekZyklus?.let { z ->
            ekBuchen(
                z, episodes, actuatedU,
                gemessenKappeU = if (fruehGilt) fruehGemessenFreiU else Double.POSITIVE_INFINITY,
                // A (Toni): die Menge des Normalbedarfs im Kontofenster verbraucht kein Budget. Toni 26.10.: ebenso die
                // Menge des Kanals bei "Nur Marker" - das Konto ohne Budget hat sie nicht finanziert, sie ist kein
                // Erwartungsanteil (sonst stuende sie als Verstoss gegen das Budget 0 im Buch).
                normalU = when {
                    kanalNurMarker && exposureRequestedSourceWert == app.aaps.fuse.core.controller.ExposureGate.FinalSource.LIVENESS ->
                        actuatedU
                    decisionVorEndpruefung.normalDemandInAccountWindow && exposureRequestedSourceWert in EK_NORMALWEG -> actuatedU
                    else -> 0.0
                },
            )
        }
        val smbVerdict = app.aaps.fuse.core.controller.SmbStatus.of(
            block = decision.block,
            smbU = decision.smbU,
            insulinReqU = decision.insulinReqU,
            pumpIncrementU = bolusStep,
            // Der freie Raum dieses Zyklus: Gate-Headroom (zentral, traegt
            // alle drei Grenzen) sonst das min der Dosier-Headrooms (A2).
            freeHeadroomU = exposureGateResult?.headroomU
                ?: minOf(exposure.iobThHeadroomU, exposure.maxIobHeadroomU),
            headroomBinding = exposureGateResult?.binding
                ?: if (exposure.iobThHeadroomU <= exposure.maxIobHeadroomU) "iobThHeadroom" else "maxIobHeadroom",
        )
        // NACH der Buchung dieses Zyklus - die Anzeige darf nicht den Stand
        // davor zeigen. Das Plugin rechnet dasselbe nach dem Publikations-Gate
        // noch einmal, falls die Reservierung dort zurueckgedreht wird.
        val huellenStand = envelopeUseOf(episodes, cfg.primeEnvelopeU)
        // F01: changed and raises from ONE reading of the running TBR (the view this path already used).
        val tbrUrteil = tbrAktuation(combined.request, computeTs, profile, currentTbr, pumpe.basalStepUPerH, pumpe.baseBasalRateUPerH)
        return Outcome(
            configGeneration = app.aaps.fuse.plugin.export.FuseStateJson.hashOf(cfg).orEmpty(),
            bloecke = Bloecke(
                wirkung = wirkung,
                slowChannel = slowExportThisCycle,
                mealBalance = mealBalanceExportThisCycle,
                hcl = hcl?.let { h ->
                    HclExport(
                        calcTs = h.calcTs,
                        merged = h.merged,
                        applied = h.bahnen != null,
                        reason = h.grund,
                        scale = h.skalierer,
                        guardScale = h.skala,
                        minLowerWithoutMgdl = minSafetyLowerOf(prediction, restraint).takeIf { it.isFinite() },
                        minLowerWithMgdl = h.bahnen?.let { b -> minSafetyLowerOf(b.prediction, b.restraint) }?.takeIf { it.isFinite() },
                        tailHeadroomWithoutU = tail?.takeIf { it.usable }?.headroomU,
                        tailHeadroomWithU = h.bahnen?.tail?.takeIf { it.usable }?.headroomU,
                        onlyByCreditU = hclNurDurchAnrechnungU,
                    )
                },
                // E-034: bei eingeschaltetem Konto - und im Rueckfall ohne Konto (keine gueltige Kurve) auch ohne, damit
                // der Ausfall im Trail steht (Toni: "den Ausfall deutlich melden").
                erwartungskonto = if (!cfg.expectationAccountEnabled && !kontoRueckfall) null else ErwartungskontoExport(
                    gilt = ekGilt,
                    kontextAbweichung = ekKontextAbweichungThisCycle,
                    verworfenBeimLaden = episodes.expectationDropped,
                    zyklus = ekZyklus,
                    buchung = ekBuchungThisCycle,
                    // Konsolidierung 2.0: die v1-Guard-Ausnahme ist entfallen.
                    bodenU = 0.0,
                    angehobenU = (lifted.smbU - liftedVorKonto.smbU).coerceAtLeast(0.0),
                    blockNormalpfad = vetted.block,
                    grundNormalpfad = vetted.candidateReason,
                    grundEnde = decision.candidateReason,
                    stabilSeitTs = ekStabilSeit,
                    rueckfall = ekRueckfall(
                        ekZyklus, dosingCtx.mealAuthorized, dosingCtx.authorizationId, episodes, cfg.expectationAccountEnabled,
                    ),
                    fruehBodenU = fruehBodenU,
                    fruehGemessenFreiU = if (fruehGilt) fruehGemessenFreiU else 0.0,
                    fruehHebung = fruehHebung.takeIf { fruehGilt },
                    fruehEndgrund = fruehEndgrund,
                    fruehUntenMitErwartungMgdl = predictionMitErwartung?.minLowerBgPriorFree,
                    fruehBremseUntenMitErwartungMgdl = restraintMitErwartung?.minLowerBgPriorFree,
                    fruehSchwanzMitErwartungU = tailMitErwartung?.takeIf { it.usable }?.headroomU,
                    fruehSchwanzKappeU = fruehSchwanzKappeU.takeIf { fruehGilt },
                    fruehAmRiegelVorbeiU = fruehAmRiegelVorbeiU,
                    fruehUntenMitMahlzeitMgdl = fruehUntenMitMahlzeitMgdl,
                    fruehSchwanzMitMahlzeit = fruehSchwanzMitMahlzeit,
                    fruehFortsetzungMgdl = fruehFortsetzungMgdl,
                    mahlzeitLaeuftAbR = cfg.mahlzeitLaeuftAbR,
                    folgeStabilSeitTs = ekFolgeStabilSeit,
                ),
            ),
            // Fixvertrag 30.08.: das typisierte Zyklus-IOB fuer
            // APSResult.iobData / DeviceStatus openaps.iob.
            iobTotal = iobTotal,
            // Schritt B: Basalluecken-Kontext, rein beobachtend.
            basalGap = episodes.basalGap,
            currentZeroTbrActive = laeuftNull,
            scheduledBasalUph = profile.getBasal(computeTs),
            zeroTally = episodes.zeroTally,
            lastZeroTally = episodes.lastZeroTally,
            expectationSituation = ExpectationLedger.situationOf(
                mealMarkerActive = mealMarkerActive,
                evidenceEpisodeId = episodes.evidenceEpisodeId,
                // DIE PHASE, nicht die Episoden-ID (Toni 18.08.): eine offene
                // Episode in DORMANT ist Korrekturbetrieb, keine Mahlzeit.
                // `null` heisst "dieser Zyklus hat keine Phase gerechnet" und
                // ergibt EXCLUDED - die sichere Richtung.
                evidencePhase = evidenz?.phase,
                onsetActive = onset.active,
                mealWindow = mealWindow,
                reboundWindow = reboundWindow,
                signalHealthy = step.health == Health.READY,
                // Das Siegel kennt erst das Plugin - nach dem Gate.
                ledgerSealed = null,
            ),
            tbrUrteil = tbrUrteil,
            computeDurationMs = computeDurationMs,
            mealStats = mealStats,
            evidenceMayOverrideRebound = reboundOverrideErlaubt,
            evidenceMayOverrideNight = nachtOverrideErlaubt,
            reboundOverrideDeadlineTs = reboundOverrideDeadlineTs,
            reboundOverrideDenial = reboundOverrideDenial?.name,
            descentRiskActive = descentRisk.active,
            descentRiskDenial = descentRisk.denial,
            descentFallRatePerMin = descentRisk.fallRatePerMin,
            descentOvercoverageMgdl = descentRisk.overcoverageMgdl,
            descentMinutesToFloor = descentRisk.minutesToFloor,
            descentLatchActive = descentLatch.state.active,
            descentLatchReason = descentLatch.reason.name,
            descentRecoveryCycles = descentLatch.runtime.consecutiveRecoveryCycles,
            descentLatchedAtTs = descentLatch.state.latchedAtTs,
            deferredPrimeOpenU = episodes.deferredPrime.openU,
            // Konsolidierung 2.0: Huellenrest, Klemmfelder, Freigabe und ihr Grund stehen neutral (Vorgaben).
            deferredPrimePinnedForTs = episodes.deferredPrime.pinnedForMarkerTs,
            deferredPrimeDeadlineTs = episodes.deferredPrime.deadlineTs,
            deferredPrimeHorizonMin = episodes.deferredPrime.horizonMin,
            deferredPrimeWithheldU = deferredWithheldU,
            deferredPrimeLapseReason = episodes.deferredPrime.lastLapseReason?.name,
            deferredPrimeLapseU = episodes.deferredPrime.lastLapseU,
            deferredPrimeLapseTs = episodes.deferredPrime.lastLapseTs,
            livenessActive = livenessActive,
            livenessStreak = livenessStreak,
            livenessCandidateU = livenessCandidateU,
            livenessNeedU = livenessNeedU,
            livenessBaseRatio = livenessBaseRatio,
            livenessLiveRatio = livenessLiveRatio,
            livenessProfile = livenessProfil,
            livenessProfileReason = livenessProfilGrund,
            livenessSelectedRatioCap = livenessSelectedRatioCap,
            livenessSelectedIobCapPercent = livenessSelectedIobCapPct,
            livenessProfileIobLimitU = livenessProfileIobLimitU,
            livenessNormalSmbU = livenessNormalSmbU,
            livenessStaticCorrectionNeedU = livenessStaticCorrectionNeedU,
            livenessCoverageState = livenessCoverageState,
            livenessPressureActive = livenessPressureActive,
            markerPowerPinnedFor = episodes.markerPowerPinnedFor,
            markerPowerDeadlineTs = episodes.markerPowerDeadlineTs,
            zeroLatchActive = episodes.zeroLatch.active,
            zeroLatchSinceTs = episodes.zeroLatch.latchedAtTs,
            zeroLatchReason = zeroLatchGrund,
            zeroLatchCalmStreak = zeroCalmStreak,
            zeroLatchReasonGoneStreak = zeroReasonGoneStreak,
            partialRecoveryActive = partialAktiv,
            partialRecoveryStreak = partialStreak,
            partialRecoverySearchRateUPerH = if (cfg.partialRecoveryEnabled) partialRateUPerH else null,
            partialRecoverySearchReject = partialReject,
            partialRecoverySearchLimit = partialBegrenzung,
            partialRecoveryBindingOffsetMin = partialBindenderOffsetMin,
            partialRecoveryBaselineMinLowerMgdl = partialBaselineMinLower.takeIf { it.isFinite() },
            // ANZEIGEVERTRAG: die Zielrate ist die ANGEFORDERTE bzw.
            // laufende - der Viewer stellt sie NEBEN die tatsaechliche
            // Pumpenrate, nie an ihre Stelle.
            // AUS DEM NACHGEBUCHTEN ZUSTAND, nicht aus `ownStep` (Review-P1):
            // sonst stuenden im Aktionszyklus `Action=SET_PARTIAL` neben
            // `Phase=NONE, Attempts=0`, und beim ersten Abbruch `Attempts=0`
            // statt 1. Phase, Ziel und Zaehler beschreiben denselben Zyklus
            // wie die Aktion.
            // Die Regel steht in PartialTbrOwnership.anzeigeZiel - EINE
            // Stelle, und dort auch pruefbar: waehrend eines Abbruchs ist
            // das Ziel die RUECKKEHRBASIS, nicht die Rate, die gerade
            // beendet wird.
            partialRecoveryTargetUPerH = PartialTbrOwnership.anzeigeZiel(
                state = episodes.ownPartialTbr,
                wunschGeklemmtUPerH = wunschGeklemmt.takeIf { partialAktiv },
                rueckkehrBasisUPerH = aapsBasis,
            ),
            partialRecoveryPhase = PartialTbrOwnership.anzeige(
                ownStep.copy(state = episodes.ownPartialTbr)).name,
            partialRecoveryAction = letzteWirkung?.name,
            partialRecoveryAttempts = episodes.ownPartialTbr.ending?.attempts
                ?: episodes.ownPartialTbr.pendingAttempts,
            partialRecoveryMaxAttempts = if (episodes.ownPartialTbr.ending != null)
                PartialTbrOwnership.END_MAX_ATTEMPTS else PartialTbrOwnership.SET_MAX_ATTEMPTS,
            partialRecoveryEntryCycles = PartialRecoveryGate.ENTRY_CYCLES,
            // DER IST-ZUSTAND, atomar im selben Zyklus: was die Pumpe
            // GERADE faehrt. Ohne ihn muesste der Viewer die laufende Rate
            // aus einer anderen Datei holen und koennte IST und ABSICHT
            // nicht zeitgleich zeigen.
            partialRecoveryObservedUPerH = currentTbr?.absoluteRateUPerH,
            partialRecoveryObservedRemainingMin = currentTbr?.remainingMin,
            partialRecoveryView = if (tbrSicht is PartialTbrOwnership.View.Unknown) "UNKNOWN" else "AUTHORITATIVE",
            partialRecoveryObservedSource = currentTbr?.sourceType?.name,
            zeroLatchArmStreak = zeroArmStreak,
            correctionReversal = reversal,
            correctionRearm = rearm,
            correctionContext = korrekturKontext,
            correctionContextReason = kontextLage.reason.name,
            correctionMealBasis = kontextLage.mealBasis.name,
            zeroLatchOverrode = zeroLatchUebersteuert,
            livenessReleaseMeanMgdl = livenessReleaseMeanMgdl,
            livenessBgMinEffectiveMgdl = livenessBgMinEffective,
            livenessBgMinSource = livenessBgMinSource,
            livenessHeadroomU = livenessHeadroomU,
            livenessLiftU = livenessLiftU,
            livenessBinding = livenessBinding,
            livenessDenial = livenessDenial,
            livenessExit = livenessExit,
            // Konsolidierung 2.0: die Rebound-Evidenz-Ausnahme ist entfallen - ihre drei Felder stehen neutral.
            livenessEvidenceInflowMgdl = livenessEvidenceInflowMgdl,
            livenessMeasuredStability = livenessMeasuredStability,
            livenessNoLiftReason = livenessNoLiftReason,
            livenessShadowNeedU = livenessShadowNeedU,
            livenessShadowCandidateU = livenessShadowCandidateU,
            livenessShadowHeadroomU = livenessShadowHeadroomU,
            // Konsolidierung 2.0: die Halte-Anhebung ist entfallen - ihr Block steht neutral (Vorgaben).
            // H8 und seine Einstellung sind entfallen: Horizonte (0), Eignung, Auswahl, Grund und H8-Bahn stehen
            // neutral; die Antriebe und die Bahnen des Kanals bleiben.
            earlyAdaptiveMeal = EarlyAdaptiveMealDiagnosis(
                w10DriveMgdlPerMin = band.mean,
                ukfRatePerMin = signal.ukfRatePerMin,
                productionReleaseMeanMgdl = livenessProductionReleaseMeanMgdl,
                effectiveReleaseMeanMgdl = livenessEffectiveReleaseMeanMgdl,
                candidateAfterHeadroomU = livenessCandidateAfterHeadroomU,
                ratioDriveMgdlPerMin = ratioDrive,
                riseRampLowR = cfg.riseRampLowR,
                riseRampHighR = cfg.riseRampHighR,
            ),
            // Konsolidierung 2.0: Verlustursache und buchungsbedingter Ausgang sind entfallen (neutral).
            livenessBookingDiagnosis = LivenessBookingDiagnosis(
                concurrentHazards = livenessConcurrentHazards,
            ),
            livenessModelReject = livenessModelReject,
            livenessReArmUntilTs = episodes.livenessReArmUntilTs,
            preFoundationSmbU = preFoundationSmbU,
            preFoundationBlock = preFoundationBlock,
            preFoundationBindingLimit = preFoundationBindingLimit,
            // Konsolidierung 2.0: phaseAUpfront* und foundationLiftU bleiben auf ihren neutralen Vorgaben
            // (Sofortanteil und Fundament entfallen).
            lowThreat = lowThreatResult,
            evidenceEpisodeId = evidenceEpisodeId,
            evidenceEpisodeDenial = episodeGate.denial?.name,
            evidenceCreditRevoked = episodeGate.creditRevoked,
            evidenceCommittedU = episodes.evidenceCommittedU,
            evidenceCommitmentRevision = episodes.evidenceCommitmentRevision,
            evidenceEpisodeMin = evidenceEpisodeMin,
            evidenceEpisodeCapMin = (evidenceCapMs / 60_000L).toInt(),

            evidencePhase = evidenz?.phase?.name,
            evidenceStockMgdl = evidenz?.state?.stockMgdl,
            evidenceDeductionMgdl = evidenz?.deductionMgdl,
            evidenceStockBeforeDeductionMgdl = evidenz?.stockBeforeDeductionMgdl,
            evidenceDeclineMgdl = evidenz?.declineMgdl,
            evidenceRevokeRebased = evidenz?.revokeRebased,
            evidenceReason = evidenz?.noInflow?.name,
            evidenceCreditMgdlPerMin = evidenz?.creditMgdlPerMin,
            underlyingNormalBlock = underlyingNormalBlock.name,
            // B1 + Punkt-2-Fix: ANGEFORDERT (letzte hebende Absicht, vor
            // der Endpruefung) getrennt von FINAL (NONE bei finaler
            // Nullmenge) - abgeleitet aus TYPISIERTEN Fakten, s. die
            // Berechnung vor dem Konstrukt.
            exposureRequestedSource = exposureRequestedSourceWert.name,
            exposureFinalSource = (
                if (decision.smbU > 0.0) exposureRequestedSourceWert
                else app.aaps.fuse.core.controller.ExposureGate.FinalSource.NONE
            ).name,
            smbState = smbVerdict.state.name,
            smbStopReason = smbVerdict.stopReason?.name,
            smbRequestedU = decisionVorEndpruefung.smbU,
            smbCappedU = decisionVorZeroLatch.smbU,
            smbPublishedU = decision.smbU,
            smbActuatedU = actuatedU,
            // NACH der Buchung - `verbuche` lief oben.
            envelopeU = huellenStand.envelopeU,
            envelopeSpentU = huellenStand.spentU,
            envelopeCfgU = cfg.primeEnvelopeU,
            smbFinalBlock = when {
                // Der Regler wollte nichts - kein Riegel, keine Meldung.
                decisionVorEndpruefung.smbU <= 0.0 -> null
                actuatedU > 0.0                    -> null
                !gate.allowed                      -> "PUMP_GATE"
                combined.smbSwitchOff              -> FuseTbrTranslator.SMB_SWITCH_OFF_BLOCK
                else                               -> combined.smbBlockCause.name
            },
            smbSwitchOn = smbSchalterAnThisCycle,
            exposureGateBindet = exposureGateResult?.bindet,
            exposureGateBlocked = exposureGateResult?.blocked,
            exposureGateHeadroomU = exposureGateResult?.headroomU,
            exposureGateEffectiveLimitU = exposureGateResult?.effectiveLimitU,
            exposureGateContextLimitU = exposureGateResult?.contextLimitU,
            exposureGateBinding = exposureGateResult?.binding,
            exposureOccupiedU = exposure.occupiedU,
            exposurePendingU = exposure.transportU,
            exposureCapIobU = exposure.capIobU,
            exposureBolusIobU = state.bolusIobU,
            exposureBasalIobU = state.basalIobU,
            exposureStaticNeedU = exposureCoverage.staticCorrectionNeedU,
            exposureCoveragePct = exposureCoverage.coveragePct,
            exposureExcessU = exposureCoverage.excessU,
            dosingContextProfile = dosingCtx.profile.name,
            dosingContextReason = dosingCtx.reason.name,
            dosingContextAuthorizationId = dosingCtx.authorizationId.takeIf { it > 0L },
            dosingContextAuthorizationExpiresAt = dosingCtx.authorizationExpiresAt.takeIf { it > 0L },
            insulinModel = built.input.trajectory.model,
            decision = combined.decision,
            tbr = combined.request,
            prediction = prediction,
            restraint = restraint,
            turnResponseShadow = turnResponseShadow,
            trendRuleApplied = trendAngewendet,
            forecastShadowEpochTs = forecastShadowEpochTs,
            tailLowerUnconditionalMgdl = tailLowerUnconditional,
            tailLowerConditionalMgdl = tailLowerConditional,
            tailLowerMainUncondMgdl = tailLowerMainUncond,
            tailLowerMainCondMgdl = tailLowerMainCond,
            tailLowerRestraintUncondMgdl = tailLowerRestraintUncond,
            tailLowerRestraintCondMgdl = tailLowerRestraintCond,
            sourceTs = signal.sourceTs,
            computeTs = computeTs,
            health = step.health,
            gate = gate,
            reason = combined.reason,
            alarm = combined.alarm,
            bgMgdl = signal.q1,
            targetMgdl = target,
            targetSource = targetSource,
            signal = signal,
            band = band,
            discount = built.discount,
            onset = onset,
            // Konsolidierung 2.0: die Sofort-Freigabe ist entfallen (der Plan dient nur noch der Fensterverschiebung).
            prime = null,
            candidate = candidateResult,
            candidateGap = candidateGap,
            policy = cfg,
            state = state,
            step = step,
            sensorEpoch = sensorEpoch,
            calibrationEpoch = calibrationEpoch,
            isfMgdlPerU = isf,
            iobU = iobTotal.iob,
            abortReason = null,
            rSegmentBreakMs = gapPolicy.rSegmentBreakMs,
            upfrontChain = upfrontChainThisCycle,
            transportSicht = transportSichtThisCycle,
            maturity = maturityPolicy,
            // runCatching: eine scheiternde DB-Abfrage darf den Zyklus nicht
            // kosten - dann faellt nur der Ledger-Abgleich dieses Zyklus aus
            // und offene Commitments bleiben konservativ stehen.
            treatmentView = treatmentView(),
        )
    }

    /**
     * DIE EPISODEN-BUCHFUEHRUNG, fuer BEIDE Pfade.
     *
     * Sie stand zweimal da - einmal im Hauptpfad, einmal im predictorfreien
     * Markerpfad - und die zweite Fassung war schon unvollstaendig, keinen Tag
     * alt: ihr fehlte der Onset-ABLAUF. Deshalb hier einmal, mit einem Namen.
     *
     * @return ob eine Mahlzeitenlieferung gebucht wurde.
     */
    /**
     * OB DIESER ZYKLUS DIE PUMPE ANDERS FAHREN LAESST - fuer den
     * Eingriffsstempel. Und (F01) ob die TBR MEHR INSULIN bedeutet als keine - fuer das
     * Publikations-Gate. Beides aus derselben Lesung.
     *
     * @param bereitsGelesen die Sicht, die dieser Pfad schon fuer die
     *   ENTSCHEIDUNG benutzt hat. Sie wird durchgereicht statt neu gelesen:
     *   zwei Lesevorgaenge koennten sich mitten im Zyklus widersprechen (s.
     *   den Hinweis an `processedTbrEbData`). Pfade ohne eigene Sicht -
     *   Abbruch und Marker-Rueckfall - uebergeben `null` und lesen hier
     *   ihren einzigen.
     *
     * `internal` only for the test of the stored profile switches (F01): it asks for the judgement of one request
     * without building a whole cycle around it.
     */
    internal fun tbrAktuation(
        request: FuseController.TbrRequest?,
        computeTs: Long,
        profile: app.aaps.core.interfaces.profile.Profile?,
        bereitsGelesen: TbrPolicy.Current?,
        basalStepUPerH: Double,
        /** F01: the base basal the pump reports (`FuseActivePump.baseBasalRateUPerH`); `NaN` = not readable. */
        pumpBasalUPerH: Double,
    ): TbrUrteil {
        // Ohne Profil ist der Bezugspunkt unbekannt - `null` heisst hier
        // "nicht beurteilbar", und der Stempel wertet das als Eingriff.
        if (profile == null) return TbrUrteil(changed = null, raisesDelivery = null)
        val laufend = bereitsGelesen ?: lies { processedTbrEbData
            .getTempBasalIncludingConvertedExtended(computeTs) }
            ?.let {
                TbrPolicy.Current(
                    absoluteRateUPerH = it.convertedToAbsolute(computeTs, profile),
                    remainingMin = it.plannedRemainingMinutes,
                    sourceType = if (it.type == app.aaps.core.data.model.TB.Type.FAKE_EXTENDED)
                        TbrPolicy.SourceType.FAKE_EXTENDED else TbrPolicy.SourceType.TEMP_BASAL,
                    percentOfBasal = if (it.isAbsolute) null else it.rate,
                )
            }
        // F01: a percent TBR keeps its percentage - its rate follows the basal of each minute.
        val current = laufend?.let { TbrActuation.Current(it.absoluteRateUPerH, it.remainingMin, it.percentOfBasal) }
        val profileBasal = profile.getBasal(computeTs)
        return TbrUrteil(
            changed = TbrActuation.changed(
                current = current,
                requestRateUPerH = request?.rateUPerH,
                requestDurationMin = request?.durationMin,
                profileBasalUPerH = profileBasal,
                basalStepUPerH = basalStepUPerH,
            ),
            // F01: from the SAME reading as `changed` - two readings could disagree in the middle of a cycle. The
            // comparison runs up to the later end of the two TBRs, with the real profile basal of each minute and the
            // base basal the pump reports - AAPS decides against that one alone. The running profile does not know
            // the end of a temporary profile switch; the stored switches do (`geplanteProfile`).
            raisesDelivery = TbrActuation.raisesDelivery(
                current = current,
                requestRateUPerH = request?.rateUPerH,
                requestDurationMin = request?.durationMin,
                profileBasalUPerH = { m -> profile.getBasal(computeTs + m * 60_000L) },
                pumpBasalUPerH = pumpBasalUPerH,
                basalStepUPerH = basalStepUPerH,
                plannedProfiles = { bisMin -> geplanteProfile(computeTs, bisMin, profile) },
            ),
        )
    }

    /**
     * F01 (Codex review of the third version): THE OTHER PROFILES THE PUMP CAN CHANGE TO in the next [bisMin] minutes,
     * from the stored profile switches - for `TbrActuation.raisesDelivery`.
     *
     * The running profile ([profile]) does not know that a temporary profile switch ends or that a later one begins:
     * asked for the basal of a later minute, it gives the basal of the profile of NOW. The stored switches know it
     * (`PersistenceLayer.getProfileSwitchActiveAt`: the switch in force at a time - AAPS reads the same to set the
     * profile in the pump, `ProfileFunction.getRequestedProfile`). Another profile is
     *
     * - the switch in force NOW, when the running profile was not made from it: AAPS has not set it in the pump yet.
     *   From minute 0.
     * - every switch that comes into force later in these minutes, at the end of a temporary switch or at the start
     *   of a later one. From the minute of that moment. Also when no switch is in force now: "none in force now" is
     *   not "none stored for later".
     *
     * "Made from it" is `isAppliedAs`, the check AAPS uses itself for this: the link from the running profile to its
     * switch, not the values - the pump can round the basal.
     *
     * @return empty = none; `null` = the stored switches could not be read.
     */
    private fun geplanteProfile(computeTs: Long, bisMin: Int, profile: Profile): List<TbrActuation.PlannedProfile>? =
        runCatching {
            // No switch in force NOW does not mean that none is stored for later (final review of the package, R1):
            // the later ones are read in every case.
            val jetzt = lies { persistenceLayer.getProfileSwitchActiveAt(computeTs) }
            val ende = computeTs + bisMin * 60_000L
            // The moments in these minutes at which another switch can come into force.
            val momente = sortedSetOf<Long>()
            fun endeMerken(ps: PS, nach: Long) {
                val psEnde = ps.timestamp + ps.duration
                if (ps.duration > 0L && psEnde > nach && psEnde < ende) momente += psEnde
            }
            if (jetzt != null) endeMerken(jetzt, computeTs)
            lies { persistenceLayer.getProfileSwitchesFromTime(computeTs + 1, true) }
                .forEach { if (it.timestamp < ende) momente += it.timestamp }
            val andere = mutableListOf<Pair<Int, PS>>()
            fun pruefen(ps: PS, abMin: Int) {
                if (andere.none { it.second == ps } && !ProfileSealed.PS(ps, activePlugin).isAppliedAs(profile)) andere += abMin to ps
            }
            if (jetzt != null) pruefen(jetzt, 0)
            while (true) {
                val moment = momente.pollFirst() ?: break
                // Nothing in force after an end: AAPS sets no profile then, and the pump keeps what it has.
                val ps = lies { persistenceLayer.getProfileSwitchActiveAt(moment) } ?: continue
                endeMerken(ps, moment)
                pruefen(ps, ((moment - computeTs) / 60_000L).toInt())
            }
            andere.map { (abMin, ps) ->
                val alsProfil = ProfileSealed.PS(ps, activePlugin)
                TbrActuation.PlannedProfile(abMin) { m -> alsProfil.getBasal(computeTs + m * 60_000L) }
            }
        }.getOrNull()

    /**
     * F01: what the TBR of this cycle does at the pump, from one reading - see [Outcome.tbrChanged] and
     * [Outcome.tbrRaisesDelivery]. `null` in a field = cannot be decided.
     */
    data class TbrUrteil(val changed: Boolean?, val raisesDelivery: Boolean?)

    // Konsolidierung 2.0: `deferredHullRemainingU` (Huellenrest des Marker-Prime-Aufschubs) ist mit Rueckhalt und
    // Freigabe entfallen.

    // Konsolidierung 2.0: `upfrontState` (Zustand des Phase-A-Sofortanteils fuer Export/Viewer) ist mit dem
    // Sofortanteil entfallen; der Trail fuehrt `phaseAUpfrontState` als null.

    /**
     * E-034: EIN ARM DES PRUEFPLANS (K4, Abschnitt 5). Er uebersteuert nur,
     * was den Arm ausmacht; Kurve, Strecke, Ruecknahme und H kommen aus der
     * Konfiguration des Pruefstands. `null` heisst: wie konfiguriert.
     *
     * Konsolidierung 2.0: die v1-Arme (EK und seine Zuordnungs- und
     * Sensitivitaetsarme) und ihre Uebersteuerungen (phi_0, Guard-Ausnahme,
     * ohne Direktdosis, Stabilitaetsgrenze, Rebound wie heute) sind entfallen;
     * es bleiben REF und V2.
     */
    data class Pruefarm(
        val name: String,
        val kontoAn: Boolean,
        /**
         * E-034 v2: der Pruefstand waehlt am Marker "Nur Erwartung" und schaltet
         * die fruehe Versorgung ein; ihre Werte kommen aus der Konfiguration des
         * Laufs (Einstellungsstufen fuer N2). Wirkt nur im Pruefstand.
         */
        val nurErwartung: Boolean = false,
        /**
         * KANDIDAT W (Toni, Pruefstand): Wendeerkennung ([app.aaps.fuse.core.controller.TurnDetector]) fuer die weiteren
         * Portionen - klein an der Wende zur naechsten Welle, nach Beschleunigung mehr, Stopp an der Wende nach unten.
         * Wirkt nur im Pruefstand; am Geraet gibt es keinen Pruefarm.
         */
        val wende: Boolean = false,
        /**
         * WIE BISHER (Toni 27.11.2026, Pruefstand): der Vergleichsarm zum Kandidaten "Rebound + K2" - die Vollmacht des
         * Kontos hebt den Rebound fuer das ganze Fenster auf, auch nach einem spaeten Tief ([MealReboundPhase] greift
         * nicht), und der Nachschlag wird nie gesperrt. Wirkt nur im Pruefstand; am Geraet gibt es keinen Pruefarm.
         */
        val wieBisher: Boolean = false,
    ) {
        fun anwenden(c: Config): Config =
            if (!kontoAn) c.copy(
                expectationAccountEnabled = false,
                expectationStabilityBgMgdl = FuseDoubleKey.ExpectationStabilityBgMgdl.defaultValue,
                expectationStabilityMin = FuseIntKey.ExpectationStabilityMin.defaultValue,
                expectationStabilityFallMgdlPerMin = FuseDoubleKey.ExpectationStabilityFallMgdlPerMin.defaultValue,
                expectationReleaseThresholdU = FuseDoubleKey.ExpectationReleaseThresholdU.defaultValue,
                expectationHorizonMin = FuseIntKey.ExpectationHorizonMin.defaultValue,
                expectationCurveText = FuseStringKey.ExpectationCurve.defaultValue,
                earlySupplyEnabled = false,
                earlySupplySettings = null,
                earlySupplySwitches = app.aaps.fuse.core.controller.EarlySupply.Switches.NONE,
            ) else c.copy(
                expectationAccountEnabled = true,
            )

        companion object {
            /** Kandidatenzweig mit Schalter aus. */
            val REF = Pruefarm("REF", kontoAn = false)

            /**
             * E-034 v2: fruehe Versorgung mit "Nur Erwartung" am Marker. Kurve, Konto- und v2-Werte (Skalierer,
             * Budget, Anteil, Portion, Zeitraum, G1..G4) aus der Konfiguration des Laufs - keine Uebersteuerung.
             */
            val V2 = Pruefarm("V2", kontoAn = true, nurErwartung = true)

            /** KANDIDAT W: wie [V2], dazu die Wendeerkennung fuer die weiteren Portionen. */
            val V2_W = Pruefarm("V2_W", kontoAn = true, nurErwartung = true, wende = true)

            /** Wie bisher: Konto an, Rebound fuer das ganze Fenster aufgehoben, kein Nachschlag-Stopp ([wieBisher]). */
            val RB_HEUTE = Pruefarm("RB_HEUTE", kontoAn = true, wieBisher = true)

            val ALLE: List<Pruefarm> = listOf(REF, V2, V2_W, RB_HEUTE)

            fun vonName(name: String): Pruefarm? = ALLE.firstOrNull { it.name == name }
        }
    }

    /** E-034: der Konto-Zustand eines Zyklus im Mahlzeitkontext. */
    class ErwartungskontoZyklus(
        val state: ExpectationAccount.State,
        val eval: ExpectationAccount.Evaluation,
        // Konsolidierung 2.0: `guardAusnahme` (v1-Guard-Ausnahme, gepinnt und eingestellt) ist entfallen.
        val armiertInDiesemZyklus: Boolean,
        val stabil: Boolean,
        val pausiert: Boolean,
        /** Warum pausiert (gemessene Sperren, Fallen, technische Gruende); leer = nicht pausiert. */
        val pausenGruende: List<String> = emptyList(),
        /** Warum die Freigabe in DIESEM Zyklus zurueckgenommen wurde: LOW, LOW_ON_ABORT, RESTART; sonst null. */
        val ruecknahmeGrund: String? = null,
        /** v2: das gemessene Tief, das in DIESEM Zyklus die fruehe Versorgung sperrt (LOW, LOW_ON_ABORT); sonst null. */
        val tiefGrund: String? = null,
        /** E-034 v2: G1..G4, die jetzt gelten; `null` = Konto v1. */
        val fruehSchalter: app.aaps.fuse.core.controller.EarlySupply.Switches? = null,
        /**
         * Schritt 2: fuer die weiteren Portionen galt in DIESEM Zyklus "die Mahlzeit laeuft" - Fallgrenze statt
         * Kanalkonstante, der alte Riegel haelt nicht auf, die beobachtete Fortsetzung zaehlt im Bedarf.
         */
        val mahlzeitLaeuft: Boolean = false,
        /** Schritt 2: die Strecke der weiteren Portionen (ohne den alten Riegel) ist erfuellt. */
        val stabilFolge: Boolean = false,
        /** KANDIDAT W (Pruefstand): die Wende dieses Zyklus; `null` = ohne W (Produkt). */
        val wende: ExpectationAccount.Turn? = null,
        /**
         * Toni 22.10.: fuer die weiteren Portionen galt in DIESEM Zyklus "die Mahlzeit steigt" - der Schwanz prueft die
         * Portion dann nicht (wie die Anfangsportion, mit G2), und der alte Riegel haelt sie nicht auf (wie bei
         * [mahlzeitLaeuft]). Den Guard prueft sie MIT Erwartung (Toni 25.10.).
         */
        val mahlzeitSteigt: Boolean = false,
    )

    /** E-034: alles, was der Trail-Block des Kontos braucht - ein Zyklus. */
    class ErwartungskontoExport(
        /** Gilt das Konto in diesem Zyklus (fruehe Entscheidung)? */
        val gilt: Boolean,
        val kontextAbweichung: Boolean,
        val verworfenBeimLaden: Boolean,
        val zyklus: ErwartungskontoZyklus?,
        val buchung: ErwartungskontoBuchung?,
        /** Boden der Guard-Ausnahme [U]; 0 = keine Ausnahme in diesem Zyklus.
         *  Konsolidierung 2.0: die v1-Guard-Ausnahme ist entfallen, das Feld
         *  bleibt fuer den Trail und steht auf 0. */
        val bodenU: Double,
        /** Was die Ausnahme ueber den Normalpfad gehoben hat [U]. */
        val angehobenU: Double,
        /** Block des Normalpfads nach der Kandidatenpruefung (vor jeder Anhebung). */
        val blockNormalpfad: FuseController.Block?,
        /** Typisierter Grund der Kandidatenpruefung im Normalpfad. */
        val grundNormalpfad: CandidateSearch.Reject?,
        /** Typisierter Grund der Endentscheidung. */
        val grundEnde: CandidateSearch.Reject?,
        val stabilSeitTs: Long?,
        /**
         * Codex 11.10. (Punkt 8): WARUM im Mahlzeitkontext kein Konto gilt -
         * NO_CURVE (keine gueltige Kurve, Konto aus), DROPPED_ON_LOAD,
         * ACCOUNT_LOST, CONTEXT_MISMATCH, NO_ACCOUNT - oder null. Konsolidierung
         * 2.0 (Toni): solche Zyklen dosieren wie ohne Marker (Rueckfall); der
         * Grund ist die Meldung des Ausfalls und gehoert nicht still in eine
         * EK-Bewertung.
         */
        val rueckfall: String? = null,
        /** E-034 v2: Boden der fruehen Versorgung [U]; 0 = keine Portion in diesem Zyklus. */
        val fruehBodenU: Double = 0.0,
        /** v2: davon der vom Normalpfad MIT Guard freigegebene gemessene Teil [U]. */
        val fruehGemessenFreiU: Double = 0.0,
        /** v2: die fuer diese Portion geltenden Hebungen (Anfang G1/G2, sonst G3/G4); `null` = keine Portion. */
        val fruehHebung: app.aaps.fuse.core.controller.AuthorizedLift.EarlyLift? = null,
        /** v2: Endpruefung der Portion - `null` = bestanden, sonst der Grund. */
        val fruehEndgrund: String? = null,
        /**
         * v2, Diagnose der Pruefung MIT Erwartung (G3/G4), ohne die Portion selbst: die gehobene prior-freie Untergrenze
         * der Hauptbahn und der Bremsbahn [mg/dl], der Schwanz-Spielraum mit Erwartung [U] und die Schwanzkappe, die der
         * Lift angewandt hat [U]. `null` = in diesem Zyklus nicht gerechnet. Dosierneutral - ohne sie war nicht zu
         * sagen, ob Guard oder Schwanz eine Portion gesperrt hat.
         */
        val fruehUntenMitErwartungMgdl: Double? = null,
        val fruehBremseUntenMitErwartungMgdl: Double? = null,
        val fruehSchwanzMitErwartungU: Double? = null,
        val fruehSchwanzKappeU: Double? = null,
        /** Was die Portion des Kontos am Abwaertsriegel vorbei bekommen hat [U] (Anfang: Schritt 1, weitere: Schritt 2). */
        val fruehAmRiegelVorbeiU: Double = 0.0,
        /**
         * Graph und Trail: die Untergrenze MIT der angekuendigten Mahlzeit in jedem Zyklus der weiteren Portionen [mg/dl],
         * auch in der Pause; `null` = nicht gerechnet. Dosierneutral.
         */
        val fruehUntenMitMahlzeitMgdl: Double? = null,
        /** Graph und Trail: der Schwanz MIT Mahlzeit in denselben Zyklen; `null` = nicht gerechnet. Dosierneutral. */
        val fruehSchwanzMitMahlzeit: TailLiability.Report? = null,
        /** Trail: Beitrag der beobachteten Fortsetzung am Horizont der Bahn [mg/dl]; 0 = keiner, `null` = nicht gerechnet. */
        val fruehFortsetzungMgdl: Double? = null,
        /** Schritt 2: die in diesem Zyklus geltende Schwelle "Mahlzeit laeuft ab r" [mg/dl/min]. */
        val mahlzeitLaeuftAbR: Double? = null,
        /** Anzeige: Beginn der Strecke der weiteren Portionen bei laufender Mahlzeit [ms]; `null` = keine. */
        val folgeStabilSeitTs: Long? = null,
    )

    /** E-034: was dieser Zyklus im Konto gebucht hat. */
    class ErwartungskontoBuchung(
        val authId: Long,
        /** Konsolidierung 2.0: die Direktdosis-Buchung ist entfallen - bleibt fuer den Trail, immer 0. */
        val direktdosisU: Double,
        val split: ExpectationAccount.Split?,
    )

    /**
     * E-034: der Dosierkontext dieses Zyklus als VORSCHAU - dieselbe Regel wie
     * die Pin-Pflege vor [app.aaps.fuse.core.controller.DosingContext.decide],
     * aber ohne Schreibzugriff (die Pins und der Prozess-Merker werden dort
     * gesetzt, nicht hier).
     */
    private fun ekKontextVorschau(
        computeTs: Long,
        markerTs: Long,
        revoked: Boolean,
        /** Das Mahlzeitfenster dieses Markers [min] ([mahlzeitFensterMin]) - dieselbe Zahl wie in der Pin-Pflege. */
        fensterMin: Int,
        episodes: app.aaps.fuse.plugin.ledger.EpisodeBudgets,
    ): app.aaps.fuse.core.controller.DosingContext.Decision {
        val (pin, frist) = when {
            revoked || markerTs <= 0L -> 0L to 0L
            markerPowerLastSeenTs == -1L -> episodes.markerPowerPinnedFor to episodes.markerPowerDeadlineTs
            markerTs != markerPowerLastSeenTs -> markerTs to markerTs + fensterMin * 60_000L
            else -> episodes.markerPowerPinnedFor to episodes.markerPowerDeadlineTs
        }
        return app.aaps.fuse.core.controller.DosingContext.decide(computeTs, markerTs, pin, frist)
    }

    /**
     * MAHLZEIT-EINGABE (Toni 25.11.2026): das Mahlzeitfenster eines Markers [min] - die Einstellung, mit Absorptionszeit
     * am Marker diese in ihren Grenzen ([EarlySupply.mealWindowMin]). EINE Regel fuer die Pin-Pflege und ihre Vorschau
     * ([ekKontextVorschau]): rechneten die beiden verschieden, meldete der Zyklus eine Kontextabweichung.
     */
    private fun mahlzeitFensterMin(cfg: Config, eingabe: MarkerEingabe.Stand): Int =
        EarlySupply.mealWindowMin(eingabe.eingabe.absorptionMin, cfg.livenessMealPowerMin)

    /**
     * E-034: Stabilitaetsstrecke fortschreiben, das Konto am bewussten Druck
     * buchen und im Mahlzeitkontext einen Zyklus weiterrechnen. Ausserhalb des
     * Mahlzeitkontexts nur die Strecke; dann `null`.
     */
    @Suppress("LongParameterList")
    private fun erwartungskontoZyklus(
        ekGilt: Boolean,
        vorschau: app.aaps.fuse.core.controller.DosingContext.Decision?,
        dosingCtx: app.aaps.fuse.core.controller.DosingContext.Decision,
        cfg: Config,
        episodes: app.aaps.fuse.plugin.ledger.EpisodeBudgets,
        computeTs: Long,
        bgMgdl: Double,
        targetMgdl: Double,
        isfMgdlPerU: Double,
        iobTotalU: Double,
        activityUPerMin: Double,
        /** Gemessene Sperren dieses Zyklus (Namen); leer = keine. */
        sperren: List<String>,
        /**
         * Der [SPERRE_TIEFTOR]-Eintrag in [sperren] ist NUR der Befund "fallend mit Bolus-Ueberdeckung" des Tieftors,
         * kein gemessenes Tief. Das Tor rechnet den geglaetteten Trend linear bis zu seinem Horizont hoch und meldet
         * damit schon ein flaches Abdriften bei normalem Zucker. Toni: das ist kein Grund, den Mahlzeitstart als
         * instabil zu werten. Fuer die Stabilitaetsstrecke zaehlt der Befund deshalb nicht, und die offene
         * Anfangsportion haelt er nur bei Fallen ueber die Fallgrenze auf - wie das Fallen selbst. Danach bremst er die
         * weiteren Portionen wie bisher. Ein gemessenes Tief bleibt in jedem Fall Sperre.
         */
        tieftorNurUeberdeckung: Boolean = false,
        faellt: Boolean,
        /**
         * UKF-Trend dieses Zyklus [mg/dl/min] fuer die STABILITAETSSTRECKE - sie
         * hat eine eigene, einstellbare Fallgrenze. Die Pause beim Fallen
         * ([faellt]) bleibt fuer v1 bei der Kanalkonstante. v2 pausiert die
         * ANFANGSPORTION nur bei DEUTLICHEM Fallen, mit derselben gepinnten
         * Fallgrenze wie die Strecke (Toni: der Blutzucker ist praktisch nie
         * flach - zu Beginn der Mahlzeit ist ein kleines negatives Delta kein
         * Grund zu warten). Danach, mit Insulin an Bord, bleibt die Pause
         * streng: eine Wende stoppt die weiteren Portionen (kein Stacking).
         */
        ukfRateMgdlPerMin: Double,
        /** Toni 22.10.: Messzeit des juengsten CGM-Werts [ms] - "die Mahlzeit steigt" zaehlt je Messwert. */
        messTs: Long,
        /** Signal-, Pumpen-, Ledger- und Bahnzustaende (Namen); leer = keine. */
        technisch: List<String>,
        /** Gemessenes Tief in diesem Zyklus (K5): nimmt die Freigabe zurueck. */
        gemessenesTief: Boolean,
        /** E-034 v2: "Mahlzeit" (frueher "Nur Erwartung") am Marker - nur dann gilt die fruehe Versorgung. */
        nurErwartung: Boolean = false,
        /** Toni 24.10.2026: "Snack" am Marker - die fruehe Versorgung mit dem Snack-Skalierer (nur mit [nurErwartung]). */
        snack: Boolean = false,
        /**
         * MAHLZEIT-EINGABE (Toni 25.11.2026): KH-Insulin und Absorptionszeit am Marker - nur bei der Wahl "Mahlzeit". Sie
         * wirkt allein bei der Buchung: die KH-Menge auf Skalierer und Budget, die Absorptionszeit auf die
         * Anfangsportion ([EarlySupply.Settings.forMeal]). Das Fenster kommt ueber die Frist des Dosierkontexts.
         */
        eingabe: EarlySupply.MealInput = EarlySupply.MealInput.NONE,
        /**
         * v2: die Geraetegroessen dieses Zyklus; `null` = kein Insulinmodell.
         * TRAEGE: gerechnet nur, wenn ein v2-Konto gebucht oder fortgeschrieben
         * wird - der Einheitskern bleibt sonst ungebaut wie bisher.
         */
        fruehEingabenVon: () -> ExpectationAccount.EarlyInputs? = { null },
        /**
         * SCHRITT 2 (Toni): die Mahlzeit LAEUFT - die beobachtete Stoerung r (dieselbe wie in F.DRV) liegt ueber der
         * Schwelle "Mahlzeit laeuft ab r" (0 = die Rampen-Unterkante). Dann gilt fuer die WEITEREN Portionen: Fallen erst ab der
         * eingestellten Fallgrenze, und der alte Abwaertsriegel ([riegelHistorisch]) haelt sie nicht auf - weder als
         * Pause noch ueber die Freigabe. Ein aktuelles Abwaertsrisiko, das Tieftor, gemessene Sperren und technische
         * Gruende halten weiter auf. Toni 22.10.: auch nach einem gemessenen Tief dieser Mahlzeit.
         */
        mahlzeitLaeuft: Boolean = false,
        /** Der Abwaertsriegel steht nur noch historisch: Gefahr vorbei, die Hysterese laeuft ([MeasuredDescentGate.Cause]). */
        riegelHistorisch: Boolean = false,
        /** Schritt 2: die beobachtete Fortsetzung der laufenden Mahlzeit fuer den Kontobedarf; `null` = keine. */
        fortsetzung: app.aaps.fuse.core.controller.EarlySupply.Continuation? = null,
        /** KANDIDAT W (Pruefstand): r dieses Zyklus fuer die Wendeerkennung; gelesen nur mit dem Pruefarm W. */
        rSigned: Double? = null,
        /** Rebound nach der Anfangsphase: der Grund dieses Zyklus ([MealReboundPhase]); nach der Halbzeit sperrt er den Nachschlag (K2). */
        reboundNachAnfangsphase: MealReboundPhase.Reason? = null,
        /**
         * HCL STUFE 2 (Toni 25.10.2026): die Rechnung des Bolusrechners, zu der der Marker gehoert; 0 = keine. Ein
         * solcher Marker bucht sein Konto mit dem HCL-Skalierer ([EarlySupply.hclScale]) und sonst nichts
         * ([EarlySupply.Settings.forHcl], keine Schalter G1..G4).
         */
        hclCalcTs: Long = 0L,
        /** HCL Stufe 2: die Rechnung wurde mit dem laufenden Marker zusammengefuehrt - seine fruehe Versorgung entfaellt. */
        hclMerged: Boolean = false,
    ): ErwartungskontoZyklus? {
        val fruehEingaben by lazy(LazyThreadSafetyMode.NONE) { fruehEingabenVon() }
        // KANDIDAT W (Pruefstand): die Vorgeschichte der Wendeerkennung in JEDEM Zyklus - nur mit dem Pruefarm W.
        if (pruefarm?.wende == true && (wendeVerlauf.lastOrNull()?.ts ?: Long.MIN_VALUE) < computeTs) {
            wendeVerlauf.addLast(
                app.aaps.fuse.core.controller.TurnDetector.Point(computeTs, ukfRateMgdlPerMin, rSigned ?: Double.NaN),
            )
            while (wendeVerlauf.first().ts < computeTs - WENDE_VERLAUF_MIN * 60_000L) wendeVerlauf.removeFirst()
        }
        // Die Strecke fragt, ob der Zucker STABIL ist: der Ueberdeckungsbefund ist eine Hochrechnung - ob der Zucker
        // faellt, entscheidet die Fallgrenze der Strecke.
        val gemesseneSperre = sperren.any { it != SPERRE_TIEFTOR || !tieftorNurUeberdeckung }
        // Die Strecke: mit den GEPINNTEN Grenzen des laufenden Kontos, sonst
        // mit den eingestellten (die am naechsten Druck gepinnt werden).
        val laufend = episodes.expectation?.takeIf { ekGilt && it.authId == dosingCtx.authorizationId }
        val grenzeBg = laufend?.stabilityBgMgdl ?: cfg.expectationStabilityBgMgdl
        val dauerMin = laufend?.stabilityMin ?: cfg.expectationStabilityMin
        val fallGrenze = laufend?.stabilityFallMgdlPerMin ?: cfg.expectationStabilityFallMgdlPerMin
        val faelltFuerStrecke = !ukfRateMgdlPerMin.isFinite() || ukfRateMgdlPerMin < -fallGrenze
        if (ekStabilLetzteTs > 0L && computeTs - ekStabilLetzteTs > ExpectationAccount.MAX_OBSERVATION_GAP_MIN * 60_000L) {
            ekStabilSeit = null
            ekFolgeStabilSeit = null
        }
        ekStabilLetzteTs = computeTs
        // Schritt 2: die Strecke der weiteren Portionen lebt nur in Zyklen, die sie pruefen - jeder andere (ausserhalb des
        // Kontos, Kontextabweichung, ohne Modell) setzt sie zurueck.
        val folgeSeitVorher = ekFolgeStabilSeit
        ekFolgeStabilSeit = null
        ekStabilSeit = ExpectationAccount.Stability.since(
            ekStabilSeit, computeTs, bgMgdl, grenzeBg, falling = faelltFuerStrecke, measuredLock = gemesseneSperre,
        )
        val stabil = ExpectationAccount.Stability.stable(ekStabilSeit, computeTs, dauerMin)
        // Toni 22.10.: die Reihe steigender Messwerte laeuft wie die Strecke in JEDEM Zyklus mit.
        ekSteigt = ekSteigt.next(messTs, ukfRateMgdlPerMin)
        // DIE ANFANGSPORTION KOMMT BEIM DRUCK (Toni: "auch das Druecken des Markers ist meine Entscheidung",
        // "die erste Dosis ist die wichtigste und die muss frueh kommen"). Fuer die offene Anfangsportion zaehlt nicht die
        // Strecke (Dauer, alter Riegel, vorhergesagtes Abwaertsrisiko, Ueberdeckungsbefund), sondern nur: Zucker ueber der
        // Stabilitaetsgrenze, kein gemessenes Tief, kein Fallen ueber der eingestellten Fallgrenze. Gemessene Sperren
        // (Tief, Tieftor MEASURED_LOW) und technische Gruende halten sie ueber die Pause auf.
        val sperrenAnfang = sperren.filter { it == "SAFETY" || (it == SPERRE_TIEFTOR && !tieftorNurUeberdeckung) }
        val stabilAnfang = bgMgdl > grenzeBg && !gemessenesTief && !faelltFuerStrecke && sperrenAnfang.isEmpty()
        if (!ekGilt || vorschau == null) return null
        // Die Vorschau muss der echte Kontext sein - sonst gilt das Konto in
        // diesem Zyklus nicht (Onset und H8 sind dann trotzdem schon aus).
        if (!dosingCtx.mealAuthorized || dosingCtx.authorizationId != vorschau.authorizationId ||
            dosingCtx.authorizationExpiresAt != vorschau.authorizationExpiresAt
        ) {
            ekKontextAbweichungThisCycle = true
            return null
        }
        var konto = episodes.expectation
        var armiert = false
        if (konto == null || konto.authId != dosingCtx.authorizationId) {
            // KONSOLIDIERUNG: jeder Druck bucht ein v2-Konto. "Nur Erwartung" bucht das Gesamtbudget nach Kurve;
            // "Nur Marker" (Toni: fuer Snacks oder unsichere Mahlzeiten) bucht Budget 0 - dann fliesst nur der
            // gemessene Anteil, und der Liveness-Kanal bleibt an (Toni 26.10.). Konsolidierung 2.0: das Konto v1 ist entfallen - ist die fruehe Versorgung aus oder
            // ungueltig eingestellt, bucht der Druck ein v2-Konto mit Budget 0 und neutralen Pins (keine Portion,
            // kein Schalter); bei ungueltigen Kontoparametern ein Konto ohne Erwartung. Weniger Insulin, nie mehr.
            val params = cfg.expectationParams
            // HCL Stufe 2: der Marker aus dem Bolusrechner bucht nur den Skalierer der Rechnung - kein Budget, keine
            // Portion, keine Schalter. Fehlt die Rechnung (nicht mehr gespeichert), ist er 0: keine Anrechnung.
            val hclSkalierer = if (hclCalcTs <= 0L || hclMerged) null else params?.let { p ->
                hclMahlzeiten.rechnung(hclCalcTs)
                    ?.let { app.aaps.fuse.core.controller.EarlySupply.hclScale(it.carbsInsulinU, p.curve) } ?: 0.0
            }
            // Kandidat, Toni 11.11.2026: der Knopf bucht mit dem Skalierer der Tageszeit des Markers; der Marker aus dem
            // Bolusrechner bleibt bei dem der Rechnung. MAHLZEIT-EINGABE (Toni 25.11.2026): mit KH-Menge oder
            // Absorptionszeit am Marker bucht die Wahl "Mahlzeit" damit; ohne Eingabe wie bisher.
            val frueh = if (hclSkalierer != null) app.aaps.fuse.core.controller.EarlySupply.Settings.forHcl(hclSkalierer)
            else ekFruehEinstellungen(cfg, nurErwartung, snack, markerTs = dosingCtx.authorizationId, eingabe = eingabe)
            val schalter =
                if (hclSkalierer == null && cfg.earlySupplySettings != null) cfg.earlySupplySwitches
                else app.aaps.fuse.core.controller.EarlySupply.Switches.NONE
            konto = if (params != null) {
                // Ein Budget braucht das Insulinmodell. Fehlt es, wird jetzt
                // nicht gebucht (kein stiller Wechsel der Regel fuer die ganze
                // Mahlzeit) - gebucht wird im naechsten Zyklus mit Modell (s.
                // `ekGilt`). Ein Konto ohne Budget braucht kein Modell.
                val wirkung = fruehEingaben?.unitAction
                    ?: if (ekBuchungBrauchtModell(cfg, nurErwartung)) return null else KEINE_WIRKUNG
                ExpectationAccount.armEarly(
                    authId = dosingCtx.authorizationId,
                    windowEndTs = dosingCtx.authorizationExpiresAt,
                    params = params,
                    settings = frueh,
                    switches = schalter,
                    startStable = stabil || stabilAnfang,
                    nowTs = computeTs,
                    bgMgdl = bgMgdl,
                    isfMgdlPerU = isfMgdlPerU,
                    unitAction = wirkung,
                    // Toni: "nach Tief" nur, wenn er BEIM DRUCK im Tief ist - der Zucker unter der Stabilitaetsgrenze
                    // oder ein gemessenes Tief. Ein Tief VOR dem Druck zaehlt nicht (das Rebound-Fenster bremst die
                    // Mahlzeit nie), und ein Fallen laesst nur die Anfangsportion warten. Das Delta ueber der Grenze
                    // aendert das Budget nicht (nur den Zeitpunkt).
                    afterLow = !(bgMgdl > grenzeBg) || gemessenesTief,
                )
            } else ExpectationAccount.armWithoutExpectation(
                authId = dosingCtx.authorizationId,
                windowEndTs = dosingCtx.authorizationExpiresAt,
                startStable = stabil,
                nowTs = computeTs,
                bgMgdl = bgMgdl,
                isfMgdlPerU = isfMgdlPerU,
            )
            armiert = true
            ekArmiertFuerAuth = dosingCtx.authorizationId
        }
        // v2: Hauptschalter aus (jetzt oder schon einmal in dieser Episode) =
        // kein Erwartungsanteil mehr fuer diese Mahlzeit; der gemessene Anteil
        // laeuft weiter.
        // Gemessene Sperren (Tief, Abwaertsrisiko, Safety, Riegel) bleiben hart. Solange die Anfangsportion offen ist,
        // gilt fuers Fallen die Fallgrenze; nach ihr wieder die strenge Kanalkonstante - ausser die Mahlzeit laeuft
        // (Schritt 2, unten), auch nach einem Tief (Toni 22.10.).
        val anfangOffen = konto.early != null && !konto.initialDone &&
            computeTs - konto.authId < (app.aaps.fuse.core.controller.EarlySupply.INITIAL_WINDOW_MIN * 60_000.0).toLong()
        // KANDIDAT W (Pruefstand): die Wende zur naechsten Welle und die Wende nach unten - nur mit dem Pruefarm W, im
        // Produkt null. Eine Wendephase gibt es nur nach dem Anfang, ab der Anpassung, ohne Tief-Sperre und ueber
        // der Stabilitaetsgrenze. Gemessene Sperren und technische Gruende pausieren sie wie jede Portion, beenden sie
        // aber nicht - ein Zyklus "Pumpe beschaeftigt" beendete sonst die Phase samt Sperre. In der Wendephase gilt fuer
        // die weiteren Portionen, was bei laufender Mahlzeit gilt (Fallgrenze, alter Riegel, Fortsetzung, eigene Strecke).
        val wende: ExpectationAccount.Turn? = if (pruefarm?.wende != true || konto.early == null) null else {
            if (wendeFuerAuth != konto.authId) {
                wendeZustand = app.aaps.fuse.core.controller.TurnDetector.State()
                wendeFuerAuth = konto.authId
            }
            val erlaubt = !anfangOffen && !konto.earlyLowLocked && bgMgdl > grenzeBg && !gemessenesTief &&
                (computeTs - konto.authId) / 60_000.0 >= app.aaps.fuse.core.controller.EarlySupply.ADAPT_FROM_MIN
            val w = app.aaps.fuse.core.controller.TurnDetector.step(
                wendeZustand, wendeVerlauf.toList(), computeTs, upAllowed = erlaubt, stopAllowed = !anfangOffen,
            )
            wendeZustand = w.state
            // Die Zyklusdauer fuer die Rate der Wendephase: seit dem vorigen Zyklus, hoechstens WENDE_ZYKLUS_MAX_MIN.
            val vorigerTs = wendeVerlauf.getOrNull(wendeVerlauf.size - 2)?.ts
            ExpectationAccount.Turn(
                active = w.active, rampFactor = w.rampFactor, stop = w.stop, sinceTs = w.state.sinceTs,
                accel5MgdlPerMin = w.accel5, event = w.event,
                cycleMin = if (vorigerTs == null) 1.0 else ((computeTs - vorigerTs) / 60_000.0).coerceIn(0.0, WENDE_ZYKLUS_MAX_MIN),
            )
        }
        val wendeAktiv = wende?.active == true
        // TONI 22.10.: DIE MAHLZEIT STEIGT - "waehrend aktiver Mahlzeiten darf nichts blockieren, solange Bedarf da ist und
        // BG steigt muss FUSE entsprechend Mahlzeitenbudget liefern". UKF-Trend mindestens +1 in zwei Messwerten
        // hintereinander (ein einzelner Ausreisser zaehlt nicht), nur fuer die weiteren Portionen, ueber der
        // Stabilitaetsgrenze und ueber "Mahlzeit steigt ab" (Toni 23.10.: ein Hochfedern nach einem Abfall ist kein
        // Anstieg der Mahlzeit), ohne gemessenes Tief und im Fenster. Dann wartet die Freigabe nicht auf die Strecke, das
        // Einfrieren haelt nicht auf, der alte Riegel haelt nicht (wie bei laufender Mahlzeit), und Guard und Schwanz
        // pruefen die Portion nicht (G1/G2 wie bei der Anfangsportion). Weiter halten: ein gemessenes Tief, das gemessene
        // Abwaertsrisiko (Schutz-Null), technische Gruende, maxIOB, iobTH, die Expositionsgrenze und die Portionsdeckel.
        // Steigt der Zucker nicht mehr, gilt wieder alles wie bisher. Ob noch etwas fliessen darf, sagt der Rest im Konto
        // (mit Nachschlag erst nach dem Schritt bekannt).
        val steigtAbBg = max(grenzeBg, cfg.mealRisingMinBgMgdl)
        // K2 (Toni 27.11.2026): liegt das juengste Tief nach der Halbzeit der angenommenen Mahlzeitwirkung, sperrt das
        // Konto den Nachschlag fuer den Rest der Mahlzeit (die Sperre lebt im Konto, auch nach dem Rebound-Fenster und
        // ueber einen Neustart). Ein Tief in der Anfangsphase - auch bei leerem Konto - sperrt ihn nicht.
        val k2Sperrt = reboundNachAnfangsphase == MealReboundPhase.Reason.AFTER_HALF_TIME
        val steigt = konto.early != null && !anfangOffen && ekSteigt.rising && bgMgdl > steigtAbBg && !gemessenesTief &&
            computeTs < konto.windowEndTs
        // SCHRITT 2 (Toni): laeuft die Mahlzeit, gelten fuer die weiteren Portionen die eingestellte Fallgrenze statt der
        // Kanalkonstante, und der alte Riegel haelt sie nicht auf. Toni 22.10.: auch nach einem gemessenen Tief dieser
        // Mahlzeit.
        val folgeImLauf = konto.early != null && !anfangOffen && (mahlzeitLaeuft || wendeAktiv)
        val folgeFrei = folgeImLauf || steigt
        val faelltFuerPause = if (anfangOffen || folgeFrei) faelltFuerStrecke else faellt
        // Ebenso die Pause (Toni): die offene Anfangsportion halten nur gemessene Sperren auf (Tief, Tieftor
        // MEASURED_LOW) - weder der alte Riegel noch ein vorhergesagtes Abwaertsrisiko noch der Ueberdeckungsbefund. Das
        // Fallen prueft FALLING mit der Fallgrenze, dazu die technischen Gruende. Nach ihr gelten alle Sperren wie bisher;
        // bei laufender oder steigender Mahlzeit ohne den alten Riegel.
        val sperrenFuerPause = when {
            anfangOffen -> sperrenAnfang
            folgeFrei && riegelHistorisch -> sperren.filter { it != "LATCH" }
            else -> sperren
        }
        // Die Freigabe der weiteren Portionen bei laufender Mahlzeit: eine eigene Strecke mit derselben Dauer - ueber der
        // Stabilitaetsgrenze, kein gemessenes Tief, kein Fallen ueber der Fallgrenze, keine haltende Sperre. Nur der alte
        // Riegel setzt sie nicht zurueck; sonst hielte er die weiteren Portionen ueber die Strecke doch auf. Sie lebt nur im
        // Speicher: nach einem Neustart beginnt sie neu wie die Strecke selbst (Codex-Befund P0).
        ekFolgeStabilSeit = if (!folgeImLauf) null else ExpectationAccount.Stability.since(
            folgeSeitVorher, computeTs, bgMgdl, grenzeBg, falling = faelltFuerStrecke,
            measuredLock = gemessenesTief || sperrenFuerPause.isNotEmpty(),
        )
        val stabilFolge = folgeImLauf && ExpectationAccount.Stability.stable(ekFolgeStabilSeit, computeTs, dauerMin)
        val pausenGruende = sperrenFuerPause + listOfNotNull("FALLING".takeIf { faelltFuerPause }) + technisch +
            listOfNotNull("EARLY_SUPPLY_OFF".takeIf { konto.early?.let { it.withdrawn || !cfg.earlySupplyEnabled } == true }) +
            // HCL Stufe 2: mit dem Bolusrechner zusammengefuehrt - schon in diesem Zyklus keine Portion mehr.
            listOfNotNull("HCL_MERGED".takeIf { hclMerged && konto.early != null })
        val pausiert = pausenGruende.isNotEmpty()
        // RUECKNAHME DER FREIGABE (K5b; Codex-Befund P0): das gemessene Tief
        // dieses Zyklus, ein Tief aus einem Abbruchzyklus dieser Autorisierung
        // - oder ein Neustart, nach dem die Freigabe in diesem Prozess noch
        // nicht bestaetigt ist (wie die Pinnung: nach einem Neustart beginnt
        // die Strecke neu; so geht ein Tief aus Abbruchzyklen vor dem
        // Neustart nie verloren).
        val ruecknahmeGrund = when {
            ekRuecknahmeOffenFuerAuth != 0L && ekRuecknahmeOffenFuerAuth == konto.authId -> "LOW_ON_ABORT"
            gemessenesTief -> "LOW"
            konto.released && !armiert && ekFreigabeBestaetigtFuerAuth != konto.authId -> "RESTART"
            else -> null
        }
        ekRuecknahmeOffenFuerAuth = 0L
        val tiefGrund = ruecknahmeGrund.takeIf { it == "LOW" || it == "LOW_ON_ABORT" }
        // Toni 23.10.: den Nachschlag herunterstellen wirkt sofort - schon in diesem Zyklus, also vor dem Schritt;
        // heraufstellen erst ab dem naechsten Marker.
        val fruehPins = konto.early
        val nachschlag = min(fruehPins?.topUpShare ?: 0.0, cfg.earlySupplySettings?.topUpShare ?: 0.0)
        if (fruehPins != null && nachschlag != fruehPins.topUpShare) konto = konto.copy(
            early = fruehPins.copy(topUpShare = nachschlag), topUpU = min(konto.topUpU, nachschlag * konto.a0U),
        )
        val (neu, eval) = ExpectationAccount.step(
            konto,
            ExpectationAccount.Inputs(
                nowTs = computeTs,
                ageMin = (computeTs - konto.authId) / 60_000.0,
                bgMgdl = bgMgdl,
                targetMgdl = targetMgdl,
                isfMgdlPerU = isfMgdlPerU,
                iobTotalU = iobTotalU,
                activityUPerMin = activityUPerMin,
                paused = pausiert,
                stableNow = stabil || (anfangOffen && stabilAnfang) || stabilFolge,
                measuredLow = ruecknahmeGrund != null,
                // v2: nur ein GEMESSENES Tief sperrt die fruehe Versorgung - der Neustart nimmt nur die Freigabe.
                lowLocksEarlySupply = tiefGrund != null,
                rising = steigt,
                early = if (konto.early != null) fruehEingaben else null,
                // KANDIDAT W (Pruefstand): in der Wendephase zaehlt die beobachtete Fortsetzung schon unter der Schwelle.
                continuation = (fortsetzung ?: if (wendeAktiv) ekFortsetzung(rSigned, isfMgdlPerU, cfg, ohneSchwelle = true) else null)
                    .takeIf { folgeImLauf },
                turn = wende,
                topUpFrozen = k2Sperrt,
            ),
        )
        if (neu.released) ekFreigabeBestaetigtFuerAuth = neu.authId
        // ABSCHALTEN WIRKT SOFORT UND FUER DIE GANZE EPISODE (Codex 11.10.,
        // Punkt 9): einmal aus, ist das Recht dieser Autorisierung entzogen -
        // wieder an gilt es erst ab dem naechsten Marker. (Konsolidierung 2.0:
        // die gleiche Regel fuer die v1-Guard-Ausnahme ist mit ihr entfallen.)
        // E-034 v2: der Hauptschalter entzieht die fruehe Versorgung, ein
        // einzelner Schalter G1..G4 sein Recht, jeweils fuer den Rest der Mahlzeit.
        val gefuehrt = neu.early?.let { e ->
            val schalter = e.switches.and(cfg.earlySupplySwitches)
            // HCL Stufe 2: die Zusammenfuehrung mit dem Bolusrechner entzieht die fruehe Versorgung fuer den Rest der
            // Mahlzeit - wie der Hauptschalter (Codex: Rechner und Knopf bei derselben Mahlzeit zusammenfuehren).
            val entzogen = e.withdrawn || !cfg.earlySupplyEnabled || hclMerged
            if (schalter == e.switches && entzogen == e.withdrawn) neu
            else neu.copy(early = e.copy(switches = schalter, withdrawn = entzogen))
        } ?: neu
        episodes.expectation = gefuehrt
        return ErwartungskontoZyklus(
            state = gefuehrt, eval = eval,
            armiertInDiesemZyklus = armiert, stabil = stabil, pausiert = pausiert,
            pausenGruende = pausenGruende,
            ruecknahmeGrund = ruecknahmeGrund.takeIf { eval.releaseRevoked },
            tiefGrund = tiefGrund.takeIf { gefuehrt.early != null },
            // G1..G4: festgehalten UND bisher nie abgeschaltet (s. oben).
            fruehSchalter = gefuehrt.early?.switches,
            mahlzeitLaeuft = folgeImLauf,
            stabilFolge = stabilFolge,
            wende = wende,
            mahlzeitSteigt = steigt,
        )
    }

    /**
     * E-034 v2: die Einstellungen, mit denen ein Druck jetzt sein Konto bucht - "Nur Erwartung" mit eingeschalteter
     * fruehen Versorgung die eingestellten, "Nur Marker" ohne Budget, ohne (oder mit ungueltiger) frueher Versorgung
     * die neutralen (Konsolidierung 2.0: statt des Kontos v1).
     */
    /**
     * SCHRITT 2 (Toni): die beobachtete Fortsetzung der laufenden Mahlzeit - r ueber der Schwelle "Mahlzeit laeuft ab r",
     * als Rate r / [isfMgdlPerU], abklingend wie der Antrieb der Bahn. EIN Helfer fuer Kontobedarf, Guard und Schwanz;
     * `null` = die Mahlzeit laeuft nicht (oder nicht rechenbar). [ohneSchwelle]: KANDIDAT W (Pruefstand) - in der
     * Wendephase zaehlt jedes positive r.
     */
    private fun ekFortsetzung(
        rSigned: Double?, isfMgdlPerU: Double, cfg: Config, ohneSchwelle: Boolean = false,
    ): app.aaps.fuse.core.controller.EarlySupply.Continuation? =
        rSigned?.takeIf {
            it.isFinite() && it > 0.0 && (ohneSchwelle || it >= cfg.mahlzeitLaeuftAbR) && isfMgdlPerU.isFinite() && isfMgdlPerU > 0.0
        }
            ?.let { app.aaps.fuse.core.controller.EarlySupply.Continuation(it / isfMgdlPerU, cfg.driveTauMin.toDouble()) }

    /** HCL Stufe 2: die Bahnen MIT der bestaetigten Mahlzeit aus dem Bolusrechner, die Guard und Schwanz pruefen. */
    private class HclBahnen(
        val prediction: PredictorResult,
        val restraint: PredictorResult?,
        val tailBase: TailLiability.Input,
        /** `null` = Schwanz-Guard aus. */
        val tail: TailLiability.Report?,
    )

    /** Die gemeinsame Bilanz der Rechner-Mahlzeit in diesem Zyklus ([mahlzeitBilanz]). */
    private class BilanzZyklus(
        val ergebnis: MealBalance.Result,
        /** Die Grenze des SMB-Wegs: G minus der geplante Kanal-Rest [U] ([MealBalance.smbCapU]); `null` = keine. */
        val smbGrenzeU: Double?,
        val minutenSeitMarker: Double,
        /** Das noch wirkende Insulin der Mahlzeit (Boli und SMB seit der Rechnung) [U]. */
        val episodeIobU: Double,
        /** Die angekuendigten eCarbs dieser Mahlzeit [g]. */
        val eCarbsG: Double,
        /** Die beobachtete Mahlzeitwirkung seit dem Marker [U]; `null` = nicht gueltig. */
        val beobachtetU: Double?,
    )

    /**
     * DIE GEMEINSAME BILANZ DER RECHNER-MAHLZEIT (Entwurf B, Toni 05.11.2026: Grundfunktion ohne Schalter) - ein Zyklus
     * [MealBalance.cycle] fuer den laufenden Marker aus dem Bolusrechner, mit oder ohne eCarbs. Die Episode lebt laenger
     * als das Kontofenster - solange eCarbs angekuendigt laufen oder Insulin der Mahlzeit wirkt - und steht deshalb
     * restartfest im Ledger ([EpisodeBudgets.mealBalance]): die beobachtete Mahlzeitwirkung (im Kontofenster die des
     * Kontos, danach mit derselben Rechnung fortgeschrieben, [ExpectationAccount.observe]) und die Aufnahmezuordnung der
     * eCarbs. Ein neuer Rechner-Marker uebernimmt die eCarbs der laufenden Episode mit Herkunft und verbuchter Aufnahme
     * ([MealBalance.inherit]); jede Mahlzeit behaelt ihre eigene Bestaetigung und Ruecknahme.
     *
     * `null` = keine Episode, sie ist vorbei, oder in diesem Zyklus fehlt ein Eingang (eCarbs oder Boli nicht lesbar) -
     * dann rechnet der Zyklus wie ohne Bilanz.
     */
    @Suppress("LongParameterList")
    private fun mahlzeitBilanz(
        cfg: Config,
        episodes: EpisodeBudgets,
        markerTs: Long,
        hclCalcTs: Long,
        hclMerged: Boolean,
        z: ErwartungskontoZyklus?,
        computeTs: Long,
        signal: FuseSignalSource.Signal,
        activityUPerMin: Double,
        state: FuseController.State,
        transportU: Double,
        kanalPlanU: Double,
        boli: () -> List<BS>?,
    ): BilanzZyklus? {
        val konto = episodes.expectation?.takeIf { markerTs > 0L && it.authId == markerTs }
        val rechnung = if (cfg.hclMealsEnabled && hclCalcTs > 0L && !hclMerged) hclMahlzeiten.rechnung(hclCalcTs) else null
        val kurve = konto?.curve()
        if (konto == null || rechnung == null || kurve == null) {
            // Ein Marker ohne Rechnung beendet die Bilanz. Fehlt einer Rechner-Mahlzeit nur Konto oder Kurve, bleibt die
            // Episode stehen: ein eben gesetzter Marker uebernimmt ihre eCarbs dann im naechsten Zyklus.
            if (rechnung == null) episodes.mealBalance = null
            return null
        }
        val gespeichert = episodes.mealBalance
        val vorher = gespeichert?.takeIf { it.authId == konto.authId }
        if (vorher?.done == true) return null
        // Die beobachtete Mahlzeitwirkung: solange das Konto rechnet, seine (eine Quelle); danach selbst fortgeschrieben.
        val kontoJetzt = z?.state?.takeIf { it.authId == konto.authId }
        val beobachtung = when {
            kontoJetzt != null -> ExpectationAccount.Observation(
                kontoJetzt.disturbanceU, kontoJetzt.disturbanceValid, kontoJetzt.lastObsTs, kontoJetzt.lastBgMgdl,
            )
            vorher != null -> ExpectationAccount.observe(
                vorher.observation, computeTs, signal.q1, activityUPerMin, state.isfMgdlPerU, konto.isfAtMarkerMgdlPerU,
            )
            else -> ExpectationAccount.Observation(konto.disturbanceU, konto.disturbanceValid, konto.lastObsTs, konto.lastBgMgdl)
        }
        // UEBERLAPPENDE RECHNER-MAHLZEITEN (Codex 05.11.2026): der neue Marker uebernimmt die eCarbs der laufenden Episode
        // mit Herkunft und verbuchter Aufnahme - ihr Rest geht weder verloren, noch beginnt er neu.
        val basis = vorher ?: gespeichert?.takeIf { MealBalance.inherits(it, konto.authId, computeTs) }
            ?.let { MealBalance.inherit(it, konto.authId, beobachtung) }
        val zuordnung = basis?.attribution ?: ECarbs.CobAttribution()
        val uebernommen = basis?.eCarbs.orEmpty().filter { it.originAuthId != konto.authId }
        // Ohne lesbare eCarbs oder Boli rechnet die Bilanz in diesem Zyklus nicht - die Beobachtung laeuft weiter.
        fun ohneRechnung(): BilanzZyklus? {
            episodes.mealBalance = MealBalance.Episode(konto.authId, beobachtung, zuordnung, eCarbs = basis?.eCarbs.orEmpty())
            return null
        }
        val eintraege = eCarbsQuelle.eintraege(konto.authId, uebernommen) ?: return ohneRechnung()
        val teile = eintraege.filter { it.ref.originAuthId == konto.authId }.flatMap { it.teile }.sortedBy { it.ts }
        val frueher = eintraege.filter { it.ref.originAuthId != konto.authId }.groupBy { it.ref.originAuthId }
            .map { (herkunft, e) -> MealBalance.EarlierECarbs(herkunft, e.flatMap { it.teile }.sortedBy { it.ts }) }
        // Das Insulin der Mahlzeit: der Rechner-Bolus und alles danach. Ab der Rechnung, nicht erst ab dem Marker - steht
        // die Mahlzeit in der Zukunft, setzt FUSE den Marker erst bei der Meldung, nach dem Bolus.
        val ab = min(konto.authId, rechnung.calcTs)
        val episodeIobU = boli()
            ?.filter { it.isValid && it.type != BS.Type.PRIMING && it.timestamp >= ab }
            ?.sumOf { it.iobCalc(computeTs).iobContrib }
            ?: return ohneRechnung()
        val minuten = (computeTs - konto.authId) / 60_000.0
        val ergebnis = MealBalance.cycle(
            MealBalance.Input(
                nowTs = computeTs,
                minutesSinceMarker = minuten,
                windowMin = (konto.windowEndTs - konto.authId) / 60_000.0,
                immediateCarbsU = rechnung.carbsInsulinU,
                phi0 = konto.phi0,
                curve = kurve,
                observedU = beobachtung.disturbanceU.takeIf { beobachtung.valid },
                eCarbs = teile,
                icGPerU = rechnung.icGPerU,
                bgMgdl = signal.q1,
                targetMgdl = state.targetMgdl,
                isfMgdlPerU = state.isfMgdlPerU,
                driveMgdlPerMin = signal.rSigned ?: Double.NaN,
                driveTauMin = cfg.driveTauMin.toDouble(),
                iobU = state.netIobU,
                transportU = transportU,
                episodeIobU = episodeIobU,
                earlierECarbs = frueher,
            ),
            zuordnung,
        )
        // Vorbei: nichts mehr angekuendigt und kein Insulin der Mahlzeit mehr - fuer diesen Marker kommt sie nicht zurueck.
        val vorbei = !ergebnis.announcedActive && episodeIobU <= MealBalance.EPISODE_IOB_MIN_U
        episodes.mealBalance = MealBalance.Episode(
            konto.authId, beobachtung, ergebnis.attribution, done = vorbei,
            eCarbs = eintraege.map { it.ref }.filter { it.entryId > 0L },
        )
        if (vorbei) return null
        return BilanzZyklus(
            ergebnis = ergebnis,
            smbGrenzeU = MealBalance.smbCapU(ergebnis.balanceU, kanalPlanU),
            minutenSeitMarker = minuten,
            episodeIobU = episodeIobU,
            eCarbsG = teile.sumOf { it.grams },
            beobachtetU = beobachtung.disturbanceU.takeIf { beobachtung.valid },
        )
    }

    /** HCL Stufe 2: die Anrechnung dieses Zyklus fuer einen Marker aus dem Bolusrechner. */
    private class HclZyklus(
        val calcTs: Long,
        val merged: Boolean,
        /** Warum nicht angerechnet wird; `null` = die Anrechnung gilt ([bahnen] gesetzt). */
        val grund: String?,
        /** Der Skalierer des Kontos (KH-Insulin / Kurvenende), 0 ohne Konto. */
        val skalierer: Double,
        /** Was Guard und Schwanz davon anrechnen ([EarlySupply.hclGuardScale]). */
        val skala: Double,
        val bahnen: HclBahnen?,
    )

    /**
     * HCL STUFE 2 (Toni 25.10.2026, Entwurf B): die Bahnen MIT der bestaetigten Mahlzeit fuer Guard und Schwanz -
     * dieselbe Rechnung wie G3/G4 der fruehen Versorgung ([EarlySupply.withExpectation],
     * [EarlySupply.tailLowerWithExpectation]), mit der HCL-Anrechnung ([EarlySupply.hclGuardScale]) und, solange die
     * Mahlzeit laeuft, ihrer beobachteten Fortsetzung wie dort. `null` = der Marker kommt nicht aus dem Bolusrechner;
     * ein Ergebnis ohne [HclZyklus.bahnen] nennt den Grund, warum in diesem Zyklus nicht angerechnet wird.
     */
    @Suppress("LongParameterList")
    private fun hclAnrechnung(
        cfg: Config,
        calcTs: Long,
        merged: Boolean,
        z: ErwartungskontoZyklus?,
        computeTs: Long,
        prediction: PredictorResult,
        restraint: PredictorResult?,
        tailBase: TailLiability.Input,
        tailAn: Boolean,
        lowThreat: LowThreatGate.Verdict,
        /** Gemessenes Tief (Sicherheitsgrund), Abwaertsrisiko oder Abwaertsriegel in diesem Zyklus. */
        gemessenGesperrt: Boolean,
        rSigned: Double?,
        isfFallback: Double,
    ): HclZyklus? {
        if (calcTs <= 0L) return null
        val konto = z?.state
        fun ohne(grund: String) = HclZyklus(calcTs, merged, grund, konto?.phi0 ?: 0.0, 0.0, null)
        if (!cfg.hclMealsEnabled) return ohne("SWITCH_OFF")
        if (merged) return ohne("MERGED")
        if (z == null || konto == null) return ohne("NO_ACCOUNT")
        val kurve = konto.curve() ?: return ohne("NO_CURVE")
        if (z.eval.expired) return ohne("EXPIRED")
        if (konto.earlyLowLocked) return ohne("LOW_LOCK")
        if (lowThreat != LowThreatGate.Verdict.NONE) return ohne("LOW_THREAT")
        if (gemessenGesperrt) return ohne("MEASURED_LOCK")
        val skala = app.aaps.fuse.core.controller.EarlySupply.hclGuardScale(
            konto.phi0, (computeTs - konto.authId) / 60_000.0, konto.disturbanceU, konto.disturbanceValid, kurve,
        )
        if (!(skala > 0.0)) return ohne("NOT_CONFIRMED")
        val isf = konto.isfAtMarkerMgdlPerU.takeIf { it.isFinite() && it > 0.0 } ?: isfFallback
        val fortsetzung = if (z.mahlzeitLaeuft) ekFortsetzung(rSigned, isf, cfg) else null
        val alterAmAnkerMin = (prediction.predictionAnchorTs - konto.authId) / 60_000.0
        fun mit(bahn: PredictorResult) = app.aaps.fuse.core.controller.EarlySupply.withExpectation(
            bahn, alterAmAnkerMin, kurve, konto.horizonMin, skala, isf, fortsetzung,
        )
        val schwanzBasis = tailBase.copy(
            lowerBgAtH = app.aaps.fuse.core.controller.EarlySupply.tailLowerWithExpectation(
                tailBase.lowerBgAtH, prediction, alterAmAnkerMin, kurve, konto.horizonMin, skala, isf, fortsetzung,
            ),
        )
        return HclZyklus(
            calcTs, merged, null, konto.phi0, skala,
            HclBahnen(mit(prediction), restraint?.let { mit(it) }, schwanzBasis, if (tailAn) TailLiability.evaluate(schwanzBasis) else null),
        )
    }

    /**
     * Was der Druck bucht: "Mahlzeit" die Einstellungen, "Snack" mit dem Snack-Skalierer, "Nur Marker" Budget 0.
     *
     * Kandidat, Toni 11.11.2026: bei "Mahlzeit" gilt der Skalierer des Tageszeitfensters, in dem der Marker liegt
     * ([markerTs]), wenn dort einer gesetzt ist ([EarlySupply.TimeOfDayScales]). Es zaehlt die Uhrzeit des MARKERS,
     * nicht die des Zyklus - kommt die Buchung erst spaeter (das Insulinmodell fehlte, ein Neustart lag vor dem ersten
     * Zyklus) und liegt dazwischen eine Fenstergrenze, bucht sie trotzdem das Fenster des Markers. Ein "Snack" bucht
     * weiter hoechstens so viel wie diese Mahlzeit; "Nur Marker" bleibt beim allgemeinen Skalierer. Ohne [markerTs]
     * (die Frage nach dem Budget-Max) wie bisher.
     *
     * MAHLZEIT-EINGABE (Toni 25.11.2026): bei "Mahlzeit" mit einer [eingabe] am Marker bestimmt die KH-Menge die Hoehe
     * (statt des Skalierers der Tageszeit, gemessen an der Erwartungskurve) und die Absorptionszeit die Anfangsportion
     * ([EarlySupply.Settings.forMeal]). Ohne Eingabe und ohne gueltige Kurve wie bisher. Ein "Snack" traegt keine
     * Eingabe.
     */
    private fun ekFruehEinstellungen(
        cfg: Config, nurErwartung: Boolean, snack: Boolean = false, markerTs: Long? = null,
        eingabe: EarlySupply.MealInput = EarlySupply.MealInput.NONE,
    ): EarlySupply.Settings =
        cfg.earlySupplySettings?.let { s ->
            if (!nurErwartung || !cfg.earlySupplyEnabled) s.copy(budgetMaxU = 0.0)
            else {
                val tageszeit = markerTs?.let { TageszeitSkalierer.fuerMarker(cfg.earlySupplyTimeScales, it) }
                val kurve = cfg.expectationParams?.curve
                when {
                    snack -> s.forTimeOfDay(tageszeit).forSnack(cfg.earlySupplySnackScale)
                    kurve != null -> s.forMeal(tageszeit, eingabe, kurve)
                    else -> s.forTimeOfDay(tageszeit)
                }
            }
        } ?: EarlySupply.Settings.NEUTRAL

    /** E-034 v2: braucht die Buchung jetzt das Insulinmodell? Nur ein moegliches Budget > 0 braucht es. */
    private fun ekBuchungBrauchtModell(cfg: Config, nurErwartung: Boolean): Boolean =
        cfg.expectationParams != null && ekFruehEinstellungen(cfg, nurErwartung).budgetMaxU > 0.0

    /** Die Einheitswirkung eines Kontos ohne Budget: es braucht keine (Budget 0 bleibt 0). */
    private val KEINE_WIRKUNG: (Double) -> Double = { 0.0 }

    /**
     * E-034: das spaete Abwaertsrisiko des Marker-Aufschubs schon VOR dem
     * Regler - dieselbe reine Rechnung wie an der Aufschubstelle (gleiche
     * Eingaben, dieselbe reine Ablaufpruefung des Aufschubs), damit es den
     * Erwartungsanteil auf allen Wegen pausiert und nicht nur die Hebung.
     */
    private fun ekSpaetesAbwaertsrisiko(
        cfg: Config,
        episodes: app.aaps.fuse.plugin.ledger.EpisodeBudgets,
        computeTs: Long,
        markerTs: Long,
        step: ObserverStep,
        signal: FuseSignalSource.Signal,
        iobTotal: app.aaps.core.interfaces.aps.IobTotal,
        isf: Double,
    ): Boolean {
        val aufschub = DeferredPrime.expireIfDue(episodes.deferredPrime, computeTs)
        if (!(cfg.deferredPrimeEnabled && aufschub.pinnedForMarkerTs > 0L && aufschub.pinnedForMarkerTs == markerTs)) return false
        return LowThreatGate.measuredDescentRisk(
            signalHealthy = step.health == Health.READY,
            bgMgdl = signal.q1,
            fallRatePerMin = signal.ukfRatePerMin,
            bolusIobU = (iobTotal.iob - iobTotal.basaliob).takeIf { iobTotal.valid },
            isfMgdlPerU = isf,
            guardFloorMgdl = cfg.guardFloorMgdl,
            horizonMin = aufschub.horizonMin.toDouble(),
        ).active
    }

    /**
     * E-034 v2: die Geraetegroessen der fruehen Versorgung. Die Einheitswirkung
     * C(tau) kommt aus DEM Einheitskern dieses Zyklus, die Wirkung des
     * vorhandenen Insulins aus DENSELBEN IOB-Arrays wie die Bahn (Abnahme des
     * IOB zwischen jetzt und jetzt + tau) und aus den Transportposten. Ohne
     * Kern `null`: dann wird v2 nicht gebucht und liefert keinen
     * Erwartungsanteil.
     */
    @Suppress("LongParameterList")
    private fun ekFruehEingaben(
        kern: UnitInsulinKernel?,
        iob: IobArrays,
        pending: List<PendingInsulinEffect>,
        jetztTs: Long,
        iobU: Double,
        bgMgdl: Double,
        zielMgdl: Double,
        isfMgdlPerU: Double,
    ): ExpectationAccount.EarlyInputs? {
        val einheit = app.aaps.fuse.core.controller.EarlySupply.unitActionOf(kern ?: return null)
        fun iobBei(ts: Long): Double {
            val t = iob.times
            if (t.isEmpty()) return Double.NaN
            if (ts <= t[0]) return iob.iob[0]
            for (i in 1 until t.size) {
                if (ts <= t[i]) {
                    val f = (ts - t[i - 1]).toDouble() / (t[i] - t[i - 1]).coerceAtLeast(1L)
                    return iob.iob[i - 1] + (iob.iob[i] - iob.iob[i - 1]) * f
                }
            }
            return iob.iob[t.size - 1]
        }
        // Ein Transportposten vor seiner Lieferung zaehlt voll als ausstehend.
        fun rest(p: PendingInsulinEffect, ts: Long): Double = if (ts < p.deliveryTs) p.amountU else p.iobAt(ts)
        val iobJetzt = iobBei(jetztTs)
        val vorhanden: (Double) -> Double = { tau ->
            val bis = jetztTs + (tau * 60_000.0).toLong()
            val ausArray = iobJetzt - iobBei(bis)
            val ausTransport = pending.sumOf { p -> rest(p, jetztTs) - rest(p, bis) }
            (if (ausArray.isFinite()) kotlin.math.max(0.0, ausArray) else 0.0) +
                (if (ausTransport.isFinite()) kotlin.math.max(0.0, ausTransport) else 0.0)
        }
        return ExpectationAccount.EarlyInputs(
            iobU = iobU,
            freeIobU = app.aaps.fuse.core.controller.EarlySupply.freeIobU(iobU, bgMgdl, zielMgdl, isfMgdlPerU),
            existingActionU = vorhanden,
            unitAction = einheit,
        )
    }

    /** E-034: warum im Mahlzeitkontext kein Konto gilt (s. [ErwartungskontoExport.rueckfall]). */
    private fun ekRueckfall(
        ekZyklus: ErwartungskontoZyklus?,
        mealAuthorized: Boolean,
        authorizationId: Long,
        episodes: app.aaps.fuse.plugin.ledger.EpisodeBudgets,
        kontoAn: Boolean,
    ): String? = when {
        ekZyklus != null || !mealAuthorized || authorizationId <= 0L -> null
        !kontoAn -> "NO_CURVE"
        episodes.expectationDroppedAuthId == authorizationId -> "DROPPED_ON_LOAD"
        ekKontextAbweichungThisCycle -> "CONTEXT_MISMATCH"
        ekArmiertFuerAuth == authorizationId -> "ACCOUNT_LOST"
        else -> "NO_ACCOUNT"
    }

    /** E-034: die gesendete Menge dieses Zyklus im Konto buchen (s. Aufrufstelle). */
    private fun ekBuchen(
        z: ErwartungskontoZyklus,
        episodes: app.aaps.fuse.plugin.ledger.EpisodeBudgets,
        actuatedU: Double,
        /** v2: hoechstens so viel zaehlt als gemessen ([ExpectationAccount.book]). */
        gemessenKappeU: Double = Double.POSITIVE_INFINITY,
        /** A: der Teil aus dem Normalbedarf im Kontofenster - verbraucht nichts aus dem Konto. */
        normalU: Double = 0.0,
    ) {
        if (!(actuatedU > 0.0)) return
        val konto = episodes.expectation?.takeIf { it.authId == z.state.authId } ?: return
        val reservierung = episodes.pendingReservation
        // Konsolidierung 2.0: der Zweig der Direktdosis-Familie (volle Buchung) ist entfallen.
        val (neu, split) = ExpectationAccount.book(konto, z.eval, actuatedU, gemessenKappeU, normalU)
        episodes.expectation = neu
        reservierung?.apply {
            ekAuthId = konto.authId
            ekErwU = split.dErwU
            // KI-221: fuer den Storno - unter diesem Zyklus steht die Portion, und hat GENAU diese Buchung die
            // Anfangsportion erledigt?
            ekAtTs = z.eval.atTs
            ekAnfang = !konto.initialDone && neu.initialDone
        }
        ekBuchungThisCycle = ErwartungskontoBuchung(konto.authId, 0.0, split)
    }

    private fun buche(
        episodes: app.aaps.fuse.plugin.ledger.EpisodeBudgets,
        actuatedU: Double,
        primeWindowOpen: Boolean,
        onsetActive: Boolean,
        mealMarkerActive: Boolean,
        /**
         * P0 v46 (gemessener Livefall): die MEAL-Vollmacht des
         * Zyklus (DosingContext.mealAuthorized) - dieselbe halb offene
         * Fensterwahrheit mit Pin-Identitaet, KEIN zweiter Fensterbegriff.
         * Die Episodenstatistik bucht damit bis authorizationExpiresAt
         * (120 min), nicht nur im 90-min-Onset-Fenster: im Livefall
         * fehlte die gesamte Spaetphasen-Menge zwischen T+90 und der
         * Deadline in mealStats. Onset-/Markerfenster selbst unveraendert.
         */
        mealPowerActive: Boolean = false,
        sourceTs: Long,
        /** Identitaet der laufenden Mahlzeitenepisode; 0 = keine. */
        evidenceEpisodeId: Long,
    ): Buchung {
        // Bleibt fuer die Reservierung und den Rueckweg auf 1.x (Konsolidierung 2.0: der Prime-Plan ist entfallen).
        if (primeWindowOpen) episodes.primeSpentU += actuatedU

        // Konsolidierung 2.0: die Phasen-Zaehler des Mahlzeitenfundaments (Phase A/B, Nachfenster unter dem Aufschub)
        // sind mit ihm entfallen; der Ledger schreibt sie fuer den Rueckweg auf 1.x neutral.

        // DER EVIDENZ-ZAEHLER: kumulativ ueber die GANZE Episode, alle
        // Kanaele, und bei Episodenwechsel zurueck auf 0. Er ist die
        // Bezahlseite des Stoerungsbestands - was hier fehlt, laesst dort
        // Bestand stehen, der schon abgetragen ist.
        if (evidenceEpisodeId > 0L) {
            if (episodes.evidenceEpisodeId != evidenceEpisodeId) {
                episodes.evidenceEpisodeId = evidenceEpisodeId
                episodes.evidenceCommittedU = 0.0
                episodes.evidenceCommitmentRevision = 0L
            }
            episodes.evidenceCommittedU += actuatedU
        }

        // Verbraucht wird nur, was der offene Kanal freigegeben hat; nach
        // REARM_QUIET_MIN geschlossenen Minuten wird die Huelle neu bewaffnet.
        if (onsetActive) {
            episodes.onsetSpentU += actuatedU
            episodes.onsetQuietMin = 0
        } else if (episodes.onsetSpentU > 0.0) {
            episodes.onsetQuietMin += 1
            if (episodes.onsetQuietMin >= OnsetChannel.REARM_QUIET_MIN) {
                episodes.onsetSpentU = 0.0
                episodes.onsetQuietMin = 0
            }
        }

        // FIX-PASS 4 Nr. 19: nur in einem AKTIVEN Fenster sammeln (ein
        // verwaister markerTs sammelte sonst unbegrenzt weiter) und hart bei
        // 400 kappen - der Lade-Validator lehnt Dateien > 500 ab, der
        // Schreiber muss strikt darunter bleiben, sonst sperrt FUSE sich
        // selbst per recoveryHold aus der eigenen Datei aus.
        // P0 v46: Fenster = Onset (90 min) ODER MEAL-Vollmacht (halb offen
        // bis authorizationExpiresAt; exakt an der Deadline zaehlt bereits
        // CORRECTION). Die Summe heisst weiterhin ehrlich "publiziert" -
        // das Publikationsgate dreht sie bei Verwurf zurueck (resolve/
        // revoke), pumpenbestaetigt ist sie nicht. Der Absorptions-Kredit
        // (:1905) liest dieselbe Liste, aber nur unter markerBoost
        // (<= 45 min) - Buchungen nach T+90 erreichen ihn nie.
        val mealGebucht = (mealMarkerActive || mealPowerActive) && actuatedU > 0.0
        if (mealGebucht) {
            episodes.mealDeliveries.addLast(
                app.aaps.fuse.plugin.ledger.EpisodeBudgets.MealDelivery(sourceTs, actuatedU),
            )
            while (episodes.mealDeliveries.size > 400) episodes.mealDeliveries.removeFirst()
        }
        // VARIANTE 2: die Serienliste des MARKERLOSEN Korrekturpfads.
        // 2.0 (Stufe 1, K2): der Deckel, der sie las, ist entfernt; gebucht
        // wird sie weiter, damit der Zustand fuer den Rueckweg auf 1.x
        // vollstaendig bleibt.
        // Genau komplementaer zur Mahlzeitenbuchung - was dort gebucht
        // wird, gehoert hier nicht hinein und umgekehrt. Sie ROLLIERT:
        // Eintraege ausserhalb des Fensters fallen beim Buchen heraus,
        // damit die Liste ohne Episode nicht unbegrenzt waechst.
        // DIESELBE WAHRHEIT WIE DAS GATE, nicht die Buchungsbedingung
        // der Mahlzeitenliste. `mealGebucht` verlangt zusaetzlich das
        // Onset-Fenster; ein Zyklus unter MEAL-Vollmacht ausserhalb davon
        // waere sonst als "markerlose Korrektur" gebucht worden - und der
        // Deckel haette eine autorisierte Mahlzeit begrenzt. Gemessen im
        // Rig: die Mahlzeit lief exakt auf den Korrektur-Deckel.
        val korrekturGebucht = !mealPowerActive && actuatedU > 0.0
        if (korrekturGebucht) {
            episodes.correctionDeliveries.addLast(
                app.aaps.fuse.plugin.ledger.EpisodeBudgets.CorrectionDelivery(sourceTs, actuatedU),
            )
        }
        // Rollieren IMMER (auch ohne neue Buchung), sonst waechst die
        // Liste ohne Episode unbegrenzt. Gekappt wird an einer FESTEN
        // Obergrenze, nicht am eingestellten Fenster: die Fensterung
        // passiert beim LESEN, und eine Liste, die knapp am Fenster
        // abschneidet, verlaere beim Hochstellen des Fensters still
        // Historie.
        while (episodes.correctionDeliveries.firstOrNull()
                ?.let { sourceTs - it.ts > CORRECTION_SERIES_KEEP_MS } == true
        ) episodes.correctionDeliveries.removeFirst()
        while (episodes.correctionDeliveries.size > 400) episodes.correctionDeliveries.removeFirst()
        return Buchung(mealGebucht, korrekturGebucht)
    }

    /**
     * Was die Buchung dieses Zyklus festgehalten hat.
     *
     * Konsolidierung 2.0: das Klemmereignis des Aufschubs (Klemmung, clamp*) und die Fundament-Phase der Buchung
     * sind entfallen.
     */
    private data class Buchung(
        val mealGebucht: Boolean,
        /** Variante 2: in [EpisodeBudgets.correctionDeliveries] gebucht. */
        val korrekturGebucht: Boolean = false,
    )

    /**
     * DER PREDICTORFREIE MARKERPFAD.
     *
     * Er entsteht nur, wenn [MarkerFallback] ihn erlaubt - also bei genau zwei
     * Reichweiten-Gruenden, mit lebender Autorisierung, gemessenem Tief und
     * READY-Signal. Was er tut, ist bewusst wenig:
     *
     *   Menge                                  ->  keine (Konsolidierung 2.0: Phase B des
     *                                              Mahlzeitenfundaments ist entfallen)
     *   Ledger-Hold                            ->  LedgerHoldGate
     *   TBR und SMB-Sperren                    ->  FuseTbrTranslator
     *   Pumpen-Gate                            ->  gate.allowed
     *   Publikations-Gate und AAPS-Constraints ->  spaeter, im Plugin
     *
     * Konsolidierung 2.0: Plan und Anhebung der Sofort-Freigabe (PrimeRelease) sind entfallen.
     *
     * ALLES DAVON SIND DIESELBEN AUFRUFE wie im Hauptpfad. Der Pfad
     * dupliziert keine einzige Mengenentscheidung - er laesst die Bahn weg
     * und nichts sonst. Das ist Absicht: eine zweite, eigene Rechnung waere
     * genau die Art von Parallelspur, die hier schon zweimal auseinander
     * gelaufen ist.
     *
     * WAS ER NICHT HAT und auch nicht haben darf: Kandidatensuche,
     * Guard-Riegel, Schwanzhaftung, Rest-Zaehler. Alle vier brauchen eine
     * Bahn. Sie fehlen hier nicht aus Bequemlichkeit, sondern weil es sie in
     * dieser Lage nicht gibt - und ein geschaetzter Ersatz waere eine
     * Behauptung ueber eine Zukunft, die FUSE gerade nicht berechnen kann.
     *
     * Der Rest-Zaehler wird dabei VERWORFEN, nicht mitgenommen: aufgeschobene
     * Absicht gehoert zu dem Kontext, in dem sie entstand.
     */
    @Suppress("LongParameterList")
    private fun markerFallbackCycle(
        rejected: PredictorOutcome.Rejected,
        warum: String,
        signal: FuseSignalSource.Signal,
        step: ObserverStep,
        cfg: Config,
        state: FuseController.State,
        profile: Profile,
        pumpe: FuseActivePump,
        tempBasalFallback: Boolean,
        computeTs: Long,
        markerTs: Long,
        mealMarkerActive: Boolean,
        /** Nur fuer die parallele Schutz-Null und den Grundtext. Die
         *  Autorisierung haengt NICHT daran. */
        measuredLow: Boolean,
        /**
         * DAS GEMESSENE ABWAERTSRISIKO DIESES ZYKLUS - DURCHGEREICHT, nicht
         * hier neu gerechnet (Toni 19.08.).
         *
         * Zwei Rechnungen mit denselben Eingaben driften, sobald eine von
         * beiden eine Quelle anders waehlt - dieselbe Falle wie bei der
         * SMB-Zuordnung und beim Fundament-Zaehler. EIN Ergebnis je Zyklus,
         * beide Pfade lesen es.
         */
        descentRisk: LowThreatGate.DescentRisk,
        /** Dasselbe Hysterese-Ergebnis wie im Hauptpfad; nie hier neu
         *  berechnen, sonst koennen Haupt- und Fallbackpfad anders oeffnen. */
        descentLatch: DescentRecoveryLatch.Result,
        treatmentView: TreatmentView?,
        /** Identitaet der Mahlzeitenepisode fuer den Evidenz-Zaehler; 0 = keine. */
        evidenceEpisodeId: Long,
        /** Warum keine eroeffnet wurde - s. [Outcome.evidenceEpisodeDenial]. */
        evidenceEpisodeDenial: String?,
        /** Zusatzkredit zurueckgenommen - s. [Outcome.evidenceCreditRevoked]. */
        evidenceCreditRevoked: Boolean,
        /** Das fertige EvidenceStock-Ergebnis dieses Zyklus - der Kern ist an
         *  der Aufrufstelle bereits gelaufen und versiegelt worden. Ohne die
         *  Felder log der Trail: er behauptete NICHT_AUSGEWERTET genau in den
         *  Fallback-DOSIER-Zyklen (Befund 15.08.). */
        evidenz: EvidenceStock.Result?,
        isf: Double,
        target: Double,
        targetSource: String,
        iobTotal: app.aaps.core.interfaces.aps.IobTotal,
        maxIobU: Double,
        transportModelledU: Double,
        ledgerView: app.aaps.fuse.plugin.ledger.LedgerView,
        episodes: app.aaps.fuse.plugin.ledger.EpisodeBudgets,
        onset: OnsetChannel.Result,
        band: PairSlopeBand.Estimate?,
        discount: DriveDiscount.Applied?,
        insulinModel: InsulinModelProvenance,
        sensorEpoch: Long?,
        calibrationEpoch: Long?,
        gate: FusePumpGate.Result,
        /** E-034: gilt das Erwartungskonto in diesem Zyklus (s. Hauptpfad)? */
        ekGilt: Boolean = false,
        ekVorschau: app.aaps.fuse.core.controller.DosingContext.Decision? = null,
        markerNoPrime: Boolean = false,
        markerSnack: Boolean = false,
        /** HCL Stufe 2: s. [erwartungskontoZyklus]. */
        markerHclCalcTs: Long = 0L,
        markerHclMerged: Boolean = false,
        /** Mahlzeit-Eingabe: s. [erwartungskontoZyklus]. */
        markerEingabe: EarlySupply.MealInput = EarlySupply.MealInput.NONE,
    ): Outcome {
        // A1: derselbe zentrale Kontext auch im predictorfreien Pfad -
        // ein Zyklus, EINE Entscheidung, egal welcher Weg ihn traegt.
        val fallbackCtx = app.aaps.fuse.core.controller.DosingContext.decide(
            nowMs = computeTs, markerTs = markerTs,
            pinnedFor = episodes.markerPowerPinnedFor,
            deadlineTs = episodes.markerPowerDeadlineTs,
        )
        // B1: DIESELBE Kontextgrenze wie im Hauptpfad - der Fallback ist
        // ein zweiter Weg zur Menge, kein zweiter Vertrag.
        val fallbackKontextLimitU: Double =
            if (fallbackCtx.mealAuthorized) cfg.mealExposureLimitU
            else cfg.correctionExposureLimitU
        // E-034: auch ohne Bahn wird das Konto am bewussten Druck gebucht und
        // fortgeschrieben - aber PAUSIERT: ohne Bahn kein Guard, also kein
        // Erwartungsanteil. (Konsolidierung 2.0: die volle Buchung der
        // Direktdosis ist entfallen.)
        val ekZyklus = if (!cfg.expectationAccountEnabled) null else erwartungskontoZyklus(
            ekGilt = ekGilt, vorschau = ekVorschau, dosingCtx = fallbackCtx, cfg = cfg, episodes = episodes,
            computeTs = computeTs,
            // v2 ohne Bahn: gebucht wird erst mit Insulinmodell im Hauptpfad,
            // ein Erwartungsanteil fliesst hier nie (NO_TRAJECTORY pausiert).
            nurErwartung = mealMarkerActive && !markerNoPrime,
            snack = mealMarkerActive && !markerNoPrime && markerSnack,
            eingabe = if (mealMarkerActive) markerEingabe else EarlySupply.MealInput.NONE,
            bgMgdl = signal.q1, targetMgdl = state.targetMgdl, isfMgdlPerU = state.isfMgdlPerU,
            iobTotalU = iobTotal.iob + transportModelledU, activityUPerMin = iobTotal.activity,
            sperren = listOfNotNull(
                "SAFETY".takeIf { step.safetyReasons.isNotEmpty() },
                "DESCENT_RISK".takeIf { descentRisk.active },
                "DESCENT_RISK_MARKER".takeIf {
                    ekSpaetesAbwaertsrisiko(cfg, episodes, computeTs, markerTs, step, signal, iobTotal, isf)
                },
                "LATCH".takeIf { descentLatch.blocksPositive },
            ),
            faellt = !signal.ukfRatePerMin.isFinite() || signal.ukfRatePerMin < LivenessChannel.UKF_FLOOR_MGDL_PER_MIN,
            ukfRateMgdlPerMin = signal.ukfRatePerMin,
            messTs = signal.sourceTs,
            technisch = listOf("NO_TRAJECTORY"),
            // K5: ohne Bahn kein Null-Tor - der gemessene Rohwert-Befund genuegt.
            gemessenesTief = step.safetyReasons.isNotEmpty(),
            // HCL Stufe 2: auch ohne Bahn bucht ein Marker aus dem Bolusrechner sein HCL-Konto, nicht das gewohnte.
            hclCalcTs = markerHclCalcTs,
            hclMerged = markerHclMerged,
        )
        ekZyklusThisCycle = ekZyklus
        subStepCarryU = 0.0
        // Codex 22.08.: ein Fallback-Zyklus laeuft OHNE die Kanalstufe -
        // weder Riegel noch Druck sind geprueft. Ein aktiver Liveness-Lauf
        // endet deshalb hier wie an einem harten Riegel.
        val livenessLostExit = livenessObservationLost(episodes, computeTs, cfg.livenessReArmMin)

        // Konsolidierung 2.0: der Plan der Sofort-Freigabe ist hier entfallen - dieser Pfad verschiebt kein Fenster
        // (s. Phase B unten), der Plan speiste nur die entfallene Anhebung.

        // DIE BASIS SAGT, WAS GEMESSEN IST - und nur das. Liegt ein Tief vor,
        // ist es SAFETY_HOLD mit ZERO_TEMP: die Basalabsenkung ist kein
        // Beiwerk, sondern der Schutz, der neben der erklaerten Mahlzeit
        // weiterlaeuft. Liegt KEINS vor, waere ein Schutz-Null eine
        // Zurueckhaltung ohne Anlass - dann bleibt die laufende Rate stehen.
        //
        // predAtRelease und minLower bleiben in beiden Faellen null: es gibt
        // keine Bahn, und eine erfundene Zahl waere im Export von einer
        // gerechneten nicht mehr zu unterscheiden.
        val basis = FuseController.Decision(
            smbU = 0.0,
            tbr = if (measuredLow || (cfg.zeroLatchEnabled && episodes.zeroLatch.active))
                FuseController.TbrAction.ZERO_TEMP
            else FuseController.TbrAction.KEEP_CURRENT,
            block = if (measuredLow) FuseController.Block.SAFETY_HOLD
            else FuseController.Block.NONE,
            insulinReqU = 0.0,
            predAtReleaseMgdl = null,
            minLowerMgdl = null,
            bindingLimit = "markerFallback",
        )
        // Konsolidierung 2.0: die Buchfuehrung des Phase-A-Sofortanteils (offener Betrag, Aufschub-Merker, Uebertrag
        // in den Aufschub am Phasenende) ist auch hier entfallen.
        // Der Punkt-6-PIN liegt im Hauptpfad NACH der Fallback-Weiche - ein
        // Druck mitten im Modellausfall waere sonst nie gepinnt und die
        // Verschiebung unten ein No-op. DIESELBE Identitaetsdisziplin wie
        // dort: nur ein in DIESEM Prozess beobachteter Druck pinnt.
        if (cfg.deferredPrimeEnabled && markerTs > 0L && markerTs <= computeTs &&
            markerPressObserved() == markerTs &&
            episodes.deferredPrime.pinnedForMarkerTs != markerTs
        ) {
            episodes.deferredPrime = DeferredPrime.pin(
                episodes.deferredPrime, markerTs,
                horizonMin = cfg.markerPrimeDescentHorizonMin.toInt(),
                endMin = cfg.deferredPrimeEndMin,
            )
        }
        // Konsolidierung: auch im predictorfreien Pfad keine Direktdosis (kein linearer Prime-Anteil). Konsolidierung
        // 2.0: auch Phase B des Mahlzeitenfundaments ist entfallen - es bleibt die Basis.
        val liftedPrime = basis
        val lifted = liftedPrime
        // Die Messung "vor dem Fundament" auch hier - DIESELBEN Felder wie im Hauptpfad.
        val preFoundationSmbU = liftedPrime.smbU
        val preFoundationBlock = liftedPrime.block
        val preFoundationBindingLimit = liftedPrime.bindingLimit
        val held = LedgerHoldGate.apply(lifted, ledgerView.hold)
        // DERSELBE ENDRIEGEL AUCH HIER. Der Fallback ist ein zweiter Weg
        // zur Menge und war beim Mahlzeitenfundament schon einmal die
        // Stelle, an der eine Messung fehlte - ein Riegel, den nur der
        // Hauptpfad kennt, ist kein Riegel.
        val heldVorEndpruefung = MeasuredDescentGate.apply(held, descentLatch.blocksPositive)
        // ---- B1: DIE VERBINDLICHE ENDPRUEFUNG, ZWEITE EINBAUSTELLE --------
        // Der Fallback passiert die Hauptpfad-Stelle nie und hat einen
        // EIGENEN Translator + eigene Reservierung - ohne diese Stelle
        // umginge genau die in Bauauftrag 5.1 benannte Fallback-Quelle die
        // gemeinsame Grenze. Gleiche Regeln, gleicher Kern.
        var fallbackGateResult: app.aaps.fuse.core.controller.ExposureGate.Result? = null
        val heldMitRiegel =
            run {
                val g = app.aaps.fuse.core.controller.ExposureGate.pruefe(
                    requestedU = heldVorEndpruefung.smbU,
                    mealAuthorized = fallbackCtx.mealAuthorized,
                    correctionLimitU = cfg.correctionExposureLimitU,
                    mealLimitU = cfg.mealExposureLimitU,
                    iobThU = state.iobThU,
                    maxIobU = state.maxIobU,
                    capIobU = state.capIobU,
                    transportU = transportModelledU,
                    pumpIncrementU = pumpe.bolusStepU,
                )
                fallbackGateResult = g
                when {
                    !g.bindet -> heldVorEndpruefung
                    g.blocked -> heldVorEndpruefung.copy(
                        smbU = 0.0,
                        block = FuseController.Block.EXPOSURE_LIMIT,
                        tbr = if (heldVorEndpruefung.tbr == FuseController.TbrAction.ZERO_TEMP)
                            heldVorEndpruefung.tbr
                        else FuseController.TbrAction.NO_NEW_POSITIVE,
                        bindingLimit = g.binding,
                        unsafeSituation = false,
                    )
                    else -> heldVorEndpruefung.copy(smbU = g.cappedU, bindingLimit = g.binding)
                }
            }

        val runningTbr = lies { processedTbrEbData.getTempBasalIncludingConvertedExtended(computeTs) }
        val combined = FuseTbrTranslator.combine(
            decision = heldMitRiegel,
            smbSchalterAus = !smbSchalterAnThisCycle,
            current = runningTbr?.let {
                TbrPolicy.Current(
                    absoluteRateUPerH = it.convertedToAbsolute(computeTs, profile),
                    remainingMin = it.plannedRemainingMinutes,
                    sourceType = if (it.type == app.aaps.core.data.model.TB.Type.FAKE_EXTENDED) TbrPolicy.SourceType.FAKE_EXTENDED
                    else TbrPolicy.SourceType.TEMP_BASAL,
                    percentOfBasal = if (it.isAbsolute) null else it.rate,
                )
            },
            scheduledBasalUPerH = profile.getBasal(computeTs),
            // KEIN Nachweis auf dem predictorfreien Markerpfad, und das ist
            // keine Vergesslichkeit: ohne Bahn ist "der Schutzgrund ist
            // nachweislich weg" nicht nachweisbar - er bliebe eine Behauptung.
            cfg = TbrPolicy.Config(basalStepUPerH = pumpe.basalStepUPerH),
            fault = if (tempBasalFallback) TbrPolicy.FaultCode.TEMP_BASAL_FALLBACK else TbrPolicy.FaultCode.NONE,
            pumpBusy = pumpBusy(),
        )

        // DIESELBE Buchfuehrung wie im Hauptpfad - und seit dem 11.08. ist das
        // keine Behauptung mehr, sondern DERSELBE Aufruf. Vorher stand hier eine
        // Kopie, der der Onset-ABLAUF fehlte (onsetQuietMin hochzaehlen und nach
        // REARM_QUIET_MIN neu bewaffnen). Die Fehlrichtung war konservativ - ein
        // Onset-Budget blieb laenger verbraucht -, aber "dieselbe Buchfuehrung"
        // war schlicht falsch, und genau so laufen zwei Pfade auseinander.
        val actuatedU = if (gate.allowed) combined.decision.smbU else 0.0
        val primeWindowOpen = mealMarkerActive && markerTs > 0 &&
            computeTs - maxOf(markerTs, episodes.primeWindowStartTs) < PrimeRelease.WINDOW_MIN * 60_000L &&
            computeTs - markerTs < PrimeRelease.WALL_CEILING_MIN * 60_000L
        val buchung = buche(
            episodes, actuatedU, primeWindowOpen, onset.active, mealMarkerActive,
            mealPowerActive = fallbackCtx.mealAuthorized, sourceTs = signal.sourceTs,
            evidenceEpisodeId = evidenceEpisodeId,
        )
        episodes.pendingReservation =
            if (actuatedU > 0.0) app.aaps.fuse.plugin.ledger.EpisodeBudgets.Reservation(
                computeTs = computeTs,
                amountU = actuatedU,
                prime = primeWindowOpen,
                onset = onset.active,
                mealTs = if (buchung.mealGebucht) signal.sourceTs else 0L,
                correctionTs = if (buchung.korrekturGebucht) signal.sourceTs else 0L,
                // MIT DER AUTORISIERUNG: ein spaeter bewiesenes Nicht-Senden
                // aus einer widerrufenen Autorisierung darf die neue Huelle
                // nicht entlasten.
                authId = episodes.markerAuth?.id,
            ) else null

        val fallbackRequestedSourceWert = when {
            heldVorEndpruefung.grant != null && heldVorEndpruefung.smbU > 0.0 ->
                when (heldVorEndpruefung.grant!!.source) {
                    app.aaps.fuse.core.controller.AuthorizedLift.Source.EXPECTATION -> app.aaps.fuse.core.controller.ExposureGate.FinalSource.EXPECTATION
                }
            heldVorEndpruefung.smbU > 0.0 -> app.aaps.fuse.core.controller.ExposureGate.FinalSource.NORMAL
            else -> app.aaps.fuse.core.controller.ExposureGate.FinalSource.NONE
        }
        // E-034: dieselbe Buchung wie im Hauptpfad.
        ekZyklus?.let { z -> ekBuchen(z, episodes, actuatedU) }
        val fallbackVerdict = app.aaps.fuse.core.controller.SmbStatus.of(
            block = heldMitRiegel.block,
            smbU = heldMitRiegel.smbU,
            insulinReqU = heldMitRiegel.insulinReqU,
            pumpIncrementU = pumpe.bolusStepU,
            // Ohne Gate-Ergebnis (Abbruch vor der Pruefung) ist der Raum
            // nicht bestimmt - dann entscheidet allein der Block.
            freeHeadroomU = fallbackGateResult?.headroomU,
            headroomBinding = fallbackGateResult?.binding,
        )
        // NACH der Buchung dieses Zyklus - die Anzeige darf nicht den Stand
        // davor zeigen. Das Plugin rechnet dasselbe nach dem Publikations-Gate
        // noch einmal, falls die Reservierung dort zurueckgedreht wird.
        val huellenStand = envelopeUseOf(episodes, cfg.primeEnvelopeU)
        // F01: changed and raises from ONE reading. Der Marker-Rueckfall hat keine eigene TBR-Sicht gelesen - hier
        // faellt der einzige Lesevorgang dieses Pfades an.
        val tbrUrteilRueckfall = tbrAktuation(combined.request, computeTs, profile, null, pumpe.basalStepUPerH, pumpe.baseBasalRateUPerH)
        return Outcome(
            decision = combined.decision,
            tbr = combined.request,
            // E-034: im praediktorfreien Pfad ohne Ausnahme und ohne Suche. Der langsame Kanal laeuft hier nicht.
            bloecke = Bloecke(
                erwartungskonto = if (!cfg.expectationAccountEnabled) null else ErwartungskontoExport(
                    gilt = ekGilt,
                    kontextAbweichung = ekKontextAbweichungThisCycle,
                    verworfenBeimLaden = episodes.expectationDropped,
                    zyklus = ekZyklus,
                    buchung = ekBuchungThisCycle,
                    bodenU = 0.0,
                    angehobenU = 0.0,
                    blockNormalpfad = null,
                    grundNormalpfad = null,
                    grundEnde = combined.decision.candidateReason,
                    stabilSeitTs = ekStabilSeit,
                    rueckfall = ekRueckfall(
                        ekZyklus, fallbackCtx.mealAuthorized, fallbackCtx.authorizationId, episodes, cfg.expectationAccountEnabled,
                    ),
                ),
            ),
            // Fixvertrag 30.08.: derselbe typisierte IOB-Stand wie im
            // Hauptpfad - der Fallback bekommt ihn als Parameter.
            iobTotal = iobTotal,
            // Schritt B: der gelatchte Kontext auch im Fallback sichtbar;
            // eine eigene TBR-Bewertung hat dieser Pfad nicht (null).
            basalGap = episodes.basalGap,
            tbrUrteil = tbrUrteilRueckfall,
            // KEINE BAHN im Export, auch keine leere: null heisst hier
            // "es gab keine", und genau das soll dort stehen.
            prediction = null,
            restraint = null,
            sourceTs = signal.sourceTs,
            computeTs = computeTs,
            health = step.health,
            gate = gate,
            reason = "$warum | MARKER_FALLBACK|${combined.reason}",
            evidenceEpisodeId = evidenceEpisodeId,
            evidenceEpisodeDenial = evidenceEpisodeDenial,
            evidenceCreditRevoked = evidenceCreditRevoked,
            evidenceCommittedU = episodes.evidenceCommittedU,
            evidenceCommitmentRevision = episodes.evidenceCommitmentRevision,
            evidenceEpisodeMin = evidenceEpisodeId.takeIf { it > 0L }?.let { ((computeTs - it) / 60_000L).toInt() },
            evidenceEpisodeCapMin = evidenceConfig.maxEpisodeMin,
            evidencePhase = evidenz?.phase?.name,
            evidenceStockMgdl = evidenz?.state?.stockMgdl,
            evidenceDeductionMgdl = evidenz?.deductionMgdl,
            evidenceStockBeforeDeductionMgdl = evidenz?.stockBeforeDeductionMgdl,
            evidenceDeclineMgdl = evidenz?.declineMgdl,
            evidenceRevokeRebased = evidenz?.revokeRebased,
            evidenceReason = evidenz?.noInflow?.name,
            evidenceCreditMgdlPerMin = evidenz?.creditMgdlPerMin,
            // Punkt-2-Fix: dieselbe Trennung im Fallback - die Absicht aus
            // dem VOR-Gate-Stand, final nullt auf NONE.
            exposureRequestedSource = fallbackRequestedSourceWert.name,
            exposureFinalSource = (
                if (heldMitRiegel.smbU > 0.0) fallbackRequestedSourceWert
                else app.aaps.fuse.core.controller.ExposureGate.FinalSource.NONE
            ).name,
            smbState = fallbackVerdict.state.name,
            smbStopReason = fallbackVerdict.stopReason?.name,
            smbRequestedU = heldVorEndpruefung.smbU,
            smbCappedU = heldMitRiegel.smbU,
            smbPublishedU = heldMitRiegel.smbU,
            // DERSELBE VOLLSTAENDIGE EXPORTVERTRAG WIE IM HAUPTPFAD. Fehlten
            // die Felder hier, fiele der Viewer auch bei einem NEUEN Export
            // auf `publishedU` zurueck - und machte damit stillschweigend
            // einen Zwischenstand zur finalen Menge. Das ist keine
            // Altexport-Vertraeglichkeit, sondern eine Luecke.
            //
            // Den letzten Wert setzt ohnehin das Publikations-Gate im Plugin;
            // hier steht der Stand nach Riegel und Pumpen-Gate.
            smbActuatedU = actuatedU,
            // NACH der Buchung - `verbuche` lief oben.
            envelopeU = huellenStand.envelopeU,
            envelopeSpentU = huellenStand.spentU,
            envelopeCfgU = cfg.primeEnvelopeU,
            smbFinalBlock = when {
                heldVorEndpruefung.smbU <= 0.0 -> null
                actuatedU > 0.0                -> null
                !gate.allowed                  -> "PUMP_GATE"
                combined.smbSwitchOff          -> FuseTbrTranslator.SMB_SWITCH_OFF_BLOCK
                else                           -> combined.smbBlockCause.name
            },
            smbSwitchOn = smbSchalterAnThisCycle,
            exposureGateBindet = fallbackGateResult?.bindet,
            exposureGateBlocked = fallbackGateResult?.blocked,
            exposureGateHeadroomU = fallbackGateResult?.headroomU,
            exposureGateEffectiveLimitU = fallbackGateResult?.effectiveLimitU,
            exposureGateContextLimitU = fallbackGateResult?.contextLimitU,
            exposureGateBinding = fallbackGateResult?.binding,
            dosingContextProfile = fallbackCtx.profile.name,
            dosingContextReason = fallbackCtx.reason.name,
            dosingContextAuthorizationId = fallbackCtx.authorizationId.takeIf { it > 0L },
            dosingContextAuthorizationExpiresAt = fallbackCtx.authorizationExpiresAt.takeIf { it > 0L },
            descentRiskActive = descentRisk.active,
            descentRiskDenial = descentRisk.denial,
            descentFallRatePerMin = descentRisk.fallRatePerMin,
            descentOvercoverageMgdl = descentRisk.overcoverageMgdl,
            descentMinutesToFloor = descentRisk.minutesToFloor,
            descentLatchActive = descentLatch.state.active,
            descentLatchReason = descentLatch.reason.name,
            descentRecoveryCycles = descentLatch.runtime.consecutiveRecoveryCycles,
            descentLatchedAtTs = descentLatch.state.latchedAtTs,
            // Punkt 6 laeuft nur im Hauptpfad; der Fallback exportiert den
            // ZUSTAND (restartfest), aber haelt und liefert selbst nichts.
            deferredPrimeOpenU = episodes.deferredPrime.openU,
            // Konsolidierung 2.0: Huellenrest und Klemmfelder stehen neutral (Vorgaben).
            deferredPrimePinnedForTs = episodes.deferredPrime.pinnedForMarkerTs,
            deferredPrimeDeadlineTs = episodes.deferredPrime.deadlineTs,
            deferredPrimeHorizonMin = episodes.deferredPrime.horizonMin,
            deferredPrimeLapseReason = episodes.deferredPrime.lastLapseReason?.name,
            deferredPrimeLapseU = episodes.deferredPrime.lastLapseU,
            deferredPrimeLapseTs = episodes.deferredPrime.lastLapseTs,
            // Der Kanal laeuft nur im Hauptpfad - ein aktiver Lauf ist
            // oben beim Betreten dieses Pfads beendet worden; exportiert
            // werden der Exit und der restartfeste Stand.
            livenessExit = livenessLostExit,
            livenessReArmUntilTs = episodes.livenessReArmUntilTs,
            alarm = combined.alarm,
            bgMgdl = signal.q1,
            targetMgdl = target,
            targetSource = targetSource,
            signal = signal,
            band = band,
            discount = discount,
            onset = onset,
            // Konsolidierung 2.0: die Sofort-Freigabe ist entfallen.
            prime = null,
            candidate = null,
            candidateGap = null,
            policy = cfg,
            state = state,
            step = step,
            sensorEpoch = sensorEpoch,
            calibrationEpoch = calibrationEpoch,
            isfMgdlPerU = isf,
            iobU = iobTotal.iob,
            iobThU = state.iobThU,
            maxIobU = maxIobU,
            computeDurationMs = dateUtil.now() - computeTs,
            mealStats = mealStatsOf(episodes, markerTs, computeTs),
            preFoundationSmbU = preFoundationSmbU,
            preFoundationBlock = preFoundationBlock,
            preFoundationBindingLimit = preFoundationBindingLimit,
            // Konsolidierung 2.0: phaseAUpfront* und foundationLiftU bleiben auf ihren neutralen Vorgaben
            // (Sofortanteil und Fundament entfallen).
            insulinModel = insulinModel,
            abortReason = null,
            rSegmentBreakMs = gapPolicy.rSegmentBreakMs,
            upfrontChain = upfrontChainThisCycle,
            transportSicht = transportSichtThisCycle,
            maturity = maturityPolicy,
            predictorRejected = true,
            predictorReason = rejected.reason.name,
            markerFallbackUsed = true,
            treatmentView = treatmentView,
        )
    }

    // Konsolidierung 2.0: die manuelle Deckung nach dem Marker (Sperre des Abwaerts-Uebertrags) ist mit dem
    // Mahlzeitenfundament entfallen.
    /** Fensteranfang der Behandlungssicht: DIA + Marge zurueck, zusaetzlich
     *  verlaengert bis vor den aeltesten Fakt einer noch offenen Ledger-Zeile.
     *  EINE Definition fuer Vollsicht UND Snapshot-Zeuge - zwei verschiedene
     *  Fensteranfaenge waeren zwei verschiedene Aussagen ueber dieselbe
     *  Datenbankabfrage. */
    private fun treatmentWindowStart(computeTs: Long, diaHours: Double): Long {
        val windowStart = computeTs - (diaHours * 3600_000.0).toLong() - IOB_MARGIN_MIN * 60_000L
        // L2: `oldestReconcilableTs`, NICHT `oldestOpenTs` - jede noch nicht
        // geprunte Zeile wird weiter abgeglichen und muss deshalb im Fenster
        // bleiben, auch eine bereits eingeloeste. Sonst meldet der Reducer den
        // Fakt als verschwunden, den nur die Abfrage nicht mehr liefert.
        return minOf(windowStart, (ledger.oldestReconcilableTs() ?: Long.MAX_VALUE - 60_000L) - 60_000L)
    }

    /**
     * DER ZEUGE DES INCLUSION-VERTRAGS (C3-02, Codex Fix-Pass-5-Closure G.3).
     *
     * Er wird gelesen, BEVOR dieser Zyklus IRGENDEINE IOB-Lesung macht -
     * insbesondere vor der Signalstufe, die den Eintrag fuer Punkt 0 selbst
     * schreibt (C3-02).
     * Fuer GEBUCHTE Posten haengt der Nachweis daran: ein Fakt, den der
     * Zeuge NICHT sah, gilt als unentscheidbar - und ein unentscheidbarer
     * Posten bleibt in voller Hoehe Transport, statt aus beiden Sichten zu
     * verschwinden. Dass die Behandlungstabelle innerhalb eines Zyklus nur
     * waechst, gilt dagegen NICHT allgemein (Invalidate- und
     * Sync-Transaktionen, Codex 03.10.2026): fuer UNGEBUCHTE Posten ist diese
     * Lesung deshalb nur Lesung 1 der Zuordnung, die Aufnahme belegt erst
     * [TransportAufnahme] mit einer zweiten Lesung nach allen IOB-Abfragen.
     *
     * BEWUSST EINE EIGENE LESUNG statt der spaeteren [buildTreatmentView]:
     * jene traegt mit `latestBolusTs` den C5-Guard der Identitaetsbindung, und
     * ein frueher gelesener Wert wuerde diesen Guard aufweichen. Die Abfrage
     * laeuft nur, wenn ein Posten eine Buchung traegt oder ein ungebundener,
     * fehlerfreier Posten offen ist.
     */
    /**
     * FUSE-Vertrag 3: ist im Wirkfenster eine Bolus-Zeile ohne echte Insulindefinition oder mit einer
     * ANDEREN Kurve als [iCfg]? Dann stimmt der Einheitskern nicht mit dem Bolus-IOB ueberein, und der
     * Zyklus pausiert technisch. Rueckgabe: der Grund, oder null wenn alles passt. Ein Lesefehler ist
     * ebenfalls ein Grund - im Zweifel unbekannt, nicht passend.
     */
    private fun insulinMischung(computeTs: Long, iCfg: ICfg): String? {
        val boli = runCatching { lies { persistenceLayer.getBolusesFromTimeToTime(computeTs - iCfg.insulinEndTime, computeTs, true) } }
            .getOrElse { return "insulin window unreadable" }
            .filter { it.isValid && it.type != BS.Type.PRIMING }
        if (boli.any { !it.iCfg.isUsable }) return "insulin definition unknown in window"
        if (boli.any { !it.iCfg.hasSameCurve(iCfg) }) return "insulin definitions mixed in window"
        return null
    }

    /** Herkunft des Insulinmodells fuer Kern und Bahn - in v4 die Definition des Profils. */
    private fun insulinModel(iCfg: ICfg) = InsulinModelProvenance(
        insulinType = insulinId(iCfg),
        diaHours = iCfg.dia,
        peakMin = iCfg.peak,
        codeProvenance = INSULIN_SOURCE,
    )

    /**
     * Kennung des Insulinmodells (fuer Hash und Export). Im Fork war das der Name des Insulin-Plugins;
     * v4 hat keines mehr. Der Name des Insulins ist frei waehlbar, deshalb steht die KURVE in der
     * Kennung: gleiche Kurve = gleiches Modell, auch nach einer Umbenennung.
     */
    private fun insulinId(iCfg: ICfg): String =
        "ICFG:" + iCfg.insulinEndTime + ":" + iCfg.insulinPeakTime + ":" + iCfg.concentration

    private fun zeugenLesung(computeTs: Long, diaHours: Double): Pair<Long, List<BS>> {
        val from = treatmentWindowStart(computeTs, diaHours)
        val boluses = lies { persistenceLayer.getBolusesFromTimeToTime(from, computeTs, true) }
            .filter { it.isValid && it.type != BS.Type.PRIMING }
        return from to boluses
    }

    /**
     * Der Aufnahmenachweis dieses Zyklus (s. [TransportAufnahme]).
     *
     * Benutzte Werte: jeder Arraypunkt und das Gesamt-IOB, je mit den drei
     * Groessen, die FUSE daraus liest (IOB, Basal-IOB, Aktivitaet). Lesung 2
     * liest das Fenster, das die Nachrechnung braucht: vom fruehesten
     * Schluessel minus Wirkdauer bis zum spaetesten nachzurechnenden
     * Schluessel, mindestens eine Minute ueber den Rechenzeitpunkt hinaus.
     * Jeder Fehler auf diesem Weg heisst: kein Nachweis, nicht Abbruch.
     */
    private fun transportAufnahme(
        kandidaten: Map<String, BS>,
        posten: List<OpenTransportItem>,
        arrays: IobArrays,
        iobTotal: app.aaps.core.interfaces.aps.IobTotal?,
        iobTotalCacheMoeglich: Boolean,
        computeTs: Long,
    ): TransportAufnahme.Ergebnis {
        if (kandidaten.isEmpty()) return TransportAufnahme.Ergebnis.LEER
        if (iobTotal == null || !iobTotal.valid) return TransportAufnahme.Ergebnis(emptyMap(), kandidaten.size, "IOB_UNBEKANNT")
        return try {
            // DIESELBE Wirkdauer wie AAPS: das aktuelle Profil, nicht das des Slots.
            val dia = lies { profileFunction.getProfile() }?.iCfg?.takeIf { it.isUsable }?.dia
                ?: return TransportAufnahme.Ergebnis(emptyMap(), kandidaten.size, "PROFIL_FEHLT")
            val rangeMs = (dia * 3_600_000.0).toLong()
            val werte = ArrayList<TransportAufnahme.BenutzterWert>(arrays.times.size + 1)
            for (i in arrays.times.indices)
                werte += TransportAufnahme.BenutzterWert(
                    arrays.times[i], arrays.iob[i], arrays.basalIob[i], arrays.activity[i], arrays.cacheMoeglich[i],
                )
            werte += TransportAufnahme.BenutzterWert(
                iobTotal.time, iobTotal.iob, iobTotal.basaliob, iobTotal.activity, iobTotalCacheMoeglich,
            )
            val ab = minOf(werte.minOf { it.zeitTs }, kandidaten.values.minOf { it.timestamp }) - rangeMs
            val bis = maxOf(computeTs + 60_000L, werte.filter { it.ausCacheMoeglich }.maxOfOrNull { it.zeitTs } ?: 0L)
            val lesung2 = runCatching { lies { persistenceLayer.getBolusesFromTimeToTime(ab, bis, true) } }.getOrNull()
            // VERLAENGERTE BOLI (Codex-Nachpruefung 03.10.2026): AAPS rechnet sie
            // ausserhalb der TBR-Emulation privat in den Bolusanteil
            // (`calculateIobToTimeFromExtendedBoluses`); die Nachrechnung kennt sie
            // nicht. Diese Auslassung kann eine Auslassung im Cache zahlenmaessig
            // ausgleichen: alter Cache mit einem verlaengerten Bolus, Nachrechnung
            // mit einer gleich wirkenden neuen SMB - alle Groessen passen, die
            // vollstaendige Rechnung haette beide. Steht im Fenster der
            // Nachrechnung IRGENDEIN verlaengerter Bolus, gilt sie deshalb als
            // unvollstaendig - bewusst auch unter der Emulation, wo die oeffentliche
            // Basalfunktion ihn traegt: die einfachere Regel braucht keinen
            // ungeprueften Zweig. Ein Lesefehler heisst: unvollstaendig.
            val vollstaendig: () -> Boolean = {
                runCatching { lies { persistenceLayer.getExtendedBolusesStartingFromTimeToTime(ab, bis, true) }.isEmpty() }
                    .getOrDefault(false)
            }
            TransportAufnahme.pruefe(kandidaten, posten, lesung2, werte, vollstaendig) { t ->
                lesung2?.let { l -> runCatching { nachrechnungWieAaps(t, l, dia, rangeMs) }.getOrNull() }
            }
        } catch (_: Exception) {
            TransportAufnahme.Ergebnis(emptyMap(), kandidaten.size, "FEHLER")
        }
    }

    /**
     * Was AAPS fuer den Zeitschluessel [t] JETZT rechnen wuerde, ohne Cache -
     * dieselbe Rechnung wie `IobCobCalculatorPlugin.calculateFromTreatmentsAndTemps`:
     * - Bolusanteil wie `calculateIobFromBolusToTime`: gueltige Boli aus
     *   Lesung 2 mit Zeit in [t - Wirkdauer, t), je `BS.iobCalc` (IOB UND
     *   Aktivitaet), in der Reihenfolge der DAO;
     * - Basalanteil ueber die oeffentliche
     *   `calculateIobToTimeFromTempBasalsIncludingConvertedExtended` (sie
     *   liest keinen Cache);
     * - beide gerundet, kombiniert und noch einmal gerundet wie dort.
     * Verlaengerte Boli ausserhalb der TBR-Emulation rechnet AAPS zusaetzlich
     * in den Bolusanteil; sie fehlen hier. Dass das von selbst zur Ablehnung
     * fuehre, stimmt NICHT (Codex-Nachpruefung 03.10.2026) - deshalb sperrt
     * der Aufrufer die Entlastung, sobald ein verlaengerter Bolus im Fenster
     * steht.
     */
    private fun nachrechnungWieAaps(t: Long, boli: List<BS>, dia: Double, rangeMs: Long): TransportAufnahme.Nachrechnung {
        val bolus = app.aaps.core.interfaces.aps.IobTotal(t)
        for (b in boli) if (b.isValid && b.timestamp < t && b.timestamp >= t - rangeMs) {
            // v4: jede Zeile mit IHRER Insulindefinition, wie calculateIobFromBolusToTime.
            val r = b.iobCalc(t)
            bolus.iob += r.iobContrib
            bolus.activity += r.activityContrib
        }
        val basal = lies { iobCobCalculator.calculateIobToTimeFromTempBasalsIncludingConvertedExtended(t) }.round()
        val gesamt = app.aaps.core.interfaces.aps.IobTotal.combine(bolus.round(), basal).round()
        return TransportAufnahme.Nachrechnung(gesamt.iob, gesamt.basaliob, gesamt.activity)
    }

    /** Die Treatment-Vollsicht fuer den Ledger-Abgleich - s. [TreatmentView]. */
    private fun buildTreatmentView(computeTs: Long, diaHours: Double): TreatmentView {
        val from = treatmentWindowStart(computeTs, diaHours)
        val boluses = lies { persistenceLayer.getBolusesFromTimeToTime(from, computeTs, true) }
            .filter { it.isValid && it.type != BS.Type.PRIMING }
        return TreatmentView(
            boluses = boluses,
            facts = boluses.map { LedgerFacts.fact(it) },
            snapshotHash = LedgerFacts.snapshotHash(boluses),
            latestBolusTs = boluses.maxOfOrNull { it.timestamp } ?: 0L,
            diaHours = diaHours,
        )
    }

    /**
     * Die SCHNELLE Rate fuer die Bremsbahn.
     *
     * `ukfRatePerMin` und nicht die rohe Sekante: der Kalman-Zustand ist in
     * einem gemessenen Fall an der Wende korrekt ins Negative gedreht, waehrend
     * `rSigned` noch einen steilen Anstieg sagte - er ist also richtungstreu. Die rohe Sekante
     * war im selben Verlauf stark unruhig; ueber einen Horizont
     * mit Zerfallssumme ~51 wuerde dieses Rauschen um zwei Groessenordnungen
     * verstaerkt.
     *
     * `null` heisst: keine Bremse. Nie ein Ersatzwert.
     */
    /**
     * Episodenzustand des Onset-Kanals. IM PROZESS, bewusst nicht persistiert:
     * nach einem Neustart ist der Ring leer und der Kanal faellt geschlossen
     * aus (fail-closed) - die Persistenz baut sich in 3 Minuten neu auf.
     */
    private val onsetRing = ArrayDeque<OnsetChannel.Sample>()

    // Die Episodenbudgets (primeSpent/onsetSpent/mealDeliveries) lagen bis
    // Audit R95 Fix 3 HIER als Prozessfelder - jetzt restartfest im
    // Ledger-Adapter (s. EpisodeBudgets).

    /** Letztes q1 < REBOUND_LOW_MGDL. Wird nach einem Neustart aus dem Trail
     *  zurueckgeholt (s. [primeLastLowTs]) - der Verlust hat einmal real
     *  zugeschlagen und den Rebound-Schutz elf Minuten nach einem Tief
     *  geoeffnet. */
    private var lastLowTs = 0L

    /**
     * Das Tief-Gedaechtnis aus dem Trail uebernehmen - nur nach oben, nur
     * einmal wirksam.
     *
     * NUR NACH OBEN: ein rekonstruierter Zeitpunkt darf ein juengeres Tief aus
     * dem laufenden Prozess niemals ueberschreiben; das wuerde den Schutz
     * verkuerzen statt ihn zu retten. Ein aelterer Wert ist damit folgenlos,
     * und ein doppelter Aufruf ebenso.
     */
    fun primeLastLowTs(ts: Long) {
        if (ts > lastLowTs) lastLowTs = ts
    }

    /** Mahlzeit-Fenster-Gedaechtnis (Fenster-Trio): jede erfuellte
     *  Oeffnungsbedingung verlaengert um 10 min; eine nachhaltige Wende
     *  (schnelle Rate <= -Schwelle) schliesst sofort. */
    private var mealWindowHoldUntil = 0L

    /**
     * Rest-Zaehler gegen die Quantisierungs-Totzone (Toni 09.08.).
     * BEWUSST PROZESSLOKAL: ein Neustart verwirft ihn - das ist die
     * konservative Richtung (aufgeschobene Absicht geht verloren, nie Insulin)
     * und spart eine Persistenz-Kopplung. Sammeln, bei einem vollen
     * Pumpenschritt freigeben, und dieser Schritt laeuft durch dieselbe
     * Pruefkette wie jede andere Menge.
     */
    /**
     * MEDTRUM-BACKOFF (Auflage aus dem V4b-Replay): wieviele Abbruchversuche
     * in Folge die Null NICHT beendet haben.
     *
     * Der Fall ist real, nicht theoretisch: scheitert das Pumpenkommando,
     * fordert FUSE es sonst in JEDEM Folgezyklus erneut an - im Rig 26 Mal in
     * 30 Minuten. Auf einer echten Medtrum ist das neuer Funkverkehr genau
     * dann, wenn die Pumpe ohnehin zickt. Nach `endZeroMaxAttempts` bleibt die
     * Null stehen und laeuft ab; die Fehlerrichtung ist damit die ALTE (zu
     * wenig Basal), nicht eine neue.
     *
     * PROZESSLOKAL wie der Sub-Step-Uebertrag: ein Neustart setzt zurueck, und
     * das ist die konservative Richtung (der naechste Versuch darf wieder).
     */
    private var endZeroFehlversuche = 0

    private var subStepCarryU = 0.0

    // Konsolidierung 2.0: `deferredRecoveryStreak` (Erholungsnachweis der Aufschub-Freigabe) ist entfallen.

    /** Liveness-Kanal: PROZESSLOKALER Lauf-Zustand. Streak, aktiv und armTs
     *  sind bewusst NICHT restartfest - ein Neustart beendet den Lauf, und
     *  die Bewaffnung wird neu verdient (konservativ: spaeter offen, nie
     *  frueher). RESTARTFEST ist allein die Re-Arm-Sperre in
     *  `EpisodeBudgets.livenessReArmUntilTs` - "vorerst nicht wieder" ist
     *  eine Zusage, die ein Neustart nicht loeschen darf. */
    private var livenessStreak = 0
    private var livenessActive = false
    private var livenessArmTs = 0L

    /** Beginn des laufenden Bewaffnungs-Streaks - fuer die Frage, ob ein
     *  manueller Bolus WAEHREND der Bewaffnung fiel (Codex 22.08.). */
    private var livenessStreakStartTs = 0L

    // Konsolidierung 2.0: die Messbestaetigung der Halte-Anhebung ist mit ihr entfallen.

    /** Fingerprint ALLER drei Kanal-Stellgroessen (Schwelle, Kanaldeckel,
     *  Re-Arm-Zeit), unter denen Streak und Lauf gezaehlt wurden. null =
     *  noch nie gesehen (Prozessstart). JEDE Aenderung beendet einen
     *  aktiven Lauf und nullt den Streak (Toni + Codex 22.08.): ein Lauf,
     *  der unter einer anderen Regel bewaffnet wurde, traegt nicht weiter -
     *  das gilt fuer Deckel und Sperrzeit genauso wie fuer die Schwelle. */
    private var livenessCfgSeen: String? = null

    /** Zuletzt IM PROZESS gesehener Marker-Zeitstempel; -1 = noch nie
     *  gesehen (Warmstart-Anker: der erste Blick pinnt NICHT). */
    private var markerPowerLastSeenTs = -1L

    /** E-034: Beginn der laufenden Stabilitaetsstrecke oder null; nur im
     *  Speicher - nach einem Neustart beginnt sie neu (konservativ: ein
     *  Marker gleich danach gilt als "nach Tief"). */
    private var ekStabilSeit: Long? = null

    /** Schritt 2: Beginn der Strecke der weiteren Portionen bei laufender Mahlzeit (ohne den alten Riegel) oder null;
     *  nur im Speicher - nach einem Neustart beginnt sie neu wie [ekStabilSeit]. */
    private var ekFolgeStabilSeit: Long? = null

    /** Toni 22.10.: die Reihe steigender Messwerte ("die Mahlzeit steigt"); nur im Speicher - nach einem Neustart
     *  beginnt sie neu wie [ekStabilSeit]. */
    private var ekSteigt = ExpectationAccount.Rising()

    /** E-034 (Codex-Befund P0): die Freigabe dieser Autorisierung ist IN DIESEM
     *  Prozess bestaetigt (stabiler Start beim Buchen oder erfuellte Strecke).
     *  Nach einem Neustart 0 - eine noch freigegebene Episode braucht die
     *  Strecke dann erneut. */
    private var ekFreigabeBestaetigtFuerAuth = 0L

    /** E-034 (Codex-Befund P0): ein gemessenes Tief in einem Abbruchzyklus -
     *  die Ruecknahme wartet auf den naechsten vollen Kontoschritt DIESER
     *  Autorisierung (0 = keine). */
    private var ekRuecknahmeOffenFuerAuth = 0L

    /** E-034: letzte Fortschreibung der Strecke; eine laengere Luecke
     *  beendet sie (nicht beobachtet heisst nicht stabil). */
    private var ekStabilLetzteTs = 0L

    /** KANDIDAT W (Pruefstand): Vorgeschichte der Wendeerkennung (UKF-Steigung, r); gefuehrt nur mit dem Pruefarm W. */
    private val wendeVerlauf = ArrayDeque<app.aaps.fuse.core.controller.TurnDetector.Point>()

    /** KANDIDAT W (Pruefstand): Zustand der Wendeerkennung fuer die Autorisierung [wendeFuerAuth]; nur im Speicher. */
    private var wendeZustand = app.aaps.fuse.core.controller.TurnDetector.State()
    private var wendeFuerAuth = 0L

    /** E-034: die zuletzt IN DIESEM PROZESS gebuchte Autorisierung - sie wird
     *  nie ein zweites Mal gebucht (Codex 11.10., Punkt 8). */
    private var ekArmiertFuerAuth = 0L

    /**
     * Konsolidierung 2.0 (Toni: "keine Neubuchung unbekannten Budgets"): die Autorisierung, fuer die im Rueckfall
     * ohne Konto Insulin hinausging - fuer sie wird kein Konto mehr gebucht. Nur im Speicher: ein Konto entsteht
     * ohnehin nur am in DIESEM Prozess beobachteten Druck.
     */
    private var ekRueckfallGeliefertFuerAuth = 0L

    /** E-034: Konto-Zustand und Buchung DIESES Zyklus - nur fuer den Export. */
    internal var ekZyklusThisCycle: ErwartungskontoZyklus? = null
        private set
    internal var ekBuchungThisCycle: ErwartungskontoBuchung? = null
        private set
    internal var ekKontextAbweichungThisCycle = false
        private set

    /** Der Pin, unter dem der aktuelle Streak/Lauf begann - ein
     *  Markerwechsel tauscht Caps nie still in einem alten Lauf (§5). */
    private var livenessRunPinnedFor = 0L

    /** ZERO-LATCH: Erholungsserie und Ruhe-Zaehler sind prozesslokal
     *  (Neustart = konservativ: Riegel bleibt, Zaehler neu); der Riegel
     *  selbst lebt restartfest in EpisodeBudgets.zeroLatch. */
    private var zeroLatchRuntime = DescentRecoveryLatch.Runtime()
    private var zeroCalmStreak = 0
    private var zeroCalmLastTs = 0L

    /**
     * DIE TEILBASAL-STUFE (PARTIAL_RECOVERY) - prozesslokal.
     *
     * NACH EINEM NEUSTART BEI 0: ein alter Erholungs-Streak darf nicht
     * uebernommen werden, sonst begaenne die Teilstufe sofort nach einem
     * Prozessstart, ohne dass DIESER Prozess die Erholung gesehen hat.
     * Die konservative Richtung ist "wieder von vorn zaehlen".
     */
    private var partialStreak = 0
    private var partialLastTs = 0L
    private var partialAktiv = false

    /** HCL Stufe 2: die Rechnungen des Bolusrechners - der Runner liest nur das KH-Insulin der Marker-Rechnung. */
    private val hclMahlzeiten by lazy { HclMahlzeiten(preferences) }

    /** Die angekuendigten eCarbs der Rechner-Mahlzeit - die einzige Stelle, die dafuer die KH-Tabelle liest. */
    private val eCarbsQuelle by lazy { ECarbsQuelle(persistenceLayer) }

    /** Die gemeinsame Bilanz dieses Zyklus fuer den Trail; `null` ohne Episode. */
    private var mealBalanceExportThisCycle: MealBalanceExport? = null

    /** Die gebuendelten Bloecke eines Zyklus (s. [Outcome.bloecke]). */
    data class Bloecke(
        val erwartungskonto: ErwartungskontoExport? = null,
        val slowChannel: SlowChannelExport? = null,
        /** HCL Stufe 2: nur bei einem Marker aus dem Bolusrechner. */
        val hcl: HclExport? = null,
        /** Der Wirkungs-Waechter dieses Zyklus (Toni 04.11.2026) - `null` auf Abbruchpfaden ohne Signal oder ohne gueltiges IOB, dann bleibt die Meldung wie sie ist. */
        val wirkung: InsulinEffectWatch.Result? = null,
        /** Die gemeinsame Bilanz der Rechner-Mahlzeit (Entwurf B) - nur im Hauptpfad, mit Episode oder eigener Absenkung. */
        val mealBalance: MealBalanceExport? = null,
    )

    /**
     * DIE GEMEINSAME BILANZ DER RECHNER-MAHLZEIT fuer den Trail (Entwurf B, Toni 05.11.2026): G, die Grenze des
     * SMB-Wegs, der angekuendigte Rest - und die Basal-Ruecknahme: was sie wollte, warum nicht, was sie tat. Die Werte
     * der Bilanz sind `null`, wenn sie in diesem Zyklus nicht rechnete und nur noch eine eigene Absenkung endet.
     */
    data class MealBalanceExport(
        /** Der Marker der Episode; 0 = keine Episode mehr (nur noch eine eigene Absenkung). */
        val markerTs: Long,
        val minutesSinceMarker: Double?,
        /** G [U]; `null` = nicht aktiv oder nicht berechenbar. */
        val balanceU: Double?,
        /** Die Grenze des SMB-Wegs: G minus der geplante Kanal-Rest [U]. */
        val smbCapU: Double?,
        /** Die Endmenge vor der Grenze [U] - nur, wenn die Grenze sie gesenkt hat. */
        val smbBeforeCapU: Double?,
        /** Der angekuendigte Rest zaehlt (Kontofenster offen oder eCarbs laufen). */
        val announcedActive: Boolean,
        /** Der Sofort-KH-Rest nach der Kurve [U]. */
        val immediateRestU: Double?,
        /** Die angekuendigten eCarbs [g] und ihr Rest wie COB mit Verfall [U], vor der Ruecknahme w. */
        val eCarbsG: Double?,
        val eCarbsRestU: Double?,
        /** Bestaetigung c_e und Ruecknahme w der eCarbs (0..1). */
        val confirmation: Double?,
        val weight: Double?,
        /**
         * Die vom Marker uebernommenen eCarbs frueherer Rechner-Mahlzeiten: ihre Herkunft (Marker, die aelteste zuerst), ihre
         * Menge [g], ihr Rest wie COB mit Verfall [U] vor w und was davon in G zaehlt (Rest mal ihrem w) [U]. Leer und
         * `null` = keine.
         */
        val inheritedFrom: List<Long>,
        val inheritedECarbsG: Double?,
        val inheritedRestU: Double?,
        val inheritedCountedU: Double?,
        /** Das noch wirkende Insulin der Mahlzeit [U]. */
        val episodeIobU: Double?,
        /** Die beobachtete Mahlzeitwirkung seit dem Marker [U]; `null` = nicht gueltig. */
        val observedU: Double?,
        /** Die Ruecknahme: gewuenschte Rate aus der Bilanz [U/h] - vor den Sperren -, `null` = kein Wunsch. */
        val withdrawalWantedUPerH: Double?,
        /** Die gestellte Rate [U/h] oder `null`, die Grenze des Befehls [U], die Ueberdeckung -G [U]. */
        val withdrawalRateUPerH: Double?,
        val withdrawalLimitU: Double,
        val overcoverageU: Double,
        /** Warum keine Ruecknahme ([MealBalance.NoWithdrawal]); `null` = gewollt. */
        val withdrawalReason: String?,
        /** Was sie in diesem Zyklus nicht durfte (Sicht, Signal, Ledger, Pumpentor, fremde TBR); `null` = nichts. */
        val withdrawalBlock: String?,
        /** Der Teil-TBR-Lebenszyklus der Ruecknahme ([PartialTbrOwnership.anzeige]). */
        val phase: String,
        val acted: Boolean,
        val command: String?,
    )

    /**
     * HCL STUFE 2 (Toni 25.10.2026) fuer den Trail: ob und wie Guard und Schwanz die bestaetigte Mahlzeit aus dem
     * Bolusrechner angerechnet haben - und welche Menge allein dadurch frei wurde ([onlyByCreditU], Codex).
     */
    data class HclExport(
        /** Die Rechnung des Bolusrechners, zu der der Marker gehoert. */
        val calcTs: Long,
        /** Mit einem laufenden Marker zusammengefuehrt: keine Anrechnung, keine weiteren Portionen. */
        val merged: Boolean,
        /** Die Anrechnung gilt in diesem Zyklus. */
        val applied: Boolean,
        /** Warum nicht; `null` = sie gilt. */
        val reason: String?,
        /** Skalierer des Kontos: KH-Insulin im Verhaeltnis zum Kurvenende. */
        val scale: Double,
        /** Was Guard und Schwanz davon anrechnen (0..1). */
        val guardScale: Double,
        /** Sicherheitskante ueber beide Bahnen [mg/dl] - ohne und mit Mahlzeit. */
        val minLowerWithoutMgdl: Double?,
        val minLowerWithMgdl: Double?,
        /** Spielraum des Schwanzes [U] - ohne und mit Mahlzeit; `null` = nicht gerechnet. */
        val tailHeadroomWithoutU: Double?,
        val tailHeadroomWithU: Double?,
        /** Die Endmenge, die ohne Anrechnung nicht hinausgegangen waere [U]. */
        val onlyByCreditU: Double,
    )

    /**
     * Der langsame Korrekturkanal fuer den Trail: was er wollte, warum, was er tat und seine Buchung
     * ([SlowCorrectionChannel.Ledger]): [deliveredU] hat die Pumpe in dieser Episode zusaetzlich abgegeben,
     * [reservedU] gibt der laufende Block noch ab, [cancelledU] ist mit vorzeitig beendeten Bloecken verfallen.
     */
    data class SlowChannelExport(
        val enabled: Boolean,
        val want: Boolean,
        val reason: String,
        val detail: String?,
        val rateUPerH: Double,
        val extraUPerH: Double,
        val highForMin: Double,
        /** Die Stufe der gewuenschten Rate, 1..4 (Faktor = Obergrenze); 0 = keine TBR. */
        val stage: Int,
        /** Der gemeinsame Bedarf vor den Sperren [U]; null = nicht berechenbar. */
        val demandU: Double?,
        /**
         * Der Kontobedarf, den der Kanal in diesem Zyklus nicht gelesen hat, weil die Mahlzeit nicht steigt [U]
         * (Toni 03.11.2026); null = kein Konto, kein Bedarf darin oder die Mahlzeit steigt.
         */
        val accountHeldU: Double? = null,
        /** Der geplante, noch nicht abgegebene Zusatz der Kanal-TBR in der Prognose [U]. */
        val plannedRemainderU: Double,
        /** Der SMB dieses Zyklus, den der Kanal vom Bedarf abgezogen hat [U] - fruehere stehen schon im Bedarf. */
        val smbThisCycleU: Double,
        val phase: String,
        val acted: Boolean,
        val command: String?,
        /** So viel SMB lag ueber der gemeinsamen maxIOB-Grenze, als der Kanal keinen Platz machen konnte [U]. */
        val smbCutU: Double,
        /** Der maxIOB-Spielraum neben IOB, Transport und dem geplanten Kanal-Rest [U] - fuer Zyklen ohne Kommando. */
        val smbRoomU: Double,
        val reservedU: Double,
        val deliveredU: Double,
        val cancelledU: Double,
        /** Die Obergrenze, mit der dieser Zyklus rechnete - nachts der Nachtfaktor ([factorSource] NIGHT). */
        val factor: Double,
        val thresholdMgdl: Double,
        val entryMin: Int,
        /** DAY = Faktor, NIGHT = Nachtfaktor im eigenen Nachtfenster (Toni 27.10.2026). */
        val factorSource: String = "DAY",
    )

    // ---- LANGSAMER KORREKTURKANAL (Toni 20.10.2026) ----------------------
    // Bewusst NICHT persistiert: nach einem Neustart beginnt die Einstiegszeit neu, und eine noch laufende Kanal-TBR
    // ist dann "fremd" - der Normalpfad bricht sie als positive TBR ab (KEEP_CANCEL_POSITIVE). Beides senkt Insulin.
    private var slowMemory = SlowCorrectionChannel.Memory()
    private var slowOwnTbr = PartialTbrOwnership.State()
    private var slowLedger = SlowCorrectionChannel.Ledger()

    /** Bestaetigt laufender Kanal-Block und offene Anforderung - Grundlage der Huelle [SlowCorrectionChannel.plannedEnvelope]. */
    private fun slowBloecke(s: PartialTbrOwnership.State): List<SlowCorrectionChannel.Block> =
        listOfNotNull(s.confirmedRunning, s.pendingRequest).map { SlowCorrectionChannel.Block(it.rateUPerH, it.setAtTs, it.durationMin) }
    private val slowQ1Verlauf = ArrayDeque<Pair<Long, Double>>()
    private var slowExportThisCycle: SlowChannelExport? = null

    /** Die in DIESEM Zyklus tragbare Teilbasal-Rate [U/h] und - falls
     *  keine bestimmbar war - der typisierte Grund. Beides rein
     *  zyklusbezogen, kein Zustand ueber Zyklen hinweg. */
    private var partialRateUPerH = 0.0
    private var partialReject: String? = null

    /** Die Teilstufe ist aktiv, erzeugt in diesem Zyklus aber nachweislich
     *  kein Kommando (Profil laeuft, keine TBR, kein eigener Vorgang).
     *  Rein zyklusbezogen, kein Zustand ueber Zyklen hinweg. */
    private var teilstufeOhneAktion = false

    /** Diagnose der Ratensuche - beantwortet im Replay die Horizontfrage:
     *  wo bindet das Minimum, was hat begrenzt, wie tief lag die Bahn ohne
     *  jede Teilrate. */
    // NULL = keine Suche in diesem Zyklus. -1 ist KEIN Sentinel, sondern ein
    // gueltiges Ergebnis ("der Anker selbst war das Minimum") - Review-P2.
    private var partialBindenderOffsetMin: Int? = null
    private var partialBegrenzung: String? = null
    private var partialBaselineMinLower = Double.NaN

    /** Variante 1: zusammenhaengende Zyklen mit weggefallenem Schutzgrund
     *  UND bestaetigter Erholung. Prozesslokal wie der Ruhe-Zaehler - ein
     *  Neustart beginnt bei 0, also in der konservativen Richtung
     *  (die Null haelt laenger, nicht kuerzer). */
    private var zeroReasonGoneStreak = 0

    /** Der Wirkungs-Waechter (Toni 04.11.2026). Prozesslokal: ein Neustart zaehlt von vorn - die Meldung kommt dann
     *  spaeter, nie frueher. */
    private var wirkungZustand = InsulinEffectWatch.State()


    /** AUSLOESE-Zaehler des Fall-Verdikts (v29): zwei aufeinanderfolgende
     *  qualifizierende Zyklen zuenden, Unterbrechung nullt. Prozesslokal
     *  wie die Erholungs-Runtime - ein Neustart im Anlauf beginnt neu. */
    private var zeroArmStreak = 0
    private var zeroArmLastTs = 0L

    /** Korrekturpfad-Riegel (25.08.): prozesslokale Merker des
     *  V-Reversal-Schutzes und des Freigabe-Nachlaufs; die Fehlrichtung
     *  eines Neustarts ist "Riegel fehlt", nie "Riegel klemmt". */
    private var lastNightWindow = false

    /** Vorzyklus-Merker fuer die Nachtband-Kante (Review-P1.4): der
     *  bezifferten positive Bedarf, den AUSSCHLIESSLICH das Nachtband
     *  im letzten Nachtzyklus genullt hat. Prozesslokal - ein Neustart
     *  exakt auf der Kante verliert den Anker ("Riegel fehlt"). */
    private var lastNightSuppressedU = 0.0

    /** Eigener q1-Merker der Korrekturpfad-Riegel (Review-P0.3);
     *  zeroLatchLastQ1 gehoert der Latch-Stage und traegt an der
     *  Riegel-Stelle noch den Vorzykluswert. */
    private var korrLastQ1 = Double.NaN
    private var zeroLatchLastQ1 = Double.NaN

    /** Zeitstempel des letzten Zyklus, der die Kanalstufe erreicht hat -
     *  fuer die Taktluecken-Pruefung (Audit 22.08.): eine Luecke ohne
     *  Zyklus ist genauso unbeobachtet wie ein Abbruchzyklus. */
    private var livenessLastCycleTs = 0L

    /**
     * Ein Zyklus OHNE Kanalstufe (Abort, Marker-Fallback) kann weder die
     * gemessenen Riegel noch den Druck pruefen (Codex 22.08.). Ein aktiver
     * Lauf endet deshalb dort wie an einem harten Riegel - mit Sperre -,
     * und ein Bewaffnungs-Streak faellt auf null (eine unbeobachtete
     * Minute belegt keinen Druck; dieselbe Logik wie bei der
     * Latch-Erholung). Rueckgabe: der Exit-Grund fuer den Trail, sonst null.
     */
    private fun livenessObservationLost(
        episodes: app.aaps.fuse.plugin.ledger.EpisodeBudgets,
        nowTs: Long,
        reArmMin: Int?,
    ): String? {
        val lauf = livenessActive
        livenessActive = false
        livenessStreak = 0
        if (lauf) {
            // Fruehe Aborts kommen ohne geparste Config an (policy == null) -
            // dann gilt der KONFIGURIERTE Wert aus den Preferences, nicht
            // der Compile-Default (Audit 22.08.: sonst waere die Sperre bei
            // ReArmMin 60 stillschweigend sechsmal kuerzer als zugesagt).
            val minuten = reArmMin
                ?: runCatching { preferences.get(FuseIntKey.LivenessReArmMin) }.getOrNull()
                ?: FuseIntKey.LivenessReArmMin.defaultValue
            // maxOf: eine stehende Sperre ist eine Zusage - sie wird
            // verlaengert, nie verkuerzt.
            episodes.livenessReArmUntilTs = maxOf(
                episodes.livenessReArmUntilTs,
                nowTs + minuten * 60_000L,
            )
        }
        return if (lauf) "OBSERVATION_LOST" else null
    }

    /** Unter WELCHEN Bedingungen der Uebertrag entstanden ist - s. Aufrufstelle.
     *  `null` heisst: es gibt keinen Uebertrag, der eine Herkunft haette. */
    private var subStepCarryContext: String? = null

    /**
     * Den Puls-Uebertrag von AUSSEN verwerfen.
     *
     * SUB-02 Rest (Codex Re-Review 603a15a): `abort()` deckt jeden Ausgang
     * INNERHALB von [run] ab - eine Ausnahme, die bis zum Plugin
     * durchschlaegt, umgeht ihn aber. Der Uebertrag ist eine Zusage an einen
     * Zyklus, der nicht zu Ende gerechnet wurde; er darf den naechsten nicht
     * finanzieren. Idempotent, damit der Aufrufer nicht wissen muss, ob
     * `abort()` schon gegriffen hat.
     */
    fun discardSubStepCarry() {
        subStepCarryU = 0.0
        subStepCarryContext = null
    }

    data class MealStats(val sinceMin: Int, val totalU: Double, val first30U: Double, val first60U: Double)

    private fun fastDrive(signal: FuseSignalSource.Signal): Double? {
        val raw = signal.ukfRatePerMin
        val a = signal.activityAtAnchor
        val isf = signal.isfAtAnchor
        if (!raw.isFinite() || !a.isFinite() || !isf.isFinite()) return null
        // BGI-BEREINIGUNG, und sie ist tragend: `rSigned` ist die Steigung der
        // um die Insulinwirkung bereinigten Reihe, `ukfRatePerMin` die der
        // ROHEN. Beide sind Antriebe im selben Sinn nur nach dieser Korrektur —
        // sonst zieht TrajectoryCore die Insulinwirkung ein zweites Mal ab
        // (es addiert bgiRate = -activity*isf selbst) und die Bremsbahn faellt
        // bei hohem IOB drastisch zu tief.
        //
        // Vorzeichen: bgiRate = -activity*isf, also
        //   d/dt(bereinigt) = d/dt(roh) - bgiRate = roh + activity*isf.
        return raw + a * isf
    }

    /** Sensorwechsel als Therapieereignis. Fehlt es, ist 0 die ehrliche
     *  Antwort: "kein Embargo bekannt" — nicht "gerade gewechselt". */
    private fun sensorEpoch(): Long =
        lies { persistenceLayer.getLastTherapyRecordUpToNow(TE.Type.SENSOR_CHANGE) }?.timestamp ?: 0L

    /** Beginn der laufenden Kalibrierung. `-1` ist der Default des Keys und
     *  heisst "nie kalibriert" — er darf nicht als Zeitstempel durchgereicht
     *  werden, sonst laege der Kalibrierbeginn 1970 und die Blindzeit waere
     *  immer vorbei. */
    private fun calibrationEpoch(): Long =
        preferences.get(LongNonKey.FslCalibrationStart).takeIf { it > 0L } ?: 0L

    /**
     * Das AKTIVE Ziel: TempTarget, sonst Profilziel.
     *
     * Umfang bewusst eng (K2 v0.2 §3, K2-P v0.1, R67-Q6/R68): FUSE LIEST die TT
     * und veraendert sie nie — kein Setzen, kein Stoppen, keine Verlaengerung.
     * Manuelle TTs sind unantastbar.
     *
     * Ausdruecklich NICHT uebernommen wird autoISFs Zusatzmechanik
     * (`high_temptarget_raises_sensitivity`, `low_temptarget_lowers_sensitivity`,
     * `half_basal_exercise_target`). Eine TT ist hier eine Zielaenderung, keine
     * Empfindlichkeitsaenderung — das ist der Unterschied zwischen einer
     * Nutzerabsicht und einer geerbten Algorithmusregel.
     *
     * Ein Wert ausserhalb der AAPS-Grenzen faellt auf das Profilziel zurueck,
     * statt eine unsinnige Zahl in den Regler zu lassen: `TT.target()` mittelt
     * low/high, und ein kaputter Datensatz aus einem Nightscout-Import wuerde
     * sonst ungeprueft zum Sollwert.
     */
    private fun activeTarget(profile: Profile, nowMs: Long): Pair<Double, String> {
        val tt = lies { persistenceLayer.getTemporaryTargetActiveAt(nowMs) } ?: return profile.getTargetMgdl() to "profile"
        val t = tt.target()
        // v4: die Grenze ist ein Bereich (im Fork ein Array mit [0] und [1]) - dieselben Kanten, inklusive.
        val ok = t.isFinite() && t in HardLimits.LIMIT_TEMP_TARGET_BG
        return if (ok) t to "TT" else profile.getTargetMgdl() to "profile(TT ${fmt(t)} out of range)"
    }

    private fun fmt(d: Double) = String.format(java.util.Locale.ROOT, "%.0f", d)

    /**
     * Eine arbeitende Pumpe bekommt keine zweite Anweisung.
     *
     * Bewusst NUR die Bolus-Pfade und nicht `size() > 0`: eine anstehende
     * Statusabfrage ist keine laufende Abgabe, und sie zum Block zu machen
     * hiesse, den Regler in jedem Zyklus mit Pumpenverkehr stillzulegen.
     */
    private fun pumpBusy(): Boolean =
        commandQueue.bolusInQueue() ||
            commandQueue.isRunning(Command.CommandType.BOLUS) ||
            commandQueue.isRunning(Command.CommandType.SMB_BOLUS)

    /**
     * Die Stellgroessen, mit denen DIESER Zyklus gerechnet hat. Oeffentlich,
     * weil der Zustandsexport den Politik-Hash aus genau diesen Werten bildet —
     * ein Hash aus spaeter neu gelesenen Preferences waere die Politik eines
     * anderen Zeitpunkts.
     */
    data class Config(
        val smbRatio: Double,
        val smbRatioRise: Double,
        /** Geteilte AAPS-Preference ApsSmbMaxIob - Fix-Pass 4 Nr. 17: sie war
         *  therapieaktiv (Constraint-Kette), stand aber nicht im Policy-Hash;
         *  zwei Laeufe mit verschiedenem maxIOB bekamen denselben Fingerprint. */
        val sharedMaxIobU: Double,
        val riseRampLowR: Double,
        val riseRampHighR: Double,
        val maxSmbU: Double,
        val guardFloorMgdl: Double,
        /** Zulassungsschwelle des Low-Tors [mg/dl] - s. [FuseDoubleKey.LowGateMinBenefitMgdl]. */
        val lowGateMinBenefitMgdl: Double,
        /** Zero-TBR-Latch - s. FuseKeys.ZeroLatchEnabled. */
        val zeroLatchEnabled: Boolean,
        val zeroLatchCalmExitMin: Int,
        val zeroLatchReasonGoneExitCycles: Int,
        val partialRecoveryEnabled: Boolean,
        // 2.0 (Stufe 1, K2): der Serien-Deckel (correctionSeriesCapU,
        // correctionSeriesWindowMin) steht nicht mehr hier.
        val zeroLatchCalmDistanceMgdl: Double,
        /**
         * DER LANGSAME KORREKTURKANAL (Toni 20.10.2026), s. [SlowCorrectionChannel]. Vorgaben = aus, damit jede
         * bestehende Konfiguration (Rigs, Bank) bitgleich bleibt.
         */
        val slowChannel: SlowCorrectionChannel.Settings = SlowCorrectionChannel.Settings(enabled = false),
        /** V-Reversal-Schutz im Korrekturkontext - s.
         *  [CorrectionReversalGuard] und FuseKeys (Default AUS). */
        val reversalGuardEnabled: Boolean,
        val reversalFallUkf: Double,
        val reversalLookbackMin: Int,
        val reversalReboundUkf: Double,
        val reversalConfirmCycles: Int,
        /** Freigabe-Nachlauf nach Zero-Latch-/Nachtende - s.
         *  [PositiveCorrectionRearm] (Default AUS). */
        val correctionRearmEnabled: Boolean,
        val rearmHoldMin: Int,
        val rearmConfirmCycles: Int,
        val rearmUpUkf: Double,
        /** Kurzfristfenster der Richtungsprobe [min] - s. [FuseDoubleKey.LowGateHorizonMin]. */
        val lowGateHorizonMin: Double,
        /** Akuter Horizont des harten positiven Endriegels [min]. */
        val positiveDescentHorizonMin: Double,
        val iobThPercent: Int,
        val releaseHorizonMin: Int,
        val liabilityHorizonMin: Int,
        val driveTauMin: Int,
        /** Fenster des erklaerten Absorptions-Kredits [min] - s. FuseKeys. */
        val absorptionCreditWindowMin: Int,
        /** Dauer der Marker-Sonderrechte ab Druck [min]; 0 = aus. */
        val markerBoostMaxMin: Int,
        val evidenceReboundOverrideMaxMin: Int,
        /** Nachtfenster [min ab Mitternacht] + Totband. 2.0: beide Totbaender
         *  sind fest an, ihre frueheren Schalter stehen nicht mehr hier. */
        val nightStartMin: Int,
        val nightEndMin: Int,
        val nightDeadbandMgdl: Double,
        val reboundDeadbandMgdl: Double,
        /**
         * Dauer des Rebound-Fensters [min] - s. [FuseIntKey.ReboundWindowMin].
         * Wirkt auf Totband, Ratio-Deckel, Liveness-Sperre und tau-Kuerzung
         * GEMEINSAM, nicht nur auf das Totband.
         */
        val reboundWindowMin: Int,
        val driveLowerQuantilePct: Int,
        /** Fenster des Theil-Sen-Hauptschaetzers [min] - s. FuseKeys. */
        val theilSenWindowMin: Int,
        /**
         * WIEDEREINSTIEG NACH FUNKLUECKE. Er steht hier und nicht nur in
         * den Einstellungen, weil er DOSIERWIRKSAM ist: mit Schalter
         * entstehen Entscheidungen, die ohne ihn als "drive not
         * estimable" gestorben waeren. Zwei Laeufe mit verschiedener
         * Stellung sind zwei verschiedene Regler und duerfen nicht
         * dieselbe Kennung tragen - genau die Klasse, die im Repo schon
         * einmal ein Flash-Blocker war (mealFoundationEnabled).
         */
        val signalRejoinEnabled: Boolean,
        val tailGuardEnabled: Boolean,
        // 2.0: bedingte Schwanzkante und schnelle Bremsbahn sind fest an; ihre
        // frueheren Schalter stehen nicht mehr hier.
        val markerAuthorized: Boolean,
        val tailFloorMgdl: Double,
        val tailRecoveryU: Double,
        val bolusShareLambda: Double,
        val onsetChannelEnabled: Boolean,
        val onsetEnvelopeU: Double,
        /** Die Kredit-Huelle - am Druck gepinnt (s. [FuseDoubleKey.PrimeEnvelopeU]). Konsolidierung 2.0: Sofort-
         *  Freigabe, Mahlzeitenfundament und Ruhe-Ausgang sind samt ihren Einstellungen entfallen. */
        val primeEnvelopeU: Double,
        /** Punkt 6: Schalter (default aus), gepinnter Marker-Horizont und
         *  gepinnte Ablauffrist - s. [FuseBooleanKey.DeferredPrimeEnabled]. */
        val deferredPrimeEnabled: Boolean,
        val markerPrimeDescentHorizonMin: Double,
        val deferredPrimeEndMin: Int,
        /** Liveness-Kanal (Bauvertrag 22.08. nachts) - s.
         *  [FuseBooleanKey.LivenessChannelEnabled]. */
        val livenessChannelEnabled: Boolean,
        // Konsolidierung 2.0: Rebound-Evidenz-Ausnahme, buchungsbedingter Ausgang, Halte-Anhebung, H8 und das
        // MEAL-Profil des Kanals (Druckschwelle, Bewaffnungszyklen) sind samt ihren Einstellungen entfallen.
        /** MEAL/CORRECTION (Bauauftrag 23.08. nachts) - s. FuseKeys.
         *  Werte sind bereits LESE-MIGRIERT (ungesetzt = alter Globalwert). */
        val livenessMealPowerMin: Int,
        /** Die vier zentralen Profilwerte (CENTRAL-only) - immer gesetzt
         *  ueber die echten Startsatz-Defaults; validate haelt Rahmen und
         *  Relation (K nie offener als M) fail-closed. */
        val correctionExposureLimitU: Double,
        val mealExposureLimitU: Double,
        val correctionDemandRatioCap: Double,
        val mealDemandRatioCap: Double,
        val livenessBgMinDayMgdl: Double,
        val livenessBgMinNightMgdl: Double,
        val livenessReArmMin: Int,
        /** Toni 26.10.: Druckschwelle des Kanals im Fenster von "Nur Marker" [mg/dl]; 0 = Tag/Nacht. */
        val livenessBgMinMarkerOnlyMgdl: Double = FuseDoubleKey.LivenessBgMinMarkerOnlyMgdl.defaultValue,
        /** Die Null sofort verlassen, sobald ihr Schutzgrund weg ist. */
        val endZeroWhenReasonGone: Boolean,
        // ---- ERWARTUNGSKONTO (Testkandidat E-034), Default AUS -------------
        /** Das Konto gilt - seit der Konsolidierung genau dann, wenn eine gueltige Kurve eingetragen ist. */
        val expectationAccountEnabled: Boolean = false,
        // Konsolidierung 2.0: Guard-Ausnahme und Vorgriff phi_0 des Kontos v1 sind samt ihren Einstellungen
        // entfallen; der Anteil am Marker kommt aus dem Skalierer der fruehen Versorgung.
        val expectationStabilityBgMgdl: Double = FuseDoubleKey.ExpectationStabilityBgMgdl.defaultValue,
        val expectationStabilityMin: Int = FuseIntKey.ExpectationStabilityMin.defaultValue,
        /** Fallgrenze der Stabilitaetsstrecke als Rueckgang [mg/dl/min] - s. [FuseDoubleKey.ExpectationStabilityFallMgdlPerMin]. */
        val expectationStabilityFallMgdlPerMin: Double = FuseDoubleKey.ExpectationStabilityFallMgdlPerMin.defaultValue,
        /** Schritt 2: eigene Schwelle "Mahlzeit laeuft ab r" [mg/dl/min]; 0 = die Rampen-Unterkante ([mahlzeitLaeuftAbR]). */
        val mealRunningMinR: Double = FuseDoubleKey.MealRunningMinR.defaultValue,
        /** Toni 23.10.: "die Mahlzeit steigt" erst ueber diesem Zucker [mg/dl]; 0 = die Stabilitaetsgrenze. */
        val mealRisingMinBgMgdl: Double = FuseDoubleKey.MealRisingMinBgMgdl.defaultValue,
        /** Toni 03.11.2026: Zero-Latch nur unter diesem q1 [mg/dl], 0 = keine Grenze - s. [FuseDoubleKey.ZeroLatchMaxBgMgdl]. */
        val zeroLatchMaxBgMgdl: Double = FuseDoubleKey.ZeroLatchMaxBgMgdl.defaultValue,
        /** Kandidat, Toni 11.11.2026: Korrektur-Totband [mg/dl ueber Ziel], 0 = aus - s. [FuseDoubleKey.CorrectionDeadbandMgdl]. */
        val correctionDeadbandMgdl: Double = FuseDoubleKey.CorrectionDeadbandMgdl.defaultValue,
        val expectationReleaseThresholdU: Double = FuseDoubleKey.ExpectationReleaseThresholdU.defaultValue,
        val expectationHorizonMin: Int = FuseIntKey.ExpectationHorizonMin.defaultValue,
        /** Die Kurve als Einstellungstext, unveraendert (Export: konfiguriert). */
        val expectationCurveText: String = FuseStringKey.ExpectationCurve.defaultValue,
        // Konsolidierung 2.0: die Pruefstand-Schalter der v1-Arme (EK-S ohne Direktdosis, EK-RBheute Rebound wie
        // heute) sind entfallen; im Politik-Hash stehen sie als Konstante ihres Standes "aus".
        // ---- FRUEHE VERSORGUNG (E-034 v2), Default AUS ---------------------
        /** Hauptschalter - s. [FuseBooleanKey.EarlySupplyEnabled]; nur mit eingeschaltetem Konto. */
        val earlySupplyEnabled: Boolean = false,
        /** Mengen und Anteile, geprueft; `null` = ungueltig, dann keine fruehe Versorgung. */
        val earlySupplySettings: app.aaps.fuse.core.controller.EarlySupply.Settings? = null,
        /** G1..G4, wie JETZT eingestellt: Abschalten wirkt sofort, Einschalten ab dem naechsten Marker. */
        val earlySupplySwitches: app.aaps.fuse.core.controller.EarlySupply.Switches = app.aaps.fuse.core.controller.EarlySupply.Switches.NONE,
        /** Toni 24.10.2026: der Skalierer bei "Snack" - s. [FuseDoubleKey.EarlySupplySnackScale]; geprueft in `forSnack`. */
        val earlySupplySnackScale: Double = FuseDoubleKey.EarlySupplySnackScale.defaultValue,
        /**
         * Kandidat, Toni 11.11.2026: die Skalierer je Tageszeit - nur wenn einer gesetzt ist, sonst `null` (dann gilt
         * ueberall der allgemeine, bitgleich zu vorher). Ein ungueltiger Wert macht [earlySupplySettings] ungueltig.
         * Gelesen in [TageszeitSkalierer].
         */
        val earlySupplyTimeScales: EarlySupply.TimeOfDayScales? = null,
        /**
         * HCL STUFE 2 (Toni 25.10.2026): Guard und Schwanz rechnen die bestaetigte Mahlzeit eines Markers aus dem
         * Bolusrechner an - s. [FuseBooleanKey.HclMealsEnabled]. Vorgabe aus: ohne HCL-Marker bitgleich.
         */
        val hclMealsEnabled: Boolean = false,
    ) {
        /** Schritt 2: die geltende Schwelle "Mahlzeit laeuft" - die eigene, sonst die Rampen-Unterkante. */
        val mahlzeitLaeuftAbR: Double get() = if (mealRunningMinR > 0.0) mealRunningMinR else riseRampLowR

        /**
         * DIE KONTO-PARAMETER, geprueft - an genau EINER Stelle. `null` heisst
         * Erwartung aus (Kurve leer oder ein Wert ausserhalb der Grenzen); das
         * Konto gilt dann als reine Ersetzung. Kein Ersatzwert und - anders
         * als bei den uebrigen Schluesseln in [validate] - kein Abbruch: ein
         * Testparameter darf den Regler nicht anhalten.
         */
        val expectationParams: app.aaps.fuse.core.controller.ExpectationAccount.Params?
            get() = app.aaps.fuse.core.controller.ExpectationAccount.Curve.parse(expectationCurveText)?.let { kurve ->
                app.aaps.fuse.core.controller.ExpectationAccount.Params.of(
                    curveValues = kurve.values(),
                    horizonMin = expectationHorizonMin,
                    stabilityBgMgdl = expectationStabilityBgMgdl,
                    stabilityMin = expectationStabilityMin,
                    releaseThresholdU = expectationReleaseThresholdU,
                    stabilityFallMgdlPerMin = expectationStabilityFallMgdlPerMin,
                )
            }
    }

    /**
     * ALLE Stellgroessen kommen aus den Einstellungen — im Regelpfad steht keine
     * einzige Zahl. Gelesen wird EINMAL je Zyklus: ein Wert, der sich zwischen
     * Guard und Freigabe aendert, waere eine Entscheidung aus zwei verschiedenen
     * Konfigurationen.
     */
    private fun readConfig(signalRejoinAn: Boolean) = Config(
        smbRatio = preferences.get(FuseDoubleKey.SmbRatio),
        smbRatioRise = preferences.get(FuseDoubleKey.SmbRatioRise),
        sharedMaxIobU = preferences.get(app.aaps.core.keys.DoubleKey.ApsSmbMaxIob),
        riseRampLowR = preferences.get(FuseDoubleKey.RiseRampLowR),
        riseRampHighR = preferences.get(FuseDoubleKey.RiseRampHighR),
        mealRunningMinR = preferences.get(FuseDoubleKey.MealRunningMinR),
        mealRisingMinBgMgdl = preferences.get(FuseDoubleKey.MealRisingMinBgMgdl),
        zeroLatchMaxBgMgdl = preferences.get(FuseDoubleKey.ZeroLatchMaxBgMgdl),
        correctionDeadbandMgdl = preferences.get(FuseDoubleKey.CorrectionDeadbandMgdl),
        maxSmbU = preferences.get(FuseDoubleKey.MaxSmbU),
        guardFloorMgdl = preferences.get(FuseDoubleKey.GuardFloorMgdl),
        lowGateMinBenefitMgdl = preferences.get(FuseDoubleKey.LowGateMinBenefitMgdl),
        zeroLatchEnabled = preferences.get(FuseBooleanKey.ZeroLatchEnabled),
        zeroLatchCalmExitMin = preferences.get(FuseIntKey.ZeroLatchCalmExitMin),
        zeroLatchReasonGoneExitCycles = preferences.get(FuseIntKey.ZeroLatchReasonGoneExitCycles),
        partialRecoveryEnabled = preferences.get(FuseBooleanKey.PartialRecoveryEnabled),
        zeroLatchCalmDistanceMgdl = preferences.get(FuseDoubleKey.ZeroLatchCalmDistanceMgdl),
        slowChannel = SlowCorrectionChannel.Settings(
            enabled = preferences.get(FuseBooleanKey.SlowChannelEnabled),
            factor = preferences.get(FuseDoubleKey.SlowChannelFactor),
            thresholdMgdl = preferences.get(FuseDoubleKey.SlowChannelThresholdMgdl),
            entryMin = preferences.get(FuseIntKey.SlowChannelEntryMin),
            nightFactor = preferences.get(FuseDoubleKey.SlowChannelNightFactor),
            nightStartMin = preferences.get(FuseIntKey.SlowChannelNightStartMin),
            nightEndMin = preferences.get(FuseIntKey.SlowChannelNightEndMin),
        ),
        reversalGuardEnabled = preferences.get(FuseBooleanKey.CorrectionReversalGuardEnabled),
        reversalFallUkf = preferences.get(FuseDoubleKey.ReversalFallUkf),
        reversalLookbackMin = preferences.get(FuseIntKey.ReversalLookbackMin),
        reversalReboundUkf = preferences.get(FuseDoubleKey.ReversalReboundUkf),
        reversalConfirmCycles = preferences.get(FuseIntKey.ReversalConfirmCycles),
        correctionRearmEnabled = preferences.get(FuseBooleanKey.PositiveCorrectionRearmEnabled),
        rearmHoldMin = preferences.get(FuseIntKey.RearmHoldMin),
        rearmConfirmCycles = preferences.get(FuseIntKey.RearmConfirmCycles),
        rearmUpUkf = preferences.get(FuseDoubleKey.RearmUpUkf),
        lowGateHorizonMin = preferences.get(FuseDoubleKey.LowGateHorizonMin),
        positiveDescentHorizonMin = preferences.get(FuseDoubleKey.PositiveDescentHorizonMin),
        iobThPercent = preferences.get(FuseIntKey.IobThPercent),
        releaseHorizonMin = preferences.get(FuseIntKey.ReleaseHorizonMin),
        liabilityHorizonMin = preferences.get(FuseIntKey.LiabilityHorizonMin),
        driveTauMin = preferences.get(FuseIntKey.DriveTauMin),
        absorptionCreditWindowMin = preferences.get(FuseIntKey.AbsorptionCreditWindowMin),
        markerBoostMaxMin = preferences.get(FuseIntKey.MarkerBoostMaxMin),
        evidenceReboundOverrideMaxMin = preferences.get(FuseIntKey.EvidenceReboundOverrideMaxMin),
        nightStartMin = preferences.get(FuseIntKey.NightStartMin),
        nightEndMin = preferences.get(FuseIntKey.NightEndMin),
        nightDeadbandMgdl = preferences.get(FuseDoubleKey.NightDeadbandMgdl),
        reboundDeadbandMgdl = preferences.get(FuseDoubleKey.ReboundDeadbandMgdl),
        reboundWindowMin = preferences.get(FuseIntKey.ReboundWindowMin),
        driveLowerQuantilePct = preferences.get(FuseIntKey.DriveLowerQuantilePct),
        theilSenWindowMin = preferences.get(FuseIntKey.TheilSenWindowMin),
        signalRejoinEnabled = signalRejoinAn,
        tailGuardEnabled = preferences.get(FuseBooleanKey.TailGuardEnabled),
        markerAuthorized = preferences.get(FuseBooleanKey.MarkerAuthorisesRelease),
        tailFloorMgdl = preferences.get(FuseDoubleKey.TailFloorMgdl),
        tailRecoveryU = preferences.get(FuseDoubleKey.TailRecoveryU),
        bolusShareLambda = preferences.get(FuseDoubleKey.BolusShareLambda),
        onsetChannelEnabled = preferences.get(FuseBooleanKey.OnsetChannelEnabled),
        onsetEnvelopeU = preferences.get(FuseDoubleKey.OnsetEnvelopeU),
        primeEnvelopeU = preferences.get(FuseDoubleKey.PrimeEnvelopeU),
        deferredPrimeEnabled = preferences.get(FuseBooleanKey.DeferredPrimeEnabled),
        markerPrimeDescentHorizonMin = preferences.get(FuseDoubleKey.MarkerPrimeDescentHorizonMin),
        deferredPrimeEndMin = preferences.get(FuseIntKey.DeferredPrimeEndMin),
        livenessChannelEnabled = preferences.get(FuseBooleanKey.LivenessChannelEnabled),
        // MEAL/CORRECTION-LESE-MIGRATION (Bauauftrag §7): ungesetzte neue
        // Schluessel folgen dem bisherigen Globalwert - das Update ist
        // dosierneutral; die Grenzen-Klammer zaehlt Ausreisser als "nie
        // gesetzt" (dieselbe Regel wie bei der Nachtschwelle).
        livenessMealPowerMin = preferences.get(FuseIntKey.LivenessMealPowerMin),
        // CENTRAL-only: echte Defaults (Tonis Startsatz) - ein ungesetzter
        // Schluessel liefert den Default, ein gesetzter seinen Wert;
        // validate haelt Rahmen und Relationen fail-closed.
        correctionExposureLimitU = preferences.get(FuseDoubleKey.CorrectionExposureLimitU),
        mealExposureLimitU = preferences.get(FuseDoubleKey.MealExposureLimitU),
        correctionDemandRatioCap = preferences.get(FuseDoubleKey.CorrectionDemandRatioCap),
        mealDemandRatioCap = preferences.get(FuseDoubleKey.MealDemandRatioCap),
        livenessBgMinDayMgdl = preferences.get(FuseDoubleKey.LivenessBgMinDayMgdl),
        // CENTRAL-Startsatz: die Nachtschwelle traegt einen ECHTEN Default
        // (160) - die fruehere Folgt-Tag-Migration ist mit dem Cleanup
        // beendet; ein bewusst gesetzter Wert bleibt unangetastet.
        livenessBgMinNightMgdl = preferences.get(FuseDoubleKey.LivenessBgMinNightMgdl),
        livenessReArmMin = preferences.get(FuseIntKey.LivenessReArmMin),
        livenessBgMinMarkerOnlyMgdl = preferences.get(FuseDoubleKey.LivenessBgMinMarkerOnlyMgdl),
        endZeroWhenReasonGone = preferences.get(FuseBooleanKey.TbrEndZeroWhenReasonGone),
    ).let { mitErwartungskonto(it) }.let { pruefarm?.anwenden(it) ?: it }.also { validate(it) }

    /**
     * DAS KONTO GILT, SOBALD EINE GUELTIGE KURVE EINGETRAGEN IST (Konsolidierung 2.0, Toni: das Konto ist der
     * Mahlzeitenweg). Ein eigener Hauptschalter waere ueberfluessig: ohne gueltige Kurve hat das Konto nichts zu
     * erwarten. Dann bleibt die Konfiguration auf den Standardwerten, gleich was gespeichert ist - kein Konto-Wert
     * beruehrt einen Lauf ohne Kurve, und die Gleichwertigkeitsprobe sieht dieselbe Konfiguration wie vorher. Der
     * alte Schalter [FuseRetiredKey.ExpectationAccountEnabled] bleibt registriert (Sicherungen, Rueckweg 1.x), wird
     * aber nie gelesen.
     */
    private fun mitErwartungskonto(basis: Config): Config {
        // Die wirksame Kurve (Toni): vier Eckwerte vor Expertenzeile.
        val kurve = ExpectationCurveText.wirksam(
            zeile = preferences.get(FuseStringKey.ExpectationCurve),
            f30U = preferences.get(FuseDoubleKey.ExpectationCurveAt30U),
            f60U = preferences.get(FuseDoubleKey.ExpectationCurveAt60U),
            f90U = preferences.get(FuseDoubleKey.ExpectationCurveAt90U),
            f120U = preferences.get(FuseDoubleKey.ExpectationCurveAt120U),
        ).text
        if (app.aaps.fuse.core.controller.ExpectationAccount.Curve.parse(kurve) == null) return basis
        return basis.copy(
            expectationAccountEnabled = true,
            expectationStabilityBgMgdl = preferences.get(FuseDoubleKey.ExpectationStabilityBgMgdl),
            expectationStabilityMin = preferences.get(FuseIntKey.ExpectationStabilityMin),
            expectationStabilityFallMgdlPerMin = preferences.get(FuseDoubleKey.ExpectationStabilityFallMgdlPerMin),
            expectationReleaseThresholdU = preferences.get(FuseDoubleKey.ExpectationReleaseThresholdU),
            expectationHorizonMin = preferences.get(FuseIntKey.ExpectationHorizonMin),
            expectationCurveText = kurve,
            // HCL Stufe 2: die Anrechnung braucht das Konto (Kurve, Beobachtung) - ohne Kurve gibt es sie nicht.
            hclMealsEnabled = preferences.get(FuseBooleanKey.HclMealsEnabled),
        ).let { mitFrueherVersorgung(it) }
    }

    /**
     * DIE FRUEHE VERSORGUNG (E-034 v2) NUR BEI EINGESCHALTETEM HAUPTSCHALTER -
     * dasselbe Muster wie das Konto: aus bleibt die Konfiguration auf den
     * Standardwerten, und GN-A sieht dieselbe Konfiguration wie vorher.
     */
    private fun mitFrueherVersorgung(basis: Config): Config {
        if (!preferences.get(FuseBooleanKey.EarlySupplyEnabled)) return basis
        // Kandidat, Toni 11.11.2026: die Skalierer je Tageszeit. Ein ungueltiger Wert - auch verdrehte Uhrzeiten bei
        // gesetztem Skalierer - macht die fruehe Versorgung ungueltig wie jeder andere Wert dieses Blocks: nie ein stiller
        // Ersatz durch den allgemeinen Skalierer. Ohne gesetzten Skalierer bleibt alles wie vorher.
        val tageszeit = TageszeitSkalierer.lesen(preferences)
        return basis.copy(
            earlySupplyEnabled = true,
            earlySupplySettings = if (tageszeit.fehler != null) null else app.aaps.fuse.core.controller.EarlySupply.Settings.of(
                scaleStable = preferences.get(FuseDoubleKey.EarlySupplyScaleStable),
                scaleAfterLow = preferences.get(FuseDoubleKey.EarlySupplyScaleAfterLow),
                budgetMaxU = preferences.get(FuseDoubleKey.EarlySupplyBudgetMaxU),
                initialShare = preferences.get(FuseDoubleKey.EarlySupplyInitialShare),
                maxPortionU = preferences.get(FuseDoubleKey.EarlySupplyMaxPortionU),
                maxPerPeriodU = preferences.get(FuseDoubleKey.EarlySupplyMaxPerPeriodU),
                periodMin = preferences.get(FuseIntKey.EarlySupplyPeriodMin),
                topUpShare = preferences.get(FuseDoubleKey.EarlySupplyTopUpShare),
            ),
            earlySupplySwitches = app.aaps.fuse.core.controller.EarlySupply.Switches(
                initialLiftsGuard = preferences.get(FuseBooleanKey.EarlySupplyInitialLiftsGuard),
                initialLiftsTail = preferences.get(FuseBooleanKey.EarlySupplyInitialLiftsTail),
                guardWithExpectation = preferences.get(FuseBooleanKey.EarlySupplyGuardWithExpectation),
                tailWithExpectation = preferences.get(FuseBooleanKey.EarlySupplyTailWithExpectation),
            ),
            earlySupplySnackScale = preferences.get(FuseDoubleKey.EarlySupplySnackScale),
            earlySupplyTimeScales = tageszeit.wirksam,
        )
    }

    /**
     * Baut die Predictor-Eingabe. Die beiden Zeitachsen-Gates sind hier
     * strukturell erfuellt, nicht zufaellig: das Array beginnt AM Anker und
     * reicht ueber den Horizont hinaus.
     */
    /** Eingabe UND die beiden Groessen, die nur beim Bau der Arrays anfallen:
     *  das IOB am Haftungshorizont und der konservative ISF des Schwanzfensters.
     *  Sie hier mitzunehmen kostet keinen einzigen zusaetzlichen Aufruf — sie
     *  stehen ohnehin in den Arrays. */
    private class Built(val input: PredictorInput, val iobAtH: Double, val isfTail: Double, val discount: DriveDiscount.Applied)

    /**
     * Der Aufnahmenachweis ([TransportAufnahme]) und die Transportmenge, mit
     * der der Zyklus danach rechnete [U] - fuer Export und Tests.
     *
     * EIN Feld im [Outcome] statt zwei: der Outcome steht an der
     * Parametergrenze der JVM (255 Slots im Konstruktor mit Vorgabewerten).
     * Ein weiteres Einzelfeld brach am 03.10.2026 das Laden der Klasse
     * (ClassFormatError: Too many arguments in method signature).
     */
    data class TransportSicht(val aufnahme: TransportAufnahme.Ergebnis, val modelliertU: Double)

    /**
     * Die IOB-Arrays EINES Zyklus, getrennt vom Bahnbau geholt (03.10.2026):
     * der Aufnahmenachweis braucht sie VOR der Transportmenge, der Bahnbau
     * danach. [cacheMoeglich] je Punkt: der Zeitschluessel lag vor der
     * Wanduhr nach dem Aufruf - dann kann AAPS den Wert aus dem Cache
     * geliefert haben (`calculateFromTreatmentsAndTemps`).
     */
    private class IobArrays(
        val times: LongArray,
        val iob: DoubleArray,
        val activity: DoubleArray,
        val basalIob: DoubleArray,
        val isfValues: DoubleArray,
        val cacheMoeglich: BooleanArray,
    )

    private fun fetchIobArrays(signal: FuseSignalSource.Signal, cfg: Config): IobArrays? {
        val anchor = signal.sourceTs
        val steps = ((cfg.liabilityHorizonMin + IOB_MARGIN_MIN) * 60_000L / IOB_GRID_MS).toInt()
        val times = LongArray(steps + 1)
        val iob = DoubleArray(steps + 1)
        val activity = DoubleArray(steps + 1)
        val basalIob = DoubleArray(steps + 1)
        val isfValues = DoubleArray(steps + 1)
        val cacheMoeglich = BooleanArray(steps + 1)
        for (i in 0..steps) {
            val t = anchor + i * IOB_GRID_MS
            // Das EFFEKTIVE Profil zu diesem Zeitpunkt, nicht das von jetzt:
            // `getBasal(t)`/`getIsf...` rechnen mit Prozentsatz und Timeshift des
            // UEBERGEBENEN Objekts und wechseln nicht selbst, wenn ein Profile
            // Switch im Horizont ablaeuft.
            val slotProfile = lies { profileFunction.getProfile(t) } ?: return null
            val v = lies { iobCobCalculator.calculateFromTreatmentsAndTemps(t, slotProfile) }
            // UNBEKANNT IST NICHT NULL: ein genullter Punkt im Array traegt
            // weder IOB noch Aktivitaet und macht die Bahn optimistischer,
            // ohne dass irgendeine Endlichkeitspruefung anschlaegt. Der Bau
            // schlaegt fehl, der Zyklus bricht benannt ab.
            if (!v.valid) return null
            cacheMoeglich[i] = runCatching { iobCobCalculator.ads.roundUpTime(t) < System.currentTimeMillis() }.getOrDefault(true)
            times[i] = v.time
            iob[i] = v.iob
            activity[i] = v.activity
            basalIob[i] = v.basaliob
            isfValues[i] = slotProfile.getIsfMgdlTimeFromMidnight(MidnightTime.secondsFromMidnight(t, SystemTimeZone.current()))
        }
        return IobArrays(times, iob, activity, basalIob, isfValues, cacheMoeglich)
    }

    private fun buildPredictorInput(
        signal: FuseSignalSource.Signal,
        profile: Profile,
        /** Die Insulindefinition DIESES Zyklus (Vertrag 3) - dieselbe wie im Einheitskern. */
        iCfg: ICfg,
        cfg: Config,
        band: PairSlopeBand.Estimate,
        bolusActivityUPerMin: Double,
        onsetDriveMgdlPerMin: Double?,
        reboundWindow: Boolean,
        mealMarkerActive: Boolean,
        /**
         * ERKLAERTE ABSORPTION (Toni 09.08.): erwarteter Anstieg aus der
         * Freigabe-Huelle [mg/dl/min], 0 wenn kein Kredit gilt.
         *
         * HIER wirkt sie nur auf der Mittelbahn - das bleibt so. Seit dem
         * 11.08. baut der Aufrufer daraus ZUSAETZLICH die bedingten Bahnen
         * (Haupt UND Bremse) fuer den Schwanz-Guard; die gehen NICHT ueber
         * diesen Parameter, sondern ueber eine eigene Kopie des Eingangs.
         * Der alte Kommentar "wirkt NUR auf der Mittelbahn" las sich sonst
         * wie eine Zusicherung ueber das Gesamtsystem.
         */
        declaredDriveMgdlPerMin: Double = 0.0,
        /** C3/C3-01: publizierte, im IOB noch nicht sichtbare Mengen als
         *  synthetische Dosen - EINE JE OFFENEM POSTEN, mit eigenem Anker.
         *  Leer = nichts unterwegs (oder kein Einheitskern). */
        pending: List<PendingInsulinEffect> = emptyList(),
        /** Die vorab geholten Arrays (s. [fetchIobArrays]). */
        arrays: IobArrays,
    ): Built? {
        val liabilityHorizonMin = cfg.liabilityHorizonMin
        val anchor = signal.sourceTs
        val times = arrays.times
        val iob = arrays.iob
        val activity = arrays.activity
        val basalIob = arrays.basalIob
        val isfValues = arrays.isfValues
        val steps = times.size - 1

        // Die Slots laufen ueber `times`, nicht ueber die angeforderten
        // Zeitpunkte: `calculateFromTreatmentsAndTemps` rundet intern auf die
        // volle Minute AUF und liefert damit ein leicht verschobenes `time`.
        // Zwei verschiedene Zeitachsen im selben Snapshot waeren der Anfang
        // eines Off-by-one, den niemand mehr findet.
        val isfSlots = CycleAssembly.compressIsfSlots(times, isfValues, times.last() + IOB_GRID_MS)

        // Schwanzgroessen aus DENSELBEN Arrays - kein zusaetzlicher Aufruf.
        // Der Index des Haftungshorizonts im 5-min-Raster; ab dort beginnt das
        // Schwanzfenster.
        val hIndex = (liabilityHorizonMin * 60_000L / IOB_GRID_MS).toInt().coerceIn(0, steps)
        // C4-01 (P0, Codex Fix-Pass-5-Closure): die Schwanz-HAFTUNG ist die
        // UNVERMEIDBARE Wirkung am Horizont - und die haengt am Bolusanteil,
        // nicht am Netto. Zurueckgehaltenes Basal ist eine Referenzbuchung:
        // es kann die Wirkung eines bereits abgegebenen Bolus nicht
        // rueckgaengig machen. Beispiel: Bolus +0,40, Basal -0,30, netto
        // +0,10 - die Formel zaehlte 0,10 als Haftung und gab 0,30 U
        // Spielraum frei, die es physisch nicht gibt (bei ISF 90 bis zu
        // 27 mg/dl unberuecksichtigt). Dieselbe max(net, bolus)-Regel, die
        // fuer die aktuellen Mengenkappen schon gilt (Tonis IOB-Referenz).
        val iobAtH = maxOf(iob[hIndex], iob[hIndex] - basalIob[hIndex])
        // MAXIMUM der beruehrten ISF-Bloecke: ein hoeherer ISF macht das
        // Schwanzbudget KLEINER, ist also die konservative Wahl.
        var isfTail = isfValues[hIndex]
        for (i in hIndex..steps) if (isfValues[i] > isfTail) isfTail = isfValues[i]

        val trajectory = ActualTrajectoryFactory.of(
            lineage = InsulinLineage.ActualTreatment(
                sourceDeviceIdHash = "local",
                treatmentSnapshotHash = "aaps-iobcobcalculator",
                modelHash = insulinId(iCfg),
            ),
            points = CycleAssembly.iobPoints(times, iob, activity, basalIob),
            arrayAsOfTs = anchor,
            model = insulinModel(iCfg),
            iobCalculationHash = "calculateFromTreatmentsAndTemps",
        )

        val discount = DriveDiscount.apply(
            meanMgdlPerMin = band.mean,
            bandLowerMgdlPerMin = band.lower,
            bolusActivityUPerMin = bolusActivityUPerMin,
            isfMgdlPerU = signal.isfAtAnchor,
            // ZURUECKGENOMMEN 09.08. (Codex Re-Review 603a15a, P0 Nr. 4).
            // Ich hatte hier ein eigenes Mahlzeiten-Lambda verdrahtet mit der
            // Begruendung, der Abschlag sei eine MODELLANNAHME und der Marker
            // korrigiere sie. Das war falsch: der Abschlag wirkt
            // ausschliesslich auf die UNTERE Bahn, und die hat genau einen
            // Verbraucher - den Hypo-Guard (s. KDoc unten). Es gibt also gar
            // keinen Bedarfsanteil, den ein Mahlzeiten-Lambda korrigieren
            // koennte; seine gesamte Wirkung waere das Anheben der
            // PRIOR-FREIEN Sicherheitsbahn per Knopfdruck. Genau das verbietet
            // H2 ("a marker may create demand evidence, not protection").
            //
            // Der gemessene Anlass (der Guard sperrte eine angesagte Mahlzeit
            // knapp) bleibt gueltig - aber seine Ursache ist
            // die COB-BLINDHEIT, nicht der Abschlag. Der Abschlag rechnet
            // korrekt: er kreditiert nur die Basal-Aktivitaet und laesst die
            // Bolus-Wirkung als real stehen. Das ist fuer einen Regler ohne
            // Kohlenhydrat-Wissen der ehrliche schlechteste Fall.
            lambda = cfg.bolusShareLambda,
        )

        return Built(
            iobAtH = iobAtH,
            isfTail = isfTail,
            discount = discount,
            input = PredictorInput(
            predictionAnchorTs = anchor,
            bgAtAnchor = signal.q1,
            // ALPHA 1: `lower = mean` heisst, die Guardbahn ist im Moment
            // identisch mit der Mittelbahn — der Sicherheitsabstand FEHLT also,
            // statt heimlich erfunden zu werden. Das ist eine offene
            // Entscheidung und steht unter diesem Namen im Export.
            // Die Untergrenze hat GENAU EINEN Verbraucher: den Hypo-Guard
            // (TrajectoryCore -> minLowerBg -> FuseController). Die DOSIS haengt
            // weiter an der Mittelbahn. Deshalb ist "pessimistisch" hier die
            // untere Kante der Steigungsverteilung, und eine obere Kante wird
            // gar nicht erst gebildet — sie haette null Verbraucher und waere
            // damit ein stiller Sammler.
            //
            // confidence bleibt null: NICHT KALIBRIERT. Was stattdessen
            // mitgefuehrt wird, ist das Gemessene (Spreizung, Paaranzahl) —
            // s. Outcome und RT.reason.
            // Onset-Kanal hebt NUR die Mittelbahn. Die untere Bahn bleibt die
            // abgeschlagene Band-Untergrenze - Guard und Schwanz rechnen also
            // weiter gegen die UNGEHOBENE, konservative Bahn.
            drive = DriveEstimate(
                // MITTELBAHN: gemessener Antrieb, Onset-Kanal ODER erklaerte
                // Absorption - was am groessten ist. MAX statt Summe: sobald
                // die Messung die Ankuendigung ueberholt, zaehlt nur noch die
                // Messung, und zwei Erklaerungen desselben Anstiegs koennen
                // sich nie addieren.
                maxOf(onsetDriveMgdlPerMin?.let { maxOf(band.mean, it) } ?: band.mean, declaredDriveMgdlPerMin),
                // MARKER-PRIOR: deklarierter Carb-Kredit NUR in der unteren
                // Bahn, gekappt an der Mittelbahn - s. MarkerScope-Doku.
                if (mealMarkerActive)
                    minOf(band.mean, discount.lowerAfterMgdlPerMin + MarkerScope.MARKER_PRIOR_MGDL_PER_MIN)
                else discount.lowerAfterMgdlPerMin,
                null,
                DriveDiscount.methodId(PairSlopeBand.methodId(cfg.driveLowerQuantilePct, cfg.theilSenWindowMin), discount.lambda) +
                    if (onsetDriveMgdlPerMin != null && onsetDriveMgdlPerMin > band.mean) "+ONSET" else "",
                // C2 (Codex H2): DERSELBE untere Antrieb ohne den Prior. Aus ihm
                // rechnet TrajectoryCore die prior-freie Zwillingsbahn, gegen die
                // ALLE Sicherheitszertifikate laufen. Der Prior bleibt in der
                // angezeigten unteren Bahn sichtbar, lizenziert aber keine Dosis
                // mehr.
                discount.lowerAfterMgdlPerMin,
            ),
            // Rebound v2: Erholungssteigungen sterben in ~15 min - im Fenster
            // wird tau hart gekuerzt, sonst schreibt tau 60 sie eine Stunde
            // fort (Treiber der Vorfaelle #5/#6).
            decay = DriveDecayModel.ExponentialDecay(
                if (reboundWindow) minOf(cfg.driveTauMin, FuseController.REBOUND_TAU_MIN).toDouble()
                else cfg.driveTauMin.toDouble()
            ),
            // C10 (Codex H5): die Kuerzung gilt NUR fuer positive Antriebs-
            // anteile. Ein negativer Antrieb (Bahn faellt) behaelt das lange tau
            // - sonst wuerde der schnellere Zerfall den negativen Beitrag
            // verkleinern und die untere Bahn ANHEBEN, also den Hypo-Schutz
            // ausgerechnet nach einem Tief schwaechen. Ausserhalb des
            // Rebound-Fensters sind beide Modelle identisch, deshalb null.
            decayNegativeDrive =
                if (reboundWindow) DriveDecayModel.ExponentialDecay(cfg.driveTauMin.toDouble()) else null,
            trajectory = trajectory,
            isfSlots = isfSlots,
            horizonMin = liabilityHorizonMin,
            // C3: die Transportmenge wirkt auf ALLE DREI Bahnen (mean, lower,
            // prior-frei). Senken ist in beide Richtungen konservativ: der Guard
            // sperrt eher UND der Bedarf auf der Mittelbahn sinkt.
            pending = pending,
            ),
        )
    }
}

/**
 * EIN modellierter Transportposten dieses Zyklus (C3-01, Codex
 * Fix-Pass-5-Closure G.1/G.2).
 *
 * Er traegt seine EIGENE Menge und BEIDE Enden seiner plausiblen Lieferspanne.
 * Das ist kein Luxus, sondern der Kern des Fixes:
 *
 *  - [earliestTs] geht in die BAHN. Frueh ist dort pessimistisch: mehr Wirkung
 *    faellt ins Bewertungsfenster, die Bahn laeuft tiefer, der Guard sperrt
 *    eher UND der Bedarf auf der Mittelbahn sinkt.
 *  - [latestTs] geht in die RESTHAFTUNG am Horizont. Dort ist SPAET
 *    pessimistisch: je spaeter geliefert, desto weniger Wirkung ist bis H
 *    verbraucht, desto mehr haftet danach.
 *
 * Ein einziger Anker kann nicht beides sein - genau das war der Fehler aus
 * Abschnitt G.1 ("aelter ist hier nicht pauschal konservativ"). Zwei Enden
 * derselben Spanne, jedes dort eingesetzt, wo es sperrt, ergeben eine
 * punktweise Worst-Case-Huelle, die in KEINER Richtung eine Dosis vergroessern
 * kann.
 */
internal data class TransportDose(
    val proposalId: String,
    val amountU: Double,
    /** Fruehester plausibler Lieferzeitpunkt - Anker der Bahn. */
    val earliestTs: Long,
    /** Spaetester plausibler Lieferzeitpunkt - Anker der Resthaftung. */
    val latestTs: Long,
)

/**
 * Die synthetische Dosis EINES Transportpostens (C3) - DERSELBE Einheitskern
 * wie in der Kandidatensuche, nur auf einen anderen Lieferzeitpunkt verschoben.
 *
 * WARUM VERSCHIEBEN STATT NEU SAMPELN: die Stuetzstellen des Kerns sind Offsets
 * AB DER LIEFERUNG - eine Verschiebung ist damit reine Zeitrechnung an der
 * Abfragestelle. Ein zweiter Bau kostete ~540 Modellabfragen je Zyklus und
 * koennte, bei einem Profilwechsel dazwischen, ein anderes Modell liefern.
 *
 * Die Nullregel vor der Lieferung kommt aus dem Kern selbst
 * ([UnitInsulinKernel.activityAt] ist vor `deliveryTs` exakt 0) und wird hier
 * nicht nachgebaut.
 */
internal class KernelPendingInsulin(
    private val kernel: UnitInsulinKernel,
    override val amountU: Double,
    override val deliveryTs: Long,
) : PendingInsulinEffect {

    /** Anfrage-Zeitpunkt in die Zeitachse des Kerns umgerechnet. */
    private fun shifted(tsMs: Long): Long = tsMs - deliveryTs + kernel.deliveryTs

    override fun covers(tsMs: Long): Boolean = kernel.covers(shifted(tsMs))
    override fun activityAt(tsMs: Long): Double = kernel.activityAt(shifted(tsMs), amountU)
    override fun iobAt(tsMs: Long): Double = kernel.iobAt(shifted(tsMs), amountU)
}

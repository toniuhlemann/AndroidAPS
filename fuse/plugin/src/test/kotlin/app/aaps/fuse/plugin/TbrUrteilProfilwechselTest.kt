package app.aaps.fuse.plugin

import app.aaps.core.data.model.PS
import app.aaps.core.data.model.data.Block
import app.aaps.core.data.time.SystemTimeZone
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.utils.MidnightTime
import app.aaps.core.objects.profile.ProfileSealed
import app.aaps.fuse.core.controller.FuseController
import app.aaps.fuse.plugin.ledger.FuseLedgerAdapter
import app.aaps.shared.tests.TestBaseWithProfile
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mock
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever

/**
 * F01, review of the third version (`F01V3Probe`: `temporary_profile_end_missing`): the runner asked the RUNNING
 * profile for the basal of every later minute. That profile does not know that a temporary profile switch ends. A
 * request between the two basal rates looked like a lowering and left the publication gate on a failed persist,
 * although it lies above the basal after the end.
 *
 * Checked here at the runner (`FuseCycleRunner.tbrAktuation`), with the profile types of AAPS: the stored profile
 * switches come from the persistence layer as AAPS stores them (`PS` with percentage and duration), the running
 * profile is the one AAPS makes when it sets a switch in the pump (`EPS` with the link to its switch). Made-up
 * values: basal 0.8 U/h, raised temporary profile 200 percent (1.6 U/h), pump step 0.05 U/h.
 */
class TbrUrteilProfilwechselTest : TestBaseWithProfile() {

    @Mock lateinit var persistenceLayer: PersistenceLayer
    @Mock lateinit var commandQueue: CommandQueue

    private lateinit var runner: FuseCycleRunner

    private val t0 = 1_700_000_000_000L / 60_000L * 60_000L
    private val minute = 60_000L

    @BeforeEach
    fun setup() {
        runner = FuseCycleRunner(
            iobCobCalculator, profileFunction, activePlugin, constraintsChecker, commandQueue,
            preferences, persistenceLayer, processedTbrEbData, dateUtil, FuseLedgerAdapter(), "test-epoch", { 0L },
        )
    }

    private fun basal(uPerH: Double) = listOf(Block(24 * 60 * minute, uPerH))

    /** The running profile with a basal of [uPerH], made from the stored switch [ausWechsel] (`null` = no link). */
    private fun laufend(uPerH: Double, ausWechsel: Long?): Profile =
        ProfileSealed.EPS(effectiveProfileSwitch.copy(basalBlocks = basal(uPerH), originalPsId = ausWechsel), activePlugin)

    /**
     * A stored profile switch: it begins [abMin] minutes from now (negative = before now), runs [dauerMin] minutes
     * (0 = until the next one) and gives [prozent] percent of [uPerH].
     */
    private fun wechsel(id: Long, abMin: Int, dauerMin: Int, uPerH: Double, prozent: Int = 100): PS =
        profileSwitch.copy(
            id = id, timestamp = t0 + abMin * minute, duration = dauerMin * minute, percentage = prozent, basalBlocks = basal(uPerH),
        )

    /** What the persistence layer answers: the switch in force at a time, and the switches that begin later. */
    private fun gespeichert(spaeter: List<PS> = emptyList(), inKraft: (Long) -> PS?) = runBlocking<Unit> {
        whenever(persistenceLayer.getProfileSwitchActiveAt(any())).thenAnswer { inv -> inKraft(inv.getArgument(0)) }
        whenever(persistenceLayer.getProfileSwitchesFromTime(any(), any())).thenAnswer { inv ->
            spaeter.filter { it.timestamp >= inv.getArgument<Long>(0) }
        }
    }

    /** The judgement of the runner for one request; nothing runs at the pump, and the pump reports the basal of [profil]. */
    private fun mehrInsulin(rate: Double, dauer: Int, profil: Profile): Boolean? =
        runner.tbrAktuation(FuseController.TbrRequest(rate, dauer), t0, profil, null, 0.05, profil.getBasal(t0)).raisesDelivery

    /** The lasting profile under the temporary one: 0.8 U/h. `lazy`: the test base builds its profile switch before each test. */
    private val dauerhaft by lazy { wechsel(id = 3, abMin = -24 * 60, dauerMin = 0, uPerH = 0.8) }

    /** The raised temporary profile: 200 percent of 0.8 U/h, begun 55 minutes ago; it ends [endetInMin] minutes from now. */
    private fun befristet(endetInMin: Int) = wechsel(id = 7, abMin = -55, dauerMin = 55 + endetInMin, uPerH = 0.8, prozent = 200)

    @Test
    fun `the probe of the review - a temporary profile ends in 5 minutes and the request lies between the two basal rates`() {
        val temp = befristet(endetInMin = 5)
        val profil = laufend(1.6, ausWechsel = 7)
        gespeichert { ts -> if (ts < t0 + 5 * minute) temp else dauerhaft }
        assertEquals(1.6, ProfileSealed.PS(temp, activePlugin).getBasal(t0), 1e-12) { "test setup: 200 percent of 0.8 U/h" }
        assertEquals(true, mehrInsulin(1.2, 30, profil)) { "0.600 U instead of 0.467 U in the half hour" }
        // what is never above the basal of any minute still goes out
        assertEquals(false, mehrInsulin(0.8, 30, profil))
        assertEquals(false, mehrInsulin(0.4, 30, profil))
        assertEquals(false, mehrInsulin(0.0, 30, profil))
    }

    @Test
    fun `without a stored switch, or with an end after the compared time, the profile of now counts`() {
        val profil = laufend(1.6, ausWechsel = 7)
        // nothing stored - no switch in force now and none for later: as before
        gespeichert { null }
        assertEquals(false, mehrInsulin(1.2, 30, profil))
        // the temporary profile ends in 40 minutes - after the 30 minutes of the request
        val temp = befristet(endetInMin = 40)
        gespeichert { ts -> if (ts < t0 + 40 * minute) temp else dauerhaft }
        assertEquals(false, mehrInsulin(1.2, 30, profil))
        assertEquals(true, mehrInsulin(2.0, 30, profil)) { "above the basal of now" }
    }

    @Test
    fun `the other profile counts from the minute of its moment - a late end weighs less`() {
        val profil = laufend(1.6, ausWechsel = 7)
        // 1.2 U/h: 0.4 U/h below the old basal until the end, 0.4 U/h above the new one after it
        val temp20 = befristet(endetInMin = 20)
        gespeichert { ts -> if (ts < t0 + 20 * minute) temp20 else dauerhaft }
        assertEquals(false, mehrInsulin(1.2, 30, profil)) { "20 minutes below, 10 above" }
        val temp14 = befristet(endetInMin = 14)
        gespeichert { ts -> if (ts < t0 + 14 * minute) temp14 else dauerhaft }
        assertEquals(true, mehrInsulin(1.2, 30, profil)) { "14 minutes below, 16 above" }
        // an end in the middle of a minute counts for the whole minute
        val mitten = befristet(endetInMin = 15).let { it.copy(duration = it.duration - 30_000L) }
        gespeichert { ts -> if (ts < mitten.timestamp + mitten.duration) mitten else dauerhaft }
        assertEquals(true, mehrInsulin(1.2, 30, profil)) { "the end 14.5 minutes from now counts from minute 14 on" }
    }

    @Test
    fun `a switch the pump has not taken over yet counts from now`() {
        // the temporary profile ended 2 minutes ago; AAPS has not set the old profile in the pump yet
        val profil = laufend(1.6, ausWechsel = 7)
        gespeichert { dauerhaft }
        assertEquals(true, mehrInsulin(1.2, 30, profil))
        assertEquals(false, mehrInsulin(0.8, 30, profil))
    }

    @Test
    fun `the switch the running profile was made from is no other profile - also when the pump rounded its basal`() {
        // the running profile holds what the pump really gives (0.80 U/h); its switch asked for 0.70 U/h
        val profil = laufend(0.80, ausWechsel = 3)
        gespeichert { wechsel(id = 3, abMin = -24 * 60, dauerMin = 0, uPerH = 0.70) }
        assertEquals(false, mehrInsulin(0.78, 30, profil)) { "0.78 U/h lies below what the pump runs" }
        // without the link the values decide - then it is another profile, and 0.78 U/h lies above its 0.70 U/h
        assertEquals(true, mehrInsulin(0.78, 30, laufend(0.80, ausWechsel = null)))
    }

    @Test
    fun `a later switch that begins in the compared time counts from its start`() {
        val jetzt = wechsel(id = 3, abMin = -24 * 60, dauerMin = 0, uPerH = 1.6)
        val spaeter = wechsel(id = 9, abMin = 10, dauerMin = 0, uPerH = 0.8)
        val profil = laufend(1.6, ausWechsel = 3)
        gespeichert(spaeter = listOf(spaeter)) { ts -> if (ts < spaeter.timestamp) jetzt else spaeter }
        assertEquals(true, mehrInsulin(1.2, 30, profil)) { "10 minutes 0.4 U/h below, 20 minutes 0.4 U/h above" }
        assertEquals(false, mehrInsulin(0.8, 30, profil))
        // it begins after the compared time
        val zuSpaet = wechsel(id = 9, abMin = 35, dauerMin = 0, uPerH = 0.8)
        gespeichert(spaeter = listOf(zuSpaet)) { ts -> if (ts < zuSpaet.timestamp) jetzt else zuSpaet }
        assertEquals(false, mehrInsulin(1.2, 30, profil))
    }

    /**
     * Final review of the package (`PackageProfileEdgeProbe`): no profile switch is in force now, but one is stored for
     * later. "None in force now" is not "none stored for later". Before, the runner stopped reading at this point, and
     * the later switch did not count.
     */
    @Test
    fun `the probe of the final review - no switch in force now but one stored for later`() {
        // the running profile and the pump give 1.6 U/h; a stored switch to 0.8 U/h begins in 5 minutes
        val profil = laufend(1.6, ausWechsel = 7)
        val spaeter = wechsel(id = 9, abMin = 5, dauerMin = 0, uPerH = 0.8)
        gespeichert(spaeter = listOf(spaeter)) { ts -> if (ts < spaeter.timestamp) null else spaeter }
        assertEquals(true, mehrInsulin(1.2, 30, profil)) { "5 minutes 0.4 U/h below, 25 minutes 0.4 U/h above" }
        // what is never above the basal of any minute still goes out
        assertEquals(false, mehrInsulin(0.8, 30, profil))
        assertEquals(false, mehrInsulin(0.4, 30, profil))
        assertEquals(false, mehrInsulin(0.0, 30, profil))
        // a temporary one that begins later counts the same way - nothing is in force before it or after it
        val befristetSpaeter = wechsel(id = 9, abMin = 5, dauerMin = 60, uPerH = 0.8)
        gespeichert(spaeter = listOf(befristetSpaeter)) { ts ->
            if (ts >= befristetSpaeter.timestamp && ts < befristetSpaeter.timestamp + befristetSpaeter.duration) befristetSpaeter else null
        }
        assertEquals(true, mehrInsulin(1.2, 30, profil))
        assertEquals(false, mehrInsulin(0.8, 30, profil))
        // the later switch begins after the compared time: the profile of now counts
        val zuSpaet = wechsel(id = 9, abMin = 35, dauerMin = 0, uPerH = 0.8)
        gespeichert(spaeter = listOf(zuSpaet)) { ts -> if (ts < zuSpaet.timestamp) null else zuSpaet }
        assertEquals(false, mehrInsulin(1.2, 30, profil))
        // neither a switch in force now nor one stored for later: the profile of now counts, as before
        gespeichert { null }
        assertEquals(false, mehrInsulin(1.2, 30, profil))
        assertEquals(true, mehrInsulin(2.0, 30, profil)) { "above the basal of now" }
    }

    @Test
    fun `temporary switches inside each other - every end in the compared time is followed`() {
        // the running one (1.6 U/h) ends in 5 minutes; under it an older temporary one (1.2 U/h) ends in 10 minutes;
        // under that the lasting profile gives 0.4 U/h
        val oben = befristet(endetInMin = 5)
        val darunter = wechsel(id = 6, abMin = -90, dauerMin = 100, uPerH = 1.2)
        val unten = wechsel(id = 3, abMin = -24 * 60, dauerMin = 0, uPerH = 0.4)
        val profil = laufend(1.6, ausWechsel = 7)
        gespeichert { ts ->
            when {
                ts < t0 + 5 * minute  -> oben
                ts < t0 + 10 * minute -> darunter
                else                  -> unten
            }
        }
        assertEquals(true, mehrInsulin(1.0, 30, profil)) { "1.0 U/h lies above the 0.4 U/h of the last 20 minutes" }
        assertEquals(false, mehrInsulin(0.4, 30, profil))
    }

    @Test
    fun `stored switches that cannot be read cannot be decided - more insulin stays more insulin`() {
        val profil = laufend(1.6, ausWechsel = 7)
        runBlocking<Unit> {
            whenever(persistenceLayer.getProfileSwitchActiveAt(any())).thenAnswer { error("database not readable") }
        }
        assertNull(mehrInsulin(1.2, 30, profil))
        assertNull(mehrInsulin(0.0, 30, profil)) { "the gate lets a zero TBR with a duration out on `null`" }
        assertEquals(true, mehrInsulin(2.0, 30, profil)) { "above the basal of now" }
    }

    @Test
    fun `later switches that cannot be read cannot be decided - with and without a switch in force now`() {
        val profil = laufend(1.6, ausWechsel = 7)
        // no switch in force now: the later ones are read all the same, and that reading fails
        runBlocking<Unit> {
            whenever(persistenceLayer.getProfileSwitchActiveAt(any())).thenReturn(null)
            whenever(persistenceLayer.getProfileSwitchesFromTime(any(), any())).thenAnswer { error("database not readable") }
        }
        assertNull(mehrInsulin(1.2, 30, profil))
        assertNull(mehrInsulin(0.0, 30, profil))
        assertEquals(true, mehrInsulin(2.0, 30, profil)) { "above the basal of now" }
        // the switch the running profile was made from is in force now: the same
        val temp = befristet(endetInMin = 40)
        runBlocking<Unit> { whenever(persistenceLayer.getProfileSwitchActiveAt(any())).thenReturn(temp) }
        assertNull(mehrInsulin(1.2, 30, profil))
        assertEquals(true, mehrInsulin(2.0, 30, profil)) { "above the basal of now" }
    }

    /**
     * Review of the fourth version (`F01V4Probe`: `driver_cancels_at_profile_change`), at the runner with the profile
     * types of AAPS: the running profile gives 0.8 U/h for 10 more minutes and 1.6 U/h after that, and a stored profile
     * switch with 3.2 U/h begins in 10 minutes. The Medtrum driver cancels a running TBR when it sets that profile in
     * the pump (`MedtrumService.updateBasalsInPump`). 1.2 U/h for 30 minutes has given 0.067 U more by then, although
     * it gives less over the whole half hour - with every basal. Before, only the whole time counted.
     */
    @Test
    fun `the counter-probe of the review of the fourth version - above the basal of now before a switch that ends the TBR`() {
        // noon of the day of t0: the basal step 10 minutes later then lies far from midnight in every time zone
        val mittag = t0 - MidnightTime.millisFromMidnight(t0, SystemTimeZone.current()) + 12 * 60 * minute
        val stufe = listOf(Block((12 * 60 + 10) * minute, 0.8), Block((12 * 60 - 10) * minute, 1.6))
        val profil: Profile = ProfileSealed.EPS(effectiveProfileSwitch.copy(basalBlocks = stufe, originalPsId = 3), activePlugin)
        assertEquals(0.8, profil.getBasal(mittag), 1e-12) { "test setup: the basal of now" }
        assertEquals(0.8, profil.getBasal(mittag + 9 * minute), 1e-12) { "test setup: the last minute before the step" }
        assertEquals(1.6, profil.getBasal(mittag + 10 * minute), 1e-12) { "test setup: the first minute after the step" }
        val jetzt = wechsel(id = 3, abMin = -24 * 60, dauerMin = 0, uPerH = 0.8)
        val spaeter = wechsel(id = 9, abMin = 0, dauerMin = 0, uPerH = 3.2).copy(timestamp = mittag + 10 * minute)
        fun mehr(rate: Double): Boolean? =
            runner.tbrAktuation(FuseController.TbrRequest(rate, 30), mittag, profil, null, 0.05, profil.getBasal(mittag)).raisesDelivery
        gespeichert(spaeter = listOf(spaeter)) { ts -> if (ts < spaeter.timestamp) jetzt else spaeter }
        assertEquals(true, mehr(1.2)) { "0.4 U/h above the basal for the 10 minutes until the driver cancels the TBR" }
        // what is never above the basal of a minute still goes out
        assertEquals(false, mehr(0.8))
        assertEquals(false, mehr(0.4))
        assertEquals(false, mehr(0.0))
        // the rule does not need the stored switch: nothing stored at all, and the same judgement
        gespeichert { null }
        assertEquals(true, mehr(1.2))
        assertEquals(false, mehr(0.8))
        // without the step in the basal the request is judged as before: above the basal of now
        assertEquals(true, mehrInsulin(1.2, 30, laufend(0.8, ausWechsel = 3)))
        assertEquals(false, mehrInsulin(1.2, 30, laufend(1.6, ausWechsel = 3))) { "a lowering when the basal is 1.6 U/h already" }
    }
}

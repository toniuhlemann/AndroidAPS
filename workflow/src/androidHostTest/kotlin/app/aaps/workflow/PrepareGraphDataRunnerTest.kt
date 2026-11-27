package app.aaps.workflow

import app.aaps.core.data.model.CA
import app.aaps.core.data.model.GV
import app.aaps.core.data.time.T
import app.aaps.core.interfaces.aps.AutosensData
import app.aaps.core.interfaces.aps.AutosensDataStore
import app.aaps.core.interfaces.aps.IobTotal
import app.aaps.core.interfaces.aps.Sensitivity
import app.aaps.core.interfaces.concurrent.AapsLock
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.iob.IobCobCalculator
import app.aaps.core.interfaces.overview.OverviewData
import app.aaps.core.interfaces.overview.graph.ActivityGraphData
import app.aaps.core.interfaces.overview.graph.BgDataPoint
import app.aaps.core.interfaces.overview.graph.OverviewDataCache
import app.aaps.core.interfaces.overview.graph.TimeRange
import app.aaps.core.interfaces.profiling.Profiler
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventBucketedDataCreated
import app.aaps.core.interfaces.workflow.CalculationSignalsEmitter
import app.aaps.core.interfaces.workflow.CalculationWorkflow.ProgressData
import app.aaps.core.objects.workflow.WorkOutcome
import app.aaps.shared.tests.TestBaseWithProfile
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mock
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import kotlin.test.assertIs

class PrepareGraphDataRunnerTest : TestBaseWithProfile() {

    @Mock lateinit var workflowChainData: WorkflowChainData
    @Mock lateinit var persistenceLayer: PersistenceLayer
    @Mock lateinit var profiler: Profiler
    @Mock lateinit var mockedRxBus: RxBus
    @Mock lateinit var sensitivity: Sensitivity
    @Mock lateinit var dataAds: AutosensDataStore
    @Mock lateinit var dataIobCob: IobCobCalculator
    @Mock lateinit var cache: OverviewDataCache
    @Mock lateinit var overviewData: OverviewData
    @Mock lateinit var signals: CalculationSignalsEmitter

    private val autosensDataProvider = { mock<AutosensData>() }

    private fun runner() =
        PrepareGraphDataRunner(
            aapsLogger, workflowChainData, dateUtil, mockedRxBus, persistenceLayer,
            activePlugin, profileFunction, profileUtil, preferences, config, profiler, decimalFormatter,
            fabricPrivacy, TestScope(), autosensDataProvider
        )

    // The runner asks this between phases; nothing in these tests stops a run part way.
    private suspend fun run() = runner().run(job = "main", generation = 1L, isStopped = { false })

    private fun buildData(bgDataReload: Boolean, emitFinalProgress: Boolean, graphsAfterLoop: Boolean = false) =
        PrepareGraphData(
            iobCobCalculator = dataIobCob,
            overviewData = overviewData,
            cache = cache,
            signals = signals,
            reason = "test",
            end = 0L,
            bgDataReload = bgDataReload,
            limitDataToOldestAvailable = false,
            triggeredByNewBG = false,
            emitFinalProgress = emitFinalProgress,
            graphsAfterLoop = graphsAfterLoop
        )

    @BeforeEach
    fun setup() {
        whenever(dataIobCob.ads).thenReturn(dataAds)
        whenever(dataAds.clone()).thenReturn(dataAds)
        whenever(dataAds.dataLock).thenReturn(AapsLock())
        whenever(dataAds.getBucketedDataTableCopy()).thenReturn(null)
        // Mockito returns empty (not null) for collection getters; force null so smooth/oref short-circuit.
        whenever(dataAds.bucketedData).thenReturn(null)
        whenever(cache.timeRangeFlow).thenReturn(MutableStateFlow(null))
        whenever(activePlugin.activeSensitivity).thenReturn(sensitivity)
        whenever(sensitivity.isOref1).thenReturn(false)
    }

    private suspend fun stubSuspendCalls() {
        // Profile invalid → the oref autosens loop short-circuits; that algorithm has its own tests.
        whenever(profileFunction.isProfileValid(any())).thenReturn(false)
        whenever(profileFunction.getProfile(any())).thenReturn(null)
        whenever(dataAds.getLastAutosensData(any(), any(), any())).thenReturn(null)
        whenever(persistenceLayer.getBgReadingsDataFromTimeToTime(any(), any(), any())).thenReturn(emptyList())
        whenever(persistenceLayer.getVariableSensitivities(any(), any())).thenReturn(emptyList())
        whenever(persistenceLayer.getTemporaryTargetActiveAt(any())).thenReturn(null)
        whenever(dataIobCob.calculateIobArrayForSMB(any(), any(), any(), any())).thenReturn(emptyArray())
        whenever(dataIobCob.iobArrayToString(any())).thenReturn("")
    }

    private fun carbsAt(vararg timestamps: Long) = timestamps.map { CA(timestamp = it, amount = 10.0, duration = 0) }

    @Test
    fun `a bucket takes the carbs of its own five minutes`() {
        val bgTime = T.mins(60).msecs()
        val all = carbsAt(
            bgTime - T.mins(5).msecs(),          // the previous bucket's boundary - not this one
            bgTime - T.mins(5).msecs() + 1,      // first millisecond of this bucket
            bgTime - T.mins(2).msecs(),          // plainly inside
            bgTime,                              // this bucket's own boundary
            bgTime + 1                           // already the next bucket
        )

        val picked = runner().carbsForBucket(all, bgTime).map { it.timestamp }

        assertThat(picked).containsExactly(
            bgTime - T.mins(5).msecs() + 1,
            bgTime - T.mins(2).msecs(),
            bgTime
        ).inOrder()
    }

    @Test
    fun `neighbouring buckets never both count the same carb`() {
        // The #4596 property, and the reason for the +1. Walk a carb across a whole bucket, one second at
        // a time, and no position may be claimed by both buckets - nor, on the shared boundary, by the
        // wrong one.
        val bgTime = T.mins(60).msecs()
        val previous = bgTime - T.mins(5).msecs()
        for (offset in 0..300) {
            val carb = carbsAt(previous + offset * 1000L)
            val inPrevious = runner().carbsForBucket(carb, previous).size
            val inCurrent = runner().carbsForBucket(carb, bgTime).size
            assertThat(inPrevious + inCurrent).isEqualTo(1)
        }
    }

    @Test
    fun `an empty span yields nothing`() {
        assertThat(runner().carbsForBucket(emptyList(), T.mins(60).msecs())).isEmpty()
    }

    @Test
    fun `missing or stale chain data returns failure`() = runTest {
        whenever(workflowChainData.prepareFor(any(), any())).thenReturn(null)

        assertIs<WorkOutcome.Failure>(run())
    }

    @Test
    fun `full run traverses all phases and emits progress`() = runTest {
        stubSuspendCalls()
        whenever(workflowChainData.prepareFor(any(), any())).thenReturn(buildData(bgDataReload = false, emitFinalProgress = true))

        val result = run()

        assertIs<WorkOutcome.Success>(result)
        verify(signals).emitProgress(eq(ProgressData.DRAW_BG), any())
        verify(signals).emitProgress(eq(ProgressData.DRAW_IOB), any())
        verify(signals).emitProgress(eq(ProgressData.DRAW_FINAL), any())
    }

    /**
     * Fork patch 0033: with the graphs after the loop the prepare pass only loads the BG and calculates
     * IOB/COB, so the loop can start as soon as these two are done. The graph phases then run through
     * prepareGraphsAfterLoop, in their usual order, without the DRAW_BG step the bar is already past.
     */
    @Test
    fun `fork 0033 - the prepare pass leaves the graph phases to the post phase`() = runTest {
        stubSuspendCalls()
        val data = buildData(bgDataReload = false, emitFinalProgress = false, graphsAfterLoop = true)
        whenever(workflowChainData.prepareFor(any(), any())).thenReturn(data)

        assertIs<WorkOutcome.Success>(run())

        verify(cache, never()).updateBgReadings(any())
        verify(cache, never()).updateTimeRange(any())
        verify(signals, never()).emitProgress(eq(ProgressData.DRAW_BG), any())
        verify(signals, never()).emitProgress(eq(ProgressData.DRAW_IOB), any())

        assertThat(runner().prepareGraphsAfterLoop(data, isStopped = { false })).isTrue()

        verify(cache).updateBgReadings(any())
        verify(signals, never()).emitProgress(eq(ProgressData.DRAW_BG), any())
        verify(signals).emitProgress(eq(ProgressData.DRAW_IOB), any())
    }

    @Test
    fun `fork 0033 - graph phases that are stopped report it`() = runTest {
        stubSuspendCalls()
        val data = buildData(bgDataReload = false, emitFinalProgress = false, graphsAfterLoop = true)

        assertThat(runner().prepareGraphsAfterLoop(data, isStopped = { true })).isFalse()
        verify(signals, never()).emitProgress(eq(ProgressData.DRAW_IOB), any())
    }

    /**
     * #5662: the loop runs only after a prepare phase that succeeded, and it needs nothing the graph steps
     * write. An error in a graph step must cost the graph, not the loop run for this glucose reading.
     */
    @Test
    fun `an error in a graph step does not fail the phase`() = runTest {
        stubSuspendCalls()
        val error = IllegalStateException("broken readings")
        whenever(persistenceLayer.getBgReadingsDataFromTimeToTime(any(), any(), any())).thenThrow(error)
        whenever(workflowChainData.prepareFor(any(), any())).thenReturn(buildData(bgDataReload = false, emitFinalProgress = true))

        val result = run()

        assertIs<WorkOutcome.Success>(result)
        // The steps after it still ran
        verify(cache).updateIobGraph(any())
        verify(signals).emitProgress(eq(ProgressData.DRAW_FINAL), any())
        verify(fabricPrivacy).logException(error)
    }

    @Test
    fun `an error in the IOB graph step does not fail the phase`() = runTest {
        stubSuspendCalls()
        val error = IllegalStateException("broken prediction")
        whenever(dataIobCob.calculateIobArrayForSMB(any(), any(), any(), any())).thenThrow(error)
        whenever(workflowChainData.prepareFor(any(), any())).thenReturn(buildData(bgDataReload = false, emitFinalProgress = true))

        val result = run()

        assertIs<WorkOutcome.Success>(result)
        verify(signals).emitProgress(eq(ProgressData.DRAW_FINAL), any())
        verify(fabricPrivacy).logException(error)
    }

    /** The loop needs the IOB and COB pass, so an error there must still fail the phase, and the loop must not run. */
    @Test
    fun `an error in the IOB and COB pass still fails the phase`() = runTest {
        stubSuspendCalls()
        val error = IllegalStateException("broken IOB")
        whenever(profileFunction.isProfileValid(any())).thenThrow(error)
        whenever(workflowChainData.prepareFor(any(), any())).thenReturn(buildData(bgDataReload = false, emitFinalProgress = true))

        val thrown = runCatching { run() }.exceptionOrNull()

        assertThat(thrown).isSameInstanceAs(error)
        // Reported by the executor, which turns the throw into a failed phase
        verify(fabricPrivacy, never()).logException(any())
    }

    /**
     * Fork patch 0033 with #5662: for MAIN the graph steps run after the loop. An error in one of them must
     * cost the graph only. Before, it ended the post phase, so the widget and the predictions were not
     * updated for this reading.
     */
    @Test
    fun `fork 0033 - an error in a graph step after the loop does not end the graph phases`() = runTest {
        stubSuspendCalls()
        val error = IllegalStateException("broken readings")
        whenever(persistenceLayer.getBgReadingsDataFromTimeToTime(any(), any(), any())).thenThrow(error)
        val data = buildData(bgDataReload = false, emitFinalProgress = false, graphsAfterLoop = true)

        assertThat(runner().prepareGraphsAfterLoop(data, isStopped = { false })).isTrue()

        // The IOB graph step after it still ran
        verify(cache).updateIobGraph(any())
        verify(signals).emitProgress(eq(ProgressData.DRAW_IOB), any())
        verify(fabricPrivacy).logException(error)
    }

    /**
     * The prepare pass runs before the one that knows the horizon, so it has to leave the horizon
     * alone. When it wrote `endTime = toTime` instead, the future activity stopped at the next full
     * hour while the axis went on to the newest prediction.
     *
     * `updateTimeRange` writes through to the flow on purpose: the pass reads the range back when it
     * builds the IOB and activity series, so a collapsed end has to be able to reach that read, or
     * this test would pass with the bug in place.
     */
    @Test
    fun `the prepare pass keeps the horizon and the future activity reaches it`() = runTest {
        stubSuspendCalls()
        val toTime = now + T.mins(30).msecs()
        val horizon = toTime + T.hours(4).msecs()
        whenever(overviewData.toTime).thenReturn(toTime)
        // As the post phase of the previous run left it.
        val timeRange = MutableStateFlow<TimeRange?>(TimeRange(fromTime = toTime - T.hours(24).msecs(), toTime = toTime, endTime = horizon))
        whenever(cache.timeRangeFlow).thenReturn(timeRange)
        whenever(cache.updateTimeRange(any())).then { timeRange.value = it.arguments[0] as TimeRange? }
        whenever(profileFunction.getProfile(any<Long>())).thenReturn(effectiveProfile)
        whenever(dataIobCob.calculateFromTreatmentsAndTemps(any(), any())).thenAnswer { IobTotal(it.arguments[0] as Long, activity = 0.01) }
        whenever(dataIobCob.calculateAbsoluteIobFromBaseBasals(any())).thenAnswer { IobTotal(it.arguments[0] as Long) }
        whenever(workflowChainData.prepareFor(anyOrNull(), any())).thenReturn(buildData(bgDataReload = false, emitFinalProgress = false))

        run()

        assertThat(timeRange.value?.endTime).isEqualTo(horizon)
        val activity = argumentCaptor<ActivityGraphData>()
        verify(cache).updateActivityGraph(activity.capture())
        assertThat(activity.lastValue.activityPrediction.last().timestamp).isGreaterThan(toTime)
        assertThat(activity.lastValue.activityPrediction.last().timestamp).isAtMost(horizon)
    }

    @Test
    fun `bg data reload phase loads, smooths and signals bucketed data`() = runTest {
        stubSuspendCalls()
        val gv = mock<GV>()
        whenever(gv.timestamp).thenReturn(-60_000L)
        whenever(gv.utcOffset).thenReturn(19_800_000L)
        whenever(persistenceLayer.getBgReadingsDataFromTimeToTime(any(), any(), any())).thenReturn(listOf(gv))
        whenever(workflowChainData.prepareFor(any(), any())).thenReturn(buildData(bgDataReload = true, emitFinalProgress = false))

        val result = run()

        assertIs<WorkOutcome.Success>(result)
        verify(mockedRxBus).send(any<EventBucketedDataCreated>())
        // The cached IOB is kept for a new BG, only old entries are dropped
        verify(dataIobCob).bgDataReloaded()
        verify(dataIobCob, never()).clearCache()
        val readings = argumentCaptor<List<BgDataPoint>>()
        verify(cache).updateBgReadings(readings.capture())
        assertThat(readings.lastValue.single().utcOffset).isEqualTo(gv.utcOffset)
        // Terminal-only progress not emitted when emitFinalProgress = false
        verify(signals, never()).emitProgress(eq(ProgressData.DRAW_FINAL), any())
    }
}

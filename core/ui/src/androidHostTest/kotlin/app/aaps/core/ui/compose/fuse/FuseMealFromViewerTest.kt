package app.aaps.core.ui.compose.fuse

import android.content.Intent
import app.aaps.core.interfaces.overview.FuseOverviewSource
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Meal from the viewer (Toni 30.11.2026): the second way into the meal dialog takes values from the viewer only, with
 * the contract of the button "Foto", and a result waits a short time for the main screen - once. Made-up numbers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FuseMealFromViewerTest {

    private val meal = FuseOverviewSource.MealPhotoResult(52, 120, "Nudeln mit Sosse", "20260101-080000")

    private fun call(action: String? = FuseMealPhotoContract.FROM_VIEWER_ACTION, contract: Int? = FuseMealPhotoContract.CONTRACT, carbsG: Int? = 52) =
        Intent(action).apply {
            contract?.let { putExtra(FuseMealPhotoContract.EXTRA_CONTRACT, it) }
            carbsG?.let { putExtra(FuseMealPhotoContract.EXTRA_CARBS_G, it) }
            putExtra(FuseMealPhotoContract.EXTRA_ABSORPTION_MIN, 120)
            putExtra(FuseMealPhotoContract.EXTRA_LABEL, "Nudeln mit Sosse")
            putExtra(FuseMealPhotoContract.EXTRA_SCAN_ID, "20260101-080000")
        }

    @After
    fun clear() {
        FuseMealFromViewer.take(Long.MAX_VALUE)
    }

    @Test
    fun theViewerIsTakenWithTheContractOfTheButtonFoto() {
        assertThat(FuseMealPhotoContract.fromViewer(FuseMealPhotoContract.VIEWER_PACKAGE, call())).isEqualTo(meal)
    }

    @Test
    fun anyOtherCallerIsRefused() {
        // A plain start, not for a result: Android names no caller - refused.
        assertThat(FuseMealPhotoContract.fromViewer(null, call())).isNull()
        assertThat(FuseMealPhotoContract.fromViewer("com.example.other", call())).isNull()
        // A name that only starts like the viewer's is another app.
        assertThat(FuseMealPhotoContract.fromViewer(FuseMealPhotoContract.VIEWER_PACKAGE + ".fake", call())).isNull()
    }

    @Test
    fun anotherActionContractOrAMissingValueIsRefused() {
        val viewer = FuseMealPhotoContract.VIEWER_PACKAGE
        assertThat(FuseMealPhotoContract.fromViewer(viewer, call(action = null))).isNull()
        assertThat(FuseMealPhotoContract.fromViewer(viewer, call(action = FuseMealPhotoContract.ACTION))).isNull()
        assertThat(FuseMealPhotoContract.fromViewer(viewer, call(contract = 2))).isNull()
        assertThat(FuseMealPhotoContract.fromViewer(viewer, call(carbsG = null))).isNull()
        assertThat(FuseMealPhotoContract.fromViewer(viewer, null)).isNull()
    }

    @Test
    fun aResultIsTakenOnceAndOnlyWhileItIsFresh() {
        FuseMealFromViewer.offer(meal, 1_000L)
        assertThat(FuseMealFromViewer.pending.value?.result).isEqualTo(meal)
        assertThat(FuseMealFromViewer.take(1_000L + FuseMealFromViewer.MAX_AGE_MS)).isEqualTo(meal)
        // once
        assertThat(FuseMealFromViewer.take(1_000L)).isNull()
        assertThat(FuseMealFromViewer.pending.value).isNull()
        // too old: dropped all the same, so it cannot open the dialog later
        FuseMealFromViewer.offer(meal, 1_000L)
        assertThat(FuseMealFromViewer.take(1_001L + FuseMealFromViewer.MAX_AGE_MS)).isNull()
        assertThat(FuseMealFromViewer.pending.value).isNull()
        // from the future (the clock was changed)
        FuseMealFromViewer.offer(meal, 5_000L)
        assertThat(FuseMealFromViewer.take(4_999L)).isNull()
    }

    @Test
    fun aNewerResultReplacesAnOlderOne() {
        FuseMealFromViewer.offer(meal, 1_000L)
        val newer = meal.copy(carbsG = 30, scanId = "20260101-081500")
        FuseMealFromViewer.offer(newer, 2_000L)
        assertThat(FuseMealFromViewer.take(2_000L)).isEqualTo(newer)
    }
}

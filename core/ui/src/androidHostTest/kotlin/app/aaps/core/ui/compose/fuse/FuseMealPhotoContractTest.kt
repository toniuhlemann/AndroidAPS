package app.aaps.core.ui.compose.fuse

import android.app.Activity
import android.content.Intent
import app.aaps.core.interfaces.overview.FuseOverviewSource
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Meal photo (Toni 29.11.2026): the answer of the viewer app is read as it is - and anything that is not a full answer
 * of this contract is no answer. The ranges of the values are checked in FUSE. Made-up numbers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FuseMealPhotoContractTest {

    private fun answer(contract: Int? = FuseMealPhotoContract.CONTRACT, carbsG: Int? = 48, absorptionMin: Int? = 210, label: String? = "Nudeln", scanId: String? = "20260101-123000") =
        Intent().apply {
            contract?.let { putExtra(FuseMealPhotoContract.EXTRA_CONTRACT, it) }
            carbsG?.let { putExtra(FuseMealPhotoContract.EXTRA_CARBS_G, it) }
            absorptionMin?.let { putExtra(FuseMealPhotoContract.EXTRA_ABSORPTION_MIN, it) }
            label?.let { putExtra(FuseMealPhotoContract.EXTRA_LABEL, it) }
            scanId?.let { putExtra(FuseMealPhotoContract.EXTRA_SCAN_ID, it) }
        }

    @Test
    fun aFullAnswerIsRead() {
        assertThat(FuseMealPhotoContract.parse(Activity.RESULT_OK, answer()))
            .isEqualTo(FuseOverviewSource.MealPhotoResult(48, 210, "Nudeln", "20260101-123000"))
    }

    @Test
    fun leavingTheViewerWithoutTheHandOverIsNoAnswer() {
        assertThat(FuseMealPhotoContract.parse(Activity.RESULT_CANCELED, answer())).isNull()
        assertThat(FuseMealPhotoContract.parse(Activity.RESULT_OK, null)).isNull()
    }

    @Test
    fun anotherContractOrAMissingValueIsNoAnswer() {
        assertThat(FuseMealPhotoContract.parse(Activity.RESULT_OK, answer(contract = null))).isNull()
        assertThat(FuseMealPhotoContract.parse(Activity.RESULT_OK, answer(contract = 2))).isNull()
        assertThat(FuseMealPhotoContract.parse(Activity.RESULT_OK, answer(carbsG = null))).isNull()
        assertThat(FuseMealPhotoContract.parse(Activity.RESULT_OK, answer(scanId = null))).isNull()
    }

    @Test
    fun theAbsorptionTimeAndTheNameMayBeMissing() {
        assertThat(FuseMealPhotoContract.parse(Activity.RESULT_OK, answer(absorptionMin = null, label = null)))
            .isEqualTo(FuseOverviewSource.MealPhotoResult(48, 0, "", "20260101-123000"))
    }

    @Test
    fun theEstimateIsOpenedAsAnActivityOfTheViewerOnly() {
        val intent = FuseMealPhotoContract.intent()
        assertThat(intent.action).isEqualTo(FuseMealPhotoContract.ACTION)
        assertThat(intent.component?.packageName).isEqualTo(FuseMealPhotoContract.VIEWER_PACKAGE)
        assertThat(intent.component?.className).isEqualTo(FuseMealPhotoContract.VIEWER_ACTIVITY)
    }
}

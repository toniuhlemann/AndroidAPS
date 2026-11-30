package app.aaps.core.ui.compose.fuse

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import app.aaps.core.interfaces.overview.FuseOverviewSource

/**
 * The contract with the viewer app (its `FuseHandover.kt` holds the same names). The estimate is started as an
 * explicit activity of the viewer package, so only that app can answer; the answer is plain extras. Every value is
 * checked again in FUSE before it reaches the dialog.
 */
internal object FuseMealPhotoContract {

    const val VIEWER_PACKAGE = "de.toniuhlemann.iobactionnativeviewer"
    const val VIEWER_ACTIVITY = "de.toniuhlemann.iobactionnativeviewer.MealScanForFuseActivity"
    const val ACTION = "de.toniuhlemann.iobactionnativeviewer.action.MEAL_SCAN_FOR_FUSE"
    const val EXTRA_CONTRACT = "contract"
    const val EXTRA_CARBS_G = "carbs_g"
    const val EXTRA_ABSORPTION_MIN = "absorption_min"
    const val EXTRA_LABEL = "label"
    const val EXTRA_SCAN_ID = "scan_id"
    const val CONTRACT = 1

    /**
     * Meal from the viewer (Toni 30.11.2026): the action of the second way, where the viewer starts FUSE
     * ([FuseMealFromViewerActivity]) with the same extras. When FUSE refuses, [EXTRA_REASON] says why.
     */
    const val FROM_VIEWER_ACTION = "app.aaps.fuse.action.MEAL_FROM_VIEWER"
    const val EXTRA_REASON = "reason"
    const val REASON_REFUSED = "refused"
    const val REASON_NO_MAIN = "no_main"

    fun intent(): Intent = Intent(ACTION).setComponent(ComponentName(VIEWER_PACKAGE, VIEWER_ACTIVITY))

    /** Whether the viewer with this activity is installed. */
    fun available(context: Context): Boolean = intent().resolveActivity(context.packageManager) != null

    /**
     * Reads the answer. `null` = no answer: the viewer was left another way, the contract is another version, or a
     * value is missing. The ranges are checked in FUSE.
     */
    fun parse(resultCode: Int, data: Intent?): FuseOverviewSource.MealPhotoResult? {
        if (resultCode != Activity.RESULT_OK || data == null) return null
        if (data.getIntExtra(EXTRA_CONTRACT, 0) != CONTRACT) return null
        if (!data.hasExtra(EXTRA_CARBS_G) || !data.hasExtra(EXTRA_SCAN_ID)) return null
        return FuseOverviewSource.MealPhotoResult(
            carbsG = data.getIntExtra(EXTRA_CARBS_G, 0),
            absorptionMin = data.getIntExtra(EXTRA_ABSORPTION_MIN, 0),
            label = data.getStringExtra(EXTRA_LABEL).orEmpty(),
            scanId = data.getStringExtra(EXTRA_SCAN_ID).orEmpty(),
        )
    }

    /**
     * Reads a meal the viewer sends on its own ([FuseMealFromViewerActivity]). `null` = refused: the caller is not the
     * viewer, or it is not known (a plain start, not for a result), another action, another contract, or a value is
     * missing. The ranges are checked in FUSE, as for the answer to the button "Foto".
     */
    fun fromViewer(callingPackage: String?, data: Intent?): FuseOverviewSource.MealPhotoResult? {
        if (callingPackage != VIEWER_PACKAGE || data?.action != FROM_VIEWER_ACTION) return null
        return parse(Activity.RESULT_OK, data)
    }
}

@Composable
actual fun rememberFuseMealPhotoLauncher(onResult: (FuseOverviewSource.MealPhotoResult?) -> Unit): (() -> Unit)? {
    val context = LocalContext.current
    val current = rememberUpdatedState(onResult)
    // Registered on every composition of the screen, also when the viewer is missing: after the activity was created
    // again the result of a running call still finds its way.
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        current.value(FuseMealPhotoContract.parse(result.resultCode, result.data))
    }
    val available = remember(context) { FuseMealPhotoContract.available(context) }
    if (!available) return null
    return remember<() -> Unit>(launcher) {
        { runCatching { launcher.launch(FuseMealPhotoContract.intent()) }.onFailure { current.value(null) } }
    }
}

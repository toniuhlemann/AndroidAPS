package app.aaps.core.ui.compose.fuse

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Meal from the viewer (Toni 30.11.2026): the entry the viewer app starts to open the FUSE meal dialog with its own
 * estimate. It has no screen of its own.
 *
 * Only the viewer may fill the dialog this way. Android names the calling app reliably only to an activity that was
 * started for a result ([getCallingPackage]). A plain start has no caller and is refused. This is the same trust as
 * the button "Foto", where FUSE starts the viewer by its package and takes the answer of that one call only.
 *
 * The values are read with the contract of the button "Foto" ([FuseMealPhotoContract.fromViewer]), and FUSE checks
 * them again. The result waits in [FuseMealFromViewer]. Then the main screen of AAPS comes to the front, takes it and
 * opens the dialog. The answer to the viewer: RESULT_OK = handed to the main screen; RESULT_CANCELED = refused, with
 * the reason in [FuseMealPhotoContract.EXTRA_REASON].
 */
class FuseMealFromViewerActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Created again (for example after a rotation): the call was handled the first time.
        if (savedInstanceState == null) handle()
        finish()
    }

    private fun handle() {
        val result = FuseMealPhotoContract.fromViewer(callingPackage, intent)
        if (result == null) {
            setResult(RESULT_CANCELED, Intent().putExtra(FuseMealPhotoContract.EXTRA_REASON, FuseMealPhotoContract.REASON_REFUSED))
            return
        }
        val main = packageManager.getLaunchIntentForPackage(packageName)
        if (main == null) {
            setResult(RESULT_CANCELED, Intent().putExtra(FuseMealPhotoContract.EXTRA_REASON, FuseMealPhotoContract.REASON_NO_MAIN))
            return
        }
        FuseMealFromViewer.offer(result, System.currentTimeMillis())
        startActivity(main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        setResult(RESULT_OK)
    }
}

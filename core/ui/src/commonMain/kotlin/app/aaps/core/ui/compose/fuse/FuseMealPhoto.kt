package app.aaps.core.ui.compose.fuse

import androidx.compose.runtime.Composable
import app.aaps.core.interfaces.overview.FuseOverviewSource

/**
 * Meal photo (Toni 29.11.2026): opens the photo estimate of the viewer app for the meal dialog of FUSE.
 *
 * The viewer takes the photos, asks its model and its food library, and hands back the carbs and the absorption time
 * of the meal - as the result of this one call, and only after its own "hand over" tap. [onResult] gets that result,
 * or `null` when the viewer was left without an answer or the answer is not readable. Nothing is dosed by this: FUSE
 * checks every value again and only fills the two fields of the dialog with it.
 *
 * @return the action for the button "Foto", or `null` where the estimate cannot be opened (the viewer is not installed,
 * or this is not Android) - then the dialog shows no such button.
 */
@Composable
expect fun rememberFuseMealPhotoLauncher(onResult: (FuseOverviewSource.MealPhotoResult?) -> Unit): (() -> Unit)?

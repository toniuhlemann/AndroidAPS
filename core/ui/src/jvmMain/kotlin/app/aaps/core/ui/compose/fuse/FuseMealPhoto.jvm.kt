package app.aaps.core.ui.compose.fuse

import androidx.compose.runtime.Composable
import app.aaps.core.interfaces.overview.FuseOverviewSource

/** The photo estimate lives in an Android app: here it cannot be opened, so the meal dialog shows no "Foto" button. */
@Composable
actual fun rememberFuseMealPhotoLauncher(onResult: (FuseOverviewSource.MealPhotoResult?) -> Unit): (() -> Unit)? = null

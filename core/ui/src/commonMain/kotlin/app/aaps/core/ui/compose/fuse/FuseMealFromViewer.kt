package app.aaps.core.ui.compose.fuse

import app.aaps.core.interfaces.overview.FuseOverviewSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate

/**
 * Meal from the viewer (Toni 30.11.2026: "Viewer -> Neue Mahlzeit -> FUSE -> Mahlzeitmarker-Dialog mit eingetragenen
 * Werten"). The second way into the meal dialog: the viewer app made a meal estimate on its own and asks FUSE to open
 * the meal dialog with it. The first way stays as it is - the button "Foto" in the dialog opens the viewer.
 *
 * The Android entry (`FuseMealFromViewerActivity`) checks the caller and puts the result here. The main screen takes
 * it and opens the dialog. The result lives only in memory and only for [MAX_AGE_MS]: when nobody takes it in that
 * time, it is dropped, so an old meal can never open the dialog later. Nothing is dosed by this. The values only fill
 * the dialog, FUSE checks them again, and the press on "Mahlzeit" decides.
 *
 * On a platform without the viewer app nothing is ever offered here, so the way is simply not there.
 */
object FuseMealFromViewer {

    /** A result from the viewer and the time it came [ms]. */
    data class Pending(val result: FuseOverviewSource.MealPhotoResult, val receivedAtMs: Long)

    /** How long a result waits for the main screen [ms]. */
    const val MAX_AGE_MS = 60_000L

    private val waiting = MutableStateFlow<Pending?>(null)

    /** The result that waits for the main screen, or `null`. */
    val pending: StateFlow<Pending?> = waiting.asStateFlow()

    /** The entry got a result from the viewer at [nowMs]. A newer one replaces an older one. */
    fun offer(result: FuseOverviewSource.MealPhotoResult, nowMs: Long) {
        waiting.value = Pending(result, nowMs)
    }

    /**
     * Takes the waiting result, once. `null` when there is none, or when it is older than [MAX_AGE_MS] or from the
     * future (the clock was changed) - it is dropped then all the same.
     */
    fun take(nowMs: Long): FuseOverviewSource.MealPhotoResult? {
        val pending = waiting.getAndUpdate { null } ?: return null
        return pending.result.takeIf { nowMs - pending.receivedAtMs in 0..MAX_AGE_MS }
    }
}

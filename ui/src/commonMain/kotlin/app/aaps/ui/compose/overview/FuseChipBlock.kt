package app.aaps.ui.compose.overview

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aaps.core.ui.compose.navigation.NavigationRequest
import app.aaps.ui.compose.overview.chips.ChipsViewModel
import app.aaps.ui.compose.overview.chips.FuseChip
import app.aaps.ui.compose.overview.chips.InsulinReqChip

/**
 * Fork (Toni): what the fork adds to the main screen, in all three layouts: one block between the header (BG, IOB,
 * COB and the chips of AAPS) and the status lights. With FUSE as the active APS it is the FUSE chip, with another
 * APS the insulinReq chip. Never both: each draws nothing and takes no room where it is not shown.
 *
 * One call per layout, so that a change of the header upstream touches one line of the fork.
 */
@Composable
internal fun ForkChipsBlock(
    chipsViewModel: ChipsViewModel,
    onNavigate: (NavigationRequest) -> Unit,
    modifier: Modifier = Modifier
) {
    FuseChipBlock(chipsViewModel = chipsViewModel, onNavigate = onNavigate, modifier = modifier)
    InsulinReqChipBlock(chipsViewModel = chipsViewModel, modifier = modifier)
}

/**
 * Fork (Toni 15.11.2026): the FUSE chip of the main screen, wired to its view model. It sits under the header with the
 * BG value and the chips, over the whole width, in all three layouts. Without FUSE as the active APS it draws nothing
 * and takes no room.
 *
 * A long press opens the FUSE tab: the plugin is found by its class name, as the plugin list does it.
 */
@Composable
internal fun FuseChipBlock(
    chipsViewModel: ChipsViewModel,
    onNavigate: (NavigationRequest) -> Unit,
    modifier: Modifier = Modifier
) {
    val state by chipsViewModel.fuseChipUiState.collectAsStateWithLifecycle()
    FuseChip(
        state = state,
        onToggleExpanded = chipsViewModel::toggleFuseChipExpanded,
        onTogglePin = chipsViewModel::toggleFuseChipPin,
        onOpenFuse = { onNavigate(NavigationRequest.Plugin(state.pluginClassName)) },
        modifier = modifier
    )
}

/**
 * Fork (Toni): insulinReq of the last loop run, for an APS other than FUSE. Until 4.0.2 it was the third chip beside
 * IOB and COB; the header of 4.0.2 shows those two as numbers beside BG, so the chip has its own line under the
 * header. On a client and with FUSE it draws nothing and takes no room.
 */
@Composable
internal fun InsulinReqChipBlock(
    chipsViewModel: ChipsViewModel,
    modifier: Modifier = Modifier
) {
    val state by chipsViewModel.insulinReqUiState.collectAsStateWithLifecycle()
    if (!state.visible) return
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        InsulinReqChip(state = state, onClick = chipsViewModel::showInsulinReqInfo)
    }
}

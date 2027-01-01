package com.orbitarium.ui.control

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.orbitarium.platform.Destinations
import com.orbitarium.ui.copilot.CopilotPanel
import com.orbitarium.ui.copilot.CopilotViewModel
import com.orbitarium.ui.control.components.ImmersivePanel
import com.orbitarium.ui.control.components.MissionDetailPanel
import com.orbitarium.ui.control.components.MissionListPanel
import com.orbitarium.ui.control.components.SimulationPanel
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.StageStyle
import kotlinx.coroutines.launch

/** Planar companion window: campaign, mission details, simulation tuning and immersion. */
@Composable
fun MissionControlScreen(
    modifier: Modifier = Modifier,
    viewModel: MissionControlViewModel = viewModel(factory = MissionControlViewModel.Factory),
    copilotViewModel: CopilotViewModel = viewModel(factory = CopilotViewModel.Factory),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val copilot by copilotViewModel.uiState.collectAsStateWithLifecycle()
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()

    MissionControlContent(
        state = state,
        onEvent = viewModel::onEvent,
        onEnterStage = { style ->
            scope.launch {
                try {
                    navigator.openStage(Destinations.COSMOS_STAGE, style)
                } catch (t: Throwable) {
                    Log.w("MissionControl", "openStage failed: ${t.message}")
                }
            }
        },
        onExitStage = { scope.launch { runCatching { navigator.closeStage() } } },
        onShowOrrery = { navigator.openWindowContainer(Destinations.ORRERY_WINDOW) },
        modifier = modifier,
        copilot = { m ->
            CopilotPanel(
                state = copilot,
                onAsk = copilotViewModel::ask,
                onStop = copilotViewModel::stop,
                onAccept = copilotViewModel::accept,
                onReject = copilotViewModel::reject,
                modifier = m,
            )
        },
    )
}

/** Stateless content, independently previewable/testable. */
@Composable
fun MissionControlContent(
    state: MissionControlUiState,
    onEvent: (MissionControlEvent) -> Unit,
    onEnterStage: (StageStyle) -> Unit,
    onExitStage: () -> Unit,
    onShowOrrery: () -> Unit,
    modifier: Modifier = Modifier,
    copilot: (@Composable (Modifier) -> Unit)? = null,
) {
    Row(modifier = modifier.fillMaxSize().padding(24.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        MissionListPanel(
            state = state,
            onSelect = { onEvent(MissionControlEvent.SelectMission(it)) },
            modifier = Modifier.width(300.dp).fillMaxHeight(),
        )
        Column(
            modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            MissionDetailPanel(state, onEvent)
            SimulationPanel(state, onEvent)
            ImmersivePanel(
                immersive = state.immersive,
                onEnter = onEnterStage,
                onExit = onExitStage,
                onShowOrrery = onShowOrrery,
            )
        }
        copilot?.invoke(Modifier.width(380.dp).fillMaxHeight())
    }
}

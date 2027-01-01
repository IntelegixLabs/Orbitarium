package com.orbitarium.ui.orrery

import android.util.Log
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.engine.OrbitRuntime
import com.orbitarium.platform.Destinations
import com.orbitarium.ui.copilot.CopilotViewModel
import com.orbitarium.ui.copilot.ProposalCard
import com.orbitarium.ui.orrery.components.BriefingCard
import com.orbitarium.ui.orrery.components.GlassCard
import androidx.compose.foundation.layout.width
import com.orbitarium.ui.orrery.components.InspectorCard
import com.orbitarium.ui.orrery.components.MissionHud
import com.orbitarium.ui.orrery.components.OrreryToolbar
import com.orbitarium.ui.orrery.components.ToastBanner
import com.orbitarium.ui.universe.UniverseAttachment
import com.orbitarium.ui.universe.UniverseLayout
import com.orbitarium.ui.universe.UniverseView
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.foundation.layout.depth
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.StageStyle
import kotlinx.coroutines.launch

/**
 * The launcher volume: a tabletop orrery with floating mission HUD panels and a bottom toolbar.
 */
@Composable
fun OrreryScreen(modifier: Modifier = Modifier, viewModel: OrreryViewModel = viewModel(factory = OrreryViewModel.Factory)) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val copilotViewModel: CopilotViewModel = viewModel(factory = CopilotViewModel.Factory)
    val copilot by copilotViewModel.uiState.collectAsStateWithLifecycle()
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    val onEvent = viewModel::onEvent

    UniverseView(
        layout = UniverseLayout.Tabletop,
        modifier = modifier.fillMaxSize().depth(VOLUME_DEPTH),
        attachments =
            listOf(
                UniverseAttachment(HUD, place = { f -> Vector3(0f, f.halfExtent.y * 0.95f, -f.halfExtent.z * 0.55f) }) {
                    MissionHud(state, onEvent)
                },
                UniverseAttachment(
                    BRIEFING,
                    place = { f ->
                        if (OrbitRuntime.engine.state.value.progress.status == MissionStatus.BRIEFING) {
                            Vector3(0f, f.halfExtent.y * 0.38f, f.halfExtent.z * 0.45f)
                        } else {
                            null
                        }
                    },
                ) {
                    BriefingCard(state, onEvent)
                },
                UniverseAttachment(
                    INSPECTOR,
                    place = { f ->
                        f.selectedBodyMeters?.takeIf { OrbitRuntime.engine.aim == null }?.let {
                            Vector3(it.x, it.y + f.selectedRadiusMeters + 0.06f, it.z)
                        }
                    },
                ) {
                    state.selected?.let { InspectorCard(it) }
                },
                UniverseAttachment(
                    TOAST,
                    place = { f -> if (OrbitRuntime.engine.state.value.toast != null) Vector3(0f, f.halfExtent.y * 0.62f, -f.halfExtent.z * 0.35f) else null },
                ) {
                    state.toast?.let { ToastBanner(it, onDismiss = { id -> onEvent(OrreryEvent.DismissToast(id)) }) }
                },
                // The Copilot's plan floats beside the orrery so the player can pinch Accept without
                // looking away from the dotted ghost path it describes.
                UniverseAttachment(
                    PROPOSAL,
                    place = { f ->
                        if (OrbitRuntime.engine.state.value.proposal != null) {
                            Vector3(f.halfExtent.x * 0.78f, f.halfExtent.y * 0.15f, f.halfExtent.z * 0.35f)
                        } else {
                            null
                        }
                    },
                ) {
                    copilot.proposal?.let { p ->
                        GlassCard(modifier = Modifier.width(340.dp), padding = 10.dp) {
                            ProposalCard(p, onAccept = copilotViewModel::accept, onReject = copilotViewModel::reject)
                        }
                    }
                },
            ),
    )

    OrreryToolbar(
        state = state,
        onEvent = onEvent,
        onOpenMissionControl = { navigator.openWindowContainer(Destinations.MISSION_CONTROL_WINDOW) },
        onEnterImmersive = { style ->
            scope.launch {
                try {
                    navigator.openStage(Destinations.COSMOS_STAGE, style)
                } catch (t: Throwable) {
                    Log.w("OrreryScreen", "openStage failed: ${t.message}")
                }
            }
        },
    )
}

private const val HUD = "hud"
private const val BRIEFING = "briefing"
private const val INSPECTOR = "inspector"
private const val TOAST = "toast"
private const val PROPOSAL = "proposal"
private val VOLUME_DEPTH = 1400.dp

/** Re-exported so other features can open the Stage with the same styles. */
val ImmersiveStyles = listOf(StageStyle.Mixed to "In my room", StageStyle.Full to "Deep space")

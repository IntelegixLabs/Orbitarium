package com.orbitarium.ui.cosmos

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.engine.OrbitRuntime
import com.orbitarium.platform.Destinations
import com.orbitarium.ui.orrery.OrreryEvent
import com.orbitarium.ui.orrery.components.BriefingCard
import com.orbitarium.ui.orrery.components.GlassCard
import com.orbitarium.ui.orrery.components.InspectorCard
import com.orbitarium.ui.orrery.components.MissionHud
import com.orbitarium.ui.orrery.components.SpawnPalette
import com.orbitarium.ui.orrery.components.ToastBanner
import com.orbitarium.ui.theme.OrbitPalette
import com.orbitarium.ui.universe.UniverseAttachment
import com.orbitarium.ui.universe.UniverseLayout
import com.orbitarium.ui.universe.UniverseView
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import kotlinx.coroutines.launch

/**
 * Room-scale universe inside a Stage. The same simulation as the tabletop volume, scaled so one
 * simulation unit is ~0.9 m: planets drift past at arm's length and can be grabbed directly.
 */
@Composable
fun CosmosScreen(viewModel: CosmosViewModel = viewModel(factory = CosmosViewModel.Factory)) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    val hud = state.hud
    val onHud: (OrreryEvent) -> Unit = { viewModel.onEvent(CosmosEvent.Hud(it)) }

    DisposableEffect(Unit) {
        viewModel.onEnter()
        // The tabletop and the Stage show the same universe; tuck the volume away while immersed.
        runCatching { navigator.minimizeWindowContainer(Destinations.ORRERY_WINDOW) }
        onDispose {
            viewModel.onExit()
            runCatching { navigator.restoreWindowContainer(Destinations.ORRERY_WINDOW) }
        }
    }

    UniverseView(
        layout = UniverseLayout.Room(center = STAGE_CENTER, metersPerUnit = STAGE_MPU, starfield = true),
        attachments =
            listOf(
                UniverseAttachment("cosmos_hud", place = { Vector3(0f, 0.85f, -1.25f) }) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        MissionHud(hud, onHud)
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            SpawnPalette(hud.palette, onSpawn = { onHud(OrreryEvent.Spawn(it)) })
                            Button(onClick = { onHud(OrreryEvent.TogglePause) }) { Text(if (hud.paused) "▶" else "❚❚") }
                            Button(onClick = { scope.launch { runCatching { navigator.closeStage() } } }) { Text("Exit") }
                        }
                    }
                },
                UniverseAttachment(
                    "cosmos_briefing",
                    place = {
                        // Placement lambdas outlive this composition: always read live state.
                        val live = viewModel.uiState.value
                        if (live.showWelcome || live.hud.status == MissionStatus.BRIEFING) Vector3(0f, 0.25f, 0.75f) else null
                    },
                ) {
                    if (state.showWelcome && hud.status != MissionStatus.BRIEFING) {
                        WelcomeCard(onDismiss = { viewModel.onEvent(CosmosEvent.DismissWelcome) })
                    } else {
                        BriefingCard(hud, onEvent = {
                            viewModel.onEvent(CosmosEvent.DismissWelcome)
                            onHud(it)
                        })
                    }
                },
                UniverseAttachment(
                    "cosmos_inspector",
                    place = { f ->
                        f.selectedBodyMeters?.takeIf { OrbitRuntime.engine.aim == null }?.let {
                            Vector3(it.x, it.y + f.selectedRadiusMeters + 0.12f, it.z)
                        }
                    },
                ) {
                    hud.selected?.let { InspectorCard(it) }
                },
                UniverseAttachment(
                    "cosmos_toast",
                    place = { if (OrbitRuntime.engine.state.value.toast != null) Vector3(0f, 0.55f, -1.2f) else null },
                ) {
                    hud.toast?.let { ToastBanner(it, onDismiss = { id -> onHud(OrreryEvent.DismissToast(id)) }) }
                },
            ),
    )
}

@Composable
private fun WelcomeCard(onDismiss: () -> Unit) {
    GlassCard(modifier = Modifier.width(560.dp), padding = 26.dp) {
        Text("Welcome to the Cosmos", style = PicoTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text(
            "Your universe now fills the room. Reach out and grab a planet: pull it back and let go to " +
                "slingshot it. Walk around the star to see orbits from every side.",
            style = PicoTheme.typography.bodyLargeMultiline,
            color = OrbitPalette.Muted,
        )
        Spacer(Modifier.height(16.dp))
        Button(onClick = onDismiss) { Text("Got it") }
    }
}

private val STAGE_CENTER = Vector3(0f, 1.05f, -1.45f)
private const val STAGE_MPU = 0.9f

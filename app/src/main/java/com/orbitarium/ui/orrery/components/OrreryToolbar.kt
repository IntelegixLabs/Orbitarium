package com.orbitarium.ui.orrery.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.orbitarium.ui.orrery.OrreryEvent
import com.orbitarium.ui.orrery.OrreryUiState
import com.orbitarium.ui.theme.Fmt
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.windows.Toolbar
import com.pico.spatial.ui.platform.containers.StageStyle

/**
 * Bottom ornament of the volume: time controls, spawn palette and container navigation.
 * Uses PICO's Toolbar so it follows the system's spatial placement rules for window ornaments.
 */
@Composable
fun OrreryToolbar(
    state: OrreryUiState,
    onEvent: (OrreryEvent) -> Unit,
    onOpenMissionControl: () -> Unit,
    onEnterImmersive: (StageStyle) -> Unit,
) {
    Toolbar {
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = { onEvent(OrreryEvent.TogglePause) },
            modifier = Modifier.semantics { contentDescription = if (state.paused) "Resume simulation" else "Pause simulation" },
        ) { Text(if (state.paused) "▶  Play" else "❚❚  Pause") }
        Button(
            onClick = { onEvent(OrreryEvent.CycleTimeScale) },
            modifier = Modifier.semantics { contentDescription = "Time warp" },
            colors = ButtonDefaults.buttonColors(),
        ) { Text("Warp ${Fmt.timeScale(state.timeScale)}") }
        SpawnPalette(
            palette = state.palette,
            onSpawn = { onEvent(OrreryEvent.Spawn(it)) },
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        Button(onClick = { onEvent(OrreryEvent.Restart) }) { Text("Reset") }
        Button(onClick = onOpenMissionControl) { Text("Mission Control") }
        Button(onClick = { onEnterImmersive(StageStyle.Mixed) }) { Text("Immersive") }
        Spacer(Modifier.width(8.dp))
    }
}

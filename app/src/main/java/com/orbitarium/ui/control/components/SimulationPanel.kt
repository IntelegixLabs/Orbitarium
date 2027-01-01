package com.orbitarium.ui.control.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.orbitarium.ui.control.MissionControlEvent
import com.orbitarium.ui.control.MissionControlUiState
import com.orbitarium.ui.orrery.components.GlassCard
import com.orbitarium.ui.theme.Fmt
import com.orbitarium.ui.theme.OrbitPalette
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Slider
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.Text

@Composable
fun SimulationPanel(state: MissionControlUiState, onEvent: (MissionControlEvent) -> Unit, modifier: Modifier = Modifier) {
    val s = state.settings
    GlassCard(modifier = modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Simulation", style = PicoTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            Text("${state.bodyCount} bodies", color = OrbitPalette.Muted, fontSize = 13.sp)
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Time warp", modifier = Modifier.width(120.dp))
            Slider(
                value = s.timeScale,
                onValueChange = { onEvent(MissionControlEvent.SetTimeScale(it)) },
                valueRange = 0.1f..4f,
                modifier = Modifier.weight(1f).semantics { contentDescription = "Time warp" },
            )
            Text(Fmt.timeScale(s.timeScale), modifier = Modifier.padding(start = 12.dp).width(56.dp))
        }
        ToggleRow("Paused", s.paused) { onEvent(MissionControlEvent.SetPaused(it)) }
        ToggleRow("Orbit trails", s.showTrails) { onEvent(MissionControlEvent.SetTrails(it)) }
        ToggleRow("Trajectory preview", s.showPrediction) { onEvent(MissionControlEvent.SetPrediction(it)) }
        if (state.isSandbox) ToggleRow("Auto-orbit new bodies", s.autoOrbit) { onEvent(MissionControlEvent.SetAutoOrbit(it)) }
        ToggleRow("Sound", s.soundOn) { onEvent(MissionControlEvent.SetSound(it)) }
        state.selected?.let { b ->
            Spacer(Modifier.height(8.dp))
            Text(
                "Selected: ${b.name} · ${b.kind.displayName}" +
                    (b.parentName?.let { p -> " · orbiting $p" } ?: "") +
                    (if (b.bound) " · e=${Fmt.num(b.eccentricity)} · T=${Fmt.seconds(b.period)}" else ""),
                fontSize = 13.sp,
                color = OrbitPalette.Muted,
            )
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.semantics { contentDescription = label })
    }
}

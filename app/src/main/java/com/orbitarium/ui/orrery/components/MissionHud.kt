package com.orbitarium.ui.orrery.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.ui.orrery.OrreryEvent
import com.orbitarium.ui.orrery.OrreryUiState
import com.orbitarium.ui.theme.Fmt
import com.orbitarium.ui.theme.OrbitPalette
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.LinearProgressIndicator
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text

/** Floating mission banner shown above the orrery. */
@Composable
fun MissionHud(state: OrreryUiState, onEvent: (OrreryEvent) -> Unit, modifier: Modifier = Modifier) {
    GlassCard(modifier = modifier.width(560.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (state.isSandbox) "SANDBOX" else "MISSION ${state.missionNumber}",
                color = OrbitPalette.Accent,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.sp,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "${Fmt.timeScale(state.timeScale)}${if (state.paused) " · paused" else ""}",
                color = OrbitPalette.Muted,
                fontSize = 14.sp,
            )
        }
        Text(text = state.missionTitle, style = PicoTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        val aim = state.aiming
        when {
            aim != null -> AimReadout(aim.launchSpeed, aim.willCollide, aim.bound)
            state.status == MissionStatus.COMPLETE -> CompleteRow(state, onEvent)
            else -> {
                Text(text = state.objective, style = PicoTheme.typography.bodyMedium, color = OrbitPalette.Muted)
                if (!state.isSandbox) {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(
                        progress = { state.progress },
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Mission progress" },
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(text = state.detail, fontSize = 14.sp, color = OrbitPalette.Muted)
                }
            }
        }
    }
}

@Composable
private fun AimReadout(speed: Double, collide: Boolean, bound: Boolean) {
    val (label, color) =
        when {
            collide -> "Collision course" to OrbitPalette.Danger
            bound -> "Bound orbit" to OrbitPalette.Success
            else -> "Escape trajectory" to OrbitPalette.Warning
        }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(text = "Launch speed ${Fmt.num(speed)}", style = PicoTheme.typography.bodyLarge)
        Text(text = label, color = color, fontWeight = FontWeight.SemiBold, style = PicoTheme.typography.bodyLarge)
    }
    Text(text = "Release to launch · move back to cancel", fontSize = 14.sp, color = OrbitPalette.Muted)
}

@Composable
private fun CompleteRow(state: OrreryUiState, onEvent: (OrreryEvent) -> Unit) {
    Text(
        text = "${Fmt.stars(state.stars)}  Mission complete in ${state.launches} launch${if (state.launches == 1) "" else "es"}",
        color = OrbitPalette.Gold,
        style = PicoTheme.typography.bodyLarge,
    )
    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = { onEvent(OrreryEvent.NextMission) }) { Text("Next mission") }
        Button(onClick = { onEvent(OrreryEvent.Restart) }) { Text("Replay") }
    }
}

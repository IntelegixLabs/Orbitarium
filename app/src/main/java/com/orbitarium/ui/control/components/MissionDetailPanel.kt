package com.orbitarium.ui.control.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.orbitarium.domain.mission.MissionStatus
import com.orbitarium.ui.control.MissionControlEvent
import com.orbitarium.ui.control.MissionControlUiState
import com.orbitarium.ui.orrery.components.GlassCard
import com.orbitarium.ui.orrery.components.SpawnPalette
import com.orbitarium.ui.theme.OrbitPalette
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.LinearProgressIndicator
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text

@Composable
fun MissionDetailPanel(state: MissionControlUiState, onEvent: (MissionControlEvent) -> Unit, modifier: Modifier = Modifier) {
    GlassCard(modifier = modifier.fillMaxWidth()) {
        Text(state.currentTitle, style = PicoTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(state.briefing, style = PicoTheme.typography.bodyMediumMultiline)
        Spacer(Modifier.height(10.dp))
        Text("Objective", fontWeight = FontWeight.SemiBold, style = PicoTheme.typography.bodyMedium)
        Text(state.objective, color = OrbitPalette.Accent, style = PicoTheme.typography.bodyMedium)
        if (!state.isSandbox) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(4.dp))
            Text(
                text =
                    when (state.status) {
                        MissionStatus.BRIEFING -> "Waiting to begin"
                        MissionStatus.COMPLETE -> "Complete in ${state.launches} launch(es)"
                        MissionStatus.ACTIVE -> "${state.detail} · ${state.launches} launch(es)"
                    },
                fontSize = 13.sp,
                color = OrbitPalette.Muted,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text("Hint: ${state.hint}", fontSize = 13.sp, color = OrbitPalette.Gold)
        Spacer(Modifier.height(12.dp))
        SpawnPalette(state.palette, onSpawn = { onEvent(MissionControlEvent.Spawn(it)) })
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.status == MissionStatus.BRIEFING) Button(onClick = { onEvent(MissionControlEvent.Start) }) { Text("Begin") }
            Button(onClick = { onEvent(MissionControlEvent.Restart) }) { Text("Restart") }
            Button(onClick = { onEvent(MissionControlEvent.ClearBodies) }) { Text("Clear my bodies") }
            Button(onClick = { onEvent(MissionControlEvent.Next) }) { Text("Next ›") }
        }
    }
}

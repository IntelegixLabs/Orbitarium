package com.orbitarium.ui.orrery.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.orbitarium.ui.orrery.OrreryEvent
import com.orbitarium.ui.orrery.OrreryUiState
import com.orbitarium.ui.theme.OrbitPalette
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text

/** Onboarding card shown in front of the system until the player starts the mission. */
@Composable
fun BriefingCard(state: OrreryUiState, onEvent: (OrreryEvent) -> Unit, modifier: Modifier = Modifier) {
    GlassCard(modifier = modifier.width(620.dp), padding = 28.dp) {
        Text(
            text = if (state.isSandbox) "SANDBOX" else "MISSION ${state.missionNumber}",
            color = OrbitPalette.Accent,
            fontSize = 14.sp,
            letterSpacing = 2.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(text = state.missionTitle, style = PicoTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Text(text = state.tagline, style = PicoTheme.typography.bodyLarge, color = OrbitPalette.Gold)
        Spacer(Modifier.height(12.dp))
        Text(text = state.briefing, style = PicoTheme.typography.bodyLargeMultiline)
        Spacer(Modifier.height(12.dp))
        Text(text = "How to play", fontWeight = FontWeight.SemiBold, style = PicoTheme.typography.bodyMedium)
        Text(
            text =
                "• Pinch (or pull the trigger) on a glowing body and drag to pull it back.\n" +
                    "• The dotted line predicts its path: cyan is safe, red means a crash.\n" +
                    "• Release to launch. Tap any body to inspect its orbit.",
            style = PicoTheme.typography.bodyMediumMultiline,
            color = OrbitPalette.Muted,
        )
        Spacer(Modifier.height(18.dp))
        Button(onClick = { onEvent(OrreryEvent.StartMission) }, modifier = Modifier.width(220.dp)) {
            Text(text = if (state.isSandbox) "Start creating" else "Begin mission", textAlign = TextAlign.Center)
        }
    }
}

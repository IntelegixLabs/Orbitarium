package com.orbitarium.ui.control.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.orbitarium.ui.control.MissionControlUiState
import com.orbitarium.ui.control.MissionSummary
import com.orbitarium.ui.theme.Fmt
import com.orbitarium.ui.theme.OrbitPalette
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect

/** Campaign list with best-star ratings. */
@Composable
fun MissionListPanel(state: MissionControlUiState, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text("ORBITARIUM", color = OrbitPalette.Accent, fontSize = 14.sp, letterSpacing = 3.sp, fontWeight = FontWeight.Bold)
        Text("Mission Control", style = PicoTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text("${state.totalStars} / ${state.maxStars} ★ earned", color = OrbitPalette.Gold, style = PicoTheme.typography.bodyMedium)
        Spacer(Modifier.height(16.dp))
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            for (m in state.missions) MissionRow(m, onSelect)
        }
    }
}

@Composable
private fun MissionRow(m: MissionSummary, onSelect: (String) -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    val bg = if (m.isCurrent) OrbitPalette.Accent.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.06f)
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clip(shape)
                .background(bg, shape)
                .spatialHoverEffect()
                .clickable { onSelect(m.id) }
                .semantics { contentDescription = "Mission ${m.number}: ${m.title}" }
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (m.isSandbox) "∞" else m.number.toString(),
            color = if (m.isCurrent) OrbitPalette.Accent else OrbitPalette.Muted,
            fontWeight = FontWeight.Bold,
            fontSize = 20.sp,
            modifier = Modifier.padding(end = 14.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(m.title, style = PicoTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Text(m.tagline, fontSize = 13.sp, color = OrbitPalette.Muted, maxLines = 1)
        }
        if (!m.isSandbox) {
            Text(Fmt.stars(m.bestStars), color = if (m.bestStars > 0) OrbitPalette.Gold else OrbitPalette.Muted, fontSize = 14.sp)
        }
    }
}

package com.orbitarium.ui.control.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import com.orbitarium.ui.orrery.components.GlassCard
import com.orbitarium.ui.theme.OrbitPalette
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.platform.containers.StageStyle

/** Entry points into the room-scale Stage. */
@Composable
fun ImmersivePanel(
    immersive: Boolean,
    onEnter: (StageStyle) -> Unit,
    onExit: () -> Unit,
    onShowOrrery: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GlassCard(modifier = modifier.fillMaxWidth()) {
        Text("Immersion", style = PicoTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            "Step inside the same universe at room scale. Mixed keeps your room visible through passthrough; " +
                "Deep Space surrounds you with stars.",
            fontSize = 13.sp,
            color = OrbitPalette.Muted,
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (immersive) {
                Button(onClick = onExit) { Text("Exit immersive") }
            } else {
                Button(onClick = { onEnter(StageStyle.Mixed) }) { Text("In my room") }
                Button(onClick = { onEnter(StageStyle.Full) }) { Text("Deep space") }
            }
            Button(onClick = onShowOrrery) { Text("Show orrery") }
        }
    }
}

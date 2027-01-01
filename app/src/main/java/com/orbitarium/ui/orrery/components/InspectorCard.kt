package com.orbitarium.ui.orrery.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.orbitarium.engine.SelectedBody
import com.orbitarium.ui.theme.Fmt
import com.orbitarium.ui.theme.OrbitPalette
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text

/** Compact orbital readout that floats above the selected body. */
@Composable
fun InspectorCard(body: SelectedBody, modifier: Modifier = Modifier) {
    GlassCard(modifier = modifier.width(300.dp), corner = 20.dp, padding = 14.dp) {
        Text(text = body.name, style = PicoTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = OrbitPalette.bodyColor(body.kind))
        Text(text = body.kind.displayName.uppercase(), fontSize = 12.sp, letterSpacing = 1.5.sp, color = OrbitPalette.Muted)
        StatRow("Mass", Fmt.num(body.mass, 4))
        StatRow("Speed", Fmt.num(body.speed))
        body.parentName?.let { StatRow("Orbiting", it) }
        if (body.parentName != null) {
            StatRow("Distance", Fmt.num(body.distance))
            StatRow("Eccentricity", if (body.bound) Fmt.num(body.eccentricity) else "escaping")
            StatRow("Period", if (body.bound) Fmt.seconds(body.period) else "—")
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row {
        Text(text = label, fontSize = 14.sp, color = OrbitPalette.Muted)
        Spacer(Modifier.weight(1f))
        Text(text = value, fontSize = 14.sp)
    }
}

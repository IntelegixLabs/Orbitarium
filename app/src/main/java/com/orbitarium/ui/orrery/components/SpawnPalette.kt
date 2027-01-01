package com.orbitarium.ui.orrery.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.orbitarium.domain.model.BodyKind
import com.orbitarium.ui.theme.OrbitPalette
import com.pico.spatial.ui.design.Chip
import com.pico.spatial.ui.design.Text

/** Row of chips that spawn bodies onto the launch pad. */
@Composable
fun SpawnPalette(palette: List<BodyKind>, onSpawn: (BodyKind) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        for (kind in palette) {
            Chip(
                label = { Text(kind.displayName) },
                onClick = { onSpawn(kind) },
                leadingIcon = {
                    Box(Modifier.size(12.dp).background(OrbitPalette.bodyColor(kind), CircleShape))
                },
            )
        }
    }
}

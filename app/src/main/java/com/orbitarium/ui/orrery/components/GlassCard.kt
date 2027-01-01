package com.orbitarium.ui.orrery.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.orbitarium.ui.theme.OrbitPalette
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.platform.Material

/**
 * Rounded panel using PICO's spatial glass material where supported, with a dark translucent
 * fallback so text stays legible against bright stars and passthrough.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    corner: Dp = 28.dp,
    padding: Dp = 20.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(corner)
    Column(
        modifier =
            modifier
                .clip(shape)
                .background(OrbitPalette.Panel, shape)
                .backgroundMaterial(true, Material.Regular)
                .padding(padding),
        content = content,
    )
}

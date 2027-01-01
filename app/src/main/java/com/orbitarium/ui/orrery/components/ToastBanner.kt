package com.orbitarium.ui.orrery.components

import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.orbitarium.engine.Toast
import com.orbitarium.ui.theme.OrbitPalette
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import kotlinx.coroutines.delay

/** Short-lived event banner ("Impact!", "Mission complete"). Auto-dismisses after 3.5 s. */
@Composable
fun ToastBanner(toast: Toast, onDismiss: (Long) -> Unit, modifier: Modifier = Modifier) {
    LaunchedEffect(toast.id) {
        delay(3500)
        onDismiss(toast.id)
    }
    GlassCard(modifier = modifier.widthIn(max = 560.dp), corner = 22.dp, padding = 14.dp) {
        Text(text = toast.message, color = OrbitPalette.toastColor(toast.tone), style = PicoTheme.typography.bodyLarge)
    }
}

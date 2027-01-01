package com.orbitarium.ui.theme

import androidx.compose.ui.graphics.Color
import com.orbitarium.domain.model.BodyKind
import com.orbitarium.engine.Toast
import java.util.Locale

/** Brand accents layered on top of PicoTheme's semantic roles. */
object OrbitPalette {
    val Accent = Color(0xFF7CF5FF)
    val Gold = Color(0xFFFFC94D)
    val Success = Color(0xFF3DDC97)
    val Warning = Color(0xFFFFB347)
    val Danger = Color(0xFFFF5A5A)
    val Panel = Color(0xCC0B1020)
    val PanelStrong = Color(0xE60B1020)
    val Muted = Color(0xB3FFFFFF)

    fun bodyColor(kind: BodyKind) = Color(0xFF000000 or kind.color.toLong())

    fun toastColor(tone: Toast.Tone) =
        when (tone) {
            Toast.Tone.SUCCESS -> Success
            Toast.Tone.WARNING -> Warning
            Toast.Tone.INFO -> Accent
        }
}

object Fmt {
    fun num(v: Double, digits: Int = 2): String =
        if (!v.isFinite()) "∞" else String.format(Locale.US, "%.${digits}f", v)

    fun seconds(v: Double): String = if (!v.isFinite()) "—" else String.format(Locale.US, "%.1f s", v)

    fun stars(n: Int) = "★".repeat(n.coerceIn(0, 3)) + "☆".repeat(3 - n.coerceIn(0, 3))

    fun timeScale(f: Float): String =
        when {
            f < 1f -> String.format(Locale.US, "%.2g×", f)
            f == f.toInt().toFloat() -> "${f.toInt()}×"
            else -> String.format(Locale.US, "%.1f×", f)
        }
}

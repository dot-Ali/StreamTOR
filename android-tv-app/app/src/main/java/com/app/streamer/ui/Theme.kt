package com.app.streamer.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Background = Color(0xFF0F0F0F)
val Surface = Color(0xFF171717)
val Accent = Color(0xFFE50914)
val TextPrimary = Color(0xFFEDEDED)
val TextSecondary = Color(0xFF9A9A9A)

@Composable
fun StreamTorTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent,
            onPrimary = Color.White,
            background = Background,
            onBackground = TextPrimary,
            surface = Surface,
            onSurface = TextPrimary,
            secondary = TextSecondary,
        ),
        content = content,
    )
}

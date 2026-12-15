package com.scenecue.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val SceneCueColors = lightColorScheme(
    primary = Color(0xFF1F5EFF),
    secondary = Color(0xFF334155),
    background = Color(0xFFF7F8FA),
    surface = Color.White
)

@Composable
fun SceneCueTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SceneCueColors,
        content = content
    )
}

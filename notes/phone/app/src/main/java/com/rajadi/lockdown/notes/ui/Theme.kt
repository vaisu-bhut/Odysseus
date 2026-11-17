package com.rajadi.lockdown.notes.ui

import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Same quiet palette as Keeper and Notifications. */
object NotesColors {
    val night = Color(0xFF0D0E10)
    val panel = Color(0xFF17191C)
    val line = Color(0xFF2A2D31)
    val ink = Color(0xFFE7E6E2)
    val dim = Color(0xFF9A9C9F)
    val accent = Color(0xFF9DB4A6)
    val warn = Color(0xFFE2B86B)
    val fail = Color(0xFFE08A7A)
}

/**
 * No motion anywhere: no ripple when something is tapped and no stretch at the end of a list.
 * Everything else (switches, text field labels) follows Android's animation speed, which Keeper
 * sets to zero for the whole phone.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotesTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = NotesColors.accent,
            onPrimary = NotesColors.night,
            background = NotesColors.night,
            onBackground = NotesColors.ink,
            surface = NotesColors.panel,
            onSurface = NotesColors.ink,
            surfaceVariant = NotesColors.panel,
            onSurfaceVariant = NotesColors.dim,
            outline = NotesColors.line,
            error = NotesColors.fail,
        ),
    ) {
        CompositionLocalProvider(
            LocalRippleConfiguration provides null,
            LocalOverscrollFactory provides null,
            content = content,
        )
    }
}

fun ComponentActivity.darkEdgeToEdge() = enableEdgeToEdge(
    statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
    navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
)

@Composable
fun Modifier.page(): Modifier = this
    .fillMaxSize()
    .background(NotesColors.night)
    .windowInsetsPadding(WindowInsets.safeDrawing)
    .padding(horizontal = 20.dp, vertical = 16.dp)

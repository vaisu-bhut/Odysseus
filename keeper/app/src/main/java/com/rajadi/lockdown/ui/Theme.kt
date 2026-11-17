package com.rajadi.lockdown.ui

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

/** One quiet dark palette. The phone is meant to feel like a tool, not a feed. */
object KeeperColors {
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
fun KeeperTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = KeeperColors.accent,
            onPrimary = KeeperColors.night,
            background = KeeperColors.night,
            onBackground = KeeperColors.ink,
            surface = KeeperColors.panel,
            onSurface = KeeperColors.ink,
            surfaceVariant = KeeperColors.panel,
            onSurfaceVariant = KeeperColors.dim,
            outline = KeeperColors.line,
            error = KeeperColors.fail,
        ),
    ) {
        CompositionLocalProvider(
            LocalRippleConfiguration provides null,
            LocalOverscrollFactory provides null,
            content = content,
        )
    }
}

/** Draws behind the system bars with light icons, whatever the phone's light or dark setting. */
fun ComponentActivity.keeperEdgeToEdge() = enableEdgeToEdge(
    statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
    navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
)

/** Full-screen page with the system bars kept clear. */
@Composable
fun Modifier.page(): Modifier = this
    .fillMaxSize()
    .background(KeeperColors.night)
    .windowInsetsPadding(WindowInsets.safeDrawing)
    .padding(horizontal = 24.dp, vertical = 20.dp)

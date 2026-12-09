package com.odysseus.ui

import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
object OdysseusColors {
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
 * Everything else (switches, text field labels) follows Android's animation speed, which Odysseus
 * sets to zero for the whole phone.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OdysseusTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = OdysseusColors.accent,
            onPrimary = OdysseusColors.night,
            background = OdysseusColors.night,
            onBackground = OdysseusColors.ink,
            surface = OdysseusColors.panel,
            onSurface = OdysseusColors.ink,
            surfaceVariant = OdysseusColors.panel,
            onSurfaceVariant = OdysseusColors.dim,
            outline = OdysseusColors.line,
            error = OdysseusColors.fail,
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
fun ComponentActivity.odysseusEdgeToEdge() = enableEdgeToEdge(
    statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
    navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
)

/** Full-screen page with the system bars kept clear. */
@Composable
fun Modifier.page(): Modifier = this
    .fillMaxSize()
    .background(OdysseusColors.night)
    .windowInsetsPadding(WindowInsets.safeDrawing)
    .padding(horizontal = 24.dp, vertical = 20.dp)

/**
 * A page whose [bottom] sits at the foot of the screen when everything fits, and that scrolls as
 * one piece when it does not (a large font, the phone turned), so nothing is ever squeezed out.
 */
@Composable
fun FitOrScroll(
    scroll: ScrollState = rememberScrollState(),
    top: @Composable ColumnScope.() -> Unit,
    bottom: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(Modifier.page()) {
        Column(Modifier.verticalScroll(scroll).heightIn(min = maxHeight)) {
            top()
            Spacer(Modifier.weight(1f))
            bottom()
        }
    }
}

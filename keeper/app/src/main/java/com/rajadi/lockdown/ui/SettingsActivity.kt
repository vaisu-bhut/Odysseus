package com.rajadi.lockdown.ui

import android.app.admin.DevicePolicyManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rajadi.lockdown.BuildConfig
import com.rajadi.lockdown.admin.KeeperAdminReceiver
import com.rajadi.lockdown.firewall.FirewallConfig

/**
 * The only settings on the locked phone: volume, brightness, screen timeout.
 * Android's own Settings app cannot be opened while the phone is locked.
 */
class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keeperEdgeToEdge()
        setContent { KeeperTheme { SettingsScreen() } }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun SettingsScreen() {
        val audio = remember { getSystemService(AudioManager::class.java) }
        val dpm = remember { getSystemService(DevicePolicyManager::class.java) }
        val admin = remember { KeeperAdminReceiver.component(this) }
        val isOwner = remember { dpm.isDeviceOwnerApp(packageName) }

        Column(
            Modifier.page().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Settings", color = KeeperColors.ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(12.dp))

            VolumeSlider("Ringtone", audio, AudioManager.STREAM_RING)
            VolumeSlider("Media", audio, AudioManager.STREAM_MUSIC)
            VolumeSlider("Alarms", audio, AudioManager.STREAM_ALARM)

            if (isOwner) {
                var brightness by remember {
                    mutableFloatStateOf(Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128).toFloat())
                }
                Label("Brightness")
                Slider(
                    value = brightness,
                    onValueChange = { brightness = it },
                    onValueChangeFinished = {
                        runCatching {
                            dpm.setSystemSetting(admin, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL.toString())
                            dpm.setSystemSetting(admin, Settings.System.SCREEN_BRIGHTNESS, brightness.toInt().toString())
                        }
                    },
                    valueRange = 1f..255f,
                )

                var timeout by remember {
                    mutableIntStateOf(Settings.System.getInt(contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 30_000))
                }
                Label("Screen turns off after")
                // Wraps onto a second line with a large font instead of squeezing "2 min" apart.
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(15_000 to "15 s", 30_000 to "30 s", 60_000 to "1 min", 120_000 to "2 min").forEach { (ms, text) ->
                        FilterChip(
                            selected = timeout == ms,
                            onClick = {
                                if (runCatching { dpm.setSystemSetting(admin, Settings.System.SCREEN_OFF_TIMEOUT, ms.toString()) }.isSuccess) timeout = ms
                            },
                            label = { Text(text, maxLines = 1, softWrap = false) },
                        )
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
            // App names, not package names.
            val online = remember {
                FirewallConfig.load(this@SettingsActivity).map { pkg ->
                    runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
                }
            }
            Text(
                "Keeper ${BuildConfig.VERSION_NAME}  ·  Android ${Build.VERSION.RELEASE}",
                color = KeeperColors.dim,
                fontSize = 13.sp,
            )
            Text(
                if (online.isEmpty()) "No app can reach the internet." else "Internet: " + online.joinToString(),
                color = KeeperColors.dim,
                fontSize = 13.sp,
            )
        }
    }

    @Composable
    private fun VolumeSlider(label: String, audio: AudioManager, stream: Int) {
        val max = remember { audio.getStreamMaxVolume(stream).coerceAtLeast(1) }
        var value by remember { mutableFloatStateOf(audio.getStreamVolume(stream).toFloat()) }
        Label(label)
        Slider(
            value = value,
            onValueChange = { value = it },
            onValueChangeFinished = {
                // Changing the ringtone volume can be refused while Do Not Disturb is on: the
                // slider then goes back to what Android actually kept.
                runCatching { audio.setStreamVolume(stream, value.toInt(), 0) }
                value = audio.getStreamVolume(stream).toFloat()
            },
            valueRange = 0f..max.toFloat(),
            steps = (max - 1).coerceAtLeast(0),
        )
    }

    @Composable
    private fun Label(text: String) {
        Text(text, color = KeeperColors.ink, fontSize = 17.sp)
    }
}

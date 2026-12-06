package com.vani.app.ui

import android.provider.Settings
import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

val Accent = Color(0xFFB3202B)
val AccentBright = Color(0xFFEC3B46)

private val Dark = darkColorScheme(primary = Accent, onPrimary = Color.White, background = Color(0xFF050505), surface = Color(0xFF101010),
    surfaceVariant = Color(0x1AFFFFFF), onBackground = Color(0xFFECECEC), onSurface = Color(0xFFECECEC), onSurfaceVariant = Color(0xB8C8C8C8), secondary = AccentBright)
private val Light = lightColorScheme(primary = Accent, onPrimary = Color.White, background = Color(0xFFF6F3F4), surface = Color.White,
    surfaceVariant = Color(0x14000000), onBackground = Color(0xFF1A1416), onSurface = Color(0xFF1A1416), onSurfaceVariant = Color(0xFF6B6165), secondary = Color(0xFFC4161F))

@Composable fun VaniTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)

/** True when the user (or battery saver) asked for less motion. */
@Composable fun reducedMotion(): Boolean {
    val c = LocalContext.current
    val scale = remember { Settings.Global.getFloat(c.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) }
    val saver = remember { (c.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isPowerSaveMode }
    return scale == 0f || saver
}

package com.vani.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable fun Card2(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val m = modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surface).let { if (onClick != null) it.clickable(onClick = onClick) else it }
    Column(m.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable fun Pill(text: String, icon: ImageVector? = null, primary: Boolean = false, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val bg = if (primary) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
    val fg = if (primary) Color.White else MaterialTheme.colorScheme.onSurface
    Row(modifier.clip(RoundedCornerShape(999.dp)).background(bg.copy(alpha = bg.alpha * (if (enabled) 1f else .4f))).clickable(enabled = enabled, onClick = onClick)
        .padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
        if (icon != null) Icon(icon, null, Modifier.size(16.dp), tint = fg)
        Text(text, color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable fun Label(text: String) = Text(text.uppercase(), color = MaterialTheme.colorScheme.secondary, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
@Composable fun Muted(text: String, modifier: Modifier = Modifier) = Text(text, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, lineHeight = 16.sp)
@Composable fun Title(text: String, sub: String, trailing: @Composable () -> Unit = {}) =
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 16.dp, top = 8.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(text, fontSize = 24.sp, fontWeight = FontWeight.SemiBold); Muted(sub) }; trailing()
    }

@Composable fun Switch2(checked: Boolean, onChange: (Boolean) -> Unit) = Switch(checked, onChange, colors = SwitchDefaults.colors(checkedTrackColor = Accent, checkedThumbColor = Color.White,
    uncheckedBorderColor = Color.Transparent, checkedBorderColor = Color.Transparent, uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant))

@Composable fun IconBadge(icon: ImageVector, size: Int = 38) = Box(Modifier.size(size.dp).clip(RoundedCornerShape(12.dp)).background(Accent.copy(alpha = .14f)), Alignment.Center) { Icon(icon, null, tint = AccentBright, modifier = Modifier.size(20.dp)) }

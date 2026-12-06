package com.vani.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import java.text.DateFormat
import java.util.Date

@Composable fun HomeScreen(vm: HomeVm = hiltViewModel()) {
    val s by vm.state.collectAsState(); val runs by vm.runs.collectAsState(); val prefs by vm.prefs.collectAsState()
    var text by remember { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("Vani", fontSize = 24.sp, fontWeight = FontWeight.SemiBold); Muted("Say “Vani”, or use a trigger below") }
        item {
            Box(Modifier.fillMaxWidth().padding(top = 8.dp), Alignment.Center) {
                GeoRings(s.listening, AccentBright, 190.dp)
                Box(Modifier.size(78.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surface)
                    .clickable { if (s.listening) vm.controller.cancelListening() else vm.controller.startListening("Mic tap") }, Alignment.Center) {
                    Icon(if (s.listening) Icons.Outlined.GraphicEq else Icons.Outlined.Mic, "Microphone", tint = AccentBright, modifier = Modifier.size(34.dp))
                }
            }
        }
        item { Text(if (s.listening && s.heard.isNotBlank()) "“${s.heard}”" else s.status, Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp) }
        item {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(999.dp)).background(MaterialTheme.colorScheme.surface).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextField(text, { text = it }, Modifier.weight(1f), placeholder = { Text("Or type a command…") }, singleLine = true,
                    colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent, focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { if (text.isNotBlank()) { vm.controller.handle(text); text = "" } }))
                Pill("Go", primary = true, enabled = text.isNotBlank()) { vm.controller.handle(text); text = "" }
            }
        }
        item { Muted("Active triggers: " + listOfNotNull(
            if (prefs.wakeEnabled) "wake word" else null, if (prefs.volumeDoubleDown) "Volume Down ×2" else null, if (prefs.volumeUpDown) "Volume Up+Down" else null,
            if (prefs.floatingButton) "floating button" else null, "mic tap", "Quick Settings tile").joinToString() + ". The power button can’t be used: Android doesn’t let apps intercept it.") }

        s.error?.let { e -> item { Card2 { Text(e, color = AccentBright, fontSize = 13.sp); Pill("Dismiss") { vm.controller.clearError() } } } }
        if (s.thinking) item { Card2 { Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Accent); Spacer(Modifier.width(10.dp)); Text("Asking Gemini…") } } }
        s.pending?.let { p -> item { ApprovalCard(p, vm) } }
        if (s.log.isNotEmpty()) item {
            Card2 {
                Row(verticalAlignment = Alignment.CenterVertically) { Text("Live workflow", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f)); if (s.running) Pill("Stop", Icons.Outlined.Stop, primary = true) { vm.controller.stop() } }
                if (s.heard.isNotBlank()) Text("“${s.heard}”", color = Color(0xFFFFB020), fontSize = 12.sp)
                s.log.forEach { l -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(when (l.state) { 'v' -> "✓"; 'x' -> "✕"; '>' -> "▶"; else -> "○" }, color = when (l.state) { 'v' -> Color(0xFF3DDC84); 'x' -> AccentBright; '>' -> Color(0xFFFFB020); else -> MaterialTheme.colorScheme.onSurfaceVariant })
                    Text(l.text, fontSize = 13.sp, modifier = Modifier.weight(1f)) } }
            }
        }
        item { Text("Recent", fontWeight = FontWeight.SemiBold) }
                item {
                    val grouped = runs.fold(mutableListOf<Pair<com.vani.app.data.RunRow, Int>>()) { acc, r ->
                        val last = acc.lastOrNull()
                        if (last != null && last.first.title == r.title && last.first.detail == r.detail && last.first.ok == r.ok) {
                            acc[acc.lastIndex] = last.first to (last.second + 1)
                        } else if (acc.size < 8) {
                            acc += r to 1
                        }
                        acc
                    }
                    Card2 {
                        if (grouped.isEmpty()) Muted("No runs yet.")
                        else grouped.forEach { (r, count) ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(if (r.ok) "✓" else "✕", color = if (r.ok) Color(0xFF3DDC84) else AccentBright)
                                Column(Modifier.weight(1f)) {
                                    Text(if (count > 1) "${r.title} (×$count)" else r.title, fontSize = 13.sp)
                                    Muted(DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(r.at)) + " · " + r.detail)
                                }
                            }
                        }
                    }
                }
    }
}

@Composable private fun ApprovalCard(p: com.vani.app.assistant.Pending, vm: HomeVm) {
    val inputs = remember(p) { mutableStateMapOf<String, String>() }
    Card2 {
        Label(if (p.fromAi) "Gemini plan — review before running" else "Confirm")
        Text(p.title, fontWeight = FontWeight.SemiBold)
        if (p.risky.isNotEmpty()) Text("⚠ Contains risky words: ${p.risky.joinToString()}. Check every step.", color = Color(0xFFFFB020), fontSize = 12.sp)
        p.steps.forEachIndexed { i, st -> Text("${i + 1}. " + com.vani.app.executor.describeStep(com.vani.app.data.InputTemplate.apply(st, p.inputs)), fontSize = 12.sp) }
        p.missing.forEach { v -> OutlinedTextField(inputs[v] ?: "", { inputs[v] = it }, Modifier.fillMaxWidth(), label = { Text(v) }, singleLine = true, shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = Color.Transparent, focusedBorderColor = Accent)) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("Cancel", modifier = Modifier.weight(1f)) { vm.controller.reject() }
            Pill("Run", Icons.Outlined.PlayArrow, primary = true, enabled = p.missing.all { !inputs[it].isNullOrBlank() }, modifier = Modifier.weight(1f)) { vm.controller.approve(inputs.toMap()) }
        }
    }
}

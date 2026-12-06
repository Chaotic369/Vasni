package com.vani.app.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.vani.app.executor.describeStep
import java.text.DateFormat
import java.util.Date

private val suggestions = listOf("Create an action for an app", "Set silence to 2 seconds", "Which actions do I have?", "Switch model")

@Composable fun ChatScreen(vm: ChatVm = hiltViewModel()) {
    val msgs by vm.messages.collectAsState(); val typing by vm.typing.collectAsState(); val resolved by vm.resolved.collectAsState()
    var text by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    LaunchedEffect(msgs.size, typing) { val n = msgs.size + if (typing) 1 else 0; if (n > 0) list.animateScrollToItem(n - 1) }
    Column(Modifier.fillMaxSize().imePadding()) {
        Title("Ask Vani AI", "Gemini proposes · you approve") { if (msgs.isNotEmpty()) Pill("Clear") { vm.clear() } }
        LazyColumn(Modifier.weight(1f), list, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (msgs.isEmpty()) item { Muted("Ask me to build an action, change a setting, or explain what’s set up. Nothing is saved until you approve it.") }
            itemsIndexed(msgs) { _, m ->
                Column(Modifier.fillMaxWidth(), horizontalAlignment = if (m.fromUser) Alignment.End else Alignment.Start) {
                    Column(Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(20.dp)).background(if (m.fromUser) Accent else MaterialTheme.colorScheme.surface).padding(horizontal = 14.dp, vertical = 10.dp)) {
                        if (!m.fromUser) Text("VANI", color = AccentBright, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                        Text(m.text, color = if (m.fromUser) Color.White else if (m.error) AccentBright else MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
                        Text(DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(m.time)), fontSize = 10.sp, color = (if (m.fromUser) Color.White else MaterialTheme.colorScheme.onSurfaceVariant).copy(alpha = .6f), modifier = Modifier.align(Alignment.End))
                    }
                    m.proposals.forEach { p -> Spacer(Modifier.height(8.dp)); ProposalCard(p, resolved[p], vm) }
                }
            }
            if (typing) item { Row(Modifier.clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surface).padding(14.dp)) { TypingDots() } }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            suggestions.forEach { Pill(it) { vm.send(it) } }
        }
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(999.dp)).background(MaterialTheme.colorScheme.surface).padding(start = 6.dp, end = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            TextField(text, { text = it }, Modifier.weight(1f), placeholder = { Text("Tell AI what to create…") }, singleLine = true,
                colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent, focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { vm.send(text); text = "" }))
            Pill("Send", Icons.Outlined.Send, primary = true, enabled = text.isNotBlank() && !typing) { vm.send(text); text = "" }
        }
    }
}

@Composable private fun TypingDots() {
    val calm = reducedMotion(); val t = rememberInfiniteTransition(label = "dots")
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) { repeat(3) { i ->
        val a by t.animateFloat(.25f, 1f, infiniteRepeatable(tween(600, delayMillis = i * 150), RepeatMode.Reverse), label = "d$i")
        Box(Modifier.size(7.dp).clip(RoundedCornerShape(50)).background(AccentBright.copy(alpha = if (calm) .8f else a))) } }
}

@Composable private fun ProposalCard(p: Proposal, state: Int?, vm: ChatVm) = Card2(Modifier.widthIn(max = 320.dp)) {
    when (p) {
        is Proposal.NewAction -> { Label("Proposed action"); Text(p.action.name, fontWeight = FontWeight.SemiBold); Muted(p.action.packageName)
            p.action.steps.forEachIndexed { i, s -> Text("${i + 1}. " + describeStep(s), fontSize = 12.sp) } }
        is Proposal.Setting -> { Label("Proposed setting"); Text("${p.key} → ${p.value}") }
    }
    when (state) {
        1 -> Muted("Applied"); 2 -> Muted("Rejected")
        else -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Pill("Reject", modifier = Modifier.weight(1f)) { vm.reject(p) }; Pill("Approve", primary = true, modifier = Modifier.weight(1f)) { vm.approve(p) } }
    }
}

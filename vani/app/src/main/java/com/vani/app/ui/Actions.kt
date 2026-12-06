@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.vani.app.ui

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.graphics.drawable.toBitmap
import androidx.hilt.navigation.compose.hiltViewModel
import com.vani.app.VaniApp
import com.vani.app.data.*
import com.vani.app.data.Target
import com.vani.app.executor.VaniAccessibilityService
import com.vani.app.executor.describeStep
import kotlinx.coroutines.launch

private val fieldColors @Composable get() = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = Color.Transparent, focusedBorderColor = Accent,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant, focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant)

@Composable fun AppIcon(pkg: String, repoIcon: (String) -> android.graphics.drawable.Drawable?, size: Int = 46) {
    val bmp = remember(pkg) { runCatching { repoIcon(pkg)?.toBitmap(96, 96)?.asImageBitmap() }.getOrNull() }
    Box(Modifier.size(size.dp).clip(RoundedCornerShape(15.dp)), Alignment.Center) { if (bmp != null) Image(bmp, null, Modifier.fillMaxSize()) else Icon(Icons.Outlined.Android, null, tint = AccentBright) }
}

@Composable fun ActionsScreen(vm: ActionsVm = hiltViewModel()) {
    val apps by vm.apps.collectAsState(); val actions by vm.actions.collectAsState(); val aliases by vm.aliases.collectAsState()
    val msg by vm.message.collectAsState(); val review by vm.recorder.review.collectAsState()
    var q by remember { mutableStateOf("") }; var expanded by remember { mutableStateOf<String?>(null) }
    var picker by remember { mutableStateOf(false) }; var runSheet by remember { mutableStateOf<ActionDef?>(null) }
    var editing by remember { mutableStateOf<Pair<AppDef, ActionDef?>?>(null) }
    val filtered = apps.filter { a -> q.isBlank() || a.label.contains(q, true) || a.packageName.contains(q, true) || actions.any { it.packageName == a.packageName && it.name.contains(q, true) } }
    Column(Modifier.fillMaxSize()) {
        Title("Apps & Actions", "Tap an action to review it, or set one up")
        OutlinedTextField(q, { q = it }, Modifier.padding(horizontal = 16.dp).fillMaxWidth(), placeholder = { Text("Search app, package or action") }, singleLine = true, shape = RoundedCornerShape(16.dp), colors = fieldColors)
        msg?.let { Muted(it, Modifier.padding(16.dp, 4.dp)) }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (apps.isEmpty()) item { Card2 { Text("No apps yet", fontWeight = FontWeight.SemiBold); Muted("Add an installed app, or type a package name for a debug build."); Pill("Add app", Icons.Outlined.Add, primary = true) { picker = true } } }
                    items(filtered, key = { it.packageName }) { app ->
                AppCard(app, actions.filter { it.packageName == app.packageName }, aliases, expanded == app.packageName, vm,
                    onToggle = { expanded = if (expanded == app.packageName) null else app.packageName },
                    onAction = { a -> if (a.isDefined) runSheet = a else editing = app to a }, onNew = { editing = app to null })
            }
        }
        Box(Modifier.padding(16.dp, 8.dp)) { Pill("Add app", Icons.Outlined.Add, primary = true, modifier = Modifier.fillMaxWidth()) { picker = true } }
    }
    if (picker) AppPicker(vm, { picker = false })
    runSheet?.let { a -> RunSheet(a, vm, { runSheet = null }, { runSheet = null; editing = apps.first { it.packageName == a.packageName } to a }) }
    editing?.let { (app, a) -> StepEditor(app, a, null, vm) { editing = null } }
    // After the floating recorder bubble is tapped, show the review sheet.
    review?.let { pkg -> val app = apps.firstOrNull { it.packageName == pkg } ?: AppDef(pkg, pkg)
        StepEditor(app, null, vm.recorder.steps.value, vm) { vm.recorder.review.value = null } }
}

@Composable private fun AppCard(app: AppDef, acts: List<ActionDef>, aliases: List<ContactAlias>, open: Boolean, vm: ActionsVm, onToggle: () -> Unit, onAction: (ActionDef) -> Unit, onNew: () -> Unit) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    var confirmRemove by remember { mutableStateOf(false) }; var aiBusy by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surface)) {
        Row(Modifier.clickable(onClick = onToggle).padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AppIcon(app.packageName, vm.repo::iconFor)
            Column(Modifier.weight(1f)) { Text(app.label, fontWeight = FontWeight.SemiBold, maxLines = 1); Text(app.packageName, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 15.sp) }
            Box(Modifier.clip(RoundedCornerShape(999.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 9.dp, vertical = 4.dp)) { Text("${acts.size}", fontWeight = FontWeight.Bold, fontSize = 12.sp) }
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (open) Column(Modifier.padding(14.dp, 0.dp, 14.dp, 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Label("Actions")
            // simple 2-column grid that reflows to 1 column on narrow screens
            BoxWithConstraints { val cols = if (maxWidth < 300.dp) 1 else 2
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { (acts + null).chunked(cols).forEach { row -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { row.forEach { a ->
                    Row(Modifier.weight(1f).heightIn(min = 46.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant).clickable { if (a == null) onNew() else onAction(a) }.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(if (a == null) Icons.Outlined.Add else if (a.isDefined) Icons.Outlined.PlayArrow else Icons.Outlined.Build, null, Modifier.size(14.dp), tint = AccentBright)
                        Column { Text(a?.name ?: "New action", fontSize = 13.sp, lineHeight = 16.sp); if (a != null && !a.isDefined) Muted("Set up") }
                    } }; repeat(cols - row.size) { Spacer(Modifier.weight(1f)) } } } } }
            ContactsSection(aliases, vm)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("Record", Icons.Outlined.FiberManualRecord, primary = true, modifier = Modifier.weight(1f)) {
                    if (VaniAccessibilityService.instance == null) { vm.message.value = "Turn on the accessibility service first (Settings > Permissions)." } else {
                        val rec = vm.recorder; val overlay = VaniApp.get(ctx).overlay
                        rec.start(app.packageName)
                        overlay.showRecorder(onStop = { rec.stop(); overlay.hideRecorder(); rec.review.value = app.packageName
                            ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }, countText = { "${rec.steps.value.size} steps" })
                        scope.launch { rec.steps.collect { overlay.updateRecorder("${it.size} steps") } }
                        vm.repo.launchIntent(app.packageName)?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } ?: run { vm.message.value = "${app.label} has no launcher activity; interact with it manually." }
                    }
                }
                Pill(if (aiBusy) "Thinking…" else "Ask AI", Icons.Outlined.AutoAwesome, enabled = !aiBusy, modifier = Modifier.weight(1f)) { onNew() }
            }
            Pill(if (confirmRemove) "Tap again to remove ${app.label} and its actions" else "Remove", Icons.Outlined.Delete, modifier = Modifier.fillMaxWidth()) {
                if (confirmRemove) vm.removeApp(app.packageName) else { confirmRemove = true; scope.launch { kotlinx.coroutines.delay(3500); confirmRemove = false } }
            }
        }
    }
}

@Composable private fun ContactsSection(aliases: List<ContactAlias>, vm: ActionsVm) {
    var q by remember { mutableStateOf("") }; val results by vm.contactResults.collectAsState(); var alias by remember { mutableStateOf("") }
    Label("Contacts · “Vani, call <name>”")
    aliases.forEach { a -> Row(verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) { Text("“${a.alias}” → ${a.contactName}", fontSize = 13.sp); Muted(a.number) }
        IconButton({ vm.deleteAlias(a.alias) }) { Icon(Icons.Outlined.Close, "Delete shortcut") } } }
    OutlinedTextField(q, { q = it; vm.searchContacts(it) }, Modifier.fillMaxWidth(), placeholder = { Text("Search device contacts") }, singleLine = true, shape = RoundedCornerShape(14.dp), colors = fieldColors)
    if (q.isNotBlank() && results.isEmpty()) Muted("No matches (or contacts permission not granted).")
    if (results.isNotEmpty()) OutlinedTextField(alias, { alias = it }, Modifier.fillMaxWidth(), placeholder = { Text("Spoken name, e.g. mom (default: contact name)") }, singleLine = true, shape = RoundedCornerShape(14.dp), colors = fieldColors)
    results.forEach { c -> Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { vm.saveAlias(ContactAlias(alias.ifBlank { c.name }.lowercase(), c.name, c.number)); q = ""; alias = ""; vm.contactResults.value = emptyList() }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(c.name, fontSize = 13.sp); Muted(c.number) }; Icon(Icons.Outlined.Add, null, tint = AccentBright) } }
}

@Composable private fun AppPicker(vm: ActionsVm, onClose: () -> Unit) {
    var q by remember { mutableStateOf("") }; var pkg by remember { mutableStateOf("") }
    val installed = remember { vm.repo.installedApps() }
    Dialog(onClose) {
        Column(Modifier.fillMaxWidth().heightIn(max = 560.dp).clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { Text("Installed apps", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f)); Pill("Close") { onClose() } }
            OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth(), placeholder = { Text("Search name or package") }, singleLine = true, shape = RoundedCornerShape(14.dp), colors = fieldColors)
            LazyColumn(Modifier.weight(1f, fill = false)) { items(installed.filter { q.isBlank() || it.label.contains(q, true) || it.packageName.contains(q, true) }, key = { it.packageName }) { a ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { vm.addApp(a.packageName, a.label, false); onClose() }.padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AppIcon(a.packageName, vm.repo::iconFor, 38); Column(Modifier.weight(1f)) { Text(a.label, maxLines = 1); Text(a.packageName, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant) } } } }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(pkg, { pkg = it }, Modifier.weight(1f), placeholder = { Text("Not listed? Package name") }, singleLine = true, shape = RoundedCornerShape(14.dp), colors = fieldColors)
                Pill("Add", primary = true, enabled = pkg.contains('.')) { vm.addApp(pkg, pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }, true); onClose() } }
        }
    }
}

/** Shows steps and inputs for a defined action. Run stays disabled until every {input} is filled. Never runs on a plain tap. */
@Composable private fun RunSheet(a: ActionDef, vm: ActionsVm, onClose: () -> Unit, onEdit: () -> Unit) {
    val inputs = remember { mutableStateMapOf<String, String>() }; val prefs by vm.settings.prefs.collectAsState(Prefs())
    val risky = if (prefs.confirmRisky) Safety.riskyWords(a.name, a.steps) else emptyList(); var confirmed by remember { mutableStateOf(false) }
    Dialog(onClose) { Column(Modifier.fillMaxWidth().heightIn(max = 600.dp).clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(a.name, fontWeight = FontWeight.SemiBold, fontSize = 18.sp); Label("Steps")
        LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(4.dp)) { items(a.steps.withIndex().toList()) { (i, s) -> Text("${i + 1}. ${describeStep(s)}", fontSize = 12.sp) } }
        a.inputs.forEach { v -> OutlinedTextField(inputs[v] ?: "", { inputs[v] = it }, Modifier.fillMaxWidth(), label = { Text(v) }, singleLine = true, shape = RoundedCornerShape(14.dp), colors = fieldColors) }
        if (risky.isNotEmpty()) Row(Modifier.clickable { confirmed = !confirmed }, verticalAlignment = Alignment.CenterVertically) { Checkbox(confirmed, { confirmed = it }); Text("This looks like: ${risky.joinToString()}. I confirm.", fontSize = 12.sp, color = Color(0xFFFFB020)) }
        val ready = a.inputs.all { !inputs[it].isNullOrBlank() } && (risky.isEmpty() || confirmed)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Pill("Edit", Icons.Outlined.Edit, modifier = Modifier.weight(1f)) { onEdit() }; Pill("Run", Icons.Outlined.PlayArrow, primary = true, enabled = ready, modifier = Modifier.weight(1f)) { vm.runApproved(a.name, a.steps, inputs.toMap()); onClose() } }
        Pill("Close", modifier = Modifier.fillMaxWidth()) { onClose() }
    } }
}

/** Build / review / edit typed steps. Used for new actions, "Set up", Ask AI drafts and recorder review. */
@Composable private fun StepEditor(app: AppDef, existing: ActionDef?, recorded: List<Step>?, vm: ActionsVm, onClose: () -> Unit) {
    var name by remember { mutableStateOf(existing?.name ?: "") }
    val steps = remember { mutableStateListOf<Step>().apply { addAll(existing?.steps ?: recorded ?: emptyList()) } }
    val scope = rememberCoroutineScope(); var results by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var aiPrompt by remember { mutableStateOf("") }; var aiMsg by remember { mutableStateOf<String?>(null) }; var aiBusy by remember { mutableStateOf(false) }
    Dialog(onClose) { LazyColumn(Modifier.fillMaxWidth().heightIn(max = 640.dp).clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text(if (recorded != null) "Review recording" else "Action for ${app.label}", fontWeight = FontWeight.SemiBold, fontSize = 18.sp) }
        item { OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Action name") }, singleLine = true, shape = RoundedCornerShape(14.dp), colors = fieldColors)
            Muted("Use {name} inside text to make an input that is asked for each run.") }
        itemsIndexed2(steps) { i, s ->
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                var open by remember { mutableStateOf(false) }
                Row(verticalAlignment = Alignment.CenterVertically) { Text("${i + 1}. ${s.type.label}", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    IconButton({ if (i > 0) { val t = steps[i]; steps[i] = steps[i - 1]; steps[i - 1] = t } }, Modifier.size(32.dp)) { Icon(Icons.Outlined.ArrowUpward, "Move up") }
                    IconButton({ if (i < steps.lastIndex) { val t = steps[i]; steps[i] = steps[i + 1]; steps[i + 1] = t } }, Modifier.size(32.dp)) { Icon(Icons.Outlined.ArrowDownward, "Move down") }
                    IconButton({ steps.removeAt(i) }, Modifier.size(32.dp)) { Icon(Icons.Outlined.Delete, "Delete step") } }
                Text(describeStep(s), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { Pill("Test", Icons.Outlined.PlayArrow) { scope.launch { results = results + (i to vm.testStep(InputTemplate.apply(s, emptyMap()))) } }; Pill(if (open) "Hide" else "Edit") { open = !open } }
                results[i]?.let { Text(it, fontSize = 12.sp, color = if (it.startsWith("OK")) Color(0xFF3DDC84) else AccentBright) }
                if (open) StepFields(s) { steps[i] = it }
            }
        }
        item { Label("Add step"); FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            StepType.entries.forEach { t -> Pill(t.label) { steps += when (t) { StepType.LAUNCH -> Step(t, value = app.packageName); StepType.SCROLL, StepType.SWIPE -> Step(t, value = "down"); StepType.WAIT -> Step(t, value = "1000"); StepType.BACK, StepType.SUBMIT -> Step(t); StepType.OPEN_URL -> Step(t, value = "https://"); StepType.WEB_SEARCH -> Step(t, value = ""); else -> Step(t, Target(text = "")) } } } } }
        if (recorded == null) item { Label("Draft with AI"); OutlinedTextField(aiPrompt, { aiPrompt = it }, Modifier.fillMaxWidth(), placeholder = { Text("Describe what it should do") }, shape = RoundedCornerShape(14.dp), colors = fieldColors)
            Pill(if (aiBusy) "Thinking…" else "Ask AI for steps", Icons.Outlined.AutoAwesome, enabled = !aiBusy && aiPrompt.isNotBlank()) { aiBusy = true; scope.launch { vm.draftWithAi(app, aiPrompt).onSuccess { steps.clear(); steps.addAll(it); aiMsg = "Draft added. Review every step before saving." }.onFailure { aiMsg = it.message }; aiBusy = false } }
            aiMsg?.let { Muted(it) } }
        item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Pill("Discard", modifier = Modifier.weight(1f)) { onClose() }
            Pill("Save", primary = true, enabled = name.isNotBlank() && steps.isNotEmpty(), modifier = Modifier.weight(1f)) { vm.saveAction((existing ?: ActionDef(packageName = app.packageName, name = name)).copy(name = name.trim(), steps = steps.toList())); onClose() } } }
    } }
}

private fun <T> androidx.compose.foundation.lazy.LazyListScope.itemsIndexed2(l: List<T>, c: @Composable (Int, T) -> Unit) { items(l.size) { c(it, l[it]) } }

@Composable private fun StepFields(s: Step, onChange: (Step) -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    fun f(label: String, v: String, set: (String) -> Unit) = @Composable { OutlinedTextField(v, set, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true, shape = RoundedCornerShape(12.dp), colors = fieldColors) }
    if (s.type in listOf(StepType.TAP, StepType.LONG_PRESS, StepType.SET_TEXT)) {
        val t = s.target ?: Target()
        f("View id (e.g. com.app:id/send)", t.viewId ?: "") { onChange(s.copy(target = t.copy(viewId = it.ifBlank { null }))) }()
        f("Text on element", t.text ?: "") { onChange(s.copy(target = t.copy(text = it.ifBlank { null }))) }()
        f("Content description", t.contentDesc ?: "") { onChange(s.copy(target = t.copy(contentDesc = it.ifBlank { null }))) }()
    }
    if (s.type != StepType.BACK && s.type != StepType.SUBMIT && s.type != StepType.TAP && s.type != StepType.LONG_PRESS) f(when (s.type) { StepType.LAUNCH -> "Package"; StepType.SET_TEXT -> "Text (use {name} for inputs)"; StepType.WAIT -> "Milliseconds"; StepType.OPEN_URL -> "Web address"; StepType.WEB_SEARCH -> "Search query (use {name} for inputs)"; StepType.PINCH -> "in (zoom in) / out (zoom out)"; StepType.SELECT_TEXT -> "all / range:text / start / end / copy / cut / paste / clear"; StepType.GLOBAL -> "home / recents / notifications / quick_settings / lock_screen / screenshot"; StepType.SYSTEM -> "key=value, e.g. brightness=50, volume=music:7, flashlight=on"; else -> "up / down / left / right" }, s.value ?: "") { onChange(s.copy(value = it)) }()
    f("Timeout (ms)", s.timeoutMs.toString()) { onChange(s.copy(timeoutMs = it.toLongOrNull()?.coerceIn(500, 60000) ?: s.timeoutMs)) }()
    f("Retries", s.retries.toString()) { onChange(s.copy(retries = it.toIntOrNull()?.coerceIn(0, 5) ?: s.retries)) }()
}

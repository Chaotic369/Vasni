package com.vani.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.vani.app.BuildConfig
import com.vani.app.VaniApp
import com.vani.app.assistant.WakeWordService
import com.vani.app.executor.VaniAccessibilityService
import kotlinx.coroutines.launch
import java.io.File

private val fc @Composable get() = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = Color.Transparent, focusedBorderColor = Accent,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant, focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant)

@Composable private fun Section(title: String, icon: ImageVector, startOpen: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable(title) { mutableStateOf(startOpen) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surface)) {
        Row(Modifier.clickable { open = !open }.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            IconBadge(icon); Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (open) Column(Modifier.padding(14.dp, 0.dp, 14.dp, 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}
@Composable private fun ToggleRow(text: String, sub: String? = null, v: Boolean, on: (Boolean) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) { Text(text); sub?.let { Muted(it) } }; Switch2(v, on) }

@Composable fun SettingsScreen(vm: SettingsVm = hiltViewModel()) {
    val p by vm.prefs.collectAsState(); val status by vm.keyStatus.collectAsState(); val models by vm.models.collectAsState(); val busy by vm.busy.collectAsState()
    val ctx = LocalContext.current; val scope = rememberCoroutineScope(); val app = remember { VaniApp.get(ctx) }
    var key by remember { mutableStateOf("") }; var pico by remember { mutableStateOf("") }; var silence by remember(p.silenceSec) { mutableFloatStateOf(p.silenceSec) }
    var ddOpen by remember { mutableStateOf(false) }; var demo by remember { mutableStateOf(false) }; var info by remember { mutableStateOf<String?>(null) }
    val pickPpn = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch { runCatching { val f = File(ctx.filesDir, "vani_wake.ppn"); ctx.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { o -> i.copyTo(o) } }; vm.settings.setWakeModel(f.absolutePath); info = "Wake word file imported." }.onFailure { info = "Import failed: ${it.message}" } } }
    val exportL = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri -> if (uri != null) scope.launch { runCatching { val t = app.repo.exportJson(); ctx.contentResolver.openOutputStream(uri)!!.use { it.write(t.toByteArray()) }; info = "Exported." }.onFailure { info = "Export failed: ${it.message}" } } }
    val importL = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) scope.launch { info = runCatching { app.repo.importJson(ctx.contentResolver.openInputStream(uri)!!.bufferedReader().readText()) }.getOrElse { "Import failed: ${it.message}" } } }

    if (demo) HtmlDemo { demo = false }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp, 0.dp, 16.dp, 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Title("Settings", "Wake, triggers & permissions") }
        info?.let { item { Muted(it) } }
        item { Section("Gemini", Icons.Outlined.AutoAwesome, true) {
            OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), placeholder = { Text(if (p.hasGeminiKey) "Key saved (encrypted). Paste to replace." else "Paste your API key") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), shape = RoundedCornerShape(14.dp), colors = fc)
            Row(verticalAlignment = Alignment.CenterVertically) { Muted(status, Modifier.weight(1f)); Pill(if (busy) "Testing…" else "Save & test", primary = true, enabled = key.isNotBlank() && !busy) { vm.saveAndTest(key); key = "" } }
            Label("Model")
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant).clickable { ddOpen = !ddOpen; if (ddOpen && models.isEmpty() && p.hasGeminiKey) vm.refreshModels() }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(p.model, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f)); Icon(if (ddOpen) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null) }
            if (ddOpen) Column(Modifier.clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(6.dp).heightIn(max = 300.dp)) {
                val list = models.ifEmpty { listOf(com.vani.app.gemini.ModelInfo(p.model, p.model, "Load the real list by saving your key, then reopen this menu.")) }
                LazyColumn { items(list, key = { it.id }) { m -> Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (m.id == p.model) Accent.copy(alpha = .14f) else Color.Transparent).clickable { scope.launch { vm.settings.setModel(m.id) }; ddOpen = false }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(m.id, fontSize = 13.sp, fontWeight = FontWeight.SemiBold); Muted(m.description.take(140)) }; if (m.id == p.model) Icon(Icons.Outlined.Check, null, tint = AccentBright) } } } }
            Muted("The model list comes from the live ListModels call. Free-tier limits differ per model and change; check ai.google.dev/gemini-api/docs/rate-limits and aistudio.google.com for yours. Rate-limit errors are shown in chat and on Home.")
        } }
        item { Section("Voice", Icons.Outlined.Mic) {
            ToggleRow("Turbo steps (safety switch)", "Cuts pauses between action steps and skips waiting for the screen to settle. Turn off if taps miss or land too early", p.turboSteps) { scope.launch { vm.settings.setTurbo(it) } }
            ToggleRow("Only act when I say \"Vani\"", "Stays on, but ignores everything that does not start with Vani", p.vaniFirst) { scope.launch { vm.settings.setVaniFirst(it) } }
            Row { Text("Silence before action", Modifier.weight(1f)); Muted(if (silence < 0.05f) "Instant" else "%.1f s".format(silence)) }
            Slider(silence, { silence = it }, valueRange = 0f..10f, onValueChangeFinished = { scope.launch { vm.settings.setSilence((silence * 10).toInt() / 10f) } }, colors = SliderDefaults.colors(thumbColor = AccentBright, activeTrackColor = Accent))
            Muted("How long Vani waits after you stop speaking before acting. Speaking again restarts the timer. Vani uses its own timer because many recognizers ignore silence settings. 0 = Instant: no wait at all, Vani acts the moment the recognizer hears you stop (fastest, but may cut off long sentences).")
        } }
        item { Section("Wake word", Icons.Outlined.GraphicEq) {
            ToggleRow("Listen for “Vani”", "Foreground service, on-device (Picovoice Porcupine)", p.wakeEnabled) { on -> scope.launch { vm.settings.setWake(on) }; if (on) WakeWordService.start(ctx) else WakeWordService.stop(ctx) }
            Muted("Status: " + if (p.hasPicoKey && p.wakeModelPath.isNotBlank()) "key and model present" else "needs ${if (!p.hasPicoKey) "AccessKey " else ""}${if (p.wakeModelPath.isBlank()) "keyword file (.ppn)" else ""}")
            OutlinedTextField(pico, { pico = it }, Modifier.fillMaxWidth(), placeholder = { Text(if (p.hasPicoKey) "AccessKey saved. Paste to replace." else "Picovoice AccessKey") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), shape = RoundedCornerShape(14.dp), colors = fc)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Pill("Save key", enabled = pico.isNotBlank(), modifier = Modifier.weight(1f)) { vm.savePico(pico); pico = "" }; Pill("Import .ppn", Icons.Outlined.UploadFile, modifier = Modifier.weight(1f)) { pickPpn.launch(arrayOf("*/*")) } }
            var s by remember(p.wakeSensitivity) { mutableFloatStateOf(p.wakeSensitivity) }
            Row { Text("Sensitivity", Modifier.weight(1f)); Muted("%.2f".format(s)) }
            Slider(s, { s = it }, valueRange = 0f..1f, onValueChangeFinished = { scope.launch { vm.settings.setSens(s) } }, colors = SliderDefaults.colors(thumbColor = AccentBright, activeTrackColor = Accent))
            Muted("How “Vani” is trained: Vani cannot ship a ready-made “Vani” model. Porcupine wake words are trained by Picovoice: (1) create a free account at console.picovoice.ai and copy your AccessKey; (2) open Porcupine, choose English, type “Vani”, train it and download the model for Android (.ppn); (3) import it here. Changing the word (e.g. “Vaani”) means training and importing a new .ppn. Free keys have usage limits set by Picovoice. Other triggers keep working without this.")
        } }
        item { Section("Triggers", Icons.Outlined.TouchApp) {
            ToggleRow("Volume Down ×2", "Needs the accessibility service", p.volumeDoubleDown) { scope.launch { vm.settings.setVolDD(it) } }
            ToggleRow("Volume Up then Down", "Needs the accessibility service", p.volumeUpDown) { scope.launch { vm.settings.setVolUD(it) } }
            ToggleRow("Floating mic button", "Shown over other apps", p.floatingButton) { on -> scope.launch { vm.settings.setFloat(on) }; app.overlay.showFloatingButton(on) }
            Pill("Set Vani as default assistant", Icons.Outlined.Assistant, modifier = Modifier.fillMaxWidth()) { ctx.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            Muted("Quick Settings tile: edit your tiles and add “Vani”. Power button: Android does not let apps intercept or detect it, so it can’t be a trigger. The system long-press-power assistant gesture works only after Vani is your default digital assistant.")
        } }
        item { Section("Tasker / MacroDroid", Icons.Outlined.TouchApp) {
                    ToggleRow("Allow external triggers", "Lets Tasker, MacroDroid or other apps run your saved actions", p.externalTriggers) { scope.launch { vm.settings.setExternal(it) } }
                    Muted("Send a broadcast Intent. Action: com.vani.app.RUN_ACTION · Package: com.vani.app · Class: com.vani.app.assistant.TriggerReceiver · Extra action_name = exact name of a saved action · Extra inputs = values for {variables} as name=value pairs separated by commas (for example contact=Mom,text=Hi). Actions with missing inputs or risky steps still wait for your approval in the app.")
                } }
                item { Section("Permissions", Icons.Outlined.Shield, true) { PermissionList() } }
        item { Section("Safety", Icons.Outlined.GppGood) {
            ToggleRow("Confirm risky actions", "Delete, send, pay, uninstall, clear data", p.confirmRisky) { scope.launch { vm.settings.setConfirm(it) } }
            Muted("Screen text and notifications are only ever treated as data, never as instructions for the AI. Typed passwords are never recorded or logged.")
        } }
        item { Section("Data", Icons.Outlined.Folder) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Pill("Export JSON", modifier = Modifier.weight(1f)) { exportL.launch("vani-export.json") }; Pill("Import JSON", modifier = Modifier.weight(1f)) { importL.launch(arrayOf("application/json", "text/plain")) } }
            Muted("Versioned export (version 1) of apps, actions and contact shortcuts. API keys are never exported.")
            Pill("Clear history", modifier = Modifier.fillMaxWidth()) { scope.launch { app.repo.clearRuns() } }
        } }
        item { Section("UI demo (HTML)", Icons.Outlined.Preview) {
            Pill("Open HTML UI demo", Icons.Outlined.Preview, primary = true, modifier = Modifier.fillMaxWidth()) { demo = true }
            Muted("Shows the original HTML design inside the app so you can compare it with the native screens. The HTML file is in the repo at design/vani-ui-demo.html and in app/src/main/assets/ui-demo.html. It is a reference only; the real screens are Jetpack Compose.")
        } }
        item { Section("About this build", Icons.Outlined.Info) {
            Muted("Flavor: " + if (BuildConfig.ALL_PACKAGES) "personal (declares QUERY_ALL_PACKAGES so every installed app is listed; not allowed on Google Play)" else "play (no QUERY_ALL_PACKAGES; only launcher apps are visible). Accessibility automation on Google Play must be disclosed and justified; apps that use it for general automation can be rejected, so the personal build is the safe choice for sideloading.")
        } }
    }
}

private class Perm(val title: String, val why: String, val granted: (Context) -> Boolean, val request: ((Context, (String) -> Unit) -> Unit))

@Composable private fun PermissionList() {
    val ctx = LocalContext.current; var tick by remember { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) { val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }; owner.lifecycle.addObserver(o); onDispose { owner.lifecycle.removeObserver(o) } }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    fun sys(a: String, pkgUri: Boolean = false): (Context, (String) -> Unit) -> Unit = { c, _ -> c.startActivity(Intent(a).apply { if (pkgUri) data = Uri.parse("package:${c.packageName}") }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    fun rt(p: String): (Context, (String) -> Unit) -> Unit = { c, _ -> if (c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) c.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${c.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) else launcher.launch(p) }
    fun has(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    val core = listOf(
        Perm("Accessibility service", "Performs and records taps, typing and scrolling; volume-key trigger.", { c -> VaniAccessibilityService.connected }, sys(Settings.ACTION_ACCESSIBILITY_SETTINGS)),
        Perm("Display over other apps", "Optional: floating mic button when the accessibility service is off. The status pill and recorder bubble use the accessibility overlay.", { c -> Settings.canDrawOverlays(c) }, sys(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, true)),
        Perm("Microphone", "Listen for commands and the wake word.", { c -> has(c, Manifest.permission.RECORD_AUDIO) }, rt(Manifest.permission.RECORD_AUDIO)),
        Perm("Notifications", "Required to show the wake-word service notification.", { c -> Build.VERSION.SDK_INT < 33 || has(c, Manifest.permission.POST_NOTIFICATIONS) }, rt(Manifest.permission.POST_NOTIFICATIONS)),
        Perm("Battery optimisation exemption", "Keeps the wake-word service alive in the background.", { c -> (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(c.packageName) }, { c, _ -> c.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${c.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }),
    )
    val onDemand = listOf(
        Perm("Contacts", "Search your contacts to create spoken shortcuts.", { c -> has(c, Manifest.permission.READ_CONTACTS) }, rt(Manifest.permission.READ_CONTACTS)),
        Perm("Phone", "Place calls directly for “call mom”. Without it Vani opens the dialer instead.", { c -> has(c, Manifest.permission.CALL_PHONE) }, rt(Manifest.permission.CALL_PHONE)),
    )
    key(tick) {
        Label("Core"); core.forEach { PermRow(it, ctx) }
        Label("When a feature needs it"); onDemand.forEach { PermRow(it, ctx) }
        Muted("SMS, call log, media, camera, location, nearby devices, calendar, notification access, Do Not Disturb, system settings, usage access and exact alarms are not requested because this version has no feature that uses them (permissions are declared only when code uses them).")
    }
}

@Composable private fun PermRow(p: Perm, ctx: Context) {
    val ok = p.granted(ctx)
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) { Text(p.title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp); Muted(p.why) }
        Pill(if (ok) "Granted" else "Grant", if (ok) Icons.Outlined.Check else null, primary = !ok) { p.request(ctx) {} }
    }
}

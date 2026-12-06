package com.vani.app.assistant

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.content.ContentUris
import android.provider.ContactsContract
import android.provider.MediaStore
import com.vani.app.data.*
import com.vani.app.data.Target
import com.vani.app.executor.*
import com.vani.app.gemini.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class LogLine(val text: String, val state: Char /* ' ' pending, '>' running, 'v' ok, 'x' failed */)

/** A step list waiting for user approval before it runs (AI plans, risky actions, missing inputs). */
data class Pending(val title: String, val steps: List<Step>, val inputs: Map<String, String>, val missing: List<String>, val fromAi: Boolean, val risky: List<String>, val launch: Intent? = null)

data class AssistantState(
    val listening: Boolean = false, val heard: String = "", val status: String = "Idle · tap the mic or use a trigger",
    val thinking: Boolean = false, val running: Boolean = false, val log: List<LogLine> = emptyList(),
    val pending: Pending? = null, val error: String? = null, val level: Float = 0f,
)

class Controller(private val ctx: Context, private val repo: Repo, private val settings: SettingsRepo, private val gemini: GeminiClient) {
    private val handler = CoroutineExceptionHandler { _, e ->
        android.util.Log.e("Vani", "Controller error", e)
        _state.update { it.copy(listening = false, thinking = false, running = false, status = "Idle", error = "Internal error: ${e.javaClass.simpleName}: ${e.message}") }
        onStatus?.invoke(null); onWakeResume?.invoke()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + handler)
    private val speech = Speech(ctx)
    private val _state = MutableStateFlow(AssistantState())
    val state: StateFlow<AssistantState> = _state
    private var runJob: Job? = null
    var onWakeResume: (() -> Unit)? = null     // lets WakeWordService re-open the mic afterwards
    var onWakePause: (() -> Unit)? = null
    var onStatus: ((String?) -> Unit)? = null  // floating pill

    private fun set(f: (AssistantState) -> AssistantState) = _state.update(f)

    fun startListening(source: String) {
        if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            set { it.copy(error = "Microphone permission is missing. Grant it in Settings > Permissions.") }; return
        }
        scope.launch {
            val silence = settings.prefs.first().silenceSec
            onWakePause?.invoke()
            set { it.copy(listening = true, heard = "", error = null, status = "Listening… ($source)", pending = null) }
            onStatus?.invoke("Listening…")
            speech.start(silence, object : Speech.Cb {
                override fun onPartial(text: String) = set { it.copy(heard = text) }
                override fun onLevel(rms: Float) = set { it.copy(level = rms) }
                override fun onFinal(text: String) { set { it.copy(listening = false, heard = text) }; onWakeResume?.invoke(); handle(text) }
                override fun onError(msg: String) { set { it.copy(listening = false, error = msg, status = "Idle") }; onStatus?.invoke(null); onWakeResume?.invoke() }
            })
        }
    }
    fun cancelListening() { speech.stop(); set { it.copy(listening = false, status = "Idle") }; onStatus?.invoke(null); onWakeResume?.invoke() }

    /** Entry point for voice and typed commands. Local first; Gemini only when nothing local matches. */
    fun handle(command: String) {
        scope.launch {
            set { it.copy(heard = command, error = null, status = "Understanding…", log = emptyList()) }
            val (apps, actions, aliases) = repo.snapshot()
            when (val m = IntentMatcher(apps, actions, aliases).match(command)) {
                is LocalIntent.RunAction -> stage(m.action.name, m.action.steps, m.inputs, m.action, false)
                is LocalIntent.NeedInputs -> stage(m.action.name, m.action.steps, m.known, m.action, false)
                is LocalIntent.NeedsSetup -> set { it.copy(status = "Idle", error = "“${m.action.name}” has no steps yet. Open Actions and tap Set up.") }
                is LocalIntent.OpenApp -> stage("Open ${m.app.label}", listOf(Step(StepType.LAUNCH, value = m.app.packageName)), emptyMap(), null, false)
                is LocalIntent.CallContact -> call(m.alias)
                is LocalIntent.Message -> sendMessage(m.rest, m.packageName, aliases)
                                is LocalIntent.SendMedia -> sendMedia(m.kind, m.rest, aliases)
                                is LocalIntent.Email -> sendEmail(m.rest)
                is LocalIntent.Control -> when (m.tool) {
                    "global_action" -> stage(m.say.trimEnd('.'), listOf(Step(StepType.GLOBAL, value = m.args["action"], retries = 0)), emptyMap(), null, false)
                    "system_action" -> stage(m.args["key"].orEmpty().replace('_', ' ').replaceFirstChar { it.uppercase() }, listOf(Step(StepType.SYSTEM, value = m.args["key"].orEmpty() + "=" + m.args["value"].orEmpty(), retries = 0)), emptyMap(), null, false)
                    "open_settings" -> stage("Open settings", listOf(Step(StepType.SYSTEM, value = "open_settings=" + m.args["page"].orEmpty(), retries = 0)), emptyMap(), null, false)
                    "save_contact" -> {
                        val sc = ContactBook.save(ctx, m.args["name"].orEmpty(), m.args["number"].orEmpty(), "", "")
                        if (sc.number.isNotBlank()) repo.saveAlias(ContactAlias(sc.name, sc.name, sc.number))
                        set { it.copy(status = "Saved ${sc.name}", error = null) }
                    }
                    "save_app_name" -> {
                        val al = m.args["alias"].orEmpty().trim(); val q = m.args["appName"].orEmpty().trim()
                        val pk = withContext(Dispatchers.IO) { val l = repo.installedApps(); (l.firstOrNull { it.label.equals(q, true) } ?: l.firstOrNull { it.label.contains(q, true) })?.packageName }
                        if (pk == null || al.isEmpty()) set { it.copy(status = "Idle", error = "I could not find an app called \u201C$q\u201D.") }
                        else { ContactBook.saveApp(ctx, al, pk); set { it.copy(status = "\u201C$al\u201D now opens $q", error = null) } }
                    }
                    else -> askGemini(command, withContext(Dispatchers.IO) { repo.installedApps().map { AppDef(it.packageName, it.label) } }.ifEmpty { apps })
                }
                LocalIntent.None -> askGemini(command, withContext(Dispatchers.IO) { repo.installedApps().map { AppDef(it.packageName, it.label) } }.ifEmpty { apps })
            }
        }
    }

    private suspend fun stage(title: String, steps: List<Step>, inputs: Map<String, String>, a: ActionDef?, fromAi: Boolean, launch: Intent? = null, explicit: Boolean = false) {
        val prefs = settings.prefs.first()
        // A send the user clearly asked for goes straight through, unless "Ask before sending" is on.
        val risky = if (prefs.confirmRisky && !(explicit && !prefs.askBeforeSend)) Safety.riskyWords(title, steps) else emptyList()
        val missing = InputTemplate.variablesIn(steps).filter { inputs[it].isNullOrBlank() }
        // Everything runs directly; only missing inputs wait for the user.
        if (missing.isEmpty()) { execute(title, steps, inputs, launch); return }
        set { it.copy(pending = Pending(title, steps, inputs, missing, fromAi, risky, launch), status = "Waiting for your approval") }
    }

    fun approve(extraInputs: Map<String, String>, saveAsMacro: Boolean = false) {
            val p = _state.value.pending ?: return
            val all = p.inputs + extraInputs
            val miss = InputTemplate.missing(p.steps, all)
            if (miss.isNotEmpty()) { set { it.copy(error = "Fill in: ${miss.joinToString()}") }; return }
            set { it.copy(pending = null) }
            if (saveAsMacro && p.fromAi) {
                val pkg = p.steps.firstOrNull { it.type == StepType.LAUNCH }?.value ?: "com.vani.app"
                scope.launch {
                    repo.saveAction(ActionDef(packageName = pkg, name = p.title, steps = p.steps))
                }
            }
            execute(p.title, p.steps, all, p.launch)
        }

        fun dryRunPending(extraInputs: Map<String, String>) {
            val p = _state.value.pending ?: return
            val all = p.inputs + extraInputs
            val miss = InputTemplate.missing(p.steps, all)
            if (miss.isNotEmpty()) { set { it.copy(error = "Fill in: ${miss.joinToString()}") }; return }
            execute("Dry Run: " + p.title, p.steps, all, p.launch)
        }

        fun reject() = set { it.copy(pending = null, status = "Idle") }

        /** Entry point for Tasker / MacroDroid: runs a saved action by its exact name with the given inputs. */
        fun runByName(name: String, inputs: Map<String, String>) {
            scope.launch {
                val (_, actions, _) = repo.snapshot()
                val a = actions.firstOrNull { it.name.equals(name, true) }
                if (a == null) {
                    set { it.copy(status = "Idle", error = "No saved action named '$name'.") }
                    return@launch
                }
                if (!a.isDefined) {
                    set { it.copy(status = "Idle", error = "'${a.name}' has no steps yet. Open Actions and tap Set up.") }
                    return@launch
                }
                set { it.copy(heard = name, error = null, log = emptyList()) }
                stage(a.name, a.steps, inputs, a, false)
            }
        }

    /** Runs steps via the AccessibilityService. [stop] cancels the coroutine, which aborts at the next suspension point. */
    fun execute(title: String, steps: List<Step>, inputs: Map<String, String>, openIntent: Intent? = null) {
        val svc = VaniAccessibilityService.instance
        if (svc == null) { set { it.copy(error = "Accessibility service is off. Enable it in Settings > Permissions.", status = "Idle") }; return }
        runJob?.cancel()
        runJob = scope.launch {
            set { it.copy(running = true, error = null, status = "Running: $title", log = steps.map { s -> LogLine(describeStep(InputTemplate.apply(s, inputs)), ' ') }) }
            onStatus?.invoke("Running: $title")
            if (openIntent != null && runCatching { ctx.startActivity(openIntent) }.isFailure) {
                val msg = "Could not open the app. Is it installed?"
                repo.log(title, false, msg)
                set { it.copy(running = false, status = "Failed", error = msg) }; onStatus?.invoke(null); return@launch
            }
            var failure: String? = null
                        try {
                            val aiStepRunner: (suspend (String, String) -> Boolean) = { goal, screenSnap ->
                                val plan = gemini.plan(
                                                                    command = "Live sub-goal: $goal",
                                                                    apps = withContext(Dispatchers.IO) { repo.installedApps().map { AppDef(it.packageName, it.label) } },
                                                                    model = settings.prefs.first().model,
                                                                    screenContext = screenSnap
                                                                )
                                val installedSet = withContext(Dispatchers.IO) { repo.installedApps().map { it.packageName }.toSet() }
                                when (val res = PlanValidator.validate(plan, installedSet)) {
                                    is PlanResult.Ok -> StepExecutor(svc.driver(), aiStepRunner = null).run(res.steps, inputs) == null
                                    is PlanResult.Invalid -> false
                                }
                            }
                            failure = StepExecutor(svc.driver(), aiStepRunner = aiStepRunner).run(steps, inputs) { ev ->
                                when (ev) {
                                    is StepEvent.Started -> mark(ev.index, '>')
                                    is StepEvent.Done -> mark(ev.index, 'v')
                                    is StepEvent.Failed -> mark(ev.index, 'x')
                                    StepEvent.Finished -> {}
                                }
                            }
            } catch (e: CancellationException) {
                failure = "Stopped by you"
                withContext(NonCancellable) { repo.log(title, false, failure!!) }
                set { it.copy(running = false, status = "Stopped") }; onStatus?.invoke(null); throw e
            }
            repo.log(title, failure == null, failure ?: "Completed ${steps.size} steps")
            set { it.copy(running = false, status = if (failure == null) "Done: $title" else "Failed", error = failure) }
            onStatus?.invoke(null)
        }
    }
    private fun mark(i: Int, c: Char) = set { s -> s.copy(log = s.log.mapIndexed { j, l -> if (j == i) l.copy(state = c) else l }) }

    fun stop() { runJob?.cancel(); speech.stop(); set { it.copy(listening = false, thinking = false) }; onStatus?.invoke(null) }

    private suspend fun call(a: ContactAlias) {
        val perm = ctx.checkSelfPermission(android.Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val i = Intent(if (perm) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(a.number))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(i) }.onFailure { e -> set { it.copy(error = "Could not start the call: ${e.message}") }; return }
        repo.log("Call ${a.contactName}", true, if (perm) "Dialed" else "Opened dialer (CALL_PHONE not granted)")
        set { it.copy(status = if (perm) "Calling ${a.contactName}" else "Dialer opened for ${a.contactName}") }
    }

    /** Built-in WhatsApp message: no setup needed. Opens the chat with the text pre-filled, then taps Send. */
    private suspend fun sendMessage(rest: String, preferredPkg: String, aliases: List<ContactAlias>) {
        val pkg = listOf(preferredPkg, "com.whatsapp.w4b").firstOrNull { repo.isInstalled(it) }
        if (pkg == null) { set { it.copy(status = "Idle", error = "WhatsApp is not installed.") }; return }
        val words = rest.split(Regex("\\s+")).filter { it.isNotBlank() }
        var hit: Pair<String, String>? = null; var text = ""
        // The contact name is the longest start of the sentence that matches a contact; the rest is the message.
        for (k in words.size - 1 downTo 1) {
            val name = words.take(k).joinToString(" ")
            val found = ContactBook.findContact(ctx, name)?.let { b -> ContactBook.waDigits(b, ContactBook.cc(ctx))?.let { d -> b.name to d } }
                ?: aliases.firstOrNull { it.alias.equals(name, true) || it.contactName.equals(name, true) }
                ?.number?.takeIf { it.trim().startsWith("+") }?.let { name to it.filter(Char::isDigit) }
                ?: withContext(Dispatchers.IO) { repo.whatsappNumber(name) }
            if (found != null) { hit = found; text = words.drop(k).joinToString(" "); break }
        }
        val who = hit?.first; val num = hit?.second
        val msg = text.replace(Regex("^(saying|that|says)\\s+", RegexOption.IGNORE_CASE), "").trim()
        if (who == null || num == null || msg.isBlank()) {
            val hint = if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) "Allow Contacts in Settings > Permissions."
                else "Say it like: message <contact name> <your message>. The contact needs a +country-code number or to be on WhatsApp."
            set { it.copy(status = "Idle", error = "Could not work out who to message and what to say. $hint") }; return
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$num?text=" + Uri.encode(msg))).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val send = Step(StepType.TAP, Target(viewId = "$pkg:id/send", contentDesc = "Send"), timeoutMs = 8000)
        stage("Send \u201C$msg\u201D to $who on WhatsApp", listOf(send), emptyMap(), null, false, intent, explicit = true)
            }

            /** Sends the newest photo / video / screenshot to a contact on WhatsApp straight from the gallery (no picker, no menu hunting). */
            private suspend fun sendMedia(kind: String, rest: String, aliases: List<ContactAlias>) {
                val pkg = listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull { repo.isInstalled(it) }
                if (pkg == null) { set { it.copy(status = "Idle", error = "WhatsApp is not installed.") }; return }
                val name = rest.replace(Regex("\\s+(on|in|via|through)\\s+(whatsapp|wa)$", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("^(on\\s+)?(whatsapp|wa)\\s+(to\\s+)?", RegexOption.IGNORE_CASE), "").trim()
                val found = ContactBook.findContact(ctx, name)?.let { b -> ContactBook.waDigits(b, ContactBook.cc(ctx))?.let { d -> b.name to d } }
                    ?: aliases.firstOrNull { it.alias.equals(name, true) || it.contactName.equals(name, true) }
                    ?.number?.takeIf { it.trim().startsWith("+") }?.let { name to it.filter(Char::isDigit) }
                    ?: withContext(Dispatchers.IO) { repo.whatsappNumber(name) }
                if (found == null) {
                    set { it.copy(status = "Idle", error = "Could not find \u201C$name\u201D on WhatsApp. Allow Contacts in Settings > Permissions, or use a +country-code alias.") }; return
                }
                val media = try { withContext(Dispatchers.IO) { latestMedia(kind) } } catch (e: SecurityException) {
                    set { it.copy(status = "Idle", error = "Vani cannot read your gallery. Allow Photos and videos for Vani in Android app settings.") }; return
                }
                if (media == null) { set { it.copy(status = "Idle", error = "No $kind found in the gallery.") }; return }
                val (uri, mime) = media
                val intent = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).putExtra("jid", "${found.second}@s.whatsapp.net")
                    .setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val send = Step(StepType.TAP, Target(viewId = "$pkg:id/send", contentDesc = "Send"), timeoutMs = 10000)
                stage("Send latest $kind to ${found.first} on WhatsApp", listOf(send), emptyMap(), null, false, intent, explicit = true)
            }

            /** Opens a pre-filled Gmail compose (subject included, so Gmail's "no subject" dialog never blocks), then taps Send. */
            private suspend fun sendEmail(rest: String) {
                val pkg = "com.google.android.gm"
                if (!repo.isInstalled(pkg)) { set { it.copy(status = "Idle", error = "Gmail is not installed.") }; return }
                val words = rest.split(Regex("\\s+")).filter { it.isNotBlank() }
                var addr: String? = null; var text = ""
                if (words.firstOrNull()?.contains("@") == true) { addr = words[0]; text = words.drop(1).joinToString(" ") }
                else for (k in words.size - 1 downTo 1) {
                    val e = withContext(Dispatchers.IO) { emailFor(words.take(k).joinToString(" ")) }
                    if (e != null) { addr = e; text = words.drop(k).joinToString(" "); break }
                }
                val body = text.replace(Regex("^(saying|that|says)\\s+", RegexOption.IGNORE_CASE), "").trim()
                if (addr == null || body.isBlank()) {
                    set { it.copy(status = "Idle", error = "Say it like: email <name or address> <your message>. A contact needs an email address and Contacts must be allowed.") }; return
                }
                val subject = body.split(" ").take(6).joinToString(" ")
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).putExtra(Intent.EXTRA_EMAIL, arrayOf(addr))
                    .putExtra(Intent.EXTRA_SUBJECT, subject).putExtra(Intent.EXTRA_TEXT, body).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val send = Step(StepType.TAP, Target(viewId = "$pkg:id/send", contentDesc = "Send"), timeoutMs = 10000)
                stage("Email \u201C$subject\u201D to $addr", listOf(send), emptyMap(), null, false, intent, explicit = true)
            }

            private fun emailFor(name: String): String? = runCatching {
                ctx.contentResolver.query(ContactsContract.CommonDataKinds.Email.CONTENT_URI, arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS),
                    "${ContactsContract.Contacts.DISPLAY_NAME} LIKE ?", arrayOf("%$name%"), null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull()

            /** Newest image / video / screenshot in the gallery as (content uri, mime type). Throws SecurityException without gallery permission. */
            private fun latestMedia(kind: String): Pair<Uri, String>? {
                val video = kind == "video"
                val base = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                val shot = kind == "screenshot"
                val sel = if (shot) "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?" else null
                val args = if (shot) arrayOf("%screenshot%") else null
                ctx.contentResolver.query(base, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.MIME_TYPE), sel, args, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                    if (!c.moveToFirst()) return null
                    return ContentUris.withAppendedId(base, c.getLong(0)) to (c.getString(1) ?: if (video) "video/*" else "image/*")
                }
                return null
            }

    private suspend fun askGemini(command: String, apps: List<AppDef>) {
        set { it.copy(thinking = true, status = "Asking Gemini…") }
        try {
            val model = settings.prefs.first().model
            val installed = apps.map { it.packageName }.toSet()
            val first = gemini.plan(command, apps, model)
            val r1 = PlanValidator.validate(first, installed)
            // One automatic retry: tell Gemini exactly what was wrong with its first plan.
            val (plan, result) = if (r1 is PlanResult.Invalid) {
                set { it.copy(status = "Fixing the plan…") }
                val second = gemini.plan(command + "\nYour previous plan was rejected: " + r1.errors.joinToString(" ") + " Return a corrected plan.", apps, model)
                second to PlanValidator.validate(second, installed)
            } else first to r1
            when (result) {
                is PlanResult.Ok -> { set { it.copy(thinking = false) }; stage(plan.summary.ifBlank { command }, result.steps, emptyMap(), null, true) }
                is PlanResult.Invalid -> set { it.copy(thinking = false, status = "Idle", error = "Gemini's plan was rejected: " + result.errors.joinToString(" ")) }
            }
        } catch (e: GeminiException) {
            set { it.copy(thinking = false, status = "Idle", error = e.message + (e.retryAfterSec?.let { " Retry in ${it}s." } ?: "")) }
        }
    }
    fun clearError() = set { it.copy(error = null) }
        fun setNotice(msg: String) {
            val clean = msg.replace(Regex("\\s*For more information on this error, head to:\\s*\\S*.*", RegexOption.IGNORE_CASE), "").trim()
            set { it.copy(error = clean.ifBlank { msg }) }
        }
}

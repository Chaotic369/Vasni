package com.vani.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vani.app.assistant.*
import com.vani.app.data.*
import com.vani.app.gemini.*
import com.vani.app.recorder.Recorder
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import javax.inject.Inject

@HiltViewModel
class HomeVm @Inject constructor(val controller: Controller, repo: Repo, val settings: SettingsRepo) : ViewModel() {
    val state = controller.state
    val runs = repo.runs.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val prefs = settings.prefs.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), Prefs())
}

@HiltViewModel
class ActionsVm @Inject constructor(val repo: Repo, val controller: Controller, val recorder: Recorder, val gemini: GeminiClient, val settings: SettingsRepo) : ViewModel() {
    val apps = repo.apps.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val actions = repo.actions.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val aliases = repo.aliases.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val message = MutableStateFlow<String?>(null)
    val contactResults = MutableStateFlow<List<DeviceContact>>(emptyList())
    fun addApp(pkg: String, label: String, manual: Boolean) = viewModelScope.launch {
        if (manual && !repo.isInstalled(pkg)) message.value = "Package $pkg is not installed here. Added anyway so you can build actions for it."
        repo.addApp(pkg, label, manual)
    }
    fun removeApp(pkg: String) = viewModelScope.launch { repo.removeApp(pkg) }
    fun saveAction(a: ActionDef) = viewModelScope.launch { repo.saveAction(a) }
    fun deleteAction(id: Long) = viewModelScope.launch { repo.deleteAction(id) }
    fun searchContacts(q: String) = viewModelScope.launch { contactResults.value = repo.searchContacts(q) }
    fun saveAlias(a: ContactAlias) = viewModelScope.launch { repo.saveAlias(a) }
    fun deleteAlias(a: String) = viewModelScope.launch { repo.deleteAlias(a) }
    fun runApproved(title: String, steps: List<Step>, inputs: Map<String, String>) = controller.execute(title, steps, inputs)
    suspend fun testStep(step: Step): String {
        val svc = com.vani.app.executor.VaniAccessibilityService.instance ?: return "Accessibility service is off."
        return try { "OK: " + com.vani.app.executor.StepExecutor(svc.driver()).runStep(step) } catch (e: com.vani.app.executor.StepFailure) { "Failed: " + e.message }
    }
    /** Ask AI to draft steps for an app/action; returns steps for review, never saves. */
    suspend fun draftWithAi(app: AppDef, actionName: String): Result<List<Step>> = runCatching {
        val plan = gemini.plan("In ${app.label} (${app.packageName}): $actionName", listOf(app), settings.prefs.first().model)
        when (val v = PlanValidator.validate(plan, setOf(app.packageName))) { is PlanResult.Ok -> v.steps; is PlanResult.Invalid -> error(v.errors.joinToString(" ")) }
    }
    suspend fun export() = repo.exportJson()
    suspend fun import(t: String) = runCatching { repo.importJson(t) }.getOrElse { "Import failed: ${it.message}" }
}

data class ChatMsg(val fromUser: Boolean, val text: String, val time: Long = System.currentTimeMillis(), val proposals: List<Proposal> = emptyList(), val error: Boolean = false)
sealed interface Proposal {
    data class NewAction(val action: ActionDef) : Proposal
    data class Setting(val key: String, val value: String) : Proposal
}

@HiltViewModel
class ChatVm @Inject constructor(private val gemini: GeminiClient, private val settings: SettingsRepo, private val repo: Repo) : ViewModel() {
    val messages = MutableStateFlow<List<ChatMsg>>(emptyList())
    val typing = MutableStateFlow(false)
    /** 1 = applied, 2 = rejected; absent = pending. */
    val resolved = MutableStateFlow<Map<Proposal, Int>>(emptyMap())

    fun clear() { messages.value = emptyList() }

    fun send(text: String) {
        if (text.isBlank() || typing.value) return
        messages.value += ChatMsg(true, text)
        viewModelScope.launch {
            typing.value = true
            try {
                val (apps, actions, _) = repo.snapshot()
                val ctx = "Apps: " + apps.joinToString { "${it.label}=${it.packageName}" } + "\nActions: " + actions.joinToString { "${it.name}@${it.packageName}" }
                val history = messages.value.filter { !it.error }.map { (if (it.fromUser) "user" else "model") to it.text }
                val r = gemini.chat(history, settings.prefs.first().model, ctx)
                val props = r.toolCalls.mapNotNull { toProposal(it, apps) }
                messages.value += ChatMsg(false, r.text.ifBlank { "Here’s what I’d change — approve to apply:" }, proposals = props)
            } catch (e: GeminiException) {
                messages.value += ChatMsg(false, e.message + (e.retryAfterSec?.let { " Retry in ${it}s." } ?: ""), error = true)
            } finally { typing.value = false }
        }
    }

    private fun toProposal(c: ToolCall, apps: List<AppDef>): Proposal? = when (c.name) {
        "create_action" -> runCatching {
            val pkg = c.args["packageName"]!!.jsonPrimitive.content
            val planSteps = AppJson.decodeFromJsonElement<List<PlanStep>>(c.args["steps"]!!)
            val steps = (PlanValidator.validate(Plan("", planSteps), repo.installedApps().map { it.packageName }.toSet() + pkg) as PlanResult.Ok).steps
            Proposal.NewAction(ActionDef(packageName = pkg, name = c.args["name"]!!.jsonPrimitive.content, steps = steps))
        }.getOrNull()
        "set_setting" -> Proposal.Setting(c.args["key"]?.jsonPrimitive?.content ?: "", c.args["value"]?.jsonPrimitive?.content ?: "")
        else -> null
    }

    /** Applies only after the user taps Approve. Unknown settings are refused. */
    fun approve(p: Proposal) = viewModelScope.launch {
        val note = when (p) {
            is Proposal.NewAction -> {
                if (repo.snapshot().first.none { it.packageName == p.action.packageName }) repo.addApp(p.action.packageName, p.action.packageName, true)
                repo.saveAction(p.action); "Saved action “${p.action.name}”."
            }
            is Proposal.Setting -> when (p.key) {
                "silenceSec" -> p.value.toFloatOrNull()?.takeIf { it in 0f..10f }?.let { settings.setSilence(it); "Silence set to $it s." } ?: "Refused: silenceSec must be 0–10 (0 = instant, no wait)."
                "model" -> { settings.setModel(p.value); "Model set to ${p.value}." }
                "confirmRisky" -> { settings.setConfirm(p.value.toBooleanStrictOrNull() ?: true); "Updated confirmation setting." }
                else -> "Refused: unknown setting “${p.key}”."
            }
        }
        resolved.value = resolved.value + (p to 1); messages.value = messages.value + ChatMsg(false, note)
    }
    fun reject(p: Proposal) { resolved.value = resolved.value + (p to 2) }
}

@HiltViewModel
class SettingsVm @Inject constructor(val settings: SettingsRepo, private val gemini: GeminiClient) : ViewModel() {
    val prefs = settings.prefs.stateIn(viewModelScope, SharingStarted.Eagerly, Prefs())
    val keyStatus = MutableStateFlow("Not connected")
    val models = MutableStateFlow<List<ModelInfo>>(emptyList())
    val busy = MutableStateFlow(false)

    fun saveAndTest(key: String) = viewModelScope.launch {
        busy.value = true; keyStatus.value = "Testing…"
        try {
            val model = prefs.value.model
            val list = gemini.listModels(key.trim())
            models.value = list
            val use = if (list.any { it.id == model }) model else list.firstOrNull { it.id.contains("flash-lite") }?.id ?: list.firstOrNull { it.id.contains("flash") }?.id ?: model
            val reply = gemini.test(key.trim(), use)
            settings.saveGeminiKey(key); if (use != model) settings.setModel(use)
            keyStatus.value = "Connected · $use replied “${reply.take(20)}”" + if (use != model) " ($model was not in your model list, switched)" else ""
        } catch (e: GeminiException) { keyStatus.value = e.message ?: "Failed" } finally { busy.value = false }
    }
    fun refreshModels() = viewModelScope.launch { runCatching { models.value = gemini.listModels() }.onFailure { keyStatus.value = (it as? GeminiException)?.message ?: "Could not load models" } }
    fun savePico(k: String) = viewModelScope.launch { settings.savePicoKey(k) }
}

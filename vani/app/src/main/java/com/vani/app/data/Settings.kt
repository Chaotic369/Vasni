package com.vani.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.store by preferencesDataStore("vani_settings")

/** AES-GCM with a non-exportable Android Keystore key. Secrets are never logged. */
object SecretBox {
    private const val ALIAS = "vani_secret_key"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        return g.generateKey()
    }
    fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }
    fun decrypt(blob: String): String? = runCatching {
        val b = Base64.decode(blob, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b.copyOfRange(0, 12))) }
        String(c.doFinal(b.copyOfRange(12, b.size)))
    }.getOrNull()
}

const val DEFAULT_CHAT_MODEL = "gemini-3.5-flash-lite"
const val DEFAULT_LIVE_MODEL = "gemini-4-live"

/** Gemini Live models offered in Settings (they are not returned by ListModels, so the list is fixed). */
val LIVE_MODELS = listOf(
    "gemini-4-live" to "Gemini 4 Live: newest native-audio voice model",
    "gemini-3.8-live" to "Gemini 3.8 Live",
    "gemini-3.8-live-extended-thinking" to "Gemini 3.8 Live with extended thinking (slower, reasons more)",
    "gemini-2.5-flash-native-audio-preview-12-2025" to "Gemini 2.5 Flash native audio (older, previous default)",
)

data class Prefs(
    val silenceSec: Float = 0.8f,
    val model: String = DEFAULT_CHAT_MODEL,
    val wakeEnabled: Boolean = false,
    val wakeSensitivity: Float = 0.6f,
    val volumeDoubleDown: Boolean = true,
    val volumeUpDown: Boolean = false,
    val floatingButton: Boolean = false,
    val confirmRisky: Boolean = true,
    val hasGeminiKey: Boolean = false,
    val hasPicoKey: Boolean = false,
    val wakeModelPath: String = "",
        val externalTriggers: Boolean = true,
            val liveModel: String = DEFAULT_LIVE_MODEL,
    /** "porcupine" (Picovoice, needs AccessKey + .ppn) or "oww" (openWakeWord, free, TFLite files in assets/oww). */
    val wakeEngine: String = "porcupine",
    val owwThreshold: Float = 0.5f,
    /** Live-mode overlay look (Settings > Overlay). */
    val overlayOpacity: Int = 80,
    val overlayBg: String = "#000000",
    val overlayText: Float = 14.5f,
    val overlayRadius: Int = 24,
    val overlayOrb: Int = 66,
    val overlayOutline: Boolean = false,
    /** Where Live-mode speech plays: "speaker" (loudspeaker) or "earpiece" (phone-call speaker). */
    val voiceOutput: String = "speaker",
    /** Save every successful Live-mode task as a draft Action automatically. */
    val autoSaveTasks: Boolean = true,
    /** Accent colour for the UI, orb and overlay (#RRGGBB). */
    val accent: String = "#E879F9",
        /** Width of the Live-mode overlay caption in dp. */
        val overlayWidth: Int = 180,
    /** Live engine: "cloud" = Gemini Live (audio streamed to Google), "local" = on-device sherpa-onnx speech recognition + Android TTS. */
    val liveEngine: String = "cloud",
    /** Local live: read Vani's replies aloud with the phone's text-to-speech. */
    val localSpeak: Boolean = true,
    /** Local live: never call Gemini; only saved actions, "open <app>" and "call <contact>" work. */
    val localOffline: Boolean = false,
    /** Local live: Gemini only transcribes the audio (more accurate than the on-device model); saved actions, "open <app>" and "call <contact>" then run locally. */
    val localTranscribe: Boolean = false,
    /** Ask once before sending a WhatsApp / Gmail message, even when the user clearly asked. Off = a clear request goes straight through. */
    val askBeforeSend: Boolean = false,
    /** Read the screen before each local-mode reply (adds roughly half a second to a second). Off = faster; the model calls read_screen when it needs the screen. */
    val autoReadScreen: Boolean = true,
    /** Browser for web searches: "chrome" (Google in Chrome, falls back to the default browser) or "default". */
    val searchBrowser: String = "chrome",
    /** Vani stays on but only acts when the sentence starts with "Vani". */
    val vaniFirst: Boolean = false,
    /** Local live: Gemini transcribes each command (Hindi / Hinglish safe) and the Gemini brain still does the work. */
    val smartTranscribe: Boolean = true,
    /** Turbo steps: cut the short pauses between action steps and skip waiting for the screen to settle. Faster, but taps can land before a screen is ready. */
    val turboSteps: Boolean = false,
)

class SettingsRepo(private val ctx: Context) {
    private object K {
        val silence = floatPreferencesKey("silence"); val model = stringPreferencesKey("model")
        val wake = booleanPreferencesKey("wake"); val sens = floatPreferencesKey("sens")
        val volDD = booleanPreferencesKey("voldd"); val volUD = booleanPreferencesKey("volud")
        val float = booleanPreferencesKey("float"); val confirm = booleanPreferencesKey("confirm")
        val gKey = stringPreferencesKey("gemini_key_enc"); val pKey = stringPreferencesKey("pico_key_enc")
        val wakeModel = stringPreferencesKey("wake_model"); val liveModel = stringPreferencesKey("live_model")
                val ext = booleanPreferencesKey("ext_triggers")
        val wakeEngine = stringPreferencesKey("wake_engine"); val owwThr = floatPreferencesKey("oww_threshold")
        val oOpacity = intPreferencesKey("ov_opacity"); val oBg = stringPreferencesKey("ov_bg"); val oText = floatPreferencesKey("ov_text")
        val oRadius = intPreferencesKey("ov_radius"); val oOrb = intPreferencesKey("ov_orb"); val oOutline = booleanPreferencesKey("ov_outline"); val voiceOut = stringPreferencesKey("voice_output"); val autoSave = booleanPreferencesKey("auto_save_tasks"); val accent = stringPreferencesKey("accent"); val oWidth = intPreferencesKey("ov_width")
        val vaniFirst = booleanPreferencesKey("vani_first"); val smartTranscribe = booleanPreferencesKey("smart_transcribe"); val turbo = booleanPreferencesKey("turbo_steps")
        val liveEngine = stringPreferencesKey("live_engine"); val localSpeak = booleanPreferencesKey("local_speak"); val localOffline = booleanPreferencesKey("local_offline"); val localTranscribe = booleanPreferencesKey("local_transcribe"); val askSend = booleanPreferencesKey("ask_before_send"); val autoRead = booleanPreferencesKey("auto_read_screen"); val searchBrowser = stringPreferencesKey("search_browser")
    }
    val prefs: Flow<Prefs> = ctx.store.data.map { p ->
        Prefs(p[K.silence] ?: 0.8f, p[K.model] ?: DEFAULT_CHAT_MODEL, p[K.wake] ?: false, p[K.sens] ?: 0.6f,
            p[K.volDD] ?: true, p[K.volUD] ?: false, p[K.float] ?: false, p[K.confirm] ?: true,
            p[K.gKey] != null, p[K.pKey] != null, p[K.wakeModel] ?: "", p[K.ext] ?: true, p[K.liveModel] ?: DEFAULT_LIVE_MODEL,
            p[K.wakeEngine] ?: "porcupine", p[K.owwThr] ?: 0.5f,
            p[K.oOpacity] ?: 80, p[K.oBg] ?: "#000000", p[K.oText] ?: 14.5f, p[K.oRadius] ?: 24, p[K.oOrb] ?: 66, p[K.oOutline] ?: false, p[K.voiceOut] ?: "speaker", p[K.autoSave] ?: true, p[K.accent] ?: "#E879F9", p[K.oWidth] ?: 180,
            p[K.liveEngine] ?: "cloud", p[K.localSpeak] ?: true, p[K.localOffline] ?: false, p[K.localTranscribe] ?: false, p[K.askSend] ?: false, p[K.autoRead] ?: true, p[K.searchBrowser] ?: "chrome", p[K.vaniFirst] ?: false, p[K.smartTranscribe] ?: true, p[K.turbo] ?: false)
    }
    suspend fun edit(f: (MutablePreferences) -> Unit) { ctx.store.edit { f(it) } }
    suspend fun setSilence(v: Float) = edit { it[K.silence] = v.coerceIn(0f, 10f) }
    suspend fun setModel(v: String) = edit { it[K.model] = v }
        suspend fun liveModelNow(): String = prefs.first().liveModel
        suspend fun prefsNow(): Prefs = prefs.first()
        suspend fun setOverlayOpacity(v: Int) = edit { it[K.oOpacity] = v.coerceIn(0, 100) }
        suspend fun setOverlayBg(v: String) = edit { it[K.oBg] = if (Regex("#[0-9A-Fa-f]{6}").matches(v)) v else "#000000" }
        suspend fun setOverlayText(v: Float) = edit { it[K.oText] = v.coerceIn(10f, 34f) }
        suspend fun setOverlayRadius(v: Int) = edit { it[K.oRadius] = v.coerceIn(0, 34) }
        suspend fun setOverlayOrb(v: Int) = edit { it[K.oOrb] = v.coerceIn(44, 100) }
        suspend fun setOverlayOutline(v: Boolean) = edit { it[K.oOutline] = v }
        suspend fun setAutoSaveTasks(v: Boolean) = edit { it[K.autoSave] = v }
        suspend fun setAccent(v: String) = edit { it[K.accent] = if (Regex("#[0-9A-Fa-f]{6}").matches(v)) v.uppercase() else "#E879F9" }
        suspend fun setVoiceOutput(v: String) = edit { it[K.voiceOut] = if (v == "earpiece") "earpiece" else "speaker" }
        suspend fun setLiveModel(v: String) = edit { it[K.liveModel] = v.trim().removePrefix("models/") }
    suspend fun setLiveEngine(v: String) = edit { it[K.liveEngine] = if (v == "local") "local" else "cloud" }
    suspend fun setLocalSpeak(v: Boolean) = edit { it[K.localSpeak] = v }
    suspend fun setLocalOffline(v: Boolean) = edit { it[K.localOffline] = v }
    suspend fun setLocalTranscribe(v: Boolean) = edit { it[K.localTranscribe] = v }
    suspend fun setAskBeforeSend(v: Boolean) = edit { it[K.askSend] = v }
    suspend fun setAutoReadScreen(v: Boolean) = edit { it[K.autoRead] = v }
    suspend fun setSearchBrowser(v: String) = edit { it[K.searchBrowser] = if (v == "default") "default" else "chrome" }
    suspend fun setWake(v: Boolean) = edit { it[K.wake] = v }
    suspend fun setWakeEngine(v: String) = edit { it[K.wakeEngine] = if (v == "oww") "oww" else "porcupine" }
    suspend fun setOwwThreshold(v: Float) = edit { it[K.owwThr] = v.coerceIn(0.1f, 0.95f) }
    suspend fun setSens(v: Float) = edit { it[K.sens] = v }
    suspend fun setVolDD(v: Boolean) = edit { it[K.volDD] = v }
    suspend fun setVolUD(v: Boolean) = edit { it[K.volUD] = v }
    suspend fun setFloat(v: Boolean) = edit { it[K.float] = v }
    suspend fun setConfirm(v: Boolean) = edit { it[K.confirm] = v }
    suspend fun setVaniFirst(v: Boolean) = edit { it[K.vaniFirst] = v }
    suspend fun setTurbo(v: Boolean) = edit { it[K.turbo] = v }
    suspend fun setSmartTranscribe(v: Boolean) = edit { it[K.smartTranscribe] = v }
    suspend fun setWakeModel(v: String) = edit { it[K.wakeModel] = v }
        suspend fun setExternal(v: Boolean) = edit { it[K.ext] = v }
    suspend fun saveGeminiKey(k: String) = edit { it[K.gKey] = SecretBox.encrypt(k.trim()) }
    suspend fun savePicoKey(k: String) = edit { it[K.pKey] = SecretBox.encrypt(k.trim()) }
    suspend fun geminiKey(): String? = ctx.store.data.first()[K.gKey]?.let(SecretBox::decrypt)
    suspend fun picoKey(): String? = ctx.store.data.first()[K.pKey]?.let(SecretBox::decrypt)
    suspend fun savePassword(pw: String) = edit { it[stringPreferencesKey("vault_pw_enc")] = SecretBox.encrypt(pw.trim()) }
    suspend fun savedPassword(): String? = ctx.store.data.first()[stringPreferencesKey("vault_pw_enc")]?.let(SecretBox::decrypt)
}

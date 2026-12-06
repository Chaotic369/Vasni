package com.vani.app.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.os.Handler
import android.os.Looper

/**
 * SpeechRecognizer wrapper with our OWN silence timer, because many recognizers ignore
 * EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS. Any new partial result or loud RMS reading restarts the timer;
 * when it expires we call stopListening() and deliver the final text. Must be used from the main thread.
 */
class Speech(private val ctx: Context) {
    interface Cb { fun onPartial(text: String); fun onFinal(text: String); fun onError(msg: String); fun onLevel(rms: Float) }

    private var rec: SpeechRecognizer? = null
    private val h = Handler(Looper.getMainLooper())
    private var silenceMs = 1500L
    private var instant = false   // silence setting 0: no wait of our own, act the moment the recognizer says speech ended
    private var lastText = ""
    private var heardSpeech = false
    private var delivered = false
    private var cb: Cb? = null
    private val expire = Runnable { rec?.stopListening() }
    val available get() = SpeechRecognizer.isRecognitionAvailable(ctx)

    fun start(silenceSec: Float, cb: Cb) {
        stop()
        if (!available) { cb.onError("Speech recognition is not available on this device."); return }
        this.cb = cb; instant = silenceSec < 0.05f; silenceMs = if (instant) 0L else (silenceSec * 1000).toLong(); lastText = ""; heardSpeech = false; delivered = false
        rec = SpeechRecognizer.createSpeechRecognizer(ctx).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(p: Bundle?) { h.postDelayed(expire, silenceMs + 4000) }   // no speech at all
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rms: Float) { cb.onLevel(rms); if (!instant && rms > 4f && heardSpeech) restartTimer() }
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() { if (instant) { h.removeCallbacks(expire); if (lastText.isNotBlank()) deliver(lastText); rec?.stopListening() } }
                override fun onPartialResults(p: Bundle?) {
                    val t = p?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    if (t.isNotBlank()) { if (t != lastText) { lastText = t; heardSpeech = true; cb.onPartial(t) }; if (!instant) restartTimer() }
                }
                override fun onResults(r: Bundle?) {
                    h.removeCallbacks(expire)
                    val t = r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().ifBlank { lastText }
                    deliver(t)
                }
                override fun onError(code: Int) {
                    h.removeCallbacks(expire)
                    if (lastText.isNotBlank() && !delivered) { deliver(lastText); return }
                    if (delivered) return
                    delivered = true
                    cb.onError(when (code) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I didn't hear anything."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is missing."
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition needs a network connection on this device."
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The recognizer is busy. Try again."
                        else -> "Speech recognition error ($code)."
                    })
                }
                override fun onEvent(t: Int, p: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, if (instant) 250L else silenceMs)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, if (instant) 250L else silenceMs)
            })
        }
    }
    private fun restartTimer() { h.removeCallbacks(expire); h.postDelayed(expire, silenceMs) }
    private fun deliver(t: String) { if (delivered) return; delivered = true; if (t.isBlank()) cb?.onError("I didn't hear anything.") else cb?.onFinal(t) }
    fun stop() { h.removeCallbacks(expire); rec?.apply { runCatching { cancel() }; destroy() }; rec = null }
}

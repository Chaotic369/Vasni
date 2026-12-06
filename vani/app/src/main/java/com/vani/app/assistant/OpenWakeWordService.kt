package com.vani.app.assistant

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.vani.app.VaniApp
import com.vani.app.ui.MainActivity
import kotlinx.coroutines.*
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Free, on-device wake word using openWakeWord (Apache 2.0): no account, no AccessKey, no usage limit.
 * Needs three TensorFlow Lite files in app/src/main/assets/oww/ (or in the app's files/oww/ folder):
 *   melspectrogram.tflite, embedding_model.tflite  (the shared feature models from the openWakeWord releases)
 *   <anything>.tflite                              (the wake word classifier, e.g. vani.tflite you train, or hey_jarvis for a first test)
 * While running, the notification shows the live score, so you can see how the model reacts when you speak.
 */
class OpenWakeWordService : Service() {
    private var job: Job? = null
    @Volatile private var paused = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(i: Intent?): IBinder? = null

    private fun notif(text: String): Notification =
        NotificationCompat.Builder(this, "wake").setSmallIcon(com.vani.app.R.drawable.ic_launcher).setContentTitle("Vani wake word test (openWakeWord)")
            .setContentText(text).setOnlyAlertOnce(true).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("wake", "Wake word", NotificationManager.IMPORTANCE_LOW))
        startForeground(43, notif("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        val app = VaniApp.get(this)
        app.controller.onWakePause = { paused = true }
        app.controller.onWakeResume = { paused = false }
        job?.cancel()
        job = scope.launch { loop(app, nm) }
        return START_STICKY
    }

    /** Copies bundled models from assets/oww to files/oww (Interpreter needs a real file) and returns the three files, or null with a reason. */
    private fun modelFiles(): Pair<Triple<File, File, File>?, String> {
        val dir = File(filesDir, "oww").apply { mkdirs() }
        runCatching {
            val updated = packageManager.getPackageInfo(packageName, 0).lastUpdateTime
            assets.list("oww")?.filter { it.endsWith(".tflite") }?.forEach { n ->
                val out = File(dir, n)
                if (!out.exists() || out.lastModified() < updated) assets.open("oww/$n").use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            }
        }
        val mel = File(dir, "melspectrogram.tflite"); val emb = File(dir, "embedding_model.tflite")
        val clf = dir.listFiles { f -> f.name.endsWith(".tflite") && f.name != mel.name && f.name != emb.name }
            ?.sortedByDescending { it.name.contains("vani", true) }?.firstOrNull()
        if (!mel.exists()) return null to "melspectrogram.tflite is missing in assets/oww/"
        if (!emb.exists()) return null to "embedding_model.tflite is missing in assets/oww/"
        if (clf == null) return null to "No wake word model (.tflite) in assets/oww/"
        return Triple(mel, emb, clf) to clf.name
    }

    private suspend fun loop(app: VaniApp, nm: NotificationManager) {
        val (files, info) = modelFiles()
        if (files == null) { app.controller.setNotice("openWakeWord: $info. See README > Free wake word."); stopSelf(); return }
        val engine = try { Oww(files.first, files.second, files.third) }
        catch (e: Throwable) { app.controller.setNotice("openWakeWord failed to start: ${e.message}"); stopSelf(); return }
        val rate = 16000; val frame = 1280
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        var rec: AudioRecord? = null
        val buf = ShortArray(frame)
        var hits = 0; var lastShown = 0L; var lastScore = -1f
        runCatching { nm.notify(43, notif("Model: $info · say the wake word")) }
        try {
            while (currentCoroutineContext().isActive) {
                if (paused) { rec?.run { runCatching { stop() }; release() }; rec = null; hits = 0; delay(200); continue }
                if (rec == null) {
                    rec = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, frame * 4))
                    if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); rec = null; delay(1000); continue }
                    rec.startRecording()
                }
                var got = 0
                while (got < frame) { val n = rec.read(buf, got, frame - got); if (n <= 0) break; got += n }
                if (got < frame) { delay(20); continue }
                val score = engine.process(buf)
                val threshold = app.latestPrefs.owwThreshold
                val now = System.currentTimeMillis()
                if (score >= 0.1f && (now - lastShown > 400) && kotlin.math.abs(score - lastScore) > 0.05f) {
                    lastShown = now; lastScore = score
                    Log.d("VaniOWW", "score=%.2f threshold=%.2f".format(score, threshold))
                    runCatching { nm.notify(43, notif("score %.2f (needs %.2f) · $info".format(score, threshold))) }
                }
                hits = if (score >= threshold) hits + 1 else 0
                if (hits >= 2) {
                    hits = 0; paused = true; engine.reset()
                    rec.run { runCatching { stop() }; release() }; rec = null
                    runCatching { nm.notify(43, notif("Wake word heard · starting Live")) }
                    withContext(Dispatchers.Main) { app.live.trigger("Wake word") }
                }
            }
        } finally { rec?.run { runCatching { stop() }; release() }; engine.close() }
    }

    override fun onDestroy() { job?.cancel(); scope.cancel(); super.onDestroy() }
    companion object {
        fun start(c: Context) = c.startForegroundService(Intent(c, OpenWakeWordService::class.java))
        fun stop(c: Context) { c.stopService(Intent(c, OpenWakeWordService::class.java)) }
    }
}

/** Starts and stops whichever wake engine is selected in Settings; only one runs at a time. */
object WakeControl {
    fun start(c: Context, engine: String) { stop(c); if (engine == "oww") OpenWakeWordService.start(c) else WakeWordService.start(c) }
    fun stop(c: Context) { WakeWordService.stop(c); OpenWakeWordService.stop(c) }
    /** True when the three openWakeWord files are present (bundled or imported). */
    fun owwReady(c: Context): Boolean {
        val bundled = runCatching { c.assets.list("oww")?.filter { it.endsWith(".tflite") }.orEmpty() }.getOrDefault(emptyList())
        val local = File(c.filesDir, "oww").listFiles()?.map { it.name }.orEmpty()
        val all = (bundled + local).toSet()
        return "melspectrogram.tflite" in all && "embedding_model.tflite" in all && all.any { it.endsWith(".tflite") && it != "melspectrogram.tflite" && it != "embedding_model.tflite" }
    }
}

/**
 * openWakeWord streaming pipeline, the same steps as the Python reference:
 * 1280 samples (80 ms, 16 kHz) -> melspectrogram of the last 1760 samples (8 frames x 32) scaled x/10+2
 * -> embedding of the last 76 mel frames (96 numbers) -> wake word classifier over the last N embeddings -> score 0..1.
 */
private class Oww(melFile: File, embFile: File, clfFile: File) : AutoCloseable {
    private class Tf(val ip: Interpreter) {
        val inBuf: ByteBuffer = ByteBuffer.allocateDirect(ip.getInputTensor(0).numBytes()).order(ByteOrder.nativeOrder())
        val outFloats = ip.getOutputTensor(0).numBytes() / 4
        val outBuf: ByteBuffer = ByteBuffer.allocateDirect(outFloats * 4).order(ByteOrder.nativeOrder())
        fun run(x: FloatArray): FloatArray {
            inBuf.rewind(); inBuf.asFloatBuffer().put(x); outBuf.rewind()
            ip.run(inBuf, outBuf)
            outBuf.rewind()
            return FloatArray(outFloats).also { outBuf.asFloatBuffer().get(it) }
        }
    }
    private val window = 1280 + 160 * 3
    private val mel: Tf
    private val emb: Tf
    private val clf: Tf
    private val clfFrames: Int
    private val raw = ShortArray(window)
    private val melFrames = ArrayDeque<FloatArray>()
    private val feats = ArrayDeque<FloatArray>()
    private var chunks = 0

    init {
        val o = { Interpreter.Options().apply { setNumThreads(2) } }
        val m = Interpreter(melFile, o()); m.resizeInput(0, intArrayOf(1, window)); m.allocateTensors(); mel = Tf(m)
        emb = Tf(Interpreter(embFile, o()))
        val c = Interpreter(clfFile, o())
        clfFrames = c.getInputTensor(0).shape().let { if (it.size >= 3) it[1] else 16 }
        clf = Tf(c)
    }

    fun reset() { raw.fill(0); melFrames.clear(); feats.clear(); chunks = 0 }

    /** [chunk] is exactly 1280 samples. Returns the wake word score, 0 while the buffers are still warming up. */
    fun process(chunk: ShortArray): Float {
        System.arraycopy(raw, chunk.size, raw, 0, raw.size - chunk.size)
        System.arraycopy(chunk, 0, raw, raw.size - chunk.size, chunk.size)
        val x = FloatArray(window) { raw[it].toFloat() }
        val spec = mel.run(x)
        val frames = spec.size / 32
        for (f in 0 until frames) melFrames.addLast(FloatArray(32) { spec[f * 32 + it] / 10f + 2f })
        while (melFrames.size > 120) melFrames.removeFirst()
        chunks++
        if (melFrames.size < 76) return 0f
        val e = FloatArray(76 * 32)
        val start = melFrames.size - 76
        for (i in 0 until 76) { val fr = melFrames[start + i]; System.arraycopy(fr, 0, e, i * 32, 32) }
        val v = emb.run(e)
        feats.addLast(v.copyOf(96))
        while (feats.size > 60) feats.removeFirst()
        if (feats.size < clfFrames || chunks < 8) return 0f
        val input = FloatArray(clfFrames * 96)
        val fs = feats.size - clfFrames
        for (i in 0 until clfFrames) System.arraycopy(feats[fs + i], 0, input, i * 96, 96)
        return clf.run(input).firstOrNull()?.coerceIn(0f, 1f) ?: 0f
    }

    override fun close() { runCatching { mel.ip.close() }; runCatching { emb.ip.close() }; runCatching { clf.ip.close() } }
}

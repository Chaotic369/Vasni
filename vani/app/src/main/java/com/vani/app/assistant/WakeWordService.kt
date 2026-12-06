package com.vani.app.assistant

import ai.picovoice.porcupine.Porcupine
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.vani.app.VaniApp
import com.vani.app.ui.MainActivity
import kotlinx.coroutines.*

/**
 * Always-on wake word using Picovoice Porcupine (on-device). It needs (1) a Picovoice AccessKey and (2) a custom "Vani"
 * .ppn keyword file trained for Android in the Picovoice Console. See README. The mic is released while Vani is
 * recognising speech, then re-opened. If key/model are missing the service stops itself and says why; other triggers keep working.
 */
class WakeWordService : Service() {
    private var job: Job? = null
    @Volatile private var paused = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("wake", "Wake word", NotificationManager.IMPORTANCE_LOW))
        val n = NotificationCompat.Builder(this, "wake").setSmallIcon(com.vani.app.R.drawable.ic_launcher).setContentTitle("Vani is listening for its wake word")
            .setContentText("Audio is processed on this device only.").setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
        startForeground(41, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        val app = VaniApp.get(this)
        app.controller.onWakePause = { paused = true }
        app.controller.onWakeResume = { paused = false }
        job?.cancel()
        job = scope.launch { loop(app) }
        return START_STICKY
    }

    private suspend fun loop(app: VaniApp) {
        val p = app.latestPrefs
        val key = app.settings.picoKey()
        if (key.isNullOrBlank() || p.wakeModelPath.isBlank() || !java.io.File(p.wakeModelPath).exists()) {
            app.controller.setNotice("Wake word needs a Picovoice AccessKey and a “Vani” .ppn file. See Settings > Wake word. Other triggers still work.")
            stopSelf(); return
        }
        val porcupine = try { Porcupine.Builder().setAccessKey(key).setKeywordPath(p.wakeModelPath).setSensitivity(p.wakeSensitivity).build(applicationContext) }
        catch (e: Exception) { app.controller.setNotice("Wake word failed to start: ${e.message}"); stopSelf(); return }
        val frame = porcupine.frameLength
        val minBuf = AudioRecord.getMinBufferSize(porcupine.sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        var rec: AudioRecord? = null
        val buf = ShortArray(frame)
        try {
            while (currentCoroutineContext().isActive) {
                if (paused) { rec?.run { stop(); release() }; rec = null; delay(200); continue }
                if (rec == null) {
                    rec = AudioRecord(MediaRecorder.AudioSource.MIC, porcupine.sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, frame * 2))
                    if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); rec = null; delay(1000); continue }
                    rec.startRecording()
                }
                val n = rec.read(buf, 0, frame)
                if (n == frame && porcupine.process(buf) >= 0) {
                    paused = true; rec.stop(); rec.release(); rec = null
                    withContext(Dispatchers.Main) { app.live.trigger("Wake word") }
                }
            }
        } finally { rec?.run { runCatching { stop() }; release() }; porcupine.delete() }
    }

    override fun onDestroy() { job?.cancel(); scope.cancel(); super.onDestroy() }
    companion object {
        fun start(c: Context) = c.startForegroundService(Intent(c, WakeWordService::class.java))
        fun stop(c: Context) { c.stopService(Intent(c, WakeWordService::class.java)) }
    }
}

package de.gespraechsanteil

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlin.concurrent.thread

/**
 * Vordergrund-Dienst: nimmt das Mikrofon auf (nur im Arbeitsspeicher, es wird
 * nichts gespeichert), erkennt Sprachabschnitte und ordnet sie Personen zu.
 */
class ListeningService : Service() {

    @Volatile private var active = false
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopListening()
            return START_NOT_STICKY
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf(); return START_NOT_STICKY
        }
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification("Hört zu …"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
        if (!active) {
            active = true
            worker = thread(name = "listening") { runLoop() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        active = false
        worker?.join(2000)
        Session.update { it.copy(running = false, speechNow = false) }
        super.onDestroy()
    }

    private fun stopListening() {
        active = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @SuppressLint("MissingPermission") // wird in onStartCommand geprüft
    private fun runLoop() {
        Session.update { it.copy(running = true, loadingModels = true, error = null) }
        var record: AudioRecord? = null
        try {
            Models.load(assets)
            val vad = Models.vad!!
            val extractor = Models.extractor!!
            vad.reset()
            Session.update { it.copy(loadingModels = false) }

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, SAMPLE_RATE * 2),
            )
            check(record.state == AudioRecord.STATE_INITIALIZED) { "Mikrofon nicht verfügbar" }
            record.startRecording()

            val buf = ShortArray(SAMPLE_RATE / 10) // 100 ms
            val startElapsed = Session.state.value.elapsedSeconds
            var samplesRead = 0L
            var lastNotify = 0L

            while (active) {
                val n = record.read(buf, 0, buf.size)
                if (n <= 0) continue
                samplesRead += n
                val samples = FloatArray(n) { buf[it] / 32768f }
                vad.acceptWaveform(samples)

                while (!vad.empty()) {
                    val seg = vad.front().samples
                    vad.pop()
                    handleSegment(extractor, seg)
                }

                Session.update {
                    it.copy(
                        speechNow = vad.isSpeechDetected(),
                        elapsedSeconds = startElapsed + samplesRead.toDouble() / SAMPLE_RATE,
                    )
                }
                val now = System.currentTimeMillis()
                if (now - lastNotify > 5000) { lastNotify = now; updateNotification() }
            }
            // Restliche Sprache verarbeiten
            vad.flush()
            while (!vad.empty()) {
                handleSegment(extractor, vad.front().samples); vad.pop()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Fehler beim Zuhören", t)
            Session.update { it.copy(error = t.message ?: t.toString()) }
            active = false
            stopSelf()
        } finally {
            record?.run { try { stop() } catch (_: Exception) {}; release() }
            Session.update { it.copy(running = false, loadingModels = false, speechNow = false) }
        }
    }

    private fun handleSegment(extractor: SpeakerEmbeddingExtractor, samples: FloatArray) {
        val seconds = samples.size.toDouble() / SAMPLE_RATE
        if (seconds < MIN_SEGMENT_SEC) return
        val embedding = try {
            val stream = extractor.createStream()
            stream.acceptWaveform(samples, SAMPLE_RATE)
            stream.inputFinished()
            val e = if (extractor.isReady(stream)) extractor.compute(stream) else null
            stream.release()
            e
        } catch (t: Throwable) {
            Log.w(TAG, "Embedding fehlgeschlagen", t); null
        }
        val id = synchronized(Session.tracker) {
            Session.tracker.assign(
                embedding, seconds,
                reliable = seconds >= RELIABLE_SEGMENT_SEC,
                audio = samples,
            )
        }
        Session.publishShares(lastSpeakerId = id ?: Session.state.value.lastSpeakerId)
    }

    private fun updateNotification() {
        val text = Session.state.value.speakers.take(4)
            .joinToString("  ·  ") { "${it.name}: ${"%.0f".format(it.percent)} %" }
            .ifEmpty { "Hört zu …" }
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Zuhören", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ListeningService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Stopp", stop)
            .build()
    }

    /** Modelle einmal pro Prozess laden (dauert ~1 s). */
    private object Models {
        var vad: Vad? = null
        var extractor: SpeakerEmbeddingExtractor? = null

        @Synchronized
        fun load(assets: android.content.res.AssetManager) {
            if (vad == null) {
                vad = Vad(
                    assets,
                    VadModelConfig(
                        sileroVadModelConfig = SileroVadModelConfig(
                            model = "silero_vad.onnx",
                            threshold = 0.5f,
                            minSilenceDuration = 0.3f,
                            minSpeechDuration = 0.25f,
                            windowSize = 512,
                            // Lange Redebeiträge werden in Stücke geteilt, damit
                            // Sprecherwechsel ohne Pause nicht untergehen.
                            maxSpeechDuration = 4.0f,
                        ),
                        sampleRate = SAMPLE_RATE,
                        numThreads = 1,
                    ),
                )
            }
            if (extractor == null) {
                extractor = SpeakerEmbeddingExtractor(
                    assets,
                    SpeakerEmbeddingExtractorConfig(model = "speaker_embedding.onnx", numThreads = 2),
                )
            }
        }
    }

    companion object {
        private const val TAG = "GespraechsAnteil"
        const val SAMPLE_RATE = 16000
        private const val MIN_SEGMENT_SEC = 0.25
        /** Ab dieser Länge ist ein Embedding verlässlich genug für neue Personen. */
        private const val RELIABLE_SEGMENT_SEC = 1.0
        private const val CHANNEL_ID = "listening"
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "de.gespraechsanteil.STOP"

        fun start(ctx: Context) =
            ContextCompat.startForegroundService(ctx, Intent(ctx, ListeningService::class.java))

        fun stop(ctx: Context) =
            ctx.startService(Intent(ctx, ListeningService::class.java).setAction(ACTION_STOP))
    }
}

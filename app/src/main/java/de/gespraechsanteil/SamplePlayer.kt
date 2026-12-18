package de.gespraechsanteil

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.abs

/** Spielt eine Hörprobe (16 kHz, mono) direkt aus dem Arbeitsspeicher ab. */
object SamplePlayer {
    private var track: AudioTrack? = null

    @Synchronized
    fun play(samples: FloatArray) {
        stop()
        if (samples.isEmpty()) return
        // Auf gut hörbare Lautstärke bringen (leise Sprecher am Tischende).
        val peak = samples.maxOf { abs(it) }.coerceAtLeast(1e-4f)
        val gain = (0.9f / peak).coerceAtMost(8f)
        val pcm = ShortArray(samples.size) {
            (samples[it] * gain * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
        }
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(ListeningService.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build()
        t.write(pcm, 0, pcm.size)
        t.play()
        track = t
    }

    @Synchronized
    fun stop() {
        track?.run {
            try { stop() } catch (_: IllegalStateException) {}
            release()
        }
        track = null
    }
}

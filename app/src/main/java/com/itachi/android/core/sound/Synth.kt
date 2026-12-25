package com.itachi.android.core.sound

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Procedural audio cues ported in spirit from Itachi.Core/Sound/Synth.cs (MIT-licensed).
 * Zero external audio assets required; plays cleanly through Android AudioTrack.
 */
object CueSynth {
    private const val SAMPLE_RATE = 24000

    enum class Cue { WAKE, DONE, WARN, ERROR, TICK }

    fun render(cue: Cue): ShortArray {
        val (durSec, freqs) = when (cue) {
            Cue.WAKE -> 0.18 to listOf(523.25, 783.99)
            Cue.DONE -> 0.22 to listOf(659.25, 987.77)
            Cue.WARN -> 0.24 to listOf(440.0, 349.23)
            Cue.ERROR -> 0.28 to listOf(220.0, 185.0)
            Cue.TICK -> 0.06 to listOf(880.0)
        }
        val n = (SAMPLE_RATE * durSec).toInt()
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toDouble() / SAMPLE_RATE
            val env = (1.0 - exp(-t * 80.0)) * exp(-t * (6.0 / durSec))
            var sample = 0.0
            freqs.forEachIndexed { idx, f ->
                val shift = idx * durSec * 0.35
                if (t >= shift) {
                    val lt = t - shift
                    sample += sin(2.0 * PI * f * lt) * exp(-lt * 10.0)
                }
            }
            val scaled = (sample / freqs.size * env * 0.45 * 32767.0).toInt().coerceIn(-32767, 32767)
            out[i] = scaled.toShort()
        }
        return out
    }

    private val executor = java.util.concurrent.Executors.newSingleThreadExecutor()

    fun playAsync(cue: Cue) {
        executor.execute {
            runCatching {
                val pcm = render(cue)
                val minBuf = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf <= 0) return@runCatching
                val bufSize = maxOf(pcm.size * 2, minBuf)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                try {
                    if (track.state == AudioTrack.STATE_INITIALIZED) {
                        track.write(pcm, 0, pcm.size)
                        track.play()
                        Thread.sleep((pcm.size * 1000L / SAMPLE_RATE) + 60L)
                    }
                } finally {
                    runCatching { track.stop() }
                    track.release()
                }
            }
        }
    }
}

package dev.r1pilot.app.hardware

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Ultra-lightweight 16 kHz mono WAV recorder for PTT voice dictation.
 * Releases AudioRecord immediately on PTT release to avoid audio-DSP battery drain.
 */
class VoiceRecorder {
    companion object {
        private const val SAMPLE_RATE = 16000
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    }

    @Volatile
    private var recording = false
    private var recorder: AudioRecord? = null
    private var worker: Thread? = null
    private var pcmBuffer = ByteArrayOutputStream()

    @SuppressLint("MissingPermission")
    fun start(onLevel: (Float) -> Unit): Boolean {
        if (recording) return true
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (minBuf <= 0) return false

        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            CHANNEL_CONFIG,
            AUDIO_FORMAT,
            minBuf * 2
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return false
        }

        pcmBuffer = ByteArrayOutputStream(SAMPLE_RATE * 2 * 4)
        recorder = rec
        recording = true
        rec.startRecording()

        worker = Thread {
            val chunk = ShortArray(512)
            val bytes = ByteArray(chunk.size * 2)
            var tick = 0
            while (recording) {
                val read = rec.read(chunk, 0, chunk.size)
                if (read > 0) {
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = chunk[i].toInt()
                        sumSq += (s * s).toDouble()
                        bytes[i * 2] = (s and 0xFF).toByte()
                        bytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                    }
                    pcmBuffer.write(bytes, 0, read * 2)
                    val rms = sqrt(sumSq / read)
                    // High-sensitivity sqrt gain curve + subtle live floor so active capture is unmistakable
                    val speechLevel = sqrt((rms / 2400.0).coerceIn(0.0, 1.0)).toFloat()
                    val pulseFloor = 0.16f + 0.08f * ((tick % 6) / 5f)
                    tick++
                    onLevel(maxOf(speechLevel, pulseFloor).coerceIn(0.15f, 1f))
                }
            }
        }.also { it.start() }

        return true
    }

    fun stopAndBuildWav(): ByteArray? {
        if (!recording) return null
        recording = false
        try {
            worker?.join(600)
        } catch (_: InterruptedException) {
        }
        worker = null
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        recorder?.release()
        recorder = null

        val pcm = pcmBuffer.toByteArray()
        // Ignore ultra-short accidental taps (< 220ms)
        if (pcm.size < SAMPLE_RATE / 2) return null
        return wrapWavHeader(pcm, SAMPLE_RATE, 1, 16)
    }

    private fun wrapWavHeader(pcm: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort((channels * bitsPerSample / 8).toShort())
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray())
        header.putInt(pcm.size)

        val out = ByteArray(44 + pcm.size)
        System.arraycopy(header.array(), 0, out, 0, 44)
        System.arraycopy(pcm, 0, out, 44, pcm.size)
        return out
    }
}

package dev.r1pilot.app.hardware

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File
import java.io.FileInputStream

/**
 * Non-blocking speaker playback for spoken agent replies on the Rabbit R1.
 * Uses prepareAsync() + USAGE_MEDIA so it never stalls the UI thread and continues
 * speaking cleanly even if the TFT screen dims to save battery.
 */
class AudioReplyPlayer(private val context: Context) {
    private var player: MediaPlayer? = null

    fun playBytes(bytes: ByteArray) {
        stop()
        if (bytes.isEmpty()) return
        try {
            val tmp = File(context.cacheDir, "r1_reply_${System.currentTimeMillis()}.m4a")
            tmp.writeBytes(bytes)
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            FileInputStream(tmp).use { fis ->
                mp.setDataSource(fis.fd)
            }
            mp.setOnPreparedListener {
                if (player === it) {
                    it.start()
                } else {
                    it.release()
                }
            }
            mp.setOnCompletionListener {
                it.release()
                if (player === it) player = null
                tmp.delete()
            }
            mp.setOnErrorListener { it, _, _ ->
                it.release()
                if (player === it) player = null
                tmp.delete()
                true
            }
            player = mp
            mp.prepareAsync()
        } catch (_: Exception) {
            stop()
        }
    }

    fun stop() {
        val current = player
        player = null
        if (current != null) {
            runCatching { if (current.isPlaying) current.stop() }
            runCatching { current.release() }
        }
    }
}

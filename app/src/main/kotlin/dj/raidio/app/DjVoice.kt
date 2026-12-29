package dj.raidio.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import dj.raidio.core.Clip
import dj.raidio.core.Voice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Plays the DJ over the music. Asking for "may duck" focus makes Android lower Spotify, as navigation apps do. */
class DjVoice(
    private val context: Context,
    private val log: (String) -> Unit,
    private val synthesize: suspend (String) -> ByteArray,
) : Voice {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        // A permanent loss is just Spotify starting the next song; a transient one is a call or alarm.
        .setOnAudioFocusChangeListener { if (it == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) stop() }.build()
    @Volatile private var done: CompletableDeferred<Unit>? = null

    override suspend fun prepare(text: String): Clip {
        val bytes = synthesize(text)
        return withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "dj").apply { mkdirs() }
            dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(5).forEach { it.delete() }
            val file = File.createTempFile("break", ".mp3", dir).apply { writeBytes(bytes) }
            val player = MediaPlayer()
            try {
                player.setDataSource(file.path)
                player.prepare()
                if (player.duration <= 0) throw IOException("The voice model returned unusable audio")
                Clip(player.duration.toLong(), file.path)
            } finally {
                player.release()
            }
        }
    }

    override suspend fun speak(clip: Clip) {
        val finished = CompletableDeferred<Unit>()
        done = finished
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(attributes)
            player.setDataSource(clip.ref)
            player.setOnCompletionListener { finished.complete(Unit) }
            player.setOnErrorListener { _, what, extra -> log("Voice playback error $what/$extra"); finished.complete(Unit); true }
            player.prepare()
            if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { log("Audio is busy, DJ stays quiet"); return }
            player.start()
            finished.await()
        } catch (e: IOException) {
            log("Voice playback failed: ${e.message}")
        } finally {
            player.release()
            audio.abandonAudioFocusRequest(focus)
            done = null
        }
    }

    override fun duckAgain() { audio.requestAudioFocus(focus) }
    override fun stop() { done?.complete(Unit) }
}

package dj.raidio.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.audiofx.LoudnessEnhancer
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
    /** How much louder (or quieter) than recorded the DJ is, in decibels. */
    private val gain: () -> Int,
    private val synthesize: suspend (String) -> ByteArray,
) : Voice {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener(::focusChanged).build()
    private var regained = 0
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
        var booster: LoudnessEnhancer? = null
        val finished = CompletableDeferred<Unit>()
        done = finished
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(attributes)
            player.setDataSource(clip.ref)
            player.setOnCompletionListener { finished.complete(Unit) }
            player.setOnErrorListener { _, what, extra -> log("Voice playback error $what/$extra"); finished.complete(Unit); true }
            player.prepare()
            booster = amplify(player)
            regained = 0
            if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { log("Audio is busy, DJ stays quiet"); return }
            player.start()
            finished.await()
        } catch (e: IOException) {
            log("Voice playback failed: ${e.message}")
        } finally {
            booster?.release()
            player.release()
            audio.abandonAudioFocusRequest(focus)
            done = null
        }
    }

    /** A player can only turn itself down, so more than recorded needs an effect. */
    private fun amplify(player: MediaPlayer): LoudnessEnhancer? {
        val db = gain()
        if (db <= 0) {
            val volume = Math.pow(10.0, db / 20.0).toFloat()
            player.setVolume(volume, volume)
            return null
        }
        return try {
            LoudnessEnhancer(player.audioSessionId).apply { setTargetGain(db * 100); enabled = true }
        } catch (e: RuntimeException) {
            log("This phone cannot make the DJ louder: ${e.message}")
            null
        }
    }

    private fun focusChanged(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> stop() // A call or an alarm.
            // Spotify takes over when it starts the next song. Lower it again at once, but never fight over it.
            AudioManager.AUDIOFOCUS_LOSS -> if (done != null && regained++ < 3) duckAgain()
        }
    }

    override fun duckAgain() { audio.requestAudioFocus(focus) }
    override fun stop() { done?.complete(Unit) }
}

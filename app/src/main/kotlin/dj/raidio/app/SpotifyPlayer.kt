package dj.raidio.app

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.net.Uri
import android.provider.Settings
import android.provider.Settings.Secure
import dj.raidio.core.*
import kotlinx.coroutines.delay

/**
 * Controls the installed Spotify app without its developer API: songs are opened by link, because Spotify ignores
 * requests to play from other apps, and Android's media sessions tell what is playing.
 */
class SpotifyPlayer(
    private val context: Context,
    private val log: (String) -> Unit,
    private val notice: (String) -> Unit,
) : MusicPlayer {
    private val listener = ComponentName(context, MediaAccessService::class.java)
    private val sessions = context.getSystemService(MediaSessionManager::class.java)

    fun hasAccess() = Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
        .split(":").any { ComponentName.unflattenFromString(it) == listener }

    fun installed() = context.packageManager.getLaunchIntentForPackage(PACKAGE) != null

    private fun controller(): MediaController? = try {
        sessions.getActiveSessions(listener).firstOrNull { it.packageName == PACKAGE }
    } catch (e: SecurityException) {
        null
    }

    override fun now(): NowPlaying? {
        val c = controller() ?: return null
        val meta = c.metadata ?: return null
        val s = c.playbackState ?: return null
        val playing = s.state == PlaybackState.STATE_PLAYING
        val since = if (playing) ((SystemClock.elapsedRealtime() - s.lastPositionUpdateTime) * s.playbackSpeed).toLong() else 0
        return NowPlaying(
            meta.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
            meta.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),
            (s.position + since).coerceAtLeast(0),
            meta.getLong(MediaMetadata.METADATA_KEY_DURATION),
            playing,
        )
    }

    override fun pause() { controller()?.transportControls?.pause() }
    override fun resume() { controller()?.transportControls?.play() }

    override suspend fun play(song: Song): NowPlaying? {
        if (!hasAccess()) { log("Notification access is missing"); return null }
        waitForUnlock()
        val wasInFront = (context.applicationContext as App).inFront
        for (id in song.trackIds.take(2)) {
            val began = SystemClock.elapsedRealtime()
            val before = now()
            if (!open("spotify:track:$id")) return null
            val started = confirm(song, before)
            if (wasInFront) comeBack()
            if (started != null) {
                log("Started in ${SystemClock.elapsedRealtime() - began} ms: ${started.title}")
                return started
            }
            log("Link $id did not start ${song.title}; Spotify shows: ${now()?.let { "${it.title} – ${it.artist}, playing=${it.playing}" } ?: "nothing"}")
        }
        if (song.trackIds.isEmpty()) log("No Spotify link for ${song.title}")
        return null
    }

    fun canOpenSongs() = Settings.canDrawOverlays(context)

    /** Spotify holds back a song opened on a locked phone, and would play something else meanwhile. */
    private suspend fun waitForUnlock() {
        val lock = context.getSystemService(KeyguardManager::class.java)
        if (!lock.isKeyguardLocked) return
        log("Phone is locked, waiting")
        pause()
        notice("Unlock your phone to start the next song")
        while (lock.isKeyguardLocked) delay(300)
        notice("")
    }

    private fun open(link: String): Boolean = try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(PACKAGE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: Exception) {
        log("Could not open Spotify: ${e.message}")
        false
    }

    private fun comeBack() {
        try {
            context.startActivity(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        } catch (e: Exception) {
            log("Could not come back: ${e.message}")
        }
    }

    /** Waits for the opened song. Starts it if Spotify loaded it without playing. */
    private suspend fun confirm(song: Song, before: NowPlaying?): NowPlaying? {
        var other = ""
        var otherTicks = 0
        repeat(80) { i ->
            delay(100)
            val now = now() ?: return@repeat
            val ours = TrackMatch.matches(song, now.title, now.artist)
            // The link is exact, so a differently spelled title counts too, but only if it stays: at the end of
            // a song Spotify can move on to its own next one just before ours loads.
            val name = "${now.title}/${now.artist}"
            otherTicks = if (name == other) otherTicks + 1 else 0
            other = name
            val switched = now.title.isNotEmpty() && (now.title != before?.title || now.artist != before.artist) && otherTicks >= 30
            if (now.playing && (ours || switched)) return now
            if (ours && i % 15 == 14) controller()?.transportControls?.play()
        }
        return null
    }

    companion object { const val PACKAGE = "com.spotify.music" }
}

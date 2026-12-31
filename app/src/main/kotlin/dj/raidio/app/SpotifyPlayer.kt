package dj.raidio.app

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.PowerManager
import android.os.SystemClock
import android.net.Uri
import android.provider.Settings
import android.provider.Settings.Secure
import dj.raidio.core.*
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Controls the installed Spotify app. With a Client ID, songs are started through Spotify's official connection.
 * Without one they are opened by link, because Spotify ignores requests to play from unknown apps. Android's media
 * sessions tell what is playing in both cases.
 */
class SpotifyPlayer(
    private val app: App,
    private val remote: SpotifyRemote,
    private val log: (String) -> Unit,
    private val notice: (String) -> Unit,
) : MusicPlayer {
    private val context: Context = app
    private val curtain = Curtain(app)
    private val lineUp = LineUp()
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    override var startLatencyMs = 1_500L
        private set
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
        if (song.trackIds.isEmpty()) log("No Spotify link for ${song.title}")
        if (remote.ready()) {
            startRemotely(song)?.let { return it }
            // Nothing can be opened on a locked phone, so wait there.
            if (phoneLocked()) waitForUnlock()
        }
        val front = app.front ?: return openFirst(song, comesBack = false)
        return curtain.hide(front) { openFirst(song, comesBack = true) }
    }

    private suspend fun openFirst(song: Song, comesBack: Boolean): NowPlaying? = coroutineScope {
        for (id in song.trackIds.take(2)) {
            val began = SystemClock.elapsedRealtime()
            val before = now()
            if (!open("spotify:track:$id")) return@coroutineScope null
            // Don't leave the listener behind a still picture if Spotify is slow.
            val back = launch { delay(4_000); if (comesBack) comeBack() }
            val started = confirm(song, before)
            back.cancel()
            if (comesBack) comeBack()
            if (started != null) {
                val took = SystemClock.elapsedRealtime() - began
                // The first start also has to launch Spotify, so it says nothing about later ones.
                if (before != null) startLatencyMs = (startLatencyMs + (took - started.positionMs).coerceIn(300, 5_000)) / 2
                log("Started in $took ms: ${started.title}")
                return@coroutineScope started
            }
            log("Link $id did not start ${song.title}; Spotify shows: ${now()?.let { "${it.title} – ${it.artist}, playing=${it.playing}" } ?: "nothing"}")
        }
        null
    }

    private suspend fun startRemotely(song: Song): NowPlaying? {
        val first = song.trackIds.firstOrNull() ?: return null
        val began = SystemClock.elapsedRealtime()
        val before = now()
        fun started(now: NowPlaying, how: String) = now.also {
            val took = SystemClock.elapsedRealtime() - began
            if (before != null) startLatencyMs = (startLatencyMs + (took - it.positionMs).coerceIn(300, 5_000)) / 2
            log("$how in $took ms: ${it.title}${if (phoneLocked()) " (phone locked)" else ""}")
        }
        if (lineUp.take(first)) {
            // Spotify may have gone on to it already.
            if (before != null && before.playing && TrackMatch.matches(song, before.title, before.artist)) return started(before, "From the queue")
            if (remote.next()) confirmQueued(song, first)?.let { return started(it, "From the queue") }
            lineUp.distrust()
            log("The queue held something else, so songs are started directly from now on")
        }
        for (id in song.trackIds.take(2)) {
            if (remote.play(id)) confirm(song, before)?.let { return started(it, "Started") }
            if (!remote.isConnected()) return null
        }
        return null
    }

    private suspend fun confirmQueued(song: Song, id: String): NowPlaying? {
        repeat(25) {
            delay(100)
            val now = now()
            if (now != null && now.playing && (TrackMatch.matches(song, now.title, now.artist) || remote.current() == "spotify:track:$id")) return now
        }
        return null
    }

    override suspend fun lineUp(song: Song) {
        val id = song.trackIds.firstOrNull() ?: return
        if (!remote.ready() || !lineUp.add(id)) return
        if (remote.queue(id)) log("Queued: ${song.title}") else lineUp.distrust()
    }

    /** Plays the end of one song, queues the next and reports whether Spotify went on to it. */
    suspend fun testQueue(first: Song, second: Song, tell: (String) -> Unit): String {
        if (!hasAccess()) return "Turn on notification access first."
        val on = startRemotely(first) ?: return "Spotify did not start the song. See Settings, Usage and log."
        lineUp(second)
        if (!lineUp.trusted) return "Spotify did not queue the song. Close rAIdio DJ completely, then try again."
        remote.seek(on.durationMs - 25_000)
        tell("Lock your phone now. In 25 seconds, ${second.title} should start by itself.")
        var locked = false
        repeat(90) {
            delay(500)
            locked = locked || phoneLocked()
            val now = now()
            if (now != null && now.playing && TrackMatch.matches(second, now.title, now.artist)) {
                lineUp.take(second.trackIds.first())
                val result = if (locked) "The queue works on the locked phone" else "The queue works, but the phone was not locked"
                log(result)
                return result
            }
        }
        lineUp.distrust()
        return "Spotify did not go on to ${second.title}. It shows: ${now()?.title ?: "nothing"}".also(log)
    }

    private fun phoneLocked() = keyguard.isKeyguardLocked || !power.isInteractive

    override fun locked() = phoneLocked() && !remote.isConnected()

    fun canOpenSongs() = Settings.canDrawOverlays(context)

    /** Spotify holds back a song opened on a locked phone, and would play something else meanwhile. */
    override suspend fun awaitUnlocked() {
        if (remote.ready() || !phoneLocked()) return
        waitForUnlock()
    }

    private suspend fun waitForUnlock() {
        log("Phone is locked, waiting")
        pause()
        notice("Unlock your phone to start the next song")
        while (phoneLocked()) delay(300)
        notice("")
    }

    private fun open(link: String): Boolean = try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(PACKAGE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        true
    } catch (e: Exception) {
        log("Could not open Spotify: ${e.message}")
        false
    }

    /** Runs [block] with Spotify on the screen, then returns here. */
    suspend fun withSpotifyOpen(block: suspend () -> Unit) {
        val intent = context.packageManager.getLaunchIntentForPackage(PACKAGE) ?: throw IOException("Spotify is not installed")
        context.startActivity(intent)
        try {
            delay(2_000)
            block()
        } finally {
            comeBack()
        }
    }

    private fun comeBack() {
        try {
            context.startActivity(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NO_ANIMATION))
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

package dj.raidio.app

import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings.Secure
import dj.raidio.core.*
import kotlinx.coroutines.delay

/** Controls the installed Spotify app through Android's media sessions. No Spotify developer API involved. */
class SpotifyPlayer(private val context: Context, private val log: (String) -> Unit) : MusicPlayer {
    private val listener = ComponentName(context, MediaAccessService::class.java)
    private val sessions = context.getSystemService(MediaSessionManager::class.java)
    private var preferIntent = false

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
        val routes = listOf<Pair<String, suspend (Song) -> Boolean>>("media session" to ::bySession, "search intent" to ::byIntent)
        for ((name, start) in if (preferIntent) routes.reversed() else routes) {
            val began = SystemClock.elapsedRealtime()
            if (!start(song)) continue
            val started = confirm(song)
            if (started != null) {
                preferIntent = name == "search intent"
                log("Started via $name in ${SystemClock.elapsedRealtime() - began} ms: ${started.title}")
                return started
            }
            log("$name did not start ${song.title}; Spotify shows: ${now()?.let { "${it.title} – ${it.artist}" } ?: "nothing"}")
        }
        return null
    }

    private suspend fun bySession(song: Song): Boolean {
        val c = controller() ?: wake() ?: return false
        c.transportControls.playFromSearch("${song.title} ${song.artist}", extras(song))
        return true
    }

    private suspend fun byIntent(song: Song): Boolean = try {
        context.startActivity(Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(PACKAGE)
            .putExtras(extras(song)).putExtra(SearchManager.QUERY, "${song.title} ${song.artist}")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: Exception) {
        log("Search intent failed: ${e.message}")
        false
    }

    /** Spotify has no media session until it has been opened. */
    private suspend fun wake(): MediaController? {
        val launch = context.packageManager.getLaunchIntentForPackage(PACKAGE) ?: run { log("Spotify is not installed"); return null }
        log("Opening Spotify")
        try { context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { log("Could not open Spotify: ${e.message}") }
        repeat(40) { delay(250); controller()?.let { return it } }
        log("Spotify opened but has no media session yet")
        return null
    }

    private suspend fun confirm(song: Song): NowPlaying? {
        repeat(60) {
            delay(100)
            now()?.let { if (it.playing && TrackMatch.matches(song, it.title, it.artist)) return it }
        }
        return null
    }

    private fun extras(song: Song) = Bundle().apply {
        putString(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/audio")
        putString(MediaStore.EXTRA_MEDIA_TITLE, song.title)
        putString(MediaStore.EXTRA_MEDIA_ARTIST, song.artist)
    }

    companion object { const val PACKAGE = "com.spotify.music" }
}

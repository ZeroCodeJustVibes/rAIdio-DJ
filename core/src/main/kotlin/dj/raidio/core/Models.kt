package dj.raidio.core

import kotlinx.serialization.Serializable

@Serializable
data class Song(
    val title: String,
    val artist: String,
    /** The artist line with all featured artists, if there are any. */
    val credit: String = "",
    /** Spotify's ids for this song, best first. */
    val trackIds: List<String> = emptyList(),
    /** The listener named this very song. */
    val asked: Boolean = false,
)

data class NowPlaying(
    val title: String,
    val artist: String,
    val positionMs: Long,
    val durationMs: Long,
    val playing: Boolean,
)

/** A spoken clip that is ready to play. [ref] is whatever the voice needs to find it again. */
data class Clip(val durationMs: Long, val ref: String)

enum class Language(val label: String) { ENGLISH("English"), GERMAN("Deutsch") }

data class ShowConfig(val talkLevel: Int = 3, val language: Language = Language.ENGLISH)

interface MusicPlayer {
    /** How long a song usually takes from [play] until it is heard. */
    val startLatencyMs: Long
    /** Starts [song] and returns what is really playing, or null if it could not be started. */
    suspend fun play(song: Song): NowPlaying?
    /** Puts [song] in the player's own queue, if it can, so it follows even if [play] comes too late. */
    suspend fun lineUp(song: Song) {}
    fun now(): NowPlaying?
    /** Whether [play] cannot work now because the phone is locked. */
    fun locked(): Boolean
    /** Returns at once if [play] can work. Otherwise stops the music and waits until it can. */
    suspend fun awaitUnlocked()
    fun pause()
    fun resume()
}

/**
 * Keeps track of what we put in the player's queue. Songs cannot be taken out again, so once something else
 * may be in front of ours, going on to the queue is no longer safe and songs are started directly.
 */
class LineUp {
    private var waiting: String? = null
    var trusted = true
        private set

    /** Whether to queue [id] now. */
    fun add(id: String): Boolean {
        if (waiting == id) return false
        if (waiting != null) trusted = false
        if (trusted) waiting = id
        return trusted
    }

    /** Whether [id] is the next song in the queue. Either way, the queue is not expected to hold it afterwards. */
    fun take(id: String): Boolean {
        val hit = trusted && waiting == id
        if (waiting != null && !hit) trusted = false
        waiting = null
        return hit
    }

    /** The queue held something else, or it is not known whether a song got in. */
    fun distrust() { trusted = false; waiting = null }
}

interface Voice {
    suspend fun prepare(text: String): Clip
    /** Speaks over the music and returns when finished or stopped. */
    suspend fun speak(clip: Clip)
    /** Lowers the music again after a new song has grabbed the audio while we are speaking. */
    fun duckAgain()
    fun stop()
}

interface Brain {
    suspend fun pickSongs(mood: String, avoid: List<Song>, count: Int): List<Song>
    /** Milliseconds until the singing starts, or null if unknown. */
    suspend fun introMs(song: Song): Long?
    suspend fun script(request: ScriptRequest): String
}

data class ScriptRequest(
    val song: Song,
    val previous: Song?,
    val mood: String,
    val opening: Boolean,
    val targetSeconds: Int,
    val language: Language,
    /** Something else to chat about in this break. */
    val topic: String? = null,
)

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
    fun now(): NowPlaying?
    /** Whether [play] cannot work now because the phone is locked. [playNext] still can. */
    fun locked(): Boolean
    /** Waits until [play] can work. */
    suspend fun awaitUnlocked()
    /** What the player would play next by itself, if it says so. */
    fun upNext(): Song?
    /** Goes on to the player's own next song. */
    suspend fun playNext(): NowPlaying?
    fun pause()
    fun resume()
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

package dj.raidio.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException

enum class Phase { IDLE, PLANNING, ON_AIR, PAUSED, STOPPED }

data class ShowState(
    val phase: Phase = Phase.IDLE,
    val mood: String = "",
    val current: Song? = null,
    val queue: List<Song> = emptyList(),
    val djText: String = "",
    val speaking: Boolean = false,
    val message: String = "",
)

/** Runs the show: keeps the queue filled, prepares each break early and times talk against music. */
class ShowEngine(
    private val brain: Brain,
    private val music: MusicPlayer,
    private val voice: Voice,
    private val config: () -> ShowConfig,
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow(ShowState())
    val state = _state.asStateFlow()

    private class Break(val clip: Clip, val text: String, val introMs: Long?) {
        val leadMs get() = BreakTiming.leadMs(clip.durationMs, introMs)
    }
    private class Segment(val song: Song, val talk: Deferred<Break?>)

    private val played = mutableListOf<Song>()
    @Volatile private var skip = false
    @Volatile private var newMood: String? = null

    /** Shows a message from the player, such as why a song has to wait. */
    fun notice(message: String) = _state.update { it.copy(message = message) }

    fun skip() { skip = true; voice.stop() }

    fun changeMood(mood: String) { newMood = mood; _state.update { it.copy(message = "Changing the set after this song") } }

    fun togglePause() {
        if (_state.value.phase == Phase.PAUSED) {
            _state.update { it.copy(phase = Phase.ON_AIR, message = "") }
            music.resume()
        } else if (_state.value.phase == Phase.ON_AIR) {
            _state.update { it.copy(phase = Phase.PAUSED, message = "") }
            voice.stop()
            music.pause()
        }
    }

    suspend fun run(mood: String): Unit = try {
        coroutineScope {
            _state.value = ShowState(Phase.PLANNING, mood, message = "Picking songs…")
            setQueue(brain.pickSongs(mood, emptyList(), BATCH))
            var refill: Job? = null
            var index = 0
            var failures = 0
            var previous: Song? = null
            var next = prepare(takeNext(), null, index)
            // The opening waits for its talk; later breaks are prepared while a song plays.
            _state.update { it.copy(message = "The DJ is getting ready…") }
            next.talk.join()

            while (true) {
                val segment = next
                skip = false
                val started = air(segment)
                played += segment.song
                if (started == null) {
                    log("Could not start: ${segment.song.title} – ${segment.song.artist}")
                    if (++failures >= MAX_FAILURES) throw IOException(
                        "Spotify did not start $MAX_FAILURES songs in a row. Open Settings and tap Test Spotify.")
                } else {
                    failures = 0
                    previous = segment.song
                    index++
                }
                if (_state.value.queue.isEmpty()) {
                    refill?.join()
                    if (_state.value.queue.isEmpty()) refill()
                }
                next = prepare(takeNext(), previous, index)
                if (_state.value.queue.size < REFILL_AT && refill?.isActive != true) refill = launch {
                    try { refill() } catch (e: CancellationException) { throw e } catch (e: Exception) { log("Refill failed: ${e.message}") }
                }
                if (started != null) {
                    // A changed request replaces everything that is lined up.
                    waitForEnd(started, next) {
                        val m = newMood!!
                        newMood = null
                        val songs = brain.pickSongs(m, played, BATCH)
                        refill?.cancelAndJoin()
                        next.talk.cancel()
                        _state.update { it.copy(mood = m, message = "New set is ready") }
                        setQueue(songs)
                        next = prepare(takeNext(), previous, index)
                        next
                    }
                }
            }
        }
    } catch (e: CancellationException) {
        _state.update { ShowState(Phase.STOPPED, it.mood) }
        throw e
    } catch (e: Exception) {
        log("Show stopped: ${e.message}")
        _state.update { ShowState(Phase.STOPPED, it.mood, message = e.message ?: "Something went wrong") }
    } finally {
        voice.stop()
    }

    private fun setQueue(songs: List<Song>) = _state.update { it.copy(queue = songs) }

    private fun takeNext(): Song {
        val song = _state.value.queue.first()
        setQueue(_state.value.queue.drop(1))
        return song
    }

    private suspend fun refill() {
        val s = _state.value
        val more = brain.pickSongs(s.mood, played + listOfNotNull(s.current) + s.queue, BATCH)
        _state.update { it.copy(queue = it.queue + more) }
    }

    private fun CoroutineScope.prepare(song: Song, previous: Song?, index: Int): Segment = Segment(song, async {
        val c = config()
        if (!TalkPolicy.shouldTalk(c.talkLevel, index)) return@async null
        try {
            val intro = brain.introMs(song)
            val text = brain.script(ScriptRequest(song, previous, _state.value.mood, previous == null,
                TalkPolicy.targetSeconds(c.talkLevel, intro), c.language))
            Break(voice.prepare(text), text, intro)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("DJ break failed: ${e.message}")
            _state.update { it.copy(message = "No talk for the next song: ${e.message}") }
            null
        }
    })

    private suspend fun air(segment: Segment): NowPlaying? = coroutineScope {
        val talk = withTimeoutOrNull(LATE_TALK_MS) { segment.talk.await() }
        if (talk == null) segment.talk.cancel()
        _state.update { it.copy(phase = Phase.ON_AIR, current = segment.song, djText = talk?.text.orEmpty(), message = "") }
        if (talk == null || config().talkLevel == 0) return@coroutineScope music.play(segment.song)

        if (talk.leadMs == 0L) {
            // The whole talk fits inside the intro.
            val started = music.play(segment.song) ?: return@coroutineScope null
            delay(BreakTiming.waitMs(talk.clip.durationMs, talk.introMs, started.positionMs))
            if (!skip && _state.value.phase == Phase.ON_AIR) speak(talk.clip)
            started
        } else {
            // Start talking over the outro of the last song, then bring in the new one underneath.
            val speaking = launch { speak(talk.clip) }
            delay(talk.leadMs)
            val started = music.play(segment.song)
            if (speaking.isActive) voice.duckAgain()
            speaking.join()
            started
        }
    }

    private suspend fun speak(clip: Clip) {
        _state.update { it.copy(speaking = true) }
        try { voice.speak(clip) } finally { _state.update { it.copy(speaking = false) } }
    }

    private suspend fun waitForEnd(started: NowPlaying, first: Segment, onNewMood: suspend () -> Segment) {
        var next = first
        var remaining = Long.MAX_VALUE
        while (true) {
            if (newMood != null) {
                try {
                    next = onNewMood()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("Mood change failed: ${e.message}")
                    _state.update { it.copy(message = "Keeping the current set: ${e.message}") }
                }
                remaining = 0 // The song may have ended while we were waiting for the new set.
            }
            if (skip) return
            val now = music.now()
            if (_state.value.phase != Phase.PAUSED && now != null && now.playing) {
                if (now.title != started.title || now.artist != started.artist) {
                    // Near the end this is Spotify moving on by itself. Earlier, the listener chose something else.
                    if (remaining < AUTO_ADVANCE_MS) return
                    _state.update { it.copy(phase = Phase.PAUSED, message = "You picked something else in Spotify. Skip to go back to the show.") }
                } else if (now.durationMs > 0) {
                    remaining = now.durationMs - now.positionMs
                    if (remaining <= leadOf(next) + TAIL_MS) return
                }
            }
            // Spotify can also just stop when a song is over.
            if (now?.playing != true && remaining < 3_000 && _state.value.phase != Phase.PAUSED) return
            delay(POLL_MS)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun leadOf(next: Segment): Long =
        if (next.talk.isCompleted && !next.talk.isCancelled) next.talk.getCompleted()?.leadMs ?: 0 else 0

    companion object {
        const val BATCH = 12
        const val REFILL_AT = 4
        const val MAX_FAILURES = 3
        const val POLL_MS = 250L
        const val TAIL_MS = 1_500L
        const val AUTO_ADVANCE_MS = 10_000L
        const val LATE_TALK_MS = 6_000L
    }
}

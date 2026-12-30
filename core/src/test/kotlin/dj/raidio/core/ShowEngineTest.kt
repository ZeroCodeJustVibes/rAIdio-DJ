package dj.raidio.core

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ShowEngineTest {
    private class Spoken(val from: Long, val to: Long)

    /** Fake world on virtual time: 60 s songs that take 1 s to start. */
    private class World(val t: TestScope, val introMs: Long?, val speechMs: Long, val level: Int = 3) : Brain, MusicPlayer, Voice {
        val starts = mutableListOf<Pair<Song, Long>>()
        val spoken = mutableListOf<Spoken>()
        val avoided = mutableListOf<List<Song>>()
        val requests = mutableListOf<ScriptRequest>()
        val heard = mutableListOf<Song>()
        var broken = false
        var brokenVoice = false
        var foreign: String? = null
        private var paused = false
        private var n = 0
        override val startLatencyMs = 1000L
        val now get() = t.testScheduler.currentTime
        val engine = ShowEngine(this, this, this, { ShowConfig(level) }, { heard += it })

        override suspend fun pickSongs(mood: String, avoid: List<Song>, count: Int): List<Song> { avoided += avoid.toList(); delay(2000); if (mood == "bad") error("offline"); return List(count) { Song("$mood ${n++}", "Band") } }
        override suspend fun introMs(song: Song) = introMs
        override suspend fun script(request: ScriptRequest): String { requests += request; delay(3000); return "text" }
        override suspend fun prepare(text: String): Clip { if (brokenVoice) error("no voice"); return Clip(speechMs, "x") }
        override suspend fun speak(clip: Clip) { val s = now; delay(clip.durationMs); spoken += Spoken(s, now) }
        override fun duckAgain() {}
        override fun stop() {}
        override suspend fun play(song: Song): NowPlaying? { delay(1000); if (broken) return null; starts += song to now; return now() }
        override fun now(): NowPlaying? {
            val (song, at) = starts.lastOrNull() ?: return null
            return NowPlaying(foreign ?: song.title, "Band", (now - at).coerceAtMost(60_000), 60_000, !paused && now - at < 60_000)
        }
        var isLocked = false
        val lockedAt = mutableListOf<Long>()
        override fun locked() = isLocked
        override suspend fun awaitUnlocked() { if (isLocked) { lockedAt += now; while (isLocked) delay(300) } }
        val linedUp = mutableListOf<Pair<Song, Long>>()
        override suspend fun lineUp(song: Song) { linedUp += song to now }
        override fun pause() { paused = true }
        override fun resume() { paused = false }
    }

    @Test fun `short talk bridges the change without a gap`() = runTest {
        val w = World(this, 15_000, 10_000)
        val job = launch { w.engine.run("rock") }
        advanceTimeBy(200_000)
        assertTrue(w.starts.size >= 3)
        w.spoken.zip(w.starts).forEach { (s, start) ->
            assertEquals(4_000, start.second - s.from)
            assertTrue(s.to in start.second..start.second + 15_000)
        }
        // The next song is heard before the last one is over, and no more than two seconds early.
        w.starts.zipWithNext().forEach { (a, b) -> assertTrue(b.second - a.second in 58_000..60_000, "${b.second - a.second}") }
        job.cancelAndJoin()
    }

    @Test fun `long talk starts over the outro and still ends before the vocals`() = runTest {
        val w = World(this, 5_000, 15_000)
        val job = launch { w.engine.run("rock") }
        advanceTimeBy(200_000)
        assertTrue(w.starts.size >= 3)
        w.spoken.zip(w.starts).forEach { (s, start) ->
            assertTrue(s.from < start.second)
            assertTrue(s.to in start.second..start.second + 5_000, "ended ${s.to - start.second} after start")
        }
        // The outro is talked over, not cut off early: songs run to within a few seconds of the end.
        assertTrue(w.starts[1].second - w.starts[0].second >= 57_000)
        job.cancelAndJoin()
    }

    @Test fun `queue refills without repeats and only the first break opens the show`() = runTest {
        val w = World(this, 15_000, 5_000)
        val job = launch { w.engine.run("rock") }
        advanceTimeBy(30 * 60_000L)
        assertTrue(w.starts.size > 25)
        assertEquals(w.starts.size, w.starts.map { it.first }.toSet().size)
        assertEquals(1, w.requests.count { it.opening })
        job.cancelAndJoin()
    }

    @Test fun `a station does not repeat its history`() = runTest {
        val w = World(this, 15_000, 5_000)
        val job = launch { w.engine.run("rock", listOf(Song("Old", "Band"))) }
        advanceTimeBy(100_000)
        assertEquals(listOf("Old"), w.avoided.first().map { it.title })
        assertEquals(w.starts.map { it.first }, w.heard)
        job.cancelAndJoin()
    }

    @Test fun `new mood changes the next song`() = runTest {
        val w = World(this, 15_000, 5_000)
        val job = launch { w.engine.run("rock") }
        advanceTimeBy(30_000)
        w.engine.changeMood("jazz")
        advanceTimeBy(60_000)
        assertTrue(w.starts[1].first.title.startsWith("jazz"))
        assertEquals("jazz", w.requests.last().mood)
        job.cancelAndJoin()
    }

    @Test fun `failed mood change keeps the show going`() = runTest {
        val w = World(this, 15_000, 5_000)
        val job = launch { w.engine.run("rock") }
        advanceTimeBy(30_000)
        w.engine.changeMood("bad")
        advanceTimeBy(150_000)
        assertTrue(w.starts.size >= 3)
        assertTrue(w.starts.all { it.first.title.startsWith("rock") })
        job.cancelAndJoin()
    }

    @Test fun `skip moves on and pause holds the show`() = runTest {
        val w = World(this, 15_000, 5_000)
        val job = launch { w.engine.run("rock") }
        advanceTimeBy(30_000)
        assertEquals(1, w.starts.size)
        w.engine.skip()
        advanceTimeBy(5_000)
        assertEquals(2, w.starts.size)
        advanceTimeBy(15_000)
        w.engine.togglePause()
        advanceTimeBy(600_000)
        assertEquals(2, w.starts.size)
        job.cancelAndJoin()
    }

    @Test fun `listener choosing another song pauses the show`() = runTest {
        val w = World(this, 15_000, 5_000)
        val job = launch { w.engine.run("rock") }
        advanceTimeBy(30_000)
        w.foreign = "Something else"
        advanceTimeBy(300_000)
        assertEquals(Phase.PAUSED, w.engine.state.value.phase)
        assertEquals(1, w.starts.size)
        w.foreign = null
        w.engine.skip()
        advanceTimeBy(5_000)
        assertEquals(2, w.starts.size)
        job.cancelAndJoin()
    }

    @Test fun `music goes on without a voice and stops with a reason without Spotify`() = runTest {
        val w = World(this, 15_000, 5_000).apply { brokenVoice = true }
        val job = launch { w.engine.run("rock") }
        advanceTimeBy(150_000)
        assertTrue(w.starts.size >= 2)
        job.cancelAndJoin()
        val dead = World(this, 15_000, 5_000).apply { broken = true }
        dead.engine.run("rock")
        assertEquals(Phase.STOPPED, dead.engine.state.value.phase)
        assertContains(dead.engine.state.value.message, "Spotify")
    }

    @Test fun `locked phone plays the song out and then waits for the unlock`() = runTest {
        val w = World(this, 15_000, 5_000)
        val job = launch { w.engine.run("rock") }
        advanceTimeBy(20_000)
        w.isLocked = true
        advanceTimeBy(300_000)
        assertEquals(1, w.starts.size)
        assertEquals(1, w.spoken.size)
        assertTrue(w.lockedAt.single() - w.starts[0].second in 58_500..60_000)
        w.isLocked = false
        advanceTimeBy(20_000)
        assertEquals("rock 1", w.starts[1].first.title)
        job.cancelAndJoin()
    }

    @Test fun `locking during the talk holds the song back`() = runTest {
        val w = World(this, 15_000, 5_000)
        val job = launch { w.engine.run("rock") }
        while (!w.engine.state.value.speaking) advanceTimeBy(100)
        w.isLocked = true
        advanceTimeBy(60_000)
        assertEquals(0, w.starts.size)
        w.isLocked = false
        advanceTimeBy(5_000)
        assertEquals("rock 0", w.starts.single().first.title)
        job.cancelAndJoin()
    }

    @Test fun `each next song is lined up once in the last half minute`() = runTest {
        val w = World(this, 15_000, 5_000)
        val job = launch { w.engine.run("rock") }
        advanceTimeBy(200_000)
        assertEquals(w.starts.drop(1).map { it.first }, w.linedUp.map { it.first }.take(w.starts.size - 1))
        w.linedUp.zip(w.starts).forEach { (l, s) -> assertTrue(l.second - s.second in 29_000..32_000, "${l.second - s.second}") }
        job.cancelAndJoin()
    }

    @Test fun `music only never talks`() = runTest {
        val w = World(this, 15_000, 5_000, level = 0)
        val job = launch { w.engine.run("rock") }
        advanceTimeBy(200_000)
        assertEquals(0, w.requests.size)
        job.cancelAndJoin()
    }
}

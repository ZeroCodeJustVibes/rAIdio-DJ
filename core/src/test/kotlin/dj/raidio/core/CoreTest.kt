package dj.raidio.core

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.*

class CoreTest {
    @Test fun `first sung line ignores empty and music-only lines`() {
        assertEquals(17_120, Lrc.firstVocalMs("[ar:X]\n[00:00.00]\n[00:05.00] ♪\n[00:17.12] Hello\n[00:20.00] World"))
        assertNull(Lrc.firstVocalMs("plain lyrics"))
    }

    @Test fun `matches remasters and features but not covers`() {
        assertTrue(TrackMatch.matches(Song("Africa", "Toto"), "Africa - Remastered 2018", "TOTO"))
        assertTrue(TrackMatch.matches(Song("(I Can't Get No) Satisfaction", "The Rolling Stones"), "(I Can’t Get No) Satisfaction - Mono", "Rolling Stones"))
        assertTrue(TrackMatch.matches(Song("Déjà Vu", "Beyoncé"), "Deja Vu (feat. Jay-Z)", "Beyoncé, JAY-Z"))
        assertFalse(TrackMatch.matches(Song("Africa", "Toto"), "Africa", "Weezer"))
        assertFalse(TrackMatch.matches(Song("Africa", "Toto"), "Rosanna", "Toto"))
    }

    @Test fun `talk ends just before vocals`() {
        assertEquals(0, BreakTiming.leadMs(10_000, 15_000))
        assertEquals(3_800, BreakTiming.waitMs(10_000, 15_000, 500))
        assertEquals(5_700, BreakTiming.leadMs(10_000, 5_000))
    }

    @Test fun `slider controls frequency and length`() {
        assertEquals(listOf(0, 3, 5, 9, 9), (0..4).map { l -> (0 until 9).count { TalkPolicy.shouldTalk(l, it) } })
        assertEquals(9, TalkPolicy.targetSeconds(3, 10_000))
        assertEquals(15, TalkPolicy.targetSeconds(3, 2_000))
        assertEquals(30, TalkPolicy.targetSeconds(4, 10_000))
    }

    @Test fun `reads song lists wrapped in chatter`() {
        assertEquals(listOf(Song("A", "B")), LlmBrain.parseSongs("Sure!\n```json\n{\"songs\":[{\"title\":\"A\",\"artist\":\"B\"},{\"title\":\"x\"}]}\n```"))
        assertEquals(emptyList(), LlmBrain.parseSongs("no idea"))
    }

    @Test fun `lists only voices the app can play`() = runBlocking {
        MockWebServer().use { server ->
            fun model(id: String, format: String) = """{"id":"$id","output_modalities":[{"type":"speech","supported_parameters":{"voice":{"type":"enum","values":["george"]},"response_format":{"type":"enum","values":["$format","pcm"]}}}]}"""
            server.enqueue(MockResponse().setBody("""{"data":[${model("a", "mp3")},${model("b", "wav")}]}"""))
            assertEquals(listOf(SpeechModel("a", listOf("george"))), OpenRouter({ "k" }, base = server.url("/api").toString()).speechModels())
        }
    }

    @Test fun `keeps songs that exist on Spotify, also under their full credit`() = runBlocking {
        MockWebServer().use { server ->
            val id = "2374M0fQpWi3dLnB54qaLX"
            server.enqueue(MockResponse().setBody("""[{"artist_name":"A","track_name":"One","spotify_track_ids":["$id"]},
                {"artist_name":"B","track_name":"Two","spotify_track_ids":[]},{"artist_name":"B feat. C","track_name":"Two","spotify_track_ids":["$id","bad"]},
                {"artist_name":"D","track_name":"Made up","spotify_track_ids":[]}]"""))
            val songs = SpotifyLinks(base = server.url("").toString().trimEnd('/')).resolve(listOf(Song("One", "A"), Song("Two", "B", "B feat. C"), Song("Made up", "D")))
            assertEquals(listOf("One", "Two"), songs.map { it.title })
            assertEquals(listOf(id), songs[1].trackIds)
        }
    }

    @Test fun `middle intro length wins when lyric versions disagree`() = runBlocking {
        MockWebServer().use { server ->
            fun hit(time: String) = """{"trackName":"A","artistName":"B","syncedLyrics":"[$time] la"}"""
            server.enqueue(MockResponse().setBody("[${hit("00:31.00")},${hit("00:01.00")},${hit("00:30.00")},{\"trackName\":\"A\",\"artistName\":\"B\",\"syncedLyrics\":null}]"))
            assertEquals(30_000, SongInfo(lyricsBase = server.url("").toString().trimEnd('/')).introMs(Song("A", "B")))
        }
    }

    @Test fun `client sends and reads the OpenRouter format`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"hi"}}],"usage":{"prompt_tokens":10,"completion_tokens":2,"cost":0.001}}"""))
            server.enqueue(MockResponse().setBody("MP3"))
            server.enqueue(MockResponse().setResponseCode(402).setBody("""{"error":{"message":"Insufficient credits"}}"""))
            val used = mutableListOf<Usage>()
            val client = OpenRouter({ "k" }, base = server.url("/api").toString().trimEnd('/'), onUsage = { used += it })
            assertEquals("hi", client.chat("m", "s", "u"))
            assertEquals("Bearer k", server.takeRequest().getHeader("Authorization"))
            assertEquals("MP3", client.speech("t", "v", "hello").decodeToString())
            assertTrue(server.takeRequest().body.readUtf8().contains("\"voice\":\"v\""))
            assertEquals(listOf(Usage(10, 2, 0, 0.001), Usage(speechCharacters = 5)), used)
            val e = assertFailsWith<ApiException> { client.chat("m", "s", "u") }
            assertTrue(e.message!!.contains("Insufficient credits"))
        }
    }
}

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

    @Test fun `talk bridges the change and ends before vocals`() {
        assertEquals(4_000, BreakTiming.leadMs(10_000, 15_000))
        assertEquals(5_700, BreakTiming.leadMs(10_000, 5_000))
        assertEquals(3_000, BreakTiming.leadMs(3_000, 20_000))
    }

    @Test fun `queue is only used while it holds nothing but our next song`() {
        val q = LineUp()
        assertTrue(q.add("a"))
        assertFalse(q.add("a"))
        assertTrue(q.take("a"))
        assertFalse(q.take("b"))
        assertTrue(q.add("c"))
        // The mood changed after c was queued, so d would come after it.
        assertFalse(q.add("d"))
        assertFalse(q.take("d"))
        assertFalse(q.trusted)
        val skipped = LineUp().apply { add("a") }
        assertFalse(skipped.take("b"))
        assertFalse(skipped.add("c"))
    }

    @Test fun `taste reaches the song picker`() {
        val taste = Taste(note = "no remixes").toggleLike(Genre.TECHNO).toggleAvoid(Genre.TECHNO).toggleAvoid(Genre.SCHLAGER).toggleLike(Genre.INDIE)
        val prompt = Prompts.pick("party", emptyList(), 12, taste = taste)
        assertContains(prompt, "Genres to avoid: Techno, Schlager\nLiked genres: Indie\n")
        assertContains(prompt, "no remixes")
        assertEquals(setOf(Genre.SCHLAGER), taste.toggleAvoid(Genre.TECHNO).avoid)
        assertFalse("enre" in Prompts.pick("party", emptyList(), 12))
    }

    @Test fun `same ideas lead to different sets without recent songs`() {
        val ideas = List(34) { Song("Idea $it", "Band $it", asked = it == 5) }
        val recent = ideas.take(8)
        val sets = List(20) { LlmBrain.draw(ideas, recent, 18, kotlin.random.Random(it)) }
        sets.forEach { s ->
            assertEquals(18, s.size)
            assertTrue(ideas[5] in s)
            assertTrue(s.none { it in recent && !it.asked })
            assertEquals(s.sortedBy { ideas.indexOf(it) }, s)
        }
        assertTrue(sets.toSet().size > 15)
        // A narrow request may need them again.
        assertEquals(ideas.take(10), LlmBrain.draw(ideas.take(10), recent, 18))
        assertTrue(LlmBrain.parseSongs("""{"songs":[{"title":"Africa","artist":"Toto","asked":true}]}""").single().asked)
        assertContains(Prompts.pick("chill", emptyList(), 12, recent = recent), "Idea 7 / Band 7")
    }

    @Test fun `liked songs and history are pulled in pages and kept`() = runBlocking {
        MockWebServer().use { server ->
            var busy = true
            var topAllowed = true
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    assertEquals("Bearer t", request.getHeader("Authorization"))
                    val url = request.requestUrl!!
                    val offset = url.queryParameter("offset")?.toInt() ?: 0
                    fun track(n: String, artist: String) = """{"name":"$n","artists":[{"name":"$artist"}]}"""
                    return when (url.encodedPath) {
                        "/me/tracks" -> if (offset == 50 && busy) { busy = false; MockResponse().setResponseCode(429).setHeader("Retry-After", "0") }
                            else MockResponse().setBody("""{"total":120,"next":${if (offset < 100) "\"x\"" else "null"},"items":[${(offset until minOf(offset + 50, 120)).joinToString { """{"track":${track("L$it", "Liked ${it % 40}")}}""" }}]}""")
                        "/me/top/tracks" -> if (!topAllowed) MockResponse().setResponseCode(403)
                            else MockResponse().setBody("""{"total":1,"next":null,"items":[${track(url.queryParameter("time_range")!!, "Björk")}]}""")
                        else -> MockResponse().setBody("""{"next":"more","items":[{"track":${track("R", "Recent")},"played_at":"2027-01-0${if (topAllowed) 1 else 2}"}]}""")
                    }
                }
            }
            val library = SpotifyLibrary(base = server.url("").toString().trimEnd('/'), now = { 7 })
            val first = library.pull("t", Span.YEAR, null) {}.listening
            assertEquals(120, first.liked.map { it.title }.toSet().size)
            assertEquals("long_term", first.top.single().title)
            assertTrue(first.knows(Song("Hyperballad", "Bjork")))
            assertFalse(first.knows(Song("x", "Nobody")))
            val dir = kotlin.io.path.createTempDirectory().toFile()
            val store = ListeningStore(java.io.File(dir, "l.json"))
            store.save(first)
            assertEquals(first, store.load())
            dir.deleteRecursively()
            // A refresh adds plays, and a part that fails keeps what was there.
            topAllowed = false
            val second = library.pull("t", Span.YEAR, first) {}
            assertEquals(2, second.listening.recent.size)
            assertEquals(first.top, second.listening.top)
            assertEquals(1, second.problems.size)
        }
    }

    @Test fun `known artists are drawn more often but not only`() {
        val ideas = List(34) { Song("S$it", "B$it") }
        val share = (0 until 200).sumOf { LlmBrain.draw(ideas, emptyList(), 17, kotlin.random.Random(it)) { s -> s.artist.drop(1).toInt() < 10 }.count { s -> s.artist.drop(1).toInt() < 10 } } / 2000.0
        assertTrue(share in 0.7..0.95, "$share")
    }

    @Test fun `request joins words and genres`() {
        assertEquals("chill", requestOf(" chill ", emptySet()))
        assertEquals("Genres: Rock, Jazz", requestOf("", setOf(Genre.JAZZ, Genre.ROCK)))
        assertEquals("chill (only these genres: Jazz)", requestOf("chill", setOf(Genre.JAZZ)))
    }

    @Test fun `angles change and only use what is there`() {
        var recent = emptyList<Angle>()
        repeat(500) {
            val a = Angle.pick(recent, hasFacts = it % 2 == 0, hasPrevious = it % 3 == 0)
            assertFalse(a in recent.takeLast(4))
            assertTrue(it % 2 == 0 || !a.needsFacts)
            assertTrue(it % 3 == 0 || !a.previous)
            recent = recent + a
        }
        assertEquals(Angle.entries.toSet(), recent.toSet())
    }

    @Test fun `talks see earlier ones but rarely the request and the last song`() = runBlocking {
        MockWebServer().use { server ->
            val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    if (request.method != "POST") return MockResponse().setResponseCode(404)
                    asked += request.body.readUtf8()
                    return MockResponse().setBody("""{"choices":[{"message":{"content":"Talk ${asked.size}."}}]}""")
                }
            }
            val url = server.url("").toString().trimEnd('/')
            val brain = LlmBrain(OpenRouter({ "k" }, base = url), SongInfo(lyricsBase = url, wikiBase = url), SpotifyLinks()) { "m" }
            fun request(n: Int, mood: String = "sunny road trip") = ScriptRequest(Song("Song $n", "Band $n"), if (n == 0) null else Song("Song ${n - 1}", "Band ${n - 1}"), mood, n == 0, 10, Language.ENGLISH)
            repeat(30) { brain.script(request(it)) }
            assertContains(asked[0], "sunny road trip")
            assertContains(asked[10], "Talk 10.")
            assertFalse("Talk 1." in asked[10])
            assertTrue(asked.drop(1).count { "sunny road trip" in it } in 0..7)
            assertTrue(asked.count { "Just played" in it } in 0..7)
            brain.script(request(30, "rainy evening"))
            assertContains(asked.last(), "rainy evening")
        }
    }

    @Test fun `stations survive a restart and keep their own history`() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val file = java.io.File(dir, "stations.json")
        val store = StationStore(file, { 5 })
        val rock = Station("Rock", "90s rock", 3, Language.GERMAN, "m", "v", setOf(Topic.JOKES))
        store.save(rock)
        store.record(Song("A", "B"), rock.id)
        store.record(Song("C", "D"), null)
        val again = StationStore(file).library.value
        assertEquals(listOf(Played("A", "B", 5)), again.stations.single().played)
        assertEquals(listOf("A", "C"), again.recent.map { it.title })
        store.delete(rock.id)
        assertEquals(0, StationStore(file).library.value.stations.size)
        file.writeText("{broken")
        assertEquals(Library(), StationStore(file).library.value)
        assertTrue(java.io.File(dir, "stations.json.broken").exists())
        dir.deleteRecursively()
    }

    @Test fun `topics use live sources and are skipped without them`() = runBlocking {
        assertEquals(listOf("Cats & dogs", "Two"), TopicSource.headlines("<channel><title>BBC</title><item><title><![CDATA[Cats &amp; dogs]]></title></item><item>\n<title>Two</title></item></channel>"))
        MockWebServer().use { server ->
            val url = server.url("").toString().trimEnd('/')
            server.enqueue(MockResponse().setBody("""{"results":[{"name":"Bern","latitude":46.9,"longitude":7.4}]}"""))
            server.enqueue(MockResponse().setBody("""{"current":{"temperature_2m":3.1,"weather_code":71},"daily":{"temperature_2m_max":[4.0],"precipitation_probability_max":[80]}}"""))
            server.enqueue(MockResponse().setResponseCode(500))
            val source = TopicSource(city = { "Bern" }, geoBase = url, weatherBase = url, newsBase = url)
            assertContains(source.brief(Topic.WEATHER)!!, "Bern. Now: 3.1 °C, snow")
            assertNull(source.brief(Topic.NEWS))
            assertNull(TopicSource(city = { "" }).brief(Topic.WEATHER))
            assertNotNull(source.brief(Topic.JOKES))
        }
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
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"a","pricing":{"prompt":"0.00008","completion":"0"}},{"id":"b","pricing":{"prompt":"0.000001","completion":"0"}}]}"""))
            server.enqueue(MockResponse().setBody("""{"data":[${model("a", "mp3")},${model("b", "wav")},${model("c", "pcm")}]}"""))
            val models = OpenRouter({ "k" }, base = server.url("/api").toString()).speechModels()
            assertEquals(listOf("b", "a"), models.map { it.id }) // Cheapest first, raw audio left out.
            assertEquals(listOf("wav", "mp3"), models.map { it.format })
            assertEquals(0.4, models[1].usdPerHour!!, 0.001)
        }
    }

    @Test fun `keeps songs that exist on Spotify, also under their full credit`() = runBlocking {
        MockWebServer().use { server ->
            val id = "2374M0fQpWi3dLnB54qaLX"
            server.enqueue(MockResponse().setBody("""[{"artist_name":"A","track_name":"One","spotify_track_ids":["$id"]},
                {"artist_name":"B","track_name":"Two","spotify_track_ids":[]},{"artist_name":"B feat. C","track_name":"Two","spotify_track_ids":["$id","bad"]},
                {"artist_name":"D","track_name":"Made up","spotify_track_ids":[]}]"""))
            server.enqueue(MockResponse().setBody("[]"))
            val songs = SpotifyLinks(base = server.url("").toString().trimEnd('/')).resolve(listOf(Song("One", "A"), Song("Two", "B", "B feat. C"), Song("Made up", "D")))
            assertEquals(listOf("One", "Two"), songs.map { it.title })
            assertEquals(listOf(id), songs[1].trackIds)
        }
    }

    @Test fun `finds songs whose artist line differs, but not other versions`() = runBlocking {
        MockWebServer().use { server ->
            val id = "4rmFRTmHa2bWUmMLIRVEXQ"
            server.enqueue(MockResponse().setBody("""[{"artist_name":"Mark Ronson","track_name":"Uptown Funk","spotify_track_ids":[]}]"""))
            server.enqueue(MockResponse().setBody("""[{"recording_name":"Uptown Funk (Instrumental)","artist_credit_name":"Mark Ronson","recording_mbid":"x"},
                {"recording_name":"Uptown Funk","artist_credit_name":"Mark Ronson feat. Bruno Mars","recording_mbid":"y"}]"""))
            server.enqueue(MockResponse().setBody("""[{"recording_mbid":"y","spotify_track_ids":["$id"]}]"""))
            val songs = SpotifyLinks(base = server.url("").toString().trimEnd('/')).resolve(listOf(Song("Uptown Funk", "Mark Ronson")))
            assertEquals(listOf(id), songs.single().trackIds)
            repeat(2) { server.takeRequest() }
            assertFalse("\"x\"" in server.takeRequest().body.readUtf8())
        }
    }

    @Test fun `asks again for songs Spotify has when most are missing`() = runBlocking {
        MockWebServer().use { server ->
            fun picks(vararg t: String) = MockResponse().setBody(kotlinx.serialization.json.buildJsonObject {
                put("choices", kotlinx.serialization.json.Json.parseToJsonElement("""[{"message":{"content":${kotlinx.serialization.json.JsonPrimitive("{\"songs\":[" + t.joinToString(",") { "{\"title\":\"$it\",\"artist\":\"Band\"}" } + "]}")}}}]"""))
            }.toString())
            fun ids(vararg t: Pair<String, Boolean>) = MockResponse().setBody(t.joinToString(",", "[", "]") { (n, ok) ->
                """{"artist_name":"Band","track_name":"$n","spotify_track_ids":[${if (ok) "\"4rmFRTmHa2bWUmMLIRVEXQ\"" else ""}]}""" })
            server.enqueue(picks("Gone", "Here")); server.enqueue(ids("Gone" to false, "Here" to true)); server.enqueue(MockResponse().setBody("[]"))
            server.enqueue(picks("New")); server.enqueue(ids("New" to true))
            val url = server.url("").toString().trimEnd('/')
            var check: SpotifyCheck? = null
            val brain = LlmBrain(OpenRouter({ "k" }, base = url), SongInfo(), SpotifyLinks(base = url), { check = it }) { "m" }
            assertEquals(listOf("Here", "New"), brain.pickSongs("rock", emptyList(), 4).map { it.title })
            assertEquals(listOf("Gone"), check!!.missing.map { it.title })
            repeat(3) { server.takeRequest() }
            assertContains(server.takeRequest().body.readUtf8(), "Gone / Band")
        }
    }

    @Test fun `repairs streamed WAV sizes`() {
        val wav = "RIFF".toByteArray() + ByteArray(4) { -1 } + "WAVEfmt ".toByteArray() + byteArrayOf(16, 0, 0, 0) + ByteArray(16) +
            "data".toByteArray() + ByteArray(4) { -1 } + ByteArray(1000)
        val fixed = Wav.fixSizes(wav)
        assertEquals(1000, (fixed[40].toInt() and 0xff) or ((fixed[41].toInt() and 0xff) shl 8))
        assertEquals(0, fixed[43])
        assertContentEquals(fixed, Wav.fixSizes(fixed))
        assertContentEquals(byteArrayOf(1, 2), Wav.fixSizes(byteArrayOf(1, 2)))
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
            assertEquals("MP3", client.speech(SpeechModel("t", emptyList()), "v", "hello").decodeToString())
            assertTrue(server.takeRequest().body.readUtf8().contains("\"voice\":\"v\""))
            assertEquals(listOf(Usage(10, 2, 0, 0.001), Usage(speechCharacters = 5)), used)
            val e = assertFailsWith<ApiException> { client.chat("m", "s", "u") }
            assertTrue(e.message!!.contains("Insufficient credits"))
        }
    }
}

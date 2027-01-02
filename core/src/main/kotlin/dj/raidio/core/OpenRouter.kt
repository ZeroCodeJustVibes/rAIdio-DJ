package dj.raidio.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.pow
import kotlin.random.Random

data class Usage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val speechCharacters: Long = 0,
    /** Text-model cost as reported by OpenRouter. Speech is billed separately. */
    val textCostUsd: Double = 0.0,
)

data class SpeechModel(
    val id: String,
    val voices: List<String>,
    val format: String = "mp3",
    /** Whether the model can be told how to speak. */
    val takesInstructions: Boolean = false,
    /** Rough cost of an hour of "Classic radio", or null if the price is unclear. */
    val usdPerHour: Double? = null,
)

/** Songs the model proposed, and which of them can be played. */
data class SpotifyCheck(val proposed: Int, val missing: List<Song>)

object SpeechCost {
    // About 16 talks an hour with 310 characters or 15 seconds each. Gemini bills up to 32 audio tokens a second.
    private const val CHARACTERS = 5_000
    private const val AUDIO_TOKENS = 7_700

    fun perHour(prompt: Double, completion: Double): Double? = when {
        prompt < 0 || completion < 0 || completion > 0.0001 -> null // Negative means variable; the rest is not billed by token.
        completion == 0.0 -> CHARACTERS * prompt
        else -> CHARACTERS / 4 * prompt + AUDIO_TOKENS * completion
    }
}

object Wav {
    /** Streamed WAV files often carry placeholder sizes, which break the reported duration. */
    fun fixSizes(bytes: ByteArray): ByteArray {
        fun tag(at: Int) = if (at + 4 <= bytes.size) String(bytes, at, 4, Charsets.ISO_8859_1) else ""
        fun int(at: Int) = (0..3).fold(0L) { n, i -> n or ((bytes[at + i].toLong() and 0xff) shl (8 * i)) }
        if (tag(0) != "RIFF" || tag(8) != "WAVE") return bytes
        val out = bytes.copyOf()
        fun put(at: Int, n: Int) = (0..3).forEach { out[at + it] = (n shr (8 * it)).toByte() }
        var at = 12
        while (at + 8 <= bytes.size) {
            val size = int(at + 4)
            val rest = bytes.size - at - 8
            if (tag(at) == "data") {
                if (size == 0L || size > rest) { put(4, bytes.size - 8); put(at + 4, rest) }
                return out
            }
            if (size > rest) return bytes
            at += 8 + (size + size % 2).toInt()
        }
        return bytes
    }
}

class ApiException(val code: Int, message: String) : IOException(message)

internal val json = Json { ignoreUnknownKeys = true; isLenient = true }

fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).build()

internal suspend fun OkHttpClient.bytes(request: Request): ByteArray = runInterruptible(Dispatchers.IO) {
    newCall(request).execute().use { r ->
        val body = r.body?.bytes() ?: ByteArray(0)
        if (!r.isSuccessful) throw ApiException(r.code, "HTTP ${r.code}: ${errorText(body)}")
        body
    }
}

private fun errorText(body: ByteArray): String {
    val text = body.decodeToString()
    return runCatching {
        json.parseToJsonElement(text).jsonObject["error"]!!.jsonObject["message"]!!.jsonPrimitive.content
    }.getOrDefault(text).take(300)
}

class OpenRouter(
    private val key: () -> String,
    private val http: OkHttpClient = defaultHttp(),
    private val base: String = "https://openrouter.ai/api/v1",
    private val onUsage: (Usage) -> Unit = {},
) {
    private fun request(path: String) = Request.Builder().url("$base/$path").header("Authorization", "Bearer ${key()}")
    private fun JsonObject.body() = toString().toRequestBody("application/json".toMediaType())

    suspend fun chat(model: String, system: String, user: String): String {
        val body = buildJsonObject {
            put("model", model)
            put("max_tokens", 4000)
            putJsonArray("messages") {
                addJsonObject { put("role", "system"); put("content", system) }
                addJsonObject { put("role", "user"); put("content", user) }
            }
        }
        val root = json.parseToJsonElement(http.bytes(request("chat/completions").post(body.body()).build()).decodeToString()).jsonObject
        (root["usage"] as? JsonObject)?.let { u ->
            onUsage(Usage(
                inputTokens = u["prompt_tokens"]?.jsonPrimitive?.longOrNull ?: 0,
                outputTokens = u["completion_tokens"]?.jsonPrimitive?.longOrNull ?: 0,
                textCostUsd = u["cost"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
            ))
        }
        val message = (root["choices"] as? JsonArray)?.firstOrNull()?.jsonObject?.get("message") as? JsonObject
        return message?.get("content")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw IOException("$model returned no text")
    }

    suspend fun speech(model: SpeechModel, voice: String, text: String, style: String = ""): ByteArray {
        val body = buildJsonObject {
            put("model", model.id)
            put("input", text)
            if (voice.isNotBlank()) put("voice", voice)
            put("response_format", model.format)
            if (style.isNotEmpty() && model.takesInstructions) put("instructions", style)
        }
        val audio = http.bytes(request("audio/speech").post(body.body()).build())
        onUsage(Usage(speechCharacters = text.length.toLong()))
        return Wav.fixSizes(audio)
    }

    suspend fun speechModels(): List<SpeechModel> {
        val prices = speechPrices()
        val root = json.parseToJsonElement(http.bytes(request("audio/speech/models").build()).decodeToString()).jsonObject
        return root["data"]!!.jsonArray.map { it.jsonObject }.mapNotNull { m ->
            val speech = (m["output_modalities"] as? JsonArray)?.firstNotNullOfOrNull { (it as? JsonObject)?.get("supported_parameters") as? JsonObject }
            fun values(name: String) = ((speech?.get(name) as? JsonObject)?.get("values") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            // Raw PCM does not say its sample rate, so models without MP3 or WAV are left out.
            val format = listOf("mp3", "wav").firstOrNull { it in values("response_format") } ?: return@mapNotNull null
            val id = m["id"]!!.jsonPrimitive.content
            SpeechModel(id, values("voice"), format, speech?.containsKey("instructions") == true, prices[id])
        }.sortedBy { it.usdPerHour ?: Double.MAX_VALUE }
    }

    private suspend fun speechPrices(): Map<String, Double> = try {
        val root = json.parseToJsonElement(http.bytes(request("models?output_modalities=speech").build()).decodeToString()).jsonObject
        root["data"]!!.jsonArray.map { it.jsonObject }.mapNotNull { m ->
            val p = m["pricing"] as? JsonObject
            fun price(name: String) = p?.get(name)?.jsonPrimitive?.doubleOrNull
            SpeechCost.perHour(price("prompt") ?: return@mapNotNull null, price("completion") ?: 0.0)?.let { m["id"]!!.jsonPrimitive.content to it }
        }.toMap()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyMap()
    }

    /** What this key has cost today in US dollars, speech included. */
    suspend fun spentToday(): Double? {
        val data = json.parseToJsonElement(http.bytes(request("key").build()).decodeToString()).jsonObject["data"] as? JsonObject
        return data?.get("usage_daily")?.jsonPrimitive?.doubleOrNull
    }
}

/** Finds songs on Spotify through ListenBrainz, because Spotify only plays a song opened by its exact link. */
class SpotifyLinks(
    private val http: OkHttpClient = defaultHttp(),
    private val base: String = "https://labs.api.listenbrainz.org",
) {
    /** The songs that exist on Spotify, with their ids. Songs that cannot be found are left out. */
    suspend fun resolve(songs: List<Song>): List<Song> {
        if (songs.isEmpty()) return emptyList()
        val direct = byName(songs)
        val missing = songs.filter { s -> direct.none { it.title == s.title && it.artist == s.artist } }
        // Often only the artist line differs, so look the rest up through MusicBrainz recordings.
        val more = try {
            byRecording(missing)
        } catch (e: IOException) {
            emptyList()
        }
        return songs.mapNotNull { s -> (direct + more).firstOrNull { it.title == s.title && it.artist == s.artist } }
    }

    private suspend fun post(path: String, body: JsonArray): List<JsonObject> {
        val request = Request.Builder().url("$base/$path/json").header("User-Agent", "android-radio-app/0.1")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        return try {
            json.parseToJsonElement(http.bytes(request).decodeToString()).jsonArray.map { it.jsonObject }
        } catch (e: IOException) {
            throw IOException("Could not look up songs at ListenBrainz: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("ListenBrainz sent an unreadable answer", e)
        }
    }

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.ids() = (this["spotify_track_ids"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
        .filter { it.matches(Regex("[A-Za-z0-9]{22}")) }

    private suspend fun byRecording(songs: List<Song>): List<Song> {
        if (songs.isEmpty()) return emptyList()
        // This search only answers the first query of a request.
        val slots = Semaphore(3)
        val hits = coroutineScope {
            songs.map { s ->
                async {
                    slots.withPermit {
                        try { post("recording-search", buildJsonArray { addJsonObject { put("query", "${s.title} ${s.artist}") } }) } catch (e: IOException) { emptyList() }
                    }
                }
            }.awaitAll().flatten()
        }
        // The same title is required, so covers, live and karaoke versions with a longer name don't slip in.
        val wanted = songs.associateWith { s ->
            hits.filter { it.text("recording_name").equals(s.title, ignoreCase = true) && TrackMatch.matches(s, it.text("recording_name"), it.text("artist_credit_name")) }
                .map { it.text("recording_mbid") }.distinct().take(5)
        }
        val all = wanted.values.flatten().distinct()
        if (all.isEmpty()) return emptyList()
        val ids = post("spotify-id-from-mbid", buildJsonArray { all.forEach { addJsonObject { put("recording_mbid", it) } } })
            .associate { it.text("recording_mbid") to it.ids() }
        return wanted.mapNotNull { (s, recordings) ->
            recordings.flatMap { ids[it].orEmpty() }.distinct().take(5).takeIf { it.isNotEmpty() }?.let { s.copy(trackIds = it) }
        }
    }

    private suspend fun byName(songs: List<Song>): List<Song> {
        val queries = songs.flatMapIndexed { i, s -> listOf(s.artist, s.credit).filter { it.isNotBlank() }.distinct().map { i to it } }
        val body = buildJsonArray {
            queries.forEach { (i, artist) ->
                addJsonObject { put("artist_name", artist); put("release_name", ""); put("track_name", songs[i].title) }
            }
        }
        // Answers are matched by what they echo, not by position.
        val found = post("spotify-id-from-metadata", body).associate { (it.text("artist_name") to it.text("track_name")) to it.ids() }
        return songs.mapIndexedNotNull { i, s ->
            val ids = queries.filter { it.first == i }.flatMap { found[it.second to s.title].orEmpty() }.distinct().take(5)
            if (ids.isEmpty()) null else s.copy(trackIds = ids)
        }
    }
}

/** Intro length from time-stamped lyrics, and background facts from Wikipedia. Failures mean "unknown". */
class SongInfo(
    private val http: OkHttpClient = defaultHttp(),
    private val lyricsBase: String = "https://lrclib.net",
    private val wikiBase: String = "https://en.wikipedia.org",
) {
    private suspend fun get(url: okhttp3.HttpUrl): JsonElement? = try {
        json.parseToJsonElement(http.bytes(Request.Builder().url(url).header("User-Agent", "android-radio-app/0.1").build()).decodeToString())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    suspend fun introMs(song: Song): Long? {
        val url = "$lyricsBase/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", song.title).addQueryParameter("artist_name", song.artist).build()
        val hits = get(url) as? JsonArray ?: return null
        return hits.asSequence().mapNotNull { it as? JsonObject }
            .filter { TrackMatch.matches(song, it.text("trackName"), it.text("artistName")) }
            .mapNotNull { Lrc.firstVocalMs(it.text("syncedLyrics")) }.sorted().toList()
            // Entries cover different versions of a song. The middle one ignores single bad entries.
            .let { it.getOrNull((it.size - 1) / 2) }
    }

    suspend fun facts(song: Song): String? {
        val pages = wiki("${song.title} ${song.artist} song")
        val artist = song.artist.lowercase()
        val title = song.title.substringBefore(" (").lowercase()
        pages.firstOrNull { (t, text) -> t.lowercase().contains(title) && text.lowercase().contains(artist) }
            ?.let { return it.second.take(1800) }
        return wiki(song.artist + " musician band")
            .firstOrNull { (t, _) -> t.replace(Regex(" \\(.*\\)"), "").equals(song.artist, ignoreCase = true) }
            ?.second?.take(1800)
    }

    private suspend fun wiki(query: String): List<Pair<String, String>> {
        val url = "$wikiBase/w/api.php".toHttpUrl().newBuilder().apply {
            mapOf("action" to "query", "format" to "json", "generator" to "search", "gsrsearch" to query,
                "gsrlimit" to "4", "prop" to "extracts", "exintro" to "1", "explaintext" to "1", "exlimit" to "4")
                .forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        val pages = ((get(url) as? JsonObject)?.get("query") as? JsonObject)?.get("pages") as? JsonObject ?: return emptyList()
        return pages.values.map { it.jsonObject }.sortedBy { it["index"]?.jsonPrimitive?.intOrNull ?: 99 }
            .map { it.text("title") to it.text("extract") }.filter { it.second.isNotBlank() }
    }

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
}

class LlmBrain(
    private val router: OpenRouter,
    private val info: SongInfo,
    private val links: SpotifyLinks,
    private val onChecked: (SpotifyCheck) -> Unit = {},
    private val topicSource: TopicSource? = null,
    private val topics: () -> Set<Topic> = { emptySet() },
    private val taste: () -> Taste = { Taste() },
    private val recent: () -> List<Song> = { emptyList() },
    /** Tips the scales on the phone, among songs the model has already suggested. */
    private val prefers: (Song) -> Boolean = { false },
    private val model: () -> String,
) : Brain {
    override suspend fun pickSongs(mood: String, avoid: List<Song>, count: Int): List<Song> {
        val found = mutableListOf<Song>()
        val missing = mutableListOf<Song>()
        var proposed = 0
        val before = recent().filter { r -> avoid.none { TrackMatch.matches(r, it.title, it.artist) } }.takeLast(RECENT)
        val lens = Prompts.LENSES.random()
        repeat(2) {
            // Ask for many more than needed and draw from them, because the first ideas for a mood are always the same.
            // Then keep only what Spotify has. The second round knows what was missing.
            val needed = count - found.size + SPARE
            val ideas = parseSongs(router.chat(model(), Prompts.PICK_SYSTEM, Prompts.pick(mood, avoid + found, needed + IDEAS, missing, taste(), before, lens)))
                .filter { s -> (avoid + found + missing).none { TrackMatch.matches(s, it.title, it.artist) } }
            val songs = draw(ideas, before, needed, prefers = prefers)
            val playable = links.resolve(songs)
            proposed += songs.size
            found += playable
            missing += songs.filter { s -> playable.none { it.title == s.title && it.artist == s.artist } }
            onChecked(SpotifyCheck(proposed, missing.toList()))
            if (found.size >= count / 2) return found.take(count)
        }
        if (found.isNotEmpty()) return found.take(count)
        throw IOException(if (proposed > 0) "None of the songs could be found on Spotify. Try another request."
            else "The model did not return a usable song list. Try another model or request.")
    }

    override suspend fun introMs(song: Song) = info.introMs(song)

    override suspend fun script(request: ScriptRequest): String {
        // Only sometimes, and never in the greeting, so the music stays the main thing.
        val topic = if (request.opening || Random.nextFloat() >= TOPIC_CHANCE) null
            else topics().shuffled().firstNotNullOfOrNull { topicSource?.brief(it) }
        val full = if (topic == null) request else request.copy(topic = topic, targetSeconds = request.targetSeconds + TOPIC_SECONDS)
        val facts = info.facts(request.song)
        val newMood = request.mood != lastMood
        lastMood = request.mood
        val angle = when {
            request.opening || topic != null -> null
            // A changed request deserves one mention, and only one.
            newMood -> Angle.REQUEST
            else -> Angle.pick(angles, facts != null, request.previous != null)
        }
        val text = cleanScript(router.chat(model(), Prompts.SCRIPT_SYSTEM, Prompts.script(full, facts, angle, talks.toList())))
        angle?.let { angles = (angles + it).takeLast(Angle.REST) }
        talks = (talks + text).takeLast(TALKS)
        return text
    }

    // What the DJ did lately, also across shows, so it does not repeat itself.
    private var angles = emptyList<Angle>()
    private var talks = emptyList<String>()
    private var lastMood: String? = null

    companion object {
        private const val SPARE = 6
        private const val IDEAS = 16
        private const val RECENT = 100
        private const val PREFERENCE = 4

        /** Draws [count] songs and keeps their order. Requested songs are always in, recently played ones only if there are too few others. */
        fun draw(ideas: List<Song>, recent: List<Song>, count: Int, random: Random = Random, prefers: (Song) -> Boolean = { false }): List<Song> {
            fun List<Song>.mixed() = map { it to random.nextDouble().pow(if (prefers(it)) 1.0 / PREFERENCE else 1.0) }.sortedByDescending { it.second }.map { it.first }
            val (old, fresh) = ideas.filter { !it.asked }.partition { s -> recent.any { TrackMatch.matches(s, it.title, it.artist) } }
            val drawn = (ideas.filter { it.asked } + fresh.mixed() + old.mixed()).take(count).toSet()
            return ideas.filter { it in drawn }
        }

        private const val TOPIC_CHANCE = 0.4f
        private const val TOPIC_SECONDS = 8
        private const val TALKS = 8

        fun parseSongs(text: String): List<Song> = runCatching {
            val start = text.indexOf('{')
            val root = json.parseToJsonElement(text.substring(start, text.lastIndexOf('}') + 1)).jsonObject
            root["songs"]!!.jsonArray.mapNotNull { runCatching { json.decodeFromJsonElement<Song>(it) }.getOrNull() }
                .filter { it.title.isNotBlank() && it.artist.isNotBlank() }.distinct()
        }.getOrDefault(emptyList())

        fun cleanScript(text: String) = text.replace(Regex("""\*+|\[[^]]*]"""), "").replace(Regex("""\s+"""), " ").trim().trim('"', '“', '”')
    }
}

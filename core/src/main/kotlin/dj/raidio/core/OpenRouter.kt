package dj.raidio.core

import kotlinx.coroutines.CancellationException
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

data class Usage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val speechCharacters: Long = 0,
    /** Text-model cost as reported by OpenRouter. Speech is billed separately. */
    val textCostUsd: Double = 0.0,
)

data class SpeechModel(val id: String, val voices: List<String>)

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

    suspend fun speech(model: String, voice: String, text: String): ByteArray {
        val body = buildJsonObject {
            put("model", model)
            put("input", text)
            if (voice.isNotBlank()) put("voice", voice)
            put("response_format", "mp3")
        }
        val audio = http.bytes(request("audio/speech").post(body.body()).build())
        onUsage(Usage(speechCharacters = text.length.toLong()))
        return audio
    }

    suspend fun speechModels(): List<SpeechModel> {
        val root = json.parseToJsonElement(http.bytes(request("audio/speech/models").build()).decodeToString()).jsonObject
        return root["data"]!!.jsonArray.map { it.jsonObject }.mapNotNull { m ->
            val speech = (m["output_modalities"] as? JsonArray)?.firstNotNullOfOrNull { (it as? JsonObject)?.get("supported_parameters") as? JsonObject }
            fun values(name: String) = ((speech?.get(name) as? JsonObject)?.get("values") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            // The app plays MP3, which not every model can produce.
            if ("mp3" in values("response_format")) SpeechModel(m["id"]!!.jsonPrimitive.content, values("voice")) else null
        }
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
        val queries = songs.flatMapIndexed { i, s -> listOf(s.artist, s.credit).filter { it.isNotBlank() }.distinct().map { i to it } }
        val body = buildJsonArray {
            queries.forEach { (i, artist) ->
                addJsonObject { put("artist_name", artist); put("release_name", ""); put("track_name", songs[i].title) }
            }
        }
        val request = Request.Builder().url("$base/spotify-id-from-metadata/json").header("User-Agent", "android-radio-app/0.1")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val answer = try {
            json.parseToJsonElement(http.bytes(request).decodeToString()).jsonArray
        } catch (e: IOException) {
            throw IOException("Could not look up songs at ListenBrainz: ${e.message}", e)
        }
        // Answers are matched by what they echo, not by position.
        val found = answer.map { it.jsonObject }.associate { a ->
            (a["artist_name"]!!.jsonPrimitive.content to a["track_name"]!!.jsonPrimitive.content) to
                (a["spotify_track_ids"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }.filter { id -> id.matches(Regex("[A-Za-z0-9]{22}")) }
        }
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
    private val log: (String) -> Unit = {},
    private val model: () -> String,
) : Brain {
    override suspend fun pickSongs(mood: String, avoid: List<Song>, count: Int): List<Song> {
        repeat(2) {
            val songs = parseSongs(router.chat(model(), Prompts.PICK_SYSTEM, Prompts.pick(mood, avoid, count)))
                .filter { s -> avoid.none { TrackMatch.matches(s, it.title, it.artist) } }
            val playable = links.resolve(songs)
            (songs.map { it.title } - playable.map { it.title }.toSet()).takeIf { it.isNotEmpty() }?.let { log("Not found on Spotify: ${it.joinToString()}") }
            if (playable.isNotEmpty()) return playable
        }
        throw IOException("The model did not return a usable song list. Try another model or request.")
    }

    override suspend fun introMs(song: Song) = info.introMs(song)

    override suspend fun script(request: ScriptRequest): String =
        cleanScript(router.chat(model(), Prompts.SCRIPT_SYSTEM, Prompts.script(request, info.facts(request.song))))

    companion object {
        fun parseSongs(text: String): List<Song> = runCatching {
            val start = text.indexOf('{')
            val root = json.parseToJsonElement(text.substring(start, text.lastIndexOf('}') + 1)).jsonObject
            root["songs"]!!.jsonArray.mapNotNull { runCatching { json.decodeFromJsonElement<Song>(it) }.getOrNull() }
                .filter { it.title.isNotBlank() && it.artist.isNotBlank() }.distinct()
        }.getOrDefault(emptyList())

        fun cleanScript(text: String) = text.replace(Regex("""\*+|\[[^]]*]"""), "").replace(Regex("""\s+"""), " ").trim().trim('"', '“', '”')
    }
}

package dj.raidio.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

/** The time frames Spotify offers for the most played songs. */
enum class Span(val label: String, val key: String) { MONTH("4 weeks", "short_term"), HALF_YEAR("6 months", "medium_term"), YEAR("1 year", "long_term") }

@Serializable
data class Heard(val title: String, val artists: List<String>, val at: String = "")

/**
 * What the listener likes on Spotify. It stays on the phone: Spotify's rules do not allow giving it to an AI,
 * so it must never become part of a prompt.
 */
@Serializable
data class Listening(
    val liked: List<Heard> = emptyList(),
    val top: List<Heard> = emptyList(),
    val recent: List<Heard> = emptyList(),
    val span: Span = Span.HALF_YEAR,
    val at: Long = 0,
) {
    /** Artists by how much they count. A much played song says more than one that was liked at some time. */
    val artists: List<Pair<String, Int>> by lazy {
        val score = LinkedHashMap<String, Int>()
        fun add(songs: List<Heard>, points: Int) = songs.forEach { s -> s.artists.forEach { score.merge(it, points, Int::plus) } }
        add(top, 3); add(liked, 1); add(recent, 1)
        score.toList().sortedByDescending { it.second }
    }
    private val names by lazy { artists.map { TrackMatch.key(it.first) }.toSet() }

    fun knows(song: Song) = TrackMatch.key(song.artist) in names
}

class ListeningStore(private val file: File) {
    fun load(): Listening? = try { if (file.exists()) json.decodeFromString<Listening>(file.readText()) else null } catch (e: Exception) { null }

    fun save(l: Listening) {
        val next = File(file.path + ".new").apply { writeText(json.encodeToString(l)) }
        if (!next.renameTo(file)) throw IOException("The list could not be saved")
    }

    fun delete() { file.delete() }
}

/** Reads liked songs and listening history from Spotify's web API. */
class SpotifyLibrary(private val http: OkHttpClient = defaultHttp(), private val base: String = "https://api.spotify.com/v1", private val now: () -> Long = System::currentTimeMillis) {
    class Result(val listening: Listening, val problems: List<String>)

    suspend fun pull(token: String, span: Span, old: Listening?, tell: (String) -> Unit): Result {
        val problems = mutableListOf<String>()
        val liked = pages(token, "me/tracks", Int.MAX_VALUE) { n, total -> tell("Liked songs: $n of $total") }
        tell("Most played songs…")
        suspend fun extra(name: String, block: suspend () -> List<Heard>): List<Heard>? = try { block() } catch (e: IOException) { problems += "$name: ${e.message}"; null }
        val top = extra("Most played") { pages(token, "me/top/tracks?time_range=${span.key}", 200) { _, _ -> } }
        tell("Recently played songs…")
        val recent = extra("Recently played") { page(token, "$base/me/player/recently-played?limit=50").songs }
        // Spotify only gives the last 50 plays, so earlier ones are kept and the list grows with each refresh.
        val plays = (recent.orEmpty() + old?.recent.orEmpty()).distinctBy { it.at + it.title }.sortedByDescending { it.at }.take(RECENT)
        return Result(Listening(liked, top ?: old?.top?.takeIf { old.span == span }.orEmpty(), plays, span, now()), problems)
    }

    private class Page(val songs: List<Heard>, val size: Int, val total: Int, val more: Boolean)

    private suspend fun pages(token: String, path: String, max: Int, tell: (Int, Int) -> Unit): List<Heard> {
        val all = mutableListOf<Heard>()
        var offset = 0
        while (offset < max) {
            val page = page(token, "$base/$path${if ('?' in path) '&' else '?'}limit=50&offset=$offset")
            all += page.songs
            offset += page.size
            tell(minOf(offset, page.total), page.total)
            if (!page.more || page.size == 0) break
        }
        return all
    }

    private suspend fun page(token: String, url: String): Page {
        repeat(4) {
            var wait = 0L
            val body = runInterruptible(Dispatchers.IO) {
                http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $token").build()).execute().use { r ->
                    when {
                        r.isSuccessful -> r.body?.string().orEmpty()
                        r.code == 429 -> { wait = r.header("Retry-After")?.toLongOrNull() ?: 5; null }
                        r.code == 403 -> throw IOException("Spotify does not allow this app to read it. In your Spotify dashboard, turn on Web API for the app and check User Management")
                        else -> throw IOException("Spotify answered with error ${r.code}")
                    }
                }
            }
            if (body != null) return parse(body)
            if (wait > 30) throw IOException("Spotify asks to wait ${wait / 60 + 1} minutes before trying again")
            delay(wait * 1000 + 200)
        }
        throw IOException("Spotify is busy. Try again later")
    }

    private fun parse(body: String): Page = try {
        val root = json.parseToJsonElement(body).jsonObject
        val items = root["items"]?.jsonArray ?: JsonArray(emptyList())
        val songs = items.mapNotNull { it as? JsonObject }.mapNotNull { item ->
            val track = item["track"] as? JsonObject ?: item
            val artists = (track["artists"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.text("name") }.orEmpty()
            track.text("name")?.takeIf { artists.isNotEmpty() }?.let { Heard(it, artists, item.text("played_at").orEmpty()) }
        }
        Page(songs, items.size, root["total"]?.jsonPrimitive?.intOrNull ?: items.size, root.text("next") != null)
    } catch (e: IllegalArgumentException) {
        throw IOException("Spotify sent an unreadable answer", e)
    }

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    companion object {
        const val RECENT = 1000
        val SCOPES = arrayOf("user-library-read", "user-top-read", "user-read-recently-played")
    }
}

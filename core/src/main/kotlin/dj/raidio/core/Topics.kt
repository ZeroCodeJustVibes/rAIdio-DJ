package dj.raidio.core

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.random.Random

/** Things the DJ also chats about now and then. */
enum class Topic(val label: String) {
    WEATHER("Weather"), NEWS("News"), ON_THIS_DAY("On this day"), TIME("Time of day"), SCIENCE("Science and nature"),
    MOVIES("Movies and TV"), TRAVEL("Travel"), FOOD("Food and drink"), JOKES("Jokes"), MOTIVATION("Motivation"),
}

/** Notes for the DJ. Live topics come from a source, and are skipped when it cannot be reached. */
class TopicSource(
    private val http: OkHttpClient = defaultHttp(),
    private val city: () -> String,
    private val now: () -> LocalDateTime = LocalDateTime::now,
    private val geoBase: String = "https://geocoding-api.open-meteo.com",
    private val weatherBase: String = "https://api.open-meteo.com",
    private val newsBase: String = "https://feeds.bbci.co.uk",
    private val wikiBase: String = "https://en.wikipedia.org",
) {
    suspend fun brief(topic: Topic): String? = try {
        when (topic) {
            Topic.WEATHER -> weather()
            Topic.NEWS -> headlines(get("$newsBase/news/world/rss.xml".toHttpUrl())).takeIf { it.isNotEmpty() }
                ?.let { "one of today's BBC headlines, a light or neutral one, never a tragedy. Headlines: " + it.joinToString(" | ") }
            Topic.ON_THIS_DAY -> onThisDay()
            Topic.TIME -> "the time of day and weekday. It is " + now().format(DateTimeFormatter.ofPattern("EEEE, HH:mm", Locale.ENGLISH))
            Topic.JOKES -> "a short, harmless joke or pun that fits the music or the mood"
            Topic.MOTIVATION -> "a short encouraging thought, without sounding like a poster"
            else -> "a small, surprising but well-known and certain piece of trivia about ${topic.label.lowercase()}"
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private suspend fun get(url: okhttp3.HttpUrl) =
        http.bytes(Request.Builder().url(url).header("User-Agent", "android-radio-app/0.1").build()).decodeToString()

    private suspend fun weather(): String? {
        val name = city().ifBlank { return null }
        val place = json.parseToJsonElement(get("$geoBase/v1/search".toHttpUrl().newBuilder().addQueryParameter("name", name).addQueryParameter("count", "1").build()))
            .jsonObject["results"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
        val url = "$weatherBase/v1/forecast".toHttpUrl().newBuilder()
            .addQueryParameter("latitude", place["latitude"]!!.jsonPrimitive.content).addQueryParameter("longitude", place["longitude"]!!.jsonPrimitive.content)
            .addQueryParameter("current", "temperature_2m,weather_code").addQueryParameter("daily", "temperature_2m_max,precipitation_probability_max")
            .addQueryParameter("forecast_days", "1").addQueryParameter("timezone", "auto").build()
        val root = json.parseToJsonElement(get(url)).jsonObject
        val current = root["current"]!!.jsonObject
        fun today(field: String) = root["daily"]?.jsonObject?.get(field)?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull ?: "unknown"
        return "the weather in ${place["name"]!!.jsonPrimitive.content}. Now: ${current["temperature_2m"]!!.jsonPrimitive.content} °C, " +
            "${sky(current["weather_code"]!!.jsonPrimitive.int)}. Today's high: ${today("temperature_2m_max")} °C, chance of rain or snow: ${today("precipitation_probability_max")} %"
    }

    private suspend fun onThisDay(): String? {
        val d = now()
        val events = json.parseToJsonElement(get("$wikiBase/api/rest_v1/feed/onthisday/selected/%02d/%02d".format(d.monthValue, d.dayOfMonth).toHttpUrl()))
            .jsonObject["selected"]!!.jsonArray.map { it.jsonObject }
        return events.shuffled(Random).take(5).joinToString(" | ") { "${it["year"]!!.jsonPrimitive.content}: ${it["text"]!!.jsonPrimitive.content}" }
            .takeIf { it.isNotEmpty() }?.let { "something that happened on this day, a light one, never a tragedy. Events: $it" }
    }

    companion object {
        private val item = Regex("""<item>.*?<title>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL)

        fun headlines(rss: String): List<String> = item.findAll(rss).map {
            it.groupValues[1].removePrefix("<![CDATA[").removeSuffix("]]>").replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'").replace("&amp;", "&").trim()
        }.filter { it.isNotEmpty() }.take(12).toList()

        /** The weather codes of the World Meteorological Organization. */
        fun sky(code: Int) = when (code) {
            0 -> "clear sky"; 1, 2 -> "partly cloudy"; 3 -> "overcast"; 45, 48 -> "fog"
            in 51..57 -> "drizzle"; in 61..67, in 80..82 -> "rain"; in 71..77, 85, 86 -> "snow"; in 95..99 -> "thunderstorm"
            else -> "changeable"
        }
    }
}

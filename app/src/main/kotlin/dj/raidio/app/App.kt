package dj.raidio.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.service.notification.NotificationListenerService
import dj.raidio.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import kotlin.concurrent.thread

/** Empty on purpose: it exists so Android grants access to media sessions. */
class MediaAccessService : NotificationListenerService()

class Settings(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private fun text(name: String, default: String) = p.getString(name, null)?.takeIf { it.isNotBlank() } ?: default
    private fun save(name: String, v: String) = p.edit().putString(name, v.trim()).apply()

    var apiKey get() = text("key", ""); set(v) = save("key", v)
    var chatModel get() = text("chat", DEFAULT_CHAT); set(v) = save("chat", v)
    var speechModel get() = text("speech", DEFAULT_SPEECH); set(v) = save("speech", v)
    var voice get() = text("voice", DEFAULT_VOICE); set(v) = save("voice", v)
    /** The last request: its words and its genres. */
    var mood get() = text("mood", ""); set(v) = save("mood", v)
    var moodGenres get() = genres("moodGenres"); set(v) = p.edit().putStringSet("moodGenres", v.map { it.name }.toSet()).apply()
    var preferKnown get() = p.getBoolean("preferKnown", true); set(v) = p.edit().putBoolean("preferKnown", v).apply()
    var span get() = Span.entries.firstOrNull { it.name == p.getString("span", null) } ?: Span.HALF_YEAR; set(v) = save("span", v.name)
    var talkLevel get() = p.getInt("talk", 3); set(v) = p.edit().putInt("talk", v).apply()
    var language get() = Language.entries[p.getInt("lang", 0)]; set(v) = p.edit().putInt("lang", v.ordinal).apply()

    /** Optional. With it, Spotify's official connection is used. */
    var spotifyClientId get() = text("clientId", ""); set(v) = save("clientId", v)

    /** Whether that connection has worked with this Client ID. */
    var spotifyLinked get() = p.getBoolean("linked", false); set(v) = p.edit().putBoolean("linked", v).apply()

    /** Loudness of the DJ over the music, in decibels on top of Android's own lowering. */
    var djGain get() = p.getInt("gain", 3); set(v) = p.edit().putInt("gain", v).apply()
    var showSong get() = p.getBoolean("showSong", false); set(v) = p.edit().putBoolean("showSong", v).apply()
    var showQueue get() = p.getBoolean("showQueue", false); set(v) = p.edit().putBoolean("showQueue", v).apply()
    var theme get() = AppTheme.entries.firstOrNull { it.name == p.getString("theme", null) } ?: AppTheme.AMBER; set(v) = save("theme", v.name)
    var city get() = text("city", ""); set(v) = save("city", v)
    var topics: Set<Topic>
        get() = p.getStringSet("topics", null).orEmpty().mapNotNull { n -> Topic.entries.firstOrNull { it.name == n } }.toSet()
        set(v) = p.edit().putStringSet("topics", v.map { it.name }.toSet()).apply()

    private fun genres(name: String) = p.getStringSet(name, null).orEmpty().mapNotNull { n -> Genre.entries.firstOrNull { it.name == n } }.toSet()
    var taste: Taste
        get() = Taste(genres("like"), genres("avoid"), text("tasteNote", ""))
        set(v) = p.edit().putStringSet("like", v.like.map { it.name }.toSet()).putStringSet("avoid", v.avoid.map { it.name }.toSet())
            .putString("tasteNote", v.note).apply()

    companion object {
        const val DEFAULT_CHAT = "anthropic/claude-haiku-5.5"
        const val DEFAULT_SPEECH = "google/gemini-3.8-flash-lite-tts"
        const val DEFAULT_VOICE = "Algieba"
        const val PHONE = "phone"
    }
}

class App : Application() {
    lateinit var settings: Settings
    lateinit var router: OpenRouter
    lateinit var spotify: SpotifyPlayer
    lateinit var remote: SpotifyRemote
    val links = SpotifyLinks()
    /** Our own screen while it is in front, so it can stay visible while Spotify opens a song. */
    @Volatile var front: Activity? = null
    lateinit var stations: StationStore
    /** The saved station that is on air, if the show was started from one. */
    val stationId = MutableStateFlow<String?>(null)
    lateinit var djVoice: DjVoice
    lateinit var engine: ShowEngine
    val spotifyCheck = MutableStateFlow<SpotifyCheck?>(null)
    private val phoneVoice = PhoneVoice(this)
    private var models = emptyList<SpeechModel>()
    private lateinit var listeningStore: ListeningStore
    /** Liked songs and listening history from Spotify, if they were pulled. Never given to the AI. */
    val listening = MutableStateFlow<Listening?>(null)
    val usage = MutableStateFlow(Usage())
    val log = MutableStateFlow(emptyList<String>())

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        router = OpenRouter({ settings.apiKey }, onUsage = { u ->
            usage.update {
                Usage(it.inputTokens + u.inputTokens, it.outputTokens + u.outputTokens,
                    it.speechCharacters + u.speechCharacters, it.textCostUsd + u.textCostUsd)
            }
        })
        stations = StationStore(File(filesDir, "stations.json"), log = ::note)
        listeningStore = ListeningStore(File(filesDir, "listening.json"))
        thread { listeningStore.load()?.let { l -> listening.compareAndSet(null, l) } }
        remote = SpotifyRemote(this, ::note)
        spotify = SpotifyPlayer(this, remote, ::note) { engine.notice(it) }
        djVoice = DjVoice(this, ::note, { settings.djGain }) { text ->
            if (settings.speechModel == Settings.PHONE) phoneVoice.synthesize(text, settings.language)
            else {
                val model = speechModels().firstOrNull { it.id == settings.speechModel } ?: throw IOException("${settings.speechModel} is not available. Choose another voice in Settings.")
                // Every model has its own voices, so make sure the chosen one belongs to it.
                if (model.voices.isNotEmpty() && settings.voice !in model.voices) settings.voice = model.voices.first()
                router.speech(model, settings.voice, text, Prompts.VOICE_STYLE)
            }
        }
        engine = ShowEngine(
            brain = LlmBrain(router, SongInfo(), links, ::checked, TopicSource(city = { settings.city }), { settings.topics }, { settings.taste },
                recent = { stations.library.value.recent.map { Song(it.title, it.artist) } },
                prefers = { settings.preferKnown && listening.value?.knows(it) == true }) { settings.chatModel },
            music = spotify,
            voice = djVoice,
            config = { ShowConfig(settings.talkLevel, settings.language) },
            onPlayed = { stations.record(it, stationId.value) },
            log = ::note,
        )
    }

    fun startShow(from: Context, mood: String, genres: Set<Genre>, station: Station? = null) {
        if (station != null) {
            settings.talkLevel = station.talkLevel
            settings.language = station.language
            settings.speechModel = station.speechModel
            settings.voice = station.voice
            settings.topics = station.topics
        }
        settings.mood = mood
        settings.moodGenres = genres
        stationId.value = station?.id
        from.startForegroundService(ShowService.intent(from, ShowService.START).putExtra(ShowService.MOOD, requestOf(mood, genres)))
    }

    /** A new request no longer belongs to the station it started from. */
    fun changeMood(mood: String, genres: Set<Genre>) {
        settings.mood = mood
        settings.moodGenres = genres
        stationId.value = null
        engine.changeMood(requestOf(mood, genres))
    }

    fun saveStation(name: String) {
        val now = System.currentTimeMillis()
        val station = Station(name.trim(), settings.mood, settings.talkLevel, settings.language, settings.speechModel, settings.voice, settings.topics,
            engine.playedThisShow().map { Played(it.title, it.artist, now) }, settings.moodGenres)
        stations.save(station)
        stationId.value = station.id
    }

    /** What the station on air played before, so it does not repeat itself. */
    fun stationHistory(): List<Song> = stations.station(stationId.value)?.played.orEmpty().takeLast(StationStore.NO_REPEAT).map { Song(it.title, it.artist) }

    /** Reads liked songs and history once. The [token] is only used for this and not kept. */
    suspend fun pullListening(token: String, span: Span, tell: (String) -> Unit): String {
        val result = SpotifyLibrary().pull(token, span, listening.value, tell)
        withContext(Dispatchers.IO) { listeningStore.save(result.listening) }
        listening.value = result.listening
        result.problems.forEach { note("Spotify list, $it") }
        return if (result.problems.isEmpty()) "Done" else "Saved, but something is missing. " + result.problems.joinToString(". ")
    }

    fun deleteListening() { listeningStore.delete(); listening.value = null }

    suspend fun speechModels(): List<SpeechModel> = models.ifEmpty { router.speechModels().also { models = it } }

    private fun checked(check: SpotifyCheck) {
        spotifyCheck.value = check
        note("Spotify check: ${check.proposed - check.missing.size} of ${check.proposed} songs found" +
            if (check.missing.isEmpty()) "" else ". Missing: " + check.missing.joinToString { "${it.title} – ${it.artist}" })
    }

    fun note(line: String) = log.update { (it + "${LocalTime.now().truncatedTo(ChronoUnit.SECONDS)} $line").takeLast(100) }
}

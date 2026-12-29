package dj.raidio.app

import android.app.Application
import android.content.Context
import android.service.notification.NotificationListenerService
import dj.raidio.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.time.LocalTime
import java.time.temporal.ChronoUnit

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
    var mood get() = text("mood", ""); set(v) = save("mood", v)
    var talkLevel get() = p.getInt("talk", 3); set(v) = p.edit().putInt("talk", v).apply()
    var language get() = Language.entries[p.getInt("lang", 0)]; set(v) = p.edit().putInt("lang", v.ordinal).apply()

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
    val links = SpotifyLinks()
    /** Whether our own screen is in front, so it can return there after Spotify opened a song. */
    @Volatile var inFront = false
    lateinit var djVoice: DjVoice
    lateinit var engine: ShowEngine
    val spotifyCheck = MutableStateFlow<SpotifyCheck?>(null)
    private val phoneVoice = PhoneVoice(this)
    private var models = emptyList<SpeechModel>()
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
        spotify = SpotifyPlayer(this, ::note) { engine.notice(it) }
        djVoice = DjVoice(this, ::note) { text ->
            if (settings.speechModel == Settings.PHONE) phoneVoice.synthesize(text, settings.language)
            else {
                val model = speechModels().firstOrNull { it.id == settings.speechModel } ?: throw IOException("${settings.speechModel} is not available. Choose another voice in Settings.")
                // Every model has its own voices, so make sure the chosen one belongs to it.
                if (model.voices.isNotEmpty() && settings.voice !in model.voices) settings.voice = model.voices.first()
                router.speech(model, settings.voice, text, Prompts.VOICE_STYLE)
            }
        }
        engine = ShowEngine(
            brain = LlmBrain(router, SongInfo(), links, ::checked) { settings.chatModel },
            music = spotify,
            voice = djVoice,
            config = { ShowConfig(settings.talkLevel, settings.language) },
            log = ::note,
        )
    }

    suspend fun speechModels(): List<SpeechModel> = models.ifEmpty { router.speechModels().also { models = it } }

    private fun checked(check: SpotifyCheck) {
        spotifyCheck.value = check
        note("Spotify check: ${check.proposed - check.missing.size} of ${check.proposed} songs found" +
            if (check.missing.isEmpty()) "" else ". Missing: " + check.missing.joinToString { "${it.title} – ${it.artist}" })
    }

    fun note(line: String) = log.update { (it + "${LocalTime.now().truncatedTo(ChronoUnit.SECONDS)} $line").takeLast(100) }
}

package dj.raidio.app

import android.app.Application
import android.content.Context
import android.service.notification.NotificationListenerService
import dj.raidio.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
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
        const val DEFAULT_SPEECH = "elevenlabs/eleven-v4"
        const val DEFAULT_VOICE = "george"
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
            // Every model has its own voices, so pick a valid one if none was chosen yet.
            if (settings.voice.isEmpty()) settings.voice =
                router.speechModels().firstOrNull { it.id == settings.speechModel }?.voices?.firstOrNull().orEmpty()
            router.speech(settings.speechModel, settings.voice, text)
        }
        engine = ShowEngine(
            brain = LlmBrain(router, SongInfo(), links, ::note) { settings.chatModel },
            music = spotify,
            voice = djVoice,
            config = { ShowConfig(settings.talkLevel, settings.language) },
            log = ::note,
        )
    }

    fun note(line: String) = log.update { (it + "${LocalTime.now().truncatedTo(ChronoUnit.SECONDS)} $line").takeLast(100) }
}

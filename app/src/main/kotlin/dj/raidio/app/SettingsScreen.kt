package dj.raidio.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.spotify.sdk.android.auth.AuthorizationClient
import com.spotify.sdk.android.auth.AuthorizationResponse
import dj.raidio.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private class Preset(val name: String, val note: String, val model: String, val voice: String, val german: Boolean = true)

// Rough prices for an hour of "Classic radio", December 2026.
private val Presets = listOf(
    Preset("Phone voice", "Free and offline. Plainer reading.", Settings.PHONE, ""),
    Preset("Kokoro", "About \$0.01 an hour. Natural, English only.", "hexgrad/kokoro-82m", "am_michael", german = false),
    Preset("Gemini Flash Lite", "About \$0.05 an hour. Expressive radio style.", "google/gemini-3.8-flash-lite-tts", "Algieba"),
    Preset("ElevenLabs v4", "About \$0.40 an hour.", "elevenlabs/eleven-v4", "george"),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(app: App, activity: ComponentActivity, access: Boolean, overlay: Boolean, onTheme: (AppTheme) -> Unit) {
    val s = app.settings
    val scope = rememberCoroutineScope()
    val usage by app.usage.collectAsStateWithLifecycle()
    val log by app.log.collectAsStateWithLifecycle()
    val state by app.engine.state.collectAsStateWithLifecycle()
    var status by remember { mutableStateOf("") }
    var models by remember { mutableStateOf(emptyList<SpeechModel>()) }
    var speechModel by remember { mutableStateOf(s.speechModel) }
    var voice by remember { mutableStateOf(s.voice) }
    var language by remember { mutableStateOf(s.language) }
    val open = { action: String -> activity.startActivity(Intent(action, Uri.parse("package:${activity.packageName}"))) }
    fun attempt(block: suspend () -> Unit) = scope.launch {
        try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { status = e.message ?: "Failed" }
    }

    Section("1. Music control")
    Text(when {
        !app.spotify.installed() -> "Install Spotify and sign in first."
        access -> "Notification access is on."
        else -> "Turn on notification access for rAIdio DJ so it can control Spotify. It does not read your notifications. If Android blocks the switch, open App info, tap ⋮, then Allow restricted settings."
    })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ activity.startActivity(Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) { Text("Notification access") }
        OutlinedButton({ open(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS) }) { Text("App info") }
    }
    Text(if (overlay) "Appear over other apps is on."
        else "Also allow rAIdio DJ to appear over other apps. Spotify only plays a song that is opened in it, and Android needs this permission to do that and come back here.")
    OutlinedButton({ open(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION) }) { Text("Appear over other apps") }

    val idle = state.phase == Phase.IDLE || state.phase == Phase.STOPPED
    val connected by app.remote.connected.collectAsStateWithLifecycle()
    var clientId by remember { mutableStateOf(s.spotifyClientId) }
    var spotifyStatus by remember { mutableStateOf("") }
    fun trySpotify(block: suspend () -> String) = scope.launch {
        spotifyStatus = try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { e.message ?: "Failed" }
    }
    Text("Locked phone (optional)", fontWeight = FontWeight.Bold)
    Hint("With your own Spotify Client ID and Spotify Premium, songs also change on a locked phone and Spotify stays in the background.")
    Field("Spotify Client ID", clientId) { clientId = it.trim(); s.spotifyClientId = it; app.remote.disconnect(); spotifyStatus = "" }
    if (clientId.isNotEmpty()) {
        Hint("Add these to your app at developer.spotify.com under Settings, Edit. Tap one to copy it.")
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        val fingerprint = remember { app.remote.fingerprint() }
        listOfNotNull("Redirect URI" to SpotifyRemote.REDIRECT_URI, "Android package" to activity.packageName, fingerprint?.let { "SHA-1 fingerprint" to it }).forEach { (name, value) ->
            Column(Modifier.fillMaxWidth().clickable(onClickLabel = "Copy") { clipboard.setPrimaryClip(ClipData.newPlainText(name, value)); spotifyStatus = "$name copied" }) {
                Hint(name); Text(value, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            }
        }
        var answer by remember { mutableStateOf<CompletableDeferred<AuthorizationResponse>?>(null) }
        val loginPage = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            answer?.complete(AuthorizationClient.getResponse(it.resultCode, it.data))
        }
        suspend fun connect() = app.remote.connectWithApproval(
            login = { request ->
                val waiting = CompletableDeferred<AuthorizationResponse>().also { answer = it }
                loginPage.launch(AuthorizationClient.createLoginActivityIntent(activity, request))
                waiting.await()
            },
            inFrontOfSpotify = app.spotify::withSpotifyOpen, tell = { spotifyStatus = it },
        )
        var busy by remember { mutableStateOf(false) }
        fun connecting(block: suspend () -> String) { busy = true; trySpotify(block).invokeOnCompletion { busy = false } }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton({ connecting { connect(); "" } }, enabled = idle && !connected && !busy) { Text("Connect Spotify") }
            OutlinedButton({ connecting {
                connect()
                spotifyStatus = "Finding two songs…"
                val songs = app.links.resolve(listOf(Song("Africa", "Toto"), Song("Take On Me", "a-ha")))
                if (songs.size < 2) "Could not find the test songs. Try again later."
                else app.spotify.testQueue(songs[0], songs[1]) { spotifyStatus = it }
            } }, enabled = idle && !busy) { Text("Test queue") }
        }
        Text(spotifyStatus.ifEmpty { if (connected) "Connected to Spotify" else "Not connected" }, color = MaterialTheme.colorScheme.primary)
    }

    Section("2. OpenRouter")
    Field("API key", s.apiKey, secret = true) { s.apiKey = it }
    Field("Text model", s.chatModel) { s.chatModel = it }

    Section("3. Voice")
    fun use(model: String, name: String) { speechModel = model; s.speechModel = model; voice = name; s.voice = name }
    Presets.forEach { p ->
        val works = p.german || language == Language.ENGLISH
        Row(Modifier.fillMaxWidth().selectable(speechModel == p.model, enabled = works, role = Role.RadioButton) { use(p.model, p.voice) }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            RadioButton(speechModel == p.model, null, enabled = works)
            Column(Modifier.padding(start = 12.dp)) {
                Text(p.name, fontWeight = FontWeight.Bold)
                Text(if (works) p.note else "English only", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    OutlinedButton({ status = "Loading voices…"; attempt {
        models = app.speechModels(); status = "${models.size} voice models found, cheapest first"
    } }) { Text("More voices") }
    if (models.isNotEmpty()) {
        Choice("Voice model", speechModel, models.map { it.id }, { id -> models.first { it.id == id }.usdPerHour?.let { "$id · ~\$${"%.2f".format(it)}/h" } ?: id }) { id ->
            use(id, models.first { it.id == id }.voices.firstOrNull().orEmpty())
        }
        Choice("Voice", voice, models.firstOrNull { it.id == speechModel }?.voices.orEmpty()) { voice = it; s.voice = it }
    } else if (speechModel != Settings.PHONE) Text("$speechModel · $voice", color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Language.entries.forEach { l -> FilterChip(language == l, { language = l; s.language = l }, { Text(l.label) }) }
    }

    var gain by remember { mutableFloatStateOf(s.djGain.toFloat()) }
    Text("DJ volume over the music: ${gain.roundToInt().let { if (it > 0) "+$it" else "$it" }} dB")
    Slider(gain, { gain = it; s.djGain = it.roundToInt() }, valueRange = -6f..12f, steps = 17)
    Hint("Android lowers the music while the DJ talks. This sets how far the DJ stands out from it. Play a song and tap Test voice to try it.")

    Section("4. DJ")
    var talk by remember { mutableFloatStateOf(s.talkLevel.toFloat()) }
    Text("How much the DJ talks: ${TalkPolicy.labels[talk.roundToInt()]}")
    Slider(talk, { talk = it; s.talkLevel = it.roundToInt() }, valueRange = 0f..4f, steps = 3)
    Text("Also chats sometimes about")
    var topics by remember { mutableStateOf(s.topics) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Topic.entries.forEach { t ->
            FilterChip(t in topics, { topics = if (t in topics) topics - t else topics + t; s.topics = topics }, { Text(t.label) })
        }
    }
    if (Topic.WEATHER in topics) {
        Field("City for the weather", s.city) { s.city = it }
        Hint("The city name is sent to open-meteo.com. Without a city, the DJ skips the weather.")
    }

    Section("5. Look")
    var theme by remember { mutableStateOf(s.theme) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AppTheme.entries.filter { it.available }.forEach { t -> FilterChip(theme == t, { theme = t; s.theme = t; onTheme(t) }, { Text(t.label) }) }
    }
    Toggle("Show the current song", s.showSong) { s.showSong = it }
    Toggle("Show upcoming songs", s.showQueue) { s.showQueue = it }

    Section("6. Test")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ status = "Making a sample…"; attempt {
            val sample = if (language == Language.GERMAN) "Schön, dass du da bist. Du hörst dein eigenes Radio, und die Nacht ist noch jung."
            else "Good to have you here. This is your very own radio station, and the night is still young."
            val v = app.djVoice; v.speak(v.prepare(sample)); status = "Voice works"
        } }, enabled = idle) { Text("Test voice") }
        FilledTonalButton({ status = "Asking Spotify for a song…"; attempt {
            val song = app.links.resolve(listOf(Song("Africa", "Toto"))).first()
            status = if (app.spotify.play(song) != null) "Spotify control works" else "Spotify did not play the song. See the log below."
        } }, enabled = idle) { Text("Test Spotify") }
    }
    if (status.isNotEmpty()) Text(status, color = MaterialTheme.colorScheme.primary)

    Section("Usage since app start")
    Text("${usage.inputTokens} tokens in, ${usage.outputTokens} out (\$${"%.3f".format(usage.textCostUsd)})\n${usage.speechCharacters} spoken characters")
    OutlinedButton({ attempt { status = app.router.spentToday()?.let { "Spent today with this key: \$${"%.3f".format(it)}" } ?: "OpenRouter did not report the spending" } }) { Text("Check today's spending") }

    Section("Log")
    OutlinedButton({
        activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("log", log.joinToString("\n")))
    }) { Text("Copy log") }
    Text(log.takeLast(15).joinToString("\n").ifEmpty { "Nothing yet" }, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
}

@Composable
private fun Section(title: String) = Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)

@Composable
private fun Field(label: String, initial: String, secret: Boolean = false, onChange: (String) -> Unit) {
    var value by remember { mutableStateOf(initial) }
    OutlinedTextField(value, { value = it; onChange(it) }, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None)
}

@Composable
private fun Choice(label: String, value: String, options: List<String>, show: (String) -> String = { it }, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ open = true }, enabled = options.isNotEmpty()) { Text("$label: ${value.ifEmpty { "choose" }}") }
        DropdownMenu(open, { open = false }) {
            options.forEach { DropdownMenuItem({ Text(show(it)) }, { open = false; onPick(it) }) }
        }
    }
}

@Composable
private fun Hint(text: String) = Text(text, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Toggle(label: String, initial: Boolean, onChange: (Boolean) -> Unit) {
    var on by remember { mutableStateOf(initial) }
    Row(Modifier.fillMaxWidth().toggleable(on, role = Role.Switch) { on = it; onChange(it) }, Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Text(label); Switch(on, null)
    }
}

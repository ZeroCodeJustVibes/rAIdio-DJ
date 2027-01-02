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
import com.spotify.sdk.android.auth.AuthorizationRequest
import com.spotify.sdk.android.auth.AuthorizationResponse
import dj.raidio.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

private class Preset(val name: String, val note: String, val model: String, val voice: String, val german: Boolean = true)

// Rough prices for an hour of "Classic radio", December 2026.
private val Presets = listOf(
    Preset("Phone voice", "Free and offline. Plainer reading.", Settings.PHONE, ""),
    Preset("Kokoro", "About \$0.01 an hour. Natural, English only.", "hexgrad/kokoro-82m", "am_michael", german = false),
    Preset("Gemini Flash Lite", "About \$0.05 an hour. Expressive radio style.", "google/gemini-3.8-flash-lite-tts", "Algieba"),
    Preset("ElevenLabs v4", "About \$0.40 an hour.", "elevenlabs/eleven-v4", "george"),
)

/** Runs one thing at a time for a settings page and shows how it went. */
private class Task(private val scope: CoroutineScope) {
    var status by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set

    fun run(first: String = "", block: suspend () -> String) {
        busy = true
        status = first
        scope.launch {
            status = try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { e.message ?: "Failed" }
        }.invokeOnCompletion { busy = false }
    }
}

@Composable
private fun rememberTask(): Task { val scope = rememberCoroutineScope(); return remember { Task(scope) } }

/** Tests play sound, so they only run while no show is on. */
@Composable
private fun isIdle(app: App): Boolean {
    val state by app.engine.state.collectAsStateWithLifecycle()
    return !state.phase.running
}

/** The start of Settings: one line for each topic, with what is chosen there. */
@Composable
fun SettingsHome(app: App, access: Boolean, overlay: Boolean, onOpen: (Page) -> Unit) {
    val s = app.settings
    val spotifyMissing = !app.spotify.installed() || !access || !overlay
    if (spotifyMissing || s.apiKey.isBlank()) Text("Finish the marked steps, then your radio is ready.")
    Entry(Page.SPOTIFY, when {
        !app.spotify.installed() -> "Install Spotify and sign in"
        spotifyMissing -> "Allow rAIdio DJ to control Spotify"
        s.spotifyLinked -> "Ready, also on a locked phone"
        else -> "Ready"
    }, spotifyMissing, onOpen)
    Entry(Page.ACCOUNT, if (s.apiKey.isBlank()) "Add your OpenRouter key" else "OpenRouter key saved", s.apiKey.isBlank(), onOpen)
    Entry(Page.TASTE, s.taste.let { t ->
        if (t.isEmpty) "Genres to play more or avoid"
        else listOfNotNull("${t.like.size} liked".takeIf { t.like.isNotEmpty() }, "${t.avoid.size} avoided".takeIf { t.avoid.isNotEmpty() }, "own words".takeIf { t.note.isNotBlank() }).joinToString(" · ")
    }, false, onOpen)
    Entry(Page.VOICE, "${Presets.firstOrNull { it.model == s.speechModel }?.name ?: s.speechModel} · ${s.language.label}", false, onOpen)
    Entry(Page.DJ, TalkPolicy.labels[s.talkLevel] + when (s.topics.size) { 0 -> ""; 1 -> " · 1 topic"; else -> " · ${s.topics.size} topics" }, false, onOpen)
    Entry(Page.LOOK, s.theme.label, false, onOpen)
    Entry(Page.USAGE, "What it costs, and help with problems", false, onOpen)
}

@Composable
private fun Entry(page: Page, summary: String, missing: Boolean, onOpen: (Page) -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpen(page) }) {
        Row(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(page.title, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                Text(summary, fontSize = 14.sp, color = if (missing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (missing) Text("To do", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        }
    }
}

/** Opens Spotify's login page and waits for its answer. */
@Composable
private fun rememberSpotifyLogin(activity: ComponentActivity): suspend (AuthorizationRequest) -> AuthorizationResponse {
    var answer by remember { mutableStateOf<CompletableDeferred<AuthorizationResponse>?>(null) }
    val page = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        answer?.complete(AuthorizationClient.getResponse(it.resultCode, it.data))
    }
    return { request ->
        val waiting = CompletableDeferred<AuthorizationResponse>().also { answer = it }
        page.launch(AuthorizationClient.createLoginActivityIntent(activity, request))
        waiting.await()
    }
}

@Composable
fun SpotifySettings(app: App, activity: ComponentActivity, access: Boolean, overlay: Boolean) {
    val s = app.settings
    val task = rememberTask()
    val idle = isIdle(app)
    val open = { action: String -> activity.startActivity(Intent(action, Uri.parse("package:${activity.packageName}"))) }
    if (!app.spotify.installed()) Text("Install Spotify and sign in first.")

    Section("Permissions")
    Permission("Notification access", access, "Lets rAIdio DJ control Spotify. It does not read your notifications.") {
        activity.startActivity(Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }
    if (!access) {
        Hint("If Android blocks the switch, open App info, tap ⋮, then Allow restricted settings.")
        OutlinedButton({ open(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS) }) { Text("App info") }
    }
    Permission("Appear over other apps", overlay, "Needed to open songs in Spotify and come back here.") { open(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION) }

    Section("Locked phone")
    val connected by app.remote.connected.collectAsStateWithLifecycle()
    var clientId by remember { mutableStateOf(s.spotifyClientId) }
    var showSetup by remember { mutableStateOf(!s.spotifyLinked) }
    // Shows whether the connection still works, and folds the setup away if it does.
    LaunchedEffect(Unit) { if (app.remote.ready()) showSetup = false }
    val login = rememberSpotifyLogin(activity)
    suspend fun connect() = app.remote.connectWithApproval(
        login = login,
        inFrontOfSpotify = app.spotify::withSpotifyOpen, tell = { task.status = it },
    )
    if (showSetup) {
        Hint("Optional. With your own Spotify Client ID and Spotify Premium, songs also change on a locked phone and Spotify stays in the background.")
        Field("Spotify Client ID", clientId) { clientId = it.trim(); s.spotifyClientId = it; s.spotifyLinked = false; app.remote.disconnect(); task.status = "" }
        if (clientId.isNotEmpty()) {
            Hint("Add these to your app at developer.spotify.com under Settings, Edit. Tap one to copy it.")
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            val fingerprint = remember { app.remote.fingerprint() }
            listOfNotNull("Redirect URI" to SpotifyRemote.REDIRECT_URI, "Android package" to activity.packageName, fingerprint?.let { "SHA-1 fingerprint" to it }).forEach { (name, value) ->
                Column(Modifier.fillMaxWidth().clickable(onClickLabel = "Copy") { clipboard.setPrimaryClip(ClipData.newPlainText(name, value)); task.status = "$name copied" }) {
                    Hint(name); Text(value, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                }
            }
        }
    }
    if (clientId.isNotEmpty()) {
        Text(if (connected) "Connected to Spotify" else if (s.spotifyLinked) "Set up. Connects when a show starts." else "Not connected")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!connected) FilledTonalButton({ task.run { connect(); showSetup = false; "" } }, enabled = idle && !task.busy) { Text("Connect Spotify") }
            OutlinedButton({ task.run {
                connect()
                task.status = "Finding two songs…"
                val songs = app.links.resolve(listOf(Song("Africa", "Toto"), Song("Take On Me", "a-ha")))
                if (songs.size < 2) "Could not find the test songs. Try again later."
                else app.spotify.testQueue(songs[0], songs[1]) { task.status = it }
            } }, enabled = idle && !task.busy) { Text("Test queue") }
            if (!showSetup) TextButton({ showSetup = true }) { Text("Edit") }
        }
    }

    Section("Test")
    FilledTonalButton({ task.run("Asking Spotify for a song…") {
        val song = app.links.resolve(listOf(Song("Africa", "Toto"))).first()
        if (app.spotify.play(song) != null) "Spotify control works" else "Spotify did not play the song. See ${Page.USAGE.title}."
    } }, enabled = idle && !task.busy) { Text("Test Spotify") }
    Status(task, idle)
}

@Composable
fun AccountSettings(app: App) {
    val s = app.settings
    Hint("OpenRouter runs the AI that picks the songs and speaks. Create a key at openrouter.ai/keys, and give it a spending limit.")
    Field("API key", s.apiKey, secret = true) { s.apiKey = it }
    Field("Text model", s.chatModel) { s.chatModel = it }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TasteSettings(app: App, onOpen: (Page) -> Unit) {
    var taste by remember { mutableStateOf(app.settings.taste) }
    fun set(t: Taste) { taste = t; app.settings.taste = t }
    Hint("Counts for every show and station from the next time songs are picked. If you ask for an avoided genre, you still get it.")

    var avoiding by remember { mutableStateOf(true) }
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        SegmentedButton(avoiding, { avoiding = true }, SegmentedButtonDefaults.itemShape(0, 2), icon = {}) { Text("Avoid (${taste.avoid.size})") }
        SegmentedButton(!avoiding, { avoiding = false }, SegmentedButtonDefaults.itemShape(1, 2), icon = {}) { Text("Play more (${taste.like.size})") }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Genre.entries.forEach { g ->
            FilterChip(g in if (avoiding) taste.avoid else taste.like, { set(if (avoiding) taste.toggleAvoid(g) else taste.toggleLike(g)) }, { Text(g.label) })
        }
    }
    Section("In your own words")
    OutlinedTextField(taste.note, { set(taste.copy(note = it)) }, Modifier.fillMaxWidth(), placeholder = { Text("No remixes, nothing by Nickelback, more female singers") }, minLines = 2, maxLines = 5)
    val listening by app.listening.collectAsStateWithLifecycle()
    Entry(Page.LISTENING, listening?.let { "${it.liked.size} liked songs on this phone" } ?: "Pull your liked songs and history", false, onOpen)
}

@Composable
fun ListeningSettings(app: App, activity: ComponentActivity, onOpen: (Page) -> Unit) {
    val s = app.settings
    val task = rememberTask()
    val login = rememberSpotifyLogin(activity)
    val saved by app.listening.collectAsStateWithLifecycle()
    Hint("Reads your liked songs and listening history from Spotify into a small file on this phone. The list is never given to the AI.")
    if (s.spotifyClientId.isEmpty()) {
        Text("This needs your Spotify Client ID.")
        FilledTonalButton({ onOpen(Page.SPOTIFY) }) { Text("Set it up") }
    } else {
        var span by remember { mutableStateOf(s.span) }
        Text("Most played songs of the last")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Span.entries.forEach { o -> FilterChip(span == o, { span = o; s.span = o }, { Text(o.label) }, enabled = !task.busy) }
        }
        Button({ task.run("Asking Spotify…") {
            val answer = login(AuthorizationRequest.Builder(s.spotifyClientId, AuthorizationResponse.Type.TOKEN, SpotifyRemote.REDIRECT_URI).setScopes(SpotifyLibrary.SCOPES).build())
            val token = answer.accessToken ?: throw IOException(answer.error?.let { "Spotify refused: $it" } ?: "The Spotify login was closed before it was finished.")
            app.pullListening(token, span) { task.status = it }
        } }, enabled = !task.busy) { Text(if (saved == null) "Pull from Spotify" else "Refresh") }
        if (task.busy) Hint("Stay on this page until it is done.")
        Status(task)
    }
    saved?.let { l ->
        Section("On this phone")
        Text("${l.liked.size} liked songs\n${l.top.size} most played songs of the last ${l.span.label}\n${l.recent.size} recent plays")
        Hint("Updated ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(l.at))}. Spotify only gives the last 50 plays at a time, so that list grows with each refresh.")
        if (l.artists.isNotEmpty()) Text("Your top artists: " + l.artists.take(10).joinToString { it.first })
        Toggle("Prefer artists I know", s.preferKnown) { s.preferKnown = it }
        Hint("The AI suggests more songs than needed. From those, the app more often takes the ones by your artists.")
        OutlinedButton({ app.deleteListening(); task.status = "Deleted from this phone" }, enabled = !task.busy) { Text("Delete list") }
    }
}

@Composable
fun VoiceSettings(app: App) {
    val s = app.settings
    val task = rememberTask()
    val idle = isIdle(app)
    var models by remember { mutableStateOf(emptyList<SpeechModel>()) }
    var speechModel by remember { mutableStateOf(s.speechModel) }
    var voice by remember { mutableStateOf(s.voice) }
    var language by remember { mutableStateOf(s.language) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Language.entries.forEach { l -> FilterChip(language == l, { language = l; s.language = l }, { Text(l.label) }) }
    }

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
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ task.run("Making a sample…") {
            val sample = if (language == Language.GERMAN) "Schön, dass du da bist. Du hörst dein eigenes Radio, und die Nacht ist noch jung."
            else "Good to have you here. This is your very own radio station, and the night is still young."
            val v = app.djVoice; v.speak(v.prepare(sample))
            "Voice works"
        } }, enabled = idle && !task.busy) { Text("Test voice") }
        OutlinedButton({ task.run("Loading voices…") {
            models = app.speechModels()
            "${models.size} voice models found, cheapest first"
        } }, enabled = !task.busy) { Text("More voices") }
    }
    Status(task, idle)
    if (models.isNotEmpty()) {
        Choice("Voice model", speechModel, models.map { it.id }, { id -> models.first { it.id == id }.usdPerHour?.let { "$id · ~\$${"%.2f".format(it)}/h" } ?: id }) { id ->
            use(id, models.first { it.id == id }.voices.firstOrNull().orEmpty())
        }
        Choice("Voice", voice, models.firstOrNull { it.id == speechModel }?.voices.orEmpty()) { voice = it; s.voice = it }
    } else if (speechModel != Settings.PHONE) Text("$speechModel · $voice", color = MaterialTheme.colorScheme.onSurfaceVariant)

    Section("Volume")
    var gain by remember { mutableFloatStateOf(s.djGain.toFloat()) }
    Text("DJ volume over the music: ${gain.roundToInt().let { if (it > 0) "+$it" else "$it" }} dB")
    Slider(gain, { gain = it; s.djGain = it.roundToInt() }, valueRange = -6f..12f, steps = 17)
    Hint("Android lowers the music while the DJ talks. This sets how far the DJ stands out from it. To try it, play a song in Spotify and tap Test voice.")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DjSettings(app: App) {
    val s = app.settings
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
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LookSettings(app: App, onTheme: (AppTheme) -> Unit) {
    val s = app.settings
    var theme by remember { mutableStateOf(s.theme) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AppTheme.entries.filter { it.available }.forEach { t -> FilterChip(theme == t, { theme = t; s.theme = t; onTheme(t) }, { Text(t.label) }) }
    }
    Toggle("Show the current song", s.showSong) { s.showSong = it }
    Toggle("Show upcoming songs", s.showQueue) { s.showQueue = it }
}

@Composable
fun UsageSettings(app: App, activity: ComponentActivity) {
    val usage by app.usage.collectAsStateWithLifecycle()
    val log by app.log.collectAsStateWithLifecycle()
    val task = rememberTask()
    Section("Since the app started")
    Text("${usage.inputTokens} tokens in, ${usage.outputTokens} out (\$${"%.3f".format(usage.textCostUsd)})\n${usage.speechCharacters} spoken characters")
    OutlinedButton({ task.run { app.router.spentToday()?.let { "Spent today with this key: \$${"%.3f".format(it)}" } ?: "OpenRouter did not report the spending" } }, enabled = !task.busy) { Text("Check today's spending") }
    Status(task)

    Section("Log")
    OutlinedButton({
        activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("log", log.joinToString("\n")))
    }) { Text("Copy log") }
    Text(log.takeLast(15).joinToString("\n").ifEmpty { "Nothing yet" }, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
}

@Composable
private fun Permission(name: String, on: Boolean, why: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(name); if (!on) Hint(why) }
        Text(if (on) "On" else "Turn on", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun Status(task: Task, idle: Boolean = true) {
    if (task.status.isNotEmpty()) Text(task.status, color = MaterialTheme.colorScheme.primary)
    else if (!idle) Hint("Stop the show to use the tests.")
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

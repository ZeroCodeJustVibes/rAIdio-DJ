package dj.raidio.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dj.raidio.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private class Preset(val name: String, val note: String, val model: String, val voice: String, val german: Boolean = true)

// Rough prices for an hour of "Classic radio", December 2026.
private val Presets = listOf(
    Preset("Phone voice", "Free and offline. Plainer reading.", Settings.PHONE, ""),
    Preset("Kokoro", "About \$0.01 an hour. Natural, English only.", "hexgrad/kokoro-82m", "am_michael", german = false),
    Preset("Gemini Flash Lite", "About \$0.05 an hour. Expressive radio style.", "google/gemini-3.8-flash-lite-tts", "Algieba"),
    Preset("ElevenLabs v4", "About \$0.40 an hour.", "elevenlabs/eleven-v4", "george"),
)

private val Amber = Color(0xFFFFB454)
private val colors = darkColorScheme(
    primary = Amber, onPrimary = Color(0xFF2A1800), background = Color(0xFF17120E), surface = Color(0xFF17120E),
    surfaceVariant = Color(0xFF2B211A), onBackground = Color(0xFFF4E9DD), onSurface = Color(0xFFF4E9DD),
    onSurfaceVariant = Color(0xFFCDBBA9), secondaryContainer = Color(0xFF4A3420), onSecondaryContainer = Color(0xFFFFDDB3),
    surfaceContainerHighest = Color(0xFF2B211A), surfaceContainer = Color(0xFF2B211A),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as App
        setContent { MaterialTheme(colors) { Surface(Modifier.fillMaxSize()) { Root(app, this) } } }
    }
}

@Composable
private fun Root(app: App, activity: ComponentActivity) {
    var access by remember { mutableStateOf(app.spotify.hasAccess()) }
    var hasKey by remember { mutableStateOf(app.settings.apiKey.isNotBlank()) }
    var overlay by remember { mutableStateOf(app.spotify.canOpenSongs()) }
    LifecycleResumeEffect(Unit) {
        access = app.spotify.hasAccess(); overlay = app.spotify.canOpenSongs(); app.inFront = true
        onPauseOrDispose { app.inFront = false }
    }
    // Spotify cannot start a song on a locked phone, so the screen stays on during a show.
    val phase = app.engine.state.collectAsStateWithLifecycle().value.phase
    val live = phase == Phase.PLANNING || phase == Phase.ON_AIR
    DisposableEffect(live) {
        if (live) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    var settings by remember { mutableStateOf(!access || !hasKey || !app.spotify.canOpenSongs()) }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text(if (settings) "Settings" else "rAIdio DJ", fontSize = 28.sp, fontWeight = FontWeight.Bold)
            TextButton({ settings = !settings; hasKey = app.settings.apiKey.isNotBlank() }) { Text(if (settings) "Done" else "Settings") }
        }
        if (settings) {
            BackHandler { settings = false; hasKey = app.settings.apiKey.isNotBlank() }
            SettingsScreen(app, activity, access, overlay)
        } else ShowScreen(app, activity, access && overlay && hasKey)
    }
}

@Composable
private fun ShowScreen(app: App, activity: ComponentActivity, ready: Boolean) {
    val state by app.engine.state.collectAsStateWithLifecycle()
    var mood by remember { mutableStateOf(app.settings.mood) }
    var talk by remember { mutableFloatStateOf(app.settings.talkLevel.toFloat()) }
    val running = state.phase == Phase.PLANNING || state.phase == Phase.ON_AIR || state.phase == Phase.PAUSED
    fun start() {
        app.settings.mood = mood
        activity.startForegroundService(ShowService.intent(activity, ShowService.START).putExtra(ShowService.MOOD, mood))
    }
    // The show starts whatever the answer is; without it only the notification is missing.
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { start() }

    OutlinedTextField(mood, { mood = it }, Modifier.fillMaxWidth(), label = { Text("What are you in the mood for?") },
        placeholder = { Text("90s road trip, or songs like Africa by Toto") }, minLines = 2)
    Button(
        onClick = {
            if (state.phase == Phase.ON_AIR || state.phase == Phase.PAUSED) { app.settings.mood = mood; app.engine.changeMood(mood) }
            else if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS) else start()
        },
        enabled = ready && mood.isNotBlank() && state.phase != Phase.PLANNING, modifier = Modifier.fillMaxWidth(),
    ) { Text(if (running) "Change the mood" else "Go on air") }
    if (!ready) Text("Finish the setup in Settings first.", color = MaterialTheme.colorScheme.onSurfaceVariant)

    Column {
        Text("DJ talk: ${TalkPolicy.labels[talk.toInt()]}")
        Slider(talk, { talk = it; app.settings.talkLevel = it.toInt() }, valueRange = 0f..4f, steps = 3)
    }
    if (state.message.isNotEmpty()) Text(state.message, color = Amber)

    if (running) {
        state.current?.let { song ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(when { state.phase == Phase.PAUSED -> "PAUSED"; state.speaking -> "DJ IS TALKING"; else -> "ON AIR" },
                        color = Amber, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Text(song.title, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(song.artist)
                    if (state.djText.isNotEmpty()) Text("“${state.djText}”", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.phase != Phase.PLANNING) {
                FilledTonalButton({ app.engine.togglePause() }) { Text(if (state.phase == Phase.PAUSED) "Resume" else "Pause") }
                FilledTonalButton({ app.engine.skip() }) { Text("Skip") }
            }
            OutlinedButton({ activity.startService(ShowService.intent(activity, ShowService.STOP)) }) { Text("Stop") }
        }
        if (state.queue.isNotEmpty()) {
            val check by app.spotifyCheck.collectAsStateWithLifecycle()
            Text("Coming up", fontWeight = FontWeight.Bold)
            check?.let { c ->
                Text("Checked: ${c.proposed - c.missing.size} of ${c.proposed} suggested songs are on Spotify." +
                    if (c.missing.isEmpty()) "" else " Left out: " + c.missing.joinToString { "${it.title} (${it.artist})" },
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            state.queue.forEach { Text("${it.title} – ${it.artist}", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun SettingsScreen(app: App, activity: ComponentActivity, access: Boolean, overlay: Boolean) {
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

    Section("4. Test")
    val idle = state.phase == Phase.IDLE || state.phase == Phase.STOPPED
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
    if (status.isNotEmpty()) Text(status, color = Amber)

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
private fun Section(title: String) = Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Amber)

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

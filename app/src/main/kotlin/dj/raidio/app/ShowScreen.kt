package dj.raidio.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dj.raidio.core.*
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class ShowActions(
    val request: (String, Set<Genre>) -> Unit = { _, _ -> },
    val togglePause: () -> Unit = {},
    val skip: () -> Unit = {},
    val stop: () -> Unit = {},
    val save: (String) -> Unit = {},
)

val Phase.running get() = this == Phase.PLANNING || this == Phase.ON_AIR || this == Phase.PAUSED

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShowScreen(
    state: ShowState, ready: Boolean, initialMood: String, initialGenres: Set<Genre>, language: Language, station: Station?, check: SpotifyCheck?,
    showSong: Boolean, showQueue: Boolean, actions: ShowActions,
) {
    var mood by remember(initialMood) { mutableStateOf(initialMood) }
    var genres by remember(initialGenres) { mutableStateOf(initialGenres) }
    var choosing by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val canSend = ready && state.phase != Phase.PLANNING
    val asked = mood.isNotBlank() || genres.isNotEmpty()
    fun send() { if (canSend && asked) { focus.clearFocus(); choosing = false; actions.request(mood.trim(), genres) } }
    val listen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { mood = it; send() }
    }

    OutlinedTextField(mood, { mood = it }, Modifier.fillMaxWidth(), label = { Text("What are you in the mood for?") },
        placeholder = { Text("90s road trip, or songs like Africa") }, maxLines = 4, shape = MaterialTheme.shapes.extraLarge,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { send() }),
        trailingIcon = {
            Row {
                IconButton({
                    try {
                        problem = ""
                        listen.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (language == Language.GERMAN) "de-DE" else "en-US"))
                    } catch (e: ActivityNotFoundException) {
                        problem = "This phone has no speech input"
                    }
                }) { Icon(painterResource(R.drawable.ic_voice), "Speak your request") }
                IconButton(::send, enabled = canSend && asked) { Icon(painterResource(R.drawable.ic_send), "Send") }
            }
        })

    // Chosen genres stay visible; the full list only opens on demand.
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AssistChip({ focus.clearFocus(); choosing = !choosing }, { Text(if (choosing) "Close genres" else if (genres.isEmpty()) "Add genres" else "Genres") })
        (if (choosing) Genre.entries else genres.sorted()).forEach { g ->
            FilterChip(g in genres, { genres = if (g in genres) genres - g else genres + g }, { Text(g.label) })
        }
    }

    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
        Orb(state.phase, state.speaking, enabled = state.phase != Phase.PLANNING && (state.phase.running || canSend && asked)) {
            if (state.phase.running) actions.togglePause() else send()
        }
        val note = problem.ifEmpty { state.message.ifEmpty { if (ready) "" else "Finish the setup in Settings first." } }
        if (note.isNotEmpty()) Text(note, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (station != null && state.phase.running) Text("Station: ${station.name}", color = MaterialTheme.colorScheme.primary)
        state.current?.takeIf { showSong && state.phase.running }?.let {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(it.title, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                Text(it.artist, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (state.phase.running) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            FilledTonalIconButton(actions.stop) { Icon(painterResource(R.drawable.ic_stop), "Stop the show") }
            if (state.phase != Phase.PLANNING) {
                FilledTonalIconButton(actions.skip) { Icon(painterResource(R.drawable.ic_next), "Next song") }
                if (station == null) FilledTonalIconButton({ naming = true }) { Icon(painterResource(R.drawable.ic_star), "Save as station") }
            }
        }
    }

    if (naming && state.phase.running) Card(Modifier.fillMaxWidth()) {
        var name by remember { mutableStateOf(initialMood.ifBlank { initialGenres.sorted().joinToString { it.label } }.take(40)) }
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Station name") }, singleLine = true)
            Text("Keeps the request, the DJ's voice, language and topics, and the songs played.", fontSize = 13.sp)
            Row(Modifier.align(Alignment.End)) {
                TextButton({ naming = false }) { Text("Cancel") }
                TextButton({ focus.clearFocus(); actions.save(name); naming = false }, enabled = name.isNotBlank()) { Text("Save") }
            }
        }
    }

    if (showQueue && state.phase.running && state.queue.isNotEmpty()) Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
        Text("Coming up", fontWeight = FontWeight.Bold)
        state.queue.forEach { Text("${it.title} – ${it.artist}", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        check?.let { c ->
            Text("${c.proposed - c.missing.size} of ${c.proposed} suggested songs are on Spotify." +
                if (c.missing.isEmpty()) "" else " Left out: " + c.missing.joinToString { "${it.title} (${it.artist})" },
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The DJ: still when off, breathing while music plays, and lively while talking. */
@Composable
private fun Orb(phase: Phase, speaking: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val label = when {
        phase == Phase.PLANNING -> "Getting ready"; phase == Phase.PAUSED -> "Paused"; speaking -> "DJ is talking"
        phase == Phase.ON_AIR -> "On air"; else -> "Go on air"
    }
    val moving = phase == Phase.PLANNING || phase == Phase.ON_AIR
    val clock = rememberInfiniteTransition(label = "orb")
    val turn by clock.animateFloat(0f, 2 * PI.toFloat(), infiniteRepeatable(tween(6_000, easing = LinearEasing)), label = "turn")
    val beat by clock.animateFloat(0f, 1f, infiniteRepeatable(tween(if (speaking) 450 else 1_600), RepeatMode.Reverse), label = "beat")
    val energy by animateFloatAsState(when { speaking -> 1f; moving -> 0.35f; else -> 0f }, tween(500), label = "energy")
    val color = MaterialTheme.colorScheme.primary
    val inner = MaterialTheme.colorScheme.secondaryContainer
    Box(Modifier.size(260.dp).clip(CircleShape).clickable(enabled, onClickLabel = if (phase == Phase.ON_AIR) "Pause" else "Play", role = Role.Button, onClick = onClick), Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val base = size.minDimension * 0.33f
            drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.12f + 0.28f * energy), color.copy(alpha = 0f)), center, size.minDimension / 2))
            repeat(3) { ring ->
                val wave = Path()
                for (step in 0..72) {
                    val angle = step / 72f * 2 * PI.toFloat()
                    val ripple = sin(angle * (3 + ring) + turn * (if (ring % 2 == 0) 2 else -2)) * base * 0.09f * energy
                    val radius = base * (1f + 0.07f * ring + 0.08f * beat * energy) + ripple
                    val x = center.x + cos(angle) * radius
                    val y = center.y + sin(angle) * radius
                    if (step == 0) wave.moveTo(x, y) else wave.lineTo(x, y)
                }
                wave.close()
                if (ring == 0) drawPath(wave, Brush.radialGradient(listOf(inner, color.copy(alpha = 0.55f)), center, base * 1.2f))
                drawPath(wave, color.copy(alpha = 0.9f - 0.28f * ring), style = Stroke(2.dp.toPx()))
            }
        }
        Text(label, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

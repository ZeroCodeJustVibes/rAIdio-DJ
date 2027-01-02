package dj.raidio.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dj.raidio.core.*
import java.text.DateFormat
import java.util.Date

@Composable
fun StationsScreen(library: Library, ready: Boolean, onPlay: (Station) -> Unit, onDelete: (Station) -> Unit, onClearRecent: () -> Unit) {
    var deleting by remember { mutableStateOf<Station?>(null) }
    if (library.stations.isEmpty()) Text("No saved stations yet. Tap the star while a show is running to keep it here.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    library.stations.forEach { s ->
        key(s.id) {
            var open by remember { mutableStateOf(false) }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(s.name, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    requestOf(s.mood, emptySet()).takeIf { it.isNotEmpty() && it != s.name }?.let { Text(it) }
                    if (s.genres.isNotEmpty()) Text(s.genres.sorted().joinToString { it.label })
                    Text("${s.language.label} · ${TalkPolicy.labels[s.talkLevel.coerceIn(0, 4)]} · ${s.played.size} songs played", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button({ onPlay(s) }, enabled = ready) { Text("Play") }
                        if (s.played.isNotEmpty()) TextButton({ open = !open }) { Text(if (open) "Hide history" else "History") }
                        TextButton({ deleting = s }) { Text("Delete") }
                    }
                    if (open) Songs(s.played)
                }
            }
        }
    }
    if (library.recent.isNotEmpty()) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text("Recently played", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            TextButton(onClearRecent) { Text("Clear") }
        }
        Songs(library.recent)
    }
    deleting?.let { s ->
        AlertDialog({ deleting = null }, title = { Text("Delete ${s.name}?") }, text = { Text("Its history is deleted too.") },
            confirmButton = { TextButton({ onDelete(s); deleting = null }) { Text("Delete") } },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } })
    }
}

@Composable
private fun Songs(played: List<Played>) = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    played.asReversed().take(50).forEach {
        Column {
            Text("${it.title} – ${it.artist}")
            Text(format.format(Date(it.at)), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

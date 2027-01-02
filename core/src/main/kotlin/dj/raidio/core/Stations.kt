package dj.raidio.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.UUID

@Serializable
data class Played(val title: String, val artist: String, val at: Long)

/** A saved DJ: the request, how the DJ sounds, and what the station has played so far. */
@Serializable
data class Station(
    val name: String,
    val mood: String,
    val talkLevel: Int,
    val language: Language,
    val speechModel: String,
    val voice: String,
    val topics: Set<Topic> = emptySet(),
    val played: List<Played> = emptyList(),
    val genres: Set<Genre> = emptySet(),
    val id: String = UUID.randomUUID().toString(),
)

@Serializable
data class Library(val stations: List<Station> = emptyList(), val recent: List<Played> = emptyList())

/** Keeps stations and history in one small file. */
class StationStore(private val file: File, private val now: () -> Long = System::currentTimeMillis, private val log: (String) -> Unit = {}) {
    private val _library = MutableStateFlow(load())
    val library = _library.asStateFlow()

    fun station(id: String?) = _library.value.stations.firstOrNull { it.id == id }

    fun save(station: Station) = change { l ->
        l.copy(stations = if (l.stations.any { it.id == station.id }) l.stations.map { if (it.id == station.id) station else it } else l.stations + station)
    }

    fun delete(id: String) = change { l -> l.copy(stations = l.stations.filter { it.id != id }) }

    fun clearRecent() = change { it.copy(recent = emptyList()) }

    /** Notes a song as played, in the general history and for the station that is on. */
    fun record(song: Song, stationId: String?) {
        val p = Played(song.title, song.artist, now())
        change { l ->
            Library(l.stations.map { if (it.id == stationId) it.copy(played = (it.played + p).takeLast(MAX)) else it }, (l.recent + p).takeLast(MAX))
        }
    }

    @Synchronized private fun change(edit: (Library) -> Library) {
        _library.value = edit(_library.value)
        try {
            // Written beside the old file first, so a crash cannot leave half a file.
            val next = File(file.path + ".new").apply { writeText(json.encodeToString(_library.value)) }
            if (!next.renameTo(file)) throw java.io.IOException("rename failed")
        } catch (e: java.io.IOException) {
            log("Could not save stations: ${e.message}")
        }
    }

    private fun load(): Library = if (!file.exists()) Library() else try {
        json.decodeFromString<Library>(file.readText())
    } catch (e: Exception) {
        file.renameTo(File(file.path + ".broken"))
        log("Stations could not be read; the old file was kept as ${file.name}.broken")
        Library()
    }

    companion object {
        const val MAX = 300
        /** How many earlier songs a station does not repeat. Older ones may come back. */
        const val NO_REPEAT = 100
    }
}

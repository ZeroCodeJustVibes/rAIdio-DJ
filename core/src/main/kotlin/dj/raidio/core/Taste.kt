package dj.raidio.core

enum class Genre(val label: String) {
    POP("Pop"), ROCK("Rock"), INDIE("Indie"), ALTERNATIVE("Alternative"), PUNK("Punk"), METAL("Metal"), HIP_HOP("Hip-hop and rap"),
    RNB("R&B"), SOUL("Soul and funk"), DISCO("Disco"), HOUSE("House"), TECHNO("Techno"), EDM("EDM"), DRUM_AND_BASS("Drum and bass"),
    AMBIENT("Ambient and chill"), JAZZ("Jazz"), BLUES("Blues"), COUNTRY("Country"), FOLK("Folk and singer-songwriter"), REGGAE("Reggae"),
    LATIN("Latin"), AFROBEATS("Afrobeats"), K_POP("K-pop"), CLASSICAL("Classical"), SCHLAGER("Schlager"), CHRISTMAS("Christmas songs"),
}

/** A request as the music director reads it: free words, chosen genres, or both. */
fun requestOf(words: String, genres: Set<Genre>): String {
    val list = genres.sorted().joinToString { it.label }
    return if (genres.isEmpty()) words.trim() else if (words.isBlank()) "Genres: $list" else "${words.trim()} (only these genres: $list)"
}

/** What the listener likes in general, set by hand. A genre is either liked or avoided, never both. */
data class Taste(val like: Set<Genre> = emptySet(), val avoid: Set<Genre> = emptySet(), val note: String = "") {
    fun toggleLike(g: Genre) = copy(like = if (g in like) like - g else like + g, avoid = avoid - g)
    fun toggleAvoid(g: Genre) = copy(avoid = if (g in avoid) avoid - g else avoid + g, like = like - g)
    val isEmpty get() = like.isEmpty() && avoid.isEmpty() && note.isBlank()
}

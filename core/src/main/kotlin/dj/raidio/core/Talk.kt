package dj.raidio.core

/** What the talk slider means. */
object TalkPolicy {
    val labels = listOf("Music only", "Quiet", "Relaxed", "Classic radio", "Chatterbox")
    private val every = listOf(0, 3, 2, 1, 1)
    private val seconds = listOf(0, 8, 12, 15, 30)

    fun shouldTalk(level: Int, songIndex: Int): Boolean {
        val n = every[level.coerceIn(0, 4)]
        return n > 0 && songIndex % n == 0
    }

    /** Below chatterbox level, a usable intro sets the length so the DJ can finish before the singing. */
    fun targetSeconds(level: Int, introMs: Long?): Int {
        val wanted = seconds[level.coerceIn(0, 4)]
        val intro = ((introMs ?: 0) / 1000).toInt()
        return if (level < 4 && intro >= 6) minOf(wanted, intro - 1) else wanted
    }
}

object BreakTiming {
    const val UNKNOWN_INTRO_MS = 5_000L
    const val GAP_BEFORE_VOCALS_MS = 700L

    /** How long the DJ talks before the new song has to start. 0 means the talk fits inside the intro. */
    fun leadMs(speechMs: Long, introMs: Long?): Long =
        (speechMs + GAP_BEFORE_VOCALS_MS - (introMs ?: UNKNOWN_INTRO_MS)).coerceAtLeast(0)

    /** With the song already at [positionMs], how long to wait so the talk ends just before the vocals. */
    fun waitMs(speechMs: Long, introMs: Long?, positionMs: Long): Long {
        val slack = (introMs ?: UNKNOWN_INTRO_MS) - GAP_BEFORE_VOCALS_MS - speechMs - positionMs
        // On a very long intro, don't leave the listener waiting for the DJ.
        return slack.coerceIn(0, 8_000)
    }
}

object Lrc {
    private val stamp = Regex("""\[(\d+):(\d{1,2})(?:[.:](\d{1,3}))?]""")

    /** Time of the first line that has words in it. */
    fun firstVocalMs(lrc: String): Long? = lrc.lineSequence().mapNotNull { line ->
        val m = stamp.find(line) ?: return@mapNotNull null
        if (line.replace(stamp, "").none { it.isLetterOrDigit() }) return@mapNotNull null
        val fraction = m.groupValues[3].padEnd(3, '0').toLong()
        m.groupValues[1].toLong() * 60_000 + m.groupValues[2].toLong() * 1000 + fraction
    }.minOrNull()
}

object TrackMatch {
    private val marks = Regex("""\p{M}+""")
    private val brackets = Regex("""\(.*?\)|\[.*?]""")
    private val suffix = Regex("""\s+-\s+.*$""")
    private val other = Regex("""[^\p{L}\p{N}]+""")

    private fun words(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(marks, "").replace("&", " and ").replace("'", "").replace("’", "")
        .replace(other, " ").trim()

    private fun core(title: String): String {
        val short = words(title.replace(brackets, " ").replace(suffix, ""))
        return short.ifEmpty { words(title) }
    }

    fun matches(wanted: Song, title: String, artist: String): Boolean =
        core(wanted.title) == core(title) && artistMatches(wanted.artist, artist)

    private fun artistMatches(a: String, b: String): Boolean {
        val noise = setOf("the", "and", "feat", "ft", "featuring", "")
        val x = words(a).split(" ").toSet() - noise
        val y = words(b).split(" ").toSet() - noise
        if (x.isEmpty() || y.isEmpty()) return words(a) == words(b)
        return x.containsAll(y) || y.containsAll(x)
    }
}

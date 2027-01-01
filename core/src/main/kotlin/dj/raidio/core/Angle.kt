package dj.raidio.core

import kotlin.random.Random

/**
 * Ways to approach a break. The model only gets what its angle needs: if it saw the request and the last song
 * every time, it would mention them every time.
 */
enum class Angle(val brief: String, val weight: Int = 2, val needsFacts: Boolean = false, val previous: Boolean = false, val mood: Boolean = false) {
    FACT("Build it around the most surprising detail in the source text, and start right with that detail.", 6, needsFacts = true),
    STORY("Tell one thing from the source text as a tiny story with a small punchline.", 4, needsFacts = true),
    SCENE("Paint a tiny everyday scene, a place or a moment, that the song slips into."),
    QUESTION("Start with a short, unusual question to the listener, and let the song be the answer."),
    FEELING("Describe what this song does to you in one vivid, concrete image."),
    PLAYFUL("Be playful: a dry remark or a cheerful exaggeration about the song title or the artist's name."),
    BRIEF("Be very brief and confident: one or two short sentences, much shorter than the given length."),
    NAME_FIRST("Name the artist and the song right at the start, then say why now is the moment for it."),
    TEASE("Keep the listener guessing, and reveal the song only with your last words."),
    LINK("Link from the song that just played to this one through a contrast or something they share. Do not start with the old song.", 2, previous = true),
    REQUEST("Nod to what the listener asked for, in fresh words instead of quoting it.", 1, mood = true);

    companion object {
        const val REST = 4

        /** Picks an angle that was not used in the last few breaks. */
        fun pick(recent: List<Angle>, hasFacts: Boolean, hasPrevious: Boolean, random: Random = Random): Angle {
            val possible = entries.filter { it !in recent.takeLast(REST) && (hasFacts || !it.needsFacts) && (hasPrevious || !it.previous) }
            var ticket = random.nextInt(possible.sumOf { it.weight })
            return possible.first { ticket -= it.weight; ticket < 0 }
        }
    }
}

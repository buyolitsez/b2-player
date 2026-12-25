package dev.buyolitsez.b2player

import kotlin.test.Test
import kotlin.test.assertEquals

class SuggestionsTest {
    private val day = 86_400_000L
    private val now = 1000 * day

    private fun album(id: String, artist: String, addedDaysAgo: Int = 500) =
        Album(id, id, id, artist, null, null, (now - addedDaysAgo * day) / 1000, null).also { a ->
            a.tracks = (1..4).map { Track("$id/$it", "$it", artist, a, it, null, 200.0, null, 1, false) }
        }

    /** The guess follows the ratings of what sounds close, not just closeness to something rated high. */
    @Test fun mightLikeGoesByTheRatingsAround() {
        val sounds = mapOf("loved" to (100 to 0), "hated" to (0 to 100), "like loved" to (100 to 20), "like hated" to (20 to 100),
            "same artist" to (100 to 0), "played" to (100 to 1))
        val cat = Catalog(sounds.keys.map { album(it, if (it == "same artist") "LOVED" else it) }.onEach { a ->
            a.tracks = a.tracks.map { it.copy(duration = 400.0) }
        })
        val ids = cat.tracks.joinToString { "\"${it.id}\"" }
        val vectors = cat.tracks.flatMap { t -> sounds.getValue(t.album.id).toList().map { it.toByte() } }.toByteArray()
        val sound = Sound("""{"dim": 2, "ids": [$ids]}""".toByteArray() + '\n'.code.toByte() + vectors)
        val ratings = mapOf("loved" to 9.0, "hated" to 3.0)
        val found = mightLike(cat, listOf(Play("played/1", now)), { ratings[it.id] }, sound, 1)
        assertEquals(listOf("like loved"), found.map { it.id })
    }

    @Test fun whatWasPlayedLatelyIsLeftOut() {
        val cat = Catalog(listOf(
            album("best", "A"), album("best heard", "A"), album("one track heard", "B"),
            album("unheard", "a"), album("unheard, other artist", "C"),
            album("new", "D", 3), album("new heard", "A", 3),
        ))
        val ratings = mapOf("best" to 9.0, "best heard" to 8.0, "one track heard" to 8.0)
        val plays = listOf("best heard/1", "best heard/2", "one track heard/1", "new heard/1").map { Play(it, now - day) } +
            Play("best/1", now - 90 * day)
        val s = suggest(cat, plays, { it.number == 1 }, { ratings[it.id] }, now, 1)
        assertEquals(setOf("best", "one track heard"), s.loved.map { it.id }.toSet())
        assertEquals(listOf("new"), s.fresh.map { it.id })
        assertEquals(listOf("unheard"), s.unheard.map { it.id })
        assertEquals(listOf("unheard, other artist"), s.others.map { it.id })
        // "A" and "a" are one artist, who comes once before the rest of their tracks.
        assertEquals(listOf("a", "c", "d"), s.likes.take(3).map { it.album.artist.lowercase() }.sorted())
        assertEquals(4, s.likes.size)
    }
}

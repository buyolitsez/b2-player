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

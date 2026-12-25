package dev.buyolitsez.b2player

import kotlin.test.Test
import kotlin.test.assertEquals

class SoundTest {
    private val album = Album("a", "a", "Album", "Artist", null, null, 0, null)
    private fun track(path: String, start: Double? = null) = Track(path, path, "Artist", album, null, null, 60.0, start, 0, false)

    /** The file as tools/make_sound.py writes it: names outside ASCII, a newline byte (10) among the vectors, different lengths. */
    @Test fun closestByDirectionNotLength() {
        val head = """{"dim": 2, "ids": ["Кино/1.mp3", "b.flac", "c.flac", "cue.flac#61.5"]}""" + "\n"
        val sound = Sound(head.toByteArray() + byteArrayOf(127, 10, -127, 10, 100, 127, 20, 2))
        val seed = track("Кино/1.mp3")
        val cue = track("cue.flac", 61.5)
        val found = sound.closest(listOf(seed), listOf(track("b.flac"), track("c.flac"), track("unknown.mp3"), seed, cue))
        assertEquals(listOf("cue.flac#61.5", "c.flac", "b.flac"), found.map { it.id })
    }

    /** A varied album that points the same way comes before an even one that is a little off. */
    @Test fun groupsByDirectionNotEvenness() {
        val head = """{"dim": 2, "ids": ["seed", "up", "down", "off"]}""" + "\n"
        val sound = Sound(head.toByteArray() + byteArrayOf(127, 0, 100, 100, 100, -100, 120, 40))
        val even = listOf(track("off"))
        val varied = listOf(track("up"), track("down"))
        val found = sound.closestGroups(listOf(track("seed")), listOf(even, listOf(track("unknown")), varied)) { it }
        assertEquals(listOf(varied, even), found)
    }
}

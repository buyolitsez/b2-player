package dev.buyolitsez.b2player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HandoffTest {
    private val album = Album("al", "dir", "Album", "Artist", null, null, 0, null)
    private val byId = listOf("a", "b", "c").associateWith { Track(it, it, "Artist", album, null, null, 100.0, null, 0, false) }

    private fun playing(positionMs: Long, past: List<String> = emptyList(), queue: List<String> = listOf("a", "b", "c")) =
        Handoff(past, queue, positionMs, playing = true, time = 1_000, device = "mac")

    @Test fun thePositionMovesOnIntoTheNextTracks() {
        assertEquals(0 to 50_000L, playing(40_000).playingAt(byId, now = 11_000))
        // 90 s into "a" 20 s ago: 10 s into "b"
        assertEquals(1 to 10_000L, playing(90_000).playingAt(byId, now = 21_000))
    }

    @Test fun tracksTheCatalogLacksDontCount() {
        assertEquals(1 to 5_000L, playing(0, past = listOf("gone", "c"), queue = listOf("a", "gone", "b")).playingAt(byId, now = 6_000))
        assertNull(playing(0, queue = listOf("gone", "a")).playingAt(byId, now = 6_000))
    }

    @Test fun aComputerSilentWellPastTheTrackHasStopped() {
        assertEquals(1 to 20_000L, playing(0).playingAt(byId, now = 121_000))
        assertNull(playing(0).playingAt(byId, now = 132_000))
        assertNull(playing(0).copy(playing = false).playingAt(byId, now = 2_000))
    }

    @Test fun onlyWhatAComputerWroteAfterThePhoneIsTaken() {
        val pause = playing(0).copy(playing = false)
        assertTrue(playing(0).isNews(written = 500, dismissed = 1_000))
        assertFalse(playing(0).isNews(written = 2_000, dismissed = 0))
        assertFalse(playing(0).copy(device = "phone").isNews(written = 0, dismissed = 0))
        assertTrue(pause.isNews(written = 0, dismissed = 500))
        assertFalse(pause.isNews(written = 0, dismissed = 1_000))   // a pause taken once is not taken again
    }
}

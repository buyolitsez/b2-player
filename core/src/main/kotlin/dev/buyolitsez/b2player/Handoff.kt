package dev.buyolitsez.b2player

/**
 * The shared queue in state/now-playing.json, written by the phone or by cmus on the computer: the tracks played
 * before the current one, the current one and the ones after it, and the position. [queue] starts at the current track.
 * [to]: the device asked to play it now, "phone" from cmus or "mac" / "arch" from the phone; with "action": "pause" in the
 * file, to pause instead, or "queue", to play on what it plays with the queue edited here after it. [from]: the device it played on before, which stops now that this one plays.
 * It is one session, played on whichever device: [session] is when it was started (0 in files of older versions),
 * [name] and [source] say what it was started from, see SavedQueue in the app.
 */
data class Handoff(val past: List<String>, val queue: List<String>, val positionMs: Long, val playing: Boolean, val time: Long, val device: String,
                   val to: String = "", val from: String = "", val session: Long = 0, val name: String = "", val source: String = "",
                   val shuffle: Boolean = false) {
    val trackId get() = queue.first()

    /**
     * A track still playing on the other device has moved on since it was written. Past its end, the
     * other device stopped without saying so (cmus quit while playing): the written position is the better guess.
     */
    fun positionNow(durationMs: Long, now: Long = System.currentTimeMillis()): Long {
        val moved = positionMs + (now - time).coerceAtLeast(0)
        return if (playing && moved < durationMs) moved else positionMs
    }

    /**
     * Whether the phone takes it over: a computer wrote it after the phone last wrote ([written]), and it plays
     * or is a pause not taken yet ([dismissed] is the time of the last one taken).
     */
    fun isNews(written: Long, dismissed: Long) = device != "phone" && time > written && (playing || time > dismissed)

    /**
     * Where the other device is now, going by the lengths of the tracks: the index in [past] + [queue] without the
     * tracks [byId] doesn't have, and the position there. Null when it doesn't play, and well past the end of the
     * written track with nothing written since: it stopped without saying so (cmus quit while playing).
     */
    fun playingAt(byId: Map<String, Track>, now: Long = System.currentTimeMillis()): Pair<Int, Long>? {
        if (!playing) return null
        val tracks = queue.mapNotNull { byId[it] }
        if (tracks.firstOrNull()?.id != trackId) return null
        var pos = positionMs + (now - time).coerceAtLeast(0)
        if (pos > tracks[0].duration * 1000 + 30_000) return null
        var i = past.count { it in byId }
        for (t in tracks) {
            val d = (t.duration * 1000).toLong()
            if (pos < d) return i to pos
            pos -= d
            i++
        }
        return null
    }
}

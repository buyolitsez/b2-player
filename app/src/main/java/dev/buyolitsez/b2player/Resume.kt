package dev.buyolitsez.b2player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Player
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * The shared queue, written by the phone or by cmus on the computer: the tracks played before the current one,
 * the current one and the ones after it, and the position. "queue" starts at the current track, as before "past" was added.
 */
/**
 * [to]: the device asked to play it now, "phone" from cmus or "mac" / "arch" from here; with "action": "pause" in the
 * file, to pause instead. [from]: the device it played on before, which stops now that this one plays.
 */
data class Handoff(val past: List<String>, val queue: List<String>, val positionMs: Long, val playing: Boolean, val time: Long, val device: String,
                   val to: String = "", val from: String = "") {
    val trackId get() = queue.first()

    /**
     * A track still playing on the other device has moved on since it was written. Past its end, the
     * other device stopped without saying so (cmus quit while playing): the written position is the better guess.
     */
    fun positionNow(durationMs: Long): Long {
        val moved = positionMs + (System.currentTimeMillis() - time).coerceAtLeast(0)
        return if (playing && moved < durationMs) moved else positionMs
    }
}

/**
 * One queue across devices: whoever plays writes state/now-playing.json, and the app, while it does not play,
 * takes over what cmus played after this phone did, paused at the same track and position.
 */
class Handoffs(context: Context) {
    private val prefs = context.getSharedPreferences("handoff", Context.MODE_PRIVATE)
    private val writer = Executors.newSingleThreadExecutor()   // uploads land in the order they were made

    /** When the queue was last sent to a computer or taken from one, so the phone looks for the other side's answer soon. */
    @Volatile var sentAt = 0L

    /** The computer the last play here took over from: it stops once it sees that play. */
    @Volatile var stopping: String? = null

    /** Set before a play: the computer this play takes over from, which stops once it sees it. */
    @Volatile var from: String? = null

    /** Set before a pause for a computer that plays on now: that pause is not written over its play. */
    @Volatile var quiet = false

    /**
     * On play, pause and track change, and [to] a computer that is to play on from here while the phone still plays.
     * Only the newest version of the file is kept in the bucket.
     */
    fun write(b2: B2, past: List<String>, queue: List<String>, positionMs: Long, playing: Boolean, to: String? = null, action: String? = null) {
        if (!playing && quiet) { quiet = false; return }
        val now = System.currentTimeMillis()
        // A pause is written only while the phone wrote last: after a computer wrote, that one is the device in use,
        // and the phone's old queue would show as the last one played there (a pause in the background, by a call or so).
        val pause = !playing && to == null
        if (!pause) prefs.edit().putLong("written", now).apply()
        val from = from.takeIf { playing }
        if (playing) this.from = null
        if (to != null || from != null) {
            sentAt = now
            stopping = from
            AppLog.d("handoff", "Wrote ${queue.first()} at $positionMs, playing $playing, to $to, from $from${action?.let { ", $it" }.orEmpty()}")
        }
        val json = JSONObject().put("version", 1).put("track", queue.first()).put("past", JSONArray(past)).put("queue", JSONArray(queue))
            .put("position_ms", positionMs).put("playing", playing).put("time", now).put("device", "phone")
        if (to != null) json.put("to", to)
        if (action != null) json.put("action", action)
        if (from != null) json.put("from", from)
        writer.execute {
            runCatching {
                if (pause) {
                    val device = b2.fetchOrNull(KEY)?.let { JSONObject(it.decodeToString()).optString("device") }
                    if (device != null && device != "phone") return@runCatching AppLog.d("handoff", "Pause not written: $device wrote last")
                    prefs.edit().putLong("written", now).apply()
                }
                val id = b2.upload(KEY, json.toString(1).toByteArray(), "application/json")
                val old = prefs.getString("file", null)
                prefs.edit().putString("file", id).apply()
                if (old != null && old != id) runCatching { b2.deleteVersion(KEY, old) }
            }.onFailure { AppLog.w("handoff", "Now playing upload failed", it) }
        }
    }

    /**
     * Reads the bucket copy; off the main thread. One still playing there is taken over again on each
     * check, so the paused phone keeps up with its position.
     */
    fun check(b2: B2): Handoff? {
        val o = b2.fetchOrNull(KEY)?.let { JSONObject(it.decodeToString()) } ?: return null
        fun ids(name: String) = o.optJSONArray(name)?.let { a -> List(a.length()) { a.getString(it) } }
        val h = Handoff(ids("past").orEmpty(), ids("queue") ?: listOf(o.getString("track")), o.getLong("position_ms"),
            o.optBoolean("playing"), o.getLong("time"), o.getString("device"), o.optString("to"), o.optString("from"))
        return h.takeIf { it.device != "phone" && it.time > prefs.getLong("written", 0) && (it.playing || it.time > prefs.getLong("dismissed", 0)) }
    }

    fun taken(h: Handoff) { prefs.edit().putLong("dismissed", h.time).apply() }

    companion object {
        const val KEY = "state/now-playing.json"
        /** Enough for a long listen; a 2600-track shuffle would make every upload large. */
        const val QUEUE_MAX = 200
        const val PAST_MAX = 100
    }
}

/** The current track and the ones after it in play order, for the other device to continue. */
fun Player.upcomingIds(): List<String> {
    val tl = currentTimeline
    val ids = ArrayList<String>()
    var i = currentMediaItemIndex
    while (i != C.INDEX_UNSET && ids.size < Handoffs.QUEUE_MAX) {
        ids.add(getMediaItemAt(i).mediaId)
        i = tl.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, shuffleModeEnabled)
    }
    return ids
}

/** The tracks before the current one in play order, oldest first. */
fun Player.playedIds(): List<String> {
    val tl = currentTimeline
    val ids = ArrayList<String>()
    var i = if (tl.isEmpty) C.INDEX_UNSET else tl.getPreviousWindowIndex(currentMediaItemIndex, Player.REPEAT_MODE_OFF, shuffleModeEnabled)
    while (i != C.INDEX_UNSET && ids.size < Handoffs.PAST_MAX) {
        ids.add(getMediaItemAt(i).mediaId)
        i = tl.getPreviousWindowIndex(i, Player.REPEAT_MODE_OFF, shuffleModeEnabled)
    }
    return ids.asReversed()
}

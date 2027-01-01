package dev.buyolitsez.b2player

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * One queue across devices: whoever plays writes state/now-playing.json, and the app, while it does not play,
 * takes over what cmus played after this phone did, paused at the same track and position.
 */
class Handoffs(private val app: App) {
    private val prefs = app.getSharedPreferences("handoff", Context.MODE_PRIVATE)
    private val writer = Executors.newSingleThreadExecutor()   // uploads land in the order they were made

    /** When the queue was last sent to a computer or taken from one, so the phone looks for the other side's answer soon. */
    @Volatile var sentAt = 0L

    /** The computer the last play here took over from: it stops once it sees that play. */
    @Volatile var stopping: String? = null

    /** Set before a play: the computer this play takes over from, which stops once it sees it. */
    @Volatile var from: String? = null

    /** The computer to tell to stop once this phone sounds, not before, so nothing goes quiet. */
    @Volatile private var tell: String? = null

    /** The player here started to sound. */
    fun sounds() { tell?.let(app.signals::stop); tell = null }

    /** What the last write of a play here said, and when; null when it failed or something else was written last. */
    private class Played(val queue: List<String>, val positionMs: Long, val time: Long, val to: String?)
    @Volatile private var played: Played? = null

    /**
     * Whether the file is behind what plays here: after a seek or an edit of the queue, which don't write by themselves, a wait
     * for the network, or a write that failed. Not while a computer was just asked to play on.
     */
    fun behind(queue: List<String>, positionMs: Long): Boolean {
        val p = played ?: return true
        val since = System.currentTimeMillis() - p.time
        if (p.to != null && since < 30_000) return false
        return queue != p.queue || abs(p.positionMs + since - positionMs) > 5000
    }

    /** Set before a pause for a computer that plays on now: that pause is not written over its play. */
    @Volatile var quiet = false

    /**
     * On play, pause and track change, a seek or an edit of the queue while playing, and [to] a computer that is to play
     * on from here while the phone still plays. Only the newest version of the file is kept in the bucket. A play here has
     * a computer that plays stop, also a play from the notification or the headset; but when nobody pressed play ([onTaken]
     * set), as when the next track just began by itself, and a computer took over since the last write, nothing is written
     * and [onTaken] runs, off the main thread.
     */
    fun write(b2: B2, past: List<String>, queue: List<String>, positionMs: Long, playing: Boolean, to: String? = null, action: String? = null,
              onTaken: (() -> Unit)? = null) {
        if (!playing && quiet) { quiet = false; return }
        val now = System.currentTimeMillis()
        // A pause is written only while the phone wrote last: after a computer wrote, that one is the device in use,
        // and the phone's old queue would show as the last one played there (a pause in the background, by a call or so).
        val pause = !playing && to == null
        val written = prefs.getLong("written", 0)
        if (!pause) prefs.edit().putLong("written", now).apply()
        val said = if (playing) Played(queue, positionMs, now, to) else null
        played = said
        val from = from.takeIf { playing }
        if (playing) this.from = null
        tell = from.takeIf { to == null }
        if (to != null || from != null) {
            sentAt = now
            stopping = from
            AppLog.d("handoff", "Wrote ${queue.first()} at $positionMs, playing $playing, to $to, from $from${action?.let { ", $it" }.orEmpty()}")
        }
        val json = JSONObject().put("version", 1).put("track", queue.first()).put("past", JSONArray(past)).put("queue", JSONArray(queue))
            .put("position_ms", positionMs).put("playing", playing).put("time", now).put("device", "phone")
            .put("session", app.library.sessionId.takeIf { it > 0 } ?: now.also { app.library.sessionId = it }).put("name", app.library.queueName).put("source", app.library.sessionSource)
            .put("shuffle", app.prefs.shuffle.value)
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
                if (playing && to == null && from == null) {
                    val o = runCatching { b2.fetchOrNull(KEY)?.let { JSONObject(it.decodeToString()) } }.getOrNull()
                    val device = o?.optString("device")
                    if (o != null && device != "phone" && o.optBoolean("playing")) {
                        if (onTaken != null && o.getLong("time") > written && (o.optString("from") == "phone" || !toldToStop(device!!))) {
                            AppLog.i("handoff", "Next track not written: $device plays now")
                            prefs.edit().putLong("written", written).apply()
                            return@runCatching onTaken()
                        }
                        AppLog.i("handoff", "Played here while $device plays: it stops")
                        sentAt = now
                        stopping = device
                        json.put("from", device)
                        app.signals.stop(device!!)
                    }
                }
                val id = b2.upload(KEY, json.toString(1).toByteArray(), "application/json")
                val old = prefs.getString("file", null)
                prefs.edit().putString("file", id).apply()
                if (old != null && old != id) runCatching { b2.deleteVersion(KEY, old) }
            }.onFailure {
                if (played === said && it !is B2.ReadOnlyKey) played = null
                AppLog.w("handoff", "Now playing upload failed", it)
            }
        }
    }

    /**
     * The phone played on from [device] a moment ago, and what it wrote since is its next track, begun before it saw
     * that: not a take-over from the phone, which names the phone in "from".
     */
    fun toldToStop(device: String) = device == stopping && System.currentTimeMillis() - sentAt < 30_000

    /**
     * Reads the bucket copy; off the main thread. One still playing there is taken over again on each
     * check, so the paused phone keeps up with its position.
     */
    fun check(b2: B2): Handoff? {
        val o = b2.fetchOrNull(KEY)?.let { JSONObject(it.decodeToString()) } ?: return null
        fun ids(name: String) = o.optJSONArray(name)?.let { a -> List(a.length()) { a.getString(it) } }
        val h = Handoff(ids("past").orEmpty(), ids("queue") ?: listOf(o.getString("track")), o.getLong("position_ms"),
            o.optBoolean("playing"), o.getLong("time"), o.getString("device"), o.optString("to"), o.optString("from"),
            o.optLong("session"), o.optString("name"), o.optString("source"), o.optBoolean("shuffle"))
        return h.takeIf { it.isNews(prefs.getLong("written", 0), prefs.getLong("dismissed", 0)) }
    }

    fun taken(h: Handoff) { prefs.edit().putLong("dismissed", h.time).apply() }

    companion object {
        const val KEY = "state/now-playing.json"
        /** Enough for a long listen; a 2600-track shuffle would make every upload large. */
        const val QUEUE_MAX = 200
        const val PAST_MAX = 100
    }
}

/**
 * Playback on the computers as the app shows and steers it, like Spotify Connect: what cmus plays while this phone
 * does not, taking its queue over, and Play, Pause, skips and seeks sent there. [Handoffs] reads and writes the file.
 */
@UnstableApi
class Remote(private val ui: Ui) {
    private val app get() = ui.app

    /** Part of [Ui.sync], on every change in the player here. */
    fun onSync(p: Player) {
        if (ui.playing) pausedOn = null
        if (ui.queueIds == takenIds) shownTaken = true
        // Played here some other way than [resume] (the notification, say), or moved off the other device's track.
        if (ui.playing && ui.queueIds == takenIds) at()?.let { (i, pos) -> p.seekTo(i, pos) }
        // A skip here while a computer plays: it plays that track there.
        val r = handoff
        if (!ui.playing && r != null && ui.queueIds == takenIds && ui.currentIndex != shownIndex) send(r.device, p, p.currentPosition)
        if (ui.playing || ui.queueIds == takenIds && ui.currentIndex != shownIndex) handoff = null
        handoff?.let { if (shownTaken && ui.queueIds != takenIds && ui.currentId == takenIds?.getOrNull(shownIndex)) sendQueue(it) }
    }

    /** The queue was edited here while a computer plays it: what comes after its track changes there too. */
    private fun sendQueue(h: Handoff) {
        val (_, pos) = at(h) ?: return
        val ids = ui.queueIds
        takenIds = ids
        shownIndex = ui.currentIndex
        handoff = h.copy(past = ids.take(shownIndex), queue = ids.drop(shownIndex), positionMs = pos, time = System.currentTimeMillis())
        editing?.cancel()
        // several edits in a row, as a track is dragged, go as one
        editing = ui.scope.launch {
            delay(1000)
            val c = ui.controller ?: return@launch
            AppLog.d("ui", "Queue of ${ids.size} tracks to ${h.device}")
            app.handoffs.write(app.b2, c.playedIds(), c.upcomingIds(), position(c), false, to = h.device, action = "queue")
        }
    }
    private var editing: Job? = null

    /**
     * Takes over what the other device played, paused, so Play goes on from there: its queue with the tracks
     * played before, the track and the position, and its session.
     */
    fun takeOver(h: Handoff) {
        // Read again on each look while it plays: once taken, [follow] keeps up with it here.
        // An edit of the queue here is on its way there: what it wrote before that would undo it.
        if (h == seen || editing?.isActive == true) return
        // Right after the app opens the player or the catalog may not be there yet: the next look tries again.
        val c = ui.controller ?: return
        val byId = app.catalog.value?.byId ?: return
        val t = byId[h.trackId] ?: return
        seen = h
        // The computer sent away from (Arch, when Mac was picked): its pause does not hide that the other one plays.
        if (!h.playing && h.device == app.handoffs.stopping && h.device != active && System.currentTimeMillis() - app.handoffs.sentAt < 60_000) {
            AppLog.d("handoff", "Ignored the pause of ${h.device}, which stopped for $active")
            app.handoffs.taken(h)
            return
        }
        if (h.device == sending) { sending = null; note = null }
        if (h.playing) pausedOn = null
        if (ui.playing) {
            // Played on here from cmus a moment ago, and it wrote over that (its next track began): it is told again to stop.
            if (h.playing && h.from != "phone" && app.handoffs.toldToStop(h.device)) {
                app.handoffs.from = h.device
                app.handoffs.write(app.b2, c.playedIds(), c.upcomingIds(), c.currentPosition, true)
            }
            // Sent from here to cmus, which plays now: the phone stops without writing over that.
            if (h.from != "phone" || !h.playing) return
            app.handoffs.quiet = true
            c.pause()
        }
        // Silenced for a moment by another app's sound as cmus took over: it must not play on by itself after that.
        else if (h.playing && h.from == "phone") c.pause()
        app.handoffs.taken(h)
        val past = h.past.filter { it in byId }
        val ids = past + h.queue.filter { it in byId }
        val live = at(h)
        // Sent here from cmus a moment ago: plays on at once.
        val play = h.to == "phone" && System.currentTimeMillis() - h.time < 10 * 60_000
        if (play) app.handoffs.from = h.device
        val (index, pos) = live ?: (past.size to h.positionNow((t.duration * 1000).toLong()))
        handoff = h.takeIf { live != null }
        shownIndex = index
        AppLog.d("ui", "Take over ${ids.size} tracks from ${h.device} at $index${if (live != null) ", playing" else ""}")
        val q = SavedQueue(h.name.ifEmpty { queueName(ids.mapNotNull { byId[it] }) }, ids, index, pos, h.time,
            h.session.takeIf { it > 0 } ?: h.time, h.source, h.shuffle, h.device)
        if (ids == ui.queueIds) {
            ui.takeSession(q)
            takenIds = ids
            shownTaken = true
            // While it plays the position moves on by itself here, so only a new track needs a seek.
            if (c.currentMediaItemIndex != index || live == null && abs(c.currentPosition - pos) > 1000) c.seekTo(index, pos)
            if (play) c.play()
            return
        }
        takenIds = ids
        shownTaken = false
        ui.playTaken(q, play)
    }

    /**
     * Plays on [device] ("phone", "mac" or "arch") from this spot, with this queue, like Spotify Connect. A computer
     * plays it in cmus; the device that played before (the phone, or the computer shown playing) goes on until
     * it does, then stops.
     */
    fun playOn(device: String) {
        val c = ui.controller ?: return
        val r = handoff
        if (device == active) return
        if (device == "phone") { pausedOn = null; sending = null; note = null; resume(c); return }
        AppLog.d("ui", "Play on $device")
        // from one computer to the other: the first stops once the second plays
        if (r != null) app.handoffs.from = r.device
        app.handoffs.write(app.b2, c.playedIds(), c.upcomingIds(), position(c), r != null || ui.playing, to = device)
        await(device, "Starting on ${device.replaceFirstChar(Char::uppercase)}…")
    }

    /**
     * A new queue plays where music plays now, as in Spotify Connect: on the computer that plays, is about to
     * or was paused from here, else here.
     */
    fun start(c: Player) {
        val on = handoff?.device ?: sending ?: pausedOn
        if (on == null) c.play() else send(on, c, 0)
    }

    /**
     * Play and pause as in Spotify Connect: while a computer plays, or was paused from here, they act there;
     * else on this phone.
     */
    fun togglePlay(c: Player) {
        val on = handoff?.device ?: sending
        val paused = pausedOn
        when {
            ui.playing -> c.pause()
            on != null -> send(on, c, position(c), "pause")
            paused != null -> send(paused, c, c.currentPosition)
            else -> resume(c)
        }
    }

    /** A seek while a computer plays goes there too. */
    fun seek(c: Player, positionMs: Long) {
        c.seekTo(positionMs)
        handoff?.let { send(it.device, c, positionMs) }
    }

    /**
     * Has cmus on [device] play this queue from this track and position, or pause. Written as not playing,
     * so cmus starts at that very spot.
     */
    private fun send(device: String, c: Player, positionMs: Long, action: String? = null) {
        AppLog.d("ui", "${action ?: "Play"} on $device")
        editing?.cancel()
        handoff = null
        app.handoffs.write(app.b2, c.playedIds(), c.upcomingIds(), positionMs, false, to = device, action = action)
        if (action == "pause") { pausedOn = device; sending = null; note = null; return }
        await(device, null)
    }

    /** Shows [text] until [device] writes that it plays, and says so if it doesn't in 30 s. */
    private fun await(device: String, text: String?) {
        pausedOn = null
        sending = device
        note = text
        ui.scope.launch {
            delay(30_000)
            if (sending != device) return@launch
            sending = null
            note = "${device.replaceFirstChar(Char::uppercase)} didn't answer. Is cmus open there?"
            delay(10_000)
            note = null
        }
    }

    /** The computer asked to play, until it writes that it plays. */
    var sending by mutableStateOf<String?>(null)
        private set

    /** The computer paused from here: Play goes on there, as Spotify keeps the device it played on. */
    var pausedOn by mutableStateOf<String?>(null)
        private set

    /** Music plays here or on the computer Play and Pause act on: the button shows Pause. */
    val soundOn get() = ui.playing || handoff != null || sending != null

    /** Where Play, Pause, the skips and seeks act: a computer that plays, is about to or was paused from here, else "phone". */
    val active get() = handoff?.device ?: sending ?: pausedOn ?: "phone"

    /** "Starting on Mac…" while [sending], then whether it failed. */
    var note by mutableStateOf<String?>(null)

    /**
     * What the other device plays while this phone does not. The paused queue here shows its track, and the
     * position moves on from what it wrote, into the next tracks too, so nothing waits for its next write.
     */
    var handoff by mutableStateOf<Handoff?>(null)
    /** The queue index [handoff] was last shown at, to tell a skip here from its own moving on. */
    private var shownIndex = -1

    /** Where the computer is now in the taken-over queue, see [Handoff.playingAt]. */
    fun at(h: Handoff? = handoff): Pair<Int, Long>? = app.catalog.value?.byId?.let { h?.playingAt(it) }

    /** The position to show: the other device's while it plays, else this player's. */
    fun position(c: Player): Long = at()?.second ?: c.currentPosition

    /**
     * Keeps the paused queue on the other device's track and near its position while it plays, so the player here
     * has that part loaded and Play here sounds at once; lets go when it stops.
     */
    suspend fun follow() {
        while (handoff != null) {
            val c = ui.controller ?: return
            val at = at()
            if (at == null) { handoff = null; return }
            // after a restart the queue here is not prepared, and nothing loads until it is; not again after an error,
            // which would be prepared and fail again 4 times a second
            if (c.playbackState == Player.STATE_IDLE && c.playerError == null) c.prepare()
            // a file that can't be sought in (an MP3 in the cache without its length) or is shorter than the catalog
            // says never gets to the computer's spot: no seeks on and on there
            val behind = abs(c.currentPosition - at.second) > 5000 && c.isCurrentMediaItemSeekable &&
                (c.duration == C.TIME_UNSET || at.second < c.duration)
            if (ui.queueIds == takenIds && (at.first != shownIndex || behind)) {
                shownIndex = at.first
                c.seekTo(at.first, at.second)
            }
            delay(250)
        }
    }

    /** Play here, from where the other device has got to. */
    fun resume(c: Player) {
        AppLog.d("ui", "Play here${handoff?.let { ", from ${it.device}" }.orEmpty()}")
        if (ui.queueIds == takenIds) at()?.let { (i, pos) -> c.seekTo(i, pos) }
        // cmus stops once it sees the phone play
        handoff?.let { if (it.playing) app.handoffs.from = it.device }
        handoff = null
        c.resume()
    }

    /**
     * When to look at what the other device plays next, while the app is open: every 2 s while this phone does not
     * play, so a play, pause or skip there shows at once (one small read with the kept sign-in); once a minute
     * while this phone plays. Not at all while connected to [Signals], which say when there is something new.
     */
    fun nextCheck(last: Long): Long = when {
        app.signals.connected -> Long.MAX_VALUE
        // sent to cmus or taken from it a moment ago: its answer shows at once
        System.currentTimeMillis() - app.handoffs.sentAt < 30_000 -> last + 1000
        ui.playing -> last + 60_000
        else -> last + 2_000
    }

    /** The last file taken over, see [takeOver]. */
    private var seen: Handoff? = null

    /** The queue of the last take-over, to tell a play here of that queue from one of another queue. */
    private var takenIds: List<String>? = null
    /** That queue is the one here by now: loading it takes a moment, and another queue after that is an edit of it. */
    private var shownTaken = false
}

/** The current track and the ones after it, for the other device to continue. */
fun Player.upcomingIds(): List<String> =
    (currentMediaItemIndex until minOf(mediaItemCount, currentMediaItemIndex + Handoffs.QUEUE_MAX)).map { getMediaItemAt(it).mediaId }

/** The tracks before the current one, oldest first. */
fun Player.playedIds(): List<String> =
    (maxOf(0, currentMediaItemIndex - Handoffs.PAST_MAX) until currentMediaItemIndex).map { getMediaItemAt(it).mediaId }

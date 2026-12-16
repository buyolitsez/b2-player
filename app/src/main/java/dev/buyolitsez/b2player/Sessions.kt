package dev.buyolitsez.b2player

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Recently played: the sessions that played before the current one, newest first, in state/sessions.json, shared with
 * cmus (contrib/cmus-b2-now). A session is one start of an album, a playlist or other tracks, played on whichever device,
 * until something new starts; the current one is state/now-playing.json. An entry is shaped like that file, so cmus
 * puts it in as it is. A big queue (the shuffled library) keeps [BEFORE] + [AFTER] tracks around the current one and
 * is built again from its source, see [Ui.resumeRecent].
 */
class Sessions(private val app: App) {
    private val writer = Executors.newSingleThreadExecutor()   // edits land in the order they were made

    /** Off the main thread. */
    fun load(): List<SavedQueue> = app.b2.fetchOrNull(KEY)?.let { parse(it.decodeToString()) }.orEmpty()

    /** Puts [q] at the top, in place of an older entry of the same session or of the same album, playlist and so on. */
    fun archive(q: SavedQueue, done: (List<SavedQueue>) -> Unit) = edit(done) { list ->
        listOf(q) + list.filter { it.session != q.session && (q.source.isEmpty() || it.source != q.source) }
    }

    fun remove(q: SavedQueue, done: (List<SavedQueue>) -> Unit) = edit(done) { list -> list.filter { it.session != q.session } }

    private fun edit(done: (List<SavedQueue>) -> Unit, f: (List<SavedQueue>) -> List<SavedQueue>) = writer.execute {
        runCatching {
            // the queues saved for later before this, once
            val saved = app.library.savedQueues().mapIndexed { i, q ->
                val time = q.time.takeIf { it > 0 } ?: (i + 1L)
                q.copy(time = time, session = time, device = "phone")
            }
            val list = f(load() + saved).sortedByDescending { it.time }.take(MAX)
            app.b2.upload(KEY, format(list).toByteArray(), "application/json")
            if (saved.isNotEmpty()) app.library.dropSavedQueues()
            done(list)
        }.onFailure { AppLog.w("sessions", "Recently played update failed", it) }
    }

    companion object {
        const val KEY = "state/sessions.json"
        const val MAX = 50
        const val BEFORE = 100
        const val AFTER = 900

        fun parse(text: String): List<SavedQueue> {
            val a = JSONObject(text).getJSONArray("sessions")
            return (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                fun ids(name: String) = o.optJSONArray(name)?.let { x -> List(x.length()) { x.getString(it) } }
                val past = ids("past").orEmpty()
                val ids = past + (ids("queue") ?: listOf(o.getString("track")))
                val time = o.getLong("time")
                SavedQueue(o.optString("name"), ids, past.size, o.optLong("position_ms"), time, o.optLong("session").takeIf { it > 0 } ?: time,
                    o.optString("source"), o.optBoolean("shuffle"), o.optString("device"), o.optInt("total", ids.size))
            }
        }

        fun format(list: List<SavedQueue>): String = JSONObject().put("version", 1).put("sessions", JSONArray(list.filter { it.ids.isNotEmpty() }.map { q0 ->
            val q = q0.copy(index = q0.index.coerceIn(0, q0.ids.size - 1))
            val from = (q.index - BEFORE).coerceAtLeast(0)
            JSONObject().put("session", q.session).put("name", q.name).put("source", q.source).put("shuffle", q.shuffle)
                .put("device", q.device).put("time", q.time).put("track", q.ids[q.index])
                .put("past", JSONArray(q.ids.subList(from, q.index))).put("queue", JSONArray(q.ids.subList(q.index, minOf(q.ids.size, q.index + AFTER))))
                .put("position_ms", q.positionMs).put("total", q.total)
        })).toString(1)
    }
}

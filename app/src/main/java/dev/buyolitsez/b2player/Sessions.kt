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
    // The list as last seen or edited here, so Recently played shows without network, and "dirty" while an edit
    // here has not reached the bucket: it goes up with the next load or edit.
    private val prefs = app.getSharedPreferences("sessions", android.content.Context.MODE_PRIVATE)
    private val local get() = cached().orEmpty()

    /** The copy here, to show until [load] is done; null before the first one. Doesn't wait for the network. */
    fun cached(): List<SavedQueue>? = prefs.getString("list", null)?.let(::parse)

    /** Off the main thread. Without network, the copy here. */
    fun load(): List<SavedQueue> = synchronized(this) {
        if (prefs.getBoolean("dirty", false)) return send { it }
        runCatching { app.b2.fetchOrNull(KEY)?.let { parse(it.decodeToString()) }.orEmpty() }
            .onSuccess { save(it, false) }.onFailure { AppLog.w("sessions", "Recently played fetch failed", it) }.getOrDefault(local)
    }

    /** Puts [q] at the top, in place of an older entry of the same session or of the same album, playlist and so on. */
    fun archive(q: SavedQueue, done: (List<SavedQueue>) -> Unit) = edit(done) { list ->
        listOf(q) + list.filter { it.session != q.session && it.key != q.key }
    }

    fun remove(q: SavedQueue, done: (List<SavedQueue>) -> Unit) = edit(done) { list -> list.filter { it.session != q.session } }

    private fun edit(done: (List<SavedQueue>) -> Unit, f: (List<SavedQueue>) -> List<SavedQueue>) = writer.execute {
        synchronized(this) {
            // the queues saved for later before this, once
            val saved = app.library.savedQueues().mapIndexed { i, q ->
                val time = q.time.takeIf { it > 0 } ?: (i + 1L)
                q.copy(time = time, session = time, device = "phone")
            }
            val list = send { list -> f(list + saved).sortedByDescending { it.time }.take(MAX) }
            if (saved.isNotEmpty()) app.library.dropSavedQueues()
            done(list)
        }
    }

    /** Edits the bucket's list, with the edits here that didn't reach it before; without network the copy here. */
    private fun send(f: (List<SavedQueue>) -> List<SavedQueue>): List<SavedQueue> {
        val dirty = prefs.getBoolean("dirty", false)
        var list = f(local)
        runCatching {
            app.b2.edit(KEY, "application/json") { data ->
                val remote = data?.let { parse(it.decodeToString()) }.orEmpty()
                list = f(if (dirty) merged(remote) else remote)
                format(list).toByteArray()
            }
        }.onSuccess { save(list, false) }.onFailure { save(list, true); AppLog.w("sessions", "Recently played upload failed", it) }
        return list
    }

    /** The bucket's list with the entries of the one here, the newer copy of each session and of each album or playlist winning. */
    private fun merged(remote: List<SavedQueue>) =
        (local + remote).sortedByDescending { it.time }.distinctBy { it.session }.distinctBy { it.key }.take(MAX)

    private fun save(list: List<SavedQueue>, dirty: Boolean) = prefs.edit().putString("list", format(list)).putBoolean("dirty", dirty).apply()

    /** One entry per album, playlist and so on: what it can be built from, else its name. */
    private val SavedQueue.key get() = source.ifEmpty { "name:$name" }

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

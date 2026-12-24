package dev.buyolitsez.b2player

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** User playlists, kept in prefs and synced to state/playlists.json in the bucket. */
class Playlists(context: Context) {
    private val prefs = context.getSharedPreferences("playlists", Context.MODE_PRIVATE)
    /** One sync at a time: one that read the bucket before another uploaded an edit would put the old copy back here. */
    private val syncLock = Any()

    @get:Synchronized
    var all: List<Playlist>
        get() = parse(prefs.getString("data", null))
        private set(v) { prefs.edit().putString("data", toJson(v).toString()).putBoolean("dirty", true).apply() }

    @Synchronized fun get(id: String) = all.find { it.id == id }

    @Synchronized fun create(name: String, ids: List<String> = emptyList()): Playlist =
        Playlist(UUID.randomUUID().toString(), name, ids, System.currentTimeMillis()).also { all = all + it }

    @Synchronized fun update(id: String, f: (Playlist) -> Playlist) {
        all = all.map { if (it.id == id) f(it).copy(updated = System.currentTimeMillis()) else it }
    }

    @Synchronized fun delete(id: String) { all = all.filter { it.id != id } }

    fun add(id: String, trackIds: List<String>) = update(id) { p -> p.copy(trackIds = p.trackIds + trackIds.filter { it !in p.trackIds }) }

    /**
     * Unsent local edits are merged with the bucket copy, against the copy of the last sync ("base"), so edits
     * made in cmus meanwhile aren't lost; see [mergePlaylists]. Without local edits the bucket copy wins. The
     * network part runs without the lock, so edits made meanwhile are kept and sent next time. Returns whether
     * the playlists here changed.
     */
    fun sync(b2: B2): Boolean = synchronized(syncLock) {
        val (dirty, data) = synchronized(this) { prefs.getBoolean("dirty", false) to prefs.getString("data", null) }
        if (dirty) {
            var merged = ""
            b2.edit(KEY, "application/json") { remote ->
                val list = remote?.let { mergePlaylists(parse(prefs.getString("base", null)), parse(data), parse(it.decodeToString())) } ?: parse(data)
                merged = toJson(list).toString(1)
                merged.toByteArray()
            }
            // After a newer edit the local copy lacks the merged-in changes: the old base keeps them coming next time.
            return synchronized(this) {
                if (prefs.getString("data", null) != data) return false
                prefs.edit().putString("data", merged).putString("base", merged).putBoolean("dirty", false).apply()
                merged != data
            }
        }
        val remote = b2.fetchOrNull(KEY)?.decodeToString() ?: return false
        return synchronized(this) {
            if (prefs.getBoolean("dirty", false) || prefs.getString("data", null) == remote) return false
            prefs.edit().putString("data", remote).putString("base", remote).apply()
            true
        }
    }

    /** Renames made on the computer: [moved] maps an old track id to its new one, in the local copy and its base. */
    @Synchronized fun rename(moved: (String) -> String) {
        val e = prefs.edit()
        for (k in listOf("data", "base")) prefs.getString(k, null)?.let { s ->
            e.putString(k, toJson(parse(s).map { p -> p.copy(trackIds = p.trackIds.map(moved)) }).toString())
        }
        e.apply()
    }

    private fun toJson(list: List<Playlist>) = JSONObject().put("version", 1).put(
        "playlists",
        JSONArray(list.map { p ->
            JSONObject().put("id", p.id).put("name", p.name).put("tracks", JSONArray(p.trackIds)).put("updated", p.updated)
        }),
    )

    private fun parse(s: String?): List<Playlist> {
        if (s == null) return emptyList()
        val arr = JSONObject(s).optJSONArray("playlists") ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i); val t = o.getJSONArray("tracks")
            Playlist(o.getString("id"), o.getString("name"), (0 until t.length()).map { t.getString(it) }, o.optLong("updated"))
        }
    }

    companion object { const val KEY = "state/playlists.json" }
}

/**
 * Listening history: one line per counted play in filesDir/history.tsv, merged with
 * state/history.tsv in the bucket (union of both). Plays recorded here are marked "phone".
 */
class History(context: Context) {
    private val file = File(context.filesDir, "history.tsv")
    private var cache: List<Play>? = null

    @Synchronized
    fun all(): List<Play> = cache ?: (if (file.exists()) parseHistory(file.readText()) else emptyList()).also { cache = it }

    @Synchronized
    fun record(trackId: String, time: Long = System.currentTimeMillis()) {
        val play = Play(trackId, time, DEVICE)
        file.appendText(formatHistory(listOf(play)))
        cache = all() + play
    }

    @Synchronized
    fun clear() { file.delete(); cache = emptyList() }

    /** The network calls run outside the lock, so that [all] on the main thread never waits for them. */
    fun sync(b2: B2) = b2.edit(KEY, "text/tab-separated-values") { data ->
        val remote = data?.let { parseHistory(it.decodeToString()) } ?: emptyList()
        val merged = synchronized(this) {
            val local = all()
            mergeHistory(local, remote).also { if (it != local) { file.writeText(formatHistory(it)); cache = it } }
        }
        if (merged != remote) formatHistory(merged).toByteArray() else null
    }

    /** Renames made on the computer: [moved] maps an old track id to its new one. */
    @Synchronized fun rename(moved: (String) -> String) {
        val list = all().map { it.copy(trackId = moved(it.trackId)) }
        file.writeText(formatHistory(list)); cache = list
    }

    companion object { const val KEY = "state/history.tsv"; const val DEVICE = "phone" }
}

/**
 * Album ratings 1 to 10, synced with state/ratings.json in the bucket. tools/sync-ratings.py on arch
 * fills it from the listening diary and writes ratings set here (marked "pending") into the diary.
 */
class Ratings(context: Context) {
    private val prefs = context.getSharedPreferences("ratings", Context.MODE_PRIVATE)
    /** The bucket copy and the ratings set here but not uploaded yet, album id -> entry. */
    private var remote = parse(prefs.getString("remote", null))
    private var local = parse(prefs.getString("local", null))

    @Synchronized fun get(albumId: String): Double? = (local[albumId] ?: remote[albumId])?.optDouble("rating")

    @Synchronized fun set(albumId: String, rating: Int) {
        local = local + (albumId to JSONObject().put("rating", rating).put("time", System.currentTimeMillis()).put("pending", true))
        prefs.edit().putString("local", toJson(local).toString()).apply()
    }

    private val syncLock = Any()   // see Playlists

    /** Puts the local ratings on top of the bucket copy. Returns whether the shown ratings changed. */
    fun sync(b2: B2): Boolean = synchronized(syncLock) {
        val sent = synchronized(this) { local }
        val before = synchronized(this) { remote + local }
        var fetched = emptyMap<String, JSONObject>()
        b2.edit(KEY, "application/json") { data ->
            fetched = data?.let { parse(it.decodeToString()) }.orEmpty() + sent
            if (sent.isEmpty()) null else toJson(fetched).toString(1).toByteArray()
        }
        return synchronized(this) {
            remote = fetched
            // A rating set during the sync stays local; the next sync sends it.
            local = local.filter { (id, e) -> sent[id] !== e }
            prefs.edit().putString("remote", toJson(remote).toString()).putString("local", toJson(local).toString()).apply()
            (remote + local).mapValues { it.value.toString() } != before.mapValues { it.value.toString() }
        }
    }

    private fun toJson(m: Map<String, JSONObject>) =
        JSONObject().put("version", 1).put("albums", JSONObject().also { o -> m.forEach { (k, v) -> o.put(k, v) } })

    private fun parse(s: String?): Map<String, JSONObject> {
        val o = s?.let { JSONObject(it).optJSONObject("albums") } ?: return emptyMap()
        return o.keys().asSequence().associateWith { o.getJSONObject(it) }
    }

    companion object { const val KEY = "state/ratings.json" }
}

/** A track set as the obsession of the week, with why, if said. */
data class Obsession(val trackId: String, val time: Long, val note: String)

/**
 * Obsessions, newest first, kept in prefs and synced to state/obsessions.json in the bucket. Only the phone writes
 * them, so unsent edits replace the bucket copy and otherwise the bucket copy wins.
 */
class Obsessions(context: Context) {
    private val prefs = context.getSharedPreferences("obsessions", Context.MODE_PRIVATE)

    @get:Synchronized
    var all: List<Obsession> = parse(prefs.getString("data", null))
        private set(v) { field = v; prefs.edit().putString("data", toJson(v).toString()).putBoolean("dirty", true).apply() }

    /** The newest one, for a week from when it was set. */
    @Synchronized fun current(): Obsession? = all.firstOrNull()?.takeIf { System.currentTimeMillis() - it.time < WEEK }

    /** A new obsession replaces the current one; setting the current track again only changes the note. */
    @Synchronized fun set(trackId: String, note: String) {
        val cur = current()
        val time = cur?.takeIf { it.trackId == trackId }?.time ?: System.currentTimeMillis()
        all = listOf(Obsession(trackId, time, note.trim())) + all.filter { it != cur }
    }

    @Synchronized fun remove(o: Obsession) { all = all.filter { it != o } }

    private val syncLock = Any()   // see Playlists

    /** Returns whether the obsessions here changed. */
    fun sync(b2: B2): Boolean = synchronized(syncLock) {
        val (dirty, sent) = synchronized(this) { prefs.getBoolean("dirty", false) to all }
        if (dirty) {
            b2.upload(KEY, toJson(sent).toString(1).toByteArray(), "application/json")
            synchronized(this) { if (all == sent) prefs.edit().putBoolean("dirty", false).apply() }
            return false
        }
        val remote = b2.fetchOrNull(KEY)?.decodeToString()?.let(::parse) ?: return false
        return synchronized(this) {
            if (prefs.getBoolean("dirty", false) || remote == all) return false
            all = remote
            prefs.edit().putBoolean("dirty", false).apply()
            true
        }
    }

    /** Renames made on the computer, which has renamed the bucket copy already. */
    @Synchronized fun rename(moved: (String) -> String) {
        val dirty = prefs.getBoolean("dirty", false)
        all = all.map { it.copy(trackId = moved(it.trackId)) }
        prefs.edit().putBoolean("dirty", dirty).apply()
    }

    private fun toJson(list: List<Obsession>) = JSONObject().put("version", 1).put(
        "obsessions",
        JSONArray(list.map { JSONObject().put("track", it.trackId).put("time", it.time).put("note", it.note) }),
    )

    private fun parse(s: String?): List<Obsession> {
        val arr = s?.let { JSONObject(it).optJSONArray("obsessions") } ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Obsession(o.getString("track"), o.getLong("time"), o.optString("note"))
        }.sortedByDescending { it.time }
    }

    companion object { const val KEY = "state/obsessions.json"; const val WEEK = 7 * 86_400_000L }
}

/** Musicolet-style .m3u lines to catalog tracks: by file name and folder, then by "artist - title" from #EXTINF. */
class M3uMatcher(cat: Catalog) {
    private val byName = cat.tracks.groupBy { it.path.substringAfterLast('/').lowercase() }
    private val byTags = cat.tracks.associateBy { "${it.artist}\u0000${it.title}".lowercase() }

    /** The ids of the tracks found, and how many lines matched none. */
    fun match(text: String): Pair<List<String>, Int> {
        var extinf: String? = null
        var missed = 0
        val ids = ArrayList<String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim().removePrefix("\ufeff")
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF", true)) { extinf = line.substringAfter(',', ""); continue }
            if (line.startsWith("#")) continue
            val parts = line.replace('\\', '/').split('/').filter { it.isNotEmpty() }
            val file = parts.lastOrNull()?.lowercase()
            val dir = parts.getOrNull(parts.size - 2)?.lowercase()
            val candidates = file?.let { byName[it] }.orEmpty()
            val t = candidates.firstOrNull { it.path.split('/').dropLast(1).lastOrNull()?.lowercase() == dir }
                ?: candidates.firstOrNull()
                ?: extinf?.let { e -> e.split(" - ", limit = 2).takeIf { it.size == 2 }?.let { byTags["${it[0].trim()}\u0000${it[1].trim()}".lowercase()] } }
            if (t != null) ids.add(t.id) else missed++
            extinf = null
        }
        return ids to missed
    }
}

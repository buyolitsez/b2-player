package dev.buyolitsez.b2player

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.File
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

enum class Tab(val title: String) { Library("Library"), Playlists("Playlists"), Search("Search") }

/** What the Library tab lists. */
enum class LibrarySection { Recent, Discover, Tracks, Albums, Artists, Genres, Folders }

/** Which tracks the queue (see [Ui.setQueueFilter]) and the library (see [Ui.libraryFilter]) keep. */
enum class LikeFilter(val title: String) { All("All"), Liked("Liked"), NotLiked("Not liked") }

enum class AlbumSort(val title: String) { Artist("By artist"), Recent("Recently added"), Liked("Recently liked"), Rating("By rating"), Year("By year"), Random("Random") }

enum class TrackSort(val title: String) {
    Artist("By artist"), Recent("Recently added"), Liked("Recently liked"), Title("By title"), Album("By album"), Year("By year"), Length("By length"), Random("Random"),
}

/** Orders a screen's tracks can be listed in, picked in its ⋯ menu; [Own] is the order of the album, playlist or folder. */
enum class ListSort(val title: String) {
    Own("Default"), Title("Title"), Artist("Artist"), Album("Album"), Year("Year"), Length("Length"), Added("Recently added"), Liked("Recently liked"), Random("Random"),
}

sealed interface Screen {
    data object Root : Screen
    data class AlbumView(val album: Album) : Screen
    data class ArtistView(val name: String) : Screen
    data class GenreView(val name: String) : Screen
    data class FolderView(val path: String) : Screen
    data class PlaylistView(val id: String) : Screen
    data object LikedView : Screen
    data object HistoryView : Screen
    data object ObsessionsView : Screen
    /** A session of Recently played, see [SavedQueue.session]. */
    data class SessionView(val session: Long) : Screen
    data class DiscoverView(val pick: Pick) : Screen
    data class SimilarView(val track: Track) : Screen
    data class SimilarAlbumsView(val album: Album) : Screen
    data class SimilarArtistsView(val name: String) : Screen
    data object Downloads : Screen
    data object EqualizerView : Screen
    data object Settings : Screen
    data object Accounts : Screen
    data object Assistant : Screen
    /** Soulseek search and .torrent files, downloaded on the computer; [query] searches Soulseek at once. */
    data class AddAlbumsView(val query: String = "") : Screen
}

/** All UI state and actions, shared by the composables. */
@UnstableApi
class Ui(val context: Context, val app: App, val scope: CoroutineScope) {
    val covers get() = app.covers
    val assistant = Assistant(this)
    val addAlbums = AddAlbums(this)
    /** Playback on the computers, see [Remote]. */
    val remote = Remote(this)
    val snackbar = SnackbarHostState()
    val library get() = app.library
    val prefs get() = app.prefs

    private fun startTab() = Tab.entries.firstOrNull { it.name == app.prefs.startTab.value } ?: Tab.Library
    var tab by mutableStateOf(startTab())
    var section by mutableStateOf(LibrarySection.entries.firstOrNull { it.name == prefs.librarySection.value } ?: LibrarySection.Albums)
        private set
    fun showSection(s: LibrarySection) { section = s; selection = emptyList(); searchTaps = 0; prefs.librarySection.set(s.name) }
    /** Now playing, and the queue on top of it, cover the tabs. */
    var nowOpen by mutableStateOf(false)
    var queueOpen by mutableStateOf(false)
    /**
     * Taps on a search button since the screen opened, 0 if none: the search field shows from the first tap,
     * and each tap focuses it and opens the keyboard. Tapping the Search tab counts too. It is reset as the screen
     * changes, not after, so the next screen neither flashes the field nor opens the keyboard.
     */
    var searchTaps by mutableIntStateOf(0)
    val stacks = mutableStateMapOf<Tab, List<Screen>>()
    var status by mutableStateOf<String?>(null)
    /** The last sync failed for lack of network: nothing is shown for it, and it runs again when the network is back. */
    var offline by mutableStateOf(false)
    var query by mutableStateOf("")
    /** Bumped when likes, playlists or downloads change, so lists re-read them. */
    var version by mutableIntStateOf(0)
    var colors by mutableStateOf(DefaultColors)
    /** Tracks waiting for the "Add to playlist" dialog. */
    var addToPlaylist by mutableStateOf<List<Track>?>(null)
    /** Track waiting for the "Set as obsession" dialog. */
    var obsessing by mutableStateOf<Track?>(null)
    /** Track shown in the "Track info" dialog. */
    var trackInfo by mutableStateOf<Track?>(null)
    /** The track whose actions sheet is open; [extra] adds rows of the screen it was opened from. */
    class TrackMenuRequest(val track: Track, val queueIndex: Int?, val extra: (@androidx.compose.runtime.Composable androidx.compose.foundation.layout.ColumnScope.(close: () -> Unit) -> Unit)?)
    var trackMenu by mutableStateOf<TrackMenuRequest?>(null)
    /** Tracks the "Delete from bucket" dialog asks about; [back] leaves the screen of the album or artist after. */
    class DeleteRequest(val title: String, val tracks: List<Track>, val back: Boolean)
    var deleting by mutableStateOf<DeleteRequest?>(null)
    /** The "New playlist" dialog is open. */
    var newPlaylist by mutableStateOf(false)
    /** Tracks picked by long press, in the order picked; the top bar shows their actions. Cleared when the screen changes. */
    var selection by mutableStateOf(listOf<Track>())
    fun toggleSelected(t: Track) { selection = if (selection.any { it.id == t.id }) selection.filter { it.id != t.id } else selection + t }

    var controller by mutableStateOf<MediaController?>(null)
    var currentId by mutableStateOf<String?>(null)
    var currentIndex by mutableIntStateOf(0)
    var queueIds by mutableStateOf(listOf<String>())
    var playing by mutableStateOf(false)
    /** The queue is in play order, so shuffle is only a mark here; PlaybackService.setShuffle reorders the queue. */
    val shuffle get() = prefs.shuffle.value
    fun toggleShuffle() { controller?.sendCustomCommand(SHUFFLE, Bundle.EMPTY) }
    var repeat by mutableIntStateOf(Player.REPEAT_MODE_OFF)
    var nextId by mutableStateOf<String?>(null)

    init {
        // Likes from here and from the media notification re-read the lists.
        scope.launch { app.likesChanged.collect { version++; dropFiltered() } }
    }

    /**
     * With the queue filter on, a track liked or unliked here, in the notification or in cmus leaves the queue.
     * The current track plays on. The tracks stay in [source], so the All filter brings them back.
     */
    private fun dropFiltered() {
        val c = controller ?: return
        if (queueFilter == LikeFilter.All) return
        val byId = app.catalog.value?.byId ?: return
        val gone = (0 until c.mediaItemCount).filter { i ->
            i != c.currentMediaItemIndex && byId[c.getMediaItemAt(i).mediaId]?.let { !passes(it) } == true
        }
        if (gone.isEmpty()) return
        removeFromPlayer(gone)
        // A queue row's menu stays open: its index follows the track, or is dropped when the track left the queue.
        trackMenu?.let { m ->
            val i = m.queueIndex ?: return@let
            trackMenu = TrackMenuRequest(m.track, if (i in gone) null else i - gone.count { it < i }, m.extra)
        }
    }

    private fun removeFromPlayer(gone: List<Int>) {
        val c = controller ?: return
        // Neighbours go in one call: one by one is slow with a long queue.
        val sorted = gone.sortedDescending()
        var i = 0
        while (i < sorted.size) {
            var j = i
            while (j + 1 < sorted.size && sorted[j + 1] == sorted[j] - 1) j++
            c.removeMediaItems(sorted[j], sorted[i] + 1)
            i = j + 1
        }
    }

    /**
     * [events] null reads everything. The queue is read again only when it changes:
     * with the whole library queued that takes tens of ms, and a track change brings several events.
     */
    fun sync(p: Player, events: Player.Events? = null) {
        currentId = p.currentMediaItem?.mediaId
        currentIndex = p.currentMediaItemIndex
        val queueChanged = events == null || events.contains(Player.EVENT_TIMELINE_CHANGED)
        if (queueChanged) queueIds = (0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId }
        playing = p.isPlaying || (p.playWhenReady && p.playbackState == Player.STATE_BUFFERING)
        remote.onSync(p)
        repeat = p.repeatMode
        nextId = p.nextMediaItemIndex.takeIf { it >= 0 }?.let { p.getMediaItemAt(it).mediaId }
        assistant.moreRadio()
    }

    // ---------- navigation ----------

    fun stack(t: Tab = tab) = stacks[t] ?: listOf(Screen.Root)
    /** Opening a screen closes Now playing; [section] also switches the Library tab to it. */
    fun open(s: Screen, inTab: Tab? = null, section: LibrarySection? = null) {
        nowOpen = false; queueOpen = false; selection = emptyList(); searchTaps = 0
        val from = tab
        if (inTab != null) tab = inTab
        if (section != null) showSection(section)
        stacks[tab] = stack() + s
        if (tab != from) returnTo = Triple(tab, stack().size, from)
    }
    /** A screen opened from another tab (e.g. an artist from Search): back from it returns to that tab. */
    private var returnTo: Triple<Tab, Int, Tab>? = null
    fun back(): Boolean {
        if (queueOpen) { queueOpen = false; return true }
        if (nowOpen) { nowOpen = false; return true }
        if (selection.isNotEmpty()) { selection = emptyList(); return true }
        searchTaps = 0
        val st = stack()
        if (st.size > 1) {
            stacks[tab] = st.dropLast(1)
            returnTo?.let { (t, size, from) -> if (t == tab && size == st.size) { tab = from; returnTo = null } }
            return true
        }
        // Search opened from another screen goes straight back there, keeping its text.
        if (tab == Tab.Search) searchFrom?.let { tab = it; searchFrom = null; return true }
        if (tab == Tab.Search && query.isNotEmpty()) { query = ""; return true }
        if (tab != startTab()) { tab = startTab(); return true }
        return false
    }
    /** Opens the Search tab at its field with the keyboard, from any screen or Now playing; [text] replaces the query. */
    fun searchLibrary(text: String? = null) {
        if (tab != Tab.Search) searchFrom = tab
        nowOpen = false; queueOpen = false; selection = emptyList(); returnTo = null
        if (text != null) query = text
        stacks[Tab.Search] = listOf(Screen.Root)
        tab = Tab.Search
        searchTaps++
    }
    /** The tab [searchLibrary] was opened from: back from the Search tab returns to it. */
    private var searchFrom: Tab? = null
    fun selectTab(t: Tab) {
        returnTo = null; searchFrom = null; selection = emptyList()
        searchTaps = if (t == Tab.Search) searchTaps + 1 else 0
        if (t == tab && stack().size > 1) stacks[t] = listOf(Screen.Root) else tab = t
    }

    // ---------- library helpers ----------

    private fun LikeFilter.keeps(t: Track) = when (this) {
        LikeFilter.All -> true
        LikeFilter.Liked -> library.isLiked(t)
        LikeFilter.NotLiked -> !library.isLiked(t)
    }

    /** Which tracks the queue keeps, see [setQueueFilter]. */
    val queueFilter get() = LikeFilter.entries.firstOrNull { it.name == prefs.queueFilter.value } ?: LikeFilter.All
    private fun passes(t: Track) = queueFilter.keeps(t)

    /** Which tracks the library, search and playlists show; liked ones are the downloaded ones, so this is what plays on a bad network. */
    val libraryFilter get() = LikeFilter.entries.firstOrNull { it.name == prefs.libraryFilter.value } ?: LikeFilter.All
    fun shows(t: Track) = libraryFilter.keeps(t)
    fun setLibraryFilter(f: LikeFilter) {
        prefs.libraryFilter.set(f.name)
    }

    /** [cat] with only the tracks [libraryFilter] keeps; albums left without tracks are dropped. */
    fun libraryView(cat: Catalog): Catalog {
        val f = libraryFilter
        if (f == LikeFilter.All) return cat
        return Catalog(cat.albums.mapNotNull { a ->
            val kept = a.tracks.filter { f.keeps(it) }
            when (kept.size) {
                0 -> null
                a.tracks.size -> a
                else -> Album(a.id, a.dir, a.title, a.artist, a.year, a.cover, a.added, a.genre).also { it.tracks = kept }
            }
        })
    }

    val albumSort get() = AlbumSort.entries.firstOrNull { it.name == prefs.albumSort.value } ?: AlbumSort.Artist
    private var seed = kotlin.random.Random.nextInt()
    /** A new order for the lists sorted by "Random", made each time it is picked; until then it stays. */
    fun reshuffle() { seed = kotlin.random.Random.nextInt(); version++ }
    /** The place of a track or an album in the random order: its id and the seed, well mixed. */
    fun randomPlace(id: String): Int {
        val x = (id.hashCode() xor seed) * -0x61c88647
        return (x xor (x ushr 15)) * -0x7a143595
    }
    /** The groups picked in Albums and in Tracks, such as decades by year; none shows all. */
    val albumGroups get() = prefs.albumGroups.value.split('|').toSet()
    val trackGroups get() = prefs.trackGroups.value.split('|').toSet()

    fun liked(t: Track): Boolean { version; return library.isLiked(t) }
    /** For "Recently liked": when [t] was liked, 0 for a like with no time known, -1 when it isn't liked. */
    fun likeOrder(t: Track): Long = library.likedAt(t) ?: if (library.isLiked(t)) 0 else -1
    fun downloaded(t: Track): Boolean { version; return library.isDownloaded(t) }
    fun rating(a: Album): Double? { version; return app.ratings.get(a.id) }

    fun setRating(a: Album, rating: Int) {
        app.ratings.set(a.id, rating)
        version++
        app.scope.launch(Dispatchers.IO) { runCatching { app.syncRatings() }.onFailure { AppLog.w("sync", "Ratings sync failed", it) } }
    }

    fun obsessions(): List<Obsession> { version; return app.obsessions.all }
    fun currentObsession(): Obsession? { version; return app.obsessions.current() }

    fun setObsession(t: Track, note: String) { app.obsessions.set(t.id, note); obsessionsChanged() }
    fun removeObsession(o: Obsession) { app.obsessions.remove(o); obsessionsChanged() }

    private fun obsessionsChanged() {
        version++
        app.scope.launch(Dispatchers.IO) { runCatching { app.obsessions.sync(app.b2) }.onFailure { AppLog.w("sync", "Obsessions sync failed", it) } }
    }

    // ---------- queue ----------

    /** The queue as a session for Recently played: where it plays now, here or on the computer that plays it. */
    private fun snapshot(): SavedQueue? {
        val c = controller ?: return null
        if (c.mediaItemCount == 0) return null
        val (index, pos) = remote.at() ?: (c.currentMediaItemIndex to c.currentPosition)
        return SavedQueue(library.queueName.ifEmpty { queueName(queueIds.mapNotNull { app.catalog.value?.byId?.get(it) }) },
            queueIds, index, pos, System.currentTimeMillis(), library.sessionId, library.sessionSource, shuffle, remote.active)
    }

    /** Sets the queue to [q] and its session, without playing; false when none of its tracks are left. */
    private suspend fun load(q: SavedQueue, shuffle: Boolean?): Boolean {
        val c = controller ?: return false
        val cat = app.catalog.value ?: return false
        val items = withContext(Dispatchers.IO) { library.mediaItems(q.ids.mapNotNull { cat.byId[it] }) }
        if (items.isEmpty() || controller !== c) return false
        assistant.stopRadio()
        library.queueSource = q.ids
        library.queueName = q.name
        library.sessionId = q.session
        library.sessionSource = q.source
        if (shuffle != null) prefs.shuffle.set(shuffle)
        // tracks deleted since are dropped, so the index may point elsewhere: find the current one by id
        val at = q.ids.getOrNull(q.index)?.let { id -> items.indexOfFirst { it.mediaId == id } } ?: -1
        c.setMediaItems(items, at.coerceAtLeast(0), if (at >= 0) q.positionMs else 0)
        c.prepare()
        return true
    }

    private fun restore(q: SavedQueue, play: Boolean, shuffle: Boolean? = null) = scope.launch {
        if (load(q, shuffle)) controller?.playWhenReady = play
    }

    /** The queue before the last replacement and whether it was shuffled, for [restoreReplaced]. */
    private var replaced: Pair<SavedQueue, Boolean>? = null

    /** Brings back the queue from before the last replacement; the current one takes its place, so a second call undoes it. */
    fun restoreReplaced(): Boolean {
        val c = controller ?: return false
        val (q, shuffle) = replaced ?: return false
        replaced = snapshot()?.let { it to this.shuffle }
        restore(q, play = true, shuffle = shuffle)
        return true
    }

    /**
     * Replaces the queue; the old one can be brought back from the snackbar. [index] is the tapped
     * track; without it the queue starts at the top. A new queue drops the queue filter. [name] names the queue
     * in Recently played: the album, playlist or search it was started from; [source] is what it can be built from again,
     * see [SavedQueue]. It is a new session: the one before goes to Recently played. It plays where music plays now.
     */
    fun play(tracks: List<Track>, index: Int = -1, shuffled: Boolean = false, positionMs: Long = 0, name: String = queueName(tracks),
             source: String = "") = scope.launch {
        val c = controller ?: return@launch
        if (tracks.isEmpty()) return@launch
        // The queue has no repeats: a playlist can hold a track twice, the queue has it once.
        val unique = tracks.distinctBy { it.id }
        val start = unique.indexOf(tracks[index.coerceIn(0, tracks.size - 1)])
        filterJob?.cancel()
        prefs.queueFilter.set(LikeFilter.All.name)
        val before = snapshot()
        val wasShuffled = shuffle
        assistant.stopRadio()
        // "Shuffle" turns shuffle on, a plain play turns it off: an album started with Play plays in order.
        prefs.shuffle.set(shuffled)
        AppLog.d("ui", "Play ${unique.size} tracks from ${unique.first().album.dir}, start $start, shuffle $shuffled")
        val t0 = SystemClock.elapsedRealtime()
        // Downloaded files are looked up for each track: too slow for the main thread with the whole library.
        val items = withContext(Dispatchers.IO) { library.mediaItems(unique) }
        AppLog.d("ui", "Queue items in ${SystemClock.elapsedRealtime() - t0} ms")
        if (controller !== c) return@launch
        library.queueSource = unique.map { it.id }
        library.queueName = name
        library.sessionId = System.currentTimeMillis()
        library.sessionSource = source
        // Shuffle starts on a downloaded track when there is one: it sounds at once, also on a bad network.
        // The rest follow in random order: the queue is kept in play order.
        val queue = if (!shuffled) items else {
            val first = items.indices.filter { items[it].localConfiguration?.uri?.scheme == "file" }.randomOrNull() ?: items.indices.random()
            listOf(items[first]) + (items.indices - first).shuffled().map { items[it] }
        }
        c.setMediaItems(queue, if (shuffled) 0 else start, if (shuffled) 0 else positionMs)
        c.prepare()
        remote.start(c)
        before?.let(::archive)
        if (before != null && before.ids != unique.map { it.id }) {
            replaced = before to wasShuffled
            if (prefs.undoReplace.value) scope.launch {
                snackbar.currentSnackbarData?.dismiss()
                if (snackbar.showSnackbar("Queue replaced", "Undo", duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
                    restore(before, play = true, shuffle = wasShuffled)
                }
            }
        }
    }

    fun playNext(tracks: List<Track>) = insert(tracks, next = true)

    fun addToEnd(tracks: List<Track>) = insert(tracks, next = false)

    /**
     * Adds [tracks] after the current track or at the end. The queue has no repeats: a track that is already
     * in it moves to the new place. The current track stays where it is and plays on.
     */
    private fun insert(tracks: List<Track>, next: Boolean) = scope.launch {
        val c = controller ?: return@launch
        if (c.mediaItemCount == 0) { play(tracks); return@launch }
        val add = tracks.distinctBy { it.id }.filter { it.id != currentId }
        val ids = add.map { it.id }.toSet()
        val items = withContext(Dispatchers.IO) { library.mediaItems(add.filter { passes(it) }) }
        if (controller !== c) return@launch
        val src = source().filter { it !in ids }
        val at = if (next) src.indexOf(currentId) + 1 else src.size
        library.queueSource = src.take(at) + ids + src.drop(at)
        removeFromPlayer((0 until c.mediaItemCount).filter { c.getMediaItemAt(it).mediaId in ids })
        c.addMediaItems(if (next) c.currentMediaItemIndex + 1 else c.mediaItemCount, items)
    }

    private var lastSwipe = 0L
    fun swipeAllowed(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastSwipe < 700) return false
        lastSwipe = now; return true
    }

    /**
     * Everything that was played or added, before the filter: the filter can be switched back.
     * Without the current track it is stale, e.g. from before an update, and the queue itself is used.
     */
    private fun source() = library.queueSource.takeIf { currentId in it } ?: queueIds

    /** With shuffle on, [source] in play order with the tracks the filter leaves out, so a filter change keeps the order; see [setQueueFilter]. */
    private var shuffledSource = listOf<String>()

    private var filterJob: Job? = null

    /**
     * Keeps only the tracks of [source] that pass [f]; the current track plays on either way. A quick
     * second tap cancels the first one while it still prepares the tracks: both would edit the queue.
     */
    fun setQueueFilter(f: LikeFilter) {
        prefs.queueFilter.set(f.name)
        filterJob?.cancel()
        filterJob = scope.launch { applyQueueFilter() }
    }

    private suspend fun applyQueueFilter() {
        val c = controller ?: return
        val cat = app.catalog.value ?: return
        if (c.mediaItemCount == 0) return
        val cur = c.currentMediaItemIndex
        val src = source()
        library.queueSource = src
        // With shuffle on, the same play order as before; tracks the filter left out before go at random places after the current one.
        val ordered = if (!shuffle) src else {
            val inSrc = src.toSet()
            val sh = keepOrder(queueIds, shuffledSource.filter { it in inSrc }).toMutableList()
            val from = sh.indexOf(currentId) + 1
            (src - sh.toSet()).forEach { sh.add((from..sh.size).random(), it) }
            shuffledSource = sh
            sh
        }
        val at = ordered.indexOf(c.currentMediaItem?.mediaId).takeIf { it >= 0 }
        fun items(ids: List<String>) = library.mediaItems(ids.mapNotNull { cat.byId[it] }.filter { passes(it) })
        val (before, after) = withContext(Dispatchers.IO) {
            if (at == null) emptyList<androidx.media3.common.MediaItem>() to items(ordered)
            else items(ordered.take(at)) to items(ordered.drop(at + 1))
        }
        if (controller !== c || c.currentMediaItemIndex != cur) return
        AppLog.d("ui", "Queue filter ${queueFilter.name}: ${before.size + after.size + 1} of ${src.size} tracks")
        // The current track is not touched, so it doesn't stop.
        c.removeMediaItems(cur + 1, c.mediaItemCount)
        c.removeMediaItems(0, cur)
        c.addMediaItems(0, before)
        c.addMediaItems(after)
    }

    /**
     * [all] with the ids of [kept] in kept's order; every other id stays right before the id that came
     * after it in [all]. Ids of [kept] that are not in [all] are added.
     */
    private fun keepOrder(kept: List<String>, all: List<String>): List<String> {
        val left = kept.groupingBy { it }.eachCount().toMutableMap()
        val groups = HashMap<String, ArrayDeque<List<String>>>()
        var group = mutableListOf<String>()
        for (id in all) {
            if ((left[id] ?: 0) > 0) {
                left[id] = left[id]!! - 1
                groups.getOrPut(id) { ArrayDeque() }.addLast(group)
                group = mutableListOf()
            } else group.add(id)
        }
        return kept.flatMap { (groups[it]?.removeFirstOrNull() ?: emptyList()) + it } + group
    }

    fun moveInQueue(from: Int, to: Int) {
        val id = queueIds.getOrNull(from) ?: return
        queueIds = queueIds.toMutableList().apply { add(to, removeAt(from)) }
        // The filter keeps the move: the track stays after the track it was put after, in either order.
        fun moved(ids: List<String>) = ids.toMutableList().apply {
            remove(id)
            add(queueIds.getOrNull(to - 1)?.let { indexOf(it) + 1 } ?: 0, id)
        }
        library.queueSource = moved(source())
        if (shuffle && shuffledSource.isNotEmpty()) shuffledSource = moved(shuffledSource)
        // The current track moves too when the moved one passes it, which with shuffle on is often.
        currentIndex = when (currentIndex) {
            from -> to
            in from + 1..to -> currentIndex - 1
            in to until from -> currentIndex + 1
            else -> currentIndex
        }
        controller?.moveMediaItem(from, to)
    }

    fun removeFromQueue(index: Int) {
        queueIds.getOrNull(index)?.let { id -> library.queueSource = source().toMutableList().apply { remove(id) } }
        removeFromPlayer(listOf(index))
    }
    fun clearQueue() {
        val before = snapshot() ?: return
        controller?.clearMediaItems()
        library.queueSource = emptyList()
        assistant.stopRadio()
        scope.launch {
            if (snackbar.showSnackbar("Queue cleared", "Undo", duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) restore(before, false)
        }
    }

    /** Recently played, without the current session, see [Sessions]; loaded by [loadRecent], null until then. */
    var recent by mutableStateOf<List<SavedQueue>?>(null)
        private set
    val recentShown get() = recent.orEmpty().filter { it.session != library.sessionId && (library.sessionSource.isEmpty() || it.source != library.sessionSource) }

    /** The last picks of Discover. */
    var suggestions: Suggestions? = null
    /** The last [SoundPicks], with the catalog and the day it is for. */
    var soundPicks: Pair<Pair<Catalog, Long>, SoundPicks>? = null

    fun loadRecent() = scope.launch {
        if (recent == null) recent = withContext(Dispatchers.IO) { app.sessions.cached() }
        runCatching { withContext(Dispatchers.IO) { app.sessions.load() } }
            .onSuccess { recent = it }.onFailure { AppLog.w("sessions", "Recently played load failed", it) }
    }

    private fun archive(q: SavedQueue) = app.sessions.archive(q) { list -> scope.launch { recent = list } }

    fun removeRecent(q: SavedQueue) {
        recent = recent?.minus(q)
        app.sessions.remove(q) { list -> scope.launch { recent = list } }
    }

    /**
     * Goes on with a session from Recently played where it stopped, on the device music plays on now; the current one
     * takes its place there. A big queue kept only in part is built again from its album, playlist or library, a shuffled
     * one with the tracks it played in the same order. [fromStart] plays it anew instead, shuffled again if it was.
     */
    fun resumeRecent(q: SavedQueue, fromStart: Boolean = false) {
        val cat = app.catalog.value ?: return
        val all = sourceTracks(q.source, cat)
        if (fromStart) { play(all ?: q.ids.mapNotNull { cat.byId[it] }, shuffled = q.shuffle, name = q.name, source = q.source); return }
        val full = when {
            all == null || q.total <= q.ids.size -> q
            q.shuffle -> q.ids.toSet().let { known -> q.copy(ids = q.ids + all.map { it.id }.filter { it !in known }.shuffled()) }
            else -> all.map { it.id }.let { ids -> ids.indexOf(q.ids[q.index]).takeIf { it >= 0 }?.let { q.copy(ids = ids, index = it) } ?: q }
        }
        scope.launch {
            val c = controller ?: return@launch
            val before = snapshot()
            filterJob?.cancel()
            prefs.queueFilter.set(LikeFilter.All.name)
            AppLog.d("ui", "Resume ${q.name} (${full.ids.size} tracks) at ${full.index}")
            if (!load(full, q.shuffle)) return@launch
            remote.start(c)
            if (before != null && before.session != q.session) archive(before)
        }
    }

    /** The tracks a session's [SavedQueue.source] names, or null. */
    private fun sourceTracks(source: String, cat: Catalog): List<Track>? = when {
        source.startsWith("album:") -> cat.albums.find { it.id == source.removePrefix("album:") }?.tracks
        source.startsWith("playlist:") -> app.playlists.get(source.removePrefix("playlist:"))?.trackIds?.mapNotNull { cat.byId[it] }
        source == "liked" -> cat.tracks.filter { library.isLiked(it) }
        source == "library" -> cat.tracks
        else -> null
    }?.takeIf { it.isNotEmpty() }

    /** The queue another device played replaces the one here, with its session. */
    fun playTaken(q: SavedQueue, play: Boolean) {
        filterJob?.cancel()
        prefs.queueFilter.set(LikeFilter.All.name)
        // The queue comes in the order it played there; shuffle is only a mark on it.
        restore(q, play = play, shuffle = q.shuffle)
    }

    /** The same queue played on another device as a new session there (the album started again): the session here follows. */
    fun takeSession(q: SavedQueue) {
        library.queueName = q.name
        library.sessionId = q.session
        library.sessionSource = q.source
    }

    // ---------- likes and downloads ----------

    /** Lite streaming: light Opus copies instead of the originals, for a slow network. The queue switches at once. */
    fun toggleLite() {
        val on = !prefs.liteStreaming.value
        prefs.liteStreaming.set(on)
        controller?.sendCustomCommand(LITE, Bundle.EMPTY)
    }

    fun toggleLike(t: Track) = setLiked(listOf(t), !library.isLiked(t))

    fun setLiked(tracks: List<Track>, liked: Boolean) = app.setLiked(tracks, liked)

    fun download(name: String, title: String, tracks: List<Track>) {
        val todo = tracks.filter { !library.isDownloaded(it) }
        if (todo.isEmpty()) { toast("Already downloaded"); return }
        DownloadWorker.enqueue(context, name, title, todo, wifiOnly = prefs.manualWifiOnly.value)
    }

    /** Whether the download folder can be used, see [hasStorageAccess]; checked when the app comes back to the screen. */
    var storageAccess by mutableStateOf(hasStorageAccess(context))

    /** See [ignoresBatteryOptimizations]; checked when the app comes back to the screen. */
    var backgroundDownloads by mutableStateOf(ignoresBatteryOptimizations(context))

    /** On return to the app (all-files access may have been granted) and after the download folder changes. */
    fun moveDownloads() {
        storageAccess = hasStorageAccess(context)
        scope.launch {
            val moved = withContext(Dispatchers.IO) {
                runCatching { library.moveDownloads(app.catalog.value) }.onFailure { AppLog.w("download", "Moving downloads failed", it) }.getOrDefault(true)
            }
            if (moved) version++
        }
    }

    fun deleteDownloads(tracks: List<Track>) {
        scope.launch {
            withContext(Dispatchers.IO) { tracks.forEach { library.deleteDownload(it) } }
            version++
        }
    }

    // ---------- playlists ----------

    fun playlistTracks(p: Playlist, cat: Catalog) = p.trackIds.mapNotNull { cat.byId[it] }

    fun createPlaylist(name: String, tracks: List<Track> = emptyList()): Playlist {
        val p = app.playlists.create(name.trim().ifEmpty { "New playlist" }, tracks.map { it.id })
        version++; syncPlaylists()
        return p
    }

    fun addToPlaylist(p: Playlist, tracks: List<Track>) {
        app.playlists.add(p.id, tracks.map { it.id })
        version++; syncPlaylists()
    }

    fun removeFromPlaylist(p: Playlist, t: Track) = editPlaylist(p.id) { pl -> pl.copy(trackIds = pl.trackIds.filter { it != t.id }) }

    fun editPlaylist(id: String, f: (Playlist) -> Playlist) { app.playlists.update(id, f); version++; syncPlaylists() }
    fun deletePlaylist(id: String) { app.playlists.delete(id); version++; syncPlaylists() }

    fun deleteFromBucket(tracks: List<Track>) = scope.launch {
        runCatching { withContext(Dispatchers.IO) { app.deleteFromBucket(tracks) } }
            .onSuccess { version++ }
            .onFailure { AppLog.e("delete", "Delete from bucket failed", it); toast("Couldn't delete: ${it.message}") }
    }

    /** Android 13+ itself shows what was copied. */
    fun copy(text: String) = context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text))

    /**
     * Sends the track's file itself to another app: a copy of the download, of the player's cache, or of the
     * original from the bucket, under its own file name in cacheDir/share (cleared on the next share).
     */
    fun share(t: Track) = scope.launch {
        val name = t.path.substringAfterLast('/')
        val dir = File(context.cacheDir, "share")
        val file = File(dir, name)
        val ok = runCatching {
            withContext(Dispatchers.IO) {
                dir.deleteRecursively(); dir.mkdirs()
                val local = app.library.offlineFile(t.path)
                when {
                    local.exists() -> local.copyTo(file)
                    app.library.copyFromCache(t.path, file) -> Unit
                    else -> { toast("Downloading $name…"); app.b2.download(Library.MUSIC + t.path, file) }
                }
            }
        }.onFailure { AppLog.e("share", "Share failed: ${t.path}", it); toast("Couldn't share: ${it.message}") }.isSuccess
        if (!ok) return@launch
        val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.').lowercase()) ?: "audio/*"
        val send = Intent(Intent.ACTION_SEND).setType(type)
            .putExtra(Intent.EXTRA_STREAM, FileProvider.getUriForFile(context, "${context.packageName}.files", file))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, null))
    }

    fun saveQueueAsPlaylist() {
        val cat = app.catalog.value ?: return
        val tracks = queueIds.mapNotNull { cat.byId[it] }
        if (tracks.isEmpty()) return
        val first = tracks[currentIndex.coerceIn(0, tracks.size - 1)]
        createPlaylist("Queue: ${first.album.artist}", tracks)
    }

    private var playlistSync: Job? = null

    /** 2 s after the last edit, so that dragging a track uploads once and not on every step; unsent edits stay dirty. */
    private fun syncPlaylists() {
        playlistSync?.cancel()
        playlistSync = scope.launch { delay(2000); syncInBackground { app.playlists.sync(app.b2) } }
    }

    /** Imports Musicolet-style .m3u files; tracks are matched by file name and folder, then by tags. */
    fun importM3u(uris: List<Uri>) = scope.launch {
        val cat = app.catalog.value ?: return@launch
        val result = withContext(Dispatchers.IO) {
            val m3u = M3uMatcher(cat)
            uris.map { uri ->
                val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }?.substringBeforeLast('.') ?: "Imported"
                val text = context.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
                val (ids, missed) = m3u.match(text)
                app.playlists.create(name, ids.distinct())
                Triple(name, ids.size, missed)
            }
        }
        version++; syncPlaylists()
        AppLog.i("m3u", "Imported " + result.joinToString { (n, ok, miss) -> "$n: $ok found, $miss missing" })
        toast(result.joinToString("; ") { (n, ok, miss) -> "$n: $ok tracks" + if (miss > 0) ", $miss not found" else "" })
    }

    // ---------- Last.fm ----------

    fun lastFmLogin(apiKey: String, secret: String, user: String, password: String) = scope.launch {
        app.lastFm.apiKey = apiKey; app.lastFm.secret = secret
        val err = withContext(Dispatchers.IO) { runCatching { app.lastFm.login(user, password) }.exceptionOrNull() }
        version++
        if (err != null) AppLog.w("lastfm", "Login failed", err) else AppLog.i("lastfm", "Connected")
        toast(if (err == null) "Connected to Last.fm as ${app.lastFm.user}" else err.message ?: "Last.fm login failed")
    }

    fun lastFmLogout() { app.lastFm.logout(); version++ }

    companion object { const val UPDATING = "Updating library…"; const val SYNC_FAILED = "Sync failed: " }

    // ---------- sync and catalog ----------

    private fun syncInBackground(block: () -> Unit) = scope.launch {
        val err = withContext(Dispatchers.IO) { runCatching(block).exceptionOrNull() }
        if (err is B2.ReadOnlyKey) AppLog.i("sync", "Read-only B2 key: local changes are not uploaded")
        else if (err != null && isNetworkError(err)) { offline = true; AppLog.i("sync", "Offline: ${err.message}") }
        else if (err != null) { status = SYNC_FAILED + err.message; AppLog.w("sync", "Sync failed", err) }
        else if (status?.startsWith(SYNC_FAILED) == true) status = null
    }

    fun toast(s: String) {
        scope.launch { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(s, duration = SnackbarDuration.Short) }
    }

    fun refreshCatalog() = scope.launch {
        if (!app.b2.settings.complete) return@launch
        status = UPDATING
        val err = try { app.refreshCatalog(); version++; null } catch (e: Exception) { e }
        status = null
        offline = err != null && isNetworkError(err)
        if (offline) { AppLog.i("catalog", "Offline: ${err?.message}"); return@launch }
        if (err != null) { AppLog.e("catalog", "Library update failed", err); status = "Couldn't load the library: ${err.message}"; return@launch }
        // Likes, playlists and history sync after the library is already usable.
        val syncStarted = System.currentTimeMillis()
        syncInBackground {
            app.applyRenames()
            app.syncLikes()
            app.ratings.sync(app.b2)
            app.playlists.sync(app.b2)
            app.history.sync(app.b2)
            app.obsessions.sync(app.b2)
            runCatching { app.lastFm.flush() }
            AppLog.i("sync", "Likes, ratings, playlists, history and obsessions synced in ${System.currentTimeMillis() - syncStarted} ms")
        }.join()
        withContext(Dispatchers.IO) { runCatching { app.refreshSound() }.onFailure { AppLog.i("sound", "Not loaded: ${it.message}") } }
        withContext(Dispatchers.IO) { runCatching { app.downloadMissingLiked() }.onFailure { AppLog.w("download", "Liked downloads check failed", it) } }
        version++
    }
}

/** No connection, DNS or a dropped connection ("unexpected end of stream"), as opposed to an error from B2 itself. */
fun isNetworkError(e: Throwable) = generateSequence(e) { it.cause }.any {
    it is UnknownHostException || it is SocketException || it is InterruptedIOException || it is EOFException || it is SSLException
}

/** Play, preparing first: a queue restored at start is left unprepared until it is played. */
fun Player.resume() { if (playbackState == Player.STATE_IDLE) prepare(); play() }

fun formatSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%d MB".format(bytes shr 20)
    else -> "%d KB".format(bytes shr 10)
}

/** A name for a queue started without one, such as a selection: its album or artist when it has one. */
fun queueName(tracks: List<Track>): String = when {
    tracks.isEmpty() -> "Queue"
    tracks.all { it.album == tracks[0].album } -> tracks[0].album.title
    tracks.all { it.album.artist == tracks[0].album.artist } -> tracks[0].album.artist
    else -> if (tracks.size == 1) "1 track" else "${tracks.size} tracks"
}

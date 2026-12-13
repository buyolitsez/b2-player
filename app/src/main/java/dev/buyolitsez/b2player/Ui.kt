package dev.buyolitsez.b2player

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
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import kotlin.math.abs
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
enum class LibrarySection { Tracks, Albums, Artists, Genres, Folders }

/** Which tracks the queue (see [Ui.setQueueFilter]) and the library (see [Ui.libraryFilter]) keep. */
enum class LikeFilter(val title: String) { All("All"), Liked("Liked"), NotLiked("Not liked") }

enum class AlbumSort(val title: String) { Artist("By artist"), Recent("Recently added"), Liked("Recently liked"), Rating("By rating") }

enum class TrackSort(val title: String) {
    Artist("By artist"), Recent("Recently added"), Liked("Recently liked"), Title("By title"), Album("By album"), Year("By year"), Length("By length"),
}

/** Orders a screen's tracks can be listed in, picked in its ⋯ menu; [Own] is the order of the album, playlist or folder. */
enum class ListSort(val title: String) {
    Own("Default"), Title("Title"), Artist("Artist"), Album("Album"), Year("Year"), Length("Length"), Added("Recently added"), Liked("Recently liked"),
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
    var shuffle by mutableStateOf(false)
    var repeat by mutableIntStateOf(Player.REPEAT_MODE_OFF)
    var nextId by mutableStateOf<String?>(null)
    /** Queue indices in play order: the shuffle order when shuffle is on. */
    var playOrder by mutableStateOf(listOf<Int>())
    /** The queue and play order [moveInQueue] expects, see [sync]. */
    private var movedOrder: Pair<List<String>, List<Int>>? = null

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

    /**
     * After a removal with shuffle on, the controller shows the rest of the queue in queue order until the player's
     * order arrives, about 100 ms later. The rows would jump there and back, and the queue list kept blank rows.
     */
    private fun removeFromPlayer(gone: List<Int>) {
        val c = controller ?: return
        if (shuffle && playOrder.size == queueIds.size) {
            val kept = queueIds.indices - gone.toSet()
            val newIndex = kept.withIndex().associate { (j, i) -> i to j }
            movedOrder = kept.map { queueIds[it] } to playOrder.mapNotNull { newIndex[it] }
        }
        gone.sortedDescending().forEach { c.removeMediaItem(it) }
    }

    /**
     * [events] null reads everything. The queue and its play order are read again only when they change:
     * with the whole library queued that takes tens of ms, and a track change brings several events.
     */
    fun sync(p: Player, events: Player.Events? = null) {
        currentId = p.currentMediaItem?.mediaId
        currentIndex = p.currentMediaItemIndex
        val queueChanged = events == null ||
            events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)
        if (queueChanged) queueIds = (0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId }
        playing = p.isPlaying || (p.playWhenReady && p.playbackState == Player.STATE_BUFFERING)
        if (playing) pausedOn = null
        // Played here some other way than [resume] (the notification, say), or moved off the other device's track.
        if (playing && queueIds == takenIds) remoteAt()?.let { (i, pos) -> p.seekTo(i, pos) }
        // A skip here while a computer plays: it plays that track there.
        val r = remote
        if (!playing && r != null && queueIds == takenIds && currentIndex != remoteIndex) send(r.device, p, p.currentPosition)
        if (playing || queueIds == takenIds && currentIndex != remoteIndex) remote = null
        shuffle = p.shuffleModeEnabled
        repeat = p.repeatMode
        nextId = p.nextMediaItemIndex.takeIf { it >= 0 }?.let { p.getMediaItemAt(it).mediaId }
        if (queueChanged) syncOrder(p)
        assistant.moreRadio()
    }

    private fun syncOrder(p: Player) {
        val tl = p.currentTimeline
        val order = if (!p.shuffleModeEnabled || tl.isEmpty) queueIds.indices.toList()
        else generateSequence(tl.getFirstWindowIndex(true).takeIf { it != C.INDEX_UNSET }) {
            tl.getNextWindowIndex(it, Player.REPEAT_MODE_OFF, true).takeIf { i -> i != C.INDEX_UNSET }
        }.toList().takeIf { it.size == queueIds.size } ?: queueIds.indices.toList()
        // After a move the controller shows the moved track at a random place in the play order until the
        // player's order arrives; a dragged row would jump there and back.
        val moved = movedOrder?.takeIf { it.first == queueIds && p.shuffleModeEnabled }
        if (moved == null || moved.second == order) movedOrder = null
        playOrder = moved?.second ?: order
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
        if (tab == Tab.Search && query.isNotEmpty()) { query = ""; return true }
        if (tab != startTab()) { tab = startTab(); return true }
        return false
    }
    fun selectTab(t: Tab) {
        returnTo = null; selection = emptyList()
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

    // ---------- queue ----------

    private fun snapshot(): SavedQueue? {
        val c = controller ?: return null
        if (c.mediaItemCount == 0) return null
        return SavedQueue(library.queueName.ifEmpty { queueName(queueIds.mapNotNull { app.catalog.value?.byId?.get(it) }) },
            queueIds, c.currentMediaItemIndex, c.currentPosition, System.currentTimeMillis())
    }

    private fun restore(q: SavedQueue, play: Boolean, shuffle: Boolean? = null) = scope.launch {
        val c = controller ?: return@launch
        val cat = app.catalog.value ?: return@launch
        val items = withContext(Dispatchers.IO) { library.mediaItems(q.ids.mapNotNull { cat.byId[it] }) }
        if (items.isEmpty() || controller !== c) return@launch
        assistant.stopRadio()
        library.queueSource = q.ids
        library.queueName = q.name
        if (shuffle != null) c.shuffleModeEnabled = shuffle
        c.setMediaItems(items, q.index.coerceIn(0, items.size - 1), q.positionMs)
        c.playWhenReady = play
        c.prepare()
    }

    /** The queue before the last replacement and whether it was shuffled, for [restoreReplaced]. */
    private var replaced: Pair<SavedQueue, Boolean>? = null

    /** Brings back the queue from before the last replacement; the current one takes its place, so a second call undoes it. */
    fun restoreReplaced(): Boolean {
        val c = controller ?: return false
        val (q, shuffle) = replaced ?: return false
        replaced = snapshot()?.let { it to c.shuffleModeEnabled }
        restore(q, play = true, shuffle = shuffle)
        return true
    }

    /**
     * Replaces the queue; the old one can be brought back from the snackbar. [index] is the tapped
     * track; without it the queue starts at the top. A new queue drops the queue filter. [name] names the queue
     * in the saved queues: the album, playlist or search it was started from.
     */
    fun play(tracks: List<Track>, index: Int = -1, shuffled: Boolean = false, positionMs: Long = 0, name: String = queueName(tracks)) = scope.launch {
        val c = controller ?: return@launch
        if (tracks.isEmpty()) return@launch
        filterJob?.cancel()
        prefs.queueFilter.set(LikeFilter.All.name)
        val start = index.coerceIn(0, tracks.size - 1)
        val before = snapshot()
        val wasShuffled = c.shuffleModeEnabled
        assistant.stopRadio()
        // "Shuffle" turns shuffle on, a plain play turns it off: an album started with Play plays in order.
        c.shuffleModeEnabled = shuffled
        AppLog.d("ui", "Play ${tracks.size} tracks from ${tracks.first().album.dir}, start $start, shuffle $shuffled")
        val t0 = SystemClock.elapsedRealtime()
        // Downloaded files are looked up for each track: too slow for the main thread with the whole library.
        val items = withContext(Dispatchers.IO) { library.mediaItems(tracks) }
        AppLog.d("ui", "Queue items in ${SystemClock.elapsedRealtime() - t0} ms")
        if (controller !== c) return@launch
        library.queueSource = tracks.map { it.id }
        library.queueName = name
        // Shuffle starts on a downloaded track when there is one: it sounds at once, also on a bad network.
        val first = if (!shuffled) start
            else items.indices.filter { items[it].localConfiguration?.uri?.scheme == "file" }.randomOrNull() ?: tracks.indices.random()
        c.setMediaItems(items, first, if (shuffled) 0 else positionMs)
        c.prepare(); c.play()
        if (before != null && before.ids != tracks.map { it.id }) {
            replaced = before to wasShuffled
            if (prefs.undoReplace.value) scope.launch {
                snackbar.currentSnackbarData?.dismiss()
                if (snackbar.showSnackbar("Queue replaced", "Undo", duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
                    restore(before, play = true, shuffle = wasShuffled)
                }
            }
        }
    }

    fun playNext(tracks: List<Track>) = scope.launch {
        val c = controller ?: return@launch
        if (c.mediaItemCount == 0) { play(tracks); return@launch }
        val items = withContext(Dispatchers.IO) { library.mediaItems(tracks.filter { passes(it) }) }
        if (controller !== c) return@launch
        val src = source()
        val at = src.indexOf(currentId) + 1
        library.queueSource = src.take(at) + tracks.map { it.id } + src.drop(at)
        c.addMediaItems(c.currentMediaItemIndex + 1, items)
    }

    fun addToEnd(tracks: List<Track>) = scope.launch {
        val c = controller ?: return@launch
        if (c.mediaItemCount == 0) { play(tracks); return@launch }
        val items = withContext(Dispatchers.IO) { library.mediaItems(tracks.filter { passes(it) }) }
        if (controller !== c) return@launch
        library.queueSource = source() + tracks.map { it.id }
        c.addMediaItems(items)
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

    /** With shuffle on, [source] in play order, so a filter change keeps the order; see [setQueueFilter]. */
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
        val at = src.indexOf(c.currentMediaItem?.mediaId).takeIf { it >= 0 }
        fun items(ids: List<String>) = library.mediaItems(ids.mapNotNull { cat.byId[it] }.filter { passes(it) })
        val (before, after) = withContext(Dispatchers.IO) {
            if (at == null) emptyList<androidx.media3.common.MediaItem>() to items(src)
            else items(src.take(at)) to items(src.drop(at + 1))
        }
        if (controller !== c || c.currentMediaItemIndex != cur) return
        AppLog.d("ui", "Queue filter ${queueFilter.name}: ${before.size + after.size + 1} of ${src.size} tracks")
        // With shuffle on, the same play order as before; tracks the filter left out before go at random places after the current one.
        val order = if (!c.shuffleModeEnabled) null else {
            val inSrc = src.toSet()
            val sh = keepOrder(playOrder.map { queueIds[it] }, shuffledSource.filter { it in inSrc }).toMutableList()
            val from = sh.indexOf(currentId) + 1
            (src - sh.toSet()).forEach { sh.add((from..sh.size).random(), it) }
            shuffledSource = sh
            val indices = (before + after).withIndex().groupBy({ it.value.mediaId }, { if (it.index < before.size) it.index else it.index + 1 })
                .mapValues { it.value.toMutableList() }.toMutableMap()
            indices[currentId ?: ""] = mutableListOf(before.size)
            sh.mapNotNull { indices[it]?.removeFirstOrNull() }.takeIf { it.size == before.size + after.size + 1 }
        }
        // The current track is not touched, so it doesn't stop.
        c.removeMediaItems(cur + 1, c.mediaItemCount)
        c.removeMediaItems(0, cur)
        c.addMediaItems(0, before)
        c.addMediaItems(after)
        if (order != null) {
            val ids = before.map { it.mediaId } + c.currentMediaItem?.mediaId + after.map { it.mediaId }
            c.sendCustomCommand(SHUFFLE_ORDER, Bundle().apply {
                putIntArray("order", order.toIntArray())
                putInt("ids", ids.hashCode())
            })
            // Until the player's order arrives the controller has the queue in queue order: a quick next tap
            // would take that for the play order and unshuffle the queue, and the rows would jump there and back.
            movedOrder = ids.filterNotNull() to order
            if (queueIds == movedOrder?.first) playOrder = order
        }
        // A new shuffle order with the current track first; added tracks would otherwise go in order.
        else if (c.shuffleModeEnabled) { c.shuffleModeEnabled = false; c.shuffleModeEnabled = true }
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

    /** With shuffle on, the moved track plays right after the track above it at [to], see [moveInOrder]. */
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
        if (shuffle && playOrder.size == queueIds.size) {
            playOrder = moveInOrder(playOrder, from, to)
            movedOrder = queueIds to playOrder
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

    fun putQueueAside() {
        val q = snapshot() ?: return
        library.savedQueues = listOf(q) + library.savedQueues.take(9)
        version++
    }

    fun resumeSaved(i: Int) {
        val list = library.savedQueues.toMutableList()
        val q = list.removeAt(i)
        snapshot()?.let { list.add(0, it) }
        library.savedQueues = list.take(10)
        version++
        restore(q, play = true)
    }

    /**
     * Takes over what the other device played, paused, so Play goes on from there: its queue with the tracks
     * played before, the track and the position. A different queue here goes to the saved queues first,
     * unless it came from the last take-over itself.
     */
    fun takeOver(h: Handoff) {
        // The computer sent away from (Arch, when Mac was picked): its pause does not hide that the other one plays.
        if (!h.playing && h.device == app.handoffs.stopping && h.device != active && System.currentTimeMillis() - app.handoffs.sentAt < 60_000) {
            AppLog.d("handoff", "Ignored the pause of ${h.device}, which stopped for $active")
            app.handoffs.taken(h)
            return
        }
        if (h.device == sending) { sending = null; handoffNote = null }
        if (h.playing) pausedOn = null
        val c = controller ?: return
        val byId = app.catalog.value?.byId ?: return
        val t = byId[h.trackId] ?: return
        if (playing) {
            // Played on here from cmus a moment ago, and it wrote over that (its next track began): it is told again to stop.
            if (h.playing && h.from != "phone" && h.device == app.handoffs.stopping && System.currentTimeMillis() - app.handoffs.sentAt < 30_000) {
                app.handoffs.from = h.device
                app.handoffs.write(app.b2, c.playedIds(), c.upcomingIds(), c.currentPosition, true)
            }
            // Sent from here to cmus, which plays now: the phone stops without writing over that.
            if (h.from != "phone" || !h.playing) return
            app.handoffs.quiet = true
            c.pause()
        }
        app.handoffs.taken(h)
        val past = h.past.filter { it in byId }
        val ids = past + h.queue.filter { it in byId }
        val live = remoteAt(h)
        // Sent here from cmus a moment ago: plays on at once.
        val play = h.to == "phone" && System.currentTimeMillis() - h.time < 10 * 60_000
        if (play) app.handoffs.from = h.device
        val (index, pos) = live ?: (past.size to h.positionNow((t.duration * 1000).toLong()))
        remote = h.takeIf { live != null }
        remoteIndex = index
        AppLog.d("ui", "Take over ${ids.size} tracks from ${h.device} at $index${if (live != null) ", playing" else ""}")
        if (!c.shuffleModeEnabled && ids == queueIds) {
            takenIds = ids
            // While it plays the position moves on by itself here, so only a new track needs a seek.
            if (c.currentMediaItemIndex != index || live == null && abs(c.currentPosition - pos) > 1000) c.seekTo(index, pos)
            if (play) c.play()
            return
        }
        val taken = takenIds
        takenIds = ids
        if (queueIds != taken) snapshot()?.let { cur -> library.savedQueues = (listOf(cur) + library.savedQueues).take(10); version++ }
        filterJob?.cancel()
        prefs.queueFilter.set(LikeFilter.All.name)
        // The queue comes in the order it played there, so shuffle would only scramble it.
        restore(SavedQueue("From ${h.device.replaceFirstChar(Char::uppercase)}", ids, index, pos), play = play, shuffle = false)
    }

    /**
     * Plays on [device] ("phone", "mac" or "arch") from this spot, with this queue, like Spotify Connect. A computer
     * plays it in cmus; the device that played before (the phone, or the computer shown playing) goes on until
     * it does, then stops.
     */
    fun playOn(device: String) {
        val c = controller ?: return
        val r = remote
        if (device == active) return
        if (device == "phone") { pausedOn = null; sending = null; handoffNote = null; resume(c); return }
        AppLog.d("ui", "Play on $device")
        // from one computer to the other: the first stops once the second plays
        if (r != null) app.handoffs.from = r.device
        app.handoffs.write(app.b2, c.playedIds(), c.upcomingIds(), position(c), r != null || playing, to = device)
        await(device, "Starting on ${device.replaceFirstChar(Char::uppercase)}…")
    }

    /**
     * Play and pause as in Spotify Connect: while a computer plays, or was paused from here, they act there;
     * else on this phone.
     */
    fun togglePlay(c: Player) {
        val on = remote?.device ?: sending
        val paused = pausedOn
        when {
            playing -> c.pause()
            on != null -> send(on, c, position(c), "pause")
            paused != null -> send(paused, c, c.currentPosition)
            else -> resume(c)
        }
    }

    /** A seek while a computer plays goes there too. */
    fun seek(c: Player, positionMs: Long) {
        c.seekTo(positionMs)
        remote?.let { send(it.device, c, positionMs) }
    }

    /**
     * Has cmus on [device] play this queue from this track and position, or pause. Written as not playing,
     * so cmus starts at that very spot.
     */
    private fun send(device: String, c: Player, positionMs: Long, action: String? = null) {
        AppLog.d("ui", "${action ?: "Play"} on $device")
        remote = null
        app.handoffs.write(app.b2, c.playedIds(), c.upcomingIds(), positionMs, false, to = device, action = action)
        if (action == "pause") { pausedOn = device; sending = null; handoffNote = null; return }
        await(device, null)
    }

    /** Shows [note] until [device] writes that it plays, and says so if it doesn't in 30 s. */
    private fun await(device: String, note: String?) {
        pausedOn = null
        sending = device
        handoffNote = note
        scope.launch {
            delay(30_000)
            if (sending != device) return@launch
            sending = null
            handoffNote = "${device.replaceFirstChar(Char::uppercase)} didn't answer. Is cmus open there?"
            delay(10_000)
            handoffNote = null
        }
    }

    /** The computer asked to play, until it writes that it plays. */
    var sending by mutableStateOf<String?>(null)
        private set

    /** The computer paused from here: Play goes on there, as Spotify keeps the device it played on. */
    var pausedOn by mutableStateOf<String?>(null)
        private set

    /** Music plays here or on the computer Play and Pause act on: the button shows Pause. */
    val soundOn get() = playing || remote != null || sending != null

    /** Where Play, Pause, the skips and seeks act: a computer that plays, is about to or was paused from here, else "phone". */
    val active get() = remote?.device ?: sending ?: pausedOn ?: "phone"

    /** "Starting on Mac…" while [sending], then whether it failed. */
    var handoffNote by mutableStateOf<String?>(null)

    /**
     * What the other device plays while this phone does not. The paused queue here shows its track, and the
     * position moves on from what it wrote, into the next tracks too, so nothing waits for its next write.
     */
    var remote by mutableStateOf<Handoff?>(null)
    /** The queue index [remote] was last shown at, to tell a skip here from its own moving on. */
    private var remoteIndex = -1

    /**
     * Where the other device is now in the taken-over queue: the index and position. Null well past the end
     * of the written track with nothing written since: it stopped without saying so (cmus quit while playing).
     */
    fun remoteAt(h: Handoff? = remote): Pair<Int, Long>? {
        if (h == null || !h.playing) return null
        val byId = app.catalog.value?.byId ?: return null
        val queue = h.queue.mapNotNull { byId[it] }
        if (queue.firstOrNull()?.id != h.trackId) return null
        var pos = h.positionMs + (System.currentTimeMillis() - h.time).coerceAtLeast(0)
        if (pos > queue[0].duration * 1000 + 30_000) return null
        var i = h.past.count { it in byId }
        for (t in queue) {
            val d = (t.duration * 1000).toLong()
            if (pos < d) return i to pos
            pos -= d
            i++
        }
        return null
    }

    /** The position to show: the other device's while it plays, else this player's. */
    fun position(c: Player): Long = remoteAt()?.second ?: c.currentPosition

    /** Keeps the paused queue on the other device's track while it plays; lets go when it stops. */
    suspend fun followRemote() {
        while (remote != null) {
            val c = controller ?: return
            val at = remoteAt()
            if (at == null) { remote = null; return }
            if (queueIds == takenIds && at.first != remoteIndex) { remoteIndex = at.first; c.seekTo(at.first, at.second) }
            delay(250)
        }
    }

    /** Play here, from where the other device has got to. */
    fun resume(c: Player) {
        if (queueIds == takenIds) remoteAt()?.let { (i, pos) -> c.seekTo(i, pos) }
        // cmus stops once it sees the phone play
        remote?.let { if (it.playing) app.handoffs.from = it.device }
        remote = null
        c.resume()
    }

    /**
     * When to look at what the other device plays next: a moment after its track ends while it plays, so the
     * next one shows at once, and at least every 10 s for a pause or a skip there; every 5 s while nothing plays, for a queue sent here from cmus,
     * and once a minute while this phone plays.
     */
    fun nextHandoffCheck(last: Long): Long {
        // sent to cmus or taken from it a moment ago: its answer shows at once
        if (System.currentTimeMillis() - app.handoffs.sentAt < 30_000) return last + 1000
        if (playing) return last + 60_000
        val (i, pos) = remoteAt() ?: return last + 5_000
        val t = queueIds.getOrNull(i)?.let { app.catalog.value?.byId?.get(it) } ?: return last + 10_000
        val end = System.currentTimeMillis() + (t.duration * 1000).toLong() - pos + 2500
        return if (end > last) minOf(end, last + 10_000) else last + 10_000
    }

    /** The queue of the last take-over, so cmus moving through albums does not fill the saved queues. */
    private var takenIds: List<String>? = null

    fun renameSaved(i: Int, name: String) {
        library.savedQueues = library.savedQueues.toMutableList().apply { this[i] = this[i].copy(name = name) }
        version++
    }

    fun deleteSaved(i: Int) {
        library.savedQueues = library.savedQueues.toMutableList().apply { removeAt(i) }
        version++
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
            runCatching { app.lastFm.flush() }
            AppLog.i("sync", "Likes, ratings, playlists and history synced in ${System.currentTimeMillis() - syncStarted} ms")
        }.join()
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

package dev.buyolitsez.b2player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale

/** The lists of Discover, in the order of the screen. */
enum class Pick(val title: String) {
    Fresh("New, not played yet"),
    Started("Started, not finished"),
    MightLike("Albums you might like"),
    Loved("Rated 8 and up, not played lately"),
    Unheard("Unheard, by artists you rated high"),
    Others("Unheard, by other artists"),
    Likes("Liked, not played lately"),
    Similar("Sounds like"),
}

private fun Suggestions.albums(p: Pick, bySound: SoundPicks?) = when (p) {
    Pick.Fresh -> fresh
    Pick.Started -> started
    Pick.MightLike -> bySound?.mightLike.orEmpty()
    Pick.Loved -> loved
    Pick.Unheard -> unheard
    Pick.Others -> others
    Pick.Likes, Pick.Similar -> emptyList()
}

/**
 * Worked out off the main thread, the first time too: it goes through the library and the whole history.
 * Coming back shows the last picks at once.
 */
@UnstableApi
@Composable
private fun suggestions(ui: Ui, cat: Catalog): Suggestions? {
    val day = LocalDate.now().toEpochDay()
    return produceState(ui.suggestions, cat, ui.version, day) {
        value = withContext(Dispatchers.Default) {
            suggest(cat, ui.app.history.all(), ui.library::isLiked, { ui.app.ratings.get(it.id) }, System.currentTimeMillis(), day)
        }
        ui.suggestions = value
    }.value
}

/** An unliked track leaves at once, without waiting for [suggestions] to be worked out again. */
@UnstableApi
@Composable
private fun stillLiked(ui: Ui, s: Suggestions) = remember(s, ui.version) { s.likes.filter { ui.liked(it) } }

/** The lists of Discover that need sound.bin: [soundsLike] and [mightLike]. */
class SoundPicks(val similar: Pair<Album, List<Track>>?, val mightLike: List<Album>)

/** [SoundPicks] on their own, so the other lists don't wait for sound.bin. They stay as they are while the app runs that day. */
@UnstableApi
@Composable
private fun soundPicks(ui: Ui, cat: Catalog): SoundPicks? {
    val day = LocalDate.now().toEpochDay()
    return produceState(ui.soundPicks?.second, cat, day) {
        if (ui.soundPicks?.first != cat to day) {
            val sound = ui.app.sound()
            // Without sound.bin, which may still be on its way, the next opening tries again.
            if (sound != null) {
                val picks = withContext(Dispatchers.Default) {
                    val plays = ui.app.history.all()
                    SoundPicks(soundsLike(cat, plays, sound, System.currentTimeMillis(), day), mightLike(cat, plays, { ui.app.ratings.get(it.id) }, sound, day))
                }
                ui.soundPicks = (cat to day) to picks
            }
        }
        value = ui.soundPicks?.second
    }.value
}

/** The Discover section of the Library: music that is there but hasn't been played lately, in another order every day. */
@UnstableApi
@Composable
fun DiscoverTab(ui: Ui, cat: Catalog) {
    val s = suggestions(ui, cat) ?: return
    val likes = stillLiked(ui, s)
    val bySound = soundPicks(ui, cat)
    val similar = bySound?.similar
    LazyColumn(contentPadding = listPadding()) {
        if (Pick.entries.all { s.albums(it, bySound).isEmpty() } && likes.isEmpty() && similar == null) item { Note("Nothing to suggest today") }
        Pick.entries.forEach { p ->
            val albums = s.albums(p, bySound)
            if (albums.isNotEmpty()) item(key = p) { AlbumsRow(ui, p, albums) }
        }
        tracks(ui, Pick.Likes, Pick.Likes.title, LIKES, likes)
        if (similar != null) "Sounds like ${similar.first.title}".let { tracks(ui, Pick.Similar, it, it, similar.second) }
    }
}

/** The whole list of a section of Discover. */
@UnstableApi
@Composable
fun DiscoverScreen(ui: Ui, cat: Catalog, pick: Pick) {
    val s = suggestions(ui, cat) ?: return
    val likes = stillLiked(ui, s)
    val bySound = soundPicks(ui, cat)
    var q by rememberSaveable { mutableStateOf("") }
    val fq = remember(q) { Query(q) }
    val nothing = if (q.isBlank()) "Nothing here today" else "Nothing found for “${q.trim()}”"
    Column {
        FilterField(ui, q) { q = it }
        if (pick == Pick.Likes || pick == Pick.Similar) {
            val similar = bySound?.similar
            val title = if (pick == Pick.Likes) pick.title else "${pick.title} ${similar?.first?.title.orEmpty()}"
            val name = if (pick == Pick.Likes) LIKES else title
            val all = if (pick == Pick.Likes) likes else similar?.second.orEmpty()
            val order = rememberTrackListOrder()
            val shown = remember(all, fq, order.sort, order.reversed, ui.version) { order.apply(ui, all).filterBy(fq) { it.searchKey } }
            LazyColumn(contentPadding = listPadding()) {
                item {
                    ScreenTitle(title)
                    Box(Modifier.padding(horizontal = 20.dp)) { PlayButtons(ui, "discover:$pick", name, shown, count = true, order = order) }
                }
                if (shown.isEmpty()) item { Note(nothing) }
                itemsIndexed(shown, key = { _, t -> t.id }) { i, t -> TrackRow(ui, t, showCover = true, onClick = { ui.play(shown, i, name = name) }, unlikeButton = pick == Pick.Likes) }
            }
        } else {
            val albums = s.albums(pick, bySound)
            val shown = remember(albums, fq) { albums.filterBy(fq) { it.searchKey } }
            val tracks = remember(shown) { shown.flatMap { it.tracks } }
            AlbumGrid(ui, shown, nothing, header = {
                Column {
                    ScreenTitle(pick.title, modifier = Modifier)
                    Text(plural(shown.size, "album"), style = MaterialTheme.typography.bodyMedium, color = Muted)
                    PlayButtons(ui, "discover:$pick", pick.title, tracks, count = true)
                }
            })
        }
    }
}

/** The queue's name in Recently played. */
private const val LIKES = "Forgotten likes"
private const val ROW = 12
private const val TRACKS = 5

/** The title of a section; a tap opens its whole list. */
@UnstableApi
@Composable
private fun PickTitle(ui: Ui, pick: Pick, title: String, count: Int, play: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().padding(top = 16.dp).clickable { ui.open(Screen.DiscoverView(pick)) }.padding(start = 20.dp, end = 12.dp).height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            Text("%,d".format(Locale.ENGLISH, count), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall, color = Muted)
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Show all", tint = Muted)
        }
        if (play != null) SmallIcon(Icons.Default.PlayArrow, MaterialTheme.colorScheme.primary, 24.dp, description = "Play all", onClick = play)
    }
}

/** A row of covers to scroll sideways; one that doesn't have them all ends with a tile that opens the whole list. */
@UnstableApi
@Composable
private fun AlbumsRow(ui: Ui, pick: Pick, albums: List<Album>) = Column {
    PickTitle(ui, pick, pick.title, albums.size)
    LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(albums.take(ROW), key = { it.id }) { AlbumCard(ui, it, it.artist, Modifier.width(132.dp)) }
        if (albums.size > ROW) item {
            Box(Modifier.size(132.dp).clip(RoundedCornerShape(6.dp)).background(Gray2).clickable { ui.open(Screen.DiscoverView(pick)) }, Alignment.Center) {
                Text("Show all", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** The first tracks of a list under its title; a tap on one plays the whole list from it, as [name]. */
@UnstableApi
private fun LazyListScope.tracks(ui: Ui, pick: Pick, title: String, name: String, list: List<Track>) {
    if (list.isEmpty()) return
    item(key = pick) { PickTitle(ui, pick, title, list.size) { ui.play(list, name = name) } }
    itemsIndexed(list.take(TRACKS), key = { _, t -> "$pick ${t.id}" }) { i, t ->
        TrackRow(ui, t, showCover = true, onClick = { ui.play(list, i, name = name) }, unlikeButton = pick == Pick.Likes)
    }
}

/** Tracks of other albums that sound like [track]. */
@UnstableApi
@Composable
fun SimilarScreen(ui: Ui, cat: Catalog, track: Track) {
    val similar by produceState<List<Track>?>(null, cat, track) {
        val sound = ui.app.sound()
        value = withContext(Dispatchers.Default) {
            sound?.closest(listOf(track), cat.tracks.filter { it.album.id != track.album.id })?.perArtist(2)?.take(30).orEmpty()
        }
    }
    val found = similar ?: return
    if (found.isEmpty()) return Placeholder("This track hasn't been analyzed yet")
    val name = "Similar to ${track.title}"
    val all = remember(found) { listOf(track) + found }
    LazyColumn(contentPadding = listPadding()) {
        item { Box(Modifier.padding(horizontal = 20.dp)) { PlayButtons(ui, "similar:${track.id}", name, all, count = true) } }
        itemsIndexed(all, key = { _, t -> t.id }) { i, t -> TrackRow(ui, t, showCover = true, onClick = { ui.play(all, i, name = name) }) }
    }
}

/** Albums of other artists that sound like [album]. */
@UnstableApi
@Composable
fun SimilarAlbumsScreen(ui: Ui, cat: Catalog, album: Album) {
    val similar by produceState<List<Album>?>(null, cat, album) {
        val sound = ui.app.sound()
        value = withContext(Dispatchers.Default) {
            // The album as in the whole catalog: the one it was opened from may have only the liked tracks.
            val seeds = (cat.albums.find { it.id == album.id } ?: album).tracks
            sound?.closestGroups(seeds, cat.albums.filter { !it.artist.equals(album.artist, ignoreCase = true) }) { it.tracks }
                ?.perArtist(2) { it.artist }?.take(30).orEmpty()
        }
    }
    val found = similar ?: return
    if (found.isEmpty()) return Placeholder("This album hasn't been analyzed yet")
    AlbumGrid(ui, found, "", header = { ScreenTitle("Similar to ${album.title}", modifier = Modifier) })
}

/** Artists whose tracks together sound like those of [name]. */
@UnstableApi
@Composable
fun SimilarArtistsScreen(ui: Ui, cat: Catalog, name: String) {
    val similar by produceState<List<Pair<String, List<Album>>>?>(null, cat, name) {
        val sound = ui.app.sound()
        value = withContext(Dispatchers.Default) {
            val (own, others) = cat.artists.partition { it.first.equals(name, ignoreCase = true) }
            fun tracks(albums: List<Album>) = albums.flatMap { it.tracks }
            sound?.closestGroups(own.flatMap { tracks(it.second) }, others) { tracks(it.second) }?.take(30).orEmpty()
        }
    }
    val found = similar ?: return
    if (found.isEmpty()) return Placeholder("This artist hasn't been analyzed yet")
    LazyColumn(contentPadding = listPadding()) {
        item { ScreenTitle("Similar to $name") }
        items(found, key = { it.first }) { (artist, albums) -> ArtistRow(ui, artist, albums) }
    }
}

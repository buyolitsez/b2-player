package dev.buyolitsez.b2player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** The Discover section of the Library: music that is there but hasn't been played lately, new picks every day. */
@UnstableApi
@Composable
fun DiscoverTab(ui: Ui, cat: Catalog) {
    val day = LocalDate.now().toEpochDay()
    // Worked out off the main thread, the first time too: it goes through the library and the whole history.
    // Coming back shows the last picks at once.
    val picks by produceState(ui.suggestions, cat, ui.version, day) {
        value = withContext(Dispatchers.Default) {
            suggest(cat, ui.app.history.all(), ui.library::isLiked, { ui.app.ratings.get(it.id) }, System.currentTimeMillis(), day)
        }
        ui.suggestions = value
    }
    val s = picks ?: return
    LazyColumn(contentPadding = listPadding()) {
        if (s.fresh.isEmpty() && s.loved.isEmpty() && s.unheard.isEmpty() && s.likes.isEmpty()) item { Note("Nothing to suggest today") }
        albums(ui, "New, not played yet", s.fresh)
        albums(ui, "Rated 8 and up, not played lately", s.loved)
        albums(ui, "Unheard, by artists you rated high", s.unheard)
        if (s.likes.isNotEmpty()) item(key = "likes") {
            Row(verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) { SectionTitle("Liked, not played lately") }
                Text("Play all", Modifier.clickable { ui.play(s.likes, name = LIKES) }.padding(20.dp, 6.dp),
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
        }
        itemsIndexed(s.likes, key = { _, t -> t.id }) { i, t ->
            TrackRow(ui, t, showCover = true, onClick = { ui.play(s.likes, i, name = LIKES) })
        }
    }
}

/** The queue's name in Recently played. */
private const val LIKES = "Forgotten likes"

/** A row of covers to scroll sideways, under a title. */
@UnstableApi
private fun LazyListScope.albums(ui: Ui, title: String, list: List<Album>) {
    if (list.isEmpty()) return
    item(key = title) {
        SectionTitle(title)
        LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(list, key = { it.id }) { a ->
                Column(Modifier.width(132.dp).clickable { ui.open(Screen.AlbumView(a)) }) {
                    Cover(ui, a.cover, 132.dp)
                    Text(a.title, Modifier.padding(top = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    Text(a.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = Muted)
                }
            }
        }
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

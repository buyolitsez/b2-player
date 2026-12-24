package dev.buyolitsez.b2player

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The Recent section of the Library: what played before, on any device, to go on with. */
@UnstableApi
@Composable
fun RecentTab(ui: Ui, cat: Catalog) {
    LaunchedEffect(Unit) { ui.loadRecent() }
    LazyColumn(contentPadding = listPadding()) { recentItems(ui, cat) {} }
}

/** Rows of Recently played: a tap goes on where it stopped, a long press offers to start over, open its album or playlist, or remove it. */
@UnstableApi
fun LazyListScope.recentItems(ui: Ui, cat: Catalog, onPlay: () -> Unit) {
    val list = ui.recentShown
    if (list.isEmpty()) item { Note("Nothing played yet") }
    items(list, key = { it.session }) { q -> RecentRow(ui, cat, q, onPlay) }
}

@OptIn(ExperimentalFoundationApi::class)
@UnstableApi
@Composable
private fun RecentRow(ui: Ui, cat: Catalog, q: SavedQueue, onPlay: () -> Unit) {
    val track = q.ids.getOrNull(q.index)?.let { cat.byId[it] }
    // The cover of what the row is named after: its album, else the album of the track it stopped on.
    val album = q.source.removePrefix("album:").takeIf { q.source.startsWith("album:") }?.let { id -> cat.albums.find { it.id == id } }
        ?: q.ids.firstNotNullOfOrNull { id -> cat.byId[id]?.album?.takeIf { it.title == q.name } }
    val name = q.name.ifEmpty { queueName(q.ids.mapNotNull { cat.byId[it] }) }
    val played = listOfNotNull(q.device.takeIf { it.isNotEmpty() }?.replaceFirstChar(Char::uppercase), playedAt(q.time)).joinToString(" · ")
    var menu by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    Box {
        Row(
            Modifier.fillMaxWidth().combinedClickable(
                onLongClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); menu = true },
                onClick = { onPlay(); ui.resumeRecent(q) },
            ).padding(horizontal = 20.dp).height(64.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Cover(ui, (album ?: track?.album)?.cover, 48.dp)
            Column(Modifier.padding(start = 12.dp).weight(1f)) {
                Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                // A long title is cut before the device and time, not after them.
                Row {
                    if (track != null) Text(track.title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (track != null) " · $played" else played, style = MaterialTheme.typography.bodySmall, color = Muted, maxLines = 1)
                }
            }
        }
        DropdownMenu(menu, { menu = false }, containerColor = Gray2) {
            DropdownMenuItem({ Text("Play from the start") }, { menu = false; onPlay(); ui.resumeRecent(q, fromStart = true) },
                leadingIcon = { Icon(Icons.Default.Replay, null) })
            if (album != null) DropdownMenuItem({ Text("Open album") }, { menu = false; ui.open(Screen.AlbumView(album)) },
                leadingIcon = { Icon(Icons.Default.Album, null) })
            val playlist = q.source.removePrefix("playlist:").takeIf { q.source.startsWith("playlist:") }?.let { ui.app.playlists.get(it) }
            if (playlist != null) DropdownMenuItem({ Text("Open playlist") }, { menu = false; ui.open(Screen.PlaylistView(playlist.id), Tab.Playlists) },
                leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null) })
            DropdownMenuItem({ Text("Remove") }, { menu = false; ui.removeRecent(q) }, leadingIcon = { Icon(Icons.Default.Close, null) })
        }
    }
}

/** When a session last played: "Today 18:40", "Yesterday 09:15", "Mon 8 Dec 21:03". */
private fun playedAt(ms: Long): String {
    val t = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    val today = LocalDate.now()
    val day = when (t.toLocalDate()) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> t.format(DateTimeFormatter.ofPattern(if (t.year == today.year) "EEE d MMM" else "d MMM yyyy", Locale.ENGLISH))
    }
    return "$day ${t.format(DateTimeFormatter.ofPattern("HH:mm"))}"
}

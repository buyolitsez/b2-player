package dev.buyolitsez.b2player

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** The Recent section of the Library: what played before, on any device, to go on with. */
@UnstableApi
@Composable
fun RecentTab(ui: Ui, cat: Catalog) {
    LaunchedEffect(Unit) { ui.loadRecent() }
    LazyColumn(contentPadding = listPadding()) { recentItems(ui, cat) {} }
}

/**
 * Rows of Recently played under their days. A tap goes on where it stopped, the button at the end shows the whole queue,
 * a long press offers to start over, open its album or playlist, or remove it.
 */
@UnstableApi
fun LazyListScope.recentItems(ui: Ui, cat: Catalog, onPlay: () -> Unit) {
    val list = ui.recentShown
    if (list.isEmpty()) item { Note(if (ui.recent == null) "Loading…" else "Nothing played yet") }
    // The day is a part of its first row: the queue counts one item per session.
    itemsIndexed(list, key = { _, q -> q.session }) { i, q ->
        val day = playedAt(q).toLocalDate()
        Column {
            if (i == 0 || playedAt(list[i - 1]).toLocalDate() != day) SectionTitle(dayLabel(day))
            RecentRow(ui, cat, q, onPlay)
        }
    }
}

private fun playedAt(q: SavedQueue) = Instant.ofEpochMilli(q.time).atZone(ZoneId.systemDefault())

/** What the rows and the screen of a session say about it. */
@UnstableApi
private class SessionInfo(q: SavedQueue, cat: Catalog) {
    val tracks = q.ids.mapNotNull { cat.byId[it] }
    /** The track it stopped on and the ones after it. */
    val rest = q.ids.drop(q.index).mapNotNull { cat.byId[it] }.ifEmpty { tracks }
    /** The album it was started from, or the only one in it. */
    val album = tracks.find { q.source == "album:${it.album.id}" || it.album.title == q.name }?.album
        ?: tracks.firstOrNull()?.album?.takeIf { a -> tracks.all { it.album == a } }
    val title = when {
        tracks.size == 1 -> tracks[0].title
        album != null -> album.title
        q.source == "liked" -> "Liked"
        // named after an album that none of its tracks are from
        q.name.isEmpty() || q.source.startsWith("album:") -> queueName(tracks)
        else -> q.name
    }
    val covers = if (album != null) listOf(album.cover) else rest.map { it.album }.distinct().take(4).map { it.cover }
    private val artists = album?.artist ?: rest.map { it.artist }.distinct().take(4).joinToString(", ")
    // A long queue keeps only a part of what played before, so its place there may be further on.
    private val place = if (q.total <= q.ids.size || q.index < Sessions.BEFORE) "%,d of %,d".format(Locale.ENGLISH, q.index + 1, q.total) else plural(q.total, "track")
    val subtitle = if (q.total == 1) artists else "$place · $artists"
    /** "Mac · 18:40"; the phone goes without saying. */
    val played = (if (q.device.isEmpty() || q.device == "phone") "" else q.device.replaceFirstChar(Char::uppercase) + " · ") + clock.format(playedAt(q))
}

@OptIn(ExperimentalFoundationApi::class)
@UnstableApi
@Composable
private fun RecentRow(ui: Ui, cat: Catalog, q: SavedQueue, onPlay: () -> Unit) {
    val info = remember(q, cat) { SessionInfo(q, cat) }
    var menu by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    Box {
        Row(
            Modifier.fillMaxWidth().combinedClickable(
                onLongClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); menu = true },
                onClick = { onPlay(); ui.resumeRecent(q) },
            ).padding(start = 20.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        ) {
            PlaylistArt(ui, info.covers)
            Column(Modifier.padding(start = 14.dp).weight(1f)) {
                Text(info.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Text(info.subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = Muted)
                if (info.tracks.size > 1) Text(buildAnnotatedString {
                    withStyle(SpanStyle(MaterialTheme.colorScheme.onSurface)) { append(info.rest[0].title) }
                    info.rest.drop(1).take(5).forEach { append(" · ${it.title}") }
                }, Modifier.padding(top = 3.dp), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            Column(Modifier.padding(start = 10.dp), horizontalAlignment = Alignment.End) {
                Text(info.played, Modifier.padding(top = 1.dp, end = 12.dp), maxLines = 1, style = MaterialTheme.typography.bodySmall, color = Muted)
                SmallIcon(Icons.AutoMirrored.Filled.QueueMusic, description = "Show the queue") { ui.open(Screen.SessionView(q.session)) }
            }
        }
        DropdownMenu(menu, { menu = false }, containerColor = Gray2) {
            DropdownMenuItem({ Text("Play from the start") }, { menu = false; onPlay(); ui.resumeRecent(q, fromStart = true) },
                leadingIcon = { Icon(Icons.Default.Replay, null) })
            if (info.album != null) DropdownMenuItem({ Text("Open album") }, { menu = false; ui.open(Screen.AlbumView(info.album)) },
                leadingIcon = { Icon(Icons.Default.Album, null) })
            val playlist = q.source.removePrefix("playlist:").takeIf { q.source.startsWith("playlist:") }?.let { ui.app.playlists.get(it) }
            if (playlist != null) DropdownMenuItem({ Text("Open playlist") }, { menu = false; ui.open(Screen.PlaylistView(playlist.id), Tab.Playlists) },
                leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null) })
            DropdownMenuItem({ Text("Remove") }, { menu = false; ui.removeRecent(q) }, leadingIcon = { Icon(Icons.Default.Close, null) })
        }
    }
}

/** The queue of a session of Recently played, opened at the track it stopped on; a tap on a track goes on from it. */
@UnstableApi
@Composable
fun SessionScreen(ui: Ui, cat: Catalog, session: Long) {
    // Remembered: the session leaves the list when its album starts again.
    val q = remember(session) { ui.recent?.find { it.session == session } } ?: return Placeholder("No longer in Recent")
    val info = remember(q, cat) { SessionInfo(q, cat) }
    val rows = remember(q, cat) { q.ids.withIndex().filter { it.value in cat.byId } }
    val listState = rememberLazyListState((rows.indexOfFirst { it.index == q.index } - 2).coerceAtLeast(0))
    Column {
        Column(Modifier.padding(horizontal = 20.dp)) {
            ScreenTitle(info.title, modifier = Modifier)
            Text(info.subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = Muted)
            Text("${dayLabel(playedAt(q).toLocalDate())} · ${info.played}", style = MaterialTheme.typography.bodyMedium, color = Muted)
            Row(Modifier.padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ ui.resumeRecent(q) }) { Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp)); Text("Continue", Modifier.padding(start = 6.dp)) }
                OutlinedButton({ ui.resumeRecent(q, fromStart = true) }) { Text("From the start") }
            }
        }
        LazyColumn(state = listState, contentPadding = listPadding()) {
            items(rows, key = { it.index }) { (i, id) ->
                // As in the queue: what played is dimmed, the track it stopped on is highlighted.
                Box(Modifier.background(if (i == q.index) Color.White.copy(alpha = 0.08f) else Color.Transparent).alpha(if (i < q.index) 0.5f else 1f)) {
                    TrackRow(ui, cat.byId.getValue(id), showCover = info.album == null, onClick = { ui.resumeRecent(q.copy(index = i, positionMs = 0)) })
                }
            }
        }
    }
}

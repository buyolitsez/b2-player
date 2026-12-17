package dev.buyolitsez.b2player

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The obsession of the week on top, large, and the past ones under it as a wall of covers. */
@OptIn(ExperimentalFoundationApi::class)
@UnstableApi
@Composable
fun ObsessionsScreen(ui: Ui, cat: Catalog) {
    val all = ui.obsessions().filter { it.trackId in cat.byId }
    val current = ui.currentObsession()?.takeIf { it in all }
    val past = all.filter { it != current }
    val plays = remember(ui.version) { ui.app.history.all() }
    fun playsThatWeek(o: Obsession) = plays.count { it.trackId == o.trackId && it.time >= o.time && it.time < o.time + Obsessions.WEEK }
    fun play(o: Obsession) = ui.play(all.map { cat.byId.getValue(it.trackId) }, all.indexOf(o), name = "Obsessions")
    var removing by remember { mutableStateOf<Obsession?>(null) }
    val accent = MaterialTheme.colorScheme.primary

    LazyColumn(contentPadding = listPadding()) {
        item {
            if (current == null) {
                Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.AutoAwesome, null, Modifier.size(40.dp), tint = accent)
                    Text("No obsession this week", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
                    Text("Pick the track you can't stop playing: “Set as obsession” in its menu.", Modifier.padding(top = 4.dp),
                        style = MaterialTheme.typography.bodyMedium, color = Muted, textAlign = TextAlign.Center)
                }
                return@item
            }
            val t = cat.byId.getValue(current.trackId)
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("OBSESSION OF THE WEEK", style = MaterialTheme.typography.labelMedium, color = accent)
                Cover(ui, t.album.cover, null, Modifier.padding(horizontal = 36.dp, vertical = 14.dp).shadow(20.dp, RoundedCornerShape(10.dp))
                    .combinedClickable(onLongClick = { removing = current }) { play(current) }, RoundedCornerShape(10.dp))
                Text(t.title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(t.artist, style = MaterialTheme.typography.titleMedium, color = Color(0xFFC9C9C9), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (current.note.isNotEmpty()) Text("“${current.note}”", Modifier.padding(top = 12.dp),
                    style = MaterialTheme.typography.bodyLarge.copy(fontStyle = FontStyle.Italic), textAlign = TextAlign.Center)
                val left = ((current.time + Obsessions.WEEK - System.currentTimeMillis()) / 86_400_000L).toInt() + 1
                Text("${if (left == 1) "Last day" else "$left days left"} · ${playsThatWeek(current).let { if (it == 0) "no plays yet" else plays(it) + " so far" }}", Modifier.padding(top = 10.dp),
                    style = MaterialTheme.typography.bodySmall, color = Muted)
                Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ play(current) }) { Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp)); Text("Play", Modifier.padding(start = 6.dp)) }
                    OutlinedButton({ ui.obsessing = t }) { Text("Edit note") }
                }
            }
        }
        if (past.isNotEmpty()) item { SectionTitle("Past obsessions") }
        // Two to a row, so the covers stay large.
        items(past.chunked(2), key = { row -> "o" + row[0].time }) { row ->
            Row(Modifier.padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { o ->
                    val t = cat.byId.getValue(o.trackId)
                    Column(Modifier.weight(1f).combinedClickable(onLongClick = { removing = o }) { play(o) }.padding(6.dp)) {
                        Cover(ui, t.album.cover, null)
                        Text(weekLabel(o.time), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelSmall, color = accent)
                        Text(t.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(t.artist, style = MaterialTheme.typography.bodySmall, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (o.note.isNotEmpty()) Text("“${o.note}”", Modifier.padding(top = 2.dp),
                            style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic), maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Text(playsThatWeek(o).let { if (it == 0) "no plays that week" else plays(it) + " that week" }, style = MaterialTheme.typography.bodySmall, color = Faint)
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
    removing?.let { o ->
        AlertDialog(
            { removing = null }, containerColor = Gray2, title = { Text("Remove this obsession?") },
            text = { Text("“${cat.byId[o.trackId]?.title}”, ${weekLabel(o.time)}") },
            confirmButton = { TextButton({ removing = null; ui.removeObsession(o) }) { Text("Remove") } },
            dismissButton = { TextButton({ removing = null }) { Text("Cancel") } },
        )
    }
}

/** "Set as obsession" for [Ui.obsessing], with an optional note on why; for the current one it edits the note. */
@UnstableApi
@Composable
fun ObsessionDialog(ui: Ui) {
    val t = ui.obsessing ?: return
    val current = remember(t) { ui.app.obsessions.current() }
    val same = current?.trackId == t.id
    var note by remember(t) { mutableStateOf(if (same) current.note else "") }
    val replaced = current?.takeIf { !same }?.let { ui.app.catalog.value?.byId?.get(it.trackId) }
    AlertDialog(
        { ui.obsessing = null }, containerColor = Gray2,
        title = { Text(if (same) "Your obsession" else "Obsession of the week") },
        text = {
            Column {
                Text("${t.title} · ${t.artist}", style = MaterialTheme.typography.titleSmall)
                if (replaced != null) Text("Replaces “${replaced.title}”", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = Muted)
                OutlinedTextField(note, { note = it }, Modifier.fillMaxWidth().padding(top = 12.dp), placeholder = { Text("Why? (optional)") }, maxLines = 4)
            }
        },
        confirmButton = { TextButton({ ui.obsessing = null; ui.setObsession(t, note) }) { Text(if (same) "Save" else "Set") } },
        dismissButton = { TextButton({ ui.obsessing = null }) { Text("Cancel") } },
    )
}

/** "10 – 17 Dec", with the year when it isn't this one. */
private fun weekLabel(time: Long): String {
    val zone = ZoneId.systemDefault()
    val from = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
    val to = from.plusDays(7)
    val month = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
    val start = if (from.month == to.month) from.dayOfMonth.toString() else from.format(month)
    val year = if (to.year != java.time.LocalDate.now().year) " ${to.year}" else ""
    return "$start – ${to.format(month)}$year"
}

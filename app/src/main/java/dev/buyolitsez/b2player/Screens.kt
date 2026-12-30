package dev.buyolitsez.b2player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------------- library tabs ----------------

/**
 * [compute] again off the main thread when [keys] change: filtering and sorting 18k tracks takes up to ≈0.15 s.
 * The first result is worked out at once, so a tab does not open empty; later the old one stays until the new is ready.
 */
@Composable
fun <T> rememberInBackground(vararg keys: Any?, compute: () -> T): T {
    val first = remember { compute() }
    return produceState(first, *keys) { value = withContext(Dispatchers.Default) { compute() } }.value
}

@UnstableApi
@Composable
fun AlbumsTab(ui: Ui, cat: Catalog) {
    val sort = ui.albumSort
    val picked = ui.prefs.albumGroups
    val shown = rememberInBackground(cat, sort, firstDay(ui.prefs.recentPeriod.value), picked.value, ui.version) { shownAlbums(ui, cat.albums) }
    AlbumGrid(ui, shown.list, whyEmpty(ui, empty = noAlbums(sort)), header = {
        AlbumSortRow(ui, cat.albums, shown, sort, { ui.prefs.albumSort.set(it.name) }, ui.albumGroups, inLibrary = true) { picked.set(it.joinToString("|")) }
    }, label = { albumLabel(ui, sort, it) })
}

private fun noAlbums(sort: AlbumSort) = when (sort) {
    AlbumSort.Recent -> "Nothing added in this period"
    AlbumSort.Liked -> "Nothing liked in this period"
    else -> "No albums yet"
}

/**
 * Above a grid of albums: the sort order, the period of "Recently added" or "Recently liked", and the groups to pick from.
 * With [inLibrary] also the number of albums and grid or list, which other screens have in their title and top bar.
 */
@UnstableApi
@Composable
private fun AlbumSortRow(
    ui: Ui, all: List<Album>, shown: Shown<Album>, sort: AlbumSort, onSort: (AlbumSort) -> Unit, picked: Set<String>, inLibrary: Boolean,
    onPick: (Set<String>) -> Unit,
) = Column(Modifier.padding(bottom = 2.dp)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        SortButton(sort.title, AlbumSort.entries.map { it.title }) { i ->
            val s = AlbumSort.entries[i]
            onSort(s)
            if (s == AlbumSort.Random) ui.reshuffle()
        }
        Spacer(Modifier.weight(1f))
        if (inLibrary) Text(plural(shown.list.size, "album"), style = MaterialTheme.typography.bodySmall, color = Muted)
        if (sort == AlbumSort.Recent || sort == AlbumSort.Liked) PeriodButton(ui, sort.title, "album") {
            sortAlbums(ui, all, sort, period = 0).map { a ->
                Dated(a.cover, a.title, a.artist, if (sort == AlbumSort.Recent) a.added * 1000 else a.tracks.maxOf { ui.likeOrder(it) })
            }
        }
        if (inLibrary) SmallIcon(if (ui.prefs.albumGrid.value) Icons.Default.ViewList else Icons.Default.GridView, size = 18.dp) {
            ui.prefs.albumGrid.set(!ui.prefs.albumGrid.value)
        }
    }
    GroupPills(shown.groups, picked, onPick)
}

/** What the fast scroller shows at [a]. */
@UnstableApi
private fun albumLabel(ui: Ui, sort: AlbumSort, a: Album) = when (sort) {
    AlbumSort.Artist -> initial(a.artist)
    AlbumSort.Recent -> monthLabel(a.added * 1000)
    AlbumSort.Rating -> ui.rating(a)?.let { formatRating(it) }
    AlbumSort.Year -> a.year?.toString()
    AlbumSort.Liked, AlbumSort.Random -> null
}

/** A sorted list with only the picked of its [groups]: decades by year, whole points by rating, and so on, in the order of the list. */
class Shown<T>(val list: List<T>, val groups: List<String>)

/** This sorted list with only the [picked] groups; all of it when it has none of them, or when [group] gives null as the order has no groups. */
private fun <T> List<T>.pick(picked: Set<String>, group: (T) -> String?): Shown<T> {
    val of = map(group)
    val groups = of.filterNotNull().distinct()
    val on = picked.intersect(groups.toSet())
    return Shown(if (on.isEmpty()) this else filterIndexed { i, _ -> of[i] in on }, groups)
}

/** Chips to keep only some [groups] of a sorted list; several can be picked. Nothing when there is no choice. */
@Composable
private fun GroupPills(groups: List<String>, picked: Set<String>, onPick: (Set<String>) -> Unit) {
    if (groups.size < 2) return
    val on = picked.intersect(groups.toSet())
    Row(Modifier.fadingScroll(rememberScrollState()).padding(top = 2.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Pill("All", active = on.isEmpty()) { onPick(emptySet()) }
        groups.forEach { g -> Pill(g, active = g in on) { onPick(if (g in on) on - g else on + g) } }
    }
}

private fun decade(year: Int?) = if (year == null) "No year" else "${year / 10 * 10}s"

private fun lengthGroup(seconds: Double) = when {
    seconds < 120 -> "Under 2 min"
    seconds < 300 -> "2–5 min"
    seconds < 600 -> "5–10 min"
    seconds < 1200 -> "10–20 min"
    else -> "Over 20 min"
}

/** The group of [t] in a list sorted by [s], null when that order has no groups. */
private fun trackGroup(ui: Ui, s: ListSort, t: Track): String? = when (s) {
    ListSort.Year -> decade(t.album.year)
    ListSort.Length -> lengthGroup(t.duration)
    ListSort.Added -> monthGroup(t.album.added * 1000)
    ListSort.Liked -> monthGroup(ui.likeOrder(t))
    else -> null
}

private fun monthGroup(ms: Long) = if (ms > 0) monthLabel(ms) else "No date"

private val month = DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH)

/** "Nov 2026": where the fast scroller is in a list newest first. */
private fun monthLabel(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(month)

/** The first day of a [period], see [Prefs.recentPeriod], as its epoch day; the last days count today. 0 for all time. */
private fun firstDay(period: Int) = if (period < 0) LocalDate.now().toEpochDay().toInt() + period + 1 else period

/** Epoch ms from which "Recently added" and "Recently liked" keep things: the start of the first day of [period]; 0 keeps all. */
private fun since(period: Int) =
    if (period == 0) 0L else LocalDate.ofEpochDay(firstDay(period).toLong()).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

/** [list] in the order of [sort], with only the albums [period] keeps. */
@UnstableApi
fun sortAlbums(ui: Ui, list: List<Album>, sort: AlbumSort, period: Int = ui.prefs.recentPeriod.value): List<Album> {
    val since = since(period)
    return when (sort) {
        AlbumSort.Artist -> list
        AlbumSort.Recent -> list.filter { it.added * 1000 >= since }.sortedByDescending { it.added }
        AlbumSort.Liked -> list.map { a -> a to a.tracks.maxOf { ui.likeOrder(it) } }.filter { it.second >= since }
            .sortedWith(compareByDescending<Pair<Album, Long>> { it.second }.thenByDescending { it.first.added }).map { it.first }
        AlbumSort.Rating -> list.map { it to ui.rating(it) }.sortedByDescending { it.second ?: 0.0 }.map { it.first }
        // Albums without a year go last.
        AlbumSort.Year -> list.sortedBy { it.year ?: Int.MAX_VALUE }
        AlbumSort.Random -> list.sortedBy { ui.randomPlace(it.id) }
    }
}

/** What Albums shows of [list]; a genre has its own [sort] and [picked] groups. */
@UnstableApi
fun shownAlbums(ui: Ui, list: List<Album>, sort: AlbumSort = ui.albumSort, picked: Set<String> = ui.albumGroups) = sortAlbums(ui, list, sort).pick(picked) { a ->
    when (sort) {
        AlbumSort.Rating -> ui.rating(a)?.toInt()?.toString() ?: "Unrated"
        AlbumSort.Year -> decade(a.year)
        else -> null
    }
}

/** [list] in the tracks' sort order, with only the tracks [period] keeps. */
fun sortTracks(ui: Ui, list: List<Track>, period: Int = ui.prefs.recentPeriod.value): List<Track> {
    val since = since(period)
    return when (TrackSort.entries.firstOrNull { it.name == ui.prefs.trackSort.value } ?: TrackSort.Artist) {
        TrackSort.Artist -> list
        TrackSort.Recent -> list.filter { it.album.added * 1000 >= since }.sortedByDescending { it.album.added }
        // Tracks liked together keep their album order.
        TrackSort.Liked -> list.map { it to ui.likeOrder(it) }.filter { it.second >= since }
            .sortedWith(compareByDescending<Pair<Track, Long>> { it.second }.thenByDescending { it.first.album.added }).map { it.first }
        TrackSort.Title -> list.sortedWith(trackOrder(ui, ListSort.Title)!!)
        TrackSort.Album -> list.sortedWith(trackOrder(ui, ListSort.Album)!!)
        TrackSort.Year -> list.sortedWith(trackOrder(ui, ListSort.Year)!!)
        TrackSort.Length -> list.sortedWith(trackOrder(ui, ListSort.Length)!!)
        TrackSort.Random -> list.sortedWith(trackOrder(ui, ListSort.Random)!!)
    }
}

/** What Tracks shows of [list]. */
@UnstableApi
fun shownTracks(ui: Ui, list: List<Track>): Shown<Track> {
    val by = when (ui.prefs.trackSort.value) { TrackSort.Year.name -> ListSort.Year; TrackSort.Length.name -> ListSort.Length; else -> ListSort.Own }
    return sortTracks(ui, list).pick(ui.trackGroups) { trackGroup(ui, by, it) }
}

/** How [s] orders tracks; null for the list's own order. Equal tracks keep their order, so an album stays in track order. */
fun trackOrder(ui: Ui, s: ListSort): Comparator<Track>? = when (s) {
    ListSort.Own -> null
    ListSort.Title -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.title.trimStart() }
    ListSort.Artist -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.artist.trimStart() }
    ListSort.Album -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.album.title.trimStart() }
    // Albums without a year go last.
    ListSort.Year -> compareBy { it.album.year ?: Int.MAX_VALUE }
    ListSort.Length -> compareBy { it.duration }
    ListSort.Added -> compareByDescending { it.album.added }
    ListSort.Liked -> compareByDescending { ui.likeOrder(it) }
    ListSort.Random -> compareBy { ui.randomPlace(it.id) }
}

/** The orders that change something in [tracks]: those by which at least two of them differ. */
fun sortsFor(ui: Ui, tracks: List<Track>): List<ListSort> = ListSort.entries.filter { s ->
    val c = trackOrder(ui, s)
    c == null || tracks.any { c.compare(it, tracks[0]) != 0 }
}

/** The order of a screen's tracks and the groups picked in it; picking the current order again turns it around, and the random one gets shuffled anew. */
class TrackListOrder(private val by: MutableState<ListSort>, private val down: MutableState<Boolean>, private val groups: MutableState<Set<String>>) {
    val sort get() = by.value
    val reversed get() = down.value
    val isOwn get() = sort == ListSort.Own && !reversed

    var picked by groups

    fun pick(ui: Ui, s: ListSort) {
        if (s == sort && s != ListSort.Random) { down.value = !reversed; return }
        by.value = s; down.value = false; picked = emptySet()
        if (s == ListSort.Random) ui.reshuffle()
    }

    /** [list] in this order, [track] being the track of an item. */
    fun <T> apply(ui: Ui, list: List<T>, track: (T) -> Track): List<T> {
        val c = trackOrder(ui, sort) ?: return if (reversed) list.asReversed() else list
        return list.sortedWith(compareBy(if (reversed) c.reversed() else c, track))
    }

    fun apply(ui: Ui, tracks: List<Track>) = apply(ui, tracks) { it }

    /** [list] in this order with only the picked groups. */
    fun <T> shown(ui: Ui, list: List<T>, track: (T) -> Track) = apply(ui, list, track).pick(picked) { trackGroup(ui, sort, track(it)) }
}

@Composable
fun rememberTrackListOrder() =
    TrackListOrder(rememberSaveable { mutableStateOf(ListSort.Own) }, rememberSaveable { mutableStateOf(false) }, rememberSaveable { mutableStateOf(emptySet()) })

/** A track or an album in [PeriodSheet]; [at] is when it was added or liked (epoch ms), 0 when that isn't known. */
class Dated(val cover: String?, val title: String, val subtitle: String, val at: Long) {
    val date: LocalDate? = if (at > 0) Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate() else null
    /** The period that starts with it, see [Prefs.recentPeriod]; 0 when only "All time" has it. */
    val day = date?.toEpochDay()?.toInt() ?: 0
}

private fun periodLabel(period: Int) = when {
    period == 0 -> "All time"
    period < 0 -> plural(-period, "day")
    else -> shortDate(LocalDate.ofEpochDay(period.toLong()))
}

/** The period of "Recently added" and "Recently liked", shared by albums and tracks. [items] are all there is to pick from, newest first. */
@UnstableApi
@Composable
fun PeriodButton(ui: Ui, title: String, noun: String, items: () -> List<Dated>) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable { open = true }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Default.Tune, null, Modifier.size(14.dp), tint = Muted)
        Text(periodLabel(ui.prefs.recentPeriod.value), Modifier.padding(start = 4.dp), style = MaterialTheme.typography.bodySmall, color = Muted)
    }
    if (open) PeriodSheet(ui, title, noun, items) { open = false }
}

/** Picks the period with a slider under the list itself: the edge of the period stays in view, and what is outside is dimmed. */
@UnstableApi
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PeriodSheet(ui: Ui, title: String, noun: String, items: () -> List<Dated>, close: () -> Unit) {
    // Taken once, so a sync of likes doesn't move the list under the finger.
    val all by produceState<List<Dated>?>(null) { value = withContext(Dispatchers.Default) { items() } }
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Color(0xFF1A1A1A)) {
        Column(Modifier.fillMaxHeight(0.85f)) { all?.let { PeriodPicker(ui, title, noun, it) } }
    }
}

@UnstableApi
@Composable
private fun ColumnScope.PeriodPicker(ui: Ui, title: String, noun: String, list: List<Dated>) {
    // A stop for each day that has something, so every step of the slider adds or removes; the last one is "All time".
    val stops = remember { list.map { it.day }.filter { it > 0 }.distinct() + 0 }
    fun stopOf(period: Int) = firstDay(period).let { first -> stops.indexOfLast { it >= first } }
    fun cutOf(period: Int) = firstDay(period).let { first -> list.indexOfFirst { it.day < first } }.let { if (it < 0) list.size else it }
    val scope = rememberCoroutineScope()
    var period by remember { mutableIntStateOf(ui.prefs.recentPeriod.value) }
    val cut = remember(period) { cutOf(period) }
    // The thumb follows the finger between the stops, and the list glides after it to the nearest one.
    val thumb = remember { Animatable(stopOf(period).coerceAtLeast(0).toFloat()) }
    val pick = remember { { p: Int ->
        period = p; ui.prefs.recentPeriod.set(p)
        scope.launch { thumb.animateTo(stopOf(p).coerceAtLeast(0).toFloat()) }
        Unit
    } }
    Text(title, Modifier.padding(horizontal = 20.dp).padding(bottom = 8.dp), style = MaterialTheme.typography.titleMedium)
    DatedList(ui, list, cut, pick, Modifier.weight(1f))
    Column(Modifier.padding(horizontal = 20.dp).padding(top = 14.dp, bottom = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text((if (period < 0) "Last " else if (period > 0) "Since " else "") + periodLabel(period), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Text(plural(cut, noun) + if (period < 0) " · since ${shortDate(LocalDate.ofEpochDay(firstDay(period).toLong()))}" else "",
                style = MaterialTheme.typography.bodyMedium, color = Muted)
        }
        if (stops.size > 1) PeriodSlider(thumb, stops.lastIndex, { scope.launch { thumb.snapTo(it) }; period = stops[it.roundToInt()] }) { pick(period) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(-7 to "Week", -30 to "Month", -365 to "Year", 0 to "All time").forEach { (p, s) -> Pill(s, active = period == p) { pick(p) } }
        }
    }
}

/** On its own, so that a move of the thumb recomposes nothing else. */
@Composable
private fun PeriodSlider(thumb: Animatable<Float, AnimationVector1D>, last: Int, onChange: (Float) -> Unit, onFinished: () -> Unit) = Slider(
    thumb.value, onChange,
    // The thumb at "All time" is close to the edge, where a drag would go back instead.
    Modifier.systemGestureExclusion(), valueRange = 0f..last.toFloat(), onValueChangeFinished = onFinished,
)

/** [list] scrolled so that the edge of the period, after [cut] rows, stays in view. The edge is read only while drawing: its move recomposes no rows. */
@UnstableApi
@Composable
private fun DatedList(ui: Ui, list: List<Dated>, cut: Int, pick: (Int) -> Unit, modifier: Modifier) {
    val edge = remember { Animatable(cut.toFloat()) }
    val state = rememberLazyListState((cut - 6).coerceAtLeast(0))
    val row = with(LocalDensity.current) { 56.dp.roundToPx() }
    val line = MaterialTheme.colorScheme.primary
    LaunchedEffect(cut) {
        val height = snapshotFlow { state.layoutInfo.viewportSize.height }.first { it > 0 }
        edge.animateTo(cut.toFloat(), spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = 0.01f)) {
            // Requested, not scrolled to: it lands in the same frame as the edge, or a fast move would flash the rows of the other side.
            val y = (value * row - height * 0.6f).roundToInt().coerceAtLeast(0)
            state.requestScrollToItem(y / row, y % row)
        }
    }
    LazyColumn(
        modifier.fillMaxWidth().drawWithContent {
            drawContent()
            val y = (edge.value - state.firstVisibleItemIndex) * row - state.firstVisibleItemScrollOffset
            if (edge.value < list.size && y in 0f..size.height) drawLine(line, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
        },
        state,
    ) {
        itemsIndexed(list) { i, d ->
            Row(
                Modifier.fillMaxWidth().clickable { pick(d.day) }.graphicsLayer { alpha = 0.35f + 0.65f * (edge.value - i).coerceIn(0f, 1f) }
                    .padding(horizontal = 20.dp).height(56.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Cover(ui, d.cover, 40.dp)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(d.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                    Text(d.subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = Muted)
                }
                Text(d.date?.let(::shortDate) ?: "No date", style = MaterialTheme.typography.bodySmall, color = Muted)
            }
        }
    }
}

/** "2 Dec", with the year when it isn't this one. */
private fun shortDate(d: LocalDate) = d.format(DateTimeFormatter.ofPattern(if (d.year == LocalDate.now().year) "d MMM" else "d MMM yyyy", Locale.ENGLISH))

/** The current sort order; a tap opens a menu of [options] and picks one by its index. */
@Composable
fun SortButton(title: String, options: List<String>, onPick: (Int) -> Unit) = Box {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable { open = true }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.AutoMirrored.Filled.Sort, null, Modifier.size(16.dp))
        Text(title, Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelLarge)
    }
    DropdownMenu(open, { open = false }, containerColor = Gray2) {
        options.forEachIndexed { i, s -> DropdownMenuItem({ Text(s) }, { open = false; onPick(i) }) }
    }
}

@UnstableApi
@Composable
fun TracksTab(ui: Ui, cat: Catalog) {
    val sort = TrackSort.entries.firstOrNull { it.name == ui.prefs.trackSort.value } ?: TrackSort.Artist
    val shown = rememberInBackground(cat, sort, firstDay(ui.prefs.recentPeriod.value), ui.prefs.trackGroups.value, ui.version) { shownTracks(ui, cat.tracks) }
    val tracks = shown.list
    val state = rememberLazyListState()
    Box {
        LazyColumn(state = state, contentPadding = listPadding()) {
            item {
                Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    SortButton(sort.title, TrackSort.entries.map { it.title }) { i ->
                        val s = TrackSort.entries[i]
                        ui.prefs.trackSort.set(s.name)
                        if (s == TrackSort.Random) ui.reshuffle()
                    }
                    Spacer(Modifier.weight(1f))
                    Text(plural(tracks.size, "track"), style = MaterialTheme.typography.bodySmall, color = Muted)
                    if (sort == TrackSort.Recent || sort == TrackSort.Liked) PeriodButton(ui, sort.title, "track") {
                        sortTracks(ui, cat.tracks, period = 0).map { t ->
                            Dated(t.album.cover, t.title, "${t.artist} · ${t.album.title}", if (sort == TrackSort.Recent) t.album.added * 1000 else ui.likeOrder(t))
                        }
                    }
                }
                Box(Modifier.padding(horizontal = 20.dp)) { GroupPills(shown.groups, ui.trackGroups) { ui.prefs.trackGroups.set(it.joinToString("|")) } }
            }
            if (tracks.isEmpty()) item {
                Note(whyEmpty(ui, empty = when (sort) { TrackSort.Recent -> "Nothing added in this period"; TrackSort.Liked -> "Nothing liked in this period"; else -> "No tracks yet" }))
            }
            itemsIndexed(tracks, key = { _, t -> t.id }) { i, t -> TrackRow(ui, t, showCover = true, onClick = { ui.play(tracks, i, name = "Tracks") }) }
        }
        FastScroller(tracks.size, { state.firstVisibleItemIndex }, { state.scrollToItem(it) }, { i ->
            when (sort) {
                TrackSort.Artist -> initial(tracks[i].album.artist)
                TrackSort.Recent -> monthLabel(tracks[i].album.added * 1000)
                TrackSort.Liked, TrackSort.Length, TrackSort.Random -> null
                TrackSort.Title -> initial(tracks[i].title)
                TrackSort.Album -> initial(tracks[i].album.title)
                TrackSort.Year -> tracks[i].album.year?.toString()
            }
        }, offset = 1)
    }
}

@UnstableApi
@Composable
fun ArtistsTab(ui: Ui, cat: Catalog) {
    val artists = cat.artists
    val state = rememberLazyListState()
    Box {
        LazyColumn(state = state, contentPadding = listPadding()) {
            if (artists.isEmpty()) item { Note(whyEmpty(ui, empty = "No artists yet")) }
            items(artists, key = { it.first }) { (name, albums) -> ArtistRow(ui, name, albums) }
        }
        FastScroller(artists.size, { state.firstVisibleItemIndex }, { state.scrollToItem(it) }, { initial(artists[it].first) })
    }
}

@UnstableApi
@Composable
fun ArtistScreen(ui: Ui, cat: Catalog, name: String) {
    val albums = remember(cat, name) { cat.albums.filter { it.artist.equals(name, ignoreCase = true) }.sortedBy { it.year ?: 0 } }
    val tracks = remember(albums) { albums.flatMap { it.tracks } }
    var q by rememberSaveable { mutableStateOf("") }
    val fq = remember(q) { Query(q) }
    val byTracks = ui.prefs.artistTracks
    val order = rememberTrackListOrder()
    val sorted = remember(tracks, order.sort, order.reversed, order.picked, ui.version) { order.shown(ui, tracks) { it } }
    val shownTracks = remember(sorted, fq) { sorted.list.filterBy(fq) { it.searchKey } }
    val header = @Composable {
        Column {
            ScreenTitle(name, plural(albums.size, "album"), Modifier)
            PlayButtons(ui, "artist:$name", name, if (byTracks.value) shownTracks else tracks, count = true, order = order.takeIf { byTracks.value }, all = tracks, menu = { close ->
                if (ui.library.soundFile.exists()) DropdownMenuItem({ Text("Similar artists") }, { close(); ui.open(Screen.SimilarArtistsView(name)) },
                    leadingIcon = { Icon(Icons.Default.GraphicEq, null) })
                DropdownMenuItem({ Text("Delete from bucket") }, { close(); ui.deleting = Ui.DeleteRequest(name, tracks, true) },
                    leadingIcon = { Icon(Icons.Default.DeleteForever, null) })
            })
            Row(Modifier.padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("Albums", active = !byTracks.value) { byTracks.set(false) }
                Pill("Tracks", active = byTracks.value) { byTracks.set(true) }
            }
            if (byTracks.value) GroupPills(sorted.groups, order.picked) { order.picked = it }
        }
    }
    Column {
        FilterField(ui, q) { q = it }
        if (byTracks.value) {
            LazyColumn(contentPadding = listPadding()) {
                item { Box(Modifier.padding(horizontal = 20.dp)) { header() } }
                if (shownTracks.isEmpty()) item { Note(whyEmpty(ui, q, "No tracks here")) }
                itemsIndexed(shownTracks, key = { _, t -> t.id }) { i, t -> TrackRow(ui, t, showCover = true, onClick = { ui.play(shownTracks, i, name = name) }) }
            }
        } else {
            val shown = remember(albums, fq) { albums.filterBy(fq) { it.searchKey } }
            AlbumGrid(ui, shown, whyEmpty(ui, q, "No albums here"), header, showArtist = false)
        }
    }
}

const val NO_GENRE = "No genre"

@UnstableApi
@Composable
fun GenresTab(ui: Ui, cat: Catalog) {
    LazyColumn(contentPadding = listPadding()) {
        if (cat.genres.isEmpty()) item { Note(whyEmpty(ui, empty = "No genres yet")) }
        items(cat.genres, key = { it.first }) { (name, albums) ->
            ListRow(Icons.Default.Category, name.ifEmpty { NO_GENRE }, plural(albums.size, "album")) { ui.open(Screen.GenreView(name)) }
        }
    }
}

@UnstableApi
@Composable
fun GenreScreen(ui: Ui, cat: Catalog, genre: String) {
    // An album page opens the genre as its own tag spells it.
    val (name, albums) = remember(cat, genre) { cat.genres.firstOrNull { genreKey(it.first) == genreKey(genre) } ?: (genre to emptyList()) }
    var sort by rememberSaveable { mutableStateOf(AlbumSort.Artist) }
    var picked by rememberSaveable { mutableStateOf(emptySet<String>()) }
    val sorted = rememberInBackground(albums, sort, firstDay(ui.prefs.recentPeriod.value), picked, ui.version) { shownAlbums(ui, albums, sort, picked) }
    val tracks = remember(sorted) { sorted.list.flatMap { it.tracks } }
    var q by rememberSaveable { mutableStateOf("") }
    val fq = remember(q) { Query(q) }
    val shown = remember(sorted, fq) { sorted.list.filterBy(fq) { it.searchKey } }
    Column {
        FilterField(ui, q) { q = it }
        AlbumGrid(ui, shown, whyEmpty(ui, q, if (albums.isEmpty()) "No albums here" else noAlbums(sort)), header = {
            Column {
                ScreenTitle(name.ifEmpty { NO_GENRE }, plural(sorted.list.size, "album"), Modifier)
                PlayButtons(ui, "genre:$name", name.ifEmpty { NO_GENRE }, tracks, count = true)
                if (albums.size > 1) AlbumSortRow(ui, albums, sorted, sort, { sort = it }, picked, inLibrary = false) { picked = it }
            }
        }, label = { albumLabel(ui, sort, it) })
    }
}

@UnstableApi
@Composable
fun FolderScreen(ui: Ui, cat: Catalog, path: String) {
    val f = remember(cat, path) { cat.folder(path) } ?: return
    var q by rememberSaveable { mutableStateOf("") }
    val fq = remember(q) { Query(q) }
    val subs = remember(f, fq) { f.folders.values.toList().filterBy(fq) { searchFold(it.name) } }
    val order = rememberTrackListOrder()
    val tracks = remember(f, fq, order.sort, order.reversed, ui.version) { order.apply(ui, f.tracks).filterBy(fq) { it.searchKey } }
    val all = remember(f, order.sort, order.reversed, ui.version) { order.apply(ui, f.allTracks) }
    Column {
        FilterField(ui, q) { q = it }
        LazyColumn(contentPadding = listPadding()) {
            if (path.isNotEmpty()) item {
                ScreenTitle(f.name)
                Box(Modifier.padding(horizontal = 20.dp)) { PlayButtons(ui, "folder:$path", f.name, all, count = true, order = order) }
            }
            if (subs.isEmpty() && tracks.isEmpty()) item { Note(whyEmpty(ui, q, "No tracks here")) }
            items(subs, key = { "f" + it.path }) { s ->
                ListRow(Icons.Default.Folder, s.name, plural(s.allTracks.size, "track")) { ui.open(Screen.FolderView(s.path)) }
            }
            itemsIndexed(tracks, key = { _, t -> t.id }) { i, t -> TrackRow(ui, t, showCover = false, onClick = { ui.play(tracks, i, name = f.name) }) }
        }
    }
}

@UnstableApi
@Composable
fun SearchTab(ui: Ui, cat: Catalog) {
    val q = ui.query.trim()
    val fq = remember(q) { Query(q) }
    val focusManager = LocalFocusManager.current
    // Filtering 18k tracks runs off the main thread; the previous results stay until the new ones are ready.
    val found by produceState(Triple(emptyList<Pair<String, List<Album>>>(), emptyList<Album>(), emptyList<Track>()), cat, fq) {
        value = if (fq.folded.length < 2) Triple(emptyList(), emptyList(), emptyList()) else withContext(Dispatchers.Default) {
            Triple(cat.artists.search(fq) { searchFold(it.first) }, cat.albums.search(fq) { it.searchKey }, cat.tracks.search(fq) { it.searchKey })
        }
    }
    val (artists, albums, allTracks) = found
    // Larger genres first among equal matches, so a typo like "rokc" still shows Rock and not only Acoustic Rock.
    val genres = remember(cat, fq) { if (fq.folded.length < 2) emptyList() else cat.genres.filter { it.first.isNotEmpty() }.sortedByDescending { it.second.size }.search(fq) { searchFold(it.first) } }
    val playlists = remember(fq, ui.version) { if (fq.folded.length < 2) emptyList() else ui.app.playlists.all.search(fq) { searchFold(it.name) } }
    val tracks = remember(allTracks) { allTracks.take(200) }
    @Composable fun more(n: Int, what: String) {
        if (n > 0) Text("$n more $what. Refine the search to see them", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = Muted)
    }
    Column {
        SearchBox(ui.query, { ui.query = it }, "Artist, album, track or genre", focus = ui.searchTaps)
        LazyColumn(contentPadding = listPadding()) {
            if (q.length == 1) item { Note("Type at least 2 letters") }
            else if (q.length >= 2 && genres.isEmpty() && artists.isEmpty() && albums.isEmpty() && playlists.isEmpty() && tracks.isEmpty()) item {
                Note("Nothing found for “$q”" + when (ui.libraryFilter) { LikeFilter.All -> ""; LikeFilter.Liked -> " among liked tracks"; LikeFilter.NotLiked -> " among tracks that aren't liked" })
                if (ui.libraryFilter != LikeFilter.All) ListRow(Icons.Default.Search, "Search all tracks", null) { ui.setLibraryFilter(LikeFilter.All) }
            }
            if (artists.isNotEmpty()) item { SectionTitle("Artists") }
            items(artists.take(10), key = { "r" + it.first }) { (name, albums) -> ArtistRow(ui, name, albums, inTab = Tab.Library) }
            item { more(artists.size - 10, "artists") }
            if (genres.isNotEmpty()) item { SectionTitle("Genres") }
            items(genres.take(5), key = { "g" + it.first }) { (name, albums) ->
                ListRow(Icons.Default.Category, name, plural(albums.size, "album")) { ui.open(Screen.GenreView(name), Tab.Library) }
            }
            if (playlists.isNotEmpty()) item { SectionTitle("Playlists") }
            items(playlists, key = { "p" + it.id }) { p ->
                ListRow(Icons.AutoMirrored.Filled.QueueMusic, p.name, plural(p.trackIds.size, "track")) { ui.open(Screen.PlaylistView(p.id), Tab.Playlists) }
            }
            if (albums.isNotEmpty()) item { SectionTitle("Albums") }
            items(albums.take(30), key = { "a" + it.id }) { AlbumRow(ui, it) }
            item { more(albums.size - 30, "albums") }
            if (tracks.isNotEmpty()) item { SectionTitle("Tracks") }
            itemsIndexed(tracks, key = { _, t -> "t" + t.id }) { i, t ->
                TrackRow(ui, t, showCover = true, onClick = { focusManager.clearFocus(); ui.play(tracks, i, name = "Search “$q”") })
            }
            item { more(allTracks.size - tracks.size, "tracks") }
            if (q.length >= 2) item {
                ListRow(Icons.Default.TravelExplore, "Search Soulseek for “$q”", "Download albums through the computer") {
                    focusManager.clearFocus(); ui.open(Screen.AddAlbumsView(q))
                }
            }
            if (q.isEmpty()) item {
                ListRow(Icons.Default.Download, "Add albums", "Search Soulseek or open a .torrent, downloaded on the computer") {
                    focusManager.clearFocus(); ui.open(Screen.AddAlbumsView())
                }
            }
        }
    }
}

/** Asks before downloading [tracks], or with [remove] before removing their downloads, with their number and size. */
@UnstableApi
@Composable
fun DownloadDialog(ui: Ui, key: String, title: String, tracks: List<Track>, remove: Boolean, dismiss: () -> Unit) {
    val what = remember(tracks) {
        val todo = tracks.filter { remove || !ui.library.isDownloaded(it) }
        "${plural(todo.size, "track")}, ${formatSize(todo.distinctBy { it.path }.sumOf { it.size })}"
    }
    AlertDialog(
        dismiss, containerColor = Gray2,
        title = { Text(if (remove) "Remove the download of “$title”?" else "Download “$title”?") },
        text = { Text(if (remove) "$what. The tracks stay in your library." else what) },
        confirmButton = {
            TextButton({ dismiss(); if (remove) ui.deleteDownloads(tracks) else ui.download(key, title, tracks) }) { Text(if (remove) "Remove" else "Download") }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } },
    )
}

/**
 * Download, add to playlist and a menu on the left, shuffle and a large play button on the right.
 * [count] shows the number of tracks; [menu] adds rows to the menu after "Play next" and "Add to queue".
 * With [order] the menu also picks how the screen sorts its tracks, offering the orders that change something in [all] of them, before any filter.
 * [source] is what the queue can be built from again, see [SavedQueue].
 */
@UnstableApi
@Composable
fun PlayButtons(
    ui: Ui, key: String, title: String, tracks: List<Track>, count: Boolean = false, order: TrackListOrder? = null, all: List<Track> = tracks, source: String = "",
    menu: (@Composable ColumnScope.(close: () -> Unit) -> Unit)? = null,
) {
    val dl = downloadProgress(ui, tracks)
    val allDownloaded = remember(tracks, ui.version, dl == null) { tracks.isNotEmpty() && tracks.all { ui.library.isDownloaded(it) } }
    var open by remember { mutableStateOf(false) }
    var sorting by remember { mutableStateOf(false) }
    val close = { open = false; sorting = false }
    val sorts = remember(all, ui.version, order == null) { if (order == null) emptyList() else sortsFor(ui, all) }
    // A whole album or playlist is a lot of data: downloading and removing it are confirmed with its size.
    var confirm by remember { mutableStateOf(false) }
    if (confirm) DownloadDialog(ui, key, title, tracks, remove = allDownloaded) { confirm = false }
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        // The icons are smaller than their touch areas; the offset puts the first one on the edge of the text above.
        Row(Modifier.offset(x = (-10).dp), verticalAlignment = Alignment.CenterVertically) {
            if (dl != null) Box(Modifier.size(44.dp).clip(CircleShape).clickable { ui.open(Screen.Downloads) }, Alignment.Center) { DownloadRing(dl, 24.dp, MaterialTheme.colorScheme.primary) }
            else if (allDownloaded) SmallIcon(Icons.Default.DownloadDone, MaterialTheme.colorScheme.primary, 24.dp) { confirm = true }
            else SmallIcon(Icons.Default.Download, Color(0xFFC9C9C9), 24.dp, description = "Download") { confirm = true }
            SmallIcon(Icons.AutoMirrored.Filled.PlaylistAdd, Color(0xFFC9C9C9), 24.dp) { ui.addToPlaylist = tracks }
            Box {
                SmallIcon(Icons.Default.MoreHoriz, Color(0xFFC9C9C9), 24.dp) { open = true }
                DropdownMenu(open, close, containerColor = Gray2) {
                    if (sorting && order != null) sorts.forEach { s ->
                        DropdownMenuItem({ Text(s.title) }, { close(); order.pick(ui, s) }, trailingIcon = {
                            if (s == order.sort) Icon(if (s == ListSort.Random) Icons.Default.Shuffle else if (order.reversed) Icons.Default.ArrowUpward else Icons.Default.ArrowDownward, null, Modifier.size(18.dp))
                        })
                    } else {
                        DropdownMenuItem({ Text("Play next") }, { close(); ui.playNext(tracks) }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.PlaylistPlay, null) })
                        DropdownMenuItem({ Text("Add to queue") }, { close(); ui.addToEnd(tracks) }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null) })
                        if (order != null && sorts.size > 1) DropdownMenuItem({ Text("Sort: ${order.sort.title}") }, { sorting = true },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.Sort, null) })
                        menu?.invoke(this, close)
                    }
                }
            }
            if (count) Text(plural(tracks.size, "track"), Modifier.padding(start = 4.dp), style = MaterialTheme.typography.bodySmall, color = Muted)
        }
        Spacer(Modifier.weight(1f))
        SmallIcon(Icons.Default.Shuffle, MaterialTheme.colorScheme.onSurface, 26.dp, description = "Shuffle") { ui.play(tracks, shuffled = true, name = title, source = source) }
        Box(
            Modifier.padding(start = 4.dp).size(56.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary).clickable { ui.play(tracks, name = title, source = source) },
            Alignment.Center,
        ) { Icon(Icons.Default.PlayArrow, "Play", Modifier.size(30.dp), tint = Color.Black) }
    }
}

@UnstableApi
@Composable
fun AlbumScreen(ui: Ui, a: Album) {
    val order = rememberTrackListOrder()
    val tracks = remember(a, order.sort, order.reversed, ui.version) { order.apply(ui, a.tracks) }
    LazyColumn(contentPadding = listPadding()) {
        item {
            Column {
                Box(Modifier.fillMaxWidth().padding(top = 4.dp), Alignment.Center) {
                    Cover(ui, a.cover, 232.dp, Modifier.shadow(16.dp, RoundedCornerShape(8.dp)), RoundedCornerShape(8.dp))
                }
                Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp)) {
                    Text(a.title, Modifier.copyOnHold(ui, a.title), style = MaterialTheme.typography.headlineMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text(
                        a.artist, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.copyOnHold(ui, a.artist) { ui.open(Screen.ArtistView(a.artist), Tab.Library) }.padding(vertical = 4.dp),
                    )
                    Text(
                        listOfNotNull(a.year?.toString(), plural(a.tracks.size, "track"), formatLong(a.duration)).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = Muted,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        a.genres.distinctBy(::genreKey).forEach { g ->
                            Text(
                                g, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.copyOnHold(ui, g) { ui.open(Screen.GenreView(g), Tab.Library) }.padding(vertical = 6.dp),
                            )
                        }
                    }
                    RatingPicker(ui.rating(a)) { ui.setRating(a, it) }
                }
                Box(Modifier.padding(horizontal = 20.dp)) { PlayButtons(ui, a.id, a.title, tracks, order = order, source = "album:${a.id}", menu = { close ->
                    if (ui.library.soundFile.exists()) DropdownMenuItem({ Text("Similar albums") }, { close(); ui.open(Screen.SimilarAlbumsView(a)) },
                        leadingIcon = { Icon(Icons.Default.GraphicEq, null) })
                    DropdownMenuItem({ Text("Delete from bucket") }, { close(); ui.deleting = Ui.DeleteRequest(a.title, a.tracks, true) },
                        leadingIcon = { Icon(Icons.Default.DeleteForever, null) })
                }) }
            }
        }
        itemsIndexed(tracks, key = { _, t -> t.id }) { i, t -> TrackRow(ui, t, showCover = false, onClick = { ui.play(tracks, i, name = a.title, source = "album:${a.id}") }) }
    }
}

// ---------------- playlists, liked, history ----------------

/** A row that opens Obsessions: the obsession of the week with its cover, or the title when there is none. */
@UnstableApi
@Composable
fun ObsessionRow(ui: Ui, cat: Catalog, modifier: Modifier = Modifier) {
    val t = ui.currentObsession()?.let { cat.byId[it.trackId] }
    Row(
        modifier.fillMaxWidth().height(64.dp).clip(RoundedCornerShape(12.dp)).background(Gray1)
            .clickable { ui.open(Screen.ObsessionsView, Tab.Playlists) }.padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (t != null) Cover(ui, t.album.cover, 40.dp) else Icon(Icons.Default.AutoAwesome, null, Modifier.size(22.dp), tint = Color(0xFFC9C9C9))
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(if (t != null) "Obsession of the week" else "Obsessions", style = MaterialTheme.typography.titleSmall, maxLines = 1)
            if (t != null) Text("${t.title} · ${t.artist}", style = MaterialTheme.typography.bodySmall, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (t != null) Icon(Icons.Default.AutoAwesome, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
    }
}

/** Covers of the first four albums of a playlist in a square, or the first cover when there are fewer. */
@UnstableApi
@Composable
fun PlaylistArt(ui: Ui, covers: List<String?>) {
    if (covers.size < 4) { Cover(ui, covers.firstOrNull(), 56.dp); return }
    Column(Modifier.size(56.dp).clip(RoundedCornerShape(6.dp))) {
        covers.chunked(2).forEach { row -> Row { row.forEach { Cover(ui, it, 28.dp, shape = RectangleShape) } } }
    }
}

@UnstableApi
@Composable
fun PlaylistsTab(ui: Ui, cat: Catalog) {
    val lists = remember(ui.version) { ui.app.playlists.all }
    val likedCount = remember(cat, ui.version) { cat.tracks.count { ui.library.isLiked(it) } }
    // Covers and the total time of each playlist, for its row.
    val details = remember(lists, cat) {
        lists.associate { p ->
            val tracks = ui.playlistTracks(p, cat)
            p.id to (tracks.map { it.album }.distinct().take(4).map { it.cover } to tracks.sumOf { it.duration })
        }
    }
    LazyColumn(contentPadding = listPadding()) {
        item {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.fillMaxWidth().height(88.dp).clip(RoundedCornerShape(12.dp))
                        .background(Brush.linearGradient(listOf(LikedTint, Color(0xFF2A1D22)))).clickable { ui.open(Screen.LikedView) }.padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(52.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)), Alignment.Center) {
                        Icon(Icons.Default.Favorite, null, Modifier.size(26.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                    Column(Modifier.padding(start = 14.dp)) {
                        Text("Liked", style = MaterialTheme.typography.titleLarge)
                        Text(plural(likedCount, "track"), style = MaterialTheme.typography.bodySmall, color = Color(0xFFC9C9C9))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    @Composable fun tile(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) = Row(
                        Modifier.weight(1f).height(64.dp).clip(RoundedCornerShape(12.dp)).background(Gray1).clickable(onClick = onClick).padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(icon, null, Modifier.size(22.dp), tint = Color(0xFFC9C9C9))
                        Text(text, Modifier.padding(start = 10.dp), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    tile("History", Icons.Default.History) { ui.open(Screen.HistoryView) }
                    tile("Recently added", Icons.Default.LibraryAdd) {
                        ui.prefs.albumSort.set(AlbumSort.Recent.name); ui.showSection(LibrarySection.Albums); ui.stacks[Tab.Library] = listOf(Screen.Root); ui.tab = Tab.Library
                    }
                }
            }
            ObsessionRow(ui, cat, Modifier.padding(horizontal = 20.dp))
            Text("Your playlists", Modifier.padding(20.dp, 18.dp, 20.dp, 6.dp), style = MaterialTheme.typography.titleLarge)
            if (lists.isEmpty()) ListRow(Icons.Default.Add, "New playlist", null) { ui.newPlaylist = true }
        }
        items(lists, key = { it.id }) { p ->
            val (covers, time) = details[p.id] ?: (emptyList<String?>() to 0.0)
            Row(
                Modifier.fillMaxWidth().clickable { ui.open(Screen.PlaylistView(p.id)) }.padding(horizontal = 20.dp).height(72.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PlaylistArt(ui, covers)
                Column(Modifier.padding(start = 14.dp)) {
                    Text(p.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${plural(p.trackIds.size, "track")} · ${formatLong(time)}", style = MaterialTheme.typography.bodySmall, color = Muted)
                }
            }
        }
    }
    if (ui.newPlaylist) NameDialog("New playlist", "", { ui.newPlaylist = false }) { ui.createPlaylist(it) }
}

@Composable
fun NameDialog(title: String, initial: String, dismiss: () -> Unit, done: (String) -> Unit) {
    // The old name is selected and the keyboard opens at once, so typing replaces it.
    var name by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        dismiss, containerColor = Gray2, title = { Text(title) },
        text = { OutlinedTextField(name, { name = it }, Modifier.focusRequester(focus), singleLine = true, placeholder = { Text("Name") }) },
        confirmButton = { TextButton({ done(name.text); dismiss() }, enabled = name.text.isNotBlank()) { Text("OK") } },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } },
    )
}

@UnstableApi
@Composable
fun PlaylistScreen(ui: Ui, cat: Catalog, id: String) {
    val p = remember(ui.version, id) { ui.app.playlists.get(id) }
    if (p == null) { Placeholder("Playlist was deleted"); return }
    // Tracks are kept in the order they were added; the newest are shown first, so edits work on the reversed list.
    val tracks = remember(p, cat) { ui.playlistTracks(p, cat).asReversed() }
    val ids = remember(tracks) { tracks.map { it.id } }
    // Where each row stands in the playlist, which also keeps tracks that are not in the catalog.
    val places = remember(p, cat) { p.trackIds.asReversed().withIndex().filter { it.value in cat.byId }.map { it.index } }
    val keys = remember(ids) { stableKeys(ids) }
    var renaming by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    fun edit(f: MutableList<String>.() -> Unit) = ui.editPlaylist(id) { pl -> pl.copy(trackIds = pl.trackIds.reversed().toMutableList().apply(f).reversed()) }
    val dragging = rememberRowDrag(listState, keys, LocalListBottom.current) { from, to -> edit { add(places[to], removeAt(places[from])) } }
    fun dropAt(i: Int): Unit = edit { removeAt(places[i]) }
    var q by rememberSaveable { mutableStateOf("") }
    val fq = remember(q) { Query(q) }
    // Rows keep their playlist index so remove works on the filtered list; dragging is off while filtering.
    val likeFilter = ui.libraryFilter
    val order = rememberTrackListOrder()
    val sorted = remember(tracks, likeFilter, ui.version, order.sort, order.reversed, order.picked) {
        order.shown(ui, tracks.indices.filter { ui.shows(tracks[it]) }) { tracks[it] }
    }
    val shown = remember(sorted, fq) { sorted.list.filterBy(fq) { tracks[it].searchKey } }
    val drag = fq.isEmpty() && likeFilter == LikeFilter.All && order.isOwn
    // The header counts what the like filter and the picked groups show.
    val counted = remember(sorted) { sorted.list.map { tracks[it] } }
    // Some groups of a playlist can't be built again from the playlist.
    val source = if (order.picked.isEmpty()) "playlist:$id" else ""
    val shownTracks = remember(shown) { shown.map { tracks[it] } }
    val row = @Composable { pos: Int ->
        val i = shown[pos]
        TrackRow(
            ui, tracks[i], showCover = true, onClick = { ui.play(shownTracks, pos, name = p.name, source = source) },
            // Long press on the row selects it, so only the handle drags.
            dragHandle = if (drag) ({ DragHandle(Modifier.dragRow(dragging, keys[i])) }) else null,
            onSwipeLeft = { dropAt(i) }, swipeLeftLabel = "Remove from playlist",
            extraMenu = { close -> MenuItem("Remove from playlist", Icons.Default.RemoveCircleOutline, close) { dropAt(i) } },
        )
    }
    Column {
        FilterField(ui, q) { q = it }
        Box {
            LazyColumn(state = listState, contentPadding = listPadding()) {
                item(key = "header") {
                    Column {
                        ScreenTitle(p.name, "${plural(counted.size, "track")} · ${formatLong(counted.sumOf { it.duration })}")
                        Box(Modifier.padding(horizontal = 20.dp)) {
                            PlayButtons(ui, "playlist:$id", p.name, shownTracks, order = order, all = tracks, source = source, menu = { close ->
                                DropdownMenuItem({ Text("Rename") }, { close(); renaming = true }, leadingIcon = { Icon(Icons.Default.Edit, null) })
                                DropdownMenuItem({ Text("Delete") }, { close(); confirmDelete = true }, leadingIcon = { Icon(Icons.Default.Delete, null) })
                            })
                        }
                        Box(Modifier.padding(horizontal = 20.dp)) { GroupPills(sorted.groups, order.picked) { order.picked = it } }
                    }
                }
                if (shown.isEmpty()) item { Note(if (tracks.isEmpty()) "No tracks yet. “Add to playlist” is in the menu of every track" else whyEmpty(ui, q, "")) }
                items(shown.size, key = { keys[shown[dragging.rowAt(it)]] }) { place ->
                    val pos = dragging.rowAt(place)
                    DragPlace(dragging, pos) { row(pos) }
                }
            }
            DraggedRow(dragging) { row(it) }
        }
    }
    if (renaming) NameDialog("Rename playlist", p.name, { renaming = false }) { n -> ui.editPlaylist(id) { it.copy(name = n.trim()) } }
    if (confirmDelete) AlertDialog(
        { confirmDelete = false }, containerColor = Gray2, title = { Text("Delete “${p.name}”?") },
        text = { Text("The tracks stay in your library.") },
        confirmButton = { TextButton({ confirmDelete = false; ui.back(); ui.deletePlaylist(id) }) { Text("Delete") } },
        dismissButton = { TextButton({ confirmDelete = false }) { Text("Cancel") } },
    )
}

/**
 * List keys that stay with an item when it moves (with an index in the key the row would
 * be taken for another one); repeated ids get "#2", "#3"… so keys stay unique.
 */
fun stableKeys(ids: List<String>): List<String> {
    val seen = HashMap<String, Int>()
    return ids.map { id -> val n = seen.merge(id, 1, Int::plus)!!; if (n == 1) id else "$id#$n" }
}

val DragHandleWidth = 40.dp

@Composable
fun DragHandle(modifier: Modifier) =
    Box(modifier.size(DragHandleWidth, 60.dp), Alignment.Center) { Icon(Icons.Default.DragHandle, null, Modifier.size(20.dp), tint = Color(0xFF6E6E6E)) }

@UnstableApi
@Composable
fun LikedScreen(ui: Ui, cat: Catalog) {
    val order = rememberTrackListOrder()
    var q by rememberSaveable { mutableStateOf("") }
    val fq = remember(q) { Query(q) }
    val all = remember(cat, ui.version) { cat.tracks.filter { ui.library.isLiked(it) } }
    val sorted = remember(all, ui.version, order.sort, order.reversed, order.picked) { order.shown(ui, all) { it } }
    val liked = remember(sorted, fq) { sorted.list.filterBy(fq) { it.searchKey } }
    val source = if (order.picked.isEmpty()) "liked" else ""
    Column {
        FilterField(ui, q) { q = it }
        LazyColumn(contentPadding = listPadding()) {
            item {
                ScreenTitle("Liked", plural(liked.size, "track"))
                Box(Modifier.padding(horizontal = 20.dp)) {
                    PlayButtons(ui, "liked", "Liked", liked, order = order, all = all, source = source)
                }
                Box(Modifier.padding(horizontal = 20.dp)) { GroupPills(sorted.groups, order.picked) { order.picked = it } }
            }
            if (liked.isEmpty()) item { Note(if (q.isBlank()) "No liked tracks yet" else "Nothing found for “${q.trim()}”") }
            itemsIndexed(liked, key = { _, t -> t.id }) { i, t -> TrackRow(ui, t, showCover = true, onClick = { ui.play(liked, i, name = "Liked", source = source) }) }
        }
    }
}

private enum class Period(val label: String, val days: Int?) { Week("7 days", 7), Month("30 days", 30), Year("Year", 365), All("All time", null) }

@UnstableApi
@Composable
fun HistoryScreen(ui: Ui, cat: Catalog) {
    var period by rememberSaveable { mutableStateOf(Period.Month) }
    var device by rememberSaveable { mutableStateOf<String?>(null) }
    val allPlays = remember(ui.version) { ui.app.history.all() }
    // Plays from before cmus wrote history have no device; they are all from the phone.
    val devices = remember(allPlays) { allPlays.map { it.device.ifEmpty { History.DEVICE } }.distinct().sorted() }
    val plays = remember(allPlays, device) { if (device == null) allPlays else allPlays.filter { it.device.ifEmpty { History.DEVICE } == device } }
    val since = period.days?.let { System.currentTimeMillis() - it * 86_400_000L } ?: 0L
    val inPeriod = remember(plays, period) { plays.filter { it.time >= since } }
    // Every play of the period by day, newest first, for "what was that yesterday evening".
    val days = remember(inPeriod) {
        val zone = ZoneId.systemDefault()
        inPeriod.asReversed().distinctBy { it.time to it.trackId }
            .mapNotNull { p -> cat.byId[p.trackId]?.let { p.time to it } }
            .groupBy { (time, _) -> Instant.ofEpochMilli(time).atZone(zone).toLocalDate() }.toList()
    }
    val topTracks = remember(inPeriod) {
        inPeriod.groupingBy { it.trackId }.eachCount().entries.sortedByDescending { it.value }.take(10)
            .mapNotNull { (id, n) -> cat.byId[id]?.let { it to n } }
    }
    val topArtists = remember(inPeriod) {
        inPeriod.mapNotNull { cat.byId[it.trackId]?.album?.artist }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(10)
    }
    val topAlbums = remember(inPeriod) {
        inPeriod.mapNotNull { cat.byId[it.trackId]?.album }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(10)
    }
    // Albums played through (at least half of their tracks) in the period, to rate them for the diary.
    val listened = remember(inPeriod) {
        inPeriod.asReversed().mapNotNull { cat.byId[it.trackId] }.distinct().groupBy { it.album }
            .filter { (a, played) -> a.tracks.size >= 3 && played.size * 2 >= a.tracks.size }.keys.toList()
    }
    val unrated = listened.filter { ui.rating(it) == null }
    val forgotten = remember(plays) {
        val halfYear = System.currentTimeMillis() - 180 * 86_400_000L
        plays.mapNotNull { p -> cat.byId[p.trackId]?.album?.let { it to p.time } }
            .groupBy({ it.first }, { it.second })
            .filter { (_, times) -> times.size >= 3 && times.max() < halfYear }
            .keys.take(20)
    }
    val albumsOf = remember(cat) { cat.artists.toMap() }
    LazyColumn(contentPadding = listPadding()) {
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Period.entries.forEach { p -> Pill(p.label, active = p == period) { period = p } }
            }
            if (devices.size > 1) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("All devices", active = device == null) { device = null }
                devices.forEach { d -> Pill(d.replaceFirstChar { it.uppercase() }, active = d == device) { device = d } }
            }
            if (inPeriod.isNotEmpty()) Text(
                "${plays(inPeriod.size)} · ${formatLong(inPeriod.sumOf { cat.byId[it.trackId]?.duration ?: 0.0 })} listened",
                Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium,
            )
            else Note(if (plays.isEmpty()) "Nothing yet. A play counts after half the track or 4 minutes" else "Nothing played in this period")
        }
        if (ui.currentObsession() != null) item { ObsessionRow(ui, cat, Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) }
        if (topTracks.isNotEmpty()) item { SectionTitle("Top tracks") }
        itemsIndexed(topTracks, key = { _, p -> "t" + p.first.id }) { i, (t, n) ->
            TrackRow(ui, t, showCover = true, onClick = { ui.play(topTracks.map { it.first }, i, name = "Top tracks") }, subtitle = "${plays(n)} · ${t.artist}")
        }
        if (unrated.isNotEmpty()) item { SectionTitle("Listened, not rated") }
        items(unrated, key = { "u" + it.id }) { a ->
            Column {
                AlbumRow(ui, a)
                Box(Modifier.padding(start = 80.dp, end = 20.dp, bottom = 8.dp)) { RatingPicker(null) { ui.setRating(a, it) } }
            }
        }
        if (topAlbums.isNotEmpty()) item { SectionTitle("Top albums") }
        items(topAlbums, key = { "b" + it.key.id }) { (a, n) -> AlbumRow(ui, a, "${plays(n)} · ${a.artist}") }
        if (topArtists.isNotEmpty()) item { SectionTitle("Top artists") }
        items(topArtists, key = { "a" + it.key }) { (name, n) -> ArtistRow(ui, name, albumsOf[name].orEmpty(), plays(n), Tab.Library) }
        if (forgotten.isNotEmpty()) item { SectionTitle("Haven't played in a while") }
        items(forgotten, key = { "f" + it.id }) { a -> AlbumRow(ui, a) }
        days.forEach { (day, entries) ->
            item(key = "d$day") { SectionTitle(dayLabel(day)) }
            // A tap plays on from that track in the order it was listened to then.
            val inOrder = entries.asReversed().map { it.second }
            itemsIndexed(entries, key = { _, (time, t) -> "h$time${t.id}" }) { i, (time, t) ->
                TrackRow(ui, t, showCover = true, onClick = { ui.play(inOrder, entries.size - 1 - i, name = "History, ${dayLabel(day)}") }, subtitle = "${clock.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))} · ${t.artist}")
            }
        }
    }
}

val clock: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** "Today", "Yesterday", "Monday, 8 December". */
fun dayLabel(day: LocalDate): String {
    val today = LocalDate.now()
    return when (day) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> day.format(DateTimeFormatter.ofPattern(if (day.year == today.year) "EEEE, d MMMM" else "d MMMM yyyy", Locale.ENGLISH))
    }
}

fun plays(n: Int) = plural(n, "play")

@Composable
fun Placeholder(text: String) = Box(Modifier.fillMaxSize(), Alignment.Center) { Text(text, color = Muted) }

package dev.buyolitsez.b2player

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CoroutineScope
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyLayoutScrollScope
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/** Height of the mini player and tabs drawn over the bottom of every list; lists pad their end by it. */
val LocalListBottom = compositionLocalOf { 0.dp }

@Composable
fun listPadding(top: Dp = 0.dp) = PaddingValues(top = top, bottom = LocalListBottom.current)

@UnstableApi
@Composable
fun Cover(ui: Ui, key: String?, size: Dp?, modifier: Modifier = Modifier, shape: Shape = RoundedCornerShape(if (size != null && size <= 64.dp) 4.dp else 6.dp)) {
    val small = size != null && size <= 64.dp
    val loaded by produceState(key?.let { ui.covers.cached(it, small) }, key) { value = key?.let { ui.covers.load(it, small) } }
    // A new cover in memory shows in the same frame; one from disk replaces the old cover once decoded.
    val bmp = key?.let { ui.covers.cached(it, small) } ?: loaded
    val m = (if (size != null) modifier.size(size) else modifier.aspectRatio(1f)).clip(shape).background(Gray2)
    Box(m, Alignment.Center) {
        val b = bmp
        // The thin line keeps a black cover visible on the black background.
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize().border(1.dp, Color.White.copy(alpha = 0.1f), shape), contentScale = ContentScale.Crop)
        else Icon(Icons.Default.Album, null, tint = Muted)
    }
}

@Composable
fun SmallIcon(icon: ImageVector, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant, size: Dp = 20.dp, modifier: Modifier = Modifier, description: String? = null, onClick: () -> Unit) {
    Box(modifier.size(44.dp).clip(CircleShape).clickable(onClick = onClick), Alignment.Center) {
        Icon(icon, description, Modifier.size(size), tint = tint)
    }
}

/**
 * A LaunchedEffect for loops: [block] runs only while the app is on screen and starts again on return to it.
 * A plain LaunchedEffect goes on in the background, for hours under music with the screen off.
 */
@Composable
fun VisibleEffect(vararg keys: Any?, block: suspend CoroutineScope.() -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, *keys) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED, block) }
}

/** Download progress of [tracks] (by size; downloaded ones count as done), or null when none of them is queued. */
@UnstableApi
@Composable
fun downloadProgress(ui: Ui, tracks: List<Track>): Float? {
    val queued = DownloadWorker.progress.collectAsState()
    // derived, so that a progress step of another track does not recompose this one
    val progress by remember(tracks) {
        val files = tracks.distinctBy { it.path }
        derivedStateOf {
            val q = queued.value
            if (files.none { it.path in q }) null
            else (files.sumOf { t -> t.size * (q[t.path] ?: if (ui.library.isDownloaded(t)) 1f else 0f).toDouble() } /
                files.sumOf { it.size }.coerceAtLeast(1)).toFloat()
        }
    }
    return progress
}

/** A ring that fills with [progress] around a download arrow. */
@Composable
fun DownloadRing(progress: Float, size: Dp, color: Color) {
    val shown by animateFloatAsState(progress, label = "download")
    Box(Modifier.size(size), Alignment.Center) {
        CircularProgressIndicator({ shown }, Modifier.fillMaxSize(), color = color, strokeWidth = size / 10, trackColor = color.copy(alpha = 0.25f), gapSize = 0.dp)
        Icon(Icons.Default.ArrowDownward, null, Modifier.size(size * 0.55f), tint = color)
    }
}

/** Small mark in track rows: a ring while the track downloads, a check once it is on the phone. */
@UnstableApi
@Composable
fun DownloadMark(ui: Ui, t: Track) {
    val p = downloadProgress(ui, listOf(t))
    if (p != null) Box(Modifier.padding(start = 6.dp)) { DownloadRing(p, 14.dp, Muted) }
    else if (ui.downloaded(t)) Icon(Icons.Default.DownloadDone, null, Modifier.padding(start = 6.dp).size(14.dp), tint = Muted)
}

/** A rounded chip; [active] fills it light. With [progress], a download ring stands in place of the icon. */
@Composable
fun Pill(text: String, icon: ImageVector? = null, active: Boolean = false, progress: Float? = null, enabled: Boolean = true, onClick: () -> Unit) {
    val c = if (active) Color.Black else MaterialTheme.colorScheme.onSurface
    Row(
        Modifier.height(34.dp).alpha(if (enabled) 1f else 0.4f).clip(RoundedCornerShape(50)).background(if (active) Color(0xFFF2F2F2) else Gray2)
            .clickable(enabled, onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (progress != null) { DownloadRing(progress, 16.dp, c); Spacer(Modifier.width(6.dp)) }
        else if (icon != null) { Icon(icon, null, Modifier.size(16.dp), tint = c); Spacer(Modifier.width(6.dp)) }
        Text(text, style = MaterialTheme.typography.labelLarge, color = c)
    }
}

/** Scrolls a row of chips sideways; those that don't fit fade out at the edge instead of being cut off. */
fun Modifier.fadingScroll(state: ScrollState) = graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithContent {
    drawContent()
    val w = 40.dp.toPx()
    if (state.canScrollForward) drawRect(Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), size.width - w, size.width), blendMode = BlendMode.DstIn)
    if (state.canScrollBackward) drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), 0f, w), blendMode = BlendMode.DstIn)
}.horizontalScroll(state)

/**
 * Filled rounded search field without an outline. Each new [focus] above 0 (a tap on a search button) makes it take
 * the focus and open the keyboard, one frame late so that the keyboard hiding on a screen change (see MainActivity)
 * does not close it again, with the previous text selected. The cross clears the text, and with [onClose] also closes the field.
 */
@Composable
fun SearchBox(value: String, onChange: (String) -> Unit, placeholder: String, focus: Int = 0, onClose: (() -> Unit)? = null, onSearch: () -> Unit = {}) {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val requester = remember { FocusRequester() }
    // With the cursor at the end of the text it starts with: a String field would put it before the text.
    var field by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    if (field.text != value) field = TextFieldValue(value, TextRange(value.length))
    // The previous text comes selected, so typing replaces it and a tap in the field lets one edit it.
    LaunchedEffect(focus) {
        if (focus > 0) { field = field.copy(selection = TextRange(0, field.text.length)); awaitFrame(); runCatching { requester.requestFocus() }; keyboard?.show() }
    }
    TextField(
        field, { field = it; if (it.text != value) onChange(it.text) }, Modifier.focusRequester(requester).fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), singleLine = true,
        placeholder = { Text(placeholder, color = Faint) }, leadingIcon = { Icon(Icons.Default.Search, null, tint = Muted) },
        trailingIcon = {
            if (value.isNotEmpty() || onClose != null) SmallIcon(Icons.Default.Close) {
                onChange("")
                onClose?.let { focusManager.clearFocus(); it() }
            }
        },
        shape = RoundedCornerShape(12.dp), textStyle = MaterialTheme.typography.bodyLarge,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Gray2, unfocusedContainerColor = Gray2,
            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
        ),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus(); onSearch() }),
    )
}

/**
 * Search field above a list, opened with the search button in the top bar (see [Ui.searchTaps]); the screen filters
 * its own list with a [Query] of the text, and offers the same text to the Search tab. A filled-in filter stays when coming back to the screen; the cross clears and closes it.
 */
@UnstableApi
@Composable
fun FilterField(ui: Ui, value: String, onChange: (String) -> Unit) {
    FilterField(ui.searchTaps, { ui.searchTaps = it }, value, onChange)
    // The same text in the whole library, for when what was looked for isn't in this list.
    val q = value.trim()
    if (q.isNotEmpty()) ListRow(Icons.Default.Search, "Search library for “$q”", null) { ui.searchLibrary(q) }
}

/** [FilterField] with its own count of search button taps, for the queue, which isn't a screen. */
@Composable
fun FilterField(taps: Int, setTaps: (Int) -> Unit, value: String, onChange: (String) -> Unit) {
    if (taps == 0 && value.isEmpty()) return
    // Typing in a kept filter opens it, so erasing its text doesn't hide the field.
    SearchBox(value, { if (taps == 0) setTaps(1); onChange(it) }, "Search", taps, onClose = { setTaps(0) })
}

/** "1 track", "18,204 tracks". */
fun plural(n: Int, one: String) = if (n == 1) "1 $one" else "${"%,d".format(Locale.ENGLISH, n)} ${one}s"

/** The length of many tracks together: "48 min", "3 h 20 min". */
fun formatLong(seconds: Double): String {
    val min = (seconds / 60).roundToInt()
    return if (min < 60) "$min min" else "${min / 60} h ${min % 60} min"
}

/** A line in place of an empty list. */
@Composable
fun Note(text: String) = Text(text, Modifier.padding(20.dp), color = Muted)

/** Why a list under the like filter and the search text [q] is empty; [empty] when it is neither of them. */
@UnstableApi
fun whyEmpty(ui: Ui, q: String = "", empty: String): String = when {
    q.isNotBlank() -> "Nothing found for “${q.trim()}”"
    ui.libraryFilter == LikeFilter.Liked -> "No liked tracks here"
    ui.libraryFilter == LikeFilter.NotLiked -> "Everything here is liked"
    else -> empty
}

/** A small grey label in capitals above a group of rows. */
@Composable
fun SectionTitle(s: String) =
    Text(s.uppercase(), Modifier.padding(20.dp, 22.dp, 20.dp, 6.dp), style = MaterialTheme.typography.labelMedium, color = Muted)

/** Large title at the top of a screen's content. */
@Composable
fun ScreenTitle(s: String, subtitle: String? = null, modifier: Modifier = Modifier.padding(horizontal = 20.dp)) {
    Row(modifier.padding(bottom = 4.dp), verticalAlignment = Alignment.Bottom) {
        Text(s, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.headlineLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (subtitle != null) Text(subtitle, Modifier.padding(start = 10.dp, bottom = 5.dp), style = MaterialTheme.typography.bodyMedium, color = Muted, maxLines = 1)
    }
}

/** Long press copies [text], the name shown here; a tap does [onClick], if there is any. */
@UnstableApi
@Composable
fun Modifier.copyOnHold(ui: Ui, text: String, onClick: (() -> Unit)? = null): Modifier {
    val haptic = LocalHapticFeedback.current
    return combinedClickable(
        interactionSource = null, indication = if (onClick != null) LocalIndication.current else null, onLongClickLabel = "Copy",
        onLongClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); ui.copy(text) }, onClick = onClick ?: {},
    )
}

/** A row of the track actions sheet. */
@Composable
fun MenuItem(text: String, icon: ImageVector, close: () -> Unit, color: Color? = null, action: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { close(); action() }.padding(horizontal = 24.dp).height(50.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(22.dp), tint = color ?: Muted)
        Text(text, Modifier.padding(start = 16.dp), style = MaterialTheme.typography.bodyLarge, color = color ?: Color.Unspecified)
    }
}

/** With [unlikeButton] a tap on the heart removes the like, for lists where likes are looked through. */
@UnstableApi
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackRow(
    ui: Ui, t: Track, showCover: Boolean, onClick: () -> Unit,
    queueIndex: Int? = null, dragHandle: (@Composable () -> Unit)? = null, dragModifier: Modifier = Modifier,
    subtitle: String? = null, extraMenu: (@Composable ColumnScope.(close: () -> Unit) -> Unit)? = null,
    onSwipeLeft: (() -> Unit)? = null, swipeLeftLabel: String? = null, unlikeButton: Boolean = false,
) {
    val active = if (queueIndex != null) queueIndex == ui.currentIndex else t.id == ui.currentId
    val accent = MaterialTheme.colorScheme.primary
    // Long press picks tracks for the actions in the top bar; the queue has its own long press, dragging.
    val selecting = queueIndex == null && ui.selection.isNotEmpty()
    val selected = selecting && ui.selection.any { it.id == t.id }
    val haptic = LocalHapticFeedback.current
    val click = if (queueIndex != null) Modifier.clickable(onClick = onClick)
        else Modifier.combinedClickable(onLongClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); ui.toggleSelected(t) }, onClick = { if (selecting) ui.toggleSelected(t) else onClick() })
    val row = @Composable {
        Row(
            Modifier.fillMaxWidth().then(dragModifier).then(click).background(if (selected) SwipeRow else Color.Transparent).padding(start = if (dragHandle != null) 0.dp else 20.dp, end = 4.dp).height(60.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            dragHandle?.invoke()
            if (showCover) Cover(ui, t.album.cover, 44.dp)
            else Text(t.number?.toString() ?: "", Modifier.width(22.dp), style = MaterialTheme.typography.bodyMedium, color = if (active) accent else Faint)
            Column(Modifier.weight(1f).padding(start = if (showCover) 16.dp else 12.dp)) {
                Text(
                    t.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge,
                    color = if (active) accent else MaterialTheme.colorScheme.onSurface,
                )
                // In an album the artist line only shows for tracks by someone else.
                val sub = subtitle ?: if (showCover) "${t.artist} · ${t.album.title}" else t.artist.takeIf { it != t.album.artist }
                if (sub != null) Text(sub, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            // Marks go before the duration, so durations line up at the right edge.
            if (ui.liked(t)) {
                if (unlikeButton && !selecting) SmallIcon(Icons.Default.Favorite, accent, description = "Remove like") { ui.setLiked(listOf(t), false) }
                else Icon(Icons.Default.Favorite, null, Modifier.padding(start = 6.dp).size(14.dp), tint = accent)
            }
            DownloadMark(ui, t)
            Text(formatTime(t.duration), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall, color = Muted)
            if (selecting) Icon(
                if (selected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked, null,
                Modifier.padding(13.dp).size(18.dp), tint = if (selected) accent else Muted,
            )
            else SmallIcon(Icons.Default.MoreVert, size = 18.dp) { ui.trackMenu = Ui.TrackMenuRequest(t, queueIndex, extraMenu) }
        }
    }
    if (!ui.prefs.swipeActions.value || selecting) { row(); return }
    // The state is remembered with the lambda it was created with, so the action goes through
    // rememberUpdatedState: otherwise it uses the track and queue index of the row's first composition.
    val onSwipe by rememberUpdatedState { v: SwipeToDismissBoxValue ->
        when {
            v == SwipeToDismissBoxValue.StartToEnd && queueIndex != null ->
                ui.moveInQueue(queueIndex, (ui.currentIndex + if (queueIndex > ui.currentIndex) 1 else 0).coerceAtMost(ui.queueIds.size - 1))
            v == SwipeToDismissBoxValue.StartToEnd -> ui.playNext(listOf(t))
            queueIndex != null -> ui.removeFromQueue(queueIndex)
            onSwipeLeft != null -> onSwipeLeft()
            else -> ui.addToEnd(listOf(t))
        }
    }
    val state = rememberSwipeToDismissBoxState(confirmValueChange = { v ->
        // The box can report one swipe more than once; act only on the first report.
        if (v != SwipeToDismissBoxValue.Settled && ui.swipeAllowed()) onSwipe(v)
        false
    })
    SwipeToDismissBox(state, backgroundContent = {
        // Rows are transparent over the screen's color, so the label shows only while swiping.
        if (state.dismissDirection == SwipeToDismissBoxValue.Settled) return@SwipeToDismissBox
        val toRight = state.dismissDirection == SwipeToDismissBoxValue.StartToEnd
        val label = when {
            toRight -> "Play next"
            queueIndex != null -> "Remove from queue"
            swipeLeftLabel != null -> swipeLeftLabel
            else -> "Add to queue"
        }
        Box(
            Modifier.fillMaxSize().background(SwipeRow).padding(horizontal = 20.dp),
            if (toRight) Alignment.CenterStart else Alignment.CenterEnd,
        ) { Text(label, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge) }
    }) { row() }
}

/** The top bar while tracks are selected: their count and actions; any action ends the selection. */
@UnstableApi
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelectionBar(ui: Ui, screen: Screen) {
    val sel = ui.selection
    val n = plural(sel.size, "track")
    fun act(action: () -> Unit) { ui.selection = emptyList(); action() }
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        navigationIcon = { IconButton({ ui.selection = emptyList() }) { Icon(Icons.Default.Close, "Cancel selection") } },
        title = { Text("${sel.size} selected", style = MaterialTheme.typography.titleLarge) },
        actions = {
            IconButton({ act { ui.addToPlaylist = sel } }) { Icon(Icons.AutoMirrored.Filled.PlaylistAdd, "Add to playlist") }
            var menu by remember { mutableStateOf(false) }
            Box {
                IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, null) }
                DropdownMenu(menu, { menu = false }, containerColor = Gray2) {
                    @Composable fun item(text: String, icon: ImageVector, action: () -> Unit) =
                        DropdownMenuItem({ Text(text) }, { menu = false; act(action) }, leadingIcon = { Icon(icon, null) })
                    item("Play", Icons.Default.PlayArrow) { ui.play(sel) }
                    item("Play next", Icons.AutoMirrored.Filled.PlaylistPlay) { ui.playNext(sel) }
                    item("Add to queue", Icons.AutoMirrored.Filled.QueueMusic) { ui.addToEnd(sel) }
                    if (screen is Screen.PlaylistView) item("Remove from playlist", Icons.Default.RemoveCircleOutline) {
                        val ids = sel.map { it.id }.toSet()
                        ui.editPlaylist(screen.id) { pl -> pl.copy(trackIds = pl.trackIds.filter { it !in ids }) }
                    }
                    if (sel.all { ui.liked(it) }) item("Remove like", Icons.Outlined.FavoriteBorder) { ui.setLiked(sel, false) }
                    else item("Like", Icons.Default.Favorite) { ui.setLiked(sel, true) }
                    if (sel.all { ui.downloaded(it) }) item("Remove download", Icons.Default.Delete) { ui.deleteDownloads(sel) }
                    else item("Download", Icons.Default.Download) { ui.download("selection:" + sel.joinToString(",") { it.id }.hashCode(), n, sel) }
                    item("Delete from bucket", Icons.Default.DeleteForever) { ui.deleting = Ui.DeleteRequest(n, sel, false) }
                }
            }
        },
    )
}

/** The actions sheet of [Ui.trackMenu], one for the whole app. */
@UnstableApi
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackSheet(ui: Ui) {
    val req = ui.trackMenu ?: return
    val t = req.track
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val close = { ui.trackMenu = null }
    ModalBottomSheet(close, sheetState = sheet, containerColor = Color(0xFF1A1A1A)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Row(Modifier.padding(start = 20.dp, end = 8.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Cover(ui, t.album.cover, 52.dp)
                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                    Text(t.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("${t.artist} · ${t.album.title}", style = MaterialTheme.typography.bodySmall, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val liked = ui.liked(t)
                SmallIcon(if (liked) Icons.Default.Favorite else Icons.Outlined.FavoriteBorder, if (liked) MaterialTheme.colorScheme.primary else Muted, 24.dp) { ui.toggleLike(t) }
            }
            Row(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                @Composable fun tile(text: String, icon: ImageVector, action: () -> Unit) = Column(
                    Modifier.weight(1f).height(72.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFF262626)).clickable { close(); action() },
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(icon, null, Modifier.size(22.dp))
                    Text(text, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                }
                tile("Play next", Icons.AutoMirrored.Filled.PlaylistPlay) { ui.playNext(listOf(t)) }
                if (req.queueIndex == null) tile("Add to queue", Icons.AutoMirrored.Filled.QueueMusic) { ui.addToEnd(listOf(t)) }
                else tile("Remove", Icons.Default.RemoveCircleOutline) { ui.removeFromQueue(req.queueIndex) }
                tile("Playlists", Icons.AutoMirrored.Filled.PlaylistAdd) { ui.addToPlaylist = listOf(t) }
            }
            req.extra?.invoke(this, close)
            val obsession = ui.currentObsession()?.trackId == t.id
            MenuItem(if (obsession) "Edit obsession" else "Set as obsession", Icons.Default.AutoAwesome, close) { ui.obsessing = t }
            if (ui.downloaded(t)) MenuItem("Remove download", Icons.Default.Delete, close) { ui.deleteDownloads(listOf(t)) }
            else MenuItem("Download", Icons.Default.Download, close) { ui.download(t.id, t.title, listOf(t)) }
            // Hide the links to the screen that is already open.
            val here = if (ui.nowOpen) null else ui.stack().last()
            if (ui.library.soundFile.exists() && here != Screen.SimilarView(t)) MenuItem("Similar tracks", Icons.Default.GraphicEq, close) { ui.open(Screen.SimilarView(t), Tab.Library) }
            if (here != Screen.AlbumView(t.album)) MenuItem("Go to album", Icons.Default.Album, close) { ui.open(Screen.AlbumView(t.album), Tab.Library) }
            if (here != Screen.ArtistView(t.album.artist)) MenuItem("Go to artist", Icons.Default.Person, close) { ui.open(Screen.ArtistView(t.album.artist), Tab.Library) }
            if (here != Screen.FolderView(t.album.dir)) MenuItem("Show folder", Icons.Default.Folder, close) { ui.open(Screen.FolderView(t.album.dir), Tab.Library) }
            MenuItem("Share", Icons.Default.Share, close) { ui.share(t) }
            MenuItem("Track info", Icons.Default.Info, close) { ui.trackInfo = t }
            MenuItem("Delete from bucket", Icons.Default.DeleteForever, close, MaterialTheme.colorScheme.error) { ui.deleting = Ui.DeleteRequest(t.title, listOf(t), false) }
        }
    }
}

/** Asks before deleting [Ui.deleting] from the bucket, with the other tracks of their files. */
@UnstableApi
@Composable
fun DeleteDialog(ui: Ui) {
    val req = ui.deleting ?: return
    val all = remember(req) {
        val paths = req.tracks.map { it.path }.toSet()
        ui.app.catalog.value?.tracks.orEmpty().filter { it.path in paths }
    }
    AlertDialog(
        { ui.deleting = null }, containerColor = Gray2, title = { Text("Delete “${req.title}” from the bucket?") },
        text = {
            Text("${plural(all.size, "track")}, ${formatSize(all.distinctBy { it.path }.sumOf { it.size })}. The bucket keeps deleted files for 30 days.")
        },
        confirmButton = { TextButton({ ui.deleting = null; if (req.back) ui.back(); ui.deleteFromBucket(all) }) { Text("Delete") } },
        dismissButton = { TextButton({ ui.deleting = null }) { Text("Cancel") } },
    )
}

/**
 * Dialog for "Add to playlist…": pick a playlist or create one. For one track it shows which
 * playlists have it, and a tap adds or removes it there, keeping the dialog open.
 */
@UnstableApi
@Composable
fun AddToPlaylistDialog(ui: Ui) {
    val tracks = ui.addToPlaylist ?: return
    var name by remember { mutableStateOf("") }
    val lists = remember(ui.version) { ui.app.playlists.all }
    val single = tracks.singleOrNull()
    AlertDialog(
        onDismissRequest = { ui.addToPlaylist = null }, containerColor = Gray2,
        title = { Text(if (single != null) "“${single.title}” in playlists" else "Add ${plural(tracks.size, "track")} to") },
        text = {
            Column {
                lists.forEach { p ->
                    val has = single != null && single.id in p.trackIds
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            when {
                                single == null -> { ui.addToPlaylist(p, tracks); ui.addToPlaylist = null }
                                has -> ui.removeFromPlaylist(p, single)
                                else -> ui.addToPlaylist(p, tracks)
                            }
                        }.padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (has) Icon(Icons.Default.CheckCircle, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                        else Icon(Icons.AutoMirrored.Filled.QueueMusic, null, Modifier.size(20.dp), tint = Muted)
                        Text(p.name, Modifier.padding(start = 10.dp).weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${p.trackIds.size}", color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true, placeholder = { Text("New playlist name") })
            }
        },
        confirmButton = { TextButton({ ui.addToPlaylist = null }) { Text(if (single != null) "Done" else "Cancel") } },
        dismissButton = {
            TextButton({ ui.createPlaylist(name, tracks); ui.addToPlaylist = null }, enabled = name.isNotBlank()) { Text("Create") }
        },
    )
}

@UnstableApi
@Composable
/** [showArtist] false shows the year under each album instead, for a screen of one artist; [empty] shows when there are no albums. */
fun AlbumGrid(ui: Ui, albums: List<Album>, empty: String, header: (@Composable () -> Unit)? = null, showArtist: Boolean = true, label: ((Album) -> String?)? = null) {
    val cols = ui.prefs.gridColumns.value
    val offset = if (header != null) 1 else 0
    if (ui.prefs.albumGrid.value) Box {
        val state = rememberLazyGridState()
        LazyVerticalGrid(
            GridCells.Fixed(cols), state = state, contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = LocalListBottom.current + 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            if (header != null) item(span = { GridItemSpan(cols) }) { header() }
            if (albums.isEmpty()) item(span = { GridItemSpan(cols) }) { Text(empty, color = Muted) }
            items(albums, key = { it.id }) { a ->
                AlbumCard(ui, a, if (showArtist) a.artist else a.year?.toString() ?: "")
            }
        }
        FastScroller(albums.size, { state.firstVisibleItemIndex }, { state.scrollToItem(it) }, { label?.invoke(albums[it]) }, offset)
    } else Box {
        val state = rememberLazyListState()
        LazyColumn(state = state, contentPadding = listPadding()) {
            if (header != null) item { Box(Modifier.padding(horizontal = 20.dp)) { header() } }
            if (albums.isEmpty()) item { Note(empty) }
            items(albums, key = { it.id }) { AlbumRow(ui, it, if (showArtist) null else it.year?.toString() ?: "") }
        }
        FastScroller(albums.size, { state.firstVisibleItemIndex }, { state.scrollToItem(it) }, { label?.invoke(albums[it]) }, offset)
    }
}

/** An album as its cover with the rating on it and the title under it, as wide as [modifier] lets it be. */
@UnstableApi
@Composable
fun AlbumCard(ui: Ui, a: Album, subtitle: String, modifier: Modifier = Modifier) {
    Column(modifier.clickable { ui.open(Screen.AlbumView(a)) }) {
        Box(contentAlignment = Alignment.BottomEnd) {
            Cover(ui, a.cover, null, Modifier.fillMaxWidth())
            ui.rating(a)?.let { r ->
                Text(formatRating(r), Modifier.padding(4.dp).clip(RoundedCornerShape(4.dp)).background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 5.dp),
                    style = MaterialTheme.typography.labelMedium)
            }
        }
        Text(a.title, Modifier.padding(top = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
        Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = Muted)
    }
}

@UnstableApi
@Composable
fun AlbumRow(ui: Ui, a: Album, subtitle: String? = null) {
    Row(
        Modifier.fillMaxWidth().clickable { ui.open(Screen.AlbumView(a)) }.padding(horizontal = 20.dp).height(64.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(ui, a.cover, 48.dp)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(a.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            Text(
                subtitle ?: listOfNotNull(a.artist, a.year?.toString()).joinToString(" · "),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = Muted,
            )
        }
        ui.rating(a)?.let { Text(formatRating(it), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.titleSmall, color = Muted) }
    }
}


/** Ratings 1 to 10 in a row; the chosen one is highlighted. */
@Composable
fun RatingPicker(rating: Double?, onRate: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        (1..10).forEach { n ->
            val on = rating != null && rating >= n - 0.5 && rating < n + 0.5
            Box(
                Modifier.weight(1f).height(32.dp).clip(RoundedCornerShape(6.dp))
                    .background(if (on) MaterialTheme.colorScheme.primary else Gray2).clickable { onRate(n) },
                Alignment.Center,
            ) { Text("$n", style = MaterialTheme.typography.labelLarge, color = if (on) Color.Black else Muted) }
        }
    }
}

/** An artist with the cover of one of their albums in a circle. */
@UnstableApi
@Composable
fun ArtistRow(ui: Ui, name: String, albums: List<Album>, subtitle: String? = null, inTab: Tab? = null) {
    Row(
        Modifier.fillMaxWidth().clickable { ui.open(Screen.ArtistView(name), inTab) }.padding(start = 20.dp, end = 12.dp).height(64.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(ui, albums.firstOrNull { it.cover != null }?.cover, 48.dp, shape = CircleShape)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            Text(subtitle ?: plural(albums.size, "album"), style = MaterialTheme.typography.bodySmall, color = Muted)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Color(0xFF5C5C5C))
    }
}

@Composable
fun ListRow(icon: ImageVector?, title: String, subtitle: String?, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp).height(64.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Box(Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).background(Gray2), Alignment.Center) {
            Icon(icon, null, Modifier.size(22.dp), tint = Muted)
        }
        Column(Modifier.padding(start = if (icon != null) 16.dp else 0.dp).weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing?.invoke()
    }
}

/**
 * Fast scrolling for a long list: dragging along its right edge jumps to that share of the list, and a bubble
 * shows where it is, e.g. the artist's letter. Lay it over the list. [count] is the number of the list's own
 * items, which start at [offset] (after a header); [label] names the item at an index, null for no bubble.
 */
@Composable
fun FastScroller(count: Int, firstVisible: () -> Int, scrollTo: suspend (Int) -> Unit, label: (Int) -> String?, offset: Int = 0) {
    if (count < 50) return
    val scope = rememberCoroutineScope()
    var drag by remember { mutableStateOf<Float?>(null) }
    val accent = MaterialTheme.colorScheme.primary
    BoxWithConstraints(Modifier.fillMaxSize().padding(bottom = LocalListBottom.current)) {
        val height = constraints.maxHeight.toFloat()
        val thumb = with(LocalDensity.current) { 44.dp.toPx() }
        fun jump(y: Float) {
            val f = (y / height).coerceIn(0f, 1f)
            drag = f
            scope.launch { scrollTo((f * (count - 1)).toInt() + offset) }
        }
        val share = drag ?: ((firstVisible() - offset).toFloat() / (count - 1)).coerceIn(0f, 1f)
        val y = ((height - thumb) * share).toInt()
        Box(
            Modifier.align(Alignment.TopEnd).fillMaxHeight().width(24.dp).pointerInput(count) {
                detectVerticalDragGestures(onDragStart = { jump(it.y) }, onDragEnd = { drag = null }, onDragCancel = { drag = null }) { change, _ -> jump(change.position.y) }
            },
        ) {
            Box(Modifier.offset { IntOffset(0, y) }.align(Alignment.TopEnd).padding(end = 3.dp).size(4.dp, 44.dp).clip(CircleShape)
                .background(if (drag != null) accent else Muted.copy(alpha = 0.5f)))
        }
        val text = drag?.let { label((it * (count - 1)).toInt()) }
        if (text != null) Box(
            Modifier.offset { IntOffset(0, y) }.align(Alignment.TopEnd).padding(end = 40.dp).widthIn(min = 56.dp).height(56.dp)
                .clip(RoundedCornerShape(28.dp)).background(accent).padding(horizontal = 14.dp),
            Alignment.Center,
        ) { Text(text, style = MaterialTheme.typography.titleLarge, color = Color.Black, maxLines = 1) }
    }
}

/** The first letter or digit of [s], upper case, for [FastScroller]; "#" when it starts with neither. */
fun initial(s: String) = s.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.let { if (it.isDigit()) "#" else it.toString() } ?: "#"

/**
 * Scrolls to a row in half a second, speeding up and slowing down. animateScrollToItem is over in a few frames.
 * From far away only the start and the end of the way are scrolled: the middle is skipped at full speed, where it doesn't show.
 */
suspend fun LazyListState.glideTo(index: Int) = scroll {
    val list = LazyLayoutScrollScope(this@glideTo, this)
    val distance = list.calculateDistanceTo(index).toFloat()
    val far = distance.sign * layoutInfo.viewportSize.height * 3
    var skip = abs(distance) > abs(far)
    var done = 0f
    animate(0f, 1f, animationSpec = tween(500)) { now, _ ->
        if (now <= done) return@animate
        if (skip && now >= 0.5f) {
            val rowHeight = layoutInfo.visibleItemsInfo.map { it.size }.average()
            list.snapToItem(index - (far * (1 - done) / rowHeight).roundToInt())
            skip = false
        }
        // A share of what is left, not of the whole: the distance to a row not on the screen yet is only an estimate.
        val left = if (skip) far * (1 - done) else list.calculateDistanceTo(index).toFloat()
        scrollBy(left * (now - done) / (1 - done))
        done = now
    }
}

package dev.buyolitsez.b2player

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.foundation.border
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.saveable.rememberSaveable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Now playing, over the tabs. [lyrics]: the cover shows them; kept by the caller, so they are still there on coming back from the queue. */
@UnstableApi
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NowPlayingScreen(ui: Ui, cat: Catalog, lyrics: MutableState<Boolean>) {
    // Null for a moment after the app comes back; the screen stays as it is meanwhile.
    val c = ui.controller
    val t = ui.currentId?.let { cat.byId[it] }
    // Close only when nothing plays, not while the player is still connecting.
    if (t == null) { if (c != null) LaunchedEffect(Unit) { ui.nowOpen = false }; return }
    var pos by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    var sleep by remember { mutableStateOf(false) }
    var lyricsOn by lyrics
    var buffered by remember { mutableLongStateOf(0L) }
    val dur = (t.duration * 1000).toLong().coerceAtLeast(1)
    // A download or a track cached whole is loaded to the end; the player only buffers some way ahead of it.
    val whole = remember(t.id, ui.version) { ui.library.isDownloaded(t) || ui.library.isCached(t) }
    VisibleEffect(c, whole) { while (c != null) { pos = ui.remote.position(c); buffered = if (whole) dur else c.bufferedPosition; delay(500) } }
    val accent = MaterialTheme.colorScheme.primary
    val white = Color.White
    val openMenu = {
        ui.trackMenu = Ui.TrackMenuRequest(t, null) { close ->
            MenuItem("Sleep timer", Icons.Default.Bedtime, close) { sleep = true }
            MenuItem("Equalizer", Icons.Default.Equalizer, close) { ui.open(Screen.EqualizerView) }
        }
    }
    fun seek(to: Long) { pos = to.coerceIn(0, dur); c?.let { ui.remote.seek(it, pos) } }
    // Title, buttons, seek bar and, [gap] below them, "Next".
    @Composable
    fun details(gap: Dp) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t.title, Modifier.copyOnHold(ui, t.title), style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(t.artist, style = MaterialTheme.typography.titleMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Normal), color = Color(0xFFC9C9C9),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.copyOnHold(ui, t.artist) { ui.open(Screen.ArtistView(t.album.artist), Tab.Library) })
            }
            if (ui.currentObsession()?.trackId == t.id)
                SmallIcon(Icons.Default.AutoAwesome, accent, 20.dp, Modifier.offset(x = 10.dp), "Obsessions") { ui.open(Screen.ObsessionsView, Tab.Playlists) }
            // Shifted right so the heart lines up with the cover's edge, not the button's.
            SmallIcon(if (ui.liked(t)) Icons.Default.Favorite else Icons.Outlined.FavoriteBorder, white, 24.dp, Modifier.offset(x = 10.dp), if (ui.liked(t)) "Unlike" else "Like") { ui.toggleLike(t) }
        }
        // The line is always there, so the controls don't jump when a timer is set.
        // While cmus plays or was paused from here, a tap plays on here and stops it there.
        val elsewhere = ui.remote.active.takeIf { it != "phone" }?.replaceFirstChar(Char::uppercase)
        val label = ui.remote.note ?: elsewhere?.let { "${if (ui.remote.pausedOn != null) "Paused" else "Playing"} on $it · Play here" } ?: sleepLabel(ui)
        Text(label ?: "", Modifier.then(when {
                ui.remote.note != null -> Modifier
                elsewhere != null -> Modifier.clickable { ui.remote.playOn("phone") }
                label != null -> Modifier.clickable { sleep = true }
                else -> Modifier
            }).padding(vertical = 5.dp),
            style = MaterialTheme.typography.bodySmall, color = accent)
        Slider(
            value = dragging ?: (pos.toFloat() / dur).coerceIn(0f, 1f),
            onValueChange = { dragging = it },
            // Keeps the thumb where it was let go instead of the old position until the next poll.
            onValueChangeFinished = { dragging?.let { seek((it * dur).toLong()) }; dragging = null },
            // The line runs from edge to edge of the cover; Slider itself ends it half a thumb short of its sides.
            modifier = Modifier.height(20.dp).layout { m, c ->
                val half = 6.dp.roundToPx()
                val p = m.measure(c.copy(minWidth = c.maxWidth + 2 * half, maxWidth = c.maxWidth + 2 * half))
                layout(c.maxWidth, p.height) { p.place(-half, 0) }
            },
            // Slider lays the thumb out at least 16dp tall and puts a smaller one at the top, above the line.
            thumb = { Box(Modifier.height(16.dp), contentAlignment = Alignment.Center) { Box(Modifier.size(12.dp).background(white, CircleShape)) } },
            track = { st ->
                Box(contentAlignment = Alignment.CenterStart) {
                    SliderDefaults.Track(
                        st, Modifier.height(4.dp), thumbTrackGapSize = 0.dp, drawStopIndicator = null,
                        colors = SliderDefaults.colors(activeTrackColor = white, inactiveTrackColor = white.copy(alpha = 0.22f)),
                    )
                    // How much is loaded, grey over the rest of the track.
                    Box(Modifier.fillMaxWidth((buffered.toFloat() / dur).coerceIn(0f, 1f)).height(4.dp).clip(CircleShape).background(white.copy(alpha = 0.35f)))
                }
            },
        )
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            val at = (dragging?.let { it * dur } ?: pos.toFloat()) / 1000.0
            // Equal sides and even digits, so the buttons in the middle stay put while the times change.
            val time = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
            Text(formatTime(at), Modifier.weight(1f), style = time, color = Color(0xFFC9C9C9))
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Small steps for long tracks and concerts.
                SmallIcon(Icons.Default.Replay10, Color(0xFFC9C9C9), 22.dp, Modifier.size(36.dp), "Back 10 seconds") { c?.let { seek(ui.remote.position(it) - 10_000) } }
                // Lite streaming for a slow network; lit when on.
                val lite = ui.prefs.liteStreaming.value
                Box(Modifier.height(36.dp).clip(CircleShape).clickable { ui.toggleLite() }.padding(horizontal = 8.dp), Alignment.Center) {
                    Text("LITE", Modifier.clip(RoundedCornerShape(10.dp)).background(if (lite) accent.copy(alpha = 0.22f) else white.copy(alpha = 0.08f))
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelSmall, color = if (lite) accent else Color(0xFF9A9A9A))
                }
                SmallIcon(Icons.Default.Forward30, Color(0xFFC9C9C9), 22.dp, Modifier.size(36.dp), "Forward 30 seconds") { c?.let { seek(ui.remote.position(it) + 30_000) } }
            }
            // Tap switches between the time left and the track length.
            val length = ui.prefs.showLength
            Text(if (length.value) formatTime(t.duration) else "-" + formatTime((t.duration - at).coerceAtLeast(0.0)),
                Modifier.weight(1f).clickable { length.set(!length.value) }.padding(vertical = 9.dp), style = time, color = Color(0xFFC9C9C9), textAlign = TextAlign.End)
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            SmallIcon(Icons.Default.Shuffle, if (ui.shuffle) accent else Color(0xFFC9C9C9), 24.dp, description = "Shuffle") { ui.toggleShuffle() }
            SmallIcon(Icons.Default.SkipPrevious, white, 40.dp, description = "Previous") { c?.seekToPrevious() }
            Box(Modifier.size(76.dp).clip(CircleShape).background(white).clickable { c?.let { ui.remote.togglePlay(it) } }, Alignment.Center) {
                Icon(if (ui.remote.soundOn) Icons.Default.Pause else Icons.Default.PlayArrow, if (ui.remote.soundOn) "Pause" else "Play", Modifier.size(38.dp), tint = Color.Black)
            }
            SmallIcon(Icons.Default.SkipNext, white, 40.dp, description = "Next track") { c?.seekToNextMediaItem() }
            SmallIcon(
                if (ui.repeat == Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                if (ui.repeat != Player.REPEAT_MODE_OFF) accent else Color(0xFFC9C9C9), 24.dp, description = "Repeat",
            ) {
                c?.repeatMode = when (ui.repeat) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
            }
        }
        Spacer(Modifier.height(gap))
        // Where it plays, and one pill that opens the queue and shows what plays next.
        val next = ui.nextId?.let { cat.byId[it] }
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            DevicePicker(ui, white.copy(alpha = 0.10f))
            Row(
                Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(20.dp)).background(white.copy(alpha = 0.10f))
                    .clickable { ui.queueOpen = true }.padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.AutoMirrored.Filled.QueueMusic, null, Modifier.size(18.dp), tint = Color(0xFFE6E6E6))
                if (next != null) {
                    Text("Next", Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall, color = Muted)
                    Text("${next.title} · ${next.artist}", Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFE6E6E6), maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else Text(
                    // Nothing after this track: say so, or what is adding more.
                    if (ui.assistant.radioBusy) "Picking the next tracks…" else ui.assistant.radio?.on ?: "End of queue",
                    Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.bodySmall, color = Muted,
                )
                Icon(Icons.Default.KeyboardArrowUp, null, Modifier.size(18.dp), tint = Color(0xFFE6E6E6))
            }
        }
    }
    // The cover; a tap turns it into the lyrics and back, a swipe skips.
    @Composable
    fun art(modifier: Modifier) {
        val toggle = { lyricsOn = !lyricsOn }
        val drag = remember { Animatable(0f) }
        Box(modifier.skipOnSwipe(c, drag).slidWith(drag).shadow(24.dp, RoundedCornerShape(10.dp)).clip(RoundedCornerShape(10.dp)).clickable(remember { MutableInteractionSource() }, null, onClick = toggle)) {
            Crossfade(lyricsOn, label = "cover") { on ->
                if (on) LyricsPanel(ui, t, Modifier.fillMaxSize().background(Gray1), toggle)
                else Cover(ui, t.album.cover, null, Modifier.fillMaxSize(), RoundedCornerShape(10.dp))
            }
        }
    }
    val tint = if (ui.prefs.coverTint.value) ui.colors.background else Color.Transparent
    // Pulled down it follows the finger and closes; a flick up opens the queue.
    val pull = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val far = with(LocalDensity.current) { 120.dp.toPx() }
    // Opened again while still sliding away: back to its place.
    LaunchedEffect(ui.nowOpen) { if (ui.nowOpen) pull.animateTo(0f) }
    BoxWithConstraints(Modifier.fillMaxSize().graphicsLayer { translationY = pull.value }.draggable(
        rememberDraggableState { d -> scope.launch { pull.snapTo((pull.value + d).coerceAtLeast(0f)) } }, Orientation.Vertical,
        onDragStopped = { v ->
            if (pull.value > far || pull.value > 0 && v > 10 * far) ui.nowOpen = false
            else { if (pull.value == 0f && v < -5 * far) ui.queueOpen = true; pull.animateTo(0f) }
        },
    ).background(Color(0xFF050505))) {
        val h = with(LocalDensity.current) { maxHeight.toPx() }
        val landscape = maxWidth > maxHeight
        // Landscape: the cover takes the height under the top row.
        val coverSize = maxHeight - 96.dp
        Box(Modifier.fillMaxSize().background(fade(tint, h * 1.15f)))
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            // Close, the album it plays from, search, the track menu.
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                SmallIcon(Icons.Default.KeyboardArrowDown, white, 30.dp, description = "Close") { ui.nowOpen = false }
                Column(Modifier.weight(1f).copyOnHold(ui, t.album.title) { ui.open(Screen.AlbumView(t.album), Tab.Library) }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("FROM THE ALBUM", style = MaterialTheme.typography.labelSmall, color = Color(0xFFC9C9C9))
                    Text(t.album.title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                SmallIcon(Icons.Default.Search, white, 22.dp, description = "Search library") { ui.searchLibrary() }
                SmallIcon(Icons.Default.MoreVert, white, 22.dp, description = "Track menu") { openMenu() }
            }
            if (landscape) {
                // Landscape: cover on the left, everything else scrolls on the right.
                Row(Modifier.padding(horizontal = 24.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    art(Modifier.size(coverSize))
                    Column(Modifier.weight(1f).padding(start = 24.dp).verticalScroll(rememberScrollState())) { details(12.dp) }
                }
            } else {
                Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
                    Spacer(Modifier.height(24.dp))
                    // The free space goes under the cover, so the buttons stay put when a title takes two lines,
                    // and a low window makes the cover smaller.
                    Box(Modifier.weight(1f).fillMaxWidth().padding(bottom = 20.dp), Alignment.TopCenter) { art(Modifier.aspectRatio(1f)) }
                    details(52.dp)
                }
            }
        }
    }
    if (sleep) SleepTimerDialog(ui) { sleep = false }
}

/**
 * Where it plays, as in Spotify Connect: this phone, or cmus on the Mac or Arch. Lit while a computer plays;
 * a tap lists the devices, and the chosen one plays on from here while the one before stops once it does.
 */
@Composable
private fun DevicePicker(ui: Ui, background: Color) {
    var open by remember { mutableStateOf(false) }
    val current = ui.remote.active
    val accent = MaterialTheme.colorScheme.primary
    Box(Modifier.padding(end = 8.dp)) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(background).clickable { open = true }, Alignment.Center) {
            Icon(if (current == "phone") Icons.Default.Devices else Icons.Default.Computer, "Devices", Modifier.size(20.dp),
                tint = if (current == "phone") Color(0xFFE6E6E6) else accent)
        }
        DropdownMenu(open, { open = false }, containerColor = Gray2) {
            Text("Play on", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium, color = Muted)
            for ((id, name) in listOf("phone" to "This phone", "mac" to "Mac", "arch" to "Arch")) {
                val on = id == current
                DropdownMenuItem(
                    { Text(name, color = if (on) accent else Color.Unspecified) },
                    { open = false; ui.controller?.let { ui.remote.playOn(id) } },
                    leadingIcon = { Icon(if (id == "phone") Icons.Default.PhoneAndroid else Icons.Default.Computer, null, tint = if (on) accent else Color(0xFFC9C9C9)) },
                    trailingIcon = if (on) ({ Icon(Icons.Default.Check, null, tint = accent) }) else null,
                )
            }
        }
    }
}

/**
 * A swipe to the left skips to the next track, to the right to the previous one: what [slidWith] the same [drag]
 * follows the finger, leaves on that side and comes back from the other with the new track.
 */
@Composable
private fun Modifier.skipOnSwipe(c: Player?, drag: Animatable<Float, AnimationVector1D>): Modifier {
    val scope = rememberCoroutineScope()
    val far = with(LocalDensity.current) { 48.dp.toPx() }
    val out = with(LocalDensity.current) { SKIP_SLIDE.toPx() }
    return draggable(rememberDraggableState { d -> scope.launch { drag.snapTo(drag.value + d) } }, Orientation.Horizontal, onDragStopped = {
        val next = drag.value < 0
        if (c != null && abs(drag.value) > far && if (next) c.hasNextMediaItem() else c.hasPreviousMediaItem()) {
            val side = if (next) -out else out
            drag.animateTo(side, tween(120))
            if (next) c.seekToNextMediaItem() else c.seekToPreviousMediaItem()
            drag.snapTo(-side)
        }
        drag.animateTo(0f)
    })
}

private fun Modifier.slidWith(drag: Animatable<Float, AnimationVector1D>) = graphicsLayer {
    translationX = drag.value
    alpha = 1 - (abs(drag.value) / SKIP_SLIDE.toPx()).coerceAtMost(1f)
}

private val SKIP_SLIDE = 320.dp

/** Rounded mini player above the tabs: a tap opens Now playing, a swipe skips. */
@UnstableApi
@Composable
fun MiniPlayer(ui: Ui, cat: Catalog?) {
    val t = ui.currentId?.let { cat?.byId?.get(it) } ?: return
    val c = ui.controller
    val drag = remember { Animatable(0f) }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp).height(56.dp)
            .shadow(16.dp, RoundedCornerShape(28.dp)).clip(RoundedCornerShape(28.dp)).background(ui.colors.background)
            .skipOnSwipe(c, drag)
            .clickable { ui.nowOpen = true }.padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(ui, t.album.cover, 40.dp, Modifier.slidWith(drag), CircleShape)
        Column(Modifier.weight(1f).slidWith(drag).padding(horizontal = 10.dp)) {
            Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            val remote = ui.remote.active.takeIf { it != "phone" }?.let { "${if (ui.remote.pausedOn != null) "Paused" else "Playing"} on ${it.replaceFirstChar(Char::uppercase)}" }
            if (ui.remote.note != null || remote != null) Text(ui.remote.note ?: remote!!, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            else Text(t.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = Color(0xFFC9C9C9))
        }
        SmallIcon(if (ui.liked(t)) Icons.Default.Favorite else Icons.Outlined.FavoriteBorder,
            if (ui.liked(t)) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface, 22.dp, description = if (ui.liked(t)) "Unlike" else "Like") { ui.toggleLike(t) }
        Box(Modifier.size(44.dp).clip(CircleShape).clickable { c?.let { ui.remote.togglePlay(it) } }, Alignment.Center) {
            if (c != null) MiniProgress(ui, c, t)
            Icon(if (ui.remote.soundOn) Icons.Default.Pause else Icons.Default.PlayArrow, if (ui.remote.soundOn) "Pause" else "Play", Modifier.size(20.dp))
        }
    }
}

// Ring around the play button; polls on its own so the rest doesn't recompose.
@Composable
private fun MiniProgress(ui: Ui, c: Player, t: Track) {
    var pos by remember { mutableLongStateOf(0L) }
    VisibleEffect(c) { while (true) { pos = ui.remote.position(c); delay(250) } }
    val dur = (t.duration * 1000).toLong().coerceAtLeast(1)
    CircularProgressIndicator(
        { (pos.toFloat() / dur).coerceIn(0f, 1f) }, Modifier.size(38.dp), color = Color.White, strokeWidth = 2.5.dp,
        trackColor = Color.White.copy(alpha = 0.18f), gapSize = 0.dp,
    )
}

// ---------------- queue ----------------

/** The queue, over Now playing: what played, the current track, and what comes next. */
@UnstableApi
@Composable
fun QueueScreen(ui: Ui, cat: Catalog) {
    val ids = ui.queueIds
    val tracks = ids.map { cat.byId[it] }
    val order = ids.indices.toList()
    val keys = stableKeys(ids)
    val indexOf = remember(keys) { keys.withIndex().associate { (i, k) -> k to i } }
    val listState = rememberLazyListState()
    val dragging = rememberQueueDrag(listState, ids) { from, to -> if (ui.queueIds == ids) ui.moveInQueue(from, to) }
    val haptic = LocalHapticFeedback.current
    val at = ui.currentIndex.coerceAtLeast(0)
    val left = order.drop(at).sumOf { tracks.getOrNull(it)?.duration ?: 0.0 }
    val scope = rememberCoroutineScope()
    var showRecent by remember { mutableStateOf(false) }
    var searchTaps by remember { mutableIntStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    var q by rememberSaveable { mutableStateOf("") }
    val fq = remember(q) { Query(q) }
    // One flat list in play order: rows of one height and nothing between them, so a dragged row moves evenly,
    // the playing one too. Played rows are dimmed, the playing one is highlighted.
    val rows = if (fq.isEmpty()) order else order.filterBy(fq) { tracks.getOrNull(it)?.searchKey.orEmpty() }
    // Start at the current track, with what already played above it.
    LaunchedEffect(Unit) { if (at > 0) listState.scrollToItem(at) }
    // Recently played is at the top of the list, above what played.
    LaunchedEffect(showRecent) { if (showRecent) { ui.loadRecent(); listState.animateScrollToItem(0) } }
    val drag = fq.isEmpty()
    val row = @Composable { i: Int, t: Track ->
        Box(Modifier.background(if (i == at) Color.White.copy(alpha = 0.08f) else Color.Transparent).alpha(if (i < at) 0.5f else 1f)) {
            // Letting go of a row that was picked up but not moved is not a tap.
            TrackRow(ui, t, showCover = true, onClick = { if (dragging.from < 0) ui.controller?.run { seekTo(i, 0); resume() } }, queueIndex = i,
                dragHandle = if (drag) ({ DragHandle(Modifier.dragQueueRow(dragging, i, keys[i])) }) else null,
                dragModifier = if (drag) Modifier.longPressDragQueueRow(dragging, i, keys[i]) { haptic.performHapticFeedback(HapticFeedbackType.LongPress) } else Modifier)
        }
    }
    // Scrolled to the end with the radio on: it adds the next tracks unless plenty are still to play.
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress && !listState.canScrollForward }.collect { if (it) ui.assistant.moreRadio(RADIO_SCROLL_AHEAD) }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val h = with(LocalDensity.current) { maxHeight.toPx() }
        Box(Modifier.fillMaxSize().background(fade(if (ui.prefs.coverTint.value) ui.colors.background else Color.Transparent, h, 0.75f)))
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                SmallIcon(Icons.Default.KeyboardArrowDown, Color.White, 30.dp, description = "Close the queue") { ui.queueOpen = false }
                Spacer(Modifier.weight(1f))
                SmallIcon(Icons.Default.History, if (showRecent) MaterialTheme.colorScheme.primary else Color.White, 22.dp, description = "Recently played") { showRecent = !showRecent }
                SmallIcon(Icons.Default.Search, Color.White, 22.dp, description = "Search in the queue") { searchTaps++ }
                Box {
                    SmallIcon(Icons.Default.MoreVert, Color.White, 22.dp, description = "Queue menu") { menu = true }
                    DropdownMenu(menu, { menu = false }, containerColor = Gray2) {
                        // Shuffle, as in Now Playing; turning it off puts the queue back in the order it was added in.
                        DropdownMenuItem({ Text(if (ui.shuffle) "Unshuffle" else "Shuffle") },
                            { menu = false; ui.toggleShuffle() }, leadingIcon = { Icon(Icons.Default.Shuffle, null) })
                        DropdownMenuItem({ Text("Save as playlist") }, { menu = false; ui.saveQueueAsPlaylist() }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null) })
                        DropdownMenuItem({ Text("Clear") }, { menu = false; ui.clearQueue() }, leadingIcon = { Icon(Icons.Default.ClearAll, null) })
                    }
                }
            }
            Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.Bottom) {
                Text("Queue", Modifier.weight(1f), style = MaterialTheme.typography.headlineLarge)
                if (ids.isNotEmpty()) QueueLeft(ui, at, ids.size, left)
            }
            Row(Modifier.padding(horizontal = 20.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LikeFilter.entries.forEach { f -> Pill(f.title, active = f == ui.queueFilter) { ui.setQueueFilter(f) } }
            }
            FilterField(searchTaps, { searchTaps = it }, q) { q = it }
            Box(Modifier.weight(1f)) {
                // The end stays clear of the "Now playing" pill.
                LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 40.dp)) {
                    if (showRecent) recentItems(ui, cat) { showRecent = false }
                    if (ids.isEmpty()) item { Text("The queue is empty. Play an album or a track.", Modifier.padding(20.dp), color = Muted) }
                    items(rows.size, key = { keys[rows[dragging.rowAt(it)]] }) { place ->
                        val i = rows[dragging.rowAt(place)]
                        val t = tracks[i] ?: return@items
                        Box(if (i == dragging.from) Modifier.alpha(0f) else Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null)) { row(i, t) }
                    }
                    if (ids.isNotEmpty() && fq.isEmpty()) item(key = "radio") { QueueContinue(ui) }
                }
                tracks.getOrNull(dragging.from)?.let { t ->
                    Box(Modifier.offset { IntOffset(0, dragging.top.roundToInt()) }.shadow(8.dp).background(Gray2)) { row(dragging.from, t) }
                }
                // Scrolled away from the playing track: the way back to it. Hidden while a row is dragged, or it would cover that row.
                val below by remember(keys, at) { derivedStateOf {
                    val shown = listState.layoutInfo.visibleItemsInfo.mapNotNull { indexOf[it.key] }
                    if (shown.isEmpty() || at in shown) null else at > shown.last()
                } }
                if (drag && dragging.from < 0) below?.let { down ->
                    Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp).shadow(8.dp, CircleShape).border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape)) {
                        Pill("Now playing", if (down) Icons.Default.ArrowDownward else Icons.Default.ArrowUpward) {
                            scope.launch { listState.scrollToItem(at + if (showRecent) ui.recentShown.size.coerceAtLeast(1) else 0) }
                        }
                    }
                }
            }
        }
    }
}

/** "3 of 10 · 41:07 left": [left] seconds from the start of the current track, going down as it plays. On its own, so only this line is redrawn every second. */
@UnstableApi
@Composable
private fun QueueLeft(ui: Ui, at: Int, count: Int, left: Double) {
    var pos by remember { mutableLongStateOf(0L) }
    VisibleEffect(ui.controller, at) { while (true) { pos = ui.controller?.let { ui.remote.position(it) } ?: 0; delay(1000) } }
    Text("${at + 1} of $count · ${formatTime((left - pos / 1000.0).coerceAtLeast(0.0))} left", Modifier.padding(bottom = 6.dp),
        style = MaterialTheme.typography.bodySmall, color = Color(0xFFC9C9C9))
}

/** Below the last track of the queue: what can continue it, then what is doing so and a button to stop it. */
@UnstableApi
@Composable
private fun QueueContinue(ui: Ui) {
    val a = ui.assistant
    val on = a.radio
    Column(Modifier.padding(20.dp, 16.dp, 20.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (on == null) {
            ContinueRow(Radio.Assistant.start, onClick = { a.startRadio(Radio.Assistant) }) { Icon(Icons.Default.AutoAwesome, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary) }
            if (ui.library.soundFile.exists()) ContinueRow(Radio.Similar.start, onClick = { a.startRadio(Radio.Similar) }) {
                Icon(Icons.Default.GraphicEq, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            }
        } else ContinueRow(if (a.radioBusy) "Picking the next tracks…" else on.on, onStop = { a.stopRadio() }) {
            if (a.radioBusy) CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
            else Icon(if (on == Radio.Similar) Icons.Default.GraphicEq else Icons.Default.AutoAwesome, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun ContinueRow(text: String, onClick: (() -> Unit)? = null, onStop: (() -> Unit)? = null, icon: @Composable () -> Unit) {
    val shape = RoundedCornerShape(26.dp)
    Row(
        Modifier.fillMaxWidth().height(52.dp).clip(shape)
            .background(Color.White.copy(alpha = if (onStop != null) 0.06f else 0.1f))
            .border(1.dp, Color.White.copy(alpha = 0.22f), shape)
            .clickable(onClick != null) { onClick?.invoke() }.padding(start = 18.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon()
        Text(text, Modifier.weight(1f).padding(start = 12.dp), style = MaterialTheme.typography.labelLarge,
            color = if (onStop != null) Color(0xFFC9C9C9) else Color.White)
        if (onStop != null) SmallIcon(Icons.Default.Close, Color(0xFFC9C9C9), 20.dp, onClick = onStop)
    }
}

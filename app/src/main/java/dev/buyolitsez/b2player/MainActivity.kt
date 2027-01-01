package dev.buyolitsez.b2player

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.content.IntentCompat
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.layout.onSizeChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.compose.ui.graphics.Color as UiColor
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.work.WorkManager
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@UnstableApi
class MainActivity : ComponentActivity() {
    private lateinit var ui: Ui
    private val importM3u = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) ui.importM3u(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        val app = application as App
        ui = Ui(this, app, lifecycleScope)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        if (!app.b2.settings.complete) { ui.open(Screen.Settings); ui.open(Screen.Accounts) }
        else if (!hasStorageAccess(this) && !app.prefs.askedStorage.value) {
            app.prefs.askedStorage.set(true)
            ui.toast("Allow access to all files: downloads go to ${app.prefs.downloadDir.value} and stay when the app is removed")
            startActivity(storageAccessIntent(this))
        } else if (!ignoresBatteryOptimizations(this) && !app.prefs.askedBattery.value) {
            app.prefs.askedBattery.set(true)
            startActivity(batteryExemptionIntent(this))
        }
        ui.refreshCatalog()
        // Likes, ratings and playlists made in cmus show up on return to the app and, while it is on screen, when a computer
        // says it changed them, or every minute when not connected to them.
        // Renames on the computer come first, and a library changed by them is loaded again, as is one that failed for the network
        // and one the computer published since (albums added there).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val news = Channel<Unit>(Channel.CONFLATED)
                launch { app.signals.all.collect { s -> if (Signals.SYNCED.any(s::news)) news.trySend(Unit) } }
                while (true) {
                    var playlists = false
                    var failed = false
                    fun sync(block: () -> Boolean) = runCatching(block).onFailure { failed = true }.getOrDefault(false)
                    val stale = withContext(Dispatchers.IO) {
                        val renamed = sync { app.applyRenames() }
                        val unknown = sync { app.syncLikes() }
                        sync { app.syncRatings(); false }
                        playlists = sync { app.playlists.sync(app.b2) }
                        playlists = sync { app.obsessions.sync(app.b2) } || playlists
                        renamed || unknown || sync { app.catalogChanged() }
                    }
                    if (playlists) ui.version++
                    if ((stale || ui.offline) && ui.status != Ui.UPDATING) ui.refreshCatalog()
                    do { val told = withTimeoutOrNull(60_000) { news.receive() } != null } while (!told && !failed && app.signals.connected)
                    delay(1000)  // a deletion on the computer changes several files
                    news.tryReceive()
                }
            }
        }
        // Plays counted in cmus, when it says so; not connected, they come with the plays here and the library.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.signals.all.filter { it.news(History.KEY) }.conflate().collect {
                    withContext(Dispatchers.IO) { runCatching { app.applyRenames(); app.history.sync(app.b2) } }
                    ui.version++
                }
            }
        }
        // A sync that failed for lack of network runs again when the network is back or the app is opened again,
        // and so does a request to the computer that couldn't reach it (Tailscale coming up is a new network).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ui.addAlbums.retryUnreachable()
                val cm = getSystemService(ConnectivityManager::class.java)
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        lifecycleScope.launch {
                            if (ui.offline && ui.status != Ui.UPDATING) ui.refreshCatalog()
                            ui.addAlbums.retryUnreachable()
                        }
                    }
                }
                cm.registerDefaultNetworkCallback(callback)
                try { awaitCancellation() } finally { cm.unregisterNetworkCallback(callback) }
            }
        }
        // What cmus plays, on return to the app, when a computer says it changed, and else as often as Remote.nextCheck says.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var last = 0L
                val news = Channel<Unit>(Channel.CONFLATED)
                launch { app.signals.all.collect { if (it.news(Handoffs.KEY)) news.trySend(Unit) } }
                while (true) {
                    if (last == 0L || withTimeoutOrNull(1000) { news.receive() } != null || System.currentTimeMillis() >= ui.remote.nextCheck(last)) {
                        last = System.currentTimeMillis()
                        runCatching { withContext(Dispatchers.IO) { app.handoffs.check(app.b2) } }
                            .onSuccess { h -> h?.let(ui.remote::takeOver) }
                            .onFailure { e ->
                                if (e is CancellationException) throw e  // the app left the screen
                                if (!isNetworkError(e)) AppLog.w("handoff", "Now playing fetch failed", e)
                                last = 0  // looks again
                                delay(1000)
                            }
                    }
                }
            }
        }
        if (intent.getBooleanExtra(OPEN_NOW_PLAYING, false)) ui.nowOpen = true
        if (intent.getBooleanExtra(Updates.INSTALL, false)) app.updates.install()
        if (savedInstanceState == null) { openTorrent(intent); if (intent.getBooleanExtra(OPEN_ADD_ALBUMS, false)) openAddAlbums() }
        // An update downloaded in the background offers to install while the app is open; the notification offers it too.
        lifecycleScope.launch {
            snapshotFlow { app.updates.ready }.collectLatest {
                if (it == null) return@collectLatest
                ui.snackbar.currentSnackbarData?.dismiss()
                val text = "B2 Player ${app.updates.newer.firstOrNull()?.version.orEmpty()} is ready"
                if (ui.snackbar.showSnackbar(text, "Install", duration = SnackbarDuration.Indefinite) == SnackbarResult.ActionPerformed) app.updates.install()
            }
        }
        // Download progress and finished downloads refresh the "downloaded" marks in lists,
        // at most every 2 s: each refresh recomputes the open list.
        lifecycleScope.launch {
            WorkManager.getInstance(this@MainActivity).getWorkInfosByTagFlow(DownloadWorker.TAG)
                .map { list -> list.map { it.state to it.progress.getInt("done", 0) } }
                .distinctUntilChanged().drop(1).conflate().collect { ui.version++; delay(2000) }
        }
        setContent {
            val accent by animateColorAsState(ui.colors.accent, label = "accent")
            PlayerTheme(accent) { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Root(ui) { importM3u.launch(arrayOf("audio/x-mpegurl", "audio/mpegurl", "application/vnd.apple.mpegurl", "*/*")) } } }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(OPEN_NOW_PLAYING, false)) ui.nowOpen = true
        if (intent.getBooleanExtra(Updates.INSTALL, false)) (application as App).updates.install()
        if (intent.getBooleanExtra(OPEN_ADD_ALBUMS, false)) openAddAlbums()
        openTorrent(intent)
    }

    /** A .torrent opened or shared to the app goes to the computer, on the Add albums screen. */
    private fun openTorrent(intent: Intent) {
        val uri = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        } ?: return
        ui.addAlbums.openTorrent(uri)
        openAddAlbums()
    }

    private fun openAddAlbums() {
        if (ui.stack(Tab.Search).lastOrNull() !is Screen.AddAlbumsView) ui.open(Screen.AddAlbumsView(), Tab.Search)
        else { ui.nowOpen = false; ui.tab = Tab.Search }
    }

    companion object {
        const val OPEN_NOW_PLAYING = "openNowPlaying"
        const val OPEN_ADD_ALBUMS = "openAddAlbums"
    }

    override fun onResume() {
        super.onResume()
        // Back from the all-files access screen or the battery dialog.
        ui.moveDownloads()
        ui.backgroundDownloads = ignoresBatteryOptimizations(this)
    }

    /** The controller of this visit to the app, still connecting or in use. */
    private var connection: ListenableFuture<MediaController>? = null

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        connection = future
        future.addListener({
            if (future.isCancelled) return@addListener
            val c = future.get()
            c.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) = ui.sync(player, events)
                // Otherwise a track that can't load, e.g. streamed without a network, just stays paused.
                override fun onPlayerError(error: PlaybackException) {
                    val offline = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                    ui.toast(if (offline) "Can't play: no network, and the track isn't downloaded" else "Can't play: ${error.errorCodeName}")
                }
            })
            ui.sync(c)
            ui.controller = c
        }, MoreExecutors.directExecutor())
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // The UI is hidden (or memory is short): the thumbnails are cheap to decode again from disk.
        if (level >= TRIM_MEMORY_UI_HIDDEN) ui.covers.trim()
    }

    override fun onStop() {
        // Also one that hasn't connected yet, as when the phone is unlocked: left alone, it would go on calling [Ui.sync] beside
        // the next one, with a queue behind it, and that queue was sent to the computer as if picked here.
        connection?.let(MediaController::releaseFuture); connection = null
        ui.controller = null
        (application as App).uploadLogs()
        super.onStop()
    }
}

private val tabIcons: Map<Tab, ImageVector> = mapOf(
    Tab.Library to Icons.Outlined.LibraryMusic, Tab.Playlists to Icons.AutoMirrored.Outlined.QueueMusic, Tab.Search to Icons.Outlined.Search,
)

@UnstableApi
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun Root(ui: Ui, importM3u: () -> Unit) {
    val cat by ui.app.catalog.collectAsState()
    LaunchedEffect(ui.remote.handoff, ui.controller) { ui.remote.follow() }
    val stack = ui.stack()
    val screen = stack.last()
    val saved = rememberSaveableStateHolder()
    // Back first closes the keyboard, then goes back.
    val imeVisible = WindowInsets.isImeVisible
    val focusManager = LocalFocusManager.current
    // On the start tab's root the app goes to the background instead of closing, so the open screens and the assistant chat stay.
    val activity = LocalActivity.current
    BackHandler {
        if (imeVisible) focusManager.clearFocus() else if (!ui.back()) activity?.moveTaskToBack(true)
    }
    // Leaving a screen closes the keyboard, which would otherwise stay over the next screen (its search field closes in Ui).
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(screen, ui.tab, ui.section, ui.nowOpen) { focusManager.clearFocus(); keyboard?.hide() }
    // Scrolling a list closes the keyboard too, so the results under it can be seen; the typed text stays.
    val ime by rememberUpdatedState(imeVisible)
    val hideKeyboardOnScroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (ime && source == NestedScrollSource.UserInput) { focusManager.clearFocus(); keyboard?.hide() }
                return Offset.Zero
            }
        }
    }

    val coverKey = ui.currentId?.let { cat?.byId?.get(it) }?.album?.cover
    LaunchedEffect(coverKey, ui.prefs.coverTint.value) {
        ui.colors = (if (ui.prefs.coverTint.value) coverKey?.let { k -> ui.covers.load(k)?.let { withContext(Dispatchers.Default) { coverColors(it) } } } else null) ?: DefaultColors
    }
    // The next track's cover is decoded ahead, so a skip shows it at once.
    val nextCover = ui.nextId?.let { cat?.byId?.get(it) }?.album?.cover
    LaunchedEffect(nextCover) { nextCover?.let { ui.covers.load(it); ui.covers.load(it, small = true) } }
    // The album and Liked screens get their color at the top, fading out under the list.
    val headerTint by produceState<UiColor?>(null, screen) {
        value = when (screen) {
            is Screen.AlbumView -> screen.album.cover?.let { k -> ui.covers.load(k)?.let { withContext(Dispatchers.Default) { coverColors(it).background } } }
            Screen.LikedView -> LikedTint
            Screen.ObsessionsView -> ui.currentObsession()?.let { cat?.byId?.get(it.trackId) }?.album?.cover
                ?.let { k -> ui.covers.load(k)?.let { withContext(Dispatchers.Default) { coverColors(it).background } } }
            else -> null
        }
    }
    val haze = rememberHazeState()
    val tintHeight = with(LocalDensity.current) { 700.dp.toPx() }
    val barFade = with(LocalDensity.current) { 20.dp.toPx() }
    // Screens that have a search field above their list.
    val hasFilter = when (screen) {
        is Screen.ArtistView, is Screen.GenreView, is Screen.FolderView, is Screen.PlaylistView, is Screen.DiscoverView, Screen.LikedView,
        Screen.Downloads -> true
        else -> false
    }
    // Screens without a list to search in, where the search button opens the Search tab.
    val searchesLibrary = screen == Screen.Root && ui.tab != Tab.Search || screen is Screen.AlbumView || screen == Screen.HistoryView || screen == Screen.ObsessionsView || screen is Screen.SessionView ||
        screen is Screen.SimilarView || screen is Screen.SimilarAlbumsView || screen is Screen.SimilarArtistsView
    // Screens that follow the library's like filter; Discover picks from everything.
    val likeFiltered = screen == Screen.Root && !(ui.tab == Tab.Library && ui.section == LibrarySection.Discover) ||
        screen is Screen.AlbumView || screen is Screen.ArtistView || screen is Screen.GenreView || screen is Screen.FolderView || screen is Screen.PlaylistView

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        headerTint?.let { Box(Modifier.fillMaxSize().background(fade(it, tintHeight))) }
        Scaffold(
            containerColor = UiColor.Transparent,
            topBar = {
                val root = screen == Screen.Root
                if (ui.selection.isNotEmpty()) SelectionBar(ui, screen)
                else TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = UiColor.Transparent, scrolledContainerColor = UiColor.Transparent),
                    title = {
                        val title = when (screen) {
                            // These screens show their name in a large header of their own.
                            is Screen.AlbumView, is Screen.ArtistView, is Screen.GenreView, is Screen.FolderView, is Screen.PlaylistView, is Screen.DiscoverView,
                            is Screen.SimilarAlbumsView, is Screen.SimilarArtistsView, is Screen.SessionView, Screen.LikedView, Screen.Settings, Screen.Accounts, is Screen.AddAlbumsView -> ""
                            Screen.HistoryView -> "History and stats"
                            Screen.ObsessionsView -> "Obsessions"
                            is Screen.SimilarView -> "Similar tracks"
                            Screen.Downloads -> "Downloads"
                            Screen.EqualizerView -> "Equalizer"
                            Screen.Assistant -> "Assistant"
                            Screen.Root -> ui.tab.title
                        }
                        // The bar starts its title 4 dp left of where the lists start.
                        Text(title, Modifier.padding(start = if (root) 4.dp else 0.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = if (root) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.titleLarge)
                    },
                    navigationIcon = { if (stack.size > 1) IconButton({ ui.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) } },
                    actions = {
                        if (hasFilter) IconButton({ ui.searchTaps++ }) { Icon(Icons.Default.Search, "Search in this list") }
                        else if (searchesLibrary) IconButton({ ui.searchLibrary() }) { Icon(Icons.Default.Search, "Search library") }
                        // Tap: liked tracks only or everything; long press: tracks that aren't liked.
                        if (likeFiltered) {
                            val f = ui.libraryFilter
                            Box(
                                Modifier.size(48.dp).clip(CircleShape).combinedClickable(
                                    onLongClick = { ui.setLibraryFilter(LikeFilter.NotLiked) },
                                    onClick = { ui.setLibraryFilter(if (f == LikeFilter.All) LikeFilter.Liked else LikeFilter.All) },
                                ),
                                Alignment.Center,
                            ) {
                                when (f) {
                                    LikeFilter.All -> Icon(Icons.Default.FavoriteBorder, "Show liked tracks only")
                                    LikeFilter.Liked -> Icon(Icons.Default.Favorite, "Show all tracks", tint = MaterialTheme.colorScheme.primary)
                                    LikeFilter.NotLiked -> Icon(Icons.Default.HeartBroken, "Show all tracks", tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                        if (screen is Screen.ArtistView && !ui.prefs.artistTracks.value || screen is Screen.GenreView || screen is Screen.SimilarAlbumsView ||
                            screen is Screen.DiscoverView && screen.pick != Pick.Likes && screen.pick != Pick.Similar) {
                            IconButton({ ui.prefs.albumGrid.set(!ui.prefs.albumGrid.value) }) {
                                Icon(if (ui.prefs.albumGrid.value) Icons.Default.ViewList else Icons.Default.GridView, null)
                            }
                        }
                        if (root && ui.tab == Tab.Playlists) IconButton({ ui.newPlaylist = true }) { Icon(Icons.Default.Add, "New playlist") }
                        if (screen == Screen.Assistant) {
                            var confirmNew by remember { mutableStateOf(false) }
                            IconButton({ if (ui.assistant.entries.isEmpty()) ui.assistant.clear() else confirmNew = true }) { Icon(Icons.Default.AddComment, "New chat") }
                            if (confirmNew) AlertDialog(
                                { confirmNew = false }, containerColor = Gray2, title = { Text("Start a new chat?") },
                                text = { Text("This conversation will be cleared.") },
                                confirmButton = { TextButton({ ui.assistant.clear(); confirmNew = false }) { Text("New chat") } },
                                dismissButton = { TextButton({ confirmNew = false }) { Text("Cancel") } },
                            )
                        }
                        else IconButton({ ui.open(Screen.Assistant) }) { Icon(Icons.Default.AutoAwesome, "Assistant") }
                        // Only on the tabs: albums, artists and playlists have a menu of their own.
                        if (root) {
                            var menu by remember { mutableStateOf(false) }
                            Box {
                                IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, null) }
                                DropdownMenu(menu, { menu = false }, containerColor = Gray2) {
                                    if (ui.tab == Tab.Playlists) DropdownMenuItem({ Text("Import .m3u") }, { menu = false; importM3u() }, leadingIcon = { Icon(Icons.Default.FileOpen, null) })
                                    DropdownMenuItem({ Text("Downloads") }, { menu = false; ui.open(Screen.Downloads) }, leadingIcon = { Icon(Icons.Default.Download, null) })
                                    DropdownMenuItem({ Text("Reload library") }, { menu = false; ui.refreshCatalog() }, leadingIcon = { Icon(Icons.Default.Sync, null) })
                                    DropdownMenuItem({ Text("Settings") }, { menu = false; ui.open(Screen.Settings) }, leadingIcon = { Icon(Icons.Default.Settings, null) })
                                }
                            }
                        }
                    },
                )
            },
            bottomBar = {
                // One frosted panel under the mini player and the tabs; the list shows blurred through it.
                // Above the keyboard when it is open, so the tabs and mini player stay visible.
                Column(
                    Modifier.hazeEffect(haze) {
                        blurRadius = 24.dp
                        backgroundColor = UiColor.Black
                        tints = listOf(HazeTint(UiColor(0xC7080A09)))
                        fallbackTint = HazeTint(UiColor(0xF0080A09))
                        // Fades in over the top padding only, so a taller panel is solid under its content.
                        mask = Brush.verticalGradient(listOf(UiColor.Transparent, UiColor.Black), endY = barFade)
                    }.windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)).padding(top = 20.dp)
                ) {
                    MiniPlayer(ui, cat)
                    Row(Modifier.fillMaxWidth().height(64.dp), verticalAlignment = Alignment.CenterVertically) {
                        Tab.entries.forEach { t ->
                            val sel = t == ui.tab
                            val color = if (sel) UiColor(0xFFDCDCDC) else Faint
                            Column(
                                Modifier.weight(1f).fillMaxHeight().clickable(remember { MutableInteractionSource() }, null) { ui.selectTab(t) },
                                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                            ) {
                                Box(
                                    Modifier.size(56.dp, 28.dp).clip(RoundedCornerShape(14.dp)).background(if (sel) UiColor.White.copy(alpha = 0.07f) else UiColor.Transparent),
                                    Alignment.Center,
                                ) { Icon(tabIcons[t]!!, null, Modifier.size(24.dp), tint = color) }
                                Text(t.title, Modifier.padding(top = 2.dp), style = MaterialTheme.typography.labelSmall.copy(fontWeight = if (sel) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Medium), color = color)
                            }
                        }
                    }
                }
            },
        ) { pad ->
            // The list runs under the panel at the bottom and pads its end instead.
            CompositionLocalProvider(LocalListBottom provides pad.calculateBottomPadding()) {
                // Not in the assistant's chat, where the keyboard stays while reading back, nor in the settings,
                // whose list scrolls by itself to bring the field being typed in above the keyboard.
                val keepsKeyboard = screen == Screen.Assistant || screen == Screen.Settings || screen == Screen.Accounts
                Column(Modifier.fillMaxSize().hazeSource(haze).padding(top = pad.calculateTopPadding())
                    .then(if (keepsKeyboard) Modifier else Modifier.nestedScroll(hideKeyboardOnScroll))) {
                    ui.status?.let {
                        val progress = it == Ui.UPDATING
                        Text(it, Modifier.padding(horizontal = 20.dp, vertical = 4.dp), color = if (progress) Muted else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    val full = cat
                    val c = remember(full, ui.libraryFilter, ui.version) { full?.let { ui.libraryView(it) } }
                    // Each open screen keeps its own scroll position and other saved state, so going back returns to where it was.
                    saved.SaveableStateProvider("${ui.tab}/${stack.size}/$screen") {
                        when {
                            screen == Screen.Settings -> SettingsScreen(ui, full)
                            screen == Screen.Accounts -> AccountsScreen(ui)
                            screen is Screen.AddAlbumsView -> AddAlbumsScreen(ui, screen.query)
                            c == null || full == null -> Placeholder(when {
                                ui.status == Ui.UPDATING || ui.library.catalogFile.exists() -> "Loading the library…"
                                ui.offline -> "No connection. The library loads when it is back"
                                else -> "The library isn't loaded yet"
                            })
                            screen == Screen.Downloads -> DownloadsScreen(ui, full)
                            screen == Screen.Assistant -> AssistantScreen(ui)
                            screen == Screen.EqualizerView -> EqualizerScreen(ui)
                            // the album as in the current catalog, so tracks deleted from it leave the screen
                            screen is Screen.AlbumView -> AlbumScreen(ui, c.albums.find { it.id == screen.album.id } ?: screen.album)
                            screen is Screen.ArtistView -> ArtistScreen(ui, c, screen.name)
                            screen is Screen.GenreView -> GenreScreen(ui, c, screen.name)
                            screen is Screen.FolderView -> FolderScreen(ui, c, screen.path)
                            // The whole catalog: the playlist's own rows keep their places, the filter only hides some.
                            screen is Screen.PlaylistView -> PlaylistScreen(ui, full, screen.id)
                            screen == Screen.LikedView -> LikedScreen(ui, full)
                            screen == Screen.HistoryView -> HistoryScreen(ui, full)
                            screen == Screen.ObsessionsView -> ObsessionsScreen(ui, full)
                            screen is Screen.SessionView -> SessionScreen(ui, full, screen.session)
                            screen is Screen.DiscoverView -> DiscoverScreen(ui, full, screen.pick)
                            screen is Screen.SimilarView -> SimilarScreen(ui, full, screen.track)
                            screen is Screen.SimilarAlbumsView -> SimilarAlbumsScreen(ui, full, screen.album)
                            screen is Screen.SimilarArtistsView -> SimilarArtistsScreen(ui, full, screen.name)
                            else -> when (ui.tab) {
                                Tab.Library -> Column {
                                    Row(Modifier.padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Row(
                                            Modifier.weight(1f).fadingScroll(rememberScrollState()).padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) { LibrarySection.entries.forEach { SectionChip(ui, it) } }
                                        // What the open view lists, with its sort, period and picked groups, in order or shuffled.
                                        fun shown() = when (ui.section) {
                                            LibrarySection.Albums -> shownAlbums(ui, c.albums).list.flatMap { it.tracks }
                                            LibrarySection.Tracks -> shownTracks(ui, c.tracks).list
                                            else -> c.tracks
                                        }
                                        // the whole library, or all liked tracks, can be built again for Recently played
                                        fun playShown(shuffled: Boolean) {
                                            val tracks = shown()
                                            val source = when {
                                                tracks.size < c.tracks.size -> ""
                                                ui.libraryFilter == LikeFilter.All -> "library"
                                                ui.libraryFilter == LikeFilter.Liked -> "liked"
                                                else -> ""
                                            }
                                            ui.play(tracks, shuffled = shuffled, name = "All ${ui.section.name.lowercase()}", source = source)
                                        }
                                        if (ui.section != LibrarySection.Recent && ui.section != LibrarySection.Discover) {
                                            SmallIcon(Icons.Default.Shuffle, MaterialTheme.colorScheme.onSurface, 24.dp) {
                                                playShown(shuffled = true)
                                            }
                                            Box(
                                                Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary)
                                                    .clickable { playShown(shuffled = false) },
                                                Alignment.Center,
                                            ) { Icon(Icons.Default.PlayArrow, "Play all", Modifier.size(24.dp), tint = UiColor.Black) }
                                        }
                                    }
                                    when (ui.section) {
                                        LibrarySection.Recent -> RecentTab(ui, full)
                                        LibrarySection.Discover -> DiscoverTab(ui, full)
                                        LibrarySection.Albums -> AlbumsTab(ui, c)
                                        LibrarySection.Tracks -> TracksTab(ui, c)
                                        LibrarySection.Artists -> ArtistsTab(ui, c)
                                        LibrarySection.Genres -> GenresTab(ui, c)
                                        LibrarySection.Folders -> FolderScreen(ui, c, "")
                                    }
                                }
                                Tab.Playlists -> PlaylistsTab(ui, full)
                                Tab.Search -> SearchTab(ui, c)
                            }
                        }
                    }
                }
            }
        }
        // Now playing and the queue cover everything; the empty click keeps taps from reaching the tabs below.
        // Each slides up over what is below it and back down.
        val c = cat
        AnimatedVisibility(ui.nowOpen && c != null, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
            val lyrics = remember { mutableStateOf(false) }
            // Closing both at once slides the queue away as it is, without Now playing showing in between.
            var queue by remember { mutableStateOf(ui.queueOpen) }
            if (ui.nowOpen) queue = ui.queueOpen
            Box(Modifier.fillMaxSize().nestedScroll(hideKeyboardOnScroll).clickable(remember { MutableInteractionSource() }, null) {}) {
                AnimatedContent(queue, transitionSpec = {
                    if (targetState) slideInVertically { it } togetherWith ExitTransition.KeepUntilTransitionsFinished
                    else (EnterTransition.None togetherWith slideOutVertically { it }).apply { targetContentZIndex = -1f }
                }, label = "queue") { if (it) QueueScreen(ui, c!!) else NowPlayingScreen(ui, c!!, lyrics) }
            }
        }
        // Messages float just above the mini player, in its shape.
        SnackbarHost(ui.snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().imePadding().padding(bottom = if (ui.nowOpen) 8.dp else 128.dp)) { data ->
            key(data) {
                val state = rememberSwipeToDismissBoxState(confirmValueChange = { v ->
                    if (v != SwipeToDismissBoxValue.Settled) data.dismiss()
                    true
                })
                SwipeToDismissBox(state, backgroundContent = {}) {
                    Snackbar(
                        Modifier.padding(horizontal = 24.dp).shadow(16.dp, RoundedCornerShape(24.dp)), shape = RoundedCornerShape(24.dp),
                        containerColor = UiColor(0xFF2A2A2A), contentColor = MaterialTheme.colorScheme.onSurface,
                        action = data.visuals.actionLabel?.let { label ->
                            { TextButton({ data.performAction() }) { Text(label, color = MaterialTheme.colorScheme.primary) } }
                        },
                    ) { Text(data.visuals.message, Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center) }
                }
            }
        }
    }
    AddToPlaylistDialog(ui)
    ObsessionDialog(ui)
    DeleteDialog(ui)
    TrackInfoDialog(ui)
    UpdateDialog(ui.app.updates)
    TrackSheet(ui)
}

/** A Library section in the row above its list. The chosen one scrolls into view, clear of the fade at the row's edges. */
@OptIn(ExperimentalFoundationApi::class)
@UnstableApi
@Composable
private fun SectionChip(ui: Ui, s: LibrarySection) {
    val requester = remember { BringIntoViewRequester() }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val fade = with(LocalDensity.current) { 40.dp.toPx() }
    if (s == ui.section) LaunchedEffect(size) { requester.bringIntoView(Rect(-fade, 0f, size.width + fade, size.height.toFloat())) }
    Box(Modifier.bringIntoViewRequester(requester).onSizeChanged { size = it }) { Pill(s.name, active = s == ui.section) { ui.showSection(s) } }
}

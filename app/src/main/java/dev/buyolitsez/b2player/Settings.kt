package dev.buyolitsez.b2player

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Key
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.style.TextOverflow
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class SettingsSizes(val missing: List<Track>, val plays: Int, val cacheBytes: Long, val logBytes: Long)

@UnstableApi
@Composable
fun SettingsScreen(ui: Ui, cat: Catalog?) {
    val app = ui.app
    val p = app.prefs
    // Checking the file of each liked track on the shared storage, and the cache size (it waits for the cache's lock),
    // can take seconds, so they are worked out off the main thread and the screen shows "…" meanwhile.
    val sizes by produceState<SettingsSizes?>(null, cat, ui.version) {
        value = withContext(Dispatchers.IO) {
            SettingsSizes(
                ui.library.downloadedCheck().let { d -> cat?.tracks?.filter { ui.library.isLiked(it) && !d(it) }.orEmpty() },
                app.history.all().size, ui.library.cacheBytes(), AppLog.sizeBytes(),
            )
        }
    }
    Column(Modifier.fieldsScroll()) {
        ScreenTitle("Settings")
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 12.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Gray1)
                .clickable { ui.open(Screen.Accounts) }.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(Color(0xFF262626)), Alignment.Center) { Icon(Icons.Default.Key, null, Modifier.size(20.dp)) }
            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                Text("Accounts", style = MaterialTheme.typography.titleMedium)
                Text("Backblaze B2 · Last.fm · Claude", style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Color(0xFF6E6E6E))
        }

        // ---------- playback ----------
        SettingsGroup("Playback") {
        SettingChoice("Preload upcoming tracks", "Downloads the next tracks of the queue into the cache, for weak networks",
            listOf(0, 1, 2, 3, 5), p.prefetchCount.value, { if (it == 0) "Off" else "$it tracks" }) { p.prefetchCount.set(it) }
        SettingSwitch("Skip missing tracks when offline", "Goes on to the next downloaded or cached track instead of waiting for the network", p.skipOffline)
        SettingSwitch("Restore queue on start", "Continue where you stopped after the app was closed", p.restoreQueue)
        SettingSwitch("Offer undo when the queue is replaced", "Shows “Undo” after you start another album", p.undoReplace)
        }

        // ---------- downloads ----------
        SettingsGroup("Downloads") {
        SettingSwitch("Download liked tracks", "Liking a track downloads it", p.autoDownloadLiked.value) {
            p.autoDownloadLiked.set(it)
            if (!it) DownloadWorker.cancelAuto(ui.context)
            else ui.app.scope.launch(Dispatchers.IO) { runCatching { ui.app.downloadMissingLiked() }.onFailure { AppLog.w("download", "Liked downloads check failed", it) } }
        }
        SettingSwitch("Liked tracks only on Wi-Fi", "Automatic downloads wait for an unmetered network", p.autoWifiOnly, enabled = p.autoDownloadLiked.value)
        SettingSwitch("Remove download when unliked", "Unliking deletes the copy on the phone", p.deleteOnUnlike)
        SettingSwitch("Manual downloads only on Wi-Fi", "Download buttons wait for Wi-Fi", p.manualWifiOnly)
        if (cat != null) {
            val missing = sizes?.missing.orEmpty()
            SettingAction(
                "Download all liked now",
                when {
                    sizes == null -> "…"
                    missing.isEmpty() -> "Everything liked is on the phone"
                    else -> "${plural(missing.size, "track")}, ${formatSize(missing.distinctBy { it.path }.sumOf { it.size })}"
                },
            ) {
                if (missing.isNotEmpty()) {
                    // A tap is a manual download: the Wi-Fi rule of manual downloads, and it replaces one still waiting under an older rule.
                    DownloadWorker.cancel(ui.context, "liked-all", missing)
                    DownloadWorker.enqueue(ui.context, "liked-all", "Liked", missing, wifiOnly = p.manualWifiOnly.value)
                    ui.toast("Downloading liked tracks")
                }
            }
        }
        val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            val path = folderPath(uri)
            if (path == null) ui.toast("Pick a folder on the phone's storage")
            else { p.downloadDir.set(path); ui.moveDownloads(); ui.toast("Downloads move to $path") }
        }
        SettingAction(
            "Download folder",
            if (ui.storageAccess) "${p.downloadDir.value}. Stays when the app is removed"
            else "Tap to allow access to all files. Until then downloads are kept inside the app and go away with it",
        ) { if (ui.storageAccess) pickFolder.launch(null) else ui.context.startActivity(storageAccessIntent(ui.context)) }
        SettingAction(
            "Download with the screen off",
            if (ui.backgroundDownloads) "Allowed: battery optimization is off for the app"
            else "Tap to turn off battery optimization. Until then downloads of tracks liked on the computer stop while the screen is off",
        ) { if (!ui.backgroundDownloads) ui.context.startActivity(batteryExemptionIntent(ui.context)) }
        SettingAction("Downloads", "Progress and files on this phone") { ui.open(Screen.Downloads) }
        }

        // ---------- library ----------
        SettingsGroup("Library") {
        SettingSwitch("Show albums as a grid", null, p.albumGrid)
        SettingChoice("Grid columns", null, listOf(2, 3, 4), p.gridColumns.value, { "$it" }) { p.gridColumns.set(it) }
        SettingChoice("Open on start", null, Tab.entries.map { it.name }, Tab.entries.firstOrNull { it.name == p.startTab.value }?.name ?: Tab.Library.name,
            { n -> Tab.valueOf(n).title }) { p.startTab.set(it) }
        SettingSwitch("Swipe actions", "Swipe right: play next; swipe left: add to queue or remove", p.swipeActions)
        SettingSwitch("Colors from album art", "Tint the player with the cover of the current album", p.coverTint)
        SettingAction("Reload library", cat?.let { "${plural(it.albums.size, "album")}, ${plural(it.tracks.size, "track")}" }) { ui.refreshCatalog() }
        }

        // ---------- history ----------
        SettingsGroup("History") {
        SettingSwitch("Keep listening history", "Used for stats; synced to the bucket", p.recordHistory)
        var confirmClear by remember { mutableStateOf(false) }
        SettingAction("Clear history on this phone", "${sizes?.let { plays(it.plays) } ?: "…"}. The copy in the bucket stays") { confirmClear = true }
        if (confirmClear) AlertDialog(
            { confirmClear = false }, containerColor = Gray2, title = { Text("Clear local history?") },
            text = { Text("It comes back from the bucket on the next sync unless you delete state/history.tsv there.") },
            confirmButton = { TextButton({ app.history.clear(); ui.version++; confirmClear = false }) { Text("Clear") } },
            dismissButton = { TextButton({ confirmClear = false }) { Text("Cancel") } },
        )
        }

        // ---------- lyrics and controls ----------
        SettingsGroup("Lyrics and controls") {
        SettingSwitch("Online lyrics", "When the file has no synced lyrics, look them up on lrclib.net (sends artist and title)", p.onlineLyrics)
        SettingAction("Clear lyrics cache", "Look the lyrics up again") { app.lyrics.clearCache(); ui.toast("Lyrics cache cleared") }
        SettingSwitch("Headset button gestures", "Press twice: next track; three times: previous", p.headsetGestures)
        SettingAction("Equalizer", if (app.audioFx.enabled) "On" else "Off") { ui.open(Screen.EqualizerView) }
        }

        // ---------- storage ----------
        SettingsGroup("Storage") {
        var cacheGb by remember { mutableFloatStateOf(p.cacheGb.value.toFloat()) }
        Column(Modifier.fillMaxWidth().background(Gray1).padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text("Stream cache: ${cacheGb.roundToInt()} GB")
            Text("Used ${sizes?.let { formatSize(it.cacheBytes) } ?: "…"}. A new size applies after the app restarts",
                style = MaterialTheme.typography.bodySmall, color = Muted)
            Slider(cacheGb, { cacheGb = it }, valueRange = 1f..50f, onValueChangeFinished = { p.cacheGb.set(cacheGb.roundToInt()) })
        }
        SettingAction("Clear stream cache", "Downloads are kept") { ui.library.clearCache(); ui.version++ }
        }

        SettingsGroup("Diagnostics") {
        SettingSwitch("Detailed logs", "Also log every track change and action; applies after restart", p.verboseLogs)
        SettingSwitch("Upload logs", "Copies the log to logs/<date>.log in the bucket once a day and after problems", p.uploadLogs)
        SettingAction("Upload logs now", "Log on the phone: ${sizes?.let { formatSize(it.logBytes) } ?: "…"}, never more than about 1.5 MB") {
            AppLog.i("app", "Manual log upload"); app.uploadLogs(force = true); ui.toast("Uploading logs")
        }
        SettingAction("Clear logs", null) { AppLog.clear(); ui.version++ }
        }

        SettingsGroup("About") {
        val u = app.updates
        SettingAction("Check for updates", "Installed: ${u.installed}" + (u.newer.firstOrNull()?.let { ". ${it.version} is available" } ?: "")) {
            ui.scope.launch {
                runCatching { u.check() }.onSuccess { if (it.isEmpty()) ui.toast("B2 Player is up to date") else u.dialog = true }
                    .onFailure { ui.toast("Update check failed: ${it.message}") }
            }
        }
        }
    }
}

/** The file path of a folder picked in the system picker, or null for one outside the phone's storage (e.g. a cloud drive). */
private fun folderPath(tree: Uri): String? {
    if (tree.authority != "com.android.externalstorage.documents") return null
    val (volume, rel) = DocumentsContract.getTreeDocumentId(tree).split(':', limit = 2).takeIf { it.size == 2 } ?: return null
    val root = if (volume == "primary") Environment.getExternalStorageDirectory().path else "/storage/$volume"
    return "$root/$rel".trimEnd('/')
}

/** Keys and sign-ins: Backblaze B2, Last.fm and the assistant's Claude key. */
@UnstableApi
@Composable
fun AccountsScreen(ui: Ui) {
    val app = ui.app
    ui.version
    Column(Modifier.fieldsScroll()) {
        ScreenTitle("Accounts")
        SettingsGroup("Backblaze B2") {
            val s = remember { app.b2.settings }
            var keyId by remember { mutableStateOf(s.keyId) }
            var appKey by remember { mutableStateOf(s.appKey) }
            var bucket by remember { mutableStateOf(s.bucket) }
            FieldsBlock {
                OutlinedTextField(keyId, { keyId = it }, Modifier.fillMaxWidth(), label = { Text("keyID") }, singleLine = true)
                OutlinedTextField(appKey, { appKey = it }, Modifier.fillMaxWidth(), label = { Text("applicationKey") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                OutlinedTextField(bucket, { bucket = it }, Modifier.fillMaxWidth(), label = { Text("Bucket") }, singleLine = true)
                Pill("Save and reload library", active = true) {
                    app.b2.settings = B2.Settings(keyId, appKey, bucket); ui.refreshCatalog()
                }
            }
        }
        // ---------- Last.fm ----------
        SettingsGroup("Last.fm") {
        val lf = app.lastFm
        if (lf.connected) {
            var confirmLogout by remember { mutableStateOf(false) }
            SettingSwitch("Scrobble", "After half the track or 4 minutes", lf.scrobbleEnabled) { lf.scrobbleEnabled = it; ui.version++ }
            SettingSwitch("Send “Now playing”", null, lf.nowPlayingEnabled) { lf.nowPlayingEnabled = it; ui.version++ }
            SettingAction("Signed in as ${lf.user}", "${plural(lf.pendingCount, "scrobble")} waiting to be sent. Tap to sign out") { confirmLogout = true }
            if (confirmLogout) AlertDialog(
                { confirmLogout = false }, containerColor = Gray2, title = { Text("Sign out of Last.fm?") },
                text = { Text("Signing in again needs the password.") },
                confirmButton = { TextButton({ confirmLogout = false; ui.lastFmLogout() }) { Text("Sign out") } },
                dismissButton = { TextButton({ confirmLogout = false }) { Text("Cancel") } },
            )
        } else {
            var apiKey by remember { mutableStateOf(lf.apiKey) }
            var secret by remember { mutableStateOf(lf.secret) }
            var user by remember { mutableStateOf("") }
            var pass by remember { mutableStateOf("") }
            FieldsBlock {
                Text("Create an API account at last.fm/api/account/create, then enter its key and secret.",
                    style = MaterialTheme.typography.bodySmall, color = Muted)
                OutlinedTextField(apiKey, { apiKey = it }, Modifier.fillMaxWidth(), label = { Text("API key") }, singleLine = true)
                OutlinedTextField(secret, { secret = it }, Modifier.fillMaxWidth(), label = { Text("Shared secret") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), label = { Text("Username") }, singleLine = true)
                OutlinedTextField(pass, { pass = it }, Modifier.fillMaxWidth(), label = { Text("Password (not stored)") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                Pill("Connect", active = true) { ui.lastFmLogin(apiKey, secret, user, pass); pass = "" }
            }
        }

        // ---------- soulseek ----------
        }
        SettingsGroup("Adding albums") {
        var server by remember { mutableStateOf(app.prefs.soulseekServer.value) }
        FieldsBlock {
            Text("Soulseek search and .torrent files go through the computer: cmus-b2-add --serve there, over Tailscale.",
                style = MaterialTheme.typography.bodySmall, color = Muted)
            OutlinedTextField(server, { server = it }, Modifier.fillMaxWidth(), label = { Text("Computer (host:port)") }, singleLine = true)
            Pill("Save", active = true, enabled = server.trim() != app.prefs.soulseekServer.value) { app.prefs.soulseekServer.set(server.trim()) }
        }

        // ---------- assistant ----------
        }
        SettingsGroup("Assistant") {
        var claudeKey by remember { mutableStateOf(ui.assistant.apiKey) }
        FieldsBlock {
            Text("Chat that controls the player, on ${AssistantChat.MODEL}. Create a key at platform.claude.com; requests are billed to it.",
                style = MaterialTheme.typography.bodySmall, color = Muted)
            OutlinedTextField(claudeKey, { claudeKey = it }, Modifier.fillMaxWidth(), label = { Text("Claude API key") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation())
            Pill("Save", active = true, enabled = claudeKey != ui.assistant.apiKey) { ui.assistant.apiKey = claudeKey; ui.version++ }
        }
        }
    }
}

/**
 * The settings list runs under the panel at the bottom; with the keyboard open it ends above the panel instead,
 * so the field being typed in scrolls up into view rather than staying under the keyboard.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Modifier.fieldsScroll(): Modifier {
    val bottom = LocalListBottom.current
    val ime = WindowInsets.isImeVisible
    return padding(bottom = if (ime) bottom else 0.dp).verticalScroll(rememberScrollState()).padding(bottom = if (ime) 24.dp else bottom + 24.dp)
}

/** Text fields and their button inside a settings group. */
@Composable
fun FieldsBlock(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().background(Gray1).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)

/** A titled card of settings rows; the 1 dp gaps between rows show as dividers. */
@Composable
fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    SectionTitle(title)
    Column(
        Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF222222)),
        verticalArrangement = Arrangement.spacedBy(1.dp), content = content,
    )
}

@Composable
fun SettingSwitch(title: String, subtitle: String?, value: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Gray1).clickable(enabled) { onChange(!value) }.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (enabled) MaterialTheme.colorScheme.onSurface else Muted)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Muted)
        }
        val accent = MaterialTheme.colorScheme.primary
        Switch(value, onChange, enabled = enabled, colors = SwitchDefaults.colors(
            checkedThumbColor = accent, checkedTrackColor = accent.copy(alpha = 0.32f), checkedBorderColor = Color.Transparent,
            uncheckedThumbColor = Color(0xFF7A7A7A), uncheckedTrackColor = Color(0xFF2E2E2E), uncheckedBorderColor = Color.Transparent,
        ))
    }
}

@Composable
fun SettingSwitch(title: String, subtitle: String?, pref: Prefs.Bool, enabled: Boolean = true) =
    SettingSwitch(title, subtitle, pref.value, enabled) { pref.set(it) }

@Composable
fun SettingAction(title: String, subtitle: String?, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(Gray1).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Muted)
    }
}

@Composable
fun <T> SettingChoice(title: String, subtitle: String?, options: List<T>, value: T, label: (T) -> String, onChange: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().background(Gray1).clickable { open = true }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Muted)
        }
        Box {
            Text(label(value), style = MaterialTheme.typography.bodyMedium, color = Muted)
            DropdownMenu(open, { open = false }, containerColor = Gray2) {
                options.forEach { o -> DropdownMenuItem({ Text(label(o)) }, { open = false; onChange(o) }) }
            }
        }
    }
}

// ---------------- downloads ----------------

@UnstableApi
@Composable
fun DownloadsScreen(ui: Ui, cat: Catalog) {
    val works by WorkManager.getInstance(ui.context).getWorkInfosByTagFlow(DownloadWorker.TAG).collectAsState(emptyList())
    val active = works.filter { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
    val downloaded by produceState<List<Pair<Album, List<Track>>>?>(null, cat, ui.version, active.size) {
        value = withContext(Dispatchers.IO) {
            val d = ui.library.downloadedCheck()
            cat.albums.mapNotNull { a -> a.tracks.filter(d).takeIf { it.isNotEmpty() }?.let { a to it } }
        }
    }
    // Waits for the cache's lock while the player writes to it.
    val cacheBytes by produceState<Long?>(null, active.size) { value = withContext(Dispatchers.IO) { ui.library.cacheBytes() } }
    val total = downloaded?.sumOf { (_, t) -> t.distinctBy { it.path }.sumOf { it.size } } ?: 0
    var q by rememberSaveable { mutableStateOf("") }
    val fq = remember(q) { Query(q) }
    var removing by remember { mutableStateOf<Pair<Album, List<Track>>?>(null) }
    removing?.let { (a, t) -> DownloadDialog(ui, a.id, a.title, t, remove = true) { removing = null } }
    Column {
        FilterField(ui, q) { q = it }
        LazyColumn(contentPadding = listPadding()) {
            item {
                Text(
                    "Downloaded: ${if (downloaded == null) "…" else formatSize(total)} · stream cache: ${cacheBytes?.let(::formatSize) ?: "…"} of ${ui.prefs.cacheGb.value} GB",
                    Modifier.padding(20.dp, 8.dp), style = MaterialTheme.typography.bodyMedium,
                )
                if (active.isNotEmpty()) Row(Modifier.padding(horizontal = 20.dp)) {
                    Pill("Cancel all", Icons.Default.Cancel) { DownloadWorker.cancelAll(ui.context) }
                }
            }
            if (active.isNotEmpty()) item { SectionTitle("In progress") }
            items(active, key = { it.id }) { w ->
                val title = w.progress.getString("title") ?: "Queued"
                val done = w.progress.getInt("done", 0); val all = w.progress.getInt("total", 0)
                Column(Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
                    Row {
                        Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (w.state != WorkInfo.State.ENQUEUED) "$done / $all" else if (w.constraints.requiredNetworkType == NetworkType.UNMETERED) "waiting for Wi-Fi" else "waiting", color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                    LinearProgressIndicator({ if (all > 0) done / all.toFloat() else 0f }, Modifier.fillMaxWidth().padding(top = 4.dp))
                }
            }
            item { SectionTitle("On this phone") }
            val list = downloaded?.filterBy(fq) { it.first.searchKey }
            if (list == null) item { Note("Counting…") }
            else if (list.isEmpty()) item { Note(if (q.isBlank()) "Nothing downloaded yet" else "Nothing found for “${q.trim()}”") }
            else items(list, key = { it.first.id }) { (a, t) ->
                Row(
                    Modifier.fillMaxWidth().clickable { ui.open(Screen.AlbumView(a)) }.padding(start = 20.dp, end = 4.dp).height(64.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Cover(ui, a.cover, 48.dp)
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(a.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                        Text("${a.artist} · ${t.size} of ${a.tracks.size} · ${formatSize(t.distinctBy { it.path }.sumOf { it.size })}",
                            style = MaterialTheme.typography.bodySmall, color = Muted, maxLines = 1)
                    }
                    SmallIcon(Icons.Default.Delete, description = "Remove download") { removing = a to t }
                }
            }
        }
    }
}

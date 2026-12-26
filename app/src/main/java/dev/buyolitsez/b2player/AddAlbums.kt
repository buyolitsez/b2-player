package dev.buyolitsez.b2player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.media3.common.util.UnstableApi
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Albums added through the computer: `cmus-b2-add --serve` there (cmus contrib/cmus-b2-phone.service), reached over
 * Tailscale. They come from a Soulseek search (slskd there) or a .torrent sent from here; it asks Claude where the
 * picked albums go in the library, and downloads and adds them to the bucket and the catalog in the background, as cmus does.
 */
@UnstableApi
class AddAlbums(private val ui: Ui) {
    class Result(val index: Int, val name: String, val folder: String, val user: String, val kind: String, val queue: Int?, val files: List<Pair<String, Long>>) {
        val tracks get() = files.count { it.first.substringAfterLast('.').lowercase() !in COVER_EXT }
        /** "FLAC", "MP3", or "FLAC+MP3" for a folder with both. */
        val format get() = kind.substringBefore(' ')
    }
    class TorrentFile(val index: Int, val path: String, val size: Long)
    class Torrent(val id: String, val name: String, val files: List<TorrentFile>)
    class Album(val name: String, val target: String?, val note: String)
    class Plan(val id: String, val albums: List<Album>)
    /** A wrong tag of a downloaded album (empty if it is missing), what it should be, and how many files have it. */
    class WrongTag(val album: String, val tag: String, val old: String, val new: String, val files: Int)
    /** While the download waits for the answer about its tags, [wrong] are the ones it can fix and [notes] tell of those only Picard can. */
    class Download(val id: String, val source: String, val albums: List<String>, val status: String, val wrong: List<WrongTag>, val notes: List<String>) {
        val asks get() = wrong.isNotEmpty() || notes.isNotEmpty()
        val ended get() = status.startsWith("done") || status.startsWith("error") || status.startsWith("stopped")
        val title get() = albums.joinToString { it.substringAfter('/') }
    }

    var query by mutableStateOf("")
        private set
    private var searchId = ""
    var results by mutableStateOf<List<Result>?>(null)
        private set
    /** The torrent shown instead of search results. */
    var torrent by mutableStateOf<Torrent?>(null)
        private set
    /** The picked search results, or the picked files of the torrent: their indices. */
    val picked = mutableStateListOf<Int>()
    /** The format the results are filtered by, null for all; kept for the next search. */
    var format by mutableStateOf<String?>(null)
    /** Searching, asking Claude or starting: what to show while it runs. */
    var busy by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var plan by mutableStateOf<Plan?>(null)
    var downloads by mutableStateOf<List<Download>>(emptyList())
        private set

    fun search(q: String) {
        query = q; results = null; torrent = null; picked.clear(); plan = null
        run("Searching Soulseek… It takes about 20 seconds") {
            val r = call("search", JSONObject().put("query", q))
            searchId = r.getString("search")
            results = r.getJSONArray("results").objects().mapIndexed { i, o ->
                Result(i, o.getString("name"), o.getString("folder"), o.getString("user"), o.getString("kind"),
                    if (o.isNull("queue")) null else o.getInt("queue"),
                    o.getJSONArray("files").objects().map { it.getString("rel") to it.getLong("size") })
            }
        }
    }

    /** Sends a .torrent picked, opened or shared here to the computer, which lists its files to pick from. */
    fun openTorrent(uri: Uri) {
        query = ""; results = null; torrent = null; picked.clear(); plan = null
        run("Reading the torrent…") {
            val data = withContext(Dispatchers.IO) {
                ui.context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IOException("Can't read $uri")
            }
            val r = call("torrent", JSONObject().put("data", Base64.encodeToString(data, Base64.NO_WRAP)))
            torrent = Torrent(r.getString("torrent"), r.getString("name"),
                r.getJSONArray("files").objects().map { TorrentFile(it.getInt("index"), it.getString("path"), it.getLong("size")) })
        }
    }

    /** Asks Claude where the picked albums go, or, with [feedback], to change the plan. */
    fun plan(feedback: String? = null) = run("Asking Claude where to put them…") {
        val picks = JSONArray(picked.sorted())
        val body = plan?.takeIf { feedback != null }?.let { JSONObject().put("plan", it.id).put("feedback", feedback) }
            ?: torrent?.let { JSONObject().put("torrent", it.id).put("picks", picks) }
            ?: JSONObject().put("search", searchId).put("picks", picks)
        val r = call("plan", body)
        plan = Plan(r.getString("plan"), r.getJSONArray("albums").objects().map {
            Album(it.getString("name"), it.optString("target").takeIf { t -> t.isNotEmpty() && t != "null" }, it.getString("note"))
        })
    }

    fun start() {
        val p = plan ?: return
        plan = null
        run("Starting the download…") {
            call("start", JSONObject().put("plan", p.id))
            picked.clear(); torrent = null  // the torrent is downloading now; search results stay to pick more
            AddAlbumsWorker.watch(ui.context)
            ui.toast("Downloading on the computer. The albums show up in the library once added")
            refreshDownloads()
        }
    }

    /** The computer's downloads; one that just ended reloads the library, which has the new albums now. */
    suspend fun refreshDownloads() {
        val now = runCatching { downloads(server) }.getOrNull() ?: return
        val wasRunning = downloads.filter { !it.ended }.map { it.albums }.toSet()
        if (now.any { it.ended && it.status.startsWith("done") && it.albums in wasRunning }) ui.refreshCatalog()
        downloads = now
    }

    /** The download whose wrong tags are shown. */
    var asked by mutableStateOf<Download?>(null)

    /** Fixes the wrong tags of the download ("fix"), opens it in Picard on the computer ("picard") or leaves them ("keep"); then it goes on. */
    fun answer(d: Download, answer: String) {
        asked = null
        run(when (answer) { "fix" -> "Fixing the tags…"; "picard" -> "Opening Picard on the computer…"; else -> "Going on…" }) {
            call("answer", JSONObject().put("job", d.id).put("answer", answer))
            NotificationManagerCompat.from(ui.context).cancel(d.id, AddAlbumsWorker.NOTIFICATION)
            refreshDownloads()
        }
    }

    /** The request that could not reach the computer, to run again once Tailscale is on. */
    var unreachable by mutableStateOf<(() -> Unit)?>(null)
        private set

    /** Connects Tailscale (its app opens if it can't connect by itself); the request runs again once the VPN is up. */
    fun turnOnTailscale() {
        val ctx = ui.context
        val connect = Intent("com.tailscale.ipn.CONNECT_VPN").setPackage(TAILSCALE)
        val launched = runCatching { ctx.startActivity(connect) }.isSuccess ||  // Tailscale's automation action
            ctx.packageManager.getLaunchIntentForPackage(TAILSCALE)?.let { runCatching { ctx.startActivity(it) }.isSuccess } == true
        if (!launched) return ui.toast("Tailscale isn't installed")
        ui.scope.launch { delay(5000); retryUnreachable() }  // in case Tailscale was on already and no new network comes
    }

    /** Runs the request that couldn't reach the computer again: on a new network (Tailscale's VPN) and on return to the app. */
    fun retryUnreachable() { unreachable?.invoke() }

    private fun run(what: String, block: suspend () -> Unit) {
        if (busy != null) return
        busy = what; error = null; unreachable = null
        ui.scope.launch {
            try { block() }
            catch (e: IOException) {
                error = "Can't reach the computer at ${ui.prefs.soulseekServer.value}: ${e.message}. Is Tailscale on?"
                unreachable = { run(what, block) }
            }
            catch (e: Exception) { error = e.message ?: e.toString(); AppLog.w("add-albums", "Request failed", e) }
            finally { busy = null }
        }
    }

    private val server get() = ui.prefs.soulseekServer.value
    private suspend fun call(path: String, body: JSONObject?) = call(server, path, body)

    companion object {
        private val COVER_EXT = setOf("jpg", "jpeg", "png")
        private const val TAILSCALE = "com.tailscale.ipn"

        /** A request to the computer; its error message comes back as an exception. */
        private suspend fun call(server: String, path: String, body: JSONObject?): JSONObject = withContext(Dispatchers.IO) {
            val c = URL("http://${server.trim()}/$path").openConnection() as HttpURLConnection
            c.connectTimeout = 10_000
            c.readTimeout = 180_000  // a search and Claude's answer take a while
            try {
                if (body != null) {
                    c.requestMethod = "POST"; c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toString().toByteArray()) }
                }
                val ok = c.responseCode == 200
                val text = (if (ok) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
                val json = runCatching { JSONObject(text) }.getOrNull()
                if (!ok) throw RuntimeException(json?.optString("error")?.takeIf { it.isNotEmpty() } ?: "HTTP ${c.responseCode}")
                json ?: throw RuntimeException("Unexpected answer from the computer")
            } finally { c.disconnect() }
        }

        private fun JSONArray.objects() = List(length()) { getJSONObject(it) }

        /** The downloads on the computer, running and of the last hour. */
        suspend fun downloads(server: String): List<Download> = call(server, "jobs", null).getJSONArray("jobs").objects().map { o ->
            Download(o.optString("id"), o.getString("source"), o.getJSONArray("albums").let { a -> List(a.length()) { a.getString(it) } }, o.getString("status"),
                o.optJSONArray("broken")?.objects().orEmpty().map { WrongTag(it.getString("album"), it.getString("tag"), it.getString("old"), it.getString("new"), it.getInt("files")) },
                o.optJSONArray("notes")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty())
        }
    }
}

/**
 * Looks at the downloads on the computer every 15 minutes, the shortest Android allows, until they end: a notification
 * tells when one waits for an answer about wrong tags.
 */
@UnstableApi
class AddAlbumsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as App
        val downloads = runCatching { AddAlbums.downloads(app.prefs.soulseekServer.value) }.getOrNull() ?: return Result.success()  // Tailscale is off
        val asked = app.getSharedPreferences("add-albums", Context.MODE_PRIVATE)  // one notification for each download
        val seen = asked.getStringSet("asked", null).orEmpty()
        val waiting = downloads.filter { it.asks }
        waiting.filter { it.id !in seen }.forEach { d ->
            NotificationManagerCompat.from(app).createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT).setName("Adding albums").build()
            )
            val open = Intent(app, MainActivity::class.java).putExtra(MainActivity.OPEN_ADD_ALBUMS, true)
            notify(app, NOTIFICATION, NotificationCompat.Builder(app, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("Wrong tags in ${d.title}")
                .setContentText(d.wrong.firstOrNull()?.let { "${it.old.ifEmpty { "None" }} → ${it.new}" } ?: d.notes.first())
                .setContentIntent(PendingIntent.getActivity(app, NOTIFICATION, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true).build(), tag = d.id)
        }
        asked.edit().putStringSet("asked", waiting.map { it.id }.toSet()).apply()
        if (downloads.all { it.ended }) WorkManager.getInstance(app).cancelUniqueWork(WORK)
        return Result.success()
    }

    companion object {
        const val NOTIFICATION = 6
        private const val CHANNEL = "add-albums"
        private const val WORK = "add-albums"

        fun watch(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK, ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<AddAlbumsWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build(),
            )
        }
    }
}

/** Search Soulseek or open a .torrent; [query] searches at once. */
@UnstableApi
@Composable
fun AddAlbumsScreen(ui: Ui, query: String) {
    val s = ui.addAlbums
    LaunchedEffect(query) { if (query.isNotEmpty() && s.query != query) s.search(query) }
    VisibleEffect { while (true) { s.refreshDownloads(); delay(3000) } }
    var text by remember { mutableStateOf(query.ifEmpty { s.query }) }
    // Browsers save a .torrent as application/x-bittorrent; some file managers don't know the type.
    val pickTorrent = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { s.openTorrent(it) } }
    Column {
        ScreenTitle("Add albums", "on the computer")
        SearchBox(text, { text = it }, "Search Soulseek", onSearch = { if (text.isNotBlank()) s.search(text.trim()) })
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (s.picked.isNotEmpty()) {
                val add = s.torrent?.let { t ->
                    val size = t.files.filter { it.index in s.picked }.sumOf { it.size }
                    "Add ${s.picked.size} ${if (s.picked.size == 1) "file" else "files"} · ${formatSize(size)}"
                } ?: if (s.picked.size == 1) "Add 1 album" else "Add ${s.picked.size} albums"
                Pill(add, Icons.Default.Download, active = true) { s.plan() }
                Pill("Clear") { s.picked.clear() }
            } else Pill("Open .torrent", Icons.Default.FileOpen) { pickTorrent.launch(arrayOf("application/x-bittorrent", "application/octet-stream")) }
        }
        s.busy?.takeIf { s.plan == null }?.let {  // the plan dialog shows it itself
            Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Text(it, Modifier.padding(start = 12.dp), color = Muted)
            }
        }
        s.error?.let {
            Text(it, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            Box(Modifier.padding(horizontal = 20.dp)) {
                if (s.unreachable != null) Pill("Turn on Tailscale", Icons.Default.VpnKey, active = true) { s.turnOnTailscale() }
                else if (s.results == null && s.torrent == null && s.query.isNotEmpty()) Pill("Try again", Icons.Default.Refresh) { s.search(s.query) }
            }
        }
        LazyColumn(contentPadding = listPadding()) {
            if (s.downloads.isNotEmpty()) {
                item { SectionTitle("Downloads on the computer") }
                items(s.downloads) { d ->
                    Column(Modifier.fillMaxWidth().clickable(d.asks) { s.asked = d }.padding(horizontal = 20.dp, vertical = 8.dp)) {
                        Text(d.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("${d.source} · ${d.status}", style = MaterialTheme.typography.bodySmall,
                            color = if (d.status.startsWith("error")) MaterialTheme.colorScheme.error else Muted)
                        if (d.asks) Box(Modifier.padding(top = 8.dp)) { Pill("Check tags", active = true) { s.asked = d } }
                    }
                }
            }
            s.torrent?.let { torrentTree(s, it) }
            s.results?.let { soulseekResults(s, it) }
        }
    }
    s.plan?.let { PlanDialog(s, it) }
    s.asked?.let { WrongTagsDialog(s, it) }
}

/** The wrong tags of the downloaded albums, old and new; outside of it the download goes on waiting. */
@UnstableApi
@Composable
private fun WrongTagsDialog(s: AddAlbums, d: AddAlbums.Download) {
    AlertDialog(
        { s.asked = null }, containerColor = Gray2, title = { Text(if (d.wrong.isEmpty()) "Wrong tags" else "Fix wrong tags?") },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                d.wrong.groupBy { it.album }.forEach { (album, tags) ->
                    Text(album.substringAfter('/'), style = MaterialTheme.typography.titleSmall)
                    tags.forEach { t ->
                        Column {
                            Text("${t.tag}${if (t.files > 1) " · ${t.files} files" else ""}", style = MaterialTheme.typography.bodySmall, color = Muted)
                            Text(t.old.ifEmpty { "None" }, style = MaterialTheme.typography.bodyMedium, color = Muted)
                            Text(t.new, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
                if (d.notes.isNotEmpty()) Column {
                    if (d.wrong.isNotEmpty()) Text("Only Picard can fix", style = MaterialTheme.typography.titleSmall)
                    d.notes.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
                Text("Picard opens on the computer's screen; the download waits until it is closed.", style = MaterialTheme.typography.bodySmall, color = Muted)
                if (d.source == "Torrent") Text("The torrent doesn't seed the files that are changed.", style = MaterialTheme.typography.bodySmall, color = Muted)
            }
        },
        confirmButton = {
            TextButton({ s.answer(d, "picard") }) { Text("Open Picard") }
            if (d.wrong.isNotEmpty()) TextButton({ s.answer(d, "fix") }) { Text("Fix") }
        },
        dismissButton = { TextButton({ s.answer(d, "keep") }) { Text("Keep as is") } },
    )
}

/** The Soulseek results: a row per folder found, tap to pick, the arrow shows its files. */
@UnstableApi
private fun LazyListScope.soulseekResults(s: AddAlbums, all: List<AddAlbums.Result>) {
    // Single formats, the most common first; a folder with several formats shows only under All
    val formats = all.groupingBy { it.format }.eachCount().filterKeys { '+' !in it }.entries.sortedByDescending { it.value }
    val results = s.format?.let { f -> all.filter { it.format == f } } ?: all
    if (formats.size > 1 || s.format != null) item {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("All", active = s.format == null) { s.format = null }
            formats.forEach { (f, n) -> Pill("$f $n", active = s.format == f) { s.format = f } }
            if (s.format != null && formats.none { it.key == s.format }) Pill("${s.format} 0", active = true) {}
        }
    }
    item { SectionTitle(if (results.isEmpty()) "Nothing found for “${s.query}”" else "Found for “${s.query}” · tap to pick") }
    items(results, key = { it.index }) { r ->
        var open by remember { mutableStateOf(false) }
        val picked = r.index in s.picked
        val queue = r.queue?.let { " · queue $it" } ?: ""
        ListRow(
            if (picked) Icons.Default.CheckCircle else Icons.Default.Album,
            r.folder.split('/').takeLast(2).joinToString(" / "),
            "${r.kind} · ${r.tracks} tracks · ${formatSize(r.files.sumOf { it.second })} · ${r.user}$queue",
            trailing = { IconButton({ open = !open }) { Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, "Files") } },
        ) { if (picked) s.picked.remove(r.index) else s.picked.add(r.index) }
        if (open) Column(Modifier.padding(start = 78.dp, end = 20.dp, bottom = 8.dp)) {
            r.files.forEach { (name, size) ->
                Row {
                    Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(formatSize(size), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall, color = Muted)
                }
            }
        }
    }
}

/** A folder (path ending in "/") or a file of the torrent tree, with the files it holds. */
private class TreeRow(val path: String, val name: String, val depth: Int, val files: List<AddAlbums.TorrentFile>) {
    val folder get() = path.endsWith('/')
}

/** The rows of the torrent tree with the [open] folders expanded: in each folder its folders first, then its files. */
private fun treeRows(files: List<AddAlbums.TorrentFile>, open: Set<String>): List<TreeRow> {
    val rows = mutableListOf<TreeRow>()
    fun walk(dir: String, files: List<AddAlbums.TorrentFile>, depth: Int) {
        val (here, below) = files.partition { '/' !in it.path.substring(dir.length) }
        below.groupBy { it.path.substring(dir.length).substringBefore('/') }.toSortedMap(String.CASE_INSENSITIVE_ORDER).forEach { (name, fs) ->
            val path = "$dir$name/"
            rows += TreeRow(path, name, depth, fs)
            if (path in open) walk(path, fs, depth + 1)
        }
        here.sortedBy { it.path }.forEach { rows += TreeRow(it.path, it.path.substringAfterLast('/'), depth, listOf(it)) }
    }
    walk("", files, 0)
    return rows
}

/** The torrent's folders and files as a tree, as in cmus: tap marks a folder with all below it, or a file; the arrow opens a folder. */
@UnstableApi
private fun LazyListScope.torrentTree(s: AddAlbums, t: AddAlbums.Torrent) {
    item { SectionTitle("${t.name} · tap to pick") }
    item(key = t.id) {
        // The folders on the way to the first one with more than one thing in it start open.
        var open by remember {
            val start = mutableSetOf<String>()
            var rows = treeRows(t.files, start)
            while (rows.size == 1 && rows[0].folder) { start += rows[0].path; rows = treeRows(t.files, start).drop(start.size) }
            mutableStateOf(start.toSet())
        }
        Column {
            treeRows(t.files, open).forEach { r ->
                val n = r.files.count { it.index in s.picked }
                Row(
                    Modifier.fillMaxWidth().clickable {
                        if (n == r.files.size) s.picked.removeAll(r.files.map { it.index }.toSet())
                        else s.picked.addAll(r.files.map { it.index }.filter { it !in s.picked })
                    }.padding(start = 20.dp + 20.dp * r.depth, end = 8.dp).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(when (n) { 0 -> Icons.Default.RadioButtonUnchecked; r.files.size -> Icons.Default.CheckCircle; else -> Icons.Default.RemoveCircle },
                        null, Modifier.size(22.dp), tint = if (n == 0) Muted else MaterialTheme.colorScheme.onSurface)
                    Column(Modifier.padding(start = 14.dp).weight(1f)) {
                        Text(r.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(if (r.folder) "${r.files.size} files · ${formatSize(r.files.sumOf { it.size })}" else formatSize(r.files[0].size),
                            style = MaterialTheme.typography.bodySmall, color = Muted)
                    }
                    if (r.folder) IconButton({ open = if (r.path in open) open - r.path else open + r.path }) {
                        Icon(if (r.path in open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, "Open")
                    }
                }
            }
        }
    }
}

/** Claude's plan: where each album goes in the library. Add starts the download; a correction in words asks again. */
@UnstableApi
@Composable
private fun PlanDialog(s: AddAlbums, p: AddAlbums.Plan) {
    var feedback by remember(p) { mutableStateOf("") }
    val adding = p.albums.any { it.target != null }
    AlertDialog(
        { s.plan = null }, containerColor = Gray2, title = { Text("Add to the library") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                p.albums.forEach { a ->
                    Column {
                        Text(a.name.ifEmpty { s.torrent?.name ?: "" }, style = MaterialTheme.typography.bodySmall, color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(a.target ?: "Skip", style = MaterialTheme.typography.bodyLarge)
                        Text(a.note, style = MaterialTheme.typography.bodySmall, color = Muted)
                    }
                }
                OutlinedTextField(feedback, { feedback = it }, Modifier.fillMaxWidth(), placeholder = { Text("Tell Claude what to change") })
                s.busy?.let { Text(it, color = Muted) }
                s.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (s.busy != null) Unit
            else if (feedback.isNotBlank()) TextButton({ s.plan(feedback.trim()) }) { Text("Ask again") }
            else if (adding) TextButton({ s.start() }) { Text("Add") }
        },
        dismissButton = { TextButton({ s.plan = null }) { Text("Cancel") } },
    )
}

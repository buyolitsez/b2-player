package dev.buyolitsez.b2player

import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.LruCache
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.PlatformQueue
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.analytics.AnalyticsCollector
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors

@UnstableApi
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val main = Handler(Looper.getMainLooper())
    private val app get() = application as App
    private val prefetchExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var prefetching = listOf<CacheWriter>()
    private var saveJob: Job? = null
    private var watchJob: Job? = null
    private var offlineJob: Job? = null
    private var lastId: String? = null

    // Listening time of the current track, for history and Last.fm.
    private var listenedMs = 0L
    private var startedAt = 0L
    private var counted = false
    private var lastHistorySync = 0L
    private var listenJob: Job? = null
    private var bufferingSince = 0L
    private var retriedAuth = false
    private var skipped = 0   // tracks skipped in a row for an error, see onPlayerError
    private var switchedAt = 0L   // track change not yet audible, for the "Sound after" log line
    private val cpu = CpuWatch()

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setRenderersFactory(
                object : DefaultRenderersFactory(this) {
                    override fun buildAudioRenderers(
                        context: android.content.Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
                        enableDecoderFallback: Boolean, audioSink: AudioSink, eventHandler: Handler,
                        eventListener: AudioRendererEventListener, out: ArrayList<Renderer>,
                    ) {
                        super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out)
                        out += ApeRenderer(eventHandler, eventListener, audioSink)
                    }
                }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            )
            .setMediaSourceFactory(DefaultMediaSourceFactory(app.dataSourceFactory, extractorsFactory).setLoadErrorHandlingPolicy(NetworkPatience))
            // The current track loads on to its end, not only 50 s ahead, so a network lost for minutes doesn't stop it.
            // The limit is the memory it takes, where it is held: about 8 minutes of CD-quality FLAC.
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS, 60 * 60_000, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
                    .setTargetBufferBytes(BUFFER).setPrioritizeTimeOverSizeThresholds(false).build()
            )
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setAnalyticsCollector(NoAnalytics)
            .build()
        player.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) { app.audioFx.attach(audioSessionId) }
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                val finished = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                if (finished && lastId != null && lastId == app.stopAfterId.value) {
                    player.pause(); app.stopAfterId.value = null
                    AppLog.i("player", "Stopped after $lastId as asked")
                }
                val tracks = app.sleepAfterTracks.value
                if (finished && tracks != null) {
                    app.sleepAfterTracks.value = if (tracks > 0) tracks - 1 else null
                    if (tracks == 0) { player.pause(); AppLog.i("player", "Sleep timer: tracks finished") }
                }
                val album = app.sleepAfterAlbum.value
                if (album != null && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && track(item)?.album?.id != album) {
                    player.pause(); app.sleepAfterAlbum.value = null
                    AppLog.i("player", "Sleep timer: album finished")
                }
                AppLog.d("player", "Now ${item?.mediaId} (reason $reason)")
                lastId = item?.mediaId
                updateButtons()
                // A new queue counts too: the player stops playing until its first track is ready.
                switchedAt = if (player.isPlaying && reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) 0 else System.currentTimeMillis()
                listenedMs = 0; counted = false; startedAt = System.currentTimeMillis()
                if (player.isPlaying) { sendNowPlaying(item); prefetch(player) }
                if (player.playWhenReady && item != null) app.handoffs.write(app.b2, player.playedIds(), player.upcomingIds(), 0, true,
                    onTaken = if (finished) ({ app.scope.launch(Dispatchers.Main) { pauseTaken(player) } }) else null)
            }
            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) shareSoon(player)
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (player.currentMediaItem != null) app.handoffs.write(app.b2, player.playedIds(), player.upcomingIds(), player.currentPosition, playWhenReady)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying && listenedMs == 0L) { startedAt = System.currentTimeMillis(); sendNowPlaying(player.currentMediaItem) }
                // Only once the current track plays, so preloading never competes with its start.
                if (isPlaying) prefetch(player)
                if (isPlaying && switchedAt > 0) { AppLog.d("player", "Sound after ${System.currentTimeMillis() - switchedAt} ms"); switchedAt = 0 }
                watchJob?.cancel()
                if (isPlaying) app.handoffs.sounds()
                if (isPlaying) watchJob = app.scope.launch(Dispatchers.Main) { watchComputers(player) }
            }
            override fun onPlayerError(error: PlaybackException) {
                AppLog.e("player", "${error.errorCodeName} on ${player.currentMediaItem?.mediaId}", error)
                // The player took too long to release as the service ended: going on to the next track would start the service again, and the app crash.
                if (error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT) return
                // The saved B2 token can be revoked before it expires: sign in again and retry once.
                val http = error.cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
                if (http?.responseCode == 401 && !retriedAuth) {
                    retriedAuth = true; app.b2.invalidate(); player.prepare()
                }
                // A file that is gone or can't be decoded: the queue goes on with the next track. Not for a lost
                // network, which was waited for already, and not on and on through a queue where nothing plays.
                else if (!isNetworkError(error) && !busy(error.cause) && player.hasNextMediaItem() && ++skipped <= 3) {
                    player.seekToNextMediaItem(); player.prepare()
                }
            }
            override fun onPlaybackStateChanged(state: Int) {
                val now = System.currentTimeMillis()
                if (state == Player.STATE_BUFFERING && player.playWhenReady) {
                    bufferingSince = now
                    // The current track waits for the network: preloading the next ones would take its share.
                    prefetching.forEach { it.cancel() }; prefetching = emptyList()
                }
                else if (bufferingSince > 0) {
                    val ms = now - bufferingSince; bufferingSince = 0
                    if (ms > 3000) AppLog.w("player", "Buffered ${ms / 1000} s on ${player.currentMediaItem?.mediaId}")
                }
            }
            override fun onEvents(p: Player, events: Player.Events) {
                cpu.events += events.size()
                if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_IS_PLAYING_CHANGED)) {
                    saveQueue(player)
                }
                if (events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED)) {
                    offlineJob?.cancel()
                    if (p.playbackState == Player.STATE_BUFFERING && p.playWhenReady) offlineJob = app.scope.launch(Dispatchers.Main) { skipOffline(player) }
                }
                // After Media3 has emptied the platform queue for this change.
                if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                    main.post { session?.let { PlatformQueue.set(it, player, 50) } }
                }
                if (events.contains(Player.EVENT_TIMELINE_CHANGED) && p.isPlaying) prefetch(player)
                if (events.contains(Player.EVENT_TIMELINE_CHANGED)) shareSoon(player)
                // Only once the current track is ready: covers don't compete with its start.
                if (p.playbackState == Player.STATE_READY &&
                    events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_PLAYBACK_STATE_CHANGED)) preloadCovers(player)
            }
        })
        // A tap on the notification opens Now playing.
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).putExtra(MainActivity.OPEN_NOW_PLAYING, true)
            // Without these the running app is only brought to the front and never sees the extra.
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val sessionPlayer = object : ForwardingPlayer(player) {
            // "Next" stays in the media controls on the last track too, where it does nothing, so the buttons don't shift.
            override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon().add(Player.COMMAND_SEEK_TO_NEXT).build()
            override fun isCommandAvailable(command: Int) = command == Player.COMMAND_SEEK_TO_NEXT || super.isCommandAvailable(command)
            // Shuffle asked for from outside the app (a car, a Bluetooth remote) is the app's own, see [setShuffle].
            override fun setShuffleModeEnabled(enabled: Boolean) = setShuffle(player, enabled)
        }
        session = MediaSession.Builder(this, sessionPlayer)
            .setSessionActivity(open)
            .setBitmapLoader(CacheBitmapLoader(coverLoader))
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(s: MediaSession, c: MediaSession.ControllerInfo) =
                    MediaSession.ConnectionResult.AcceptedResultBuilder(s)
                        .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon().add(LIKE).add(SHUFFLE).add(LITE).build())
                        // The platform session (Bluetooth, system UI) gets these commands too: without the timeline Media3
                        // doesn't publish the whole queue there, and PlatformQueue puts in the tracks around the current one.
                        .apply { if (s.isMediaNotificationController(c)) setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon().remove(Player.COMMAND_GET_TIMELINE).build()) }
                        .build()
                override fun onCustomCommand(
                    s: MediaSession, c: MediaSession.ControllerInfo, command: SessionCommand, args: Bundle,
                ): ListenableFuture<SessionResult> {
                    if (command == LIKE) track(player.currentMediaItem)?.let { app.setLiked(listOf(it), !app.library.isLiked(it)) }
                    if (command == SHUFFLE) setShuffle(player, !app.prefs.shuffle.value)
                    if (command == LITE) switchFiles(player)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                override fun onMediaButtonEvent(s: MediaSession, c: MediaSession.ControllerInfo, intent: Intent): Boolean {
                    if (!app.prefs.headsetGestures.value) return false
                    @Suppress("DEPRECATION")
                    val ev = intent.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                    if (ev.keyCode != android.view.KeyEvent.KEYCODE_HEADSETHOOK && ev.keyCode != android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) return false
                    if (ev.action == android.view.KeyEvent.ACTION_DOWN && ev.repeatCount == 0) headsetPress(player)
                    return true
                }
                // Items from the controller arrive without their URI and MIME type (see Library.mediaItem); restore them.
                override fun onAddMediaItems(
                    s: MediaSession, c: MediaSession.ControllerInfo, items: MutableList<MediaItem>,
                ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(
                    items.map { it.buildUpon().setUri(it.requestMetadata.mediaUri).setMimeType(MimeTypes.AUDIO_UNKNOWN).build() }.toMutableList()
                )
            })
            .build()
        setMediaNotificationProvider(KeepForegroundProvider())
        if (player.audioSessionId != C.AUDIO_SESSION_ID_UNSET) app.audioFx.attach(player.audioSessionId)
        if (app.prefs.restoreQueue.value) restoreQueue(player)
        listenJob = trackListening(player)
        // Likes made in the app, and the catalog arriving after the session, redraw the heart too.
        likeJob = app.scope.launch(Dispatchers.Main) { combine(app.likesChanged, app.catalog) { _, _ -> }.collect { updateButtons() } }
    }

    private var likeJob: Job? = null

    /**
     * Shuffle and the heart around the playback buttons in the media controls: the system puts one
     * extra button on each side, so pause stays in the middle. Both are drawn smaller than the playback buttons.
     */
    private fun updateButtons() {
        val s = session ?: return
        val t = track(s.player.currentMediaItem)
        s.setMediaButtonPreferences(if (t == null) ImmutableList.of() else {
            val liked = app.library.isLiked(t)
            val shuffle = app.prefs.shuffle.value
            ImmutableList.of(
                CommandButton.Builder(if (shuffle) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF)
                    .setCustomIconResId(if (shuffle) R.drawable.ic_shuffle_small_on else R.drawable.ic_shuffle_small_off)
                    .setDisplayName(if (shuffle) "Shuffle off" else "Shuffle").setSessionCommand(SHUFFLE).build(),
                CommandButton.Builder(if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED)
                    .setCustomIconResId(if (liked) R.drawable.ic_heart_small else R.drawable.ic_heart_small_outline)
                    .setDisplayName(if (liked) "Unlike" else "Like").setSessionCommand(LIKE).build(),
            )
        })
    }

    private var presses = 0
    private var pressJob: Job? = null

    /** One press: play/pause; two: next track; three: previous track. */
    private fun headsetPress(player: Player) {
        presses++
        pressJob?.cancel()
        pressJob = app.scope.launch(Dispatchers.Main) {
            delay(450)
            val n = presses; presses = 0
            AppLog.d("player", "Headset button x$n")
            when (n) {
                1 -> if (player.isPlaying) player.pause() else player.resume()
                2 -> player.seekToNextMediaItem()
                else -> player.seekToPrevious()
            }
        }
    }

    /** Covers for the notification, kept decoded for the tracks around the current one, see [preloadCovers]. */
    private inner class CoverLoader : BitmapLoader {
        private val data = DataSourceBitmapLoader.Builder(this@PlaybackService).build()
        private val executor = MoreExecutors.listeningDecorator(Executors.newFixedThreadPool(2))
        private val loaded = LruCache<Uri, ListenableFuture<Bitmap>>(6)

        override fun supportsMimeType(mimeType: String) = data.supportsMimeType(mimeType)
        override fun decodeBitmap(data: ByteArray) = this.data.decodeBitmap(data)
        override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
            loaded[uri]?.takeUnless { it.isDone && runCatching { Futures.getDone(it) }.isFailure }?.let { return it }
            return executor.submit(Callable {
                BitmapFactory.decodeFile(app.covers.fetch(uri).path) ?: throw IOException("Can't decode $uri")
            }).also { loaded.put(uri, it) }
        }
        fun shutdown() = executor.shutdown()
    }
    private val coverLoader by lazy { CoverLoader() }

    /** Without this a skip from the notification shows the old cover until the new one comes from the bucket. */
    private fun preloadCovers(player: Player) {
        for (step in intArrayOf(1, -1, 2, 3)) {
            val i = player.currentMediaItemIndex + step
            if (i in 0 until player.mediaItemCount) player.getMediaItemAt(i).mediaMetadata.artworkUri?.let { coverLoader.loadBitmap(it) }
        }
    }

    private fun track(item: MediaItem?) = item?.mediaId?.let { app.catalog.value?.byId?.get(it) }

    private fun sendNowPlaying(item: MediaItem?) {
        val t = track(item) ?: return
        app.scope.launch(Dispatchers.IO) { runCatching { app.lastFm.nowPlaying(t) }.onFailure { AppLog.w("lastfm", "Now playing failed", it) } }
    }

    /** Counts a play once half the track or 4 minutes were heard (Last.fm rules; tracks under 30 s don't count). */
    private fun trackListening(player: ExoPlayer) = app.scope.launch(Dispatchers.Main) {
        var tick = 0
        var seconds = 0
        while (true) {
            delay(1000)
            // not the first minute: the start is busy anyway
            if (++seconds % 60 == 0) cpu.check(player.isPlaying)?.takeIf { seconds > 60 }?.let { AppLog.w("cpu", it); app.uploadLogs() }
            app.sleepAt.value?.let { at ->
                val left = at - System.currentTimeMillis()
                when {
                    left <= 0 -> { player.pause(); player.volume = 1f; app.sleepAt.value = null; AppLog.i("player", "Sleep timer: paused") }
                    left < 10_000 -> player.volume = left / 10_000f   // fade out over the last 10 s
                }
            }
            if (app.sleepAt.value == null && player.volume < 1f) player.volume = 1f
            if (!player.isPlaying) continue
            retriedAuth = false; skipped = 0
            // Keep the position fresh, so a killed process resumes close to where it was.
            if (++tick % 10 == 0) saveQueue(player)
            listenedMs += 1000
            val t = track(player.currentMediaItem) ?: continue
            if (counted || t.duration < 30 || listenedMs < minOf(t.duration * 500, 240_000.0)) continue
            counted = true
            val at = startedAt
            app.scope.launch(Dispatchers.IO) {
                if (app.prefs.recordHistory.value) app.history.record(t.id, at)
                app.lastFm.enqueue(t, at)
                runCatching { app.lastFm.flush() }.onFailure { AppLog.w("lastfm", "Scrobble failed, ${app.lastFm.pendingCount} pending", it) }
                if (System.currentTimeMillis() - lastHistorySync > 10 * 60_000) {
                    lastHistorySync = System.currentTimeMillis()
                    runCatching { app.history.sync(app.b2) }.onFailure { AppLog.w("sync", "History sync failed", it) }
                }
            }
        }
    }

    private fun restoreQueue(player: ExoPlayer) = app.scope.launch {
        val q = app.library.currentQueue ?: return@launch
        val catalog = app.catalog.filterNotNull().first()
        val tracks = q.ids.mapNotNull { catalog.byId[it] }
        if (tracks.isEmpty()) return@launch
        val items = app.library.mediaItems(tracks)
        // tracks deleted since are dropped, so the saved index may point elsewhere: find the current one by id
        val current = tracks.indexOfFirst { it.id == q.ids.getOrNull(q.index) }
        withContext(Dispatchers.Main) {
            if (player.mediaItemCount > 0) return@withContext
            // Not prepared here: the service is recreated on every app start, and preparing would load
            // the track (and its neighbours) each time. Play prepares it (MediaSession does that).
            player.setMediaItems(items, current.coerceAtLeast(0), if (current >= 0) q.positionMs else 0)
        }
    }

    /**
     * The queue is kept in play order, so shuffle is an edit of it: turned on, the other tracks go after the current
     * one in random order; turned off, they go back to the order they were added in ([Library.queueSource]). The
     * current track is not touched, so it doesn't stop.
     */
    private fun setShuffle(player: ExoPlayer, on: Boolean) {
        app.prefs.shuffle.set(on)
        updateButtons()
        val n = player.mediaItemCount
        val cur = player.currentMediaItemIndex
        if (n < 2) return
        val rest = (0 until n).filter { it != cur }.map { player.getMediaItemAt(it) }
        val (before, after) = if (on) emptyList<MediaItem>() to rest.shuffled() else {
            val place = app.library.queueSource.withIndex().associate { (i, id) -> id to i }
            fun placeOf(item: MediaItem) = place[item.mediaId] ?: Int.MAX_VALUE
            // A source without the current track is of another queue: nothing to go back to.
            val at = player.currentMediaItem?.let { place[it.mediaId] } ?: return
            rest.sortedBy { placeOf(it) }.partition { placeOf(it) < at }
        }
        player.removeMediaItems(cur + 1, n)
        player.removeMediaItems(0, cur)
        player.addMediaItems(0, before)
        player.addMediaItems(after)
        AppLog.d("player", "Shuffle $on: $n tracks")
    }

    /**
     * Lite streaming was turned on or off: the queue's tracks switch to the other files. The current
     * track is reloaded at the same place only if its file changes.
     */
    private fun switchFiles(player: ExoPlayer) = app.scope.launch(Dispatchers.Main) {
        val n = player.mediaItemCount
        val old = (0 until n).map { player.getMediaItemAt(it) }
        // Downloaded files are looked up for each track: too slow for the main thread with thousands of tracks.
        val items = withContext(Dispatchers.IO) {
            val downloaded = app.library.downloadedCheck()
            old.map { item -> track(item)?.let { app.library.mediaItem(it, downloaded = downloaded(it)) } ?: item }
        }
        // The queue changed meanwhile: its new tracks already have the right files.
        if (player.mediaItemCount != n || (0 until n).any { player.getMediaItemAt(it).mediaId != old[it].mediaId }) return@launch
        val changed = items.indices.filter { items[it].localConfiguration?.uri != old[it].localConfiguration?.uri }
        if (changed.isEmpty()) return@launch
        val cur = player.currentMediaItemIndex
        val pos = player.currentPosition
        player.replaceMediaItems(cur + 1, n, items.subList(cur + 1, n))
        player.replaceMediaItems(0, cur, items.subList(0, cur))
        // Alone, so the player doesn't pass through the queue's first track on the way back.
        if (cur in changed) {
            player.replaceMediaItem(cur, items[cur])
            player.seekTo(cur, pos)
        }
        AppLog.i("player", "Lite ${app.prefs.liteStreaming.value}: ${changed.size} tracks switched")
    }

    /**
     * While this phone plays, also with the app in the background: a computer that started playing the session since
     * (it wrote after this phone did; only the first track it plays names the phone as the device that stops) has the
     * phone pause, so the two don't sound at once.
     * The computer says so itself, see [Signals]; only without that connection the phone looks in the bucket every 5 s.
     * The app, once open, shows what the computer plays. On mobile data it looks once a minute: a request every 5 s
     * never lets the modem sleep, also while a downloaded track plays, and away from home the computer rarely takes over.
     */
    private suspend fun watchComputers(player: Player) = coroutineScope {
        launch {
            app.signals.all.collect { s ->
                if (s.stop == "phone") {
                    AppLog.i("handoff", "${s.by} says it plays now: paused here")
                    pauseTaken(player)
                }
                else if (s.news(Handoffs.KEY)) look(player)
            }
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        while (true) {
            delay(if (cm.isActiveNetworkMetered) 60_000 else 5000)
            if (app.signals.connected || look(player)) share(player)
        }
    }

    /** Looks in the bucket whether a computer plays now, and pauses if so; false when it could not look. */
    private suspend fun look(player: Player): Boolean {
        val h = runCatching { withContext(Dispatchers.IO) { app.handoffs.check(app.b2) } }.getOrElse { return false }
        if (h != null && h.playing && (h.from == "phone" || !app.handoffs.toldToStop(h.device)) && player.isPlaying) {
            AppLog.i("handoff", "${h.device} plays now: paused here")
            pauseTaken(player)
        }
        return true
    }

    /**
     * The player waits for a track that doesn't load: without a network, the queue goes on with the next track that is
     * on the phone. A short gap is waited out: 5 s with no network at all, over 10 s when there is one but loading keeps
     * failing. With nothing to play further on, the player goes on waiting.
     */
    private suspend fun skipOffline(player: ExoPlayer) {
        val cm = getSystemService(ConnectivityManager::class.java)
        val since = SystemClock.elapsedRealtime()
        do delay(5000) while (!app.prefs.skipOffline.value || (cm.activeNetwork != null && NetworkPatience.failedAt < since + 10_000))
        val n = player.mediaItemCount
        val cur = player.currentMediaItemIndex
        val queue = (0 until n).map { player.getMediaItemAt(it) }
        val stopAfter = app.stopAfterId.value
        val album = app.sleepAfterAlbum.value
        // The current track too: it may have been downloaded since it was queued.
        val order = when {
            app.sleepAfterTracks.value == 0 -> listOf(cur)
            player.repeatMode == Player.REPEAT_MODE_ALL -> (cur until n) + (0 until cur)
            else -> (cur until n).toList()
        }
        // Checking the files is too slow for the main thread, see switchFiles. A change of the queue meanwhile cancels this.
        val (i, item) = withContext(Dispatchers.IO) {
            val downloaded = app.library.downloadedCheck()
            for (i in order) {
                val t = track(queue[i]) ?: continue
                if (album != null && t.album.id != album) break   // the sleep timer stops here
                val item = app.library.offlineItem(t, downloaded(t))
                if (item != null && (i != cur || item.localConfiguration?.uri != queue[i].localConfiguration?.uri)) return@withContext i to item
                if (t.id == stopAfter) break
            }
            null
        } ?: return
        AppLog.i("player", "Offline: from ${queue[cur].mediaId} on to ${item.mediaId}")
        val pos = if (i == cur) player.currentPosition else 0
        // It may have been queued before it was downloaded.
        if (item.localConfiguration?.uri != queue[i].localConfiguration?.uri) player.replaceMediaItem(i, item)
        player.seekTo(i, pos)
    }

    private var shareJob: Job? = null

    /** After a seek or an edit of the queue; several in a row are written once. */
    private fun shareSoon(player: Player) {
        shareJob?.cancel()
        shareJob = app.scope.launch(Dispatchers.Main) { delay(1000); share(player) }
    }

    /** Has the shared queue say what plays here when it doesn't, so that the computers show and take over the right spot. */
    private fun share(player: Player) {
        if (!player.isPlaying || !app.handoffs.behind(player.upcomingIds(), player.currentPosition)) return
        app.handoffs.write(app.b2, player.playedIds(), player.upcomingIds(), player.currentPosition, true,
            onTaken = { app.scope.launch(Dispatchers.Main) { pauseTaken(player) } })
    }

    /** A computer plays the session now: this phone pauses, without writing that over its play. */
    private fun pauseTaken(player: Player) {
        if (!player.playWhenReady) return
        app.handoffs.quiet = true
        player.pause()
    }

    /** Debounced: remembers the queue and position so it survives app restarts. */
    private fun saveQueue(player: Player) {
        saveJob?.cancel()
        saveJob = app.scope.launch(Dispatchers.Main) {
            delay(500)
            val ids = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
            val q = SavedQueue("", ids, player.currentMediaItemIndex, player.currentPosition)
            withContext(Dispatchers.IO) { app.library.currentQueue = if (ids.isEmpty()) null else q }
        }
    }

    /** Downloads the next tracks of the queue into the cache, so a weak network does not stall playback. */
    private fun prefetch(player: Player) {
        prefetching.forEach { it.cancel() }
        val tl = player.currentTimeline
        if (tl.isEmpty) return
        val specs = ArrayList<DataSpec>()
        var i = player.currentMediaItemIndex
        for (n in 0 until app.prefs.prefetchCount.value) {
            if (i == C.INDEX_UNSET) break
            i = tl.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, false)
            if (i == C.INDEX_UNSET) break
            val item = player.getMediaItemAt(i)
            val uri = item.localConfiguration?.uri?.takeIf { it.scheme == "b2" } ?: continue
            specs.add(prefetchSpec(uri, track(item)))
        }
        val writers = specs.distinct().associateWith { spec -> CacheWriter(app.cachedB2Factory.createDataSource(), spec, null, null) }
        prefetching = writers.values.toList()
        // A failed track is tried again a few times, from where it stopped: else it stays unloaded until the track changes.
        if (writers.isNotEmpty()) prefetchExecutor.execute {
            for ((spec, w) in writers) for (attempt in 1..3) {
                if (w !in prefetching) return@execute
                val error = runCatching { w.cache() }.exceptionOrNull() ?: break
                if (w !in prefetching) return@execute
                AppLog.w("player", "Preload of ${spec.uri.lastPathSegment} failed, attempt $attempt", error)
                Thread.sleep(5000)
            }
        }
    }

    /**
     * The whole file, or for a CUE track only its share of the album image (estimated from the
     * times, with a margin), so preloading one track does not download a 200 MB album file.
     */
    private fun prefetchSpec(uri: android.net.Uri, t: Track?): DataSpec {
        val start = t?.start ?: return DataSpec(uri)
        val total = t.album.tracks.filter { it.path == t.path }.maxOf { (it.start ?: 0.0) + it.duration }
        val size = if (Library.isLite(uri)) t.liteSize else t.size
        if (total <= 0 || size <= 0) return DataSpec(uri)
        val margin = 1L shl 20
        val from = (size * (start / total)).toLong() - margin
        val length = (size * (t.duration / total)).toLong() + 2 * margin
        val pos = from.coerceAtLeast(0)
        return DataSpec.Builder().setUri(uri).setPosition(pos).setLength(minOf(length, size - pos)).build()
    }

    private companion object {
        const val BUFFER = 48 shl 20
        val LIKE = SessionCommand("dev.buyolitsez.b2player.LIKE", Bundle.EMPTY)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    // Stay in the foreground while paused, so the notification stays in the shade. Media3 leaves the
    // foreground 10 min after a pause, and soon after that the system stops the service and the
    // notification goes with it. Swiping the app away from recents still stops a paused player.
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        cpu.notifications++
        super.onUpdateNotification(session, startInForegroundRequired || session.player.mediaItemCount > 0)
    }

    // A cover that loads after the notification was built comes back through Media3's own callback,
    // which leaves the foreground once the pause is over 10 min old. While paused, rebuild through
    // onUpdateNotification instead: the cover is cached by then.
    private inner class KeepForegroundProvider : MediaNotification.Provider {
        private val default = DefaultMediaNotificationProvider(this@PlaybackService).apply { setSmallIcon(R.drawable.ic_notification) }
        override fun createNotification(
            session: MediaSession, buttons: ImmutableList<CommandButton>,
            actions: MediaNotification.ActionFactory, callback: MediaNotification.Provider.Callback,
        ) = default.createNotification(session, buttons, actions) { n ->
            if (session.player.playWhenReady) callback.onNotificationChanged(n) else onUpdateNotification(session, true)
        }
        override fun handleCustomCommand(session: MediaSession, action: String, extras: Bundle) =
            default.handleCustomCommand(session, action, extras)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        // Play stays on at the end of the queue and after an error, with nothing playing.
        if (p == null || !p.playWhenReady || p.playbackState == Player.STATE_ENDED || p.playbackState == Player.STATE_IDLE) stopSelf()
    }

    override fun onDestroy() {
        listenJob?.cancel()
        watchJob?.cancel()
        offlineJob?.cancel()
        likeJob?.cancel()
        app.audioFx.release()
        prefetching.forEach { it.cancel() }; prefetching = emptyList()
        prefetchExecutor.shutdown()
        session?.run { player.release(); release() }
        session = null
        coverLoader.shutdown()
        super.onDestroy()
    }

}

/**
 * The app's own CPU time, checked once a minute: a minute with more than a third of a core is logged as a warning with
 * the busiest threads and what the player and its notification did, and the log goes to the bucket. For a drain like
 * the night of 18.12, when the app used the most CPU for hours after the music stopped and the log said nothing.
 */
private class CpuWatch {
    var events = 0
    var notifications = 0
    private var at = SystemClock.elapsedRealtime()
    private var used = Process.getElapsedCpuTime()
    private var threads = threadTimes()

    /** The warning, if the minute since the last check was a busy one. */
    fun check(playing: Boolean): String? {
        val now = SystemClock.elapsedRealtime()
        val ms = Process.getElapsedCpuTime() - used
        val t = threadTimes()
        val busy = ms * 3 > now - at
        val text = if (!busy) null else {
            val top = t.entries.map { (k, v) -> k.substringAfter(' ') to v - (threads[k] ?: 0) }.sortedByDescending { it.second }.take(4)
            "${ms / 1000} s of CPU in ${(now - at) / 1000} s, ${if (playing) "playing" else "not playing"}: " +
                top.joinToString { "${it.first} ${it.second / 1000.0} s" } + "; $events player events, $notifications notification updates"
        }
        at = now; used += ms; threads = t; events = 0; notifications = 0
        return text
    }

    /** CPU ms of each thread of the app by "tid name", from /proc. */
    private fun threadTimes(): Map<String, Long> {
        val tick = 1000 / Os.sysconf(OsConstants._SC_CLK_TCK)
        return File("/proc/self/task").listFiles().orEmpty().mapNotNull { dir ->
            val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: return@mapNotNull null
            val f = stat.substringAfterLast(") ").split(' ')
            "${dir.name} ${stat.substringAfter('(').substringBeforeLast(')')}" to (f[11].toLong() + f[12].toLong()) * tick
        }.toMap()
    }
}

/** Turns shuffle on or off, from the app and from the media controls; see PlaybackService.setShuffle. */
val SHUFFLE = SessionCommand("dev.buyolitsez.b2player.SHUFFLE", Bundle.EMPTY)

/** Lite streaming was turned on or off, see [Prefs.liteStreaming]. */
val LITE = SessionCommand("dev.buyolitsez.b2player.LITE", Bundle.EMPTY)

/**
 * A lost network is waited out for about ten minutes, a retry every 5 s, so playback goes on by itself when it is
 * back; ExoPlayer gives up after three tries. So is a busy B2 ([busy]). Other answers from B2 (401, 404) fail at
 * once: waiting doesn't change them.
 */
@UnstableApi
private object NetworkPatience : DefaultLoadErrorHandlingPolicy(120) {
    /** When a track last failed to load for the network, by [SystemClock.elapsedRealtime]. */
    @Volatile var failedAt = 0L

    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        if (isNetworkError(info.exception)) failedAt = SystemClock.elapsedRealtime()
        return if (info.exception is HttpDataSource.InvalidResponseCodeException && !busy(info.exception)) C.TIME_UNSET
            else super.getRetryDelayMsFor(info)
    }
}

/** B2 answers 500 or 503 when it is busy, and asks to try again later; 408 and 429 pass the same way. */
@UnstableApi
private fun busy(e: Throwable?) = (e as? HttpDataSource.InvalidResponseCodeException)?.responseCode
    ?.let { it >= 500 || it == 408 || it == 429 } == true

/**
 * Replaces ExoPlayer's analytics, which nothing here listens to. It keeps the last event of each kind with the
 * timeline of that moment, so an event that doesn't come again (shuffle turned on) keeps an old queue in memory:
 * ≈40 MB for the whole library, and the third shuffle of it in a row ran out of memory.
 */
@UnstableApi
private object NoAnalytics : AnalyticsCollector {
    override fun addListener(listener: AnalyticsListener) {}
    override fun removeListener(listener: AnalyticsListener) {}
    override fun setPlayer(player: Player, looper: Looper) {}
    override fun release() {}
    override fun updateMediaPeriodQueueInfo(queue: List<MediaSource.MediaPeriodId>, readingPeriod: MediaSource.MediaPeriodId?) {}
    override fun notifySeekStarted() {}
    override fun onRendererReadyChanged(rendererIndex: Int, rendererTrackType: Int, isRendererReady: Boolean) {}
    override fun onAudioEnabled(counters: DecoderCounters) {}
    override fun onAudioDecoderInitialized(decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {}
    override fun onAudioInputFormatChanged(format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {}
    override fun onAudioPositionAdvancing(playoutStartSystemTimeMs: Long) {}
    override fun onAudioUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {}
    override fun onAudioDecoderReleased(decoderName: String) {}
    override fun onAudioDisabled(counters: DecoderCounters) {}
    override fun onAudioSinkError(audioSinkError: Exception) {}
    override fun onAudioCodecError(audioCodecError: Exception) {}
    override fun onAudioTrackInitialized(audioTrackConfig: AudioSink.AudioTrackConfig) {}
    override fun onAudioTrackReleased(audioTrackConfig: AudioSink.AudioTrackConfig) {}
    override fun onVideoEnabled(counters: DecoderCounters) {}
    override fun onVideoDecoderInitialized(decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {}
    override fun onVideoInputFormatChanged(format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {}
    override fun onDroppedFrames(count: Int, elapsedMs: Long) {}
    override fun onVideoDecoderReleased(decoderName: String) {}
    override fun onVideoDisabled(counters: DecoderCounters) {}
    override fun onRenderedFirstFrame(output: Any, renderTimeMs: Long) {}
    override fun onVideoFrameProcessingOffset(totalProcessingOffsetUs: Long, frameCount: Int) {}
    override fun onVideoCodecError(videoCodecError: Exception) {}
    override fun onDroppedSeeksWhileScrubbing(droppedSeeks: Int) {}
    override fun onBandwidthSample(elapsedMs: Int, bytesTransferred: Long, bitrateEstimate: Long) {}
}

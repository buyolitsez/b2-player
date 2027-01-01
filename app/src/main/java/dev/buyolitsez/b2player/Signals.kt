package dev.buyolitsez.b2player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** [by] wrote [file] of the bucket, or plays now and has the device [stop] stop. All empty: connected, anything may have changed before. */
class Signal(val by: String = "", val file: String = "", val stop: String = "") {
    /** Something another device did with [key], or may have. */
    fun news(key: String) = by != "phone" && stop.isEmpty() && (file.isEmpty() || file == key)
}

/**
 * What the players tell each other at once, over an ntfy server: which file of the bucket one of them changed, and which one
 * stops as another plays. The files stay in the bucket; whoever is not [connected] looks there from time to time instead.
 * state/signal.json says where the server is: {"url", "topic", "token"}.
 */
class Signals(private val app: App) {
    @Volatile var connected = false
        private set

    @Volatile private var server: JSONObject? = null
    /** Files changed here that the others were not told of: they are once connected again. */
    private val untold: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun open(path: String): HttpURLConnection {
        val s = server ?: JSONObject((app.b2.fetchOrNull(KEY) ?: throw IOException("No $KEY")).decodeToString()).also { server = it }
        val c = URL("${s.getString("url")}/${s.getString("topic")}$path").openConnection() as HttpURLConnection
        c.setRequestProperty("Authorization", "Bearer ${s.getString("token")}")
        c.connectTimeout = 10_000
        return c
    }

    /** Connected only while collected: with the app on the screen, or while it plays. */
    val all: Flow<Signal> = callbackFlow {
        var c: HttpURLConnection? = null
        val reader = thread(name = "signals") {
            while (!isClosedForSend) {
                runCatching {
                    c = open("/json").apply { readTimeout = 75_000 }  // the server says something every 55 s
                    c!!.inputStream.bufferedReader().forEachLine { line ->
                        val e = JSONObject(line)
                        when (e.getString("event")) {
                            "open" -> { connected = true; trySend(Signal()); untold.toList().forEach { untold -= it; changed(it) } }
                            "message" -> JSONObject(e.getString("message")).let { trySend(Signal(it.optString("by"), it.optString("file"), it.optString("stop"))) }
                        }
                    }
                }.onFailure { if (!isClosedForSend) { server = null; AppLog.d("signals", "Not connected: $it") } }
                connected = false
                try { Thread.sleep(30_000) } catch (_: InterruptedException) { }
            }
        }
        awaitClose {
            reader.interrupt()
            thread { runCatching { c?.disconnect() } }  // not on the main thread; ends the read
        }
    }.shareIn(app.scope, SharingStarted.WhileSubscribed(5000))

    fun changed(file: String) = send(JSONObject().put("file", file))
    fun stop(device: String) = send(JSONObject().put("stop", device))

    private fun send(message: JSONObject) {
        app.scope.launch(Dispatchers.IO) {
            runCatching {
                val c = open("")
                c.requestMethod = "POST"; c.doOutput = true; c.readTimeout = 10_000
                c.outputStream.use { it.write(message.put("by", "phone").toString().toByteArray()) }
                if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
                c.inputStream.close()
            }.onFailure {
                AppLog.d("signals", "Not sent: $it")
                message.optString("file").ifEmpty { null }?.let(untold::add)
            }
        }
    }

    companion object {
        const val KEY = "state/signal.json"
        const val CATALOG = "catalog.json.gz"
        /** What the app syncs while it is on the screen. */
        val SYNCED = listOf(CATALOG, "state/renames.tsv", Library.LIKES, Ratings.KEY, Playlists.KEY, Obsessions.KEY)
    }
}

package app.kultr.core.connect

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import kotlin.random.Random

/** Does [work] after a while, unless cancelled before. */
internal fun CoroutineScope.after(ms: Long, work: () -> Unit): Job = launch {
    delay(ms)
    work()
}

/**
 * A connection to one room at Kultr's messenger (relay/ in the Kultr
 * repository), kept up while it is wanted: it comes back by itself after a
 * dropout, slower each time while the messenger can't be reached.
 *
 * Everything here happens on [scope]'s one thread.
 */
class MessengerLine(
    private val http: OkHttpClient,
    private val address: String,
    val room: String,
    private val scope: CoroutineScope,
    private val events: Events,
) {
    interface Events {
        /** Connected, also after a dropout. [others] are the connections already in the room. */
        fun onOpen(others: List<String>) {}
        fun onMessage(from: String, message: String) {}
        fun onJoined(connection: String) {}
        fun onLeft(connection: String) {}

        /** Dropped, or couldn't connect; it keeps trying. */
        fun onDown() {}
    }

    @Serializable
    private class News(
        val you: String? = null,
        val peers: List<String>? = null,
        val joined: String? = null,
        val left: String? = null,
        val from: String? = null,
        val m: String? = null,
    )

    @Serializable
    private class Parcel(val m: String, val to: String? = null)

    private var socket: WebSocket? = null
    private var wanted = true
    private var wait = FIRST_WAIT
    private var retry: Job? = null
    private var ping: Job? = null
    private var pong: Job? = null

    var isOpen = false
        private set

    init {
        connect()
    }

    /** Passes [message] on to everyone else in the room, or to one connection. False when not connected. */
    fun send(message: String, to: String? = null): Boolean =
        isOpen && socket?.send(json.encodeToString(Parcel.serializer(), Parcel(message, to))) == true

    /** Hangs up, for good or until [resume]. */
    fun close() {
        wanted = false
        forget()
    }

    /** Tries again at once instead of waiting its turn; checks a line that only looks alive. */
    fun resume() {
        wanted = true
        if (isOpen) {
            check()
        } else if (socket == null) {
            wait = FIRST_WAIT
            connect()
        }
    }

    private fun connect() {
        retry?.cancel()
        val request = Request.Builder().url("$address/v1/room/$room").header("User-Agent", "Kultr").build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            /** Only what the connection in use says counts. */
            private fun here(webSocket: WebSocket, work: () -> Unit) {
                scope.launch { if (socket === webSocket) work() }
            }

            override fun onMessage(webSocket: WebSocket, text: String) = here(webSocket) { read(text) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = here(webSocket, ::dropped)
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = here(webSocket, ::dropped)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = here(webSocket, ::dropped)
        })
        // The first thing the messenger says is who is there; if that doesn't come, this is no line.
        pong = scope.after(OPEN_MS, ::dropped)
    }

    private fun read(text: String) {
        if (text == "pong") {
            pong?.cancel()
            return
        }
        val news = runCatching { json.decodeFromString(News.serializer(), text) }.getOrNull() ?: return
        when {
            news.you != null -> {
                pong?.cancel()
                wait = FIRST_WAIT
                isOpen = true
                ping?.cancel()
                ping = scope.launch {
                    while (true) {
                        delay(PING_MS)
                        check()
                    }
                }
                events.onOpen(news.peers.orEmpty())
            }
            news.from != null && news.m != null -> events.onMessage(news.from, news.m)
            news.joined != null -> events.onJoined(news.joined)
            news.left != null -> events.onLeft(news.left)
        }
    }

    private fun check() {
        if (!isOpen) return
        socket?.send("ping")
        pong?.cancel()
        pong = scope.after(PONG_MS, ::dropped)
    }

    private fun dropped() {
        forget()
        if (!wanted) return
        events.onDown()
        if (!wanted || socket != null) return
        // Not all at the same moment after the messenger was away.
        val pause = (wait * Random.nextDouble(0.75, 1.25)).toLong()
        wait = (wait * 2).coerceAtMost(LONGEST_WAIT)
        retry = scope.after(pause, ::connect)
    }

    private fun forget() {
        retry?.cancel()
        ping?.cancel()
        val waiting = pong
        pong = null
        isOpen = false
        val old = socket
        socket = null
        old?.close(1000, null)
        // Last: this may be what is running right now.
        waiting?.cancel()
    }

    companion object {
        const val ADDRESS = "wss://kultr-messenger.evropiani.workers.dev"
        private const val PING_MS = 45_000L
        private const val PONG_MS = 10_000L
        private const val OPEN_MS = 15_000L
        private const val FIRST_WAIT = 1_000L
        private const val LONGEST_WAIT = 300_000L
        private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    }
}

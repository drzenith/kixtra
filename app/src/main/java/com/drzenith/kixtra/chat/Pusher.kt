package com.drzenith.kixtra.chat

import android.util.Log
import com.drzenith.kixtra.net.Http
import com.drzenith.kixtra.net.KickApi
import com.drzenith.kixtra.net.l
import com.drzenith.kixtra.net.obj
import com.drzenith.kixtra.net.s
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Handles one Pusher event: its name (e.g. "App\Events\ChatMessageEvent") and data, if any. */
typealias PusherHandler = (event: String, data: JsonObject?) -> Unit

/**
 * One socket to Kick's public Pusher app per channel, shared by live chat and stream events
 * (each subscribes to its own topics). Handles pings, reconnects, a watchdog for silent drops and
 * Kick rotating its app key. Get one with [acquire]; [release] closes it when the last user is done.
 */
class PusherSocket private constructor(private val channelId: Long, private val scope: CoroutineScope) {
    private val tag = "Pusher"
    private val topics = ConcurrentHashMap<String, CopyOnWriteArrayList<PusherHandler>>()
    private val _subscribed = MutableStateFlow<Set<String>>(emptySet())

    /** Topics Pusher has confirmed; empty while (re)connecting. */
    val subscribed: StateFlow<Set<String>> = _subscribed

    private var users = 0
    @Volatile private var socket: WebSocket? = null
    private var config: KickApi.PusherConfig? = null
    private var job: Job? = null
    @Volatile private var lastEventAt = 0L
    @Volatile private var closed = false

    /** Starts delivering [topic]'s events to [handler]; returns a call that stops it. */
    fun subscribe(topic: String, handler: PusherHandler): () -> Unit {
        val list = topics.getOrPut(topic) { CopyOnWriteArrayList() }
        list += handler
        if (list.size == 1) send(topic, subscribe = true)
        return {
            list -= handler
            if (list.isEmpty() && topics.remove(topic, list)) {
                send(topic, subscribe = false)
                _subscribed.update { it - topic }
            }
        }
    }

    private fun send(topic: String, subscribe: Boolean) {
        val event = if (subscribe) "pusher:subscribe" else "pusher:unsubscribe"
        socket?.send("""{"event":"$event","data":{"auth":"","channel":"$topic"}}""")
    }

    private fun start() {
        job = scope.launch {
            config = KickApi.pusherConfig(channelId)
            connect()
            // Watchdog: Pusher sends at least a ping every ~2 minutes. Silence means the
            // connection died without telling us; force a reconnect.
            while (isActive && !closed) {
                delay(10_000)
                if (System.currentTimeMillis() - lastEventAt > 150_000) {
                    Log.w(tag, "socket silent, reconnecting")
                    socket?.cancel()
                }
            }
        }
    }

    private fun connect() {
        if (closed) return
        lastEventAt = System.currentTimeMillis()
        val cfg = config ?: KickApi.FALLBACK_PUSHER
        val url = "wss://ws-${cfg.cluster}.pusher.com/app/${cfg.key}?protocol=7&client=js&version=8.4.0&flash=false"
        val req = Request.Builder().url(url).header("Origin", "https://kick.com").header("User-Agent", Http.BROWSER_UA).build()
        socket = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = handle(webSocket, text)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(tag, "socket failure: $t")
                retry(webSocket)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = retry(webSocket)
        })
    }

    private fun retry(ws: WebSocket) {
        if (ws !== socket) return // an old socket finishing after a reconnect
        _subscribed.value = emptySet()
        if (closed) return
        scope.launch {
            delay(3_000)
            if (ws === socket) connect()
        }
    }

    private fun handle(ws: WebSocket, text: String) {
        lastEventAt = System.currentTimeMillis()
        val o = runCatching { Http.json.parseToJsonElement(text).obj() }.getOrNull() ?: return
        val event = o.s("event") ?: return
        // Pusher sends data as a JSON string; parse it once for every handler.
        val data = o["data"].obj() ?: runCatching { Http.json.parseToJsonElement(o.s("data") ?: "").obj() }.getOrNull()
        when (event) {
            "pusher:connection_established" -> topics.keys.forEach { send(it, subscribe = true) }
            "pusher_internal:subscription_succeeded" -> o.s("channel")?.let { t -> _subscribed.update { it + t } }
            "pusher:ping" -> ws.send("""{"event":"pusher:pong","data":{}}""")
            "pusher:error" -> if ((data.l("code") ?: 0) in 4000..4099) {
                // Kick rotated its Pusher app; ask again and reconnect.
                scope.launch {
                    config = KickApi.pusherConfig(channelId)
                    ws.close(1000, null)
                }
            }
            else -> o.s("channel")?.let { topics[it] }?.forEach { it(event, data) }
        }
    }

    companion object {
        /** WebSocket client with keep-alive pings, so a dead connection is detected. */
        private val wsClient by lazy {
            Http.client.newBuilder().pingInterval(25, java.util.concurrent.TimeUnit.SECONDS).build()
        }

        private val open = HashMap<Long, PusherSocket>()

        /** The channel's socket, opened if needed. Call from the main thread. */
        fun acquire(channelId: Long, scope: CoroutineScope): PusherSocket =
            open.getOrPut(channelId) { PusherSocket(channelId, scope).also { it.start() } }.also { it.users++ }

        fun release(socket: PusherSocket) {
            if (--socket.users > 0) return
            open.remove(socket.channelId)
            socket.closed = true
            socket.job?.cancel()
            socket.socket?.close(1000, null)
            socket.socket = null
        }
    }
}

package com.drzenith.kixtra.chat

import android.util.Log
import com.drzenith.kixtra.net.Http
import com.drzenith.kixtra.net.KickApi
import com.drzenith.kixtra.net.obj
import com.drzenith.kixtra.net.s
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Listens to a channel's public Pusher events (independent of chat, which may be off or a
 * replay): the stream stopping, and the streamer raiding (Kick "hosting") another channel.
 */
class StreamEvents(
    private val channelId: Long,
    private val chatroomId: Long?,
    private val ownSlug: String,
    private val scope: CoroutineScope,
    private val onStreamStopped: () -> Unit,
    private val onRaid: (slug: String) -> Unit,
) {
    private val tag = "StreamEvents"
    private var socket: WebSocket? = null
    @Volatile private var stopped = false
    private var job: Job? = null
    private var config: KickApi.PusherConfig? = null

    fun start() {
        job = scope.launch {
            config = runCatching { KickApi.pusherConfig(channelId) }.getOrNull()
            connect()
        }
    }

    fun stop() {
        stopped = true
        job?.cancel()
        socket?.close(1000, null)
        socket = null
    }

    private fun connect() {
        if (stopped) return
        val cfg = config ?: KickApi.FALLBACK_PUSHER
        val url = "wss://ws-${cfg.cluster}.pusher.com/app/${cfg.key}?protocol=7&client=js&version=8.4.0&flash=false"
        val req = Request.Builder().url(url).header("Origin", "https://kick.com").header("User-Agent", Http.BROWSER_UA).build()
        socket = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = handle(webSocket, text)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = retry()
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = retry()
        })
    }

    private fun retry() {
        if (stopped) return
        scope.launch {
            delay(5_000)
            connect()
        }
    }

    private fun handle(ws: WebSocket, text: String) {
        val o = runCatching { Http.json.parseToJsonElement(text).obj() }.getOrNull() ?: return
        val event = o.s("event") ?: return
        when {
            event == "pusher:connection_established" -> {
                val channels = listOfNotNull("channel.$channelId", "channel_$channelId", chatroomId?.let { "chatrooms.$it.v2" })
                channels.forEach { ws.send("""{"event":"pusher:subscribe","data":{"auth":"","channel":"$it"}}""") }
            }
            event == "pusher:ping" -> ws.send("""{"event":"pusher:pong","data":{}}""")
            event.endsWith("StopStreamBroadcast") -> {
                Log.i(tag, "stream stopped")
                onStreamStopped()
            }
            event.endsWith("ChatMoveToSupportedChannelEvent") -> {
                val data = o["data"].obj() ?: runCatching { Http.json.parseToJsonElement(o.s("data") ?: "").obj() }.getOrNull()
                val target = data?.let { raidTarget(it) }
                Log.i(tag, "raid -> $target")
                if (target != null) onRaid(target)
            }
        }
    }

    /** The raided channel: hosted.slug, else a top-level slug, else any other channel's slug. */
    private fun raidTarget(d: JsonObject): String? {
        fun ok(s: String?) = s?.takeIf { it.isNotBlank() && !it.equals(ownSlug, true) }
        ok(d["hosted"].obj()?.s("slug"))?.let { return it }
        ok(d.s("slug"))?.let { return it }
        ok(d["target"].obj()?.s("slug"))?.let { return it }
        val found = mutableListOf<String>()
        fun walk(e: JsonElement?) {
            when (e) {
                is JsonObject -> e.forEach { (k, v) ->
                    if (k == "slug" && v is JsonPrimitive && v.isString) found += v.content else walk(v)
                }
                is JsonArray -> e.forEach { walk(it) }
                else -> {}
            }
        }
        walk(d)
        return found.firstNotNullOfOrNull { ok(it) }
    }
}

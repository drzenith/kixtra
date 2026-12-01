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
import kotlinx.serialization.json.JsonObject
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
        socket = openPusher(config, object : WebSocketListener() {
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

    /**
     * The raided channel. Kick sends {"channel":{…raider…},"slug":"target","hosted":{"slug":"target",…}}
     * on channel.{id} (seen Dec 2026).
     */
    private fun raidTarget(d: JsonObject): String? =
        (d["hosted"].obj()?.s("slug") ?: d.s("slug"))?.takeIf { it.isNotBlank() && !it.equals(ownSlug, true) }
}

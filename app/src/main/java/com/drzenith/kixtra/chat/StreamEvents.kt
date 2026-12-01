package com.drzenith.kixtra.chat

import android.util.Log
import com.drzenith.kixtra.net.obj
import com.drzenith.kixtra.net.s
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonObject

/**
 * Listens to a channel's public Pusher events on channel.{id} (independent of chat, which may be
 * off or a replay): the stream stopping, and the streamer raiding (Kick "hosting") another
 * channel. Shares the channel's socket with live chat.
 */
class StreamEvents(
    private val channelId: Long,
    private val ownSlug: String,
    private val scope: CoroutineScope,
    private val onStreamStopped: () -> Unit,
    private val onRaid: (slug: String) -> Unit,
) {
    private val tag = "StreamEvents"
    private var socket: PusherSocket? = null
    private var unsubscribe: (() -> Unit)? = null

    fun start() {
        val sock = PusherSocket.acquire(channelId, scope)
        socket = sock
        unsubscribe = sock.subscribe("channel.$channelId") { event, data ->
            when {
                event.endsWith("StopStreamBroadcast") -> {
                    Log.i(tag, "stream stopped")
                    onStreamStopped()
                }
                event.endsWith("ChatMoveToSupportedChannelEvent") -> {
                    val target = data?.let { raidTarget(it) }
                    Log.i(tag, "raid -> $target")
                    if (target != null) onRaid(target)
                }
            }
        }
    }

    fun stop() {
        unsubscribe?.invoke()
        unsubscribe = null
        socket?.let { PusherSocket.release(it) }
        socket = null
    }

    /**
     * The raided channel. Kick sends {"channel":{…raider…},"slug":"target","hosted":{"slug":"target",…}}
     * on channel.{id} (seen Dec 2026).
     */
    private fun raidTarget(d: JsonObject): String? =
        (d["hosted"].obj()?.s("slug") ?: d.s("slug"))?.takeIf { it.isNotBlank() && !it.equals(ownSlug, true) }
}

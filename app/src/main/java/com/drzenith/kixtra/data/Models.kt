package com.drzenith.kixtra.data

data class Channel(
    val id: Long,
    val slug: String,
    val username: String,
    val avatar: String?,
    val bio: String?,
    val followers: Long,
    val verified: Boolean,
    val chatroomId: Long?,
    val live: LiveInfo?,
    /** When the channel was last live (epoch ms); filled in by the Following list. */
    val lastLiveMs: Long? = null,
)

data class LiveInfo(
    /** Kick's id for this stream, which is also its video's id (live and after it ends). */
    val id: String?,
    val title: String,
    val viewers: Long,
    val category: String?,
    val thumbnail: String?,
    val startTime: String?,
    /** The plain (low-latency) live stream. */
    val playbackUrl: String?,
)

/** A live stream in a list (browse, search, category). */
data class StreamItem(
    val slug: String,
    val username: String,
    val title: String,
    val viewers: Long,
    val category: String?,
    val thumbnail: String?,
    val avatar: String?,
    val language: String? = null,
    val mature: Boolean = false,
    /** When the stream started (for the uptime badge). */
    val startTime: String? = null,
    /** The stream's (= its video's) id: links it to your saved spot in it. */
    val streamId: String? = null,
)

data class Clip(
    val id: String,
    val title: String,
    val url: String?,
    val thumbnail: String?,
    val durationMs: Long,
    val views: Long,
    val createdAt: String?,
    val category: String?,
    val channelId: Long,
    val channelSlug: String,
    val channelName: String,
    val channelAvatar: String?,
)

data class Category(
    val id: Long,
    val name: String,
    val slug: String,
    val viewers: Long,
    val banner: String?,
)

data class ChannelHit(
    val slug: String,
    val username: String,
    val avatar: String?,
    val isLive: Boolean,
    val verified: Boolean,
)

data class SearchResults(
    val channels: List<ChannelHit>,
    val streams: List<StreamItem>,
    val categories: List<Category>,
)

/**
 * A stream's video: the growing recording while it's live ([isLive]), the VOD afterwards. Kick
 * uses one id for both, so a resume spot carries over from live to VOD.
 */
data class Video(
    val id: String,
    val title: String,
    val durationMs: Long,
    val isLive: Boolean,
    val thumbnail: String?,
    val startTime: String?,
    /** The stream's viewer count (Kick's videos list gives this, not VOD views). */
    val viewers: Long,
    val category: String?,
)

data class Page<T>(val items: List<T>, val next: String?)

/** The (still growing) video of the stream this channel is live with right now, if known. */
fun Channel.liveVideo(): Video? {
    val l = live ?: return null
    return Video(
        id = l.id ?: return null,
        title = l.title,
        durationMs = 0,
        isLive = true,
        thumbnail = l.thumbnail,
        startTime = l.startTime,
        viewers = l.viewers,
        category = l.category,
    )
}

data class FollowedChannel(val slug: String, val username: String, val avatar: String?)

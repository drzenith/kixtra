package com.drzenith.kixtra.net

import android.util.Log
import com.drzenith.kixtra.data.Category
import com.drzenith.kixtra.data.Channel
import com.drzenith.kixtra.data.ChannelHit
import com.drzenith.kixtra.data.Clip
import com.drzenith.kixtra.data.LiveInfo
import com.drzenith.kixtra.data.Page
import com.drzenith.kixtra.data.SearchResults
import com.drzenith.kixtra.data.StreamItem
import com.drzenith.kixtra.data.Video
import kotlinx.serialization.json.JsonObject
import java.net.URLEncoder
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Kick's undocumented endpoints, as used by kick.com, its app, yt-dlp, streamlink and other
 * open-source clients. Everything is parsed leniently.
 */
object KickApi {
    private const val TAG = "KickApi"
    private const val PLAYBACK_BODY =
        """{"video_player":{"player":{}},"video_session":{},"user_session":{"non_personalised_ads":true}}"""

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // ---------- Channels ----------

    /**
     * Channel info from kick.com's channel endpoint (profile, chatroom, viewers, the plain live
     * stream). If it says live, the web API confirms it and gives the stream's id (which is also
     * its video's id); if the web API says the stream is over, it's treated as offline.
     */
    suspend fun channel(slug: String): Channel {
        val o = Http.getJson("https://kick.com/api/v2/channels/${enc(slug.lowercase())}").obj()
            ?: throw ApiException(0, "Bad channel response")
        val ch = parseChannel(o, slug)
        val live = ch.live ?: return ch
        val web = runCatching { liveStream(ch.slug) }
            .onFailure { Log.w(TAG, "web livestream failed: $it") }
        return web.fold(
            onSuccess = { s ->
                if (s == null) ch.copy(live = null)
                // The web API's thumbnail is the live picture (kick.com's channel one doesn't load).
                else ch.copy(live = live.copy(id = s.id, thumbnail = s.thumbnail ?: live.thumbnail, startTime = s.startTime ?: live.startTime))
            },
            onFailure = { ch }, // web API unreachable: go by kick.com (no stream id)
        )
    }

    private fun parseChannel(o: JsonObject, fallbackSlug: String): Channel {
        val user = o.o("user")
        val ls = o.o("livestream")
        val live = if (ls != null && ls.b("is_live") != false) {
            LiveInfo(
                id = null,
                title = ls.s("session_title") ?: "",
                viewers = ls.l("viewer_count") ?: ls.l("viewers") ?: 0,
                category = ls.a("categories").objects().firstOrNull().s("name") ?: ls.o("category").s("name"),
                thumbnail = imageUrl(ls["thumbnail"]),
                startTime = ls.s("start_time") ?: ls.s("created_at"),
                playbackUrl = o.s("playback_url") ?: ls.s("playback_url"),
            )
        } else null
        return Channel(
            id = o.l("id") ?: 0,
            slug = o.s("slug") ?: fallbackSlug,
            username = user.s("username") ?: o.s("slug") ?: fallbackSlug,
            avatar = user.s("profile_pic") ?: user.s("profilepic"),
            bio = user.s("bio"),
            followers = o.l("followers_count") ?: o.l("followersCount") ?: 0,
            verified = o.b("verified") ?: (o["verified"] is JsonObject),
            chatroomId = o.o("chatroom").l("id") ?: o.l("chatroom_id"),
            live = live,
        )
    }

    /** The channel's current stream on the web API (null = not live). */
    data class LiveStream(val id: String, val startTime: String?, val thumbnail: String?)

    suspend fun liveStream(slug: String): LiveStream? {
        val ls = Http.getJson("https://web.kick.com/api/v1/channels/${enc(slug.lowercase())}/livestream")
            .obj().o("data").o("livestream") ?: return null
        return LiveStream(ls.s("id") ?: return null, ls.s("start_time"), imageUrl(ls["thumbnail"]))
    }

    // ---------- Videos ----------
    // web.kick.com lists a channel's videos (the last ~30 days, which is how long Kick keeps
    // them), including the stream that's live right now, under one id per stream.

    private fun parseVideo(v: JsonObject): Video? {
        val id = v.s("id") ?: return null
        return Video(
            id = id,
            title = v.s("title") ?: "Untitled",
            durationMs = (v.l("duration") ?: 0) * 1000,
            isLive = v.b("is_live") ?: false,
            thumbnail = imageUrl(v["thumbnail"]),
            startTime = v.s("start_time"),
            viewers = v.l("viewer_count") ?: 0,
            category = v.o("category").s("name"),
        )
    }

    suspend fun videos(channelId: Long): List<Video> =
        Http.getJson("https://web.kick.com/api/v1/channels/$channelId/videos").obj().a("data").objects()
            .mapNotNull(::parseVideo)

    /** One video, with its recording link (the list leaves that empty). */
    private suspend fun videoDetail(channelId: Long, videoId: String): Pair<Video, String?>? {
        val d = Http.getJson("https://web.kick.com/api/v1/channels/$channelId/videos/${enc(videoId)}").obj().o("data")
            ?: return null
        val video = parseVideo(d) ?: return null
        return video to d.s("recording_url")?.takeIf { it.startsWith("http") }
    }

    /** When a channel last went offline: the end of its newest finished video. */
    suspend fun lastLive(channelId: Long): Long? = runCatching {
        Http.getJson("https://web.kick.com/api/v1/channels/$channelId/videos").obj().a("data").objects()
            .filter { it.b("is_live") != true }
            .mapNotNull { v ->
                com.drzenith.kixtra.chat.parseKickTime(v.s("end_time"))?.toEpochMilli()
                    ?: com.drzenith.kixtra.chat.parseKickTime(v.s("start_time"))?.toEpochMilli()?.plus((v.l("duration") ?: 0) * 1000)
            }.maxOrNull()
    }.getOrNull()

    /**
     * Is this stream still live? Asks for the video itself (its is_live flag), else whether the
     * channel's current stream is still this one. Null if Kick couldn't be reached.
     */
    suspend fun isLive(channel: Channel, videoId: String?): Boolean? {
        if (videoId != null && channel.id > 0) {
            runCatching { videoDetail(channel.id, videoId) }.getOrNull()?.let { return it.first.isLive }
        }
        return runCatching { liveStream(channel.slug) }.fold(
            onSuccess = { s -> s != null && (videoId == null || s.id == videoId) },
            onFailure = { null },
        )
    }

    // ---------- Playback ----------

    /** POST /stream/{id}/playback: a freshly signed playlist for a video (how kick.com plays them). */
    private suspend fun streamPlayback(videoId: String): String? = runCatching {
        Http.postJson("https://web.kick.com/api/v1/stream/${enc(videoId)}/playback", PLAYBACK_BODY)
            .obj().o("playback_url").s("vod")
    }.onFailure { Log.w(TAG, "stream playback failed for $videoId: $it") }.getOrNull()

    /**
     * A video's playlist. [permanent] = the stream's recording link: it grows while the stream is
     * live and simply becomes the finished VOD when it ends. Otherwise it's a signed playlist
     * that expires.
     */
    data class VideoLink(val url: String, val permanent: Boolean)

    suspend fun videoUrl(channelId: Long, videoId: String): VideoLink {
        if (channelId > 0) {
            runCatching { videoDetail(channelId, videoId) }
                .onFailure { Log.w(TAG, "video detail failed: $it") }
                .getOrNull()?.second?.let { return VideoLink(it, permanent = true) }
        }
        streamPlayback(videoId)?.let { return VideoLink(it, permanent = false) }
        throw ApiException(0, "Couldn't get a playback URL for this video")
    }

    // ---------- Browse ----------

    private fun parseStream(o: JsonObject): StreamItem? {
        val ls = o.o("livestream") ?: o
        val ch = ls.o("channel") ?: o.o("channel")
        val slug = ch.s("slug") ?: ls.s("slug") ?: return null
        val cat = ls.o("category") ?: ls.a("categories").objects().firstOrNull()
        return StreamItem(
            slug = slug,
            username = ch.s("username") ?: ch.o("user").s("username") ?: slug,
            title = ls.s("title") ?: ls.s("session_title") ?: "",
            viewers = ls.l("viewer_count") ?: ls.l("viewers") ?: 0,
            category = cat.s("name"),
            thumbnail = imageUrl(ls["thumbnail"]),
            avatar = ch.s("profile_picture") ?: ch.s("profile_pic") ?: ch.o("user").s("profile_pic"),
            language = ls.s("language") ?: ls.s("lang_iso"),
            mature = ls.b("is_mature") ?: false,
            startTime = ls.s("start_time") ?: ls.s("started_at") ?: ls.s("created_at"),
            streamId = ls.s("id"),
        )
    }

    /** sort: "viewer_count_desc" or "featured". language: Kick language code or null for any. */
    suspend fun liveStreams(
        cursor: String?,
        categoryId: Long? = null,
        language: String? = null,
        sort: String = "viewer_count_desc",
    ): Page<StreamItem> {
        val q = buildString {
            append("limit=24&sort=${enc(sort)}")
            if (categoryId != null) append("&category_id=$categoryId")
            if (!language.isNullOrBlank()) append("&language=${enc(language)}")
            if (cursor != null) append("&after=${enc(cursor)}")
        }
        val o = Http.getJson("https://web.kick.com/api/v1/livestreams?$q").obj()
        val data = o.o("data") ?: o
        val items = data.a("livestreams").objects().mapNotNull(::parseStream)
        val next = data.o("pagination").s("next_cursor") ?: data.s("next_cursor")
        return Page(items, next?.takeIf { items.isNotEmpty() })
    }

    private fun parseCategory(o: JsonObject): Category? {
        val slug = o.s("slug") ?: return null
        return Category(
            id = o.l("id") ?: 0,
            name = o.s("name") ?: slug,
            slug = slug,
            viewers = o.l("viewers") ?: o.l("viewer_count") ?: 0,
            banner = imageUrl(o["banner"]) ?: imageUrl(o["thumbnail"]),
        )
    }

    suspend fun categories(page: Int): Page<Category> {
        val o = Http.getJson("https://kick.com/api/v1/subcategories?page=$page&limit=32").obj()
        val items = o.a("data").objects().mapNotNull(::parseCategory)
        val last = o.l("last_page") ?: Long.MAX_VALUE
        return Page(items, if (items.isNotEmpty() && page < last) (page + 1).toString() else null)
    }

    suspend fun category(slug: String): Category? =
        Http.getJson("https://kick.com/api/v1/subcategories/${enc(slug)}").obj()?.let(::parseCategory)

    /** Language codes Kick streams can be tagged with (e.g. "en", "es"). */
    suspend fun languageCodes(): List<String> = runCatching {
        Http.getJson("https://web.kick.com/api/v1/livestreams/language-codes").obj().a("data")
            ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { c -> c.isNotBlank() } }
    }.getOrNull()?.takeIf { it.isNotEmpty() } ?: DEFAULT_LANGUAGES

    val DEFAULT_LANGUAGES = listOf(
        "en", "es", "pt", "fr", "de", "it", "tr", "ar", "ru", "pl", "nl", "sv", "ja", "ko", "zh", "hi", "id", "vi", "th", "fil",
    )

    // ---------- Clips ----------

    private fun parseClip(o: JsonObject, fallbackChannel: Channel? = null): Clip? {
        val id = o.s("id") ?: return null
        val ch = o.o("channel") ?: o.o("creator")
        val slug = ch.s("slug") ?: fallbackChannel?.slug ?: return null
        return Clip(
            id = id,
            title = o.s("title") ?: "Clip",
            url = o.s("clip_url") ?: o.s("playback_url") ?: o.s("video_url"),
            thumbnail = o.s("thumbnail_url") ?: imageUrl(o["thumbnail"]),
            durationMs = ((o.s("duration")?.toDoubleOrNull() ?: 0.0) * 1000).toLong(),
            views = o.l("views") ?: o.l("view_count") ?: o.l("views_count") ?: 0,
            createdAt = o.s("created_at"),
            category = o.o("category").s("name"),
            channelId = ch.l("id") ?: fallbackChannel?.id ?: 0,
            channelSlug = slug,
            channelName = ch.s("username") ?: ch.o("user").s("username") ?: fallbackChannel?.username ?: slug,
            channelAvatar = ch.s("profile_picture") ?: ch.s("profile_pic") ?: ch.s("profilepic")
                ?: ch.o("user").s("profile_pic") ?: fallbackChannel?.avatar,
        )
    }

    private fun clipPage(el: kotlinx.serialization.json.JsonElement, fallbackChannel: Channel? = null): Page<Clip> {
        val o = el.obj()
        val data = o.o("data")
        val list = o.a("clips") ?: data.a("clips") ?: o.a("data") ?: el.arr()
        val items = list.objects().mapNotNull { parseClip(it, fallbackChannel) }.distinctBy { it.id }
        val next = o.s("nextCursor") ?: o.s("next_cursor") ?: o.s("cursor") ?: data.s("cursor")
            ?: data.s("next_cursor") ?: o.o("pagination").s("next_cursor")
        return Page(items, next?.takeIf { items.isNotEmpty() })
    }

    /** sort: "view" or "date"; time: "day", "week", "month", "all". */
    suspend fun topClips(sort: String, time: String, cursor: String?): Page<Clip> {
        val c = if (cursor != null) "&cursor=${enc(cursor)}" else ""
        return clipPage(Http.getJson("https://kick.com/api/v2/clips?sort=$sort&time=$time$c"))
    }

    suspend fun categoryClips(slug: String, sort: String, time: String, cursor: String?): Page<Clip> {
        val c = if (cursor != null) "&cursor=${enc(cursor)}" else ""
        return clipPage(Http.getJson("https://kick.com/api/v2/categories/${enc(slug)}/clips?sort=$sort&time=$time$c"))
    }

    suspend fun channelClips(channel: Channel, sort: String, time: String, cursor: String?): Page<Clip> {
        val c = if (cursor != null) "&cursor=${enc(cursor)}" else ""
        // web.kick.com uses "views"; kick.com/api/v2 uses "view".
        val webSort = if (sort == "view") "views" else sort
        return runCatching {
            clipPage(Http.getJson("https://web.kick.com/api/v1/channels/${channel.id}/clips?sort=$webSort&time=$time$c"), channel)
        }.getOrElse {
            clipPage(Http.getJson("https://kick.com/api/v2/channels/${enc(channel.slug)}/clips?sort=$sort&time=$time$c"), channel)
        }
    }

    /** Fresh playable URL for a clip. */
    suspend fun clipUrl(clip: Clip): String {
        val o = runCatching { Http.getJson("https://kick.com/api/v2/clips/${enc(clip.id)}").obj() }.getOrNull()
        val c = o.o("clip") ?: o
        return c.s("clip_url") ?: c.s("playback_url") ?: c.s("video_url") ?: clip.url
            ?: throw ApiException(0, "Couldn't get this clip")
    }

    /** Where a clip came from: the video (live or finished) and the clip's position in it. */
    data class ClipSource(val channel: Channel, val video: Video, val offsetMs: Long)

    suspend fun clipSource(clip: Clip): ClipSource? {
        val d = runCatching {
            Http.getJson("https://web.kick.com/api/v1/clips/${enc(clip.id)}").obj().let { it.o("data") ?: it }
        }.getOrNull()
        val slug = d.o("channel").s("slug") ?: clip.channelSlug
        val channel = channel(slug)
        val startedAt = com.drzenith.kixtra.chat.parseKickTime(d.s("started_at"))?.toEpochMilli()
        val videoId = d.o("video").s("id")
        val rawOffset = d.o("video").l("offset")
        val vids = runCatching { videos(channel.id) }.getOrDefault(emptyList())
        fun startOf(v: Video) = com.drzenith.kixtra.chat.parseKickTime(v.startTime)?.toEpochMilli()

        val byId = videoId?.let { id -> vids.firstOrNull { it.id == id } }
        val byTime = if (startedAt == null) null else vids.firstOrNull { v ->
            val s = startOf(v) ?: return@firstOrNull false
            startedAt >= s && (v.isLive || v.durationMs == 0L || startedAt <= s + v.durationMs)
        }
        val video = byId ?: byTime ?: return null
        val start = startOf(video)
        val offset = when {
            byId != null && rawOffset != null ->
                // Kick reports seconds; guard against it ever switching to ms.
                if (video.durationMs > 0 && rawOffset * 1000 > video.durationMs + 60_000) rawOffset else rawOffset * 1000
            startedAt != null && start != null -> startedAt - start
            else -> 0L
        }
        return ClipSource(channel, video, offset.coerceAtLeast(0))
    }

    // ---------- Search ----------

    /**
     * Search. The "enriched" endpoint has viewer counts; the plain one sometimes finds more; the
     * older kick.com search lists more categories. All three are queried together and merged.
     */
    suspend fun search(query: String): SearchResults = coroutineScope {
        val q = enc(query.trim())
        val enriched = async { runCatching { Http.getJson("https://search.kick.com/api/v1/search/enriched?query=$q") }.getOrNull() }
        val plain = async { runCatching { Http.getJson("https://search.kick.com/api/v1/search?query=$q") }.getOrNull() }
        val legacy = async { runCatching { Http.getJson("https://kick.com/api/search?searched_word=$q") }.getOrNull() }
        val sources = listOfNotNull(enriched.await(), plain.await())
        val legacyData = legacy.await().obj()
        if (sources.isEmpty() && legacyData == null) throw ApiException(0, "Search failed")

        val channels = mutableListOf<ChannelHit>()
        val streams = mutableListOf<StreamItem>()
        val categories = mutableListOf<Category>()
        for (el in sources) {
            val data = el.obj().o("data") ?: el.obj()
            data.a("channels").objects().mapNotNullTo(channels) { c ->
                val slug = c.s("slug") ?: return@mapNotNullTo null
                ChannelHit(
                    slug = slug,
                    username = c.s("username") ?: slug,
                    avatar = c.s("profile_picture") ?: c.s("profile_pic"),
                    isLive = c.b("is_live") ?: false,
                    verified = c.b("is_verified") ?: false,
                )
            }
            data.a("livestreams").objects().mapNotNullTo(streams, ::parseStream)
            data.a("categories").objects().mapNotNullTo(categories, ::parseCategory)
        }
        legacyData.a("channels").objects().mapNotNullTo(channels) { c ->
            val slug = c.s("slug") ?: return@mapNotNullTo null
            ChannelHit(
                slug = slug,
                username = c.o("user").s("username") ?: c.s("username") ?: slug,
                avatar = c.o("user").s("profile_pic") ?: c.s("profile_pic"),
                isLive = c.b("is_live") ?: (c["livestream"] is JsonObject),
                verified = c.b("verified") ?: false,
            )
        }
        legacyData.a("categories").objects().mapNotNullTo(categories, ::parseCategory)
        SearchResults(
            channels.distinctBy { it.slug.lowercase() },
            // Same stream from two sources: keep the one that has a viewer count.
            streams.groupBy { it.slug.lowercase() }.map { (_, dupes) -> dupes.maxBy { it.viewers } },
            categories.distinctBy { it.slug },
        )
    }

    // ---------- Chat ----------

    data class PusherConfig(val key: String, val cluster: String)

    val FALLBACK_PUSHER = PusherConfig("34bf7a0ff419a2a775b9", "us2")

    suspend fun pusherConfig(channelId: Long): PusherConfig {
        val clientId = (1..16).joinToString("") { "%02x".format((0..255).random()) }
        val body = """{"client":{"id":"$clientId","type":"web"},"capabilities":{"accepted_providers":[{"provider":"pusher"}]}}"""
        return runCatching {
            val conns = Http.postJson(
                "https://web.kick.com/api/v1/realtime/channels/$channelId/chat/connection", body
            ).obj().o("data").a("connections").objects()
            val p = conns.first { it.s("provider") == "pusher" }.o("credentials")
            PusherConfig(p.s("app_key")!!, p.s("cluster")!!)
        }.getOrDefault(FALLBACK_PUSHER)
    }

    /** Recent live chat, or (with startTime) recorded chat around a point in a past stream. */
    suspend fun chatHistory(channelId: Long, startTime: String? = null): List<JsonObject> {
        val url = buildString {
            append("https://web.kick.com/api/v1/chat/$channelId/history")
            if (startTime != null) append("?start_time=${enc(startTime)}")
        }
        return Http.getJson(url).obj().o("data").a("messages").objects()
    }
}

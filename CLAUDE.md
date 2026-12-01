# Kixtra

An Android client for Kick, like Xtra is for Twitch. There's no login and no accounts: follows, positions and settings stay on the device. Written in Kotlin with Jetpack Compose and Media3 (ExoPlayer), using OkHttp, kotlinx-serialization (the `JsonElement` API only, no plugin) and Coil 3.

## Build and release
- CI (`.github/workflows/build.yml`) builds a signed release on every push to `main` and publishes it to the `latest` GitHub release. The build number is the CI run number.
- Signing uses the repo secrets `KIXTRA_KEYSTORE_B64` and `KIXTRA_KEYSTORE_PASSWORD`. Without them a local build falls back to the debug key.
- Release builds run through R8 (`isMinifyEnabled` and `isShrinkResources`). The WebView JS bridge is kept in `app/proguard-rules.pro`.
- To find build errors in CI logs: `gh run view <id> --log-failed | grep -E " e: |What went wrong" -A3`.
- The user tests on a real phone. A build passing CI isn't proof that something works, so say what hasn't been tested on a device.

## Layout (`app/src/main/java/com/drzenith/kixtra`)
- `net/KickApi.kt`: every Kick endpoint, parsed leniently with the helpers in `JsonExt.kt`.
- `net/Http.kt`: OkHttp, with `WebFetcher` (a hidden WebView) as a fallback when Cloudflare blocks a host.
- `player/PlayerController.kt`: owns the single ExoPlayer. It also handles live VODs, the live point and LIVE state, the end of a stream and raids, quality, scrub previews and resume positions.
- `player/PlayerScreen.kt`, `PlayerSheet.kt`: the player UI, plus the expanded and mini player overlay and its drag/collapse animation.
- `chat/`: `LiveChat` (Pusher), `ReplayChat` (history API), `StreamEvents` (stream stopped and raid events), and `ChatPanel`/`ChatView`.
- `data/Store.kt`: SharedPreferences. Resume positions have their own `positions` file, keyed by video id and pruned after 60 days.
- `ui/`: the screens, `Nav.kt` (`Paged`/`Loadable` state and the back stack) and `Actions.kt`.

## How Kick works (as of Dec 2026, undocumented, changes often)
- **One id per stream.** `web.kick.com/api/v1` uses a single UUID for a livestream and its video, both while live and after it ends. Resume positions are keyed by that id.
- **Videos:** `web.kick.com/api/v1/channels/{channelId}/videos` lists about 30 days of videos, including the live one, with `is_live`. It has no pagination. `.../videos/{id}` gives the video's `recording_url`.
- **Recording link:** `recording_url` is a plain `stream.kick.com/.../media/hls/master.m3u8` playlist. It grows while the stream is live and becomes the finished VOD when it ends, so no switch is needed. While live, the app strips `#EXT-X-ENDLIST` (see `GrowingPlaylistParserFactory`) and stops stripping once the stream ends.
- **Signed playlist (fallback):** `POST web.kick.com/api/v1/stream/{id}/playback` returns a signed playlist that expires.
- **Live status:** `web.kick.com/api/v1/channels/{slug}/livestream` returns `{"data":{}}` when offline.
- **Channel info:** `kick.com/api/v2/channels/{slug}` is still used for profile, chatroom, viewers and `playback_url`, which is the plain low-latency live stream. Its old video list fields (`vod_id`, `source`) are gone.
- **Live streams list:** `web.kick.com/api/v1/livestreams` uses UUID `id`s.
- **Chat:**
  - Live chat comes from Pusher `chatrooms.{chatroomId}.v2`, with the app key from `.../realtime/channels/{id}/chat/connection`.
  - Replay uses `web.kick.com/api/v1/chat/{channelId}/history?start_time=`.
- **Unverified:** the raid event, which the app reads defensively, and whether recording playlists ever carry `ENDLIST` while still live.

## Conventions and preferences
- The user wants a polished Xtra-like UX. Keep UI text short and plain (for example "Stream ended" and nothing more).
- No login or account features.
- Keep the code lean: remove workarounds once Kick no longer needs them, and keep comments explaining why.
- Commit and push to `main`, wait for CI, then tell the user the build number and what to test.

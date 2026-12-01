package com.drzenith.kixtra

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.graphics.drawable.Icon
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.animation.EnterTransition
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.LocalDensity
import com.drzenith.kixtra.player.MINI_WIDTH
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.drzenith.kixtra.player.PlaybackService
import com.drzenith.kixtra.player.MiniPlayer
import com.drzenith.kixtra.player.PipVideo
import com.drzenith.kixtra.player.PlayerScreen
import com.drzenith.kixtra.player.detectSheetDrag
import com.drzenith.kixtra.player.isWideWindow
import com.drzenith.kixtra.ui.Actions
import com.drzenith.kixtra.ui.CategoryScreen
import com.drzenith.kixtra.ui.ChannelScreen
import com.drzenith.kixtra.ui.HomeScreen
import com.drzenith.kixtra.ui.KixtraTheme
import com.drzenith.kixtra.ui.Navigator
import com.drzenith.kixtra.ui.Screen
import com.drzenith.kixtra.ui.SearchScreen
import com.drzenith.kixtra.ui.SettingsScreen
import com.google.common.util.concurrent.ListenableFuture

class MainActivity : ComponentActivity() {
    private val app get() = application as App
    private val nav = Navigator()
    private lateinit var actions: Actions
    private val inPip = mutableStateOf(false)
    private var controllerFuture: ListenableFuture<MediaController>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actions = Actions(nav, app.playerController, app.store)

        ContextCompat.registerReceiver(this, pipReceiver, IntentFilter(ACTION_PIP), ContextCompat.RECEIVER_NOT_EXPORTED)
        // Keep the PiP params current: play/pause button, video position (for the zoom
        // animation) and, on Android 12+, auto-enter while playing, so going home shrinks the
        // video straight into PiP without it disappearing first.
        lifecycleScope.launch {
            val pc = app.playerController
            combine(pc.isPlaying, pc.current, pc.videoRect, pc.videoAspect) { _, _, _, _ -> }
                .collect { updatePipParams() }
        }

        addOnPictureInPictureModeChangedListener(Consumer { info ->
            inPip.value = info.isInPictureInPictureMode
            // PiP window closed by the user (activity no longer visible): keep listening in the
            // background if that's on, otherwise stop.
            if (!info.isInPictureInPictureMode && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                app.playerController.onBackground()
            }
        })

        // Binding a controller starts the MediaSessionService (notification + background playback).
        controllerFuture = MediaController.Builder(
            this, SessionToken(this, ComponentName(this, PlaybackService::class.java))
        ).buildAsync()

        handleIntent(intent)
        setContent { KixtraTheme { Root() } }
    }

    @Composable
    private fun Root() {
        val top = nav.top
        val cfg = LocalConfiguration.current
        val landscape = cfg.orientation == Configuration.ORIENTATION_LANDSCAPE
        val phoneFullscreen = landscape && !isWideWindow(cfg)
        val pc = app.playerController
        val current by pc.current.collectAsState()
        val loading by pc.loading.collectAsState()
        val error by pc.error.collectAsState()
        val hasPlayer = current != null || loading || error != null
        val expanded = actions.playerExpanded && hasPlayer
        val sheetScope = rememberCoroutineScope()
        SideEffect { actions.sheet.scope = sheetScope }

        BackHandler(enabled = true) {
            when {
                expanded && phoneFullscreen -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                expanded -> actions.minimizePlayer()
                actions.back() -> {}
                // Leaving the app with something playing: keep it alive (background audio / mini player).
                hasPlayer -> moveTaskToBack(true)
                else -> finish()
            }
        }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            if (inPip.value) {
                if (hasPlayer) PipVideo(actions)
                return@Surface
            }
            val fullBleed = expanded && phoneFullscreen
            Box(if (fullBleed) Modifier.fillMaxSize() else Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                when (top) {
                    is Screen.Home -> HomeScreen(top, actions)
                    is Screen.Search -> SearchScreen(top, actions)
                    is Screen.ChannelPage -> ChannelScreen(top, actions)
                    is Screen.CategoryPage -> CategoryScreen(top, actions)
                    is Screen.Settings -> SettingsScreen(actions)
                }
                // Mini player. The collapsing player ends exactly on this spot, so it just appears.
                val miniBottom = if (top is Screen.Home) 92.dp else 16.dp
                val density = LocalDensity.current
                SideEffect {
                    with(density) {
                        actions.sheet.miniWidthPx = MINI_WIDTH.toPx()
                        actions.sheet.miniHeightPx = (MINI_WIDTH * 9f / 16f).toPx()
                        actions.sheet.miniEndPx = 12.dp.toPx()
                        actions.sheet.miniBottomPx = miniBottom.toPx()
                    }
                }
                AnimatedVisibility(
                    visible = hasPlayer && (!expanded || actions.sheet.handoff),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = miniBottom),
                    enter = EnterTransition.None,
                    exit = ExitTransition.None,
                ) {
                    MiniPlayer(actions)
                }
                // Full player: slides up when opened; when dragged down / minimized its video shrinks
                // into the mini player's spot while everything else fades (see PlayerSheet).
                AnimatedVisibility(
                    visible = expanded,
                    // Growing out of the mini player is animated by the sheet; otherwise slide up.
                    enter = if (actions.sheet.fromMini) EnterTransition.None
                    else slideInVertically(tween(260)) { it } + fadeIn(tween(200)),
                    exit = ExitTransition.None,
                ) {
                    val sheet = actions.sheet
                    Box(
                        Modifier.fillMaxSize()
                            .onGloballyPositioned { sheet.parentCoords = it }
                            .pointerInput(sheet) { detectSheetDrag(sheet) }
                    ) {
                        val bg = MaterialTheme.colorScheme.background
                        Box(
                            Modifier.fillMaxSize()
                                .graphicsLayer {
                                    val f = sheet.fraction
                                    val g = sheet.geometry
                                    transformOrigin = TransformOrigin(0f, 0f)
                                    val scale = 1f + (g.scale - 1f) * f
                                    scaleX = scale
                                    scaleY = scale
                                    translationX = g.tx * f
                                    translationY = g.ty * f
                                }
                                .drawBehind { drawRect(bg.copy(alpha = 1f - sheet.fraction)) }
                                // Swallow taps so nothing underneath reacts.
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                        ) {
                            PlayerScreen(actions)
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** kick.com/{channel} and kick.com/{channel}/videos/{id} links. */
    private fun handleIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        val parts = uri.pathSegments ?: return
        if (parts.isEmpty()) return
        val slug = parts[0]
        if (slug in setOf("categories", "category", "search", "browse", "following")) return
        val videoId = if (parts.size >= 3 && parts[1] == "videos") parts[2] else null
        nav.push(Screen.ChannelPage(slug, videoId))
    }

    private fun shouldEnterPip(): Boolean =
        app.store.pipEnabled && app.playerController.current.value != null && app.playerController.player.isPlaying &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    private fun updatePipParams() {
        runCatching { setPictureInPictureParams(pipParams()) }
    }

    override fun onResume() {
        super.onResume()
        updatePipParams() // the PiP setting may have changed
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android 12+ enters PiP by itself (auto-enter), earlier versions need asking.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && shouldEnterPip()) {
            runCatching {
                enterPictureInPictureMode(pipParams())
            }
        }
    }

    override fun onStart() {
        super.onStart()
        app.playerController.onForeground()
    }

    override fun onStop() {
        super.onStop()
        if (!isInPictureInPictureMode) app.playerController.onBackground()
    }

    // ---------- Picture-in-picture buttons ----------
    // Android builds PiP buttons from the media session (previous/next/play), which don't fit
    // here, so we supply our own: back 10s, play/pause, forward 10s (play/pause only for the
    // plain live stream, which can't seek).

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val p = app.playerController.player
            when (intent.getIntExtra(EXTRA_PIP_ACTION, 0)) {
                PIP_BACK -> p.seekBack()
                PIP_TOGGLE -> if (p.isPlaying) p.pause() else p.play()
                PIP_FORWARD -> p.seekForward()
            }
        }
    }

    private fun pipAction(code: Int, icon: Int, title: String): RemoteAction {
        val intent = Intent(ACTION_PIP).setPackage(packageName).putExtra(EXTRA_PIP_ACTION, code)
        val pending = PendingIntent.getBroadcast(this, code, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return RemoteAction(Icon.createWithResource(this, icon), title, title, pending)
    }

    private fun pipParams(): PictureInPictureParams {
        val pc = app.playerController
        val toggle = if (pc.player.isPlaying) pipAction(PIP_TOGGLE, R.drawable.ic_pip_pause, "Pause")
        else pipAction(PIP_TOGGLE, R.drawable.ic_pip_play, "Play")
        val actions = if (pc.current.value?.seekable == true) {
            listOf(pipAction(PIP_BACK, R.drawable.ic_pip_back10, "Back 10 seconds"), toggle,
                pipAction(PIP_FORWARD, R.drawable.ic_pip_fwd10, "Forward 10 seconds"))
        } else {
            listOf(toggle)
        }
        val aspect = pc.videoAspect.value.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.42f, 2.39f) ?: (16f / 9f)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational((aspect * 1000).toInt(), 1000))
            .setActions(actions)
        // The video's spot on screen (the picture itself, without black bars).
        pc.videoRect.value?.takeIf { it.width() > 0 && it.height() > 0 }?.let { box ->
            val boxAspect = box.width().toFloat() / box.height()
            val hint = if (boxAspect > aspect) {
                val w = (box.height() * aspect).toInt()
                android.graphics.Rect(box.centerX() - w / 2, box.top, box.centerX() - w / 2 + w, box.bottom)
            } else {
                val h = (box.width() / aspect).toInt()
                android.graphics.Rect(box.left, box.centerY() - h / 2, box.right, box.centerY() - h / 2 + h)
            }
            builder.setSourceRectHint(hint)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(shouldEnterPip())
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(pipReceiver) }
        controllerFuture?.let { MediaController.releaseFuture(it) }
        super.onDestroy()
    }
}

private const val ACTION_PIP = "com.drzenith.kixtra.PIP_ACTION"
private const val EXTRA_PIP_ACTION = "action"
private const val PIP_BACK = 1
private const val PIP_TOGGLE = 2
private const val PIP_FORWARD = 3

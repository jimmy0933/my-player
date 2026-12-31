package com.jimmy0933.myplayer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import android.view.LayoutInflater
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

private val Background = Color.Black
private val Accent = Color(0xFF91A9FF)
private val Muted = Color(0xFFC8D3E7)

@Composable
fun ViewerScreen(
    media: LocalMedia,
    /** The one on screen; the others wait above and below it, ready to start. */
    active: Boolean,
    /** Nothing is sliding and the start of this video is stored: its player may be set up. */
    mayPrepare: Boolean,
    onBack: () -> Unit,
    onChange: (Int) -> Boolean,
    /** The finger moved vertically by this many pixels. */
    onDrag: (Float) -> Unit,
    /** The finger was lifted without changing the media. */
    onDragEnd: () -> Unit,
    /** This one has its picture (or is taking long): the neighbours may be set up now. */
    onSettled: () -> Unit,
    onRepairMp4: () -> Unit,
    resumePositionMs: Long,
    onVideoStarted: () -> Unit,
    onPlaybackProgress: (Long, Long) -> Unit,
    onPlaybackSettings: () -> Unit,
    progressScale: Float,
    progressOpacity: Float,
    progressHideDelaySeconds: Int,
    progressBottomOffsetDp: Float = 0f,
    showPlayPauseButton: Boolean = false,
    muted: Boolean = false,
    onMuted: (Boolean) -> Unit = {},
    /** Connects a Google account again, then runs the action. */
    onConnectAccount: (String, () -> Unit) -> Unit = { _, _ -> },
    isExternalVideo: Boolean = false
) {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val isLandscape = config.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    // Drive backups stream with a Google token; local files play as before.
    var prepared by remember(media.key) { mutableStateOf<ViewerPlayer?>(null) }
    if (media.isVideo && prepared == null && (active || mayPrepare))
        prepared = CloudDrive.newPlayer(context, media)
    val player = prepared?.engine
    // Before the effects that start it: a muted video must not stop music for a moment.
    DisposableEffect(player, muted) {
        prepared?.setMuted(muted)
        onDispose { }
    }
    // False until the video shows a picture: its thumbnail is there meanwhile.
    var pictureShown by remember(media.key) { mutableStateOf(false) }
    val stats = remember(media.key) { StreamStats(media) }
    val nowActive by rememberUpdatedState(active)
    // Shown over a video while it cannot play; null = nothing wrong.
    var streamProblem by remember(media.key) { mutableStateOf<String?>(null) }
    var reconnecting by remember(media.key) { mutableStateOf(false) }
    // The account Google wants connected again before this video can go on.
    var missingAccount by remember(media.key) { mutableStateOf<String?>(null) }
    DisposableEffect(player, media.key) {
        // Pending reconnect after a network error; cancelled with the player.
        var recoverJob: Job? = null
        var closed = false
        player?.apply {
            setMediaItem(MediaItem.fromUri(media.uri))
            val positionToResume = PlayerMath.resumePosition(resumePositionMs, media.durationMs)
            if (positionToResume > 0L) seekTo(positionToResume)
            addAnalyticsListener(stats)
            addListener(object : Player.Listener {
                var recoveries = 0
                override fun onRenderedFirstFrame() { pictureShown = true }
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    // Not on screen: it is prepared again when it is.
                    if (closed || !nowActive) return
                    AppLog.e("Player", "播放失敗：${AppLog.file(media.name)}（${media.mime}, " +
                        "${if (CloudDrive.isCloud(media)) "雲端" else media.uri.scheme}）" +
                        " code=${error.errorCodeName}", error)
                    // Network trouble while streaming a Drive video (codes 2000-2999):
                    // reconnect from the same position instead of stopping for good.
                    // A lost connection may need a while; a refusal by Google (2004) will not
                    // get better by asking often.
                    val limit = if (error.errorCode ==
                        androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) 3 else 20
                    val cloud = CloudDrive.isCloud(media)
                    val incomplete = PlayerMath.endsTooEarly(error)
                    streamProblem = if (cloud && (incomplete || error.errorCode in 3000..3999))
                        "無法播放：這個影片檔不完整或已損壞"
                        else if (cloud) "播放失敗，點畫面中央重試"
                        else "播放失敗：檔案損壞，或手機不支援這種格式"
                    reconnecting = false
                    missingAccount = CloudDrive.authMissing(error)
                    if (missingAccount != null) {
                        streamProblem = "需要重新連結 Google 帳號，點這裡連結"
                        return
                    }
                    if (cloud && !incomplete && error.errorCode in 2000..2999 && recoveries < limit) {
                        recoveries++
                        streamProblem = "連線中斷，正在重新連線…"
                        reconnecting = true
                        val player = this@apply
                        recoverJob?.cancel()
                        recoverJob = scope.launch {
                            delay((1_500L * recoveries).coerceAtMost(10_000L))
                            while (!isOnline(context)) delay(1_000L)
                            AppLog.i("Player", "重新連線播放（第 $recoveries 次）：${AppLog.file(media.name)}")
                            // Keeps playWhenReady: a video paused meanwhile stays paused.
                            if (player.playbackState == Player.STATE_IDLE) player.prepare()
                        }
                    }
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) { streamProblem = null; missingAccount = null }
                }
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) recoveries = 0
                }
            })
            prepared?.load?.standby = !nowActive
            prepare()
            playWhenReady = nowActive
        }
        onDispose {
            closed = true
            recoverJob?.cancel()
            if (nowActive) stats.log()
            if (nowActive && player != null && player.playbackState != Player.STATE_IDLE) {
                val durationMs = player.duration.takeIf { it > 0L } ?: media.durationMs
                val savedPosition = if (player.playbackState == Player.STATE_ENDED) 0L
                    else player.currentPosition.coerceAtLeast(0L)
                onPlaybackProgress(savedPosition, durationMs)
            }
            // Releasing takes a moment on the UI thread: not while the next video slides in.
            player?.pause()
            if (player != null) android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed({ player.release() }, 600)
        }
    }
    var zoom by remember(media.key) { mutableFloatStateOf(1f) }
    var translation by remember(media.key) { mutableStateOf(Offset.Zero) }
    var controlsVisible by remember(media.key) { mutableStateOf(active) }
    var interaction by remember(media.key) { mutableIntStateOf(0) }
    var wasActive by remember(media.key) { mutableStateOf(false) }
    LaunchedEffect(player, active) {
        if (active) {
            wasActive = true
            controlsVisible = true
            interaction++
            stats.begin(pictureShown)
            if (player == null) return@LaunchedEffect
            prepared?.load?.standby = false
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        } else if (wasActive) {
            wasActive = false
            controlsVisible = false
            if (player == null) return@LaunchedEffect
            player.pause()
            stats.log()
            if (player.playbackState != Player.STATE_IDLE) onPlaybackProgress(
                if (player.playbackState == Player.STATE_ENDED) 0L else player.currentPosition.coerceAtLeast(0L),
                player.duration.takeIf { it > 0L } ?: media.durationMs)
            // Once it slid away: give back its large buffer and wait like a neighbour.
            delay(700)
            zoom = 1f; translation = Offset.Zero
            pictureShown = false
            streamProblem = null
            missingAccount = null
            player.stop()
            prepared?.load?.standby = true
            if (CloudDrive.isCloud(media) || player.duration > 0 &&
                player.currentPosition >= player.duration - 250) player.seekTo(0)
            player.prepare()
        }
    }
    LaunchedEffect(active, pictureShown) {
        if (!active) return@LaunchedEffect
        if (media.isVideo && !pictureShown) delay(5_000)
        onSettled()
    }
    DisposableEffect(player, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                if (nowActive && player != null && player.playbackState != Player.STATE_IDLE) {
                    val durationMs = player.duration.takeIf { it > 0L } ?: media.durationMs
                    onPlaybackProgress(
                        if (player.playbackState == Player.STATE_ENDED) 0L else player.currentPosition,
                        durationMs
                    )
                }
                player?.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    BackHandler(active) { onBack() }
    var showDetails by remember(media.key) { mutableStateOf(false) }
    if (showDetails) {
        val details by produceState(emptyList<Pair<String, String>>(), media.key) {
            value = MediaDetails.load(context, media)
        }
        AlertDialog(
            onDismissRequest = { showDetails = false },
            confirmButton = { TextButton(onClick = { showDetails = false }) { Text("關閉") } },
            title = { Text("詳細資料") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (details.isEmpty()) Text("讀取中…")
                    details.forEach { (label, value) ->
                        Text(label, color = UiColors.Subtle,
                            style = MaterialTheme.typography.labelMedium)
                        Text(value, style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(bottom = 10.dp))
                    }
                }
            }
        )
    }
    var currentMs by remember(media.key) { mutableLongStateOf(0L) }
    var playing by remember(media.key) { mutableStateOf(media.isVideo) }
    var bufferedMs by remember(media.key) { mutableLongStateOf(0L) }
    var buffering by remember(media.key) { mutableStateOf(false) }
    var knownDuration by remember(media.key) { mutableLongStateOf(0L) }
    var switchHint by remember { mutableStateOf<Int?>(null) }
    var previewMenuOpen by remember(media.key) { mutableStateOf(false) }
    var lastTapTime by remember(media.key) { mutableLongStateOf(-1L) }
    var lastTapPoint by remember(media.key) { mutableStateOf(Offset.Zero) }
    var lastTapSide by remember(media.key) { mutableIntStateOf(0) }
    var pendingTap by remember(media.key) { mutableStateOf<Job?>(null) }

    fun showControls() { controlsVisible = true; interaction++ }
    fun connectAccount(account: String) = onConnectAccount(account) {
        missingAccount = null
        streamProblem = null
        if (nowActive && player != null) {
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }
    }
    fun togglePlayback() {
        missingAccount?.let { connectAccount(it); return }
        if (player != null) {
            // While buffering, isPlaying is false although the video is meant to play.
            if (player.isPlaying || (player.playWhenReady &&
                    player.playbackState == Player.STATE_BUFFERING)) player.pause() else {
                // After an error the player is idle and needs prepare() to go on.
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                if (player.duration > 0 && player.currentPosition >= player.duration - 250)
                    player.seekTo(0)
                player.play()
            }
            playing = player.isPlaying
            showControls()
        }
    }
    DisposableEffect(media.key) {
        onDispose { pendingTap?.cancel(); if (nowActive) CloudImages.playerBusy = false }
    }
    var hasReportedPlayback by remember(media.key) { mutableStateOf(false) }
    // True while the timeline is being dragged or the video swiped to seek.
    var scrubbing by remember(media.key) { mutableStateOf(false) }
    LaunchedEffect(player, media.key, active) {
        if (!active) return@LaunchedEffect
        // Also for a photo: nothing on screen is waiting for the network.
        CloudImages.playerBusy = false
        var lastSavedPosition = -1L
        var bufferingPolls = 0
        val cloudVideo = CloudDrive.isCloud(media)
        while (isActive && player != null) {
            if (cloudVideo) {
                val end = player.duration
                bufferedMs = player.bufferedPosition.coerceAtLeast(0L)
                bufferingPolls = if (player.playbackState == Player.STATE_BUFFERING &&
                    player.playWhenReady) bufferingPolls + 1 else 0
                buffering = bufferingPolls >= 2 // short waits show no spinner
                CloudImages.playerBusy = player.playWhenReady && (player.playbackState == Player.STATE_BUFFERING ||
                    player.isLoading && player.totalBufferedDuration < 15_000L &&
                    (end <= 0L || bufferedMs < end - 1_000L))
            }
            // While dragging, the bar follows the finger, not the last seek.
            if (!scrubbing) currentMs = player.currentPosition.coerceAtLeast(0L)
            playing = player.isPlaying
            player.duration.takeIf { it > 0L }?.let { knownDuration = it }
            if (playing && !hasReportedPlayback) {
                hasReportedPlayback = true
                onVideoStarted()
            }
            if (player.playbackState == Player.STATE_READY ||
                player.playbackState == Player.STATE_ENDED) {
                val length = player.duration.takeIf { it > 0L } ?: media.durationMs
                val positionToSave = if (player.playbackState == Player.STATE_ENDED) 0L
                    else currentMs
                if (lastSavedPosition < 0L ||
                    // Pausing and leaving save the exact position; this is for a sudden end.
                    kotlin.math.abs(positionToSave - lastSavedPosition) >= 5_000L) {
                    onPlaybackProgress(positionToSave, length)
                    lastSavedPosition = positionToSave
                }
            }
            delay(250)
        }
    }
    // Auto-hide both the top controls and the full playback timeline.
    // Once hidden, only an explicit tap or another user interaction reveals
    // them again. Pausing/playing does not revive a hidden timeline.
    LaunchedEffect(media.key, progressHideDelaySeconds, controlsVisible, interaction, previewMenuOpen) {
        if (media.isVideo && controlsVisible && !previewMenuOpen && progressHideDelaySeconds > 0) {
            delay(progressHideDelaySeconds * 1_000L)
            controlsVisible = false
        }
    }
    LaunchedEffect(switchHint) {
        if (switchHint != null) {
            delay(520)
            switchHint = null
        }
    }
    // currentMs and bufferedMs change several times a second. Read them only inside
    // TimeLabels and ProgressLine: read here, they would redraw the whole viewer.
    val duration = (knownDuration.takeIf { it > 0L } ?: media.durationMs).coerceAtLeast(0L)
    // Every seek on a Drive video opens a new network request. While dragging,
    // seek at most every 150 ms and always finish on the last position.
    val isCloudVideo = remember(media.key) { CloudDrive.isCloud(media) }
    var trailingSeek by remember(media.key) { mutableStateOf<Job?>(null) }
    var lastSeekAt by remember(media.key) { mutableLongStateOf(0L) }
    /**
     * [final] = the finger was lifted: seek exactly to [target]. While dragging a
     * cloud video, seeks go to the nearest keyframe (little data, fast preview)
     * and at most every 150 ms; the exact seek at the end lands where you let go.
     */
    fun seekVideo(target: Long, final: Boolean = false) {
        currentMs = target
        val engine = player ?: return
        if (!isCloudVideo) { engine.seekTo(target); scrubbing = !final; return }
        trailingSeek?.cancel()
        if (final) {
            scrubbing = false
            engine.setSeekParameters(androidx.media3.exoplayer.SeekParameters.EXACT)
            lastSeekAt = android.os.SystemClock.uptimeMillis()
            engine.seekTo(target)
            return
        }
        scrubbing = true
        engine.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastSeekAt >= 150L) {
            lastSeekAt = now
            engine.seekTo(target)
        } else {
            trailingSeek = scope.launch {
                delay(150L)
                lastSeekAt = android.os.SystemClock.uptimeMillis()
                engine.seekTo(target)
            }
        }
    }
    val finishSeek: () -> Unit = { if (scrubbing) seekVideo(currentMs, final = true) }
    val seekToFraction: (Float) -> Unit = { target ->
        if (duration > 0 && player != null) {
            seekVideo((target.coerceIn(0f, 1f) * duration).toLong())
            showControls()
        }
    }

    val playbackEngine = player
    Box(Modifier.fillMaxSize().background(Background), contentAlignment = Alignment.Center) {
        if (media.isVideo) {
            if (playbackEngine != null) AndroidView(
                factory = { ctx ->
                    (LayoutInflater.from(ctx).inflate(R.layout.view_player, null, false) as PlayerView).apply {
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    this.player = playbackEngine
                } },
                update = { view -> view.player = player },
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = zoom; scaleY = zoom
                    translationX = translation.x; translationY = translation.y
                }
            )
            if (!pictureShown) VideoPoster(media, Modifier.fillMaxSize().graphicsLayer {
                scaleX = zoom; scaleY = zoom
                translationX = translation.x; translationY = translation.y
            })
        } else {
            val cloudPhoto = CloudDrive.isCloud(media)
            AsyncImage(
                model = if (cloudPhoto) CloudImages.request(context, media)
                    else ImageRequest.Builder(context).data(media.uri).crossfade(false).build(),
                imageLoader = if (cloudPhoto) CloudImages.loader(context) else coil.Coil.imageLoader(context),
                contentDescription = media.name,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = zoom; scaleY = zoom
                    translationX = translation.x; translationY = translation.y
                }
            )
        }
        // One-finger vertical: next/previous media. Horizontal video: direct seeking.
        // Zoomed in, a slow vertical drag moves the picture; a quick swipe, or dragging on
        // past its edge, still changes the media.
        // Two-finger: zoom and pan. Touching progress controls does not hit this layer.
        Box(Modifier.fillMaxSize().pointerInput(media.key, player) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                // Do not reveal controls on pointer down: a center tap while
                // hidden must only wake the bar, not toggle playback on up.
                var dx = 0f
                var dy = 0f
                var transformed = false
                var origin: Long? = null
                var wasSeek = false
                var following = false // the picture moves with the finger
                var changed = false
                var beyondEdge = 0f // dragged on after the zoomed picture reached its edge
                var upAt = down.uptimeMillis
                try { do {
                    val event = awaitPointerEvent()
                    val pressed = event.changes.filter { it.pressed }
                    upAt = event.changes.maxOf { it.uptimeMillis }
                    // A fast finger still moves between the last move and letting go.
                    if (pressed.isEmpty() && !transformed) event.changes.singleOrNull()?.let {
                        dx += it.position.x - it.previousPosition.x
                        dy += it.position.y - it.previousPosition.y
                    }
                    when {
                        pressed.size >= 2 -> {
                            transformed = true
                            val a = pressed[0]; val b = pressed[1]
                            val before = (a.previousPosition - b.previousPosition).getDistance()
                            val after = (a.position - b.position).getDistance()
                            if (before > 1f && after > 1f) zoom = (zoom * after / before).coerceIn(1f, 5f)
                            val previousCenter = (a.previousPosition + b.previousPosition) / 2f
                            val newCenter = (a.position + b.position) / 2f
                            translation = boundedPan(translation + newCenter - previousCenter,
                                zoom, size.width.toFloat(), size.height.toFloat())
                            if (zoom <= 1.01f) translation = Offset.Zero
                            event.changes.forEach { it.consume() }
                        }
                        pressed.size == 1 -> {
                            val pointer = pressed[0]
                            val delta = pointer.position - pointer.previousPosition
                            if (!transformed) { dx += delta.x; dy += delta.y }
                            val threshold = with(density) { 18.dp.toPx() }
                            if (media.isVideo && !transformed && !following && nowActive &&
                                (wasSeek || (abs(dx) > threshold && abs(dx) > abs(dy) * 1.15f))) {
                                if (!wasSeek) showControls()
                                wasSeek = true
                                val start = origin ?: (player?.currentPosition ?: 0L)
                                origin = start
                                seekVideo(PlayerMath.seek(start, dx, duration))
                                pointer.consume()
                            } else if (zoom > 1.01f) {
                                val deltaPan = if (media.isVideo) Offset(0f, delta.y) else delta
                                val wanted = translation + deltaPan
                                translation = boundedPan(wanted,
                                    zoom, size.width.toFloat(), size.height.toFloat())
                                beyondEdge += wanted.y - translation.y
                                pointer.consume()
                            } else if (!transformed && !wasSeek && (following ||
                                    (abs(dy) > threshold && abs(dy) > abs(dx) * 1.2f))) {
                                following = true
                                onDrag(delta.y)
                                pointer.consume()
                            }
                        }
                    }
                } while (event.changes.any { it.pressed })
                if (wasSeek) finishSeek()

                val tapLimit = with(density) { 10.dp.toPx() }
                val verticalLimit = with(density) { 85.dp.toPx() }
                val isTap = !transformed && !wasSeek && !following && nowActive &&
                    abs(dx) < tapLimit && abs(dy) < tapLimit
                val direction = if (transformed || wasSeek) 0 else PlayerMath.verticalSwipe(
                    dx, dy, verticalLimit, zoomed = zoom > 1.01f, upAt - down.uptimeMillis, beyondEdge)
                if (direction != 0) {
                    pendingTap?.cancel(); pendingTap = null; lastTapTime = -1
                    if (onChange(direction)) {
                        changed = true
                        // The outgoing video's image keeps sliding, but its
                        // audio stops immediately before the next player starts.
                        player?.pause()
                        switchHint = direction
                    }
                } else if (isTap) {
                    val side = if (media.isVideo) {
                        PlayerMath.doubleTapSeekSide(down.position.x, size.width.toFloat())
                    } else 0
                    val isCentral = side == 0 && PlayerMath.centerTap(
                        down.position.x, down.position.y,
                        size.width.toFloat(), size.height.toFloat()
                    )
                    fun singleTap() {
                        if (media.isVideo) {
                            if (!controlsVisible) {
                                // First tap wakes the progress bar without pausing.
                                showControls()
                            } else if (isCentral) {
                                togglePlayback()
                            } else {
                                showControls()
                            }
                        } else controlsVisible = !controlsVisible
                    }
                    val now = down.uptimeMillis
                    val doubleTap = lastTapTime >= 0 &&
                        now - lastTapTime in 0L..330L &&
                        (down.position - lastTapPoint).getDistance() <= with(density) { 48.dp.toPx() }
                    if (doubleTap && zoom > 1.01f) {
                        // Keep the existing two-tap zoom-reset gesture.
                        pendingTap?.cancel(); pendingTap = null
                        lastTapTime = -1; lastTapSide = 0
                        zoom = 1f; translation = Offset.Zero; showControls()
                    } else if (doubleTap && media.isVideo && side != 0 &&
                        side == lastTapSide && zoom <= 1.01f
                    ) {
                        pendingTap?.cancel(); pendingTap = null
                        lastTapTime = -1; lastTapSide = 0
                        val engine = player
                        if (engine != null) {
                            val actualDuration = engine.duration.takeIf { it > 0L }
                                ?: media.durationMs
                            val target = PlayerMath.doubleTapSeekPosition(
                                engine.currentPosition, side, actualDuration
                            )
                            engine.seekTo(target)
                            currentMs = target
                            showControls()
                        }
                    } else if (zoom > 1.01f) {
                        pendingTap?.cancel()
                        lastTapTime = now; lastTapPoint = down.position; lastTapSide = side
                        pendingTap = scope.launch {
                            delay(310)
                            singleTap()
                            lastTapTime = -1; lastTapSide = 0; pendingTap = null
                        }
                    } else if (media.isVideo && side != 0) {
                        // A single edge tap only reveals controls. A second tap
                        // on the same side seeks, without toggling playback.
                        pendingTap?.cancel(); pendingTap = null
                        lastTapTime = now; lastTapPoint = down.position; lastTapSide = side
                        showControls()
                    } else {
                        pendingTap?.cancel(); pendingTap = null
                        lastTapTime = -1; lastTapSide = 0; singleTap()
                    }
                } else {
                    pendingTap?.cancel(); pendingTap = null
                    lastTapTime = -1; lastTapSide = 0
                }
                } finally {
                    // Also when Android takes the gesture away: never stay between two items.
                    if (following && !changed) onDragEnd()
                }
            }
        })
        if (active && media.isVideo && (buffering || streamProblem != null)) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                if (streamProblem == null || reconnecting)
                    CircularProgressIndicator(color = Color.White, modifier = Modifier.size(40.dp))
                streamProblem?.let {
                    Text(it, color = Color.White, style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 12.dp)
                            .background(Color.Black.copy(alpha = .5f), CircleShape)
                            .clickable(enabled = missingAccount != null) { missingAccount?.let(::connectAccount) }
                            .padding(horizontal = 14.dp, vertical = 6.dp))
                }
            }
        }
        switchHint?.let { direction ->
            Box(Modifier.align(Alignment.Center)
                .background(Color.Black.copy(alpha = .32f), CircleShape)
                .padding(7.dp), contentAlignment = Alignment.Center) {
                Icon(
                    if (direction > 0) Icons.Default.KeyboardArrowUp
                    else Icons.Default.KeyboardArrowDown,
                    if (direction > 0) "已切換下一個" else "已切換上一個",
                    tint = Color.White.copy(alpha = .87f),
                    modifier = Modifier.size(32.dp)
                )
            }
        }
        if (controlsVisible) {
            // The viewer remains edge-to-edge. Only a thin transparent top overlay
            // and (for video) a single playback timeline sit above the media.
            Row(
                Modifier.fillMaxWidth().align(Alignment.TopCenter)
                    .background(Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = .74f), Color.Transparent)))
                    .statusBarsPadding()
                    .padding(start = 2.dp, end = 2.dp, top = 2.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { previewMenuOpen = false; onBack() }) {
                    Icon(Icons.Default.ArrowBack, if (isExternalVideo) "返回原 App" else "返回相簿", tint = Color.White)
                }
                Text(
                    media.name,
                    color = Color.White,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                if (media.isVideo) IconButton(onClick = { showControls(); onMuted(!muted) }) {
                    Icon(if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                        if (muted) "開啟聲音" else "靜音",
                        tint = if (muted) UiColors.Mint else Color.White)
                }
                Box {
                    IconButton(onClick = { showControls(); previewMenuOpen = true }) {
                        Icon(Icons.Default.MoreVert, "圖片與影片操作", tint = Color.White)
                    }
                    DropdownMenu(
                        expanded = previewMenuOpen,
                        onDismissRequest = { previewMenuOpen = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("詳細資料") },
                            onClick = {
                                previewMenuOpen = false
                                showDetails = true
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("進度條與播放器設定") },
                            onClick = {
                                previewMenuOpen = false
                                showControls()
                                onPlaybackSettings()
                            }
                        )
                        if (media.isVideo && !isExternalVideo) {
                            DropdownMenuItem(
                                text = { Text("建立可快轉的 MP4 副本") },
                                onClick = {
                                    previewMenuOpen = false
                                    player?.pause()
                                    onRepairMp4()
                                }
                            )
                        }
                    }
                }
            }
        }
        // Remove the entire timeline (including its touch surface) when the
        // configured hide delay expires. A video tap restores it on demand.
        if (media.isVideo && controlsVisible) {
            Column(
                Modifier.fillMaxWidth().align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = if (isLandscape) 8.dp else 10.dp)
                    // Increase touch area toward the system navigation bar while
                    // preserving the progress line's center at its old position.
                    .padding(
                        top = 2.dp,
                        bottom = (if (isLandscape) 6.dp else 10.dp) +
                            PlayerMath.progressBottomOffsetDp(progressBottomOffsetDp).dp
                    ),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Time labels occupy their own row so the timeline fills the
                // entire available screen width, independent of their lengths.
                if (controlsVisible) {
                    TimeLabels({ currentMs }, duration)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (showPlayPauseButton) {
                        // Optional (Settings): toggle button placed before the timeline.
                        Box(
                            Modifier.size(44.dp)
                                .clickable { togglePlayback() },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                if (playing) "❚❚" else "▶",
                                color = Color.White.copy(
                                    alpha = PlayerMath.progressOpacity(progressOpacity)
                                ),
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                    }
                    ProgressLine(
                        { currentMs }, { bufferedMs }, duration,
                        seekToFraction, finishSeek, progressScale,
                        progressOpacity, controlsVisible,
                        touchHeight = if (isLandscape) 80.dp else 104.dp,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Timeline(
    value: Float,
    onChange: (Float) -> Unit,
    size: Float,
    opacity: Float,
    controlsVisible: Boolean = true,
    touchHeight: Dp = 52.dp,
    modifier: Modifier = Modifier,
    onChangeFinished: () -> Unit = {},
    /** Downloaded part of a cloud video (0..1), drawn slightly brighter. */
    buffered: Float = 0f
) {
    val thickness = PlayerMath.progressThicknessDp(size)
    val alpha = PlayerMath.progressOpacity(opacity)
    val played = Accent.copy(alpha = alpha)
    val unplayed = Color.White.copy(alpha = .28f * alpha)
    // Transparent vertical hit target (up to 104dp) makes tapping or
    // dragging reliable even when the visible line is only 2dp thick.
    // Custom track keeps the saved thickness and opacity independent of touch size.
    Slider(
        value = value.coerceIn(0f, 1f),
        onValueChange = onChange,
        onValueChangeFinished = onChangeFinished,
        modifier = Modifier.fillMaxWidth().height(touchHeight).then(modifier),
        colors = SliderDefaults.colors(
            thumbColor = played,
            activeTrackColor = played,
            inactiveTrackColor = unplayed
        ),
        thumb = {
            if (controlsVisible) {
                Box(
                    Modifier.size((thickness + 8f).dp)
                        .background(played, CircleShape)
                )
            }
        },
        track = { state ->
            Box(
                Modifier.fillMaxWidth().height(thickness.dp)
                    .background(unplayed, CircleShape)
            ) {
                if (buffered > 0f) Box(
                    Modifier.fillMaxWidth(buffered.coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .background(unplayed, CircleShape)
                )
                Box(
                    Modifier.fillMaxWidth(state.value.coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .background(played, CircleShape)
                )
            }
        }
    )
}

@Composable
private fun TimeLabels(current: () -> Long, duration: Long) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(PlayerMath.durationLabel(current()), color = Color.White,
            style = MaterialTheme.typography.labelSmall)
        Text(PlayerMath.durationLabel(duration), color = Color.White,
            style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun ProgressLine(
    current: () -> Long, bufferedTo: () -> Long, duration: Long,
    onSeek: (Float) -> Unit, onSeekFinished: () -> Unit,
    size: Float, opacity: Float, controlsVisible: Boolean,
    touchHeight: Dp, modifier: Modifier
) {
    val length = duration.coerceAtLeast(1L).toFloat()
    Timeline(
        (current() / length).coerceIn(0f, 1f), onSeek, size, opacity, controlsVisible,
        onChangeFinished = onSeekFinished,
        buffered = (bufferedTo() / length).coerceIn(0f, 1f),
        touchHeight = touchHeight, modifier = modifier
    )
}

/** The gallery's thumbnail, until the video itself has a picture. */
@Composable
private fun VideoPoster(media: LocalMedia, modifier: Modifier) {
    val context = LocalContext.current
    val file by produceState(
        if (CloudDrive.isCloud(media)) CloudThumbs.cached(context, media) else VideoFrames.cached(context, media),
        media.key
    ) {
        if (value == null) value = if (CloudDrive.isCloud(media)) CloudThumbs.load(context, media)
            else if (media.id > 0) VideoFrames.load(context, media) else null
    }
    file?.let {
        AsyncImage(
            model = ImageRequest.Builder(context).data(it).crossfade(false).build(),
            contentDescription = null, contentScale = ContentScale.Fit, modifier = modifier
        )
    }
}

/**
 * Measures how smoothly a video played and writes one line to the debug log: time to the
 * first picture, stalls, waits after seeking and frames the phone did not show in time.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class StreamStats(private val media: LocalMedia) :
    androidx.media3.exoplayer.analytics.AnalyticsListener {
    private var opened = 0L
    private var running = false
    private var dropped = 0
    private var firstPicture = -1L
    private var waitingSince = -1L
    private var afterSeek = false
    private var stalls = 0
    private var stallMs = 0L
    private var seeks = 0
    private var seekMs = 0L

    /** The video came on screen, [ready] = its picture was already there. */
    fun begin(ready: Boolean) {
        if (running) return
        running = true
        opened = android.os.SystemClock.elapsedRealtime()
        firstPicture = if (ready) 0L else -1L
        waitingSince = -1L; afterSeek = false
        stalls = 0; stallMs = 0L; seeks = 0; seekMs = 0L; dropped = 0
    }

    override fun onDroppedVideoFrames(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
        if (running) dropped += droppedFrames
    }

    override fun onRenderedFirstFrame(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
        if (running && firstPicture < 0) firstPicture = android.os.SystemClock.elapsedRealtime() - opened
    }

    override fun onPositionDiscontinuity(
        eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int
    ) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK) afterSeek = true
    }

    override fun onPlaybackStateChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, playbackState: Int) {
        if (!running) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (playbackState == Player.STATE_BUFFERING) {
            if (firstPicture >= 0 && waitingSince < 0) waitingSince = now
        } else {
            if (playbackState == Player.STATE_READY && waitingSince >= 0) {
                if (afterSeek) { seeks++; seekMs += now - waitingSince }
                else { stalls++; stallMs += now - waitingSince }
            }
            waitingSince = -1L
            afterSeek = false
        }
    }

    fun log() {
        if (!running || !media.isVideo) return
        running = false
        // Videos on the phone: only worth a line when something was not smooth.
        if (!CloudDrive.isCloud(media) && dropped == 0 && stalls == 0 &&
            firstPicture in 0L..1_000L) return
        val mbps = if (media.durationMs > 0) media.size * 8.0 / media.durationMs / 1000 else 0.0
        AppLog.i("Player", "${if (CloudDrive.isCloud(media)) "雲端" else "本機"}播放統計 ${AppLog.file(media.name)}：%.1f Mbps，首畫面 %s，卡頓 %d 次共 %d ms，跳轉 %d 次平均 %d ms，掉格 %d"
            .format(mbps, if (firstPicture >= 0) "$firstPicture ms"
                else "未出現（等了 ${android.os.SystemClock.elapsedRealtime() - opened} ms）", stalls, stallMs, seeks, if (seeks > 0) seekMs / seeks else 0L, dropped))
    }
}

internal fun isOnline(context: android.content.Context): Boolean {
    val manager = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return true
    return manager.getNetworkCapabilities(manager.activeNetwork)
        ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
}

private fun boundedPan(pan: Offset, zoom: Float, width: Float, height: Float): Offset {
    val dx = (zoom - 1f).coerceAtLeast(0f) * width / 2f
    val dy = (zoom - 1f).coerceAtLeast(0f) * height / 2f
    return Offset(pan.x.coerceIn(-dx, dx), pan.y.coerceIn(-dy, dy))
}

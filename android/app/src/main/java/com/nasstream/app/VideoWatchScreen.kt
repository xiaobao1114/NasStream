package com.nasstream.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun VideoWatchScreen(
    state: AppState,
    item: VideoItem,
    onBack: () -> Unit,
    onSelectRelated: (VideoItem) -> Unit,
    onJumpToGenre: (String) -> Unit,
    onJumpToActorOrAuthor: (String) -> Unit,
    onDeleted: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val maxVolume = remember { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }

    val configOrientation = LocalConfiguration.current.orientation
    val view = LocalView.current
    var isManualFullscreen by remember { mutableStateOf(false) }
    val isFullscreen = isManualFullscreen || configOrientation == Configuration.ORIENTATION_LANDSCAPE
    val latestIsFullscreen by rememberUpdatedState(isFullscreen)

    fun applyImmersiveBars(fullscreen: Boolean) {
        val win = activity?.window ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val desiredCutout = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if (win.attributes.layoutInDisplayCutoutMode != desiredCutout) {
                win.attributes = win.attributes.apply {
                    layoutInDisplayCutoutMode = desiredCutout
                }
            }
        }
        val controller = WindowCompat.getInsetsController(win, view)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullscreen) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.statusBars())
            controller.show(WindowInsetsCompat.Type.navigationBars())
        }
    }

    fun setFullscreenMode(enable: Boolean) {
        isManualFullscreen = enable
        activity?.requestedOrientation = if (enable) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        applyImmersiveBars(enable)
    }

    DisposableEffect(activity, view) {
        applyImmersiveBars(latestIsFullscreen)
        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) {
                applyImmersiveBars(latestIsFullscreen)
            }
        }
        val vto = view.viewTreeObserver
        if (vto.isAlive) {
            vto.addOnWindowFocusChangeListener(focusListener)
        }
        onDispose {
            val curVto = view.viewTreeObserver
            if (curVto.isAlive) {
                curVto.removeOnWindowFocusChangeListener(focusListener)
            }
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            activity?.window?.let { win ->
                val lp = win.attributes
                if (lp.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
                    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    win.attributes = lp
                }
                WindowCompat.getInsetsController(win, view)
                    .show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    BackHandler {
        if (isManualFullscreen) {
            setFullscreenMode(false)
        } else {
            onBack()
        }
    }

    val exoPlayer = remember { createNasStreamExoPlayer(context, state) }

    val latestItem by rememberUpdatedState(item)
    val lifecycleOwner = LocalLifecycleOwner.current
    var wasPlayingBeforePause by remember { mutableStateOf(false) }
    DisposableEffect(lifecycleOwner, exoPlayer) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    val posSec = exoPlayer.currentPosition.coerceAtLeast(0L) / 1000.0
                    if (posSec > 1.0) {
                        state.recordWatch(latestItem, posSec = posSec, refreshState = false)
                    }
                    wasPlayingBeforePause = exoPlayer.isPlaying
                    exoPlayer.pause()
                }
                Lifecycle.Event.ON_RESUME -> {
                    applyImmersiveBars(latestIsFullscreen)
                    if (wasPlayingBeforePause) {
                        wasPlayingBeforePause = false
                        exoPlayer.play()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            exoPlayer.release()
        }
    }

    var isPlaying by remember { mutableStateOf(true) }
    var isBuffering by remember { mutableStateOf(true) }
    var showControls by remember { mutableStateOf(true) }
    var currentPosMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var isSeeking by remember { mutableStateOf(false) }
    var seekPreviewMs by remember { mutableLongStateOf(0L) }
    var baseSpeed by remember { mutableFloatStateOf(1.0f) }
    var isBoosting by remember { mutableStateOf(false) }
    var isMuted by remember { mutableStateOf(false) }
    var useTranscode by remember { mutableStateOf(false) }
    var playerErrorMsg by remember { mutableStateOf<String?>(null) }
    var subtitlesEnabled by remember { mutableStateOf(true) }
    var subtitleTracks by remember { mutableStateOf<List<SubtitleTrack>>(emptyList()) }
    var selectedSubIndex by remember { mutableIntStateOf(0) }
    var exoLoadedHasSubTracks by remember { mutableStateOf(false) }

    var aiSubEnabled by remember { mutableStateOf(false) }
    var aiCues by remember { mutableStateOf<List<LiveSubtitleCue>>(emptyList()) }
    var aiComplete by remember { mutableStateOf(false) }
    var aiLoading by remember { mutableStateOf(false) }
    var aiError by remember { mutableStateOf<String?>(null) }
    var aiCoveredIntervals by remember { mutableStateOf<List<Pair<Double, Double>>>(emptyList()) }
    val aiInFlightBuckets = remember { mutableStateMapOf<Int, Boolean>() }
    val aiFailedBucketAt = remember { mutableStateMapOf<Int, Long>() }
    var activeAiCue by remember { mutableStateOf<LiveSubtitleCue?>(null) }
    val currentRelState = rememberUpdatedState(item.rel)

    var gestureHudText by remember { mutableStateOf<String?>(null) }
    var playerBoxSize by remember { mutableStateOf(IntSize.Zero) }
    var brightnessLevel by remember {
        val cur = activity?.window?.attributes?.screenBrightness ?: -1f
        mutableFloatStateOf(if (cur in 0f..1f) cur else 0.5f)
    }
    var volumeLevel by remember {
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        mutableFloatStateOf(cur.toFloat() / maxVolume.toFloat())
    }

    var expandPlot by remember(item.rel) { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showDeleteOfflineConfirm by remember { mutableStateOf(false) }
    var showTagDialog by remember { mutableStateOf(false) }
    var showShareSheet by remember(item.rel) { mutableStateOf(false) }
    var resumeBannerText by remember(item.rel) { mutableStateOf<String?>(null) }

    LaunchedEffect(isFullscreen, showControls, showDeleteConfirm, showDeleteOfflineConfirm, showTagDialog, showShareSheet) {
        applyImmersiveBars(isFullscreen)
    }

    // Auto-hide HUD controls during active playback
    LaunchedEffect(showControls, isPlaying, isSeeking, showDeleteConfirm, showDeleteOfflineConfirm, showTagDialog, showShareSheet) {
        if (showControls && isPlaying && !isSeeking && !showDeleteConfirm && !showDeleteOfflineConfirm && !showTagDialog && !showShareSheet) {
            delay(3500L)
            showControls = false
        }
    }

    LaunchedEffect(resumeBannerText) {
        if (resumeBannerText != null) {
            delay(2800L)
            resumeBannerText = null
        }
    }

    fun formatMs(ms: Long): String = formatDurationMs(ms)

    fun buildMediaItem(uri: Uri, tracks: List<SubtitleTrack>, activeIdx: Int): MediaItem =
        buildNasStreamMediaItem(state, uri, tracks, activeIdx)

    LaunchedEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = (playbackState == Player.STATE_BUFFERING)
                if (exoPlayer.duration > 0) durationMs = exoPlayer.duration
            }
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }
            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                if (!useTranscode) {
                    useTranscode = true
                } else {
                    playerErrorMsg = error.localizedMessage ?: "播放出错 (${error.errorCodeName})"
                }
            }
        }
        exoPlayer.addListener(listener)
        try {
            while (true) {
                if (!isSeeking) {
                    currentPosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                }
                if (exoPlayer.duration > 0) durationMs = exoPlayer.duration
                delay(250)
            }
        } finally {
            exoPlayer.removeListener(listener)
        }
    }

    // Save outgoing video's playback position on switch or exit
    DisposableEffect(item.rel) {
        val trackedItem = item
        onDispose {
            val posSec = exoPlayer.currentPosition.coerceAtLeast(0L) / 1000.0
            if (posSec > 1.0) {
                state.recordWatch(trackedItem, posSec = posSec, refreshState = false)
            }
        }
    }

    // Periodic progress persistence every 10s while playing
    LaunchedEffect(item.rel) {
        while (true) {
            delay(10_000L)
            if (exoPlayer.isPlaying) {
                val posSec = exoPlayer.currentPosition.coerceAtLeast(0L) / 1000.0
                if (posSec > 1.0) {
                    state.recordWatch(item, posSec = posSec, refreshState = false)
                }
            }
        }
    }

    LaunchedEffect(item.rel) {
        // Stop old video immediately before async subtitle fetch to prevent ghost audio
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        isBoosting = false
        useTranscode = false
        playerErrorMsg = null
        isSeeking = false
        durationMs = (item.dur * 1000L).coerceAtLeast(0L)
        aiSubEnabled = false
        aiCues = emptyList()
        aiComplete = false
        aiLoading = false
        aiError = null
        aiCoveredIntervals = emptyList()
        aiInFlightBuckets.clear()
        aiFailedBucketAt.clear()
        activeAiCue = null
        exoLoadedHasSubTracks = false
        subtitleTracks = emptyList()
        selectedSubIndex = 0

        // Capture saved resume position BEFORE recording watch ("点开就算看过")
        val savedPosSec = state.lastWatchedPosSec(item.rel)
        val shouldResume = savedPosSec > 5.0 && (item.dur <= 0 || savedPosSec < item.dur - 10.0)
        val startPosMs = if (shouldResume) (savedPosSec * 1000.0).toLong() else 0L
        currentPosMs = startPosMs
        state.recordWatch(item, posSec = if (shouldResume) savedPosSec else 0.0, refreshState = true)
        if (shouldResume) {
            resumeBannerText = "已为您续播至 ${formatSecClock(savedPosSec)}"
        }

        val tracks = if (item.hasSub) state.fetchSubtitles(item.rel) else emptyList()
        subtitleTracks = tracks
        exoLoadedHasSubTracks = tracks.isNotEmpty()
        exoPlayer.setMediaItem(buildMediaItem(state.playbackUri(item), tracks, 0), startPosMs)
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitlesEnabled)
            .build()
        exoPlayer.volume = if (isMuted) 0f else 1f
        exoPlayer.playbackParameters = PlaybackParameters(baseSpeed)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
    }

    LaunchedEffect(item.rel, useTranscode) {
        if (useTranscode) {
            val resumeMs = exoPlayer.currentPosition.coerceAtLeast(currentPosMs)
            playerErrorMsg = null
            isBuffering = true
            exoLoadedHasSubTracks = subtitleTracks.isNotEmpty()
            exoPlayer.setMediaItem(
                buildMediaItem(Uri.parse(state.transcodeStreamUrl(item.rel)), subtitleTracks, selectedSubIndex),
                resumeMs
            )
            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitlesEnabled)
                .build()
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
        }
    }

    LaunchedEffect(item.rel, item.supportsAiSubtitle, aiSubEnabled, exoLoadedHasSubTracks) {
        if (!item.supportsAiSubtitle || !aiSubEnabled || exoLoadedHasSubTracks) {
            activeAiCue = null
            aiLoading = false
            return@LaunchedEffect
        }
        while (true) {
            val posMs = if (isSeeking) seekPreviewMs else exoPlayer.currentPosition.coerceAtLeast(0L)
            val durMs = if (exoPlayer.duration > 0) exoPlayer.duration else durationMs
            activeAiCue = if (subtitleTracks.isEmpty() || subtitlesEnabled) {
                findActiveLiveCue(aiCues, posMs)
            } else {
                null
            }
            if (!aiComplete && !isSeeking) {
                val posSec = posMs / 1000.0
                val totalDurSec = if (durMs > 0L) durMs / 1000.0 else item.dur.toDouble()
                val lookaheadEnd = if (totalDurSec > 1.0) {
                    minOf(posSec + 12.0, (totalDurSec - 0.4).coerceAtLeast(posSec))
                } else {
                    posSec + 12.0
                }
                val uncoveredSec = findUncoveredSecInRange(aiCoveredIntervals, posSec, lookaheadEnd)
                if (uncoveredSec != null) {
                    val bucket = (uncoveredSec / 30.0).toInt().coerceAtLeast(0)
                    val nowMs = System.currentTimeMillis()
                    val lastFail = aiFailedBucketAt[bucket] ?: 0L
                    if (aiInFlightBuckets[bucket] != true && (nowMs - lastFail >= 8000L)) {
                        val targetRel = item.rel
                        val reqPosSec = uncoveredSec
                        aiInFlightBuckets[bucket] = true
                        aiLoading = true
                        launch {
                            try {
                                val res = state.requestAiSubtitle(targetRel, reqPosSec, 45.0)
                                if (currentRelState.value == targetRel) {
                                    res.fold(
                                        onSuccess = { data ->
                                            aiError = null
                                            aiFailedBucketAt.remove(bucket)
                                            aiCues = mergeLiveSubtitleCues(aiCues, data.cues)
                                            val covStart = minOf(data.windowStartSec, reqPosSec).coerceAtLeast(0.0)
                                            val covEnd = maxOf(data.windowEndSec, reqPosSec + 30.0)
                                            aiCoveredIntervals = mergeCoveredIntervals(aiCoveredIntervals, covStart, covEnd)
                                            val latestPos = if (isSeeking) seekPreviewMs else exoPlayer.currentPosition.coerceAtLeast(0L)
                                            if (subtitleTracks.isEmpty() || subtitlesEnabled) {
                                                activeAiCue = findActiveLiveCue(aiCues, latestPos)
                                            }
                                            if (data.complete) {
                                                aiComplete = true
                                                val refreshed = state.fetchSubtitles(targetRel)
                                                if (currentRelState.value == targetRel && refreshed.isNotEmpty()) {
                                                    subtitleTracks = refreshed
                                                    subtitlesEnabled = true
                                                }
                                            }
                                        },
                                        onFailure = { err ->
                                            aiFailedBucketAt[bucket] = System.currentTimeMillis()
                                            aiError = err.message ?: "AI 字幕识别失败"
                                        }
                                    )
                                }
                            } finally {
                                if (currentRelState.value == targetRel) {
                                    aiInFlightBuckets.remove(bucket)
                                    aiLoading = aiInFlightBuckets.isNotEmpty()
                                }
                            }
                        }
                    }
                }
            }
            delay(250)
        }
    }

    // Smart Related Recommendations (using precomputed actorList)
    val actorList = item.actorList
    val relatedVideos = remember(item.rel, state.allVideos) {
        val actorSet = actorList.toSet()
        val genreSet = item.genres.toSet()
        state.allVideos
            .asSequence()
            .filter { it.rel != item.rel }
            .map { cand ->
                var score = 0
                if (actorSet.isNotEmpty() && cand.actorList.isNotEmpty()) {
                    score += cand.actorList.count { it in actorSet } * 5
                }
                if (genreSet.isNotEmpty()) {
                    score += cand.genres.count { it in genreSet } * 2
                }
                if (cand.author == item.author && item.author != "unknown") score += 3
                if (cand.source == item.source) score += 1
                cand to score
            }
            .sortedWith(compareByDescending<Pair<VideoItem, Int>> { it.second }.thenByDescending { it.first.mtime })
            .take(28)
            .map { it.first }
            .toList()
    }

    fun openExternal() {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(state.externalVideoStreamUrl(item.rel)), "video/*")
            putExtra("title", item.displayTitle)
        }
        try {
            context.startActivity(Intent.createChooser(intent, "选择外部播放器"))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "未找到外部播放器", Toast.LENGTH_SHORT).show()
        }
    }

    val latestDurationMs by rememberUpdatedState(durationMs)
    val latestItemDurSec by rememberUpdatedState(item.dur)
    val latestPlayerBoxSize by rememberUpdatedState(playerBoxSize)
    val latestBrightness by rememberUpdatedState(brightnessLevel)
    val latestVolume by rememberUpdatedState(volumeLevel)
    val latestIsBoosting by rememberUpdatedState(isBoosting)
    val latestBaseSpeed by rememberUpdatedState(baseSpeed)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBg)
    ) {
        // 1. Top Immediate Video Player (16:9 in portrait flush to top edge, full screen in landscape/fullscreen)
        Box(
            modifier = (if (isFullscreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                .background(Color.Black)
                .onSizeChanged { playerBoxSize = it }
                .pointerInput(item.rel) {
                    detectTapGestures(
                        onTap = { showControls = !showControls },
                        onDoubleTap = { if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play() },
                        onLongPress = {
                            isBoosting = true
                            exoPlayer.playbackParameters = PlaybackParameters(2.0f)
                        },
                        onPress = {
                            tryAwaitRelease()
                            if (isBoosting) {
                                isBoosting = false
                                exoPlayer.playbackParameters = PlaybackParameters(latestBaseSpeed)
                            }
                        }
                    )
                }
                .pointerInput(item.rel) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val pointerId = down.id
                        val startX = down.position.x
                        var totalDx = 0f
                        var totalDy = 0f
                        var lockedAxis = 0 // 0 = undecided, 1 = horizontal seek, 2 = vertical brightness/volume
                        val touchSlop = viewConfiguration.touchSlop

                        var startPosMs = 0L
                        var seekDeltaMs = 0L
                        var liveDurMs = 0L
                        var isLeftHalf = true
                        var curBri = latestBrightness
                        var curVol = latestVolume

                        fun resolveLiveDurationMs(): Long {
                            val exoDur = exoPlayer.duration.takeIf { it > 0L && it != C.TIME_UNSET }
                            val stateDur = latestDurationMs.takeIf { it > 0L }
                            val metaDur = (latestItemDurSec * 1000L).takeIf { it > 0L }
                            return exoDur ?: stateDur ?: metaDur ?: 0L
                        }

                        fun resolveBoxWidth(): Float =
                            size.width.toFloat().takeIf { it > 0f }
                                ?: latestPlayerBoxSize.width.toFloat().coerceAtLeast(300f)

                        fun resolveBoxHeight(): Float =
                            size.height.toFloat().takeIf { it > 0f }
                                ?: latestPlayerBoxSize.height.toFloat().coerceAtLeast(300f)

                        fun applySeekStep(dxPx: Float) {
                            liveDurMs = resolveLiveDurationMs()
                            val boxW = resolveBoxWidth()
                            val spanMs = if (liveDurMs > 0L) {
                                liveDurMs.coerceIn(60_000L, 180_000L)
                            } else {
                                120_000L
                            }
                            seekDeltaMs += ((dxPx / boxW) * spanMs).toLong()
                            val maxTarget = if (liveDurMs > 0L) liveDurMs else Long.MAX_VALUE / 2
                            val target = (startPosMs + seekDeltaMs).coerceIn(0L, maxTarget)
                            seekPreviewMs = target
                            val signIcon = if (seekDeltaMs >= 0L) "⏩" else "⏪"
                            val durSuffix = if (liveDurMs > 0L) " / ${formatMs(liveDurMs)}" else ""
                            gestureHudText = "$signIcon ${formatMs(target)}$durSuffix"
                        }

                        var cancelled = false
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == pointerId }
                                    ?: event.changes.firstOrNull()
                                if (change == null || !change.pressed) {
                                    break
                                }
                                if (lockedAxis == 0 && (change.isConsumed || latestIsBoosting)) {
                                    cancelled = true
                                    break
                                }
                                val stepDx = change.positionChange().x
                                val stepDy = change.positionChange().y
                                if (lockedAxis == 0) {
                                    totalDx += stepDx
                                    totalDy += stepDy
                                    val adx = abs(totalDx)
                                    val ady = abs(totalDy)
                                    if (adx > touchSlop || ady > touchSlop) {
                                        if (adx >= ady) {
                                            lockedAxis = 1
                                            startPosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                                            seekDeltaMs = 0L
                                            seekPreviewMs = startPosMs
                                            isSeeking = true
                                            val excessDx = totalDx - sign(totalDx) * touchSlop
                                            applySeekStep(excessDx)
                                            change.consume()
                                        } else if (latestIsFullscreen) {
                                            lockedAxis = 2
                                            val boxW = resolveBoxWidth()
                                            isLeftHalf = startX < boxW * 0.5f
                                            curBri = latestBrightness
                                            curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                                                .toFloat() / maxVolume.toFloat()
                                            volumeLevel = curVol
                                            val excessDy = totalDy - sign(totalDy) * touchSlop
                                            val boxH = resolveBoxHeight()
                                            if (isLeftHalf) {
                                                curBri = (curBri - excessDy / boxH).coerceIn(0.02f, 1f)
                                                brightnessLevel = curBri
                                                activity?.window?.let { win ->
                                                    val lp = win.attributes
                                                    lp.screenBrightness = curBri
                                                    win.attributes = lp
                                                }
                                                gestureHudText = "☀️ 亮度 ${(curBri * 100).toInt()}%"
                                            } else {
                                                curVol = (curVol - excessDy / boxH).coerceIn(0f, 1f)
                                                volumeLevel = curVol
                                                val targetVol = (curVol * maxVolume).roundToInt().coerceIn(0, maxVolume)
                                                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                                                gestureHudText = "🔊 音量 ${(curVol * 100).toInt()}%"
                                            }
                                            change.consume()
                                        } else {
                                            cancelled = true
                                            break
                                        }
                                    }
                                } else if (lockedAxis == 1) {
                                    if (stepDx != 0f) {
                                        applySeekStep(stepDx)
                                    }
                                    change.consume()
                                } else if (lockedAxis == 2) {
                                    if (stepDy != 0f) {
                                        val boxH = resolveBoxHeight()
                                        if (isLeftHalf) {
                                            curBri = (curBri - stepDy / boxH).coerceIn(0.02f, 1f)
                                            brightnessLevel = curBri
                                            activity?.window?.let { win ->
                                                val lp = win.attributes
                                                lp.screenBrightness = curBri
                                                win.attributes = lp
                                            }
                                            gestureHudText = "☀️ 亮度 ${(curBri * 100).toInt()}%"
                                        } else {
                                            curVol = (curVol - stepDy / boxH).coerceIn(0f, 1f)
                                            volumeLevel = curVol
                                            val targetVol = (curVol * maxVolume).roundToInt().coerceIn(0, maxVolume)
                                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                                            gestureHudText = "🔊 音量 ${(curVol * 100).toInt()}%"
                                        }
                                    }
                                    change.consume()
                                }
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            cancelled = true
                            throw e
                        } finally {
                            if (lockedAxis == 1) {
                                if (!cancelled) {
                                    exoPlayer.seekTo(seekPreviewMs)
                                    currentPosMs = seekPreviewMs
                                }
                                isSeeking = false
                                gestureHudText = null
                            } else if (lockedAxis == 2) {
                                gestureHudText = null
                            }
                        }
                    }
                }
        ) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        keepScreenOn = isPlaying
                        subtitleView?.setBottomPaddingFraction(0.10f)
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        player = exoPlayer
                    }
                },
                update = { view ->
                    if (view.player !== exoPlayer) view.player = exoPlayer
                    if (view.keepScreenOn != isPlaying) view.keepScreenOn = isPlaying
                },
                onRelease = { view ->
                    view.keepScreenOn = false
                    view.player = null
                },
                modifier = Modifier.fillMaxSize()
            )

            if (isBuffering) {
                CircularProgressIndicator(color = BiliPink, modifier = Modifier.align(Alignment.Center))
            }

            if (isBoosting) {
                Text(
                    text = "⏩ 2.0x 倍速播放中",
                    color = Color(0xFFFFD60A),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 12.dp)
                        .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(16.dp))
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                )
            }

            gestureHudText?.let { hud ->
                Text(
                    text = hud,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .background(Color.Black.copy(alpha = 0.75f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }

            playerErrorMsg?.let { err ->
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .background(Color.Black.copy(alpha = 0.82f), RoundedCornerShape(12.dp))
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(err, color = Color(0xFFFF8080), fontSize = 12.sp)
                    OutlinedButton(onClick = ::openExternal) {
                        Text("用外部播放器打开", color = Color.White, fontSize = 12.sp)
                    }
                }
            }

            resumeBannerText?.let { msg ->
                Text(
                    text = "⏩ $msg",
                    color = Color.White,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 12.dp, bottom = if (showControls) 42.dp else 14.dp)
                        .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }

            if (item.supportsAiSubtitle && aiSubEnabled && !exoLoadedHasSubTracks) {
                val subBottomPad = when {
                    isFullscreen && showControls -> 46.dp
                    isFullscreen -> 20.dp
                    showControls -> 36.dp
                    else -> 10.dp
                }
                AiSubtitleOverlay(
                    cue = activeAiCue,
                    errorText = if (activeAiCue == null && !aiLoading) aiError else null,
                    isCompact = !isFullscreen,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(
                            start = if (isFullscreen) 48.dp else 14.dp,
                            end = if (isFullscreen) 48.dp else 14.dp,
                            bottom = subBottomPad
                        )
                )
            }

            // Overlay HUD Controls
            if (showControls) {
                val isCurrentPosCovered = aiComplete || isPointCovered(aiCoveredIntervals, currentPosMs / 1000.0)
                val showAiSpinner = aiSubEnabled && aiLoading && (aiCues.isEmpty() || !isCurrentPosCovered)

                // Top bar inside player
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)
                            )
                        )
                        .then(
                            if (isFullscreen) {
                                Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                            } else {
                                Modifier
                            }
                        )
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { if (isManualFullscreen) setFullscreenMode(false) else onBack() },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = Color.White)
                    }
                    Text(
                        text = item.displayTitle,
                        color = Color.White,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(4.dp))
                    if (exoLoadedHasSubTracks && subtitleTracks.isNotEmpty()) {
                        val currentSub = subtitleTracks.getOrNull(selectedSubIndex) ?: subtitleTracks.first()
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = Color.Black.copy(alpha = 0.58f),
                            border = BorderStroke(
                                1.dp,
                                if (subtitlesEnabled) BiliPink.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.24f)
                            ),
                            onClick = {
                                if (subtitleTracks.size > 1 && subtitlesEnabled) {
                                    val nextIdx = selectedSubIndex + 1
                                    if (nextIdx < subtitleTracks.size) {
                                        selectedSubIndex = nextIdx
                                        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
                                            .setPreferredTextLanguage(subtitleTracks[nextIdx].lang)
                                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                            .build()
                                    } else {
                                        subtitlesEnabled = false
                                        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
                                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                            .build()
                                    }
                                } else {
                                    subtitlesEnabled = !subtitlesEnabled
                                    if (subtitlesEnabled) selectedSubIndex = 0
                                    val targetLang = if (subtitlesEnabled) subtitleTracks[0].lang else currentSub.lang
                                    exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
                                        .setPreferredTextLanguage(targetLang)
                                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitlesEnabled)
                                        .build()
                                }
                            }
                        ) {
                            Text(
                                text = if (subtitlesEnabled) {
                                    if (subtitleTracks.size > 1) "CC ${currentSub.label}" else "CC 字幕"
                                } else {
                                    "CC 关"
                                },
                                color = if (subtitlesEnabled) BiliPink else Color.White.copy(alpha = 0.78f),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    } else if (item.supportsAiSubtitle) {
                        AiSubtitleCapsuleButton(
                            enabled = aiSubEnabled,
                            isLoading = showAiSpinner,
                            onClick = {
                                val next = !aiSubEnabled
                                aiSubEnabled = next
                                if (next) {
                                    aiError = null
                                    aiFailedBucketAt.clear()
                                    if (!aiComplete && !isPointCovered(aiCoveredIntervals, currentPosMs / 1000.0)) {
                                        aiLoading = true
                                    }
                                } else {
                                    activeAiCue = null
                                    aiLoading = false
                                }
                            }
                        )
                    }
                    TextButton(
                        onClick = {
                            val speeds = listOf(1.0f, 1.25f, 1.5f, 2.0f)
                            val next = speeds[(speeds.indexOf(baseSpeed) + 1) % speeds.size]
                            baseSpeed = next
                            exoPlayer.playbackParameters = PlaybackParameters(next)
                        }
                    ) {
                        Text("${baseSpeed}x", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }

                // Bottom progress & fullscreen bar inside player
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.80f))
                            )
                        )
                        .then(
                            if (isFullscreen) {
                                Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                            } else {
                                Modifier
                            }
                        )
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    val effDur = durationMs.coerceAtLeast(1L)
                    val sliderVal = ((if (isSeeking) seekPreviewMs else currentPosMs).toFloat() / effDur.toFloat()).coerceIn(0f, 1f)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        IconButton(
                            onClick = { if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play() },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = "播放/暂停",
                                tint = Color.White
                            )
                        }
                        Text(
                            text = formatMs(if (isSeeking) seekPreviewMs else currentPosMs),
                            color = Color.White,
                            fontSize = 11.sp
                        )
                        Slider(
                            value = sliderVal,
                            onValueChange = { frac ->
                                isSeeking = true
                                seekPreviewMs = (frac * effDur).toLong()
                            },
                            onValueChangeFinished = {
                                exoPlayer.seekTo(seekPreviewMs)
                                currentPosMs = seekPreviewMs
                                isSeeking = false
                            },
                            colors = SliderDefaults.colors(
                                thumbColor = BiliPink,
                                activeTrackColor = BiliPink,
                                inactiveTrackColor = Color.White.copy(alpha = 0.28f)
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(32.dp)
                                .padding(horizontal = 6.dp)
                        )
                        Text(
                            text = formatMs(durationMs),
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 11.sp
                        )
                        IconButton(
                            onClick = {
                                isMuted = !isMuted
                                exoPlayer.volume = if (isMuted) 0f else 1f
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                if (isMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                                contentDescription = "静音",
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(
                            onClick = { setFullscreenMode(!isFullscreen) },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                if (isFullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                                contentDescription = "全屏切换",
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }

        // 2. Lower Half (Portrait Only): Video Info + Clickable Tags/Actors + Related Waterfall
        if (!isFullscreen) {
            val isLiked = state.isLiked(item.rel)
            val isFav = state.isFavorite(item.rel)
            val isOff = state.isOffline(item.rel)
            val dlProg = state.downloadProgress[item.rel]

            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Fixed(2),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalItemSpacing = 10.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
            ) {
                // Header card: Title, plot, actors, genres, quick actions
                item(key = "watch_header", span = StaggeredGridItemSpan.FullLine) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // Title + expand plot toggle
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { if (item.plot.isNotBlank()) expandPlot = !expandPlot },
                            verticalAlignment = Alignment.Top
                        ) {
                            Text(
                                text = item.displayTitle,
                                color = Color.White,
                                fontSize = 15.5.sp,
                                lineHeight = 21.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = if (expandPlot) 8 else 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (item.plot.isNotBlank()) {
                                Icon(
                                    if (expandPlot) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = "展开简介",
                                    tint = Color(0xFF9EA2B4),
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }

                        // Metadata subtitle row
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (item.num.isNotBlank()) {
                                Text(
                                    text = item.num,
                                    color = BiliPink,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .background(BiliPink.copy(alpha = 0.16f), RoundedCornerShape(5.dp))
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                            Text("${item.formattedSize} · ${item.date}", color = Color(0xFF85899C), fontSize = 12.sp)
                            if (item.w > 0 && item.h > 0) {
                                Text("${item.w}×${item.h}", color = Color(0xFF85899C), fontSize = 12.sp)
                            }
                        }

                        if (expandPlot && item.plot.isNotBlank()) {
                            Text(
                                text = item.plot,
                                color = Color(0xFFB8BCCF),
                                fontSize = 12.5.sp,
                                lineHeight = 18.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(CardBg, RoundedCornerShape(8.dp))
                                    .padding(10.dp)
                            )
                        }

                        // Clickable Actors & Genres Pills
                        if (actorList.isNotEmpty() || item.genres.isNotEmpty() || (item.author.isNotBlank() && item.author != "unknown")) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                actorList.forEach { actor ->
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = BiliPink.copy(alpha = 0.16f),
                                        border = BorderStroke(1.dp, BiliPink.copy(alpha = 0.38f)),
                                        modifier = Modifier.clickable { onJumpToActorOrAuthor(actor) }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            Icon(Icons.Default.Person, contentDescription = null, tint = BiliPink, modifier = Modifier.size(13.dp))
                                            Text(actor, color = BiliPink, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                                if (actorList.isEmpty() && item.author.isNotBlank() && item.author != "unknown") {
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = Color(0xFF1D9BF0).copy(alpha = 0.16f),
                                        modifier = Modifier.clickable { onJumpToActorOrAuthor(item.author) }
                                    ) {
                                        Text(
                                            text = "@${item.author}",
                                            color = Color(0xFF66B9FF),
                                            fontSize = 11.5.sp,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                                item.genres.take(8).forEach { g ->
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = Color(0xFF1E202C),
                                        modifier = Modifier.clickable { onJumpToGenre(g) }
                                    ) {
                                        Text(
                                            text = "#$g",
                                            color = Color(0xFFC8CCE0),
                                            fontSize = 11.5.sp,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }
                        }

                        // Action Bar (Like, Favorite, WeChat Share, Offline, Tag, External Player, Delete)
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = CardBg,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(horizontal = 6.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                WatchActionBtn(
                                    icon = if (isLiked) Icons.Default.ThumbUp else Icons.Outlined.ThumbUp,
                                    label = if (isLiked) "已点赞" else "点赞",
                                    tint = if (isLiked) BiliPink else Color(0xFFC8CCE0),
                                    onClick = { state.toggleLike(item.rel) }
                                )
                                WatchActionBtn(
                                    icon = if (isFav) Icons.Default.Star else Icons.Outlined.StarBorder,
                                    label = if (isFav) "已收藏" else "收藏",
                                    tint = if (isFav) StarGold else Color(0xFFC8CCE0),
                                    onClick = { state.toggleFavorite(item.rel) }
                                )
                                WatchActionBtn(
                                    icon = Icons.Default.Share,
                                    label = "分享",
                                    tint = Color(0xFFC8CCE0),
                                    onClick = { showShareSheet = true }
                                )
                                WatchActionBtn(
                                    icon = if (isOff) Icons.Default.DownloadDone else Icons.Default.Download,
                                    label = when {
                                        dlProg != null -> "${(dlProg * 100).toInt()}%"
                                        isOff -> "已缓存"
                                        else -> "缓存"
                                    },
                                    tint = if (isOff) Color(0xFF4CD964) else Color(0xFFC8CCE0),
                                    onClick = {
                                        if (isOff) {
                                            showDeleteOfflineConfirm = true
                                        } else {
                                            state.downloadOffline(item) { ok, err ->
                                                if (!ok && !err.isNullOrBlank()) {
                                                    Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                    }
                                )
                                WatchActionBtn(
                                    icon = Icons.AutoMirrored.Filled.Label,
                                    label = "标签",
                                    tint = Color(0xFFC8CCE0),
                                    onClick = { showTagDialog = true }
                                )
                                WatchActionBtn(
                                    icon = Icons.AutoMirrored.Filled.OpenInNew,
                                    label = "外播",
                                    tint = Color(0xFFC8CCE0),
                                    onClick = ::openExternal
                                )
                                if (!item.readonly) {
                                    WatchActionBtn(
                                        icon = Icons.Default.DeleteOutline,
                                        label = "删除",
                                        tint = Color(0xFFFF6B6B),
                                        onClick = { showDeleteConfirm = true }
                                    )
                                }
                            }
                        }

                        HorizontalDivider(color = Color.White.copy(alpha = 0.06f))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "✨ 相关推荐 · 瀑布流 (${relatedVideos.size})",
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "点任意卡片无缝切播",
                                color = Color(0xFF7C8094),
                                fontSize = 11.sp
                            )
                        }
                    }
                }

                // Bottom Related Recommendations Waterfall!
                items(items = relatedVideos, key = { "rel_${it.rel}" }) { relItem ->
                    BiliVideoCard(
                        item = relItem,
                        imageUrl = state.thumbUrl(relItem),
                        isLiked = state.isLiked(relItem.rel),
                        isFav = state.isFavorite(relItem.rel),
                        isOffline = state.isOffline(relItem.rel),
                        isWaterfall = true,
                        onClick = { onSelectRelated(relItem) }
                    )
                }
            }
        }
    }

    if (showDeleteOfflineConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteOfflineConfirm = false },
            containerColor = Color(0xFF1A1B26),
            title = { Text("删除本地离线缓存？", color = Color.White) },
            text = { Text("仅移除手机本地缓存文件，不影响 NAS 原文件。", color = Color(0xFFB8BCCF), fontSize = 13.sp) },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteOfflineConfirm = false
                    state.deleteOffline(item.rel)
                    Toast.makeText(context, "已删除本地缓存", Toast.LENGTH_SHORT).show()
                }) {
                    Text("确认删除", color = Color(0xFFFF5555))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteOfflineConfirm = false }) {
                    Text("取消", color = Color.Gray)
                }
            }
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = Color(0xFF1A1B26),
            title = { Text("删除该视频？", color = Color.White) },
            text = { Text("将从 NAS 彻底移除该视频文件：\n${item.displayTitle}", color = Color(0xFFB8BCCF), fontSize = 13.sp) },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    state.deleteRemoteVideo(item) { ok, err ->
                        if (ok) {
                            Toast.makeText(context, "已从 NAS 删除", Toast.LENGTH_SHORT).show()
                            onDeleted()
                        } else {
                            Toast.makeText(context, "删除失败: ${err ?: "未知错误"}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }) {
                    Text("确认删除", color = Color(0xFFFF5555))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("取消", color = Color.Gray)
                }
            }
        )
    }

    if (showTagDialog) {
        var newTagText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showTagDialog = false },
            containerColor = Color(0xFF1A1B26),
            title = { Text("自定义分类标签", color = Color.White, fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.allTags.forEach { tag ->
                            val has = state.tagsFor(item.rel).contains(tag)
                            FilterChip(
                                selected = has,
                                onClick = { state.toggleTag(tag, item.rel) },
                                label = { Text(tag, fontSize = 12.sp) }
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = newTagText,
                            onValueChange = { newTagText = it },
                            placeholder = { Text("新建标签名", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            if (newTagText.isNotBlank()) {
                                val t = newTagText.trim()
                                state.addCustomTag(t)
                                state.toggleTag(t, item.rel)
                                newTagText = ""
                            }
                        }) {
                            Text("添加", color = BiliPink)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTagDialog = false }) {
                    Text("完成", color = BiliPink)
                }
            }
        )
    }

    if (showShareSheet) {
        WeChatShareSheet(
            state = state,
            item = item,
            onDismiss = { showShareSheet = false }
        )
    }
}

@Composable
fun AiSubtitleCapsuleButton(
    enabled: Boolean,
    isLoading: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = Color.Black.copy(alpha = 0.58f),
        border = BorderStroke(
            1.dp,
            if (enabled) BiliPink.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.24f)
        ),
        onClick = onClick,
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (enabled && isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(11.dp),
                    strokeWidth = 1.6.dp,
                    color = BiliPink
                )
                Text(
                    text = "AI 识别中…",
                    color = BiliPink,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            } else {
                Text(
                    text = "✨ AI 字幕",
                    color = if (enabled) BiliPink else Color.White.copy(alpha = 0.88f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
fun AiSubtitleOverlay(
    cue: LiveSubtitleCue?,
    errorText: String? = null,
    isCompact: Boolean = false,
    modifier: Modifier = Modifier
) {
    // Pure Box/Column without clickable or pointerInput -> 100% pointer-input pass-through!
    if (cue != null) {
        val (primaryLine, secondaryLine) = remember(cue) {
            if (cue.zh.isNotBlank()) {
                val sec = cue.orig.takeIf { it.isNotBlank() && !it.equals(cue.zh, ignoreCase = true) }
                cue.zh to sec
            } else {
                val lines = cue.text.lines().map { it.trim() }.filter { it.isNotEmpty() }
                when {
                    lines.isEmpty() -> "" to null
                    lines.size == 1 -> lines[0] to null
                    else -> lines[0] to lines.drop(1).joinToString(" ")
                }
            }
        }
        if (primaryLine.isNotEmpty()) {
            Box(
                modifier = modifier,
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier
                        .background(Color.Black.copy(alpha = 0.68f), RoundedCornerShape(8.dp))
                        .padding(
                            horizontal = if (isCompact) 10.dp else 14.dp,
                            vertical = if (isCompact) 5.dp else 7.dp
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = primaryLine,
                        color = Color.White,
                        fontSize = if (isCompact) 13.sp else 15.5.sp,
                        lineHeight = if (isCompact) 17.sp else 20.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )
                    if (!secondaryLine.isNullOrBlank()) {
                        Text(
                            text = secondaryLine,
                            color = Color(0xFFE2E8F0).copy(alpha = 0.82f),
                            fontSize = if (isCompact) 11.sp else 12.5.sp,
                            lineHeight = if (isCompact) 14.sp else 16.5.sp,
                            fontWeight = FontWeight.Normal,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    } else if (!errorText.isNullOrBlank()) {
        Box(
            modifier = modifier,
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "AI 字幕暂不可用：$errorText",
                color = Color(0xFFFF9E9E),
                fontSize = if (isCompact) 11.sp else 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.68f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }
    }
}

@Composable
private fun WatchActionBtn(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .widthIn(min = 48.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 2.dp)
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(21.dp))
        Spacer(Modifier.height(3.dp))
        Text(label, color = tint, fontSize = 11.sp)
    }
}

fun buildWeChatShareText(video: VideoItem, result: ShareResult): String {
    val cleanTitle = video.title.ifBlank { result.title.ifBlank { video.displayTitle } }
    return "🎬 给你分享一个视频：《${cleanTitle}》\n👉 点开直接在线看：${result.shareUrl}\n（有效期至 ${result.expiresAt}）"
}

fun copyShareToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("NasStream 分享链接", text))
    Toast.makeText(context, "已复制分享链接，可直接粘贴到微信", Toast.LENGTH_SHORT).show()
}

fun shareToWeChatFriend(context: Context, shareText: String) {
    // 1. Direct WeChat friend selector (com.tencent.mm / ShareImgUI) if installed
    val directWeChat = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, shareText)
        component = ComponentName("com.tencent.mm", "com.tencent.mm.ui.tools.ShareImgUI")
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(directWeChat)
        return
    } catch (_: Exception) {
        // Fallback to package-targeted or system chooser
    }

    // 2. Package-targeted WeChat intent fallback
    val pkgWeChat = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, shareText)
        setPackage("com.tencent.mm")
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(pkgWeChat)
        return
    } catch (_: Exception) {
        // Fallback to standard Android share sheet
    }

    // 3. Graceful fallback to Android system share sheet
    val genericSend = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, shareText)
    }
    try {
        val chooser = Intent.createChooser(genericSend, "分享给微信好友").apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    } catch (_: ActivityNotFoundException) {
        copyShareToClipboard(context, shareText)
    }
}

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WeChatShareSheet(
    state: AppState,
    item: VideoItem,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val WeChatGreen = Color(0xFF07C160)
    val ttlOptions = remember {
        listOf(
            24 to "24小时",
            72 to "3天 (默认)",
            168 to "7天"
        )
    }
    var selectedTtlHours by remember { mutableIntStateOf(72) }
    val sessionCache = remember(item.rel) { mutableStateMapOf<Int, ShareResult>() }
    var shareResult by remember { mutableStateOf<ShareResult?>(null) }
    var isGenerating by remember { mutableStateOf(true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var reloadNonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(item.rel, selectedTtlHours, reloadNonce) {
        val cached = sessionCache[selectedTtlHours]
        if (cached != null) {
            shareResult = cached
            errorMsg = null
            isGenerating = false
        } else {
            isGenerating = true
            errorMsg = null
            val res = state.createShareLink(
                videoId = item.id,
                ttlHours = selectedTtlHours,
                rel = item.rel
            )
            res.fold(
                onSuccess = { sr ->
                    sessionCache[selectedTtlHours] = sr
                    shareResult = sr
                    errorMsg = null
                },
                onFailure = { err ->
                    shareResult = null
                    errorMsg = err.message ?: "生成分享链接失败，请确认手机已连接 NAS"
                }
            )
            isGenerating = false
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF151620),
        contentColor = Color.White
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Sheet Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .background(WeChatGreen.copy(alpha = 0.18f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Default.Share,
                        contentDescription = null,
                        tint = Color(0xFF28D87B),
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "分享给微信好友",
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = item.displayTitle,
                        color = Color(0xFF9EA2B4),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // 1. Validity Picker (24小时 / 3天 (默认) / 7天)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "链接有效期",
                    color = Color(0xFF9EA2B4),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ttlOptions.forEach { (hours, label) ->
                        val isSelected = selectedTtlHours == hours
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) BiliPink.copy(alpha = 0.20f) else Color(0xFF1F2130),
                            border = BorderStroke(
                                1.dp,
                                if (isSelected) BiliPink else Color.White.copy(alpha = 0.08f)
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .clickable { selectedTtlHours = hours }
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(vertical = 9.dp)
                            ) {
                                Text(
                                    text = label,
                                    color = if (isSelected) BiliPink else Color(0xFFD8DCE8),
                                    fontSize = 12.5.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            }

            // 2. Link Generation & Preview Card
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFF1C1E2B),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                val activeResult = shareResult
                when {
                    isGenerating -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.2.dp,
                                color = BiliPink
                            )
                            Text(
                                text = "正在生成公网 HTTPS 专属观看链接...",
                                color = Color(0xFFB8BCCF),
                                fontSize = 13.sp
                            )
                        }
                    }
                    errorMsg != null -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = errorMsg ?: "生成失败",
                                color = Color(0xFFFF7B7B),
                                fontSize = 12.5.sp,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    sessionCache.remove(selectedTtlHours)
                                    reloadNonce++
                                }
                            ) {
                                Text("重试", color = BiliPink, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    activeResult != null -> {
                        val previewText = buildWeChatShareText(item, activeResult)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { copyShareToClipboard(context, previewText) }
                                .padding(13.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = previewText,
                                color = Color(0xFFECEEF6),
                                fontSize = 12.5.sp,
                                lineHeight = 18.5.sp
                            )
                            HorizontalDivider(color = Color.White.copy(alpha = 0.06f))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "🔒 单条签名隔离 · 好友无需登录点开即看",
                                    color = Color(0xFF85899C),
                                    fontSize = 11.sp
                                )
                                Text(
                                    text = "点卡片复制全文",
                                    color = BiliPink,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            }

            // 3. Primary WeChat Share + Secondary Copy Link Buttons
            val readyResult = shareResult
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        if (readyResult != null) {
                            val text = buildWeChatShareText(item, readyResult)
                            shareToWeChatFriend(context, text)
                        }
                    },
                    enabled = !isGenerating && readyResult != null,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = WeChatGreen,
                        disabledContainerColor = WeChatGreen.copy(alpha = 0.35f)
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                ) {
                    Icon(
                        Icons.Default.Share,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "发送给微信好友",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }

                OutlinedButton(
                    onClick = {
                        if (readyResult != null) {
                            copyShareToClipboard(context, readyResult.shareUrl)
                        }
                    },
                    enabled = !isGenerating && readyResult != null,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = Color(0xFFE8ECF8),
                        disabledContentColor = Color.White.copy(alpha = 0.35f)
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                ) {
                    Icon(
                        Icons.Default.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "仅复制链接",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

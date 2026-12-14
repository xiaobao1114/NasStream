package com.nasstream.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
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

@OptIn(UnstableApi::class)
@Composable
fun FeedScreen(
    state: AppState,
    items: List<VideoItem>,
    initialIndex: Int,
    onIndexChanged: (Int) -> Unit
) {
    if (items.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            Text("当前筛选下暂无视频", color = Color.Gray)
        }
        return
    }

    val context = LocalContext.current
    val activity = context as? Activity
    val view = LocalView.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val latestIsLandscape by rememberUpdatedState(isLandscape)

    fun syncFeedSystemBars(landscape: Boolean) {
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
        if (landscape) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    DisposableEffect(activity, view) {
        syncFeedSystemBars(latestIsLandscape)
        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) {
                syncFeedSystemBars(latestIsLandscape)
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

    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val maxVolume = remember { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    val scope = rememberCoroutineScope()

    val safeStart = initialIndex.coerceIn(0, items.lastIndex)
    val pagerState = rememberPagerState(initialPage = safeStart) { items.size }

    LaunchedEffect(initialIndex) {
        val target = initialIndex.coerceIn(0, items.lastIndex)
        if (pagerState.currentPage != target) {
            pagerState.scrollToPage(target)
        }
    }

    LaunchedEffect(pagerState.currentPage) {
        onIndexChanged(pagerState.currentPage)
    }

    val exoPlayer = remember { createNasStreamExoPlayer(context, state) }

    val activeItem = items[pagerState.currentPage.coerceIn(0, items.lastIndex)]
    val latestActiveItem by rememberUpdatedState(activeItem)
    val lifecycleOwner = LocalLifecycleOwner.current
    var wasPlayingBeforePause by remember { mutableStateOf(false) }
    DisposableEffect(lifecycleOwner, exoPlayer) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    val posSec = exoPlayer.currentPosition.coerceAtLeast(0L) / 1000.0
                    if (posSec > 2.0) {
                        state.recordWatch(latestActiveItem, posSec = posSec, refreshState = false)
                    }
                    wasPlayingBeforePause = exoPlayer.isPlaying
                    exoPlayer.pause()
                }
                Lifecycle.Event.ON_RESUME -> {
                    syncFeedSystemBars(latestIsLandscape)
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

    var isMuted by remember { mutableStateOf(false) }
    var baseSpeed by remember { mutableFloatStateOf(1.0f) }
    var isBoosting by remember { mutableStateOf(false) }
    var isBuffering by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(true) }
    var showControls by remember { mutableStateOf(true) }
    var currentPosMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var isSeeking by remember { mutableStateOf(false) }
    var seekPreviewMs by remember { mutableLongStateOf(0L) }
    var playerErrorMsg by remember { mutableStateOf<String?>(null) }
    var useTranscode by remember { mutableStateOf(false) }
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

    var showTagDialogFor by remember { mutableStateOf<VideoItem?>(null) }
    var showPlotDialogFor by remember { mutableStateOf<VideoItem?>(null) }
    var shareTarget by remember { mutableStateOf<VideoItem?>(null) }
    var deleteTarget by remember { mutableStateOf<VideoItem?>(null) }
    var deleteOfflineTarget by remember { mutableStateOf<VideoItem?>(null) }
    var deleteError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(isLandscape, showControls, showTagDialogFor, showPlotDialogFor, shareTarget, deleteTarget, deleteOfflineTarget) {
        syncFeedSystemBars(isLandscape)
    }

    // Auto-hide HUD controls after 3.5s during playback
    LaunchedEffect(showControls, isPlaying, isSeeking, showTagDialogFor, showPlotDialogFor, shareTarget, deleteTarget, deleteOfflineTarget) {
        if (showControls && isPlaying && !isSeeking && showTagDialogFor == null && showPlotDialogFor == null && shareTarget == null && deleteTarget == null && deleteOfflineTarget == null) {
            delay(3500L)
            showControls = false
        }
    }

    var gestureHudText by remember { mutableStateOf<String?>(null) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var brightnessLevel by remember {
        val cur = activity?.window?.attributes?.screenBrightness ?: -1f
        mutableFloatStateOf(if (cur in 0f..1f) cur else 0.5f)
    }
    var volumeLevel by remember {
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        mutableFloatStateOf(cur.toFloat() / maxVolume.toFloat())
    }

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
                    playerErrorMsg = error.localizedMessage ?: "无法解码或加载该视频 (${error.errorCodeName})"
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

    val currentRelState = rememberUpdatedState(activeItem.rel)
    fun buildMediaItem(uri: Uri, tracks: List<SubtitleTrack>, activeIdx: Int): MediaItem =
        buildNasStreamMediaItem(state, uri, tracks, activeIdx)

    // Record watch after page settles (~1.0s) so fast swipes don't spam requests, plus periodic 10s save
    LaunchedEffect(activeItem.rel) {
        delay(1000L)
        state.recordWatch(activeItem, posSec = exoPlayer.currentPosition.coerceAtLeast(0L) / 1000.0, refreshState = false)
        while (true) {
            delay(10_000L)
            if (exoPlayer.isPlaying) {
                val posSec = exoPlayer.currentPosition.coerceAtLeast(0L) / 1000.0
                if (posSec > 1.0) {
                    state.recordWatch(activeItem, posSec = posSec, refreshState = false)
                }
            }
        }
    }

    DisposableEffect(activeItem.rel) {
        val tracked = activeItem
        onDispose {
            val posSec = exoPlayer.currentPosition.coerceAtLeast(0L) / 1000.0
            if (posSec > 2.0) {
                state.recordWatch(tracked, posSec = posSec, refreshState = false)
            }
        }
    }

    LaunchedEffect(activeItem.rel) {
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        isBoosting = false
        useTranscode = false
        playerErrorMsg = null
        isSeeking = false
        currentPosMs = 0L
        durationMs = (activeItem.dur * 1000L).coerceAtLeast(0L)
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
        val tracks = if (activeItem.hasSub) state.fetchSubtitles(activeItem.rel) else emptyList()
        subtitleTracks = tracks
        exoLoadedHasSubTracks = tracks.isNotEmpty()
        exoPlayer.setMediaItem(buildMediaItem(state.playbackUri(activeItem), tracks, 0))
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitlesEnabled)
            .build()
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
        exoPlayer.volume = if (isMuted) 0f else 1f
        exoPlayer.playbackParameters = PlaybackParameters(baseSpeed)
    }

    LaunchedEffect(activeItem.rel, useTranscode) {
        if (useTranscode) {
            playerErrorMsg = null
            isBuffering = true
            exoLoadedHasSubTracks = subtitleTracks.isNotEmpty()
            exoPlayer.setMediaItem(
                buildMediaItem(
                    Uri.parse(state.transcodeStreamUrl(activeItem.rel)),
                    subtitleTracks,
                    selectedSubIndex
                )
            )
            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitlesEnabled)
                .build()
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
        }
    }

    LaunchedEffect(activeItem.rel, activeItem.supportsAiSubtitle, aiSubEnabled, exoLoadedHasSubTracks) {
        if (!activeItem.supportsAiSubtitle || !aiSubEnabled || exoLoadedHasSubTracks) {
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
                val totalDurSec = if (durMs > 0L) durMs / 1000.0 else activeItem.dur.toDouble()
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
                        val targetRel = activeItem.rel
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { boxSize = it }
    ) {
        // Single hoisted PlayerView eliminates surface detach races during page switches
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    keepScreenOn = isPlaying
                    subtitleView?.setBottomPaddingFraction(0.14f)
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    player = exoPlayer
                }
            },
            update = { pv ->
                if (pv.player !== exoPlayer) pv.player = exoPlayer
                if (pv.keepScreenOn != isPlaying) pv.keepScreenOn = isPlaying
            },
            onRelease = { pv ->
                pv.keepScreenOn = false
                pv.player = null
            },
            modifier = Modifier.fillMaxSize()
        )

        VerticalPager(
            state = pagerState,
            userScrollEnabled = false,
            modifier = Modifier.fillMaxSize()
        ) { page ->
            val item = items.getOrNull(page) ?: return@VerticalPager
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(item.rel) {
                        detectTapGestures(
                            onTap = {
                                showControls = !showControls
                            },
                            onDoubleTap = {
                                if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                            },
                            onLongPress = {
                                isBoosting = true
                                exoPlayer.playbackParameters = PlaybackParameters(2.0f)
                            },
                            onPress = {
                                tryAwaitRelease()
                                if (isBoosting) {
                                    isBoosting = false
                                    exoPlayer.playbackParameters = PlaybackParameters(baseSpeed)
                                }
                            }
                        )
                    }
                    .pointerInput(item.rel, boxSize, items.size) {
                        var zone = 1 // 0: left(brightness), 1: center(switch), 2: right(volume)
                        var totalDragY = 0f
                        detectVerticalDragGestures(
                            onDragStart = { offset ->
                                totalDragY = 0f
                                val w = boxSize.width.toFloat().coerceAtLeast(1f)
                                zone = when {
                                    offset.x < w * 0.22f -> 0
                                    offset.x > w * 0.78f -> 2
                                    else -> 1
                                }
                            },
                            onVerticalDrag = { _, dragAmount ->
                                totalDragY += dragAmount
                                val h = boxSize.height.toFloat().coerceAtLeast(300f)
                                when (zone) {
                                    0 -> {
                                        brightnessLevel = (brightnessLevel - dragAmount / h).coerceIn(0.02f, 1f)
                                        activity?.window?.let { win ->
                                            val lp = win.attributes
                                            lp.screenBrightness = brightnessLevel
                                            win.attributes = lp
                                        }
                                        gestureHudText = "☀️ 亮度 ${(brightnessLevel * 100).toInt()}%"
                                    }
                                    2 -> {
                                        volumeLevel = (volumeLevel - dragAmount / h).coerceIn(0f, 1f)
                                        val targetVol = (volumeLevel * maxVolume).toInt().coerceIn(0, maxVolume)
                                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                                        gestureHudText = "🔊 音量 ${(volumeLevel * 100).toInt()}%"
                                    }
                                }
                            },
                            onDragEnd = {
                                gestureHudText = null
                                if (zone == 1) {
                                    if (totalDragY < -60f) {
                                        scope.launch {
                                            val next = (pagerState.currentPage + 1).coerceAtMost(items.lastIndex)
                                            pagerState.animateScrollToPage(next)
                                        }
                                    } else if (totalDragY > 60f) {
                                        scope.launch {
                                            val prev = (pagerState.currentPage - 1).coerceAtLeast(0)
                                            pagerState.animateScrollToPage(prev)
                                        }
                                    }
                                }
                            },
                            onDragCancel = {
                                gestureHudText = null
                            }
                        )
                    }
            )
        }

        if (isBuffering) {
            CircularProgressIndicator(
                color = Color.White,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        if (!isPlaying && !isBuffering && playerErrorMsg == null) {
            Icon(
                Icons.Default.PlayArrow,
                contentDescription = "已暂停",
                tint = Color.White.copy(alpha = 0.85f),
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(64.dp)
                    .background(Color.Black.copy(alpha = 0.45f), CircleShape)
                    .padding(12.dp)
            )
        }

        if (isBoosting) {
            Text(
                text = "2.0x 倍速快进中",
                color = Color(0xFFFFD60A),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(top = 12.dp)
                    .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(20.dp))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            )
        }

        gestureHudText?.let { hud ->
            Text(
                text = hud,
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            )
        }

        playerErrorMsg?.let { err ->
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
                    .background(Color(0xFF1A1A22).copy(alpha = 0.94f), RoundedCornerShape(14.dp))
                    .padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("视频解码/加载失败", color = Color(0xFFFF6961), fontWeight = FontWeight.Bold)
                Text(err, color = Color.Gray, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!useTranscode) {
                        Button(onClick = { useTranscode = true }) {
                            Text("兼容转码")
                        }
                    }
                    OutlinedButton(onClick = {
                        val rawUri = state.playbackUri(activeItem)
                        val extUri = if (rawUri.scheme == "file") {
                            Uri.parse(state.externalVideoStreamUrl(activeItem.rel))
                        } else {
                            Uri.parse(state.externalVideoStreamUrl(activeItem.rel))
                        }
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(extUri, "video/*")
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        runCatching {
                            context.startActivity(Intent.createChooser(intent, "选择外部播放器"))
                        }.onFailure {
                            Toast.makeText(context, "未找到可用的外部播放器", Toast.LENGTH_SHORT).show()
                        }
                    }) {
                        Text("外部播放器")
                    }
                    OutlinedButton(onClick = {
                        scope.launch {
                            val next = (pagerState.currentPage + 1).coerceAtMost(items.lastIndex)
                            pagerState.animateScrollToPage(next)
                        }
                    }) {
                        Text("下一条")
                    }
                }
            }
        }

        if (activeItem.supportsAiSubtitle && aiSubEnabled && !exoLoadedHasSubTracks) {
            val subBottomPad = when {
                showControls && isLandscape -> 84.dp
                showControls -> 124.dp
                isLandscape -> 22.dp
                else -> 40.dp
            }
            AiSubtitleOverlay(
                cue = activeAiCue,
                errorText = if (activeAiCue == null && !aiLoading) aiError else null,
                isCompact = false,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                    .padding(
                        start = if (showControls && isLandscape) 88.dp else 20.dp,
                        end = if (showControls) (if (isLandscape) 96.dp else 64.dp) else 20.dp,
                        bottom = subBottomPad
                    )
            )
        }

        if (showControls) {
            val isCurrentPosCovered = aiComplete || isPointCovered(aiCoveredIntervals, currentPosMs / 1000.0)
            val showAiSpinner = aiSubEnabled && aiLoading && (aiCues.isEmpty() || !isCurrentPosCovered)
            fun toggleAiSubtitle() {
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

            // Safe drawing padding keeps tags & buttons clear of camera punch-hole in landscape!
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
            ) {
                // Top counter + offline/transcode badge + CC or ✨ AI 字幕 capsule
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${pagerState.currentPage + 1} / ${items.size}",
                        color = Color.White,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                    if (state.isOffline(activeItem.rel)) {
                        Text(
                            text = "本地离线",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .background(Color(0xFF34C759).copy(alpha = 0.85f), RoundedCornerShape(16.dp))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    } else if (useTranscode) {
                        Text(
                            text = "转码模式",
                            color = Color.Black,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .background(Color(0xFFFFD60A), RoundedCornerShape(16.dp))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    if (exoLoadedHasSubTracks && subtitleTracks.isNotEmpty()) {
                        if (subtitlesEnabled) {
                            val currentSub = subtitleTracks.getOrNull(selectedSubIndex) ?: subtitleTracks.first()
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = Color.Black.copy(alpha = 0.58f),
                                border = BorderStroke(1.dp, BiliPink.copy(alpha = 0.65f)),
                                onClick = {
                                    if (subtitleTracks.size > 1) {
                                        val nextIdx = (selectedSubIndex + 1) % subtitleTracks.size
                                        selectedSubIndex = nextIdx
                                        val nextLang = subtitleTracks[nextIdx].lang
                                        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
                                            .setPreferredTextLanguage(nextLang)
                                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                            .build()
                                    }
                                }
                            ) {
                                Text(
                                    text = if (subtitleTracks.size > 1) "CC ${currentSub.label} ▾" else "CC ${currentSub.label}",
                                    color = BiliPink,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    } else if (activeItem.supportsAiSubtitle) {
                        AiSubtitleCapsuleButton(
                            enabled = aiSubEnabled,
                            isLoading = showAiSpinner,
                            onClick = ::toggleAiSubtitle
                        )
                    }
                }

                // Bottom info + action buttons + always-visible seek bar
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = if (isLandscape) 4.dp else 8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Bottom
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "@${activeItem.author}",
                                color = Color(0xFF1D9BF0),
                                fontSize = if (isLandscape) 13.sp else 15.sp,
                                fontWeight = FontWeight.Bold
                            )
                            if (activeItem.isLibraryItem && activeItem.title.isNotBlank()) {
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = activeItem.title,
                                    color = Color.White,
                                    fontSize = if (isLandscape) 12.sp else 13.sp,
                                    maxLines = if (isLandscape) 1 else 2
                                )
                            }
                            if (!isLandscape && activeItem.actors.isNotBlank()) {
                                Text(
                                    text = "演职员: ${activeItem.actors}",
                                    color = Color.White.copy(alpha = 0.8f),
                                    fontSize = 11.sp,
                                    maxLines = 1
                                )
                            }
                            Text(
                                text = "${"%.1f".format(activeItem.sizeMb)} MB · ${activeItem.date}",
                                color = Color.White.copy(alpha = 0.85f),
                                fontSize = 11.sp
                            )
                            val tags = state.tagsFor(activeItem.rel).sorted()
                            if (tags.isNotEmpty()) {
                                Spacer(Modifier.height(4.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    tags.forEach { t ->
                                        Text(
                                            text = "#$t",
                                            color = Color.White,
                                            fontSize = 11.sp,
                                            modifier = Modifier
                                                .background(Color.White.copy(alpha = 0.18f), RoundedCornerShape(12.dp))
                                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                        }

                        val btnSize = if (isLandscape) 34.dp else 44.dp
                        val prevAction = @Composable {
                            CircleAction(Icons.Default.KeyboardArrowUp, size = btnSize) {
                                scope.launch {
                                    val prev = (pagerState.currentPage - 1).coerceAtLeast(0)
                                    pagerState.animateScrollToPage(prev)
                                }
                            }
                        }
                        val nextAction = @Composable {
                            CircleAction(Icons.Default.KeyboardArrowDown, size = btnSize) {
                                scope.launch {
                                    val next = (pagerState.currentPage + 1).coerceAtMost(items.lastIndex)
                                    pagerState.animateScrollToPage(next)
                                }
                            }
                        }
                        val muteAction = @Composable {
                            CircleAction(
                                if (isMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                                size = btnSize
                            ) {
                                isMuted = !isMuted
                                exoPlayer.volume = if (isMuted) 0f else 1f
                            }
                        }
                        val ccAction = @Composable {
                            if (exoLoadedHasSubTracks && subtitleTracks.isNotEmpty()) {
                                Surface(
                                    shape = CircleShape,
                                    color = Color.Black.copy(alpha = 0.6f),
                                    border = if (subtitlesEnabled) BorderStroke(1.dp, BiliPink.copy(alpha = 0.65f)) else null,
                                    onClick = {
                                        subtitlesEnabled = !subtitlesEnabled
                                        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
                                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitlesEnabled)
                                            .build()
                                    },
                                    modifier = Modifier.size(btnSize)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = "CC",
                                            color = if (subtitlesEnabled) BiliPink else Color.White.copy(alpha = 0.6f),
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            } else if (activeItem.supportsAiSubtitle) {
                                Surface(
                                    shape = CircleShape,
                                    color = Color.Black.copy(alpha = 0.6f),
                                    border = BorderStroke(
                                        1.dp,
                                        if (aiSubEnabled) BiliPink.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.22f)
                                    ),
                                    onClick = ::toggleAiSubtitle,
                                    modifier = Modifier.size(btnSize)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        if (showAiSpinner) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp,
                                                color = BiliPink
                                            )
                                        } else {
                                            Text(
                                                text = "AI",
                                                color = if (aiSubEnabled) BiliPink else Color.White.copy(alpha = 0.82f),
                                                fontSize = 11.5.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        val speedAction = @Composable {
                            Surface(
                                shape = CircleShape,
                                color = Color.Black.copy(alpha = 0.6f),
                                onClick = {
                                    val rates = listOf(1.0f, 1.25f, 1.5f, 2.0f)
                                    val next = rates[(rates.indexOf(baseSpeed) + 1) % rates.size]
                                    baseSpeed = next
                                    exoPlayer.playbackParameters = PlaybackParameters(next)
                                },
                                modifier = Modifier.size(btnSize)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = if (baseSpeed == baseSpeed.toInt().toFloat()) "${baseSpeed.toInt()}x" else "${baseSpeed}x",
                                        color = if (baseSpeed > 1f) Color(0xFFFFD60A) else Color.White,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                        val infoAction = @Composable {
                            if (activeItem.isLibraryItem || activeItem.plot.isNotBlank() || activeItem.actors.isNotBlank()) {
                                CircleAction(Icons.Default.Info, size = btnSize) {
                                    showPlotDialogFor = activeItem
                                }
                            }
                        }
                        val likeAction = @Composable {
                            val liked = state.isLiked(activeItem.rel)
                            CircleAction(
                                icon = if (liked) Icons.Default.ThumbUp else Icons.Outlined.ThumbUp,
                                tint = if (liked) BiliPink else Color.White,
                                size = btnSize
                            ) {
                                state.toggleLike(activeItem.rel)
                            }
                        }
                        val favAction = @Composable {
                            val fav = state.isFavorite(activeItem.rel)
                            CircleAction(
                                icon = if (fav) Icons.Default.Star else Icons.Outlined.StarBorder,
                                tint = if (fav) StarGold else Color.White,
                                size = btnSize
                            ) {
                                state.toggleFavorite(activeItem.rel)
                            }
                        }
                        val shareAction = @Composable {
                            CircleAction(
                                icon = Icons.Default.Share,
                                size = btnSize
                            ) {
                                shareTarget = activeItem
                            }
                        }
                        val tagAction = @Composable {
                            CircleAction(Icons.Default.Tag, size = btnSize) {
                                showTagDialogFor = activeItem
                            }
                        }
                        val dlAction = @Composable {
                            val dlProg = state.downloadProgress[activeItem.rel]
                            if (state.isOffline(activeItem.rel)) {
                                CircleAction(Icons.Default.CheckCircle, tint = Color(0xFF34C759), size = btnSize) {
                                    deleteOfflineTarget = activeItem
                                }
                            } else if (dlProg != null) {
                                Box(
                                    modifier = Modifier
                                        .size(btnSize)
                                        .background(Color.Black.copy(alpha = 0.6f), CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(
                                        progress = { dlProg },
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp,
                                        color = Color(0xFF1D9BF0)
                                    )
                                }
                            } else {
                                CircleAction(Icons.Default.Download, size = btnSize) {
                                    state.downloadOffline(activeItem) { ok, err ->
                                        if (!ok && !err.isNullOrBlank()) {
                                            Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            }
                        }
                        val delAction = @Composable {
                            if (!activeItem.readonly) {
                                CircleAction(Icons.Default.DeleteOutline, tint = Color(0xFFFF6961), size = btnSize) {
                                    deleteTarget = activeItem
                                }
                            }
                        }

                        if (isLandscape) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Bottom) {
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    prevAction()
                                    nextAction()
                                    speedAction()
                                    muteAction()
                                    likeAction()
                                    favAction()
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    ccAction()
                                    infoAction()
                                    shareAction()
                                    tagAction()
                                    dlAction()
                                    delAction()
                                }
                            }
                        } else {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(7.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                prevAction()
                                nextAction()
                                muteAction()
                                speedAction()
                                ccAction()
                                infoAction()
                                likeAction()
                                favAction()
                                shareAction()
                                tagAction()
                                dlAction()
                                delAction()
                            }
                        }
                    }

                    Spacer(Modifier.height(4.dp))

                    // Always-visible Seek bar (works in both portrait and landscape)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 38.dp)
                    ) {
                        val maxDur = durationMs.coerceAtLeast(1000L).toFloat()
                        val displayedPos = if (isSeeking) seekPreviewMs else currentPosMs
                        Slider(
                            value = displayedPos.toFloat().coerceIn(0f, maxDur),
                            onValueChange = { pos ->
                                isSeeking = true
                                seekPreviewMs = pos.toLong()
                            },
                            onValueChangeFinished = {
                                exoPlayer.seekTo(seekPreviewMs)
                                currentPosMs = seekPreviewMs
                                isSeeking = false
                            },
                            valueRange = 0f..maxDur,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "${fmtMs(displayedPos)} / ${fmtMs(durationMs)}",
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }
    }

    showTagDialogFor?.let { target ->
        var newTag by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showTagDialogFor = null },
            title = { Text("标签管理") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.allTags.forEach { tag ->
                        val checked = state.tagsFor(target.rel).contains(tag)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { state.toggleTag(tag, target.rel) }
                            )
                            Text("#$tag")
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = newTag,
                            onValueChange = { newTag = it },
                            placeholder = { Text("新标签名") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(6.dp))
                        Button(onClick = {
                            val t = newTag.trim()
                            if (t.isNotEmpty()) {
                                state.addCustomTag(t)
                                state.toggleTag(t, target.rel)
                                newTag = ""
                            }
                        }) { Text("加") }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTagDialogFor = null }) { Text("完成") }
            }
        )
    }

    showPlotDialogFor?.let { target ->
        AlertDialog(
            onDismissRequest = { showPlotDialogFor = null },
            title = { Text(target.displayTitle, maxLines = 2) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (target.num.isNotBlank()) {
                        Text("编号: ${target.num}", fontWeight = FontWeight.SemiBold)
                    }
                    if (target.actors.isNotBlank()) {
                        Text("演职员: ${target.actors}")
                    }
                    Text("路径: ${target.rel}", fontSize = 12.sp, color = Color.Gray)
                    Text(
                        text = target.plot.ifBlank { "该视频暂无简介（未刮削或 NFO 中无 plot 字段）。" },
                        fontSize = 13.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showPlotDialogFor = null }) { Text("关闭") }
            }
        )
    }

    deleteOfflineTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteOfflineTarget = null },
            title = { Text("删除本地离线缓存？") },
            text = { Text("仅移除手机本地缓存文件，不影响 NAS 原文件：\n${target.displayTitle}") },
            confirmButton = {
                TextButton(onClick = {
                    val rel = target.rel
                    deleteOfflineTarget = null
                    state.deleteOffline(rel)
                    Toast.makeText(context, "已删除本地缓存", Toast.LENGTH_SHORT).show()
                }) { Text("删除缓存", color = Color(0xFFFF453A)) }
            },
            dismissButton = {
                TextButton(onClick = { deleteOfflineTarget = null }) { Text("取消") }
            }
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("确认删除视频？") },
            text = {
                Text("将从 NAS 删除文件：\n${target.displayTitle}\n（${"%.1f".format(target.sizeMb)} MB）")
            },
            confirmButton = {
                TextButton(onClick = {
                    val toDel = target
                    deleteTarget = null
                    state.deleteRemoteVideo(toDel) { ok, err ->
                        if (!ok) deleteError = err ?: "删除失败"
                    }
                }) { Text("删除", color = Color(0xFFFF453A)) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("取消") }
            }
        )
    }

    deleteError?.let { msg ->
        AlertDialog(
            onDismissRequest = { deleteError = null },
            title = { Text("删除失败") },
            text = { Text(msg) },
            confirmButton = {
                TextButton(onClick = { deleteError = null }) { Text("知道了") }
            }
        )
    }

    shareTarget?.let { target ->
        WeChatShareSheet(
            state = state,
            item = target,
            onDismiss = { shareTarget = null }
        )
    }
}

@Composable
private fun CircleAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color = Color.White,
    size: androidx.compose.ui.unit.Dp = 44.dp,
    onClick: () -> Unit
) {
    Surface(
        shape = CircleShape,
        color = Color.Black.copy(alpha = 0.6f),
        onClick = onClick,
        modifier = Modifier.size(size)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(size * 0.48f))
        }
    }
}

private fun fmtMs(ms: Long): String = formatDurationMs(ms)

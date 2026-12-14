package com.nasstream.app

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import kotlin.math.ceil

val StarGold = Color(0xFFFFC107)
val CleanWarnAmber = Color(0xFFFFB020)
val CleanDangerRed = Color(0xFFFF453A)
val SafeGreen = Color(0xFF34C759)

enum class HistoryFilter(val label: String) {
    ALL("全部"),
    PENDING("待清理"),
    DELETED("已清理")
}

@Composable
fun WatchHistoryScreen(
    state: AppState,
    onBack: (() -> Unit)? = null,
    onPlayVideo: (VideoItem) -> Unit
) {
    val context = LocalContext.current
    var filter by remember { mutableStateOf(HistoryFilter.ALL) }
    var showClearDeletedDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        state.refreshLibraryState()
    }

    val pendingCount = remember(state.watchHistory) {
        state.watchHistory.count { it.isPendingCleanup }
    }
    val deletedCount = remember(state.watchHistory) {
        state.watchHistory.count { it.isDeleted }
    }
    val filteredHistory = remember(state.watchHistory, filter) {
        when (filter) {
            HistoryFilter.ALL -> state.watchHistory
            HistoryFilter.PENDING -> state.watchHistory.filter { it.isPendingCleanup }
            HistoryFilter.DELETED -> state.watchHistory.filter { it.isDeleted }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBg)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
    ) {
        // Top App Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = if (onBack != null) 8.dp else 16.dp,
                    end = 8.dp,
                    top = 8.dp,
                    bottom = 8.dp
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回",
                        tint = Color.White
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "观看历史 (${state.watchHistory.size})",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "${state.cleanupDays}天未点赞/收藏将自动清理 · 点赞或收藏免删",
                    color = Color(0xFF8E92A4),
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (deletedCount > 0) {
                TextButton(
                    onClick = { showClearDeletedDialog = true },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text("清已删", color = Color(0xFFFF8A80), fontSize = 12.5.sp, maxLines = 1, softWrap = false)
                }
            }
            IconButton(onClick = { state.refreshLibraryState() }) {
                if (state.isSyncingState) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = BiliPink
                    )
                } else {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = "刷新",
                        tint = Color(0xFFD0D4E4)
                    )
                }
            }
        }

        // Filter Chips Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val tabs = listOf(
                Triple(HistoryFilter.ALL, "全部", state.watchHistory.size),
                Triple(HistoryFilter.PENDING, "待清理", pendingCount),
                Triple(HistoryFilter.DELETED, "已清理", deletedCount)
            )
            tabs.forEach { (f, title, count) ->
                val selected = filter == f
                val accent = when (f) {
                    HistoryFilter.PENDING -> CleanWarnAmber
                    HistoryFilter.DELETED -> Color(0xFF9EA2B4)
                    HistoryFilter.ALL -> BiliPink
                }
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (selected) accent.copy(alpha = 0.20f) else CardBg,
                    border = BorderStroke(
                        1.dp,
                        if (selected) accent.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.08f)
                    ),
                    modifier = Modifier.clickable { filter = f }
                ) {
                    Text(
                        text = "$title ($count)",
                        color = if (selected) accent else Color(0xFFB8BCCF),
                        fontSize = 12.5.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }

        HorizontalDivider(
            color = Color.White.copy(alpha = 0.06f),
            modifier = Modifier.padding(top = 6.dp)
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item(key = "cleanup_policy_card") {
                AutoCleanupPolicyCard(
                    state = state,
                    onOpenHistory = null
                )
            }

            if (filteredHistory.isEmpty()) {
                item(key = "empty_history") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 56.dp, horizontal = 24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                Icons.Default.History,
                                contentDescription = null,
                                tint = Color(0xFF55586A),
                                modifier = Modifier.size(46.dp)
                            )
                            Text(
                                text = when (filter) {
                                    HistoryFilter.ALL -> "还没有观看历史，点开任意视频即会自动记录"
                                    HistoryFilter.PENDING -> "当前没有待自动清理的视频"
                                    HistoryFilter.DELETED -> "暂无已自动清理的观看记录"
                                },
                                color = Color(0xFF8E92A4),
                                fontSize = 13.5.sp
                            )
                        }
                    }
                }
            } else {
                items(filteredHistory, key = { it.rel }) { entry ->
                    WatchHistoryRow(
                        state = state,
                        entry = entry,
                        onOpen = {
                            if (entry.isDeleted) {
                                Toast.makeText(context, "该视频已清理，仅保留观看历史记录", Toast.LENGTH_SHORT).show()
                            } else {
                                val live = state.videoByRel[entry.rel] ?: entry.toFallbackVideoItem()
                                onPlayVideo(live)
                            }
                        },
                        onDeleteRecord = {
                            state.deleteHistoryItem(entry.rel) { ok ->
                                if (ok) {
                                    Toast.makeText(context, "已移除该条观看记录", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    if (showClearDeletedDialog) {
        AlertDialog(
            onDismissRequest = { showClearDeletedDialog = false },
            containerColor = Color(0xFF1A1B26),
            title = { Text("清空已清理的历史记录？", color = Color.White) },
            text = {
                Text(
                    "将从观看历史中移除全部 $deletedCount 条已清理视频的记录（活跃视频记录不受影响）。",
                    color = Color(0xFFB8BCCF),
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showClearDeletedDialog = false
                    state.clearDeletedHistory { ok ->
                        Toast.makeText(
                            context,
                            if (ok) "已清空已删除的历史记录" else "清理失败，请检查 NAS 连接",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }) {
                    Text("确认清空", color = CleanDangerRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDeletedDialog = false }) {
                    Text("取消", color = Color.Gray)
                }
            }
        )
    }
}

@Composable
fun WatchHistoryRow(
    state: AppState,
    entry: WatchHistoryItem,
    onOpen: () -> Unit,
    onDeleteRecord: () -> Unit
) {
    val isLiked = state.isLiked(entry.rel) || entry.isLiked
    val isFav = state.isFavorite(entry.rel) || entry.isFavorited
    val coverUrl = remember(entry.rel, entry.thumbKey, entry.status, state.serverUrl, state.videoByRel[entry.rel]?.v) {
        state.historyCoverUrl(entry)
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = CardBg,
        border = BorderStroke(
            1.dp,
            if (entry.isDeleted) Color.White.copy(alpha = 0.05f) else Color.White.copy(alpha = 0.08f)
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top
        ) {
            // Left 16:9 Thumbnail
            Box(
                modifier = Modifier
                    .width(122.dp)
                    .height(70.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF101118))
            ) {
                if (coverUrl.isNotBlank()) {
                    AsyncImage(
                        model = coverUrl,
                        contentDescription = entry.displayTitle,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Default.Movie,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.25f),
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }

                if (entry.isDeleted) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.52f))
                    )
                    Text(
                        text = if (entry.status == "deleted_auto") "已自动清理" else "已删除",
                        color = Color(0xFFFFC8C8),
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(4.dp)
                            .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 5.dp, vertical = 2.dp)
                    )
                }

                if (entry.dur > 0) {
                    Text(
                        text = entry.formattedDuration,
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp)
                            .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }

                // Playback progress bar along bottom edge for active videos
                if (!entry.isDeleted && entry.lastPosSec > 5.0 && entry.dur > 0) {
                    val progress = (entry.lastPosSec / entry.dur.toDouble()).toFloat().coerceIn(0.02f, 1f)
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .height(3.dp)
                            .background(Color.White.copy(alpha = 0.22f))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(progress)
                                .background(BiliPink)
                        )
                    }
                }
            }

            // Right Info + Status Chip + Quick Actions
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top
                ) {
                    Text(
                        text = entry.displayTitle,
                        color = if (entry.isDeleted) Color(0xFF9EA2B4) else Color(0xFFF2F4FA),
                        fontSize = 13.5.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "移除记录",
                        tint = Color(0xFF6B7085),
                        modifier = Modifier
                            .padding(start = 4.dp)
                            .size(17.dp)
                            .clickable(onClick = onDeleteRecord)
                    )
                }

                // Meta line: num / actors / watch time / resume position
                val metaParts = buildList {
                    if (entry.num.isNotBlank()) add(entry.num)
                    val sub = entry.displaySubtitle
                    if (sub.isNotBlank()) add(sub)
                    if (entry.sizeMb > 0.0) add(entry.formattedSize)
                }.joinToString(" · ")
                if (metaParts.isNotBlank()) {
                    Text(
                        text = metaParts,
                        color = Color(0xFF85899C),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                val watchMeta = buildString {
                    if (entry.formattedLastWatched.isNotBlank()) {
                        append("观看于 ")
                        append(entry.formattedLastWatched)
                    }
                    if (entry.watchCount > 1) {
                        if (isNotEmpty()) append(" · ")
                        append("看${entry.watchCount}次")
                    }
                    if (!entry.isDeleted && entry.lastPosSec > 5.0) {
                        if (isNotEmpty()) append(" · ")
                        append("播至 ${formatSecClock(entry.lastPosSec)}")
                    }
                }
                if (watchMeta.isNotBlank()) {
                    Text(
                        text = watchMeta,
                        color = Color(0xFF72768B),
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // Bottom row: Status chip + One-tap Like / Favorite buttons
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HistoryStatusChip(
                        entry = entry,
                        isLiked = isLiked,
                        isFav = isFav,
                        cleanupDays = state.cleanupDays
                    )

                    if (!entry.isDeleted) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = if (isLiked) BiliPink.copy(alpha = 0.20f) else Color(0xFF222434),
                                border = BorderStroke(
                                    1.dp,
                                    if (isLiked) BiliPink.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.08f)
                                ),
                                modifier = Modifier
                                    .size(30.dp)
                                    .clickable { state.toggleLike(entry.rel) }
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = if (isLiked) Icons.Default.ThumbUp else Icons.Outlined.ThumbUp,
                                        contentDescription = "点赞",
                                        tint = if (isLiked) BiliPink else Color(0xFFB4B8C8),
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                            }
                            Surface(
                                shape = CircleShape,
                                color = if (isFav) StarGold.copy(alpha = 0.20f) else Color(0xFF222434),
                                border = BorderStroke(
                                    1.dp,
                                    if (isFav) StarGold.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.08f)
                                ),
                                modifier = Modifier
                                    .size(30.dp)
                                    .clickable { state.toggleFavorite(entry.rel) }
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = if (isFav) Icons.Default.Star else Icons.Outlined.StarBorder,
                                        contentDescription = "收藏",
                                        tint = if (isFav) StarGold else Color(0xFFB4B8C8),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryStatusChip(
    entry: WatchHistoryItem,
    isLiked: Boolean,
    isFav: Boolean,
    cleanupDays: Int
) {
    val (text, color) = when {
        entry.status == "deleted_auto" -> {
            val d = entry.formattedDeletedDate
            (if (d.isNotBlank()) "已自动清理 · $d" else "已自动清理") to Color(0xFFFF8A80)
        }
        entry.status == "deleted_manual" -> {
            val d = entry.formattedDeletedDate
            (if (d.isNotBlank()) "已手动删除 · $d" else "已手动删除") to Color(0xFF9EA2B4)
        }
        isFav && isLiked -> "⭐ 收藏 · 👍 点赞免删" to StarGold
        isFav -> "⭐ 已收藏免删" to StarGold
        isLiked -> "👍 已点赞免删" to BiliPink
        else -> {
            val nowSec = System.currentTimeMillis() / 1000.0
            val hoursLeft = when {
                entry.expiresAt != null -> ((entry.expiresAt - nowSec) / 3600.0).coerceAtLeast(0.0)
                entry.daysLeft != null -> (entry.daysLeft * 24.0).coerceAtLeast(0.0)
                else -> (cleanupDays * 24.0)
            }
            val daysLeft = hoursLeft / 24.0
            val label = when {
                hoursLeft <= 0.0 -> "⏳ 已到期，待清理"
                hoursLeft < 1.0 -> "⏳ <1小时后自动清理"
                hoursLeft <= 24.0 -> "⏳ ${ceil(hoursLeft).toInt()}小时后自动清理"
                else -> "⏳ ${ceil(daysLeft).toInt()}天后自动清理"
            }
            val c = when {
                hoursLeft <= 6.0 -> CleanDangerRed
                daysLeft <= 2.0 -> CleanWarnAmber
                else -> Color(0xFFE0A96D)
            }
            label to c
        }
    }

    Surface(
        shape = RoundedCornerShape(6.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f))
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}

@Composable
fun AutoCleanupPolicyCard(
    state: AppState,
    onOpenHistory: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var isRunning by remember { mutableStateOf(false) }
    var previewResult by remember { mutableStateOf<CleanupRunResult?>(null) }
    var cleanupError by remember { mutableStateOf<String?>(null) }

    val protectedCount = remember(state.likes, state.favorites) {
        (state.likes + state.favorites).size
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = Color(0xFF14141D),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Default.AutoDelete,
                        contentDescription = null,
                        tint = CleanWarnAmber,
                        modifier = Modifier.size(20.dp)
                    )
                    Column {
                        Text(
                            text = "自动清理策略 (${state.cleanupDays}天未点赞/收藏)",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        Text(
                            text = "未看过的视频永不清理 · 已删视频保留历史与封面",
                            fontSize = 11.5.sp,
                            color = Color(0xFF8E92A4)
                        )
                    }
                }
            }

            // Stats 3-column strip
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PolicyStatBox(
                    label = "免删保护",
                    value = "$protectedCount",
                    sub = "👍${state.likes.size} · ⭐${state.favorites.size}",
                    accent = SafeGreen,
                    modifier = Modifier.weight(1f)
                )
                PolicyStatBox(
                    label = "待清理倒计时",
                    value = "${state.pendingCleanupCount}",
                    sub = "未点赞/收藏",
                    accent = if (state.pendingCleanupCount > 0) CleanWarnAmber else Color(0xFF8E92A4),
                    modifier = Modifier.weight(1f)
                )
                PolicyStatBox(
                    label = "已自动清理",
                    value = "${state.deletedAutoCount}",
                    sub = "历史已保留",
                    accent = Color(0xFF9EA2B4),
                    modifier = Modifier.weight(1f)
                )
            }

            // Action Buttons (adaptive height + explicit padding prevents vertical clipping on large system fonts)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (onOpenHistory != null) {
                    Button(
                        onClick = onOpenHistory,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = BiliPink),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 44.dp)
                    ) {
                        Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = "观看历史 (${state.watchHistory.size})",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                OutlinedButton(
                    onClick = {
                        scope.launch {
                            isRunning = true
                            cleanupError = null
                            val res = state.runAutoCleanup(dryRun = true)
                            isRunning = false
                            res.fold(
                                onSuccess = { previewResult = it },
                                onFailure = { cleanupError = it.message ?: "预览失败" }
                            )
                        }
                    },
                    enabled = !isRunning,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, CleanWarnAmber.copy(alpha = 0.5f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = CleanWarnAmber),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                ) {
                    if (isRunning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = CleanWarnAmber
                        )
                    } else {
                        Icon(Icons.Default.CleaningServices, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (onOpenHistory == null) "预览 / 清理到期视频" else "预览/清理到期",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            cleanupError?.let { err ->
                Text(text = err, color = CleanDangerRed, fontSize = 12.sp)
            }
        }
    }

    // Dry-run Preview & Confirm Cleanup Dialog
    previewResult?.let { preview ->
        val totalMb = preview.candidates.sumOf { it.sizeMb }.let { if (it > 0.0) it else preview.freedMb }
        AlertDialog(
            onDismissRequest = { previewResult = null },
            containerColor = Color(0xFF1A1B26),
            title = {
                Text(
                    text = if (preview.candidates.isEmpty()) "暂无到期视频" else "发现 ${preview.candidates.size} 部到期视频",
                    color = Color.White,
                    fontSize = 16.sp
                )
            },
            text = {
                if (preview.candidates.isEmpty()) {
                    Text(
                        text = "当前没有超过 ${state.cleanupDays} 天且未点赞/收藏的已看视频，无需清理。",
                        color = Color(0xFFB8BCCF),
                        fontSize = 13.sp
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "预计释放空间：${"%.1f".format(totalMb)} MB（清理后仍永久保留观看记录与封面）",
                            color = CleanWarnAmber,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        preview.candidates.take(8).forEach { c ->
                            Text(
                                text = "• ${c.title} (${"%.0f".format(c.sizeMb)} MB)",
                                color = Color(0xFFD8DCE8),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (preview.candidates.size > 8) {
                            Text(
                                text = "… 等共 ${preview.candidates.size} 部",
                                color = Color(0xFF8E92A4),
                                fontSize = 11.5.sp
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (preview.candidates.isNotEmpty()) {
                    TextButton(onClick = {
                        previewResult = null
                        scope.launch {
                            isRunning = true
                            val res = state.runAutoCleanup(dryRun = false)
                            isRunning = false
                            res.fold(
                                onSuccess = { done ->
                                    Toast.makeText(
                                        context,
                                        "已清理 ${done.deleted.size} 部到期视频，释放 ${"%.1f".format(done.freedMb)} MB",
                                        Toast.LENGTH_LONG
                                    ).show()
                                },
                                onFailure = { err ->
                                    cleanupError = err.message ?: "执行清理失败"
                                }
                            )
                        }
                    }) {
                        Text("立即清理", color = CleanDangerRed, fontWeight = FontWeight.Bold)
                    }
                } else {
                    TextButton(onClick = { previewResult = null }) {
                        Text("知道了", color = BiliPink)
                    }
                }
            },
            dismissButton = {
                if (preview.candidates.isNotEmpty()) {
                    TextButton(onClick = { previewResult = null }) {
                        Text("取消", color = Color.Gray)
                    }
                }
            }
        )
    }
}

@Composable
private fun PolicyStatBox(
    label: String,
    value: String,
    sub: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Color(0xFF101018),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.06f)),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = value,
                color = accent,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
            )
            Text(
                text = label,
                color = Color(0xFFD0D4E0),
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = sub,
                color = Color(0xFF72768B),
                fontSize = 10.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

package com.nasstream.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

val BiliPink = Color(0xFFFF6699)
val BiliGold = Color(0xFFE6A23C)
val DarkBg = Color(0xFF0D0E14)
val CardBg = Color(0xFF171822)

data class ChannelTab(
    val id: String,
    val title: String,
    val count: Int = 0
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BiliHomeScreen(
    state: AppState,
    selectedChannel: String,
    onChannelChange: (String) -> Unit,
    selectedActorOrAuthor: String?,
    onClearActorOrAuthor: () -> Unit,
    onSelectActorOrAuthor: (String) -> Unit,
    searchText: String,
    onSearchChange: (String) -> Unit,
    isWaterfallLayout: Boolean,
    onToggleLayout: () -> Unit,
    sortMode: SortMode,
    onSortChange: (SortMode) -> Unit,
    onRefreshOrShuffle: () -> Unit,
    onOpenHistory: () -> Unit,
    filtered: List<VideoItem>,
    channels: List<ChannelTab>,
    onSelectVideo: (VideoItem) -> Unit
) {
    var showCategorySheet by remember { mutableStateOf(false) }
    val gridState = rememberLazyStaggeredGridState()

    // Scroll back to top whenever channel or filter changes
    LaunchedEffect(selectedChannel, selectedActorOrAuthor, sortMode) {
        gridState.scrollToItem(0)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBg)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
    ) {
        // 1. Bilibili-style Top Bar: Brand Logo + Capsule Search + 3 Spaced Circular Action Buttons
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Brand Badge with subtle LAN/Remote indicator dot
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = BiliPink.copy(alpha = 0.16f),
                border = BorderStroke(1.dp, BiliPink.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .background(
                                if (state.isUsingRemote) Color(0xFF38BDF8) else SafeGreen,
                                CircleShape
                            )
                    )
                    Text(
                        text = "NS",
                        color = BiliPink,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 13.sp,
                        maxLines = 1
                    )
                }
            }

            // Rounded Capsule Search Box
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 38.dp),
                shape = RoundedCornerShape(19.dp),
                color = Color(0xFF1A1B26),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 11.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.Search,
                        contentDescription = null,
                        tint = Color(0xFF8E92A4),
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(5.dp))
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (searchText.isEmpty()) {
                            Text(
                                text = "搜标题 / 编号 / 演职员 (${filtered.size})",
                                color = Color(0xFF7C8094),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        androidx.compose.foundation.text.BasicTextField(
                            value = searchText,
                            onValueChange = onSearchChange,
                            singleLine = true,
                            textStyle = androidx.compose.ui.text.TextStyle(
                                color = Color.White,
                                fontSize = 13.sp
                            ),
                            cursorBrush = androidx.compose.ui.graphics.SolidColor(BiliPink),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (searchText.isNotEmpty()) {
                        Icon(
                            Icons.Default.Cancel,
                            contentDescription = "清除",
                            tint = Color(0xFF8E92A4),
                            modifier = Modifier
                                .size(17.dp)
                                .clickable { onSearchChange("") }
                        )
                    }
                }
            }

            // Right 2 Action Buttons: Layout Toggle + Refresh/Shuffle (History is now a dedicated bottom tab)
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TopBarCircleButton(onClick = onToggleLayout) {
                    Icon(
                        imageVector = if (isWaterfallLayout) Icons.Default.GridView else Icons.Default.Dashboard,
                        contentDescription = if (isWaterfallLayout) "切为规整双列" else "切为瀑布流",
                        tint = if (isWaterfallLayout) BiliPink else Color(0xFFD4D8E8),
                        modifier = Modifier.size(18.dp)
                    )
                }

                TopBarCircleButton(onClick = onRefreshOrShuffle) {
                    if (state.isLoading && state.allVideos.isNotEmpty()) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = BiliPink
                        )
                    } else {
                        Icon(
                            imageVector = if (selectedChannel == "hot") Icons.Default.Casino else Icons.Default.Refresh,
                            contentDescription = "换一批/刷新",
                            tint = Color(0xFFD4D8E8),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        // 2. Bilibili Horizontal Scrollable Category Tabs + Right Drawer Icon ☰
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(DarkBg)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 40.dp)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                channels.forEach { ch ->
                    val isSelected = selectedChannel == ch.id
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .clickable { onChannelChange(ch.id) }
                            .padding(top = 6.dp, bottom = 4.dp)
                    ) {
                        Text(
                            text = ch.title,
                            color = if (isSelected) BiliPink else Color(0xFFB4B8C8),
                            fontSize = if (isSelected) 15.sp else 14.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1
                        )
                        Spacer(Modifier.height(5.dp))
                        Box(
                            modifier = Modifier
                                .width(20.dp)
                                .height(3.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(if (isSelected) BiliPink else Color.Transparent)
                        )
                    }
                }
            }

            // Right pinned hamburger button ☰
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(Color.Transparent, DarkBg, DarkBg)
                        )
                    )
                    .padding(start = 10.dp, end = 8.dp)
            ) {
                IconButton(
                    onClick = { showCategorySheet = true },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.Default.Menu,
                        contentDescription = "全部分类与筛选",
                        tint = Color(0xFFD8DCE8),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        HorizontalDivider(color = Color.White.copy(alpha = 0.06f))

        // Active Actor/Author Chip bar if selected
        if (!selectedActorOrAuthor.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = BiliPink.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, BiliPink.copy(alpha = 0.45f)),
                    modifier = Modifier.clickable { onClearActorOrAuthor() }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Default.Person, contentDescription = null, tint = BiliPink, modifier = Modifier.size(14.dp))
                        Text("演职员/频道: $selectedActorOrAuthor (${filtered.size}部)", color = BiliPink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Icon(Icons.Default.Close, contentDescription = "清除", tint = BiliPink, modifier = Modifier.size(14.dp))
                    }
                }
                Text(
                    text = if (isWaterfallLayout) "当前：自适应瀑布流" else "当前：B站规整卡片",
                    color = Color(0xFF7C8094),
                    fontSize = 11.sp
                )
            }
        }

        // 3. Main Content Area
        if (state.isLoading && state.allVideos.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(color = BiliPink)
                    Text("正在加载 NasStream 媒体库...", color = Color(0xFF8E92A4), fontSize = 13.sp)
                }
            }
        } else if (filtered.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Icon(
                        imageVector = if (state.loadError != null) Icons.Default.CloudOff else Icons.Default.VideoLibrary,
                        contentDescription = null,
                        tint = Color(0xFF55586A),
                        modifier = Modifier.size(44.dp)
                    )
                    Text(
                        text = state.loadError?.let { "连接 NAS 失败：$it" } ?: "该分类下暂无视频",
                        color = Color(0xFF9EA2B4),
                        fontSize = 14.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (state.loadError != null) {
                            Button(
                                onClick = { state.fetchVideos() },
                                colors = ButtonDefaults.buttonColors(containerColor = BiliPink),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.heightIn(min = 42.dp)
                            ) {
                                Text("重试连接", color = Color.White, maxLines = 1, softWrap = false)
                            }
                        }
                        if (searchText.isNotBlank() || selectedChannel != "hot" || selectedActorOrAuthor != null) {
                            TextButton(onClick = {
                                onSearchChange("")
                                onClearActorOrAuthor()
                                onChannelChange("hot")
                            }) {
                                Text("返回热门首页", color = BiliPink)
                            }
                        }
                    }
                }
            }
        } else {
            val heroItem = remember(isWaterfallLayout, filtered, searchText) {
                if (!isWaterfallLayout && filtered.isNotEmpty() && searchText.isBlank()) filtered.first() else null
            }
            val gridItems = remember(heroItem, filtered) {
                if (heroItem != null) filtered.drop(1) else filtered
            }

            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Fixed(2),
                state = gridState,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalItemSpacing = 10.dp,
                modifier = Modifier.fillMaxSize()
            ) {
                // Bilibili Full-Width Hero Banner Card at top
                if (heroItem != null) {
                    item(key = "hero_${heroItem.rel}", span = StaggeredGridItemSpan.FullLine) {
                        val heroImg = if (heroItem.isLibraryItem) state.backdropUrl(heroItem) else state.thumbUrl(heroItem)
                        HeroVideoCard(
                            item = heroItem,
                            imageUrl = heroImg,
                            isLiked = state.isLiked(heroItem.rel),
                            isFav = state.isFavorite(heroItem.rel),
                            onClick = { onSelectVideo(heroItem) }
                        )
                    }
                }

                items(items = gridItems, key = { it.rel }) { item ->
                    val cardImg = if (!isWaterfallLayout && item.isLibraryItem) state.backdropUrl(item) else state.thumbUrl(item)
                    BiliVideoCard(
                        item = item,
                        imageUrl = cardImg,
                        isLiked = state.isLiked(item.rel),
                        isFav = state.isFavorite(item.rel),
                        isOffline = state.isOffline(item.rel),
                        isWaterfall = isWaterfallLayout,
                        onClick = { onSelectVideo(item) }
                    )
                }
            }
        }
    }

    // Full Category & Filter Drawer Sheet (☰)
    if (showCategorySheet) {
        val topActors = remember(state.allVideos) {
            val counts = mutableMapOf<String, Int>()
            state.allVideos.forEach { v ->
                v.actorList.forEach { a ->
                    counts[a] = (counts[a] ?: 0) + 1
                }
            }
            counts.entries.sortedByDescending { it.value }.take(24)
        }
        val topAuthors = remember(state.allVideos) {
            val counts = mutableMapOf<String, Int>()
            state.allVideos.filter { !it.isLibraryItem && it.author.isNotBlank() && it.author != "unknown" }.forEach { v ->
                counts[v.author] = (counts[v.author] ?: 0) + 1
            }
            counts.entries.sortedByDescending { it.value }.take(20)
        }

        ModalBottomSheet(
            onDismissRequest = { showCategorySheet = false },
            containerColor = Color(0xFF151620),
            contentColor = Color.White
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("全部分类与频道导航", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !isWaterfallLayout,
                            onClick = { if (isWaterfallLayout) onToggleLayout() },
                            label = { Text("规整卡片", fontSize = 12.sp) }
                        )
                        FilterChip(
                            selected = isWaterfallLayout,
                            onClick = { if (!isWaterfallLayout) onToggleLayout() },
                            label = { Text("瀑布流", fontSize = 12.sp) }
                        )
                    }
                }

                // Quick Watch History entry
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF1D1F2D),
                    border = BorderStroke(1.dp, BiliPink.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            showCategorySheet = false
                            onOpenHistory()
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Default.History, contentDescription = null, tint = BiliPink, modifier = Modifier.size(18.dp))
                            Text(
                                text = "观看历史 (${state.watchHistory.size}) · 待清理 ${state.pendingCleanupCount}",
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Icon(Icons.Default.ChevronRight, contentDescription = null, tint = Color(0xFF8E92A4), modifier = Modifier.size(18.dp))
                    }
                }

                // Sort options
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("排序方式", fontSize = 13.sp, color = Color(0xFF9EA2B4), fontWeight = FontWeight.SemiBold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SortMode.entries.forEach { mode ->
                            val sel = sortMode == mode
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (sel) BiliPink.copy(alpha = 0.2f) else Color(0xFF202230),
                                border = BorderStroke(1.dp, if (sel) BiliPink else Color.Transparent),
                                modifier = Modifier.clickable {
                                    onSortChange(mode)
                                    showCategorySheet = false
                                }
                            ) {
                                Text(
                                    text = mode.label,
                                    color = if (sel) BiliPink else Color(0xFFD8DCE8),
                                    fontSize = 12.5.sp,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }

                // All Category Channels
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("题材与来源频道", fontSize = 13.sp, color = Color(0xFF9EA2B4), fontWeight = FontWeight.SemiBold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        channels.forEach { ch ->
                            val sel = selectedChannel == ch.id
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (sel) BiliPink.copy(alpha = 0.2f) else Color(0xFF202230),
                                border = BorderStroke(1.dp, if (sel) BiliPink else Color.Transparent),
                                modifier = Modifier.clickable {
                                    onChannelChange(ch.id)
                                    showCategorySheet = false
                                }
                            ) {
                                val txt = if (ch.count > 0) "${ch.title} (${ch.count})" else ch.title
                                Text(
                                    text = txt,
                                    color = if (sel) BiliPink else Color(0xFFE0E4F0),
                                    fontSize = 12.5.sp,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }

                // Top Actors
                if (topActors.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("热门演职员作品集", fontSize = 13.sp, color = Color(0xFF9EA2B4), fontWeight = FontWeight.SemiBold)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            topActors.forEach { (actor, cnt) ->
                                val sel = selectedActorOrAuthor == actor
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (sel) BiliPink.copy(alpha = 0.2f) else Color(0xFF202230),
                                    modifier = Modifier.clickable {
                                        onSelectActorOrAuthor(actor)
                                        showCategorySheet = false
                                    }
                                ) {
                                    Text(
                                        text = "$actor ($cnt)",
                                        color = if (sel) BiliPink else Color(0xFFD0D4E4),
                                        fontSize = 12.sp,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Top X/TG Bloggers
                if (topAuthors.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("热门创作者 / 目录频道", fontSize = 13.sp, color = Color(0xFF9EA2B4), fontWeight = FontWeight.SemiBold)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            topAuthors.forEach { (author, cnt) ->
                                val sel = selectedActorOrAuthor == author
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (sel) BiliPink.copy(alpha = 0.2f) else Color(0xFF202230),
                                    modifier = Modifier.clickable {
                                        onSelectActorOrAuthor(author)
                                        showCategorySheet = false
                                    }
                                ) {
                                    Text(
                                        text = "@$author ($cnt)",
                                        color = if (sel) BiliPink else Color(0xFFD0D4E4),
                                        fontSize = 12.sp,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun TopBarCircleButton(
    onClick: () -> Unit,
    showBadgeDot: Boolean = false,
    content: @Composable BoxScope.() -> Unit
) {
    Box(modifier = Modifier.size(36.dp)) {
        Surface(
            onClick = onClick,
            shape = CircleShape,
            color = Color(0xFF1C1E2B),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.10f)),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize(),
                content = content
            )
        }
        if (showBadgeDot) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = (-1).dp, y = 1.dp)
                    .size(7.dp)
                    .background(CleanWarnAmber, CircleShape)
            )
        }
    }
}

@Composable
fun HeroVideoCard(
    item: VideoItem,
    imageUrl: String,
    isLiked: Boolean,
    isFav: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = CardBg,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .background(Color(0xFF101118))
            ) {
                AsyncImage(
                    model = imageUrl,
                    contentDescription = item.displayTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )

                // Bottom gradient scrim
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.80f))
                            )
                        )
                )

                // Top-right corner badge
                val badgeText = when {
                    item.isChineseSub -> "中文字幕"
                    item.num.isNotBlank() -> item.num
                    item.libraryName.isNotBlank() -> item.libraryName
                    else -> "精选"
                }
                val badgeColor = if (item.isChineseSub) BiliPink else BiliGold
                Text(
                    text = badgeText,
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .background(badgeColor.copy(alpha = 0.90f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                )

                // Bottom-left info + Bottom-right duration
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            Icon(Icons.Default.PlayCircleOutline, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                            Text(item.formattedSize, color = Color.White, fontSize = 11.5.sp)
                        }
                        if (item.genres.isNotEmpty()) {
                            Text(
                                text = item.genres.take(2).joinToString(" · "),
                                color = Color.White.copy(alpha = 0.88f),
                                fontSize = 11.5.sp
                            )
                        }
                    }
                    if (item.dur > 0) {
                        Text(
                            text = item.formattedDuration,
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = item.displayTitle,
                    color = Color(0xFFF2F4FA),
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = item.displaySubtitle,
                        color = Color(0xFF8E92A4),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (isLiked || isFav) {
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (isLiked) {
                                Icon(
                                    Icons.Default.ThumbUp,
                                    contentDescription = "已点赞",
                                    tint = BiliPink,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                            if (isFav) {
                                Icon(
                                    Icons.Default.Star,
                                    contentDescription = "已收藏",
                                    tint = StarGold,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun BiliVideoCard(
    item: VideoItem,
    imageUrl: String,
    isLiked: Boolean,
    isFav: Boolean,
    isOffline: Boolean,
    isWaterfall: Boolean,
    onClick: () -> Unit
) {
    val cardRatio = if (isWaterfall) item.aspectRatio.coerceIn(0.62f, 1.78f) else (16f / 9f)

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = CardBg,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(cardRatio)
                    .background(Color(0xFF101118))
            ) {
                AsyncImage(
                    model = imageUrl,
                    contentDescription = item.displayTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )

                // Subtle bottom scrim for duration legibility
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(36.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f))
                            )
                        )
                )

                // Top-right corner tag
                val cornerTag = when {
                    isOffline -> "已缓存"
                    item.isChineseSub -> "中字"
                    item.num.isNotBlank() -> item.num.substringBefore('-')
                    item.libraryName.isNotBlank() -> item.libraryName.take(4)
                    else -> null
                }
                if (cornerTag != null) {
                    val tagColor = when {
                        isOffline -> Color(0xFF2EA043)
                        item.isChineseSub -> BiliPink
                        item.isLibraryItem -> BiliGold
                        else -> Color(0xFF1D9BF0)
                    }
                    Text(
                        text = cornerTag,
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(5.dp)
                            .background(tagColor.copy(alpha = 0.88f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 5.dp, vertical = 1.5.dp)
                    )
                }

                // Bottom bar inside cover: size + duration
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        Icon(
                            Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.9f),
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = item.formattedSize,
                            color = Color.White.copy(alpha = 0.9f),
                            fontSize = 10.5.sp
                        )
                    }
                    if (item.dur > 0) {
                        Text(
                            text = item.formattedDuration,
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            // Title & Author footer
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = item.displayTitle,
                    color = Color(0xFFECEEF6),
                    fontSize = 13.sp,
                    lineHeight = 17.5.sp,
                    fontWeight = FontWeight.Medium,
                    minLines = if (isWaterfall) 1 else 2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = item.displaySubtitle,
                        color = Color(0xFF85899C),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (isLiked || isFav) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (isLiked) {
                                Icon(
                                    Icons.Default.ThumbUp,
                                    contentDescription = "已点赞",
                                    tint = BiliPink,
                                    modifier = Modifier.size(12.5.dp)
                                )
                            }
                            if (isFav) {
                                Icon(
                                    Icons.Default.Star,
                                    contentDescription = "已收藏",
                                    tint = StarGold,
                                    modifier = Modifier.size(13.5.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

package com.nasstream.app

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import coil.compose.AsyncImagePainter

@Composable
fun WaterfallScreen(
    state: AppState,
    filtered: List<VideoItem>,
    currentRel: String?,
    authors: List<String>,
    sourceFilter: SourceFilter,
    onSourceChange: (SourceFilter) -> Unit,
    selectedAuthor: String,
    onAuthorChange: (String) -> Unit,
    dateFilter: DateFilter,
    onDateChange: (DateFilter) -> Unit,
    sortMode: SortMode,
    onSortChange: (SortMode) -> Unit,
    onlyFavorites: Boolean,
    onToggleFavorites: () -> Unit,
    onlyOffline: Boolean,
    onToggleOffline: () -> Unit,
    selectedTag: String,
    onTagChange: (String) -> Unit,
    searchText: String,
    onSearchChange: (String) -> Unit,
    onSelectVideo: (VideoItem) -> Unit
) {
    val hasActiveFilters = sourceFilter != SourceFilter.ALL ||
        selectedAuthor != "全部博主" ||
        dateFilter != DateFilter.ALL ||
        onlyFavorites ||
        onlyOffline ||
        selectedTag != "全部标签" ||
        searchText.isNotBlank()

    fun resetFilters() {
        onSourceChange(SourceFilter.ALL)
        onAuthorChange("全部博主")
        onDateChange(DateFilter.ALL)
        if (onlyFavorites) onToggleFavorites()
        if (onlyOffline) onToggleOffline()
        onTagChange("全部标签")
        onSearchChange("")
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0B0F))
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
    ) {
        // Header: Search bar + count + Refresh
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = searchText,
                onValueChange = onSearchChange,
                placeholder = {
                    Text(
                        "搜索编号、演职员、频道或标题 (${filtered.size})",
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                leadingIcon = {
                    Icon(
                        Icons.Default.Search,
                        contentDescription = null,
                        tint = Color(0xFF8E92A4),
                        modifier = Modifier.size(18.dp)
                    )
                },
                trailingIcon = {
                    if (searchText.isNotEmpty()) {
                        IconButton(
                            onClick = { onSearchChange("") },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = "清除搜索",
                                tint = Color(0xFF8E92A4),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Color(0xFF15151E),
                    unfocusedContainerColor = Color(0xFF13131B),
                    focusedBorderColor = Color(0xFF1D9BF0).copy(alpha = 0.7f),
                    unfocusedBorderColor = Color.White.copy(alpha = 0.08f),
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White
                )
            )
            Surface(
                shape = CircleShape,
                color = Color(0xFF161620),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f))
            ) {
                IconButton(
                    onClick = { state.fetchVideos() },
                    modifier = Modifier.size(44.dp)
                ) {
                    if (state.isLoading && state.allVideos.isNotEmpty()) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = Color(0xFF1D9BF0)
                        )
                    } else {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = "刷新",
                            tint = Color.White,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }

        // Filter pills row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            DropdownPill(
                label = sourceFilter.label,
                isActive = sourceFilter != SourceFilter.ALL,
                options = SourceFilter.entries.map { it.label },
                onSelect = { lbl ->
                    SourceFilter.entries.firstOrNull { it.label == lbl }?.let(onSourceChange)
                }
            )
            DropdownPill(
                label = selectedAuthor,
                isActive = selectedAuthor != "全部博主",
                options = authors,
                onSelect = onAuthorChange
            )
            DropdownPill(
                label = dateFilter.label,
                isActive = dateFilter != DateFilter.ALL,
                options = DateFilter.entries.map { it.label },
                onSelect = { lbl ->
                    DateFilter.entries.firstOrNull { it.label == lbl }?.let(onDateChange)
                }
            )
            DropdownPill(
                label = sortMode.label,
                isActive = sortMode != SortMode.NEWEST,
                options = SortMode.entries.map { it.label },
                onSelect = { lbl ->
                    SortMode.entries.firstOrNull { it.label == lbl }?.let(onSortChange)
                }
            )
            DropdownPill(
                label = if (selectedTag == "全部标签") "全部标签" else "#$selectedTag",
                isActive = selectedTag != "全部标签",
                options = listOf("全部标签") + state.allTags,
                onSelect = onTagChange
            )
            FilterChip(
                selected = onlyFavorites,
                onClick = onToggleFavorites,
                label = { Text("收藏", fontSize = 12.sp) },
                leadingIcon = {
                    Icon(
                        if (onlyFavorites) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                },
                shape = RoundedCornerShape(10.dp),
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = Color(0xFF161620),
                    labelColor = Color(0xFFD0D4E0),
                    selectedContainerColor = Color(0xFFFF3B6B).copy(alpha = 0.18f),
                    selectedLabelColor = Color(0xFFFF6B8E),
                    selectedLeadingIconColor = Color(0xFFFF6B8E)
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = onlyFavorites,
                    borderColor = Color.White.copy(alpha = 0.08f),
                    selectedBorderColor = Color(0xFFFF3B6B).copy(alpha = 0.5f)
                )
            )
            FilterChip(
                selected = onlyOffline,
                onClick = onToggleOffline,
                label = { Text("已离线", fontSize = 12.sp) },
                leadingIcon = {
                    Icon(
                        Icons.Default.DownloadDone,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                },
                shape = RoundedCornerShape(10.dp),
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = Color(0xFF161620),
                    labelColor = Color(0xFFD0D4E0),
                    selectedContainerColor = Color(0xFF34C759).copy(alpha = 0.18f),
                    selectedLabelColor = Color(0xFF5CE07D),
                    selectedLeadingIconColor = Color(0xFF5CE07D)
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = onlyOffline,
                    borderColor = Color.White.copy(alpha = 0.08f),
                    selectedBorderColor = Color(0xFF34C759).copy(alpha = 0.5f)
                )
            )
            if (hasActiveFilters) {
                AssistChip(
                    onClick = ::resetFilters,
                    label = { Text("重置", fontSize = 12.sp, color = Color(0xFF1D9BF0)) },
                    leadingIcon = {
                        Icon(
                            Icons.Default.FilterListOff,
                            contentDescription = "重置筛选",
                            tint = Color(0xFF1D9BF0),
                            modifier = Modifier.size(15.dp)
                        )
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = Color(0xFF1D9BF0).copy(alpha = 0.12f)
                    ),
                    border = BorderStroke(1.dp, Color(0xFF1D9BF0).copy(alpha = 0.35f))
                )
            }
        }

        if (state.isLoading && state.allVideos.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(color = Color(0xFF1D9BF0))
                    Text("正在连接 NAS 媒体库...", color = Color(0xFF8E92A4), fontSize = 13.sp)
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
                        tint = Color(0xFF565A6E),
                        modifier = Modifier.size(44.dp)
                    )
                    Text(
                        text = state.loadError?.let { "加载失败: $it" } ?: "当前筛选下暂无匹配视频",
                        color = Color(0xFFB0B4C4),
                        fontSize = 14.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (hasActiveFilters) {
                            Button(
                                onClick = ::resetFilters,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1D9BF0)),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(Icons.Default.FilterListOff, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("清除筛选")
                            }
                        }
                        OutlinedButton(
                            onClick = { state.fetchVideos() },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.2f))
                        ) {
                            Text("重新加载", color = Color.White)
                        }
                    }
                }
            }
        } else {
            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Adaptive(162.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalItemSpacing = 10.dp,
                modifier = Modifier.fillMaxSize()
            ) {
                items(filtered, key = { it.rel }) { item ->
                    WaterfallCard(
                        item = item,
                        thumbUrl = state.thumbUrl(item),
                        isPlaying = item.rel == currentRel,
                        isFav = state.isFavorite(item.rel),
                        isOffline = state.isOffline(item.rel),
                        progress = state.downloadProgress[item.rel],
                        onClick = { onSelectVideo(item) },
                        onToggleFav = { state.toggleFavorite(item.rel) },
                        onDownload = { state.downloadOffline(item) }
                    )
                }
            }
        }
    }
}

@Composable
private fun DropdownPill(
    label: String,
    isActive: Boolean,
    options: List<String>,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        AssistChip(
            onClick = { expanded = true },
            label = {
                Text(
                    label,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (isActive) Color(0xFF66B9FF) else Color(0xFFD0D4E0)
                )
            },
            trailingIcon = {
                Icon(
                    Icons.Default.ArrowDropDown,
                    contentDescription = null,
                    tint = if (isActive) Color(0xFF66B9FF) else Color(0xFF8E92A4),
                    modifier = Modifier.size(16.dp)
                )
            },
            shape = RoundedCornerShape(10.dp),
            colors = AssistChipDefaults.assistChipColors(
                containerColor = if (isActive) Color(0xFF1D9BF0).copy(alpha = 0.16f) else Color(0xFF161620)
            ),
            border = BorderStroke(
                1.dp,
                if (isActive) Color(0xFF1D9BF0).copy(alpha = 0.5f) else Color.White.copy(alpha = 0.08f)
            )
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { opt ->
                DropdownMenuItem(
                    text = {
                        Text(
                            opt,
                            fontWeight = if (opt == label) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (opt == label) Color(0xFF1D9BF0) else Color.Unspecified
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelect(opt)
                    }
                )
            }
        }
    }
}

@Composable
private fun WaterfallCard(
    item: VideoItem,
    thumbUrl: String,
    isPlaying: Boolean,
    isFav: Boolean,
    isOffline: Boolean,
    progress: Float?,
    onClick: () -> Unit,
    onToggleFav: () -> Unit,
    onDownload: () -> Unit
) {
    var imgState by remember(thumbUrl) { mutableStateOf<AsyncImagePainter.State>(AsyncImagePainter.State.Empty) }
    val shimmerTransition = rememberInfiniteTransition(label = "thumbShimmer")
    val shimmerAlpha by shimmerTransition.animateFloat(
        initialValue = 0.28f,
        targetValue = 0.58f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900),
            repeatMode = RepeatMode.Reverse
        ),
        label = "shimmerAlpha"
    )

    val (sourceLabel, sourceColor) = if (item.isLibraryItem) {
        (item.libraryName.ifBlank { "影视" }.take(6)) to Color(0xFFE5A93C)
    } else {
        (item.libraryName.ifBlank { item.source.uppercase() }.take(6)) to Color(0xFF2AABEE)
    }

    val formattedSize = remember(item.sizeMb) {
        if (item.sizeMb >= 1024.0) "%.2f GB".format(item.sizeMb / 1024.0)
        else "%.1f MB".format(item.sizeMb)
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Color(0xFF15151E),
        border = BorderStroke(
            width = if (isPlaying) 2.dp else 1.dp,
            color = if (isPlaying) Color(0xFF1D9BF0) else Color.White.copy(alpha = 0.08f)
        ),
        tonalElevation = 2.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(item.aspectRatio)
                    .background(Color(0xFF1C1C27))
            ) {
                if (imgState is AsyncImagePainter.State.Loading || imgState is AsyncImagePainter.State.Empty) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xFF262634).copy(alpha = shimmerAlpha)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Default.Movie,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.2f),
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }

                AsyncImage(
                    model = thumbUrl,
                    contentDescription = item.displayTitle,
                    contentScale = ContentScale.Crop,
                    onState = { imgState = it },
                    modifier = Modifier.fillMaxSize()
                )

                if (imgState is AsyncImagePainter.State.Error) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xFF1B1B24)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Default.BrokenImage,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.25f),
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }

                // Bottom scrim for crisp badge readability
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f))
                            )
                        )
                )

                // Source badge (AV / TG / X) top-left
                Text(
                    text = sourceLabel,
                    color = sourceColor,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .background(Color.Black.copy(alpha = 0.68f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )

                // Playing indicator top-right
                if (isPlaying) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .background(Color(0xFF1D9BF0), RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Icon(
                            Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(11.dp)
                        )
                        Text("播放中", color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                    }
                }

                // Offline + Duration bottom-right
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isOffline) {
                        Icon(
                            Icons.Default.CheckCircle,
                            contentDescription = "已离线",
                            tint = Color(0xFF34C759),
                            modifier = Modifier
                                .size(16.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.7f))
                        )
                    }
                    if (item.dur > 0) {
                        Text(
                            text = item.formattedDuration,
                            color = Color.White,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .background(Color.Black.copy(alpha = 0.74f), RoundedCornerShape(5.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = if (item.isLibraryItem && item.title.isNotBlank()) item.title else "@${item.author}",
                        color = Color(0xFFF3F4F8),
                        fontSize = 12.5.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = if (item.isLibraryItem) 2 else 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = buildString {
                            if (item.isLibraryItem) {
                                if (item.num.isNotBlank()) append("${item.num} · ")
                                else if (item.author.isNotBlank() && item.author != "unknown") append("${item.author} · ")
                            }
                            append(formattedSize)
                        },
                        color = Color(0xFF8E92A4),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (progress != null) {
                    CircularProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .padding(horizontal = 4.dp)
                            .size(18.dp),
                        strokeWidth = 2.dp,
                        color = Color(0xFF1D9BF0)
                    )
                } else if (!isOffline) {
                    IconButton(onClick = onDownload, modifier = Modifier.size(30.dp)) {
                        Icon(
                            Icons.Default.Download,
                            contentDescription = "缓存",
                            tint = Color(0xFF8E92A4),
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
                IconButton(onClick = onToggleFav, modifier = Modifier.size(30.dp)) {
                    Icon(
                        if (isFav) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                        contentDescription = "收藏",
                        tint = if (isFav) Color(0xFFFF3B6B) else Color(0xFF8E92A4),
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
        }
    }
}

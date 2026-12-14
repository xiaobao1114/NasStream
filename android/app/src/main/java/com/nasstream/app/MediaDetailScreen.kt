package com.nasstream.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MediaDetailScreen(
    state: AppState,
    item: VideoItem,
    onBack: () -> Unit,
    onPlay: () -> Unit,
    onDeleted: () -> Unit
) {
    val context = LocalContext.current
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf<String?>(null) }
    var showTagDialog by remember { mutableStateOf(false) }
    var posterState by remember(item.rel) { mutableStateOf<AsyncImagePainter.State>(AsyncImagePainter.State.Empty) }

    val scroll = rememberScrollState()
    val isFav = state.isFavorite(item.rel)
    val isOffline = state.isOffline(item.rel)
    val dlProg = state.downloadProgress[item.rel]

    val formattedSize = remember(item.sizeMb) {
        if (item.sizeMb >= 1024.0) "%.2f GB".format(item.sizeMb / 1024.0)
        else "%.1f MB".format(item.sizeMb)
    }

    val actorList = remember(item.actors) {
        item.actors
            .split(',', '，', '/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    val sourceLabel = remember(item.source, item.libraryName, item.kind) {
        item.libraryName.ifBlank { if (item.isLibraryItem) "影视库" else "短视频" }
    }

    fun openInExternalPlayer() {
        val streamUri = Uri.parse(state.externalVideoStreamUrl(item.rel))
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(streamUri, "video/*")
            putExtra("title", item.displayTitle)
        }
        try {
            context.startActivity(Intent.createChooser(intent, "选择外部播放器"))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "未找到可用的外部视频播放器", Toast.LENGTH_SHORT).show()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0B0F))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
        ) {
            // Hero backdrop + elevated poster header
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(290.dp)
            ) {
                AsyncImage(
                    model = state.backdropUrl(item),
                    contentDescription = item.displayTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Black.copy(alpha = 0.40f),
                                    Color(0xFF0B0B0F).copy(alpha = 0.65f),
                                    Color(0xFF0B0B0F)
                                )
                            )
                        )
                )

                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                        .padding(12.dp)
                        .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回",
                        tint = Color.White
                    )
                }

                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0xFF1A1A24),
                        shadowElevation = 12.dp,
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
                        modifier = Modifier
                            .width(108.dp)
                            .height(152.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            AsyncImage(
                                model = state.thumbUrl(item),
                                contentDescription = item.displayTitle,
                                contentScale = ContentScale.Crop,
                                onState = { posterState = it },
                                modifier = Modifier.fillMaxSize()
                            )
                            if (posterState is AsyncImagePainter.State.Error) {
                                Icon(
                                    Icons.Default.Movie,
                                    contentDescription = null,
                                    tint = Color.White.copy(alpha = 0.25f),
                                    modifier = Modifier.size(32.dp)
                                )
                            }
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (item.num.isNotBlank()) {
                                Text(
                                    text = item.num,
                                    color = Color(0xFF66B9FF),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .background(Color(0xFF1D9BF0).copy(alpha = 0.18f), RoundedCornerShape(6.dp))
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                            Text(
                                text = sourceLabel,
                                color = Color(0xFFE5A93C),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .background(Color(0xFFE5A93C).copy(alpha = 0.15f), RoundedCornerShape(6.dp))
                                    .padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                        Text(
                            text = item.displayTitle,
                            color = Color.White,
                            fontSize = 18.sp,
                            lineHeight = 23.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (item.author.isNotBlank() && item.author != "unknown") {
                            Text(
                                text = item.author,
                                color = Color(0xFFA0A5B8),
                                fontSize = 12.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Metadata badges
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (item.num.isNotBlank()) {
                        MetaBadge(icon = Icons.Default.ConfirmationNumber, text = item.num, accent = Color(0xFF66B9FF))
                    }
                    if (item.dur > 0) {
                        MetaBadge(icon = Icons.Default.Schedule, text = item.formattedDuration)
                    }
                    MetaBadge(icon = Icons.Default.Storage, text = formattedSize)
                    if (item.date.isNotBlank()) {
                        MetaBadge(icon = Icons.Default.CalendarToday, text = item.date)
                    }
                    MetaBadge(icon = Icons.Default.Source, text = sourceLabel)
                    if (item.w > 0 && item.h > 0) {
                        MetaBadge(icon = Icons.Default.AspectRatio, text = "${item.w}×${item.h}")
                    }
                }

                // Primary Play + External Player buttons
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onPlay,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1D9BF0))
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("立即播放", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    }

                    OutlinedButton(
                        onClick = ::openInExternalPlayer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = Color(0xFF15151E),
                            contentColor = Color.White
                        )
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = Color(0xFF66B9FF)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("用外部播放器打开", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    }
                }

                // Secondary Action Row
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF14141D),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.06f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        DetailActionButton(
                            icon = if (isFav) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            label = if (isFav) "已收藏" else "收藏",
                            tint = if (isFav) Color(0xFFFF3B6B) else Color.White
                        ) { state.toggleFavorite(item.rel) }

                        DetailActionButton(
                            icon = if (isOffline) Icons.Default.CheckCircle else Icons.Default.Download,
                            label = when {
                                isOffline -> "已离线"
                                dlProg != null -> "${(dlProg * 100).toInt()}%"
                                else -> "缓存"
                            },
                            tint = if (isOffline) Color(0xFF34C759) else Color.White
                        ) {
                            if (isOffline) state.deleteOffline(item.rel)
                            else state.downloadOffline(item)
                        }

                        DetailActionButton(
                            icon = Icons.Default.Tag,
                            label = "标签"
                        ) { showTagDialog = true }

                        if (!item.readonly) {
                            DetailActionButton(
                                icon = Icons.Default.DeleteOutline,
                                label = "删除",
                                tint = Color(0xFFFF6961)
                            ) { showDeleteConfirm = true }
                        }
                    }
                }

                // Actor chips
                if (actorList.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "演职员阵容",
                            color = Color(0xFF8E92A4),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            actorList.forEach { actor ->
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = Color(0xFF181824),
                                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Person,
                                            contentDescription = null,
                                            tint = Color(0xFF66B9FF),
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Text(actor, color = Color.White, fontSize = 13.sp)
                                    }
                                }
                            }
                        }
                    }
                }

                // Tags
                val tags = state.tagsFor(item.rel).sorted()
                if (tags.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "我的标签",
                            color = Color(0xFF8E92A4),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            tags.forEach { t ->
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = Color(0xFF1D9BF0).copy(alpha = 0.14f),
                                    border = BorderStroke(1.dp, Color(0xFF1D9BF0).copy(alpha = 0.3f))
                                ) {
                                    Text(
                                        text = "#$t",
                                        color = Color(0xFF66B9FF),
                                        fontSize = 12.sp,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Clean Plot Card
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF14141D),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.06f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                Icons.Default.Description,
                                contentDescription = null,
                                tint = Color(0xFF8E92A4),
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                "剧情简介",
                                color = Color(0xFF8E92A4),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Text(
                            text = item.plot.ifBlank { "暂无简介（该视频尚未刮削出 plot 信息）。" },
                            color = if (item.plot.isBlank()) Color(0xFF6E7285) else Color.White.copy(alpha = 0.88f),
                            fontSize = 14.sp,
                            lineHeight = 22.sp
                        )
                    }
                }

                // File path footer
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFF111118),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "文件位置: ${item.rel}",
                        color = Color(0xFF6E7285),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }

                Spacer(Modifier.height(18.dp))
            }
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("确认删除视频？") },
            text = { Text("将从 NAS 删除文件：\n${item.displayTitle}\n（$formattedSize）") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    state.deleteRemoteVideo(item) { ok, err ->
                        if (ok) onDeleted() else deleteError = err ?: "删除失败"
                    }
                }) { Text("删除", color = Color(0xFFFF453A)) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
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

    if (showTagDialog) {
        var newTag by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showTagDialog = false },
            title = { Text("标签管理") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.allTags.forEach { tag ->
                        val checked = state.tagsFor(item.rel).contains(tag)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { state.toggleTag(tag, item.rel) }
                        ) {
                            Checkbox(checked = checked, onCheckedChange = { state.toggleTag(tag, item.rel) })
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
                                state.toggleTag(t, item.rel)
                                newTag = ""
                            }
                        }) { Text("加") }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTagDialog = false }) { Text("完成") }
            }
        )
    }
}

@Composable
private fun MetaBadge(
    icon: ImageVector,
    text: String,
    accent: Color = Color(0xFFD0D4E0)
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Color(0xFF161620),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accent.copy(alpha = 0.85f),
                modifier = Modifier.size(13.dp)
            )
            Text(
                text = text,
                color = accent,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun DetailActionButton(
    icon: ImageVector,
    label: String,
    tint: Color = Color.White,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(22.dp))
        Spacer(Modifier.height(4.dp))
        Text(label, color = Color.White.copy(alpha = 0.85f), fontSize = 11.sp)
    }
}

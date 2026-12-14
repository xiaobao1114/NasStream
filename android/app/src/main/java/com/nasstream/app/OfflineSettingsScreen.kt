package com.nasstream.app

import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

private enum class ConnState { IDLE, TESTING, OK, ERROR }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OfflineSettingsScreen(
    state: AppState,
    onPlayOffline: (VideoItem) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var lanInput by remember(state.lanUrl) { mutableStateOf(state.lanUrl) }
    var remoteInput by remember(state.remoteUrl) { mutableStateOf(state.remoteUrl) }
    var tokenInput by remember(state.remoteToken) { mutableStateOf(state.remoteToken) }
    var modeInput by remember(state.serverMode) { mutableStateOf(state.serverMode) }
    var showToken by remember { mutableStateOf(false) }

    var connState by remember {
        mutableStateOf(
            when {
                state.loadError != null && state.allVideos.isEmpty() -> ConnState.ERROR
                state.allVideos.isNotEmpty() -> ConnState.OK
                else -> ConnState.IDLE
            }
        )
    }
    LaunchedEffect(state.allVideos.size, state.loadError) {
        if (connState != ConnState.TESTING) {
            connState = when {
                state.loadError != null && state.allVideos.isEmpty() -> ConnState.ERROR
                state.allVideos.isNotEmpty() -> ConnState.OK
                else -> ConnState.IDLE
            }
        }
    }
    var newTag by remember { mutableStateOf("") }
    var showClearConfirm by remember { mutableStateOf(false) }

    val offlineList = remember(state.allVideos, state.offlineRels, state.offlineMeta) {
        state.offlineVideosList()
    }

    val activePingMs = if (state.isUsingRemote) state.remotePingMs else state.lanPingMs
    val (statusText, statusColor) = when (connState) {
        ConnState.TESTING -> "测速中..." to Color(0xFFFFB020)
        ConnState.OK -> {
            val prefix = if (state.isUsingRemote) "远程" else "内网"
            val suffix = activePingMs?.let { " · ${it}ms" } ?: " · ${state.allVideos.size}部"
            val color = if (state.isUsingRemote) Color(0xFF38BDF8) else SafeGreen
            (prefix + suffix) to color
        }
        ConnState.ERROR -> "连接失败" to Color(0xFFFF453A)
        ConnState.IDLE -> {
            if (state.isUsingRemote) "远程待连" to Color(0xFF38BDF8)
            else "内网待连" to Color(0xFF8E92A4)
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0B0F))
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Text(
                text = "我的与设置",
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier.padding(bottom = 2.dp)
            )
        }

        // Card 1: NAS Server Connection (Dual LAN / Remote HTTPS Auto-Switch)
        item {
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
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Default.Dns,
                                contentDescription = null,
                                tint = Color(0xFF1D9BF0),
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = "NAS 服务器",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = statusColor.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, statusColor.copy(alpha = 0.35f))
                        ) {
                            Text(
                                text = statusText,
                                color = statusColor,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }

                    // Server mode selector (自动切换 / 仅内网 / 仅远程)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ServerMode.entries.forEach { m ->
                            val selected = modeInput == m
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) BiliPink.copy(alpha = 0.20f) else Color(0xFF101018),
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) BiliPink.copy(alpha = 0.7f) else Color.White.copy(alpha = 0.10f)
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { modeInput = m }
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 9.dp)
                                ) {
                                    Text(
                                        text = m.label,
                                        color = if (selected) BiliPink else Color(0xFFD0D4E4),
                                        fontSize = 12.5.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = lanInput,
                        onValueChange = { lanInput = it },
                        label = { Text("内网地址 (Wi-Fi 优先)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        placeholder = { Text(AppState.DEFAULT_LAN_URL) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = Color(0xFF101018),
                            unfocusedContainerColor = Color(0xFF101018),
                            focusedBorderColor = Color(0xFF1D9BF0),
                            unfocusedBorderColor = Color.White.copy(alpha = 0.12f),
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White
                        )
                    )

                    OutlinedTextField(
                        value = remoteInput,
                        onValueChange = { remoteInput = it },
                        label = { Text("公网 HTTPS 地址 (5G/外出自动切换)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        placeholder = { Text("https://media.example.com（可选）") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = Color(0xFF101018),
                            unfocusedContainerColor = Color(0xFF101018),
                            focusedBorderColor = Color(0xFF38BDF8),
                            unfocusedBorderColor = Color.White.copy(alpha = 0.12f),
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White
                        )
                    )

                    OutlinedTextField(
                        value = tokenInput,
                        onValueChange = { tokenInput = it },
                        label = { Text("远程访问令牌 (X-Media-Token)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        placeholder = { Text("可选：若服务端开启令牌鉴权请填写") },
                        singleLine = true,
                        visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showToken = !showToken }) {
                                Icon(
                                    imageVector = if (showToken) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (showToken) "隐藏令牌" else "显示令牌",
                                    tint = Color(0xFF8E92A4)
                                )
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = Color(0xFF101018),
                            unfocusedContainerColor = Color(0xFF101018),
                            focusedBorderColor = Color(0xFF38BDF8),
                            unfocusedBorderColor = Color.White.copy(alpha = 0.12f),
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White
                        )
                    )

                    // Dual-path ping readout (accurately distinguishes 已连通 / 待测速 / 未连通)
                    val (lanStatusText, lanStatusColor) = when {
                        state.lanPingMs != null -> "${state.lanPingMs}ms" to SafeGreen
                        !state.isUsingRemote && connState == ConnState.OK -> "已连通" to SafeGreen
                        state.hasTestedBoth -> "未连通" to CleanDangerRed
                        else -> "待测速" to Color(0xFF8E92A4)
                    }
                    val (remStatusText, remStatusColor) = when {
                        state.remotePingMs != null -> "${state.remotePingMs}ms" to Color(0xFF38BDF8)
                        state.isUsingRemote && connState == ConnState.OK -> "已连通" to Color(0xFF38BDF8)
                        state.hasTestedBoth -> "未连通" to CleanDangerRed
                        else -> "待测速" to Color(0xFF8E92A4)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF101018), RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "内网: $lanStatusText",
                            color = lanStatusColor,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            text = "当前: ${if (state.isUsingRemote) "远程" else "内网"}",
                            color = Color(0xFFD0D4E0),
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            text = "远程: $remStatusText",
                            color = remStatusColor,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    if (state.loadError != null && connState == ConnState.ERROR) {
                        Text(
                            text = "错误: ${state.loadError}",
                            color = Color(0xFFFF6961),
                            fontSize = 12.sp
                        )
                    }

                    Button(
                        onClick = {
                            state.updateServerConfig(lanInput, remoteInput, tokenInput, modeInput)
                            scope.launch {
                                connState = ConnState.TESTING
                                val (lanMs, remMs) = state.testBothConnections()
                                val activeOk = when (modeInput) {
                                    ServerMode.LAN -> lanMs != null
                                    ServerMode.REMOTE -> remMs != null
                                    ServerMode.AUTO -> lanMs != null || remMs != null
                                }
                                connState = if (activeOk) ConnState.OK else ConnState.ERROR
                                if (activeOk) state.fetchVideos(skipResolve = true)
                            }
                        },
                        enabled = connState != ConnState.TESTING,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1D9BF0)),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 11.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 46.dp)
                    ) {
                        if (connState == ConnState.TESTING) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            text = "保存并测试双路连接",
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // Card 2: In-App Update
        item {
            val latest = state.latestUpdateInfo
            val hasNewer = latest != null && latest.versionCode > BuildConfig.VERSION_CODE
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
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Default.SystemUpdate,
                                contentDescription = null,
                                tint = BiliPink,
                                modifier = Modifier.size(20.dp)
                            )
                            Column {
                                Text(
                                    text = "应用更新",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "当前 v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})",
                                    fontSize = 12.sp,
                                    color = Color(0xFF8E92A4),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        val badgeColor = if (hasNewer) BiliPink else SafeGreen
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = badgeColor.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.35f))
                        ) {
                            Text(
                                text = if (hasNewer) "新版本 v${latest!!.versionName}" else "已是最新",
                                color = badgeColor,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }

                    Button(
                        onClick = {
                            state.checkForAppUpdate(manual = true) { msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        enabled = !state.isCheckingUpdate,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (hasNewer) BiliPink else Color(0xFF222434)
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 11.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 46.dp)
                    ) {
                        if (state.isCheckingUpdate) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "正在检查更新...",
                                color = Color.White,
                                fontSize = 13.5.sp,
                                maxLines = 1,
                                softWrap = false
                            )
                        } else {
                            Icon(
                                Icons.Default.Refresh,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (hasNewer) "立即升级到 v${latest!!.versionName}" else "检查更新",
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.5.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // Card 3: Offline Cache Header
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xFF14141D),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Default.DownloadDone,
                                contentDescription = null,
                                tint = Color(0xFF34C759),
                                modifier = Modifier.size(20.dp)
                            )
                            Column {
                                Text(
                                    "离线缓存",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White,
                                    maxLines = 1
                                )
                                Text(
                                    "${offlineList.size} 部 · ${Formatter.formatFileSize(context, state.offlineBytes)}",
                                    fontSize = 12.sp,
                                    color = Color(0xFF8E92A4),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (offlineList.isNotEmpty()) {
                            TextButton(
                                onClick = { showClearConfirm = true },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text("全部清空", color = Color(0xFFFF453A), fontSize = 13.sp, maxLines = 1, softWrap = false)
                            }
                        }
                    }

                    if (offlineList.isEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0xFF101018),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    Icons.Default.CloudDownload,
                                    contentDescription = null,
                                    tint = Color(0xFF565A6E),
                                    modifier = Modifier.size(22.dp)
                                )
                                Text(
                                    "暂无离线视频，可在播放页或竖刷页面点击缓存图标下载到手机。",
                                    color = Color(0xFF8E92A4),
                                    fontSize = 12.5.sp,
                                    lineHeight = 18.sp
                                )
                            }
                        }
                    }
                }
            }
        }

        if (offlineList.isNotEmpty()) {
            items(offlineList, key = { it.rel }) { item ->
                val srcLabel = item.source.uppercase()
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF15151E),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.07f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = srcLabel,
                            color = Color(0xFF66B9FF),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .background(Color(0xFF1D9BF0).copy(alpha = 0.16f), RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 3.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (item.isLibraryItem) item.displayTitle else "@${item.author} · ${item.displayTitle}",
                                color = Color.White,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${"%.1f".format(item.sizeMb)} MB · ${item.formattedDuration}",
                                color = Color(0xFF8E92A4),
                                fontSize = 11.5.sp
                            )
                        }
                        IconButton(onClick = { onPlayOffline(item) }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.PlayArrow, contentDescription = "播放", tint = Color(0xFF1D9BF0))
                        }
                        IconButton(onClick = { state.deleteOffline(item.rel) }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = "删除", tint = Color(0xFF8E92A4))
                        }
                    }
                }
            }
        }

        // Card 4: Custom Tags
        item {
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
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Default.Tag,
                            contentDescription = null,
                            tint = Color(0xFFE5A93C),
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            "自定义标签",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = newTag,
                            onValueChange = { newTag = it },
                            placeholder = { Text("输入新标签名", fontSize = 13.sp) },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = Color(0xFF101018),
                                unfocusedContainerColor = Color(0xFF101018),
                                focusedBorderColor = Color(0xFF1D9BF0),
                                unfocusedBorderColor = Color.White.copy(alpha = 0.12f),
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White
                            )
                        )
                        Button(
                            onClick = {
                                state.addCustomTag(newTag)
                                newTag = ""
                            },
                            enabled = newTag.isNotBlank(),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1D9BF0)),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text("添加", maxLines = 1, softWrap = false)
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        state.allTags.forEach { tag ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = Color(0xFF1C1C28),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f))
                            ) {
                                Text(
                                    text = "#$tag",
                                    color = Color(0xFFD0D4E0),
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "NasStream v${BuildConfig.VERSION_NAME} · 内外网自动切换 · 支持应用内更新",
                    color = Color(0xFF62667A),
                    fontSize = 11.5.sp
                )
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空离线缓存？") },
            text = { Text("将删除全部 ${offlineList.size} 部已离线视频（释放 ${Formatter.formatFileSize(context, state.offlineBytes)}）。") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    state.clearAllOffline()
                }) { Text("清空", color = Color(0xFFFF453A)) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消") }
            }
        )
    }
}

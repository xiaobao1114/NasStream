package com.nasstream.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File

data class AppUpdateInfo(
    val appId: String,
    val versionCode: Int,
    val versionName: String,
    val changelog: String,
    val sizeBytes: Long,
    val sha256: String,
    val downloadPath: String,
    val publishedAt: String
) {
    val sizeMbText: String
        get() = if (sizeBytes > 0L) "%.1f MB".format(sizeBytes / (1024.0 * 1024.0)) else ""
}

sealed class UpdateUiState {
    data class Available(val info: AppUpdateInfo) : UpdateUiState()
    data class Downloading(
        val info: AppUpdateInfo,
        val downloadedBytes: Long,
        val totalBytes: Long
    ) : UpdateUiState()
    data class NeedPermission(val info: AppUpdateInfo, val apkFile: File) : UpdateUiState()
    data class ReadyToInstall(val info: AppUpdateInfo, val apkFile: File) : UpdateUiState()
    data class Error(val info: AppUpdateInfo?, val message: String) : UpdateUiState()
}

object AppUpdateInstaller {
    fun canInstallPackages(context: Context): Boolean {
        return runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(true)
    }

    fun openUnknownSourcesSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            Toast.makeText(context, "无法打开安装权限设置，请在系统设置中手动开启", Toast.LENGTH_LONG).show()
        }
    }

    fun launchApkInstall(context: Context, apkFile: File): Boolean {
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.onFailure { err ->
            Toast.makeText(context, "调起系统安装器失败：${err.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
        }.getOrDefault(false)
    }
}

@Composable
fun AppUpdateDialog(state: AppState) {
    val dialogState = state.activeUpdateDialog ?: return
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // When returning from system unknown-sources settings, auto-advance if permission is now granted
    DisposableEffect(lifecycleOwner, dialogState) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && dialogState is UpdateUiState.NeedPermission) {
                if (AppUpdateInstaller.canInstallPackages(context) && dialogState.apkFile.exists()) {
                    state.onInstallPermissionGranted(dialogState.info, dialogState.apkFile)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    when (dialogState) {
        is UpdateUiState.Available -> {
            val info = dialogState.info
            AlertDialog(
                onDismissRequest = { state.dismissUpdateDialog() },
                containerColor = Color(0xFF161722),
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Default.SystemUpdate,
                            contentDescription = null,
                            tint = BiliPink,
                            modifier = Modifier.size(22.dp)
                        )
                        Text(
                            text = "发现新版本 v${info.versionName}",
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val meta = buildList {
                            add("Build ${info.versionCode}")
                            if (info.sizeMbText.isNotBlank()) add(info.sizeMbText)
                            if (info.publishedAt.isNotBlank()) add(info.publishedAt.take(10))
                        }.joinToString(" · ")
                        Text(
                            text = meta,
                            color = Color(0xFF9EA2B4),
                            fontSize = 12.sp
                        )
                        if (info.changelog.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Color(0xFF101119),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.06f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 200.dp)
                            ) {
                                Text(
                                    text = info.changelog,
                                    color = Color(0xFFE0E4F0),
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    modifier = Modifier
                                        .verticalScroll(rememberScrollState())
                                        .padding(10.dp)
                                )
                            }
                        }
                        Text(
                            text = "下载完成后将自动校验 SHA-256 并调起系统安装器覆盖升级，数据不丢失。",
                            color = Color(0xFF7C8094),
                            fontSize = 11.5.sp
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { state.startUpdateDownload(info) },
                        colors = ButtonDefaults.buttonColors(containerColor = BiliPink),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("立即更新", color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        TextButton(
                            onClick = { state.skipUpdateVersion(info.versionCode) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text("忽略此版", color = Color(0xFF8E92A4), fontSize = 12.sp, maxLines = 1, softWrap = false)
                        }
                        TextButton(
                            onClick = { state.dismissUpdateDialog() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text("稍后", color = Color(0xFFB8BCCF), fontSize = 12.5.sp, maxLines = 1, softWrap = false)
                        }
                    }
                }
            )
        }

        is UpdateUiState.Downloading -> {
            val info = dialogState.info
            val total = if (dialogState.totalBytes > 0L) dialogState.totalBytes else info.sizeBytes
            val progress = if (total > 0L) {
                (dialogState.downloadedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            } else 0f
            val pct = (progress * 100).toInt()
            val dlMb = dialogState.downloadedBytes / (1024.0 * 1024.0)
            val totalMb = total / (1024.0 * 1024.0)
            AlertDialog(
                onDismissRequest = { /* prevent accidental dismiss during download; use Cancel button */ },
                containerColor = Color(0xFF161722),
                title = {
                    Text(
                        text = "正在下载 v${info.versionName}...",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (total > 0L) {
                            LinearProgressIndicator(
                                progress = { progress },
                                color = BiliPink,
                                trackColor = Color.White.copy(alpha = 0.12f),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                            )
                        } else {
                            LinearProgressIndicator(
                                color = BiliPink,
                                trackColor = Color.White.copy(alpha = 0.12f),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = if (total > 0L) "%.1f / %.1f MB".format(dlMb, totalMb) else "%.1f MB".format(dlMb),
                                color = Color(0xFFB8BCCF),
                                fontSize = 12.5.sp
                            )
                            Text(
                                text = if (total > 0L) "$pct%" else "下载中…",
                                color = BiliPink,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Text(
                            text = if (state.isUsingRemote) "正在通过远程 HTTPS 下载安装包并校验 SHA-256…" else "正在通过局域网高速下载安装包…",
                            color = Color(0xFF8E92A4),
                            fontSize = 11.5.sp
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { state.cancelUpdateDownload() }) {
                        Text("取消下载", color = Color(0xFFFF6961))
                    }
                }
            )
        }

        is UpdateUiState.NeedPermission -> {
            val info = dialogState.info
            AlertDialog(
                onDismissRequest = { state.dismissUpdateDialog() },
                containerColor = Color(0xFF161722),
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Default.Security,
                            contentDescription = null,
                            tint = CleanWarnAmber,
                            modifier = Modifier.size(22.dp)
                        )
                        Text(
                            text = "需要开启安装权限",
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "安装包 v${info.versionName} 已下载并通过 SHA-256 安全校验。",
                            color = SafeGreen,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "请开启「允许来自此来源的应用」后返回即可继续安装。",
                            color = Color(0xFFE0E4F0),
                            fontSize = 13.5.sp,
                            lineHeight = 20.sp
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { AppUpdateInstaller.openUnknownSourcesSettings(context) },
                        colors = ButtonDefaults.buttonColors(containerColor = BiliPink),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("前往开启权限", color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            onClick = {
                                if (AppUpdateInstaller.canInstallPackages(context)) {
                                    state.onInstallPermissionGranted(info, dialogState.apkFile)
                                } else {
                                    Toast.makeText(context, "尚未开启安装权限，请先前往设置开启", Toast.LENGTH_SHORT).show()
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text("继续安装", color = SafeGreen, maxLines = 1, softWrap = false)
                        }
                        TextButton(
                            onClick = { state.dismissUpdateDialog() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text("稍后", color = Color.Gray, maxLines = 1, softWrap = false)
                        }
                    }
                }
            )
        }

        is UpdateUiState.ReadyToInstall -> {
            val info = dialogState.info
            AlertDialog(
                onDismissRequest = { state.dismissUpdateDialog() },
                containerColor = Color(0xFF161722),
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Default.Verified,
                            contentDescription = null,
                            tint = SafeGreen,
                            modifier = Modifier.size(22.dp)
                        )
                        Text(
                            text = "安装包已就绪 (v${info.versionName})",
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                },
                text = {
                    Text(
                        text = "已完成完整性与 SHA-256 校验。如果系统安装界面未自动弹出，请点击「立即安装」。",
                        color = Color(0xFFD0D4E0),
                        fontSize = 13.sp,
                        lineHeight = 19.sp
                    )
                },
                confirmButton = {
                    Button(
                        onClick = { AppUpdateInstaller.launchApkInstall(context, dialogState.apkFile) },
                        colors = ButtonDefaults.buttonColors(containerColor = BiliPink),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("立即安装", color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { state.dismissUpdateDialog() }) {
                        Text("关闭", color = Color.Gray)
                    }
                }
            )
        }

        is UpdateUiState.Error -> {
            AlertDialog(
                onDismissRequest = { state.dismissUpdateDialog() },
                containerColor = Color(0xFF161722),
                title = {
                    Text(
                        text = "更新失败",
                        color = Color(0xFFFF6961),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Text(
                        text = dialogState.message,
                        color = Color(0xFFD0D4E0),
                        fontSize = 13.sp,
                        lineHeight = 19.sp
                    )
                },
                confirmButton = {
                    if (dialogState.info != null) {
                        Button(
                            onClick = { state.startUpdateDownload(dialogState.info) },
                            colors = ButtonDefaults.buttonColors(containerColor = BiliPink),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("重试下载", color = Color.White)
                        }
                    } else {
                        TextButton(onClick = { state.dismissUpdateDialog() }) {
                            Text("知道了", color = BiliPink)
                        }
                    }
                },
                dismissButton = {
                    if (dialogState.info != null) {
                        TextButton(onClick = { state.dismissUpdateDialog() }) {
                            Text("取消", color = Color.Gray)
                        }
                    }
                }
            )
        }
    }
}

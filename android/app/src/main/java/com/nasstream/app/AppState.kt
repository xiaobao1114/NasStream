package com.nasstream.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class AppState(private val context: Context) {
    companion object {
        const val DEFAULT_LAN_URL = "http://192.168.1.100:18888"
        const val DEFAULT_REMOTE_URL = ""
    }

    private val prefs = context.getSharedPreferences("nasstream_prefs", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val offlineDir = File(context.filesDir, "offline").apply { mkdirs() }
    private val manifestLock = Any()
    private val activeDownloads = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private var fetchVideosJob: Job? = null
    private var syncStateJob: Job? = null
    private var networkSwitchJob: Job? = null
    private var updateDownloadJob: Job? = null
    private var initialSyncDone: Boolean = false
    private var startupUpdateChecked: Boolean = false

    private val initialLanUrl: String = run {
        val savedLan = prefs.getString("lan_url", null)?.trim()?.trimEnd('/')
        if (!savedLan.isNullOrBlank()) {
            normalizeUrl(savedLan, defaultScheme = "http")
        } else {
            val legacy = prefs.getString("server_url", null)?.trim()?.trimEnd('/')
            if (!legacy.isNullOrBlank()) {
                normalizeUrl(legacy, defaultScheme = "http")
            } else {
                DEFAULT_LAN_URL
            }
        }
    }
    private val initialRemoteUrl: String = run {
        val savedRemote = prefs.getString("remote_url", null)?.trim()?.trimEnd('/')
        if (!savedRemote.isNullOrBlank()) normalizeUrl(savedRemote, defaultScheme = "https") else DEFAULT_REMOTE_URL
    }
    private val initialRemoteToken: String = run {
        val saved = prefs.getString("remote_token", null)?.trim()
        if (!saved.isNullOrBlank()) saved else BuildConfig.DEFAULT_REMOTE_TOKEN
    }
    private val initialServerMode: ServerMode =
        ServerMode.fromCode(prefs.getString("server_mode", ServerMode.AUTO.code))

    var lanUrl by mutableStateOf(initialLanUrl)
    var remoteUrl by mutableStateOf(initialRemoteUrl)
    var remoteToken by mutableStateOf(initialRemoteToken)
    var serverMode by mutableStateOf(initialServerMode)
    var isUsingRemote by mutableStateOf(initialServerMode == ServerMode.REMOTE && initialRemoteUrl.isNotBlank())
    var serverUrl by mutableStateOf(
        if (initialServerMode == ServerMode.REMOTE && initialRemoteUrl.isNotBlank()) initialRemoteUrl else initialLanUrl
    )
    var lanPingMs by mutableStateOf<Int?>(null)
    var remotePingMs by mutableStateOf<Int?>(null)
    var hasTestedBoth by mutableStateOf(false)

    @Volatile private var volatileRemoteUrl: String = initialRemoteUrl
    @Volatile private var volatileRemoteToken: String = initialRemoteToken
    @Volatile private var volatileIsUsingRemote: Boolean = (initialServerMode == ServerMode.REMOTE)

    var allVideos by mutableStateOf<List<VideoItem>>(emptyList())
    var videoByRel by mutableStateOf<Map<String, VideoItem>>(emptyMap())
    var isLoading by mutableStateOf(false)
    var loadError by mutableStateOf<String?>(null)

    var likes by mutableStateOf<Set<String>>(emptySet())
    var favorites by mutableStateOf<Set<String>>(emptySet())
    var watchHistory by mutableStateOf<List<WatchHistoryItem>>(emptyList())
    var historyByRel by mutableStateOf<Map<String, WatchHistoryItem>>(emptyMap())
    var cleanupDays by mutableIntStateOf(7)
    var pendingCleanupCount by mutableIntStateOf(0)
    var deletedAutoCount by mutableIntStateOf(0)
    var isSyncingState by mutableStateOf(false)
    var lastStateSyncOk by mutableStateOf(false)

    var allTags by mutableStateOf<List<String>>(listOf("精选", "待看", "高画质"))
    var videoTags by mutableStateOf<Map<String, Set<String>>>(emptyMap())

    var offlineRels by mutableStateOf<Set<String>>(emptySet())
    var offlineMeta by mutableStateOf<Map<String, VideoItem>>(emptyMap())
    var offlineBytes by mutableStateOf(0L)
    val downloadProgress = mutableStateMapOf<String, Float>()
    var lastDownloadError by mutableStateOf<String?>(null)

    // In-App Self-Update state
    var latestUpdateInfo by mutableStateOf<AppUpdateInfo?>(null)
    var activeUpdateDialog by mutableStateOf<UpdateUiState?>(null)
    var isCheckingUpdate by mutableStateOf(false)

    init {
        loadLibrary()
        reloadOfflineIndex()
        cleanStaleUpdateFiles()
        registerNetworkCallback()
    }

    private fun normalizeUrl(raw: String, defaultScheme: String = "http"): String {
        var s = raw.trim().trimEnd('/')
        if (s.isEmpty()) return ""
        if (!s.startsWith("http://", ignoreCase = true) && !s.startsWith("https://", ignoreCase = true)) {
            s = "$defaultScheme://$s"
        }
        return s
    }

    private fun setActiveEndpoint(url: String, remote: Boolean): Boolean {
        val clean = url.trimEnd('/')
        val changed = (serverUrl != clean) || (isUsingRemote != remote)
        volatileIsUsingRemote = remote
        isUsingRemote = remote
        serverUrl = clean
        return changed
    }

    fun updateServerConfig(
        newLanUrl: String,
        newRemoteUrl: String,
        newRemoteToken: String,
        newMode: ServerMode
    ) {
        val cleanLan = normalizeUrl(newLanUrl, defaultScheme = "http")
        val cleanRemote = normalizeUrl(newRemoteUrl, defaultScheme = "https")
        val cleanToken = newRemoteToken.trim()

        lanUrl = cleanLan
        remoteUrl = cleanRemote
        remoteToken = cleanToken
        serverMode = newMode
        volatileRemoteUrl = cleanRemote
        volatileRemoteToken = cleanToken
        initialSyncDone = false
        hasTestedBoth = false
        lanPingMs = null
        remotePingMs = null

        when (newMode) {
            ServerMode.LAN -> setActiveEndpoint(cleanLan.ifBlank { DEFAULT_LAN_URL }, remote = false)
            ServerMode.REMOTE -> {
                if (cleanRemote.isNotBlank()) {
                    setActiveEndpoint(cleanRemote, remote = true)
                } else {
                    setActiveEndpoint(cleanLan.ifBlank { DEFAULT_LAN_URL }, remote = false)
                }
            }
            ServerMode.AUTO -> Unit
        }

        prefs.edit()
            .putString("lan_url", cleanLan)
            .putString("remote_url", cleanRemote)
            .putString("remote_token", cleanToken)
            .putString("server_mode", newMode.code)
            .putString("server_url", cleanLan)
            .apply()
    }

    fun updateServerUrl(newUrl: String) {
        updateServerConfig(newUrl, remoteUrl, remoteToken, serverMode)
    }

    fun authHeadersForUrl(url: String): Map<String, String> {
        val token = volatileRemoteToken
        if (token.isBlank()) return emptyMap()
        return mapOf("X-Media-Token" to token)
    }

    private fun applyAuthHeaders(conn: HttpURLConnection, fullUrl: String) {
        val headers = authHeadersForUrl(fullUrl)
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
    }

    private fun isOnWifiOrEthernet(): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching false
            val net = cm.activeNetwork ?: return@runCatching false
            val caps = cm.getNetworkCapabilities(net) ?: return@runCatching false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }.getOrDefault(false)
    }

    private suspend fun probeEndpoint(
        baseUrl: String,
        sendToken: Boolean,
        timeoutMs: Int
    ): Int? = withContext(Dispatchers.IO) {
        if (baseUrl.isBlank()) return@withContext null
        val t0 = System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        try {
            val fullUrl = "${baseUrl.trimEnd('/')}/api/videos"
            conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                if (sendToken && volatileRemoteToken.isNotBlank()) {
                    setRequestProperty("X-Media-Token", volatileRemoteToken)
                }
            }
            if (conn.responseCode in 200..299) {
                (System.currentTimeMillis() - t0).toInt().coerceAtLeast(1)
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun resolveActiveServer(): Boolean {
        return when (serverMode) {
            ServerMode.LAN -> setActiveEndpoint(lanUrl, remote = false)
            ServerMode.REMOTE -> {
                if (remoteUrl.isNotBlank()) setActiveEndpoint(remoteUrl, remote = true)
                else setActiveEndpoint(lanUrl, remote = false)
            }
            ServerMode.AUTO -> {
                if (isOnWifiOrEthernet()) {
                    val ms = probeEndpoint(lanUrl, sendToken = true, timeoutMs = 1500)
                    lanPingMs = ms
                    if (ms != null || remoteUrl.isBlank()) {
                        setActiveEndpoint(lanUrl, remote = false)
                    } else {
                        setActiveEndpoint(remoteUrl, remote = true)
                    }
                } else if (remoteUrl.isNotBlank()) {
                    lanPingMs = null
                    setActiveEndpoint(remoteUrl, remote = true)
                } else {
                    setActiveEndpoint(lanUrl, remote = false)
                }
            }
        }
    }

    suspend fun testBothConnections(): Pair<Int?, Int?> {
        val (lanMs, remMs) = coroutineScope {
            val lanDef = async { probeEndpoint(lanUrl, sendToken = true, timeoutMs = 1500) }
            val remDef = async { probeEndpoint(remoteUrl, sendToken = true, timeoutMs = 6000) }
            lanDef.await() to remDef.await()
        }
        lanPingMs = lanMs
        remotePingMs = remMs
        hasTestedBoth = true
        when (serverMode) {
            ServerMode.LAN -> setActiveEndpoint(lanUrl, remote = false)
            ServerMode.REMOTE -> setActiveEndpoint(remoteUrl, remote = true)
            ServerMode.AUTO -> {
                if (lanMs != null) {
                    setActiveEndpoint(lanUrl, remote = false)
                } else if (remMs != null) {
                    setActiveEndpoint(remoteUrl, remote = true)
                }
            }
        }
        return lanMs to remMs
    }

    private fun registerNetworkCallback() {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            val callback = object : ConnectivityManager.NetworkCallback() {
                private fun scheduleReprobe() {
                    networkSwitchJob?.cancel()
                    networkSwitchJob = scope.launch {
                        delay(700L)
                        if (serverMode != ServerMode.AUTO) return@launch
                        val changed = resolveActiveServer()
                        if (changed || allVideos.isEmpty()) {
                            fetchVideos(skipResolve = true)
                        }
                    }
                }

                override fun onAvailable(network: Network) {
                    scheduleReprobe()
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val hasWifi = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    // Trigger re-probe when transport class mismatches active endpoint
                    if ((hasWifi && isUsingRemote) || (!hasWifi && !isUsingRemote)) {
                        scheduleReprobe()
                    }
                }

                override fun onLost(network: Network) {
                    scheduleReprobe()
                }
            }
            cm.registerDefaultNetworkCallback(callback)
        }
    }

    fun encodeRel(rel: String): String =
        rel.split("/").joinToString("/") { Uri.encode(it) }

    fun videoStreamUrl(rel: String): String =
        "${serverUrl.trimEnd('/')}/video/${encodeRel(rel)}"

    fun remuxStreamUrl(rel: String): String =
        "${serverUrl.trimEnd('/')}/remux/${encodeRel(rel)}"

    fun externalVideoStreamUrl(rel: String): String {
        val base = videoStreamUrl(rel)
        return if (isUsingRemote && remoteToken.isNotBlank()) {
            "$base?token=${Uri.encode(remoteToken)}"
        } else {
            base
        }
    }

    fun transcodeStreamUrl(rel: String): String =
        "${serverUrl.trimEnd('/')}/transcode/${encodeRel(rel)}"

    fun thumbUrl(item: VideoItem): String =
        "${serverUrl.trimEnd('/')}/thumb/${encodeRel(item.rel)}?v=${Uri.encode(item.v)}"

    fun backdropUrl(item: VideoItem): String =
        "${serverUrl.trimEnd('/')}/backdrop/${encodeRel(item.rel)}?v=${Uri.encode(item.v)}"

    fun historyThumbUrl(thumbKey: String): String =
        "${serverUrl.trimEnd('/')}/history-thumb/${Uri.encode(thumbKey)}.jpg"

    fun historyCoverUrl(item: WatchHistoryItem): String {
        val active = videoByRel[item.rel]
        return when {
            !item.isDeleted && active != null -> thumbUrl(active)
            item.thumbKey.isNotBlank() -> historyThumbUrl(item.thumbKey)
            active != null -> thumbUrl(active)
            else -> ""
        }
    }

    fun subtitleFullUrl(trackUrl: String): String {
        if (trackUrl.startsWith("http://") || trackUrl.startsWith("https://")) return trackUrl
        val path = if (trackUrl.startsWith("/")) trackUrl else "/$trackUrl"
        return "${serverUrl.trimEnd('/')}$path"
    }

    suspend fun fetchSubtitles(rel: String): List<SubtitleTrack> = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val fullUrl = "${serverUrl.trimEnd('/')}/subtitles/${encodeRel(rel)}"
            conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 8000
                applyAuthHeaders(this, fullUrl)
            }
            if (conn.responseCode !in 200..299) return@withContext emptyList()
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONArray(body)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val url = o.optString("url", "")
                    if (url.isNotBlank()) {
                        add(
                            SubtitleTrack(
                                lang = o.optString("lang", "default"),
                                label = o.optString("label", o.optString("lang", "字幕")),
                                format = o.optString("format", "srt"),
                                url = url
                            )
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        } finally {
            conn?.disconnect()
        }
    }

    fun playbackUri(item: VideoItem): Uri {
        val local = localFile(item.rel)
        if (local.exists() && local.length() > 0) return Uri.fromFile(local)
        return if (item.rel.endsWith(".m2ts", ignoreCase = true)) {
            Uri.parse(remuxStreamUrl(item.rel))
        } else {
            Uri.parse(videoStreamUrl(item.rel))
        }
    }

    private suspend fun fetchVideosFromBaseUrl(baseUrl: String): List<VideoItem> = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val fullUrl = "${baseUrl.trimEnd('/')}/api/videos"
            conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 15000
                applyAuthHeaders(this, fullUrl)
            }
            val code = conn.responseCode
            if (code == 401) {
                throw IllegalStateException("远程令牌无效或未配置 (HTTP 401)")
            }
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONArray(body)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val genresArr = o.optJSONArray("genres")
                    val genresList = if (genresArr != null) {
                        buildList(genresArr.length()) {
                            for (gi in 0 until genresArr.length()) {
                                val gs = genresArr.optString(gi, "").trim()
                                if (gs.isNotEmpty()) add(gs)
                            }
                        }
                    } else emptyList()
                    val relVal = o.getString("rel")
                    val idVal = o.optString("id", "").ifBlank { relVal }
                    val titleVal = o.optString("title", "")
                    val plotVal = o.optString("plot", "")
                    val actorsVal = o.optString("actors", "")
                    val numVal = o.optString("num", "")
                    val authorVal = o.optString("author", "unknown")
                    val parsedActors = actorsVal.split(',', '，', '/')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                    val searchIdx = buildString {
                        append(titleVal).append(' ')
                        append(numVal).append(' ')
                        append(actorsVal).append(' ')
                        append(authorVal).append(' ')
                        genresList.forEach { append(it).append(' ') }
                        append(plotVal)
                    }.lowercase()
                    add(
                        VideoItem(
                            rel = relVal,
                            source = o.optString("source", "media"),
                            author = authorVal,
                            title = titleVal,
                            plot = plotVal,
                            actors = actorsVal,
                            num = numVal,
                            sizeMb = o.optDouble("size_mb", 0.0),
                            mtime = o.optDouble("mtime", 0.0),
                            date = o.optString("date", ""),
                            w = o.optInt("w", 720),
                            h = o.optInt("h", 1280),
                            dur = o.optInt("dur", 0),
                            v = o.optString("v", ""),
                            hasSub = o.optBoolean("has_sub", false),
                            genres = genresList,
                            id = idVal,
                            kind = o.optString("kind", "short"),
                            libraryName = o.optString("library_name", ""),
                            readonly = o.optBoolean("readonly", false),
                            actorList = parsedActors,
                            searchIndex = searchIdx
                        )
                    )
                }
            }
        } finally {
            conn?.disconnect()
        }
    }

    fun fetchVideos(skipResolve: Boolean = false) {
        fetchVideosJob?.cancel()
        fetchVideosJob = scope.launch {
            isLoading = true
            loadError = null
            try {
                if (!skipResolve) {
                    resolveActiveServer()
                }
                if (!startupUpdateChecked) {
                    startupUpdateChecked = true
                    checkForAppUpdate(manual = false)
                }
                if (!initialSyncDone) {
                    syncAndFetchLibraryState(pushLocalFirst = true)
                }
                val list = try {
                    fetchVideosFromBaseUrl(serverUrl)
                } catch (e: CancellationException) {
                    throw e
                } catch (firstErr: Exception) {
                    // Fallback to remote HTTPS if AUTO mode tried LAN and LAN dropped
                    if (serverMode == ServerMode.AUTO && !isUsingRemote && remoteUrl.isNotBlank()) {
                        setActiveEndpoint(remoteUrl, remote = true)
                        fetchVideosFromBaseUrl(remoteUrl)
                    } else {
                        throw firstErr
                    }
                }
                allVideos = list
                videoByRel = list.associateBy { it.rel }
                if (syncStateJob?.isActive != true) {
                    syncAndFetchLibraryState(pushLocalFirst = !initialSyncDone)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loadError = e.message ?: "连接失败"
            } finally {
                isLoading = false
            }
        }
    }

    suspend fun pingServer(): Int? {
        return probeEndpoint(serverUrl, sendToken = isUsingRemote, timeoutMs = 5000)
    }

    // ---- In-App Self-Update ----

    private fun updatesDir(): File = File(context.cacheDir, "updates").apply { mkdirs() }

    private fun cleanStaleUpdateFiles() {
        if (updateDownloadJob?.isActive == true) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val dir = File(context.cacheDir, "updates")
                if (dir.exists()) {
                    dir.listFiles()?.forEach { it.delete() }
                }
            }
        }
    }

    fun dismissUpdateDialog() {
        if (activeUpdateDialog !is UpdateUiState.Downloading) {
            activeUpdateDialog = null
        }
    }

    fun skipUpdateVersion(versionCode: Int) {
        prefs.edit().putInt("skipped_update_version_code", versionCode).apply()
        activeUpdateDialog = null
    }

    fun cancelUpdateDownload() {
        updateDownloadJob?.cancel()
        updateDownloadJob = null
        activeUpdateDialog = null
        scope.launch(Dispatchers.IO) {
            runCatching { File(updatesDir(), "nas-video-update.apk.tmp").delete() }
        }
    }

    fun onInstallPermissionGranted(info: AppUpdateInfo, apkFile: File) {
        activeUpdateDialog = UpdateUiState.ReadyToInstall(info, apkFile)
        AppUpdateInstaller.launchApkInstall(context, apkFile)
    }

    fun checkForAppUpdate(
        manual: Boolean = false,
        onManualMessage: ((String) -> Unit)? = null
    ) {
        if (isCheckingUpdate) return
        scope.launch {
            isCheckingUpdate = true
            try {
                if (manual) {
                    resolveActiveServer()
                }
                val json = getJson("/api/app-update", timeoutMs = 8000)
                if (json == null || !json.optBoolean("ok", false)) {
                    if (manual) {
                        val err = json?.optString("error", "")?.ifBlank { null } ?: "无法获取更新信息"
                        onManualMessage?.invoke("检查更新失败：$err")
                    }
                    return@launch
                }
                val info = AppUpdateInfo(
                    appId = json.optString("app_id", BuildConfig.APPLICATION_ID),
                    versionCode = json.optInt("version_code", 0),
                    versionName = json.optString("version_name", ""),
                    changelog = json.optString("changelog", ""),
                    sizeBytes = json.optLong("size_bytes", 0L),
                    sha256 = json.optString("sha256", "").trim().lowercase(),
                    downloadPath = json.optString("download_path", "/download-apk").ifBlank { "/download-apk" },
                    publishedAt = json.optString("published_at", "")
                )
                latestUpdateInfo = info
                val skippedCode = prefs.getInt("skipped_update_version_code", -1)
                if (info.versionCode > BuildConfig.VERSION_CODE) {
                    if (manual || info.versionCode != skippedCode) {
                        activeUpdateDialog = UpdateUiState.Available(info)
                    }
                } else if (manual) {
                    onManualMessage?.invoke("当前已是最新版本 v${BuildConfig.VERSION_NAME}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (manual) {
                    onManualMessage?.invoke("检查更新失败：${e.message ?: "网络异常"}")
                }
            } finally {
                isCheckingUpdate = false
            }
        }
    }

    fun startUpdateDownload(info: AppUpdateInfo) {
        updateDownloadJob?.cancel()
        activeUpdateDialog = UpdateUiState.Downloading(
            info = info,
            downloadedBytes = 0L,
            totalBytes = info.sizeBytes
        )
        updateDownloadJob = scope.launch {
            val dir = updatesDir()
            val tmpFile = File(dir, "nas-video-update.apk.tmp")
            val finalFile = File(dir, "nas-video-update.apk")
            val downloadUrl = if (
                info.downloadPath.startsWith("http://", ignoreCase = true) ||
                info.downloadPath.startsWith("https://", ignoreCase = true)
            ) {
                info.downloadPath
            } else {
                val path = if (info.downloadPath.startsWith("/")) info.downloadPath else "/${info.downloadPath}"
                "${serverUrl.trimEnd('/')}$path"
            }

            val result: Result<File> = withContext(Dispatchers.IO) {
                var conn: HttpURLConnection? = null
                try {
                    if (tmpFile.exists()) tmpFile.delete()
                    conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 12000
                        readTimeout = 30000
                        applyAuthHeaders(this, downloadUrl)
                    }
                    val code = conn.responseCode
                    if (code == 401) {
                        return@withContext Result.failure(IllegalStateException("远程令牌无效 (HTTP 401)"))
                    }
                    if (code !in 200..299) {
                        return@withContext Result.failure(IllegalStateException("下载失败 (HTTP $code)"))
                    }
                    val contentLen = conn.contentLengthLong
                    val totalBytes = if (contentLen > 0L) contentLen else info.sizeBytes
                    val digest = MessageDigest.getInstance("SHA-256")
                    var copied = 0L
                    var lastEmitMs = 0L
                    var lastPct = -1

                    conn.inputStream.use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            val buf = ByteArray(131072)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                digest.update(buf, 0, n)
                                copied += n
                                val nowMs = System.currentTimeMillis()
                                val pct = if (totalBytes > 0L) ((copied * 100L) / totalBytes).toInt() else -1
                                if (nowMs - lastEmitMs >= 140L || (pct >= 0 && pct != lastPct)) {
                                    lastEmitMs = nowMs
                                    lastPct = pct
                                    val snapCopied = copied
                                    val snapTotal = totalBytes
                                    withContext(Dispatchers.Main) {
                                        activeUpdateDialog = UpdateUiState.Downloading(
                                            info = info,
                                            downloadedBytes = snapCopied,
                                            totalBytes = snapTotal
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (copied <= 0L || (info.sizeBytes > 0L && copied != info.sizeBytes) || (contentLen > 0L && copied != contentLen)) {
                        tmpFile.delete()
                        return@withContext Result.failure(IllegalStateException("安装包大小校验不一致，请重试"))
                    }

                    val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
                    if (info.sha256.isNotBlank() && !actualSha256.equals(info.sha256, ignoreCase = true)) {
                        tmpFile.delete()
                        return@withContext Result.failure(IllegalStateException("安装包 SHA-256 校验失败，已拦截安装"))
                    }

                    if (finalFile.exists()) finalFile.delete()
                    if (!tmpFile.renameTo(finalFile)) {
                        tmpFile.delete()
                        return@withContext Result.failure(IllegalStateException("写入更新缓存失败"))
                    }
                    Result.success(finalFile)
                } catch (e: CancellationException) {
                    tmpFile.delete()
                    throw e
                } catch (e: Exception) {
                    tmpFile.delete()
                    Result.failure(e)
                } finally {
                    conn?.disconnect()
                }
            }

            result.fold(
                onSuccess = { apkFile ->
                    if (AppUpdateInstaller.canInstallPackages(context)) {
                        activeUpdateDialog = UpdateUiState.ReadyToInstall(info, apkFile)
                        AppUpdateInstaller.launchApkInstall(context, apkFile)
                    } else {
                        activeUpdateDialog = UpdateUiState.NeedPermission(info, apkFile)
                    }
                },
                onFailure = { err ->
                    activeUpdateDialog = UpdateUiState.Error(info, err.message ?: "下载更新失败")
                }
            )
        }
    }

    // ---- Likes, Favorites, Watch History & Auto-Cleanup Sync ----

    private fun loadLibrary() {
        likes = prefs.getStringSet("likes", emptySet())?.toSet() ?: emptySet()
        favorites = prefs.getStringSet("favorites", emptySet())?.toSet() ?: emptySet()
        val tagsJson = prefs.getString("all_tags", null)
        if (tagsJson != null) {
            runCatching {
                val arr = JSONArray(tagsJson)
                val list = (0 until arr.length()).map { arr.getString(it) }
                if (list.isNotEmpty()) allTags = list
            }
        }
        val vtJson = prefs.getString("video_tags", null)
        if (vtJson != null) {
            runCatching {
                val obj = JSONObject(vtJson)
                val map = mutableMapOf<String, Set<String>>()
                obj.keys().forEach { k ->
                    val arr = obj.getJSONArray(k)
                    map[k] = (0 until arr.length()).map { arr.getString(it) }.toSet()
                }
                videoTags = map
            }
        }
    }

    private fun persistLikesAndFavorites() {
        prefs.edit()
            .putStringSet("likes", HashSet(likes))
            .putStringSet("favorites", HashSet(favorites))
            .apply()
    }

    fun isLiked(rel: String): Boolean = likes.contains(rel)

    fun isFavorite(rel: String): Boolean = favorites.contains(rel)

    fun isWatched(rel: String): Boolean = historyByRel.containsKey(rel)

    fun lastWatchedPosSec(rel: String): Double = historyByRel[rel]?.lastPosSec ?: 0.0

    fun syncAndFetchLibraryState(pushLocalFirst: Boolean = false) {
        syncStateJob?.cancel()
        syncStateJob = scope.launch {
            isSyncingState = true
            try {
                val shouldPush = pushLocalFirst || !initialSyncDone
                if (shouldPush) {
                    val localLikes = likes.toList()
                    val localFavs = favorites.toList()
                    val syncRes = postJson(
                        path = "/api/sync",
                        payload = JSONObject()
                            .put("likes", JSONArray(localLikes))
                            .put("favorites", JSONArray(localFavs)),
                        timeoutMs = 10000
                    )
                    if (syncRes != null && syncRes.optBoolean("ok", false)) {
                        val mergedLikes = syncRes.optStringSet("likes")
                        val mergedFavs = syncRes.optStringSet("favorites")
                        if (mergedLikes != null) likes = mergedLikes
                        if (mergedFavs != null) favorites = mergedFavs
                        initialSyncDone = true
                        persistLikesAndFavorites()
                    } else if (localLikes.isEmpty() && localFavs.isEmpty()) {
                        initialSyncDone = true
                    } else {
                        fetchLibraryStateInternal(overwriteLocalSets = false)
                        return@launch
                    }
                }
                fetchLibraryStateInternal(overwriteLocalSets = initialSyncDone)
            } finally {
                isSyncingState = false
            }
        }
    }

    fun refreshLibraryState() {
        if (!initialSyncDone) {
            syncAndFetchLibraryState(pushLocalFirst = true)
            return
        }
        scope.launch {
            fetchLibraryStateInternal(overwriteLocalSets = true)
        }
    }

    private suspend fun fetchLibraryStateInternal(overwriteLocalSets: Boolean = initialSyncDone): Boolean {
        val json = getJson("/api/state", timeoutMs = 10000) ?: return false
        if (!json.optBoolean("ok", false)) return false

        val serverLikes = json.optStringSet("likes")
        val serverFavs = json.optStringSet("favorites")
        if (overwriteLocalSets) {
            if (serverLikes != null) likes = serverLikes
            if (serverFavs != null) favorites = serverFavs
        } else {
            if (serverLikes != null) likes = likes + serverLikes
            if (serverFavs != null) favorites = favorites + serverFavs
        }
        persistLikesAndFavorites()

        cleanupDays = json.optInt("cleanup_days", 7).coerceAtLeast(1)
        val histArr = json.optJSONArray("history") ?: JSONArray()
        val parsed = ArrayList<WatchHistoryItem>(histArr.length())
        for (i in 0 until histArr.length()) {
            val o = histArr.optJSONObject(i) ?: continue
            val relVal = o.optString("rel", "")
            if (relVal.isBlank()) continue
            val isL = o.optBoolean("is_liked", likes.contains(relVal))
            val isF = o.optBoolean("is_favorited", favorites.contains(relVal))
            parsed.add(
                WatchHistoryItem(
                    rel = relVal,
                    id = o.optString("id", "").ifBlank { relVal },
                    source = o.optString("source", "media"),
                    title = o.optString("title", ""),
                    num = o.optString("num", ""),
                    author = o.optString("author", ""),
                    actors = o.optString("actors", ""),
                    dur = o.optInt("dur", 0),
                    sizeMb = o.optDouble("size_mb", 0.0).let { if (it.isNaN()) 0.0 else it },
                    thumbKey = o.optString("thumb_key", ""),
                    firstWatchedAt = o.optDouble("first_watched_at", 0.0).let { if (it.isNaN()) 0.0 else it },
                    lastWatchedAt = o.optDouble("last_watched_at", 0.0).let { if (it.isNaN()) 0.0 else it },
                    watchCount = o.optInt("watch_count", 1),
                    lastPosSec = o.optDouble("last_pos_sec", 0.0).let { if (it.isNaN()) 0.0 else it },
                    status = o.optString("status", "active"),
                    deletedAt = o.optNullableDouble("deleted_at"),
                    isLiked = isL,
                    isFavorited = isF,
                    expiresAt = o.optNullableDouble("expires_at"),
                    daysLeft = o.optNullableDouble("days_left")
                )
            )
        }
        watchHistory = parsed
        historyByRel = parsed.associateBy { it.rel }
        pendingCleanupCount = json.optInt(
            "pending_cleanup_count",
            parsed.count { it.isPendingCleanup }
        )
        deletedAutoCount = json.optInt(
            "deleted_auto_count",
            parsed.count { it.status == "deleted_auto" }
        )
        lastStateSyncOk = true
        return true
    }

    private fun updateLocalHistoryProtection(rel: String, liked: Boolean, favorited: Boolean) {
        val nowSec = System.currentTimeMillis() / 1000.0
        val updated = watchHistory.map { h ->
            if (h.rel != rel) {
                h
            } else {
                val protected = liked || favorited
                val exp = if (!h.isDeleted && !protected && h.lastWatchedAt > 0.0) {
                    h.lastWatchedAt + cleanupDays * 86400.0
                } else null
                val left = exp?.let { ((it - nowSec) / 86400.0).coerceAtLeast(0.0) }
                h.copy(
                    isLiked = liked,
                    isFavorited = favorited,
                    expiresAt = exp,
                    daysLeft = left
                )
            }
        }
        watchHistory = updated
        historyByRel = updated.associateBy { it.rel }
        pendingCleanupCount = updated.count { it.isPendingCleanup }
    }

    fun toggleLike(rel: String) {
        val next = likes.toMutableSet()
        val newValue = next.add(rel)
        if (!newValue) next.remove(rel)
        likes = next
        persistLikesAndFavorites()
        updateLocalHistoryProtection(rel, liked = newValue, favorited = favorites.contains(rel))

        scope.launch {
            val res = postJson(
                path = "/api/like",
                payload = JSONObject().put("rel", rel).put("value", newValue)
            )
            if (res != null && res.optBoolean("ok", false)) {
                fetchLibraryStateInternal()
            }
        }
    }

    fun toggleFavorite(rel: String) {
        val next = favorites.toMutableSet()
        val newValue = next.add(rel)
        if (!newValue) next.remove(rel)
        favorites = next
        persistLikesAndFavorites()
        updateLocalHistoryProtection(rel, liked = likes.contains(rel), favorited = newValue)

        scope.launch {
            val res = postJson(
                path = "/api/favorite",
                payload = JSONObject().put("rel", rel).put("value", newValue)
            )
            if (res != null && res.optBoolean("ok", false)) {
                fetchLibraryStateInternal()
            }
        }
    }

    fun recordWatch(item: VideoItem, posSec: Double? = null, refreshState: Boolean = false) {
        val nowSec = System.currentTimeMillis() / 1000.0
        val existing = historyByRel[item.rel]
        val liked = likes.contains(item.rel)
        val fav = favorites.contains(item.rel)
        val protected = liked || fav
        val exp = if (!protected) nowSec + cleanupDays * 86400.0 else null
        val newPos = posSec?.coerceAtLeast(0.0) ?: existing?.lastPosSec ?: 0.0

        val optimistic = WatchHistoryItem(
            rel = item.rel,
            id = item.id,
            source = item.source,
            title = item.title,
            num = item.num,
            author = item.author,
            actors = item.actors,
            dur = item.dur,
            sizeMb = item.sizeMb,
            thumbKey = existing?.thumbKey.orEmpty(),
            firstWatchedAt = existing?.firstWatchedAt?.takeIf { it > 0.0 } ?: nowSec,
            lastWatchedAt = nowSec,
            watchCount = existing?.watchCount ?: 1,
            lastPosSec = newPos,
            status = "active",
            deletedAt = null,
            isLiked = liked,
            isFavorited = fav,
            expiresAt = exp,
            daysLeft = if (exp != null) cleanupDays.toDouble() else null
        )
        val nextList = buildList(watchHistory.size + 1) {
            add(optimistic)
            watchHistory.forEach { if (it.rel != item.rel) add(it) }
        }
        watchHistory = nextList
        historyByRel = nextList.associateBy { it.rel }
        pendingCleanupCount = nextList.count { it.isPendingCleanup }

        scope.launch {
            val payload = JSONObject()
                .put("rel", item.rel)
                .put("title", item.title)
                .put("source", item.source)
                .put("author", item.author)
                .put("actors", item.actors)
                .put("num", item.num)
                .put("dur", item.dur)
                .put("size_mb", item.sizeMb)
            if (posSec != null) {
                payload.put("pos_sec", posSec.coerceAtLeast(0.0))
            }
            val res = postJson("/api/watch", payload, timeoutMs = 8000)
            if (refreshState && res != null && res.optBoolean("ok", false)) {
                fetchLibraryStateInternal()
            }
        }
    }

    fun deleteHistoryItem(rel: String, onResult: ((Boolean) -> Unit)? = null) {
        val nextList = watchHistory.filterNot { it.rel == rel }
        watchHistory = nextList
        historyByRel = nextList.associateBy { it.rel }
        pendingCleanupCount = nextList.count { it.isPendingCleanup }
        deletedAutoCount = nextList.count { it.status == "deleted_auto" }

        scope.launch {
            val res = postJson("/api/history/delete", JSONObject().put("rel", rel))
            val ok = res != null && res.optBoolean("ok", false)
            if (ok) fetchLibraryStateInternal()
            onResult?.invoke(ok)
        }
    }

    fun clearDeletedHistory(onResult: ((Boolean) -> Unit)? = null) {
        scope.launch {
            val res = postJson("/api/history/delete", JSONObject().put("clear_deleted", true))
            val ok = res != null && res.optBoolean("ok", false)
            if (ok) fetchLibraryStateInternal()
            onResult?.invoke(ok)
        }
    }

    suspend fun runAutoCleanup(dryRun: Boolean): Result<CleanupRunResult> {
        val json = postJson(
            path = "/api/cleanup/run",
            payload = JSONObject().put("dry_run", dryRun),
            timeoutMs = 30000
        ) ?: return Result.failure(IllegalStateException("无法连接 NAS 服务器"))

        if (!json.optBoolean("ok", false)) {
            val err = json.optString("error", "").ifBlank { "清理请求失败" }
            return Result.failure(IllegalStateException(err))
        }

        val candidates = parseCleanupList(json.optJSONArray("candidates"))
        val deleted = parseCleanupList(json.optJSONArray("deleted"))
        val freedMb = json.optDouble("freed_mb", Double.NaN).let {
            if (it.isNaN()) {
                val bytes = json.optDouble("freed_bytes", 0.0)
                if (bytes.isNaN()) 0.0 else bytes / (1024.0 * 1024.0)
            } else it
        }

        if (!dryRun) {
            fetchLibraryStateInternal()
            if (deleted.isNotEmpty()) {
                fetchVideos(skipResolve = true)
            }
        }
        return Result.success(
            CleanupRunResult(
                dryRun = json.optBoolean("dry_run", dryRun),
                candidates = candidates,
                deleted = deleted,
                freedMb = freedMb
            )
        )
    }

    private fun parseCleanupList(arr: JSONArray?): List<CleanupCandidate> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i)
                if (obj != null) {
                    val rel = obj.optString("rel", "")
                    if (rel.isNotBlank()) {
                        add(
                            CleanupCandidate(
                                rel = rel,
                                title = obj.optString("title", "").ifBlank {
                                    rel.substringAfterLast('/').substringBeforeLast('.')
                                },
                                source = obj.optString("source", ""),
                                sizeMb = obj.optDouble("size_mb", 0.0).let { if (it.isNaN()) 0.0 else it },
                                lastWatchedAt = obj.optDouble("last_watched_at", 0.0).let { if (it.isNaN()) 0.0 else it }
                            )
                        )
                    }
                } else {
                    val relStr = arr.optString(i, "")
                    if (relStr.isNotBlank()) {
                        val h = historyByRel[relStr]
                        add(
                            CleanupCandidate(
                                rel = relStr,
                                title = h?.displayTitle ?: relStr.substringAfterLast('/').substringBeforeLast('.'),
                                source = h?.source.orEmpty(),
                                sizeMb = h?.sizeMb ?: 0.0,
                                lastWatchedAt = h?.lastWatchedAt ?: 0.0
                            )
                        )
                    }
                }
            }
        }
    }

    private suspend fun getJson(path: String, timeoutMs: Int = 8000): JSONObject? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val fullUrl = "${serverUrl.trimEnd('/')}$path"
            conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                applyAuthHeaders(this, fullUrl)
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            runCatching { JSONObject(text) }.getOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private suspend fun postJson(
        path: String,
        payload: JSONObject,
        timeoutMs: Int = 8000
    ): JSONObject? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val fullUrl = "${serverUrl.trimEnd('/')}$path"
            conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                applyAuthHeaders(this, fullUrl)
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            runCatching { JSONObject(text) }.getOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun JSONObject.optStringSet(key: String): Set<String>? {
        val arr = optJSONArray(key) ?: return null
        val out = LinkedHashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "")
            if (s.isNotBlank()) out.add(s)
        }
        return out
    }

    private fun JSONObject.optNullableDouble(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val v = optDouble(key, Double.NaN)
        return if (v.isNaN()) null else v
    }

    // ---- Custom Tags ----

    fun tagsFor(rel: String): Set<String> = videoTags[rel] ?: emptySet()

    fun toggleTag(tag: String, rel: String) {
        val nextMap = videoTags.toMutableMap()
        val set = (nextMap[rel] ?: emptySet()).toMutableSet()
        if (!set.add(tag)) set.remove(tag)
        if (set.isEmpty()) nextMap.remove(rel) else nextMap[rel] = set
        videoTags = nextMap
        val obj = JSONObject()
        nextMap.forEach { (k, v) -> obj.put(k, JSONArray(v.toList())) }
        prefs.edit().putString("video_tags", obj.toString()).apply()
    }

    fun addCustomTag(raw: String) {
        val t = raw.trim()
        if (t.isEmpty() || allTags.contains(t)) return
        val next = allTags + t
        allTags = next
        prefs.edit().putString("all_tags", JSONArray(next).toString()).apply()
    }

    // ---- Offline cache ----

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    fun localFile(rel: String): File {
        val ext = rel.substringAfterLast('.', "mp4")
        return File(offlineDir, "${md5(rel)}.$ext")
    }

    fun isOffline(rel: String): Boolean = offlineRels.contains(rel)

    fun offlineVideosList(): List<VideoItem> {
        return offlineRels.mapNotNull { rel ->
            videoByRel[rel] ?: offlineMeta[rel]
        }.sortedByDescending { it.mtime }
    }

    private fun readOfflineSnapshotIo(): Triple<Set<String>, Map<String, VideoItem>, Long> {
        synchronized(manifestLock) {
            val manifestFile = File(offlineDir, "manifest.json")
            val valid = LinkedHashSet<String>()
            val metas = LinkedHashMap<String, VideoItem>()
            var bytes = 0L
            if (manifestFile.exists()) {
                runCatching {
                    val obj = JSONObject(manifestFile.readText())
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val rel = keys.next()
                        val raw = obj.opt(rel)
                        val fileName = when (raw) {
                            is String -> raw
                            is JSONObject -> raw.optString("file", localFile(rel).name)
                            else -> localFile(rel).name
                        }
                        val f = File(offlineDir, fileName)
                        if (f.exists() && f.length() > 0L) {
                            valid.add(rel)
                            bytes += f.length()
                            if (raw is JSONObject) {
                                metas[rel] = VideoItem(
                                    rel = rel,
                                    source = raw.optString("source", "media"),
                                    author = raw.optString("author", "unknown"),
                                    title = raw.optString("title", ""),
                                    plot = raw.optString("plot", ""),
                                    actors = raw.optString("actors", ""),
                                    num = raw.optString("num", ""),
                                    sizeMb = raw.optDouble("size_mb", f.length() / (1024.0 * 1024.0)),
                                    mtime = raw.optDouble("mtime", f.lastModified() / 1000.0),
                                    date = raw.optString("date", ""),
                                    w = raw.optInt("w", 1280),
                                    h = raw.optInt("h", 720),
                                    dur = raw.optInt("dur", 0),
                                    v = raw.optString("v", ""),
                                    hasSub = raw.optBoolean("has_sub", false),
                                    id = raw.optString("id", rel),
                                    kind = raw.optString("kind", "short"),
                                    libraryName = raw.optString("library_name", ""),
                                    readonly = raw.optBoolean("readonly", false)
                                )
                            } else {
                                metas[rel] = VideoItem(
                                    rel = rel,
                                    source = rel.substringBefore('/', "media"),
                                    author = "离线缓存",
                                    title = rel.substringAfterLast('/').substringBeforeLast('.'),
                                    plot = "",
                                    actors = "",
                                    num = "",
                                    sizeMb = f.length() / (1024.0 * 1024.0),
                                    mtime = f.lastModified() / 1000.0,
                                    date = "",
                                    w = 1280,
                                    h = 720,
                                    dur = 0,
                                    v = ""
                                )
                            }
                        }
                    }
                }
            }
            return Triple(valid, metas, bytes)
        }
    }

    fun reloadOfflineIndex() {
        scope.launch {
            val (valid, metas, bytes) = withContext(Dispatchers.IO) { readOfflineSnapshotIo() }
            offlineRels = valid
            offlineMeta = metas
            offlineBytes = bytes
        }
    }

    private suspend fun updateManifestIo(addItem: VideoItem? = null, removeRel: String? = null) {
        val (valid, metas, bytes) = withContext(Dispatchers.IO) {
            synchronized(manifestLock) {
                val manifestFile = File(offlineDir, "manifest.json")
                val tmpFile = File(offlineDir, "manifest.json.tmp")
                val obj = if (manifestFile.exists()) {
                    runCatching { JSONObject(manifestFile.readText()) }.getOrElse { JSONObject() }
                } else JSONObject()
                if (addItem != null) {
                    val entry = JSONObject()
                        .put("file", localFile(addItem.rel).name)
                        .put("id", addItem.id)
                        .put("source", addItem.source)
                        .put("author", addItem.author)
                        .put("title", addItem.title)
                        .put("plot", addItem.plot)
                        .put("actors", addItem.actors)
                        .put("num", addItem.num)
                        .put("size_mb", addItem.sizeMb)
                        .put("mtime", addItem.mtime)
                        .put("date", addItem.date)
                        .put("w", addItem.w)
                        .put("h", addItem.h)
                        .put("dur", addItem.dur)
                        .put("v", addItem.v)
                        .put("has_sub", addItem.hasSub)
                        .put("kind", addItem.kind)
                        .put("library_name", addItem.libraryName)
                        .put("readonly", addItem.readonly)
                    obj.put(addItem.rel, entry)
                }
                if (removeRel != null) {
                    obj.remove(removeRel)
                }
                tmpFile.writeText(obj.toString())
                if (!tmpFile.renameTo(manifestFile)) {
                    manifestFile.writeText(obj.toString())
                    tmpFile.delete()
                }
            }
            readOfflineSnapshotIo()
        }
        offlineRels = valid
        offlineMeta = metas
        offlineBytes = bytes
    }

    fun downloadOffline(item: VideoItem, onComplete: ((Boolean, String?) -> Unit)? = null) {
        if (isOffline(item.rel) || downloadProgress.containsKey(item.rel)) return
        downloadProgress[item.rel] = 0.01f
        lastDownloadError = null
        val job = scope.launch {
            val dest = localFile(item.rel)
            val tmp = File(offlineDir, "${dest.name}.tmp")
            val (ok, errMsg) = withContext(Dispatchers.IO) {
                var conn: HttpURLConnection? = null
                try {
                    val fullUrl = videoStreamUrl(item.rel)
                    conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 10000
                        readTimeout = 30000
                        applyAuthHeaders(this, fullUrl)
                    }
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        return@withContext false to "下载失败 (HTTP $code)"
                    }
                    val total = conn.contentLengthLong
                    var copied = 0L
                    conn.inputStream.use { input ->
                        FileOutputStream(tmp).use { output ->
                            val buf = ByteArray(131072)
                            var lastUiEmitMs = 0L
                            var lastUiPct = 0.01f
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                copied += n
                                val nowMs = System.currentTimeMillis()
                                if (total > 0) {
                                    val p = (copied.toFloat() / total.toFloat()).coerceIn(0.01f, 0.99f)
                                    if (nowMs - lastUiEmitMs >= 160L || p - lastUiPct >= 0.01f) {
                                        lastUiEmitMs = nowMs
                                        lastUiPct = p
                                        withContext(Dispatchers.Main) {
                                            downloadProgress[item.rel] = p
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (copied <= 0L || (total > 0L && copied != total)) {
                        tmp.delete()
                        return@withContext false to "文件下载不完整，请重试"
                    }
                    if (dest.exists()) dest.delete()
                    val renamed = tmp.renameTo(dest)
                    if (!renamed) {
                        tmp.delete()
                        false to "保存离线文件失败"
                    } else {
                        true to null
                    }
                } catch (e: CancellationException) {
                    tmp.delete()
                    throw e
                } catch (e: Exception) {
                    tmp.delete()
                    false to (e.message ?: "下载中断")
                } finally {
                    conn?.disconnect()
                }
            }
            activeDownloads.remove(item.rel)
            downloadProgress.remove(item.rel)
            if (ok) {
                updateManifestIo(addItem = item)
            } else {
                lastDownloadError = errMsg
            }
            onComplete?.invoke(ok, errMsg)
        }
        activeDownloads[item.rel] = job
    }

    fun deleteOffline(rel: String) {
        activeDownloads.remove(rel)?.cancel()
        downloadProgress.remove(rel)
        scope.launch {
            withContext(Dispatchers.IO) {
                localFile(rel).delete()
                File(offlineDir, "${localFile(rel).name}.tmp").delete()
            }
            updateManifestIo(removeRel = rel)
        }
    }

    fun clearAllOffline() {
        val jobs = activeDownloads.values.toList()
        activeDownloads.clear()
        jobs.forEach { it.cancel() }
        downloadProgress.clear()
        scope.launch {
            withContext(Dispatchers.IO) {
                synchronized(manifestLock) {
                    offlineDir.listFiles()?.forEach { it.delete() }
                }
            }
            offlineRels = emptySet()
            offlineMeta = emptyMap()
            offlineBytes = 0L
        }
    }

    fun deleteRemoteVideo(item: VideoItem, onResult: (Boolean, String?) -> Unit) {
        scope.launch {
            val (ok, err) = withContext(Dispatchers.IO) {
                var conn: HttpURLConnection? = null
                try {
                    val fullUrl = "${serverUrl.trimEnd('/')}/api/delete"
                    conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        connectTimeout = 8000
                        readTimeout = 10000
                        applyAuthHeaders(this, fullUrl)
                    }
                    val payload = JSONObject().put("rel", item.rel).toString().toByteArray(Charsets.UTF_8)
                    conn.outputStream.use { it.write(payload) }
                    val code = conn.responseCode
                    val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                    if (code in 200..299) {
                        true to null
                    } else {
                        val msg = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty().ifBlank { "HTTP $code" }
                        false to msg
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false to (e.message ?: "删除失败")
                } finally {
                    conn?.disconnect()
                }
            }
            if (ok) {
                allVideos = allVideos.filterNot { it.rel == item.rel }
                videoByRel = allVideos.associateBy { it.rel }
                if (isOffline(item.rel)) deleteOffline(item.rel)
                refreshLibraryState()
            }
            onResult(ok, err)
        }
    }

    suspend fun requestAiSubtitle(
        rel: String,
        posSec: Double,
        windowSec: Double = 45.0
    ): Result<AiSubtitleResult> {
        val outcome = withContext(Dispatchers.IO) {
            var conn: HttpURLConnection? = null
            try {
                val fullUrl = "${serverUrl.trimEnd('/')}/api/ai_subtitle"
                conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connectTimeout = 10000
                    readTimeout = 180000
                    applyAuthHeaders(this, fullUrl)
                }
                val payload = JSONObject()
                    .put("rel", rel)
                    .put("pos_sec", posSec)
                    .put("window_sec", windowSec)
                    .put("lang", "auto")
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                conn.outputStream.use { it.write(payload) }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val json = runCatching { JSONObject(text) }.getOrNull()

                if (code in 200..299 && json != null && json.optBoolean("ok", false)) {
                    val mode = json.optString("mode", "chunk")
                    val complete = json.optBoolean("complete", mode == "full")
                    val windowStart = json.optDouble("window_start", posSec).let { if (it.isNaN()) posSec else it }
                    val windowEnd = json.optDouble("window_end", posSec + windowSec).let { if (it.isNaN()) posSec + windowSec else it }
                    val cuesArr = json.optJSONArray("cues") ?: JSONArray()
                    val cues = buildList {
                        for (i in 0 until cuesArr.length()) {
                            val c = cuesArr.optJSONObject(i) ?: continue
                            val startSec = c.optDouble("start", -1.0)
                            val endSec = c.optDouble("end", -1.0)
                            if (startSec.isNaN() || endSec.isNaN() || startSec < 0.0 || endSec < startSec) continue
                            val orig = c.optString("orig", "").trim()
                            val zh = c.optString("zh", "").trim()
                            val cueText = c.optString("text", "").trim().ifBlank {
                                listOf(zh, orig).filter { it.isNotEmpty() }.distinct().joinToString("\n")
                            }
                            if (cueText.isNotEmpty()) {
                                val startMs = (startSec * 1000.0).toLong().coerceAtLeast(0L)
                                val endMs = (endSec * 1000.0).toLong().coerceAtLeast(startMs + 250L)
                                add(
                                    LiveSubtitleCue(
                                        startMs = startMs,
                                        endMs = endMs,
                                        text = cueText,
                                        zh = zh,
                                        orig = orig
                                    )
                                )
                            }
                        }
                    }.sortedBy { it.startMs }

                    Result.success(
                        AiSubtitleResult(
                            mode = mode,
                            complete = complete,
                            windowStartSec = windowStart,
                            windowEndSec = windowEnd,
                            cues = cues
                        )
                    )
                } else {
                    val errMsg = json?.optString("error", "")?.takeIf { it.isNotBlank() }
                        ?: "AI 字幕识别失败 (HTTP $code)"
                    Result.failure(IllegalStateException(errMsg))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                conn?.disconnect()
            }
        }

        outcome.getOrNull()?.let { res ->
            if (res.complete) {
                withContext(Dispatchers.Main) {
                    allVideos = allVideos.map { if (it.rel == rel) it.copy(hasSub = true) else it }
                    videoByRel = allVideos.associateBy { it.rel }
                }
            }
        }
        return outcome
    }

    suspend fun createShareLink(
        videoId: String,
        ttlHours: Int = 72,
        rel: String? = null
    ): Result<ShareResult> = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val fullUrl = "${serverUrl.trimEnd('/')}/api/share"
            conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 8000
                readTimeout = 12000
                applyAuthHeaders(this, fullUrl)
            }
            val bodyJson = JSONObject()
                .put("id", videoId)
                .put("ttl_hours", ttlHours)
            if (!rel.isNullOrBlank()) {
                bodyJson.put("rel", rel)
            }
            val payload = bodyJson.toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(payload) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()

            if (code in 200..299 && json != null && json.optBoolean("ok", true)) {
                val shareUrl = json.optString("share_url", "").trim()
                if (shareUrl.isNotEmpty()) {
                    Result.success(
                        ShareResult(
                            token = json.optString("token", ""),
                            shareUrl = shareUrl,
                            expiresAt = json.optString("expires_at", ""),
                            title = json.optString("title", "")
                        )
                    )
                } else {
                    Result.failure(IllegalStateException("服务端未返回分享链接"))
                }
            } else {
                val errMsg = json?.optString("error", "")?.takeIf { it.isNotBlank() }
                    ?: "生成分享链接失败 (HTTP $code)"
                Result.failure(IllegalStateException(errMsg))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }
}

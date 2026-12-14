package com.nasstream.app

import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val appState = (application as NasStreamApp).appState
        if (appState.allVideos.isEmpty() && !appState.isLoading) {
            appState.fetchVideos()
        }

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = BiliPink,
                    background = DarkBg,
                    surface = CardBg
                )
            ) {
                NasStreamRoot(appState)
            }
        }
    }
}

@Composable
private fun NasStreamRoot(state: AppState) {
    // Bottom Nav Tabs: 0 = 首页, 1 = 竖刷, 2 = 历史, 3 = 我的
    var selectedTab by remember { mutableIntStateOf(0) }
    var watchingItem by remember { mutableStateOf<VideoItem?>(null) }
    var feedIndex by remember { mutableIntStateOf(0) }

    var selectedChannel by remember { mutableStateOf("hot") }
    var selectedActorOrAuthor by remember { mutableStateOf<String?>(null) }
    var searchText by remember { mutableStateOf("") }
    var isWaterfallLayout by remember { mutableStateOf(false) }
    var sortMode by remember { mutableStateOf(SortMode.NEWEST) }
    var shuffleSeed by remember { mutableIntStateOf(1) }

    BackHandler(enabled = watchingItem != null || selectedTab != 0) {
        when {
            watchingItem != null -> watchingItem = null
            selectedTab != 0 -> selectedTab = 0
        }
    }

    // Split static library channels from dynamic Likes / Favorites tabs to avoid re-scanning allVideos on every tap
    val baseChannels = remember(state.allVideos) {
        val all = state.allVideos
        val actorNames = HashSet<String>()
        all.forEach { v -> v.actorList.forEach { actorNames.add(it) } }
        val genreCounts = mutableMapOf<String, Int>()
        all.forEach { v ->
            v.genres.forEach { g ->
                if (g !in actorNames && !g.contains("中文") && !g.contains("中字")) {
                    genreCounts[g] = (genreCounts[g] ?: 0) + 1
                }
            }
        }
        val topGenres = genreCounts.entries
            .filter { it.value >= 12 }
            .sortedByDescending { it.value }
            .take(12)

        buildList {
            add(ChannelTab("hot", "热门", all.size))
            add(ChannelTab("latest", "最新", all.size))
            val subCnt = all.count { it.isChineseSub }
            if (subCnt > 0) add(ChannelTab("sub", "中字", subCnt))
            val libCounts = LinkedHashMap<String, Pair<String, Int>>()
            all.forEach { v ->
                val lbl = v.libraryName.ifBlank { v.source }
                val prev = libCounts[v.source]
                libCounts[v.source] = lbl to ((prev?.second ?: 0) + 1)
            }
            if (libCounts.size > 1) {
                libCounts.forEach { (srcId, pair) ->
                    add(ChannelTab("src:$srcId", pair.first, pair.second))
                }
            }
            topGenres.forEach { (g, cnt) ->
                add(ChannelTab("genre:$g", g, cnt))
            }
        }
    }

    val channels = remember(baseChannels, state.likes.size, state.favorites.size) {
        buildList(baseChannels.size + 2) {
            addAll(baseChannels)
            if (state.likes.isNotEmpty()) {
                add(ChannelTab("liked", "点赞", state.likes.size))
            }
            if (state.favorites.isNotEmpty()) {
                add(ChannelTab("fav", "收藏", state.favorites.size))
            }
        }
    }

    // Deterministic hot order per shuffleSeed
    val hotRank = remember(state.allVideos, shuffleSeed) {
        val rnd = java.util.Random(shuffleSeed.toLong() * 31337L + state.allVideos.size)
        val shuffled = state.allVideos.map { it.rel }.shuffled(rnd)
        shuffled.withIndex().associate { it.value to it.index }
    }

    val effChannel = selectedChannel
    val likedFilterKey = if (effChannel == "liked") state.likes else null
    val favFilterKey = if (effChannel == "fav") state.favorites else null

    val filtered = remember(
        state.allVideos, effChannel, selectedActorOrAuthor, searchText,
        sortMode, hotRank, likedFilterKey, favFilterKey
    ) {
        val q = searchText.trim().lowercase()
        val base = state.allVideos.filter { item ->
            if (!selectedActorOrAuthor.isNullOrBlank()) {
                val target = selectedActorOrAuthor!!
                val actorMatch = target in item.actorList
                val authorMatch = item.author == target
                if (!actorMatch && !authorMatch) return@filter false
            }
            val channelMatch = when {
                effChannel == "hot" || effChannel == "latest" -> true
                effChannel == "sub" -> item.isChineseSub
                effChannel == "liked" -> likedFilterKey?.contains(item.rel) == true
                effChannel == "fav" -> favFilterKey?.contains(item.rel) == true
                effChannel.startsWith("src:") -> item.source == effChannel.removePrefix("src:")
                effChannel.startsWith("genre:") -> item.genres.contains(effChannel.removePrefix("genre:"))
                else -> true
            }
            if (!channelMatch) return@filter false

            if (q.isNotEmpty() && !item.searchIndex.contains(q)) {
                return@filter false
            }
            true
        }

        when {
            effChannel == "latest" && sortMode == SortMode.NEWEST -> base.sortedByDescending { it.mtime }
            effChannel == "hot" && sortMode == SortMode.NEWEST && q.isEmpty() && selectedActorOrAuthor == null -> {
                base.sortedWith(
                    compareByDescending<VideoItem> { if (it.isLibraryItem || it.dur >= 60) 1 else 0 }
                        .thenBy { hotRank[it.rel] ?: 0 }
                )
            }
            sortMode == SortMode.RANDOM -> base.sortedBy { hotRank[it.rel] ?: 0 }
            sortMode == SortMode.LONGEST -> base.sortedByDescending { it.dur }
            sortMode == SortMode.LARGEST -> base.sortedByDescending { it.sizeMb }
            else -> base.sortedByDescending { it.mtime }
        }
    }

    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val hideBottomBar = watchingItem != null || (isLandscape && selectedTab == 1)

    Scaffold(
        containerColor = DarkBg,
        contentWindowInsets = if (watchingItem != null || selectedTab == 1) {
            WindowInsets(0, 0, 0, 0)
        } else {
            ScaffoldDefaults.contentWindowInsets
        },
        bottomBar = {
            if (!hideBottomBar) {
                NavigationBar(
                    containerColor = Color(0xFF13141D),
                    tonalElevation = 0.dp
                ) {
                    val navColors = NavigationBarItemDefaults.colors(
                        selectedIconColor = BiliPink,
                        selectedTextColor = BiliPink,
                        indicatorColor = BiliPink.copy(alpha = 0.15f),
                        unselectedIconColor = Color(0xFF8E92A4),
                        unselectedTextColor = Color(0xFF8E92A4)
                    )
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = { Icon(Icons.Default.Home, contentDescription = "首页") },
                        label = { Text("首页") },
                        colors = navColors
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = { Icon(Icons.Default.PlayCircle, contentDescription = "竖刷") },
                        label = { Text("竖刷") },
                        colors = navColors
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = {
                            BadgedBox(
                                badge = {
                                    if (state.pendingCleanupCount > 0) {
                                        Box(
                                            modifier = Modifier
                                                .size(7.dp)
                                                .background(CleanWarnAmber, CircleShape)
                                        )
                                    }
                                }
                            ) {
                                Icon(Icons.Default.History, contentDescription = "历史")
                            }
                        },
                        label = { Text("历史") },
                        colors = navColors
                    )
                    NavigationBarItem(
                        selected = selectedTab == 3,
                        onClick = { selectedTab = 3 },
                        icon = { Icon(Icons.Default.Person, contentDescription = "我的") },
                        label = { Text("我的") },
                        colors = navColors
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
        ) {
            val activeWatch = watchingItem
            if (activeWatch != null) {
                VideoWatchScreen(
                    state = state,
                    item = activeWatch,
                    onBack = { watchingItem = null },
                    onSelectRelated = { nextItem -> watchingItem = nextItem },
                    onJumpToGenre = { genre ->
                        val tabId = if (genre.contains("中文") || genre.contains("中字")) "sub" else "genre:$genre"
                        selectedChannel = tabId
                        selectedActorOrAuthor = null
                        watchingItem = null
                        selectedTab = 0
                    },
                    onJumpToActorOrAuthor = { person ->
                        selectedActorOrAuthor = person
                        selectedChannel = "latest"
                        watchingItem = null
                        selectedTab = 0
                    },
                    onDeleted = { watchingItem = null }
                )
            } else {
                when (selectedTab) {
                    0 -> BiliHomeScreen(
                        state = state,
                        selectedChannel = selectedChannel,
                        onChannelChange = { ch -> selectedChannel = ch },
                        selectedActorOrAuthor = selectedActorOrAuthor,
                        onClearActorOrAuthor = { selectedActorOrAuthor = null },
                        onSelectActorOrAuthor = { person -> selectedActorOrAuthor = person },
                        searchText = searchText,
                        onSearchChange = { searchText = it },
                        isWaterfallLayout = isWaterfallLayout,
                        onToggleLayout = { isWaterfallLayout = !isWaterfallLayout },
                        sortMode = sortMode,
                        onSortChange = { mode ->
                            if (mode == SortMode.RANDOM) shuffleSeed++
                            sortMode = mode
                        },
                        onRefreshOrShuffle = {
                            if (selectedChannel == "hot") {
                                shuffleSeed++
                            } else {
                                state.fetchVideos()
                            }
                        },
                        onOpenHistory = { selectedTab = 2 },
                        filtered = filtered,
                        channels = channels,
                        onSelectVideo = { item -> watchingItem = item }
                    )
                    1 -> FeedScreen(
                        state = state,
                        items = filtered.ifEmpty { state.allVideos },
                        initialIndex = feedIndex,
                        onIndexChanged = { idx -> feedIndex = idx }
                    )
                    2 -> WatchHistoryScreen(
                        state = state,
                        onBack = null,
                        onPlayVideo = { item -> watchingItem = item }
                    )
                    3 -> OfflineSettingsScreen(
                        state = state,
                        onPlayOffline = { item -> watchingItem = item }
                    )
                }
            }
        }
    }

    AppUpdateDialog(state = state)
}

package com.nasstream.app

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class VideoItem(
    val rel: String,
    val source: String,
    val author: String,
    val title: String,
    val plot: String,
    val actors: String,
    val num: String,
    val sizeMb: Double,
    val mtime: Double,
    val date: String,
    val w: Int,
    val h: Int,
    val dur: Int,
    val v: String,
    val hasSub: Boolean = false,
    val genres: List<String> = emptyList(),
    val id: String = rel,
    val kind: String = "short",
    val libraryName: String = "",
    val readonly: Boolean = false,
    val actorList: List<String> = actors.split(',', '，', '/').map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
    val searchIndex: String = "$title $num $actors $author ${genres.joinToString(" ")} $plot".lowercase()
) {
    val isLibraryItem: Boolean
        get() = kind.equals("library", ignoreCase = true)

    val aspectRatio: Float
        get() {
            val fw = if (w > 0) w.toFloat() else 720f
            val fh = if (h > 0) h.toFloat() else 1280f
            return (fw / fh).coerceIn(0.55f, 1.85f)
        }

    val formattedDuration: String
        get() {
            val s = dur.coerceAtLeast(0)
            val hPart = s / 3600
            val mPart = (s % 3600) / 60
            val sPart = s % 60
            return if (hPart > 0) {
                "%d:%02d:%02d".format(hPart, mPart, sPart)
            } else {
                "%02d:%02d".format(mPart, sPart)
            }
        }

    val formattedSize: String
        get() = if (sizeMb >= 1024.0) "%.1fG".format(sizeMb / 1024.0) else "%.0fM".format(sizeMb)

    val displayTitle: String
        get() = title.ifBlank { rel.substringAfterLast('/').substringBeforeLast('.') }

    val displaySubtitle: String
        get() {
            val firstActor = actorList.firstOrNull()
            return when {
                !firstActor.isNullOrBlank() -> firstActor
                author.isNotBlank() && author != "unknown" -> author
                libraryName.isNotBlank() -> libraryName
                isLibraryItem -> "精选影视"
                else -> "短视频"
            }
        }

    val isChineseSub: Boolean
        get() = hasSub || genres.any { it.contains("中文") || it.contains("中字") }

    val supportsAiSubtitle: Boolean
        get() = isLibraryItem || dur >= 300
}

data class SubtitleTrack(
    val lang: String,
    val label: String,
    val format: String,
    val url: String
)

data class LiveSubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val zh: String = "",
    val orig: String = ""
)

data class AiSubtitleResult(
    val mode: String,
    val complete: Boolean,
    val windowStartSec: Double,
    val windowEndSec: Double,
    val cues: List<LiveSubtitleCue>
)

fun mergeCoveredIntervals(
    intervals: List<Pair<Double, Double>>,
    newStart: Double,
    newEnd: Double
): List<Pair<Double, Double>> {
    val s = newStart.coerceAtLeast(0.0)
    val e = newEnd.coerceAtLeast(s)
    val all = buildList {
        intervals.forEach { if (it.second > it.first) add(it) }
        if (e > s) add(s to e)
    }.sortedBy { it.first }
    if (all.isEmpty()) return emptyList()
    val merged = ArrayList<Pair<Double, Double>>(all.size)
    var cur = all[0]
    for (i in 1 until all.size) {
        val next = all[i]
        cur = if (next.first <= cur.second + 0.5) {
            cur.first to maxOf(cur.second, next.second)
        } else {
            merged.add(cur)
            next
        }
    }
    merged.add(cur)
    return merged
}

fun findUncoveredSecInRange(
    intervals: List<Pair<Double, Double>>,
    rangeStart: Double,
    rangeEnd: Double
): Double? {
    var cursor = rangeStart.coerceAtLeast(0.0)
    val targetEnd = rangeEnd.coerceAtLeast(cursor)
    for ((s, e) in intervals) {
        if (e <= cursor) continue
        if (s > cursor + 0.25) return cursor
        cursor = maxOf(cursor, e)
        if (cursor >= targetEnd - 0.25) return null
    }
    return if (cursor < targetEnd - 0.25) cursor else null
}

fun isPointCovered(intervals: List<Pair<Double, Double>>, posSec: Double): Boolean =
    intervals.any { posSec >= it.first - 0.25 && posSec <= it.second + 0.25 }

fun mergeLiveSubtitleCues(
    existing: List<LiveSubtitleCue>,
    incoming: List<LiveSubtitleCue>
): List<LiveSubtitleCue> {
    if (incoming.isEmpty()) return existing
    if (existing.isEmpty()) return incoming.sortedBy { it.startMs }
    val combined = ArrayList<LiveSubtitleCue>(existing.size + incoming.size)
    combined.addAll(existing)
    for (inc in incoming) {
        val dupIdx = combined.indexOfFirst { cur ->
            (kotlin.math.abs(cur.startMs - inc.startMs) <= 280L &&
                kotlin.math.abs(cur.endMs - inc.endMs) <= 450L) ||
                (cur.text == inc.text && minOf(cur.endMs, inc.endMs) > maxOf(cur.startMs, inc.startMs))
        }
        if (dupIdx >= 0) {
            combined[dupIdx] = inc
        } else {
            combined.add(inc)
        }
    }
    combined.sortWith(compareBy<LiveSubtitleCue> { it.startMs }.thenBy { it.endMs })
    return combined
}

fun findActiveLiveCue(cues: List<LiveSubtitleCue>, posMs: Long): LiveSubtitleCue? {
    if (cues.isEmpty()) return null
    var lo = 0
    var hi = cues.lastIndex
    var idx = -1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (cues[mid].startMs <= posMs) {
            idx = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    if (idx < 0) return null
    var match: LiveSubtitleCue? = null
    // Check backward slightly for overlapping cues
    var i = idx
    while (i >= 0 && posMs - cues[i].startMs <= 30_000L) {
        if (posMs in cues[i].startMs..cues[i].endMs) {
            match = cues[i]
            break
        }
        i--
    }
    return match
}

data class ShareResult(
    val token: String,
    val shareUrl: String,
    val expiresAt: String,
    val title: String
)

data class WatchHistoryItem(
    val rel: String,
    val id: String = rel,
    val source: String = "clips",
    val title: String = "",
    val num: String = "",
    val author: String = "",
    val actors: String = "",
    val dur: Int = 0,
    val sizeMb: Double = 0.0,
    val thumbKey: String = "",
    val firstWatchedAt: Double = 0.0,
    val lastWatchedAt: Double = 0.0,
    val watchCount: Int = 1,
    val lastPosSec: Double = 0.0,
    val status: String = "active",
    val deletedAt: Double? = null,
    val isLiked: Boolean = false,
    val isFavorited: Boolean = false,
    val expiresAt: Double? = null,
    val daysLeft: Double? = null
) {
    val displayTitle: String
        get() = title.ifBlank { rel.substringAfterLast('/').substringBeforeLast('.') }

    val displaySubtitle: String
        get() {
            val firstActor = actors.split(',', '，', '/').firstOrNull { it.isNotBlank() }?.trim()
            return when {
                !firstActor.isNullOrBlank() -> firstActor
                author.isNotBlank() && author != "unknown" -> author
                source.isNotBlank() -> source
                else -> "媒体库"
            }
        }

    val formattedDuration: String
        get() {
            val s = dur.coerceAtLeast(0)
            val hPart = s / 3600
            val mPart = (s % 3600) / 60
            val sPart = s % 60
            return if (hPart > 0) {
                "%d:%02d:%02d".format(hPart, mPart, sPart)
            } else {
                "%02d:%02d".format(mPart, sPart)
            }
        }

    val formattedSize: String
        get() = if (sizeMb >= 1024.0) "%.1fG".format(sizeMb / 1024.0) else "%.0fM".format(sizeMb)

    val isDeleted: Boolean
        get() = status == "deleted_auto" || status == "deleted_manual"

    val isProtected: Boolean
        get() = isLiked || isFavorited

    val isPendingCleanup: Boolean
        get() = !isDeleted && !isProtected

    val formattedLastWatched: String
        get() = formatEpochDateTime(lastWatchedAt)

    val formattedDeletedDate: String
        get() = deletedAt?.let { formatEpochDate(it) } ?: ""

    fun toFallbackVideoItem(): VideoItem = VideoItem(
        rel = rel,
        source = source,
        author = author.ifBlank { "unknown" },
        title = title,
        plot = "",
        actors = actors,
        num = num,
        sizeMb = sizeMb,
        mtime = lastWatchedAt,
        date = formatEpochDate(lastWatchedAt),
        w = 1280,
        h = 720,
        dur = dur,
        v = "",
        hasSub = false,
        genres = emptyList(),
        id = id.ifBlank { rel }
    )
}

data class CleanupCandidate(
    val rel: String,
    val title: String,
    val source: String = "",
    val sizeMb: Double = 0.0,
    val lastWatchedAt: Double = 0.0
)

data class CleanupRunResult(
    val dryRun: Boolean,
    val candidates: List<CleanupCandidate>,
    val deleted: List<CleanupCandidate>,
    val freedMb: Double
)

fun formatEpochDate(epochSec: Double): String {
    if (epochSec <= 0.0) return ""
    return runCatching {
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date((epochSec * 1000.0).toLong()))
    }.getOrDefault("")
}

fun formatEpochDateTime(epochSec: Double): String {
    if (epochSec <= 0.0) return ""
    return runCatching {
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date((epochSec * 1000.0).toLong()))
    }.getOrDefault("")
}

fun formatSecClock(sec: Double): String {
    val totalSec = sec.toInt().coerceAtLeast(0)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

enum class SourceFilter(val label: String, val code: String?) {
    ALL("全部来源", null),
    LIBRARY("影视库", "library"),
    SHORT("短视频", "short")
}

enum class DateFilter(val label: String) {
    ALL("全部日期"),
    TODAY("今天"),
    SEVEN_DAYS("近 7 天"),
    THIRTY_DAYS("近 30 天"),
    OLDER("30 天前");

    fun matches(mtimeSec: Double): Boolean {
        val nowSec = System.currentTimeMillis() / 1000.0
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val todayStartSec = cal.timeInMillis / 1000.0
        return when (this) {
            ALL -> true
            TODAY -> mtimeSec >= todayStartSec
            SEVEN_DAYS -> mtimeSec >= nowSec - 7 * 86400.0
            THIRTY_DAYS -> mtimeSec >= nowSec - 30 * 86400.0
            OLDER -> mtimeSec < nowSec - 30 * 86400.0
        }
    }
}

enum class SortMode(val label: String) {
    NEWEST("最新入库"),
    RANDOM("随机热门"),
    LONGEST("时长最长"),
    LARGEST("画质体积")
}

enum class ServerMode(val code: String, val label: String) {
    AUTO("AUTO", "自动切换"),
    LAN("LAN", "仅内网"),
    REMOTE("REMOTE", "仅远程");

    companion object {
        fun fromCode(code: String?): ServerMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: AUTO
    }
}

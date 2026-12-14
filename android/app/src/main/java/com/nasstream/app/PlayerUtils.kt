package com.nasstream.app

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

@OptIn(UnstableApi::class)
private class AuthHttpDataSourceFactory(
    private val state: AppState
) : HttpDataSource.Factory {
    private val base = DefaultHttpDataSource.Factory()
        .setConnectTimeoutMs(15000)
        .setReadTimeoutMs(30000)
        .setAllowCrossProtocolRedirects(true)

    override fun createDataSource(): HttpDataSource {
        val ds = base.createDataSource()
        val token = state.remoteToken
        if (token.isNotBlank()) {
            ds.setRequestProperty("X-Media-Token", token)
        }
        return ds
    }

    override fun setDefaultRequestProperties(
        defaultRequestProperties: MutableMap<String, String>
    ): HttpDataSource.Factory {
        base.setDefaultRequestProperties(defaultRequestProperties)
        return this
    }
}

@OptIn(UnstableApi::class)
fun createNasStreamExoPlayer(context: Context, state: AppState): ExoPlayer {
    val httpFactory = AuthHttpDataSourceFactory(state)
    val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
    val renderersFactory = DefaultRenderersFactory(context)
        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        .setEnableDecoderFallback(true)
    val loadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            15_000,
            45_000,
            1_000,
            2_000
        )
        .build()
    val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()
    return ExoPlayer.Builder(context, renderersFactory)
        .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
        .setLoadControl(loadControl)
        .setAudioAttributes(audioAttributes, true)
        .build()
        .apply {
            repeatMode = Player.REPEAT_MODE_ONE
            playWhenReady = true
        }
}

fun buildNasStreamMediaItem(
    state: AppState,
    uri: Uri,
    tracks: List<SubtitleTrack>,
    activeIdx: Int
): MediaItem {
    val configs = tracks.mapIndexed { idx, track ->
        val mimeType = when (track.format.lowercase()) {
            "vtt" -> MimeTypes.TEXT_VTT
            "ass", "ssa" -> MimeTypes.TEXT_SSA
            else -> MimeTypes.APPLICATION_SUBRIP
        }
        MediaItem.SubtitleConfiguration.Builder(Uri.parse(state.subtitleFullUrl(track.url)))
            .setMimeType(mimeType)
            .setLanguage(track.lang)
            .setLabel(track.label)
            .setSelectionFlags(if (idx == activeIdx) C.SELECTION_FLAG_DEFAULT else 0)
            .build()
    }
    return MediaItem.Builder()
        .setUri(uri)
        .setSubtitleConfigurations(configs)
        .build()
}

fun formatDurationMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

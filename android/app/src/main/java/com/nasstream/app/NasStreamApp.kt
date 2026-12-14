package com.nasstream.app

import android.app.Application
import android.graphics.Bitmap
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class NasStreamApp : Application(), ImageLoaderFactory {
    val appState: AppState by lazy { AppState(applicationContext) }

    override fun newImageLoader(): ImageLoader {
        val okHttp = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val req = chain.request()
                val headers = appState.authHeadersForUrl(req.url.toString())
                if (headers.isEmpty()) {
                    chain.proceed(req)
                } else {
                    val builder = req.newBuilder()
                    headers.forEach { (k, v) -> builder.header(k, v) }
                    chain.proceed(builder.build())
                }
            }
            .build()

        return ImageLoader.Builder(this)
            .okHttpClient(okHttp)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "coil_image_cache"))
                    .maxSizeBytes(250L * 1024L * 1024L)
                    .build()
            }
            .respectCacheHeaders(false)
            .bitmapConfig(Bitmap.Config.RGB_565)
            .crossfade(150)
            .build()
    }
}

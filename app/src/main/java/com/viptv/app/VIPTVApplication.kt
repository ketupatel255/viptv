package com.viptv.app

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.viptv.app.data.local.VIPTVDatabase
import com.viptv.app.data.repository.ChannelRepository
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class VIPTVApplication : Application(), ImageLoaderFactory {

    lateinit var database: VIPTVDatabase
        private set

    lateinit var channelRepository: ChannelRepository
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        database = VIPTVDatabase.getDatabase(this)
        channelRepository = ChannelRepository(this, database.channelDao())
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(50L * 1024 * 1024) // 50MB disk cache for channel logos
                    .build()
            }
            .okHttpClient {
                OkHttpClient.Builder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .build()
            }
            .crossfade(true)
            .build()
    }

    companion object {
        lateinit var instance: VIPTVApplication
            private set
    }
}

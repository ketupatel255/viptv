package com.viptv.app

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.viptv.app.data.local.VIPTVDatabase
import com.viptv.app.data.repository.ChannelRepository
import com.viptv.app.ui.MainActivity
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

        // Enable vector drawable support on older Android TV versions (Android 7/8/9/10)
        AppCompatDelegate.setCompatVectorFromResourcesEnabled(true)

        // Global crash shield to eliminate "VIPTV keeps stopping" dialogs
        setupCrashHandler()

        try {
            database = VIPTVDatabase.getDatabase(this)
            channelRepository = ChannelRepository(this, database.channelDao(), database.epgDao(), database.providerDao())
        } catch (e: Exception) {
            Log.e(TAG, "Fatal database initialization caught", e)
        }
    }

    private fun setupCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "CRASH SHIELD: Caught uncaught exception on thread ${thread.name}", throwable)
            try {
                // Relaunch MainActivity safely to recover from unexpected state
                val intent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
                startActivity(intent)
                android.os.Process.killProcess(android.os.Process.myPid())
            } catch (e: Exception) {
                Log.e(TAG, "Error in crash recovery handler", e)
                defaultHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.30)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(100L * 1024 * 1024) // 100MB persistent disk cache for channel logos
                    .build()
            }
            .respectCacheHeaders(false) // Cache images regardless of upstream Cache-Control headers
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
        private const val TAG = "VIPTVApplication"
        lateinit var instance: VIPTVApplication
            private set
    }
}

package com.viptv.app.data.repository

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import coil.Coil
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.viptv.app.data.local.ChannelDao
import com.viptv.app.data.local.EPGDao
import com.viptv.app.data.model.Channel
import com.viptv.app.data.model.EPGProgram
import com.viptv.app.data.parser.M3UParser
import com.viptv.app.data.parser.XMLTVParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

class ChannelRepository(
    private val context: Context,
    private val channelDao: ChannelDao,
    private val epgDao: EPGDao
) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("viptv_preferences", Context.MODE_PRIVATE)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    companion object {
        private const val TAG = "ChannelRepository"
        const val DEFAULT_M3U_URL = "https://raw.githubusercontent.com/ketupatel255/viptv/main/m3u/tv.m3u"
        private const val CACHE_FILE_NAME = "cached_tv.m3u"
        private const val KEY_LAST_CHANNEL_NUMBER = "key_last_channel_number"
        private const val KEY_PREV_CHANNEL_NUMBER = "key_prev_channel_number"
        private const val KEY_AUTO_BOOT = "key_auto_boot"
        private const val KEY_ASPECT_RATIO = "key_aspect_ratio"
        private const val KEY_EPG_URL = "key_epg_url"
    }

    val allChannels: Flow<List<Channel>> = channelDao.getAllChannels()
    val distinctGroups: Flow<List<String>> = channelDao.getDistinctGroups()
    val favoriteChannels: Flow<List<Channel>> = channelDao.getFavoriteChannels()

    fun getChannelsByGroup(group: String): Flow<List<Channel>> {
        return channelDao.getChannelsByGroup(group)
    }

    suspend fun getChannelByNumber(number: Int): Channel? {
        return channelDao.getChannelByNumber(number)
    }

    suspend fun getChannelById(id: Int): Channel? {
        return channelDao.getChannelById(id)
    }

    suspend fun toggleFavorite(channel: Channel) {
        channelDao.updateFavorite(channel.id, !channel.isFavorite)
    }

    suspend fun getCurrentProgram(channel: Channel, currentTime: Long = System.currentTimeMillis()): EPGProgram? {
        return epgDao.getCurrentProgram(channel.channelNumber, channel.tvgId, currentTime)
    }

    suspend fun getNextProgram(channel: Channel, currentTime: Long = System.currentTimeMillis()): EPGProgram? {
        return epgDao.getNextProgram(channel.channelNumber, channel.tvgId, currentTime)
    }

    fun getCurrentProgramFlow(channel: Channel, currentTime: Long = System.currentTimeMillis()): Flow<EPGProgram?> {
        return epgDao.getCurrentProgramFlow(channel.channelNumber, channel.tvgId, currentTime)
    }

    fun getNextProgramFlow(channel: Channel, currentTime: Long = System.currentTimeMillis()): Flow<EPGProgram?> {
        return epgDao.getNextProgramFlow(channel.channelNumber, channel.tvgId, currentTime)
    }

    suspend fun initializeChannels() = withContext(Dispatchers.IO) {
        val count = channelDao.getChannelCount()
        var discoveredEpgUrl: String? = prefs.getString(KEY_EPG_URL, null)

        if (count == 0) {
            // 1. Try reading from persistent cached M3U file in app storage (0ms instant startup)
            val cacheFile = File(context.filesDir, CACHE_FILE_NAME)
            if (cacheFile.exists() && cacheFile.length() > 0) {
                try {
                    val result = M3UParser.parsePlaylist(cacheFile.inputStream())
                    if (result.channels.isNotEmpty()) {
                        channelDao.insertChannels(result.channels)
                        Log.d(TAG, "Loaded ${result.channels.size} channels from persistent cached_tv.m3u")
                    }
                    if (!result.epgUrl.isNullOrEmpty()) {
                        discoveredEpgUrl = result.epgUrl
                        prefs.edit().putString(KEY_EPG_URL, discoveredEpgUrl).apply()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error loading cached_tv.m3u", e)
                }
            }

            // 2. Fallback to bundled asset if cache file not found
            if (channelDao.getChannelCount() == 0) {
                Log.d(TAG, "DB and cache are empty. Loading bundled assets/tv.m3u...")
                loadFromAssets()
                discoveredEpgUrl = prefs.getString(KEY_EPG_URL, discoveredEpgUrl)
            }
        }

        // 3. Immediately pre-cache logos of existing channels from disk
        val existing = channelDao.getAllChannelsSync()
        if (existing.isNotEmpty()) {
            precacheChannelLogos(existing)
        }

        // 4. If EPG programs count is low and we have an EPG URL, sync EPG immediately
        if (!discoveredEpgUrl.isNullOrEmpty()) {
            val progCount = epgDao.getProgramCount()
            if (progCount == 0) {
                Log.d(TAG, "EPG is empty. Starting initial EPG sync from: $discoveredEpgUrl")
                syncEPG(discoveredEpgUrl)
            }
        }

        // 5. Then sync latest updates from GitHub in background
        syncFromRemote(DEFAULT_M3U_URL)
    }

    suspend fun loadFromAssets() = withContext(Dispatchers.IO) {
        try {
            val assetStream: InputStream = context.assets.open("tv.m3u")
            val result = M3UParser.parsePlaylist(assetStream)
            if (result.channels.isNotEmpty()) {
                channelDao.insertChannels(result.channels)
                Log.d(TAG, "Loaded ${result.channels.size} channels from bundled assets.")
                if (!result.epgUrl.isNullOrEmpty()) {
                    prefs.edit().putString(KEY_EPG_URL, result.epgUrl).apply()
                }
                // Also write to persistent cache file
                try {
                    val cacheFile = File(context.filesDir, CACHE_FILE_NAME)
                    context.assets.open("tv.m3u").use { input ->
                        cacheFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Could not mirror assets to cache file: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading bundled assets/tv.m3u", e)
        }
    }

    suspend fun syncFromRemote(url: String = DEFAULT_M3U_URL) = withContext(Dispatchers.IO) {
        try {
            Log.d(TAG, "Syncing playlist from: $url")
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "VIPTV-AndroidTV/1.0")
                .header("Cache-Control", "no-cache")
                .build()

            val response = httpClient.newCall(request).execute()
            if (response.isSuccessful) {
                val content = response.body?.string()
                if (!content.isNullOrEmpty()) {
                    val result = M3UParser.parsePlaylist(content.byteInputStream())
                    val remoteChannels = result.channels
                    if (remoteChannels.isNotEmpty()) {
                        // 1. Preserve existing favorites
                        val existingChannels = channelDao.getAllChannelsSync()
                        val favoriteStreamUrls = existingChannels.filter { it.isFavorite }.map { it.streamUrl }.toSet()

                        val updatedChannels = remoteChannels.map { ch ->
                            if (favoriteStreamUrls.contains(ch.streamUrl)) {
                                ch.copy(isFavorite = true)
                            } else {
                                ch
                            }
                        }

                        // 2. Replace DB channels atomically
                        channelDao.replaceAll(updatedChannels)
                        Log.d(TAG, "Successfully synced ${updatedChannels.size} channels from GitHub.")

                        // 3. Persist M3U string into local cache file for instant offline startup
                        try {
                            val cacheFile = File(context.filesDir, CACHE_FILE_NAME)
                            cacheFile.writeText(content, Charsets.UTF_8)
                            Log.d(TAG, "Saved ${cacheFile.length()} bytes into local $CACHE_FILE_NAME")
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed writing cache file: ${e.message}")
                        }

                        // 4. Pre-cache logos into Coil persistent disk cache
                        precacheChannelLogos(updatedChannels)

                        // 5. Update and sync EPG if URL provided
                        val epgUrl = result.epgUrl ?: prefs.getString(KEY_EPG_URL, null)
                        if (!epgUrl.isNullOrEmpty()) {
                            prefs.edit().putString(KEY_EPG_URL, epgUrl).apply()
                            syncEPG(epgUrl)
                        }
                    }
                }
            } else {
                Log.w(TAG, "Remote sync response failed with code: ${response.code}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to sync remote M3U playlist", e)
        }
    }

    suspend fun syncEPG(epgUrl: String) = withContext(Dispatchers.IO) {
        try {
            Log.d(TAG, "Starting EPG download & sync from: $epgUrl")
            val request = Request.Builder()
                .url(epgUrl)
                .header("User-Agent", "Mozilla/5.0 VIPTV-EPG/1.0")
                .header("Accept-Encoding", "gzip")
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Log.w(TAG, "EPG download HTTP error: ${response.code}")
                return@withContext
            }

            val body = response.body
            if (body == null) {
                Log.w(TAG, "EPG response body is null")
                return@withContext
            }

            val channels = channelDao.getAllChannelsSync()
            if (channels.isEmpty()) {
                Log.w(TAG, "No channels available in DB for EPG matching.")
                return@withContext
            }

            // Stream parse and insert into Room
            body.byteStream().use { inputStream ->
                val count = XMLTVParser.parseStream(inputStream, channels) { batch ->
                    epgDao.insertPrograms(batch)
                }
                Log.d(TAG, "Successfully synced $count EPG programs into DB.")
            }

            // Purge expired programs older than 6 hours
            val cutoff = System.currentTimeMillis() - (6L * 3600L * 1000L)
            epgDao.deleteOldPrograms(cutoff)

        } catch (e: Exception) {
            Log.e(TAG, "Error syncing EPG: ${e.message}", e)
        }
    }

    // Pre-cache all channel logos into Coil persistent disk cache
    private fun precacheChannelLogos(channels: List<Channel>) {
        try {
            val imageLoader = Coil.imageLoader(context)
            for (channel in channels) {
                if (channel.logoUrl.isNotEmpty() && channel.logoUrl.startsWith("http")) {
                    val req = ImageRequest.Builder(context)
                        .data(channel.logoUrl)
                        .memoryCachePolicy(CachePolicy.ENABLED)
                        .diskCachePolicy(CachePolicy.ENABLED)
                        .build()
                    imageLoader.enqueue(req)
                }
            }
            Log.d(TAG, "Enqueued pre-caching for ${channels.size} channel logos")
        } catch (e: Exception) {
            Log.w(TAG, "Logo pre-caching encountered non-critical error: ${e.message}")
        }
    }

    fun saveCurrentChannelNumber(number: Int) {
        val current = getLastChannelNumber()
        if (current != number && current > 0) {
            prefs.edit().putInt(KEY_PREV_CHANNEL_NUMBER, current).apply()
        }
        prefs.edit().putInt(KEY_LAST_CHANNEL_NUMBER, number).apply()
    }

    fun getLastChannelNumber(): Int {
        return prefs.getInt(KEY_LAST_CHANNEL_NUMBER, 101)
    }

    fun getPreviousChannelNumber(): Int {
        return prefs.getInt(KEY_PREV_CHANNEL_NUMBER, 101)
    }

    fun isAutoBootEnabled(): Boolean {
        return prefs.getBoolean(KEY_AUTO_BOOT, true)
    }

    fun setAutoBootEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_BOOT, enabled).apply()
    }

    fun getAspectRatioMode(): Int {
        return prefs.getInt(KEY_ASPECT_RATIO, 0) // 0 = Fit/Auto, 1 = 16:9, 2 = 4:3, 3 = Fill/Zoom
    }

    fun setAspectRatioMode(mode: Int) {
        prefs.edit().putInt(KEY_ASPECT_RATIO, mode).apply()
    }
}

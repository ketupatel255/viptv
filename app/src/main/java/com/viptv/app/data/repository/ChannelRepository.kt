package com.viptv.app.data.repository

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.viptv.app.data.local.ChannelDao
import com.viptv.app.data.model.Channel
import com.viptv.app.data.parser.M3UParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InputStream
import java.util.concurrent.TimeUnit

class ChannelRepository(
    private val context: Context,
    private val channelDao: ChannelDao
) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("viptv_preferences", Context.MODE_PRIVATE)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    companion object {
        private const val TAG = "ChannelRepository"
        const val DEFAULT_M3U_URL = "https://raw.githubusercontent.com/ketupatel255/viptv/main/m3u/tv.m3u"
        private const val KEY_LAST_CHANNEL_NUMBER = "key_last_channel_number"
        private const val KEY_PREV_CHANNEL_NUMBER = "key_prev_channel_number"
        private const val KEY_AUTO_BOOT = "key_auto_boot"
        private const val KEY_ASPECT_RATIO = "key_aspect_ratio"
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

    suspend fun initializeChannels() = withContext(Dispatchers.IO) {
        val count = channelDao.getChannelCount()
        if (count == 0) {
            Log.d(TAG, "DB is empty. Loading bundled assets/tv.m3u...")
            loadFromAssets()
        }
        // Then attempt background sync with GitHub repository
        syncFromRemote(DEFAULT_M3U_URL)
    }

    suspend fun loadFromAssets() = withContext(Dispatchers.IO) {
        try {
            val assetStream: InputStream = context.assets.open("tv.m3u")
            val channels = M3UParser.parse(assetStream)
            if (channels.isNotEmpty()) {
                channelDao.insertChannels(channels)
                Log.d(TAG, "Loaded ${channels.size} channels from bundled assets.")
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
                .build()

            val response = httpClient.newCall(request).execute()
            if (response.isSuccessful) {
                response.body?.byteStream()?.let { inputStream ->
                    val remoteChannels = M3UParser.parse(inputStream)
                    if (remoteChannels.isNotEmpty()) {
                        // Preserve favorites
                        val existingChannels = channelDao.getAllChannelsSync()
                        val favoriteStreamUrls = existingChannels.filter { it.isFavorite }.map { it.streamUrl }.toSet()

                        val updatedChannels = remoteChannels.map { ch ->
                            if (favoriteStreamUrls.contains(ch.streamUrl)) {
                                ch.copy(isFavorite = true)
                            } else {
                                ch
                            }
                        }

                        channelDao.deleteAll()
                        channelDao.insertChannels(updatedChannels)
                        Log.d(TAG, "Successfully synced ${updatedChannels.size} channels from GitHub.")
                    }
                }
            } else {
                Log.w(TAG, "Remote sync response failed with code: ${response.code}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to sync remote M3U playlist", e)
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

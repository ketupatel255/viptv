package com.viptv.app.data.repository

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import coil.Coil
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.viptv.app.data.local.ChannelDao
import com.viptv.app.data.local.EPGDao
import com.viptv.app.data.local.ProviderDao
import com.viptv.app.data.model.Channel
import com.viptv.app.data.model.EPGProgram
import com.viptv.app.data.model.Provider
import com.viptv.app.data.parser.M3UParser
import com.viptv.app.data.parser.XMLTVParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private object IPv4FirstDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        return try {
            val addresses = Dns.SYSTEM.lookup(hostname)
            addresses.sortedWith { a, b ->
                when {
                    a is Inet4Address && b !is Inet4Address -> -1
                    a !is Inet4Address && b is Inet4Address -> 1
                    else -> 0
                }
            }
        } catch (e: Exception) {
            Dns.SYSTEM.lookup(hostname)
        }
    }
}

class ChannelRepository(
    private val context: Context,
    private val channelDao: ChannelDao,
    private val epgDao: EPGDao,
    private val providerDao: ProviderDao
) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("viptv_preferences", Context.MODE_PRIVATE)

    private val httpClient = OkHttpClient.Builder()
        .dns(IPv4FirstDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .protocols(listOf(Protocol.HTTP_1_1))
        .build()

    companion object {
        private const val TAG = "ChannelRepository"
        const val DEFAULT_M3U_URL = "https://raw.githubusercontent.com/ketupatel255/viptv/main/m3u/tv.m3u"
        const val DEFAULT_EPG_URL = "https://whythishome.github.io/epg/guides/dishtv.in_en.xml.gz"
        private const val CACHE_FILE_NAME = "cached_tv.m3u"
        private const val KEY_LAST_CHANNEL_NUMBER = "key_last_channel_number"
        private const val KEY_PREV_CHANNEL_NUMBER = "key_prev_channel_number"
        private const val KEY_AUTO_BOOT = "key_auto_boot"
        private const val KEY_ASPECT_RATIO = "key_aspect_ratio"
        private const val KEY_VIDEO_QUALITY = "key_video_quality"
        private const val KEY_BUFFER_MODE = "key_buffer_mode"
        private const val KEY_CHANNEL_SORT = "key_channel_sort"
        private const val KEY_HIDDEN_CATEGORIES = "key_hidden_categories"
        private const val KEY_ACTIVE_CATEGORY = "key_active_category"
        private const val KEY_EPG_URL = "key_epg_url"

        const val SORT_PROVIDER = 0
        const val SORT_NAME_ASC = 1
        const val SORT_NAME_DESC = 2
        const val SORT_NUMBER_ASC = 3
        const val SORT_FAVORITES_FIRST = 4
    }

    private val _epgUpdatedFlow = MutableSharedFlow<Long>(replay = 0, extraBufferCapacity = 2)
    val epgUpdatedFlow: SharedFlow<Long> = _epgUpdatedFlow.asSharedFlow()

    private val lastEpgSyncByUrl = ConcurrentHashMap<String, Long>()

    val allChannels: Flow<List<Channel>> = channelDao.getAllChannels()
    val distinctGroups: Flow<List<String>> = channelDao.getDistinctGroups()
    val favoriteChannels: Flow<List<Channel>> = channelDao.getFavoriteChannels()
    val allProviders: Flow<List<Provider>> = providerDao.getAllProvidersFlow()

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

    // --- Provider Management (OTT Navigator Style) ---

    suspend fun getAllProviders(): List<Provider> = withContext(Dispatchers.IO) {
        ensureMainProviderExists()
        providerDao.getAllProvidersSync()
    }

    suspend fun ensureMainProviderExists(): Provider = withContext(Dispatchers.IO) {
        var main = providerDao.getMainProvider()
        if (main == null) {
            val count = channelDao.getChannelCountForProvider(1)
            val newMain = Provider(
                id = 1,
                name = "VIPTV Official (Main)",
                m3uUrl = DEFAULT_M3U_URL,
                epgUrl = DEFAULT_EPG_URL,
                isEnabled = true,
                isMain = true,
                channelCount = count,
                lastSyncTime = System.currentTimeMillis()
            )
            providerDao.insertProvider(newMain)
            main = providerDao.getMainProvider() ?: newMain
        }
        main
    }

    suspend fun toggleProvider(providerId: Long, isEnabled: Boolean) = withContext(Dispatchers.IO) {
        providerDao.setProviderEnabled(providerId, isEnabled)
        Log.d(TAG, "Provider $providerId toggled to enabled=$isEnabled")
        if (isEnabled) {
            val provider = providerDao.getProviderById(providerId)
            if (provider != null) {
                val urls = collectProviderEpgUrls(provider)
                if (urls.isNotEmpty()) {
                    CoroutineScope(Dispatchers.IO).launch {
                        syncEpgUrls(urls, force = true)
                    }
                }
            }
        }
    }

    suspend fun addCustomProvider(name: String, m3uUrl: String, epgUrl: String?): Long = withContext(Dispatchers.IO) {
        val trimmedName = name.trim().ifEmpty { "Custom Provider" }
        val provider = Provider(
            name = trimmedName,
            m3uUrl = m3uUrl.trim(),
            epgUrl = epgUrl?.trim()?.ifEmpty { null },
            isEnabled = true,
            isMain = false
        )
        val newId = providerDao.insertProvider(provider)
        Log.d(TAG, "Added new custom provider id=$newId, name=$trimmedName")

        // Immediately sync the newly added provider in background
        val inserted = providerDao.getProviderById(newId)
        if (inserted != null) {
            syncProvider(inserted)
        }
        newId
    }

    suspend fun updateCustomProvider(id: Long, name: String, m3uUrl: String, epgUrl: String?) = withContext(Dispatchers.IO) {
        val existing = providerDao.getProviderById(id) ?: return@withContext
        if (existing.isMain) {
            Log.w(TAG, "Main provider cannot be edited!")
            return@withContext
        }
        val updated = existing.copy(
            name = name.trim().ifEmpty { existing.name },
            m3uUrl = m3uUrl.trim().ifEmpty { existing.m3uUrl },
            epgUrl = epgUrl?.trim()?.ifEmpty { null }
        )
        providerDao.updateProvider(updated)
        Log.d(TAG, "Updated provider id=$id")
        syncProvider(updated)
    }

    suspend fun deleteCustomProvider(id: Long) = withContext(Dispatchers.IO) {
        val existing = providerDao.getProviderById(id) ?: return@withContext
        if (existing.isMain) {
            Log.w(TAG, "Main provider cannot be deleted!")
            return@withContext
        }
        // Delete all channels belonging to this provider
        channelDao.deleteChannelsByProvider(id)
        // Delete provider row
        providerDao.deleteProviderById(id)
        Log.d(TAG, "Deleted custom provider id=$id and its channels")
    }

    // --- Channel Initialization & Multi-Provider Sync ---

    suspend fun initializeChannels() = withContext(Dispatchers.IO) {
        val mainProvider = ensureMainProviderExists()
        val count = channelDao.getChannelCountForProvider(mainProvider.id)

        if (count == 0) {
            // 1. Try reading from persistent cached M3U file in app storage (0ms instant startup)
            val cacheFile = File(context.filesDir, CACHE_FILE_NAME)
            if (cacheFile.exists() && cacheFile.length() > 0) {
                try {
                    val result = M3UParser.parsePlaylist(cacheFile.inputStream(), startingChannelNumber = 101, providerId = mainProvider.id)
                    if (result.channels.isNotEmpty()) {
                        channelDao.insertChannels(result.channels)
                        providerDao.updateProviderStats(mainProvider.id, result.channels.size, System.currentTimeMillis())
                        Log.d(TAG, "Loaded ${result.channels.size} channels from persistent cached_tv.m3u for main provider")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error loading cached_tv.m3u", e)
                }
            }

            // 2. Fallback to bundled asset if cache file not found
            if (channelDao.getChannelCountForProvider(mainProvider.id) == 0) {
                Log.d(TAG, "Loading bundled assets/tv.m3u for main provider...")
                loadFromAssets(mainProvider.id)
            }
        }

        // 3. Pre-cache logos of first 50 channels from disk to avoid startup network contention
        val existing = channelDao.getAllChannelsSync()
        if (existing.isNotEmpty()) {
            precacheChannelLogos(existing.take(50))
        }

        // 4. Collect EPG URLs from all enabled providers (including cached M3U headers) & sync if needed
        val now = System.currentTimeMillis()
        val activeProgCount = epgDao.getActiveProgramCount(now)
        val enabledProviders = providerDao.getEnabledProvidersSync()
        val startupEpgUrls = linkedSetOf<String>()
        for (p in enabledProviders) {
            startupEpgUrls.addAll(collectProviderEpgUrls(p))
        }
        if (startupEpgUrls.isEmpty()) {
            startupEpgUrls.add(DEFAULT_EPG_URL)
        }
        if (activeProgCount == 0) {
            Log.d(TAG, "Active EPG empty ($activeProgCount). Syncing EPG from: $startupEpgUrls")
            CoroutineScope(Dispatchers.IO).launch {
                syncEpgUrls(startupEpgUrls.toList(), force = true)
            }
        }

        // 5. Sync all active/enabled providers (and their inline M3U EPG URLs)
        syncAllEnabledProviders(forceEpg = false)
    }

    private suspend fun collectProviderEpgUrls(provider: Provider): List<String> {
        val urls = linkedSetOf<String>()
        urls.addAll(M3UParser.splitEpgUrls(provider.epgUrl))
        val cacheFileName = if (provider.isMain) CACHE_FILE_NAME else "cached_provider_${provider.id}.m3u"
        val cacheFile = File(context.filesDir, cacheFileName)
        if (cacheFile.exists() && cacheFile.length() > 0) {
            val headerEpg = M3UParser.extractHeaderEpgUrl(cacheFile.inputStream())
            if (!headerEpg.isNullOrBlank()) {
                urls.addAll(M3UParser.splitEpgUrls(headerEpg))
                if (provider.epgUrl.isNullOrBlank()) {
                    providerDao.updateProviderEpgUrl(provider.id, headerEpg)
                }
            }
        }
        return urls.toList()
    }

    suspend fun loadFromAssets(providerId: Long = 1) = withContext(Dispatchers.IO) {
        try {
            val assetStream: InputStream = context.assets.open("tv.m3u")
            val result = M3UParser.parsePlaylist(assetStream, startingChannelNumber = 101, providerId = providerId)
            if (result.channels.isNotEmpty()) {
                channelDao.insertChannels(result.channels)
                providerDao.updateProviderStats(providerId, result.channels.size, System.currentTimeMillis())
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

    suspend fun syncAllEnabledProviders(forceEpg: Boolean = true) = withContext(Dispatchers.IO) {
        try {
            ensureMainProviderExists()
            val activeProviders = providerDao.getEnabledProvidersSync()
            Log.d(TAG, "Starting sync for ${activeProviders.size} enabled providers...")
            val allEpgUrls = linkedSetOf<String>()
            for (provider in activeProviders) {
                val syncedUrls = syncProviderInternal(provider, triggerEpgAsync = false)
                allEpgUrls.addAll(syncedUrls)
            }
            if (allEpgUrls.isEmpty()) {
                allEpgUrls.add(DEFAULT_EPG_URL)
            }
            if (allEpgUrls.isNotEmpty()) {
                CoroutineScope(Dispatchers.IO).launch {
                    syncEpgUrls(allEpgUrls.toList(), force = forceEpg)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error during syncAllEnabledProviders", e)
        }
    }

    suspend fun syncProvider(provider: Provider) = withContext(Dispatchers.IO) {
        syncProviderInternal(provider, triggerEpgAsync = true)
    }

    private suspend fun syncProviderInternal(provider: Provider, triggerEpgAsync: Boolean): List<String> = withContext(Dispatchers.IO) {
        val discoveredEpgUrls = linkedSetOf<String>()
        discoveredEpgUrls.addAll(M3UParser.splitEpgUrls(provider.epgUrl))
        try {
            val logUrl = if (provider.isMain || provider.m3uUrl == DEFAULT_M3U_URL || provider.m3uUrl.contains("ketupatel255/viptv", ignoreCase = true)) "[PROTECTED_BUILT_IN_SOURCE]" else provider.m3uUrl
            Log.d(TAG, "Syncing provider '${provider.name}' from: $logUrl")
            val request = Request.Builder()
                .url(provider.m3uUrl)
                .header("User-Agent", "OTT Navigator/1.7.1.4 (Linux; Android 11; TV) ExoPlayerLib/2.18.1")
                .header("Accept", "*/*")
                .header("Connection", "close")
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Log.w(TAG, "Sync failed for '${provider.name}' with HTTP code: ${response.code}")
                return@withContext discoveredEpgUrls.toList()
            }

            val finalUrl = response.request.url.toString()
            if (finalUrl.contains("t.me") || finalUrl.contains("telegram.org")) {
                Log.w(TAG, "Provider '${provider.name}' redirected to Telegram ($finalUrl). Aborting sync.")
                return@withContext discoveredEpgUrls.toList()
            }

            val body = response.body
            if (body == null) {
                Log.w(TAG, "Empty body returned for provider '${provider.name}'")
                return@withContext discoveredEpgUrls.toList()
            }

            val bytes = body.bytes()
            if (bytes.isEmpty()) {
                Log.w(TAG, "Empty byte content for provider '${provider.name}'")
                return@withContext discoveredEpgUrls.toList()
            }

            // Check if returned content is HTML (e.g. Telegram / Cloudflare error page)
            val sample = String(bytes.take(256).toByteArray(), Charsets.UTF_8).trim()
            if (!sample.startsWith("#EXTM3U") && !sample.contains("#EXTINF") && (sample.startsWith("<") || sample.contains("<html", ignoreCase = true))) {
                Log.w(TAG, "Provider '${provider.name}' returned HTML webpage instead of M3U playlist. Sample: ${sample.take(80)}")
                return@withContext discoveredEpgUrls.toList()
            }

            // Save to disk cache for fast instant startup and offline recovery
            try {
                val cacheFileName = if (provider.isMain) CACHE_FILE_NAME else "cached_provider_${provider.id}.m3u"
                val cacheFile = File(context.filesDir, cacheFileName)
                cacheFile.writeBytes(bytes)
            } catch (e: Exception) {
                Log.w(TAG, "Failed writing cache file for provider ${provider.id}: ${e.message}")
            }

            // Calculate starting channel number for this provider:
            // Main provider: 101.
            // Custom providers: reuse existing starting channel number if already populated,
            // or assign the next clean 100 block based on other providers.
            val startingChannelNumber = if (provider.isMain) {
                101
            } else {
                val existingChannels = channelDao.getChannelsForProvider(provider.id)
                val existingStart = existingChannels.minOfOrNull { it.channelNumber }
                if (existingStart != null && existingStart > 0) {
                    existingStart
                } else {
                    val otherMax = channelDao.getAllChannelsSync().filter { it.providerId != provider.id }.maxOfOrNull { it.channelNumber } ?: 100
                    ((otherMax / 100) + 1) * 100 + 1
                }
            }

            val result = M3UParser.parsePlaylist(
                inputStream = bytes.inputStream(),
                startingChannelNumber = startingChannelNumber,
                providerId = provider.id
            )

            val remoteChannels = result.channels

            if (remoteChannels.isNotEmpty()) {
                // Preserve existing favorites for this provider
                val existingChannels = channelDao.getChannelsForProvider(provider.id)
                val favoriteStreamUrls = existingChannels.filter { it.isFavorite }.map { it.streamUrl }.toSet()

                val updatedChannels = remoteChannels.map { ch ->
                    if (favoriteStreamUrls.contains(ch.streamUrl)) {
                        ch.copy(isFavorite = true)
                    } else {
                        ch
                    }
                }

                // Replace channels specifically for this provider
                channelDao.replaceProviderChannels(provider.id, updatedChannels)
                providerDao.updateProviderStats(provider.id, updatedChannels.size, System.currentTimeMillis())
                Log.d(TAG, "Successfully synced ${updatedChannels.size} channels for '${provider.name}'")

                // Pre-cache only first 50 logos to avoid network congestion
                precacheChannelLogos(updatedChannels.take(50))

                // Collect M3U inline EPG URL(s) and persist if provider had none configured
                val m3uEpgUrls = M3UParser.splitEpgUrls(result.epgUrl)
                if (m3uEpgUrls.isNotEmpty()) {
                    discoveredEpgUrls.addAll(m3uEpgUrls)
                    if (provider.epgUrl.isNullOrBlank()) {
                        providerDao.updateProviderEpgUrl(provider.id, m3uEpgUrls.joinToString(","))
                    }
                }

                // Sync EPG asynchronously in background so channels are available immediately
                if (triggerEpgAsync && discoveredEpgUrls.isNotEmpty()) {
                    val urlsToSync = discoveredEpgUrls.toList()
                    CoroutineScope(Dispatchers.IO).launch {
                        syncEpgUrls(urlsToSync, force = true)
                    }
                }
            } else {
                Log.w(TAG, "No channels parsed from provider '${provider.name}' (0 channels)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed syncing provider '${provider.name}'", e)
        }
        discoveredEpgUrls.toList()
    }

    suspend fun refreshChannelFromProvider(channel: Channel): Channel? = withContext(Dispatchers.IO) {
        try {
            val provider = providerDao.getProviderById(channel.providerId) ?: return@withContext null
            Log.d(TAG, "Refreshing stream token for '${channel.name}' from '${provider.name}'...")
            syncProviderInternal(provider, triggerEpgAsync = false)
            val refreshedList = channelDao.getChannelsForProvider(provider.id)
            val baseTarget = channel.streamUrl.substringBefore("?").substringBefore("|")
            refreshedList.find {
                it.channelNumber == channel.channelNumber && it.name == channel.name
            } ?: refreshedList.find {
                it.name.equals(channel.name, ignoreCase = true)
            } ?: refreshedList.find {
                it.streamUrl.substringBefore("?").substringBefore("|") == baseTarget
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed refreshing channel '${channel.name}': ${e.message}")
            null
        }
    }

    suspend fun syncEpgUrls(urls: List<String>, force: Boolean = false): Int = withContext(Dispatchers.IO) {
        val uniqueUrls = urls.flatMap { M3UParser.splitEpgUrls(it) }.distinct()
        var totalMatched = 0
        for (url in uniqueUrls) {
            totalMatched += syncEPG(url, force = force)
        }
        // Automatic fallback to built-in DishTV Indian EPG whenever inline/custom URLs yield 0 matched programs
        if (totalMatched == 0 && !uniqueUrls.contains(DEFAULT_EPG_URL)) {
            Log.d(TAG, "Custom/M3U EPG yielded 0 programs; falling back to built-in EPG: $DEFAULT_EPG_URL")
            totalMatched += syncEPG(DEFAULT_EPG_URL, force = force)
        }
        totalMatched
    }

    suspend fun syncEPG(epgUrl: String, force: Boolean = true): Int = withContext(Dispatchers.IO) {
        try {
            val cleanUrl = epgUrl.trim()
            if (cleanUrl.isEmpty()) return@withContext 0

            val now = System.currentTimeMillis()
            val lastSync = lastEpgSyncByUrl[cleanUrl] ?: 0L
            if (!force && (now - lastSync) < 5L * 60_000L && epgDao.getActiveProgramCount(now) > 0) {
                Log.d(TAG, "Skipping recent EPG URL (synced ${(now - lastSync) / 1000}s ago): $cleanUrl")
                return@withContext 0
            }

            Log.d(TAG, "Starting EPG download & sync from: $cleanUrl")
            val request = Request.Builder()
                .url(cleanUrl)
                .header("User-Agent", "OTT Navigator/1.7.1.4 (Linux; Android 11; TV)")
                .header("Accept", "*/*")
                .header("Accept-Encoding", "gzip")
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Log.w(TAG, "EPG download HTTP error (${response.code}) for $cleanUrl")
                return@withContext 0
            }

            val body = response.body
            if (body == null) {
                Log.w(TAG, "EPG response body is null for $cleanUrl")
                return@withContext 0
            }

            val channels = channelDao.getAllChannelsSync()
            if (channels.isEmpty()) {
                Log.w(TAG, "No channels available in DB for EPG matching.")
                return@withContext 0
            }

            val clearedChannelNumbers = hashSetOf<Int>()
            var parsedCount = 0

            // Stream parse and replace stale programs cleanly per matched channel
            body.byteStream().use { inputStream ->
                parsedCount = XMLTVParser.parseStream(inputStream, channels) { batch ->
                    val newNumbersToClear = batch.map { it.channelNumber }.distinct().filter { clearedChannelNumbers.add(it) }
                    if (newNumbersToClear.isNotEmpty()) {
                        newNumbersToClear.chunked(200).forEach { chunk ->
                            epgDao.deleteProgramsForChannelNumbers(chunk)
                        }
                    }
                    epgDao.insertPrograms(batch)
                }
                Log.d(TAG, "Successfully synced $parsedCount EPG programs into DB from $cleanUrl")
            }

            if (parsedCount > 0) {
                lastEpgSyncByUrl[cleanUrl] = System.currentTimeMillis()
            }

            // Purge expired programs older than 6 hours
            val cutoff = System.currentTimeMillis() - (6L * 3600L * 1000L)
            epgDao.deleteOldPrograms(cutoff)

            if (parsedCount > 0) {
                _epgUpdatedFlow.tryEmit(System.currentTimeMillis())
            }
            parsedCount
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing EPG ($epgUrl): ${e.message}", e)
            0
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

    fun getVideoQualityMode(): Int {
        return prefs.getInt(KEY_VIDEO_QUALITY, 0) // 0 = Auto, 1 = 1080p, 2 = 720p, 3 = Data Saver 480p
    }

    fun setVideoQualityMode(mode: Int) {
        prefs.edit().putInt(KEY_VIDEO_QUALITY, mode).apply()
    }

    fun getBufferMode(): Int {
        return prefs.getInt(KEY_BUFFER_MODE, 0) // 0 = Ultra-Fast, 1 = Balanced, 2 = High Stability
    }

    fun setBufferMode(mode: Int) {
        prefs.edit().putInt(KEY_BUFFER_MODE, mode).apply()
    }

    fun getChannelSortMode(): Int {
        return prefs.getInt(KEY_CHANNEL_SORT, SORT_PROVIDER)
    }

    fun setChannelSortMode(mode: Int) {
        prefs.edit().putInt(KEY_CHANNEL_SORT, mode).apply()
    }

    fun sortChannels(channels: List<Channel>, mode: Int = getChannelSortMode()): List<Channel> {
        return when (mode) {
            SORT_NAME_ASC -> channels.sortedWith(compareBy<Channel> { it.name.lowercase(java.util.Locale.ROOT) }.thenBy { it.channelNumber })
            SORT_NAME_DESC -> channels.sortedWith(compareByDescending<Channel> { it.name.lowercase(java.util.Locale.ROOT) }.thenBy { it.channelNumber })
            SORT_NUMBER_ASC -> channels.sortedBy { it.channelNumber }
            SORT_FAVORITES_FIRST -> channels.sortedWith(
                compareByDescending<Channel> { it.isFavorite }
                    .thenBy { it.name.lowercase(java.util.Locale.ROOT) }
                    .thenBy { it.channelNumber }
            )
            else -> channels.sortedWith(compareBy<Channel> { it.providerId }.thenBy { it.orderIndex }.thenBy { it.channelNumber })
        }
    }

    // --- Category Visibility (Hide / Show Unwanted Groups) ---

    fun getHiddenCategories(): Set<String> {
        val saved = prefs.getStringSet(KEY_HIDDEN_CATEGORIES, emptySet()) ?: emptySet()
        return saved.map { it.trim().lowercase(java.util.Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    fun isCategoryHidden(categoryName: String): Boolean {
        val norm = categoryName.trim().lowercase(java.util.Locale.ROOT)
        if (norm.isEmpty()) return false
        return getHiddenCategories().contains(norm)
    }

    fun setCategoryHidden(categoryName: String, hidden: Boolean) {
        val norm = categoryName.trim().lowercase(java.util.Locale.ROOT)
        if (norm.isEmpty()) return
        val next = getHiddenCategories().toMutableSet()
        if (hidden) {
            next.add(norm)
        } else {
            next.remove(norm)
        }
        prefs.edit().putStringSet(KEY_HIDDEN_CATEGORIES, next).apply()
    }

    fun showAllCategories() {
        prefs.edit().remove(KEY_HIDDEN_CATEGORIES).apply()
    }

    fun getVisibleChannels(channels: List<Channel>): List<Channel> {
        val hidden = getHiddenCategories()
        if (hidden.isEmpty()) return channels
        return channels.filterNot { hidden.contains(it.group.trim().lowercase(java.util.Locale.ROOT)) }
    }

    fun getActiveCategory(): String {
        return prefs.getString(KEY_ACTIVE_CATEGORY, "All")?.trim()?.ifEmpty { "All" } ?: "All"
    }

    fun setActiveCategory(category: String) {
        val clean = category.trim().ifEmpty { "All" }
        prefs.edit().putString(KEY_ACTIVE_CATEGORY, clean).apply()
    }
}

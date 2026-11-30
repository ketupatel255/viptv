package com.viptv.app.player

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.viptv.app.data.model.Channel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@OptIn(UnstableApi::class)
private object PlayerIPv4FirstDns : okhttp3.Dns {
    override fun lookup(hostname: String): List<java.net.InetAddress> {
        return try {
            val addresses = okhttp3.Dns.SYSTEM.lookup(hostname)
            addresses.sortedWith { a, b ->
                when {
                    a is java.net.Inet4Address && b !is java.net.Inet4Address -> -1
                    a !is java.net.Inet4Address && b is java.net.Inet4Address -> 1
                    else -> 0
                }
            }
        } catch (e: Exception) {
            okhttp3.Dns.SYSTEM.lookup(hostname)
        }
    }
}

class TVPlayerManager(private val context: Context) {

    companion object {
        private const val TAG = "TVPlayerManager"
        private const val DEFAULT_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
    }

    private var exoPlayer: ExoPlayer? = null
    private var currentChannel: Channel? = null
    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var retryJob: Job? = null
    private var resolveJob: Job? = null
    private var retryCount = 0
    private val maxRetries = 3

    // Active auth token (__hdnea__) for Jio CDN / Akamai streams (e.g. Star Plus HD)
    @Volatile
    private var activeHdneaToken: String? = null

    // In-memory cookie jar to retain session cookies per host
    private val cookieStore = ConcurrentHashMap<String, MutableList<Cookie>>()

    private val cookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val list = cookieStore.getOrPut(url.host) { CopyOnWriteArrayList() }
            list.addAll(cookies)
            cookies.firstOrNull { it.name == "__hdnea__" }?.let {
                activeHdneaToken = it.value
                Log.d(TAG, "Saved __hdnea__ cookie from ${url.host}")
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val list = mutableListOf<Cookie>()
            cookieStore[url.host]?.let { list.addAll(it) }
            val token = activeHdneaToken
            if (!token.isNullOrEmpty() && (url.host.contains("jio.com") || url.encodedPath.contains("bpk-tv"))) {
                val pureToken = if (token.startsWith("__hdnea__=")) token.substringAfter("__hdnea__=") else token
                if (list.none { it.name == "__hdnea__" }) {
                    list.add(
                        Cookie.Builder()
                            .domain(url.host)
                            .name("__hdnea__")
                            .value(pureToken)
                            .path("/")
                            .build()
                    )
                }
            }
            return list
        }
    }

    // Interceptor to inject __hdnea__ cookie and query parameters into all chunk / manifest requests
    private val jioAuthInterceptor = okhttp3.Interceptor { chain ->
        var request = chain.request()

        // 1. If incoming request has __hdnea__ in query, capture it
        request.url.queryParameter("__hdnea__")?.let {
            activeHdneaToken = it
        }

        // 2. If requesting Jio CDN or bpk-tv chunk/manifest, ensure __hdnea__ is injected
        val host = request.url.host
        val path = request.url.encodedPath
        val isJioCdn = host.contains("jio.com") || path.contains("bpk-tv")
        val token = activeHdneaToken

        if (isJioCdn && !token.isNullOrEmpty()) {
            val pureToken = if (token.startsWith("__hdnea__=")) token.substringAfter("__hdnea__=") else token
            val reqBuilder = request.newBuilder()
            reqBuilder.header("Cookie", "__hdnea__=$pureToken")

            if (request.url.queryParameter("__hdnea__") == null) {
                val newUrl = request.url.newBuilder()
                    .addQueryParameter("__hdnea__", pureToken)
                    .build()
                reqBuilder.url(newUrl)
            }
            request = reqBuilder.build()
        }

        val response = chain.proceed(request)

        // 3. Inspect Location header in 302 redirects
        val loc = response.header("Location")
        if (!loc.isNullOrEmpty() && loc.contains("__hdnea__=")) {
            val extracted = Regex("__hdnea__=([^&\\s]+)").find(loc)?.groups?.get(1)?.value
            if (!extracted.isNullOrEmpty()) {
                activeHdneaToken = extracted
                Log.d(TAG, "Captured __hdnea__ from redirect Location: $extracted")
            }
        }

        // 4. Inspect Set-Cookie headers
        response.headers("Set-Cookie").forEach { cookieStr ->
            if (cookieStr.contains("__hdnea__=")) {
                val extracted = Regex("__hdnea__=([^;\\s]+)").find(cookieStr)?.groups?.get(1)?.value
                if (!extracted.isNullOrEmpty()) {
                    activeHdneaToken = extracted
                    Log.d(TAG, "Captured __hdnea__ from Set-Cookie: $extracted")
                }
            }
        }

        response
    }

    // Shared OkHttpClient with connection pooling to eliminate TLS handshake latency across channels
    private val sharedHttpClient = OkHttpClient.Builder()
        .dns(PlayerIPv4FirstDns)
        .connectionPool(ConnectionPool(20, 5, TimeUnit.MINUTES))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .cookieJar(cookieJar)
        .addInterceptor(jioAuthInterceptor)
        .addNetworkInterceptor(jioAuthInterceptor)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    // Client without auto-redirects for fast HEAD resolution
    private val directClient = OkHttpClient.Builder()
        .dns(PlayerIPv4FirstDns)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    // Player state observables for UI
    private val _playbackState = MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private val _videoInfo = MutableStateFlow<VideoInfo>(VideoInfo())
    val videoInfo: StateFlow<VideoInfo> = _videoInfo.asStateFlow()

    sealed class PlaybackState {
        object Idle : PlaybackState()
        object Buffering : PlaybackState()
        object Playing : PlaybackState()
        data class Error(val message: String, val isRetrying: Boolean, val retryAttempt: Int = 0) : PlaybackState()
    }

    data class VideoInfo(
        val width: Int = 0,
        val height: Int = 0,
        val frameRate: Float = 0f,
        val resolutionLabel: String = "",
        val audioChannels: Int = 2
    )

    fun initializePlayer(playerView: PlayerView) {
        if (exoPlayer != null) return

        // Ultra-Fast Zap LoadControl (DTH/CATV feel): 250ms playback start!
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 1500,
                /* maxBufferMs = */ 5000,
                /* bufferForPlaybackMs = */ 250,
                /* bufferForPlaybackAfterRebufferMs = */ 500
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val dataSourceFactory = OkHttpDataSource.Factory(sharedHttpClient)
            .setUserAgent(DEFAULT_USER_AGENT)

        val drmSessionManagerProvider = DefaultDrmSessionManagerProvider().apply {
            setDrmHttpDataSourceFactory(dataSourceFactory)
        }

        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
            .setDrmSessionManagerProvider(drmSessionManagerProvider)

        exoPlayer = ExoPlayer.Builder(context)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build().apply {
                playWhenReady = true
                addListener(playerListener)
            }

        playerView.player = exoPlayer
        playerView.useController = false
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> {
                    _playbackState.value = PlaybackState.Buffering
                }
                Player.STATE_READY -> {
                    _playbackState.value = PlaybackState.Playing
                    retryCount = 0
                    retryJob?.cancel()
                }
                Player.STATE_ENDED -> {
                    reconnect()
                }
                Player.STATE_IDLE -> {
                    // Idle
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.e(TAG, "Player error on channel: ${currentChannel?.name}", error)
            handlePlaybackError(error.localizedMessage ?: "Stream connection error")
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            val w = videoSize.width
            val h = videoSize.height
            val label = when {
                h >= 2160 -> "4K UHD"
                h >= 1080 -> "1080p FHD"
                h >= 720 -> "720p HD"
                h > 0 -> "${h}p SD"
                else -> "HD"
            }
            _videoInfo.value = _videoInfo.value.copy(
                width = w,
                height = h,
                resolutionLabel = label
            )
        }

        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            for (group in tracks.groups) {
                if (group.type == C.TRACK_TYPE_VIDEO) {
                    for (i in 0 until group.length) {
                        if (group.isTrackSelected(i)) {
                            val format: Format = group.getTrackFormat(i)
                            if (format.frameRate > 0) {
                                _videoInfo.value = _videoInfo.value.copy(
                                    frameRate = format.frameRate
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun playChannel(channel: Channel, isRetry: Boolean = false) {
        currentChannel = channel
        if (!isRetry) {
            retryCount = 0
            retryJob?.cancel()
            _playbackState.value = PlaybackState.Buffering
            _videoInfo.value = VideoInfo()
        }

        resolveJob?.cancel()

        // For streams that redirect to CDN or require ClearKey license pre-fetch (e.g. Star Plus HD)
        if (channel.streamUrl.contains("alex4528.site") || !channel.drmLicenseUrl.isNullOrEmpty()) {
            resolveJob = scope.launch(Dispatchers.IO) {
                var targetStreamUrl = channel.streamUrl
                var inlineDrmKeyJson: String? = null

                // 1. Resolve redirect if needed
                if (targetStreamUrl.contains("alex4528.site")) {
                    try {
                        val req = Request.Builder()
                            .url(targetStreamUrl)
                            .head()
                            .build()
                        directClient.newCall(req).execute().use { resp ->
                            val loc = resp.header("Location")
                            if (!loc.isNullOrEmpty()) {
                                targetStreamUrl = loc
                                val token = Regex("__hdnea__=([^&\\s]+)").find(loc)?.groups?.get(1)?.value
                                if (!token.isNullOrEmpty()) {
                                    activeHdneaToken = token
                                    Log.d(TAG, "Resolved upfront stream URL to $loc and captured hdnea token")
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "HEAD resolve failed, will use direct URL: ${e.message}")
                    }
                }

                // 2. Pre-fetch ClearKey license if license URL is provided
                val licenseUrl = channel.drmLicenseUrl
                if (!licenseUrl.isNullOrEmpty()) {
                    try {
                        val body = "{\"kids\":[]}".toRequestBody("application/json".toMediaType())
                        val postReq = Request.Builder()
                            .url(licenseUrl)
                            .post(body)
                            .build()
                        sharedHttpClient.newCall(postReq).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val json = resp.body?.string()
                                if (!json.isNullOrEmpty() && json.contains("keys")) {
                                    inlineDrmKeyJson = json
                                    Log.d(TAG, "Pre-fetched ClearKey license successfully: $json")
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "ClearKey pre-fetch failed: ${e.message}")
                    }
                }

                withContext(Dispatchers.Main) {
                    executePlayback(channel, targetStreamUrl, inlineDrmKeyJson)
                }
            }
        } else {
            executePlayback(channel, channel.streamUrl, null)
        }
    }

    private fun hexToClearKeyJson(hexPair: String): String? {
        val parts = hexPair.trim().split(":")
        if (parts.size != 2) return null
        val kidHex = parts[0].trim().replace("-", "")
        val keyHex = parts[1].trim().replace("-", "")
        if (kidHex.length != 32 || keyHex.length != 32) return null

        fun hexToBytes(hex: String): ByteArray {
            val len = hex.length
            val data = ByteArray(len / 2)
            var i = 0
            while (i < len) {
                data[i / 2] = ((Character.digit(hex[i], 16) shl 4) + Character.digit(hex[i + 1], 16)).toByte()
                i += 2
            }
            return data
        }

        return try {
            val kidBytes = hexToBytes(kidHex)
            val keyBytes = hexToBytes(keyHex)

            val kidB64 = android.util.Base64.encodeToString(kidBytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
            val keyB64 = android.util.Base64.encodeToString(keyBytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)

            """{"keys":[{"kty":"oct","k":"$keyB64","kid":"$kidB64"}],"type":"temporary"}"""
        } catch (e: Exception) {
            null
        }
    }

    private fun executePlayback(channel: Channel, resolvedStreamUrl: String, inlineDrmKeyJson: String?) {
        val player = exoPlayer ?: return

        val streamUri = Uri.parse(resolvedStreamUrl)
        val userAgent = channel.userAgent ?: DEFAULT_USER_AGENT

        val dataSourceFactory = OkHttpDataSource.Factory(sharedHttpClient)
            .setUserAgent(userAgent)

        val mediaItemBuilder = MediaItem.Builder().setUri(streamUri)

        val effectiveKeyJson = if (!inlineDrmKeyJson.isNullOrEmpty()) {
            inlineDrmKeyJson
        } else if (!channel.drmKey.isNullOrEmpty()) {
            if (channel.drmKey.contains(":")) {
                hexToClearKeyJson(channel.drmKey) ?: channel.drmKey
            } else {
                channel.drmKey
            }
        } else {
            null
        }

        val isDrmProtected = !channel.drmType.isNullOrEmpty() || !channel.drmLicenseUrl.isNullOrEmpty() || !effectiveKeyJson.isNullOrEmpty()

        val drmSessionManagerProvider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider = if (isDrmProtected) {
            val typeStr = (channel.drmType ?: "").lowercase()
            val drmUuid = when {
                typeStr.contains("widevine") -> C.WIDEVINE_UUID
                typeStr.contains("playready") -> C.PLAYREADY_UUID
                else -> C.CLEARKEY_UUID
            }

            val drmBuilder = MediaItem.DrmConfiguration.Builder(drmUuid)
            if (!channel.drmLicenseUrl.isNullOrEmpty()) {
                drmBuilder.setLicenseUri(channel.drmLicenseUrl)
            } else {
                drmBuilder.setLicenseUri(android.net.Uri.EMPTY)
            }
            val reqHeaders = mutableMapOf<String, String>()
            reqHeaders["User-Agent"] = userAgent
            drmBuilder.setLicenseRequestHeaders(reqHeaders)
            drmBuilder.setMultiSession(true)
            mediaItemBuilder.setDrmConfiguration(drmBuilder.build())

            val drmCallback = object : androidx.media3.exoplayer.drm.MediaDrmCallback {
                override fun executeProvisionRequest(
                    uuid: java.util.UUID,
                    request: androidx.media3.exoplayer.drm.ExoMediaDrm.ProvisionRequest
                ): ByteArray {
                    val defaultCb = androidx.media3.exoplayer.drm.HttpMediaDrmCallback(channel.drmLicenseUrl, dataSourceFactory)
                    return defaultCb.executeProvisionRequest(uuid, request)
                }

                override fun executeKeyRequest(
                    uuid: java.util.UUID,
                    request: androidx.media3.exoplayer.drm.ExoMediaDrm.KeyRequest
                ): ByteArray {
                    if (!effectiveKeyJson.isNullOrEmpty() && effectiveKeyJson.contains("keys")) {
                        Log.d(TAG, "Supplying ClearKey license directly to MediaDrm")
                        return effectiveKeyJson.toByteArray(Charsets.UTF_8)
                    }
                    if (!channel.drmLicenseUrl.isNullOrEmpty()) {
                        val defaultCb = androidx.media3.exoplayer.drm.HttpMediaDrmCallback(channel.drmLicenseUrl, dataSourceFactory)
                        return defaultCb.executeKeyRequest(uuid, request)
                    }
                    return ByteArray(0)
                }
            }

            try {
                val sessionManager = androidx.media3.exoplayer.drm.DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(drmUuid, androidx.media3.exoplayer.drm.FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .setMultiSession(true)
                    .build(drmCallback)

                androidx.media3.exoplayer.drm.DrmSessionManagerProvider { sessionManager }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize custom DRM session manager, falling back to default", e)
                DefaultDrmSessionManagerProvider().apply {
                    setDrmHttpDataSourceFactory(dataSourceFactory)
                }
            }
        } else {
            DefaultDrmSessionManagerProvider().apply {
                setDrmHttpDataSourceFactory(dataSourceFactory)
            }
        }

        val mediaItem = mediaItemBuilder.build()

        val mediaSource: MediaSource = when {
            resolvedStreamUrl.contains(".m3u8", ignoreCase = true) -> {
                HlsMediaSource.Factory(dataSourceFactory)
                    .setAllowChunklessPreparation(true)
                    .setDrmSessionManagerProvider(drmSessionManagerProvider)
                    .createMediaSource(mediaItem)
            }
            resolvedStreamUrl.contains(".mpd", ignoreCase = true) -> {
                DashMediaSource.Factory(dataSourceFactory)
                    .setDrmSessionManagerProvider(drmSessionManagerProvider)
                    .createMediaSource(mediaItem)
            }
            else -> {
                DefaultMediaSourceFactory(dataSourceFactory)
                    .setDrmSessionManagerProvider(drmSessionManagerProvider)
                    .createMediaSource(mediaItem)
            }
        }

        // Fast zap without rebuilding player instance
        player.setMediaSource(mediaSource, /* resetPosition = */ true)
        player.prepare()
        player.play()
    }

    private fun handlePlaybackError(message: String) {
        if (retryCount < maxRetries) {
            retryCount++
            _playbackState.value = PlaybackState.Error(
                message = "Searching signal...",
                isRetrying = true,
                retryAttempt = retryCount
            )
            retryJob?.cancel()
            retryJob = scope.launch {
                delay(1200L * retryCount)
                Log.d(TAG, "Retrying channel ${currentChannel?.name} (Attempt $retryCount/$maxRetries)...")
                currentChannel?.let { playChannel(it, isRetry = true) }
            }
        } else {
            _playbackState.value = PlaybackState.Error(
                message = "Channel stream offline or scrambled. Press ▲ / ▼ to zap.",
                isRetrying = false,
                retryAttempt = maxRetries
            )
        }
    }

    fun reconnect() {
        currentChannel?.let { playChannel(it) }
    }

    fun setAspectRatio(playerView: PlayerView, mode: Int) {
        val resizeMode = when (mode) {
            0 -> AspectRatioFrameLayout.RESIZE_MODE_FIT // Default / Auto
            1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL // Stretch 16:9
            2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM // Crop / Zoom
            3 -> AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH // 4:3
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        playerView.resizeMode = resizeMode
    }

    fun stop() {
        resolveJob?.cancel()
        retryJob?.cancel()
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        currentChannel = null
        _playbackState.value = PlaybackState.Idle
    }

    fun release() {
        resolveJob?.cancel()
        retryJob?.cancel()
        exoPlayer?.removeListener(playerListener)
        exoPlayer?.release()
        exoPlayer = null
        currentChannel = null
    }
}

package com.viptv.app.player

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.widget.FrameLayout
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
import com.viptv.app.data.parser.M3UParser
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
        private const val DEFAULT_USER_AGENT = "OTT Navigator/1.7.1.4 (Linux; Android 11; TV) ExoPlayerLib/2.18.1"
    }

    private var exoPlayer: ExoPlayer? = null
    private var currentChannel: Channel? = null
    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var retryJob: Job? = null
    private var resolveJob: Job? = null
    private var retryCount = 0
    private val maxRetries = 3
    private var hasRefreshedTokenForTune = false
    private var tokenRefreshHandler: (suspend (Channel) -> Channel?)? = null
    private var currentQualityMode: Int = 0
    private var currentBufferMode: Int = 0

    fun setTokenRefreshHandler(handler: suspend (Channel) -> Channel?) {
        tokenRefreshHandler = handler
    }

    // Active auth tokens for Jio, Hotstar, and custom IPTV streams
    @Volatile
    private var activeHdneaToken: String? = null

    @Volatile
    private var activeHdntlToken: String? = null

    @Volatile
    private var activeChannelCookie: String? = null

    private val activeCustomHeaders = ConcurrentHashMap<String, String>()

    data class ParsedStreamInfo(
        val cleanUrl: String,
        val cookie: String? = null,
        val headers: Map<String, String> = emptyMap()
    )

    // In-memory cookie jar to retain session cookies per host
    private val cookieStore = ConcurrentHashMap<String, MutableList<Cookie>>()

    private val cookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val list = cookieStore.getOrPut(url.host) { CopyOnWriteArrayList() }
            for (c in cookies) {
                list.removeAll { it.name == c.name }
                list.add(c)
            }
            cookies.firstOrNull { it.name == "__hdnea__" }?.let {
                activeHdneaToken = it.value
                Log.d(TAG, "Saved __hdnea__ cookie from ${url.host}")
            }
            cookies.firstOrNull { it.name == "hdntl" }?.let {
                activeHdntlToken = it.value
                Log.d(TAG, "Saved hdntl cookie from ${url.host}")
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val list = mutableListOf<Cookie>()
            cookieStore[url.host]?.let { list.addAll(it) }
            val host = url.host.lowercase(java.util.Locale.US)

            val hdnea = activeHdneaToken
            if (!hdnea.isNullOrEmpty() && (host.contains("jio.com") || url.encodedPath.contains("bpk-tv"))) {
                val pureToken = if (hdnea.startsWith("__hdnea__=")) hdnea.substringAfter("__hdnea__=") else hdnea
                if (list.none { it.name == "__hdnea__" }) {
                    try {
                        list.add(Cookie.Builder().domain(url.host).name("__hdnea__").value(pureToken).path("/").build())
                    } catch (_: Exception) {}
                }
            }

            val hdntl = activeHdntlToken
            if (!hdntl.isNullOrEmpty() && (host.contains("hotstar.com") || host.contains("startv") || host.contains("akamai"))) {
                val pureToken = if (hdntl.startsWith("hdntl=")) hdntl.substringAfter("hdntl=") else hdntl
                if (list.none { it.name == "hdntl" }) {
                    try {
                        list.add(Cookie.Builder().domain(url.host).name("hdntl").value(pureToken).path("/").build())
                    } catch (_: Exception) {}
                }
            }

            return list
        }
    }

    // Interceptor to inject cookies, headers, and dynamic query tokens into all chunk / manifest requests
    private val authAndCookieInterceptor = okhttp3.Interceptor { chain ->
        var request = chain.request()

        // 1. Capture dynamic tokens from query parameters
        request.url.queryParameter("__hdnea__")?.let {
            activeHdneaToken = it
        }
        request.url.queryParameter("hdntl")?.let {
            activeHdntlToken = it
        }

        val host = request.url.host.lowercase(java.util.Locale.US)
        val path = request.url.encodedPath
        val isJio = host.contains("jio.com") || path.contains("bpk-tv")
        val isHotstar = host.contains("hotstar.com") || host.contains("startv") || host.contains("akamaized")

        val reqBuilder = request.newBuilder()
        var modified = false

        // 2. Build and inject Cookie header
        val existingCookie = request.header("Cookie") ?: ""
        val cookieParts = mutableListOf<String>()

        val hdnea = activeHdneaToken
        if (isJio && !hdnea.isNullOrEmpty() && !existingCookie.contains("__hdnea__")) {
            val pure = if (hdnea.startsWith("__hdnea__=")) hdnea.substringAfter("__hdnea__=") else hdnea
            cookieParts.add("__hdnea__=$pure")
            if (request.url.queryParameter("__hdnea__") == null) {
                reqBuilder.url(request.url.newBuilder().addQueryParameter("__hdnea__", pure).build())
            }
        }

        val hdntl = activeHdntlToken
        if ((isHotstar || !hdntl.isNullOrEmpty()) && !hdntl.isNullOrEmpty() && !existingCookie.contains("hdntl=")) {
            val pure = if (hdntl.startsWith("hdntl=")) hdntl.substringAfter("hdntl=") else hdntl
            cookieParts.add("hdntl=$pure")
            if (request.url.queryParameter("hdntl") == null) {
                reqBuilder.url(request.url.newBuilder().addQueryParameter("hdntl", pure).build())
            }
        }

        val chanCookie = activeChannelCookie
        if (!chanCookie.isNullOrEmpty()) {
            chanCookie.split(";").map { it.trim() }.forEach { part ->
                val key = part.substringBefore("=")
                if (key.isNotEmpty() && !existingCookie.contains("$key=") && !cookieParts.any { it.startsWith("$key=") }) {
                    cookieParts.add(part)
                }
            }
        }

        if (cookieParts.isNotEmpty()) {
            val finalCookie = if (existingCookie.isNotEmpty()) {
                "$existingCookie; " + cookieParts.joinToString("; ")
            } else {
                cookieParts.joinToString("; ")
            }
            reqBuilder.header("Cookie", finalCookie)
            modified = true
        }

        // 3. Inject any custom headers (e.g. Referer, Origin)
        for ((k, v) in activeCustomHeaders) {
            if (request.header(k) == null) {
                reqBuilder.header(k, v)
                modified = true
            }
        }

        if (isHotstar) {
            if (request.header("Origin") == null) {
                reqBuilder.header("Origin", "https://www.hotstar.com")
                modified = true
            }
            if (request.header("Referer") == null) {
                reqBuilder.header("Referer", "https://www.hotstar.com/")
                modified = true
            }
        }

        if (modified) {
            request = reqBuilder.build()
        }

        val response = chain.proceed(request)

        // 4. Capture tokens from Location redirects
        val loc = response.header("Location")
        if (!loc.isNullOrEmpty()) {
            if (loc.contains("__hdnea__=")) {
                Regex("__hdnea__=([^&\\s]+)").find(loc)?.groups?.get(1)?.value?.let { activeHdneaToken = it }
            }
            if (loc.contains("hdntl=")) {
                Regex("hdntl=([^&\\s]+)").find(loc)?.groups?.get(1)?.value?.let { activeHdntlToken = it }
            }
        }

        // 5. Capture tokens from Set-Cookie headers
        response.headers("Set-Cookie").forEach { cookieStr ->
            if (cookieStr.contains("__hdnea__=")) {
                Regex("__hdnea__=([^;\\s]+)").find(cookieStr)?.groups?.get(1)?.value?.let { activeHdneaToken = it }
            }
            if (cookieStr.contains("hdntl=")) {
                Regex("hdntl=([^;\\s]+)").find(cookieStr)?.groups?.get(1)?.value?.let { activeHdntlToken = it }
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
        .addInterceptor(authAndCookieInterceptor)
        .addNetworkInterceptor(authAndCookieInterceptor)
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

    fun initializePlayer(playerView: PlayerView, bufferMode: Int = currentBufferMode) {
        if (exoPlayer != null) return
        currentBufferMode = bufferMode

        // Buffer & Fast Zapping Tuning:
        // Mode 0: Ultra-Fast Zap (< 300ms) - Instant STB feel
        // Mode 1: Balanced (Standard TV) - 800ms start buffer
        // Mode 2: High Stability (Anti-Buffer) - 2500ms buffer for slower Wi-Fi
        val (minBuf, maxBuf, bufPlay, bufRebuf) = when (bufferMode) {
            0 -> arrayOf(1500, 5000, 250, 500)
            1 -> arrayOf(3500, 10000, 800, 1500)
            2 -> arrayOf(8000, 25000, 2500, 4000)
            else -> arrayOf(1500, 5000, 250, 500)
        }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(minBuf, maxBuf, bufPlay, bufRebuf)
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

        setVideoQuality(currentQualityMode)

        playerView.player = exoPlayer
        playerView.useController = false
    }

    fun setBufferMode(playerView: PlayerView, mode: Int) {
        currentBufferMode = mode
        val ch = currentChannel
        val wasPlaying = exoPlayer?.isPlaying == true
        resolveJob?.cancel()
        retryJob?.cancel()
        exoPlayer?.stop()
        exoPlayer?.release()
        exoPlayer = null

        initializePlayer(playerView, mode)
        if (ch != null && wasPlaying) {
            playChannel(ch)
        }
    }

    fun setVideoQuality(mode: Int) {
        currentQualityMode = mode
        val player = exoPlayer ?: return
        val builder = player.trackSelectionParameters.buildUpon()
        when (mode) {
            0 -> { // Auto (Adaptive Bitrate)
                builder.setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
                    .setMaxVideoBitrate(Int.MAX_VALUE)
            }
            1 -> { // 1080p Full HD
                builder.setMaxVideoSize(1920, 1080)
                    .setMaxVideoBitrate(12_000_000)
            }
            2 -> { // 720p HD
                builder.setMaxVideoSize(1280, 720)
                    .setMaxVideoBitrate(4_500_000)
            }
            3 -> { // Data Saver (480p SD)
                builder.setMaxVideoSize(854, 480)
                    .setMaxVideoBitrate(1_200_000)
            }
            else -> {
                builder.setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
                    .setMaxVideoBitrate(Int.MAX_VALUE)
            }
        }
        player.trackSelectionParameters = builder.build()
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
            var httpCode = 0
            var cause: Throwable? = error.cause
            while (cause != null) {
                if (cause is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                    httpCode = cause.responseCode
                    break
                }
                cause = cause.cause
            }
            handlePlaybackError(error.localizedMessage ?: "Stream connection error", httpCode)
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

    private fun parseStreamUrlAndHeaders(rawUrl: String): ParsedStreamInfo {
        var url = rawUrl.trim()
        val headers = mutableMapOf<String, String>()
        var cookie: String? = null

        // Check for pipe delimiters: "&|", "|", "&%7C", "%7C"
        val delimiters = listOf("&|", "|", "&%7C", "%7C")
        var foundIdx = -1
        var foundDelim = ""
        for (d in delimiters) {
            val idx = url.indexOf(d)
            if (idx != -1 && (foundIdx == -1 || idx < foundIdx)) {
                foundIdx = idx
                foundDelim = d
            }
        }

        if (foundIdx != -1) {
            val headersPart = url.substring(foundIdx + foundDelim.length)
            url = url.substring(0, foundIdx)

            for ((key, value) in M3UParser.splitHeaderPairs(headersPart)) {
                val lowerKey = key.lowercase(java.util.Locale.US)
                if (lowerKey == "cookie" || lowerKey == "http-cookie" || lowerKey == "%7c" || lowerKey == "|") {
                    val cleanCookie = value.replace(Regex("^(?i)cookie[:\\s]+"), "").trim()
                    cookie = M3UParser.mergeCookies(cookie, cleanCookie)
                } else if (lowerKey == "user-agent" || lowerKey == "http-user-agent") {
                    var cleanUa = value
                    if (cleanUa.startsWith("user-agent ", ignoreCase = true) || cleanUa.startsWith("user-agent:", ignoreCase = true)) {
                        cleanUa = cleanUa.substring(11).trim()
                    }
                    headers["User-Agent"] = cleanUa
                } else if (lowerKey == "referer" || lowerKey == "referrer" || lowerKey == "http-referrer" || lowerKey == "http-referer") {
                    headers["Referer"] = value
                } else if (lowerKey == "origin" || lowerKey == "http-origin") {
                    headers["Origin"] = value
                } else if (key.isNotEmpty() && value.isNotEmpty()) {
                    headers[key] = value
                }
            }
        }

        // Also check if query params contain hdntl or __hdnea__
        try {
            val parsed = Uri.parse(url)
            parsed.getQueryParameter("hdntl")?.let {
                if (cookie == null || !cookie.contains("hdntl=")) {
                    cookie = if (cookie.isNullOrEmpty()) "hdntl=$it" else "$cookie; hdntl=$it"
                }
            }
            parsed.getQueryParameter("__hdnea__")?.let {
                if (cookie == null || !cookie.contains("__hdnea__=")) {
                    cookie = if (cookie.isNullOrEmpty()) "__hdnea__=$it" else "$cookie; __hdnea__=$it"
                }
            }
        } catch (_: Exception) {}

        return ParsedStreamInfo(cleanUrl = url, cookie = cookie, headers = headers)
    }

    fun playChannel(channel: Channel, isRetry: Boolean = false) {
        currentChannel = channel
        if (!isRetry) {
            retryCount = 0
            hasRefreshedTokenForTune = false
            cookieStore.clear()
            retryJob?.cancel()
            _playbackState.value = PlaybackState.Buffering
            _videoInfo.value = VideoInfo()
        }

        resolveJob?.cancel()

        val streamInfo = parseStreamUrlAndHeaders(channel.streamUrl)

        // Reset and populate active tokens & cookies for the interceptor
        activeHdneaToken = null
        activeHdntlToken = null
        activeChannelCookie = streamInfo.cookie
        activeCustomHeaders.clear()
        activeCustomHeaders.putAll(streamInfo.headers)

        // Capture tokens from clean URL if present
        try {
            val parsed = Uri.parse(streamInfo.cleanUrl)
            parsed.getQueryParameter("hdntl")?.let { activeHdntlToken = it }
            parsed.getQueryParameter("__hdnea__")?.let { activeHdneaToken = it }
        } catch (_: Exception) {}

        // Also capture tokens from activeChannelCookie if not already in URL
        if (activeHdntlToken == null && !activeChannelCookie.isNullOrEmpty()) {
            Regex("hdntl=([^;\\s]+)").find(activeChannelCookie!!)?.groups?.get(1)?.value?.let {
                activeHdntlToken = it
            }
        }
        if (activeHdneaToken == null && !activeChannelCookie.isNullOrEmpty()) {
            Regex("__hdnea__=([^;\\s]+)").find(activeChannelCookie!!)?.groups?.get(1)?.value?.let {
                activeHdneaToken = it
            }
        }

        val isRedirectSource = streamInfo.cleanUrl.contains("alex4528.site")

        if (isRedirectSource) {
            resolveJob = scope.launch(Dispatchers.IO) {
                var targetStreamUrl = streamInfo.cleanUrl
                val userAgent = resolveUserAgent(channel.userAgent, streamInfo.headers["User-Agent"])

                // Resolve redirect upfront when needed
                try {
                    val reqBuilder = Request.Builder()
                        .url(targetStreamUrl)
                        .head()
                        .header("User-Agent", userAgent)
                    if (!streamInfo.cookie.isNullOrEmpty()) {
                        reqBuilder.header("Cookie", streamInfo.cookie)
                    }
                    directClient.newCall(reqBuilder.build()).execute().use { resp ->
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

                withContext(Dispatchers.Main) {
                    executePlayback(channel, targetStreamUrl, null, streamInfo)
                }
            }
        } else {
            executePlayback(channel, streamInfo.cleanUrl, null, streamInfo)
        }
    }

    private fun resolveUserAgent(channelUa: String?, headerUa: String?): String {
        val raw = channelUa?.takeIf { it.isNotBlank() }
            ?: headerUa?.takeIf { it.isNotBlank() }
            ?: DEFAULT_USER_AGENT
        return if (raw.startsWith("user-agent ", ignoreCase = true) || raw.startsWith("user-agent:", ignoreCase = true)) {
            raw.substring(11).trim().ifEmpty { DEFAULT_USER_AGENT }
        } else {
            raw
        }
    }

    private fun hexToClearKeyJson(rawInput: String): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("{") && trimmed.contains("\"keys\"")) {
            return trimmed
        }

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
            val flags = android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
            val keyEntries = mutableListOf<String>()
            val pairs = trimmed.split(',', ';', ' ', '\t', '\n', '\r')
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            for (pair in pairs) {
                val parts = pair.split(":")
                if (parts.size != 2) continue
                val kidHex = parts[0].trim().replace("-", "")
                val keyHex = parts[1].trim().replace("-", "")
                if (kidHex.length != 32 || keyHex.length != 32) continue
                val kidB64 = android.util.Base64.encodeToString(hexToBytes(kidHex), flags)
                val keyB64 = android.util.Base64.encodeToString(hexToBytes(keyHex), flags)
                keyEntries.add("""{"kty":"oct","k":"$keyB64","kid":"$kidB64"}""")
            }

            if (keyEntries.isEmpty()) null else """{"keys":[${keyEntries.joinToString(",")}],"type":"temporary"}"""
        } catch (_: Exception) {
            null
        }
    }

    private fun executePlayback(
        channel: Channel,
        resolvedStreamUrl: String,
        inlineDrmKeyJson: String?,
        streamInfo: ParsedStreamInfo
    ) {
        val player = exoPlayer ?: return

        val streamUri = Uri.parse(resolvedStreamUrl)
        val userAgent = resolveUserAgent(channel.userAgent, streamInfo.headers["User-Agent"])

        val defaultRequestProps = mutableMapOf<String, String>()
        defaultRequestProps["User-Agent"] = userAgent
        if (!streamInfo.cookie.isNullOrEmpty()) {
            defaultRequestProps["Cookie"] = streamInfo.cookie
        }
        for ((k, v) in streamInfo.headers) {
            defaultRequestProps[k] = v
        }

        val isHotstarHost = streamUri.host?.lowercase(java.util.Locale.US)?.let {
            it.contains("hotstar.com") || it.contains("startv") || it.contains("akamaized")
        } == true

        if (isHotstarHost) {
            if (!defaultRequestProps.containsKey("Origin")) {
                defaultRequestProps["Origin"] = "https://www.hotstar.com"
            }
            if (!defaultRequestProps.containsKey("Referer")) {
                defaultRequestProps["Referer"] = "https://www.hotstar.com/"
            }
        }

        val dataSourceFactory = OkHttpDataSource.Factory(sharedHttpClient)
            .setUserAgent(userAgent)
            .setDefaultRequestProperties(defaultRequestProps)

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
            val typeStr = (channel.drmType ?: "").lowercase(java.util.Locale.US)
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
            reqHeaders["Content-Type"] = "application/json"
            if (!streamInfo.cookie.isNullOrEmpty()) {
                reqHeaders["Cookie"] = streamInfo.cookie
            }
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
                        Log.d(TAG, "Supplying inline ClearKey license directly to MediaDrm")
                        return effectiveKeyJson.toByteArray(Charsets.UTF_8)
                    }
                    if (!channel.drmLicenseUrl.isNullOrEmpty()) {
                        if (drmUuid == C.CLEARKEY_UUID) {
                            val clearKeyBytes = fetchClearKeyLicense(
                                rawLicenseUrl = channel.drmLicenseUrl,
                                requestData = request.data,
                                fallbackUa = userAgent,
                                fallbackCookie = streamInfo.cookie,
                                fallbackHeaders = streamInfo.headers
                            )
                            if (clearKeyBytes != null) {
                                return clearKeyBytes
                            }
                            throw java.io.IOException("Failed to acquire ClearKey license from ${channel.drmLicenseUrl}")
                        }
                        val licInfo = parseStreamUrlAndHeaders(channel.drmLicenseUrl)
                        val licProps = HashMap(defaultRequestProps).apply {
                            putAll(licInfo.headers)
                            if (!licInfo.cookie.isNullOrEmpty()) {
                                put("Cookie", licInfo.cookie)
                            }
                        }
                        val licDsFactory = OkHttpDataSource.Factory(sharedHttpClient)
                            .setUserAgent(licProps["User-Agent"] ?: userAgent)
                            .setDefaultRequestProperties(licProps)
                        val defaultCb = androidx.media3.exoplayer.drm.HttpMediaDrmCallback(licInfo.cleanUrl, licDsFactory)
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
            resolvedStreamUrl.contains(".mpd", ignoreCase = true) || isDrmProtected -> {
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

        // Apply active video quality constraints (Auto, 1080p, 720p, 480p)
        setVideoQuality(currentQualityMode)

        // Fast zap without rebuilding player instance
        player.setMediaSource(mediaSource, /* resetPosition = */ true)
        player.prepare()
        player.play()
    }

    private fun fetchClearKeyLicense(
        rawLicenseUrl: String,
        requestData: ByteArray?,
        fallbackUa: String,
        fallbackCookie: String?,
        fallbackHeaders: Map<String, String>
    ): ByteArray? {
        val licInfo = parseStreamUrlAndHeaders(rawLicenseUrl)
        val cleanUrl = licInfo.cleanUrl
        val mergedHeaders = mutableMapOf<String, String>()
        for ((k, v) in fallbackHeaders) mergedHeaders[k] = v
        for ((k, v) in licInfo.headers) mergedHeaders[k] = v
        val effectiveUa = licInfo.headers["User-Agent"] ?: fallbackUa
        val effectiveCookie = licInfo.cookie ?: fallbackCookie

        fun buildBaseRequest(): Request.Builder {
            val rb = Request.Builder().url(cleanUrl).header("User-Agent", effectiveUa)
            if (!effectiveCookie.isNullOrEmpty()) rb.header("Cookie", effectiveCookie)
            for ((k, v) in mergedHeaders) {
                if (!k.equals("User-Agent", ignoreCase = true) && !k.equals("Cookie", ignoreCase = true)) {
                    rb.header(k, v)
                }
            }
            return rb
        }

        fun extractKeysPayload(req: Request): ByteArray? {
            return try {
                sharedHttpClient.newCall(req).execute().use { resp ->
                    val bodyStr = resp.body?.string()?.trim() ?: return null
                    if (resp.isSuccessful && bodyStr.startsWith("{") && bodyStr.contains("\"keys\"")) {
                        Log.d(TAG, "ClearKey license acquired from $cleanUrl (HTTP ${resp.code})")
                        return bodyStr.toByteArray(Charsets.UTF_8)
                    }
                    if (resp.isSuccessful && bodyStr.contains(":") && !bodyStr.contains("<") && bodyStr.length in 60..90) {
                        val converted = hexToClearKeyJson(bodyStr)
                        if (converted != null) {
                            Log.d(TAG, "Converted hex ClearKey from $cleanUrl (HTTP ${resp.code})")
                            return converted.toByteArray(Charsets.UTF_8)
                        }
                    }
                    Log.w(TAG, "ClearKey endpoint $cleanUrl HTTP ${resp.code} body lacked valid keys: ${bodyStr.take(120)}")
                    null
                }
            } catch (e: Exception) {
                Log.w(TAG, "ClearKey request failed for $cleanUrl: ${e.message}")
                null
            }
        }

        val challengeStr = if (requestData != null && requestData.isNotEmpty()) {
            String(requestData, Charsets.UTF_8)
        } else {
            "{\"kids\":[]}"
        }

        // 1. POST MediaDrm challenge payload (real KIDs)
        extractKeysPayload(
            buildBaseRequest()
                .post(challengeStr.toRequestBody("application/json".toMediaType()))
                .header("Content-Type", "application/json")
                .build()
        )?.let { return it }

        // 2. Fallback POST with {"kids":[]} if challenge differed
        if (challengeStr != "{\"kids\":[]}") {
            extractKeysPayload(
                buildBaseRequest()
                    .post("{\"kids\":[]}".toRequestBody("application/json".toMediaType()))
                    .header("Content-Type", "application/json")
                    .build()
            )?.let { return it }
        }

        // 3. Fallback GET for GET-only ClearKey servers
        return extractKeysPayload(buildBaseRequest().get().build())
    }

    private fun handlePlaybackError(message: String, httpCode: Int = 0) {
        if (retryCount < maxRetries) {
            retryCount++
            _playbackState.value = PlaybackState.Error(
                message = "Searching signal...",
                isRetrying = true,
                retryAttempt = retryCount
            )
            retryJob?.cancel()
            retryJob = scope.launch {
                val ch = currentChannel ?: return@launch
                val isTokenChannel = ch.streamUrl.contains("token=", ignoreCase = true) ||
                    ch.name.contains("activate", ignoreCase = true)
                val shouldRefreshToken = !hasRefreshedTokenForTune && ch.providerId != 1L && isTokenChannel &&
                    (httpCode == 403 || httpCode == 543 || httpCode == 401 || httpCode == 0)
                delay(if (retryCount == 1 && shouldRefreshToken) 400L else 1200L * retryCount)
                // If an HTTP 401/403/543 or token stream fails on a custom provider, refresh the provider first
                if (shouldRefreshToken) {
                    val handler = tokenRefreshHandler
                    if (handler != null) {
                        hasRefreshedTokenForTune = true
                        Log.d(TAG, "HTTP $httpCode on '${ch.name}' -> refreshing provider playlist for fresh token...")
                        val refreshed = try { handler.invoke(ch) } catch (_: Exception) { null }
                        if (refreshed != null) {
                            Log.d(TAG, "Retrying '${refreshed.name}' with freshly synced stream URL")
                            playChannel(refreshed, isRetry = true)
                            return@launch
                        }
                    }
                }
                Log.d(TAG, "Retrying channel ${ch.name} (Attempt $retryCount/$maxRetries)...")
                playChannel(ch, isRetry = true)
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
        val dm = playerView.resources.displayMetrics
        val screenWidth = dm.widthPixels
        val screenHeight = dm.heightPixels

        when (mode) {
            0 -> { // Auto / Fit (Native broadcast aspect ratio)
                playerView.layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            1 -> { // 16:9 (Widescreen)
                val targetWidth = minOf(screenWidth, (screenHeight * 16) / 9)
                val targetHeight = (targetWidth * 9) / 16
                playerView.layoutParams = FrameLayout.LayoutParams(targetWidth, targetHeight, Gravity.CENTER)
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
            }
            2 -> { // 4:3 (Classic TV Pillarbox)
                val targetWidth = (screenHeight * 4) / 3
                playerView.layoutParams = FrameLayout.LayoutParams(targetWidth, screenHeight, Gravity.CENTER)
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
            }
            3 -> { // Zoom (Crop to fill 100% full screen preserving proportions)
                playerView.layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            }
            4 -> { // Stretch (Fill 100% full screen)
                playerView.layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
            }
            else -> {
                playerView.layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
        }
        playerView.requestLayout()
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

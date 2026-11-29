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
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

@OptIn(UnstableApi::class)
class TVPlayerManager(private val context: Context) {

    companion object {
        private const val TAG = "TVPlayerManager"
        private const val DEFAULT_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
    }

    private var exoPlayer: ExoPlayer? = null
    private var currentChannel: Channel? = null
    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var retryJob: Job? = null
    private var retryCount = 0
    private val maxRetries = 3

    // Shared OkHttpClient with connection pooling to eliminate TLS handshake latency across channels
    private val sharedHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(20, 5, TimeUnit.MINUTES))
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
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

        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)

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

        val player = exoPlayer ?: return

        val streamUri = Uri.parse(channel.streamUrl)
        val userAgent = channel.userAgent ?: DEFAULT_USER_AGENT

        val dataSourceFactory = OkHttpDataSource.Factory(sharedHttpClient)
            .setUserAgent(userAgent)

        val mediaItemBuilder = MediaItem.Builder().setUri(streamUri)

        // Configure DRM if stream requires it (ClearKey, Widevine, PlayReady)
        if (!channel.drmType.isNullOrEmpty() || !channel.drmLicenseUrl.isNullOrEmpty() || !channel.drmKey.isNullOrEmpty()) {
            val typeStr = (channel.drmType ?: "").lowercase()
            val drmUuid = when {
                typeStr.contains("widevine") -> C.WIDEVINE_UUID
                typeStr.contains("playready") -> C.PLAYREADY_UUID
                else -> C.CLEARKEY_UUID
            }

            val drmBuilder = MediaItem.DrmConfiguration.Builder(drmUuid)
            if (!channel.drmLicenseUrl.isNullOrEmpty()) {
                drmBuilder.setLicenseUri(channel.drmLicenseUrl)
            } else if (!channel.drmKey.isNullOrEmpty()) {
                val key = channel.drmKey
                if (key.startsWith("{")) {
                    val base64Json = Base64.encodeToString(key.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                    drmBuilder.setLicenseUri(Uri.parse("data:application/json;base64,$base64Json"))
                }
            }

            val reqHeaders = mutableMapOf<String, String>()
            reqHeaders["User-Agent"] = userAgent
            drmBuilder.setLicenseRequestHeaders(reqHeaders)
            drmBuilder.setMultiSession(true)

            mediaItemBuilder.setDrmConfiguration(drmBuilder.build())
        }

        val mediaItem = mediaItemBuilder.build()

        val mediaSource: MediaSource = when {
            channel.streamUrl.contains(".m3u8", ignoreCase = true) -> {
                HlsMediaSource.Factory(dataSourceFactory)
                    .setAllowChunklessPreparation(true)
                    .createMediaSource(mediaItem)
            }
            channel.streamUrl.contains(".mpd", ignoreCase = true) -> {
                DashMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(mediaItem)
            }
            else -> {
                DefaultMediaSourceFactory(dataSourceFactory)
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

    fun release() {
        retryJob?.cancel()
        exoPlayer?.removeListener(playerListener)
        exoPlayer?.release()
        exoPlayer = null
        currentChannel = null
    }
}

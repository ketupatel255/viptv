package com.viptv.app.player

import android.content.Context
import android.net.Uri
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
        data class Error(val message: String, val isRetrying: Boolean) : PlaybackState()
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

    fun playChannel(channel: Channel) {
        currentChannel = channel
        retryCount = 0
        retryJob?.cancel()

        val player = exoPlayer ?: return

        _playbackState.value = PlaybackState.Buffering
        _videoInfo.value = VideoInfo()

        val streamUri = Uri.parse(channel.streamUrl)
        val userAgent = channel.userAgent ?: DEFAULT_USER_AGENT

        val dataSourceFactory = OkHttpDataSource.Factory(sharedHttpClient)
            .setUserAgent(userAgent)

        val mediaSource: MediaSource = if (channel.streamUrl.contains(".m3u8", ignoreCase = true)) {
            HlsMediaSource.Factory(dataSourceFactory)
                .setAllowChunklessPreparation(true)
                .createMediaSource(MediaItem.fromUri(streamUri))
        } else {
            DefaultMediaSourceFactory(dataSourceFactory)
                .createMediaSource(MediaItem.fromUri(streamUri))
        }

        // Fast zap without rebuilding player instance
        player.setMediaSource(mediaSource, /* resetPosition = */ true)
        player.prepare()
        player.play()
    }

    private fun handlePlaybackError(message: String) {
        if (retryCount < maxRetries) {
            retryCount++
            _playbackState.value = PlaybackState.Error(message, isRetrying = true)
            retryJob?.cancel()
            retryJob = scope.launch {
                delay(1500L * retryCount)
                Log.d(TAG, "Retrying channel ${currentChannel?.name} (Attempt $retryCount/$maxRetries)...")
                currentChannel?.let { playChannel(it) }
            }
        } else {
            _playbackState.value = PlaybackState.Error("Signal lost. Press ▲ / ▼ to zap channel.", isRetrying = false)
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

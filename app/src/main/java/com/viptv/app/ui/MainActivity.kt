package com.viptv.app.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import coil.load
import com.viptv.app.R
import com.viptv.app.VIPTVApplication
import com.viptv.app.data.model.Channel
import com.viptv.app.data.repository.ChannelRepository
import com.viptv.app.databinding.ActivityMainBinding
import com.viptv.app.player.TVPlayerManager
import com.viptv.app.ui.adapter.CategoryTabAdapter
import com.viptv.app.ui.adapter.QuickChannelAdapter
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "VIPTV_MainActivity"
        private const val BANNER_AUTO_HIDE_MS = 4500L
        private const val NUMPAD_DIAL_TIMEOUT_MS = 1200L
        private const val EXIT_DOUBLE_PRESS_MS = 2500L
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: ChannelRepository
    private lateinit var playerManager: TVPlayerManager

    private lateinit var quickChannelAdapter: QuickChannelAdapter
    private var categoryTabAdapter: CategoryTabAdapter? = null

    private var allChannelsList: List<Channel> = emptyList()
    private var filteredChannelsList: List<Channel> = emptyList()
    private var currentChannel: Channel? = null
    private var previousChannelNumber: Int = 101

    private val handler = Handler(Looper.getMainLooper())
    private val numpadBuffer = StringBuilder()

    private var lastBackPressTime = 0L
    private var currentCategory = "All"
    private var isDrawerOpen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val app = application as VIPTVApplication
        repository = app.channelRepository
        playerManager = TVPlayerManager(this)

        initViews()
        initPlayer()
        observeData()

        // Initialize repository data (loads assets/tv.m3u & syncs remote)
        lifecycleScope.launch {
            repository.initializeChannels()
        }
    }

    private fun initViews() {
        // Quick channel RecyclerView
        quickChannelAdapter = QuickChannelAdapter(
            onChannelClick = { channel ->
                tuneToChannel(channel)
                closeQuickGuide()
            },
            onChannelLongClick = { channel ->
                lifecycleScope.launch {
                    repository.toggleFavorite(channel)
                }
            }
        )

        binding.rvQuickChannels.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = quickChannelAdapter
            setHasFixedSize(true)
        }

        // Category Tabs RecyclerView
        binding.rvCategoryTabs.apply {
            layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
        }
    }

    private fun initPlayer() {
        playerManager.initializePlayer(binding.playerView)
        playerManager.setAspectRatio(binding.playerView, repository.getAspectRatioMode())

        // Collect Player states
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    playerManager.playbackState.collectLatest { state ->
                        when (state) {
                            is TVPlayerManager.PlaybackState.Buffering -> {
                                binding.llBuffering.visibility = View.VISIBLE
                                binding.llError.visibility = View.GONE
                            }
                            is TVPlayerManager.PlaybackState.Playing -> {
                                binding.llBuffering.visibility = View.GONE
                                binding.llError.visibility = View.GONE
                            }
                            is TVPlayerManager.PlaybackState.Error -> {
                                binding.llBuffering.visibility = View.GONE
                                binding.llError.visibility = View.VISIBLE
                                binding.tvErrorMessage.text = if (state.isRetrying) {
                                    getString(R.string.stream_error)
                                } else {
                                    state.message
                                }
                            }
                            is TVPlayerManager.PlaybackState.Idle -> {
                                binding.llBuffering.visibility = View.GONE
                                binding.llError.visibility = View.GONE
                            }
                        }
                    }
                }

                // Video info badges (resolution, fps)
                launch {
                    playerManager.videoInfo.collectLatest { info ->
                        if (info.resolutionLabel.isNotEmpty()) {
                            binding.tvBannerResolution.visibility = View.VISIBLE
                            val fpsText = if (info.frameRate > 0) " ${info.frameRate.toInt()}fps" else ""
                            binding.tvBannerResolution.text = "${info.resolutionLabel}$fpsText"
                        } else {
                            binding.tvBannerResolution.visibility = View.GONE
                        }
                    }
                }
            }
        }
    }

    private fun observeData() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Collect All Channels
                launch {
                    repository.allChannels.collectLatest { channels ->
                        allChannelsList = channels
                        if (channels.isNotEmpty()) {
                            filterChannelsByCategory(currentCategory)

                            // If not currently playing, tune to last watched channel
                            if (currentChannel == null) {
                                val lastNum = repository.getLastChannelNumber()
                                val target = channels.find { it.channelNumber == lastNum } ?: channels.first()
                                tuneToChannel(target)
                            }
                        }
                    }
                }

                // Collect Groups for Category Tabs
                launch {
                    repository.distinctGroups.collectLatest { groups ->
                        val allCategories = mutableListOf(
                            getString(R.string.category_all),
                            getString(R.string.category_favorites)
                        )
                        allCategories.addAll(groups)

                        categoryTabAdapter = CategoryTabAdapter(
                            categories = allCategories,
                            selectedIndex = 0,
                            onCategorySelected = { category ->
                                currentCategory = category
                                filterChannelsByCategory(category)
                            }
                        )
                        binding.rvCategoryTabs.adapter = categoryTabAdapter
                    }
                }
            }
        }
    }

    private fun filterChannelsByCategory(category: String) {
        val filtered = when (category) {
            getString(R.string.category_all), "All" -> allChannelsList
            getString(R.string.category_favorites), "Favorites" -> allChannelsList.filter { it.isFavorite }
            else -> allChannelsList.filter { it.group.equals(category, ignoreCase = true) }
        }
        filteredChannelsList = filtered
        quickChannelAdapter.submitList(filtered)
    }

    private fun tuneToChannel(channel: Channel) {
        currentChannel?.let { old ->
            previousChannelNumber = old.channelNumber
        }
        currentChannel = channel
        repository.saveCurrentChannelNumber(channel.channelNumber)

        playerManager.playChannel(channel)
        showBottomBanner(channel)
    }

    private fun showBottomBanner(channel: Channel) {
        handler.removeCallbacks(hideBannerRunnable)

        binding.tvBannerChannelNumber.text = channel.channelNumber.toString()
        binding.tvBannerChannelName.text = channel.name
        binding.tvBannerGroup.text = channel.group

        if (channel.logoUrl.isNotEmpty()) {
            binding.ivBannerLogo.load(channel.logoUrl) {
                crossfade(true)
                placeholder(R.drawable.logo_viptv)
                error(R.drawable.logo_viptv)
            }
        } else {
            binding.ivBannerLogo.setImageResource(R.drawable.logo_viptv)
        }

        binding.llBottomBanner.apply {
            visibility = View.VISIBLE
            alpha = 1.0f
        }

        handler.postDelayed(hideBannerRunnable, BANNER_AUTO_HIDE_MS)
    }

    private val hideBannerRunnable = Runnable {
        binding.llBottomBanner.animate()
            .alpha(0f)
            .setDuration(250)
            .withEndAction {
                binding.llBottomBanner.visibility = View.GONE
            }
            .start()
    }

    // Direct Channel Numpad Tuning (0-9)
    private fun handleNumpadInput(digit: Int) {
        numpadBuffer.append(digit)
        binding.tvNumpadDigits.text = numpadBuffer.toString()
        binding.llNumpadDialer.visibility = View.VISIBLE

        handler.removeCallbacks(numpadDialRunnable)
        handler.postDelayed(numpadDialRunnable, NUMPAD_DIAL_TIMEOUT_MS)
    }

    private val numpadDialRunnable = Runnable {
        val dialedString = numpadBuffer.toString()
        numpadBuffer.setLength(0)
        binding.llNumpadDialer.visibility = View.GONE

        val targetNumber = dialedString.toIntOrNull()
        if (targetNumber != null) {
            val foundChannel = allChannelsList.find { it.channelNumber == targetNumber }
            if (foundChannel != null) {
                tuneToChannel(foundChannel)
            } else {
                Toast.makeText(this, "Channel $targetNumber Not Found", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // Channel Zapping (Next / Previous)
    private fun zapChannel(next: Boolean) {
        if (allChannelsList.isEmpty()) return

        val current = currentChannel
        val currentIndex = allChannelsList.indexOf(current)
        val newIndex = if (next) {
            if (currentIndex + 1 < allChannelsList.size) currentIndex + 1 else 0
        } else {
            if (currentIndex - 1 >= 0) currentIndex - 1 else allChannelsList.size - 1
        }

        tuneToChannel(allChannelsList[newIndex])
    }

    // Last Channel Recall (like physical STB Recall button)
    private fun recallLastChannel() {
        val target = allChannelsList.find { it.channelNumber == previousChannelNumber }
        if (target != null && target != currentChannel) {
            tuneToChannel(target)
        } else {
            // If no previous, toggle bottom banner
            currentChannel?.let { showBottomBanner(it) }
        }
    }

    private fun openQuickGuide() {
        isDrawerOpen = true
        binding.llQuickGuideDrawer.apply {
            visibility = View.VISIBLE
            translationX = -width.toFloat()
            animate().translationX(0f).setDuration(200).start()
        }

        // Focus the currently playing channel in the list
        currentChannel?.let { cur ->
            val idx = filteredChannelsList.indexOf(cur)
            if (idx != -1) {
                binding.rvQuickChannels.scrollToPosition(idx)
                binding.rvQuickChannels.postDelayed({
                    binding.rvQuickChannels.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus()
                }, 150)
            } else {
                binding.rvQuickChannels.requestFocus()
            }
        }
    }

    private fun closeQuickGuide() {
        if (!isDrawerOpen) return
        isDrawerOpen = false
        binding.llQuickGuideDrawer.animate()
            .translationX(-binding.llQuickGuideDrawer.width.toFloat())
            .setDuration(200)
            .withEndAction {
                binding.llQuickGuideDrawer.visibility = View.GONE
            }
            .start()
    }

    // TV Remote Key Event Interceptor
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val keyCode = event.keyCode

            // 1. Direct Number Key Tuning (0-9)
            if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
                val digit = keyCode - KeyEvent.KEYCODE_0
                handleNumpadInput(digit)
                return true
            }
            if (keyCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9) {
                val digit = keyCode - KeyEvent.KEYCODE_NUMPAD_0
                handleNumpadInput(digit)
                return true
            }

            // 2. Channel Up / Down
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_PAGE_UP) {
                zapChannel(next = true)
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN || keyCode == KeyEvent.KEYCODE_PAGE_DOWN) {
                zapChannel(next = false)
                return true
            }

            // 3. D-Pad Handling when Drawer is closed
            if (!isDrawerOpen) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        zapChannel(next = true)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        zapChannel(next = false)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        // Center / OK opens Quick Guide
                        openQuickGuide()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        openQuickGuide()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        // Show bottom banner
                        currentChannel?.let { showBottomBanner(it) }
                        return true
                    }
                    KeyEvent.KEYCODE_INFO -> {
                        currentChannel?.let { showBottomBanner(it) }
                        return true
                    }
                }
            } else {
                // Drawer is open
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && binding.rvQuickChannels.hasFocus()) {
                    // Navigate from channel list to category tabs
                    binding.rvCategoryTabs.requestFocus()
                    return true
                }
            }

            // 4. Back Key
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (isDrawerOpen) {
                    closeQuickGuide()
                    return true
                }
                if (binding.llNumpadDialer.visibility == View.VISIBLE) {
                    numpadBuffer.setLength(0)
                    binding.llNumpadDialer.visibility = View.GONE
                    handler.removeCallbacks(numpadDialRunnable)
                    return true
                }
                if (binding.llBottomBanner.visibility == View.VISIBLE) {
                    handler.removeCallbacks(hideBannerRunnable)
                    hideBannerRunnable.run()
                    return true
                }

                // If banner is hidden, check for Last Channel Recall vs Exit
                val currentTime = System.currentTimeMillis()
                if (currentTime - lastBackPressTime < EXIT_DOUBLE_PRESS_MS) {
                    finish()
                    return true
                } else {
                    lastBackPressTime = currentTime
                    recallLastChannel()
                    Toast.makeText(this, getString(R.string.press_back_again_to_exit), Toast.LENGTH_SHORT).show()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        currentChannel?.let {
            playerManager.reconnect()
        }
    }

    override fun onPause() {
        super.onPause()
        // Save current channel on pause
        currentChannel?.let {
            repository.saveCurrentChannelNumber(it.channelNumber)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        playerManager.release()
    }
}

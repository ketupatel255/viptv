package com.viptv.app.ui

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import coil.load
import com.viptv.app.R
import com.viptv.app.VIPTVApplication
import com.viptv.app.data.model.Channel
import com.viptv.app.data.model.Provider
import com.viptv.app.data.repository.ChannelRepository
import com.viptv.app.databinding.ActivityMainBinding
import com.viptv.app.player.TVPlayerManager
import com.viptv.app.ui.adapter.CategoryItem
import com.viptv.app.ui.adapter.CategoryTabAdapter
import com.viptv.app.ui.adapter.ProviderAdapter
import com.viptv.app.ui.adapter.QuickChannelAdapter
import com.viptv.app.update.OTAUpdateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "VIPTV_MainActivity"
        private const val SPLASH_DURATION_MS = 3000L
        private const val BANNER_AUTO_HIDE_MS = 5000L
        private const val NUMPAD_DIAL_TIMEOUT_MS = 1200L
        const val CATEGORY_SETTINGS = "⚙️ Settings"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: ChannelRepository
    private lateinit var playerManager: TVPlayerManager

    private lateinit var quickChannelAdapter: QuickChannelAdapter
    private var categoryTabAdapter: CategoryTabAdapter? = null
    private lateinit var providerAdapter: ProviderAdapter

    private var allChannelsList: List<Channel> = emptyList()
    private var filteredChannelsList: List<Channel> = emptyList()
    private var currentChannel: Channel? = null
    private var previousChannelNumber: Int = 101

    private val handler = Handler(Looper.getMainLooper())
    private val numpadBuffer = StringBuilder()

    private var currentCategory = "All"
    private var isSplashShowing = true
    private var isDrawerOpen = false
    private var isExitDialogShown = false
    private var isSettingsDialogShown = false
    private var isProvidersOverlayShown = false
    private var isAddEditOverlayShown = false
    private var isAboutOverlayShown = false
    private var editingProvider: Provider? = null
    private var isUpdateDialogShown = false
    private lateinit var updateManager: OTAUpdateManager
    private var activeUpdateInfo: OTAUpdateManager.UpdateInfo? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            splashScreen.setOnExitAnimationListener { splashScreenView ->
                splashScreenView.remove()
            }
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val app = application as VIPTVApplication
        repository = app.channelRepository
        playerManager = TVPlayerManager(this)

        initViews()
        initPlayer()
        initExitDialog()
        initSettingsDialog()
        initProvidersDialog()
        initUpdateDialog()
        setupBackPressHandler()
        observeData()
        startSplashSequence()

        // Initialize repository data (loads persistent cached M3U / assets & syncs remote)
        lifecycleScope.launch {
            repository.initializeChannels()
        }

        // Periodic 15-minute background auto-refresh for all enabled providers & DRM keys
        lifecycleScope.launch {
            while (isActive) {
                delay(15 * 60 * 1000L) // 15 minutes
                try {
                    Log.d(TAG, "Executing scheduled 15-minute background multi-provider auto-refresh...")
                    repository.syncAllEnabledProviders()
                } catch (e: Exception) {
                    Log.w(TAG, "15-minute auto-refresh encountered non-critical error: ${e.message}")
                }
            }
        }

        // Automatic OTA Update Check on Startup (checks GitHub repository after splash)
        lifecycleScope.launch {
            try {
                delay(4000L)
                val update = updateManager.checkForUpdate()
                if (update != null && !isFinishing && !isDestroyed) {
                    showUpdateDialog(update)
                }
            } catch (e: Exception) {
                Log.e(TAG, "OTA startup check error: ${e.message}")
            }
        }
    }

    private fun startSplashSequence() {
        isSplashShowing = true
        binding.flSplashOverlay.visibility = View.VISIBLE
        binding.flSplashOverlay.alpha = 1f
        binding.flSplashOverlay.requestFocus()

        binding.ivSplashLogo.apply {
            alpha = 0f
            scaleX = 0.95f
            scaleY = 0.95f
            animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(420L)
                .start()
        }

        lifecycleScope.launch {
            delay(SPLASH_DURATION_MS)
            if (!isFinishing && !isDestroyed) {
                finishSplashSequence()
            }
        }
    }

    private fun finishSplashSequence() {
        if (!isSplashShowing) return
        isSplashShowing = false

        if (allChannelsList.isNotEmpty()) {
            binding.flNoSignalOverlay.visibility = View.GONE
            binding.btnErrorOpenSettings.visibility = View.GONE
            if (currentChannel == null) {
                val lastNum = repository.getLastChannelNumber()
                val target = allChannelsList.find { it.channelNumber == lastNum } ?: allChannelsList.first()
                currentCategory = target.group.ifEmpty { "All" }
                tuneToChannel(target)
            }
            filterChannelsByCategory(currentCategory)
        } else {
            showNoChannelsOverlay()
        }

        binding.flSplashOverlay.animate()
            .alpha(0f)
            .setDuration(320L)
            .withEndAction {
                binding.flSplashOverlay.visibility = View.GONE
            }
            .start()
    }

    private fun initViews() {
        // Right Column: Quick Channels RecyclerView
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

        // Left Column: Vertical Category RecyclerView
        binding.rvCategoryTabs.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            setHasFixedSize(true)
        }

        // Glass Guide Filter Pill (Image 2 style)
        binding.btnGuideFilterPill.setOnClickListener {
            currentCategory = "All"
            filterChannelsByCategory("All")
            categoryTabAdapter?.setSelectedCategory("All")
            binding.rvQuickChannels.requestFocus()
        }
    }

    private fun initPlayer() {
        playerManager.initializePlayer(binding.playerView, repository.getBufferMode())
        playerManager.setVideoQuality(repository.getVideoQualityMode())
        playerManager.setAspectRatio(binding.playerView, repository.getAspectRatioMode())
        playerManager.setTokenRefreshHandler { channel ->
            repository.refreshChannelFromProvider(channel)
        }

        // Collect Player states
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    playerManager.playbackState.collectLatest { state ->
                        when (state) {
                            is TVPlayerManager.PlaybackState.Buffering -> {
                                binding.pbBannerBuffering.visibility = View.VISIBLE
                                binding.tvBannerError.visibility = View.GONE
                            }
                            is TVPlayerManager.PlaybackState.Playing -> {
                                binding.pbBannerBuffering.visibility = View.GONE
                                binding.tvBannerError.visibility = View.GONE
                                binding.flNoSignalOverlay.visibility = View.GONE
                                playerManager.setAspectRatio(binding.playerView, repository.getAspectRatioMode())
                            }
                            is TVPlayerManager.PlaybackState.Error -> {
                                binding.pbBannerBuffering.visibility = View.GONE
                                binding.tvBannerError.visibility = View.VISIBLE
                                binding.tvBannerError.text = if (state.isRetrying) "Signal searching..." else state.message

                                // Fullscreen Broadcast Error Overlay
                                currentChannel?.let { ch ->
                                    binding.tvErrorChannelNumber.text = ch.channelNumber.toString()
                                    binding.tvErrorChannelName.text = ch.name
                                }
                                binding.tvErrorWarningTitle.text = "⚠️ NO SIGNAL"
                                binding.tvErrorRetryStatus.text = if (state.isRetrying) {
                                    "Searching for broadcast signal (Attempt ${state.retryAttempt}/3)..."
                                } else {
                                    "Stream offline or DRM license required."
                                }
                                binding.tvErrorDescription.text = state.message
                                binding.btnErrorOpenSettings.visibility = if (allChannelsList.isEmpty()) View.VISIBLE else View.GONE
                                binding.flNoSignalOverlay.visibility = View.VISIBLE

                                showBottomBanner(currentChannel ?: return@collectLatest)
                            }
                            is TVPlayerManager.PlaybackState.Idle -> {
                                binding.pbBannerBuffering.visibility = View.GONE
                                binding.tvBannerError.visibility = View.GONE
                                binding.flNoSignalOverlay.visibility = View.GONE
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

    private fun setupBackPressHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackAction()
            }
        })
    }

    private fun handleBackAction() {
        if (isSplashShowing) return
        if (isAboutOverlayShown) {
            hideAboutDialog()
            return
        }
        if (isAddEditOverlayShown) {
            hideAddEditProviderDialog()
            return
        }
        if (isProvidersOverlayShown) {
            hideProvidersDialog()
            showSettingsDialog()
            return
        }
        if (isUpdateDialogShown) {
            if (activeUpdateInfo?.mandatory != true) {
                hideUpdateDialog()
            }
            return
        }
        if (isExitDialogShown) {
            hideExitDialog()
            return
        }
        if (isSettingsDialogShown) {
            hideSettingsDialog()
            return
        }
        if (isDrawerOpen) {
            closeQuickGuide()
            return
        }
        if (binding.llNumpadDialer.visibility == View.VISIBLE) {
            numpadBuffer.setLength(0)
            binding.llNumpadDialer.visibility = View.GONE
            handler.removeCallbacks(numpadDialRunnable)
            return
        }
        if (binding.llBottomBanner.visibility == View.VISIBLE) {
            handler.removeCallbacks(hideBannerRunnable)
            hideBannerRunnable.run()
            return
        }

        // If nothing else is open, show the STB Exit Confirmation Dialog!
        showExitDialog()
    }

    private fun initExitDialog() {
        binding.btnExitNo.setOnClickListener {
            hideExitDialog()
        }

        binding.btnExitYes.setOnClickListener {
            finishAffinity()
        }
    }

    private fun showExitDialog() {
        if (isSettingsDialogShown) hideSettingsDialog()
        if (isDrawerOpen) closeQuickGuide()

        isExitDialogShown = true
        binding.flExitDialogOverlay.apply {
            alpha = 0f
            visibility = View.VISIBLE
            animate().alpha(1f).setDuration(160).start()
        }
        binding.btnExitNo.postDelayed({
            binding.btnExitNo.requestFocus()
        }, 100)
    }

    private fun hideExitDialog() {
        if (!isExitDialogShown) return
        isExitDialogShown = false
        binding.flExitDialogOverlay.animate()
            .alpha(0f)
            .setDuration(140)
            .withEndAction {
                binding.flExitDialogOverlay.visibility = View.GONE
            }
            .start()
    }

    // --- STB Settings Dialog ---
    private fun initSettingsDialog() {
        updateSettingsUI()

        // Error overlay direct settings button
        binding.btnErrorOpenSettings.setOnClickListener {
            showSettingsDialog()
        }

        // 1. Aspect Ratio toggle button (Cycles 5 modes: Auto, 16:9, 4:3, Zoom, Stretch)
        binding.btnSettingAspectRatio.setOnClickListener {
            val currentMode = repository.getAspectRatioMode()
            val nextMode = (currentMode + 1) % 5
            repository.setAspectRatioMode(nextMode)
            playerManager.setAspectRatio(binding.playerView, nextMode)
            updateSettingsUI()
        }

        // 2. Video Quality & Bitrate toggle button (Auto, 1080p, 720p, Data Saver 480p)
        binding.btnSettingVideoQuality.setOnClickListener {
            val currentMode = repository.getVideoQualityMode()
            val nextMode = (currentMode + 1) % 4
            repository.setVideoQualityMode(nextMode)
            playerManager.setVideoQuality(nextMode)
            updateSettingsUI()
            val names = arrayOf("Auto (Adaptive)", "1080p Full HD", "720p HD", "Data Saver (480p)")
            Toast.makeText(this, "Quality: ${names[nextMode]}", Toast.LENGTH_SHORT).show()
        }

        // 3. Buffer & Fast Zapping Tuning toggle button (Ultra-Fast <300ms, Balanced, High Stability)
        binding.btnSettingBufferMode.setOnClickListener {
            val currentMode = repository.getBufferMode()
            val nextMode = (currentMode + 1) % 3
            repository.setBufferMode(nextMode)
            playerManager.setBufferMode(binding.playerView, nextMode)
            updateSettingsUI()
            val names = arrayOf("Ultra-Fast (< 300ms)", "Balanced (Standard)", "High Stability")
            Toast.makeText(this, "Buffer Mode: ${names[nextMode]}", Toast.LENGTH_SHORT).show()
        }

        // 4. Auto-Boot toggle button
        binding.btnSettingAutoBoot.setOnClickListener {
            val enabled = !repository.isAutoBootEnabled()
            repository.setAutoBootEnabled(enabled)
            updateSettingsUI()
        }

        // 5. Manage Playlists & Providers (OTT Navigator Style)
        binding.btnSettingManageProviders.setOnClickListener {
            hideSettingsDialog()
            showProvidersDialog()
        }

        // 6. Force Sync All Active Playlists button
        binding.btnSettingSyncPlaylist.setOnClickListener {
            binding.btnSettingSyncPlaylist.text = "Syncing..."
            binding.btnSettingSyncPlaylist.isEnabled = false
            lifecycleScope.launch {
                repository.syncAllEnabledProviders()
                binding.btnSettingSyncPlaylist.text = "✅ Updated!"
                binding.btnSettingSyncPlaylist.isEnabled = true
                Toast.makeText(this@MainActivity, "All active playlists updated!", Toast.LENGTH_SHORT).show()
                handler.postDelayed({
                    updateSettingsUI()
                }, 1500)
            }
        }

        // 7. Check for System OTA Update
        binding.btnSettingCheckUpdate.setOnClickListener {
            binding.btnSettingCheckUpdate.text = "Checking..."
            binding.btnSettingCheckUpdate.isEnabled = false
            lifecycleScope.launch {
                val update = updateManager.checkForUpdate()
                binding.btnSettingCheckUpdate.isEnabled = true
                binding.btnSettingCheckUpdate.text = "⚡ Check Update"
                if (update != null) {
                    hideSettingsDialog()
                    showUpdateDialog(update)
                } else {
                    val (vName, _) = updateManager.getCurrentAppVersion()
                    Toast.makeText(this@MainActivity, "VIPTV is up to date (v$vName)", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // 8. About App button (Ketu Tech)
        binding.btnSettingAbout.setOnClickListener {
            showAboutDialog()
        }

        binding.btnAboutClose.setOnClickListener {
            hideAboutDialog()
        }

        // Close Settings button
        binding.btnSettingClose.setOnClickListener {
            hideSettingsDialog()
        }
    }

    private fun updateSettingsUI() {
        val aspectNames = arrayOf("Auto / Fit", "16:9 (Wide)", "4:3 (Classic)", "Zoom (Crop)", "Stretch (Full)")
        binding.btnSettingAspectRatio.text = aspectNames.getOrElse(repository.getAspectRatioMode()) { "Auto / Fit" }

        val qualityNames = arrayOf("Auto (Adaptive)", "1080p Full HD", "720p HD", "Data Saver (480p)")
        binding.btnSettingVideoQuality.text = qualityNames.getOrElse(repository.getVideoQualityMode()) { "Auto (Adaptive)" }

        val bufferNames = arrayOf("Ultra-Fast (< 300ms)", "Balanced (Standard)", "High Stability")
        binding.btnSettingBufferMode.text = bufferNames.getOrElse(repository.getBufferMode()) { "Ultra-Fast (< 300ms)" }

        val bootEnabled = repository.isAutoBootEnabled()
        binding.btnSettingAutoBoot.text = if (bootEnabled) "ENABLED" else "DISABLED"
        binding.btnSettingAutoBoot.setTextColor(getColor(if (bootEnabled) R.color.stb_cyan else R.color.stb_text_secondary))

        binding.btnSettingSyncPlaylist.text = "🔄 Sync Now"
        binding.btnSettingCheckUpdate.text = "⚡ Check Update"
    }

    private fun showAboutDialog() {
        isAboutOverlayShown = true
        val (vName, _) = updateManager.getCurrentAppVersion()
        binding.tvAboutVersion.text = "v$vName (Official Release)"
        binding.flAboutOverlay.apply {
            alpha = 0f
            visibility = View.VISIBLE
            animate().alpha(1f).setDuration(160).start()
        }
        binding.btnAboutClose.postDelayed({
            binding.btnAboutClose.requestFocus()
        }, 100)
    }

    private fun hideAboutDialog() {
        if (!isAboutOverlayShown) return
        isAboutOverlayShown = false
        binding.flAboutOverlay.animate()
            .alpha(0f)
            .setDuration(140)
            .withEndAction {
                binding.flAboutOverlay.visibility = View.GONE
            }
            .start()
        binding.btnSettingAbout.requestFocus()
    }

    private fun showSettingsDialog() {
        if (isDrawerOpen) closeQuickGuide()
        if (isExitDialogShown) hideExitDialog()
        if (isUpdateDialogShown) hideUpdateDialog()
        if (isAboutOverlayShown) hideAboutDialog()

        isSettingsDialogShown = true
        updateSettingsUI()
        binding.flSettingsOverlay.apply {
            alpha = 0f
            visibility = View.VISIBLE
            animate().alpha(1f).setDuration(160).start()
        }
        binding.btnSettingAspectRatio.postDelayed({
            binding.btnSettingAspectRatio.requestFocus()
        }, 100)
    }

    private fun hideSettingsDialog() {
        if (!isSettingsDialogShown) return
        isSettingsDialogShown = false
        binding.flSettingsOverlay.animate()
            .alpha(0f)
            .setDuration(140)
            .withEndAction {
                binding.flSettingsOverlay.visibility = View.GONE
            }
            .start()
    }

    // --- Provider Management (OTT Navigator Style) ---

    private fun initProvidersDialog() {
        providerAdapter = ProviderAdapter(
            onToggle = { provider ->
                lifecycleScope.launch {
                    val newEnabled = !provider.isEnabled
                    repository.toggleProvider(provider.id, newEnabled)
                    Toast.makeText(this@MainActivity, "${provider.name}: ${if (newEnabled) "ENABLED" else "DISABLED"}", Toast.LENGTH_SHORT).show()
                }
            },
            onSync = { provider ->
                lifecycleScope.launch {
                    Toast.makeText(this@MainActivity, "Syncing ${provider.name}...", Toast.LENGTH_SHORT).show()
                    repository.syncProvider(provider)
                    Toast.makeText(this@MainActivity, "Sync complete: ${provider.name}", Toast.LENGTH_SHORT).show()
                }
            },
            onEdit = { provider ->
                showAddEditProviderDialog(provider)
            },
            onDelete = { provider ->
                showDeleteProviderConfirmation(provider)
            }
        )

        binding.rvProviders.layoutManager = LinearLayoutManager(this)
        binding.rvProviders.adapter = providerAdapter

        binding.btnAddProvider.setOnClickListener {
            showAddEditProviderDialog(null)
        }

        binding.btnCloseProviders.setOnClickListener {
            hideProvidersDialog()
            showSettingsDialog()
        }

        // Add / Edit Dialog Actions
        binding.btnCancelAddEditProvider.setOnClickListener {
            hideAddEditProviderDialog()
        }

        binding.btnSaveAddEditProvider.setOnClickListener {
            saveProviderInput()
        }
    }

    private fun showProvidersDialog() {
        if (isDrawerOpen) closeQuickGuide()
        if (isExitDialogShown) hideExitDialog()
        if (isSettingsDialogShown) hideSettingsDialog()
        if (isUpdateDialogShown) hideUpdateDialog()

        isProvidersOverlayShown = true
        binding.flProvidersOverlay.apply {
            alpha = 0f
            visibility = View.VISIBLE
            animate().alpha(1f).setDuration(160).start()
        }
        binding.btnAddProvider.postDelayed({
            binding.btnAddProvider.requestFocus()
        }, 100)
    }

    private fun hideProvidersDialog() {
        if (!isProvidersOverlayShown) return
        isProvidersOverlayShown = false
        binding.flProvidersOverlay.animate()
            .alpha(0f)
            .setDuration(140)
            .withEndAction {
                binding.flProvidersOverlay.visibility = View.GONE
            }
            .start()
    }

    private fun showAddEditProviderDialog(provider: Provider?) {
        if (provider?.isMain == true || provider?.m3uUrl == ChannelRepository.DEFAULT_M3U_URL || provider?.m3uUrl?.contains("ketupatel255", ignoreCase = true) == true) {
            Toast.makeText(this, "Main built-in provider cannot be edited", Toast.LENGTH_SHORT).show()
            return
        }
        editingProvider = provider
        isAddEditOverlayShown = true

        if (provider != null) {
            binding.tvAddEditProviderTitle.text = "Edit Provider"
            binding.etProviderNameInput.setText(provider.name)
            binding.etProviderM3uInput.setText(provider.m3uUrl)
            binding.etProviderEpgInput.setText(provider.epgUrl ?: "")
        } else {
            binding.tvAddEditProviderTitle.text = "Add New Provider"
            binding.etProviderNameInput.setText("")
            binding.etProviderM3uInput.setText("")
            binding.etProviderEpgInput.setText("")
        }

        binding.flAddEditProviderOverlay.apply {
            alpha = 0f
            visibility = View.VISIBLE
            animate().alpha(1f).setDuration(160).start()
        }
        binding.etProviderNameInput.postDelayed({
            binding.etProviderNameInput.requestFocus()
        }, 100)
    }

    private fun hideAddEditProviderDialog() {
        if (!isAddEditOverlayShown) return
        isAddEditOverlayShown = false
        binding.flAddEditProviderOverlay.animate()
            .alpha(0f)
            .setDuration(140)
            .withEndAction {
                binding.flAddEditProviderOverlay.visibility = View.GONE
            }
            .start()
    }

    private fun saveProviderInput() {
        val name = binding.etProviderNameInput.text.toString().trim()
        val m3u = binding.etProviderM3uInput.text.toString().trim()
        val epg = binding.etProviderEpgInput.text.toString().trim().ifEmpty { null }

        if (name.isEmpty()) {
            Toast.makeText(this, "Please enter a provider name", Toast.LENGTH_SHORT).show()
            binding.etProviderNameInput.requestFocus()
            return
        }

        if (m3u.isEmpty() || (!m3u.startsWith("http://") && !m3u.startsWith("https://"))) {
            Toast.makeText(this, "Please enter a valid HTTP/HTTPS M3U URL", Toast.LENGTH_SHORT).show()
            binding.etProviderM3uInput.requestFocus()
            return
        }

        val current = editingProvider
        lifecycleScope.launch {
            if (current != null) {
                repository.updateCustomProvider(current.id, name, m3u, epg)
                Toast.makeText(this@MainActivity, "Provider updated & syncing: $name", Toast.LENGTH_SHORT).show()
            } else {
                repository.addCustomProvider(name, m3u, epg)
                Toast.makeText(this@MainActivity, "Provider added & syncing: $name", Toast.LENGTH_SHORT).show()
            }
            hideAddEditProviderDialog()
        }
    }

    private fun showDeleteProviderConfirmation(provider: Provider) {
        if (provider.isMain || provider.m3uUrl == ChannelRepository.DEFAULT_M3U_URL || provider.m3uUrl.contains("ketupatel255", ignoreCase = true)) {
            Toast.makeText(this, "Main VIPTV provider cannot be deleted", Toast.LENGTH_SHORT).show()
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Delete Provider")
            .setMessage("Are you sure you want to remove '${provider.name}' and all its channels?")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch {
                    repository.deleteCustomProvider(provider.id)
                    Toast.makeText(this@MainActivity, "Deleted: ${provider.name}", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // --- STB OTA Update Dialog ---
    private fun initUpdateDialog() {
        updateManager = OTAUpdateManager(this)

        binding.btnUpdateLater.setOnClickListener {
            hideUpdateDialog()
        }

        binding.btnUpdateNow.setOnClickListener {
            val update = activeUpdateInfo ?: return@setOnClickListener
            startApkDownload(update)
        }
    }

    private fun showUpdateDialog(update: OTAUpdateManager.UpdateInfo) {
        if (isDrawerOpen) closeQuickGuide()
        if (isExitDialogShown) hideExitDialog()
        if (isSettingsDialogShown) hideSettingsDialog()

        activeUpdateInfo = update
        isUpdateDialogShown = true

        binding.tvUpdateVersionBadge.text = "v${update.currentVersionName} ➔ v${update.versionName} Available"
        binding.tvUpdateChangelog.text = update.releaseNotes

        binding.llUpdateProgress.visibility = View.GONE
        binding.llUpdateButtons.visibility = View.VISIBLE
        binding.btnUpdateNow.isEnabled = true
        binding.btnUpdateNow.text = "⚡ Update Now"
        binding.btnUpdateLater.visibility = if (update.mandatory) View.GONE else View.VISIBLE

        binding.flUpdateDialogOverlay.apply {
            alpha = 0f
            visibility = View.VISIBLE
            animate().alpha(1f).setDuration(160).start()
        }
        binding.btnUpdateNow.postDelayed({
            binding.btnUpdateNow.requestFocus()
        }, 100)
    }

    private fun hideUpdateDialog() {
        if (!isUpdateDialogShown) return
        isUpdateDialogShown = false
        binding.flUpdateDialogOverlay.animate()
            .alpha(0f)
            .setDuration(140)
            .withEndAction {
                binding.flUpdateDialogOverlay.visibility = View.GONE
            }
            .start()
    }

    private fun startApkDownload(update: OTAUpdateManager.UpdateInfo) {
        binding.btnUpdateNow.isEnabled = false
        binding.btnUpdateLater.isEnabled = false
        binding.llUpdateProgress.visibility = View.VISIBLE
        binding.pbUpdateDownload.progress = 0
        binding.tvUpdateProgressStatus.text = "Connecting to GitHub..."

        lifecycleScope.launch {
            val downloadedFile = updateManager.downloadUpdate(
                apkUrl = update.apkUrl,
                onProgress = { percent, downloadedMB, totalMB ->
                    binding.pbUpdateDownload.progress = percent
                    binding.tvUpdateProgressStatus.text = "Downloading: $percent% (${String.format(Locale.US, "%.1f", downloadedMB)} MB / ${String.format(Locale.US, "%.1f", totalMB)} MB)"
                }
            )

            if (downloadedFile != null && downloadedFile.exists()) {
                binding.tvUpdateProgressStatus.text = "Download complete! Opening system installer..."
                updateManager.installApk(downloadedFile)
            } else {
                binding.btnUpdateNow.isEnabled = true
                binding.btnUpdateLater.isEnabled = true
                binding.tvUpdateProgressStatus.text = "Download failed. Please check network and retry."
            }
        }
    }

    private fun observeData() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Collect All Channels from Active Providers
                launch {
                    repository.allChannels.collectLatest { channels ->
                        allChannelsList = channels
                        binding.tvTotalChannelsBadge.text = "${channels.size} CH"

                        if (channels.isNotEmpty()) {
                            binding.flNoSignalOverlay.visibility = View.GONE
                            binding.btnErrorOpenSettings.visibility = View.GONE
                            buildCategories(channels)

                            if (!isSplashShowing) {
                                // If not currently playing, tune to last watched channel
                                if (currentChannel == null) {
                                    val lastNum = repository.getLastChannelNumber()
                                    val target = channels.find { it.channelNumber == lastNum } ?: channels.first()
                                    currentCategory = target.group.ifEmpty { "All" }
                                    tuneToChannel(target)
                                } else {
                                    val cur = currentChannel!!
                                    val matching = channels.find { it.id == cur.id }
                                        ?: channels.find { it.channelNumber == cur.channelNumber && it.providerId == cur.providerId }
                                        ?: channels.find { it.name == cur.name && it.providerId == cur.providerId }
                                    if (matching != null) {
                                        currentChannel = matching
                                    } else {
                                        // Provider was disabled or channel removed; switch to first available channel
                                        tuneToChannel(channels.first())
                                    }
                                }
                                filterChannelsByCategory(currentCategory)
                            }
                        } else {
                            // All providers disabled or no channels loaded
                            currentChannel = null
                            playerManager.stop()
                            buildCategories(emptyList()) // Keep Categories & Settings accessible!
                            quickChannelAdapter.submitList(emptyList())
                            if (!isSplashShowing) {
                                showNoChannelsOverlay()
                            }
                        }
                    }
                }

                // Collect Providers (OTT Navigator Style)
                launch {
                    repository.allProviders.collectLatest { providers ->
                        providerAdapter.submitList(providers)
                        val activeCount = providers.count { it.isEnabled }
                        binding.btnSettingManageProviders.text = "📡 Manage ($activeCount Active)"
                    }
                }
            }
        }
    }

    private fun showNoChannelsOverlay() {
        binding.flNoSignalOverlay.visibility = View.VISIBLE
        binding.tvErrorChannelNumber.text = "VIP"
        binding.tvErrorChannelName.text = "No Channels"
        binding.tvErrorWarningTitle.text = "⚠️ NO CHANNELS AVAILABLE OR ALL DISABLED"
        binding.tvErrorDescription.text = "All playlist providers are disabled or no channels loaded.\nPress [OK] or click below to open Settings and manage providers."
        binding.tvErrorRetryStatus.text = "Press OK to open Settings & Playlists"
        binding.btnErrorOpenSettings.visibility = View.VISIBLE
        binding.btnErrorOpenSettings.requestFocus()
    }

    private fun buildCategories(channels: List<Channel>) {
        val groups = channels.map { it.group }.filter { it.isNotEmpty() }.distinct().sorted()

        val categoryItems = mutableListOf<CategoryItem>()
        // All Channels
        categoryItems.add(CategoryItem("All", channels.size))

        // Favorites
        val favCount = channels.count { it.isFavorite }
        categoryItems.add(CategoryItem("Favorites", favCount))

        // Dynamic categories from playlist
        for (g in groups) {
            val count = channels.count { it.group.equals(g, ignoreCase = true) }
            categoryItems.add(CategoryItem(g, count))
        }

        // Add Settings option to the list
        categoryItems.add(CategoryItem(CATEGORY_SETTINGS, 0))

        if (categoryTabAdapter == null) {
            categoryTabAdapter = CategoryTabAdapter(
                categories = categoryItems,
                selectedIndex = 0,
                onCategoryFocused = { item ->
                    if (item.name != CATEGORY_SETTINGS) {
                        currentCategory = item.name
                        filterChannelsByCategory(item.name)
                    }
                },
                onCategoryClicked = { item ->
                    if (item.name == CATEGORY_SETTINGS) {
                        showSettingsDialog()
                    } else {
                        // Focus channels list on the right
                        val targetIdx = currentChannel?.let { filteredChannelsList.indexOf(it) }?.takeIf { it != -1 } ?: 0
                        binding.rvQuickChannels.scrollToPosition(targetIdx)
                        binding.rvQuickChannels.post {
                            if (isFinishing || isDestroyed) return@post
                            val vh = binding.rvQuickChannels.findViewHolderForAdapterPosition(targetIdx)
                                ?: binding.rvQuickChannels.findViewHolderForAdapterPosition(0)
                            vh?.itemView?.requestFocus() ?: binding.rvQuickChannels.requestFocus()
                        }
                    }
                }
            )
            binding.rvCategoryTabs.adapter = categoryTabAdapter
        } else {
            categoryTabAdapter?.updateCategories(categoryItems)
        }
    }

    private val epgTimeFormat = SimpleDateFormat("hh:mm a", Locale.US)
    private fun formatEpgTime(timeMillis: Long): String {
        return epgTimeFormat.format(Date(timeMillis)).lowercase(Locale.US)
    }

    private fun filterChannelsByCategory(category: String) {
        val filtered = when (category) {
            "All" -> allChannelsList
            "Favorites" -> allChannelsList.filter { it.isFavorite }
            CATEGORY_SETTINGS -> emptyList()
            else -> allChannelsList.filter { it.group.equals(category, ignoreCase = true) }
        }
        filteredChannelsList = filtered
        quickChannelAdapter.submitList(filtered)
        binding.tvActiveCategoryTitle.text = "${category.uppercase()} (${filtered.size})"
        updateGuideEpg(filtered)
    }

    private fun updateGuideEpg(channels: List<Channel>) {
        if (channels.isEmpty()) return
        lifecycleScope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val progMap = mutableMapOf<Int, String>()
            for (ch in channels) {
                val prog = repository.getCurrentProgram(ch, now)
                if (prog != null) {
                    val timeStr = "${formatEpgTime(prog.startTime)} - ${formatEpgTime(prog.endTime)}"
                    progMap[ch.channelNumber] = "${prog.title} ($timeStr)"
                }
            }
            if (progMap.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    quickChannelAdapter.setPrograms(progMap)
                }
            }
        }
    }

    private fun tuneToChannel(channel: Channel) {
        currentChannel?.let { old ->
            previousChannelNumber = old.channelNumber
        }
        currentChannel = channel
        currentCategory = channel.group.ifEmpty { "All" }
        repository.saveCurrentChannelNumber(channel.channelNumber)

        binding.flNoSignalOverlay.visibility = View.GONE
        playerManager.playChannel(channel)
        showBottomBanner(channel)
    }

    private fun showBottomBanner(channel: Channel) {
        handler.removeCallbacks(hideBannerRunnable)

        binding.tvBannerChannelNumber.text = channel.channelNumber.toString()
        binding.tvBannerChannelName.text = channel.name
        binding.tvBannerGroup.text = channel.group.ifEmpty { "General" }

        // Load channel logo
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

        // Fetch Real Live EPG Schedule from Room Database
        lifecycleScope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val currentProg = repository.getCurrentProgram(channel, now)
            val nextProg = repository.getNextProgram(channel, now)

            withContext(Dispatchers.Main) {
                if (currentChannel?.id != channel.id) return@withContext

                if (currentProg != null) {
                    binding.tvNowProgram.text = currentProg.title
                    val startStr = formatEpgTime(currentProg.startTime)
                    val endStr = formatEpgTime(currentProg.endTime)
                    binding.tvNowTimeSlot.text = "$startStr - $endStr"

                    val totalDuration = (currentProg.endTime - currentProg.startTime).coerceAtLeast(1)
                    val elapsed = (now - currentProg.startTime).coerceIn(0, totalDuration)
                    val progressPercent = ((elapsed * 100) / totalDuration).toInt()
                    binding.pbProgramProgress.max = 100
                    binding.pbProgramProgress.progress = progressPercent
                } else {
                    applyFallbackNowProgram(channel)
                }

                if (nextProg != null) {
                    binding.tvNextProgram.text = nextProg.title
                    val nextStartStr = formatEpgTime(nextProg.startTime)
                    val nextEndStr = formatEpgTime(nextProg.endTime)
                    binding.tvNextTimeSlot.text = "$nextStartStr - $nextEndStr"
                } else if (currentProg == null) {
                    applyFallbackNextProgram(channel)
                }
            }
        }

        handler.postDelayed(hideBannerRunnable, BANNER_AUTO_HIDE_MS)
    }

    private fun applyFallbackNowProgram(channel: Channel) {
        val cal = Calendar.getInstance()
        val minute = cal.get(Calendar.MINUTE)
        binding.pbProgramProgress.max = 60
        binding.pbProgramProgress.progress = minute

        val curHour = cal.get(Calendar.HOUR)
        val amPm = if (cal.get(Calendar.AM_PM) == Calendar.AM) "am" else "pm"
        val startHourStr = String.format(Locale.US, "%02d:00 %s", if (curHour == 0) 12 else curHour, amPm)
        val nextHour = (curHour + 1).let { if (it > 12) it - 12 else if (it == 0) 12 else it }
        val nextAmPm = if (cal.get(Calendar.HOUR_OF_DAY) + 1 in 12..23) "pm" else "am"
        val endHourStr = String.format(Locale.US, "%02d:00 %s", nextHour, nextAmPm)
        binding.tvNowTimeSlot.text = "$startHourStr - $endHourStr"

        val lower = channel.name.lowercase(Locale.ROOT)
        binding.tvNowProgram.text = when {
            lower.contains("star plus") -> "Anupamaa Live Special"
            lower.contains("beats") || lower.contains("music") || lower.contains("9x") -> "Happy Hours Nonstop Hits"
            lower.contains("news") || lower.contains("tak") || lower.contains("bharat") -> "Desh Ki Badi Khabrein Live"
            lower.contains("cinema") || lower.contains("movie") || lower.contains("gold") -> "Blockbuster Premiere"
            else -> "${channel.name} Live Transmission"
        }
    }

    private fun applyFallbackNextProgram(channel: Channel) {
        val cal = Calendar.getInstance()
        val curHour = cal.get(Calendar.HOUR)
        val nextHour = (curHour + 1).let { if (it > 12) it - 12 else if (it == 0) 12 else it }
        val nextAmPm = if (cal.get(Calendar.HOUR_OF_DAY) + 1 in 12..23) "pm" else "am"
        val endHourStr = String.format(Locale.US, "%02d:00 %s", nextHour, nextAmPm)
        val laterHour = (nextHour + 1).let { if (it > 12) it - 12 else if (it == 0) 12 else it }
        val laterAmPm = if (cal.get(Calendar.HOUR_OF_DAY) + 2 in 12..23) "pm" else "am"
        val laterHourStr = String.format(Locale.US, "%02d:00 %s", laterHour, laterAmPm)
        binding.tvNextTimeSlot.text = "$endHourStr - $laterHourStr"

        val lower = channel.name.lowercase(Locale.ROOT)
        binding.tvNextProgram.text = when {
            lower.contains("star plus") -> "Yeh Rishta Kya Kehlata Hai"
            lower.contains("beats") || lower.contains("music") || lower.contains("9x") -> "Selfie Le Le Re"
            lower.contains("news") || lower.contains("tak") || lower.contains("bharat") -> "Prime Time Special Bulletin"
            lower.contains("cinema") || lower.contains("movie") || lower.contains("gold") -> "Action Superhit Matinee"
            else -> "${channel.group.ifEmpty { "Continuous" }} Broadcast"
        }
    }

    private val hideBannerRunnable = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        binding.llBottomBanner.animate()
            .alpha(0f)
            .setDuration(220)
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
        if (isFinishing || isDestroyed) return@Runnable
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

    // Open Quick Guide with Active Category & Channel Highlighted!
    private fun openQuickGuide() {
        if (isSettingsDialogShown) hideSettingsDialog()
        if (isExitDialogShown) hideExitDialog()

        isDrawerOpen = true
        binding.llQuickGuideDrawer.apply {
            visibility = View.VISIBLE
            translationX = -width.toFloat()
            animate().translationX(0f).setDuration(180).start()
        }

        // 1. Remember and select the currently playing channel's category!
        val activeGroup = currentChannel?.group?.ifEmpty { "All" } ?: "All"
        currentCategory = activeGroup
        filterChannelsByCategory(activeGroup)
        categoryTabAdapter?.setSelectedCategory(activeGroup)

        // 2. Scroll the active category on the left
        val catIdx = categoryTabAdapter?.getSelectedIndex() ?: 0
        binding.rvCategoryTabs.scrollToPosition(catIdx)

        // 3. Focus and scroll to the currently playing channel in the right list!
        val targetIdx = currentChannel?.let { filteredChannelsList.indexOf(it) }?.takeIf { it != -1 } ?: 0
        binding.rvQuickChannels.scrollToPosition(targetIdx)
        binding.rvQuickChannels.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val vh = binding.rvQuickChannels.findViewHolderForAdapterPosition(targetIdx)
                ?: binding.rvQuickChannels.findViewHolderForAdapterPosition(0)
            vh?.itemView?.requestFocus() ?: binding.rvQuickChannels.requestFocus()
        }, 120)
    }

    private fun closeQuickGuide() {
        if (!isDrawerOpen) return
        isDrawerOpen = false
        binding.llQuickGuideDrawer.animate()
            .translationX(-binding.llQuickGuideDrawer.width.toFloat())
            .setDuration(180)
            .withEndAction {
                binding.llQuickGuideDrawer.visibility = View.GONE
            }
            .start()
    }

    // TV Remote Key Event Interceptor
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isSplashShowing) {
            return true
        }
        val keyCode = event.keyCode

        // Intercept BACK key on both DOWN and UP so Android doesn't finish activity
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                handleBackAction()
            }
            return true
        }

        if (event.action == KeyEvent.ACTION_DOWN) {
            // 0. If no channels are available and no dialog is open, pressing OK / Enter opens Settings
            if (allChannelsList.isEmpty()) {
                if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    if (!isSettingsDialogShown && !isProvidersOverlayShown && !isAddEditOverlayShown && !isDrawerOpen) {
                        showSettingsDialog()
                        return true
                    }
                }
            }

            // 0a. Settings Key (Remote MENU key)
            if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SETTINGS) {
                if (isSettingsDialogShown) {
                    hideSettingsDialog()
                } else {
                    showSettingsDialog()
                }
                return true
            }

            // 0b. Tata Sky 4-Color Remote Buttons (Red, Green, Yellow, Blue)
            if (keyCode == KeyEvent.KEYCODE_PROG_RED) {
                // Red: Record / Exit
                showExitDialog()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_PROG_GREEN) {
                // Green: Aspect Ratio / Other Genres
                val currentMode = repository.getAspectRatioMode()
                val nextMode = (currentMode + 1) % 5
                repository.setAspectRatioMode(nextMode)
                playerManager.setAspectRatio(binding.playerView, nextMode)
                val aspectNames = arrayOf("Auto / Fit", "16:9 (Wide)", "4:3 (Classic)", "Zoom (Crop)", "Stretch (Full)")
                Toast.makeText(this, "Aspect Ratio: ${aspectNames[nextMode]}", Toast.LENGTH_SHORT).show()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_PROG_YELLOW) {
                // Yellow: Alerts / Favorites toggle
                currentChannel?.let { ch ->
                    lifecycleScope.launch {
                        repository.toggleFavorite(ch)
                        Toast.makeText(this@MainActivity, if (!ch.isFavorite) "★ Added to Favorites" else "Removed from Favorites", Toast.LENGTH_SHORT).show()
                    }
                }
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_PROG_BLUE) {
                // Blue: Language / Channel Guide toggle
                if (isDrawerOpen) closeQuickGuide() else openQuickGuide()
                return true
            }

            // 0c. Back Key handling for all dialogs and overlays
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                handleBackAction()
                return true
            }

            // 1. If Exit Dialog is open:
            if (isExitDialogShown) {
                return super.dispatchKeyEvent(event)
            }

            // 1a. If About Dialog is open:
            if (isAboutOverlayShown) {
                return super.dispatchKeyEvent(event)
            }

            // 1b. If Add/Edit Provider Dialog is open:
            if (isAddEditOverlayShown) {
                return super.dispatchKeyEvent(event)
            }

            // 1c. If Providers Dialog is open:
            if (isProvidersOverlayShown) {
                return super.dispatchKeyEvent(event)
            }

            // 2. If Settings Dialog is open:
            if (isSettingsDialogShown) {
                return super.dispatchKeyEvent(event)
            }

            // 2b. If Update Dialog is open:
            if (isUpdateDialogShown) {
                return super.dispatchKeyEvent(event)
            }

            // 3. Direct Number Key Tuning (0-9)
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

            // 4. Channel Up / Down
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_PAGE_UP) {
                zapChannel(next = true)
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN || keyCode == KeyEvent.KEYCODE_PAGE_DOWN) {
                zapChannel(next = false)
                return true
            }

            // 5. D-Pad Handling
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
                        if (binding.llBottomBanner.visibility != View.VISIBLE) {
                            // 1st press OK: Show Channel Info Bar (Digital STB style)
                            currentChannel?.let { showBottomBanner(it) }
                        } else {
                            // 2nd press OK: Open Channel Guide & Category menu
                            handler.removeCallbacks(hideBannerRunnable)
                            hideBannerRunnable.run()
                            openQuickGuide()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        openQuickGuide()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        currentChannel?.let { showBottomBanner(it) }
                        return true
                    }
                    KeyEvent.KEYCODE_INFO -> {
                        currentChannel?.let { showBottomBanner(it) }
                        return true
                    }
                }
            } else {
                // Drawer is Open: 2-Column D-Pad Navigation
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    val focusedView = currentFocus
                    if (focusedView != null && isViewInHierarchy(focusedView, binding.rvCategoryTabs)) {
                        if (filteredChannelsList.isNotEmpty()) {
                            val targetIdx = currentChannel?.let { filteredChannelsList.indexOf(it) }?.takeIf { it != -1 } ?: 0
                            binding.rvQuickChannels.scrollToPosition(targetIdx)
                            binding.rvQuickChannels.post {
                                if (isFinishing || isDestroyed) return@post
                                val vh = binding.rvQuickChannels.findViewHolderForAdapterPosition(targetIdx)
                                    ?: binding.rvQuickChannels.findViewHolderForAdapterPosition(0)
                                vh?.itemView?.requestFocus() ?: binding.rvQuickChannels.requestFocus()
                            }
                            return true
                        }
                    }
                } else if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                    val focusedView = currentFocus
                    if (focusedView != null && isViewInHierarchy(focusedView, binding.rvQuickChannels)) {
                        val activeIdx = categoryTabAdapter?.getSelectedIndex() ?: 0
                        binding.rvCategoryTabs.scrollToPosition(activeIdx)
                        binding.rvCategoryTabs.post {
                            if (isFinishing || isDestroyed) return@post
                            val vh = binding.rvCategoryTabs.findViewHolderForAdapterPosition(activeIdx)
                            vh?.itemView?.requestFocus() ?: binding.rvCategoryTabs.requestFocus()
                        }
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isViewInHierarchy(view: View, ancestor: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current == ancestor) return true
            val parent = current.parent
            current = if (parent is View) parent else null
        }
        return false
    }

    override fun onResume() {
        super.onResume()
        currentChannel?.let {
            playerManager.reconnect()
        }
    }

    override fun onPause() {
        super.onPause()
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

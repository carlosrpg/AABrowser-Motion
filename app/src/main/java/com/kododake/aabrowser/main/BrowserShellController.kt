/*
 * Copyright (C) 2025 AABrowser Contributors (https://github.com/kododake/AABrowser)
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://gnu.org>.
 */

package com.kododake.aabrowser.main

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.Window
import android.webkit.CookieManager
import com.kododake.aabrowser.gecko.GeckoSupport
import com.kododake.aabrowser.web.BrowserPage
import androidx.appcompat.R
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.withResumed
import com.kododake.aabrowser.AppConstants.REQUEST_CODE_POST_NOTIFICATIONS
import com.kododake.aabrowser.BuildConfig
import com.kododake.aabrowser.data.BrowserPreferences
import com.kododake.aabrowser.databinding.ActivityMainBinding
import com.kododake.aabrowser.model.QuickActionButtonMode
import com.kododake.aabrowser.model.YouTubeMix
import com.kododake.aabrowser.tabs.BrowserTab
import com.kododake.aabrowser.ui.MainActivitySetup
import com.kododake.aabrowser.ui.controllers.ClusterPresentation
import com.kododake.aabrowser.ui.controllers.NavigationButtonUpdater
import com.kododake.aabrowser.ui.controllers.ProgressIndicatorController
import com.kododake.aabrowser.ui.controllers.VoiceSearchController
import com.kododake.aabrowser.update.AppUpdater
import com.kododake.aabrowser.web.BrowserWebMediaController
import com.kododake.aabrowser.web.isYouTubeUrl
import com.kododake.aabrowser.web.youtubeSearchUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class BrowserShellController(
    val hostContext: BrowserHostContext,
    private val binding: ActivityMainBinding
) : MainActivityCallbackFactory.CallbackHost {

    constructor(
        context: Context,
        activity: AppCompatActivity?,
        window: Window?,
        coroutineScope: CoroutineScope,
        binding: ActivityMainBinding,
        onPickBackgroundRequested: () -> Unit,
        onRecreateRequested: () -> Unit
    ) : this(
        hostContext = object : BrowserHostContext {
            override val hostContext: Context get() = context
            override val hostActivity: AppCompatActivity? get() = activity
            override val hostWindow: Window? get() = window
            override val coroutineScope: CoroutineScope get() = coroutineScope
            override fun recreateHost() { onRecreateRequested() }
            override fun launchPickBackground(onPicked: (Uri?) -> Unit) {
                onPickBackgroundRequested()
            }
        },
        binding = binding
    )

    val context: Context get() = hostContext.hostContext
    val activity: AppCompatActivity? get() = hostContext.hostActivity
    val window: Window? get() = hostContext.hostWindow
    val coroutineScope: CoroutineScope get() = hostContext.coroutineScope

    private val isDebugBuild =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private val managers = BrowserManagers(
        context = context,
        activity = activity,
        window = window,
        coroutineScope = coroutineScope,
        binding = binding,
        host = this,
        isDebugBuild = isDebugBuild,
        onUrlChanged = ::onUrlChanged,
        onTitleChanged = ::onTitleChanged,
        onProgressChanged = ::updateProgress,
        onNavigationButtonsUpdateNeeded = ::updateNavigationButtons
    )

    private val mediaController = BrowserWebMediaController(
        context = context,
        getPage = { managers.tabManager.activeTab?.page },
        isPageOpen = { page -> managers.tabManager.browserTabs.any { it.page === page } },
        getPageTitle = { currentPageTitle },
        getPageUrl = { currentUrl },
        onStateChanged = { state ->
            managers.uiManager.updateMediaState(state)
        },
        onMediaPositionRestoreAttempted = managers.uiManager::showMediaRestoreCueTemporarily,
        isFullscreen = { managers.uiManager.isPageFullscreen() },
        onYouTubePagePolled = ::refreshMixesIfStale
    )

    private val clusterPresentation = activity?.let { ClusterPresentation(it, onClosed = { setClusterMode(false) }) }

    private val voiceSearch = VoiceSearchController(
        context = context,
        onListeningChanged = { managers.uiManager.menuHelper.stateHolder.isVoiceSearchListening = it },
        onQuery = { query -> managers.navigationManager.loadUrlFromIntent(youtubeSearchUrl(query)) }
    )
    private var voiceSearchAwaitingPermission = false
    private var mixesLoadedAtMs = 0L

    private val menuFabController = MenuFabController(
        context = context,
        binding = binding,
        menuHelper = managers.uiManager.menuHelper,
        isShowingStartPage = { managers.startPageManager.isShowingStartPage },
        isInFullscreen = { managers.uiManager.isInFullscreen() },
        keepVisible = { managers.uiManager.isClusterMode() }
    )

    private val progressController = ProgressIndicatorController(binding.progressComposeView)

    var page: BrowserPage? = null
        private set

    override var currentUrl: String = ""
        private set

    override var currentPageTitle: String = ""
        private set

    var latestReleaseUrl: String = "https://github.com/carlosrpg/AABrowser-Motion/releases"
        private set

    fun initialize(intent: Intent?, shouldForceSessionRestore: Boolean) {
        BrowserPreferences.ensureGameBookmarkMigrated(context)

        val setup = MainActivitySetup(
            context = context,
            binding = binding,
            browserManagers = managers,
            actions = MainActivitySetup.Actions(
                getPage = { page },
                getCurrentUrl = { currentUrl },
                getLatestReleaseUrl = { latestReleaseUrl },
                updateNavigationButtons = ::updateNavigationButtons,
                handleQuickActionButtonPressed = ::onQuickActionButtonPressed,
                handleHideUiPressed = {
                    menuFabController.hideMenuButtonNow()
                    managers.uiManager.hideFullscreenMediaControls()
                },
                handleVoiceSearchPressed = ::onVoiceSearchPressed,
                handleMixesTabPressed = ::onMixesTabPressed,
                onMixSelected = ::onMixSelected,
                showStartPage = ::showStartPage,
                onDesktopModeChanged = { isChecked ->
                    managers.tabManager.updateDesktopMode(
                        isChecked,
                        BrowserPreferences.getUserAgentProfile(context)
                    )
                },
                onAddressInputFocusChanged = hostContext::onAddressInputFocusChanged,
                onMediaKey = mediaController::dispatchMediaKey,
                onMediaPlayPause = mediaController::togglePlayback,
                onMediaSeek = { positionMs ->
                    mediaController.seekTo(positionMs)
                    managers.uiManager.showMediaControlsTemporarily()
                },
                onMediaFullscreen = mediaController::toggleFullscreen,
                onClusterModeChanged = ::setClusterMode
            )
        )
        setup.initializeUi(
            intentUrl = managers.navigationManager.extractBrowsableUrl(intent),
            shouldForceSessionRestore = shouldForceSessionRestore
        )
        // shortcut: GeckoView pages draw fullscreen in place, so there is no video view to move to the cluster;
        // moving the GeckoView itself made Gecko leave fullscreen. Off on Gecko until that is solved.
        managers.uiManager.menuHelper.stateHolder.isClusterAvailable =
            clusterPresentation != null && ClusterPresentation.isAvailable(context) && !GeckoSupport.AVAILABLE

        updateNavigationButtons()
        managers.tabManager.refreshTabs()
        managers.startPageManager.refreshStartPage()
        menuFabController.showMenuButtonTemporarily()
        managers.bookmarkManager.refreshBookmarks()
        managers.uiManager.applyQuickActionButtonPreferences()
        mediaController.startMonitoring()
        handleMediaPlayFromSearchIntent(intent)
        managers.permissionManager.ensureNotificationPermissionIfNeeded(
            REQUEST_CODE_POST_NOTIFICATIONS
        )
        activity?.let { hostActivity ->
            MainActivityBackPressHandler.register(
                activity = hostActivity,
                overlayCoordinator = managers.overlayCoordinator,
                uiManager = managers.uiManager,
                tabManager = managers.tabManager,
                startPageManager = managers.startPageManager,
                getCurrentUrl = { currentUrl },
                onHideStartPage = ::hideStartPage,
                onNavigationButtonsUpdateNeeded = ::updateNavigationButtons
            )
            if (AppUpdater.AVAILABLE) watchForUpdates(hostActivity)
        }
    }

    // Not only once at start: the car's network comes up after the app does, and the process can live for days.
    private fun watchForUpdates(activity: AppCompatActivity) {
        coroutineScope.launch {
            while (true) {
                val tag = AppUpdater.latestTag()
                if (tag == null) {
                    delay(UPDATE_RETRY_MS)
                    continue
                }
                while (!activity.lifecycle.withResumed { offerUpdate(tag) }) delay(UPDATE_RETRY_MS)
                delay(UPDATE_CHECK_MS)
            }
        }
    }

    /** Asks about the release [tag] when it is newer and was not asked about yet. False: something else is open, try later. */
    private fun offerUpdate(tag: String): Boolean {
        if (!AppUpdater.isNewer(tag, BuildConfig.VERSION_NAME) || tag == AppUpdater.offeredTag) return true
        if (binding.menuOverlay.isVisible) return false
        AppUpdater.offeredTag = tag
        menuFabController.hideMenuButtonNow()
        managers.overlayCoordinator.openVersion(fromMenu = false, knownTag = tag)
        return true
    }

    fun onNewIntent(intent: Intent) {
        if (handleMediaPlayFromSearchIntent(intent)) return
        managers.navigationManager.extractBrowsableUrl(intent)?.let {
            managers.navigationManager.loadUrlFromIntent(it)
        }
    }

    private fun handleMediaPlayFromSearchIntent(intent: Intent?): Boolean {
        if (intent?.action != MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) return false
        mediaController.searchYouTubeFromMediaSession(
            query = intent.getStringExtra(SearchManager.QUERY),
            extras = intent.extras
        )
        return true
    }

    fun onResume() {
        page?.onResume()
        mediaController.startMonitoring()
        managers.themeManager.applyMenuHeaderColors()
        managers.bookmarkManager.refreshBookmarks()
        managers.tabManager.refreshTabs()
        managers.startPageManager.refreshStartPage()
        managers.tabManager.updateUserAgentProfile(
            BrowserPreferences.getUserAgentProfile(context),
            BrowserPreferences.shouldUseDesktopMode(context)
        )
        managers.uiManager.applyQuickActionButtonPreferences()
    }

    fun isMediaPlaying(): Boolean = mediaController.isPlaying()

    fun onConfigurationChanged() {
        managers.uiManager.applyQuickActionButtonPreferences()
    }

    fun onPause() {
        mediaController.captureCurrentPosition()
        if (!mediaController.isPlaying()) {
            managers.uiManager.exitFullscreen()
            page?.onPause()
        }
        managers.tabManager.persistTabSession()
        if (!GeckoSupport.AVAILABLE) runCatching { CookieManager.getInstance().flush() }
    }

    // Video on the instrument cluster: the page's fullscreen view is shown there while playback, the page and the
    // media session (media buttons) stay where they are.
    private fun setClusterMode(enabled: Boolean) {
        val host = if (enabled) clusterPresentation?.show() else null
        if (host == null) {
            // Leave fullscreen first so the video goes straight back into the page on this screen.
            managers.uiManager.exitFullscreen()
            clusterPresentation?.dismiss()
        }
        managers.uiManager.setClusterHost(host)
        mediaController.keepMaximized = host != null
        managers.uiManager.menuHelper.stateHolder.isClusterMode = host != null
        if (host != null) {
            managers.uiManager.hideMenuOverlay()
            menuFabController.showMenuButtonTemporarily()
        }
    }

    fun onDestroy() {
        clusterPresentation?.dismiss()
        voiceSearch.stop()
        mediaController.captureCurrentPosition()
        mediaController.destroy()
        menuFabController.cleanup()
        managers.uiManager.cleanup()
        managers.uiManager.exitFullscreen()
        managers.startPageManager.onDestroy()
        managers.tabManager.destroy()
        page = null
    }

    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray) {
        managers.permissionManager.handleRequestPermissionsResult(requestCode, grantResults) { granted ->
            if (voiceSearchAwaitingPermission) {
                voiceSearchAwaitingPermission = false
                if (granted) voiceSearch.start()
            }
            val speechTab = managers.tabManager.browserTabs.firstOrNull {
                it.id == managers.permissionManager.pendingSpeechBridgeTabId
            }

            speechTab?.page?.onMicrophonePermissionResult(granted)
        }
    }

    fun onStartPageBackgroundPicked(uri: Uri?) {
        managers.startPageManager.handleStartPageBackgroundPicked(uri)
        onRebuildSettingsContent()
    }

    fun handleBackPressed(): Boolean {
        val handled = when {
            managers.uiManager.menuHelper.stateHolder.isMixesPanelVisible -> {
                managers.uiManager.menuHelper.stateHolder.isMixesPanelVisible = false
                true
            }
            managers.uiManager.isInFullscreen() -> {
                managers.uiManager.exitFullscreen()
                true
            }
            managers.overlayCoordinator.handleBackPressed() -> true
            managers.startPageManager.isNavigating -> {
                managers.startPageManager.cancelNavigationLoading()
                true
            }
            managers.startPageManager.isShowingStartPage && currentUrl.isNotBlank() -> {
                hideStartPage()
                true
            }
            managers.tabManager.activeTab?.page?.canGoBack() == true -> {
                managers.tabManager.activeTab?.page?.goBack()
                true
            }
            else -> false
        }
        if (handled) {
            updateNavigationButtons()
        }
        return handled
    }

    private fun showStartPage() {
        managers.startPageManager.showStartPage()
        page?.view?.visibility = View.INVISIBLE
    }

    private fun hideStartPage() {
        managers.startPageManager.hideStartPage(currentPageTitle, currentUrl)
        page?.view?.visibility = View.VISIBLE
    }

    private fun updateNavigationButtons() {
        NavigationButtonUpdater.update(
            binding = binding,
            isShowingStartPage = managers.startPageManager.isShowingStartPage,
            currentUrl = currentUrl,
            page = page,
            menuHelper = managers.uiManager.menuHelper
        )
    }

    private fun updateProgress(progress: Int) {
        mediaController.onPageLoading(progress < 100)
        progressController.updateProgress(progress)
    }

    override fun onShowMenuButtonTemporarily() =
        menuFabController.showMenuButtonTemporarily()

    override fun onHomePagePreferenceChanged() {
        managers.bookmarkManager.refreshBookmarks()
        managers.startPageManager.refreshStartPage()
        onRebuildSettingsContent()
        val url = BrowserPreferences.getHomePageUrl(context)
        if (!url.isNullOrBlank() && managers.startPageManager.isShowingStartPage) {
            managers.navigationManager.loadUrlFromIntent(url)
        } else {
            updateNavigationButtons()
        }
    }

    override fun onRebuildSettingsContent() {
        if (binding.settingsComposeView.isVisible) {
            managers.overlayManager.showSettingsView()
        }
    }

    private fun onVoiceSearchPressed() {
        if (voiceSearch.isListening) {
            voiceSearch.stop()
            return
        }
        voiceSearchAwaitingPermission = true
        managers.permissionManager.requestMicrophoneAccess { granted ->
            voiceSearchAwaitingPermission = false
            if (granted) voiceSearch.start()
        }
    }

    private fun onMixesTabPressed() {
        val state = managers.uiManager.menuHelper.stateHolder
        state.isMixesPanelVisible = true
        // Mixes can only be read from a YouTube page; elsewhere show the last loaded list as is.
        if (state.isYouTubePage) refreshMixesIfStale()
    }

    // Runs on every media poll of a YouTube page, so the list is ready before the tab is tapped. An empty
    // result retries after 2 min (a page can be polled before it is signed in or fully loaded); a found list
    // is refreshed every 15 min. The script itself does no network work when the page is signed out.
    private fun refreshMixesIfStale() {
        val state = managers.uiManager.menuHelper.stateHolder
        if (state.isMixesLoading) return
        val ttl = if (state.mixes.isEmpty()) MIXES_RETRY_MS else MIXES_CACHE_MS
        if (mixesLoadedAtMs != 0L && SystemClock.elapsedRealtime() - mixesLoadedAtMs < ttl) return
        state.isMixesLoading = true
        mediaController.loadYouTubeMixes { mixes ->
            state.isMixesLoading = false
            if (mixes == null) return@loadYouTubeMixes // page not ready: the next poll asks again
            mixesLoadedAtMs = SystemClock.elapsedRealtime()
            // A failed refresh keeps the last good list.
            if (mixes.isNotEmpty()) state.mixes = mixes
        }
    }

    private fun onMixSelected(mix: YouTubeMix) {
        managers.uiManager.menuHelper.stateHolder.isMixesPanelVisible = false
        mediaController.playYouTubeMix(mix)
    }

    override fun onQuickActionButtonPressed() {
        val mode = BrowserPreferences.getQuickActionButtonMode(context)
        managers.uiManager.showMenuOverlay(
            focusAddressBar = mode != QuickActionButtonMode.MENU
        )
    }

    override fun onUrlChanged(url: String) {
        if (url != currentUrl) mediaController.onPageChanged(url)
        currentUrl = url
        managers.uiManager.menuHelper.stateHolder.isYouTubePage = isYouTubeUrl(url)
    }

    override fun onTitleChanged(title: String) {
        currentPageTitle = title
        managers.bookmarkManager.updateBookmarkTitleIfBetter(currentUrl, title)
    }

    override fun onTabChanged(tab: BrowserTab) {
        if (page !== tab.page) {
            mediaController.onPageLoading(false)
            mediaController.onPageChanged(tab.currentUrl)
        }
        page = tab.page
        currentUrl = tab.currentUrl
        currentPageTitle = tab.currentTitle
        managers.uiManager.menuHelper.stateHolder.isYouTubePage = isYouTubeUrl(tab.currentUrl)
        managers.bookmarkManager.updateBookmarkTitleIfBetter(tab.currentUrl, tab.currentTitle)
        managers.uiManager.menuHelper.updatePage(tab.currentUrl, tab.currentTitle)
    }

    override fun onShowStartPage() = showStartPage()
    override fun onHideStartPage() = hideStartPage()
    override fun onUpdateNavigationButtons() = updateNavigationButtons()
    override fun onPickBackgroundRequested() {
        hostContext.launchPickBackground { uri -> onStartPageBackgroundPicked(uri) }
    }
    override fun onVersionInfoReceived(latestUrl: String, tagName: String) {
        latestReleaseUrl = latestUrl
    }
    override fun onRecreateRequested() = hostContext.recreateHost()

    private companion object {
        const val MIXES_CACHE_MS = 15 * 60 * 1_000L
        const val MIXES_RETRY_MS = 2 * 60 * 1_000L
        const val UPDATE_CHECK_MS = 6 * 60 * 60 * 1_000L
        const val UPDATE_RETRY_MS = 60 * 1_000L
    }
}

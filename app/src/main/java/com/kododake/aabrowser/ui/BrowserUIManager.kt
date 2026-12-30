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

package com.kododake.aabrowser.ui

import android.content.Intent
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.WebChromeClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.isVisible
import androidx.compose.ui.graphics.toArgb
import com.kododake.aabrowser.AppConstants.MENU_BUTTON_AUTO_HIDE_DELAY_MS
import com.kododake.aabrowser.R
import com.kododake.aabrowser.bookmarks.BookmarkManager
import com.kododake.aabrowser.data.BrowserPreferences
import com.kododake.aabrowser.databinding.ActivityMainBinding
import com.kododake.aabrowser.model.BrowserMediaState
import com.kododake.aabrowser.model.QuickActionButtonMode
import com.kododake.aabrowser.model.QuickActionButtonPosition
import com.kododake.aabrowser.startpage.StartPageManager
import com.kododake.aabrowser.tabs.TabManager
import com.kododake.aabrowser.ui.controllers.FullscreenController
import com.kododake.aabrowser.ui.controllers.MenuDragGestureHelper

class BrowserUIManager(
    private val context: Context,
    private val window: Window?,
    private val binding: ActivityMainBinding,
    private val tabManager: TabManager,
    private val bookmarkManager: BookmarkManager,
    private val startPageManager: StartPageManager,
    private val callbacks: UICallbacks
) {

    interface UICallbacks {
        fun onNavigateToAddress(raw: String, closeMenuAfterNavigate: Boolean)
        fun onShowQrCodeView()
        fun onShowCheckLatestView()
        fun onShowSettingsView()
        fun handleQuickActionButtonPressed()
        fun resolveThemeColor(attrRes: Int): Int
        fun showMenuButtonTemporarily()
    }

    val menuHelper = com.kododake.aabrowser.ui.controllers.MenuSetupHelper()

    private val hideFullscreenMediaControlsRunnable = Runnable {
        menuHelper.hideFullscreenMediaControls()
    }
    private val hideMediaRestoreCueRunnable = Runnable {
        menuHelper.hideMediaRestoreCue()
    }

    private val fullscreenController = FullscreenController(
        context = context,
        window = window,
        binding = binding,
        onFullscreenChanged = { isFullscreen ->
            if (!isFullscreen) hideFullscreenMediaControls()
        },
        onFullscreenInteraction = ::showFullscreenMediaControlsTemporarily
    )

    fun isInFullscreen(): Boolean = fullscreenController.isInFullscreen()
    fun isPageFullscreen(): Boolean = fullscreenController.isPageFullscreen()
    fun isClusterMode(): Boolean = fullscreenController.isClusterMode()
    fun setClusterHost(host: ViewGroup?) = fullscreenController.setClusterHost(host)
    fun isImmersiveMode(): Boolean = fullscreenController.isImmersiveMode()
    fun setImmersiveMode(enabled: Boolean) = fullscreenController.setImmersiveMode(enabled)

    fun enterFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        fullscreenController.enterFullscreen(
            view = view,
            callback = callback,
            onPrepareEnter = {
                if (binding.menuOverlay.isVisible) hideMenuOverlay()
                // With the video on the cluster, this screen keeps its menu button so cluster mode can be turned off.
                if (!fullscreenController.isClusterMode()) menuHelper.hideFab()
                tabManager.activeTab?.page?.takeUnless { it.drawsOwnFullscreen }?.view?.visibility = View.INVISIBLE
            }
        )
    }

    fun exitFullscreen(fromWebChrome: Boolean = false) {
        fullscreenController.exitFullscreen(
            fromWebChrome = fromWebChrome,
            onRestoreView = {
                val webViewVisibility = if (startPageManager.isShowingStartPage) View.INVISIBLE else View.VISIBLE
                tabManager.activeTab?.page?.view?.visibility = webViewVisibility
                applyQuickActionButtonPreferences()
                callbacks.showMenuButtonTemporarily()
            }
        )
    }

    /** Restarts the auto-hide, in or out of fullscreen: a seek is often followed by another. */
    fun showMediaControlsTemporarily() {
        callbacks.showMenuButtonTemporarily()
        showFullscreenMediaControlsTemporarily()
    }

    private fun showFullscreenMediaControlsTemporarily() {
        if (!fullscreenController.isInFullscreen()) return
        menuHelper.showFullscreenMediaControls()
        binding.root.removeCallbacks(hideFullscreenMediaControlsRunnable)
        binding.root.postDelayed(
            hideFullscreenMediaControlsRunnable,
            MENU_BUTTON_AUTO_HIDE_DELAY_MS
        )
    }

    fun hideFullscreenMediaControls() {
        binding.root.removeCallbacks(hideFullscreenMediaControlsRunnable)
        menuHelper.hideFullscreenMediaControls()
    }

    fun showMediaRestoreCueTemporarily() {
        menuHelper.showMediaRestoreCue()
        binding.root.removeCallbacks(hideMediaRestoreCueRunnable)
        binding.root.postDelayed(
            hideMediaRestoreCueRunnable,
            MENU_BUTTON_AUTO_HIDE_DELAY_MS
        )
    }

    fun cleanup() {
        binding.root.removeCallbacks(hideFullscreenMediaControlsRunnable)
        binding.root.removeCallbacks(hideMediaRestoreCueRunnable)
        menuHelper.hideFullscreenMediaControls()
        menuHelper.hideMediaRestoreCue()
    }

    fun updateMediaState(state: BrowserMediaState) {
        val hadSeekBar = menuHelper.stateHolder.showsMediaSeekBar
        menuHelper.updateMediaState(state)
        if (menuHelper.stateHolder.showsMediaSeekBar != hadSeekBar) applyQuickActionButtonPreferences()
    }

    fun applyQuickActionButtonPreferences() {
        val mode = BrowserPreferences.getQuickActionButtonMode(context)
        menuHelper.setFabMode(mode == QuickActionButtonMode.ADDRESS_BAR)
        val density = context.resources.displayMetrics.density
        val margin = (16 * density).toInt()
        val fabInset = (6 * density).toInt()
        menuHelper.stateHolder.isMediaSeekBarEnabled = BrowserPreferences.isMediaSeekBarEnabled(context)
        // The seek bar takes the whole bottom edge: bottom buttons sit above it, beside the media buttons (72dp bar, 8dp gap).
        val bottomMargin = margin + if (menuHelper.stateHolder.showsMediaSeekBar) (80 * density).toInt() else 0
        val position = BrowserPreferences.getQuickActionButtonPosition(context)
        val layoutParams = binding.fabComposeView.layoutParams as CoordinatorLayout.LayoutParams
        layoutParams.gravity = when (position) {
            QuickActionButtonPosition.BOTTOM_LEFT -> android.view.Gravity.BOTTOM or android.view.Gravity.START
            QuickActionButtonPosition.BOTTOM_RIGHT -> android.view.Gravity.BOTTOM or android.view.Gravity.END
            QuickActionButtonPosition.TOP_LEFT -> android.view.Gravity.TOP or android.view.Gravity.START
            QuickActionButtonPosition.TOP_RIGHT -> android.view.Gravity.TOP or android.view.Gravity.END
        }
        layoutParams.setMargins(margin, margin, margin, bottomMargin)
        binding.fabComposeView.layoutParams = layoutParams

        // The eye lives top-left unless the FAB is already there.
        (binding.hideUiComposeView.layoutParams as CoordinatorLayout.LayoutParams).gravity =
            android.view.Gravity.TOP or
                if (position == QuickActionButtonPosition.TOP_LEFT) android.view.Gravity.END else android.view.Gravity.START
        binding.hideUiComposeView.requestLayout()

        val fullscreenControlLayoutParams =
            binding.fullscreenControlComposeView.layoutParams as CoordinatorLayout.LayoutParams
        fullscreenControlLayoutParams.gravity = layoutParams.gravity
        val fabSize = (56 * density).toInt()
        val controlGap = (24 * density).toInt()
        val adjacentMargin = margin + fabInset + fabSize + controlGap
        val fabIsLeft = position == QuickActionButtonPosition.BOTTOM_LEFT ||
            position == QuickActionButtonPosition.TOP_LEFT
        val fabIsTop = position == QuickActionButtonPosition.TOP_LEFT ||
            position == QuickActionButtonPosition.TOP_RIGHT
        // Portrait has no room beside the FAB (it clashes with the media controls), so stack it above/below instead.
        val isPortrait = context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        // Center the 64dp control over the 56dp FAB.
        val horizontalOffset = if (isPortrait) margin + fabInset - (4 * density).toInt() else adjacentMargin
        val verticalOffset = if (isPortrait) adjacentMargin else margin + fabInset
        fullscreenControlLayoutParams.setMargins(
            if (fabIsLeft) horizontalOffset else margin,
            if (fabIsTop) verticalOffset else margin,
            if (fabIsLeft) margin else horizontalOffset,
            if (fabIsTop) margin else verticalOffset + bottomMargin - margin
        )
        binding.fullscreenControlComposeView.layoutParams = fullscreenControlLayoutParams

        val alwaysVisible = BrowserPreferences.isQuickActionButtonAlwaysVisible(context)
        if ((startPageManager.isShowingStartPage || alwaysVisible) && !isInFullscreen() && !binding.menuOverlay.isVisible) {
            menuHelper.showFab()
        }
    }

    fun showMenuOverlay(focusAddressBar: Boolean = false) {
        val isStart = startPageManager.isShowingStartPage
        val curTab = tabManager.activeTab
        menuHelper.updatePage(
            url = if (isStart) "" else (curTab?.currentUrl.orEmpty()),
            title = if (isStart) "" else (curTab?.currentTitle.orEmpty())
        )
        binding.menuOverlay.visibility = View.VISIBLE
        binding.menuComposeView.visibility = View.VISIBLE
        applyFrostedGlassProgress(if (menuHelper.stateHolder.isReturningFromSubscreen) 1f else 0f)
        menuHelper.showMenu()
        menuHelper.hideFab()

        bookmarkManager.refreshBookmarks()
        tabManager.refreshTabs()
        startPageManager.refreshStartPage()
    }

    fun hasActiveSubScreen(): Boolean = binding.settingsComposeView.isVisible ||
        binding.bookmarkComposeView.isVisible ||
        binding.tabComposeView.isVisible ||
        binding.versionComposeView.isVisible ||
        binding.qrCodeComposeView.isVisible

    private var lastDarkState: Boolean? = null
    private var cachedTintedColor: Int = 0
    private var lastAppliedBlur: Float = -1f

    private fun getTintedMonetColor(isDark: Boolean): Int {
        if (lastDarkState == isDark && cachedTintedColor != 0) return cachedTintedColor
        val (surfaceColor, primaryColor) = resolveMonetThemeColors(isDark)
        lastDarkState = isDark
        cachedTintedColor = androidx.core.graphics.ColorUtils.blendARGB(surfaceColor, primaryColor, 0.40f)
        return cachedTintedColor
    }

    fun applyFrostedGlassEffect(enabled: Boolean) = applyFrostedGlassProgress(if (enabled) 1f else 0f)

    fun applyFrostedGlassProgress(progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        if (p > 0.001f) {
            val isDark = (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
            val tintedColor = getTintedMonetColor(isDark)
            val maxAlpha = if (isDark) 0x6E else 0x54
            binding.commonScrimView.setBackgroundColor(androidx.core.graphics.ColorUtils.setAlphaComponent(tintedColor, (maxAlpha * p).toInt()))
            binding.commonScrimView.alpha = 1f
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                val density = context.resources.displayMetrics.density
                val currentBlur = (12f * density).coerceIn(12f, 32f) * p
                if (currentBlur > 1f) {
                    if (kotlin.math.abs(currentBlur - lastAppliedBlur) >= 0.5f || p >= 0.99f) {
                        lastAppliedBlur = currentBlur
                        binding.contentRoot.setRenderEffect(
                            android.graphics.RenderEffect.createBlurEffect(currentBlur, currentBlur, android.graphics.Shader.TileMode.CLAMP)
                        )
                    }
                } else {
                    lastAppliedBlur = 0f
                    binding.contentRoot.setRenderEffect(null)
                }
            }
        } else {
            binding.commonScrimView.alpha = 0f
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                lastAppliedBlur = 0f
                binding.contentRoot.setRenderEffect(null)
            }
        }
    }

    private fun resolveMonetThemeColors(isDark: Boolean): Pair<Int, Int> {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            val cs = if (isDark) androidx.compose.material3.dynamicDarkColorScheme(context) else androidx.compose.material3.dynamicLightColorScheme(context)
            cs.surfaceContainer.toArgb() to cs.primary.toArgb()
        } else {
            val cs = if (isDark) com.kododake.aabrowser.ui.compose.theme.DarkPurpleColorScheme else com.kododake.aabrowser.ui.compose.theme.LightPurpleColorScheme
            cs.surfaceContainer.toArgb() to cs.primary.toArgb()
        }
    }

    fun hideMenuOverlay() {
        menuHelper.hideMenu()
    }

    fun onMenuDismissFinished() {
        if (!menuHelper.stateHolder.isMenuVisible) {
            binding.menuComposeView.visibility = View.GONE
            if (hasActiveSubScreen()) return

            binding.menuOverlay.visibility = View.GONE
            applyFrostedGlassEffect(false)
            binding.versionComposeView.visibility = View.GONE
            binding.qrCodeComposeView.visibility = View.GONE
            binding.settingsComposeView.visibility = View.GONE

            callbacks.showMenuButtonTemporarily()
        }
    }

    fun showMenuButtonTemporarily() = callbacks.showMenuButtonTemporarily()

    private var controlsDragging = false

    // Fades the floating controls while the finger drags the page so the content under them stays visible.
    // Called for every MOVE event, so only act on a change (six view animations per event otherwise).
    fun setControlsDragging(dragging: Boolean) {
        if (controlsDragging == dragging) return
        controlsDragging = dragging
        val alpha = if (dragging) BrowserPreferences.getSheetDragAlphaPercent(context) / 100f else 1f
        listOf(
            binding.fabComposeView, binding.hideUiComposeView, binding.mixesTabComposeView,
            binding.voiceSearchComposeView, binding.mediaControlsComposeView, binding.fullscreenControlComposeView
        ).forEach { it.animate().alpha(alpha).setDuration(120).start() }
    }

    fun openUriExternally(uri: Uri) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        }.onFailure { Toast.makeText(context, R.string.error_open_external, Toast.LENGTH_SHORT).show() }
    }

    fun sanitizeJsExternalUrl(sourceWebView: android.webkit.WebView, rawUrl: String?): Uri? {
        val currentPage = sourceWebView.url ?: return null
        if (!currentPage.startsWith("file:///android_asset/error.html")) return null
        val candidate = rawUrl?.trim().takeUnless { it.isNullOrBlank() } ?: return null
        val parsed = runCatching { Uri.parse(candidate) }.getOrNull() ?: return null
        val scheme = parsed.scheme?.lowercase() ?: return null
        return if (scheme == "http" || scheme == "https") parsed else null
    }
}

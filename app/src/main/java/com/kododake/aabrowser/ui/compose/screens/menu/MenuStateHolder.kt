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

package com.kododake.aabrowser.ui.compose.screens.menu

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kododake.aabrowser.model.BrowserMediaState
import com.kododake.aabrowser.model.YouTubeMix

/**
 * Observable UI state holder for the Compose browser menu sheet.
 */
class MenuStateHolder {
    var url by mutableStateOf("")
    var pageTitle by mutableStateOf("")
    var canGoBack by mutableStateOf(false)
    var canGoForward by mutableStateOf(false)
    var canReload by mutableStateOf(false)
    var canQrCode by mutableStateOf(false)
    var isDesktopMode by mutableStateOf(false)
    var isFullscreenMode by mutableStateOf(false)
    var isClusterAvailable by mutableStateOf(false)
    var isClusterMode by mutableStateOf(false)
    var versionName by mutableStateOf("unknown")
    var isMenuVisible by mutableStateOf(false)
    var isReturningFromSubscreen by mutableStateOf(false)
    var isFabVisible by mutableStateOf(false)
    var isFullscreenMediaControlsVisible by mutableStateOf(false)
    var isMediaRestoreCueVisible by mutableStateOf(false)
    var fabIsAddressBarMode by mutableStateOf(false)
    var mediaState by mutableStateOf(BrowserMediaState.None)
    var isMediaSeekBarEnabled by mutableStateOf(false)

    /** Stays, blank, while a video loads or has no known length: the buttons above must not jump. */
    val showsMediaSeekBar: Boolean get() = isMediaSeekBarEnabled && mediaState.isAvailable

    var isYouTubePage by mutableStateOf(false)
    var mixes by mutableStateOf<List<YouTubeMix>>(emptyList())
    var isMixesLoading by mutableStateOf(false)
    var isMixesPanelVisible by mutableStateOf(false)
    var isVoiceSearchListening by mutableStateOf(false)

    fun updateNavigationState(
        canBack: Boolean,
        canForward: Boolean,
        canRel: Boolean,
        desktop: Boolean,
        canQr: Boolean = false
    ) {
        canGoBack = canBack
        canGoForward = canForward
        canReload = canRel
        isDesktopMode = desktop
        canQrCode = canQr
    }

    fun updatePageInfo(newUrl: String, title: String? = null) {
        val decoded = Uri.decode(newUrl)
        if (url != decoded) {
            url = decoded
        }
        if (title != null && pageTitle != title) {
            pageTitle = title
        }
    }
}

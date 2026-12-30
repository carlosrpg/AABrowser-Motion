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

package com.kododake.aabrowser.model

data class BrowserMediaState(
    val isAvailable: Boolean = false,
    val isPlaying: Boolean = false,
    val canSkipPrevious: Boolean = false,
    val canSkipNext: Boolean = false,
    val hasFullscreenButton: Boolean = false,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val mediaId: String = "",
    val mediaUri: String = "",
    val artworkUrl: String? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val canSeek: Boolean = false,
    /** SystemClock.elapsedRealtime() when [positionMs] was read; null while the time stands still. */
    val positionReadAtMs: Long? = null
) {
    // shortcut: assumes 1x speed, the next poll (3 s) corrects it; read the page's playbackRate if that shows.
    /** Where playback is at [nowMs] (elapsedRealtime), running on from the last reading. */
    fun positionAt(nowMs: Long): Long {
        val sinceRead = positionReadAtMs?.takeIf { isPlaying }?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L
        return (positionMs + sinceRead).coerceIn(0L, durationMs)
    }

    companion object {
        val None = BrowserMediaState()
    }
}

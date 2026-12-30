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

import android.os.SystemClock
import android.text.format.DateUtils
import android.view.KeyEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kododake.aabrowser.R
import com.kododake.aabrowser.model.BrowserMediaState
import com.kododake.aabrowser.ui.compose.theme.AABrowserTheme
import kotlinx.coroutines.delay

@Composable
fun BrowserMediaControls(
    stateHolder: MenuStateHolder,
    onMediaKey: (KeyEvent) -> Unit,
    onPlayPause: () -> Unit,
    onSeek: (Long) -> Unit
) {
    // The controls hide by themselves after a few seconds, but never under a finger that is still dragging.
    var isSeeking by remember { mutableStateOf(false) }
    AABrowserTheme {
        AnimatedVisibility(
            visible = stateHolder.mediaState.isAvailable &&
                (stateHolder.isFabVisible || stateHolder.isFullscreenMediaControlsVisible || isSeeking),
            enter = scaleIn(tween(180)) + fadeIn(tween(180)),
            exit = scaleOut(tween(120)) + fadeOut(tween(120)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 6.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    // The sides are left to the menu button; on a narrow phone play gives up its extra width for that.
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 60.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MediaControlSlot(
                        visible = stateHolder.mediaState.canSkipPrevious,
                        icon = Icons.Rounded.SkipPrevious,
                        description = stringResource(R.string.media_previous),
                        keyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                        onMediaKey = onMediaKey
                    )
                    MediaControlButton(
                        icon = if (stateHolder.mediaState.isPlaying) {
                            Icons.Rounded.Pause
                        } else {
                            Icons.Rounded.PlayArrow
                        },
                        description = stringResource(
                            if (stateHolder.mediaState.isPlaying) R.string.media_pause else R.string.media_play
                        ),
                        onClick = onPlayPause,
                        modifier = Modifier.weight(1f, fill = false).size(width = 128.dp, height = 64.dp)
                    )
                    MediaControlSlot(
                        visible = stateHolder.mediaState.canSkipNext,
                        icon = Icons.Rounded.SkipNext,
                        description = stringResource(R.string.media_next),
                        keyCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                        onMediaKey = onMediaKey
                    )
                }
                if (stateHolder.isMediaSeekBarEnabled) {
                    MediaSeekBar(
                        state = stateHolder.mediaState,
                        onSeekingChange = { isSeeking = it },
                        onSeek = onSeek
                    )
                }
            }
        }
    }
}

/**
 * Position, slider and length across the bottom, sized for a car: the slider takes touches over its whole 72dp height.
 * Drag or tap to seek, sent on release; the time under the finger shows large above it. Blank while the time is unknown.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MediaSeekBar(
    state: BrowserMediaState,
    onSeekingChange: (Boolean) -> Unit,
    onSeek: (Long) -> Unit
) {
    // The place under the finger, 0 to 1; null when not dragging. Dropped when the video changes or its time is lost mid-drag.
    var dragged by remember(state.mediaId, state.canSeek) { mutableStateOf<Float?>(null) }
    var nowMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(state) {
        nowMs = SystemClock.elapsedRealtime()
        while (state.isPlaying) {
            delay(500)
            nowMs = SystemClock.elapsedRealtime()
        }
    }
    DisposableEffect(state.mediaId, state.canSeek) { onDispose { onSeekingChange(false) } }

    val positionMs = dragged?.let { (it * state.durationMs).toLong() } ?: state.positionAt(nowMs)
    val fraction = if (state.canSeek) positionMs.toFloat() / state.durationMs else 0f
    val slider = remember { SliderState(value = fraction, trackRange = 0f..1f) }
    slider.value = fraction
    val position = DateUtils.formatElapsedTime(positionMs / 1_000)
    val description = stringResource(R.string.media_position)
    val trackColor = MaterialTheme.colorScheme.secondaryContainer
    val color = if (state.canSeek) MaterialTheme.colorScheme.primary else trackColor
    Box {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 2.dp
        ) {
            Row(
                modifier = Modifier.height(72.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SeekBarTime(position.takeIf { state.canSeek })
                Slider(
                    state = slider,
                    onValueChange = {
                        dragged = it
                        onSeekingChange(true)
                    },
                    onValueChangeFinished = {
                        dragged?.let { onSeek((it * state.durationMs).toLong()) }
                        dragged = null
                        onSeekingChange(false)
                    },
                    enabled = state.canSeek,
                    modifier = Modifier.weight(1f).semantics { contentDescription = description },
                    // As tall as the bar: the slider takes touches only as high as its thumb.
                    thumb = {
                        Box(Modifier.size(width = 40.dp, height = 72.dp), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(40.dp).background(color, CircleShape))
                        }
                    },
                    track = {
                        Canvas(Modifier.fillMaxWidth().height(20.dp)) {
                            val corner = CornerRadius(size.height / 2)
                            drawRoundRect(trackColor, cornerRadius = corner)
                            drawRoundRect(color, size = size.copy(width = size.width * fraction), cornerRadius = corner)
                        }
                    }
                )
                SeekBarTime(DateUtils.formatElapsedTime(state.durationMs / 1_000).takeIf { state.canSeek })
            }
        }
        if (dragged != null) {
            // Above the finger, inside the slider's width (the bar's padding and a time are left of it).
            Box(Modifier.matchParentSize().padding(horizontal = 84.dp)) {
                Surface(
                    modifier = Modifier.align(BiasAlignment(fraction * 2 - 1, -1f)).offset(y = (-72).dp).height(64.dp),
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.primary
                ) {
                    Text(
                        text = position,
                        style = MaterialTheme.typography.headlineLarge,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 20.dp).wrapContentHeight()
                    )
                }
            }
        }
    }
}

@Composable
private fun SeekBarTime(time: String?) {
    Text(
        text = time ?: "--:--",
        style = MaterialTheme.typography.titleLarge,
        textAlign = TextAlign.Center,
        maxLines = 1,
        modifier = Modifier.widthIn(min = 72.dp)
    )
}

@Composable
fun BrowserFullscreenControl(
    stateHolder: MenuStateHolder,
    onClick: () -> Unit
) {
    AABrowserTheme {
        AnimatedVisibility(
            visible = stateHolder.mediaState.hasFullscreenButton &&
                (stateHolder.isFabVisible || stateHolder.isFullscreenMediaControlsVisible),
            enter = scaleIn(tween(180)) + fadeIn(tween(180)),
            exit = scaleOut(tween(120)) + fadeOut(tween(120))
        ) {
            MediaControlButton(
                icon = Icons.Rounded.Fullscreen,
                description = stringResource(R.string.media_fullscreen),
                onClick = onClick
            )
        }
    }
}

/** Large mic button on the FAB layer (YouTube pages only): speak a query, get the YouTube results page. */
@Composable
fun BrowserVoiceSearchButton(
    stateHolder: MenuStateHolder,
    onClick: () -> Unit
) {
    AABrowserTheme {
        AnimatedVisibility(
            visible = stateHolder.isVoiceSearchListening || (stateHolder.isYouTubePage &&
                (stateHolder.isFabVisible || stateHolder.isFullscreenMediaControlsVisible)),
            enter = scaleIn(tween(180)) + fadeIn(tween(180)),
            exit = scaleOut(tween(120)) + fadeOut(tween(120))
        ) {
            val listening = stateHolder.isVoiceSearchListening
            Surface(
                modifier = Modifier.size(80.dp),
                shape = RoundedCornerShape(24.dp),
                color = if (listening) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
                contentColor = if (listening) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer,
                tonalElevation = 2.dp
            ) {
                IconButton(onClick = onClick, modifier = Modifier.size(80.dp)) {
                    Icon(
                        if (listening) Icons.Rounded.GraphicEq else Icons.Rounded.Mic,
                        contentDescription = stringResource(
                            if (listening) R.string.voice_search_listening else R.string.voice_search
                        ),
                        modifier = Modifier.size(40.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun MediaRestoreCue(visible: Boolean) {
    AABrowserTheme {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180))
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.inverseSurface,
                contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                tonalElevation = 4.dp
            ) {
                Text(
                    text = stringResource(R.string.media_restoring_position),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                )
            }
        }
    }
}

@Composable
private fun MediaControlSlot(
    visible: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    keyCode: Int,
    onMediaKey: (KeyEvent) -> Unit
) {
    Box(
        modifier = Modifier.size(64.dp),
        contentAlignment = Alignment.Center
    ) {
        if (visible) {
            MediaKeyButton(
                icon = icon,
                description = description,
                keyCode = keyCode,
                onMediaKey = onMediaKey
            )
        }
    }
}

// Emits the same KeyEvent sequence as a hardware media key: DOWN on press, UP on release.
@Composable
private fun MediaKeyButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    keyCode: Int,
    onMediaKey: (KeyEvent) -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val currentOnMediaKey by rememberUpdatedState(onMediaKey)
    Surface(
        modifier = Modifier.size(64.dp),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        tonalElevation = 2.dp
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .indication(interactionSource, ripple())
                .semantics {
                    role = Role.Button
                    onClick {
                        val now = SystemClock.uptimeMillis()
                        currentOnMediaKey(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
                        currentOnMediaKey(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
                        true
                    }
                }
                .pointerInput(keyCode) {
                    detectTapGestures(onPress = { offset ->
                        val press = PressInteraction.Press(offset)
                        interactionSource.emit(press)
                        val downTime = SystemClock.uptimeMillis()
                        currentOnMediaKey(KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0))
                        var released = false
                        // finally: the button can leave composition mid-hold (controls auto-hide, YouTube
                        // next/previous availability flickering while seeking); without UP the held seek never stops.
                        try {
                            released = tryAwaitRelease()
                        } finally {
                            val upTime = SystemClock.uptimeMillis()
                            val flags = if (released) 0 else KeyEvent.FLAG_CANCELED
                            currentOnMediaKey(
                                KeyEvent(downTime, upTime, KeyEvent.ACTION_UP, keyCode, 0, 0, -1, 0, flags)
                            )
                            interactionSource.tryEmit(
                                if (released) PressInteraction.Release(press) else PressInteraction.Cancel(press)
                            )
                        }
                    })
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                icon,
                contentDescription = description,
                modifier = Modifier.size(32.dp)
            )
        }
    }
}

@Composable
private fun MediaControlButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier.size(64.dp)
) {
    Surface(
        onClick = onClick,
        modifier = modifier.semantics { role = Role.Button },
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        tonalElevation = 2.dp
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription = description,
                modifier = Modifier.size(32.dp)
            )
        }
    }
}

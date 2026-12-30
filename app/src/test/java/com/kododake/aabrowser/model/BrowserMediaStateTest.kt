package com.kododake.aabrowser.model

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserMediaStateTest {
    private val playing = BrowserMediaState(
        isPlaying = true, positionMs = 60_000, durationMs = 62_000, positionReadAtMs = 1_000
    )

    @Test
    fun positionRunsOnWhilePlayingUpToTheEnd() {
        assertEquals(61_500, playing.positionAt(2_500))
        assertEquals(62_000, playing.positionAt(9_000))
        assertEquals(60_000, playing.positionAt(500)) // a clock read before the position was
    }

    @Test
    fun positionStandsStillWhilePaused() {
        assertEquals(60_000, playing.copy(isPlaying = false).positionAt(9_000))
        assertEquals(60_000, playing.copy(positionReadAtMs = null).positionAt(9_000)) // an ad, buffering
    }
}

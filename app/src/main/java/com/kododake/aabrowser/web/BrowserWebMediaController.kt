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

package com.kododake.aabrowser.web

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import com.kododake.aabrowser.data.BrowserPreferences
import com.kododake.aabrowser.model.BrowserMediaState
import com.kododake.aabrowser.model.YouTubeMix
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

internal class BrowserWebMediaController(
    context: Context,
    private val getPage: () -> BrowserPage?,
    private val isPageOpen: (BrowserPage) -> Boolean,
    private val getPageTitle: () -> String,
    private val getPageUrl: () -> String,
    private val onStateChanged: (BrowserMediaState) -> Unit,
    private val onMediaPositionRestoreAttempted: () -> Unit = {},
    private val isFullscreen: () -> Boolean = { false },
    private val onYouTubePagePolled: () -> Unit = {}
) {
    internal val applicationContext = context.applicationContext
    private var pendingMediaRestore = BrowserPreferences.getMediaCheckpoint(applicationContext)
    private val handler = Handler(Looper.getMainLooper())
    private val appIcon = createAppIcon()
    private val artworkExecutor = Executors.newSingleThreadExecutor()
    private val mediaSession = BrowserMediaSessionRegistry.attach(applicationContext, this)
    private var currentWebView: BrowserPage? = null
    // The page whose media the car shows: the active tab, or, while that has none, the last tab that had some
    // (a video keeps playing when its tab is not the active one, or the app is in the background).
    private var mediaPage: BrowserPage? = null
    private var mediaState = BrowserMediaState.None
    private var isDestroyed = false
    private var mediaPositionRestoreAttempts = 0
    private var mediaPositionRestoreSeekIssued = false
    private var isYouTubePlaylist = false
    private var youtubeNextUrl: String? = null
    private var youtubePreviousUrl: String? = null
    private var lastMetadataKey: String? = null
    private var lastCompleteState: BrowserMediaState? = null
    private val hold = MediaHold(HOLD_MS, MISS_HOLD_MS)
    private var pollPendingSince = 0L
    private var incompletePolls = 0
    private var artworkUrl: String? = null
    private var artworkBitmap: Bitmap? = null
    private var artworkRequestId = 0L
    private var artworkAttemptUrl: String? = null
    private var artworkAttempts = 0
    private var youtubeSearchRequestId = 0L
    private var pendingYoutubeSearchRequestId: Long? = null
    private var pendingYoutubeSearchTerms: String? = null
    private var youtubeSearchAttempts = 0
    private var pendingYoutubeAutoplayVideoId: String? = null
    private var youtubeAutoplayAttempts = 0
    private var heldMediaKeyDirection = 0L
    private var heldMediaKeySeeks = 0
    // Video id whose player should be sent fullscreen once it is playing (mix tap, or restoring a maximized session).
    private var pendingFullscreenMediaId: String? = null
    private var pendingFullscreenAttempts = 0
    private var startedCuedMediaId: String? = null
    private var mediaFullscreenRestoreScheduled = false
    private var mixesRequestId = 0L
    private var pageChangedAt = 0L
    // The last seek or page change: whatever the page was asked before it is out of date.
    private var outdatedAt = 0L
    private var isPageLoading = false
    private var awaitingAnswer = false
    // Which document answered last, and which was up when the load began (performance.timeOrigin, one per document).
    private var lastDocument = 0.0
    private var leavingDocument = 0.0

    /** While on (video shown on the cluster), every playing video is maximized, including the next one in a mix. */
    var keepMaximized = false

    private val heldMediaKeySeek = object : Runnable {
        override fun run() {
            // Cap so a missing ACTION_UP can't seek forever.
            if (heldMediaKeyDirection == 0L || heldMediaKeySeeks >= MAX_HELD_KEY_SEEKS) return
            heldMediaKeySeeks++
            seekBy(heldMediaKeyDirection * BrowserMediaSessionRegistry.FAST_FORWARD_INTERVAL_MS)
            handler.postDelayed(this, HELD_KEY_SEEK_INTERVAL_MS)
        }
    }

    private val youtubeSearchAttempt = object : Runnable {
        override fun run() {
            val requestId = pendingYoutubeSearchRequestId ?: return
            val webView = getPage()
            if (isDestroyed || webView == null) {
                pendingYoutubeSearchRequestId = null
                pendingYoutubeSearchTerms = null
                Log.w(TAG, "Unable to select a YouTube result without an active WebView")
                return
            }

            if (youtubeSearchAttempts >= MAX_YOUTUBE_SEARCH_ATTEMPTS) {
                pendingYoutubeSearchRequestId = null
                pendingYoutubeSearchTerms = null
                Log.w(TAG, "No playable YouTube result appeared for media voice search")
                return
            }
            youtubeSearchAttempts++

            val searchUri = Uri.parse(webView.url.orEmpty())
            if (!isYouTubeHost(searchUri.host.orEmpty()) ||
                searchUri.path != "/results" ||
                searchUri.getQueryParameter("search_query") != pendingYoutubeSearchTerms
            ) {
                handler.postDelayed(this, YOUTUBE_SEARCH_RETRY_INTERVAL_MS)
                return
            }

            webView.evaluateJavascript(FIRST_YOUTUBE_VIDEO_RESULT_SCRIPT) { result ->
                if (isDestroyed || pendingYoutubeSearchRequestId != requestId) return@evaluateJavascript

                val candidateUrl = runCatching {
                    JSONTokener(result ?: "null").nextValue() as? String
                }.getOrNull()
                val videoId = candidateUrl?.let(::youtubeVideoIdFromWatchUrl)
                if (videoId != null) {
                    pendingYoutubeSearchRequestId = null
                    pendingYoutubeSearchTerms = null
                    val watchUrl = youtubeWatchUrl(videoId)
                    webView.loadUrl(watchUrl)
                    scheduleYoutubeAutoplay(videoId)
                } else {
                    handler.postDelayed(this, YOUTUBE_SEARCH_RETRY_INTERVAL_MS)
                }
            }
        }
    }

    private val youtubeAutoplayAttempt = object : Runnable {
        override fun run() {
            val videoId = pendingYoutubeAutoplayVideoId ?: return
            val webView = getPage()
            if (isDestroyed || webView == null) {
                pendingYoutubeAutoplayVideoId = null
                return
            }

            val currentVideoId = youtubeVideoIdFromWatchUrl(webView.url.orEmpty())
            if (currentVideoId != videoId) {
                val currentUri = Uri.parse(webView.url.orEmpty())
                if (currentUri.path != "/results" && currentUri.path != "/watch") {
                    pendingYoutubeAutoplayVideoId = null
                    return
                }
                if (youtubeAutoplayAttempts < MAX_YOUTUBE_AUTOPLAY_ATTEMPTS) {
                    youtubeAutoplayAttempts++
                    handler.postDelayed(this, YOUTUBE_AUTOPLAY_RETRY_INTERVAL_MS)
                } else {
                    pendingYoutubeAutoplayVideoId = null
                }
                return
            }

            if (mediaState.isPlaying && mediaState.mediaId == videoId) {
                pendingYoutubeAutoplayVideoId = null
                return
            }

            if (youtubeAutoplayAttempts >= MAX_YOUTUBE_AUTOPLAY_ATTEMPTS) {
                pendingYoutubeAutoplayVideoId = null
                Log.w(TAG, "YouTube did not start playing after selecting the first search result")
                return
            }

            youtubeAutoplayAttempts++
            webView.evaluateJavascript(PLAY_SCRIPT, null)
            handler.postDelayed(this, YOUTUBE_AUTOPLAY_RETRY_INTERVAL_MS)
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            if (isDestroyed) return
            try {
                val now = SystemClock.elapsedRealtime()
                // The page never answered (renderer hung, crashed or gone): a missed poll, so the session
                // cannot keep showing a state nobody is confirming any more.
                if (pollPendingSince != 0L && now - pollPendingSince >= POLL_ANSWER_TIMEOUT_MS) {
                    pollPendingSince = 0L
                    updateState(null)
                }
                val active = getPage()
                val fallback = mediaPage?.takeIf { it !== active && isPageOpen(it) }
                val target = active ?: fallback
                currentWebView = target
                if (target == null) {
                    pollPendingSince = 0L
                    updateState(null)
                } else {
                    if (pollPendingSince == 0L) pollPendingSince = now
                    readPage(target, fallback.takeIf { active != null })
                }
            } catch (error: RuntimeException) {
                // This loop is the only thing keeping the car's media controls in sync: it must outlive
                // anything a poll can throw (a WebView destroyed under it, a bad page).
                Log.w(TAG, "media poll failed", error)
            } finally {
                handler.removeCallbacks(this)
                val settling = SystemClock.elapsedRealtime() - pageChangedAt < PAGE_SETTLE_MS
                handler.postDelayed(this, if (hold.isHolding || settling) HOLD_POLL_INTERVAL_MS else MONITOR_INTERVAL_MS)
            }
        }
    }

    // Reads [page]; when it has no media and [fallback] is given, reads that one instead (see mediaPage).
    private fun readPage(page: BrowserPage, fallback: BrowserPage?) {
        val askedAt = SystemClock.elapsedRealtime()
        page.evaluateJavascript(createMonitorScript(page)) { result ->
            // It would throw the seek bar back, or show the controls of the page just left. The next poll is already due.
            if (askedAt <= outdatedAt) {
                pollPendingSince = 0L
                return@evaluateJavascript
            }
            if (fallback != null && page === currentWebView && parseMonitorResult(result)?.optBoolean("found") != true) {
                currentWebView = fallback
                readPage(fallback, null)
            } else {
                onMonitorResult(page, result)
            }
        }
    }

    private fun parseMonitorResult(result: String?): JSONObject? = try {
        when (val parsed = JSONTokener(result ?: "null").nextValue()) {
            is String -> JSONObject(parsed)
            is JSONObject -> parsed
            else -> null // "null": the script threw, or the document was going away
        }
    } catch (error: JSONException) {
        null
    }

    /** The page media commands go to: the one whose media the car shows. */
    private fun controlledPage(): BrowserPage? =
        mediaPage?.takeIf { mediaState.isAvailable && isPageOpen(it) } ?: getPage()

    fun startMonitoring() {
        if (!isDestroyed) {
            handler.removeCallbacks(poll)
            handler.post(poll)
        }
    }

    /** The page moved on to [url] by itself or another tab shows: the time last read may be the previous video's. */
    fun onPageChanged(url: String) {
        if (isDestroyed) return
        // YouTube's home, search and channel pages have no player; a busy one takes seconds to say so.
        val uri = Uri.parse(url)
        if (isYouTubeHost(uri.host.orEmpty()) && uri.path != "/watch" && uri.path?.startsWith("/shorts") != true) {
            awaitingAnswer = true
        }
        readSoon()
    }

    private fun readSoon() {
        if (isDestroyed) return
        pageChangedAt = SystemClock.elapsedRealtime()
        outdatedAt = pageChangedAt
        showOnScreen(mediaState.copy(canSeek = false))
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, COMMAND_POLL_DELAY_MS)
    }

    /** The page on screen starts or ends loading a document; see [showOnScreen]. */
    fun onPageLoading(loading: Boolean) {
        if (loading == isPageLoading) return
        isPageLoading = loading
        if (loading) {
            awaitingAnswer = true
            leavingDocument = lastDocument
        }
        readSoon()
    }

    // No controls between leaving a page and the first answer of the next one: the old media went with it.
    private fun showOnScreen(state: BrowserMediaState) =
        onStateChanged(if (awaitingAnswer) BrowserMediaState.None else state)

    fun stopMonitoring() {
        handler.removeCallbacks(poll)
    }

    fun togglePlayback() {
        if (mediaState.isPlaying) pauseFromMediaSession() else execute(PLAY_SCRIPT)
    }

    fun isPlaying(): Boolean = mediaState.isPlaying

    fun captureCurrentPosition() {
        val webView = controlledPage() ?: return
        if (mediaState.isAvailable) {
            BrowserPreferences.persistMediaCheckpoint(
                applicationContext,
                webView.url ?: getPageUrl(),
                mediaState.mediaId,
                mediaState.positionMs,
                mediaState.durationMs,
                mediaState.title,
                mediaState.artist,
                mediaState.artworkUrl,
                isFullscreen()
            )
        }
        currentWebView = webView
        webView.evaluateJavascript(createMonitorScript(webView)) { result ->
            onMonitorResult(webView, result)
        }
    }

    internal fun playFromMediaSession() {
        execute(PLAY_SCRIPT)
    }

    internal fun searchYouTubeFromMediaSession(query: String?, extras: Bundle? = null) {
        youtubeSearchRequestId++
        pendingYoutubeSearchRequestId = null
        pendingYoutubeSearchTerms = null
        pendingYoutubeAutoplayVideoId = null
        handler.removeCallbacks(youtubeSearchAttempt)
        handler.removeCallbacks(youtubeAutoplayAttempt)

        val searchTerms = resolveMediaSearchTerms(query, extras)
            ?.trim()
            ?.take(MAX_MEDIA_SEARCH_QUERY_LENGTH)
        if (searchTerms.isNullOrBlank()) {
            Log.w(TAG, "Ignoring empty YouTube media search query")
            return
        }

        val webView = getPage()
        if (webView == null) {
            Log.w(TAG, "Cannot search YouTube because there is no active WebView")
            return
        }

        pendingYoutubeSearchRequestId = youtubeSearchRequestId
        pendingYoutubeSearchTerms = searchTerms
        youtubeSearchAttempts = 0
        youtubeAutoplayAttempts = 0
        isYouTubePlaylist = false
        youtubeNextUrl = null
        youtubePreviousUrl = null
        val searchUrl = Uri.parse(YOUTUBE_SEARCH_URL)
            .buildUpon()
            .appendQueryParameter("search_query", searchTerms)
            .appendQueryParameter("sp", YOUTUBE_VIDEO_FILTER)
            .build()
            .toString()
        webView.loadUrl(searchUrl)
        handler.postDelayed(youtubeSearchAttempt, YOUTUBE_SEARCH_RETRY_INTERVAL_MS)
    }

    private fun resolveMediaSearchTerms(query: String?, extras: Bundle?): String? {
        val focusedTerms = when (extras?.getString(MediaStore.EXTRA_MEDIA_FOCUS)) {
            MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE ->
                extras.getString(MediaStore.EXTRA_MEDIA_ARTIST)
            MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE ->
                listOf(
                    extras.getString(MediaStore.EXTRA_MEDIA_ALBUM),
                    extras.getString(MediaStore.EXTRA_MEDIA_ARTIST)
                ).filterNotNull().filter(String::isNotBlank).joinToString(" ")
            MediaStore.Audio.Media.ENTRY_CONTENT_TYPE ->
                listOf(
                    extras.getString(MediaStore.EXTRA_MEDIA_TITLE),
                    extras.getString(MediaStore.EXTRA_MEDIA_ARTIST)
                ).filterNotNull().filter(String::isNotBlank).joinToString(" ")
            MediaStore.Audio.Genres.ENTRY_CONTENT_TYPE ->
                extras.getString(MediaStore.EXTRA_MEDIA_GENRE)
            MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE ->
                extras.getString(MediaStore.EXTRA_MEDIA_PLAYLIST)
            else -> null
        }
        return focusedTerms?.takeIf(String::isNotBlank) ?: query
    }

    internal fun pauseFromMediaSession() {
        hold.pauseRequested()
        execute(PAUSE_SCRIPT)
    }

    internal fun seekTo(positionMs: Long) {
        if (!mediaState.canSeek) return
        val target = positionMs.coerceIn(0L, mediaState.durationMs)
        outdatedAt = SystemClock.elapsedRealtime()
        seekToPosition(target)
        // Shown at once: until the next poll the seek bar would jump back to the old position.
        publishState(mediaState.copy(positionMs = target, positionReadAtMs = outdatedAt))
    }

    internal fun seekBy(deltaMs: Long) {
        if (!mediaState.canSeek) return
        // Relative to the live position: mediaState.positionMs is up to one poll stale, which breaks repeated seeks.
        execute(SEEK_BY_SCRIPT.replace("__AA_BROWSER_SEEK_DELTA__", (deltaMs / 1_000.0).toString()))
    }

    private fun seekToPosition(positionMs: Long) {
        val seconds = positionMs / 1_000.0
        execute(
            """
                (function() {
                  $MAIN_PLAYER_JS
                  if (player && typeof player.seekTo === "function") {
                    player.seekTo($seconds, true);
                    return;
                  }
                  const media = main || Array.from(document.querySelectorAll("video,audio"))
                    .find(item => !item.error && Number.isFinite(item.duration));
                  if (media) media.currentTime = Math.min($seconds, media.duration);
                })();
            """.trimIndent()
        )
    }

    fun skipNext() {
        when {
            isYouTubePage() && mediaState.canSkipNext -> execute(YOUTUBE_NEXT_SCRIPT)
            isYouTubePage() && isYouTubePlaylist ->
                youtubeNextUrl?.let(::navigateToPlaylistUrl) ?: execute(YOUTUBE_PLAYLIST_NEXT_SCRIPT)
            isYouTubePage() -> execute(YOUTUBE_NEXT_SCRIPT)
            else -> execute(NEXT_SCRIPT)
        }
    }

    // On-screen previous/next use the same tap/hold handling as car keys, but act on this browser's WebView.
    fun dispatchMediaKey(event: KeyEvent) {
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> handleMediaKey(event, 1L)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> handleMediaKey(event, -1L)
        }
    }

    // Tap skips, hold seeks. Timed on receipt: head units don't fill repeatCount/downTime/eventTime reliably.
    internal fun handleMediaKey(event: KeyEvent, direction: Long) {
        if (isDestroyed) return
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (heldMediaKeyDirection == 0L) {
                heldMediaKeyDirection = direction
                heldMediaKeySeeks = 0
                handler.postDelayed(heldMediaKeySeek, LONG_PRESS_MS)
            }
            KeyEvent.ACTION_UP -> {
                handler.removeCallbacks(heldMediaKeySeek)
                heldMediaKeyDirection = 0L
                if (heldMediaKeySeeks == 0 && !event.isCanceled) {
                    if (direction > 0) skipNext() else skipPrevious()
                }
            }
        }
    }

    // Chromium (the car's WebView 95 included) ignores requestFullscreen() without a user activation, and a scripted
    // click carries none. Tap the player's top-left corner first (it only toggles the controls) so the click has one.
    fun toggleFullscreen() {
        val webView = getPage() ?: return
        if (isFullscreen()) {
            execute(FULLSCREEN_SCRIPT)
            return
        }
        webView.evaluateJavascript(PLAYER_CORNER_SCRIPT) { result ->
            val point = result?.trim('"')?.split(',')?.mapNotNull(String::toFloatOrNull)
            if (point?.size == 2 && webView === getPage()) tapWebView(webView, point[0], point[1])
            handler.postDelayed({ execute(FULLSCREEN_SCRIPT) }, TAP_TO_CLICK_DELAY_MS)
        }
    }

    private fun tapWebView(webView: BrowserPage, x: Float, y: Float) {
        val downTime = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            webView.view.dispatchTouchEvent(event)
            event.recycle()
        }
    }

    /** Opens the mix, starts it, and maximizes the player once it is playing. */
    fun playYouTubeMix(mix: YouTubeMix) {
        val webView = getPage() ?: return
        pendingYoutubeSearchRequestId = null
        pendingYoutubeSearchTerms = null
        handler.removeCallbacks(youtubeSearchAttempt)
        isYouTubePlaylist = false
        youtubeNextUrl = null
        youtubePreviousUrl = null
        pendingFullscreenMediaId = mix.videoId
        pendingFullscreenAttempts = 0
        webView.loadUrl(mix.watchUrl)
        scheduleYoutubeAutoplay(mix.videoId)
    }

    /**
     * Enumerates the signed-in user's mixes from the current YouTube page. The result is empty when
     * unavailable and null when the page was not ready to be asked yet (call again later).
     */
    fun loadYouTubeMixes(onResult: (List<YouTubeMix>?) -> Unit) {
        val webView = getPage()
        if (isDestroyed || webView == null || !isYouTubePage()) {
            onResult(emptyList())
            return
        }
        val requestId = ++mixesRequestId
        var attempts = 0
        var restarts = 0
        webView.evaluateJavascript(YOUTUBE_MIXES_START_SCRIPT, null)
        val read = object : Runnable {
            override fun run() {
                if (isDestroyed || requestId != mixesRequestId) return
                val current = getPage()
                if (current == null) {
                    onResult(emptyList())
                    return
                }
                current.evaluateJavascript(YOUTUBE_MIXES_READ_SCRIPT) { result ->
                    if (isDestroyed || requestId != mixesRequestId) return@evaluateJavascript
                    if (result == null || result == "null") {
                        // The document changed under us (navigation or tab switch): start over on this page.
                        // Before this, tapping a video mid-enumeration meant a silent 60 s wait, an empty result
                        // and a 2 min backoff, so the list only ever appeared once a video had played to the end.
                        if (++restarts > MAX_MIXES_RESTARTS) {
                            Log.i(TAG, "YouTube mixes: page kept changing, giving up for now")
                            onResult(emptyList())
                            return@evaluateJavascript
                        }
                        attempts = 0
                        current.evaluateJavascript(YOUTUBE_MIXES_START_SCRIPT, null)
                        handler.postDelayed(this, MIXES_READ_INTERVAL_MS)
                        return@evaluateJavascript
                    }
                    val timedOut = ++attempts >= MAX_MIXES_READ_ATTEMPTS
                    val outcome = YouTubeMixesParser.parse(result, acceptPartial = timedOut)
                    when {
                        outcome != null -> {
                            Log.i(TAG, "YouTube mixes: ${outcome.mixes.size} found (page ready=${!outcome.pageNotReady}, partial=$timedOut)")
                            onResult(if (outcome.pageNotReady) null else outcome.mixes)
                        }
                        !timedOut -> handler.postDelayed(this, MIXES_READ_INTERVAL_MS)
                        else -> {
                            Log.i(TAG, "YouTube mixes: timed out without a readable result")
                            onResult(emptyList())
                        }
                    }
                }
            }
        }
        handler.postDelayed(read, MIXES_READ_INTERVAL_MS)
    }


    fun skipPrevious() {
        val webView = controlledPage()
        if (isDestroyed || webView == null || !mediaState.canSeek) {
            skipToPreviousTrack()
            return
        }
        webView.evaluateJavascript(CURRENT_POSITION_SCRIPT) { result ->
            val positionSeconds = result?.toDoubleOrNull() ?: 0.0
            if (positionSeconds > RESTART_INSTEAD_OF_PREVIOUS_SECONDS) seekToPosition(0L) else skipToPreviousTrack()
        }
    }

    private fun skipToPreviousTrack() {
        when {
            isYouTubePage() && mediaState.canSkipPrevious -> execute(YOUTUBE_PREVIOUS_SCRIPT)
            isYouTubePage() && isYouTubePlaylist ->
                youtubePreviousUrl?.let(::navigateToPlaylistUrl) ?: execute(YOUTUBE_PLAYLIST_PREVIOUS_SCRIPT)
            isYouTubePage() -> execute(YOUTUBE_PREVIOUS_SCRIPT)
            else -> execute(PREVIOUS_SCRIPT)
        }
    }

    fun destroy() {
        if (isDestroyed) return
        isDestroyed = true
        artworkRequestId++
        artworkExecutor.shutdownNow()
        handler.removeCallbacksAndMessages(null)
        BrowserMediaSessionRegistry.detach(this)
    }

    private fun onMonitorResult(webView: BrowserPage, result: String?) {
        if (isDestroyed || webView !== currentWebView) return

        pollPendingSince = 0L
        val data = parseMonitorResult(result)
        if (data != null) {
            lastDocument = data.optDouble("document")
            // The old document again counts only when the load ended without replacing it (a download, a stopped load).
            if (lastDocument != leavingDocument || !isPageLoading) awaitingAnswer = false
        }
        val scriptError = data?.optString("error").orEmpty()
        if (data == null || scriptError.isNotEmpty()) {
            // A missed poll like any other: silently ignoring it left the last state on the car forever.
            if (mediaState.isAvailable) Log.w(TAG, "media monitor gave no state: ${scriptError.ifEmpty { result }}")
            updateState(null)
            return
        }
        if (data.optBoolean("found")) {
            if (mediaPage !== webView) Log.i(TAG, "car media now follows ${webView.url}")
            mediaPage = webView
        }
        unmuteMutedMedia(webView, data)
        updateState(data)
        if (data.optBoolean("isYouTube")) onYouTubePagePolled()
    }

    // Players can start muted at any point (startup, autoplay, a skip, a restored session), so check every poll.
    // MONITOR_SCRIPT only reports "muted" for a main player that started muted, never for a mute the user chose.
    private fun unmuteMutedMedia(webView: BrowserPage, data: JSONObject) {
        if (!data.optBoolean("playing") || !data.optBoolean("muted")) return
        Log.i(TAG, "media ${data.optString("mediaId")} is playing muted, unmuting")
        webView.evaluateJavascript(UNMUTE_SCRIPT, null)
    }

    private fun updateState(data: JSONObject?) {
        val now = SystemClock.elapsedRealtime()
        if (data == null || !data.optBoolean("found")) {
            // YouTube swapping videos or ads, a page mid-navigation or a renderer that did not answer can miss
            // polls. Tearing the session down for that blanks the car's media controls and drops the playback
            // notification, so the last state is kept until the hold runs out.
            if (mediaState.isAvailable && hold.keepOnMiss(now)) {
                Log.i(TAG, "media poll found nothing, keeping ${mediaState.mediaId}")
                // Kept for the car's media card only. On screen the controls go as soon as the page says it has no
                // media; while it does not answer they stay, without a time.
                showOnScreen(if (data == null) mediaState.copy(canSeek = false) else BrowserMediaState.None)
                return
            }
            hold.reset()
            isYouTubePlaylist = false
            youtubeNextUrl = null
            youtubePreviousUrl = null
            artworkRequestId++
            artworkUrl = null
            artworkBitmap = null
            lastMetadataKey = null
            lastCompleteState = null
            artworkAttemptUrl = null
            publishState(BrowserMediaState.None)
            publishSessionState(BrowserMediaState.None, updateMetadata = true)
            return
        }

        isYouTubePlaylist = data.optBoolean("isPlaylist")
        youtubeNextUrl = validatedYouTubePlaylistUrl(data.optString("nextUrl"))
        youtubePreviousUrl = validatedYouTubePlaylistUrl(data.optString("previousUrl"))
        val pageUrl = currentWebView?.url ?: getPageUrl()
        val fallbackTitle = getPageTitle().ifBlank { pageUrl }
        val mediaId = data.optString("mediaId").ifBlank { pageUrl }
        val complete = data.optBoolean("metadataComplete")
        incompletePolls = if (complete) 0 else incompletePolls + 1
        // YouTube's player data and page title lag the URL while it swaps videos or plays an ad. Keep the last complete
        // title/artist/thumbnail instead of publishing the previous page title and host name: always for the same video,
        // and for a few polls after a switch so the car shows the old track briefly rather than a mix of both.
        val known = lastCompleteState?.takeIf {
            !complete && (it.mediaId == mediaId || incompletePolls < MAX_MISSED_POLLS)
        }
        val positionMs = (data.optDouble("position", 0.0) * 1_000.0).toLong().coerceAtLeast(0L)
        val newState = BrowserMediaState(
            isAvailable = true,
            // Held as playing through a video change; see MediaHold.
            isPlaying = hold.playing(data.optBoolean("playing"), data.optBoolean("paused"), now),
            canSkipPrevious = data.optBoolean("hasPrevious"),
            canSkipNext = data.optBoolean("hasNext"),
            hasFullscreenButton = data.optBoolean("hasFullscreenButton"),
            title = known?.title ?: data.optString("title").ifBlank { fallbackTitle },
            artist = known?.artist ?: data.optString("artist")
                .ifBlank { Uri.parse(pageUrl).host.orEmpty().ifBlank { applicationContext.packageName } },
            album = known?.album ?: data.optString("album").ifBlank { Uri.parse(pageUrl).host.orEmpty() },
            mediaId = mediaId,
            mediaUri = data.optString("mediaUri").ifBlank { pageUrl },
            artworkUrl = known?.artworkUrl ?: data.optString("artwork").takeIf(::isSupportedArtworkUrl),
            positionMs = positionMs,
            durationMs = (data.optDouble("duration", 0.0) * 1_000.0).toLong().coerceAtLeast(0L),
            canSeek = data.optBoolean("canSeek"),
            // An ad or buffering "plays" with the time standing still: the seek bar must not run on from there.
            positionReadAtMs = now.takeIf { mediaId != mediaState.mediaId || positionMs != mediaState.positionMs }
        )
        val restoringPosition = currentWebView?.let { restoreMediaPosition(it, pageUrl, newState) } == true
        if (!restoringPosition) {
            BrowserPreferences.persistMediaCheckpoint(
                applicationContext,
                pageUrl,
                newState.mediaId,
                newState.positionMs,
                newState.durationMs,
                newState.title,
                newState.artist,
                newState.artworkUrl,
                isFullscreen()
            )
        }
        publishState(newState)
        if (keepMaximized && newState.isPlaying && newState.hasFullscreenButton && !isFullscreen() &&
            pendingFullscreenMediaId != newState.mediaId
        ) {
            pendingFullscreenMediaId = newState.mediaId
            pendingFullscreenAttempts = 0
        }
        // Only the tab on screen can be maximized; media from a background tab waits until its tab is shown.
        if (pendingFullscreenMediaId == newState.mediaId && newState.isPlaying && newState.hasFullscreenButton &&
            currentWebView === getPage()
        ) {
            // The button appears late and clicks get swallowed while the player comes up, so retry for ~30 s.
            if (isFullscreen() || pendingFullscreenAttempts >= MAX_PENDING_FULLSCREEN_ATTEMPTS) {
                Log.i(TAG, "pending fullscreen done (fullscreen=${isFullscreen()}, attempts=$pendingFullscreenAttempts)")
                pendingFullscreenMediaId = null
            } else {
                pendingFullscreenAttempts++
                Log.i(TAG, "maximizing player (attempt $pendingFullscreenAttempts)")
                toggleFullscreen()
            }
        }
        // GeckoView: YouTube only cues a video opened by URL (restored page, bookmark, link), where the WebView
        // build plays it right away. Start it once, as the WebView build does; never again after a pause.
        if (data.optInt("playerState", -2) == YOUTUBE_STATE_CUED && newState.mediaId != startedCuedMediaId &&
            YOUTUBE_VIDEO_ID_REGEX.matches(newState.mediaId)
        ) {
            startedCuedMediaId = newState.mediaId
            Log.i(TAG, "starting cued video ${newState.mediaId}")
            execute(PLAY_SCRIPT)
        }
        if (newState.isPlaying && newState.mediaId == pendingYoutubeAutoplayVideoId) {
            pendingYoutubeAutoplayVideoId = null
            handler.removeCallbacks(youtubeAutoplayAttempt)
        }

        val metadataKey = listOf(
            newState.mediaId,
            newState.title,
            newState.artist,
            newState.album,
            newState.artworkUrl.orEmpty(),
            newState.durationMs
        ).joinToString("\u0000")
        if (complete) lastCompleteState = newState
        // Every poll: also re-send when the system session no longer shows this media (another shell, the
        // resumable placeholder or a restarted service replaced it), so the car never keeps a stale title or thumbnail.
        val drifted = metadataKey == lastMetadataKey &&
            BrowserMediaSessionRegistry.isActive(this) && !sessionShows(newState)
        if (drifted) Log.i(TAG, "media session showed stale metadata, re-publishing ${newState.mediaId}")
        // A playing shell that is about to take the session over from another one brings its metadata along.
        val takingOver = newState.isPlaying && !BrowserMediaSessionRegistry.isActive(this)
        val updateMetadata = metadataKey != lastMetadataKey || drifted || takingOver
        lastMetadataKey = metadataKey
        updateArtwork(newState.artworkUrl)
        publishSessionState(newState, updateMetadata)
        verifySessionPlayback(newState)
    }

    // Reads the playback state back from the system (what the car's media card sees, not our own copy) and
    // publishes everything again if it is not what was just sent.
    private fun verifySessionPlayback(state: BrowserMediaState) {
        if (!BrowserMediaSessionRegistry.isActive(this)) return
        val expected = if (state.isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        val shown = (mediaSession.controller.mediaController as? android.media.session.MediaController)
            ?.playbackState?.state
        if (shown == expected && mediaSession.isActive) return
        Log.w(TAG, "media session out of sync (state=$shown active=${mediaSession.isActive}, expected $expected), re-publishing")
        publishSessionState(state, updateMetadata = true)
    }

    private fun sessionShows(state: BrowserMediaState): Boolean {
        val shown = mediaSession.controller.metadata ?: return false
        return shown.getString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID) == state.mediaId &&
            shown.getString(MediaMetadataCompat.METADATA_KEY_TITLE) == state.title &&
            shown.getBitmap(MediaMetadataCompat.METADATA_KEY_ART) != null
    }

    private fun publishState(state: BrowserMediaState) {
        val uiStateChanged = state.isAvailable != mediaState.isAvailable ||
            state.isPlaying != mediaState.isPlaying ||
            state.canSkipPrevious != mediaState.canSkipPrevious ||
            state.canSkipNext != mediaState.canSkipNext ||
            state.hasFullscreenButton != mediaState.hasFullscreenButton
        mediaState = state
        // Every poll, not only on a change of the buttons: the seek bar follows the position.
        showOnScreen(state)
        if (uiStateChanged) {
            Log.i(TAG, "media: available=${state.isAvailable} playing=${state.isPlaying} fullscreenButton=${state.hasFullscreenButton} id=${state.mediaId}")
        }
    }

    private fun restoreMediaPosition(
        webView: BrowserPage,
        pageUrl: String,
        state: BrowserMediaState
    ): Boolean {
        val checkpoint = pendingMediaRestore ?: return false
        val checkpointIsYouTubeVideo = YOUTUBE_VIDEO_ID_REGEX.matches(checkpoint.mediaId)
        if (checkpoint.mediaId != state.mediaId) {
            val waitingForYouTubeVideoId = checkpointIsYouTubeVideo &&
                isYouTubeHost(Uri.parse(pageUrl).host.orEmpty()) &&
                !YOUTUBE_VIDEO_ID_REGEX.matches(state.mediaId)
            if (waitingForYouTubeVideoId) return true
            clearMediaPositionRestore()
            return false
        }
        if (checkpoint.pageUrl != pageUrl && !checkpointIsYouTubeVideo) {
            clearMediaPositionRestore()
            return false
        }
        if (checkpoint.isFullscreen && !mediaFullscreenRestoreScheduled) {
            mediaFullscreenRestoreScheduled = true
            pendingFullscreenMediaId = checkpoint.mediaId
            pendingFullscreenAttempts = 0
        }
        if (!state.canSeek || state.durationMs <= 0L) {
            return waitForMediaPositionRestore()
        }

        val targetPositionMs = checkpoint.positionMs.coerceAtMost(state.durationMs - 1_000L)
        if (targetPositionMs <= 0L) {
            clearMediaPositionRestore()
            return false
        }
        if (kotlin.math.abs(state.positionMs - targetPositionMs) <= MEDIA_POSITION_RESTORE_TOLERANCE_MS) {
            clearMediaPositionRestore()
            return false
        }
        if (mediaPositionRestoreAttempts >= MAX_MEDIA_POSITION_RESTORE_ATTEMPTS) {
            Log.w(TAG, "Could not restore the saved media position after multiple seek attempts")
            clearMediaPositionRestore()
            return false
        }

        mediaPositionRestoreAttempts++
        if (!mediaPositionRestoreSeekIssued) {
            mediaPositionRestoreSeekIssued = true
            onMediaPositionRestoreAttempted()
            val targetSeconds = targetPositionMs / 1_000.0
            webView.evaluateJavascript(createSeekScript(targetSeconds), null)
        }
        return true
    }

    private fun waitForMediaPositionRestore(): Boolean {
        if (mediaPositionRestoreAttempts >= MAX_MEDIA_POSITION_RESTORE_ATTEMPTS) {
            Log.w(TAG, "Media did not become seekable while restoring its saved position")
            clearMediaPositionRestore()
            return false
        }
        mediaPositionRestoreAttempts++
        return true
    }

    // In-memory only: the phone and car shells each restore from the same checkpoint, and the next poll
    // overwrites it anyway, so clearing it here would rob the other shell of its restore.
    private fun clearMediaPositionRestore() {
        pendingMediaRestore = null
        mediaPositionRestoreAttempts = 0
        mediaPositionRestoreSeekIssued = false
    }

    private fun createSeekScript(positionSeconds: Double): String =
        SEEK_TO_POSITION_SCRIPT.replace("__AA_BROWSER_SEEK_SECONDS__", positionSeconds.toString())

    private fun publishSessionState(state: BrowserMediaState, updateMetadata: Boolean) {
        val metadata = if (updateMetadata && state.isAvailable) buildMetadata(state) else null
        BrowserMediaSessionRegistry.updateState(
            controller = this,
            state = state,
            metadata = metadata,
            playbackState = buildPlaybackState(state),
            updateMetadata = updateMetadata
        )
    }

    private fun buildMetadata(state: BrowserMediaState): MediaMetadataCompat =
        MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, state.mediaId)
            .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_URI, state.mediaUri)
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, state.title)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, state.title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, state.artist)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, state.artist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, state.album)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_DESCRIPTION, state.album)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, state.durationMs)
            .apply {
                state.artworkUrl?.let { artwork ->
                    putString(MediaMetadataCompat.METADATA_KEY_ART_URI, artwork)
                    putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, artwork)
                    putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI, artwork)
                }
                (artworkBitmap ?: appIcon)?.let { bitmap ->
                    putBitmap(MediaMetadataCompat.METADATA_KEY_ART, bitmap)
                    putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, bitmap)
                    putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, bitmap)
                }
            }
            .build()

    private fun buildPlaybackState(state: BrowserMediaState): PlaybackStateCompat {
        var actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or
            PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH
        if (state.canSkipPrevious) actions = actions or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
        if (state.canSkipNext) actions = actions or PlaybackStateCompat.ACTION_SKIP_TO_NEXT
        if (state.canSeek) {
            actions = actions or PlaybackStateCompat.ACTION_SEEK_TO or
                PlaybackStateCompat.ACTION_FAST_FORWARD or
                PlaybackStateCompat.ACTION_REWIND
        }
        return PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(
                when {
                    !state.isAvailable -> PlaybackStateCompat.STATE_NONE
                    state.isPlaying -> PlaybackStateCompat.STATE_PLAYING
                    else -> PlaybackStateCompat.STATE_PAUSED
                },
                if (state.canSeek) state.positionMs else PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN,
                if (state.isPlaying) 1f else 0f,
                SystemClock.elapsedRealtime()
            )
            .build()
    }

    private fun updateArtwork(url: String?) {
        if (url == artworkUrl) return
        artworkUrl = url
        artworkBitmap = null
        val requestId = ++artworkRequestId
        if (url.isNullOrBlank()) return
        if (url != artworkAttemptUrl) {
            artworkAttemptUrl = url
            artworkAttempts = 0
        }
        artworkAttempts++

        artworkExecutor.execute {
            val bitmap = downloadArtwork(url)
            handler.post {
                if (isDestroyed || requestId != artworkRequestId || url != artworkUrl) return@post
                if (bitmap == null && artworkAttempts < MAX_ARTWORK_ATTEMPTS) {
                    // A dropped request on the car's connection would leave the app icon for the whole video:
                    // forget the URL so the next poll downloads it again.
                    Log.w(TAG, "artwork download failed (attempt $artworkAttempts), retrying on next poll")
                    artworkUrl = null
                    return@post
                }
                artworkBitmap = bitmap ?: appIcon
                publishSessionState(mediaState, updateMetadata = true)
            }
        }
    }

    private fun downloadArtwork(url: String): Bitmap? {
        val connection = try {
            URL(url).openConnection() as? HttpURLConnection ?: return null
        } catch (error: IOException) {
            Log.w(TAG, "Could not open media artwork URL", error)
            return null
        }
        return try {
            connection.connectTimeout = ARTWORK_TIMEOUT_MS
            connection.readTimeout = ARTWORK_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            if (connection.contentLengthLong > MAX_ARTWORK_BYTES) return null
            // InputStream.readNBytes is API 33; read at most MAX_ARTWORK_BYTES + 1 by hand for API 30.
            val bytes = connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                while (out.size() <= MAX_ARTWORK_BYTES) {
                    val read = input.read(buffer, 0, minOf(buffer.size, MAX_ARTWORK_BYTES + 1 - out.size()))
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            if (bytes.size > MAX_ARTWORK_BYTES) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val sampleSize = maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / MAX_ARTWORK_DIMENSION)
            BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sampleSize }
            )
        } catch (error: IOException) {
            Log.w(TAG, "Could not download media artwork", error)
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun createAppIcon(): Bitmap? {
        val drawable = applicationContext.packageManager
            .getApplicationIcon(applicationContext.applicationInfo)
        val size = APP_ICON_SIZE_PX
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { bitmap ->
            Canvas(bitmap).also { canvas ->
                drawable.setBounds(0, 0, size, size)
                drawable.draw(canvas)
            }
        }
    }

    private fun isYouTubePage(): Boolean {
        val host = Uri.parse(controlledPage()?.url ?: getPageUrl()).host ?: return false
        return isYouTubeHost(host)
    }

    private fun youtubeVideoIdFromWatchUrl(candidate: String): String? {
        val uri = Uri.parse(candidate)
        if (uri.scheme != "https" || !isYouTubeHost(uri.host.orEmpty()) || uri.path != "/watch") return null
        return uri.getQueryParameter("v")
            ?.takeIf { YOUTUBE_VIDEO_ID_REGEX.matches(it) }
    }

    private fun youtubeWatchUrl(videoId: String): String =
        Uri.parse(YOUTUBE_WATCH_URL)
            .buildUpon()
            .appendQueryParameter("v", videoId)
            .build()
            .toString()

    private fun scheduleYoutubeAutoplay(videoId: String) {
        pendingYoutubeAutoplayVideoId = videoId
        youtubeAutoplayAttempts = 0
        handler.removeCallbacks(youtubeAutoplayAttempt)
        handler.postDelayed(youtubeAutoplayAttempt, YOUTUBE_AUTOPLAY_RETRY_INTERVAL_MS)
    }

    private fun isSupportedArtworkUrl(candidate: String): Boolean {
        val uri = Uri.parse(candidate)
        return uri.scheme == "https" && !uri.host.isNullOrBlank()
    }

    private fun validatedYouTubePlaylistUrl(candidate: String?): String? {
        if (candidate.isNullOrBlank()) return null
        val target = Uri.parse(candidate)
        val targetHost = target.host ?: return null
        if (target.scheme != "https" || !isYouTubeHost(targetHost)) return null

        val currentUri = Uri.parse(controlledPage()?.url ?: getPageUrl())
        val currentListId = currentUri.getQueryParameter("list")
        val targetListId = target.getQueryParameter("list")
        if (currentListId != null && targetListId != null && targetListId != currentListId) return null
        if (currentListId != null && targetListId == null) {
            return target.buildUpon().appendQueryParameter("list", currentListId).build().toString()
        }
        return target.toString()
    }

    private fun navigateToPlaylistUrl(url: String) {
        if (isDestroyed) return
        val webView = controlledPage() ?: return
        webView.evaluateJavascript("location.assign(${JSONObject.quote(url)});", null)
        youtubeNextUrl = null
        youtubePreviousUrl = null
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, 500L)
    }

    private fun execute(script: String) {
        if (isDestroyed) return
        val webView = controlledPage() ?: return
        val source = script.replace(BROWSER_URL_PLACEHOLDER, JSONObject.quote(webView.url ?: getPageUrl()))
        webView.evaluateJavascript(source, null)
        // Re-read the page right after a command so the car sees play/pause/skip now, not on the next 3 s poll
        // (users pressed again when nothing changed, toggling playback back).
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, COMMAND_POLL_DELAY_MS)
    }

    private fun createMonitorScript(page: BrowserPage): String =
        MONITOR_SCRIPT.replace(BROWSER_URL_PLACEHOLDER, JSONObject.quote(page.url ?: getPageUrl()))

    private companion object {
        const val MONITOR_INTERVAL_MS = 3_000L
        const val COMMAND_POLL_DELAY_MS = 300L
        // Longest unclear stretch ridden out as "still playing". Measured on m.youtube.com: 10.6 s from the end of
        // a video to the next one starting ("up next" countdown), plus a poll that can be 3 s old.
        const val HOLD_MS = 20_000L
        const val YOUTUBE_STATE_CUED = 5
        // The same, for a page that shows no media at all or stops answering.
        const val MISS_HOLD_MS = 10_000L
        const val HOLD_POLL_INTERVAL_MS = 1_000L
        const val PAGE_SETTLE_MS = 10_000L
        const val POLL_ANSWER_TIMEOUT_MS = 2_500L
        const val MAX_MISSED_POLLS = 3
        const val TAP_TO_CLICK_DELAY_MS = 150L
        const val MAX_ARTWORK_ATTEMPTS = 3
        const val RESTART_INSTEAD_OF_PREVIOUS_SECONDS = 10.0
        const val LONG_PRESS_MS = 500L
        const val HELD_KEY_SEEK_INTERVAL_MS = 500L
        const val MAX_HELD_KEY_SEEKS = 20
        const val MAX_MEDIA_POSITION_RESTORE_ATTEMPTS = 8
        const val MEDIA_POSITION_RESTORE_TOLERANCE_MS = 5_000L
        const val BROWSER_URL_PLACEHOLDER = "__AA_BROWSER_CURRENT_URL__"
        const val TAG = "BrowserWebMedia"
        const val ARTWORK_TIMEOUT_MS = 5_000
        const val MAX_ARTWORK_BYTES = 5 * 1024 * 1024
        const val MAX_ARTWORK_DIMENSION = 512
        const val APP_ICON_SIZE_PX = 256
        const val MAX_MEDIA_SEARCH_QUERY_LENGTH = 200
        const val MAX_YOUTUBE_SEARCH_ATTEMPTS = 15
        const val MAX_YOUTUBE_AUTOPLAY_ATTEMPTS = 20
        const val YOUTUBE_SEARCH_RETRY_INTERVAL_MS = 1_000L
        const val YOUTUBE_AUTOPLAY_RETRY_INTERVAL_MS = 1_000L
        const val YOUTUBE_SEARCH_URL = "https://www.youtube.com/results"
        const val YOUTUBE_WATCH_URL = "https://www.youtube.com/watch"
        const val YOUTUBE_VIDEO_FILTER = "EgIQAQ=="
        // 60 s: the chip paging plus seed-video lookups took longer than 15 s on a mobile connection and the
        // whole run was being discarded.
        const val MAX_MIXES_READ_ATTEMPTS = 120
        const val MAX_MIXES_RESTARTS = 8
        // Observed: three clicks in a row ignored right after a return, the player still coming up; a tenth
        // poll (30 s) has always been enough.
        const val MAX_PENDING_FULLSCREEN_ATTEMPTS = 10
        const val MIXES_READ_INTERVAL_MS = 500L
        val YOUTUBE_VIDEO_ID_REGEX = Regex("[A-Za-z0-9_-]{11}")
        // Runs inside the signed-in YouTube page: walks ytInitialData, then asks InnerTube (signed with the
        // page's SAPISID, as YouTube's own JS does) for the home feed and its "Mixes" chip, and resolves a
        // seed video through `next` for mixes without one. Mix cards are lockupViewModel (www) or
        // radioRenderer/compactRadioRenderer (m.youtube.com); mix playlist ids start with "RD".
        val YOUTUBE_MIXES_START_SCRIPT = """
            (function() {
              const state = { done: false, notReady: false, items: [] };
              window.__aaBrowserMixes = state;
              const mixes = new Map();
              const finish = function() {
                state.items = Array.from(mixes.values()).filter(function(m) { return !!m.videoId; });
                state.done = true;
              };
              try {
                const cfg = function(k) {
                  try { return window.ytcfg && window.ytcfg.get(k); } catch (_) { return undefined; }
                };
                if (!cfg("INNERTUBE_CONTEXT")) { state.notReady = true; finish(); return; }
                const origin = location.origin;
                const sidMatch = document.cookie.match(/(?:^|;\s*)(?:SAPISID|__Secure-3PAPISID)=([^;]+)/);
                const sid = sidMatch ? sidMatch[1] : "";
                const text = function(t) {
                  if (!t) return "";
                  return t.simpleText || t.content ||
                    Array.from(t.runs || []).map(function(r) { return r.text; }).join("");
                };
                const unwrap = function(c) { return c && (c.innertubeCommand || c.command || c); };
                const watchOf = function(e) { return (e && (e.watchEndpoint || e.watchPlaylistEndpoint)) || {}; };
                const lastUrl = function(list) {
                  const url = list && list.length ? String(list[list.length - 1].url || "") : "";
                  return url.indexOf("//") === 0 ? "https:" + url : url;
                };
                const add = function(m) {
                  const id = String(m.playlistId || "");
                  if (id.indexOf("RD") !== 0 || mixes.has(id)) return;
                  mixes.set(id, { playlistId: id, title: m.title || "", thumbnail: m.thumbnail || "",
                    videoId: m.videoId || "" });
                };
                const walk = function(n, depth) {
                  if (!n || typeof n !== "object" || depth > 80) return;
                  if (Array.isArray(n)) { Array.from(n).forEach(function(x) { walk(x, depth + 1); }); return; }
                  const lv = n.lockupViewModel;
                  if (lv && lv.contentType !== "LOCKUP_CONTENT_TYPE_VIDEO") {
                    const context = lv.rendererContext && lv.rendererContext.commandContext;
                    const w = watchOf(unwrap(context && context.onTap));
                    const img = lv.contentImage || {};
                    const collection = img.collectionThumbnailViewModel;
                    const tv = (collection && collection.primaryThumbnail && collection.primaryThumbnail.thumbnailViewModel) ||
                      img.thumbnailViewModel || {};
                    const isMix = lv.contentType === "LOCKUP_CONTENT_TYPE_MIX" ||
                      JSON.stringify(tv.overlays || []).indexOf("\"imageName\":\"MIX\"") >= 0;
                    const id = lv.contentId || w.playlistId || "";
                    if (isMix || id.indexOf("RD") === 0) {
                      const meta = lv.metadata && lv.metadata.lockupMetadataViewModel;
                      add({ playlistId: id, title: text(meta && meta.title),
                        thumbnail: lastUrl(tv.image && tv.image.sources), videoId: w.videoId });
                    }
                  }
                  // radioRenderer / compactRadioRenderer / compactStationRenderer / playlistRenderer all look
                  // like this; objects with their own videoId are videos inside a mix, not the mix itself.
                  if (!n.videoId && n.title && n.thumbnail) {
                    const w = watchOf(n.navigationEndpoint);
                    add({ playlistId: n.playlistId || w.playlistId, title: text(n.title),
                      thumbnail: lastUrl(n.thumbnail.thumbnails), videoId: w.videoId });
                  }
                  Object.keys(n).forEach(function(k) { walk(n[k], depth + 1); });
                };
                const findMixesChip = function(root) {
                  let found = null;
                  (function f(n, depth) {
                    if (found || !n || typeof n !== "object" || depth > 80) return;
                    if (Array.isArray(n)) { Array.from(n).forEach(function(x) { f(x, depth + 1); }); return; }
                    const chip = n.chipCloudChipRenderer;
                    if (chip && /^mixes${'$'}/i.test(text(chip.text))) { found = chip; return; }
                    Object.keys(n).forEach(function(k) { f(n[k], depth + 1); });
                  })(root, 0);
                  return found;
                };
                const api = function(endpoint, body, clientOverride) {
                  const baseContext = cfg("INNERTUBE_CONTEXT");
                  if (!baseContext) return Promise.reject(new Error("no innertube context"));
                  const context = JSON.parse(JSON.stringify(baseContext));
                  Object.assign(context.client, clientOverride || {});
                  const ts = Math.floor(Date.now() / 1000);
                  return crypto.subtle.digest("SHA-1", new TextEncoder().encode(ts + " " + sid + " " + origin))
                    .then(function(digest) {
                      const hash = Array.from(new Uint8Array(digest))
                        .map(function(b) { return ("0" + b.toString(16)).slice(-2); }).join("");
                      const headers = {
                        "Content-Type": "application/json",
                        "X-Origin": origin,
                        "X-Goog-AuthUser": String(cfg("SESSION_INDEX") || 0),
                        "X-Goog-Visitor-Id": cfg("VISITOR_DATA") || "",
                        "X-Youtube-Client-Name": String(cfg("INNERTUBE_CONTEXT_CLIENT_NAME") || ""),
                        "X-Youtube-Client-Version": cfg("INNERTUBE_CLIENT_VERSION") || "",
                        "X-Youtube-Bootstrap-Logged-In": "true"
                      };
                      if (sid) headers["Authorization"] = "SAPISIDHASH " + ts + "_" + hash;
                      if (cfg("DELEGATED_SESSION_ID")) headers["X-Goog-PageId"] = cfg("DELEGATED_SESSION_ID");
                      // GeckoView runs this in an extension context, whose own fetch is not the page's (no
                      // signed-in cookies); content.fetch is the page's there, and does not exist in a WebView.
                      const pageFetch = typeof content !== "undefined" && content && content.fetch
                        ? content.fetch.bind(content) : fetch;
                      return pageFetch(origin + "/youtubei/v1/" + endpoint + "?prettyPrint=false", {
                        method: "POST", credentials: "same-origin", headers: headers,
                        body: JSON.stringify(Object.assign({ context: context }, body))
                      });
                    })
                    .then(function(response) { return response.text(); }).then(JSON.parse);
                };
                const continuationToken = function(root) {
                  let token = null;
                  (function f(n, depth) {
                    if (token || !n || typeof n !== "object" || depth > 80) return;
                    if (Array.isArray(n)) { Array.from(n).forEach(function(x) { f(x, depth + 1); }); return; }
                    const item = n.continuationItemRenderer;
                    const endpoint = item && item.continuationEndpoint;
                    const command = endpoint && (endpoint.continuationCommand ||
                      Array.from(endpoint.commandExecutorCommand && endpoint.commandExecutorCommand.commands || [])
                        .map(function(c) { return c.continuationCommand; }).find(Boolean));
                    if (command && command.token) { token = command.token; return; }
                    Object.keys(n).forEach(function(k) { f(n[k], depth + 1); });
                  })(root, 0);
                  return token;
                };
                // Pages are small (5 cards on mobile), so keep following "load more" until enough mixes.
                const walkPages = function(response, pagesLeft) {
                  const before = mixes.size;
                  walk(response, 0);
                  // Partial list, so a slow network still yields something when the host stops waiting.
                  state.items = Array.from(mixes.values()).filter(function(m) { return !!m.videoId; });
                  const token = continuationToken(response);
                  if (!token || pagesLeft <= 0 || mixes.size >= 60 || (mixes.size === before && pagesLeft < 8)) {
                    return Promise.resolve();
                  }
                  return api("browse", { continuation: token }).then(function(next) {
                    return walkPages(next, pagesLeft - 1);
                  });
                };
                walk(window.ytInitialData, 0);
                if (!sid || !cfg("LOGGED_IN")) { finish(); return; }
                // hl=en only for chip discovery so the chip is literally "Mixes"; titles keep the page language.
                api("browse", { browseId: "FEwhat_to_watch" }, { hl: "en" })
                  .then(function(home) {
                    const chip = findMixesChip(home);
                    const nav = chip && chip.navigationEndpoint;
                    if (nav && nav.continuationCommand && nav.continuationCommand.token) {
                      walk(home, 0);
                      return api("browse", { continuation: nav.continuationCommand.token })
                        .then(function(first) { return walkPages(first, 10); });
                    }
                    if (nav && nav.browseEndpoint) {
                      walk(home, 0);
                      return api("browse", { browseId: nav.browseEndpoint.browseId || "FEwhat_to_watch",
                        params: nav.browseEndpoint.params })
                        .then(function(first) { return walkPages(first, 10); });
                    }
                    // No chip: mixes are scattered through the feed, so page the feed itself a little.
                    return walkPages(home, 3);
                  })
                  .then(function() {
                    const missing = Array.from(mixes.values())
                      .filter(function(m) { return !m.videoId; }).slice(0, 8);
                    return Promise.all(missing.map(function(m) {
                      return api("next", { playlistId: m.playlistId }).then(function(next) {
                        const results = next.contents && next.contents.twoColumnWatchNextResults;
                        const panel = results && results.playlist && results.playlist.playlist;
                        const first = panel && panel.contents && panel.contents[0] &&
                          panel.contents[0].playlistPanelVideoRenderer;
                        const current = next.currentVideoEndpoint && next.currentVideoEndpoint.watchEndpoint;
                        m.videoId = (current && current.videoId) || (first && first.videoId) || "";
                      }).catch(function() {});
                    }));
                  })
                  .catch(function() {})
                  .then(finish);
              } catch (_) {
                finish();
              }
            })();
        """.trimIndent()
        val YOUTUBE_MIXES_READ_SCRIPT = """
            (function() {
              const state = window.__aaBrowserMixes;
              return state ? JSON.stringify(state) : null;
            })()
        """.trimIndent()
        val FIRST_YOUTUBE_VIDEO_RESULT_SCRIPT = """
            (function() {
              const selectors = [
                "ytd-video-renderer a#video-title[href*='/watch?v=']",
                "ytd-rich-item-renderer a#video-title[href*='/watch?v=']",
                "ytm-video-with-context-renderer a[href*='/watch?v=']",
                "ytm-compact-video-renderer a[href*='/watch?v=']",
                "ytm-video-renderer a[href*='/watch?v=']",
                "a[href^='/watch?v=']"
              ];
              const anchors = document.querySelectorAll(selectors.join(","));
              const adSelector = [
                "ytd-ad-slot-renderer",
                "ytd-promoted-sparkles-web-renderer",
                "ytm-promoted-sparkles-web-renderer",
                "[data-ad-preview]"
              ].join(",");
              for (const anchor of Array.from(anchors)) {
                if (anchor.closest(adSelector)) continue;
                let url;
                try {
                  url = new URL(anchor.href, location.href);
                } catch (_) {
                  continue;
                }
                if (url.pathname !== "/watch") continue;
                const videoId = url.searchParams.get("v");
                if (videoId && /^[A-Za-z0-9_-]{11}$/.test(videoId)) {
                  return "https://www.youtube.com/watch?v=" + encodeURIComponent(videoId);
                }
              }
              return null;
            })()
        """.trimIndent()
        // The player the monitor follows (bridge.main, see MONITOR_SCRIPT), so commands reach the same one on
        // pages with several players; #movie_player until the first poll has run.
        const val MAIN_PLAYER_JS = """
              const bridge = window.__aaBrowserMotionMedia;
              const main = bridge && bridge.main && bridge.main.isConnected ? bridge.main : null;
              const player = (main && main.closest(".html5-video-player")) ||
                document.getElementById("movie_player");
        """

        val MONITOR_SCRIPT = """
            (function() {
              try {
              const key = "__aaBrowserMotionMedia";
              let bridge = window[key];
              if (!bridge) {
                bridge = { next: null, previous: null };
                window[key] = bridge;
                const mediaSession = navigator.mediaSession;
                if (mediaSession && typeof mediaSession.setActionHandler === "function" &&
                    typeof __motionGecko === "undefined") {
                  const original = mediaSession.setActionHandler.bind(mediaSession);
                  mediaSession.setActionHandler = function(action, callback) {
                    if (action === "nexttrack") bridge.next = typeof callback === "function" ? callback : null;
                    if (action === "previoustrack") bridge.previous = typeof callback === "function" ? callback : null;
                    return original(action, callback);
                  };
                }
              }
              let pageUrl = new URL(location.href);
              try {
                const browserUrl = new URL(__AA_BROWSER_CURRENT_URL__);
                if (!pageUrl.searchParams.has("list") && browserUrl.searchParams.has("list")) {
                  pageUrl = browserUrl;
                } else if (!pageUrl.searchParams.has("v") && browserUrl.searchParams.has("v")) {
                  pageUrl = browserUrl;
                }
              } catch (_) {}
              const isYouTube = /(^|\.)(youtube|youtube-nocookie)\.com$/i.test(location.hostname) ||
                /(^|\.)(youtube|youtube-nocookie)\.com$/i.test(pageUrl.hostname);
              // Pick the page's main media. A page can hold several players at once (YouTube: the main or mini
              // player, Shorts, a muted preview per thumbnail), so "the first one playing" reported a preview as
              // the video and dropped it again when the preview stopped. Anything audible wins. Muted playback
              // counts only for a main player: on YouTube the page's own players (previews are separate ones),
              // elsewhere anything but loops and short clips, or the one already followed (a reel, which loops, must not
              // lose its controls when paused). A paused player counts only while it is laid out
              // (the mobile site keeps a hidden one holding its last video).
              const area = m => { const r = m.getBoundingClientRect(); return r.width * r.height; };
              const isMain = m => isYouTube
                ? !!m.closest("#movie_player, #shorts-player")
                : m === bridge.main || (!m.loop && !(m.duration > 0 && m.duration < 30));
              const rank = m => {
                if (m.error || !(m.currentSrc || m.src || m.querySelector("source[src]"))) return 0;
                if (!m.paused && !m.ended) return !m.muted && m.volume > 0 ? 3 : isMain(m) ? 2 : 0;
                return isMain(m) && (m.tagName === "AUDIO" || area(m) > 0) ? 1 : 0;
              };
              let mediaPlayer = null;
              let mediaRank = 0;
              Array.from(document.querySelectorAll("audio,video")).forEach(m => {
                const r = rank(m);
                // Ties stay with the player already followed, then go to the larger one.
                if (r > mediaRank || (r > 0 && r === mediaRank && mediaPlayer !== bridge.main &&
                    (m === bridge.main || area(m) > area(mediaPlayer)))) {
                  mediaPlayer = m;
                  mediaRank = r;
                }
              });
              bridge.main = mediaPlayer;
              const active = mediaRank >= 2 ? mediaPlayer : null;
              const metadata = navigator.mediaSession && navigator.mediaSession.metadata;
              // The player the chosen element belongs to: desktop Shorts also keeps an idle #movie_player.
              const youtubePlayer = (mediaPlayer && mediaPlayer.closest(".html5-video-player")) ||
                document.getElementById("movie_player") || document.getElementById("shorts-player");
              let youtubeVideoData = null;
              let youtubePlayerState = null;
              try {
                if (youtubePlayer && typeof youtubePlayer.getVideoData === "function") {
                  youtubeVideoData = youtubePlayer.getVideoData();
                }
                if (youtubePlayer && typeof youtubePlayer.getPlayerState === "function") {
                  youtubePlayerState = youtubePlayer.getPlayerState();
                }
              } catch (_) {}
              const pageVideoId = pageUrl.searchParams.get("v") ||
                (pageUrl.pathname.indexOf("/shorts/") === 0
                  ? pageUrl.pathname.substring("/shorts/".length).split("/")[0] : "");
              const playerVideoId = youtubeVideoData && youtubeVideoData.video_id || "";
              const youtubeVideoId = pageVideoId || playerVideoId;
              const youtubeDataMatchesPage =
                !pageVideoId || !playerVideoId || pageVideoId === playerVideoId;
              let currentTime = mediaPlayer && Number.isFinite(mediaPlayer.currentTime)
                ? mediaPlayer.currentTime : 0;
              let duration = mediaPlayer && Number.isFinite(mediaPlayer.duration)
                ? mediaPlayer.duration : 0;
              let canSeek = !!(mediaPlayer && mediaPlayer.seekable && mediaPlayer.seekable.length > 0);
              try {
                if (youtubePlayer && typeof youtubePlayer.getCurrentTime === "function") {
                  const youtubeTime = youtubePlayer.getCurrentTime();
                  if (Number.isFinite(youtubeTime)) currentTime = youtubeTime;
                }
                if (youtubePlayer && typeof youtubePlayer.getDuration === "function") {
                  const youtubeDuration = youtubePlayer.getDuration();
                  if (Number.isFinite(youtubeDuration) && youtubeDuration > 0) {
                    duration = youtubeDuration;
                    canSeek = typeof youtubePlayer.seekTo === "function";
                  }
                }
              } catch (_) {}
              const pageTitle = document.title || "";
              const youtubeTitle = youtubeDataMatchesPage && youtubeVideoData && youtubeVideoData.title;
              const title = (youtubePlayer ? youtubeTitle : metadata && metadata.title) ||
                (mediaPlayer && mediaPlayer.getAttribute("title")) || pageTitle;
              const artist = (youtubePlayer
                ? youtubeDataMatchesPage && youtubeVideoData && youtubeVideoData.author
                : metadata && metadata.artist) || location.hostname;
              const album = (youtubePlayer ? pageTitle : metadata && metadata.album) ||
                pageTitle || location.hostname;
              const metadataArtwork = metadata && metadata.artwork && metadata.artwork.length
                ? metadata.artwork[0].src : "";
              const openGraphArtwork = document.querySelector('meta[property="og:image"]');
              const youtubeArtwork = youtubeVideoId
                ? "https://i.ytimg.com/vi/" + encodeURIComponent(youtubeVideoId) + "/hqdefault.jpg"
                : "";
              const artwork = youtubeArtwork ||
                metadataArtwork ||
                (mediaPlayer && mediaPlayer.poster) ||
                (openGraphArtwork && openGraphArtwork.content);
              const playlistId = pageUrl.searchParams.get("list");
              const playlistPanel = document.querySelector(
                "ytm-playlist-panel-renderer, ytd-playlist-panel-renderer, ytmusic-player-queue"
              );
              const isPlaylist = !!playlistId || !!playlistPanel;
              const playerScope = youtubePlayer || document;
              const fullscreenButton = playerScope.querySelector(".ytp-fullscreen-button") ||
                document.querySelector(".icon-button.fullscreen-icon");
              const youtubeNextButton = playerScope.querySelector(".ytp-next-button");
              const youtubePreviousButton = playerScope.querySelector(".ytp-prev-button");
              const controls = Array.from(
                document.querySelectorAll(".player-middle-controls-prev-next-button")
              );
              const isEnabled = button =>
                !!button && !button.disabled && button.getAttribute("aria-disabled") !== "true";
              // Only media that *started* muted gets its sound back; a mute the user chose is left alone.
              // YouTube marks a muted start with its "Tap to unmute" prompt (.ytp-unmute); its player mute shows none.
              // Elsewhere: the playing main player, muted since it started (never heard with sound), skipping the
              // decorative loops and short clips sites autoplay muted on purpose.
              const unmutePrompt = document.querySelector(".ytp-unmute");
              const mediaMuted = !!mediaPlayer && (mediaPlayer.muted || mediaPlayer.volume === 0);
              const mediaKey = mediaPlayer ? (mediaPlayer.currentSrc || mediaPlayer.src) : "";
              if (active && !mediaMuted) bridge.heard = mediaKey;
              const muted = isYouTube
                ? !!pageVideoId && !!unmutePrompt && unmutePrompt.getBoundingClientRect().width > 0
                : !!active && mediaMuted && bridge.heard !== mediaKey;
              bridge.mutedMedia = muted ? mediaPlayer : null;
              const playing = !!active || youtubePlayerState === 1;
              // A deliberate pause. Ended, unstarted, cued or still loading means the video is changing, which
              // the app rides out (MediaHold) instead of telling the car that playback stopped.
              const paused = !playing && (youtubePlayerState !== null
                ? youtubePlayerState === 2
                : !!mediaPlayer && mediaPlayer.paused && !mediaPlayer.ended && mediaPlayer.readyState >= 2);
              return JSON.stringify({
                found: !!mediaPlayer || !!youtubeVideoId,
                document: performance.timeOrigin,
                isYouTube: isYouTube,
                playing: playing,
                // YouTube's own player state: 5 = cued (loaded, never started).
                playerState: youtubePlayerState,
                paused: paused,
                title: title,
                artist: artist,
                album: album,
                muted: muted,
                metadataComplete: youtubePlayer
                  ? !!(youtubeTitle && youtubeVideoData.author)
                  : !!(metadata && metadata.title),
                mediaId: youtubeVideoId ||
                  (mediaPlayer && (mediaPlayer.currentSrc || mediaPlayer.src)) || location.href,
                mediaUri: location.href,
                artwork: artwork,
                // YouTube changes the URL before the player: until both name the same video, the time is the old one's.
                position: youtubeDataMatchesPage ? currentTime : 0,
                duration: youtubeDataMatchesPage ? duration : 0,
                canSeek: canSeek && !!mediaPlayer && youtubeDataMatchesPage && Number.isFinite(duration) && duration > 0,
                isPlaylist: isPlaylist,
                hasNext: isYouTube
                  ? !!youtubeNextButton ||
                    (isPlaylist && isEnabled(controls[1]))
                  : isPlaylist ? isEnabled(controls[1]) :
                    typeof bridge.next === "function",
                hasPrevious: isYouTube
                  ? !!youtubePreviousButton ||
                    (isPlaylist && isEnabled(controls[0]))
                  : isPlaylist ? isEnabled(controls[0]) :
                    typeof bridge.previous === "function",
                // The mobile site keeps an idle player (and its fullscreen button) in the DOM on the home page;
                // only a loaded video (duration known) gets the maximize control.
                hasFullscreenButton: !!fullscreenButton && duration > 0
              });
              } catch (error) {
                // Reported instead of thrown: a throw reads as "null", which looks like an empty page.
                return JSON.stringify({ error: String(error) });
              }
            })()
        """.trimIndent()

        val PLAY_SCRIPT = """
            (function() {
              $MAIN_PLAYER_JS
              if (player && typeof player.playVideo === "function") {
                player.playVideo();
                return;
              }
              const media = main || Array.from(document.querySelectorAll("video,audio"))
                .find(item => !item.error && !item.ended);
              if (media && media.paused) media.play().catch(() => {});
            })();
        """.trimIndent()

        // Acts on what MONITOR_SCRIPT judged muted: YouTube through its player API, other sites on the flagged element.
        val UNMUTE_SCRIPT = """
            (function() {
              $MAIN_PLAYER_JS
              if (player && typeof player.unMute === "function") {
                player.unMute();
                if (typeof player.getVolume === "function" &&
                    typeof player.setVolume === "function" &&
                    player.getVolume() === 0) {
                  player.setVolume(100);
                }
              }
              const media = bridge && bridge.mutedMedia;
              if (media) {
                media.muted = false;
                if (media.volume === 0) media.volume = 1;
              }
            })();
        """.trimIndent()

        val PAUSE_SCRIPT = """
            (function() {
              $MAIN_PLAYER_JS
              if (player && typeof player.pauseVideo === "function") {
                player.pauseVideo();
                return;
              }
              const media = main || Array.from(document.querySelectorAll("video,audio"))
                .find(item => !item.error && !item.paused);
              if (media) media.pause();
            })();
        """.trimIndent()

        val YOUTUBE_PREVIOUS_SCRIPT = """
            (function() {
              $MAIN_PLAYER_JS
              const button = (player || document).querySelector(".ytp-prev-button");
              if (button) {
                button.click();
                return;
              }
              const controls = document.querySelectorAll(".player-middle-controls-prev-next-button");
              if (controls[0]) controls[0].click();
            })();
        """.trimIndent()

        val YOUTUBE_NEXT_SCRIPT = """
            (function() {
              $MAIN_PLAYER_JS
              const button = (player || document).querySelector(".ytp-next-button");
              if (button) {
                button.click();
                return;
              }
              const controls = document.querySelectorAll(".player-middle-controls-prev-next-button");
              if (controls[1]) controls[1].click();
            })();
        """.trimIndent()

        val YOUTUBE_PLAYLIST_NEXT_SCRIPT = """
            (function() {
              const controls = document.querySelectorAll(".player-middle-controls-prev-next-button");
              const button = controls[1];
              if (button && !button.disabled &&
                  button.getAttribute("aria-disabled") !== "true" &&
                  !button.classList.contains("ytp-button-disabled")) {
                button.click();
              }
            })();
        """.trimIndent()

        val YOUTUBE_PLAYLIST_PREVIOUS_SCRIPT = """
            (function() {
              const controls = document.querySelectorAll(".player-middle-controls-prev-next-button");
              const button = controls[0];
              if (button && !button.disabled &&
                  button.getAttribute("aria-disabled") !== "true" &&
                  !button.classList.contains("ytp-button-disabled")) {
                button.click();
              }
            })();
        """.trimIndent()

        // View pixels of a point just inside the player's top-left corner, or "" when the player is not on screen.
        val PLAYER_CORNER_SCRIPT = """
            (function() {
              $MAIN_PLAYER_JS
              if (!player) return "";
              const r = player.getBoundingClientRect();
              if (r.width < 40 || r.height < 40 || r.top < 0 || r.top + 24 > window.innerHeight) return "";
              const vv = window.visualViewport;
              const scale = (vv ? vv.scale : 1) * window.devicePixelRatio;
              const x = (r.left + 12 - (vv ? vv.offsetLeft : 0)) * scale;
              const y = (r.top + 12 - (vv ? vv.offsetTop : 0)) * scale;
              return x + "," + y;
            })()
        """.trimIndent()

        val FULLSCREEN_SCRIPT = """
            (function() {
              $MAIN_PLAYER_JS
              const youtubeButton = (player || document).querySelector(".ytp-fullscreen-button");
              const button = youtubeButton ||
                document.querySelector(".icon-button.fullscreen-icon");
              if (button) button.click();
            })();
        """.trimIndent()

        const val SEEK_TO_POSITION_SCRIPT = """
            (function() {
              const seconds = __AA_BROWSER_SEEK_SECONDS__;
              $MAIN_PLAYER_JS
              if (player && typeof player.seekTo === "function") {
                player.seekTo(seconds, true);
                return true;
              }
              const media = main || Array.from(document.querySelectorAll("video,audio"))
                .find(item => !item.error && Number.isFinite(item.duration));
              if (!media) return false;
              media.currentTime = Math.min(seconds, media.duration);
              return true;
            })();
        """

        val CURRENT_POSITION_SCRIPT = """
            (function() {
              $MAIN_PLAYER_JS
              if (player && typeof player.getCurrentTime === "function") return player.getCurrentTime();
              const media = main || Array.from(document.querySelectorAll("video,audio"))
                .find(item => !item.error && !item.paused) ||
                document.querySelector("video,audio");
              return media ? media.currentTime : 0;
            })();
        """.trimIndent()

        const val SEEK_BY_SCRIPT = """
            (function() {
              const delta = __AA_BROWSER_SEEK_DELTA__;
              $MAIN_PLAYER_JS
              if (player && typeof player.seekTo === "function" &&
                  typeof player.getCurrentTime === "function") {
                player.seekTo(Math.max(0, player.getCurrentTime() + delta), true);
                return;
              }
              const media = main || Array.from(document.querySelectorAll("video,audio"))
                .find(item => !item.error && Number.isFinite(item.duration));
              if (media) media.currentTime = Math.min(Math.max(0, media.currentTime + delta), media.duration);
            })();
        """

        val NEXT_SCRIPT = """
            (function() {
              const bridge = window.__aaBrowserMotionMedia;
              if (bridge && typeof bridge.next === "function") {
                try { bridge.next({ action: "nexttrack" }); } catch (_) {}
              }
            })();
        """.trimIndent()

        val PREVIOUS_SCRIPT = """
            (function() {
              const bridge = window.__aaBrowserMotionMedia;
              if (bridge && typeof bridge.previous === "function") {
                try { bridge.previous({ action: "previoustrack" }); } catch (_) {}
              }
            })();
        """.trimIndent()
    }
}

internal fun isYouTubeHost(host: String): Boolean =
    host.equals("youtube.com", ignoreCase = true) ||
        host.endsWith(".youtube.com", ignoreCase = true) ||
        host.equals("youtube-nocookie.com", ignoreCase = true) ||
        host.endsWith(".youtube-nocookie.com", ignoreCase = true)

internal fun isYouTubeUrl(url: String): Boolean = isYouTubeHost(Uri.parse(url).host.orEmpty())

internal fun youtubeSearchUrl(query: String): String =
    Uri.parse("https://www.youtube.com/results")
        .buildUpon()
        .appendQueryParameter("search_query", query)
        .build()
        .toString()

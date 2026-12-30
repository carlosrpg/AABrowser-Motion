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

package com.kododake.aabrowser.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.kododake.aabrowser.AppConstants
import com.kododake.aabrowser.BuildConfig
import com.kododake.aabrowser.R
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Finds this repository's latest GitHub release and installs it through a PackageInstaller session: Android shows its
 * own confirm screen, as for a file-manager install. Process-wide, so a download outlives the screen that started it.
 */
object AppUpdater {
    private const val TAG = "AppUpdater"
    private const val RELEASES_URL = "${AppConstants.GITHUB_REPO_URL}/releases"

    /**
     * Only the automotive APK updates itself. The standard one can depend on how it was installed for Android Auto to
     * accept it, and an update from here would make Motion its own installer.
     */
    const val AVAILABLE = BuildConfig.FLAVOR == "automotive"

    /** The download in progress, 0 to 1; null when none runs. */
    var progress by mutableStateOf<Float?>(null)
        private set

    /** Why the last update did not go through, for the user; null when nothing is wrong. */
    var error by mutableStateOf<String?>(null)
        private set

    /** The release already offered by itself in this process: "Not now" holds until the next start. */
    var offeredTag: String? = null

    // Android's confirm screen, until it is answered. It cannot open by itself while Motion is in the background
    // (the driver went back to the map during the download), so the next tap on Update opens it.
    @Volatile
    private var confirm: Intent? = null
    private var receiving = false

    /**
     * The latest release's tag; null when it could not be read. The release page's address names it, and asking for
     * that is not limited; GitHub's API allows 60 requests an hour for everyone behind a mobile network's address.
     */
    suspend fun latestTag(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val page = connect("$RELEASES_URL/latest").apply {
                instanceFollowRedirects = false
                requestMethod = "HEAD"
            }
            tagOf(page.getHeaderField("Location"))
        }.onFailure { Log.w(TAG, "update check failed: $it") }.getOrNull()
    }

    fun releaseUrl(tag: String): String = "$RELEASES_URL/tag/$tag"

    internal fun tagOf(location: String?): String? =
        location?.substringAfter("/releases/tag/", "")?.takeIf { numbers(it) != null }

    /** True when [latest] is a higher MAJOR.MINOR.PATCH than [current]; a leading "v" and any "-suffix" are ignored. */
    fun isNewer(latest: String, current: String): Boolean {
        val new = numbers(latest) ?: return false
        val old = numbers(current) ?: return false
        return new.zip(old).firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a > b } ?: false
    }

    private fun numbers(version: String): List<Int>? =
        version.trim().removePrefix("v").substringBefore('-').split('.').mapNotNull(String::toIntOrNull)
            .takeIf { it.size == 3 }

    /** The automotive release asset for this CPU, as main-release.yml names it. */
    internal fun apkName(tag: String, abi: String): String {
        val arch = when (abi) {
            "arm64-v8a" -> "arm64"
            "armeabi-v7a" -> "armv7"
            else -> abi
        }
        return "Motion-${tag.removePrefix("v")}-automotive-$arch.apk"
    }

    /** Downloads the release [tag] and hands it to Android's installer, which asks the user to confirm. */
    fun install(context: Context, tag: String) {
        if (progress != null) return
        val app = context.applicationContext
        error = null
        confirm?.let { return openConfirm(app, it) }
        progress = 0f
        thread(name = "app-update") {
            try {
                download(app, tag)
            } catch (e: Exception) {
                Log.w(TAG, "update to $tag failed", e)
                error = failed(app, e.message ?: e.javaClass.simpleName)
                runCatching { abandonSessions(app) }
            }
            progress = null
        }
    }

    private fun download(app: Context, tag: String) {
        abandonSessions(app) // a download the process did not survive: over a hundred megabytes
        listenForResult(app)
        val name = apkName(tag, Build.SUPPORTED_ABIS.first())
        val connection = connect("$RELEASES_URL/download/$tag/$name")
        val total = connection.contentLengthLong // -1 when the server sends no length: no progress then
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            .apply { setAppPackageName(app.packageName) }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            connection.inputStream.use { input ->
                session.openWrite("base.apk", 0, total).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        if (total > 0) progress = done.toFloat() / total
                    }
                    session.fsync(out)
                }
            }
            // Mutable: the installer adds the status extras to this intent.
            val result = PendingIntent.getBroadcast(
                app, id, Intent(resultAction(app)).setPackage(app.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            session.commit(result.intentSender)
        }
    }

    /** One receiver for the life of the process; on success Android ends the process before the result matters. */
    private fun listenForResult(app: Context) {
        if (receiving) return
        receiving = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    val screen = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
                    confirm = screen
                    openConfirm(app, screen)
                    return
                }
                confirm = null
                // Aborted: the user said no.
                if (status != PackageInstaller.STATUS_SUCCESS && status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                    error = failed(app, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status")
                    Log.w(TAG, "install failed: $status $error")
                }
            }
        }
        ContextCompat.registerReceiver(app, receiver, IntentFilter(resultAction(app)), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun openConfirm(app: Context, screen: Intent) {
        // Android then asks for that permission first, but car builds can lack the screen to give it (its button does
        // nothing and no result comes back), so the way out is on the sheet when the user returns to it.
        if (!app.packageManager.canRequestPackageInstalls()) {
            error = app.getString(R.string.update_needs_permission, app.packageName)
        }
        runCatching { app.startActivity(screen.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure {
            confirm = null
            error = failed(app, it.message ?: it.javaClass.simpleName)
        }
    }

    private fun failed(app: Context, reason: String) = app.getString(R.string.update_failed, reason)

    private fun abandonSessions(app: Context) {
        val installer = app.packageManager.packageInstaller
        installer.mySessions.forEach { installer.abandonSession(it.sessionId) }
    }

    private fun resultAction(app: Context) = "${app.packageName}.UPDATE_RESULT"

    // Release assets redirect to another host; HttpURLConnection follows that (same protocol).
    private fun connect(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 30_000
        useCaches = false
    }
}

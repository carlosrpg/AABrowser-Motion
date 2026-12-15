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

package com.kododake.aabrowser.permissions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.webkit.PermissionRequest
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.kododake.aabrowser.AppConstants
import com.kododake.aabrowser.data.BrowserPreferences

class PermissionManager(
    private val context: Context,
    private val activity: AppCompatActivity?
) {

    private val dialogs = activity?.let(::PermissionDialogs)
    private val geolocationHandler = if (activity != null && dialogs != null) {
        GeolocationPermissionHandler(activity, dialogs)
    } else {
        null
    }

    var pendingPermissionRequest: PermissionRequest? = null
    var pendingSpeechBridgeTabId: Long? = null
    private var pendingLocalNetworkCallback: ((Boolean) -> Unit)? = null
    var pendingGeolocationOrigin: String?
        get() = geolocationHandler?.pendingGeolocationOrigin
        set(value) { geolocationHandler?.pendingGeolocationOrigin = value }
    var pendingGeolocationCallback: android.webkit.GeolocationPermissions.Callback?
        get() = geolocationHandler?.pendingGeolocationCallback
        set(value) { geolocationHandler?.pendingGeolocationCallback = value }

    val isShowingCleartextDialog: Boolean get() = dialogs?.isShowingCleartextDialog == true
    val isShowingMicrophoneDialog: Boolean get() = dialogs?.isShowingMicrophoneDialog == true
    val isShowingLocationDialog: Boolean get() = dialogs?.isShowingLocationDialog == true

    fun ensureNotificationPermissionIfNeeded(requestCode: Int) {
        val hostActivity = activity ?: return
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        ActivityCompat.requestPermissions(hostActivity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), requestCode)
    }

    /** Answers true only when newly granted, so a page that still fails afterwards is not reloaded forever. */
    fun requestLocalNetworkPermission(onResult: (Boolean) -> Unit) {
        val hostActivity = activity
        if (hostActivity == null ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
        ) {
            onResult(false)
            return
        }
        pendingLocalNetworkCallback?.invoke(false)
        pendingLocalNetworkCallback = onResult
        ActivityCompat.requestPermissions(
            hostActivity,
            arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK),
            AppConstants.REQUEST_CODE_ACCESS_LOCAL_NETWORK
        )
    }

    private fun grantableWebPermissionResources(request: PermissionRequest): Array<String> {
        val allowed = setOf(
            PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID,
            PermissionRequest.RESOURCE_AUDIO_CAPTURE
        )
        return request.resources.filter { it in allowed }.toTypedArray()
    }

    private fun protectedMediaResources(request: PermissionRequest): Array<String> {
        return request.resources
            .filter { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }
            .toTypedArray()
    }

    private fun denyAudioButAllowProtectedMediaIfPresent(request: PermissionRequest) {
        val protectedMedia = protectedMediaResources(request)
        if (protectedMedia.isNotEmpty()) {
            request.grant(protectedMedia)
        } else {
            request.deny()
        }
    }

    private fun continueWebPermissionRequest(request: PermissionRequest, requestCode: Int) {
        val hostActivity = activity
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            val grantable = grantableWebPermissionResources(request)
            if (grantable.isNotEmpty()) request.grant(grantable) else request.deny()
        } else {
            pendingPermissionRequest?.let { oldRequest ->
                denyAudioButAllowProtectedMediaIfPresent(oldRequest)
            }
            pendingPermissionRequest = request
            if (hostActivity != null) {
                ActivityCompat.requestPermissions(hostActivity, arrayOf(Manifest.permission.RECORD_AUDIO), requestCode)
            } else {
                denyAudioButAllowProtectedMediaIfPresent(request)
            }
        }
    }

    fun handleWebPermissionRequest(request: PermissionRequest, requestCode: Int) {
        val grantable = grantableWebPermissionResources(request)
        if (grantable.isEmpty()) {
            request.deny()
            return
        }

        val origin = runCatching { request.origin }.getOrNull()
        val host = origin?.host?.lowercase()
        val scheme = origin?.scheme?.lowercase()
        val isSecure = scheme == "https" || host == "localhost" || host == "127.0.0.1" || scheme == "file"

        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE !in grantable || (isSecure && BrowserPreferences.isHostAllowedMicrophone(context, host))) {
            continueWebPermissionRequest(request, requestCode)
            return
        }

        val hostActivity = activity
        val hostDialogs = dialogs
        if (hostActivity == null || hostDialogs == null || hostActivity.isFinishing || hostActivity.isDestroyed || hostDialogs.isShowingMicrophoneDialog) {
            denyAudioButAllowProtectedMediaIfPresent(request)
            return
        }

        hostDialogs.showMicrophoneAccessDialog(
            origin = origin,
            isSecure = isSecure,
            onAllowOnce = { continueWebPermissionRequest(request, requestCode) },
            onAllowHost = {
                host?.let { BrowserPreferences.addAllowedMicrophoneHost(context, it) }
                continueWebPermissionRequest(request, requestCode)
            },
            onCancel = { denyAudioButAllowProtectedMediaIfPresent(request) }
        )
    }

    fun requestSpeechRecognitionMicrophoneAccess(tabId: Long, pageUrl: String?, onPermissionResult: (Boolean) -> Unit) {
        val pageUri = runCatching { pageUrl?.let(Uri::parse) }.getOrNull()
        val host = pageUri?.host?.lowercase()
        val scheme = pageUri?.scheme?.lowercase()
        val isSecure = scheme == "https" || host == "localhost" || host == "127.0.0.1" || scheme == "file"
        pendingSpeechBridgeTabId = tabId

        if (isSecure && BrowserPreferences.isHostAllowedMicrophone(context, host)) {
            requestMicrophoneAccess(onPermissionResult)
            return
        }

        val hostActivity = activity
        val hostDialogs = dialogs
        if (hostActivity == null || hostDialogs == null || hostActivity.isFinishing || hostActivity.isDestroyed || hostDialogs.isShowingMicrophoneDialog) {
            onPermissionResult(false)
            return
        }

        hostDialogs.showMicrophoneAccessDialog(
            origin = pageUri,
            isSecure = isSecure,
            onAllowOnce = { requestMicrophoneAccess(onPermissionResult) },
            onAllowHost = {
                host?.let { BrowserPreferences.addAllowedMicrophoneHost(context, it) }
                requestMicrophoneAccess(onPermissionResult)
            },
            onCancel = {
                onPermissionResult(false)
                pendingSpeechBridgeTabId = null
            }
        )
    }

    /** Calls back synchronously when already granted or impossible; otherwise the result reaches handleRequestPermissionsResult. */
    fun requestMicrophoneAccess(onPermissionResult: (Boolean) -> Unit) {
        val hostActivity = activity
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            onPermissionResult(true)
            pendingSpeechBridgeTabId = null
        } else {
            if (hostActivity != null) {
                ActivityCompat.requestPermissions(hostActivity, arrayOf(Manifest.permission.RECORD_AUDIO), AppConstants.REQUEST_CODE_RECORD_AUDIO)
            } else {
                onPermissionResult(false)
                pendingSpeechBridgeTabId = null
            }
        }
    }

    fun handleGeolocationPermissionRequest(origin: String?, callback: android.webkit.GeolocationPermissions.Callback?) {
        geolocationHandler?.handleGeolocationPermissionRequest(origin, callback)
            ?: callback?.invoke(origin, false, false)
    }

    fun showLocationUpgradeDialog(
        origin: Uri?,
        onUpgrade: () -> Unit,
        onKeepApproximate: () -> Unit,
        onCancel: () -> Unit
    ) {
        dialogs?.showLocationUpgradeDialog(origin, onUpgrade, onKeepApproximate, onCancel) ?: onCancel()
    }

    fun showLocationAccessDialog(
        origin: Uri?,
        isSecure: Boolean,
        onAllowOnce: () -> Unit,
        onAllowHost: () -> Unit,
        onCancel: () -> Unit
    ) {
        dialogs?.showLocationAccessDialog(origin, isSecure, onAllowOnce, onAllowHost, onCancel) ?: onCancel()
    }

    fun showMicrophoneAccessDialog(
        origin: Uri?,
        isSecure: Boolean,
        onAllowOnce: () -> Unit,
        onAllowHost: () -> Unit,
        onCancel: () -> Unit
    ) {
        dialogs?.showMicrophoneAccessDialog(origin, isSecure, onAllowOnce, onAllowHost, onCancel) ?: onCancel()
    }

    fun showCleartextNavigationDialog(
        uri: Uri,
        onAllowOnce: () -> Unit,
        onAllowHost: () -> Unit,
        onCancel: () -> Unit
    ) {
        dialogs?.showCleartextNavigationDialog(uri, onAllowOnce, onAllowHost, onCancel) ?: onCancel()
    }

    fun handleRequestPermissionsResult(
        requestCode: Int,
        grantResults: IntArray,
        onRecordAudioGranted: (Boolean) -> Unit
    ) {
        if (requestCode == AppConstants.REQUEST_CODE_RECORD_AUDIO) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED

            val request = pendingPermissionRequest
            pendingPermissionRequest = null
            if (request != null) {
                if (granted) {
                    val grantable = grantableWebPermissionResources(request)
                    if (grantable.isNotEmpty()) request.grant(grantable) else request.deny()
                } else {
                    denyAudioButAllowProtectedMediaIfPresent(request)
                }
            }
            onRecordAudioGranted(granted)
            pendingSpeechBridgeTabId = null
        } else if (requestCode == AppConstants.REQUEST_CODE_ACCESS_LOCATION) {
            geolocationHandler?.handlePermissionResult()
        } else if (requestCode == AppConstants.REQUEST_CODE_ACCESS_LOCAL_NETWORK) {
            val callback = pendingLocalNetworkCallback
            pendingLocalNetworkCallback = null
            callback?.invoke(grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
        }
    }
}

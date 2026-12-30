package com.kododake.aabrowser.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {
    @Test
    fun onlyAHigherVersionIsNewer() {
        assertTrue(AppUpdater.isNewer("v1.0.13", "1.0.12"))
        assertTrue(AppUpdater.isNewer("v1.0.10", "v1.0.9"))
        assertTrue(AppUpdater.isNewer("v2.0.0", "1.9.9"))
        assertFalse(AppUpdater.isNewer("v1.0.12", "1.0.12"))
        // a local build is already the next patch: never offered the release before it
        assertFalse(AppUpdater.isNewer("v1.0.12", "1.0.13-dev"))
        assertFalse(AppUpdater.isNewer("pr-18", "1.0.12"))
    }

    @Test
    fun tagComesFromTheLatestReleaseRedirect() {
        val releases = "https://github.com/carlosrpg/AABrowser-Motion/releases"
        assertEquals("v1.0.12", AppUpdater.tagOf("$releases/tag/v1.0.12"))
        assertNull(AppUpdater.tagOf(releases)) // no release published
        assertNull(AppUpdater.tagOf("https://proxy.example/login"))
        assertNull(AppUpdater.tagOf(null))
    }

    @Test
    fun apkNamesMatchTheReleaseWorkflow() {
        assertEquals("Motion-1.0.12-automotive-arm64.apk", AppUpdater.apkName("v1.0.12", abi = "arm64-v8a"))
        assertEquals("Motion-1.0.12-automotive-armv7.apk", AppUpdater.apkName("v1.0.12", abi = "armeabi-v7a"))
        assertEquals("Motion-1.0.12-automotive-x86_64.apk", AppUpdater.apkName("v1.0.12", abi = "x86_64"))
    }
}

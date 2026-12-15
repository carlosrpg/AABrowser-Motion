package com.kododake.aabrowser.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworkErrorTest {
    @Test
    fun onlyTheMissingPermissionErrorMatches() {
        assertTrue(isLocalNetworkPermissionError("net::ERR_LOCAL_NETWORK_PERMISSION_MISSING"))
        assertFalse(isLocalNetworkPermissionError("net::ERR_CONNECTION_REFUSED"))
        assertFalse(isLocalNetworkPermissionError(null))
    }
}

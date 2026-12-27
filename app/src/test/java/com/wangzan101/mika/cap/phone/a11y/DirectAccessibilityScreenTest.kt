package com.wangzan101.mika.cap.phone.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectAccessibilityScreenTest {
    @Test
    fun freshCachedShotMatchesSameRevisionWithinTtl() {
        assertTrue(DirectAccessibilityScreen.isFreshCachedShot(10L, 10L, takenAtMs = 1_000L, nowMs = 1_500L))
        assertFalse(DirectAccessibilityScreen.isFreshCachedShot(10L, 11L, takenAtMs = 1_000L, nowMs = 1_100L))
        assertFalse(DirectAccessibilityScreen.isFreshCachedShot(10L, 10L, takenAtMs = 1_000L, nowMs = 1_800L))
        assertFalse(DirectAccessibilityScreen.isFreshCachedShot(null, null, takenAtMs = 1_000L, nowMs = 1_100L))
    }

    @Test
    fun directModeConstantsMatchContract() {
        assertEquals(750L, DirectAccessibilityScreen.SHOT_CACHE_MS)
        assertEquals("accessibility_unavailable", DirectAccessibilityScreen.A11Y_UNAVAILABLE)
        assertEquals("key_unsupported_direct", DirectAccessibilityScreen.KEY_UNSUPPORTED_DIRECT)
    }
}

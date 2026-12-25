package com.wangzan101.mika.media

import org.junit.Assert.assertEquals
import org.junit.Test

class BitmapImageOpsJvmTest {
    @Test fun computesLargestPowerOfTwoSampleKeepingLongSideAtOrAboveTarget() {
        assertEquals(1, BitmapImageOps.computeInSampleSize(800, 600, 1024))
        assertEquals(1, BitmapImageOps.computeInSampleSize(1920, 1080, 1024))
        assertEquals(2, BitmapImageOps.computeInSampleSize(2400, 1080, 1024))
        assertEquals(2, BitmapImageOps.computeInSampleSize(3000, 1500, 1024))
        assertEquals(4, BitmapImageOps.computeInSampleSize(4096, 2048, 1024))
    }

    @Test fun compressWithCapStepsDownByTenUpToThreeTimesAndClampsAtMinQuality() {
        val seen = mutableListOf<Int>()
        val result = BitmapImageOps.compressWithCap(maxBytes = 70, initialQuality = 68, minQuality = 48) { q ->
            seen += q
            ByteArray(if (q <= 48) 65 else 90)
        }
        assertEquals(listOf(68, 58, 48), seen)
        assertEquals(65, result.size)

        val capped = mutableListOf<Int>()
        BitmapImageOps.compressWithCap(maxBytes = 10, initialQuality = 80, minQuality = 30) { q ->
            capped += q
            ByteArray(100)
        }
        // Initial try (80) + at most 3 reductions (70, 60, 50)
        assertEquals(listOf(80, 70, 60, 50), capped)

        val okFirst = mutableListOf<Int>()
        BitmapImageOps.compressWithCap(maxBytes = 100, initialQuality = 75, minQuality = 52) { q ->
            okFirst += q
            ByteArray(50)
        }
        assertEquals(listOf(75), okFirst)
    }
}

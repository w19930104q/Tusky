package com.keylesspalace.tusky.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaUtilsBoundedSampleSizeTest {

    @Test
    fun boundedSampleSizeKeepsDecodedLargestDimensionWithinLimit() {
        val cases = listOf(
            SampleCase(width = 1_080, height = 1_920, expectedSampleSize = 2),
            SampleCase(width = 1_600, height = 1_200, expectedSampleSize = 1),
            SampleCase(width = 1_601, height = 1_200, expectedSampleSize = 2),
            SampleCase(width = 4_000, height = 3_000, expectedSampleSize = 4),
            SampleCase(width = 6_000, height = 4_000, expectedSampleSize = 4),
            SampleCase(width = 20_000, height = 20_000, expectedSampleSize = 16)
        )

        cases.forEach { case ->
            val sampleSize = calculateBoundedInSampleSize(case.width, case.height, MAX_DECODED_DIMENSION)

            assertEquals(case.expectedSampleSize, sampleSize)
            assertTrue("sample size must be a power of two", sampleSize and (sampleSize - 1) == 0)
            assertTrue(
                "decoded largest dimension must not exceed $MAX_DECODED_DIMENSION",
                maxOf(case.width, case.height) / sampleSize <= MAX_DECODED_DIMENSION
            )
        }
    }

    private data class SampleCase(
        val width: Int,
        val height: Int,
        val expectedSampleSize: Int
    )

    private companion object {
        const val MAX_DECODED_DIMENSION = 1_600
    }
}

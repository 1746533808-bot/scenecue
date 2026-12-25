package com.scenecue.spatial.core

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiViewColorFusionTest {

    @Test
    fun rejectsColorOutlierAgainstMedian() {
        val fused = MultiViewColorFusion.fuse(
            listOf(
                WeightedColor(100, 100, 100, 1f),
                WeightedColor(102, 98, 101, 1f),
                WeightedColor(99, 101, 100, 1f),
                WeightedColor(255, 0, 0, 1f)
            )
        )
        assertNotNull(fused)
        fused!!
        assertEquals(3, fused.usedSamples)
        assertEquals(1, fused.rejectedSamples)
        val r = (fused.rgb shr 16) and 0xFF
        val g = (fused.rgb shr 8) and 0xFF
        val b = fused.rgb and 0xFF
        assertTrue(abs(r - 100) <= 2)
        assertTrue(abs(g - 100) <= 2)
        assertTrue(abs(b - 100) <= 2)
    }

    @Test
    fun weightsCentralViewsMoreThanPeripheralViews() {
        val fused = MultiViewColorFusion.fuse(
            listOf(
                WeightedColor(200, 200, 200, 1f),
                WeightedColor(100, 100, 100, 3f)
            ),
            outlierThreshold = 200f
        )
        assertNotNull(fused)
        fused!!
        val r = (fused.rgb shr 16) and 0xFF
        assertTrue("Expected weighted mean near 125, got $r", r in 120..130)
        assertEquals(2, fused.usedSamples)
        assertEquals(0, fused.rejectedSamples)
    }

    @Test
    fun returnsNullForNoValidSamplesAndClampsInvalidChannels() {
        assertEquals(null, MultiViewColorFusion.fuse(emptyList()))
        val fused = MultiViewColorFusion.fuse(
            listOf(
                WeightedColor(-20, 300, 100, 1f),
                WeightedColor(80, 90, 100, 1f)
            )
        )
        assertNotNull(fused)
        assertEquals(1, fused!!.usedSamples)
    }
}

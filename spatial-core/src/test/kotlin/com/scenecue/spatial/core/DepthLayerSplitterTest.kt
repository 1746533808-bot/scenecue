package com.scenecue.spatial.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthLayerSplitterTest {

    private fun repeatDepth(depth: Float, count: Int): List<Float> = List(count) { depth }

    @Test
    fun selectsFarClusterWhenNearOccluderDominatesCenter() {
        val depths = repeatDepth(0.40f, 700) + repeatDepth(4.20f, 300)
        val band = DepthLayerSplitter.backgroundTargetBand(depths)
        assertNotNull(band)
        band!!
        assertTrue(band.farClusterSelected)
        assertTrue(band.gapMeters > 3f)
        assertEquals(700, band.nearCount)
        assertEquals(300, band.farCount)
        assertTrue(band.minMeters in 3.8f..4.2f)
        assertTrue(band.maxMeters >= 4.2f)
    }

    @Test
    fun singleLayerKeepsWholeDepthSpan() {
        val depths = buildList {
            for (i in 0 until 500) add(2.0f + i / 500f * 0.8f)
        }
        val band = DepthLayerSplitter.backgroundTargetBand(depths)
        assertNotNull(band)
        band!!
        assertFalse(band.farClusterSelected)
        assertTrue(band.minMeters <= 2.1f)
        assertTrue(band.maxMeters >= 2.7f)
    }

    @Test
    fun tinyOutlierDoesNotSplitTargetLayer() {
        val depths = repeatDepth(3.0f, 980) + repeatDepth(0.35f, 20)
        val band = DepthLayerSplitter.backgroundTargetBand(depths)
        assertNotNull(band)
        band!!
        assertFalse(band.farClusterSelected)
    }

    @Test
    fun emptyOrInvalidDepthsReturnNull() {
        assertNull(DepthLayerSplitter.backgroundTargetBand(emptyList()))
        assertNull(DepthLayerSplitter.backgroundTargetBand(listOf(0f, -1f, Float.NaN, 99f)))
    }
}

package com.scenecue

import com.scenecue.domain.perception.LocalFrameAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalFrameAnalyzerTest {

    private fun uniform(width: Int, height: Int, value: Int): IntArray =
        IntArray(width * height) { value }

    @Test
    fun darkAndBrightUniformFramesAreClassified() {
        val analyzer = LocalFrameAnalyzer()
        val dark = analyzer.process(32, 24, uniform(32, 24, 20))
        assertEquals("偏暗", dark.brightnessLabel)
        assertEquals(0f, dark.contrast, 0.001f)
        assertEquals(0f, dark.sharpness, 0.001f)
        assertEquals(1f, dark.changeScore, 0.001f)
        assertFalse(dark.cameraStable)
        assertEquals("可能模糊", dark.sharpnessLabel)

        val bright = analyzer.process(32, 24, uniform(32, 24, 240))
        assertEquals("偏亮", bright.brightnessLabel)
    }

    @Test
    fun checkerboardProducesHighContrastAndSharpness() {
        val width = 32
        val height = 32
        val pixels = IntArray(width * height) { i ->
            val x = i % width
            val y = i / width
            if ((x + y) % 2 == 0) 255 else 0
        }

        val metrics = LocalFrameAnalyzer().process(width, height, pixels)

        assertEquals("正常", metrics.brightnessLabel)
        assertTrue(metrics.contrast >= 0.99f)
        assertTrue(metrics.sharpness >= 0.99f)
        assertEquals("清晰", metrics.sharpnessLabel)
    }

    @Test
    fun successiveFramesComputeChangeAndStability() {
        val analyzer = LocalFrameAnalyzer()
        val width = 32
        val height = 24
        val base = uniform(width, height, 100)

        val first = analyzer.process(width, height, base)
        assertEquals(1f, first.changeScore, 0.001f)
        assertFalse(first.cameraStable)

        val second = analyzer.process(width, height, base.copyOf())
        assertEquals(0f, second.changeScore, 0.001f)
        assertTrue(second.cameraStable)
        assertEquals("画面稳定", second.stabilityLabel)

        val third = analyzer.process(width, height, uniform(width, height, 160))
        assertTrue(third.changeScore > 0.03f)
        assertFalse(third.cameraStable)
        assertEquals("画面有变化", third.stabilityLabel)
    }

    @Test
    fun resetForgetsPreviousFrame() {
        val analyzer = LocalFrameAnalyzer()
        val frame = uniform(16, 16, 120)

        analyzer.process(16, 16, frame)
        analyzer.reset()
        val afterReset = analyzer.process(16, 16, frame.copyOf())

        assertEquals(1f, afterReset.changeScore, 0.001f)
        assertFalse(afterReset.cameraStable)
    }

    @Test
    fun summaryAndDisplayLineContainReadableLabels() {
        val metrics = LocalFrameAnalyzer().process(32, 24, uniform(32, 24, 128))

        assertTrue(metrics.toDisplayLine().contains("本地感知"))
        assertTrue(metrics.toSummary().contains("亮度正常"))
        assertTrue(metrics.toSummary().contains("对比度"))
        assertTrue(metrics.toSummary().contains("清晰度"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMismatchedPixelArraySize() {
        LocalFrameAnalyzer().process(16, 16, IntArray(10))
    }
}

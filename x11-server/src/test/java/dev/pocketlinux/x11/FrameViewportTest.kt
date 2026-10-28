package dev.pocketlinux.x11

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameViewportTest {
    @Test
    fun tallViewLetterboxesASquareFrame() {
        val viewport = fitFrame(viewW = 1000, viewH = 2000, frameW = 1000, frameH = 1000)
        assertEquals(0, viewport.left)
        assertEquals(500, viewport.top)
        assertEquals(1000, viewport.width)
        assertEquals(1000, viewport.height)
    }

    @Test
    fun touchInThePictureMapsToTheFramebuffer() {
        val viewport = fitFrame(viewW = 1000, viewH = 2000, frameW = 1000, frameH = 1000)
        val (x, y) = viewport.toFramebuffer(500f, 1000f, 1000, 1000)
        assertEquals(500f, x, 0.1f)
        assertEquals(500f, y, 0.1f)
    }

    @Test
    fun panMovesThePicture() {
        val viewport = fitFrame(
            viewW = 1000,
            viewH = 1000,
            frameW = 1000,
            frameH = 1000,
            scale = 2f,
            panX = 40f,
            panY = -20f
        )
        assertEquals(-460, viewport.left)
        assertEquals(-520, viewport.top)
    }

    @Test
    fun touchInTheBlackBarClampsToTheFrameEdge() {
        val viewport = fitFrame(viewW = 1000, viewH = 2000, frameW = 1000, frameH = 1000)
        val (_, y) = viewport.toFramebuffer(10f, 10f, 1000, 1000)
        assertEquals(0f, y, 0.1f)
    }
}

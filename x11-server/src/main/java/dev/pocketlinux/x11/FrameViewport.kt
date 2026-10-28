package dev.pocketlinux.x11

/**
 * Where the framebuffer sits inside the Android view.
 * Coordinates are top-left, in view pixels. The same rectangle is used to
 * place the GL viewport and to turn a touch into a framebuffer pixel.
 */
data class FrameViewport(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int
) {
    fun toFramebuffer(viewX: Float, viewY: Float, frameW: Int, frameH: Int): Pair<Float, Float> {
        if (width <= 0 || height <= 0 || frameW <= 0 || frameH <= 0) {
            return 0f to 0f
        }
        val fx = (viewX - left) / width * frameW
        val fy = (viewY - top) / height * frameH
        return fx.coerceIn(0f, (frameW - 1).toFloat()) to fy.coerceIn(0f, (frameH - 1).toFloat())
    }
}

fun fitFrame(
    viewW: Int,
    viewH: Int,
    frameW: Int,
    frameH: Int,
    scale: Float = 1f,
    panX: Float = 0f,
    panY: Float = 0f
): FrameViewport {
    if (viewW <= 0 || viewH <= 0 || frameW <= 0 || frameH <= 0) {
        return FrameViewport(0, 0, viewW.coerceAtLeast(0), viewH.coerceAtLeast(0))
    }
    val safeScale = scale.coerceIn(1f, 4f)
    val baseW: Int
    val baseH: Int
    if (viewW.toLong() * frameH > viewH.toLong() * frameW) {
        baseH = viewH
        baseW = (baseH.toLong() * frameW / frameH).toInt().coerceAtLeast(1)
    } else {
        baseW = viewW
        baseH = (baseW.toLong() * frameH / frameW).toInt().coerceAtLeast(1)
    }
    val width = (baseW * safeScale).toInt().coerceAtLeast(1)
    val height = (baseH * safeScale).toInt().coerceAtLeast(1)
    val left = (viewW - width) / 2 + panX.toInt()
    val top = (viewH - height) / 2 + panY.toInt()
    return FrameViewport(left, top, width, height)
}

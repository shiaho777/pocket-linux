package dev.pocketlinux.x11

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform

@Composable
fun DesktopCursorOverlay(
    visible: Boolean,
    x: Float,
    y: Float,
    pressed: Boolean = false,
    modifier: Modifier = Modifier
) {
    if (!visible) return
    Canvas(modifier = modifier.fillMaxSize()) {
        val scale = 1.35f
        val fill = if (pressed) Color(0xFFFFD54F) else Color.White
        val stroke = Color(0xFF111111)
        withTransform({
            translate(left = x, top = y)
            scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
        }) {
            val body = Path().apply {
                moveTo(0f, 0f)
                lineTo(0f, 22f)
                lineTo(6f, 17f)
                lineTo(11f, 28f)
                lineTo(15f, 26f)
                lineTo(10f, 15f)
                lineTo(18f, 15f)
                close()
            }
            drawPath(body, color = fill)
            drawPath(
                path = body,
                color = stroke,
                style = Stroke(width = 1.6f, join = StrokeJoin.Round)
            )
            drawCircle(
                color = if (pressed) Color(0xAAFF9800) else Color(0x55000000),
                radius = if (pressed) 5.5f else 3.2f,
                center = Offset(1.2f, 1.2f)
            )
        }
    }
}

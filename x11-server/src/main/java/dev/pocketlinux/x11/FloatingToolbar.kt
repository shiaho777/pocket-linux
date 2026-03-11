package dev.pocketlinux.x11

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * A semi-transparent floating toolbar shown over the desktop view.
 *
 * Provides quick-access buttons for common operations that are awkward
 * with touch input alone:
 *  - Toggle software keyboard
 *  - Right-click mode
 *  - Reset zoom / scale
 *  - Toggle terminal panel
 */
@Composable
fun FloatingToolbar(
    visible: Boolean,
    modifier: Modifier = Modifier,
    onToggleKeyboard: () -> Unit = {},
    onRightClickMode: () -> Unit = {},
    onResetZoom: () -> Unit = {},
    onToggleTerminal: () -> Unit = {}
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 6.dp,
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
            modifier = Modifier.padding(8.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Keyboard toggle
                IconButton(onClick = onToggleKeyboard, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.Keyboard,
                        contentDescription = "键盘",
                        modifier = Modifier.size(20.dp)
                    )
                }

                // Right-click mode
                IconButton(onClick = onRightClickMode, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.Mouse,
                        contentDescription = "右键模式",
                        modifier = Modifier.size(20.dp)
                    )
                }

                // Reset zoom
                IconButton(onClick = onResetZoom, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.ZoomOutMap,
                        contentDescription = "重置缩放",
                        modifier = Modifier.size(20.dp)
                    )
                }

                // Terminal toggle
                IconButton(onClick = onToggleTerminal, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.Terminal,
                        contentDescription = "终端",
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

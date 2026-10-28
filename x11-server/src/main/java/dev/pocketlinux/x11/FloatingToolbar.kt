package dev.pocketlinux.x11

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun FloatingToolbar(
    visible: Boolean,
    touchMode: TouchMode = TouchMode.TOUCH,
    ctrlHeld: Boolean = false,
    altHeld: Boolean = false,
    modifier: Modifier = Modifier,
    onToggleKeyboard: () -> Unit = {},
    onToggleTouchMode: () -> Unit = {},
    onToggleCtrl: () -> Unit = {},
    onToggleAlt: () -> Unit = {},
    onEsc: () -> Unit = {},
    onTab: () -> Unit = {},
    onResetZoom: () -> Unit = {},
    onStop: () -> Unit = {}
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

                ModifierKey("Ctrl", ctrlHeld, onToggleCtrl)
                ModifierKey("Alt", altHeld, onToggleAlt)
                ModifierKey("Esc", false, onEsc)
                ModifierKey("Tab", false, onTab)

                IconButton(onClick = onToggleKeyboard, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.Keyboard,
                        contentDescription = "键盘",
                        modifier = Modifier.size(20.dp)
                    )
                }

                if (touchMode == TouchMode.TRACKPAD) {
                    FilledTonalIconButton(onClick = onToggleTouchMode, modifier = Modifier.size(40.dp)) {
                        Icon(Icons.Default.Mouse, contentDescription = "触控板模式（激活）", modifier = Modifier.size(20.dp))
                    }
                } else {
                    IconButton(onClick = onToggleTouchMode, modifier = Modifier.size(40.dp)) {
                        Icon(Icons.Default.Mouse, contentDescription = "切换触控板模式", modifier = Modifier.size(20.dp))
                    }
                }

                IconButton(onClick = onResetZoom, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.ZoomOutMap,
                        contentDescription = "重置缩放",
                        modifier = Modifier.size(20.dp)
                    )
                }

                IconButton(onClick = onStop, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "停止会话",
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ModifierKey(label: String, active: Boolean, onClick: () -> Unit) {
    if (active) {
        FilledTonalButton(
            onClick = onClick,
            modifier = Modifier.height(36.dp),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    } else {
        TextButton(
            onClick = onClick,
            modifier = Modifier.height(36.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}

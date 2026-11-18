package dev.pocketlinux.x11

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Chords offered in the "send keys" menu. Keysyms are X11 values;
 *  X11TouchHandler.sendKeyCombo presses modifiers → key → release. */
val KEY_COMBOS: List<Pair<String, IntArray>> = listOf(
    "Esc" to intArrayOf(0xFF1B),
    "Tab" to intArrayOf(0xFF09),
    "Super" to intArrayOf(0xFFEB),
    "Alt+Tab" to intArrayOf(0xFFE9, 0xFF09),
    "Ctrl+C" to intArrayOf(0xFFE3, 0x63),
    "Ctrl+D" to intArrayOf(0xFFE3, 0x64),
    "Ctrl+Z" to intArrayOf(0xFFE3, 0x7A),
    "Ctrl+Esc" to intArrayOf(0xFFE3, 0xFF1B),
    "Ctrl+Alt+Del" to intArrayOf(0xFFE3, 0xFFE9, 0xFFFF)
)

@Composable
fun FloatingToolbar(
    visible: Boolean,
    touchMode: TouchMode = TouchMode.TOUCH,
    modifier: Modifier = Modifier,
    onToggleKeyboard: () -> Unit = {},
    onToggleTouchMode: () -> Unit = {},
    onSendKeys: (IntArray) -> Unit = {},
    showResetZoom: Boolean = false,
    onResetZoom: () -> Unit = {},
    onMinimize: (() -> Unit)? = null,
    onStop: () -> Unit = {}
) {
    var keysMenuOpen by remember { mutableStateOf(false) }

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

                Box {
                    IconButton(onClick = { keysMenuOpen = true }, modifier = Modifier.size(40.dp)) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = "发送按键",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = keysMenuOpen,
                        onDismissRequest = { keysMenuOpen = false }
                    ) {
                        KEY_COMBOS.forEach { (label, keys) ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                onClick = {
                                    keysMenuOpen = false
                                    onSendKeys(keys)
                                }
                            )
                        }
                    }
                }

                if (showResetZoom) {
                    IconButton(onClick = onResetZoom, modifier = Modifier.size(40.dp)) {
                        Icon(
                            Icons.Default.ZoomOutMap,
                            contentDescription = "回到原始大小",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                if (onMinimize != null) {
                    IconButton(onClick = onMinimize, modifier = Modifier.size(40.dp)) {
                        Icon(
                            Icons.Default.Home,
                            contentDescription = "暂停并返回",
                            modifier = Modifier.size(20.dp)
                        )
                    }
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

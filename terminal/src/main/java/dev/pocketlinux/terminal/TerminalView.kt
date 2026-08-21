package dev.pocketlinux.terminal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

@Composable
fun TerminalView(
    screenState: StateFlow<ScreenState>,
    onInput: (String) -> Unit,
    modifier: Modifier = Modifier,
    colorScheme: TerminalColorScheme = TerminalColorScheme.Default,
    mouseMode: MouseMode = MouseMode.NONE,
    sgrMouseMode: Boolean = false
) {
    val state by screenState.collectAsState()
    val focusRequester = remember { FocusRequester() }
    var cursorVisible by remember { mutableStateOf(true) }

    var textFieldValue by remember { mutableStateOf(TextFieldValue("")) }
    val keyboardController = LocalSoftwareKeyboardController.current

    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current

    val textStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 14.sp,
        color = colorScheme.foreground
    )

    val colorLookup = remember(colorScheme) { buildColorLookup(colorScheme) }

    val charSize = remember(textStyle) {
        val measured = textMeasurer.measure("M", textStyle)
        Size(measured.size.width.toFloat(), measured.size.height.toFloat())
    }

    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            cursorVisible = !cursorVisible
        }
    }

    Box(
        modifier = modifier
            .background(colorScheme.background)
            .pointerInput(mouseMode, sgrMouseMode, charSize) {
                detectTapGestures { offset ->
                    focusRequester.requestFocus()
                    keyboardController?.show()

                    if (mouseMode != MouseMode.NONE) {
                        val col = (offset.x / charSize.width).toInt() + 1
                        val row = (offset.y / charSize.height).toInt() + 1
                        if (sgrMouseMode || mouseMode == MouseMode.SGR) {

                            onInput("\u001B[<0;${col};${row}M")
                            onInput("\u001B[<0;${col};${row}m")
                        } else if (mouseMode != MouseMode.NONE) {

                            val b = (0 + 32).toChar()
                            val x = (col + 32).toChar()
                            val y = (row + 32).toChar()
                            onInput("\u001B[M$b$x$y")
                        }
                    }
                }
            }
    ) {

        Canvas(modifier = Modifier.fillMaxSize()) {
            drawTerminal(
                state = state,
                charSize = charSize,
                textMeasurer = textMeasurer,
                textStyle = textStyle,
                colorScheme = colorScheme,
                colorLookup = colorLookup,
                cursorVisible = cursorVisible && state.cursorVisible
            )
        }

        BasicTextField(
            value = textFieldValue,
            onValueChange = { newValue ->

                val oldText = textFieldValue.text
                val newText = newValue.text

                if (newText.length > oldText.length) {

                    val addedText = newText.substring(oldText.length)

                    val processedText = addedText.replace("\n", "\r")
                    onInput(processedText)
                } else if (newText.length < oldText.length) {

                    val deletedCount = oldText.length - newText.length
                    repeat(deletedCount) {
                        onInput("\u007F")
                    }
                }

                textFieldValue = TextFieldValue("")
            },
            modifier = Modifier
                .focusRequester(focusRequester)
                .size(1.dp)
                .background(Color.Transparent)
                .onKeyEvent { event ->

                    if (event.type == KeyEventType.KeyDown) {
                        val input = keyToInput(event.key)
                        if (input != null) {
                            onInput(input)
                            true
                        } else {
                            false
                        }
                    } else {
                        false
                    }
                },
            textStyle = TextStyle(
                color = Color.Transparent,
                fontSize = 1.sp
            ),
            cursorBrush = SolidColor(Color.Transparent),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Ascii,
                imeAction = ImeAction.Send,
                autoCorrect = false,
                capitalization = KeyboardCapitalization.None
            ),
            onTextLayout = {},
            decorationBox = { innerTextField -> innerTextField() }
        )
    }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
        delay(300)
        keyboardController?.show()
    }
}

private fun resolveColor(
    termColor: TermColor,
    isBackground: Boolean,
    colorScheme: TerminalColorScheme,
    colorLookup: Array<Color>
): Color {
    return when (termColor) {
        is TermColor.Default -> if (isBackground) colorScheme.background else colorScheme.foreground
        is TermColor.Indexed -> {
            val idx = termColor.index.coerceIn(0, 255)
            colorLookup[idx]
        }
        is TermColor.Rgb -> Color(termColor.r, termColor.g, termColor.b)
    }
}

private fun buildColorLookup(scheme: TerminalColorScheme): Array<Color> {
    val table = Array(256) { Color.White }

    table[0] = scheme.black
    table[1] = scheme.red
    table[2] = scheme.green
    table[3] = scheme.yellow
    table[4] = scheme.blue
    table[5] = scheme.magenta
    table[6] = scheme.cyan
    table[7] = scheme.white
    table[8] = scheme.brightBlack
    table[9] = scheme.brightRed
    table[10] = scheme.brightGreen
    table[11] = scheme.brightYellow
    table[12] = scheme.brightBlue
    table[13] = scheme.brightMagenta
    table[14] = scheme.brightCyan
    table[15] = scheme.brightWhite

    for (i in 16..231) {
        val idx = i - 16
        val r = (idx / 36) * 51
        val g = ((idx % 36) / 6) * 51
        val b = (idx % 6) * 51
        table[i] = Color(r, g, b)
    }

    for (i in 232..255) {
        val gray = (i - 232) * 10 + 8
        table[i] = Color(gray, gray, gray)
    }
    return table
}

private fun DrawScope.drawTerminal(
    state: ScreenState,
    charSize: Size,
    textMeasurer: TextMeasurer,
    textStyle: TextStyle,
    colorScheme: TerminalColorScheme,
    colorLookup: Array<Color>,
    cursorVisible: Boolean
) {

    if (state.cells.isNotEmpty()) {
        drawColoredTerminal(state, charSize, textMeasurer, textStyle, colorScheme, colorLookup)
    } else {

        state.lines.forEachIndexed { row, line ->
            val y = row * charSize.height
            drawText(
                textMeasurer = textMeasurer,
                text = line,
                style = textStyle,
                topLeft = Offset(0f, y)
            )
        }
    }

    if (cursorVisible) {
        val cursorX = state.cursorCol * charSize.width
        val cursorY = state.cursorRow * charSize.height

        drawRect(
            color = colorScheme.cursor,
            topLeft = Offset(cursorX, cursorY),
            size = Size(charSize.width, charSize.height)
        )

        if (state.cursorRow < state.lines.size && state.cursorCol < state.lines[state.cursorRow].length) {
            val cursorChar = state.lines[state.cursorRow][state.cursorCol].toString()
            drawText(
                textMeasurer = textMeasurer,
                text = cursorChar,
                style = textStyle.copy(color = colorScheme.background),
                topLeft = Offset(cursorX, cursorY)
            )
        }
    }
}

private fun DrawScope.drawColoredTerminal(
    state: ScreenState,
    charSize: Size,
    textMeasurer: TextMeasurer,
    textStyle: TextStyle,
    colorScheme: TerminalColorScheme,
    colorLookup: Array<Color>
) {
    state.cells.forEachIndexed { row, cellRow ->
        val y = row * charSize.height
        var segStart = 0

        while (segStart < cellRow.size) {
            val attrs = cellRow[segStart].attrs
            var segEnd = segStart + 1

            while (segEnd < cellRow.size && cellRow[segEnd].attrs == attrs) {
                segEnd++
            }

            var fgColor = resolveColor(attrs.fg, false, colorScheme, colorLookup)
            var bgColor = resolveColor(attrs.bg, true, colorScheme, colorLookup)

            if (attrs.reverse) {
                val tmp = fgColor
                fgColor = bgColor
                bgColor = tmp
            }

            if (bgColor != colorScheme.background) {
                drawRect(
                    color = bgColor,
                    topLeft = Offset(segStart * charSize.width, y),
                    size = Size((segEnd - segStart) * charSize.width, charSize.height)
                )
            }

            val segText = buildString {
                for (i in segStart until segEnd) {
                    append(cellRow[i].char)
                }
            }

            if (segText.isNotBlank()) {
                val segStyle = textStyle.copy(
                    color = fgColor,
                    fontWeight = if (attrs.bold) FontWeight.Bold else FontWeight.Normal,
                    fontStyle = if (attrs.italic) FontStyle.Italic else FontStyle.Normal,
                    textDecoration = when {
                        attrs.underline && attrs.strikethrough -> TextDecoration.combine(
                            listOf(TextDecoration.Underline, TextDecoration.LineThrough)
                        )
                        attrs.underline -> TextDecoration.Underline
                        attrs.strikethrough -> TextDecoration.LineThrough
                        else -> TextDecoration.None
                    }
                )
                drawText(
                    textMeasurer = textMeasurer,
                    text = segText,
                    style = segStyle,
                    topLeft = Offset(segStart * charSize.width, y)
                )
            }

            segStart = segEnd
        }
    }
}

private fun keyToInput(key: Key): String? {
    return when (key) {
        Key.Enter -> "\r"
        Key.Backspace -> "\u007F"
        Key.Tab -> "\t"
        Key.Escape -> "\u001B"
        Key.DirectionUp -> "\u001B[A"
        Key.DirectionDown -> "\u001B[B"
        Key.DirectionRight -> "\u001B[C"
        Key.DirectionLeft -> "\u001B[D"
        Key.Home -> "\u001B[H"
        Key.MoveEnd -> "\u001B[F"
        Key.Insert -> "\u001B[2~"
        Key.Delete -> "\u001B[3~"
        Key.PageUp -> "\u001B[5~"
        Key.PageDown -> "\u001B[6~"
        Key.F1 -> "\u001BOP"
        Key.F2 -> "\u001BOQ"
        Key.F3 -> "\u001BOR"
        Key.F4 -> "\u001BOS"
        Key.F5 -> "\u001B[15~"
        Key.F6 -> "\u001B[17~"
        Key.F7 -> "\u001B[18~"
        Key.F8 -> "\u001B[19~"
        Key.F9 -> "\u001B[20~"
        Key.F10 -> "\u001B[21~"
        Key.F11 -> "\u001B[23~"
        Key.F12 -> "\u001B[24~"
        else -> null
    }
}

data class TerminalColorScheme(
    val background: Color,
    val foreground: Color,
    val cursor: Color,
    val black: Color,
    val red: Color,
    val green: Color,
    val yellow: Color,
    val blue: Color,
    val magenta: Color,
    val cyan: Color,
    val white: Color,
    val brightBlack: Color,
    val brightRed: Color,
    val brightGreen: Color,
    val brightYellow: Color,
    val brightBlue: Color,
    val brightMagenta: Color,
    val brightCyan: Color,
    val brightWhite: Color
) {
    companion object {
        val Default = TerminalColorScheme(
            background = Color(0xFF1E1E1E),
            foreground = Color(0xFFD4D4D4),
            cursor = Color(0xFFAEAFAD),
            black = Color(0xFF000000),
            red = Color(0xFFCD3131),
            green = Color(0xFF0DBC79),
            yellow = Color(0xFFE5E510),
            blue = Color(0xFF2472C8),
            magenta = Color(0xFFBC3FBC),
            cyan = Color(0xFF11A8CD),
            white = Color(0xFFE5E5E5),
            brightBlack = Color(0xFF666666),
            brightRed = Color(0xFFF14C4C),
            brightGreen = Color(0xFF23D18B),
            brightYellow = Color(0xFFF5F543),
            brightBlue = Color(0xFF3B8EEA),
            brightMagenta = Color(0xFFD670D6),
            brightCyan = Color(0xFF29B8DB),
            brightWhite = Color(0xFFFFFFFF)
        )

        val Solarized = TerminalColorScheme(
            background = Color(0xFF002B36),
            foreground = Color(0xFF839496),
            cursor = Color(0xFF93A1A1),
            black = Color(0xFF073642),
            red = Color(0xFFDC322F),
            green = Color(0xFF859900),
            yellow = Color(0xFFB58900),
            blue = Color(0xFF268BD2),
            magenta = Color(0xFFD33682),
            cyan = Color(0xFF2AA198),
            white = Color(0xFFEEE8D5),
            brightBlack = Color(0xFF002B36),
            brightRed = Color(0xFFCB4B16),
            brightGreen = Color(0xFF586E75),
            brightYellow = Color(0xFF657B83),
            brightBlue = Color(0xFF839496),
            brightMagenta = Color(0xFF6C71C4),
            brightCyan = Color(0xFF93A1A1),
            brightWhite = Color(0xFFFDF6E3)
        )

        val Monokai = TerminalColorScheme(
            background = Color(0xFF272822),
            foreground = Color(0xFFF8F8F2),
            cursor = Color(0xFFF8F8F0),
            black = Color(0xFF272822),
            red = Color(0xFFF92672),
            green = Color(0xFFA6E22E),
            yellow = Color(0xFFF4BF75),
            blue = Color(0xFF66D9EF),
            magenta = Color(0xFFAE81FF),
            cyan = Color(0xFFA1EFE4),
            white = Color(0xFFF8F8F2),
            brightBlack = Color(0xFF75715E),
            brightRed = Color(0xFFF92672),
            brightGreen = Color(0xFFA6E22E),
            brightYellow = Color(0xFFF4BF75),
            brightBlue = Color(0xFF66D9EF),
            brightMagenta = Color(0xFFAE81FF),
            brightCyan = Color(0xFFA1EFE4),
            brightWhite = Color(0xFFF9F8F5)
        )
    }
}

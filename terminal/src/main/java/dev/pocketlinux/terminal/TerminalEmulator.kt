package dev.pocketlinux.terminal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed class TermColor {
    data object Default : TermColor()
    data class Indexed(val index: Int) : TermColor()
    data class Rgb(val r: Int, val g: Int, val b: Int) : TermColor()
}

data class CellAttributes(
    val fg: TermColor = TermColor.Default,
    val bg: TermColor = TermColor.Default,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val reverse: Boolean = false,
    val strikethrough: Boolean = false
) {
    companion object {
        val DEFAULT = CellAttributes()
    }
}

data class TerminalCell(
    val char: Char = ' ',
    val attrs: CellAttributes = CellAttributes.DEFAULT
)

enum class MouseMode {
    NONE,
    X10,
    NORMAL,
    BUTTON,
    SGR
}

class TerminalEmulator(
    columns: Int = 80,
    rows: Int = 24
) {
    var columns = columns.coerceAtLeast(1)
        private set
    var rows = rows.coerceAtLeast(1)
        private set

    private var mainScreenBuffer = Array(this.rows) { CharArray(this.columns) { ' ' } }
    private var mainColorBuffer = Array(this.rows) { Array(this.columns) { CellAttributes.DEFAULT } }

    private var altScreenBuffer = Array(this.rows) { CharArray(this.columns) { ' ' } }
    private var altColorBuffer = Array(this.rows) { Array(this.columns) { CellAttributes.DEFAULT } }

    private var screenBuffer = mainScreenBuffer
    private var colorBuffer = mainColorBuffer
    private var isAltBuffer = false

    private var cursorRow = 0
    private var cursorCol = 0
    private var cursorVisible = true

    private var currentAttrs = CellAttributes.DEFAULT

    private var scrollTop = 0
    private var scrollBottom = this.rows - 1

    private var savedCursorState: SavedCursorState? = null
    private var savedCursorStateAlt: SavedCursorState? = null

    private var scoCursorRow = 0
    private var scoCursorCol = 0

    var mouseMode = MouseMode.NONE
        private set
    private var sgrMouseMode = false

    private var applicationCursorKeys = false

    private var newLineMode: Boolean = true

    private var escapeState = EscapeState.NORMAL
    private val escapeBuffer = StringBuilder()

    var onDsr: ((String) -> Unit)? = null
    var onOsc52Clipboard: ((String) -> Unit)? = null

    private val _screenState = MutableStateFlow(buildScreenState())
    val screenState: StateFlow<ScreenState> = _screenState.asStateFlow()

    fun processInput(data: ByteArray) {
        for (i in data.indices) {
            processChar(data[i].toInt() and 0xFF)
        }
        notifyUpdate()
    }

    fun processInput(text: String) {
        for (i in text.indices) {
            processChar(text[i].code)
        }
        notifyUpdate()
    }

    private fun processChar(code: Int) {
        when (escapeState) {
            EscapeState.NORMAL -> handleNormal(code)
            EscapeState.ESCAPE -> handleEscape(code)
            EscapeState.CSI -> handleCSI(code)
            EscapeState.OSC -> handleOSC(code)
        }
    }

    private fun handleNormal(code: Int) {
        when (code) {
            0x1B -> {
                escapeState = EscapeState.ESCAPE
                escapeBuffer.clear()
            }
            0x07 -> { }
            0x08 -> {
                if (cursorCol > 0) cursorCol--
            }
            0x09 -> {
                cursorCol = ((cursorCol / 8) + 1) * 8
                if (cursorCol >= columns) cursorCol = columns - 1
            }
            0x0A, 0x0B, 0x0C -> {
                lineFeed()

                if (newLineMode) cursorCol = 0
            }
            0x0D -> {
                cursorCol = 0
            }
            else -> {
                if (code >= 0x20) {
                    putChar(code.toChar())
                }
            }
        }
    }

    private fun handleEscape(code: Int) {
        when (code) {
            '['.code -> {
                escapeState = EscapeState.CSI
                escapeBuffer.clear()
            }
            ']'.code -> {
                escapeState = EscapeState.OSC
                escapeBuffer.clear()
            }
            'c'.code -> {
                reset()
                escapeState = EscapeState.NORMAL
            }
            '7'.code -> {
                savedCursorState = SavedCursorState(cursorRow, cursorCol, currentAttrs)
                escapeState = EscapeState.NORMAL
            }
            '8'.code -> {
                savedCursorState?.let { saved ->
                    cursorRow = saved.row.coerceIn(0, rows - 1)
                    cursorCol = saved.col.coerceIn(0, columns - 1)
                    currentAttrs = saved.attrs
                }
                escapeState = EscapeState.NORMAL
            }
            'D'.code -> {
                lineFeed()
                escapeState = EscapeState.NORMAL
            }
            'M'.code -> {
                reverseLineFeed()
                escapeState = EscapeState.NORMAL
            }
            else -> {
                escapeState = EscapeState.NORMAL
            }
        }
    }

    private fun handleCSI(code: Int) {
        if (code in 0x30..0x3F || code == ';'.code) {
            escapeBuffer.append(code.toChar())
        } else {
            executeCSI(code.toChar())
            escapeState = EscapeState.NORMAL
        }
    }

    private fun handleOSC(code: Int) {
        if (code == 0x07 || (code == '\\'.code && escapeBuffer.endsWith('\u001B'))) {

            val content = if (code == '\\'.code && escapeBuffer.endsWith('\u001B')) {
                escapeBuffer.substring(0, escapeBuffer.length - 1)
            } else {
                escapeBuffer.toString()
            }
            processOSC(content)
            escapeState = EscapeState.NORMAL
        } else if (code == 0x1B) {

            escapeBuffer.append(code.toChar())
        } else {
            escapeBuffer.append(code.toChar())
        }
    }

    private fun processOSC(content: String) {

        if (content.startsWith("52;")) {
            val parts = content.split(';', limit = 3)
            if (parts.size >= 3) {
                val data = parts[2]
                try {
                val decoded = String(java.util.Base64.getDecoder().decode(data))
                    onOsc52Clipboard?.invoke(decoded)
                } catch (_: Exception) {

                }
            }
        }
    }

    private fun executeCSI(finalChar: Char) {
        val rawParams = escapeBuffer.toString()
        val isPrivate = rawParams.startsWith('?')
        val paramStr = if (isPrivate) rawParams.substring(1) else rawParams
        val params = parseParams(paramStr)

        when (finalChar) {
            'A' -> {
                cursorRow = maxOf(0, cursorRow - params.getOrElse(0) { 1 }.coerceAtLeast(1))
            }
            'B' -> {
                cursorRow = minOf(rows - 1, cursorRow + params.getOrElse(0) { 1 }.coerceAtLeast(1))
            }
            'C' -> {
                cursorCol = minOf(columns - 1, cursorCol + params.getOrElse(0) { 1 }.coerceAtLeast(1))
            }
            'D' -> {
                cursorCol = maxOf(0, cursorCol - params.getOrElse(0) { 1 }.coerceAtLeast(1))
            }
            'H', 'f' -> {
                cursorRow = (params.getOrElse(0) { 1 } - 1).coerceIn(0, rows - 1)
                cursorCol = (params.getOrElse(1) { 1 } - 1).coerceIn(0, columns - 1)
            }
            'G' -> {
                cursorCol = (params.getOrElse(0) { 1 } - 1).coerceIn(0, columns - 1)
            }
            'd' -> {
                cursorRow = (params.getOrElse(0) { 1 } - 1).coerceIn(0, rows - 1)
            }
            'J' -> {
                when (params.getOrElse(0) { 0 }) {
                    0 -> clearFromCursor()
                    1 -> clearToCursor()
                    2, 3 -> clearScreen()
                }
            }
            'K' -> {
                when (params.getOrElse(0) { 0 }) {
                    0 -> clearLineFromCursor()
                    1 -> clearLineToCursor()
                    2 -> clearLine()
                }
            }
            'L' -> {
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                insertLines(count)
            }
            'M' -> {
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                deleteLines(count)
            }
            'P' -> {
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                deleteChars(count)
            }
            '@' -> {
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                insertChars(count)
            }
            'S' -> {
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                repeat(count) { scrollUp() }
            }
            'T' -> {
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                repeat(count) { scrollDown() }
            }
            'X' -> {
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                eraseChars(count)
            }
            'm' -> {
                handleSGR(params)
            }
            'r' -> {
                val top = (params.getOrElse(0) { 1 } - 1).coerceIn(0, rows - 1)
                val bottom = (params.getOrElse(1) { rows } - 1).coerceIn(0, rows - 1)
                if (top < bottom) {
                    scrollTop = top
                    scrollBottom = bottom
                }
                cursorRow = 0
                cursorCol = 0
            }
            'h' -> {
                if (isPrivate) handleDECSET(params)
            }
            'l' -> {
                if (isPrivate) handleDECRST(params)
            }
            'n' -> {
                if (params.getOrElse(0) { 0 } == 6) {

                    onDsr?.invoke("\u001B[${cursorRow + 1};${cursorCol + 1}R")
                }
            }
            's' -> {
                scoCursorRow = cursorRow
                scoCursorCol = cursorCol
            }
            'u' -> {
                cursorRow = scoCursorRow.coerceIn(0, rows - 1)
                cursorCol = scoCursorCol.coerceIn(0, columns - 1)
            }
        }
    }

    private fun handleDECSET(params: List<Int>) {
        for (p in params) {
            when (p) {
                1 -> applicationCursorKeys = true
                20 -> newLineMode = true
                25 -> cursorVisible = true
                1000 -> { mouseMode = MouseMode.NORMAL; sgrMouseMode = false }
                1002 -> { mouseMode = MouseMode.BUTTON; sgrMouseMode = false }
                1006 -> sgrMouseMode = true
                1049 -> {
                    if (!isAltBuffer) {
                        savedCursorStateAlt = SavedCursorState(cursorRow, cursorCol, currentAttrs)
                        switchToAltBuffer()
                        clearScreen()
                    }
                }
            }
        }
    }

    private fun handleDECRST(params: List<Int>) {
        for (p in params) {
            when (p) {
                1 -> applicationCursorKeys = false
                20 -> newLineMode = false
                25 -> cursorVisible = false
                1000 -> { mouseMode = MouseMode.NONE; sgrMouseMode = false }
                1002 -> { mouseMode = MouseMode.NONE; sgrMouseMode = false }
                1006 -> sgrMouseMode = false
                1049 -> {
                    if (isAltBuffer) {
                        switchToMainBuffer()
                        savedCursorStateAlt?.let { saved ->
                            cursorRow = saved.row.coerceIn(0, rows - 1)
                            cursorCol = saved.col.coerceIn(0, columns - 1)
                            currentAttrs = saved.attrs
                        }
                        savedCursorStateAlt = null
                    }
                }
            }
        }
    }

    private fun switchToAltBuffer() {
        isAltBuffer = true
        altScreenBuffer = Array(rows) { CharArray(columns) { ' ' } }
        altColorBuffer = Array(rows) { Array(columns) { CellAttributes.DEFAULT } }
        screenBuffer = altScreenBuffer
        colorBuffer = altColorBuffer
    }

    private fun switchToMainBuffer() {
        isAltBuffer = false
        screenBuffer = mainScreenBuffer
        colorBuffer = mainColorBuffer
    }

    private fun handleSGR(params: List<Int>) {
        if (params.isEmpty()) {
            resetAttributes()
            return
        }

        var i = 0
        while (i < params.size) {
            when (params[i]) {
                0 -> resetAttributes()
                1 -> currentAttrs = currentAttrs.copy(bold = true)
                3 -> currentAttrs = currentAttrs.copy(italic = true)
                4 -> currentAttrs = currentAttrs.copy(underline = true)
                7 -> currentAttrs = currentAttrs.copy(reverse = true)
                9 -> currentAttrs = currentAttrs.copy(strikethrough = true)
                22 -> currentAttrs = currentAttrs.copy(bold = false)
                23 -> currentAttrs = currentAttrs.copy(italic = false)
                24 -> currentAttrs = currentAttrs.copy(underline = false)
                27 -> currentAttrs = currentAttrs.copy(reverse = false)
                29 -> currentAttrs = currentAttrs.copy(strikethrough = false)
                in 30..37 -> currentAttrs = currentAttrs.copy(fg = TermColor.Indexed(params[i] - 30))
                in 40..47 -> currentAttrs = currentAttrs.copy(bg = TermColor.Indexed(params[i] - 40))
                38 -> {
                    if (i + 1 < params.size) {
                        when (params[i + 1]) {
                            5 -> {
                                if (i + 2 < params.size) {
                                    currentAttrs = currentAttrs.copy(fg = TermColor.Indexed(params[i + 2]))
                                    i += 2
                                }
                            }
                            2 -> {
                                if (i + 4 < params.size) {
                                    currentAttrs = currentAttrs.copy(
                                        fg = TermColor.Rgb(
                                            params[i + 2].coerceIn(0, 255),
                                            params[i + 3].coerceIn(0, 255),
                                            params[i + 4].coerceIn(0, 255)
                                        )
                                    )
                                    i += 4
                                }
                            }
                        }
                    }
                }
                48 -> {
                    if (i + 1 < params.size) {
                        when (params[i + 1]) {
                            5 -> {
                                if (i + 2 < params.size) {
                                    currentAttrs = currentAttrs.copy(bg = TermColor.Indexed(params[i + 2]))
                                    i += 2
                                }
                            }
                            2 -> {
                                if (i + 4 < params.size) {
                                    currentAttrs = currentAttrs.copy(
                                        bg = TermColor.Rgb(
                                            params[i + 2].coerceIn(0, 255),
                                            params[i + 3].coerceIn(0, 255),
                                            params[i + 4].coerceIn(0, 255)
                                        )
                                    )
                                    i += 4
                                }
                            }
                        }
                    }
                }
                39 -> currentAttrs = currentAttrs.copy(fg = TermColor.Default)
                49 -> currentAttrs = currentAttrs.copy(bg = TermColor.Default)
                in 90..97 -> currentAttrs = currentAttrs.copy(fg = TermColor.Indexed(params[i] - 90 + 8))
                in 100..107 -> currentAttrs = currentAttrs.copy(bg = TermColor.Indexed(params[i] - 100 + 8))
            }
            i++
        }
    }

    private fun parseParams(str: String): List<Int> {
        if (str.isEmpty()) return emptyList()
        return str.split(';').map { it.toIntOrNull() ?: 0 }
    }

    private fun putChar(char: Char) {
        if (cursorCol >= columns) {
            cursorCol = 0
            lineFeed()
        }
        screenBuffer[cursorRow][cursorCol] = char
        colorBuffer[cursorRow][cursorCol] = currentAttrs
        cursorCol++
    }

    private fun lineFeed() {
        if (cursorRow == scrollBottom) {
            scrollUp()
        } else if (cursorRow < rows - 1) {
            cursorRow++
        }
    }

    private fun reverseLineFeed() {
        if (cursorRow == scrollTop) {
            scrollDown()
        } else if (cursorRow > 0) {
            cursorRow--
        }
    }

    private fun scrollUp() {

        val recycledChars = screenBuffer[scrollTop]
        val recycledColor = colorBuffer[scrollTop]
        for (i in scrollTop until scrollBottom) {
            screenBuffer[i] = screenBuffer[i + 1]
            colorBuffer[i] = colorBuffer[i + 1]
        }
        recycledChars.fill(' ')
        screenBuffer[scrollBottom] = recycledChars
        recycledColor.fill(CellAttributes.DEFAULT)
        colorBuffer[scrollBottom] = recycledColor
    }

    private fun scrollDown() {

        val recycledChars = screenBuffer[scrollBottom]
        val recycledColor = colorBuffer[scrollBottom]
        for (i in scrollBottom downTo scrollTop + 1) {
            screenBuffer[i] = screenBuffer[i - 1]
            colorBuffer[i] = colorBuffer[i - 1]
        }
        recycledChars.fill(' ')
        screenBuffer[scrollTop] = recycledChars
        recycledColor.fill(CellAttributes.DEFAULT)
        colorBuffer[scrollTop] = recycledColor
    }

    private fun insertLines(count: Int) {
        if (cursorRow < scrollTop || cursorRow > scrollBottom) return
        val n = count.coerceAtMost(scrollBottom - cursorRow + 1)
        for (i in scrollBottom downTo cursorRow + n) {
            screenBuffer[i] = screenBuffer[i - n].copyOf()
            colorBuffer[i] = colorBuffer[i - n].copyOf()
        }
        for (i in cursorRow until (cursorRow + n).coerceAtMost(scrollBottom + 1)) {
            screenBuffer[i] = CharArray(columns) { ' ' }
            colorBuffer[i] = Array(columns) { CellAttributes.DEFAULT }
        }
    }

    private fun deleteLines(count: Int) {
        if (cursorRow < scrollTop || cursorRow > scrollBottom) return
        val n = count.coerceAtMost(scrollBottom - cursorRow + 1)
        for (i in cursorRow..(scrollBottom - n)) {
            screenBuffer[i] = screenBuffer[i + n].copyOf()
            colorBuffer[i] = colorBuffer[i + n].copyOf()
        }
        for (i in (scrollBottom - n + 1)..scrollBottom) {
            screenBuffer[i] = CharArray(columns) { ' ' }
            colorBuffer[i] = Array(columns) { CellAttributes.DEFAULT }
        }
    }

    private fun deleteChars(count: Int) {
        val n = count.coerceAtMost(columns - cursorCol)
        for (i in cursorCol until columns - n) {
            screenBuffer[cursorRow][i] = screenBuffer[cursorRow][i + n]
            colorBuffer[cursorRow][i] = colorBuffer[cursorRow][i + n]
        }
        for (i in (columns - n) until columns) {
            screenBuffer[cursorRow][i] = ' '
            colorBuffer[cursorRow][i] = CellAttributes.DEFAULT
        }
    }

    private fun insertChars(count: Int) {
        val n = count.coerceAtMost(columns - cursorCol)
        for (i in (columns - 1) downTo (cursorCol + n)) {
            screenBuffer[cursorRow][i] = screenBuffer[cursorRow][i - n]
            colorBuffer[cursorRow][i] = colorBuffer[cursorRow][i - n]
        }
        for (i in cursorCol until (cursorCol + n).coerceAtMost(columns)) {
            screenBuffer[cursorRow][i] = ' '
            colorBuffer[cursorRow][i] = CellAttributes.DEFAULT
        }
    }

    private fun eraseChars(count: Int) {
        val n = count.coerceAtMost(columns - cursorCol)
        for (i in cursorCol until cursorCol + n) {
            screenBuffer[cursorRow][i] = ' '
            colorBuffer[cursorRow][i] = CellAttributes.DEFAULT
        }
    }

    private fun clearScreen() {
        for (i in 0 until rows) {
            screenBuffer[i].fill(' ')
            colorBuffer[i] = Array(columns) { CellAttributes.DEFAULT }
        }
    }

    private fun clearFromCursor() {
        clearLineFromCursor()
        for (i in cursorRow + 1 until rows) {
            screenBuffer[i].fill(' ')
            colorBuffer[i] = Array(columns) { CellAttributes.DEFAULT }
        }
    }

    private fun clearToCursor() {
        clearLineToCursor()
        for (i in 0 until cursorRow) {
            screenBuffer[i].fill(' ')
            colorBuffer[i] = Array(columns) { CellAttributes.DEFAULT }
        }
    }

    private fun clearLine() {
        screenBuffer[cursorRow].fill(' ')
        colorBuffer[cursorRow] = Array(columns) { CellAttributes.DEFAULT }
    }

    private fun clearLineFromCursor() {
        for (i in cursorCol until columns) {
            screenBuffer[cursorRow][i] = ' '
            colorBuffer[cursorRow][i] = CellAttributes.DEFAULT
        }
    }

    private fun clearLineToCursor() {
        for (i in 0..cursorCol.coerceAtMost(columns - 1)) {
            screenBuffer[cursorRow][i] = ' '
            colorBuffer[cursorRow][i] = CellAttributes.DEFAULT
        }
    }

    private fun resetAttributes() {
        currentAttrs = CellAttributes.DEFAULT
    }

    fun reset() {
        clearScreen()
        cursorRow = 0
        cursorCol = 0
        cursorVisible = true
        resetAttributes()
        scrollTop = 0
        scrollBottom = rows - 1
        mouseMode = MouseMode.NONE
        sgrMouseMode = false
        applicationCursorKeys = false
        newLineMode = true
        isAltBuffer = false
        screenBuffer = mainScreenBuffer
        colorBuffer = mainColorBuffer
        escapeState = EscapeState.NORMAL
        escapeBuffer.clear()
        notifyUpdate()
    }

    fun resize(newColumns: Int, newRows: Int) {
        val targetColumns = newColumns.coerceAtLeast(1)
        val targetRows = newRows.coerceAtLeast(1)
        if (targetColumns == columns && targetRows == rows) return

        fun resizeBuffer(
            oldScreen: Array<CharArray>,
            oldColor: Array<Array<CellAttributes>>,
            oldRows: Int,
            oldCols: Int
        ): Pair<Array<CharArray>, Array<Array<CellAttributes>>> {
            val newScreen = Array(targetRows) { CharArray(targetColumns) { ' ' } }
            val newColor = Array(targetRows) { Array(targetColumns) { CellAttributes.DEFAULT } }
            val copyRows = minOf(oldRows, targetRows)
            val copyCols = minOf(oldCols, targetColumns)
            for (row in 0 until copyRows) {
                for (col in 0 until copyCols) {
                    newScreen[row][col] = oldScreen[row][col]
                    newColor[row][col] = oldColor[row][col]
                }
            }
            return newScreen to newColor
        }

        val (newMain, newMainColor) = resizeBuffer(mainScreenBuffer, mainColorBuffer, rows, columns)
        mainScreenBuffer = newMain
        mainColorBuffer = newMainColor

        val (newAlt, newAltColor) = resizeBuffer(altScreenBuffer, altColorBuffer, rows, columns)
        altScreenBuffer = newAlt
        altColorBuffer = newAltColor

        screenBuffer = if (isAltBuffer) altScreenBuffer else mainScreenBuffer
        colorBuffer = if (isAltBuffer) altColorBuffer else mainColorBuffer

        columns = targetColumns
        rows = targetRows
        cursorRow = cursorRow.coerceIn(0, rows - 1)
        cursorCol = cursorCol.coerceIn(0, columns - 1)
        scrollTop = 0
        scrollBottom = rows - 1
        notifyUpdate()
    }

    private fun buildScreenState(): ScreenState {
        val cells = List(rows) { row ->
            List(columns) { col ->
                TerminalCell(screenBuffer[row][col], colorBuffer[row][col])
            }
        }
        return ScreenState(
            lines = screenBuffer.map { it.concatToString() },
            cells = cells,
            cursorRow = cursorRow,
            cursorCol = cursorCol,
            cursorVisible = cursorVisible
        )
    }

    private fun notifyUpdate() {
        _screenState.value = buildScreenState()
    }

    fun isApplicationCursorKeys(): Boolean = applicationCursorKeys

    fun isSgrMouseMode(): Boolean = sgrMouseMode

    private data class SavedCursorState(
        val row: Int,
        val col: Int,
        val attrs: CellAttributes
    )

    private enum class EscapeState {
        NORMAL, ESCAPE, CSI, OSC
    }
}

data class ScreenState(
    val lines: List<String>,
    val cells: List<List<TerminalCell>> = emptyList(),
    val cursorRow: Int,
    val cursorCol: Int,
    val cursorVisible: Boolean = true
)

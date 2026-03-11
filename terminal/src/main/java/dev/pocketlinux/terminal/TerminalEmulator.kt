package dev.pocketlinux.terminal

import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 终端颜色
 */
sealed class TermColor {
    data object Default : TermColor()
    data class Indexed(val index: Int) : TermColor()
    data class Rgb(val r: Int, val g: Int, val b: Int) : TermColor()
}

/**
 * 单元格属性
 */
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

/**
 * 终端单元格
 */
data class TerminalCell(
    val char: Char = ' ',
    val attrs: CellAttributes = CellAttributes.DEFAULT
)

/**
 * 鼠标模式
 */
enum class MouseMode {
    NONE,       // 不报告
    X10,        // ?9  - 仅按下
    NORMAL,     // ?1000 - 按下和释放
    BUTTON,     // ?1002 - 按下/释放/拖拽
    SGR         // ?1006 - SGR 扩展格式
}

/**
 * VT100/ANSI 终端仿真器
 *
 * 处理终端转义序列，管理屏幕缓冲区
 */
class TerminalEmulator(
    columns: Int = 80,
    rows: Int = 24
) {
    var columns = columns.coerceAtLeast(1)
        private set
    var rows = rows.coerceAtLeast(1)
        private set

    // 主屏幕缓冲区
    private var mainScreenBuffer = Array(this.rows) { CharArray(this.columns) { ' ' } }
    private var mainColorBuffer = Array(this.rows) { Array(this.columns) { CellAttributes.DEFAULT } }

    // 交替屏幕缓冲区
    private var altScreenBuffer = Array(this.rows) { CharArray(this.columns) { ' ' } }
    private var altColorBuffer = Array(this.rows) { Array(this.columns) { CellAttributes.DEFAULT } }

    // 当前活跃缓冲区引用
    private var screenBuffer = mainScreenBuffer
    private var colorBuffer = mainColorBuffer
    private var isAltBuffer = false

    // 光标位置
    private var cursorRow = 0
    private var cursorCol = 0
    private var cursorVisible = true

    // 当前属性
    private var currentAttrs = CellAttributes.DEFAULT

    // 滚动区域
    private var scrollTop = 0
    private var scrollBottom = this.rows - 1

    // 光标保存/恢复 (DECSC/DECRC)
    private var savedCursorState: SavedCursorState? = null
    private var savedCursorStateAlt: SavedCursorState? = null

    // SCO 光标保存/恢复 (CSI s/u)
    private var scoCursorRow = 0
    private var scoCursorCol = 0

    // 鼠标模式
    var mouseMode = MouseMode.NONE
        private set
    private var sgrMouseMode = false // ?1006 SGR 格式

    // DECCKM - 应用光标键模式
    private var applicationCursorKeys = false

    // 转义序列状态
    private var escapeState = EscapeState.NORMAL
    private val escapeBuffer = StringBuilder()

    // 回调
    var onDsr: ((String) -> Unit)? = null
    var onOsc52Clipboard: ((String) -> Unit)? = null

    // 屏幕更新状态
    private val _screenState = MutableStateFlow(buildScreenState())
    val screenState: StateFlow<ScreenState> = _screenState.asStateFlow()

    /**
     * 处理从 PTY 接收的数据
     */
    fun processInput(data: ByteArray) {
        data.forEach { byte ->
            processChar(byte.toInt() and 0xFF)
        }
        notifyUpdate()
    }

    fun processInput(text: String) {
        text.forEach { char ->
            processChar(char.code)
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
            0x1B -> { // ESC
                escapeState = EscapeState.ESCAPE
                escapeBuffer.clear()
            }
            0x07 -> { } // BEL - 忽略
            0x08 -> { // BS - 退格
                if (cursorCol > 0) cursorCol--
            }
            0x09 -> { // TAB
                cursorCol = ((cursorCol / 8) + 1) * 8
                if (cursorCol >= columns) cursorCol = columns - 1
            }
            0x0A, 0x0B, 0x0C -> { // LF, VT, FF - 换行
                lineFeed()
            }
            0x0D -> { // CR - 回车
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
            'c'.code -> { // RIS - 重置
                reset()
                escapeState = EscapeState.NORMAL
            }
            '7'.code -> { // DECSC - 保存光标
                savedCursorState = SavedCursorState(cursorRow, cursorCol, currentAttrs)
                escapeState = EscapeState.NORMAL
            }
            '8'.code -> { // DECRC - 恢复光标
                savedCursorState?.let { saved ->
                    cursorRow = saved.row.coerceIn(0, rows - 1)
                    cursorCol = saved.col.coerceIn(0, columns - 1)
                    currentAttrs = saved.attrs
                }
                escapeState = EscapeState.NORMAL
            }
            'D'.code -> { // IND - 下移一行（可能滚动）
                lineFeed()
                escapeState = EscapeState.NORMAL
            }
            'M'.code -> { // RI - 上移一行（可能滚动）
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
            // OSC 结束 (BEL 或 ST)
            val content = if (code == '\\'.code && escapeBuffer.endsWith('\u001B')) {
                escapeBuffer.substring(0, escapeBuffer.length - 1)
            } else {
                escapeBuffer.toString()
            }
            processOSC(content)
            escapeState = EscapeState.NORMAL
        } else if (code == 0x1B) {
            // 可能是 ST 序列的开头
            escapeBuffer.append(code.toChar())
        } else {
            escapeBuffer.append(code.toChar())
        }
    }

    private fun processOSC(content: String) {
        // OSC 52: 剪贴板操作
        if (content.startsWith("52;")) {
            val parts = content.split(';', limit = 3)
            if (parts.size >= 3) {
                val data = parts[2]
                try {
                    val decoded = String(Base64.decode(data, Base64.DEFAULT))
                    onOsc52Clipboard?.invoke(decoded)
                } catch (_: Exception) {
                    // 忽略无效 base64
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
            'A' -> { // CUU - 光标上移
                cursorRow = maxOf(0, cursorRow - params.getOrElse(0) { 1 }.coerceAtLeast(1))
            }
            'B' -> { // CUD - 光标下移
                cursorRow = minOf(rows - 1, cursorRow + params.getOrElse(0) { 1 }.coerceAtLeast(1))
            }
            'C' -> { // CUF - 光标右移
                cursorCol = minOf(columns - 1, cursorCol + params.getOrElse(0) { 1 }.coerceAtLeast(1))
            }
            'D' -> { // CUB - 光标左移
                cursorCol = maxOf(0, cursorCol - params.getOrElse(0) { 1 }.coerceAtLeast(1))
            }
            'H', 'f' -> { // CUP - 设置光标位置
                cursorRow = (params.getOrElse(0) { 1 } - 1).coerceIn(0, rows - 1)
                cursorCol = (params.getOrElse(1) { 1 } - 1).coerceIn(0, columns - 1)
            }
            'G' -> { // CHA - 列绝对定位
                cursorCol = (params.getOrElse(0) { 1 } - 1).coerceIn(0, columns - 1)
            }
            'd' -> { // VPA - 行绝对定位
                cursorRow = (params.getOrElse(0) { 1 } - 1).coerceIn(0, rows - 1)
            }
            'J' -> { // ED - 清除屏幕
                when (params.getOrElse(0) { 0 }) {
                    0 -> clearFromCursor()
                    1 -> clearToCursor()
                    2, 3 -> clearScreen()
                }
            }
            'K' -> { // EL - 清除行
                when (params.getOrElse(0) { 0 }) {
                    0 -> clearLineFromCursor()
                    1 -> clearLineToCursor()
                    2 -> clearLine()
                }
            }
            'L' -> { // IL - 插入行
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                insertLines(count)
            }
            'M' -> { // DL - 删除行
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                deleteLines(count)
            }
            'P' -> { // DCH - 删除字符
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                deleteChars(count)
            }
            '@' -> { // ICH - 插入空白字符
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                insertChars(count)
            }
            'S' -> { // SU - 整屏上滚
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                repeat(count) { scrollUp() }
            }
            'T' -> { // SD - 整屏下滚
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                repeat(count) { scrollDown() }
            }
            'X' -> { // ECH - 擦除字符
                val count = params.getOrElse(0) { 1 }.coerceAtLeast(1)
                eraseChars(count)
            }
            'm' -> { // SGR - 设置图形属性
                handleSGR(params)
            }
            'r' -> { // DECSTBM - 设置滚动区域
                val top = (params.getOrElse(0) { 1 } - 1).coerceIn(0, rows - 1)
                val bottom = (params.getOrElse(1) { rows } - 1).coerceIn(0, rows - 1)
                if (top < bottom) {
                    scrollTop = top
                    scrollBottom = bottom
                }
                cursorRow = 0
                cursorCol = 0
            }
            'h' -> { // SM / DECSET - 设置模式
                if (isPrivate) handleDECSET(params)
            }
            'l' -> { // RM / DECRST - 重置模式
                if (isPrivate) handleDECRST(params)
            }
            'n' -> { // DSR - 设备状态报告
                if (params.getOrElse(0) { 0 } == 6) {
                    // 返回光标位置: ESC [ row ; col R
                    onDsr?.invoke("\u001B[${cursorRow + 1};${cursorCol + 1}R")
                }
            }
            's' -> { // SCOSC - 保存光标位置
                scoCursorRow = cursorRow
                scoCursorCol = cursorCol
            }
            'u' -> { // SCORC - 恢复光标位置
                cursorRow = scoCursorRow.coerceIn(0, rows - 1)
                cursorCol = scoCursorCol.coerceIn(0, columns - 1)
            }
        }
    }

    private fun handleDECSET(params: List<Int>) {
        for (p in params) {
            when (p) {
                1 -> applicationCursorKeys = true  // DECCKM
                25 -> cursorVisible = true
                1000 -> { mouseMode = MouseMode.NORMAL; sgrMouseMode = false }
                1002 -> { mouseMode = MouseMode.BUTTON; sgrMouseMode = false }
                1006 -> sgrMouseMode = true
                1049 -> { // 交替屏幕缓冲区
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
                25 -> cursorVisible = false
                1000 -> { mouseMode = MouseMode.NONE; sgrMouseMode = false }
                1002 -> { mouseMode = MouseMode.NONE; sgrMouseMode = false }
                1006 -> sgrMouseMode = false
                1049 -> { // 恢复主缓冲区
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
                38 -> { // 扩展前景色
                    if (i + 1 < params.size) {
                        when (params[i + 1]) {
                            5 -> { // 256色
                                if (i + 2 < params.size) {
                                    currentAttrs = currentAttrs.copy(fg = TermColor.Indexed(params[i + 2]))
                                    i += 2
                                }
                            }
                            2 -> { // 24-bit RGB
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
                48 -> { // 扩展背景色
                    if (i + 1 < params.size) {
                        when (params[i + 1]) {
                            5 -> { // 256色
                                if (i + 2 < params.size) {
                                    currentAttrs = currentAttrs.copy(bg = TermColor.Indexed(params[i + 2]))
                                    i += 2
                                }
                            }
                            2 -> { // 24-bit RGB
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
                39 -> currentAttrs = currentAttrs.copy(fg = TermColor.Default) // 默认前景
                49 -> currentAttrs = currentAttrs.copy(bg = TermColor.Default) // 默认背景
                in 90..97 -> currentAttrs = currentAttrs.copy(fg = TermColor.Indexed(params[i] - 90 + 8)) // 亮色前景
                in 100..107 -> currentAttrs = currentAttrs.copy(bg = TermColor.Indexed(params[i] - 100 + 8)) // 亮色背景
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
        for (i in scrollTop until scrollBottom) {
            screenBuffer[i] = screenBuffer[i + 1].copyOf()
            colorBuffer[i] = colorBuffer[i + 1].copyOf()
        }
        screenBuffer[scrollBottom] = CharArray(columns) { ' ' }
        colorBuffer[scrollBottom] = Array(columns) { CellAttributes.DEFAULT }
    }

    private fun scrollDown() {
        for (i in scrollBottom downTo scrollTop + 1) {
            screenBuffer[i] = screenBuffer[i - 1].copyOf()
            colorBuffer[i] = colorBuffer[i - 1].copyOf()
        }
        screenBuffer[scrollTop] = CharArray(columns) { ' ' }
        colorBuffer[scrollTop] = Array(columns) { CellAttributes.DEFAULT }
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

    /**
     * 检查是否使用应用光标键模式
     */
    fun isApplicationCursorKeys(): Boolean = applicationCursorKeys

    /**
     * 检查是否使用 SGR 鼠标格式
     */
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

/**
 * 屏幕状态
 */
data class ScreenState(
    val lines: List<String>,
    val cells: List<List<TerminalCell>> = emptyList(),
    val cursorRow: Int,
    val cursorCol: Int,
    val cursorVisible: Boolean = true
)

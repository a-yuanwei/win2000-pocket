package com.yg.win2k

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import kotlin.math.min

/**
 * 应用内悬浮键盘（Canvas 自绘，玻璃拟态，不依赖系统 IME）。
 *  - 顶栏：拖动指示 + 隐藏按钮；右下角把手可改宽度
 *  - 标准 QWERTY 全键位 + 数字行 + 方向键，Ctrl/Alt/Shift 粘滞修饰
 *  - 显示状态独立：悬浮窗收起/展开不影响本键盘
 *  - 不改变 VNC 画面布局（overlay 悬浮）
 */
class FloatingKeyboard(context: Context) : View(context) {

    interface Callback {
        fun onKey(keysym: Int)          // 0x80000000 高位表示带修饰编码
        fun onHideRequested()
    }

    var callback: Callback? = null
    var onVisibilityChanged: ((Boolean) -> Unit)? = null

    private data class Key(
        val label: String,
        val keysym: Int = 0,
        val weight: Float = 1f,
        val mod: Int = 0,       // 0 普通,1 Ctrl,2 Alt,3 Shift,4 符号页
        val action: Int = 0,    // 1 隐藏
        val func: Boolean = false  // 功能键，单独配色
    )

    private val letterRows = listOf(
        listOf(Key("Esc", 0xFF1B, 1.25f, func = true), Key("`", '`'.code), Key("1", '1'.code),
            Key("2", '2'.code), Key("3", '3'.code), Key("4", '4'.code), Key("5", '5'.code),
            Key("6", '6'.code), Key("7", '7'.code), Key("8", '8'.code), Key("9", '9'.code),
            Key("0", '0'.code), Key("-", '-'.code), Key("=", '='.code), Key("⌫", 0xFF08, 1.4f, func = true)),
        listOf(Key("Tab", 0xFF09, 1.45f, func = true), Key("Q", 'q'.code), Key("W", 'w'.code),
            Key("E", 'e'.code), Key("R", 'r'.code), Key("T", 't'.code), Key("Y", 'y'.code),
            Key("U", 'u'.code), Key("I", 'i'.code), Key("O", 'o'.code), Key("P", 'p'.code),
            Key("[", '['.code), Key("]", ']'.code), Key("\\", '\\'.code, 1.3f, func = true)),
        listOf(Key("Ctrl", 0, 1.4f, mod = 1, func = true), Key("A", 'a'.code), Key("S", 's'.code),
            Key("D", 'd'.code), Key("F", 'f'.code), Key("G", 'g'.code), Key("H", 'h'.code),
            Key("J", 'j'.code), Key("K", 'k'.code), Key("L", 'l'.code), Key(";", ';'.code),
            Key("'", '\''.code), Key("Enter", 0xFF0D, 1.7f, func = true)),
        listOf(Key("Shift", 0, 1.6f, mod = 3, func = true), Key("Z", 'z'.code), Key("X", 'x'.code),
            Key("C", 'c'.code), Key("V", 'v'.code), Key("B", 'b'.code), Key("N", 'n'.code),
            Key("M", 'm'.code), Key(",", ','.code), Key(".", '.'.code), Key("/", '/'.code),
            Key("Shift", 0, 1.6f, mod = 3, func = true)),
        listOf(Key("Alt", 0, 1.3f, mod = 2, func = true), Key("符号", 0, 1.3f, mod = 4, func = true),
            Key("空格", 0x20, 4.2f), Key("←", 0xFF51, func = true), Key("↑", 0xFF52, func = true),
            Key("↓", 0xFF54, func = true), Key("→", 0xFF53, func = true),
            Key("隐藏", 0, 1.3f, action = 1, func = true))
    )

    private val symbolRows = listOf(
        listOf("Esc", "!", "@", "#", "$", "%", "^", "&", "*", "(", ")", "_", "+", "⌫"),
        listOf("Tab", "[", "]", "{", "}", "\\", "|", ";", ":", "'", "\"", "<", ">", "Del"),
        listOf("符号", "~", "`", "=", "-", ",", ".", "/", "?", " ", "隐藏")
    )
    private val symbolKeysyms1 = listOf(0xFF1B, '!'.code, '@'.code, '#'.code, '$'.code, '%'.code,
        '^'.code, '&'.code, '*'.code, '('.code, ')'.code, '_'.code, '+'.code, 0xFF08)
    private val symbolKeysyms2 = listOf(0xFF09, '['.code, ']'.code, '{'.code, '}'.code, '\\'.code,
        '|'.code, ';'.code, ':'.code, '\''.code, '"'.code, '<'.code, '>'.code, 0xFFFF)
    private val symbolKeysyms3 = listOf(0, '~'.code, '`'.code, '='.code, '-'.code, ','.code,
        '.'.code, '/'.code, '?'.code, 0x20, 0, 0)

    private var symbolPage = false
    private var shiftOn = false
    private var ctrlOn = false
    private var altOn = false

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    // ---- 视觉：玻璃拟态配色 ----
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(1.2f)
        color = Color.argb(90, 255, 255, 255)
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(16, 255, 255, 255) }
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val keyFuncPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val keyActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(64, 132, 246) }
    private val keyPressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 255, 255, 255) }
    // v1.28 / N10：键帽高光 Paint + RectF 成员化，onDraw 循环里复用，消除每键每帧 ~2 次临时分配
    private val hiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(18, 255, 255, 255) }
    private val hiRect = RectF()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 226, 232, 244); textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    }
    private val rect = RectF()
    private var pressedRow = -1
    private var pressedIndex = -1

    // ---- 几何 ----
    private val pad = dp(8f)
    private val rowGap = dp(6f)
    private val keyGap = dp(5f)
    private val barH = dp(24f)
    private var keyHs = floatArrayOf()
    private var rects = ArrayList<ArrayList<RectF>>()
    private val barRect = RectF()
    private val hideRect = RectF()
    private val resizeRect = RectF()

    private var downRawX = 0f; private var downRawY = 0f
    private var dragging = false; private var resizing = false; private var downOnHide = false
    private var startLeft = 0; private var startTop = 0; private var startWidth = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val rows = rowCount()
        keyHs = FloatArray(rows) { dp(44f) }
        val h = (pad * 2 + barH + rowGap + rows * dp(44f) + (rows - 1) * rowGap).toInt()
        setMeasuredDimension(w.coerceAtLeast(dp(320f).toInt()), h)
    }

    private fun rowCount() = if (symbolPage) symbolRows.size else letterRows.size

    private fun rowWeights(r: Int): List<Float> = if (symbolPage) {
        symbolRows[r].mapIndexed { i, s -> when {
            i == 0 && r == 0 -> 1.3f
            i == 0 && r == 2 -> 1.3f
            s == "隐藏" -> 1.3f
            else -> 1f
        } }
    } else letterRows[r].map { it.weight }

    private fun layoutKeys() {
        val w = width.toFloat()
        if (w <= 0f) return
        val rows = rowCount()
        rects = ArrayList(rows)
        val contentW = w - pad * 2
        var y = pad + barH + rowGap
        for (r in 0 until rows) {
            val ws = rowWeights(r)
            val total = ws.sum()
            val usable = contentW - keyGap * (ws.size - 1)
            var x = pad
            val list = ArrayList<RectF>(ws.size)
            for (i in ws.indices) {
                val kw = usable * ws[i] / total
                list.add(RectF(x, y, x + kw, y + keyHs[r]))
                x += kw + keyGap
            }
            rects.add(list)
            y += keyHs[r] + rowGap
        }
        barRect.set(pad, pad, w - pad, pad + barH)
        hideRect.set(w - pad - dp(34f), pad + dp(2f), w - pad, pad + barH - dp(2f))
        resizeRect.set(w - dp(32f), height - dp(32f), w, height.toFloat())
    }

    private fun keyAt(x: Float, y: Float): Pair<Int, Int>? {
        for (r in rects.indices) for (i in rects[r].indices)
            if (rects[r][i].contains(x, y)) return r to i
        return null
    }

    private fun labelOf(r: Int, i: Int): String {
        if (symbolPage) return symbolRows[r][i]
        val k = letterRows[r][i]
        return if (shiftOn && k.label.length == 1 && k.label[0].isLetter() && k.mod != 3)
            k.label.uppercase() else k.label
    }

    private fun isFuncAt(r: Int, i: Int): Boolean {
        if (symbolPage) return false
        return letterRows[r][i].func
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        layoutKeys()

        // 玻璃背板 + 顶部高光
        bgPaint.shader = LinearGradient(0f, 0f, 0f, h,
            Color.argb(250, 34, 38, 50), Color.argb(246, 20, 23, 32), Shader.TileMode.CLAMP)
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, dp(18f), dp(18f), bgPaint)
        canvas.drawRoundRect(rect, dp(18f), dp(18f), edgePaint)

        // 顶栏：拖动短横 + 标题 + 隐藏按钮
        canvas.drawRoundRect(barRect, dp(10f), dp(10f), barPaint)
        val gripW = dp(30f); val gcy = barRect.centerY()
        canvas.drawRoundRect(RectF(w / 2 - gripW / 2, gcy - dp(2f), w / 2 + gripW / 2, gcy + dp(2f)),
            dp(2f), dp(2f), dimPaint)
        dimPaint.textSize = dp(11f)
        dimPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("键盘", barRect.left + dp(12f), gcy - (dimPaint.ascent() + dimPaint.descent()) / 2f, dimPaint)
        dimPaint.textAlign = Paint.Align.CENTER
        val activeTags = buildString {
            if (shiftOn) append("⇧ ")
            if (ctrlOn) append("⌃ ")
            if (altOn) append("⌥")
        }
        dimPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(activeTags, hideRect.left - dp(10f), gcy - (dimPaint.ascent() + dimPaint.descent()) / 2f, dimPaint)
        dimPaint.textAlign = Paint.Align.CENTER
        canvas.drawRoundRect(hideRect, dp(8f), dp(8f), keyFuncPaint)
        dimPaint.textSize = dp(14f)
        canvas.drawText("×", hideRect.centerX(), hideRect.centerY() - (dimPaint.ascent() + dimPaint.descent()) / 2f, dimPaint)

        // 按键
        val rows = rowCount()
        for (r in 0 until rows) for (i in rects[r].indices) {
            val rr = rects[r][i]
            val pressed = pressedRow == r && pressedIndex == i
            val modActive = !symbolPage && (i == 0 && r == 2 && ctrlOn) ||
                (!symbolPage && (i == 0 && r == 4 && altOn)) ||
                (!symbolPage && (i == 0 && r == 3 && shiftOn)) ||
                (!symbolPage && (i == rects[r].size - 1 && r == 3 && shiftOn))
            val paint = when {
                pressed -> keyPressPaint
                modActive -> keyActivePaint
                isFuncAt(r, i) -> keyFuncPaint
                else -> keyPaint
            }
            canvas.drawRoundRect(rr, dp(9f), dp(9f), paint)
            // v1.28 / N10：微妙的顶部高光——复用成员 hiRect.set(...)，不再循环内 new
            hiRect.set(rr.left + dp(2f), rr.top + dp(2f), rr.right - dp(2f), rr.top + rr.height() / 2)
            canvas.drawRoundRect(hiRect, dp(7f), dp(7f), hiPaint)
            val label = labelOf(r, i)
            textPaint.textSize = if (label.length > 1) dp(12f) else dp(16f)
            textPaint.color = Color.WHITE
            val tw = textPaint.measureText(label)
            if (tw > rr.width() - dp(6f) && tw > 0f) textPaint.textSize =
                (textPaint.textSize * (rr.width() - dp(6f)) / tw).coerceAtLeast(dp(9f))
            canvas.drawText(label, rr.centerX(), rr.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint)
        }
        // 右下角缩放把手
        dimPaint.textSize = dp(11f)
        dimPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText("◢", width - dp(8f), height - dp(6f), dimPaint)
        dimPaint.textAlign = Paint.Align.CENTER
    }

    init {
        keyFuncPaint.color = Color.argb(58, 96, 128, 196)
        keyPaint.color = Color.argb(38, 255, 255, 255)
    }

    private fun onKeyPressed(r: Int, i: Int) {
        if (symbolPage) {
            when (symbolRows[r][i]) {
                "符号" -> { symbolPage = false; requestLayout(); invalidate(); return }
                "隐藏" -> { callback?.onHideRequested(); return }
            }
            val ks = when (r) { 0 -> symbolKeysyms1[i]; 1 -> symbolKeysyms2[i]; else -> symbolKeysyms3[i] }
            sendKeysym(ks); return
        }
        val k = letterRows[r][i]
        when {
            k.action == 1 -> { callback?.onHideRequested(); return }
            k.mod == 1 -> { ctrlOn = !ctrlOn; invalidate(); return }
            k.mod == 2 -> { altOn = !altOn; invalidate(); return }
            k.mod == 3 -> { shiftOn = !shiftOn; invalidate(); return }
            k.mod == 4 -> { symbolPage = true; requestLayout(); invalidate(); return }
        }
        var ks = k.keysym
        if (ks in 'a'.code..'z'.code && shiftOn) ks -= 32
        sendKeysym(ks)
        if (shiftOn) { shiftOn = false; invalidate() }
    }

    private fun sendKeysym(ks: Int) {
        if (ks == 0) return
        val mods = ArrayList<Int>()
        if (ctrlOn) mods.add(0xFFE3)
        if (altOn) mods.add(0xFFE9)
        if (shiftOn) mods.add(0xFFE1)
        if (mods.isEmpty()) callback?.onKey(ks)
        else callback?.onKey(Int.MIN_VALUE or ks or
            (if (ctrlOn) 0x100000 else 0) or (if (altOn) 0x200000 else 0) or (if (shiftOn) 0x400000 else 0))
        ctrlOn = false; altOn = false
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX; downRawY = event.rawY
                val lp = layoutParams as? FrameLayout.LayoutParams
                startLeft = lp?.leftMargin ?: 0; startTop = lp?.topMargin ?: 0; startWidth = width
                resizing = resizeRect.contains(event.x, event.y)
                downOnHide = hideRect.contains(event.x, event.y)
                dragging = false
                if (!resizing && !downOnHide) {
                    val k = keyAt(event.x, event.y)
                    if (k != null) { pressedRow = k.first; pressedIndex = k.second; invalidate() }
                    else if (barRect.contains(event.x, event.y)) dragging = true
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    val parent = parent as? View
                    if (resizing) {
                        val nw = (startWidth + (event.rawX - downRawX).toInt()).coerceIn(
                            dp(320f).toInt(), ((parent?.width ?: 1200) - dp(8f).toInt()).coerceAtLeast(dp(320f).toInt()))
                        layoutParams.width = nw; requestLayout()
                    } else if (parent != null) {
                        val lp = layoutParams as FrameLayout.LayoutParams
                        lp.leftMargin = (startLeft + (event.rawX - downRawX).toInt()).coerceIn(0, (parent.width - width).coerceAtLeast(0))
                        lp.topMargin = (startTop + (event.rawY - downRawY).toInt()).coerceIn(0, (parent.height - height).coerceAtLeast(0))
                        requestLayout()
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasDrag = dragging
                dragging = false; resizing = false
                if (event.actionMasked == MotionEvent.ACTION_UP && !wasDrag) {
                    if (downOnHide && hideRect.contains(event.x, event.y)) {
                        callback?.onHideRequested()
                    } else if (pressedRow >= 0 && pressedIndex >= 0) {
                        val r = pressedRow; val i = pressedIndex
                        val still = keyAt(event.x, event.y)
                        pressedRow = -1; pressedIndex = -1
                        if (still != null && still.first == r && still.second == i) onKeyPressed(r, i)
                    }
                }
                downOnHide = false
                pressedRow = -1; pressedIndex = -1
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    fun hide() {
        if (visibility != GONE) { visibility = GONE; onVisibilityChanged?.invoke(false) }
    }
    fun show() {
        if (visibility != VISIBLE) { visibility = VISIBLE; onVisibilityChanged?.invoke(true) }
    }
    fun isShowing() = visibility == VISIBLE

    fun initialPlace(parentW: Int, parentH: Int): Pair<Int, Int> {
        val landscape = parentW > parentH
        val w = if (landscape) min((parentW * 0.66f).toInt(), dp(1180f).toInt())
                else (parentW * 0.95f).toInt()
        val lpW = layoutParams?.width
        val useW = if (lpW != null && lpW > 0) lpW else w
        (layoutParams as? FrameLayout.LayoutParams)?.width = useW
        val h = (pad * 2 + barH + rowGap + rowCount() * dp(44f) + (rowCount() - 1) * rowGap).toInt()
        return Pair((parentW - useW) / 2, (parentH - h - dp(16f).toInt()).coerceAtLeast(0))
    }

    private fun calculatedH(): Int {
        val rows = rowCount()
        return (pad * 2 + barH + rowGap + rows * dp(44f) + (rows - 1) * rowGap).toInt()
    }
}

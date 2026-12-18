package com.yg.win2k

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min

/**
 * RFB 显示层：SurfaceView + 独立渲染线程（"vnc-render"）。
 *
 * - 帧缓冲 Bitmap（ARGB_8888）由 RfbClient.onFrame 交来，写入 [setFramebuffer]。
 * - 按 Fit 等比缩放居中：s = min(viewW/guestW, viewH/guestH)；再乘 zoom(1..3) 与 pan。
 * - 触摸：单指 = 左键移动/按下/松开；双指 = 缩放 + 平移（不转发给 guest）；
 *   快速双击 = 右键单击。
 * - 键盘：KeyEvent → X11 keysym；软键盘/快捷键条用 [sendKey] / [sendCombined]。
 * - 坐标与像素全部为物理 px，不做 dp 换算。
 */
class VncSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : SurfaceView(context, attrs), SurfaceHolder.Callback {

    companion object {
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 3.5f

        /** 输入方式：直接触摸 / 触控板（鼠标） */
        const val INPUT_TOUCH = 0
        const val INPUT_TRACKPAD = 1

        // X11 keysym
        const val KEY_BACKSPACE = 0xFF08
        const val KEY_TAB = 0xFF09
        const val KEY_ENTER = 0xFF0D
        const val KEY_ESC = 0xFF1B
        const val KEY_DELETE = 0xFFFF
        const val KEY_HOME = 0xFF50
        const val KEY_LEFT = 0xFF51
        const val KEY_UP = 0xFF52
        const val KEY_RIGHT = 0xFF53
        const val KEY_DOWN = 0xFF54
        const val KEY_PAGE_UP = 0xFF55
        const val KEY_PAGE_DOWN = 0xFF56
        const val KEY_END = 0xFF57
        const val KEY_INSERT = 0xFF63
        const val KEY_F1 = 0xFFBE
        const val KEY_F12 = 0xFFC9
        const val KEY_SHIFT_L = 0xFFE1
        const val KEY_CONTROL_L = 0xFFE3
        const val KEY_ALT_L = 0xFFE9
        const val KEY_META_L = 0xFFEB
        const val KEY_SUPER_L = 0xFFEB

        private const val MODE_IDLE = 0
        private const val MODE_POINTER = 1       // 单指拖动/点击
        private const val MODE_GESTURE = 2       // 双指缩放/平移
        private const val MODE_SUPPRESS = 3      // 手势尾部：不转发

        private const val DOUBLE_TAP_MS = 280L
        private const val DOUBLE_TAP_SLOP = 60f
        private const val MOVE_SLOP = 6f
        /** 触控板相对移动灵敏度：越大越跟手（抵消 sc 缩放带来的“阻尼感”） */
        private const val TP_SENS = 3.2f
        private const val TP_START_SLOP_DP = 2f
    }

    /** 输入转发目标（由 MainActivity 创建 RfbClient 后调用 [attachClient]）。 */
    @Volatile private var client: RfbClient? = null

    // ------------------------------------------------------------ 帧与渲染

    private val renderLock = Object()
    private val renderThread: Thread
    @Volatile private var running = true
    @Volatile private var surfaceReady = false
    @Volatile private var dirty = true

    @Volatile private var framebuffer: Bitmap? = null

    /** 屏幕适配模式：ScreenFit.MODE_AUTO / MODE_FIT / MODE_FILL */
    @Volatile var fitMode: Int = ScreenFit.MODE_AUTO
        set(v) {
            if (field == v) return
            field = v
            post { clampPan(); requestRender() }
        }

    /** 输入方式：INPUT_TOUCH 直接触摸 / INPUT_TRACKPAD 触控板（鼠标）模式 */
    @Volatile var inputMode: Int = INPUT_TOUCH
        set(v) { if (field != v) { field = v; if (v == INPUT_TRACKPAD) ensureCursor() } }

    /**
     * 统一维护的 guest 指针坐标（直接触摸/触控板/悬浮窗按钮共用）。
     * 只记录真正发给服务端的最后位置；-1 表示尚未定位。
     */
    @Volatile private var pointerGx = -1f
    @Volatile private var pointerGy = -1f
    private var tpLastX = 0f
    private var tpLastY = 0f
    private var tpDownX = 0f
    private var tpDownY = 0f
    private var tpDownTime = 0L
    private var tpDragged = false
    private var tpConsumed = false
    private var tpScrollAcc = 0f
    private var tpLastTapTime = 0L
    private var longPressSent = false

    /** 当前缩放（0.5..3.5），由双指手势改变或 [setZoom]。 */
    @Volatile var zoom: Float = 1f
        private set

    /** 平移偏移（物理 px），相对 Fit 居中位置。 */
    @Volatile var panX: Float = 0f
        private set
    @Volatile var panY: Float = 0f
        private set

    /** 缩放/平移改变通知（主线程）。 */
    var onViewChanged: ((zoom: Float) -> Unit)? = null

    /** 缩放或平移改变后的回调，供 ui 更新提示；可选。 */
    var onTouchState: ((mode: Int, gx: Int, gy: Int) -> Unit)? = null

    private val drawMatrix = Matrix()
    private val paint = Paint().apply {
        isFilterBitmap = true
        isDither = true
        isAntiAlias = false
    }

    private var dbgW = -1; private var dbgH = -1; private var dbgGuestW = -1; private var dbgGuestH = -1
    @Volatile private var cachedW = 0
    @Volatile private var cachedH = 0

    // ------------------------------------------------------------ 触摸状态（主线程）

    private var mode = MODE_IDLE
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var lastGx = -1
    private var lastGy = -1
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var downGuestX = -1
    private var downGuestY = -1
    private var moved = false
    private var buttonDownSent = false
    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    private var gestureInitDist = 1f
    private var gestureInitZoom = 1f
    private var gestureGuestX = 0f
    private var gestureGuestY = 0f

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
        renderThread = Thread({ renderLoop() }, "vnc-render").also {
            it.isDaemon = true
            it.start()
        }
    }

    // ------------------------------------------------------------ 公开 API

    /** 绑定 RfbClient，后续触摸与键盘事件经它转发；传 null 解绑。 */
    fun attachClient(c: RfbClient?) {
        client = c
    }

    /**
     * 设置当前帧缓冲并触发重绘。必须传入与 guest 分辨率相同的
     * ARGB_8888 Bitmap（RfbClient 内复用的那一张即可）。
     */
    fun setFramebuffer(bmp: Bitmap?) {
        framebuffer = bmp
        requestRender()
    }

    /** 请求渲染线程重画一帧（任意线程可调用）。 */
    fun requestRender() {
        synchronized(renderLock) {
            dirty = true
            renderLock.notifyAll()
        }
    }

    /** 重置视图：zoom=1、pan=0（回到 Fit 居中）。 */
    fun resetView() {
        zoom = MIN_ZOOM
        panX = 0f
        panY = 0f
        clampPan()
        requestRender()
        onViewChanged?.invoke(zoom)
    }

    /** 统一发指针事件：记录最后位置（服务端光标随这个位置走，后续左右键/滚轮不再乱跳） */
    private fun sendPointerAt(mask: Int, gx: Int, gy: Int) {
        val bmp = framebuffer ?: return
        val cx = gx.coerceIn(0, (bmp.width - 1).coerceAtLeast(0))
        val cy = gy.coerceIn(0, (bmp.height - 1).coerceAtLeast(0))
        pointerGx = cx.toFloat()
        pointerGy = cy.toFloat()
        client?.sendPointer(mask, cx, cy)
    }

    /** 鼠标位置未知时才放到画面中心；已有位置（例如刚用过直接触摸）保持不变 */
    fun ensureCursor() {
        if (pointerGx >= 0f && pointerGy >= 0f) return
        val bmp = framebuffer ?: return
        pointerGx = bmp.width / 2f
        pointerGy = bmp.height / 2f
        sendPointerAt(0, pointerGx.toInt(), pointerGy.toInt())
    }

    /** 强制回到画面中心（仅显式复位用） */
    fun resetCursorToCenter() {
        val bmp = framebuffer ?: return
        pointerGx = bmp.width / 2f
        pointerGy = bmp.height / 2f
        sendPointerAt(0, pointerGx.toInt(), pointerGy.toInt())
    }

    /** 在当前指针位置点击：只发按键掩码，坐标与最后位置一致，不会把光标拉到别处 */
    fun clickAtCursor(right: Boolean = false) {
        if (pointerGx < 0f) ensureCursor()
        val gx = pointerGx.coerceAtLeast(0f).toInt()
        val gy = pointerGy.coerceAtLeast(0f).toInt()
        val mask = if (right) 4 else 1
        sendPointerAt(mask, gx, gy)
        sendPointerAt(0, gx, gy)
    }

    /** 在当前指针位置双击：连续两次按下/抬起指定键。right=true 为右键双击。 */
    fun doubleClickAtCursor(right: Boolean = false) {
        if (pointerGx < 0f) ensureCursor()
        val gx = pointerGx.coerceAtLeast(0f).toInt()
        val gy = pointerGy.coerceAtLeast(0f).toInt()
        val mask = if (right) 4 else 1
        // 第一下
        sendPointerAt(mask, gx, gy); sendPointerAt(0, gx, gy)
        // 第二下（稍短间隔，确保 Windows 识别为双击）
        sendPointerAt(mask, gx, gy); sendPointerAt(0, gx, gy)
    }

    /** 滚轮滚动（up=true 向上） */
    fun wheelStep(up: Boolean) {
        if (pointerGx < 0f) ensureCursor()
        val gx = pointerGx.coerceAtLeast(0f).toInt()
        val gy = pointerGy.coerceAtLeast(0f).toInt()
        val mask = if (up) 8 else 16
        sendPointerAt(mask, gx, gy)
        sendPointerAt(0, gx, gy)
    }

    /** 设置缩放并保持视图中心对应的 guest 点不动。 */
    fun setZoom(newZoom: Float) {
        val z = newZoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (z == zoom) return
        val old = currentTransform()
        val cx = cachedW / 2f
        val cy = cachedH / 2f
        val gx = (cx - old[0]) / old[2]
        val gy = (cy - old[1]) / old[2]
        zoom = z
        val sc = baseScale() * zoom
        val ox = (cachedW - guestWidth() * sc) / 2f + panX
        val oy = (cachedH - guestHeight() * sc) / 2f + panY
        panX += cx - (ox + gx * sc)
        panY += cy - (oy + gy * sc)
        clampPan()
        requestRender()
        onViewChanged?.invoke(zoom)
    }

    /** 发一次 keysym：按下 + 抬起（X11 keysym，例如 0xFF0D=Enter）。 */
    fun sendKey(keysym: Int) {
        val c = client ?: return
        c.sendKey(keysym, true)
        c.sendKey(keysym, false)
    }

    /** 依次按下组合键中所有 keysym，再逆序抬起（如 Ctrl+Alt+Del）。 */
    fun sendCombined(keysyms: List<Int>) {
        val c = client ?: return
        for (k in keysyms) c.sendKey(k, true)
        for (k in keysyms.asReversed()) c.sendKey(k, false)
    }

    /** 按住某键（不抬起）；配合 sendKeyUp 用。 */
    fun sendKeyDown(keysym: Int) {
        client?.sendKey(keysym, true)
    }

    /** 抬起某键。 */
    fun sendKeyUp(keysym: Int) {
        client?.sendKey(keysym, false)
    }

    /**
     * Android KeyEvent → X11 keysym；返回 0 表示不映射。
     * 修饰键（Shift/Ctrl/Alt）单独返回对应 keysym，保证组合键正确。
     */
    fun keyEventToKeysym(event: KeyEvent): Int {
        return when (event.keyCode) {
            KeyEvent.KEYCODE_DEL -> KEY_BACKSPACE
            KeyEvent.KEYCODE_FORWARD_DEL -> KEY_DELETE
            KeyEvent.KEYCODE_TAB -> KEY_TAB
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> KEY_ENTER
            KeyEvent.KEYCODE_ESCAPE -> KEY_ESC
            KeyEvent.KEYCODE_DPAD_UP -> KEY_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> KEY_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> KEY_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> KEY_RIGHT
            KeyEvent.KEYCODE_MOVE_HOME -> KEY_HOME
            KeyEvent.KEYCODE_MOVE_END -> KEY_END
            KeyEvent.KEYCODE_PAGE_UP -> KEY_PAGE_UP
            KeyEvent.KEYCODE_PAGE_DOWN -> KEY_PAGE_DOWN
            KeyEvent.KEYCODE_INSERT -> KEY_INSERT
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> KEY_SHIFT_L
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> KEY_CONTROL_L
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> KEY_ALT_L
            KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> KEY_META_L
            else -> {
                val kc = event.keyCode
                if (kc in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12) {
                    KEY_F1 + (kc - KeyEvent.KEYCODE_F1)
                } else {
                    val uc = event.unicodeChar
                    when {
                        uc in 0x20..0x7E || uc in 0xA0..0xFF -> uc          // ASCII / Latin-1
                        uc > 0xFF -> 0x01000000 or (uc and 0x1FFFFF)        // Unicode keysym
                        kc in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z ->
                            'a'.code + (kc - KeyEvent.KEYCODE_A)
                        kc in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ->
                            '0'.code + (kc - KeyEvent.KEYCODE_0)
                        else -> 0
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ Surface 回调

    override fun surfaceCreated(holder: SurfaceHolder) {
        synchronized(renderLock) {
            surfaceReady = true
            dirty = true
            renderLock.notifyAll()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        cachedW = width
        cachedH = height
        clampPan()
        synchronized(renderLock) {
            surfaceReady = true
            dirty = true
            renderLock.notifyAll()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        synchronized(renderLock) {
            surfaceReady = false
            renderLock.notifyAll()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestRender()
    }

    override fun onDetachedFromWindow() {
        // 视图销毁：线程继续存活直到 release()，这里只停画
        surfaceReady = false
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cachedW = w
        cachedH = h
        clampPan()
        requestRender()
    }

    /** 彻底停止渲染线程（Activity onDestroy 调用）。 */
    fun release() {
        handlerRemoveLongPress()
        running = false
        synchronized(renderLock) {
            renderLock.notifyAll()
        }
    }

    // ------------------------------------------------------------ 渲染线程

    private fun renderLoop() {
        while (running) {
            val bmp: Bitmap?
            synchronized(renderLock) {
                while (running && (!dirty || !surfaceReady)) {
                    try {
                        renderLock.wait()
                    } catch (_: InterruptedException) {
                        return
                    }
                }
                if (!running) return
                dirty = false
                bmp = framebuffer
            }
            drawFrame(bmp)
        }
    }

    private fun drawFrame(bmp: Bitmap?) {
        if (!surfaceReady) return
        var canvas: Canvas? = null
        try {
            // AB-03：优先硬件 Canvas，把缩放/合成交给 GPU；失败回退软件 Canvas，保留双线性滤波
            canvas = try { holder.lockHardwareCanvas() } catch (_: Throwable) { null }
            if (canvas == null) canvas = holder.lockCanvas()
            canvas ?: return
            val vw = canvas.width
            val vh = canvas.height
            canvas.drawColor(Color.BLACK)
            if (bmp == null || vw <= 0 || vh <= 0) return
            val t = computeTransform(vw, vh, bmp.width, bmp.height)
            // AB-15：只在尺寸/客机分辨率/适配档变化时打日志，捏合缩放不再逐帧写 logd
            if (vw != dbgW || vh != dbgH || bmp.width != dbgGuestW || bmp.height != dbgGuestH) {
                dbgW = vw; dbgH = vh; dbgGuestW = bmp.width; dbgGuestH = bmp.height
                android.util.Log.i("VncView", "draw vw=$vw vh=$vh guest=${bmp.width}x${bmp.height} scale=${t[2]} zoom=$zoom ox=${t[0]} oy=${t[1]}")
            }
            drawMatrix.reset()
            drawMatrix.setScale(t[2], t[2])
            drawMatrix.postTranslate(t[0], t[1])
            // dst 区域外不绘制；canvas 已被黑填充
            canvas.drawBitmap(bmp, drawMatrix, paint)
        } catch (_: Exception) {
            // surface 已销毁或尺寸变化，下一帧再画
        } finally {
            if (canvas != null) {
                try {
                    holder.unlockCanvasAndPost(canvas)
                } catch (_: Exception) {
                }
            }
        }
    }

    /** 返回 [ox, oy, totalScale]：屏幕 = guest * totalScale + (ox, oy)。 */
    private fun computeTransform(vw: Int, vh: Int, gw: Int, gh: Int): FloatArray {
        val r = ScreenFit.compute(vw, vh, gw, gh, fitMode, zoom, panX, panY)
        return floatArrayOf(r.ox, r.oy, r.scale)
    }

    /** 当前 view/guest 下的完整适配结果（供性能面板显示占用率） */
    fun currentFitResult(): ScreenFit.Result {
        val bmp = framebuffer ?: return ScreenFit.Result(1f, 0f, 0f, 0f, false)
        return ScreenFit.compute(cachedW, cachedH, bmp.width, bmp.height, fitMode, zoom, panX, panY)
    }

    private fun baseScale(): Float {
        val bmp = framebuffer ?: return 1f
        val vw = cachedW
        val vh = cachedH
        if (vw <= 0 || vh <= 0 || bmp.width <= 0 || bmp.height <= 0) return 1f
        return ScreenFit.compute(vw, vh, bmp.width, bmp.height, fitMode).scale
    }

    /** 当前渲染变换，供坐标换算。 */
    private fun currentTransform(): FloatArray {
        val bmp = framebuffer ?: return floatArrayOf(0f, 0f, 1f)
        return computeTransform(cachedW, cachedH, bmp.width, bmp.height)
    }

    private fun guestWidth(): Int = framebuffer?.width ?: 0
    private fun guestHeight(): Int = framebuffer?.height ?: 0

    /**
     * 屏幕坐标 → guest 坐标；只有落在 [0,guestW)×[0,guestH) 才返回，否则 null。
     */
    private fun toGuest(tx: Float, ty: Float): IntArray? {
        val bmp = framebuffer ?: return null
        val t = currentTransform()
        val sc = t[2]
        if (sc <= 0f) return null
        val gx = floor((tx - t[0]) / sc).toInt()
        val gy = floor((ty - t[1]) / sc).toInt()
        if (gx < 0 || gy < 0 || gx >= bmp.width || gy >= bmp.height) return null
        return intArrayOf(gx, gy)
    }

    /** pan 限制在画面边界内；放大后不允许拖出空白。 */
    private fun clampPan() {
        val bmp = framebuffer ?: return
        val vw = cachedW.toFloat()
        val vh = cachedH.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val sc = ScreenFit.compute(cachedW, cachedH, bmp.width, bmp.height, fitMode).scale * zoom
        val cw = bmp.width * sc
        val ch = bmp.height * sc
        val ox = (vw - cw) / 2f
        val oy = (vh - ch) / 2f
        panX = if (cw <= vw) 0f else (ox + panX).coerceIn(vw - cw, 0f) - ox
        panY = if (ch <= vh) 0f else (oy + panY).coerceIn(vh - ch, 0f) - oy
    }

    // ------------------------------------------------------------ 触摸

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (inputMode == INPUT_TRACKPAD) {
            trackpadTouch(event)
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> handleDown(event)
            MotionEvent.ACTION_POINTER_DOWN -> handlePointerDown(event)
            MotionEvent.ACTION_MOVE -> handleMove(event)
            MotionEvent.ACTION_POINTER_UP -> handlePointerUp(event)
            MotionEvent.ACTION_UP -> handleUp(event)
            MotionEvent.ACTION_CANCEL -> handleCancel()
        }
        return true
    }

    /**
     * 触控板模式：像手机远程桌面一样操控。
     *  - 单指滑动：相对移动鼠标（1 屏幕 px 约对应 1 画面 px）
     *  - 轻点：左键单击；快速双击：双击
     *  - 长按不动（500ms）：右键单击
     *  - 双指上下滑：滚轮
     */
    private fun trackpadTouch(event: MotionEvent) {
        ensureCursor()
        val bmp = framebuffer ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tpLastX = event.x; tpLastY = event.y
                tpDownX = event.x; tpDownY = event.y
                tpDownTime = event.eventTime
                tpDragged = false
                tpConsumed = false
                longPressSent = false
                tpScrollAcc = 0f
                // 启动长按检测（右键）
                handlerRemoveLongPress()
                handlerPostLongPress(event.eventTime)
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    handlerRemoveLongPress()
                    // 双指滚动
                    val y = (event.getY(0) + event.getY(1)) / 2f
                    if (tpScrollAcc == 0f) { tpLastY = y; tpScrollAcc = 0.001f }
                    val dy = y - tpLastY
                    tpLastY = y
                    tpScrollAcc += dy
                    val step = 36f * resources.displayMetrics.density
                    while (tpScrollAcc >= step) { wheelStep(false); tpScrollAcc -= step }
                    while (tpScrollAcc <= -step) { wheelStep(true); tpScrollAcc += step }
                    tpDragged = true
                    tpConsumed = true
                    return
                }
                if (tpConsumed) return
                val dx = event.x - tpLastX
                val dy = event.y - tpLastY
                tpLastX = event.x; tpLastY = event.y
                if (!tpDragged) {
                    val totalX = event.x - tpDownX
                    val totalY = event.y - tpDownY
                    if (hypot(totalX.toDouble(), totalY.toDouble()) > TP_START_SLOP_DP * resources.displayMetrics.density) {
                        tpDragged = true
                        handlerRemoveLongPress()
                    }
                }
                if (tpDragged && !longPressSent) {
                    // 相对移动：屏幕位移 → guest 像素，乘灵敏度抵消缩放带来的阻尼感，手感更跟手
                    val t = currentTransform()
                    val sc = t[2].coerceAtLeast(0.2f)
                    val k = TP_SENS / sc
                    pointerGx = (pointerGx + dx * k).coerceIn(0f, (bmp.width - 1).toFloat())
                    pointerGy = (pointerGy + dy * k).coerceIn(0f, (bmp.height - 1).toFloat())
                    sendPointerAt(0, pointerGx.toInt(), pointerGy.toInt())
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                handlerRemoveLongPress()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                handlerRemoveLongPress()
                tpScrollAcc = 0f
            }
            MotionEvent.ACTION_UP -> {
                handlerRemoveLongPress()
                val moved = hypot((event.x - tpDownX).toDouble(), (event.y - tpDownY).toDouble())
                val dur = event.eventTime - tpDownTime
                if (!tpDragged && !tpConsumed && !longPressSent && moved < 10f * resources.displayMetrics.density && dur < 600) {
                    val now = event.eventTime
                    if (now - tpLastTapTime <= 300) {
                        // 双击（两次左键一按一放，位置不变）
                        val gx = pointerGx.toInt(); val gy = pointerGy.toInt()
                        sendPointerAt(1, gx, gy); sendPointerAt(0, gx, gy)
                        sendPointerAt(1, gx, gy); sendPointerAt(0, gx, gy)
                        tpLastTapTime = 0
                    } else {
                        clickAtCursor(false)
                        tpLastTapTime = now
                    }
                }
                tpDragged = false
            }
            MotionEvent.ACTION_CANCEL -> {
                handlerRemoveLongPress()
                tpDragged = false
            }
        }
    }

    private var lpRunnable: Runnable? = null
    private fun handlerPostLongPress(downTime: Long) {
        val bmp = framebuffer ?: return
        val r = Runnable {
            if (!tpDragged && !tpConsumed && inputMode == INPUT_TRACKPAD) {
                longPressSent = true
                clickAtCursor(true)
            }
        }
        // v1.28 / N11：覆盖前先撤掉上一个未执行的长按 Runnable，防止快速二次长按双触发
        lpRunnable?.let { removeCallbacks(it) }
        lpRunnable = r
        postDelayed(r, 500)
    }
    private fun handlerRemoveLongPress() {
        lpRunnable?.let { removeCallbacks(it) }
        lpRunnable = null
    }

    private fun handleDown(event: MotionEvent) {
        val x = event.x
        val y = event.y
        val now = event.eventTime
        activePointerId = event.getPointerId(0)
        downX = x
        downY = y
        downTime = now
        moved = false
        buttonDownSent = false
        lastGx = -1
        lastGy = -1

        // 双击 → 左键双击（Windows 图标/文件本来就是双击打开；单点已开启“单击打开”）
        if (now - lastTapTime in 0..DOUBLE_TAP_MS &&
            hypot((x - lastTapX).toDouble(), (y - lastTapY).toDouble()) <= DOUBLE_TAP_SLOP
        ) {
            val g = toGuest(x, y)
            if (g != null) {
                sendPointerAt(1, g[0], g[1])
                sendPointerAt(0, g[0], g[1])
            }
            lastTapTime = 0L
            mode = MODE_SUPPRESS
            return
        }

        mode = MODE_POINTER
        val g = toGuest(x, y)
        if (g != null) {
            downGuestX = g[0]
            downGuestY = g[1]
            lastGx = g[0]
            lastGy = g[1]
            // 先发绝对坐标移动（mask=0），再发左键按下（mask=1）
            sendPointerAt(0, g[0], g[1])
            sendPointerAt(1, g[0], g[1])
            buttonDownSent = true
        } else {
            downGuestX = -1
            downGuestY = -1
        }
    }

    private fun handlePointerDown(event: MotionEvent) {
        // 第二指落下：结束单指左键拖动（若有），进入双指缩放/平移
        if (buttonDownSent) {
            sendPointerAt(0, lastGx, lastGy)
            buttonDownSent = false
        }
        lastTapTime = 0L
        if (event.pointerCount < 2) {
            mode = MODE_SUPPRESS
            return
        }
        mode = MODE_GESTURE
        moved = true
        // ACTION_POINTER_DOWN 时 pointerCount 必 >= 2，index 0/1 一定有效
        val x0 = event.getX(0); val y0 = event.getY(0)
        val x1 = event.getX(1); val y1 = event.getY(1)
        gestureInitDist = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble())
            .toFloat().coerceAtLeast(1f)
        gestureInitZoom = zoom
        val midX = (x0 + x1) / 2f
        val midY = (y0 + y1) / 2f
        val t = currentTransform()
        val sc = t[2].coerceAtLeast(1e-4f)
        gestureGuestX = (midX - t[0]) / sc
        gestureGuestY = (midY - t[1]) / sc
    }

    private fun handleMove(event: MotionEvent) {
        when (mode) {
            MODE_POINTER -> {
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return
                val x = event.getX(idx)
                val y = event.getY(idx)
                if (!moved &&
                    hypot((x - downX).toDouble(), (y - downY).toDouble()) > MOVE_SLOP
                ) {
                    moved = true
                }
                val g = toGuest(x, y)
                if (g != null) {
                    lastGx = g[0]
                    lastGy = g[1]
                    sendPointerAt(if (buttonDownSent) 1 else 0, g[0], g[1])
                    onTouchState?.invoke(MODE_POINTER, g[0], g[1])
                }
            }
            MODE_GESTURE -> {
                if (event.pointerCount < 2) return
                val x0 = event.getX(0); val y0 = event.getY(0)
                val x1 = event.getX(1); val y1 = event.getY(1)
                val midX = (x0 + x1) / 2f
                val midY = (y0 + y1) / 2f
                val dx = x1 - x0
                val dy = y1 - y0
                val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
                val targetZoom = (gestureInitZoom * dist / gestureInitDist)
                    .coerceIn(MIN_ZOOM, MAX_ZOOM)
                val bmp = framebuffer
                val vw = cachedW
                val vh = cachedH
                if (bmp == null || vw <= 0 || vh <= 0) return
                zoom = targetZoom
                val sc = ScreenFit.compute(vw, vh, bmp.width, bmp.height, fitMode).scale * zoom
                val baseOx = (vw - bmp.width * sc) / 2f
                val baseOy = (vh - bmp.height * sc) / 2f
                // 让双指中点始终压在同一个 guest 坐标上
                panX = midX - baseOx - gestureGuestX * sc
                panY = midY - baseOy - gestureGuestY * sc
                clampPan()
                requestRender()
                onViewChanged?.invoke(zoom)
            }
            else -> {
                // IDLE / SUPPRESS：不转发
            }
        }
    }

    private fun handlePointerUp(event: MotionEvent) {
        if (mode == MODE_GESTURE) {
            // 还有一根手指留在屏幕上：手势尾部不当作点击
            mode = MODE_SUPPRESS
        }
    }

    private fun handleUp(event: MotionEvent) {
        val prev = mode
        mode = MODE_IDLE
        if (prev == MODE_POINTER) {
            val g = toGuest(event.x, event.y)
            if (buttonDownSent) {
                val rx = g?.get(0) ?: lastGx
                val ry = g?.get(1) ?: lastGy
                if (g != null && (g[0] != lastGx || g[1] != lastGy)) {
                    // 先移到抬起点（仍是按下状态），再松开
                    sendPointerAt(1, rx, ry)
                }
                sendPointerAt(0, rx, ry)
                buttonDownSent = false
            }
            // 轻点（未拖动、时长很短）记录为双击候选
            if (!moved && event.eventTime - downTime <= DOUBLE_TAP_MS) {
                lastTapTime = event.eventTime
                lastTapX = downX
                lastTapY = downY
            } else {
                lastTapTime = 0L
            }
        }
        activePointerId = MotionEvent.INVALID_POINTER_ID
        lastGx = -1
        lastGy = -1
    }

    private fun handleCancel() {
        if (mode == MODE_POINTER && buttonDownSent) {
            sendPointerAt(0, lastGx, lastGy)
        }
        buttonDownSent = false
        mode = MODE_IDLE
        activePointerId = MotionEvent.INVALID_POINTER_ID
    }

    // ------------------------------------------------------------ 键盘

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val ks = keyEventToKeysym(event)
        if (ks == 0) return super.onKeyDown(keyCode, event)
        // 按住重复同样发按下；抬起在 onKeyUp
        client?.sendKey(ks, true)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val ks = keyEventToKeysym(event)
        if (ks == 0) return super.onKeyUp(keyCode, event)
        client?.sendKey(ks, false)
        return true
    }
}

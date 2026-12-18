package com.yg.win2k

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.view.animation.Interpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.util.Log
import kotlin.math.abs

/**
 * 悬浮工具面板（v1.16：标准 Android View 重写）。
 *
 * 彻底放弃自绘 Canvas：布局交给系统（wrap_content 天然贴合内容，切区间不留空白），
 * 点击用真正的 OnClickListener（不会被拖动误吞），动画用 ViewPropertyAnimator（iOS spring）。
 * 对外接口与旧版完全一致，MainActivity 无需改动。
 */
class FloatingDock(context: Context) : FrameLayout(context) {

    interface Callback { fun onDockAction(id: String) }

    data class State(
        val collapsed: Boolean,
        val expX: Float,
        val expY: Float,
        val colX: Float,
        val colY: Float,
        val handleRight: Boolean
    )

    companion object {
        const val ORIENT_H = 0
        const val ORIENT_V = 1
        const val A_CTRL = "ctrl"; const val A_ALT = "alt"; const val A_SHIFT = "shift"
        const val A_ESC = "esc"; const val A_TAB = "tab"; const val A_ENTER = "enter"
        const val A_BS = "bs"; const val A_DEL = "del"
        const val A_LEFT = "left"; const val A_UP = "up"; const val A_DOWN = "down"; const val A_RIGHT = "right"
        const val A_F12 = "f12"; const val A_KB = "kb"; const val A_IME = "ime"; const val A_PERF = "perf"; const val A_ROTATE = "rotate"
        const val A_AUTO = "auto"; const val A_FIT = "fit"; const val A_FILL = "fill"; const val A_RESET = "reset"
        const val A_COLLAPSE = "collapse"; const val A_TRACKPAD = "trackpad"
        const val A_CLICK_L = "click_l"; const val A_CLICK_R = "click_r"
        const val A_WHEEL_UP = "wheel_up"; const val A_WHEEL_DOWN = "wheel_down"
        const val A_BATTERY = "battery"; const val A_RESET_ON_CLOSE = "reset_on_close"
        const val A_RESTORE_ON_BOOT = "restore_on_boot"; const val A_CLOSE_VM = "close_vm"
        const val A_PROFILE = "profile"  // v1.28 / D2：双方案启动切换入口
        // v1.28 / C4：分段手势复用单一主线程 Handler，避免每次 rebuild 都 new（N15 顺带）
        private val segHandler = android.os.Handler(android.os.Looper.getMainLooper())
    }

    private data class Item(val id: String, val label: String, val span: Int = 1)
    private data class Group(val title: String, val icon: String, val items: List<Item>)

    private val groups = listOf(
        Group("常用", "⌘", listOf(
            Item(A_KB, "键盘"), Item(A_IME, "输入法"), Item(A_ENTER, "回车"), Item(A_ESC, "Esc"),
            Item(A_UP, "↑"), Item(A_LEFT, "←"), Item(A_DOWN, "↓"), Item(A_RIGHT, "→"),
            Item(A_BS, "退格"), Item(A_DEL, "Del"), Item(A_CTRL, "Ctrl"), Item(A_ALT, "Alt"),
            Item(A_SHIFT, "Shift"), Item(A_TAB, "Tab"), Item(A_CLICK_L, "左键"),
            Item(A_CLICK_R, "右键"), Item(A_WHEEL_UP, "轮↑"), Item(A_WHEEL_DOWN, "轮↓"))),
        Group("控制", "◎", listOf(
            Item(A_AUTO, "全自动", 2), Item(A_FIT, "等比"), Item(A_FILL, "铺满"), Item(A_RESET, "复位"),
            Item(A_ROTATE, "横竖"), Item(A_TRACKPAD, "触控"), Item(A_PERF, "性能"), Item(A_F12, "任务管理"))),
        Group("系统", "⚙", listOf(
            Item(A_BATTERY, "电池"), Item(A_RESET_ON_CLOSE, "关机重置"),
            Item(A_RESTORE_ON_BOOT, "开机恢复"), Item(A_CLOSE_VM, "关机"),
            Item(A_PROFILE, "性能/兼容")))  // v1.28 / D2：双方案启动切换入口
    )

    var callback: Callback? = null
    var onStateChanged: (() -> Unit)? = null

    var orientation: Int = ORIENT_H
        set(v) { if (field != v) { field = v; rebuildGrid() } }

    var collapsed: Boolean
        get() = collapsedState
        set(v) { if (collapsedState != v) if (v) collapse() else expand() }

    var sticky: Set<String> = emptySet()
        set(v) { field = v; refreshActiveStyles() }
    var orientLabel: String = "横竖:自动"
        set(v) { if (field != v) { field = v; refreshActiveStyles() } }
    var trackpadOn: Boolean = false
        set(v) { if (field != v) { field = v; refreshActiveStyles() } }
    var fitModeLabel: String = "全自动"
        set(v) { if (field != v) { field = v; refreshActiveStyles() } }
    var resetOnClose: Boolean = false
        set(v) { if (field != v) { field = v; refreshActiveStyles() } }
    var restoreOnBoot: Boolean = false
        set(v) { if (field != v) { field = v; refreshActiveStyles() } }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = (v * density).toInt()
    private fun dockWidth() = if (orientation == ORIENT_V) dp(300f) else dp(360f)

    private var collapsedState = false
    private var expLeft = -1f; private var expTop = -1f
    private var colLeft = -1f; private var colTop = -1f
    private var handleRight = false
    private var activeGroup = 0

    // 视图
    private val handle = TextView(context)
    private val card = LinearLayout(context)
    private val segRow = LinearLayout(context)
    private val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val dots = LinearLayout(context)
    private val dragBar = FrameLayout(context)
    private val segViews = ArrayList<TextView>()
    private val dotViews = ArrayList<View>()

    private var placed = false
    private var lastParentW = 0; private var lastParentH = 0

    init {
        buildHandle()
        buildCard()
        addView(handle, LayoutParams(dp(52f), dp(52f)))
        addView(card, LayoutParams(dockWidth(), LayoutParams.WRAP_CONTENT))
        applyCollapsedUi()
        // 自由拖动：整张卡片 + 拖动条 + 把手都可拖；子按钮各有 touch 监听优先消费，不冲突
        attachDrag(card)
        attachDrag(dragBar)
        attachDrag(handle)
    }

    // ---------------- 构建 UI ----------------
    // iOS 系统蓝 / 玻璃面板配色
    private val iosBlue = Color.rgb(0, 122, 255)

    // ---- ColorOS 动效规范（统一曲线 / 时长）----
    // 标准缓动：快出慢入，ColorOS 全局过渡手感
    private val coStandard: Interpolator = PathInterpolator(0.2f, 0f, 0.2f, 1f)
    // 弹性回弹：长按抬起、展开出现（轻微 overshoot）
    private val coSpring: Interpolator = PathInterpolator(0.18f, 0.89f, 0.32f, 1.18f)
    // 退出：加速离场
    private val coExit: Interpolator = PathInterpolator(0.4f, 0f, 1f, 1f)
    private val DUR_FAST = 140L      // 按压 / 轻反馈
    private val DUR_STD = 260L      // 分类切换 / 展开
    private val DUR_SPRING = 340L   // 弹性抬起 / 收起

    private val glassFill = Color.argb(250, 22, 25, 34)
    private val glassEdge = Color.argb(72, 255, 255, 255)
    /** 柔白：比纯白柔和，深底上清晰但不刺眼 */
    private val textSoft = Color.rgb(244, 247, 252)
    private val textDim = Color.argb(210, 214, 222, 236)

    private fun roundBg(fill: Int, stroke: Int = Color.TRANSPARENT, sw: Int = 1, radius: Float = 16f) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radius).toFloat()
            setColor(fill)
            if (stroke != Color.TRANSPARENT) setStroke(dp(sw.toFloat()), stroke)
        }

    /** 带按下态的键帽背景 */
    private fun keyBgPressed(active: Boolean): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), keyBg(active, pressed = true))
        addState(intArrayOf(), keyBg(active))
    }

    /** 立体键帽：普通=浅灰玻璃渐变，选中=蓝色渐变，带细边高光 */
    private fun keyBg(active: Boolean, pressed: Boolean = false): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            if (active) intArrayOf(Color.rgb(64, 156, 255), Color.rgb(0, 104, 230))
            else if (pressed) intArrayOf(Color.argb(90, 255, 255, 255), Color.argb(60, 255, 255, 255))
            else intArrayOf(Color.argb(150, 78, 86, 108), Color.argb(150, 58, 64, 84))
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14f).toFloat()
            setStroke(dp(1f), Color.argb(if (active) 0 else 26, 255, 255, 255))
        }

    private fun buildHandle() {
        handle.text = "≡"
        handle.gravity = Gravity.CENTER
        handle.textSize = 18f
        handle.typeface = Typeface.DEFAULT_BOLD
        handle.setTextColor(Color.WHITE)
        handle.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(250, 42, 46, 60))
            setStroke(dp(1.2f), Color.argb(110, 255, 255, 255))
        }
        handle.elevation = dp(6f).toFloat()
        // 点击由 attachDrag 的 UP 分支处理（拖动/点击统一，避免双触发）
    }

    private fun buildCard() {
        card.orientation = LinearLayout.VERTICAL
        card.background = roundBg(glassFill, glassEdge, 1, 24f)
        card.elevation = dp(10f).toFloat()
        card.setPadding(dp(10f), dp(6f), dp(10f), dp(8f))

        // 顶部拖动条：整行可拖（含抓手提示），命中区足够大
        dragBar.isClickable = true
        val grip = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3f).toFloat()
                setColor(Color.argb(90, 255, 255, 255))
            }
        }
        dragBar.addView(grip, FrameLayout.LayoutParams(dp(44f), dp(5f), Gravity.CENTER))
        card.addView(dragBar, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(22f)).apply {
            bottomMargin = dp(2f)
        })

        // 分段行
        segRow.orientation = LinearLayout.HORIZONTAL
        segRow.gravity = Gravity.CENTER_VERTICAL
        segViews.clear()
        for (g in groups) {
            val idx = groups.indexOf(g)
            val tv = TextView(context).apply {
                text = "${g.icon} ${g.title}"
                gravity = Gravity.CENTER
                textSize = 13f
                setTextColor(textDim)
                setPadding(dp(6f), dp(7f), dp(6f), dp(7f))
                layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                attachSegGesture(this, idx)
            }
            segViews.add(tv); segRow.addView(tv)
        }
        val collapse = TextView(context).apply {
            text = "－"; gravity = Gravity.CENTER; textSize = 16f
            setTextColor(Color.argb(210, 226, 232, 244))
            background = roundBg(Color.argb(28, 255, 255, 255), radius = 16f)
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f))
            setOnClickListener { Log.i("FloatingDock","collapse click"); collapse() }
        }
        segRow.addView(collapse, LinearLayout.LayoutParams(dp(34f), dp(34f)).apply { leftMargin = dp(6f) })
        card.addView(segRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 按钮网格
        card.addView(grid, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        // 指示器
        dots.orientation = LinearLayout.HORIZONTAL
        dots.gravity = Gravity.CENTER
        dotViews.clear()
        for (i in groups.indices) {
            val d = View(context).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
                layoutParams = LinearLayout.LayoutParams(dp(6f), dp(6f)).apply { leftMargin = dp(4f); rightMargin = dp(4f) }
            }
            dotViews.add(d); dots.addView(d)
        }
        card.addView(dots, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(6f)
        })

        rebuildGrid()
        refreshSegAndDots()
    }

    private fun rebuildGrid() {
        grid.removeAllViews()
        (card.layoutParams as? LayoutParams)?.let { it.width = dockWidth(); card.layoutParams = it }
        val cols = if (orientation == ORIENT_V) 3 else 4
        val items = groups[activeGroup].items
        val rowW = dockWidth() - dp(20f)   // card padding 左右各 10
        val gap = dp(6f)
        val unit = (rowW - gap * (cols - 1)) / cols.toFloat()  // 单格宽（浮点，避免累加误差）
        var col = 0
        var row: LinearLayout? = null
        for (item in items) {
            if (col == 0) {
                row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            }
            val span = item.span.coerceIn(1, cols - col)  // 不超出当前行剩余列，杜绝残缺
            val w = (unit * span + gap * (span - 1)).toInt()
            val tv = TextView(context).apply {
                text = displayLabel(item)
                gravity = Gravity.CENTER
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setSingleLine(true)
                setTextColor(if (isActive(item)) Color.WHITE else textSoft)
                background = keyBgPressed(isActive(item))
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(w, dp(46f))
                // ColorOS 按压反馈：按下缩小 + 变淡，抬起弹回
                setOnTouchListener { v, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            v.animate().scaleX(0.93f).scaleY(0.93f).alpha(0.82f)
                                .setDuration(DUR_FAST).setInterpolator(coStandard).start()
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            v.animate().scaleX(1f).scaleY(1f).alpha(1f)
                                .setDuration(DUR_SPRING).setInterpolator(coSpring).start()
                            if (e.x in 0f..v.width.toFloat() && e.y in 0f..v.height.toFloat()) {
                                Log.i("FloatingDock", "item ACTION ${item.id}")
                                callback?.onDockAction(item.id)
                                v.performClick()
                            }
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            v.animate().scaleX(1f).scaleY(1f).alpha(1f)
                                .setDuration(DUR_FAST).setInterpolator(coStandard).start()
                            true
                        }
                        else -> true
                    }
                }
            }
            row!!.addView(tv)
            col += span
            if (col >= cols) { grid.addView(row); col = 0; row = null }
        }
        if (row != null && row!!.childCount > 0) grid.addView(row)
        refreshActiveStyles()
        requestLayout()
    }


    private fun displayLabel(it: Item): String = when (it.id) {
        A_TRACKPAD -> if (trackpadOn) "触控板" else "直接触摸"
        A_ROTATE -> if (orientLabel.contains("横屏")) "锁横" else if (orientLabel.contains("竖屏")) "锁竖" else "横竖"
        else -> it.label
    }

    private fun isActive(it: Item): Boolean = when (it.id) {
        A_AUTO -> fitModeLabel == "全自动"
        A_FIT -> fitModeLabel == "等比"
        A_FILL -> fitModeLabel == "铺满"
        A_TRACKPAD -> trackpadOn
        A_RESET_ON_CLOSE -> resetOnClose
        A_RESTORE_ON_BOOT -> restoreOnBoot
        else -> it.id in sticky
    }

    private fun refreshActiveStyles() {
        var idx = 0
        for (r in 0 until grid.childCount) {
            val row = grid.getChildAt(r) as? LinearLayout ?: continue
            for (c in 0 until row.childCount) {
                val tv = row.getChildAt(c) as? TextView ?: continue
                val item = groups[activeGroup].items.getOrNull(idx) ?: break
                val active = isActive(item)
                tv.background = keyBgPressed(active)
                tv.setTextColor(if (active) Color.WHITE else textSoft)
                tv.text = displayLabel(item)
                idx++
            }
        }
    }

    private fun refreshSegAndDots() {
        for (i in segViews.indices) {
            val on = i == activeGroup
            segViews[i].setTextColor(if (on) Color.WHITE else textDim)
            segViews[i].typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            segViews[i].background = if (on) roundBg(Color.argb(150, 82, 88, 108), radius = 16f) else null
        }
        for (i in dotViews.indices) {
            val d = dotViews[i]
            val s = if (i == activeGroup) dp(7f) else dp(5f)
            d.layoutParams.width = s; d.layoutParams.height = s
            d.alpha = if (i == activeGroup) 1f else 0.45f
            d.requestLayout()
        }
    }

    /**
     * 顶部分类手势：
     *  - 轻点：切到该分类（该分类独占整个菜单，grid 只显示该组按钮）
     *  - 长按（≥320ms）：分类名向上抬起 + 放大高亮，露出左右滑动趋势提示；
     *    抬起后左右滑可切换分类，松手落下并选中目标分类。
     */
    private fun attachSegGesture(tv: TextView, index: Int) {
        var downX = 0f; var downY = 0f
        var longPressed = false; var swiping = false
        var swipeStartGroup = 0
        val lift = dp(14f).toFloat()
        // v1.28 / C4：复用 companion 主线程 Handler，不再每次 rebuild new
        val handler = segHandler
        val longPress = Runnable {
            longPressed = true
            swipeStartGroup = activeGroup
            // 上浮 + 放大 + 高亮：表现"可抬起并左右滑"
            tv.animate().translationY(-lift).scaleX(1.16f).scaleY(1.16f).setDuration(DUR_SPRING)
                .setInterpolator(coSpring).start()
            tv.setTextColor(Color.WHITE)
            tv.background = roundBg(iosBlue, radius = 16f)
            // 左右滑提示：两侧分类箭头淡入
            showSwipeHints(true)
        }
        tv.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    longPressed = false; swiping = false
                    handler.postDelayed(longPress, 320)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (longPressed) {
                        val dx = e.rawX - downX
                        if (abs(dx) > dp(30f)) {
                            swiping = true
                            // 按滑动方向预览目标分类（每 90dp 一格）
                            val steps = (dx / dp(90f)).toInt()
                            val target = (swipeStartGroup + steps).coerceIn(0, groups.size - 1)
                            if (target != activeGroup) switchGroupKeepLift(target)
                        }
                    } else if (abs(e.rawY - downY) > dp(10f) || abs(e.rawX - downX) > dp(10f)) {
                        handler.removeCallbacks(longPress) // 移动取消长按
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPress)
                    // 落下复位
                    tv.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(DUR_STD)
                        .setInterpolator(coStandard).start()
                    showSwipeHints(false)
                    refreshSegAndDots()
                    if (!longPressed && !swiping) {
                        switchGroup(index)   // 轻点切分类
                    }
                    longPressed = false; swiping = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPress)
                    tv.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(DUR_FAST)
                        .setInterpolator(coExit).start()
                    showSwipeHints(false); refreshSegAndDots()
                    longPressed = false; swiping = false
                    true
                }
                else -> true
            }
        }
    }

    /** 长按抬起时显示左右滑动提示：把相邻分类文字染成半透明蓝，示意可滑 */
    private fun showSwipeHints(on: Boolean) {
        for (i in segViews.indices) {
            if (i == activeGroup) continue
            if (on) {
                segViews[i].setTextColor(Color.argb(150, 120, 190, 255))
            }
        }
        if (!on) refreshSegAndDots()
    }

    /** 横滑切组但保持当前分类名的抬起态（不调用会复位的 refresh） */
    private fun switchGroupKeepLift(target: Int) {
        if (target !in groups.indices || target == activeGroup) return
        activeGroup = target
        rebuildGrid()
        grid.alpha = 0f
        grid.animate().alpha(1f).setDuration(DUR_STD).setInterpolator(coStandard).start()
        // 只更新 dot，不动 segView 的抬起动画
        for (i in dotViews.indices) {
            val d = dotViews[i]
            val s = if (i == activeGroup) dp(7f) else dp(5f)
            d.layoutParams.width = s; d.layoutParams.height = s
            d.alpha = if (i == activeGroup) 1f else 0.45f
            d.requestLayout()
        }
        onStateChanged?.invoke()
    }

    private fun switchGroup(target: Int) {
        if (target !in groups.indices || target == activeGroup) return
        activeGroup = target
        rebuildGrid()
        refreshSegAndDots()
        // ColorOS 内容切换：新分组淡入 + 轻微上移（只动 alpha，保证子按钮触摸坐标正常）
        grid.alpha = 0f
        grid.animate().alpha(1f).setDuration(DUR_STD).setInterpolator(coStandard).start()
        onStateChanged?.invoke()
    }

    // ---------------- 展开 / 收起（spring） ----------------
    private fun applyCollapsedUi() {
        handle.visibility = if (collapsedState) View.VISIBLE else View.GONE
        card.visibility = if (collapsedState) View.GONE else View.VISIBLE
    }

    private fun collapse() {
        if (collapsedState) return
        val p = parent as? View
        if (p != null && card.width > 0) {
            val cx = left + width / 2f
            handleRight = cx > p.width / 2f
            // 强制边缘吸附：收起时把手贴最近侧边，垂直保持当前高度
            colLeft = if (handleRight) (p.width - dp(52f) - dp(12f)).toFloat() else dp(12f).toFloat()
            colTop = (top + height / 2f - dp(26f)).coerceIn(dp(12f).toFloat(), (p.height - dp(52f) - dp(12f)).coerceAtLeast(0).toFloat())
        }
        // ColorOS 收起：卡片快速缩小淡出 → 完成后显示把手
        card.animate().cancel()
        card.pivotX = card.width / 2f; card.pivotY = card.height / 2f
        card.animate().scaleX(0.82f).scaleY(0.82f).alpha(0f)
            .setDuration(DUR_FAST).setInterpolator(coExit)
            .withEndAction {
                collapsedState = true
                applyCollapsedUi()
                resetCardTransform()
                relocate()
                // 把手弹性出现
                handle.scaleX = 0.6f; handle.scaleY = 0.6f; handle.alpha = 0f
                handle.animate().scaleX(1f).scaleY(1f).alpha(1f)
                    .setDuration(DUR_SPRING).setInterpolator(coSpring).start()
            }.start()
        onStateChanged?.invoke()
    }

    private fun expand() {
        if (!collapsedState) return
        collapsedState = false
        card.visibility = View.VISIBLE   // 卡片先可见（初始透明），把手淡出后再弹性出现
        // ColorOS 展开：把手快速淡出 → 卡片弹性放大出现
        handle.animate().cancel()
        handle.animate().scaleX(0.7f).scaleY(0.7f).alpha(0f)
            .setDuration(DUR_FAST).setInterpolator(coExit).withEndAction {
                handle.visibility = View.GONE
                card.post {
                    val p = parent as? View
                    if (p != null && p.width > 0) {
                        // 从把手同侧展开：右侧把手→面板贴右，左侧→贴左；垂直对齐把手
                        val x = if (expLeft >= 0f) expLeft else
                            (if (handleRight) p.width - dockWidth() - dp(12f) else dp(12f)).toFloat()
                        val y = if (expTop >= 0f) expTop else
                            (colTop - dp(8f)).coerceAtMost((p.height - selfH() - dp(8f)).coerceAtLeast(0).toFloat()).coerceAtLeast(0f)
                        val (cx, cy) = clampTo(x, y, p)
                        place(cx, cy)
                        expLeft = cx; expTop = cy
                    }
                    resetCardTransform()
                    card.pivotX = card.width / 2f; card.pivotY = card.height / 2f
                    card.scaleX = 0.86f; card.scaleY = 0.86f; card.alpha = 0f
                    card.animate().scaleX(1f).scaleY(1f).alpha(1f)
                        .setDuration(DUR_SPRING).setInterpolator(coSpring).start()
                }
            }.start()
        onStateChanged?.invoke()
    }

    private fun resetCardTransform() {
        card.animate().cancel()
        card.alpha = 1f; card.scaleX = 1f; card.scaleY = 1f
        card.translationX = 0f; card.translationY = 0f
    }

    // ---------------- 拖动 ----------------
    private fun attachDrag(v: View) {
        var downX = 0f; var downY = 0f; var sL = 0f; var sT = 0f; var dragging = false
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; sL = left.toFloat(); sT = top.toFloat(); dragging = false
                    // 关键：必须返回 true 才能持续收到 MOVE；handle 的点击在 UP 里手动触发
                    view.isPressed = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!dragging && abs(dx) + abs(dy) > dp(6f)) dragging = true
                    if (dragging) {
                        val p = parent as? View ?: return@setOnTouchListener true
                        place((sL + dx).coerceIn(0f, (p.width - width).coerceAtLeast(0).toFloat()),
                              (sT + dy).coerceIn(0f, (p.height - height).coerceAtLeast(0).toFloat()))
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.isPressed = false
                    if (dragging) {
                        // 尊重用户选择：记住展开位置，收起时仍强制贴边
                        if (!collapsedState) { expLeft = left.toFloat(); expTop = top.toFloat() }
                        onStateChanged?.invoke()
                        dragging = false
                    } else {
                        dragging = false
                        if (v === handle) performExpandClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> { view.isPressed = false; dragging = false; true }
                else -> true
            }
        }
    }

    private fun performExpandClick() { expand() }

    private fun place(x: Float, y: Float) {
        val lp = layoutParams as? LayoutParams ?: return
        lp.leftMargin = x.toInt(); lp.topMargin = y.toInt()
        layoutParams = lp
    }

    /** 当前状态的自身宽高：不用 this.width（折叠/展开切换时会滞后一帧），用明确常量 */
    private fun selfW(): Int = if (collapsedState) dp(52f) else dockWidth()
    private fun selfH(): Int = if (collapsedState) dp(52f) else (card.height.takeIf { it > 0 } ?: dp(300f))

    private fun clampTo(x: Float, y: Float, p: View): Pair<Float, Float> =
        x.coerceIn(0f, (p.width - selfW()).coerceAtLeast(0).toFloat()) to
        y.coerceIn(0f, (p.height - selfH()).coerceAtLeast(0).toFloat())

    private fun relocate() {
        val p = parent as? View ?: return
        val (x, y) = clampTo(colLeft, colTop, p)
        place(x, y)
    }

    // ---------------- 对外状态 ----------------
    fun state(): State {
        if (collapsedState) return State(true, expLeft, expTop, left.toFloat(), top.toFloat(), handleRight)
        return State(false, left.toFloat(), top.toFloat(), colLeft, colTop,
            if (parent is View) (left + width / 2f) > (parent as View).width / 2f else handleRight)
    }

    fun setInitialState(s: State) {
        collapsedState = s.collapsed
        expLeft = s.expX; expTop = s.expY
        colLeft = s.colX; colTop = s.colY
        handleRight = s.handleRight
        applyCollapsedUi()
    }

    fun onParentResized() {
        val p = parent as? View ?: return
        if (p.width <= 0 || p.height <= 0) return
        val nx = left.toInt().coerceIn(0, (p.width - width).coerceAtLeast(0))
        val ny = top.toInt().coerceIn(0, (p.height - height).coerceAtLeast(0))
        if (nx != left || ny != top) place(nx.toFloat(), ny.toFloat())
    }

    fun clampIntoParent() = onParentResized()

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val p = parent as? View
        if (p != null && p.width > 0 && p.height > 0) {
            if (!placed) {
                placed = true
                lastParentW = p.width; lastParentH = p.height
                if (collapsedState) {
                    // 尊重存档的把手位置；无存档才默认贴右中部，并据实际位置定左右
                    if (colLeft < 0f) {
                        colLeft = p.width.toFloat() - dp(52f) - dp(12f)
                        colTop = (p.height * 0.42f)
                    }
                    handleRight = colLeft > p.width / 2f
                    relocate()
                } else {
                    val (x, y) = clampTo(
                        if (expLeft >= 0f) expLeft else ((p.width - dockWidth()) / 2f).toFloat(),
                        if (expTop >= 0f) expTop else (p.height - selfH() - dp(8f)).toFloat(), p)
                    place(x, y)
                }
            } else if (p.width != lastParentW || p.height != lastParentH) {
                lastParentW = p.width; lastParentH = p.height
                val (x, y) = clampTo(left.toFloat(), top.toFloat(), p)
                place(x, y)
            }
        }
    }
}

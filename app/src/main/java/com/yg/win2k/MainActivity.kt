package com.yg.win2k

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File

/**
 * 单 Activity：释放/校验/拉起 QEMU → 原生 RFB 显示中文 Win2000 桌面。
 * v1.1：
 *  - 横屏/竖屏两套显示方式：几何自动检测，自动选择横屏或竖屏；也可手动切换。
 *  - 屏幕适配模式：自动 / 完整等比 / 铺满裁边（ScreenFit），双指缩放 0.5..3.5×。
 *  - 圆角悬浮快捷键盘（FloatingDock）：可拖动、可收起成小圆把手、可设为横/竖排。
 *  - 后台保活：前台服务 + PARTIAL_WAKE_LOCK + WifiLock + 电池优化白名单申请。
 */
class MainActivity : Activity(), FloatingDock.Callback {

    companion object {
        private const val TAG = "Win2kMain"
        private const val PREFS = "win2k"
        private const val KEY_READY = "installed"
        private const val KEY_FIT_MODE = "fit_mode"
        private const val KEY_DOCK_CORNER = "dock_corner"
        private const val KEY_DOCK_COLLAPSED = "dock_collapsed"
        private const val KEY_AUTO_ORIENT = "auto_orient"
        private const val KEY_ORIENT = "orient"
        private const val KEY_TRACKPAD = "trackpad"
        private const val KEY_BATTERY_PROMPTED = "battery_prompted"
        private const val KEY_AUTOSTART_PROMPTED = "autostart_prompted"
        private const val KEY_DOCK_EX_X = "dock_ex_x"
        private const val KEY_DOCK_EX_Y = "dock_ex_y"
        private const val KEY_DOCK_COL_X = "dock_col_x"
        private const val KEY_DOCK_COL_Y = "dock_col_y"
        private const val KEY_DOCK_RIGHT = "dock_right"
        private const val KEY_RESET_ON_CLOSE = "reset_on_close"
        private const val KEY_RESTORE_ON_BOOT = "restore_on_boot"
        private const val DISK_LAST = "disk.last.qcow2"
        private const val DISK_BASE = "disk.baseline.qcow2"
        private const val KEY_SNAPSHOT_PENDING = "snapshot_pending"
    }

    private lateinit var root: FrameLayout
    private lateinit var vncView: VncSurfaceView
    private lateinit var dock: FloatingDock
    private lateinit var overlay: LinearLayout
    private lateinit var stageText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var perfCard: TextView
    private lateinit var inputBox: EditText
    private lateinit var floatingKeyboard: FloatingKeyboard
    private var autoShow: AutoShowListener? = null
    /** 键盘是否为自动弹出（idle 只收起自动弹出的；手动打开的不收） */
    private var keyboardAutoShown = false
    private var dockPosBeforeKeyboard: Pair<Int, Int>? = null
    /** 系统输入法是否处于激活态（app 自己维护，避免 isAcceptingText 延迟导致互斥误判） */
    @Volatile private var imeActive = false
    /** showIme 异步回调代次：hideIme 时自增使在途 postDelayed 回调失效，防止键盘被重新弹出/状态错乱 */
    private var imeShowToken = 0
    /** VM 是否处于运行态：closeVm/onVmStopped 置 false，采样回调据此避免把 phase 写回 running（F1 竞态） */
    @Volatile private var vmRunning = false
    /** 电脑键盘是否处于显示态（app 自己维护，避免 visibility 判据滞后） */
    private var pcKeyboardActive = false
    private var client: RfbClient? = null
    private val handler = Handler(Looper.getMainLooper())

    private val sticky = HashSet<String>()

    private var bootStart = 0L
    private var firstFrameAt = 0L
    private var installMs = 0L
    private var perfVisible = true
    private var lastPerfRefresh = 0L

    /** 当前适配模式：ScreenFit.MODE_AUTO / MODE_FIT / MODE_FILL */
    private var fitMode = ScreenFit.MODE_AUTO
    /** 自动切换横竖屏（几何取面积最大者） */
    private var autoOrient = true
    /** 手动朝向：ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE / PORTRAIT */
    private var manualOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    private var dockCorner = 2
    private var lastSnapshot: PerfSnapshot? = null
    /** 上次看到的 guest 帧缓冲尺寸，用于分辨率变化时动态重算适配 */
    private var lastGuestW = 0
    private var lastGuestH = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bootStart = System.currentTimeMillis()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        fitMode = prefs.getInt(KEY_FIT_MODE, ScreenFit.MODE_AUTO)
        if (fitMode !in 0..2) fitMode = ScreenFit.MODE_AUTO
        autoOrient = prefs.getBoolean(KEY_AUTO_ORIENT, true)
        manualOrientation = prefs.getInt(KEY_ORIENT, ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
        dockCorner = prefs.getInt(KEY_DOCK_CORNER, 2)
        requestedOrientation = if (autoOrient) ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR else manualOrientation
        buildUi()
        root.post { hideSystemBars() }
        requestRuntimePermissions()
        startFlowWithData()
        applyKeepAlive()
    }

    // ---------------------------------------------------------------- UI
    private fun buildUi() {
        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        vncView = VncSurfaceView(this).apply { fitMode = this@MainActivity.fitMode }
        root.addView(vncView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 隐藏 EditText：捕获软键盘输入
        inputBox = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(false)
            // 国产 ROM 对 alpha=0 / 1x1 的框判定为不可见，拒绝弹 IME；改成微可见 8dp
            alpha = 0.01f
            isFocusable = false
            isFocusableInTouchMode = false
            setOnKeyListener { _, keyCode, event -> handleImeKey(keyCode, event) }
            addTextChangedListener(object : android.text.TextWatcher {
                private var prev = ""
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    val now = s?.toString() ?: ""
                    if (now.startsWith(prev)) {
                        val added = now.substring(prev.length)
                        if (added.isNotEmpty()) sendText(added)
                    } else if (now.isNotEmpty()) {
                        sendText(now)
                    }
                    if (now.isNotEmpty()) s?.clear()
                    prev = ""
                }
            })
        }
        root.addView(inputBox, FrameLayout.LayoutParams(dp(8f).toInt(), dp(8f).toInt()))

        // 性能卡片（左上，圆角）
        perfCard = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 10.5f
            setBackgroundColor(Color.argb(160, 20, 22, 28))
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            text = "准备中…"
            setOnClickListener { perfVisible = false; refreshPerfVisibility() }
        }
        val perfLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.START
            topMargin = dp(8f); leftMargin = dp(8f)
        }
        root.addView(perfCard, perfLp)

        // 悬浮圆角键盘
        dock = FloatingDock(this).apply {
            callback = this@MainActivity
            orientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                FloatingDock.ORIENT_H else FloatingDock.ORIENT_V
            fitModeLabel = fitModeShort(fitMode)
            orientLabel = when {
                autoOrient -> "横竖:自动"
                manualOrientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE -> "横竖:横屏"
                else -> "横竖:竖屏"
            }
            onStateChanged = { persistDock() }
        }
        val dockLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = dp(8f); topMargin = dp(8f)
        }
        root.addView(dock, dockLp)
        // v1.9：位置状态由 FloatingDock 统一管理（展开位置 / 收起把手位置 / 左右边 / 是否收起）
        val sp = getSharedPreferences(PREFS, MODE_PRIVATE)
        dock.setInitialState(FloatingDock.State(
            collapsed = sp.contains(KEY_DOCK_COLLAPSED) == false || sp.getBoolean(KEY_DOCK_COLLAPSED, true),
            expX = sp.getFloat(KEY_DOCK_EX_X, -1f),
            expY = sp.getFloat(KEY_DOCK_EX_Y, -1f),
            colX = sp.getFloat(KEY_DOCK_COL_X, -1f),
            colY = sp.getFloat(KEY_DOCK_COL_Y, -1f),
            handleRight = sp.getBoolean(KEY_DOCK_RIGHT, sp.getInt(KEY_DOCK_CORNER, 2) >= 2)
        ))
        dock.resetOnClose = sp.getBoolean(KEY_RESET_ON_CLOSE, false)
        dock.restoreOnBoot = sp.getBoolean(KEY_RESTORE_ON_BOOT, false)
        vncView.inputMode = if (sp.getBoolean(KEY_TRACKPAD, false))
            VncSurfaceView.INPUT_TRACKPAD else VncSurfaceView.INPUT_TOUCH
        dock.trackpadOn = vncView.inputMode == VncSurfaceView.INPUT_TRACKPAD

        // 进度覆盖层
        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(10, 24, 56))
            setPadding(dp(32f), dp(32f), dp(32f), dp(32f))
        }
        val title = TextView(this).apply {
            text = "Windows 2000 中文虚拟机"
            setTextColor(Color.WHITE); textSize = 22f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        stageText = TextView(this).apply {
            setTextColor(0xFFCCE0FF.toInt()); textSize = 15f; gravity = Gravity.CENTER
            text = "正在准备…"
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0
        }
        val pbLp = LinearLayout.LayoutParams(dp(420f), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(24f); bottomMargin = dp(24f)
        }
        overlay.addView(title); overlay.addView(stageText); overlay.addView(progressBar, pbLp)
        root.addView(overlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 应用内标准 PC 键盘（悬浮 overlay，不弹系统 IME、不改 VNC 布局）
        floatingKeyboard = FloatingKeyboard(this).apply {
            callback = object : FloatingKeyboard.Callback {
                override fun onKey(keysym: Int) = onFloatKey(keysym)
                override fun onHideRequested() = hideFloatingKeyboard(manual = true)
            }
            visibility = View.GONE
        }
        root.addView(floatingKeyboard, FrameLayout.LayoutParams(
            dp(360f), ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.TOP or Gravity.START })
        root.post { placeFloatingKeyboard() }

        root.isFocusableInTouchMode = true
        root.requestFocus()
        setContentView(root)

        // 帧变化时同步更新适配占用率
        // 捏合/平移时按 ≤5Hz 节流刷新，不再每个触摸事件都重建文本
        vncView.onViewChanged = { _ ->
            val now = SystemClock.uptimeMillis()
            if (now - lastPerfRefresh >= 200) {
                lastPerfRefresh = now
                refreshPerfText()
            }
        }
        vncView.onTouchState = { _, _, _ -> }
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    private fun persistDock() {
        try {
            val st = dock.state()
            dockCorner = if (st.handleRight) 2 else 0
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean(KEY_DOCK_COLLAPSED, st.collapsed)
                .putFloat(KEY_DOCK_EX_X, st.expX)
                .putFloat(KEY_DOCK_EX_Y, st.expY)
                .putFloat(KEY_DOCK_COL_X, st.colX)
                .putFloat(KEY_DOCK_COL_Y, st.colY)
                .putBoolean(KEY_DOCK_RIGHT, st.handleRight)
                .putInt(KEY_DOCK_CORNER, dockCorner)
                .apply()
        } catch (_: Exception) {}
    }

    private fun fitModeShort(m: Int): String = when (m) {
        ScreenFit.MODE_FIT -> "等比"
        ScreenFit.MODE_FILL -> "铺满"
        else -> "全自动"
    }

    private fun refreshPerfVisibility() {
        if (!::perfCard.isInitialized) return
        perfCard.visibility = if (perfVisible) View.VISIBLE else View.GONE
    }

    private fun refreshPerfText() {
        if (!perfVisible) return
        val snap = lastSnapshot
        val r = try { vncView.currentFitResult() } catch (_: Throwable) { null }
        val dm = resources.displayMetrics
        val orient = if (dm.widthPixels > dm.heightPixels) "横屏" else "竖屏"
        val mode = ScreenFit.modeName(fitMode)
        val usage = r?.let { "%.0f%%".format(it.usage * 100f) } ?: "--"
        val visible = r?.let { "%.0f%%".format(it.visible * 100f) } ?: "--"
        val base = if (snap != null)
            "CPU %.0f%% · %.2f核 · %d线程 · %d FPS\n".format(
                snap.cpuPercent, snap.cpuPercent / 100f, snap.threads, snap.fps)
        else "等待采样…\n"
        val (gw, gh) = currentGuestSize() ?: (0 to 0)
        perfCard.text = base +
            "$orient ${dm.widthPixels}×${dm.heightPixels} · $mode · 占屏$usage 可见$visible\n" +
            "客机 ${gw}×${gh} · 缩放 %.2f× · 磁盘 %.1f MB/s · 启动 %.0fs".format(
                vncView.zoom, if (snap != null) snap.diskMBs else 0f,
                (System.currentTimeMillis() - bootStart) / 1000.0)
    }

    // ---------------------------------------------------------------- 屏幕适配与横竖屏
    private fun currentGuestSize(): Pair<Int, Int>? {
        val bmp = client?.getFramebuffer() ?: return null
        return bmp.width to bmp.height
    }

    /**
     * 自动检测：拿当前窗口的宽高对调比较横屏/竖屏两种布局下 guest 画面的占屏面积，
     * 选择占屏更大的朝向（等面积时用 4:3/1024×768 的惯用横屏）。
     */
    private fun autoDetectOrientation(): Int {
        val (gw, gh) = currentGuestSize() ?: (1024 to 768)
        val dm = resources.displayMetrics
        val longSide = maxOf(dm.widthPixels, dm.heightPixels)
        val shortSide = minOf(dm.widthPixels, dm.heightPixels)
        val wantLandscape = ScreenFit.preferLandscape(longSide, shortSide, gw, gh, fitMode)
        val curIsLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val cur = if (curIsLandscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                  else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        return if (wantLandscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
               else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
    }

    private fun applyOrientation() {
        if (autoOrient) {
            requestedOrientation = autoDetectOrientation()
        } else {
            manualOrientation = if (manualOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            requestedOrientation = manualOrientation
        }
    }

    private fun setFitMode(mode: Int) {
        if (mode !in 0..2) return
        fitMode = mode
        vncView.fitMode = mode
        dock.fitModeLabel = fitModeShort(mode)
        val ed = getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(KEY_FIT_MODE, mode)
        if (mode == ScreenFit.MODE_AUTO) {
            // 回到全自动时同时恢复自动横竖屏
            autoOrient = true
            ed.putBoolean(KEY_AUTO_ORIENT, true)
            dock.orientLabel = "横竖:自动"
        }
        ed.apply()
        if (autoOrient) handler.postDelayed({ applyOrientation() }, 100)
        vncView.resetView()
        refreshPerfText()
        handler.postDelayed({ refreshPerfText() }, 350)
    }

    private fun toggleTrackpad() {
        val on = vncView.inputMode != VncSurfaceView.INPUT_TRACKPAD
        vncView.inputMode = if (on) VncSurfaceView.INPUT_TRACKPAD else VncSurfaceView.INPUT_TOUCH
        dock.trackpadOn = on
        // 切到触控板只保证有初始位置，不强制把光标拉回中心（保留刚才直接触摸到的位置）
        if (on) vncView.ensureCursor()
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_TRACKPAD, on).apply()
    }

    private fun toggleOrientation() {
        // 三态循环：自动检测 → 横屏锁定 → 竖屏锁定 → 自动检测
        val dm = resources.displayMetrics
        val isLand = dm.widthPixels > dm.heightPixels
        if (autoOrient) {
            autoOrient = false
            manualOrientation = if (isLand) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                                else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            requestedOrientation = manualOrientation
            Toast.makeText(this, "已锁定为当前方向（再点切换竖/横）", Toast.LENGTH_SHORT).show()
        } else if (manualOrientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) {
            manualOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            requestedOrientation = manualOrientation
            Toast.makeText(this, "已锁定竖屏", Toast.LENGTH_SHORT).show()
        } else {
            autoOrient = true
            applyOrientation()
            Toast.makeText(this, "已恢复自动横竖屏", Toast.LENGTH_SHORT).show()
        }
        dock.orientLabel = when {
            autoOrient -> "横竖:自动"
            manualOrientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE -> "横竖:横屏"
            else -> "横竖:竖屏"
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO_ORIENT, autoOrient).putInt(KEY_ORIENT, manualOrientation).apply()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::dock.isInitialized) {
            dock.orientation = if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
                FloatingDock.ORIENT_H else FloatingDock.ORIENT_V
            // 布局尺寸变化后由 FloatingDock 自己按比例/夹回可见范围修正位置并保持收/展状态
            root.postDelayed({ dock.onParentResized() }, 250)
            root.postDelayed({ dock.onParentResized() }, 600)
        }
        root.postDelayed({ refreshPerfText() }, 200)
        root.postDelayed({ refreshPerfText() }, 600)
        root.postDelayed({ placeFloatingKeyboard() }, 300)
    }

    // ---------------------------------------------------------------- FloatingDock 回调
    override fun onDockAction(id: String) {
        Log.i(TAG, "dock action: $id")
        when (id) {
            FloatingDock.A_CTRL -> toggleSticky(FloatingDock.A_CTRL, 0xFFE3)
            FloatingDock.A_ALT -> toggleSticky(FloatingDock.A_ALT, 0xFFE9)
            FloatingDock.A_SHIFT -> toggleSticky(FloatingDock.A_SHIFT, 0xFFE1)
            FloatingDock.A_ESC -> sendRaw(0xFF1B)
            FloatingDock.A_TAB -> sendRaw(0xFF09)
            FloatingDock.A_ENTER -> sendRaw(0xFF0D)
            FloatingDock.A_BS -> sendRaw(0xFF08)
            FloatingDock.A_DEL -> sendRaw(0xFFFF)
            FloatingDock.A_LEFT -> sendRaw(0xFF51)
            FloatingDock.A_UP -> sendRaw(0xFF52)
            FloatingDock.A_DOWN -> sendRaw(0xFF54)
            FloatingDock.A_RIGHT -> sendRaw(0xFF53)
            FloatingDock.A_F12 -> vncView.sendCombined(listOf(0xFFE3, 0xFFE1, 0xFFC9))
            FloatingDock.A_KB -> {
                // 电脑键盘（自绘）：切换；showFloatingKeyboard 内部会无条件收系统输入法（互斥）
                Log.i(TAG, "dock A_KB -> 电脑键盘(自绘), imeActive=$imeActive")
                if (pcKeyboardActive) hideFloatingKeyboard(manual = true)
                else showFloatingKeyboard(auto = false)
            }
            FloatingDock.A_IME -> {
                // 系统输入法（悬浮态）：切换；showIme 内部会无条件收电脑键盘（互斥）
                Log.i(TAG, "dock A_IME -> 系统输入法(悬浮), pcKeyboardActive=$pcKeyboardActive")
                if (imeActive) hideIme() else showIme()
            }
            FloatingDock.A_PERF -> { perfVisible = !perfVisible; refreshPerfVisibility() }
            FloatingDock.A_AUTO -> setFitMode(ScreenFit.MODE_AUTO)
            FloatingDock.A_FIT -> setFitMode(ScreenFit.MODE_FIT)
            FloatingDock.A_FILL -> setFitMode(ScreenFit.MODE_FILL)
            FloatingDock.A_RESET -> { vncView.resetView(); refreshPerfText() }
            FloatingDock.A_ROTATE -> toggleOrientation()
            FloatingDock.A_TRACKPAD -> toggleTrackpad()
            FloatingDock.A_CLICK_L -> {
                val now = SystemClock.uptimeMillis()
                if (now - lastLeftClickAt <= 320L) { vncView.doubleClickAtCursor(false); lastLeftClickAt = 0L }
                else { vncView.clickAtCursor(false); lastLeftClickAt = now }
            }
            FloatingDock.A_CLICK_R -> {
                val now = SystemClock.uptimeMillis()
                // 连点两下右键 = 右键双击：第一下已发单击，第二下补发一下构成双击
                if (now - lastRightClickAt <= 320L) {
                    vncView.clickAtCursor(true)   // 补第二下，与第一下组成双击
                    lastRightClickAt = 0L
                } else {
                    vncView.clickAtCursor(true)
                    lastRightClickAt = now
                }
            }
            FloatingDock.A_WHEEL_UP -> vncView.wheelStep(true)
            FloatingDock.A_WHEEL_DOWN -> vncView.wheelStep(false)
            FloatingDock.A_BATTERY -> showGuideDialog()
            FloatingDock.A_RESET_ON_CLOSE -> {
                val v = !getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_RESET_ON_CLOSE, false)
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_RESET_ON_CLOSE, v).apply()
                dock.resetOnClose = v
                Toast.makeText(this, if (v) "已开启：关闭虚拟机时数据重置到基线" else "已关闭：关闭虚拟机时保留数据", Toast.LENGTH_SHORT).show()
            }
            FloatingDock.A_RESTORE_ON_BOOT -> {
                val v = !getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_RESTORE_ON_BOOT, false)
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_RESTORE_ON_BOOT, v).apply()
                dock.restoreOnBoot = v
                Toast.makeText(this, if (v) "已开启：下次启动询问是否恢复上次数据" else "已关闭：下次启动不恢复数据", Toast.LENGTH_SHORT).show()
            }
            FloatingDock.A_CLOSE_VM -> confirmCloseVm()
            FloatingDock.A_PROFILE -> switchProfileViaDock()
        }
    }

    /** v1.28 / D2：系统菜单切换启动方案；运行中切换提示"下次启动生效"，不改当前 QEMU。
     * v1.28.1（用户定稿）：点菜单弹出选择卡（高性能/兼容+建议），替代旧的盲切单开关；选择后立即保存。 */
    private fun switchProfileViaDock() {
        val cur = ProfileStore.get(this) ?: Profile.detectDefaults(this)
        val suggested = Profile.detectDefaults(this)
        val suggestion = if (suggested == Profile.PERFORMANCE) "高性能（4 核 / 大核调度 / 更大翻译缓存）"
                         else "兼容（2 核 / 保守调度，更稳更省电）"
        val msg = StringBuilder("当前模式：${if (cur == Profile.PERFORMANCE) "高性能" else "兼容"}。\n根据本机配置建议：$suggestion\n\n选择后立即以新模式重启虚拟机。")
        // v1.29 / 4a：建议兼容时追加低内存提示文案（仅文案，无逻辑拦截）
        if (suggested == Profile.COMPAT) {
            msg.append("\n\n本机内存较小或为低配设备，建议使用兼容模式。")
        }
        val running = QemuLauncher.isRunning() || QemuLauncher.isStarting()
        if (running) msg.append("\n\n虚拟机运行中：选择后会自动重启进入新模式。")
        AlertDialog.Builder(this)
            .setTitle("性能 / 兼容")
            .setMessage(msg.toString())
            .setCancelable(true)
            .setPositiveButton("高性能") { _, _ ->
                ProfileStore.save(this, Profile.PERFORMANCE)
                // v1.29 / 4a：低内存设备选高性能时追加提示（仅文案，无逻辑拦截）
                if (Profile.isLowRam(this)) {
                    Toast.makeText(this, "低内存设备运行高性能模式可能卡顿", Toast.LENGTH_LONG).show()
                }
                restartVmForProfile(cur == Profile.PERFORMANCE)
            }
            .setNegativeButton("兼容优先") { _, _ ->
                ProfileStore.save(this, Profile.COMPAT)
                restartVmForProfile(cur == Profile.COMPAT)
            }
            .show()
    }

    /**
     * v1.28.1（用户定稿）：选择方案后直接重启虚拟机使新方案立即生效，不让用户手动关机。
     * same=true（选的模式与当前一致）时只提示，不重启。
     * 运行中：后台线程 QemuLauncher.stop() → onVmStopped 收敛 → startFlow() 复用现有链路
     * （内部读 ProfileStore 拿新方案起 QEMU）。
     */
    private fun restartVmForProfile(same: Boolean) {
        if (same) {
            Toast.makeText(this, "已确认当前模式，无需重启", Toast.LENGTH_SHORT).show()
            return
        }
        if (!QemuLauncher.isRunning() && !QemuLauncher.isStarting()) {
            Toast.makeText(this, "已切换模式，正在启动虚拟机…", Toast.LENGTH_SHORT).show()
            startFlow()
            return
        }
        Toast.makeText(this, "已切换模式，正在重启虚拟机…", Toast.LENGTH_SHORT).show()
        Thread({
            try { QemuLauncher.stop() } catch (_: Throwable) {}
            try { client?.disconnect() } catch (_: Throwable) {}
            ui { onVmStopped() }
            // 等 QEMU 进程确认退出（watcher 收尸）再启动，避免 killStray 误伤新进程
            var waited = 0
            while (QemuLauncher.isRunning() && waited < 8000) { Thread.sleep(200); waited += 200 }
            Thread.sleep(300)
            ui { startFlow() }
        }, "profile-restart").start()
    }

    private var stickyKeys = LinkedHashMap<String, Int>()
    private var lastLeftClickAt = 0L
    private var lastRightClickAt = 0L

    private fun toggleSticky(id: String, keysym: Int) {
        if (sticky.contains(id)) {
            sticky.remove(id); stickyKeys.remove(id)
        } else {
            sticky.add(id); stickyKeys[id] = keysym
        }
        dock.sticky = sticky.toSet()
    }

    private fun releaseStickies() {
        if (sticky.isEmpty()) return
        sticky.clear(); stickyKeys.clear(); dock.sticky = emptySet()
    }

    private fun sendRaw(keysym: Int) {
        val mods = ArrayList<Int>()
        if (sticky.contains(FloatingDock.A_CTRL)) mods.add(0xFFE3)
        if (sticky.contains(FloatingDock.A_ALT)) mods.add(0xFFE9)
        if (sticky.contains(FloatingDock.A_SHIFT)) mods.add(0xFFE1)
        if (mods.isEmpty()) vncView.sendKey(keysym) else vncView.sendCombined(mods + keysym)
        if (mods.isNotEmpty()) releaseStickies()
    }

    private fun sendText(s: String) {
        for (ch in s) {
            val keysym = when {
                ch == '\n' -> 0xFF0D
                ch == '\t' -> 0xFF09
                ch.code in 0x20..0x7E -> ch.code            // ASCII 可打印：直接 keysym
                else -> 0x01000000 or ch.code               // 非 ASCII（中文等）：X11 Unicode keysym
            }
            // BUG-6：文本输入不走 sendRaw，避免粘滞 Ctrl/Alt/Shift 把普通字符污染成快捷键
            vncView.sendKey(keysym)
            Log.d(TAG, "ime text ch='${ch}' code=0x${ch.code.toString(16)} keysym=0x${keysym.toString(16)}")
        }
    }

    private fun handleImeKey(keyCode: Int, event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (keyCode) {
                KeyEvent.KEYCODE_DEL -> { sendRaw(0xFF08); return true }
                KeyEvent.KEYCODE_ENTER -> { sendRaw(0xFF0D); return true }
                KeyEvent.KEYCODE_TAB -> { sendRaw(0xFF09); return true }
                KeyEvent.KEYCODE_ESCAPE -> { sendRaw(0xFF1B); return true }
            }
        }
        // BUG-4：方向键/Home/PageUp/F1 等未处理键不吞，交回 dispatchKeyEvent 走 VNC 映射
        return false
    }

    // ---------------------------------------------------------------- 应用内悬浮键盘
    private fun placeFloatingKeyboard() {
        if (!::floatingKeyboard.isInitialized) return
        val pw = root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val ph = root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val (x, y) = floatingKeyboard.initialPlace(pw, ph)
        val lp = floatingKeyboard.layoutParams as FrameLayout.LayoutParams
        lp.leftMargin = x; lp.topMargin = y
        floatingKeyboard.layoutParams = lp
    }

    private fun onFloatKey(encoded: Int) {
        if (encoded and Int.MIN_VALUE != 0) {
            val ks = encoded and 0x000FFFFF
            val mods = ArrayList<Int>()
            if (encoded and 0x100000 != 0) mods.add(0xFFE3)
            if (encoded and 0x200000 != 0) mods.add(0xFFE9)
            if (encoded and 0x400000 != 0) mods.add(0xFFE1)
            if (mods.isEmpty()) vncView.sendKey(ks) else vncView.sendCombined(mods + ks)
        } else vncView.sendKey(encoded)
    }

    private fun showFloatingKeyboard(auto: Boolean = false) {
        keyboardAutoShown = auto
        // 互斥（强）：电脑键盘弹出时无条件收起系统输入法，不依赖 isAcceptingText 的延迟回读
        if (imeActive) hideIme()
        pcKeyboardActive = true
        placeFloatingKeyboard()
        floatingKeyboard.show()
        // 键盘在底部，把悬浮面板挪到顶部，避免两者重叠；记住原位置以便恢复
        if (::dock.isInitialized && !dock.collapsed) {
            val lp = dock.layoutParams as FrameLayout.LayoutParams
            dockPosBeforeKeyboard = lp.leftMargin to lp.topMargin
            lp.topMargin = dp(8f)
            dock.layoutParams = lp
        }
    }

    private fun hideFloatingKeyboard(manual: Boolean = false) {
        if (manual) { autoShow?.noteManualHide(); keyboardAutoShown = false }
        pcKeyboardActive = false
        floatingKeyboard.hide()
        // 面板恢复到键盘弹出前的位置（尊重用户摆放）
        dockPosBeforeKeyboard?.let { (x, y) ->
            if (::dock.isInitialized && !dock.collapsed) {
                val lp = dock.layoutParams as FrameLayout.LayoutParams
                lp.leftMargin = x; lp.topMargin = y
                dock.layoutParams = lp
            }
        }
        dockPosBeforeKeyboard = null
    }

    /** IME 是否可接受文本（比 hasFocus 更贴近"系统键盘真的在收字"）。 */
    private fun imeShowing(): Boolean {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        return try { imm.isAcceptingText } catch (_: Throwable) { false }
    }

    /**
     * 稳健唤起系统 IME（国产 ROM 兼容）：
     * 1) 先让 inputBox 可聚焦并 requestFocus；
     * 2) 延迟 120ms 等焦点/窗口稳定再 showSoftInput(SHOW_FORCED)（立即调常被 ROM 吞掉）；
     * 3) 回读 isAcceptingText，没弹起来 fallback 到 toggleSoftInput；
     * 4) 全程 logcat 打点，便于真机验证。
     */
    private fun showIme() {
        // 互斥（强）：系统输入法弹出时无条件收起电脑键盘，用自维护状态而非 visibility 判据。
        // manual=false：纯互斥收起，不触发 noteManualHide 冷却、不改 keyboardAutoShown，避免切换被误冷却。
        imeActive = true
        if (pcKeyboardActive) hideFloatingKeyboard(manual = false)
        inputBox.isFocusable = true
        inputBox.isFocusableInTouchMode = true
        // 悬浮态：请求输入法非全屏显示（浮在画面上而不是全屏顶起），配合 manifest adjustNothing 不挤压 VNC 画面。
        // 注：最终是否呈现为"悬浮小窗"由输入法 App 自身决定；NO_FULLSCREEN 是 app 侧能给出的最强约束。
        inputBox.imeOptions = (inputBox.imeOptions and EditorInfo.IME_MASK_ACTION) or
                EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        inputBox.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val token = ++imeShowToken
        Log.i(TAG, "ime show: requestFocus, token=$token, acceptingText=${try { imm.isAcceptingText } catch (_: Throwable) { false }}")
        inputBox.postDelayed({
            if (token != imeShowToken) { Log.i(TAG, "ime show: 在途回调作废 token=$token"); return@postDelayed }
            try {
                imm.showSoftInput(inputBox, InputMethodManager.SHOW_FORCED)
                Log.i(TAG, "ime show: showSoftInput called")
            } catch (t: Throwable) {
                Log.w(TAG, "ime show: showSoftInput failed ${t.message}")
            }
            inputBox.postDelayed({
                if (token != imeShowToken) return@postDelayed
                var ok = imeShowing()
                Log.i(TAG, "ime show: verify acceptingText=$ok")
                if (!ok) {
                    try {
                        imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
                        Log.i(TAG, "ime show: fallback toggleSoftInput")
                    } catch (t: Throwable) {
                        Log.w(TAG, "ime show: toggleSoftInput failed ${t.message}")
                    }
                    // fallback 是异步的，再给一帧回读；仍失败则修正状态，避免 imeActive 撒谎
                    inputBox.postDelayed({
                        if (token != imeShowToken) return@postDelayed
                        ok = imeShowing()
                        imeActive = ok
                        Log.i(TAG, "ime show: final verify acceptingText=$ok, imeActive=$imeActive")
                    }, 200)
                } else {
                    imeActive = true
                }
            }, 150)
        }, 120)
    }

    private fun hideIme() {
        imeShowToken++   // 使 showIme 所有在途 postDelayed 回调失效，防止键盘被重新弹出
        imeActive = false
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(inputBox.windowToken, 0)
            Log.i(TAG, "ime hide: hideSoftInputFromWindow")
        } catch (t: Throwable) {
            Log.w(TAG, "ime hide failed ${t.message}")
        }
        inputBox.clearFocus()
        inputBox.isFocusable = false
        inputBox.isFocusableInTouchMode = false
        root.requestFocus()
        Log.i(TAG, "ime hide: cleared focus")
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            try {
                val ic = window.decorView.windowInsetsController
                if (ic != null) {
                    ic.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    ic.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                } else window.decorView.post { hideSystemBars() }
            } catch (_: Exception) {}
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
        }
    }

    // ---------------------------------------------------------------- 权限收集
    private fun requestRuntimePermissions() {
        val wanted = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            wanted.add("android.permission.POST_NOTIFICATIONS")
        }
        try { requestPermissions(wanted.toTypedArray(), 1) } catch (_: Exception) {}
    }

    private fun applyKeepAlive() {
        try {
            BootService.start(this, "正在启动虚拟机…")
        } catch (_: Exception) {}
        try { KeepAlive.acquire(this) } catch (_: Exception) {}
        // 合并引导：电池白名单 + 自启动一屏展示；门闩语义见 showGuideOnce()
        handler.postDelayed({
            try { showGuideOnce() } catch (_: Exception) {}
        }, 1500)
        // v1.28 / D2+D4：引导之后弹双方案选择卡；仅首次（无 profile 记录）弹，选中写入后不再弹
        handler.postDelayed({
            try { showProfilePickerIfNeeded() } catch (_: Exception) {}
        }, 2600)
    }

    /** v1.28 / D2：首次启动双方案选择卡（纯代码，沿用玻璃拟态 AlertDialog）。已记录则直接返回。 */
    private fun showProfilePickerIfNeeded() {
        if (isFinishing || isDestroyed) return
        if (ProfileStore.get(this) != null) return  // v1.28 / D4：已选择过，不重复弹
        // v1.28 / D2：若合并引导还在显示，延后再弹，避免两个对话框叠加
        if (guideDialog?.isShowing == true) {
            handler.postDelayed({ try { showProfilePickerIfNeeded() } catch (_: Exception) {} }, 1500)
            return
        }
        val suggested = Profile.detectDefaults(this)
        // v1.28.1（用户定稿）：首次不做弹卡打断——直接按探测结果静默写入并通知，重启后生效
        val auto = suggested
        ProfileStore.save(this, auto)
        val name = if (auto == Profile.PERFORMANCE) "高性能" else "兼容"
        Toast.makeText(this, "已按本机配置自动选择${name}模式（重启虚拟机后生效）；系统菜单「性能/兼容」可随时更改", Toast.LENGTH_LONG).show()
        Log.i(TAG, "profile auto-selected=$auto (first launch, no dialog)")
    }

    private var promptedIgnoreBattery = false
    private var guideDialog: GuideDialog? = null
    /** P0：只有确认已豁免才置持久门闩；KEY_BATTERY_PROMPTED 语义由"弹过窗"改为"已确认豁免"。 */
    private fun markBatteryGranted() {
        promptedIgnoreBattery = true
        getSharedPreferences(PREFS, MODE_PRIVATE)
            .edit().putBoolean(KEY_BATTERY_PROMPTED, true).apply()
    }

    /** 首次引导入口：分别保留电池（未豁免每次冷启提醒）与自启动（持久一次）门闩语义 */
    private fun showGuideOnce() {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val batteryGranted = KeepAlive.isIgnoringBatteryOptimizations(this)
        if (batteryGranted) markBatteryGranted()

        val needBattery = !batteryGranted && !promptedIgnoreBattery
        val needAutostart = !prefs.getBoolean(KEY_AUTOSTART_PROMPTED, false)
        if (!needBattery && !needAutostart) return

        if (needBattery) promptedIgnoreBattery = true
        if (needAutostart) prefs.edit().putBoolean(KEY_AUTOSTART_PROMPTED, true).apply()

        showGuideDialog()
    }

    /** 展示合并引导。系统菜单复查入口可直接调用，不受门闩限制 */
    private fun showGuideDialog() {
        try { guideDialog?.dismiss() } catch (_: Exception) {}
        guideDialog = GuideDialog(
            this,
            onClosed = { guideDialog = null }
        ).also { it.show() }
    }


    // ---------------------------------------------------------------- 数据快照 / 关机
    /** 基线副本（首次就绪后创建一次，用于“关机关重启”复位） */
    private fun ensureBaseline(): Boolean {
        val vm = java.io.File(filesDir, "vm")
        val base = java.io.File(vm, DISK_BASE)
        val disk = java.io.File(vm, "disk.qcow2")
        if (base.isFile && base.length() > 0) return true
        // v1.28 / N8：原子写基线——先写 .part，成功后 rename，避免中途崩溃留半截基线被误判有效
        val part = java.io.File(vm, DISK_BASE + ".part")
        return try {
            if (part.exists()) part.delete()
            disk.copyTo(part, overwrite = true)
            if (base.exists() && !base.delete()) return false
            if (!part.renameTo(base)) {
                part.copyTo(base, overwrite = true); part.delete()
            }
            true
        } catch (t: Throwable) { Log.w(TAG, "baseline copy failed", t); false }
    }

    /** 关闭虚拟机：优雅停机 → 按选项保存/重置数据 */
    private fun confirmCloseVm() {
        AlertDialog.Builder(this)
            .setTitle("关闭虚拟机")
            .setMessage("关闭 Win2000 虚拟机？" )
            .setPositiveButton("关闭") { _, _ -> closeVm() }
            .setNegativeButton("取消", null).show()
    }

    private fun closeVm() {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val reset = prefs.getBoolean(KEY_RESET_ON_CLOSE, false)
        val restore = prefs.getBoolean(KEY_RESTORE_ON_BOOT, false)
        Toast.makeText(this, "正在关闭虚拟机…", Toast.LENGTH_SHORT).show()
        Thread({
            try {
                QemuLauncher.stop()
                client?.disconnect()
                // F1：VM 停止后统一收敛 UI/状态/通知，避免 phase 永远 running、通知刷陈旧 CPU
                onVmStopped()
                // v1.28 / N4：磁盘替换全程持全局锁，与引擎启停复位、startFlow 互斥。
                // 锁内只做文件/进程操作，UI 更新用 ui{} 异步投递，不阻塞等待。
                VmOps.withVmOps {
                    val vm = java.io.File(filesDir, "vm")
                    val disk = java.io.File(vm, "disk.qcow2")
                    val last = java.io.File(vm, DISK_LAST)
                    // v1.28 / N2：last 只在盘将被覆写（reset==true）时备份当前 disk；
                    // 单开 restore 不动 last，避免覆盖上一次 pending 快照。
                    // 配对语义：last（数据）+ KEY_SNAPSHOT_PENDING（待决策门闩）必须同时存在才有"恢复"意义；
                    // reset 覆写盘前先把当前盘存入 last 并置 pending，下次启动弹恢复框。
                    if (reset) {
                        if (restore) {
                            ensureBaseline()
                            if (last.exists()) last.delete()
                            disk.copyTo(last, overwrite = true)
                            prefs.edit().putBoolean(KEY_SNAPSHOT_PENDING, true).apply()
                        }
                        ensureBaseline()
                        val base = java.io.File(vm, DISK_BASE)
                        if (base.isFile) {
                            if (disk.exists()) disk.delete()
                            base.copyTo(disk, overwrite = true)
                        }
                    }
                }
                ui { bootText("已关闭虚拟机" + if (reset) "（数据已重置到基线）" else "") }
            } catch (t: Throwable) { Log.w(TAG, "closeVm failed", t) }
        }, "vm-close").start()
    }

    /** F1/F6：VM 停止后统一收敛状态——关性能采样、清 phase/CPU/FPS、清画面、更新通知。供 closeVm / 生命周期复用。 */
    private fun onVmStopped() {
        vmRunning = false
        PerfCollector.stop()
        VmState.phase = "idle"
        VmState.cpu = 0f
        VmState.fps = 0
        // v1.28 / N9：清性能卡片残留的旧采样，避免 VM 关闭后仍显示"CPU 247%"
        lastSnapshot = null
        refreshPerfText()
        ui {
            try { vncView.setFramebuffer(null) } catch (_: Exception) {}
            try { BootService.updateNotification(this, "虚拟机已关闭") } catch (_: Exception) {}
        }
    }

    private fun bootText(msg: String) {
        try {
            stageText.text = msg
            overlay.visibility = View.VISIBLE
        } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------- 启动流程
    private fun startFlowWithData() {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val vm = java.io.File(filesDir, "vm")
        val last = java.io.File(vm, DISK_LAST)
        val restoreOpt = prefs.getBoolean(KEY_RESTORE_ON_BOOT, false)
        if (restoreOpt && last.isFile && prefs.getBoolean(KEY_SNAPSHOT_PENDING, false)) {
            // v1.28 / N3：QEMU 已被 BootService 补拉时禁止恢复——运行中覆盖 disk.qcow2 会撕裂镜像
            val vmBusy = QemuLauncher.isRunning() || QemuLauncher.isStarting()
            val msg = if (vmBusy)
                "检测到上次保存的数据，但虚拟机已由后台服务启动，本次跳过恢复（恢复会损坏正在使用的磁盘镜像）。"
            else "检测到上次关闭虚拟机时保存的数据，是否恢复？"
            AlertDialog.Builder(this)
                .setTitle("恢复数据")
                .setMessage(msg)
                .setCancelable(false)
                .setPositiveButton("恢复") { _, _ ->
                    if (vmBusy) {
                        // 虚拟机在跑：只消费门闩，不做文件替换，直接连当前 VM
                        prefs.edit().putBoolean(KEY_SNAPSHOT_PENDING, false).apply()
                        startFlow()
                        return@setPositiveButton
                    }
                    Thread({
                        // v1.28 / N4：全局锁内做基线+磁盘替换；并在替换前二次复判 VM 状态
                        VmOps.withVmOps {
                            if (QemuLauncher.isRunning() || QemuLauncher.isStarting()) {
                                Log.w(TAG, "restore aborted: QEMU started while waiting for VmOps lock")
                                return@withVmOps
                            }
                            try {
                                ensureBaseline()
                                val disk = java.io.File(vm, "disk.qcow2")
                                if (disk.exists()) disk.delete()
                                last.copyTo(disk, overwrite = true)
                            } catch (t: Throwable) { Log.w(TAG, "restore failed", t) }
                        }
                        prefs.edit().putBoolean(KEY_SNAPSHOT_PENDING, false).apply()
                        handler.post { startFlow() }
                    }, "vm-restore").start()
                }
                .setNegativeButton("不恢复") { _, _ ->
                    prefs.edit().putBoolean(KEY_SNAPSHOT_PENDING, false).apply()
                    // v1.28 / N4：删除快照文件也在全局锁内，防止与引擎启动并发
                    VmOps.withVmOps { if (last.exists()) last.delete() }
                    startFlow()
                }
                .show()
        } else {
            startFlow()
        }
    }

    private fun startFlow() {
        Thread({
            val t0 = System.currentTimeMillis()
            if (!AssetsInstaller.isReady(this)) {
                ui { stageText.text = "首次启动：释放运行时与磁盘…"; progressBar.progress = 0 }
                val ok = AssetsInstaller.install(this) { stage, pct ->
                    val label = when (stage) {
                        AssetsInstaller.STAGE_ASSETS_COPY -> "释放运行库与镜像"
                        AssetsInstaller.STAGE_UNZSTD -> "解压镜像"
                        AssetsInstaller.STAGE_VERIFY -> "校验镜像"
                        AssetsInstaller.STAGE_READY -> "就绪"
                        else -> stage
                    }
                    ui { if (pct >= 0) { stageText.text = label; progressBar.progress = pct } }
                }
                if (!ok) {
                    ui { stageText.text = "释放/校验失败：" + (AssetsInstaller.lastError ?: "未知原因") }
                    return@Thread
                }
                installMs = System.currentTimeMillis() - t0
            }
            try { ensureBaseline() } catch (_: Throwable) {}
            ui { stageText.text = "启动虚拟机（QEMU MTTCG 4vCPU）…"; progressBar.progress = 95 }
            // 开机恢复/服务已提前拉起：直接连接，不重复启动
            // F3：服务/引擎可能正在启动（isStarting），此时 start() 返回 false 不代表失败，继续等 VNC
            if (!QemuLauncher.isRunning() && !QemuLauncher.isStarting() && !QemuLauncher.start(this)) {
                // v1.28 / N5：区分"真失败"与"他人正在启动"。start 返回 false 但 lastStartError==null
                // 说明是 CAS 跳过（服务/引擎抢先启动），非失败——显示"启动中"继续等 VNC，不 entering 失败分支。
                if (QemuLauncher.lastStartError == null) {
                    ui { stageText.text = "启动中，等待连接…" }
                    Log.i(TAG, "start returned false with no error: another starter holds CAS, waiting for VNC")
                } else {
                    ui { stageText.text = "虚拟机启动失败：" + (QemuLauncher.lastError ?: "未知原因") }
                    return@Thread
                }
            }
            lastGuestW = 0; lastGuestH = 0
            ui { stageText.text = "等待虚拟机 VNC 端口 5905…" }
            var ok = false
            val deadline = System.currentTimeMillis() + 30000
            while (System.currentTimeMillis() < deadline) {
                try {
                    java.net.Socket().use { s -> s.connect(java.net.InetSocketAddress("127.0.0.1", 5905), 400); ok = true }
                } catch (_: Exception) { Thread.sleep(300) }
                if (ok) break
            }
            if (!ok) {
                ui { stageText.text = "启动超时，请检查 qemu.log" }
                return@Thread
            }
            ui { stageText.text = "等待 Windows 2000 桌面（约 50 秒）…"; progressBar.progress = 98 }
            runOnUiThread { connectRfb() }
        }, "vm-boot").start()
    }

    private fun ui(block: () -> Unit) = handler.post { try { block() } catch (_: Exception) {} }

    private fun connectRfb() {
        // F11：UI client 开启断链自动重连，避免 VNC 瞬时断开后永久黑屏
        // v1.29 / 3f：COMPAT 档启用 16bpp 传输（带宽减半）；内部辅助客户端保持默认 32bpp
        val use16bpp = ProfileStore.get(this) == Profile.COMPAT
        val c = RfbClient(5905, "127.0.0.1", autoReconnect = true, compact16bpp = use16bpp)
        client = c
        c.onFrame = { bmp ->
            PerfCollector.notifyFrame()
            if (bmp.width != lastGuestW || bmp.height != lastGuestH) {
                val oldW = lastGuestW; val oldH = lastGuestH
                lastGuestW = bmp.width; lastGuestH = bmp.height
                handler.post {
                    // 客机分辨率变化（BIOS 720x400 → 桌面 1024x768）：动态重算适配与朝向
                    val isFirst = oldW == 0 || oldH == 0
                    if (fitMode == ScreenFit.MODE_AUTO) vncView.resetView()
                    if (autoOrient && !isFirst) applyOrientation()
                    refreshPerfText()
                }
                handler.postDelayed({ refreshPerfText() }, 400)
            }
            if (firstFrameAt == 0L) {
                firstFrameAt = System.currentTimeMillis()
                val total = (firstFrameAt - bootStart) / 1000.0
                ui {
                    overlay.visibility = View.GONE
                    Log.i(TAG, "first frame after ${total}s; install ${installMs}ms")
                }
                // 首帧稳定后按真实 guest 尺寸做一次自动横竖屏检测
                handler.postDelayed({ if (autoOrient) applyOrientation() }, 1200)
            }
            // AB-01：setFramebuffer 只做 volatile 引用写 + requestRender（线程安全），
            // 不再每帧 post 到主线程重排性能卡片；卡片由 2s 采样与状态变化刷新。
            vncView.setFramebuffer(bmp)
        }
        c.onState = { st ->
            Log.i(TAG, "rfb state=$st")
            if (st == RfbClient.STATE_DISCONNECTED) {
                handler.post { vncView.setFramebuffer(null) }
            }
        }
        c.onError = { err -> Log.e(TAG, "rfb error=$err") }
        firstFrameAt = 0L
        vncView.attachClient(c)
        c.connect()

        // 自动唤起键盘：接收 guest kbdmon.exe 的 UDP 焦点事件（password/rename）
        if (autoShow == null) {
            autoShow = AutoShowListener(
                onAutoShow = { ui { Log.i(TAG, "ime show (auto password/rename)"); showIme() } },
                onAutoHide = { ui { Log.i(TAG, "ime hide (auto)"); hideIme() } },
                isEligible = {
                    !isFinishing && !isDestroyed && !imeActive && !pcKeyboardActive
                }
            )
        }
        autoShow?.start()

        try { BootService.start(this, "正在连接桌面…") } catch (_: Exception) {}

        vmRunning = true
        PerfCollector.start { snap ->
            if (!vmRunning) return@start
            lastSnapshot = snap
            refreshPerfText()
            try {
                VmState.cpu = snap.cpuPercent; VmState.fps = snap.fps; VmState.phase = "running"
                BootService.updateNotification(this@MainActivity, "CPU ${snap.cpuPercent.toInt()}% · ${snap.fps} FPS · 4 vCPU")
            } catch (_: Exception) {}
        }
    }

    // ---------------------------------------------------------------- 生命周期
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 悬浮按钮/文本框获得焦点时按键交给它们
        if (vncView.visibility == View.VISIBLE && !inputBox.isFocused) {
            val ks = vncView.keyEventToKeysym(event)
            if (ks != 0) {
                if (event.action == KeyEvent.ACTION_DOWN) vncView.sendKeyDown(ks) else if (event.action == KeyEvent.ACTION_UP) vncView.sendKeyUp(ks)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        super.onPause()
        persistDock()
        autoShow?.stop()
        // BUG-10：退后台时两个键盘状态都归零，避免回前台后 isEligible 因残留状态拒绝自动唤起
        imeShowToken++
        imeActive = false
        if (pcKeyboardActive) {
            pcKeyboardActive = false
            try { floatingKeyboard.hide() } catch (_: Exception) {}
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPerfText()
        if (firstFrameAt > 0L) autoShow?.start()
        // P0：从系统「忽略电池优化」设置页返回时回读，确认豁免才落门闩
        if (!promptedIgnoreBattery && KeepAlive.isIgnoringBatteryOptimizations(this)) {
            markBatteryGranted()
        }
        // 合并引导：从系统设置页返回时刷新电池步骤勾选状态
        guideDialog?.refreshBatteryState()
    }

    override fun onDestroy() {
        autoShow?.stop()
        autoShow = null
        handler.removeCallbacksAndMessages(null)
        PerfCollector.stop()
        client?.disconnect()
        vncView.release()
        // v1.28 / N1：WakeLock 归属 QEMU 进程（QemuLauncher.start/watcher 管生死）；
        // Activity 销毁但 VM 后台仍跑时保住锁，仅当 VM 已停才兜底释放。
        if (!QemuLauncher.isRunning()) KeepAlive.release()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }
}

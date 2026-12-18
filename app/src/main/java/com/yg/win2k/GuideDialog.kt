package com.yg.win2k

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 首次启动统一引导：把「电池优化白名单」+「国产 ROM 自启动」合并成一屏步骤卡片。
 * 视觉沿用 FloatingDock / FloatingKeyboard 的玻璃拟态深色圆角风格（纯代码构建，无 XML）。
 *
 * 状态回读：
 *  - 电池：KeepAlive.isIgnoringBatteryOptimizations() 自动回读；点「去设置」进入系统页后，
 *    由 Activity.onResume 调 refreshBatteryState() 刷新勾选。
 *  - 自启动：系统无可靠程序判定，用户点「我知道了」手动勾选。
 *
 * 门闩不在此类写入，统一由 MainActivity 维护：
 *  - battery_prompted / promptedIgnoreBattery 仍“确认豁免才置位”（MainActivity.onResume 已有逻辑）。
 *  - autostart_prompted 在首次展示本引导时置位（MainActivity.showGuideDialog 内处理）。
 */
class GuideDialog(
    private val activity: Activity,
    private val onAutostartAcknowledged: (() -> Unit)? = null,
    private val onClosed: (() -> Unit)? = null
) : Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar) {

    private val guide = AutostartGuide.detect()

    private var batteryStateView: TextView? = null
    private var autostartStateView: TextView? = null
    private var ackButton: TextView? = null
    private var autostartDone = false
    private var closedNotified = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildContent())
        window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val lp: WindowManager.LayoutParams = attributes
            lp.dimAmount = 0.74f
            lp.gravity = Gravity.CENTER
            attributes = lp
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        setCancelable(true)
        refreshBatteryState()
        refreshAutostartState()
    }

    /** 从系统「忽略电池优化」设置页返回后调用，刷新电池步骤勾选状态。 */
    fun refreshBatteryState() {
        val v = batteryStateView ?: return
        val granted = KeepAlive.isIgnoringBatteryOptimizations(context)
        v.text = if (granted) "✓ 已开启 · 已忽略电池优化" else "○ 未开启 · 锁屏后可能被冻结"
        v.setTextColor(if (granted) OK_GREEN else TEXT_DIM)
    }

    private fun refreshAutostartState() {
        val v = autostartStateView ?: return
        v.text = if (autostartDone) "✓ 已确认开启" else "○ 待开启 · 需手动确认并勾选"
        v.setTextColor(if (autostartDone) OK_GREEN else TEXT_DIM)
        ackButton?.apply {
            text = if (autostartDone) "✓ 已确认" else "我知道了"
            background = pill(if (autostartDone) OK_GREEN else CARD_FILL)
            setTextColor(if (autostartDone) Color.WHITE else TEXT_SOFT)
        }
    }

    override fun dismiss() {
        if (!closedNotified) {
            closedNotified = true
            onClosed?.invoke()
        }
        super.dismiss()
    }

    // ----------------------------------------------------------------- 视图构建

    private fun buildContent(): View {
        val scroll = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20f), dp(26f), dp(20f), dp(26f))
            background = roundCard(GLASS_FILL, EDGE, 24f)
        }
        scroll.addView(root, lpFullWidth())

        root.addView(TextView(context).apply {
            text = "首次启动引导"
            textSize = 21f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }, lpFullWidth())

        root.addView(TextView(context).apply {
            text = "两步开启后台常驻，让 Win2000 在锁屏后继续运行"
            textSize = 13f
            setTextColor(TEXT_DIM)
            gravity = Gravity.CENTER
            setPadding(0, dp(6f), 0, dp(18f))
        }, lpFullWidth())

        root.addView(buildStepCard(
            index = "1",
            title = "电池优化白名单",
            desc = "加入白名单后系统 Doze 不会冻结虚拟机，锁屏也能持续运行 QEMU。",
            path = "设置 → 电池 → 电池优化（忽略电池优化）→ 选 Win2000 → 允许",
            stateView = TextView(context).also { batteryStateView = it },
            onAction = {
                val ok = KeepAlive.requestIgnoreBatteryOptimizations(activity)
                if (!ok) Toast.makeText(activity, "未找到电池优化设置页，请按上面路径手动开启", Toast.LENGTH_LONG).show()
            }
        ))

        root.addView(spacer(dp(14f)))

        root.addView(buildStepCard(
            index = "2",
            title = "自启动 · ${guide.rom}",
            desc = "国产 ROM 有独立自启动拦截层，服务被杀后靠它重建，电池白名单管不到。",
            path = guide.path,
            stateView = TextView(context).also { autostartStateView = it },
            ack = true,
            onAction = {
                val ok = AutostartGuide.openSettings(activity, guide)
                if (!ok) Toast.makeText(activity, "未找到自启动设置页，请按上面路径手动开启", Toast.LENGTH_LONG).show()
            },
            onAck = {
                autostartDone = true
                refreshAutostartState()
                onAutostartAcknowledged?.invoke()
            }
        ))

        root.addView(spacer(dp(18f)))

        root.addView(TextView(context).apply {
            text = "完成"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = pill(IOS_BLUE)
            setPadding(0, dp(12f), 0, dp(12f))
            setOnClickListener { dismiss() }
        }, lpFullWidth())

        return scroll
    }

    private fun buildStepCard(
        index: String,
        title: String,
        desc: String,
        path: String,
        stateView: TextView,
        ack: Boolean = false,
        onAction: () -> Unit,
        onAck: (() -> Unit)? = null
    ): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundCard(CARD_FILL, EDGE, 18f)
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
        }

        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(context).apply {
            text = index
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = oval(IOS_BLUE)
        }, LinearLayout.LayoutParams(dp(28f), dp(28f)))
        head.addView(TextView(context).apply {
            text = title
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(10f), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(head, lpFullWidth())

        card.addView(TextView(context).apply {
            text = desc
            textSize = 13f
            setTextColor(TEXT_SOFT)
            setPadding(0, dp(10f), 0, 0)
            setLineSpacing(dp(3f).toFloat(), 1f)
        }, lpFullWidth())

        card.addView(TextView(context).apply {
            text = "开启路径：\n$path"
            textSize = 12f
            setTextColor(TEXT_DIM)
            background = roundCard(PATH_FILL, Color.TRANSPARENT, 12f)
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            setLineSpacing(dp(4f).toFloat(), 1f)
        }, lpFullWidth().apply { topMargin = dp(10f) })

        stateView.apply {
            textSize = 13f
            setPadding(0, dp(12f), 0, 0)
        }
        card.addView(stateView, lpFullWidth())

        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12f), 0, 0)
        }
        if (ack) {
            ackButton = TextView(context).apply {
                text = "我知道了"
                textSize = 13f
                setTextColor(TEXT_SOFT)
                gravity = Gravity.CENTER
                background = pill(CARD_FILL)
                setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
                setOnClickListener { onAck?.invoke() }
            }
            actions.addView(ackButton, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(8f) })
        }
        actions.addView(TextView(context).apply {
            text = "去设置"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = pill(IOS_BLUE)
            setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
            setOnClickListener { onAction() }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        card.addView(actions, lpFullWidth())

        return card
    }

    // ----------------------------------------------------------------- 工具

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics).toInt()

    private fun lpFullWidth() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun spacer(h: Int) = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h)
    }

    private fun roundCard(fill: Int, stroke: Int, radius: Float) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radius).toFloat()
        setColor(fill)
        setStroke(dp(1f), stroke)
    }

    private fun pill(fill: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(12f).toFloat()
        setColor(fill)
        setStroke(dp(1f), EDGE)
    }

    private fun oval(fill: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
    }

    companion object {
        private val IOS_BLUE = Color.rgb(0, 122, 255)
        private val GLASS_FILL = Color.argb(250, 22, 25, 34)
        private val CARD_FILL = Color.argb(46, 255, 255, 255)
        private val PATH_FILL = Color.argb(22, 0, 0, 0)
        private val EDGE = Color.argb(72, 255, 255, 255)
        private val TEXT_SOFT = Color.rgb(244, 247, 252)
        private val TEXT_DIM = Color.argb(210, 214, 222, 236)
        private val OK_GREEN = Color.rgb(76, 217, 100)
    }
}

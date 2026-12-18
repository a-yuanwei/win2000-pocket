package com.yg.win2k

import android.os.SystemClock
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * v1.11：接收 guest 内 kbdmon.exe 发来的 UDP 焦点事件，自动弹出悬浮键盘。
 * 协议：UTF-8 文本 "kind|class"，例如 password|Edit / rename|Edit / edit|Edit / idle|...
 *  - 只对 password 与 rename 自动显示；普通 edit 不显示（地址栏/运行框会打扰）。
 *  - 防抖 300ms；同一焦点只显示一次；键盘已显示不重复。
 *  - 用户手动隐藏后冷却数秒；应用不在前台或 VM 未运行不显示。
 *  - idle 只隐藏"自动弹出"的键盘，不隐藏用户手动打开的。
 */
class AutoShowListener(
    private val onAutoShow: () -> Unit,
    private val onAutoHide: () -> Unit,
    private val isEligible: () -> Boolean,   // 前台 + VM 运行 + 键盘当前不可见
) {
    companion object {
        private const val TAG = "AutoShowUDP"
        const val PORT = 47800
        private const val DEBOUNCE_MS = 300L
        private const val COOLDOWN_MS = 6000L
        private const val IDLE_GRACE_MS = 1200L   // 距上次焦点 1.2s 内的 idle 一律忽略
        private const val IDLE_STREAK_NEED = 3    // 连续 3 次 idle 才真正收起
    }

    @Volatile private var running = false
    private var thread: Thread? = null
    private var socket: DatagramSocket? = null

    private var lastKind = ""
    private var lastKindAt = 0L
    private var lastShownKind = ""
    /** 用户手动隐藏的冷却截止时间（SystemClock.elapsedRealtime()） */
    @Volatile var manualHideUntil = 0L
    /** 最近一次非 idle（password/rename/edit）焦点的时间，用于 idle 宽限：刚Focus过输入框时忽略误报 idle */
    private var lastFocusKindAt = 0L
    /** 连续 idle 计数：guest kbdmon 偶发误报 idle（祖先标题取到桌面），需连续多次才认可 */
    private var idleStreak = 0

    fun start() {
        if (running) return
        running = true
        thread = Thread({
            try {
                val s = DatagramSocket(null)
                s.reuseAddress = true
                s.bind(java.net.InetSocketAddress(InetAddress.getByName("0.0.0.0"), PORT))
                s.soTimeout = 500
                socket = s
                val buf = ByteArray(512)
                Log.i(TAG, "listening on UDP $PORT")
                while (running) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        s.receive(pkt)
                        val msg = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8).trim()
                        handle(msg)
                    } catch (_: SocketTimeoutException) { /* 正常轮询 */ }
                    catch (e: Exception) {
                        if (running) Log.w(TAG, "recv: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "bind failed: ${e.message}")
            } finally {
                socket?.close(); socket = null
            }
        }, "autoshow-udp").also { it.start() }
    }

    fun stop() {
        running = false
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        // v1.28 / N12：等旧线程退出再返回，防快速 pause→resume 时新旧两线程抢 bind 47800，
        // 后者 bind failed 静默导致监听丢失。只加 join，不改 handle 判定逻辑。
        val t = thread
        thread = null
        if (t != null && t.isAlive && t !== Thread.currentThread()) {
            try { t.join(500) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }

    /** 用户手动隐藏键盘时调用：一段时间内不再自动弹出 */
    fun noteManualHide() {
        manualHideUntil = android.os.SystemClock.elapsedRealtime() + COOLDOWN_MS
        lastShownKind = ""
    }

    private fun handle(msg: String) {
        Log.d(TAG, "recv: $msg")
        val parts = msg.split("|", limit = 2)
        val kind = parts.getOrNull(0)?.lowercase() ?: return
        val now = SystemClock.elapsedRealtime()
        if (kind == "idle") {
            // BUG-1 修复：guest kbdmon 偶发误报 idle（祖先标题取到 Program Manager），
            // 与 password 周期重发竞争导致键盘弹-收抖动。两道防线：
            //  ① 距上次真实焦点 < IDLE_GRACE_MS 的 idle 一律忽略（密码框仍有焦点时桌面 idle 是误报）；
            //  ② 必须连续 IDLE_STREAK_NEED 次 idle 才认可收起。
            if (now - lastFocusKindAt < IDLE_GRACE_MS) { idleStreak = 0; return }
            idleStreak++
            if (idleStreak < IDLE_STREAK_NEED) return
            if (lastShownKind.isNotEmpty()) {
                lastShownKind = ""
                idleStreak = 0
                onAutoHide()
            }
            return
        }
        if (kind != "password" && kind != "rename") return
        // 记录真实焦点时间（普通 edit 也算焦点，但不弹键盘）；重置 idle 连续计数
        lastFocusKindAt = now
        idleStreak = 0
        if (now < manualHideUntil) return
        // 防抖：同一 kind 300ms 内只处理一次
        if (kind == lastKind && now - lastKindAt < DEBOUNCE_MS) return
        lastKind = kind; lastKindAt = now
        // 同一焦点只显示一次
        if (kind == lastShownKind) return
        if (!isEligible()) return
        lastShownKind = kind
        onAutoShow()
    }
}

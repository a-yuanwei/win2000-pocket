package com.yg.win2k

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 虚拟机运行状态（由 MainActivity / QEMU 引擎层写入，通知与 UI 只读展示）。
 */
object VmState {
    /** idle / preparing / booting / running / stopping / error */
    @Volatile var phase: String = "idle"
    /** 0..100，启动/解压阶段进度 */
    @Volatile var progress: Int = 0
    @Volatile var cpu: Float = 0f
    @Volatile var fps: Int = 0
    @Volatile var vcpu: Int = 4
    /** 当前展示在通知栏的文本，最后写入者生效 */
    @Volatile var lastNotificationText: String = "正在启动虚拟机…"

    private val refs = AtomicInteger(0)

    /** 引擎持有引用计数，MainActivity 据此决定是否 stopService */
    var refCount: Int
        get() = refs.get()
        set(v) { refs.set(if (v < 0) 0 else v) }

    fun retain(): Int = refs.incrementAndGet()
    fun release(): Int = refs.updateAndGet { if (it > 0) it - 1 else 0 }

    /** 形如 "CPU 59% · 18 FPS · 4 vCPU" */
    fun detailText(): String = "CPU ${cpu.toInt()}% · $fps FPS · $vcpu vCPU"
}

/**
 * 前台保活服务：只维持常驻通知与进程优先级，不解压镜像、不启动 QEMU。
 */
class BootService : Service() {

    private var foregroundStarted = false
    private val bootStarted = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT)?.takeIf { it.isNotBlank() }
            ?: prefs(this).getString(KEY_TEXT, null)
            ?: VmState.lastNotificationText

        VmState.lastNotificationText = text
        val notification = buildNotification(this, text)

        if (!foregroundStarted) {
            try {
                when {
                    Build.VERSION.SDK_INT >= 34 ->
                        startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                    Build.VERSION.SDK_INT >= 29 ->
                        startForeground(NOTIF_ID, notification, 0)
                    else ->
                        startForeground(NOTIF_ID, notification)
                }
                foregroundStarted = true
            } catch (t: Throwable) {
                Log.e(TAG, "startForeground failed", t)
                stopSelf()
                return START_NOT_STICKY
            }
        } else {
            notifyInPlace(this, text)
        }
        if (intent?.action == ACTION_BOOT) {
            startQemuForBoot()
        } else if (intent == null) {
            // P1：START_STICKY 服务被杀重建时 intent=null。若资产就绪且 QEMU 未运行，
            // 主动补拉 VM，避免"通知还在但 5905/47800 无监听"的空壳状态。
            restoreQemuIfNeeded()
        }
        return START_STICKY
    }

    /** P1：sticky 重建后补拉 QEMU；资产未就绪或已在运行则跳过，复用 boot 恢复线程。 */
    private fun restoreQemuIfNeeded() {
        val app = applicationContext
        if (!AssetsInstaller.isReady(app)) {
            Log.i(TAG, "sticky restore skipped: assets not ready")
            return
        }
        if (QemuLauncher.isRunning() || QemuLauncher.isStarting()) {
            // F3：其他组件已在启动中时跳过，避免二次 start 触发 killStray 杀掉刚起的 QEMU
            Log.i(TAG, "sticky restore skipped: qemu running or starting")
            return
        }
        // v1.28 / N3：有待决策的恢复快照时不补拉——留待用户打开 app 在恢复框决定，
        // 否则 sticky 先拉起 QEMU，用户点恢复就会覆盖运行中的磁盘。
        val pending = try {
            getSharedPreferences("win2k", Context.MODE_PRIVATE)
                .getBoolean("snapshot_pending", false)
        } catch (_: Throwable) { false }
        if (pending) {
            Log.i(TAG, "sticky restore skipped: snapshot pending, waiting for user decision")
            return
        }
        Log.i(TAG, "sticky restore: restarting QEMU")
        startQemuForBoot("服务恢复")
    }

    /** 后台线程恢复 QEMU，避免阻塞主线程与前台服务启动 */
    private fun startQemuForBoot(label: String = "开机恢复") {
        if (!bootStarted.compareAndSet(false, true)) return
        val app = applicationContext
        Thread({
            try {
                KeepAlive.acquire(app)
                if (QemuLauncher.isRunning() || QemuLauncher.isStarting()) {
                    notifyInPlace(app, "$label：虚拟机已在运行/启动中")
                    return@Thread
                }
                notifyInPlace(app, "$label：正在启动 QEMU…")
                val ok = QemuLauncher.start(app)
                notifyInPlace(app, if (ok) "${label}完成：点开应用连接桌面" else
                    "${label}失败：${QemuLauncher.lastError ?: "未知原因"}")
            } catch (t: Throwable) {
                Log.w(TAG, "boot restore failed", t)
                notifyInPlace(app, "${label}失败：${t.message}")
            } finally {
                bootStarted.set(false)
            }
        }, "vm-boot-restore").start()
    }

    override fun onDestroy() {
        foregroundStarted = false
        // v1.28 / N1：WakeLock 归属 QEMU 进程；服务销毁时 VM 已停则兜底释放（幂等），
        // VM 仍在跑则保住锁，避免 Activity/Service 生命周期误放后台 VM 的锁。
        if (!QemuLauncher.isRunning()) KeepAlive.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "BootService"

        const val ACTION_BOOT = "com.yg.win2k.action.BOOT_RESTORE"
        const val ACTION_NORMAL = "com.yg.win2k.action.NORMAL"
        const val CHANNEL_ID = "vm"
        const val NOTIF_ID = 2000
        const val EXTRA_TEXT = "text"
        private const val PREFS = "vm_notify"
        private const val KEY_TEXT = "text"
        private const val TITLE = "Win2000 运行中"
        private const val DEFAULT_TEXT = "正在启动虚拟机…"

        @Volatile
        var latestText: String = DEFAULT_TEXT
            private set

        /** 供 MainActivity 调用：拉起前台服务（可选带首条文本） */
        @JvmStatic
        @JvmOverloads
        fun start(context: Context, text: String? = null) {
            val intent = Intent(context, BootService::class.java)
            intent.action = ACTION_NORMAL
            if (!text.isNullOrBlank()) intent.putExtra(EXTRA_TEXT, text)
            context.startForegroundService(intent)
        }

        /** 开机恢复入口：前台服务 + 后台拉起 QEMU */
        @JvmStatic
        fun startBoot(context: Context) {
            val intent = Intent(context, BootService::class.java)
            intent.action = ACTION_BOOT
            intent.putExtra(EXTRA_TEXT, "开机恢复：正在启动虚拟机…")
            context.startForegroundService(intent)
        }

        /** 原地更新通知（NotificationManager.notify，不重新 startForeground） */
        @JvmStatic
        fun updateNotification(context: Context, text: String) {
            val app = context.applicationContext
            val changed = latestText != text
            latestText = text
            VmState.lastNotificationText = text
            // AB-09：文本未变不写 prefs（避免每 2s 一次磁盘写入）；通知仍照常刷新
            if (changed || prefs(app).getString(KEY_TEXT, null) != text) {
                prefs(app).edit().putString(KEY_TEXT, text).apply()
            }
            ensureChannel(app)
            try {
                val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, buildNotification(app, text))
            } catch (t: Throwable) {
                Log.w(TAG, "updateNotification failed", t)
            }
        }

        /** 用 VmState 当前指标拼一条进度通知 */
        @JvmStatic
        fun updateFromState(context: Context) {
            updateNotification(context, VmState.detailText())
        }

        private fun notifyInPlace(context: Context, text: String) {
            val app = context.applicationContext
            latestText = text
            prefs(app).edit().putString(KEY_TEXT, text).apply()
            try {
                val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, buildNotification(app, text))
            } catch (t: Throwable) {
                Log.w(TAG, "notifyInPlace failed", t)
            }
        }

        private fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        @JvmStatic
        fun ensureChannel(context: Context) {
            val app = context.applicationContext
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "虚拟机运行状态",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Win2000 虚拟机运行时的常驻状态通知"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }

        @JvmStatic
        fun buildNotification(context: Context, text: String): Notification {
            val app = context.applicationContext
            ensureChannel(app)
            val launch = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setClassName(app.packageName, app.packageName + ".MainActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val pi = PendingIntent.getActivity(
                app,
                0,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            return Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(TITLE)
                .setContentText(text)
                .setTicker(null)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setAutoCancel(false)
                .setShowWhen(false)
                .setLocalOnly(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(pi)
                .build()
        }
    }
}

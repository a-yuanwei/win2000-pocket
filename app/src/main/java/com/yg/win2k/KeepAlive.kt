package com.yg.win2k

import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

/**
 * 后台保活集合：
 *  - PARTIAL_WAKE_LOCK：锁屏后 CPU 继续跑 TCG（屏幕可熄）。
 *  - WifiLock（LOW_LATENCY）：保持 Wi-Fi 射频活跃（VNC 走 loopback 但保留网络栈状态）。
 *  - 电池优化白名单：系统 Doze 下不被冻结（需要用户在系统弹窗确认）。
 * 配合 BootService 前台常驻通知（specialUse）与 START_STICKY 使用。
 */
object KeepAlive {
    private const val TAG = "KeepAlive"

    @Volatile private var wakeLock: PowerManager.WakeLock? = null

    fun acquire(context: Context) {
        val app = context.applicationContext
        try {
            if (wakeLock == null) {
                val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "win2k:vm").apply {
                    setReferenceCounted(false)
                    acquire()
                }
                Log.i(TAG, "PARTIAL_WAKE_LOCK acquired")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "wakeLock failed", t)
        }
    }

    fun release() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
        wakeLock = null
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Throwable) { false }
    }

    /** 申请进入电池优化白名单（系统弹窗）。返回是否成功拉起设置页。 */
    fun requestIgnoreBatteryOptimizations(context: Context): Boolean {
        return try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = android.net.Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (t: Throwable) {
            try {
                val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            } catch (_: Throwable) { false }
        }
    }
}

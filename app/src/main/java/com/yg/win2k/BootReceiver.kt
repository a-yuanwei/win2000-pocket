package com.yg.win2k

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 开机恢复：收到 BOOT_COMPLETED 后拉起前台服务，由服务在后台线程把 QEMU 虚拟机恢复起来。
 * 应用首次打开时直接连接已运行的 QEMU，不重复启动。
 */
class BootReceiver : BroadcastReceiver() {
    companion object { private const val TAG = "BootReceiver" }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON") return
        try {
            // 运行时与磁盘没准备好就不折腾，等用户首次打开应用
            if (!AssetsInstaller.isReady(context)) {
                Log.i(TAG, "boot restore skipped: assets not ready")
                return
            }
            BootService.startBoot(context.applicationContext)
            Log.i(TAG, "boot restore requested by $action")
        } catch (t: Throwable) {
            Log.w(TAG, "boot restore failed to start service", t)
        }
    }
}

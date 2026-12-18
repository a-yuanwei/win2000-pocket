package com.yg.win2k

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/**
 * v1.28 双方案启动器（D1）：两种 QEMU 运行档位。
 * - PERFORMANCE：高配机，4 vCPU / 512M / tb-size 512 / 大核动态绑核；
 * - COMPAT：低配或兼容性优先，2 vCPU / 保守绑核 / tb-size 256。
 * 只影响 QemuLauncher 的 smp / 绑核 / tb-size / memory 四项；资产、磁盘、网络配置一律不动。
 */
enum class Profile {
    PERFORMANCE, COMPAT;

    companion object {
        const val KEY_VM_PROFILE = "vm_profile"

        /**
         * 设备能力探测：arm64 且 ≥8 核 且 Android ≥12(SDK31) 且 RAM ≥7GB 且非低内存设备 → PERFORMANCE，
         * 否则 COMPAT；任何异常一律 COMPAT（保守）。
         * v1.29 / 2a：新增 isLowRamDevice 强制 COMPAT（API 26+ 可用，minSdk=26 安全）。
         */
        @JvmStatic
        fun detectDefaults(context: Context): Profile = try {
            val isArm64 = try {
                Build.SUPPORTED_ABIS.firstOrNull()?.contains("arm64") == true
            } catch (_: Throwable) { false }
            val enoughCores = Runtime.getRuntime().availableProcessors() >= 8
            val newEnough = Build.VERSION.SDK_INT >= 31
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val lowRam = isLowRam(context)  // v1.29 / 2a：低内存设备直接判 COMPAT
            val memInfo = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
            val enoughRam = memInfo.totalMem >= 7L * 1024 * 1024 * 1024
            if (!lowRam && isArm64 && enoughCores && newEnough && enoughRam) PERFORMANCE else COMPAT
        } catch (_: Throwable) {
            COMPAT
        }

        /** v1.29 / 2b：是否低内存设备（ActivityManager.isLowRamDevice，API 26+）。异常按 false（不误伤）。 */
        @JvmStatic
        fun isLowRam(context: Context): Boolean = try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.isLowRamDevice == true
        } catch (_: Throwable) {
            false
        }
    }
}

/** v1.28 / D1：Profile 的持久化读写。get 返回 null 表示用户尚未选择（首次启动需弹选择卡）。 */
object ProfileStore {
    @JvmStatic
    fun get(context: Context): Profile? {
        val v = try {
            context.getSharedPreferences("win2k", Context.MODE_PRIVATE)
                .getString(Profile.KEY_VM_PROFILE, null)
        } catch (_: Throwable) { null }
        return v?.let { name ->
            try { Profile.valueOf(name) } catch (_: Throwable) { null }
        }
    }

    @JvmStatic
    fun save(context: Context, profile: Profile) {
        try {
            context.getSharedPreferences("win2k", Context.MODE_PRIVATE)
                .edit().putString(Profile.KEY_VM_PROFILE, profile.name).apply()
        } catch (_: Throwable) {}
    }
}

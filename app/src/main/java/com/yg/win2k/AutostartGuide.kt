package com.yg.win2k

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * 国产 ROM「自启动 / 关联启动」引导。
 *
 * 背景：MIUI/ColorOS 等有独立的自启动拦截层，电池优化白名单管不到；
 * 即使 startForeground + START_STICKY，服务被杀后也会被 AutoStartManagerService 拒绝重建
 * （实测日志：MIUILOG- Reject RestartService service :ComponentInfo{com.yg.win2k/com.yg.win2k.BootService}）。
 * 本类只负责：识别 ROM → 给出该 ROM 的具体开启路径 → 尽力跳转厂商设置页，
 * 跳不了就返回 false，由调用方展示路径让用户手动找（优雅降级，不抛异常）。
 */
object AutostartGuide {

    data class Guide(
        /** ROM 显示名 */
        val rom: String,
        /** 给用户在弹窗里看的具体开启路径文案 */
        val path: String,
        /** 厂商自启动设置页候选组件（按序尝试，第一个能解析的胜出） */
        val attempts: List<Intent>
    )

    /** 反射读系统属性，避开 hide API 编译依赖；读不到返回空串。 */
    private fun prop(key: String): String = try {
        val c = Class.forName("android.os.SystemProperties")
        val m = c.getDeclaredMethod("get", String::class.java)
        m.isAccessible = true
        (m.invoke(null, key) as? String) ?: ""
    } catch (_: Throwable) {
        ""
    }

    private fun component(pkg: String, cls: String): Intent =
        Intent().setClassName(pkg, cls).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** 检测当前 ROM，返回对应引导。判定顺序：属性优先，manufacturer 兜底。 */
    fun detect(): Guide {
        val man = (Build.MANUFACTURER ?: "").lowercase()
        val brand = (Build.BRAND ?: "").lowercase()
        val miui = prop("ro.miui.ui.version.name").isNotBlank() ||
                prop("ro.mi.os.version.name").isNotBlank() ||
                man.contains("xiaomi") || man.contains("redmi") || brand.contains("redmi") ||
                man.contains("poco")
        val coloros = prop("ro.build.version.opporom").isNotBlank() ||
                prop("persist.sys.coloros.version").isNotBlank() ||
                man.contains("oppo") || man.contains("oneplus") || brand.contains("oneplus")
        val vivo = man.contains("vivo") || brand.contains("vivo") || prop("ro.vivo.os.version").isNotBlank()
        val huawei = man.contains("huawei") || man.contains("honor") || brand.contains("honor") ||
                prop("ro.build.version.emui").isNotBlank()

        return when {
            miui -> Guide(
                "小米 MIUI / HyperOS",
                "设置 → 应用设置 → 应用管理 → Win2000 → 自启动：开启\n" +
                        "或：安全中心 → 应用管理 → 自启动管理 → Win2000：允许\n" +
                        "（MIUI 会拦截服务被杀后的 sticky 重建，必须开这里）",
                listOf(
                    component("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                    component("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagerActivity")
                )
            )
            coloros -> Guide(
                "OPPO / 一加 ColorOS",
                "设置 → 应用 → 应用管理 → Win2000 → 允许自动启动 / 允许后台运行\n" +
                        "或：设置 → 电池 → 更多电池设置 → 高耗电应用 → Win2000：允许后台运行",
                listOf(
                    component("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                    component("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
                    component("com.oplus.safecenter", "com.oplus.safecenter.startup.StartupAppListActivity")
                )
            )
            vivo -> Guide(
                "vivo OriginOS / Funtouch OS",
                "设置 → 应用与权限 → 权限管理 → 自启动 → Win2000：允许\n" +
                        "或：i管家 → 权限管理 → 自启动管理 → Win2000：允许",
                listOf(
                    component("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")
                )
            )
            huawei -> Guide(
                "华为 EMUI / 荣耀 MagicOS",
                "设置 → 应用 → 应用服务 → 自启动管理 → Win2000：允许\n" +
                        "或：手机管家 → 权限隐私 → 自启动管理 → Win2000：允许",
                listOf(
                    component("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                    component("com.huawei.systemmanager", "com.huawei.systemmanager.comm.manager.startup.StartupNormalAppListActivity")
                )
            )
            else -> Guide(
                "通用 Android（${Build.MANUFACTURER}）",
                "设置 → 应用 → Win2000 → 自启动 / 后台运行：允许\n" +
                        "（不同机型名称不同，在应用详情里找「自启动」「后台运行」「允许后台高耗电」类开关）",
                emptyList()
            )
        }
    }

    /** 应用详情设置页：所有 ROM 的通用兜底目标。 */
    private fun appDetails(): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:com.yg.win2k"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * 尽力跳转：先试厂商自启动页候选，最后回退应用详情页。
     * 返回 true 表示确实拉起了某个设置页；false 表示都解析不到，调用方应展示路径让用户手动找。
     * 全过程吞异常，绝不因跳转失败崩溃。
     */
    fun openSettings(context: Context, guide: Guide): Boolean {
        for (intent in guide.attempts + appDetails()) {
            try {
                if (context.packageManager.resolveActivity(intent, 0) != null) {
                    context.startActivity(intent)
                    return true
                }
            } catch (_: Throwable) {
                // 单个候选失败继续试下一个
            }
        }
        return false
    }
}

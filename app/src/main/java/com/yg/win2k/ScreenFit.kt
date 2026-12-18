package com.yg.win2k

import kotlin.math.max
import kotlin.math.min

/**
 * 屏幕适配纯计算：根据 view 尺寸、guest 帧缓冲尺寸与适配方案给出缩放/偏移与占屏率。
 * 全部使用物理 px，不掺 dp。
 *
 * 方案：
 *  - AUTO（全自动）：完整等比显示整个桌面（不裁切），并且若「铺满」裁切不超过 10%（屏幕与
 *    客机比例接近）才自动铺满；缩放/平移由上层复位。
 *  - FIT ：完整等比居中（可能留黑边）。
 *  - FILL：铺满屏幕（cover），超出部分靠双指平移查看。
 *
 * 横竖屏：用同一套计算分别求横屏/竖屏下的占屏率，自动取更大的那个。
 */
object ScreenFit {
    const val MODE_AUTO = 0
    const val MODE_FIT = 1
    const val MODE_FILL = 2

    /** 全自动：铺满裁切超过该比例就不铺满，改用完整等比 */
    private const val AUTO_MAX_CROP = 0.12f

    data class Result(
        val scale: Float,
        val ox: Float,
        val oy: Float,
        /** 客机画面实际覆盖屏幕的面积比例 0..1（考虑平移后真正落在屏内的部分） */
        val usage: Float,
        /** 当前是否采用「铺满」 */
        val covered: Boolean,
        /** 客机画面中仍可见的部分占整个 guest 的比例 0..1 */
        val visible: Float = 1f
    )

    fun compute(
        vw: Int, vh: Int, gw: Int, gh: Int,
        mode: Int, zoom: Float = 1f, panX: Float = 0f, panY: Float = 0f
    ): Result {
        if (vw <= 0 || vh <= 0 || gw <= 0 || gh <= 0) {
            return Result(1f, 0f, 0f, 0f, false)
        }
        val fit = min(vw.toFloat() / gw, vh.toFloat() / gh)
        val cover = max(vw.toFloat() / gw, vh.toFloat() / gh)
        val useCover = when (mode) {
            MODE_FILL -> true
            MODE_FIT -> false
            else -> {
                // 全自动：优先完整显示桌面；只有在铺满造成的裁切 <= 12%（长宽比接近）时才铺满，
                // 避免 4:3 的 Win2000 桌面在 2:1 手机上被裁掉三分之一。
                val cropW = 1f - (vw / cover) / gw
                val cropH = 1f - (vh / cover) / gh
                max(cropW, cropH) <= AUTO_MAX_CROP
            }
        }
        val base = if (useCover) cover else fit
        val sc = base * zoom
        val ox = (vw - gw * sc) / 2f + panX
        val oy = (vh - gh * sc) / 2f + panY
        // 画面矩形与屏幕矩形求交，得到真正可见的屏幕面积与 guest 可见比例
        val drw = gw * sc
        val drh = gh * sc
        val x0 = maxOf(0f, ox)
        val x1 = minOf(vw.toFloat(), ox + drw)
        val y0 = maxOf(0f, oy)
        val y1 = minOf(vh.toFloat(), oy + drh)
        val visW = (x1 - x0).coerceAtLeast(0f)
        val visH = (y1 - y0).coerceAtLeast(0f)
        val usage = if (vw > 0 && vh > 0) (visW * visH) / (vw.toFloat() * vh) else 0f
        val visible = if (drw > 0f && drh > 0f) (visW * visH) / (drw * drh) else 0f
        return Result(sc, ox, oy, usage.coerceIn(0f, 1f), useCover, visible.coerceIn(0f, 1f))
    }

    /**
     * 全自动朝向：拿当前屏幕的「横/竖」两种布局比较占屏率，选更大的。
     * 相等时保持当前方向。
     */
    fun preferLandscape(widthPx: Int, heightPx: Int, gw: Int, gh: Int, mode: Int): Boolean {
        if (widthPx <= 0 || heightPx <= 0 || gw <= 0 || gh <= 0) return true
        val longSide = max(widthPx, heightPx)
        val shortSide = min(widthPx, heightPx)
        // 用「完整等比」比较两个朝向的占屏率，保证朝向判断稳定（铺满在两边都是满屏）。
        val land = compute(longSide, shortSide, gw, gh, MODE_FIT).usage
        val port = compute(shortSide, longSide, gw, gh, MODE_FIT).usage
        return land >= port
    }

    fun modeName(mode: Int): String = when (mode) {
        MODE_FIT -> "等比"
        MODE_FILL -> "铺满"
        else -> "全自动"
    }
}

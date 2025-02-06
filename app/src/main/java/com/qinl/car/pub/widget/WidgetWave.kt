package com.qinl.car.pub.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import kotlin.math.PI
import kotlin.math.sin

/**
 * ★★★ 3.24.22（用户 2026-11-17）：
 * 「这个卡片 左侧翼的这个类似四边形的方框里面 做电量的水波纹显示，
 *   右边做流量的水波纹填充显示 或者车内温度水波纹填充显示」
 *
 * 桌面小组件跑在 RemoteViews 里 —— **不能自定义 View、不能跑动画**，
 * 所以水波纹只能是"每次刷新重画一张静态水位位图"，用 `setImageViewBitmap` 打进去。
 *
 * 做法：
 *   ① 用与 `widget_data_frame_left/right.xml` **逐点相同**的轮廓做 clipPath ——
 *      水只在这个斜角四边形内部，框外的斜切区域保持透明，露出卡片底色和框线；
 *   ② clip 之内按百分比从底往上填一条竖向渐变，顶端画一条正弦波；
 *   ③ 位图按 vector 的 220×280 用户坐标作图，再由 ImageView `fitXY` 缩到实际尺寸
 *      —— 翼框宽高比与 viewport 一致（79.1:100），拉伸看不出形变。
 *
 * 为什么不推进相位做"流动"：RemoteViews 只在刷新时重画一次，相位一变只是水位线
 * 无缘无故抖一下，像读数在跳。固定波峰，读数是主角。
 * 真正的水位变化（电量掉 1%、车内温度变 1℃）自然会推动水面上/下。
 */
internal object WidgetWave {

    /** 与 vector 的 viewport 一致 —— 下面所有坐标都用这套单位。 */
    private const val VW = 220f
    private const val VH = 280f

    /** 波峰振幅（用户坐标单位）。7/280 ≈ 2.5% 高度，肉眼看得见、又不吃掉读数区。 */
    private const val AMP = 7f

    /** 满水位时距顶留的空隙，避免水贴着框线上沿显得"溢出"。 */
    private const val TOP_PAD = 10f

    /** 一个横向宽度里放几个波：1.6 个 —— 整数个会让波峰正好卡在框边，看着像缺口。 */
    private const val CYCLES = 1.6

    /** 左翼轮廓（与 widget_data_frame_left.xml 的 pathData 同点）。 */
    private fun pathLeft(): Path = Path().apply {
        moveTo(14f, 2f)
        lineTo(77f, 2f)
        quadTo(89f, 2f, 97.5f, 10.5f)
        lineTo(209.5f, 121.5f)
        quadTo(218f, 130f, 218f, 142f)
        lineTo(218f, 266f)
        quadTo(218f, 278f, 206f, 278f)
        lineTo(146f, 278f)
        quadTo(134f, 278f, 124.4f, 270.8f)
        lineTo(11.6f, 185.2f)
        quadTo(2f, 178f, 2f, 166f)
        lineTo(2f, 14f)
        quadTo(2f, 2f, 14f, 2f)
        close()
    }

    /** 右翼轮廓（与 widget_data_frame_right.xml 的 pathData 同点，左右镜像）。 */
    private fun pathRight(): Path = Path().apply {
        moveTo(206f, 2f)
        lineTo(143f, 2f)
        quadTo(131f, 2f, 122.5f, 10.5f)
        lineTo(10.5f, 121.5f)
        quadTo(2f, 130f, 2f, 142f)
        lineTo(2f, 266f)
        quadTo(2f, 278f, 14f, 278f)
        lineTo(74f, 278f)
        quadTo(86f, 278f, 95.6f, 270.8f)
        lineTo(208.4f, 185.2f)
        quadTo(218f, 178f, 218f, 166f)
        lineTo(218f, 14f)
        quadTo(218f, 2f, 206f, 2f)
        close()
    }

    /**
     * 生成一张水位位图。
     *
     * @param left true = 左翼轮廓，false = 右翼轮廓
     * @param pct 水位 0~100（0 = 空框只画一道贴底的水面，100 = 满）
     * @param colorTop 水面上沿色（带 alpha）
     * @param colorBottom 水底色（带 alpha）
     * @param w 位图宽（px，建议 ≤160 —— 见下面内存说明）
     * @param h 位图高（px）
     */
    fun make(
        left: Boolean, pct: Int,
        colorTop: Int, colorBottom: Int,
        w: Int, h: Int,
    ): Bitmap? {
        if (w <= 0 || h <= 0) return null
        /* ⚠ 尺寸必须小：RemoteViews 走 Binder，单个事务上限 1MB。
           两翼各 128×224×4B ≈ 115KB，加上背景图/图标仍有富余。
           再大（比如按 density 真像素生成）就可能在低端机上整张卡静默不更新。 */
        val bmp = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            return null
        }
        val c = Canvas(bmp)
        try {
            c.scale(w / VW, h / VH)
            val outline = if (left) pathLeft() else pathRight()

            c.save()
            c.clipPath(outline)

            // 水位纵坐标：pct=0 → 贴底，pct=100 → 顶到 TOP_PAD
            val p = pct.coerceIn(0, 100) / 100f
            val surface = VH - (VH - TOP_PAD) * p

            // 水面曲线（从底边包上来，形成一块"水"）
            val water = Path().apply {
                moveTo(-AMP, VH)
                lineTo(-AMP, surface)
                var x = -AMP
                while (x <= VW + AMP) {
                    val y = surface + sin((x / VW) * CYCLES * 2.0 * PI).toFloat() * AMP
                    lineTo(x, y)
                    x += 2f
                }
                lineTo(VW + AMP, VH)
                close()
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.shader = LinearGradient(
                0f, surface, 0f, VH,
                colorTop, colorBottom, Shader.TileMode.CLAMP,
            )
            c.drawPath(water, paint)

            /* 水面一条亮线：没有它，低不透明度的水在深色框里几乎看不出"有水"。
               颜色直接取 colorTop 去掉大半透明度（阿尔法提到 0xC0）。 */
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.2f
            paint.color = (colorTop and 0x00FFFFFF) or (0xC0 shl 24)
            c.drawPath(water, paint)

            c.restore()
        } catch (_: Throwable) {
            // 画崩了就返回原图（全透明）—— 卡片其他部分照常显示，不连坐
        }
        return bmp
    }

    /* ── 配色（3.24.22 定稿）──────────────────────────────────────────────
       电量：青绿（与霓虹主题同族，不抢读数的白字）
       温度：暖橙（冷→暖的直觉色，和青绿左右一眼能分开） */
    /** 电量上沿（半透明青绿） */
    const val C_BATT_TOP = 0x7A5FF7DC
    /** 电量底部（更淡，避免压住数字） */
    const val C_BATT_BOT = 0x2E1FA88E
    /** 温度上沿（半透明暖橙） */
    const val C_TEMP_TOP = 0x7AFFB05A
    /** 温度底部 */
    const val C_TEMP_BOT = 0x2EE05A1E
}

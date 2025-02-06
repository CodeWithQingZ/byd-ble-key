package com.qinl.car.pub.widget

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * ★★★ 3.23.70：**桌面卡片离线预览**。
 *
 * 桌面小组件走的是 RemoteViews（跨进程给 launcher 渲染），WebView 那套预览完全用不上，
 * 只能靠真机加卡片看 —— 加一次、删一次、截图、再改，一轮好几分钟。
 * 这个 Activity 在本进程里 inflate **同一份** layout、填**同一份** [CarWidgetProvider.snap] 数据，
 * 直接铺在屏幕上看，改完编译装上就能截图对比，不用碰桌面。
 *
 * 用法（adb，模拟器/真机都行）：
 * ```
 * adb shell am start -n com.qinl.car.pub/.widget.WidgetPreviewActivity --es mode all
 * adb shell am start -n com.qinl.car.pub/.widget.WidgetPreviewActivity --es mode 8key
 * adb shell am start -n com.qinl.car.pub/.widget.WidgetPreviewActivity --es style all
 * adb shell am start -n com.qinl.car.pub/.widget.WidgetPreviewActivity --es mode 8key --es style cls
 * adb shell am start -n com.qinl.car.pub/.widget.WidgetPreviewActivity --es mode detail \
 *     --es slots "smart_lock,smart_ac,near_unlock_toggle,bg_toggle" --es states both
 * ```
 * `mode` 支持 `all`（三套竖排对比）/ `detail` / `simple` / `8key`；
 * `style` 支持 `all`（经典 + 霓虹各一套）/ `cls`（经典）/ `neon`（霓虹）；不给就用当前设置。
 *
 * ★ 3.23.74 新增两个参数，专门用来验「按钮两态图标」：
 *   · `slots`  = 逗号分隔的功能 id，临时换掉四个键位（渲染完整段还原）；
 *   · `states` = `both` 时同一套卡片连画两遍：一遍「锁车 / 空调开 / 开关全开」，
 *                一遍「解锁 / 空调关 / 开关全关」，两态并排一眼对比。
 *
 * ⚠ 只读：预览不挂点击、不改任何设置（临时切的 mode/style/slots 在渲染完会还原）。
 */
class WidgetPreviewActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val modeArg = intent.getStringExtra("mode")?.trim()?.lowercase()
        val styleArg = intent.getStringExtra("style")?.trim()?.lowercase()
        val slotsArg = intent.getStringExtra("slots")?.trim()
        val statesArg = intent.getStringExtra("states")?.trim()?.lowercase()
        /** 两态对照：同一版式连画「全开/已锁」与「全关/未锁」两帧 */
        val pairStates = statesArg == "both" || statesArg == "1" || statesArg == "pair"
        val wDip = intent.getIntExtra("w", 320)
        val oldMode = try { WidgetCfg.mode(this) } catch (_: Throwable) { WidgetCfg.MODE_DETAIL }
        val oldStyle = try { WidgetCfg.style(this) } catch (_: Throwable) { WidgetCfg.STYLE_NEON }
        // ★ 3.24.01：存**原始 CSV**，退出时原样写回。
        //   旧写法存的是 slotIds(this)（只有"当前版式"那么多项），退出时再逐项 setSlot
        //   写回 —— 在 4 键版下预览一次，8 键版配好的第 5~8 项就没了。
        val oldSlotsRaw = try { WidgetCfg.rawSlots(this) } catch (_: Throwable) { "" }
        if (!slotsArg.isNullOrEmpty()) {
            slotsArg.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                .forEachIndexed { i, id -> try { WidgetCfg.setSlot(this, i, id) } catch (_: Throwable) {} }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#141821"))
            setPadding(dp(12), dp(26), dp(12), dp(20))
        }

        val modes = when (modeArg) {
            null, "", "all" -> listOf(WidgetCfg.MODE_DETAIL, WidgetCfg.MODE_SIMPLE, WidgetCfg.MODE_8KEY)
            "detail" -> listOf(WidgetCfg.MODE_DETAIL)
            "simple" -> listOf(WidgetCfg.MODE_SIMPLE)
            "8key", "8" -> listOf(WidgetCfg.MODE_8KEY)
            else -> listOf(WidgetCfg.MODE_DETAIL)
        }

        /* ★ 3.23.73：风格也支持对照 —— 两套皮肤必须"并排看"才能判断哪套是用户要的。
           不给 style 参数就只画当前设置的那套（默认霓虹）。 */
        val styles = when (styleArg) {
            "cls", "classic", "old" -> listOf(WidgetCfg.STYLE_CLASSIC)
            "neon", "new" -> listOf(WidgetCfg.STYLE_NEON)
            "all" -> listOf(WidgetCfg.STYLE_CLASSIC, WidgetCfg.STYLE_NEON)
            else -> listOf(if (oldStyle == WidgetCfg.STYLE_CLASSIC) WidgetCfg.STYLE_CLASSIC else WidgetCfg.STYLE_NEON)
        }

        for (st in styles) {
            try { WidgetCfg.setStyle(this, st) } catch (_: Throwable) {}

            root.addView(TextView(this).apply {
                text = if (st == WidgetCfg.STYLE_CLASSIC) "═══ 经典风格（我们自己做的） ═══"
                       else "═══ 霓虹风格（V8.10 皮肤） ═══"
                setTextColor(Color.parseColor("#5FE8D2"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(18), 0, dp(2))
            })

            for (m in modes) {
                try { WidgetCfg.setMode(this, m) } catch (_: Throwable) {}

                val name = when (m) {
                    WidgetCfg.MODE_SIMPLE -> "简约版 4×2"
                    WidgetCfg.MODE_8KEY -> "8 键版 4×3"
                    else -> "详情版 4×2"
                }
                // ★ 2026-11-20：默认卡片改回 4×2（car_widget_info 148dp，桌面约 145~160），
                //   简约/详情版预览按 168 画；8 键版要 4×3 才装得下，仍按 208 画。
                val hDip = if (m == WidgetCfg.MODE_8KEY) 208 else 168

                /* ★ 3.23.74：两态对照 —— 同一份 layout 连画两遍，
                   一遍「已锁车 / 空调开 / 开关全开」，一遍「未上锁 / 空调关 / 开关全关」。
                   生产链路上 PreviewForce 恒为 null，只有这里会塞值。 */
                val frames: List<Boolean?> = if (pairStates) listOf(true, false) else listOf(null)
                for (forced in frames) {
                    WidgetPreviewForce.locked = forced
                    WidgetPreviewForce.airOn = forced
                    WidgetPreviewForce.toggleOn = forced

                    val sTag = when (forced) {
                        true -> "   ▶ 锁车 / 空调开 / 开关全开"
                        false -> "   ▶ 解锁 / 空调关 / 开关全关"
                        null -> ""
                    }
                    root.addView(TextView(this).apply {
                        text = "$name    ${wDip}×$hDip dp$sTag"
                        setTextColor(Color.parseColor(if (forced == null) "#8FA3BF" else "#5FE8D2"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setPadding(dp(2), dp(12), 0, dp(6))
                    })

                    val box = FrameLayout(this)
                    val v = try { CarWidgetProvider.previewView(this, wDip, hDip) } catch (t: Throwable) { null }
                    if (v != null) {
                        box.addView(v, FrameLayout.LayoutParams(dp(wDip), dp(hDip)))
                    } else {
                        box.addView(TextView(this).apply {
                            text = "预览失败（previewView 返回 null）"
                            setTextColor(Color.parseColor("#FF6B6B"))
                        })
                    }
                    root.addView(box, LinearLayout.LayoutParams(dp(wDip), dp(hDip)))

                    // 渲染是同步的，画完立刻清空，免得影响下一帧
                    WidgetPreviewForce.locked = null
                    WidgetPreviewForce.airOn = null
                    WidgetPreviewForce.toggleOn = null
                }
            }
        }

        try { WidgetCfg.setMode(this, oldMode) } catch (_: Throwable) {}
        try { WidgetCfg.setStyle(this, oldStyle) } catch (_: Throwable) {}
        try { WidgetCfg.setSlotsRaw(this, oldSlotsRaw) } catch (_: Throwable) {}
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}

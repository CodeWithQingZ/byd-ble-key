package com.qinl.car.pub.widget

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.qinl.car.pub.R
import com.qinl.car.pub.ThemeManager
import java.io.File
import java.io.FileOutputStream

/**
 * ★★★ 2026-10-16（用户：「再搞一个安卓卡片，卡片背景要能自定义替换」）★★★
 * 桌面小组件设置页 —— 由小组件右上角设置钮（CarWidgetProvider.settingsPi）拉起，
 * App 主体不必在运行。
 *
 * 三项设置：
 *   ⓪ 小组件实时预览（顶部 [R.id.wsPreviewBox]）—— 用 [CarWidgetProvider.previewView]
 *      （RemoteViews 真布局 apply）渲染，与桌面**同源**：改背景 / 改功能 / 拖滑条即所见即所得
 *      （预览内按钮不挂点击，防在设置页误触控车）；
 *   ① 卡片背景（用户本条需求）——
 *      ⓵ **选择图片**：系统相册选择器（[Intent.ACTION_GET_CONTENT]，不走任何存储权限）→
 *        当场 decode 成**卡片尺寸的小图**（≤[BG_MAX_W]px 宽）→ 裁 20dp 圆角 → PNG 落盘到
 *        App 私有目录（[WidgetCfg.BG_FILE]，不外传）；「恢复默认」= 删图回纯色底；
 *      ⓶ **不透明度** 0-100：无图时 = 纯色底的 alpha；**有图时 = 图片自身的 alpha**
 *        （★ 3.16.30 起不再压黑/白遮罩画布 —— 用户原话「透明度不应该是图片的透明度吗？
 *          你为什么要给他遮挡一个白色的画布呢？」）。100 = 图完全实心，0 = 全透明透出壁纸。
 *        ⚠ 首次选图时若用户还没动过滑条，落到 [WidgetCfg.ALPHA_AFTER_PICK]（现为 100 = 图完整显示）。
 *   ② 车控功能 1..4 —— 四个固定键位：每行显示当前绑定功能名 + 右箭头，点击弹出底部单选弹窗
 *      （条目打勾、底部「保存」落盘、「取消」不改），保存后回显行文字 + 刷预览 + 推桌面。
 *
 * 主题：与 App 主体一致 —— super.onCreate() 之前 ThemeManager.applyBeforeCreate。
 * 行与弹窗条目均由代码按 [WidgetCfg] 动态生成（单一数据源，加功能只改 CATALOG）。
 */
class WidgetSettingsActivity : AppCompatActivity() {

    companion object {
        /** 相册选图返回码（背景） */
        private const val REQ_PICK_BG = 0x51

        /**
         * 落盘宽度上限 / 圆角半径统一从 [WidgetCfg] 取（**单一数据源**：渲染侧的 Binder 1MB
         * 余量估算也在那里注释，两处写死迟早漂移）。
         */
        private val BG_MAX_W get() = WidgetCfg.BG_MAX_W
        private val BG_CORNER_DP get() = WidgetCfg.BG_CORNER_DP
    }

    /** 「车控功能N」行右侧的当前功能名（下标 = 键位号-1，供弹窗保存后即时回显） */
    private val slotVals = mutableListOf<TextView>()

    /** 「车况数据N」行右侧的当前数据名（同上） */
    private val dataVals = mutableListOf<TextView>()

    /** 滑条上次预览档位（拖动中档位变化才重渲染预览/落盘） */
    private var lastBucket = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        // 主题与 App 主体一致：必须在 super.onCreate() 之前 setTheme
        try { ThemeManager.applyBeforeCreate(this) } catch (_: Throwable) {}
        /* ★★★ 3.23.72：再盖一层「卡片同款深青主题」。
           桌面卡片已经锁成 V8.10 那套深青霓虹，而 App 主体可能是白底 Daylight ——
           同一屏里上面是深色卡片预览、下面是白底设置表，割裂得厉害。
           setTheme 可以连调，最后一次生效，所以放在 applyBeforeCreate 之后。 */
        try { setTheme(R.style.Theme_QinL_Card) } catch (_: Throwable) {}
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_widget_settings)

        // ⓪ 小组件预览：圆角描边容器模拟桌面边界 + 初始渲染
        try {
            findViewById<FrameLayout>(R.id.wsPreviewBox).background = GradientDrawable().apply {
                cornerRadius = dpF(com.qinl.car.pub.widget.WidgetCfg.BG_CORNER_DP)
                setStroke(dp(1), colorAttr(com.qinl.car.pub.R.attr.q_stroke))
            }
        } catch (_: Throwable) {}
        refreshPreview()

        // ① 卡片背景 —— ⓵ 选图 / 内置图 / 恢复默认
        setupBgSection()

        // ① —— ⓶ 不透明度滑条
        setupAlphaSlider()

        // ① —— ⓷ 卡片风格（经典 / 霓虹）
        setupStyleSection()

        // ① —— ⓸ 卡片版式（★ 3.21.08：简约版 / 详情版）
        setupModeSection()

        // ① —— ⓹ 按钮防误触（★ 3.21.45：桌面卡片专属，与首页那个不通用）
        setupConfirmSection()

        // ① —— ⓺ 亮屏自动刷新（★ 3.24.47：可选项，默认关闭）
        setupScreenSection()

        // ② 车控功能 1..4
        buildSlotRows()

        // ③ 车况数据 1..4（★ 3.16.90：设置入口只在卡片自己的设置页）
        buildDataRows()
    }

    // ── ① 卡片背景 ────────────────────────────────────────────────────

    /**
     * 卡片风格二选一（★★★ 3.23.73 用户 2026-11-15「风格做成两套」）：
     * 经典 = 我们 3.22.x ~ 3.23.71 那套（深蓝底 + 大图标按钮、20 档背景透明度）；
     * 霓虹 = V8.10 深青发光皮肤（9-patch 外框 + 斜角数据框 + 图标带文字）。
     *
     * ⚠ 这里写的是 `card_style`，与老的 `theme`（白/黑/跟随系统）**不是同一个 key** ——
     *   老 key 里可能还存着用户上次选的 0/1/2，直接复用会被误读成"经典"。
     */
    private fun setupStyleSection() {
        val defs = listOf(
            R.id.wsStyleClassic to WidgetCfg.STYLE_CLASSIC,
            R.id.wsStyleNeon to WidgetCfg.STYLE_NEON,
        )
        fun sync() {
            val cur = try { WidgetCfg.style(this) } catch (_: Throwable) { WidgetCfg.STYLE_NEON }
            defs.forEach { (id, st) ->
                try {
                    findViewById<com.google.android.material.button.MaterialButton>(id).apply {
                        /* 与「卡片版式」三颗按钮同一套观感：选中 = 强调色实底 + 白字，
                           未选中 = 卡片底色 + 次级字，圆角 18dp。 */
                        val sel = cur == st
                        cornerRadius = dp(18)
                        strokeWidth = 0
                        backgroundTintList = android.content.res.ColorStateList.valueOf(
                            try { colorAttr(if (sel) R.attr.q_accent else R.attr.q_surface) }
                            catch (_: Throwable) { android.graphics.Color.TRANSPARENT }
                        )
                        setTextColor(
                            if (sel) android.graphics.Color.WHITE
                            else try { colorAttr(R.attr.q_text_sub) }
                            catch (_: Throwable) { android.graphics.Color.GRAY }
                        )
                    }
                } catch (_: Throwable) {}
            }
        }
        defs.forEach { (id, st) ->
            try {
                findViewById<com.google.android.material.button.MaterialButton>(id).setOnClickListener {
                    WidgetCfg.setStyle(this, st)
                    sync()
                    refreshPreview()
                    CarWidgetProvider.updateAll(this)
                }
            } catch (_: Throwable) {}
        }
        sync()
    }

    /**
     * ★★★ 3.21.08（用户 2026-11-04）：「在桌面卡片设置里面做一个选择按钮 简约版 / 详情版，
     * 用户点简约版卡片就渲染成简约，选详情就是现在这样；其他配置需要同步，不另外单独设置。」
     *
     * ⇒ 只写一个 `layout_mode` 开关；4 个数据格 / 4 个车控键 / 背景 / 主题 / 不透明度
     *   **两版共用同一份 prefs**，切版式不碰它们，也不会多出一套设置项。
     */
    private fun setupModeSection() {
        /* ★ 3.23.64：第三套「8 键版」。角标（作者 抖音id 1057740224 提供）是布局里的
           独立 TextView（wsMode8KeyBy），跟着这颗按钮一起显隐 —— 选中别的版式时它只是
           一行说明文字，不参与点击。 */
        val defs = listOf(
            R.id.wsModeSimple to WidgetCfg.MODE_SIMPLE,
            R.id.wsModeDetail to WidgetCfg.MODE_DETAIL,
            R.id.wsMode8Key to WidgetCfg.MODE_8KEY,
        )
        fun sync() {
            val cur = try { WidgetCfg.mode(this) } catch (_: Throwable) { WidgetCfg.MODE_DETAIL }
            defs.forEach { (id, m) ->
                try {
                    findViewById<com.google.android.material.button.MaterialButton>(id).apply {
                        /* ★★★ 3.21.26（用户 2026-11-04「桌面卡片设置里也采用…去除边框」）：
                           原来靠 1dp/2dp 描边区分选中，跟"去边框"的新风格打架。
                           现在改成**填充块**：选中 = 强调色实底 + 白字；未选中 = 卡片底色 + 次级字。
                           圆角 18dp，与前端按钮、与小组件按钮（16dp）同一族。 */
                        val sel = cur == m
                        cornerRadius = dp(18)
                        strokeWidth = 0
                        backgroundTintList = android.content.res.ColorStateList.valueOf(
                            try { colorAttr(if (sel) R.attr.q_accent else R.attr.q_surface) }
                            catch (_: Throwable) { android.graphics.Color.TRANSPARENT }
                        )
                        setTextColor(
                            if (sel) android.graphics.Color.WHITE
                            else try { colorAttr(R.attr.q_text_sub) }
                            catch (_: Throwable) { android.graphics.Color.GRAY }
                        )
                    }
                } catch (_: Throwable) {}
            }
            /* ★ 3.23.64：8 键版的作者角标 —— 选中它时用强调色，其余版式保持次级色。
               只是"说明是谁做的"，不改变任何交互。 */
            try {
                findViewById<TextView>(R.id.wsMode8KeyBy).setTextColor(
                    if (cur == WidgetCfg.MODE_8KEY) colorAttr(R.attr.q_accent)
                    else colorAttr(R.attr.q_text_muted)
                )
            } catch (_: Throwable) {}
        }
        defs.forEach { (id, m) ->
            try {
                findViewById<com.google.android.material.button.MaterialButton>(id).setOnClickListener {
                    val before = try { WidgetCfg.slotCount(this) } catch (_: Throwable) { 0 }
                    WidgetCfg.setMode(this, m)
                    /* ★ 3.23.64：4 键 ↔ 8 键切换会改槽位行数（4 行 ↔ 8 行），
                       必须重建这一块，否则设置页还停在上一个版式的行数上。 */
                    val after = try { WidgetCfg.slotCount(this) } catch (_: Throwable) { 0 }
                    if (before != after) {
                        try { findViewById<LinearLayout>(R.id.wsSlotBox)?.removeAllViews(); buildSlotRows() }
                        catch (_: Throwable) {}
                    }
                    sync()
                    refreshPreview()
                    CarWidgetProvider.updateAll(this)
                }
            } catch (_: Throwable) {}
        }
        sync()
    }

    /**
     * ★★★ 3.21.45（用户 2026-11-06）：「桌面卡片 能不能也设置一个防误触功能…
     *   这个不能和APP首页的那个防误触按钮通用 要分开」+「第四颗按钮不是可以自定义吗？所以也得加」。
     *
     * 只落 prefs 里的 `confirm_cmd` 一个布尔，**与 App 首页的 `qinl_confirm_cmd` 毫无关系**：
     * 首页那套是网页 localStorage + JS 弹确认框，这套是原生 prefs + 卡片二次点击，改一边不动另一边。
     * 改完立刻刷预览 + 推桌面 —— 已经摆在桌面上的卡片当场换行为，不用删了重加。
     */
    private fun setupConfirmSection() {
        val defs = listOf(
            R.id.wsConfirmOff to false,
            R.id.wsConfirmOn to true,
        )
        fun sync() {
            val cur = try { WidgetCfg.confirmCmd(this) } catch (_: Throwable) { false }
            defs.forEach { (id, on) ->
                try {
                    findViewById<com.google.android.material.button.MaterialButton>(id).apply {
                        val sel = cur == on
                        // 与「卡片版式」同款填充块：选中 = 强调色实底白字，未选中 = 卡片底 + 次级字
                        cornerRadius = dp(18)
                        strokeWidth = 0
                        backgroundTintList = android.content.res.ColorStateList.valueOf(
                            try { colorAttr(if (sel) R.attr.q_accent else R.attr.q_surface) }
                            catch (_: Throwable) { android.graphics.Color.TRANSPARENT }
                        )
                        setTextColor(
                            if (sel) android.graphics.Color.WHITE
                            else try { colorAttr(R.attr.q_text_sub) }
                            catch (_: Throwable) { android.graphics.Color.GRAY }
                        )
                    }
                } catch (_: Throwable) {}
            }
        }
        defs.forEach { (id, on) ->
            try {
                findViewById<com.google.android.material.button.MaterialButton>(id).setOnClickListener {
                    WidgetCfg.setConfirmCmd(this, on)
                    sync()
                    refreshPreview()
                    CarWidgetProvider.updateAll(this)
                    toast(if (on) "已开启：卡片按钮要点两下" else "已关闭：卡片按钮点一下直接执行")
                }
            } catch (_: Throwable) {}
        }
        sync()
    }

    /**
     * ★★★ 3.24.47（用户 2026-11-19：「桌面卡片亮屏定时刷新。这个做成一个可选项，
     *   默认关闭。这个按钮做在桌面卡片的设置里面」）。
     *
     * 只管一个布尔 `screen_refresh`，**默认 false**：
     *   开 = 亮屏时卡片每 5 秒对一次数据（时间走字、有变化就重画），缓存超 1 分钟自己联网；
     *   关 = 亮屏不动卡片，只在车况真推过来 / 手动点刷新时更新。
     *
     * 落盘后立刻调 [CarWidgetProvider.applyScreenRefresh]：
     *   · 关 ⇒ 把已经排上的那一跳**当场撤掉**（不然最多还会再跳一次）；
     *   · 开 ⇒ 若此刻正亮屏，马上补一帧，不用等下次亮屏。
     */
    private fun setupScreenSection() {
        val defs = listOf(
            R.id.wsScreenOff to false,
            R.id.wsScreenOn to true,
        )
        fun sync() {
            val cur = try { WidgetCfg.screenRefresh(this) } catch (_: Throwable) { false }
            defs.forEach { (id, on) ->
                try {
                    findViewById<com.google.android.material.button.MaterialButton>(id).apply {
                        val sel = cur == on
                        // 与「卡片版式」「按钮防误触」同一套填充块观感
                        cornerRadius = dp(18)
                        strokeWidth = 0
                        backgroundTintList = android.content.res.ColorStateList.valueOf(
                            try { colorAttr(if (sel) R.attr.q_accent else R.attr.q_surface) }
                            catch (_: Throwable) { android.graphics.Color.TRANSPARENT }
                        )
                        setTextColor(
                            if (sel) android.graphics.Color.WHITE
                            else try { colorAttr(R.attr.q_text_sub) }
                            catch (_: Throwable) { android.graphics.Color.GRAY }
                        )
                    }
                } catch (_: Throwable) {}
            }
        }
        defs.forEach { (id, on) ->
            try {
                findViewById<com.google.android.material.button.MaterialButton>(id).setOnClickListener {
                    WidgetCfg.setScreenRefresh(this, on)
                    sync()
                    try { CarWidgetProvider.applyScreenRefresh(this) } catch (_: Throwable) {}
                    CarWidgetProvider.updateAll(this)
                    toast(if (on) "已开启：亮屏时卡片会自动刷新" else "已关闭：亮屏不再自动刷新")
                }
            } catch (_: Throwable) {}
        }
        sync()
    }

    private fun setupBgSection() {
        try {
            findViewById<TextView>(R.id.wsBgPick).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dpF(14f)
                    setColor(colorAttr(R.attr.q_accent))
                }
                setOnClickListener { pickImage(REQ_PICK_BG) }
            }
            findViewById<TextView>(R.id.wsBgClear).setOnClickListener {
                try { WidgetCfg.clearCustomBg(this) } catch (_: Throwable) {}
                CarWidgetProvider.invalidateBgCache()
                buildBuiltinBgRow()          // 重建行以清掉勾选高亮
                syncBgUi()
                refreshPreview()
                CarWidgetProvider.updateAll(this)
                toast("已恢复默认背景")
            }
        } catch (_: Throwable) {}
        buildBuiltinBgRow()
        syncBgUi()
    }

    /**
     * 内置背景缩略图横排（[WidgetCfg.BUILTIN_BG]）：每项 = 96×62dp 圆角缩略图 + 名称，
     * 点击即落盘生效（走与相册自定义**完全相同**的链路）；当前选中的那张加 accent 描边。
     */
    private fun buildBuiltinBgRow() {
        val box = try { findViewById<LinearLayout>(R.id.wsBgBuiltinBox) } catch (_: Throwable) { null } ?: return
        box.removeAllViews()
        val cur = try { WidgetCfg.bgSrc(this) } catch (_: Throwable) { "" }
        val thumbW = dp(96)
        val thumbH = dp(62)
        WidgetCfg.BUILTIN_BG.forEach { b ->
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                isFocusable = true
                setPadding(dp(4), dp(2), dp(4), dp(2))
                selectableBackground()?.let { background = it }
            }
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(thumbW, thumbH)
                val selected = cur == b.asset
                background = GradientDrawable().apply {
                    cornerRadius = dpF(10f)
                    setColor(colorAttr(R.attr.q_surface))
                    setStroke(dp(if (selected) 2 else 1), colorAttr(
                        if (selected) R.attr.q_accent else R.attr.q_stroke))
                }
                clipToOutline = true
                setImageBitmap(try {
                    assets.open(b.asset).use { BitmapFactory.decodeStream(it) }
                } catch (_: Throwable) { null })
            }
            col.addView(iv)
            col.addView(TextView(this).apply {
                text = b.label
                setTextColor(colorAttr(R.attr.q_text_sub))
                textSize = 11f
                gravity = Gravity.CENTER
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(thumbW, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(4) }
            })
            col.setOnClickListener { applyBuiltinBg(b) }
            box.addView(col)
        }
    }

    /** 应用内置背景：assets → 缩/裁圆角 → 落盘（与 [persistBg] 共用 [saveBgBitmap]） */
    private fun applyBuiltinBg(b: WidgetCfg.BuiltinBg) {
        val ok = try { persistBuiltinBg(b.asset) } catch (_: Throwable) { false }
        if (!ok) { toast("这张内置图读不出来，选其它试试"); return }
        CarWidgetProvider.invalidateBgCache()
        // ★ 3.16.32：语义改成「图片自身不透明度」后，选完图保持 100（图完整显示）即可，
        //   不再像旧版那样把滑条压到 35 —— 那会把新选的图弄得灰蒙蒙。
        autoAlphaAfterPick()
        buildBuiltinBgRow()
        syncBgUi()
        refreshPreview()
        CarWidgetProvider.updateAll(this)
        toast("已应用内置背景：${b.label}")
    }

    /** 背景页状态回显：右侧「已设置 / 未设置」+ 滑条下方提示文案（随有无图切换语义） */
    private fun syncBgUi() {
        val has = try { WidgetCfg.hasCustomBg(this) } catch (_: Throwable) { false }
        val src = try { WidgetCfg.bgSrc(this) } catch (_: Throwable) { "" }
        val builtinName = WidgetCfg.BUILTIN_BG.firstOrNull { it.asset == src }?.label
        try {
            findViewById<TextView>(R.id.wsBgState).text = when {
                !has -> "未设置"
                builtinName != null -> "内置 · $builtinName"
                else -> "自定义图片"
            }
            findViewById<TextView>(R.id.wsAlphaLab).text =
                if (has) "图片不透明度（100 = 完全不透明）" else "不透明度（0 = 全透明）"
            findViewById<TextView>(R.id.wsAlphaTip).text = if (has) {
                "滑条直接调**图片本身**的透明度 —— 100% 图片完全实心，越低越透（透出桌面壁纸）。" +
                    "不会压任何白/黑画布，图是什么色就是什么色。" +
                    "字看不清时往下调低一点、或换成深色/浅色主题。"
            } else {
                "没有自定义背景图时：0 = 卡片底完全透明（会看到桌面壁纸），100 = 完全不透明。"
            }
        } catch (_: Throwable) {}
    }

    /**
     * 选图：走系统选择器（**不申请任何存储权限** —— URI 由选择器临时授权）。
     * 优先 `ACTION_GET_CONTENT`（Android 4.4+ 通用，13+ 直接是相册）；
     * 设备上没有可处理它的应用时退回 `ACTION_PICK` + 相册集。
     * [req] 用于区分「背景图 / 车模图」两条回流。
     */
    private fun pickImage(req: Int) {
        val getContent = Intent(Intent.ACTION_GET_CONTENT)
            .setType("image/*")
            .addCategory(Intent.CATEGORY_OPENABLE)
        val pick = Intent(Intent.ACTION_PICK, android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            .setType("image/*")
        try {
            startActivityForResult(getContent, req)
        } catch (_: Throwable) {
            try {
                startActivityForResult(pick, req)
            } catch (_: Throwable) {
                toast("这台设备没有可用的相册 / 文件选择器")
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        when (requestCode) {
            REQ_PICK_BG -> {
                val ok = try { persistBg(uri) } catch (_: Throwable) { false }
                if (!ok) { toast("这张图读不出来，换一张试试"); return }
                CarWidgetProvider.invalidateBgCache()
                autoAlphaAfterPick()
                buildBuiltinBgRow()          // 换成自定义图 → 清掉内置图的高亮
                syncBgUi()
                refreshPreview()
                CarWidgetProvider.updateAll(this)
                toast("背景已更新（用下面的滑条调明暗）")
            }
        }
    }

    /**
     * 首次用图（用户还没单独动过滑条）把不透明度落到 [WidgetCfg.ALPHA_AFTER_PICK]。
     * ★ 3.16.32：该值已改成 100（图完整显示）—— 旧版 35 是"遮罩浓度"语义的遗留。
     */
    private fun autoAlphaAfterPick() {
        try {
            if (WidgetCfg.alphaTouched(this)) return
            WidgetCfg.setAlpha(this, WidgetCfg.ALPHA_AFTER_PICK)
            findViewById<SeekBar>(R.id.wsAlpha).progress = WidgetCfg.ALPHA_AFTER_PICK
            findViewById<TextView>(R.id.wsAlphaVal).text = "${WidgetCfg.ALPHA_AFTER_PICK}%"
            lastBucket = WidgetCfg.bucket(WidgetCfg.ALPHA_AFTER_PICK)
        } catch (_: Throwable) {}
    }

    /** 相册 URI → 解码（带 inSampleSize 预缩，避免大图 OOM）→ 等比缩到 ≤[maxW] 宽 */
    private fun decodeScaled(uri: Uri, maxW: Int): Bitmap? {
        val cr = contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxW * 2) sample *= 2

        // ARGB_8888 —— 裁圆角要 alpha 通道；565 会把渐变图劣化出色带
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val src = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        if (src.width <= 0 || src.height <= 0) { src.recycle(); return null }

        val tw = src.width.coerceAtMost(maxW)
        val th = (src.height.toLong() * tw / src.width).toInt().coerceAtLeast(1)
        val scaled = if (tw != src.width) Bitmap.createScaledBitmap(src, tw, th, true) else src
        if (scaled !== src) src.recycle()
        return scaled
    }

    /**
     * 相册图 → 卡片背景：解码缩到 [BG_MAX_W] → 裁 [BG_CORNER_DP] 圆角 → PNG 落盘 → 置「图片」模式。
     */
    private fun persistBg(uri: Uri): Boolean {
        // ★ 2026-10-17（用户「卡片自己裁圆角」）：落盘**直角原图**，渲染时按卡片实际尺寸动态裁 20dp 圆角
        val src = decodeScaled(uri, BG_MAX_W) ?: return false
        val ok = savePng(WidgetCfg.bgRawFile(this), src)
        if (ok) {
            WidgetCfg.markCustomBg(this)
            WidgetCfg.setBgSrc(this, "custom")
        }
        return ok
    }

    /**
     * 内置图落盘 —— 与相册图走**完全相同**的链路（解码 → 缩到 [BG_MAX_W] → 裁圆角 → 写 [BG_FILE]）。
     * 这样渲染侧零分支（只看 bgType）、遮罩语义一致、launcher 拿到的永远是一张小图。
     */
    private fun persistBuiltinBg(asset: String): Boolean {
        val raw = assets.open(asset).use { BitmapFactory.decodeStream(it) } ?: return false
        if (raw.width <= 0 || raw.height <= 0) { raw.recycle(); return false }
        val tw = raw.width.coerceAtMost(BG_MAX_W)
        val th = (raw.height.toLong() * tw / raw.width).toInt().coerceAtLeast(1)
        val scaled = if (tw != raw.width) Bitmap.createScaledBitmap(raw, tw, th, true) else raw
        if (scaled !== raw) raw.recycle()
        // ★ 2026-10-17（用户「卡片自己裁圆角」）：内置图同样落**直角原图**
        val ok = savePng(WidgetCfg.bgRawFile(this), scaled)
        if (ok) {
            WidgetCfg.markCustomBg(this)
            WidgetCfg.setBgSrc(this, asset)
        }
        return ok
    }

    /** PNG 原子写（先写 .tmp 再替换，避免 widget 中途读到半张图）；无论成败都回收位图 */
    private fun savePng(dst: File, bmp: Bitmap): Boolean {
        val tmp = File(dst.parentFile, "${dst.name}.tmp")
        return try {
            FileOutputStream(tmp).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                fos.flush()
            }
            if (dst.exists()) dst.delete()
            val ok = tmp.renameTo(dst)
            if (!ok) try { tmp.delete() } catch (_: Throwable) {}
            ok
        } catch (_: Throwable) {
            try { tmp.delete() } catch (_: Throwable) {}
            false
        } finally {
            try { if (!bmp.isRecycled) bmp.recycle() } catch (_: Throwable) {}
        }
    }

    /** 裁圆角位图（BitmapShader + drawRoundRect，抗锯齿；输出 ARGB_8888 带 alpha） */
    private fun roundCorners(src: Bitmap, radiusPx: Float): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        p.shader = android.graphics.BitmapShader(
            src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP,
        )
        val r = RectF(0f, 0f, src.width.toFloat(), src.height.toFloat())
        c.drawRoundRect(r, radiusPx, radiusPx, p)
        return out
    }

    // ── ① —— ⓶ 不透明度滑条 ──────────────────────────────────────────

    private fun setupAlphaSlider() {
        val alphaVal = findViewById<TextView>(R.id.wsAlphaVal) ?: return
        val bar = findViewById<SeekBar>(R.id.wsAlpha) ?: return
        val cur = try { WidgetCfg.alpha(this) } catch (_: Throwable) { WidgetCfg.ALPHA_DEF }
        bar.progress = cur
        alphaVal.text = "$cur%"
        lastBucket = WidgetCfg.bucket(cur)
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                alphaVal.text = "$p%"
                // 拖动中按「档位」变化落盘 + 刷预览（本地渲染，轻量）；
                // 推桌面留给松手（onStopTrackingTouch），避免拖动中高频 updateAll。
                val bucket = WidgetCfg.bucket(p)
                if (fromUser && bucket != lastBucket) {
                    lastBucket = bucket
                    try { WidgetCfg.setAlpha(this@WidgetSettingsActivity, p) } catch (_: Throwable) {}
                    refreshPreview()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                try {
                    WidgetCfg.setAlpha(this@WidgetSettingsActivity, bar.progress)
                    CarWidgetProvider.updateAll(this@WidgetSettingsActivity)
                } catch (_: Throwable) {}
            }
        })
    }

    // ── ② 卡片车模 —— ★★★ 2026-10-17（用户：「取消小图片显示，设置里面也移除」）：
    //   setupCarSection / syncCarUi / persistCar 整块删除。卡片不再有车模小图。

    // ── ⓪ 预览 ───────────────────────────────────────────────────────

    /** ★ 3.20.67：预览渲染序号 —— 只画最后一次，防叠层（见 [refreshPreview]）。 */
    private var previewSeq = 0

    /**
     * 刷新顶部预览卡：RemoteViews 真布局重建 —— 改背景 / 改功能 / 拖滑条后调用。
     *
     * ★★★ 3.20.67（用户 2026-10-30）：「**桌面小组件设置里面预览渲染有问题**」。
     *   两个真问题，都在这里：
     *
     *   ① **叠层**：原来是「先 removeAllViews()，再 box.post { addView() }」。
     *      连续改设置（拖滑条一秒钟触发十几次）会排十几个 post，每个 post 都 addView 一次
     *      ⇒ 同一个预览框里叠了十几层 RemoteViews，看着就是花屏 / 半透明重影 / 文字互相压。
     *      现在用 [previewSeq]：post 里先比对序号，只让最后一次真正上屏。
     *
     *   ② **比例不对**：XML 里预览框写死 146dp，而卡片设计值是 4×2 = 320×156dp
     *      （去 11dp 上下内边距 = 134dp 可用：标题行 20 + 中间区 78 + 按钮行 36）。
     *      146dp 的框只有 ~124dp 可用，中间区被压到 66dp —— 左栏 5 枚 + 右栏 5 行
     *      每行只剩 12dp，9sp 的字直接被裁掉一半（用户看到的就是"渲染有问题"）。
     *      现在按 **320:156 的真实比例**同时设容器高与渲染参数，预览 = 桌面缩小的同一张图。
     */
    private fun refreshPreview() {
        val box = findViewById<FrameLayout>(R.id.wsPreviewBox) ?: return
        val seq = ++previewSeq
        box.post {
            if (seq != previewSeq) return@post   // 后来者已排队，这次直接作废（防叠层）
            try {
                box.removeAllViews()
                val den = resources.displayMetrics.density
                val wDip = if (box.width > 0) (box.width / den).toInt()
                else ((resources.displayMetrics.widthPixels / den).toInt() - 40).coerceAtLeast(240)
                /* 4×2 卡设计值 320×156 ⇒ 高 = 宽 × 0.4875；容器跟着一起改，
                   否则 ScrollView 里给的是 XML 的固定高度，内容照样被压。
                   ★ 3.23.73：8 键版是 4×3（320×208，比例 0.65），再按 0.4875 算
                     会把它压成 168dp —— 两排按钮的第二排和右栏胎压直接被裁掉一半
                     （用户上次切到 8 键版时看到的就是这个）。 */
                val ratio = if (WidgetCfg.is8Key(this)) 208f / 320f else 156f / 320f
                val hDip = (wDip * ratio).toInt().coerceAtLeast(120)
                val px = (hDip * den).toInt()
                box.layoutParams?.let { lp ->
                    if (lp.height != px) {
                        lp.height = px
                        box.layoutParams = lp
                    }
                }
                val pv = CarWidgetProvider.previewView(this, wDip, hDip) ?: return@post
                box.addView(
                    pv,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            } catch (_: Throwable) {}
        }
    }

    // ── ② 车控功能 1..4 ──────────────────────────────────────────────

    /**
     * 生成「车控功能N  ›  当前功能名」（行间细分隔线）。
     * ★ 3.23.64：行数 = [WidgetCfg.slotCount]——详情/简约 4 行，8 键版 8 行。
     */
    private fun buildSlotRows() {
        val box = findViewById<LinearLayout>(R.id.wsSlotBox) ?: return
        slotVals.clear()
        val n = try { WidgetCfg.slotCount(this) } catch (_: Throwable) { WidgetCfg.SLOT_N }
        val ids = try { WidgetCfg.slotIds(this) } catch (_: Throwable) {
            if (n == WidgetCfg.SLOT_N8) WidgetCfg.SLOTS_DEF8 else WidgetCfg.SLOTS_DEF
        }
        for (i in 0 until n) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                selectableBackground()?.let { background = it }
                setPadding(0, dp(15), 0, dp(15))
            }
            row.addView(TextView(this).apply {
                text = "车控功能${i + 1}"
                setTextColor(colorAttr(R.attr.q_text))
                textSize = 15f
            })
            val valTv = TextView(this).apply {
                text = WidgetCfg.labelOf(ids.getOrElse(i) { "" })
                setTextColor(colorAttr(R.attr.q_text_sub))
                textSize = 14f
                gravity = Gravity.END
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            slotVals += valTv
            row.addView(valTv)
            row.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_w_chevron)
                setColorFilter(colorAttr(R.attr.q_text_muted))
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(6) }
            })
            row.setOnClickListener { openPicker(i) }
            box.addView(row)
            if (i < n - 1) box.addView(divider())
        }
    }

    /**
     * 「车控功能N」单选弹窗：点条目切换勾选（**不落盘**），
     * 「保存」= 落盘 + 回显行文字 + 刷预览 + 推桌面；「取消」/ 返回键 = 关闭不改。
     */
    private fun openPicker(index: Int) {
        val n = try { WidgetCfg.slotCount(this) } catch (_: Throwable) { WidgetCfg.SLOT_N }
        val def = if (n == WidgetCfg.SLOT_N8) WidgetCfg.SLOTS_DEF8 else WidgetCfg.SLOTS_DEF
        val ids = try { WidgetCfg.slotIds(this) } catch (_: Throwable) { def }
        var sel = ids.getOrElse(index) { def.getOrElse(index) { def[0] } }

        val dlg = Dialog(this)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(R.layout.dialog_widget_slot, null)
        dlg.setContentView(view)

        // 卡片底：主题 surface 色 + 仅顶部圆角（底部贴屏）
        view.findViewById<LinearLayout>(R.id.pickCard).background = GradientDrawable().apply {
            cornerRadii = floatArrayOf(dpF(22f), dpF(22f), dpF(22f), dpF(22f), 0f, 0f, 0f, 0f)
            setColor(colorAttr(R.attr.q_surface))
        }
        view.findViewById<TextView>(R.id.pickTitle).text = "车控功能${index + 1}"

        // 条目列表（WidgetCfg.CATALOG 全量；当前选中项右侧显示勾）
        /* ★★★ 3.24.22（用户 2026-11-17）：「把智能按钮排到上面，然后把智能按钮的功能分开，
           排列到下面就是单个功能 —— 因为云端返回车况慢的时候，智能按钮的刷新太慢了，
           会导致用户无法执行反向的功能」。
           ⇒ 弹窗分两节：智能键（按车况自动翻方向）在上，固定方向键在下。
             不重排 [WidgetCfg.CATALOG] 本身 —— SLOTS_DEF / byId 都依赖它的顺序，
             在视图层排序最安全。 */
        val ordered = WidgetCfg.CATALOG.filter { WidgetCfg.isSmart(it.id) } +
            WidgetCfg.CATALOG.filterNot { WidgetCfg.isSmart(it.id) }
        val listBox = view.findViewById<LinearLayout>(R.id.pickList)
        val checks = mutableListOf<ImageView>()
        val syncChecks: () -> Unit = {
            ordered.forEachIndexed { k, d ->
                checks[k].visibility = if (d.id == sel) View.VISIBLE else View.INVISIBLE
            }
        }
        val addSection = { txt: String, first: Boolean ->
            listBox.addView(TextView(this).apply {
                text = txt
                textSize = 12f
                setTextColor(colorAttr(R.attr.q_text_sub))
                setPadding(0, dp(if (first) 4 else 16), 0, dp(4))
            })
        }
        ordered.forEachIndexed { idx, item ->
            // 分节标题：智能键在前、固定方向键在后（见上面 3.24.22 的说明）
            if (idx == 0) addSection("智能按钮 · 按车况自动翻方向", true)
            if (idx > 0 && !WidgetCfg.isSmart(item.id) && WidgetCfg.isSmart(ordered[idx - 1].id)) {
                addSection("单项功能 · 固定方向，不读车况", false)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                setPadding(0, dp(15), 0, dp(15))
            }
            /* ★★★ 3.24.01：条目里补「图标 + 智能角标」。
               以前只有一行纯文字，用户看不出这个功能长什么样，也看不出它是不是
               会自己按车况翻面的智能键 —— 现场反馈"分不清哪个是智能的"。 */
            row.addView(ImageView(this).apply {
                setImageResource(item.icon)
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(12) }
            })
            /* ★★★ 3.24.17（用户 2026-11-17）：智能项补一行**两态说明**。
               卡片上按钮写的是「点下去会做什么」（关车窗 / 车窗透气），
               但用户在这个列表里选功能时只看得到「智能车窗」四个字，
               根本不知道它点下去是关还是开 —— 只能靠图标猜。 */
            val smartHint: String? = when {
                item.id == "smart_lock" -> "已上锁 → 解锁　·　未上锁 → 上锁"
                /* ★ 3.26.141+：与 smart_lock 的区别写在说明里 —— 锁车那侧走完整联动链。 */
                item.id == "smart_far_lock" -> "已上锁 → 车辆解锁　·　未上锁 → 一键联动锁车（熄火+关窗+锁）"
                item.id == "smart_trunk" -> "后备箱开着 → 关　·　关着 → 开"
                item.id == "smart_ac" -> "空调开着 → 关　·　关着 → 开"
                item.id == "smart_start" -> "已上电 → 熄火　·　已熄火 → 启动"
                item.id == "smart_window" -> "有窗开着 → 关窗　·　全关 → 透气"
                // ★ 3.24.22：固定档标注「永远这个方向」，与智能键的区别写在条目里
                item.id.startsWith("f_") -> "固定方向：每次点都是这个动作（不依赖车况刷新）"
                else -> null
            }
            row.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(this@WidgetSettingsActivity).apply {
                    text = item.label
                    setTextColor(colorAttr(R.attr.q_text))
                    textSize = 16f
                })
                if (smartHint != null) {
                    addView(TextView(this@WidgetSettingsActivity).apply {
                        text = smartHint
                        textSize = 10.5f
                        setTextColor(colorAttr(R.attr.q_text_sub))
                        setPadding(0, dp(2), 0, 0)
                    })
                }
            })
            if (WidgetCfg.isSmart(item.id)) {
                row.addView(TextView(this).apply {
                    text = "智能"
                    textSize = 10f
                    gravity = Gravity.CENTER
                    setTextColor(colorAttr(R.attr.q_accent_on))
                    background = GradientDrawable().apply {
                        cornerRadius = dpF(8f)
                        setColor(colorAttr(R.attr.q_accent))
                    }
                    setPadding(dp(7), dp(2), dp(7), dp(2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { rightMargin = dp(10) }
                })
            }
            checks += ImageView(this).apply {
                setImageResource(R.drawable.ic_w_check)
                setColorFilter(colorAttr(R.attr.q_accent))
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                visibility = View.INVISIBLE
            }
            row.addView(checks.last())
            row.setOnClickListener { sel = item.id; syncChecks() }
            listBox.addView(row)
            if (idx < ordered.size - 1) listBox.addView(divider())
        }
        syncChecks()

        // 「保存」按钮：主题 accent 圆角底（文字色 = XML 里 ?attr/q_accent_on）
        view.findViewById<TextView>(R.id.pickSave).apply {
            background = GradientDrawable().apply {
                cornerRadius = dpF(14f)
                setColor(colorAttr(R.attr.q_accent))
            }
            setOnClickListener {
                try {
                    WidgetCfg.setSlot(this@WidgetSettingsActivity, index, sel)
                    slotVals.getOrNull(index)?.text = WidgetCfg.labelOf(sel)
                    CarWidgetProvider.updateAll(this@WidgetSettingsActivity)
                    refreshPreview()
                } catch (_: Throwable) {}
                dlg.dismiss()
            }
        }
        view.findViewById<TextView>(R.id.pickCancel).setOnClickListener { dlg.dismiss() }

        dlg.show()
        // 贴底、全宽、约 72% 屏高（条目多时可滚动）
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(0x00000000))
            setGravity(Gravity.BOTTOM)
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.72f).toInt(),
            )
        }
    }

    // ── ③ 车况数据 1..6（★ 3.16.90；★ 2026-12-06 宽屏扩到 6 格）──────────

    /** 生成 6 行「车况数据N › 当前数据名」，样式与「车控功能N」完全同款。
        第 5/6 格仅在宽屏（≥5 格宽）卡片上显示，窄屏仍只用前 4 格。 */
    private fun buildDataRows() {
        val box = try { findViewById<LinearLayout>(R.id.wsSlotBox) } catch (_: Throwable) { null } ?: return
        // 分隔一下两个区块
        box.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, dp(8)) })
        box.addView(TextView(this).apply {
            text = "车况数据（第 N 格显示什么·第5/6格仅宽屏显示）"
            setTextColor(colorAttr(R.attr.q_text_sub))
            textSize = 13f
        })
        dataVals.clear()
        val ids = try { WidgetCfg.dataIdsWide(this) } catch (_: Throwable) { WidgetCfg.DATAS_DEF_WIDE }
        for (i in 0 until WidgetCfg.DATA_N_WIDE) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                selectableBackground()?.let { background = it }
                setPadding(0, dp(15), 0, dp(15))
            }
            row.addView(TextView(this).apply {
                text = "车况数据${i + 1}"
                setTextColor(colorAttr(R.attr.q_text))
                textSize = 15f
            })
            val valTv = TextView(this).apply {
                text = WidgetCfg.labelOfData(ids.getOrElse(i) { "" })
                setTextColor(colorAttr(R.attr.q_text_sub))
                textSize = 14f
                gravity = Gravity.END
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            dataVals += valTv
            row.addView(valTv)
            row.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_w_chevron)
                setColorFilter(colorAttr(R.attr.q_text_muted))
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(6) }
            })
            row.setOnClickListener { openDataPicker(i) }
            box.addView(row)
            if (i < WidgetCfg.DATA_N_WIDE - 1) box.addView(divider())
        }
    }

    /** 「车况数据N」单选弹窗：条目 = WidgetCfg.DATA_CATALOG，交互与「车控功能N」一致 */
    private fun openDataPicker(index: Int) {
        val ids = try { WidgetCfg.dataIdsWide(this) } catch (_: Throwable) { WidgetCfg.DATAS_DEF_WIDE }
        var sel = ids.getOrElse(index) { WidgetCfg.DATAS_DEF_WIDE[index] }

        val dlg = Dialog(this)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(R.layout.dialog_widget_slot, null)
        dlg.setContentView(view)

        view.findViewById<LinearLayout>(R.id.pickCard).background = GradientDrawable().apply {
            cornerRadii = floatArrayOf(dpF(22f), dpF(22f), dpF(22f), dpF(22f), 0f, 0f, 0f, 0f)
            setColor(colorAttr(R.attr.q_surface))
        }
        view.findViewById<TextView>(R.id.pickTitle).text = "车况数据${index + 1}"

        val listBox = view.findViewById<LinearLayout>(R.id.pickList)
        val checks = mutableListOf<ImageView>()
        val syncChecks: () -> Unit = {
            WidgetCfg.DATA_CATALOG.forEachIndexed { k, d ->
                checks[k].visibility = if (d.id == sel) View.VISIBLE else View.INVISIBLE
            }
        }
        WidgetCfg.DATA_CATALOG.forEachIndexed { idx, def ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                setPadding(0, dp(15), 0, dp(15))
            }
            row.addView(TextView(this).apply {
                text = def.label
                setTextColor(colorAttr(R.attr.q_text))
                textSize = 16f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            checks += ImageView(this).apply {
                setImageResource(R.drawable.ic_w_check)
                setColorFilter(colorAttr(R.attr.q_accent))
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                visibility = View.INVISIBLE
            }
            row.addView(checks.last())
            row.setOnClickListener { sel = def.id; syncChecks() }
            listBox.addView(row)
            if (idx < WidgetCfg.DATA_CATALOG.size - 1) listBox.addView(divider())
        }
        syncChecks()

        view.findViewById<TextView>(R.id.pickSave).apply {
            background = GradientDrawable().apply {
                cornerRadius = dpF(14f)
                setColor(colorAttr(R.attr.q_accent))
            }
            setOnClickListener {
                try {
                    WidgetCfg.setDataWide(this@WidgetSettingsActivity, index, sel)
                    dataVals.getOrNull(index)?.text = WidgetCfg.labelOfData(sel)
                    CarWidgetProvider.updateAll(this@WidgetSettingsActivity)
                    refreshPreview()
                } catch (_: Throwable) {}
                dlg.dismiss()
            }
        }
        view.findViewById<TextView>(R.id.pickCancel).setOnClickListener { dlg.dismiss() }

        dlg.show()
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(0x00000000))
            setGravity(Gravity.BOTTOM)
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.72f).toInt(),
            )
        }
    }

    // ── 小工具 ───────────────────────────────────────────────────────

    /** 行间 1dp 分隔线（主题描边色） */
    private fun divider(): View = View(this).apply {
        setBackgroundColor(colorAttr(R.attr.q_stroke))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun selectableBackground(): Drawable? {
        val tv = TypedValue()
        return if (theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true) &&
            tv.resourceId != 0
        ) getDrawable(tv.resourceId) else null
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun dpF(v: Float): Float = v * resources.displayMetrics.density

    private fun toast(s: String) {
        try { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
    }

    /** 读主题 attr 颜色（跟随 App 主题，见 themes.xml 的 q_* 语义色） */
    private fun colorAttr(attr: Int): Int {
        val tv = TypedValue()
        theme.resolveAttribute(attr, tv, true)
        return tv.data
    }
}

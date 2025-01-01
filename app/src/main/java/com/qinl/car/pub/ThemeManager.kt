package com.qinl.car.pub

import android.content.Context
import android.util.TypedValue

/**
 * 主题管理。
 *
 * ★ 用户 2026-09-18：「你做的是黑色主题，白天纯粹看不清。加个背景主题色切换功能，多设置几个主题。」
 *
 * 工作原理：
 *   1. 五套配色定义在 res/values/themes.xml（Theme.QinL.Midnight / Obsidian / Daylight / Ocean / Sunset）
 *   2. 布局里的颜色全部写成 ?attr/q_xxx（见 res/values/attrs.xml）
 *   3. Activity 在 super.onCreate() **之前** 调 applyBeforeCreate() 把选中的主题 setTheme 上去
 *   4. 用户在设置页切主题 → select() 存盘 → recreate() 重建当前页，所有颜色随之切换
 *
 * ⚠ 不要用 AppCompatDelegate.setDefaultNightMode()：那只能表达「日/夜」两套，
 *   做不到 5 套配色。多主题必须走 attr + setTheme 这条路。
 */
object ThemeManager {

    private const val PREF = "qinl_prefs"
    private const val KEY_THEME = "theme_id"
    const val DEFAULT_ID = "midnight"

    /**
     * @param previewBg      卡片预览的底色（用于设置页画出配色小样）
     * @param previewSurface 卡片预览的卡片色
     * @param previewAccent  预览里的强调色圆点
     */
    data class Item(
        val id: String,
        val name: String,
        val desc: String,
        val styleRes: Int,
        val previewBg: Int,
        val previewSurface: Int,
        val previewAccent: Int,
        val light: Boolean = false,
    )

    val items: List<Item> = listOf(
        Item(
            "midnight", "午夜蓝", "默认 · 深色车机风",
            R.style.Theme_QinL_Midnight,
            0xFF0B1220.toInt(), 0xFF131C2E.toInt(), 0xFF00E5C0.toInt(),
        ),
        Item(
            "obsidian", "曜石黑", "纯黑省电 · 琥珀金",
            R.style.Theme_QinL_Obsidian,
            0xFF000000.toInt(), 0xFF0C0C0E.toInt(), 0xFFFFC53D.toInt(),
        ),
        Item(
            "daylight", "晨曦白", "浅色 · 白天强光下清晰",
            R.style.Theme_QinL_Daylight,
            0xFFF2F4F8.toInt(), 0xFFFFFFFF.toInt(), 0xFF2563EB.toInt(),
            light = true,
        ),
        Item(
            "ocean", "海洋青", "深色冷调 · 青蓝",
            R.style.Theme_QinL_Ocean,
            0xFF06202B.toInt(), 0xFF0B2E3C.toInt(), 0xFF22D3EE.toInt(),
        ),
        Item(
            "sunset", "落日橙", "深色暖调 · 珊瑚",
            R.style.Theme_QinL_Sunset,
            0xFF1A1118.toInt(), 0xFF241821.toInt(), 0xFFFB7185.toInt(),
        ),
    )

    fun currentId(ctx: Context): String {
        val id = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(KEY_THEME, DEFAULT_ID)
        return if (items.any { it.id == id }) id!! else DEFAULT_ID
    }

    fun current(ctx: Context): Item = items.firstOrNull { it.id == currentId(ctx) } ?: items[0]

    fun styleResOf(ctx: Context): Int = current(ctx).styleRes

    /** 存下选择。返回 true 表示真的换了主题（调用方据此 recreate() 重建界面） */
    fun select(ctx: Context, id: String): Boolean {
        if (id == currentId(ctx)) return false
        if (items.none { it.id == id }) return false
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(KEY_THEME, id).apply()
        return true
    }

    /**
     * 解析当前主题下的语义色（attr 已在 attrs.xml 里声明）。
     * 给那些必须在代码里动态设色的地方用，例如车况好坏变色。
     */
    fun color(ctx: Context, attrRes: Int): Int {
        val tv = TypedValue()
        return if (ctx.theme.resolveAttribute(attrRes, tv, true)) tv.data else 0xFF888888.toInt()
    }

    /**
     * ⚠ 必须在 super.onCreate() **之前** 调用，否则主题不生效
     *   （Activity 的 window 已经按旧主题初始化了）。
     */
    fun applyBeforeCreate(ctx: Context) {
        ctx.setTheme(styleResOf(ctx))
    }
}

package com.qinl.car.pub

import android.content.Context

/**
 * 主题管理。
 *
 * ★ 用户 2026-09-18：「你做的是黑色主题，白天纯粹看不清。加个背景主题色切换功能，多设置几个主题。」
 *
 * 工作原理：
 *   1. 五套配色定义在 res/values/themes.xml（Theme.QinL.Midnight / Obsidian / Daylight / Ocean / Sunset）
 *   2. 布局里的颜色全部写成 ?attr/q_xxx（见 res/values/attrs.xml）
 *   3. Activity 在 super.onCreate() **之前** 调 applyBeforeCreate() 把选中的主题 setTheme 上去
 *
 * ⚠ 不要用 AppCompatDelegate.setDefaultNightMode()：那只能表达「日/夜」两套，
 *   做不到 5 套配色。多主题必须走 attr + setTheme 这条路。
 */
object ThemeManager {

    private const val PREF = "qinl_prefs"
    private const val KEY_THEME = "theme_id"
    const val DEFAULT_ID = "midnight"

    data class Item(
        val id: String,
        val name: String,
        val styleRes: Int,
    )

    val items: List<Item> = listOf(
        Item("midnight", "午夜蓝", R.style.Theme_QinL_Midnight),
        Item("obsidian", "曜石黑", R.style.Theme_QinL_Obsidian),
        Item("daylight", "晨曦白", R.style.Theme_QinL_Daylight),
        Item("ocean", "海洋青", R.style.Theme_QinL_Ocean),
        Item("sunset", "落日橙", R.style.Theme_QinL_Sunset),
    )

    fun currentId(ctx: Context): String {
        val id = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(KEY_THEME, DEFAULT_ID)
        return if (items.any { it.id == id }) id!! else DEFAULT_ID
    }

    fun current(ctx: Context): Item = items.firstOrNull { it.id == currentId(ctx) } ?: items[0]

    fun styleResOf(ctx: Context): Int = current(ctx).styleRes

    /**
     * ⚠ 必须在 super.onCreate() **之前** 调用，否则主题不生效
     *   （Activity 的 window 已经按旧主题初始化了）。
     */
    fun applyBeforeCreate(ctx: Context) {
        ctx.setTheme(styleResOf(ctx))
    }
}

package com.qinl.car.pub

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * ★★★ 3.20.64（用户 2026-10-30）：「更换图标为白色这个，然后把其他两个内置，在设置里面可以更换」。
 *
 * ══ Android 的硬限制 ══
 *   桌面图标是 `AndroidManifest` 里的 `android:icon`，**运行时改不了**。
 *   官方唯一可行做法：同一套代码挂多个 `<activity-alias>`（别名入口），
 *   每个别名带不同 icon；切换 = 用 `PackageManager.setComponentEnabledSetting`
 *   只留一个 ENABLED，其余 DISABLED。
 *   ⇒ 桌面上的图标会先消失、再出现（1~2 秒），属系统行为；设置页里已写明。
 *
 * ══ 三套图标 ══
 *   white 白色经典（白底红 BYD + 车线）—— **默认**
 *   black 黑金赛事（黑底红 BYD + 白车线）
 *   neon  霓虹蓝（深蓝 + 荧光车 + 信号波纹）
 *
 * 图片在 res 的 mipmap 各密度目录（ic_launcher_white / _black / _neon，已裁好、
 * 去白边、四角透明）；adaptive 版在 mipmap-anydpi-v26，前景在 drawable-nodpi 的 ic_fg_*。
 * 别名在 AndroidManifest 里指向它们。
 */
object IconSwitcher {

    private const val PREFS = "qinl_runtime"
    private const val KEY = "icon_variant"
    /** ★★★ 3.20.80（用户）：「保活设置里加个按钮，隐藏最近任务卡片」。 */
    private const val KEY_HIDE = "hide_from_recents"
    /** 自定义图模式下记住当前生效的内置变体（隐藏入口/普通入口都靠它选 alias）。 */
    private const val KEY_BASE = "icon_base_variant"

    data class Variant(
        /** 前端/存档里的稳定 id。 */
        val id: String,
        /** 设置页显示的名。 */
        val name: String,
        /** 一句话说明（有什么区别）。 */
        val desc: String,
        /** AndroidManifest 里 activity-alias 的全名（普通入口，进最近任务）。 */
        val alias: String,
        /** 缩略图（等同桌面图标的 PNG）。 */
        val iconRes: Int,
        /** 同图标、**excludeFromRecents=true** 的隐藏入口（开启「隐藏最近任务卡片」时用）。 */
        val hiddenAlias: String,
    )

    /**
     * ⚠⚠ 缩略图必须用 **drawable/thumb_\***，不能用 **mipmap/ic_launcher_\***。
     *
     * 3.20.64 就踩了这个坑：`R.mipmap.ic_launcher_white` 在 API 26+ 的机器上被解析成
     * `mipmap-anydpi-v26/ic_launcher_white.xml`（adaptive-icon，是个 **XML，不是位图**），
     * `BitmapFactory.decodeResource()` 对它返回 **null** ⇒ thumb() 吐空串 ⇒ 设置页三个图标
     * 全是裂图（用户 2026-10-30 截图）。
     * anydpi 比任何密度目录的优先级都高，所以「同名的 PNG 在 mipmap-xxxhdpi 里躺着」没用。
     * ⇒ 缩略图单独一套名字（drawable-nodpi/thumb_*.png，120px），不会被 v26 的 XML 抢走。
     */
    val ALL = listOf(
        Variant("white", "白色经典", "白底红标，最像原厂", "com.qinl.car.pub.IconWhite", R.drawable.thumb_white, "com.qinl.car.pub.IconWhiteHidden"),
        Variant("black", "黑金赛事", "黑底红标，白色车线", "com.qinl.car.pub.IconBlack", R.drawable.thumb_black, "com.qinl.car.pub.IconBlackHidden"),
        Variant("neon", "霓虹蓝", "深蓝荧光车 + 信号波纹", "com.qinl.car.pub.IconNeon", R.drawable.thumb_neon, "com.qinl.car.pub.IconNeonHidden"),
    )

    /** 默认那套（manifest 里 enabled=true 的就是它）。 */
    const val DEFAULT = "white"

    /**
     * ★★★ 3.20.67（用户 2026-10-30）：「**让用户能自定义图片**」。
     *
     * ⚠ 这是**第四条路**，机制与三套内置完全不同，别混着理解：
     *   · 内置三套 = 换 activity-alias（真·启动图标，桌面那条记录会被系统重建）；
     *   · 自定义图 = Android **不允许**运行时改 alias 的 icon，所以只能走
     *     「桌面快捷方式」（ShortcutManager.requestPinShortcut）—— 用户点一下"添加"，
     *     桌面上出现一张带**他自己那张图**的入口，点击进 MainActivity。
     *   ⇒ 切换自定义时**不动 alias**（继续用原来那套做应用列表入口），只钉一张快捷方式。
     *     桌面最终看到的是自定义图（用户要的那个效果），应用抽屉里还是内置图。
     *
     * 同一张图同时给：通知大图标 / 媒体卡片封面 / 桌面快捷方式 —— 三处必须同源，
     * 否则用户会说"我换了图，通知里还是旧的"。
     */
    const val CUSTOM = "custom"

    /** 自定义图落盘位置（私有目录，卸载即清；重装靠存档里的 b64 重建，见 [restoreCustom]）。 */
    private const val CUSTOM_FILE = "icon_custom.png"

    /** 自定义图在存档里带一份 192px 的小样（base64）—— 512px 原图太大，prefs 装不下。 */
    private const val KEY_CUSTOM_B64 = "icon_custom_b64"

    /** 512 = 桌面图标/通知大图都够用；96 = 设置页缩略图。 */
    private const val CUSTOM_PX = 512
    /**
     * ★ 3.20.68（用户 2026-10-30「在检查所有新增的配置。有没有同步到配置自动保存和读取」）：
     *   这份小样要**随存档上云**，所以体积是硬约束 —— 存档按 700 字符分片、
     *   读回时只取最近 40 条消息（≈28KB 上限）。原值 192px PNG 实测 40~70KB，
     *   光它一项就能把分片数顶到 100+ ⇒ 整份存档读不回来（比丢图标更糟）。
     *   ⇒ 128px + 有损 WebP(80)：典型 4~8KB base64，总共十几片，稳稳在窗口内。
     *   重装后重建出来的图标会比原图略糊 —— 但桌面图标本来就 48~108px，看不出来。
     */
    private const val CUSTOM_SNAP_PX = 128

    /**
     * ★★★ 3.20.80：是否开启「隐藏最近任务卡片」。
     * 开启 = 桌面入口改用 excludeFromRecents=true 的隐藏 alias，App 不进多任务列表，
     * 用户无法从最近任务划掉它（正好堵住「划掉卡片后保活拉不起来」）。
     */
    fun isHideRecents(ctx: Context): Boolean = try {
        prefs(ctx).getBoolean(KEY_HIDE, false)
    } catch (_: Throwable) {
        false
    }

    /**
     * ★★★ 3.20.81（用户）：开关「隐藏最近任务卡片」。
     *
     * 改版说明：3.20.80 用 excludeFromRecents 的隐藏 alias 实现 —— 切换 alias 会禁用**当前
     * 正在运行的组件**，于是「点开开关 App 直接关闭」；且部分 ROM 切到隐藏入口后报告 launcherCount=0，
     * 触发 [sync] 回退、把开关重置成关，于是「切后台依旧有卡片」。**两个根因都在 alias 方案本身。**
     *
     * 现改为**只在运行时生效**：本函数只落盘开关，绝不再碰组件 / 不动图标 / 不重启进程。真正的
     * 「切后台移除卡片」由 MainActivity.onUserLeaveHint / onBackPressed 调用 setRecentsHidden(true)
     * （AppTask.setExcludeFromRecents）完成 —— 只把任务从多任务列表移除，进程与前台保活服务都不受影响。
     */
    fun setHideRecents(ctx: Context, hide: Boolean) {
        val old = isHideRecents(ctx)
        try {
            prefs(ctx).edit().putBoolean(KEY_HIDE, hide).apply()
        } catch (_: Throwable) {
        }
        if (old == hide) return
        AppLog.add("外观：隐藏最近任务卡片 → ${if (hide) "开" else "关"}（运行时生效，下次切后台移除卡片）")
    }

    /**
     * ★★★ 3.20.80：当前生效的**内置**变体 id（custom 模式下回落到记住的 base 变体）。
     * 用来决定启用哪个 alias——普通入口还是隐藏入口都按它选。
     */
    fun baseVariant(ctx: Context): String {
        val want = try {
            prefs(ctx).getString(KEY, DEFAULT) ?: DEFAULT
        } catch (_: Throwable) {
            DEFAULT
        }
        if (want != CUSTOM) return want
        val base = try {
            prefs(ctx).getString(KEY_BASE, "") ?: ""
        } catch (_: Throwable) {
            ""
        }
        return if (ALL.any { it.id == base }) base else DEFAULT
    }

    /** 组件是否被**显式**设为 ENABLED。 */
    private fun enabledOf(pm: PackageManager, cn: ComponentName): Boolean {
        return try {
            pm.getComponentEnabledSetting(cn) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 组件此刻**实际**是否可用 —— 把 COMPONENT_ENABLED_STATE_DEFAULT 也算进来。
     *
     * DEFAULT = 跟随 AndroidManifest：三个普通入口里只有白（[DEFAULT]）是 enabled=true，
     * 三个隐藏入口全是 enabled=false。只看 ENABLED 会把"从没被显式启用过"的白色入口
     * 判成禁用（首装 / 清数据后 stateText 会显示三套全禁，与桌面事实相反）。
     */
    private fun activeOf(pm: PackageManager, ctx: Context, alias: String, manifestOn: Boolean): Boolean {
        val st = try {
            pm.getComponentEnabledSetting(ComponentName(ctx.packageName, alias))
        } catch (_: Throwable) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        return when (st) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> manifestOn
            else -> false
        }
    }

    private fun enable(pm: PackageManager, ctx: Context, alias: String) {
        pm.setComponentEnabledSetting(
            ComponentName(ctx.packageName, alias),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP
        )
    }

    private fun disable(pm: PackageManager, ctx: Context, alias: String) {
        pm.setComponentEnabledSetting(
            ComponentName(ctx.packageName, alias),
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
    }

    /**
     * 把桌面入口收敛到**唯一** [target]：先启用目标，再禁用其余 5 个（3 普通 + 3 隐藏）。
     * ⚠ 顺序死规定 —— 反过来会出现"一个入口都没有"的瞬间，部分启动器会把图标从桌面清掉。
     * ⚠ 全程 DONT_KILL_APP：绝不重启进程（重启会掐断蓝牙长连接）。
     */
    private fun converge(pm: PackageManager, ctx: Context, target: String) {
        enable(pm, ctx, target)
        for (v in ALL) {
            for (a in listOf(v.alias, v.hiddenAlias)) {
                if (a != target) disable(pm, ctx, a)
            }
        }
    }

    /** 当前应当生效的内置变体（custom 模式下按记住的 base 变体选 alias）。 */
    private fun targetVariant(ctx: Context): Variant {
        val base = baseVariant(ctx)
        return ALL.firstOrNull { it.id == base } ?: ALL.first { it.id == DEFAULT }
    }

    /**
     * ★★★ 3.20.80：把桌面入口收敛到「(base 变体) × (hide 开关)」对应的唯一 alias。
     *
     * 这是**唯一**的落地实现：换图标（[apply]）、开关隐藏最近任务（[setHideRecents]）、
     * 开机自愈（[selfHeal]）全部走这里，禁止各自再写一份（3.20.80 初版 selfHeal 就复制过一遍，
     * 结果 0 入口回退保护只有 sync 有、自愈路径没有）。
     *
     * 回退保护（两级）：
     *   1. 隐藏入口启用后系统报 0 个 LAUNCHER 入口 ⇒ 部分 ROM 不认 `excludeFromRecents` 的
     *      alias。回退到同变体的**普通入口**，并把 hide 开关落盘改回 false —— 否则下次启动
     *      自愈又会切回隐藏入口、再失败一次，桌面图标每启动重建一遍。
     *   2. 普通入口也是 0（某 ROM 把组件状态整个清了）⇒ 退回 manifest 默认的白色入口，
     *      先保证桌面上有东西。
     *
     * @return true = 系统报告桌面入口数 ≥ 1（false 时调用方应提示用户手动放回桌面）。
     */
    /**
     * ★★★ 3.20.81：把桌面入口收敛到「当前图标变体」对应的**普通** alias。
     *
     * 3.20.80 这版还按 hide 开关在「普通 / 隐藏(excludeFromRecents)」alias 间切换 —— 那是
     * 「隐藏最近任务卡片」的错误实现（见 [setHideRecents]）。3.20.81 起隐藏卡片改为运行时处理，
     * 桌面入口**只按图标变体选**，与 hide 开关彻底解耦：换图标 / 开机自愈都不会再动隐藏入口，
     * 也就不会再出现「点开关 App 关闭」「切后台卡片还在」这两个毛病。
     *
     * @return true = 系统报告桌面入口数 ≥ 1（false 时调用方应提示用户手动放回桌面）。
     */
    fun sync(ctx: Context): Boolean {
        val pm = ctx.packageManager
        val tv = targetVariant(ctx)
        return try {
            converge(pm, ctx, tv.alias)
            var n = launcherCount(ctx)
            if (n == 0) {
                val white = ALL.first { it.id == DEFAULT }
                converge(pm, ctx, white.alias)
                try {
                    prefs(ctx).edit()
                        .putString(KEY, DEFAULT)
                        .putString(KEY_BASE, DEFAULT)
                        .apply()
                } catch (_: Throwable) {
                }
                AppLog.add("外观：桌面入口仍为 0 → 已退回默认白色入口")
            }
            nudgeLauncher(ctx)
            val count = launcherCount(ctx)
            AppLog.add("外观：桌面入口已同步（${tv.name}，系统入口数=$count）")
            count != 0
        } catch (t: Throwable) {
            AppLog.add("外观：同步桌面入口失败 ${t.javaClass.simpleName} ${t.message ?: ""}")
            false
        }
    }

    /**
     * 当前生效的那套。
     *
     * ⚠ 不读 prefs 作准 —— 组件开关是 **PackageManager 的状态**，清数据不会重置它，
     *   而 prefs 会被清掉。只以系统状态为准，否则会出现"设置页说是白的、桌面是黑的"。
     */
    fun current(ctx: Context): String {
        // ★ 3.20.67：自定义图没有 alias，只能靠 prefs 记；且必须文件真的在（否则等于没图）
        if (customReady(ctx) && prefs(ctx).getString(KEY, "") == CUSTOM) return CUSTOM
        val pm = ctx.packageManager
        // ★ 3.20.80：普通入口与隐藏入口**成对**识别 —— 任一被显式启用都算该变体生效
        for (v in ALL) {
            if (enabledOf(pm, ComponentName(ctx.packageName, v.alias))
                || enabledOf(pm, ComponentName(ctx.packageName, v.hiddenAlias))
            ) return v.id
        }
        // 全都是 DEFAULT（从没切过 / 清过数据）⇒ 只有 manifest 里 enabled=true 的那套（白色）在生效
        return DEFAULT
    }

    /**
     * ★★★ 3.20.65：入口自愈 —— 在 `QinlApp.onCreate` 里跑一次。
     *
     * 为什么必须有：桌面图标全靠 alias 的启用状态。只要出现「三个都 DISABLED」（切换中途进程被杀、
     * 某 ROM 清理组件状态、用户手动禁用了别名），这个包就在桌面上**彻底没有入口**——
     * 用户找不到 App、也不知道该去哪恢复，只能靠应用列表或最近任务碰运气。
     * 这里把三种异常状态一次性兜住：
     *   · 0 个启用 ⇒ 按存档/prefs 里记的那套（没有就白色）重新启用；
     *   · 多个启用 ⇒ 只留 prefs 记的那个（切换被中断会留下两个图标）；
     *   · 1 个启用但与 prefs 不符 ⇒ 以**系统状态**为准回写 prefs（清数据后 prefs 会丢，系统状态才是真的）。
     * 全过程静默，只往运行日志写一行。
     */
    fun selfHeal(ctx: Context) {
        try {
            val pm = ctx.packageManager
            // ★ 3.20.80：自愈口径与换图标**完全一致** = 「(base 变体) × (hide 开关)」唯一 alias。
            //   这里先纯读判断是否真的异常，正常状态下一次 PackageManager 写都不做
            //   （写了会让桌面重建图标，白白闪一下）；确认异常才交给 [sync] 收敛 —— 连同
            //   0 入口回退保护一起复用，自愈路径不再单独复制一遍切换逻辑。
            val tv = targetVariant(ctx)
            // ★ 3.20.81：自愈口径与 [sync] 完全一致 = 只按图标变体选**普通** alias，
            //   不再考虑 hide 开关（隐藏最近任务已改运行时处理）。任何隐藏入口若被启用都视为异常。
            val target = tv.alias
            var bad = false
            for (v in ALL) {
                if (activeOf(pm, ctx, v.alias, v.id == DEFAULT) != (v.alias == target)) bad = true
                if (activeOf(pm, ctx, v.hiddenAlias, false) != false) bad = true
            }
            if (bad) {
                sync(ctx)
                AppLog.add("外观：自愈 → 桌面入口已收敛为「${tv.name}」")
            }
            // ★ 3.20.67：重装后 filesDir 会清空，但存档里带了 128px 小样 ⇒ 重建自定义图文件
            restoreCustom(ctx)
        } catch (_: Throwable) {
        }
    }

    /**
     * 切到某一套。
     *
     * 顺序死规定：**先启用目标，再禁用其它** —— 反过来会出现"一个入口都没有"的瞬间，
     * 部分启动器会把图标从桌面清掉（用户得自己重新拖出来）。
     */
    fun apply(ctx: Context, id: String): Boolean {
        // ★ 3.20.67：自定义图 —— 只记 prefs + 钉一张快捷方式，**不动 alias**
        //   （alias 的 icon 运行时改不了，动了只会让桌面图标变成内置那套，看着像"没生效"）
        if (id == CUSTOM) {
            val f = customFile(ctx)
            if (!f.exists() || f.length() <= 0L) {
                AppLog.add("外观：还没选自定义图片 → 忽略")
                return false
            }
            prefs(ctx).edit().putString(KEY, CUSTOM).apply()
            AppLog.add("外观：已切到自定义图片（桌面入口由快捷方式承载）")
            return sync(ctx)   // ★ 3.20.80：仍要按 hide 开关把 base alias 同步到正确入口
        }
        val target = ALL.firstOrNull { it.id == id } ?: return false
        // ★ 3.20.80：切内置图标 = 记下变体 + 同步入口（sync 内部按 hide 开关选普通/隐藏 alias）
        prefs(ctx).edit().putString(KEY, target.id).putString(KEY_BASE, target.id).apply()
        return sync(ctx)
    }

    /**
     * 诊断用一句话：当前是哪套 + 三套的组件状态 + 系统报告的入口数。
     * 排查「切完桌面没图标」时，这一行能直接区分是"组件被禁了"还是"桌面没刷新"。
     */
    fun stateText(ctx: Context): String {
        return try {
            val pm = ctx.packageManager
            val parts = StringBuilder()
            for (v in ALL) {
                // ★ 3.20.80：普通 / 隐藏**成对**上报，且按"实际可用"算（DEFAULT 回落到 manifest）
                val a = activeOf(pm, ctx, v.alias, v.id == DEFAULT)
                val h = activeOf(pm, ctx, v.hiddenAlias, false)
                if (parts.isNotEmpty()) parts.append("，")
                parts.append("${v.name}=主${if (a) "启用" else "禁用"}/隐${if (h) "启用" else "禁用"}")
            }
            val curId = current(ctx)
            val curName = if (curId == CUSTOM) "自定义图片"
            else ALL.firstOrNull { it.id == curId }?.name ?: "?"
            val hideTag = if (isHideRecents(ctx)) "开" else "关"
            val n = launcherCount(ctx)
            val warn = if (n == 0) "｜⚠桌面当前没有入口，重开一次 App 触发自愈" else ""
            "当前=$curName｜隐藏最近任务=$hideTag｜$parts｜系统入口数=$n$warn"
        } catch (_: Throwable) {
            "读取失败"
        }
    }

    /**
     * ★★★ 3.20.66（用户 2026-10-30）：「**这里的图标还是没有改变**」（附图：桌面上一个图标都没有）。
     *
     * 把图标"钉"回桌面。为什么需要它：
     *   切别名会让桌面上那条入口记录失效并重建 —— 部分国产桌面（华为 / 荣耀 / 小米…）
     *   收到 PACKAGE_CHANGED 后**只删旧条目、不自动放新条目**，用户看到的就是
     *   "桌面上一个图标都没有，只能从应用列表进"。
     *   Android 8+ 的 `requestPinShortcut` 会弹一次系统确认框，用户点"添加"就回来了。
     *
     * ⚠ 生成的是**快捷方式**（右下角带个小角标），不是真正的启动图标 —— 这是系统限制，
     *   做不出"和原生图标一模一样"的效果。但没有它，用户只能在应用列表里长按拖出来。
     *
     * @return 给人看的一句话（前端直接 toast）
     */
    fun requestPin(ctx: Context): String {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) {
            return "这个系统不支持一键放桌面，请到应用列表里长按「BYD 控车」拖到桌面"
        }
        return try {
            val sm = ctx.getSystemService(android.content.pm.ShortcutManager::class.java)
                ?: return "系统不支持快捷方式，请到应用列表里长按「BYD 控车」拖到桌面"
            if (!sm.isRequestPinShortcutSupported) {
                return "这个桌面不支持一键放桌面，请到应用列表里长按「BYD 控车」拖到桌面"
            }
            val cur = current(ctx)
            // ★ 3.20.67：自定义图优先；没自定义就按当前那套内置
            val icon = if (cur == CUSTOM) customBitmap(ctx, 192) else null
            // ★ 3.20.80：落点**永远**取当前实际生效的 alias —— 隐藏最近任务开着时是 *Hidden 那个，
            //   内置模式也一样（原先内置分支写死 .alias，隐藏模式下那条 alias 是 DISABLED，
            //   钉出来的快捷方式点下去毫无反应）。
            val launchAlias = liveAlias(ctx)
            val i = android.content.Intent(android.content.Intent.ACTION_MAIN)
                .setClassName(ctx.packageName, launchAlias)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            // ★★★ 3.20.67（用户 2026-10-30）：「**桌面 app 快捷方式 不要带括号后缀啊**」
            //   原来 shortLabel=BYD 控车、longLabel=BYD 控车（白色经典）——
            //   部分桌面优先显示 longLabel 或把 longLabel 挂成副标题，用户就看到括号。
            //   ⇒ 两个 label 一律「BYD 控车」，一个括号都不要。
            val label = "BYD 控车"
            val sc = android.content.pm.ShortcutInfo.Builder(ctx, "qinl_icon_pin")
                .setShortLabel(label)
                .setLongLabel(label)
                // ⚠ 必须用位图（drawable/thumb_* 或用户图）。mipmap/ic_launcher_* 在 API26+
                //   是 adaptive-icon XML，Icon.createWithResource 对它会抛 IllegalArgumentException。
                .setIcon(
                    if (icon != null) android.graphics.drawable.Icon.createWithBitmap(icon)
                    else android.graphics.drawable.Icon.createWithResource(ctx, thumbResOf(cur))
                )
                .setIntent(i)
                .build()
            if (sm.requestPinShortcut(sc, null)) "已请求添加 —— 看桌面上弹出的确认框，点「添加」"
            else "请求被系统拒绝，请到应用列表里长按「BYD 控车」拖到桌面"
        } catch (t: Throwable) {
            AppLog.add("外观：请求放回桌面失败 ${t.javaClass.simpleName} ${t.message ?: ""}")
            "请求失败（${t.javaClass.simpleName}），请到应用列表里长按「BYD 控车」拖到桌面"
        }
    }

    // ── ★★★ 3.20.67：自定义图片 ────────────────────────────────────────

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun customFile(ctx: Context) = java.io.File(ctx.filesDir, CUSTOM_FILE)

    /** 自定义图是否可用（文件在、非空）。 */
    fun customReady(ctx: Context): Boolean {
        val f = customFile(ctx)
        return f.exists() && f.length() > 0L
    }

    /** 当前生效的那个 alias 全名（普通 / 隐藏成对判断；pin 桌面快捷方式也用它当落点）。 */
    private fun liveAlias(ctx: Context): String {
        val pm = ctx.packageManager
        val tv = targetVariant(ctx)
        // ★ 3.20.81：隐藏最近任务已改运行时处理，隐藏 alias 不再承担入口职责，
        // 落点永远取普通 alias（隐藏入口恒为 DISABLED，钉它点下去毫无反应）。
        val want = tv.alias
        if (activeOf(pm, ctx, want, tv.id == DEFAULT)) return want
        for (v in ALL) {
            if (activeOf(pm, ctx, v.alias, v.id == DEFAULT)) return v.alias
        }
        return tv.alias
    }

    /** id → 缩略图资源；custom 没有资源（返回白色那套，仅作兜底）。 */
    private fun thumbResOf(id: String): Int =
        ALL.firstOrNull { it.id == id }?.iconRes ?: ALL[0].iconRes

    /** 读自定义图（等比缩到 [size]）。block body —— expression body 里不许 return。 */
    fun customBitmap(ctx: Context, size: Int): Bitmap? {
        return try {
            val f = customFile(ctx)
            if (!f.exists() || f.length() <= 0L) return null
            val raw = BitmapFactory.decodeFile(f.absolutePath) ?: return null
            if (raw.width == size && raw.height == size) raw
            else {
                val sc = Bitmap.createScaledBitmap(raw, size, size, true)
                if (sc !== raw) raw.recycle()
                sc
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * ★★★ 3.20.67（用户 2026-10-30）：「**让用户能自定义图片**」。
     *
     * 处理口径：**居中裁成正方形**（桌面图标 / 通知大图都是方的，直接拉伸会变形）
     * → 缩到 512 → PNG 落盘。
     * 同时把 192px 小样 base64 存进 prefs（[KEY_CUSTOM_B64]）：
     * 配置文件在私有目录、卸载就没了，但配置存档会把这个 key 一起带走
     * ⇒ 重装后 [restoreCustom] 能凭小样重建。
     *
     * @return true = 存好了
     */
    fun saveCustom(ctx: Context, uri: android.net.Uri): Boolean {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return false
            var sample = 1
            while (opts.outWidth / (sample * 2) >= CUSTOM_PX && opts.outHeight / (sample * 2) >= CUSTOM_PX) {
                sample *= 2
            }
            val dec = BitmapFactory.Options().apply { inSampleSize = sample }
            val src = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, dec) }
                ?: return false
            val sq = cropSquare(src)
            if (sq !== src) src.recycle()
            val out = Bitmap.createScaledBitmap(sq, CUSTOM_PX, CUSTOM_PX, true)
            if (out !== sq) sq.recycle()
            customFile(ctx).outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
            try {
                val snap = Bitmap.createScaledBitmap(out, CUSTOM_SNAP_PX, CUSTOM_SNAP_PX, true)
                val bos = ByteArrayOutputStream()
                // ★ 3.20.68：PNG → 有损 WebP(80)。同一张 128px 图标，PNG 约 24KB、WebP 约 5KB，
                //   而这份小样是要进云端存档的（体积直接决定分片数，见 [CUSTOM_SNAP_PX]）。
                //   BitmapFactory.decodeByteArray 自动识别 WebP，[restoreCustom] 不用改。
                snap.compress(Bitmap.CompressFormat.WEBP, 80, bos)
                prefs(ctx).edit()
                    .putString(KEY_CUSTOM_B64, Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP))
                    .putString(KEY, CUSTOM)
                    .apply()
                if (snap !== out) snap.recycle()
            } catch (_: Throwable) {
            }
            out.recycle()
            AppLog.add("外观：已保存自定义图标（${CUSTOM_PX}×${CUSTOM_PX}）")
            true
        } catch (t: Throwable) {
            AppLog.add("外观：保存自定义图标失败 ${t.javaClass.simpleName} ${t.message ?: ""}")
            false
        }
    }

    /** 居中裁成正方形（不缩放）。 */
    private fun cropSquare(src: Bitmap): Bitmap {
        val side = minOf(src.width, src.height)
        val x = (src.width - side) / 2
        val y = (src.height - side) / 2
        return try {
            Bitmap.createBitmap(src, x, y, side, side)
        } catch (_: Throwable) {
            src
        }
    }

    /** 重装后从 prefs 里的小样重建自定义图文件（只在缺文件时做，绝不覆盖用户新选的图）。 */
    fun restoreCustom(ctx: Context) {
        try {
            if (customReady(ctx)) return
            val b64 = prefs(ctx).getString(KEY_CUSTOM_B64, "") ?: ""
            if (b64.isBlank()) return
            val bytes = Base64.decode(b64, Base64.NO_WRAP)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
            val out = Bitmap.createScaledBitmap(bmp, CUSTOM_PX, CUSTOM_PX, true)
            customFile(ctx).outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
            AppLog.add("外观：自定义图标已从存档重建（${CUSTOM_PX}px）")
        } catch (_: Throwable) {
        }
    }

    /** 删掉自定义图（前端「恢复内置图标」用）。 */
    fun clearCustom(ctx: Context) {
        try {
            customFile(ctx).delete()
            prefs(ctx).edit().remove(KEY_CUSTOM_B64).remove(KEY).apply()
            AppLog.add("外观：已清除自定义图标")
        } catch (_: Throwable) {
        }
    }

    /**
     * ★★★ 3.20.67：**当前生效图标的位图** —— 通知大图标 / 媒体卡片封面 / 桌面快捷方式
     * 三处都从这里取，保证「用户换的图和 App 里显示的一致」。
     *
     * 自定义图优先；否则用那套内置的位图（drawable/thumb_*，位图，不是 adaptive XML）。
     *
     * ⚠ 必须缓存：前台通知按 500ms 心跳重建，每次都 decode 文件/fi 资源会白白耗电。
     *   缓存键 = 变体 id + 尺寸 + （自定义时）文件修改时间 —— 用户换图后自动失效。
     */
    @Volatile private var bmpCache: Bitmap? = null
    @Volatile private var bmpCacheKey: String = ""

    fun activeBitmap(ctx: Context, size: Int = 256): Bitmap? {
        return try {
            val id = current(ctx)
            val stamp = if (id == CUSTOM) {
                val f = customFile(ctx)
                if (f.exists()) f.lastModified() else 0L
            } else 0L
            val key = "$id|$size|$stamp"
            bmpCache?.let { if (bmpCacheKey == key) return it }
            val bmp: Bitmap? = if (id == CUSTOM) {
                customBitmap(ctx, size)
            } else {
                val raw = BitmapFactory.decodeResource(ctx.resources, thumbResOf(id))
                if (raw == null) null
                else if (raw.width == size) raw
                else Bitmap.createScaledBitmap(raw, size, size, true)
            }
            if (bmp != null) {
                bmpCache = bmp
                bmpCacheKey = key
            }
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * ★★★ 3.20.68（用户 2026-10-30）：「**再检查一下通知栏。APP 图标没有跟随用户自定义**」
     *
     * ══ 为什么 3.20.67 那次没解决 ══
     *   3.20.67 只把 **largeIcon**（通知右侧那块方图）换成了用户图，
     *   而通知左侧 / 状态栏那一枚是 **smallIcon** —— 它一直写死 `ic_w_cover_car`（一辆白车）。
     *   用户看通知，第一眼看到的就是那枚小图标 ⇒ "我换了图，通知栏还是原来的"。
     *
     * ══ 物理限制（必须说清楚，不许糊）══
     *   `smallIcon` 在 Android 上**只能是单色剪影**：系统只取位图的 **alpha 通道**、
     *   RGB 一律丢弃并重新染色（状态栏白/黑、通知栏强调色）。所以这里做不出"彩色用户图"，
     *   能做的就是**把当前图标变成剪影** —— 形状来自用户那张图，这才是"跟随"。
     *
     * ══ 怎么剪 ══
     *   · 先算整图平均亮度：**浅底图**取 `alpha = 255 - 亮度`（暗的主体留下，白底去掉）；
     *     **深底图**反过来（亮的主体留下）。两种都能得到"主体剪影"，不用让用户自己挑。
     *   · 剪完检查覆盖率：> 80% 等于一个实心方块、< 4% 等于什么都没有 ⇒ 这两档都算失败，
     *     退回内置那枚车形线稿（宁可保持原样，也不给用户一坨白块）。
     *
     * ⚠ 必须缓存：前台通知 2 秒重建一次，每次都 getPixels 一遍纯属白耗电。
     *   缓存键跟 [activeBitmap] 一致（变体 + 尺寸 + 自定义图文件时间）。
     */
    @Volatile private var smallCache: Bitmap? = null
    @Volatile private var smallCacheKey: String = ""

    /**
     * 当前图标 → 通知栏用的单色小图标（Bitmap）；拿不到就 null（调用方回退内置车形）。
     * ⚠ 返回 Bitmap 而不是 `Icon`：调用方是 `NotificationCompat.Builder`，它只吃 `IconCompat`。
     */
    fun smallBitmap(ctx: Context, size: Int = 96): Bitmap? {
        return try {
            val id = current(ctx)
            val stamp = if (id == CUSTOM) {
                val f = customFile(ctx)
                if (f.exists()) f.lastModified() else 0L
            } else 0L
            val key = "$id|$size|$stamp"
            smallCache?.let { if (smallCacheKey == key) return it }
            val src = activeBitmap(ctx, size) ?: return null
            val sil = silhouette(src) ?: return null
            smallCache = sil
            smallCacheKey = key
            sil
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 位图 → 单色剪影（RGB 全白，alpha 承载形状）。
     * @return null = 这图剪不出可辨识的形状（不是纯色块就是几乎全空）
     */
    private fun silhouette(src: Bitmap): Bitmap? {
        val n = 96
        val bmp = if (src.width == n && src.height == n) src
        else Bitmap.createScaledBitmap(src, n, n, true)
        val px = IntArray(n * n)
        bmp.getPixels(px, 0, n, 0, 0, n, n)
        if (bmp !== src) bmp.recycle()

        var sum = 0
        for (p in px) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            sum += (r * 299 + g * 587 + b * 114) / 1000
        }
        val avg = sum / px.size
        val lightBg = avg > 140          // 浅底 ⇒ 留暗色主体

        var on = 0
        for (i in px.indices) {
            val p = px[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val lum = (r * 299 + g * 587 + b * 114) / 1000
            var a = if (lightBg) 255 - lum else lum
            // 透明像素（自适应前景那种挖空）也要尊重：本来就透明就别补回来
            val srcA = (p ushr 24) and 0xFF
            a = a * srcA / 255
            px[i] = (a shl 24) or 0x00FFFFFF
            if (a > 96) on++
        }
        val cover = on.toFloat() / px.size
        if (cover < 0.04f || cover > 0.80f) {
            AppLog.add("外观：这张图剪成通知小图标效果不好（覆盖 ${(cover * 100).toInt()}%）→ 用内置车形")
            return null
        }
        val out = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, n, 0, 0, n, n)
        return out
    }

    /**
     * 踢一脚桌面刷新。
     *
     * `setComponentEnabledSetting` 只改组件状态，部分桌面不会因此重建桌面条目
     * （尤其华为/荣耀：别名禁了以后那条记录就没了，再启用也不回来）。
     * 把**应用自身**的启用状态重设一遍会让 PackageManager 广播 PACKAGE_CHANGED，
     * 桌面收到后才会重新解析入口 —— 这是这类"换图标"App 的通用做法。
     * ⚠ DONT_KILL_APP：绝不重启进程（重启会掐断蓝牙长连接）。
     */
    private fun nudgeLauncher(ctx: Context) {
        try {
            ctx.packageManager.setApplicationEnabledSetting(
                ctx.packageName,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
        } catch (_: Throwable) {
        }
    }

    /** 这个包当前有几个 MAIN/LAUNCHER 入口（= 桌面上应该有几个图标）。 */
    private fun launcherCount(ctx: Context): Int = try {
        val i = android.content.Intent(android.content.Intent.ACTION_MAIN)
            .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            .setPackage(ctx.packageName)
        ctx.packageManager.queryIntentActivities(i, 0).size
    } catch (_: Throwable) {
        -1   // 查不动就别当 0 处理，避免误回滚
    }

    /**
     * 给设置页的列表：id / 名称 / 说明 / 是否当前 / 缩略图（base64 PNG data URL）。
     *
     * 为什么发 base64：WebView 里没法直接引用 `@mipmap/...`。
     * 单张 96px PNG ≈ 8~15KB，三张一起发一次，可接受（只在打开设置页时调）。
     */
    fun listJson(ctx: Context): String {
        val cur = current(ctx)
        val arr = JSONArray()
        for (v in ALL) {
            val o = JSONObject()
                .put("id", v.id)
                .put("name", v.name)
                .put("desc", v.desc)
                .put("cur", v.id == cur)
                .put("img", thumb(ctx, v.iconRes))
            arr.put(o)
        }
        // ★ 3.20.67：第四项 = 自定义图片（用户「让用户能自定义图片」）
        arr.put(
            JSONObject()
                .put("id", CUSTOM)
                .put("name", "自定义图片")
                .put(
                    "desc",
                    if (customReady(ctx)) "你自己的图 · 点一下换一张" else "点一下从相册选一张图"
                )
                .put("cur", cur == CUSTOM)
                .put("img", thumbBmp(ctx, customBitmap(ctx, 96)))
        )
        return JSONObject().put("cur", cur).put("list", arr).toString()
    }

    /** ⚠ 必须用 block body：expression body 里不允许 `return`（3.20.62 在 isScreenOff() 上踩过）。 */
    private fun thumb(ctx: Context, res: Int): String {
        return try {
            thumbBmp(ctx, BitmapFactory.decodeResource(ctx.resources, res))
        } catch (t: Throwable) {
            AppLog.add("外观：缩略图异常 ${t.javaClass.simpleName} ${t.message ?: ""}")
            ""
        }
    }

    /** 位图 → 96px PNG data URL（空位图返回空串，前端会画占位块，不留裂图）。 */
    private fun thumbBmp(ctx: Context, bmp: Bitmap?): String {
        return try {
            if (bmp == null) {
                ""
            } else {
                val scaled = Bitmap.createScaledBitmap(bmp, 96, 96, true)
                val bos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.PNG, 92, bos)
                if (scaled !== bmp) scaled.recycle()
                "data:image/png;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
            }
        } catch (t: Throwable) {
            AppLog.add("外观：缩略图异常 ${t.javaClass.simpleName} ${t.message ?: ""}")
            ""
        }
    }
}

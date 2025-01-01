package com.qinl.car.pub

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

/**
 * 后台保活助手 —— 处理「系统级白名单」这件事。
 *
 * ★ 为什么必须有这个类（用户 2026-09-18：「划掉 App 后解锁失效」）：
 *   代码层面能做的是「服务不随任务划掉而停止 + 被杀后自动复活」，
 *   但国产 ROM（小米/华为/OPPO/vivo…）还有一道「省电管控」在外面：
 *     ① 没进电池优化白名单 → 锁屏几分钟后整包被冻结/清理；
 *     ② 没给自启动权限 → 被杀之后不许任何组件自动起来。
 *   这两项**只能由用户在系统设置里点一下**，App 无法自行绕过（这是 Android 的设计）。
 *   所以这里做的是「帮用户跳到那个设置页」，把路径从"翻五层菜单"缩短成"点一下"。
 *
 * ★ 各厂商的 Activity 类名是社区长期维护的经验值，会随系统版本变化。
 *   所以每个候选都 try/catch，失败就试下一个，最后一定兜底到「应用详情页」——
 *   兜底页任何机型都有，用户在那里也能手动找到权限和电池设置。
 */
object KeepAliveHelper {

    private const val TAG = "QinlKeepAlive"

    /** 当前是否已在电池优化白名单里（= 系统不会因为省电而冻结本应用） */
    fun isIgnoringBatteryOptimizations(ctx: Context): Boolean {
        return try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(ctx.packageName)
        } catch (t: Throwable) {
            // 查不出来时返回 true：宁可少弹一次提示，也别拿错误的状态去吓用户
            Log.w(TAG, "查询电池优化状态失败", t)
            true
        }
    }

    // ── ★★★ 3.14.46：白名单的「本地记录兜底」（修「每次开 App 都弹电池优化页」）──

    /**
     * 为什么必须有这一层 —— 这是**厂商 ROM 的已知缺陷，不是我们的 bug**：
     *
     * 小米 MIUI/HyperOS、华为 EMUI、魅族等 ROM 上，即使用户在系统里把本应用设成
     * 「省电策略 → 无限制」，`PowerManager.isIgnoringBatteryOptimizations()` 也**恒返回 false**
     * —— 因为厂商自己的省电策略与 AOSP 的 Doze 白名单是**两套互不同步的东西**。
     * 社区一致结论：「Unfortunately there is no way to solve this」（无法用代码修）。
     *
     * 现象：用户明明设了「无限制」，App 每次启动还是弹电池优化页 —— 就是本项造成的。
     *
     * ⇒ 对策（与 CDM 的 everAsked 门控同构）：**引导过一次就落盘记下**，
     *   之后不再自动弹，状态按「已处理」显示；设置页保留手动入口，随时可重开。
     */
    private const val PREFS = "qinl_keepalive"
    private const val KEY_BA_PROMPTED = "battery_prompted"

    /** 是否已经引导过用户去设置电池优化（用户被弹过一次就为 true） */
    fun batteryPrompted(ctx: Context): Boolean = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_BA_PROMPTED, false)
    } catch (_: Throwable) {
        false
    }

    fun markBatteryPrompted(ctx: Context) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_BA_PROMPTED, true).apply()
        } catch (_: Throwable) {
        }
    }

    fun resetBatteryPrompted(ctx: Context) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_BA_PROMPTED, false).apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * ★ 3.14.46：对外统一的「白名单是否就绪」判据 —— 系统能查到 **或** 本地记过。
     * 国产 ROM 上只认前者会永远判「未加白」，所以必须带上本地兜底。
     */
    fun isBatteryOk(ctx: Context): Boolean =
        isIgnoringBatteryOptimizations(ctx) || batteryPrompted(ctx)

    /**
     * 申请加入电池优化白名单。会弹一个系统对话框（"是否允许应用始终在后台运行"），
     * 用户点「允许」即可 —— 一次性动作，不用去翻设置菜单。
     *
     * ⚠ 部分 ROM（尤其国内定制版）没有实现这个对话框，会抛 ActivityNotFoundException，
     *   此时退到电池优化设置列表页，让用户自己找到本应用。
     */
    fun requestIgnoreBatteryOptimizations(activity: Activity) {
        try {
            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:${activity.packageName}"))
            activity.startActivity(i)
            return
        } catch (t: Throwable) {
            Log.i(TAG, "直接申请不受限失败，改用设置列表页", t)
        }
        try {
            activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (t: Throwable) {
            Log.w(TAG, "电池优化设置页也打不开，退到应用详情页", t)
            openAppDetails(activity)
        }
    }

    /**
     * 跳到本机「自启动 / 后台运行」管理页。
     *
     * @return true 表示成功打开了某个厂商页面（打开即算成功，用户自己决定勾不勾）；
     *         false 表示所有已知入口都不存在 —— 调用方应提示用户手动去找。
     */
    fun openAutoStartSettings(activity: Activity): Boolean {
        // 本厂商的入口排在最前，其余作为兜底（刷过 ROM 的机器厂商字段常与实际 UI 不符）
        val candidates = ArrayList<Pair<String, String>>()
        when (Build_MANUFACTURER_LOWER) {
            "xiaomi", "redmi", "poco" -> candidates += XIAOMI
            "huawei", "honor" -> candidates += HUAWEI
            "oppo", "oneplus", "realme", "oplus" -> candidates += OPPO
            "vivo", "iqoo" -> candidates += VIVO
            "samsung" -> candidates += SAMSUNG
        }
        candidates += XIAOMI + HUAWEI + OPPO + VIVO + SAMSUNG   // 兜底：全试一遍

        for ((pkg, cls) in candidates) {
            if (tryOpenComponent(activity, pkg, cls)) return true
        }
        return false
    }

    /** 兜底：打开本应用的系统详情页（那里一定能找到权限、电池、通知等设置） */
    fun openAppDetails(activity: Activity): Boolean {
        return try {
            val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:${activity.packageName}"))
            activity.startActivity(i)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "应用详情页也打不开", t)
            false
        }
    }

    /** 是否处于「省电模式」—— 省电模式下厂商会额外压制后台 BLE 扫描。 */
    fun isPowerSaveMode(ctx: Context): Boolean = try {
        (ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true
    } catch (_: Throwable) {
        false
    }

    // ── ★★★ 2026-10-02：无障碍保活（进程级最强的一条）──────────────────────

    /**
     * 无障碍保活锚点是否已开启。
     *
     * 为什么单独做一项：它是目前**唯一能让进程被系统长期绑定**的手段 ——
     *   前台服务会被厂商省电策略冻结；双进程互拉只防 OOM、防不了整包冻结；
     *   闹钟在 Doze 下最短 9 分钟一次，还可能被 ROM 一起清掉。
     * 而无障碍服务由 system_server 亲自 bind：优先级高，**被杀后系统还会自动重绑**。
     *
     * 代价只有一个：必须用户在系统设置里手动开一次（Android 不允许程序自己开，硬规定）。
     */
    fun isAccessibilityOn(ctx: Context): Boolean = KeepAliveAccessibilityService.isEnabled(ctx)

    /**
     * 跳到本机「无障碍」设置列表页。
     *
     * ⚠ 不直接跳本应用的服务详情页：各家无障碍页面的层级/类名差异太大，
     *   部分 ROM 的详情页 Intent 根本不对外开放，强跳会失败。
     *   统一打开列表页，再配合界面上的图文指引（"找到『后台保活（蓝牙守护）』→ 打开"）最稳。
     */
    fun openAccessibilitySettings(activity: Activity): Boolean {
        try {
            activity.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "无障碍列表页打不开，退到应用详情页", t)
        }
        return openAppDetails(activity)
    }

    /**
     * ★★★ 3.14.36：一行人类可读的保活状态（进通知展开视图）。
     *
     * 用户 2026-09-27 两张截图给出硬证据：22:31「第 1 次启动」→ 22:33「第 2 次启动」，
     * 两分钟内 `bootCount` 涨了 1、`proximityState` 从「靠近」回到默认「安全区域」、
     * `lastSeenAt` 归零 —— 主进程被杀过。
     * 而**电池优化白名单这一项不在系统「权限」列表里**，光看权限页永远看不出来，
     * 所以必须摊在通知上，让用户一眼知道该点哪。
     */
    fun statusText(ctx: Context): String {
        // ★ 3.14.46：带本地兜底 —— 国产 ROM 上系统查询恒为 false（见 isBatteryOk 注释）
        val white = isBatteryOk(ctx)
        val save = isPowerSaveMode(ctx)
        return when {
            !white && save -> "电池优化：未加白 + 省电模式开着（划掉后极易被冻结）"
            !white -> "电池优化：未加白（划掉后可能被系统冻结）"
            save -> "电池优化：已加白（但省电模式开着，后台扫描仍会被压制）"
            else -> "电池优化：已加白（划掉后仍可后台运行）"
        }
    }

    /** 厂商中文名 —— 用来在界面上说人话（"小米手机请到…" 比 "MANUFACTURER=xiaomi" 强） */
    fun vendorName(): String = when (Build_MANUFACTURER_LOWER) {
        "xiaomi", "redmi", "poco" -> "小米"
        "huawei" -> "华为"
        "honor" -> "荣耀"
        "oppo", "oneplus", "realme", "oplus" -> "OPPO"
        "vivo", "iqoo" -> "vivo"
        "samsung" -> "三星"
        "meizu" -> "魅族"
        "lenovo", "zuk" -> "联想"
        else -> "本机"
    }

    // ── 内部实现 ─────────────────────────────────────────────────────────

    private val Build_MANUFACTURER_LOWER: String
        get() = (android.os.Build.MANUFACTURER ?: "").trim().lowercase()

    private val XIAOMI = listOf(
        "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity"
    )
    private val HUAWEI = listOf(
        "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.huawei.systemmanager" to "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"
    )
    private val OPPO = listOf(
        "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
        "com.oppo.safe" to "com.oppo.safe.permission.startup.StartupAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity"
    )
    private val VIVO = listOf(
        "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
        "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"
    )
    private val SAMSUNG = listOf(
        "com.samsung.android.lool" to "com.samsung.android.sm.ui.battery.BatteryActivity"
    )

    private fun tryOpenComponent(activity: Activity, pkg: String, cls: String): Boolean {
        return try {
            // ⚠ 类名必须写全，不能带前导点：ComponentName(pkg, cls) 不会像
            //   ComponentName(Context, cls) 那样自动把 ".xxx" 拼到包名后面。
            activity.startActivity(
                Intent().apply {
                    component = ComponentName(pkg, cls)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            true
        } catch (t: Throwable) {
            // 该机型没有这个页面，继续试下一个 —— 这是正常情况，不需要告诉用户
            false
        }
    }
}

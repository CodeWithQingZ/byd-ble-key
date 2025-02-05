package com.qinl.car.pub

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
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
     * ⇒ 对策（引导过一次就落盘记下，别每次启动都骚扰）：**引导过一次就落盘记下**，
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

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.14.174（用户 2026-10-08：「部分用户反馈后台保活不住，华为用户居多」）
    //   下面这一组解决的是「**自启动到底开没开**」：华为 / 荣耀「应用启动管理」
    //   的三个开关**没有公开 API 可查**，但我们不需要去查它 ——
    //   **BOOT_COMPLETED 广播本身就是它的探针**。
    // ══════════════════════════════════════════════════════════════════════

    private const val KEY_BOOT_RECEIVED_AT = "boot_received_at"

    /** 收到开机广播时落一笔（由 [com.qinl.car.pub.BootReceiver] 调用）。 */
    fun markBootReceived(ctx: Context) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putLong(KEY_BOOT_RECEIVED_AT, System.currentTimeMillis()).apply()
        } catch (_: Throwable) {
        }
    }

    private fun bootReceivedAt(ctx: Context): Long = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_BOOT_RECEIVED_AT, 0L)
    } catch (_: Throwable) {
        0L
    }

    /** 设备**本次开机**的时刻（epoch ms）。elapsedRealtime 含睡眠时间，故两者相减准确。 */
    private fun deviceBootAt(): Long = try {
        System.currentTimeMillis() - SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
        0L
    }

    /** 本 App **首次安装**时刻（epoch ms）—— 用来区分「还没重启过」与「重启了但没收广播」。 */
    private fun installedAt(ctx: Context): Long = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).firstInstallTime
    } catch (_: Throwable) {
        0L
    }

    /**
     * ★★★ 3.14.197：本 App **最近一次更新**的时刻（epoch ms）。
     *
     *   为什么必须看它 —— 这是 174 留下的一处**误报**：
     *     `BOOT_COMPLETED` 接收器是 174 才加的，所以**任何刚升级上来的老用户**，
     *     他"本次开机"那一刻跑的还是**没有接收器的旧版本** ⇒ 一定收不到广播。
     *     旧判据只看 `firstInstallTime`（装机很久之前 ⇒ 早于本次开机）⇒ 判成 `off`
     *     ⇒ 通知/设置页**冤枉他"未允许自启动"**。用户跑去设置里一看：明明是开的。
     *     ——这正是"被用户问烦"的另一半来源。
     *   ⇒ 只要**装机或最近一次更新晚于本次开机**，本次开机就**不可能**被我们叫起来，
     *     一律判「尚未验证」，绝不报成问题。
     */
    private fun updatedAt(ctx: Context): Long = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
    } catch (_: Throwable) {
        0L
    }

    /**
     * ★ **自启动的真实状态**（三态）—— 本次改动里唯一能**自动**判定
     *   「华为三开关开没开」的东西（间接判定，不动系统设置、不需要任何权限）。
     *
     *   判据只有一条：**本次开机之后，我们收到过 BOOT_COMPLETED 吗？**
     *     · `on`      —— 收到过（`bootReceivedAt >= deviceBootAt`）⇒ 自启动**确实开着**
     *     · `unknown` —— 没收到，但 **App 是本次开机之后才装的** ⇒ 装完还没重启过，
     *                    「开机自启」这件事**尚未被验证**（不能冤枉用户说没设）
     *     · `off`     —— 没收到，且装机早于本次开机 ⇒ 这次开机**我们没被叫起来**
     *                    （华为 / 荣耀上几乎一定是「允许自启动」没打开）
     *
     *   ⚠ 唯一盲区：用户装完 App 从未重启过手机 —— 那时只能给「尚未验证」。
     */
    fun autoStartState(ctx: Context): String {
        val bootAt = deviceBootAt()
        val recv = bootReceivedAt(ctx)
        if (recv > 0L && bootAt > 0L && recv >= bootAt) return "on"
        // ★★★ 3.14.197 修误报：**装机或最近一次更新晚于本次开机** ⇒ 本次开机时跑的是
        //   还没有 BOOT_COMPLETED 接收器的旧版本 ⇒ 必须判「尚未验证」，不许报成 off。
        //   （旧写法只看 firstInstallTime ⇒ 所有刚升级的老用户都被冤枉成"未允许自启动"。）
        val since = maxOf(installedAt(ctx), updatedAt(ctx))
        if (since > 0L && bootAt > 0L && since > bootAt) return "unknown"
        return "off"
    }

    /** 是否华为 / 荣耀系（「应用启动管理」那套三开关）。 */
    fun isHuaweiLike(): Boolean = Build_MANUFACTURER_LOWER in setOf("huawei", "honor")

    /**
     * ★★★ 3.14.174：**分厂商的自启动开启步骤**（界面直接显示给用户）。
     *
     *   为什么必须写死这套文案：华为官方支持页原文就是「关闭…**自动管理**的开关，
     *   打开**允许自启动、允许关联启动、允许后台活动**三个开关」——
     *   而「自动管理」出厂默认**是开的**，用户看到那个绿开关会以为已经允许了，
     *   实际语义恰恰是"系统智能管控"。
     *
     *   旧实现只把用户甩到「应用启动管理」的**列表页**就完事、一个字都不说 ——
     *   这是「保活不住」里最便宜、也最常被忽略的一环。
     */
    fun autoStartSteps(): String = when (Build_MANUFACTURER_LOWER) {
        "huawei", "honor" ->
            "1. 在「应用启动管理」列表里找到本应用\n" +
                "2. 关掉右侧的<b>「自动管理」</b>（它默认是开的，开着就等于允许系统随时清理后台）\n" +
                "3. 在弹出的「手动管理」里，把<b>允许自启动 / 允许关联启动 / 允许后台活动</b>三个开关全部打开\n" +
                "4. 点「确定」保存\n" +
                "5. 设置 → 电池 → 更多电池设置 → <b>休眠时始终保持网络连接</b> 打开" +
                /* ★★★ 3.23.47（用户 2026-11-14「鸿蒙 4.0 用卓易通 后台不能保活」）：
                   安卓兼容层（卓易通 / 卓易通类容器）里，系统调度的是**容器**，
                   不是本应用 —— 把本应用加白名单对容器的存活没有任何作用。
                   现场 diag-20261113-193516（HUAWEI ADA-AL00）：电池白名单=是，
                   进程仍只活 2h51m、服务被重建 24 次。 */
                "\n\n<b>⚠ 如果本应用是通过「卓易通」等安卓兼容层运行的</b>：" +
                "系统后台管控的对象是<b>那个容器</b>，不是本应用。" +
                "请打开容器的应用信息页，同样允许<b>自启动 / 关联启动 / 后台活动</b>，并加入电池白名单 —— " +
                "只给本应用加白名单不会生效。"
        "xiaomi", "redmi", "poco" ->
            // ★ 3.21.79 按 2026 年各机型实测口径校准（多来源交叉核对）：
            //   自启动两个入口（手机管家 / 设置→应用）都指同一开关；加锁手势
            //   MIUI 是下拉卡片、HyperOS 是长按卡片，两个都写。
            "1. 「手机管家 → 应用管理」或「设置 → 应用设置 → 应用管理」→ 本应用 → 打开<b>自启动</b>\n" +
                "2. 本应用信息页 →「省电策略」→ 选<b>无限制</b>\n" +
                "3. 最近任务里给本应用卡片<b>加锁</b>（MIUI 下拉卡片 / HyperOS 长按卡片，出现锁头）\n" +
                "4. 「设置 → 电池」右上角齿轮 →「锁屏清理内存」选<b>从不</b>"
        "oppo", "oneplus", "realme", "oplus" ->
            // ★ 3.21.79：旧文案「耗电管理 / 智能省电」是泛称，落不到具体开关；
            //   按 ColorOS 实际路径重写（自启动 / 允许后台运行 / 关后台冻结）。
            "1. 「设置 → 应用 → 应用管理」→ 本应用 → 打开<b>自启动</b>\n" +
                "2. 本应用信息页 →「耗电管理」→ 选<b>允许后台运行</b>，并关闭<b>「允许完全后台行为」类限制 / 后台冻结</b>\n" +
                "3. 最近任务里本应用卡片菜单 → <b>锁定</b>"
        "vivo", "iqoo" ->
            "1. 「设置 → 应用」或「i管家 → 应用管理」→ 本应用 → 打开<b>自启动</b>\n" +
                "2. 「设置 → 电池 → 后台耗电管理」→ 本应用 → 允许<b>后台高耗电</b>\n" +
                "3. 关闭「后台自动清理」对本应用的限制\n" +
                "4. 最近任务里下拉本应用卡片<b>加锁</b>"
        "samsung" ->
            // ★ 3.21.79 补第三步：三星会把"未使用应用"自动塞回休眠名单，
            //   只加「从不休眠」不够，还要确认它不在休眠/深度休眠列表里。
            "1. 「设置 → 电池 → 后台使用限制」→ 把本应用加入<b>从不休眠的应用</b>\n" +
                "2. 确认本应用<b>不在</b>「休眠应用 / 深度休眠应用」名单里（在就移除）\n" +
                "3. 「设置 → 应用 → 本应用 → 电池」→ 选<b>不受限制</b>"
        "meizu" ->
            // ★ 3.21.79：魅族官方社区口径（meizu.cn/thread/22419302）。
            "1. 「手机管家 → 权限管理 → 后台管理」→ 本应用 → <b>允许后台运行</b>\n" +
                "2. 「手机管家 → 权限管理 → 自启动管理」→ 本应用 → <b>允许自启动</b>\n" +
                "3. 最近任务里点本应用卡片图标 → 选<b>锁定</b>"
        else ->
            "1. 在系统设置里允许本应用<b>自启动 / 后台运行</b>\n" +
                "2. 电池设置里选<b>不受限制</b>"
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
            /* ★★★ 3.22.23：荣耀 MagicOS 的管家**换过包名**（com.hihonor.systemmanager），
               com.huawei.systemmanager 在荣耀新机上根本不存在 ⇒ 以前点"去设置"必然全失败，
               只能落到"打开应用详情页"。现在按厂商分开。 */
            "honor" -> candidates += HONOR
            "huawei" -> candidates += HUAWEI
            "oppo", "oneplus", "realme", "oplus" -> candidates += OPPO
            "vivo", "iqoo" -> candidates += VIVO
            "samsung" -> candidates += SAMSUNG
        }
        candidates += HONOR + XIAOMI + HUAWEI + OPPO + VIVO + SAMSUNG   // 兜底：全试一遍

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

    // ★★★ 3.14.125（方案二瘦身）：删除无障碍保活段（isAccessibilityOn / openAccessibilitySettings）——
    //   KeepAliveAccessibilityService 已整体移除；CDM 也已在 3.16.71 移除 ——
    //   保活只剩「托管扫描 + 开机自启 + 前台服务 + 自愈闹钟」。


    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.14.197（用户 2026-10-09：「APP 结束后台后，通知栏，强制通知 APP
    //   保活状态。我被用户问烦了。如果说他的保活没做到位，就提醒他自己去做保活」）
    //
    //   「被问烦了」的根因不是用户不看通知，而是 **通知里根本没说保活这件事**：
    //     · 旧版只在「电池未加白」时提一行，**自启动 / 省电模式从不提** ——
    //       而华为 / 荣耀用户「保活不住」恰恰绝大多数栽在自启动上；
    //     · 更要命的是旧通知**连 contentIntent 都没有**，点一下毫无反应 ——
    //       用户看到「⚠ 未加入电池白名单」却不知道去哪加，只能来问作者。
    //   ⇒ 这里把「保活到底做到位没有」收成**唯一一份判定**：
    //     通知栏、设置页、日志全都读它 ⇒ 用户看到的话与排障看到的话**永远是同一句**。
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 一条保活体检项。
     * @param label 用户可读的「没做到位的是什么」（要短，能进通知一行）。
     * @param fix   修复动作标识：`battery` / `autostart` / `powersave`。
     */
    data class Issue(val label: String, val fix: String)

    /**
     * **系统设置缺项** —— 用户自己没做到位、只有他能在系统设置里点的那几项。
     *
     *   ★ 这对**不是判据**，是"药方"。判"后台到底有没有保住"看 [runtime]（服务重建次数）；
     *     只有判出"没保住"之后，才用这里的内容告诉用户**具体该去开哪一项**。
     *     同一份东西两处用，是为了让通知栏说的话和设置页显示的话永远是同一句。
     *
     *   · 电池优化未加白 → 锁屏几分钟后被厂商省电冻结；
     *   · 自启动 `off`   → 重启 / 被杀之后系统不许任何组件自己起来（华为 / 荣耀的重灾区）；
     *   · 省电模式开着   → 即便已加白，后台 BLE 扫描仍被压制。
     *
     * ⚠ `autoStartState == "unknown"`（装完 / 更新完还没重启过手机）**不算问题** —— 不冤枉用户。
     * ⚠ 蓝牙权限 / 后台定位那些由通知主文案和设置页各自负责，不在这里重复。
     */
    fun issues(ctx: Context): List<Issue> {
        val out = ArrayList<Issue>(4)
        try { if (!isBatteryOk(ctx)) out.add(Issue("未加入电池白名单", "battery")) } catch (_: Throwable) {}
        try { if (autoStartState(ctx) == "off") out.add(Issue("未允许自启动", "autostart")) } catch (_: Throwable) {}
        try { if (isPowerSaveMode(ctx)) out.add(Issue("省电模式开着", "powersave")) } catch (_: Throwable) {}
        // ★★★ 3.16.62：无障碍保活排在**最后** —— 它是"锦上添花"，不是必需项。
        //   前三条是基础（不做基本保不住），这一条是加固（扛得住"被系统清后台"）。
        //   顺序同时决定 openFixSettings 的落点 ⇒ 用户按「去设置」永远先修最要命的那一项。
        try {
            if (!com.qinl.car.pub.keepalive.KeepAliveA11yService.isEnabled(ctx)) {
                out.add(Issue("未开启无障碍保活（可选，最抗杀）", "a11y"))
            }
        } catch (_: Throwable) {}
        return out
    }

    /** 一行体检结论（项名用「、」连接）；全部就绪 ⇒ 空串。 */
    fun issuesSummary(ctx: Context): String =
        try { issues(ctx).joinToString("、") { it.label } } catch (_: Throwable) { "" }

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.14.197（用户 2026-10-09 二次澄清：「**我们不是去检测权限有没有给到，
    //   还是检测我们 APP 是否在后台运行**，如果不能就让用户自己去做后台保活」）
    //
    //   ⇒ **主判据只看我们自己的运行事实** —— 服务被系统重建了多少次。
    //     上面那些系统设置读数（电池白名单 / 自启动 / 省电模式）**降级成"药方"**：
    //     只在判定「后台没保住」之后，用来告诉用户具体该去开哪一项。
    //
    //   为什么用「服务重建次数」当判据，而不是查设置：
    //     · 它是**我们自己观察到的事实**，不依赖厂商 ROM 是否如实回答系统查询
    //       （国产 ROM 的 `isIgnoringBatteryOptimizations` 恒 false 就是现成的反例）；
    //     · 它能覆盖"设置看起来全对、系统还是把你清了"的真实情况；
    //     · 每次 `onCreate` 都必定落盘 —— 连被 kill -9（onDestroy 都不派）的也算得到。
    // ══════════════════════════════════════════════════════════════════════

    private const val KEY_LAUNCH_LOG = "svc_launch_log_v2"
    private const val LAUNCH_WINDOW_MS = 24 * 3600_000L

    /**
     * 记录条数上限。
     *
     * ★★★ 3.21.54：随阈值抬到 20 一并从 30 提到 **64** —— 阈值 20 若还踩着 30 条窗口，
     *   一旦用户真被强杀 25 次（中间还夹着几次正常重建），截断后 `kills24h` 可能只数到
     *   十七八次，反而把病态机判成"健康"。多存 34 条只是几十字节，不值得省。
     */
    private const val LAUNCH_LOG_MAX = 64

    /**
     * 24 小时内「**被系统清掉**」超过这个次数 ⇒ 判定「后台没保住」。
     *
     * ★★★ 3.16.71（用户 2026-10-21「通知栏有时候会显示后台没有保住，这种是怎么回事？」）：
     *   **判据从「服务重建次数」改成「被系统清掉的次数」**。
     *
     *   旧口径把下面这些都算成"没保住"，于是正常使用的用户也会被报：
     *     · 手机重启 / App 覆盖安装 —— 系统必然杀旧进程，服务重建一次；
     *     · 用户自己从最近任务里划掉 App —— 服务被回收，再打开时重建一次；
     *     · 一天点开几次 App（服务已被回收的前提下）—— 每次都算一次。
     *   一天里凑够 4 次（旧阈值）太容易了，这就是「有时候显示后台没保住」的真正来源 ——
     *   **不是保活失败，是判据把正常操作当成了故障**。
     *
     *   现在只在「**我们被系统清掉、又靠自愈通道自己爬回来**」时计数：
     *   心跳闹钟（[com.qinl.car.pub.ServiceWatchdogReceiver.ACTION_HEARTBEAT]）、
     *   阶梯重试（ACTION_LADDER）、托管扫描唤醒（BleScanService.ACTION_OFFLOAD_SCAN）。
     *   这三条 action 只可能由**系统在后台**发出 —— 走到了就说明进程确实被清过。
     *
     * ★★★ 3.21.54（用户 2026-11-07）：
     *   **4 次这个阈值本身就是误报源。** 阈值低到 4，等于「只要系统今天稍微凶一点就报」，
     *   而通知栏那条告警（`⚠ 后台没保住 · 点这里修复`）点进去只是回到 App ——
     *   用户**没有任何可点的修复入口**，看到的就是一条永远消不掉的假故障。
     *   ⇒ 阈值抬到 **20 次/24 小时**：能到 20 次是真·病态（后台基本被按死），
     *     这时提示才有意义 —— 文案也改成直接说人话：`系统强杀次数过多 请检查保活设置`。
     */
    private const val UNSTABLE_LAUNCHES = 20

    /** 装机 / 更新后的**免判期**（见 [runtime] 的误报护栏）。 */
    private const val FRESH_GRACE_MS = 24 * 3600_000L

    /** 一条服务重建记录：`at` 时刻、`killed` = 是否「被系统清掉后自愈拉起」。 */
    private data class LaunchRec(val at: Long, val killed: Boolean)

    /**
     * 服务每次启动都来记一笔（[com.qinl.car.pub.BleScanService.onCreate] 调用）。
     * 只留 24 小时窗口内的，最多存 [LAUNCH_LOG_MAX] 条。
     *
     * ⚠ 服务**已经在跑**时 `startForegroundService` 是幂等的、不会走 `onCreate`，
     *   所以这里记到的每一次都真的是"服务被重建"（不是心跳闹钟的噪音）。
     *
     * ★ 3.16.71：这里先记成「性质待定」（`-`），等 `onStartCommand` 拿到本次 action 后
     *   由 [markLaunchKind] 回填 —— 因为 `onCreate` 早于 `onStartCommand`，此时还不知道
     *   是自己人拉起的（用户点开 App / 开机 / 安装）还是自愈通道拉起的（被系统清过）。
     */
    fun noteServiceLaunch(ctx: Context) {
        try {
            val now = System.currentTimeMillis()
            val kept = launchLog(ctx).filter { now - it.at < LAUNCH_WINDOW_MS }
            val txt = (kept.map { it.at.toString() + ":" + (if (it.killed) "k" else "n") } +
                (now.toString() + ":-")).takeLast(LAUNCH_LOG_MAX).joinToString(",")
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_LAUNCH_LOG, txt).apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * ★ 3.16.71：回填「本次重建是被谁拉起来的」。
     *   `killed = true` 只由三条自愈通道传入（心跳闹钟 / 阶梯重试 / 托管扫描唤醒）——
     *   它们只可能由系统在后台发出，走到即证明进程被清过。
     */
    fun markLaunchKind(ctx: Context, killed: Boolean) {
        try {
            val now = System.currentTimeMillis()
            val log = launchLog(ctx)
            val i = log.indexOfLast { now - it.at < 30_000L && !it.killed }
            if (i < 0) return
            val fixed = log.toMutableList()
            fixed[i] = fixed[i].copy(killed = killed)
            val txt = fixed.takeLast(LAUNCH_LOG_MAX).joinToString(",") { it.at.toString() + ":" + (if (it.killed) "k" else "n") }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_LAUNCH_LOG, txt).apply()
        } catch (_: Throwable) {
        }
    }

    private fun launchLog(ctx: Context): List<LaunchRec> = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAUNCH_LOG, "")?.split(',')
            ?.mapNotNull { tok ->
                val t = tok.trim()
                if (t.isEmpty()) null else {
                    val p = t.split(':')
                    val ts = p[0].toLongOrNull()
                    if (ts == null) null
                    // 老格式（只有时间戳）= 性质未知 ⇒ 按「正常重建」算，不冤枉用户
                    else LaunchRec(ts, (p.getOrNull(1) ?: "n") == "k")
                }
            } ?: emptyList()
    } catch (_: Throwable) {
        emptyList()
    }

    /** 24 小时内服务被重建的次数（含正常重建）—— 只作读数，不再单独用于判定。 */
    fun launches24h(ctx: Context): Int = try {
        val now = System.currentTimeMillis()
        launchLog(ctx).count { now - it.at < LAUNCH_WINDOW_MS }
    } catch (_: Throwable) {
        0
    }

    /** ★ 3.16.71：24 小时内「被系统清掉后靠自愈爬回来」的次数 —— **判定只看这个**。 */
    fun kills24h(ctx: Context): Int = try {
        val now = System.currentTimeMillis()
        launchLog(ctx).count { it.killed && now - it.at < LAUNCH_WINDOW_MS }
    } catch (_: Throwable) {
        0
    }

    /**
     * **后台运行体检报告** —— 通知栏 / 设置页共用的唯一结论。
     *
     * @param stable   后台是否保住了（**主判据 = 24h 内服务重建次数**）
     * @param launches 24h 内服务被重建次数
     * @param uptimeMs 当前这一轮的连续守护时长（= 距上次被重建多久）
     * @param fixes    判定「没保住」时建议用户去做的项（**药方**，来自系统设置读数）
     */
    data class Runtime(
        val stable: Boolean,
        val launches: Int,
        /** ★ 3.16.71：其中「被系统清掉后自愈爬回来」的次数 —— 判定与文案都用它。 */
        val kills: Int,
        val uptimeMs: Long,
        val fixes: List<Issue>
    )

    /** @param uptimeMs 由调用方传服务的连续存活时长（[com.qinl.car.pub.BleScanService] 的 `serviceStartedAt`）。 */
    fun runtime(ctx: Context, uptimeMs: Long): Runtime {
        val n = launches24h(ctx)
        // ★★★ 3.16.71：判定改用 kills（只数"被系统清掉后自愈"的次数）——
        //   正常重建（开机 / 覆盖安装 / 用户自己划掉再打开）不再算故障。
        val k = kills24h(ctx)
        // ★★★ 3.14.197 **误报护栏**：装机 / 最近一次**更新**后 24 小时内，一律判「保住了」。
        //
        //   为什么必须有这条 —— 那段时间里的"服务重建"多半是**我们自己造成的**：
        //     · 覆盖安装新版本时系统必然杀掉旧进程（这就算一次重建）；
        //     · 用户装完 / 更新完马上就打开 App，服务被拉起（又一次）；
        //     · 有人一天点开好几次 App，每次若服务已被回收就再算一次。
        //   拿这些当"你保活没做到位"，用户去设置里一看：我明明设了 —— 于是 App 变成"乱报"，
        //   而这恰恰是最伤信任的一种反馈（用户就是被这种东西问烦的）。
        //   24 小时后若系统设置仍未就绪、服务仍在被反复清，再提醒就理直气壮了。
        val since = maxOf(installedAt(ctx), updatedAt(ctx))
        val fresh = since > 0L && System.currentTimeMillis() - since < FRESH_GRACE_MS
        return Runtime(
            stable = fresh || k < UNSTABLE_LAUNCHES,
            launches = n,
            kills = k,
            uptimeMs = uptimeMs,
            fixes = try { issues(ctx) } catch (_: Throwable) { emptyList() }
        )
    }

    /** 24h 重建阈值（通知文案要用，暴露出去免得两边各写一个数）。 */
    fun unstableThreshold(): Int = UNSTABLE_LAUNCHES

    /** 人类可读的时长（"2 小时 13 分" / "3 分钟" / "12 秒"）。 */
    fun humanDuration(ms: Long): String {
        val s = ms / 1000
        return when {
            s >= 3600 -> "${s / 3600} 小时 ${(s % 3600) / 60} 分"
            s >= 60 -> "${s / 60} 分钟"
            else -> "${s} 秒"
        }
    }

    // ── 「不再提醒」的静音（7 天，**不是永久**）────────────────────────────

    private const val KEY_KA_MUTE_UNTIL = "keepalive_mute_until"
    private const val MUTE_DAYS = 7

    /** 保活提醒是否还在静音期内。 */
    fun keepAliveMuted(ctx: Context): Boolean = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_KA_MUTE_UNTIL, 0L) > System.currentTimeMillis()
    } catch (_: Throwable) {
        false
    }

    /**
     * 用户点「不再提醒」→ 静音 7 天。
     *
     * ★ 为什么不永久静音：用户可能只是**暂时**不想看（正准备去设），也可能
     *   他以为自己设好了其实没设 —— 7 天后系统设置仍未就绪的话，再提醒一次是合理的。
     *   用户就是"被自己用户问烦"的那个作者；那我们宁可多提醒一次，
     *   也别让人以为 App 在跑、其实后台早被冻着。
     */
    fun muteKeepAlive(ctx: Context, days: Int = MUTE_DAYS) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_KA_MUTE_UNTIL, System.currentTimeMillis() + days * 24L * 3600_000L)
                .apply()
        } catch (_: Throwable) {
        }
    }

    /** 取消静音（设置页「重新体检」用）。 */
    fun unmuteKeepAlive(ctx: Context) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_KA_MUTE_UNTIL, 0L).apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * 打开**最该先修的那一项**对应的系统页面（通知栏「去设置保活」按钮的落点）。
     *
     * 顺序 = [issues] 的顺序（电池白名单 → 自启动 → 省电模式）；
     * 一个已知入口都没有时兜底到「应用详情页」—— 那个页面任何机型都有。
     */
    fun openFixSettings(activity: Activity) {
        try {
            when (issues(activity).firstOrNull()?.fix) {
                "battery" -> requestIgnoreBatteryOptimizations(activity)
                "autostart" -> if (!openAutoStartSettings(activity)) openAppDetails(activity)
                "powersave" -> try {
                    // ⚠ 是 `Intent.ACTION_POWER_USAGE_SUMMARY`（不是 Settings 的）。
                    activity.startActivity(Intent(Intent.ACTION_POWER_USAGE_SUMMARY))
                } catch (_: Throwable) {
                    openAppDetails(activity)
                }
                "a11y" -> com.qinl.car.pub.keepalive.KeepAliveA11yService.openSettings(activity)
                else -> openAppDetails(activity)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "打开保活设置页失败", t)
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
    /** ★ 3.22.23：荣耀 MagicOS 管家（com.hihonor.systemmanager）—— 与华为是两套包名。 */
    private val HONOR = listOf(
        "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.hihonor.systemmanager" to "com.hihonor.systemmanager.appcontrol.activity.StartupAppControlActivity"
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

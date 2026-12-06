package com.qinl.car.pub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * ★★★ 3.14.174（用户 2026-10-08：「部分用户反馈，后台保活不住，华为用户居多」）：
 *   **开机自启通道** —— 补上工程里从来就没有的那一环。
 *
 * ══════════════════════════════════════════════════════════════════════════
 * ── 为什么必须有 ──
 * ══════════════════════════════════════════════════════════════════════════
 *   全库 grep `BOOT_COMPLETED` = **0 命中**（只有 `START_STICKY`）。也就是说：
 *   用户重启手机之后，**没有任何东西会把 App 叫起来** —— 只能等用户自己想到去点开。
 *   对「靠近自动解锁」这种必须常驻的能力来说，等于每次重启都回到"从没装过"的状态。
 *
 * ══════════════════════════════════════════════════════════════════════════
 * ── 华为 / 荣耀为什么是重灾区 ──
 * ══════════════════════════════════════════════════════════════════════════
 *   华为「应用启动管理」的三个开关里，**「允许自启动」管的就是这个广播**。
 *   ⇒ 只有用户把「自动管理」关掉、并**手动打开「允许自启动」**，本接收器才会被投递；
 *     没开的话这条通道是**静默失效**的（不是崩溃，是什么都不会发生）。
 *
 *   ★ 所以本类**必须**与 [KeepAliveHelper] 的引导配套：
 *     **只加代码、不做引导 = 白加**。华为用户大概率从没进过那个页面。
 *
 * ══════════════════════════════════════════════════════════════════════════
 * ── 收到之后做什么（以及**不**做什么）──
 * ══════════════════════════════════════════════════════════════════════════
 *   ❌ 不直接 `startForegroundService` —— Android 12+ 从广播里起前台服务会被
 *      `ForegroundServiceStartNotAllowedException` 拒掉。这个坑 3.14.38 已经踩过一次
 *      （见 [ServiceWatchdogReceiver] 的长注释：那条链路"从来没有生效过"）。
 *   ✅ 改成**排一个指向服务的闹钟**：`AlarmManager → PendingIntent.getForegroundService`，
 *      到点由**系统**替我们启动前台服务 —— 这是 Android 12+ 的官方豁免路径。
 *
 *   延迟 5 秒起第一发，再挂三级阶梯（15s / 60s / 180s）兜底：
 *   开机瞬间权限、CredentialManager 存储、蓝牙栈常常都还没就绪，
 *   一发不成不代表不行，多给几次机会（阶梯逻辑复用 [ServiceWatchdogReceiver.scheduleLadder]）。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        // 只认我们声明过的广播（避免被别的 action 串进来）
        val action = intent?.action ?: return
        val isBoot = action == Intent.ACTION_BOOT_COMPLETED ||
                action == "android.intent.action.QUICKBOOT_POWERON" ||
                action == "com.htc.intent.action.QUICKBOOT_POWERON"
        // ★★★ 3.16.62（成熟保活方案的两条唤醒通道）：
        //   · MY_PACKAGE_REPLACED —— 覆盖安装/升级后系统会发，等于"升级即自启"。
        //     没有它，用户每次更新完都得手动点开一次，否则后台是死的。
        //   · ACTION_POWER_CONNECTED —— **充电即拉起**。
        //     电源广播在隐式广播豁免名单里，**不受厂商「自启动」开关限制**，
        //     是目前性价比最高的一条唤醒通道（ChargeReceiver 也在收，各干各的，不冲突）。
        //     节流 5 分钟，避免插拔充电器把闹钟阶梯打爆。
        val isUpgrade = action == Intent.ACTION_MY_PACKAGE_REPLACED
        val isPower = action == Intent.ACTION_POWER_CONNECTED
        if (!isBoot && !isUpgrade && !isPower) return

        // ⚠ 后台广播里抛异常会被系统记账（累计会限制该 App 的广播投递），整段包住。
        try {
            if (isPower) {
                val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val now = System.currentTimeMillis()
                if (now - sp.getLong(KEY_LAST_POWER, 0L) < 5 * 60_000L) return
                sp.edit().putLong(KEY_LAST_POWER, now).apply()
            }

            if (isBoot) {
                // ★ 落一笔「本次开机我们收到广播了」—— 这是界面判定「自启动是否生效」的**唯一依据**
                //   （见 [KeepAliveHelper.autoStartState]：华为三开关没有公开 API，只能靠
                //   "本机这次开机后我们有没有被叫起来"反推）。
                KeepAliveHelper.markBootReceived(context)
            }

            AppLog.add("保活唤醒：收到 $action → 排闹钟拉起蓝牙守护服务")
            // 第一发：5 秒后（等开机那一波系统初始化过去）
            ServiceWatchdogReceiver.schedule(context, 5_000L)
            // 兜底：三级阶梯（15s / 60s / 180s）—— 一发不成不代表不行
            ServiceWatchdogReceiver.scheduleLadder(context)
            /* ★★★ 3.21.37：重启后 AlarmManager 里所有闹钟都被系统清空 ⇒
             *   「每天 6:00 / 19:00 检查服务器更新」必须在这里重新排上，否则重启一次就哑了。 */
            if (isBoot) DailyCheckReceiver.schedule(context)
            // ★★★ 3.21.83：备车闹钟同样被系统清空 ⇒ 重启后必须重排，否则「每周备车」重启一次就永久失效。
            if (isBoot) CarPrep.schedule(context)
            // ★★★ 2026-12-02 v1089：位移/兜底独立心跳的闹钟重启后也被清空 ⇒ 重排。
            if (isBoot) LocationPullReceiver.schedule(context)
        } catch (t: Throwable) {
            AppLog.add("保活唤醒：拉起失败 → " + (t.message ?: t.javaClass.simpleName))
            Log.w(TAG, "onReceive 失败", t)
        }
    }

    companion object {
        private const val TAG = "QinlBoot"
        private const val PREFS = "qinl_boot_prefs"
        private const val KEY_LAST_POWER = "last_power_at"
    }
}

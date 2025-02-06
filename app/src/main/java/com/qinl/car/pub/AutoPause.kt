package com.qinl.car.pub

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * ★ 3.20.51（用户）：「后台扫描自动暂停」管理器 ——
 *   ① 「连接特定 WiFi 停止后台扫描」：连上名单里的 SSID ⇒ 自动停；
 *   ② 「定时启动和停止后台扫描」：配置的时段内 ⇒ 自动停；出段 ⇒ 自动恢复。
 *
 * ══ 为什么不能只把条件塞进 [com.qinl.car.pub.wui.BleRuntime.bgPaused] ══
 *   判定层追加条件后，停是对的（onStartCommand 拒启、看门狗不拉、onDestroy 不排复活）——
 *   但**心跳闹钟也被同一道闸掐掉了**（ServiceWatchdogReceiver.schedule 开头就 `bgPaused→return`），
 *   停扫时段结束后**没有任何东西会再响**，服务永远不会自己回来。
 *   ⇒ 必须有一个「状态翻转时的执行者」：进入停扫把服务真停掉 + 排好恢复闹钟；
 *     条件解除把服务拉回来。本对象就是这个执行者。
 *
 * ══ 恢复的三条路 ══
 *   ① 定时停扫 → 进入时按「时段结束时刻」排一颗 FGS 恢复闹钟（系统豁免路径）；
 *   ② WiFi 停扫 → NetworkCallback（App 进程内，QinlApp 注册）：断开 WiFi 当场 sync；
 *   ③ 兜底 → 进程每次起来（Application onCreate）sync 一遍，把漂移的状态扳正。
 *
 * ⚠ 与用户总开关（BG_PAUSE）完全分离：自动停扫**绝不写**用户总开关，
 *   离开停扫条件后用户当初开没开总开关保持原样。
 */
object AutoPause {

    /** 落盘「自动停扫当前是否生效」（翻转检测用）。 */
    private const val KEY_AUTO = "ble_bg_auto_active"
    private const val PREFS = "qinl_runtime"

    /** 恢复闹钟的 requestCode（服务 PendingIntent 族：4102/4103/4104…，避开）。 */
    private const val RESUME_REQ = 4520

    /**
     * ★★★ 3.20.82：恢复闹钟比「时段结束时刻」延后的宽限量。
     * endEpoch 把秒清零，闹钟恰好落在结束那一整分；timeHit 是**闭区间**（nowMin in s..e），
     * 到点那一分钟 receiver 起来重判，schedPauseActive 仍为 true → 走「仍该停」→
     * scheduleResume 里 endEpoch 发现今天的结束时刻已过 → 顺延到**明天** ——
     * 闹钟"响了"，恢复却被推到明天，症状与没修一模一样。
     * 加 90 秒让触发时刻跨过闭区间边界；余量取 90s 是防 exact alarm 提前几秒触发时
     * nowMin 仍停在结束那一分。 */
    private const val RESUME_GRACE_MS = 90_000L

    /**
     * ★★★ 3.20.63（用户 2026-10-29 23:42「Wifi启停加入信号值判定」）：
     * WiFi 停扫现在带信号值判定，而**信号是渐变量** —— 没有"断开 WiFi"这种事件可等。
     * 光靠 NetworkCallback（进程活着才有）不够：停扫期间没有前台服务，进程被 ROM 清掉之后，
     * 人走出 WiFi 覆盖区、信号掉到门槛以下，**没有任何东西会去重判**，后台就一直停着。
     * ⇒ 停扫期间每 5 分钟排一颗指向服务的 FGS 闹钟（系统豁免路径，Android 12+ 也能起），
     *   到点做一次 AutoPause.sync：该恢复恢复、还该停就重排下一颗。
     * ⚠ 5 分钟不是"多快恢复"的指标 —— 进程活着时靠 onCapabilitiesChanged 基本即时；
     *   这只是进程被杀时的最大延迟。间隔再短就是白唤醒耗电。
     */
    private const val WIFI_RECHECK_REQ = 4521

    /** WiFi 停扫期间的信号复核周期。 */
    const val WIFI_RECHECK_MS = 5 * 60_000L

    /**
     * ★ 3.21.15：新增第三条 —— **充电时停采**（开关默认关，开了才生效）。
     *   与 WiFi / 定时完全并列：任一命中就停，条件解除就恢复。
     */
    fun active(ctx: Context): Boolean =
        com.qinl.car.pub.wui.BleRuntime.wifiPauseActive(ctx) ||
            com.qinl.car.pub.wui.BleRuntime.schedPauseActive(ctx) ||
            com.qinl.car.pub.wui.BleRuntime.chargePauseActive(ctx)
    /* ★★★ 3.24.72（用户「媒体抑制 不抑制采样 只拦截指令」）：`tempParkMediaActive` /
       `mediaSupAllActive` 两条已从这里**移除**。
       媒体抑制（解锁 / 上锁 / 全选）现在只在动作层拦指令，采集永远不停 ——
       车机 BLE 在几十米外仍连着，停采等于把「人真的走远」唯一的证据源掐掉。
       两个函数保留但恒 false（BleRuntime / WebBridge / BgRecheckReceiver 还在查询）。 */

    /**
     * ★★★ 3.21.83（用户 2026-11-09）：「示波器 重新连接这个按钮，在停止采集的时候
     *   应该显示属于什么状态停止采集的」（WiFi / 充电 / 蓝牙 / 定时 / 手动）。
     *
     * 把「为什么停」压成一个**固定原因码**交给界面画角标 —— 前端不再去解析自由文本 why
     * （那个 why 是调用方随手写的，比如「休眠期运动唤醒·重判」，解析必然错）。
     *
     *   "manual" 手动（总开关关掉 → 服务真停）
     *   "sched"  定时时段
     *   "charge" 充电中（开了「充电时停止采集」才生效）
     *   "wifi"   WiFi 信号低于门槛
     *   "temp"   临时下车（勾了 + 媒体/通话蓝牙连着）
     *   "media"  媒体抑制「解锁+上锁」全选 → 停采
     *   ""       没在停
     *
     * ★★★ 3.21.86（用户 2026-11-10）：「抑制的时候 我不是说连接状态这里 变成什么
     *   当前是什么状态抑制的 … 我现在在充电 你确实抑制了 但是为什么没有实时显示呢？」
     *   ⇒ 旧版把「临时下车」和「媒体抑制全选」混成一个 "media"，用户根本分不清
     *     到底是谁把采集掐了。现在拆开：temp / media 各一档。
     *
     * ⚠ **只读**：不改任何计时状态。所以下面不调 [mediaSupAllActive] / [tempParkMediaActive]
     *   —— 那两个在「首次命中」时会写 since 并打日志，查询不该产生副作用。
     *   这里用它们各自的只读等价判据（同样的三个条件，只是不写状态）。
     */
    fun stopReasonCode(ctx: Context): String = try {
        when {
            com.qinl.car.pub.wui.BleRuntime.userPauseOn(ctx) -> "manual"
            com.qinl.car.pub.wui.BleRuntime.schedPauseActive(ctx) -> "sched"
            com.qinl.car.pub.wui.BleRuntime.chargePauseActive(ctx) -> "charge"
            com.qinl.car.pub.wui.BleRuntime.wifiPauseActive(ctx) -> "wifi"
            tempParkReadOnly(ctx) -> "temp"
            supAllReadOnly(ctx) -> "media"
            else -> ""
        }
    } catch (_: Throwable) { "" }

    /**
     * ★★★ 3.21.86：「临时下车」停采判据的**只读**版本（给 [stopReasonCode] 用）。
     *  与 [tempParkMediaActive] 同源三条：勾了 + 没到期 + 媒体/通话蓝牙连着。
     */
    private fun tempParkReadOnly(ctx: Context): Boolean = try {
        /* ★ 3.24.72：媒体抑制不再停采 ⇒ 这里恒 false。
           保留函数是为了 [stopReasonCode] / [mediaPauseCond] 的调用点不动 ——
           它们问「是不是媒体停采」，现在的正确答案永远是「不是」。 */
        false
    } catch (_: Throwable) { false }

    /**
     * ★★★ 3.21.86：「媒体抑制全选停采」的**只读**版本。
     *  与 [mediaSupAllActive] 同源：未被空调豁免 + 全选且车机蓝牙连着 + 没到 30 分钟上限。
     */
    private fun supAllReadOnly(ctx: Context): Boolean = try {
        /* ★ 3.24.72：全选也不再停采（与 [mediaSupAllActive] 同一条定案）⇒ 恒 false。 */
        false
    } catch (_: Throwable) { false }

    /**
     * ★★★ 3.21.80（用户 2026-11-09「媒体蓝牙抑制 上锁解锁全选 就停止采集 断开要能立马恢复
     * 单选不停采集」）：**第五条停采判据** —— 媒体抑制「解锁+上锁」两颗全选时，
     * 判定链没有决定要做 ⇒ 直接停采最省电。
     *
     *   · **恢复路径（即时）**：ACL / profile 连接态广播 → MediaBtProbe 接收器 →
     *     onLinkLost → [sync] → 本判据重算 → false ⇒ 立刻醒（3.21.80 修好了
     *     「广播来了 sync 叫不到」的病根）。
     *   · **单选不停采**：只选一颗时本判据恒 false，保持原语义（只拦那个方向）。
     *   · **30 分钟安全阀**：链路状态广播可能被 ROM 吞 ⇒ 防止永久停采，
     *     连续停满 30 分钟强制恢复；断开重连会重新计时（与临时下车同款但独立计时）。
     */
    fun mediaSupAllActive(ctx: Context): Boolean = try {
        /* ★★★ 3.24.72（用户 2026-11-21）：「媒体抑制 不抑制采样 只拦截指令」。
           与 [tempParkMediaActive] 同一条定案 —— 全选（解锁+上锁）**也不停采**。
           原来停采的理由是「判定链没有决定要做」，但实测车机蓝牙在几十米外仍连着，
           停采等于把「人真的走远」这条唯一的证据源掐掉。现在采集恒跑，
           抑制只在动作层（`BleScanService.autoActionInner`）拦指令。 */
        false
    } catch (_: Throwable) {
        false
    }

    /* ★ 3.23.40：KEY_SUPALL_EXPIRED 已删（取消 30 分钟上限）。KEY_SUPALL_SINCE 只作日志去重标记。 */
    private const val KEY_SUPALL_SINCE = "auto_pause_supall_since"

    private fun supAllHoldSince(ctx: Context): Long = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_SUPALL_SINCE, 0L)
    } catch (_: Throwable) { 0L }

    private fun setSupAllHoldSince(ctx: Context, v: Long) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_SUPALL_SINCE, v).apply()
        } catch (_: Throwable) {}
    }

    /** 断开 / 取消全选 ⇒ 清掉「本次已记录」标记。 */
    fun resetSupAllHold(ctx: Context) {
        if (supAllHoldSince(ctx) != 0L) setSupAllHoldSince(ctx, 0L)
    }

    /**
     * ★★★ 3.21.35：**第四条 —— 「临时下车」且媒体蓝牙还连着 ⇒ 停采。**
     *
     * ★★★ 3.21.87（用户 2026-11-10）：**「临时下车」开关已删除，合并进「媒体抑制 · 上锁」。**
     *   用户原话：「把媒体抑制下面的上锁那个按钮当成临时下车不就好了吗？把临时下车这个按钮取消，
     *   本来他俩就是一个功能。」
     *
     *   事实核对（改写前）：两条判据的连接条件完全一样（A2DP 或 HFP-开关），30 分钟安全阀也一样，
     *   唯一差别只是「上锁」原来**不停采**。既然停采状态下判定链根本不跑，拦不拦锁车没有区别 ⇒
     *   上锁本来就该等于临时下车。现在判据直接从 `suppressLock()` 取，不再读 `tempPark` 配置
     *   （那个 key 保留只为兼容老数据，不再有 UI 入口）。
     *
     * 前提（车主实测确认，2026-11-05）：**车机一熄火，媒体蓝牙立马断开；**
     * **不熄火则一直保持连接**。于是「媒体蓝牙连接态」就等价于「车辆是否通电」：
     *
     *   · 连着  ⇒ 车没熄火 ⇒ 人临时下车但还在车边 ⇒ 判定链这段时间**没有任何决定要做**
     *            （不用判走近、也不用判走远）⇒ 停了不损失功能，反而避开了
     *            「人蹲后备箱整理东西，RSSI 拖在阈值上下定」这类误动作；
     *   · 断开  ⇒ 车已下电 ⇒ 本场景结束 ⇒ 断开广播当场把采集叫醒（见 [MediaBtProbe.onLinkLost]），
     *            然后走原来的判定链（屋里走远 → 判定锁车；回来 → 正常解锁）。
     *
     * ⚠ 这不是「无条件停采」：没绑媒体蓝牙 / 媒体蓝牙没连 ⇒ 判据不成立，
     *   一切照旧。这也是为什么它只能建立在「熄火即断」这个实测前提上。
     */
    fun tempParkMediaActive(ctx: Context): Boolean = try {
        /* ★★★ 3.24.72（用户 2026-11-21，群「21宋plusdmi阵雨」现场）：
           **媒体抑制只拦指令，不停采集。** 本函数恒 false，判据整体退役。

           ## 用户原话
             「在媒体抑制不抑制采样 只拦截指令 这个和临时下车无关。」

           ## 为什么原来要停
             3.21.87 把「临时下车」合并进「媒体抑制·上锁」，前提是
             「车机一熄火媒体蓝牙立马断、不熄火则一直连着」⇒ 连着就等于车还通着电、
             人还在车边、判定链没有决定要做。

           ## 为什么这个前提在实车上不成立
             群友现场（2026-11-21）：启动车辆时车机蓝牙连上，之后**人离开车、车机蓝牙仍连着**
             ⇒ 本判据一直为 true ⇒ 采集全程停着。于是：
               · 走远判定根本跑不起来（没有采样输入）
               · 就算跑了，动作也会被 `BleScanService` 的「临时下车」闸拦下
             用户看到的就是「下车没锁车、日志里只有启动那一条拦截」。
             车机 BLE 的有效距离是几十米，不能用「链路还在」推断「人还在车边」。

           ## 现在的口径
             · 采集**永远不停**（采样 / 判定链照跑，才能及时发现真的走远）
             · 「媒体抑制·上锁」只在**动作层**拦截（`BleScanService.autoActionInner` 那道闸）
             · 代价是多耗一点电 —— 这是用户明确选择的取舍，不许再加回来。
           ⚠ 保留函数签名：BleRuntime / WebBridge / BgRecheckReceiver 还在问「是不是媒体停采」，
             恒 false 就是正确答案（现在永远不会因媒体停采）。 */
        false
    } catch (_: Throwable) {
        false
    }

    /** ★ 3.24.72：已随 [tempParkMediaActive] 一并退役（媒体抑制不再停采）。
     *   原「连着 ⇒ 停采」判据整段删除 —— 车机 BLE 在几十米外仍连着，
     *   用链路存在推断「人在车边」是错的。仅保留 key 兼容与日志去重标记。 */

    /* ★ 3.23.40：TP_HOLD_MAX_MS（30 分钟安全阀）已删，用户要求「取消30分钟限定时间」。
       KEY_TP_SINCE 保留，只当「本次进入是否已记录」的标记（用来去重日志）。 */
    private const val KEY_TP_SINCE = "auto_pause_tp_since"

    private fun tpHoldSince(ctx: Context): Long = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_TP_SINCE, 0L)
    } catch (_: Throwable) { 0L }

    private fun setTpHoldSince(ctx: Context, v: Long) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_TP_SINCE, v).apply()
        } catch (_: Throwable) {}
    }

    /** 条件不再成立 ⇒ 清掉「本次已记录」标记，下次进入重新打一条日志。 */
    fun resetTempParkHold(ctx: Context) {
        if (tpHoldSince(ctx) != 0L) setTpHoldSince(ctx, 0L)
    }

    @Volatile private var lastTpLogAt = 0L
    private fun tempParkLog(msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastTpLogAt < 60_000L) return
        lastTpLogAt = now
        try { AppLog.add(msg) } catch (_: Throwable) {}
    }

    private fun hadActive(ctx: Context): Boolean = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO, false)
    } catch (_: Throwable) {
        false
    }

    private fun putActive(ctx: Context, v: Boolean) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO, v).apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * 状态校准：把「自动停扫」的实际生效情况跟配置对齐。
     * 幂等、无变化时零开销（只读一次 prefs + 两个判定），随便调。
     */
    /**
     * ★★★ 3.21.21：**防重入**。
     *
     * 解除停采时 [sync] 会自己调 [BleScanService.start]；而 start() 在"采集被关"时
     * 又会回调 [sync] 做一次重判（3.21.21 新增）。没有这道闸就是无限递归。
     */
    @Volatile
    private var syncing = false

    fun sync(ctx: Context, why: String) {
        if (syncing) return
        syncing = true
        try {
            val app = ctx.applicationContext
            val want = active(app)
            val had = hadActive(app)
            val userOff = try { com.qinl.car.pub.wui.BleRuntime.userPauseOn(app) } catch (_: Throwable) { false }

            /* ★★★ 3.21.22：**意图没变时只做"状态修复"，绝不重发指令**。
             *
             * 旧写法 `if (want == had) return` 有两个洞：
             *   ① 服务被系统杀掉后，配置意图仍是"该停"，但服务已经不在 ⇒ 没人再去把它请回来；
             *   ② 反向也会翻车：如果拿"服务实际状态"当判据，exitIdle 是**异步**的
             *      （startService 排队，要等下一轮 onStartCommand 才生效），
             *      sync 紧接着再跑一次会看到"还是 idle"，于是又发一次唤醒 —— 无限循环。
             * ⇒ 判据取**配置意图**（had），只补一种情况：该休眠但服务没在休眠（被杀 / 刚被拉起）。
             */
            if (want == had) {
                /* ★ 3.24.46：停采期间持续刷新「是不是媒体在压着」——
                   停采条件是个 OR，另一条先立起来、媒体后来才接上时不会走下面的 want 分支。 */
                if (want && !pausedByMedia) pausedByMedia = mediaPauseCond(app)
                if (want && !userOff && !com.qinl.car.pub.BleScanService.isIdleNow()) {
                    val now = System.currentTimeMillis()
                    if (now - lastRepairAt >= REPAIR_GAP_MS) {
                        lastRepairAt = now
                        AppLog.add("停采状态修复（$why）：应休眠但服务不在休眠 → 重新请入休眠态")
                        try { com.qinl.car.pub.BleScanService.enterIdle(app, why) } catch (_: Throwable) {}
                    }
                }
                return
            }
            putActive(app, want)
            if (want) {
                // ★ 3.24.46：记下本次停采的「性质」（见 [pausedByMedia]）。只读判据，无副作用。
                pausedByMedia = mediaPauseCond(app)
                // ── 进入自动停采 ──
                if (userOff) {
                    // 用户总开关也关着 ⇒ 服务真的停掉（用户 2026-10-28 定案「关直接停后台所有动作」）
                    try { BleScanService.stop(app) } catch (_: Throwable) {}
                    AppLog.add("后台停采生效（$why）：总开关也是关的 → 服务已停")
                } else {
                    // ★ 3.21.22：只休眠、不停服务。这是"秒级恢复"的全部前提。
                    try { com.qinl.car.pub.BleScanService.enterIdle(app, why) } catch (_: Throwable) {}
                    AppLog.add("后台自动停采生效（$why）：服务常驻、采集休眠（条件解除后 1~3 秒恢复）")
                }
                scheduleResume(app, why)
                scheduleWifiRecheck(app)
                // ★ 3.21.15：充电停采没有"到点"，插拔会发广播；但 ROM 可能吞掉广播 ⇒ 兜底复核
                scheduleChargeRecheck(app)
                try {
                    if (com.qinl.car.pub.wui.BleRuntime.chargePauseActive(app)) {
                        AppLog.add("停采原因：手机正在充电（已开「充电时停止采集」）")
                    }
                } catch (_: Throwable) {}
                // ★★★ 3.21.35：第四条停采——临时下车 + 媒体蓝牙连着。
                try {
                    if (tempParkMediaActive(app)) {
                        AppLog.add("临时下车：媒体蓝牙连着 ⇒ 车未熄火，人就在车边 ⇒ 暂停采集（断开即恢复）")
                    }
                } catch (_: Throwable) {}
                try { scheduleTempParkRecheck(app) } catch (_: Throwable) {}
                // ★ 3.20.63：把"为什么停"写清楚（SSID / 信号值 / 门槛）。
                try {
                    if (com.qinl.car.pub.wui.BleRuntime.wifiPauseActive(app)) {
                        val v = com.qinl.car.pub.wui.BleRuntime.wifiVerdict
                        if (v.isNotEmpty()) AppLog.add("停扫判定：$v")
                    }
                } catch (_: Throwable) {}
                // ★★★ 3.20.68：停采期间**单独**武装显著运动（人一动就立刻重判一次）。
                try { MotionWake.arm(app) } catch (_: Throwable) {}
            } else {
                // ── 解除 ──
                /* ★ 3.24.46：这一次解除如果是「媒体连着」判据松开的（= 熄火把蓝牙断掉），
                   记下时刻 —— BleScanService 用它把「熄火拉起的采集恢复」从恢复直通里摘出去。
                   总开关关着时不记：那种情况服务根本没起，没有"恢复"可言。 */
                if (pausedByMedia) {
                    pausedByMedia = false
                    if (!userOff) lastMediaPauseReleaseAt = System.currentTimeMillis()
                }
                cancelWifiRecheck(app)
                cancelChargeRecheck(app)
                cancelTempParkRecheck(app)
                // ★ 3.20.68：停采结束，交回服务内 MotionGate（同一个传感器不挂两份监听）
                try { MotionWake.disarm(app) } catch (_: Throwable) {}
                if (!userOff) {
                    // ★ 3.21.22：原地唤醒（服务不在则等价一次正常启动）
                    try {
                        com.qinl.car.pub.BleScanService.exitIdle(app, why)
                    } catch (t: Throwable) {
                        AppLog.add("自动停采解除（$why）但服务拉起失败：" + (t.message ?: ""))
                        return
                    }
                    AppLog.add("自动停采条件解除（$why）→ 蓝牙服务已恢复采集（原地唤醒）")
                } else {
                    AppLog.add("自动停采条件解除（$why），但后台采集总开关是关的，保持停")
                }
            }
        } catch (t: Throwable) {
            AppLog.add("自动停扫校准失败：" + (t.message ?: t.javaClass.simpleName))
        } finally {
            syncing = false
        }
    }

    /** ★ 3.21.22：状态修复的最小间隔 —— 防止高频 sync（每分钟心跳 / 每次广播）反复尝试拉起。 */
    private const val REPAIR_GAP_MS = 20_000L

    @Volatile
    private var lastRepairAt: Long = 0L

    /**
     * ★★★ 3.24.46：**本次停采是不是「媒体蓝牙连着」这条判据立起来的**（"temp" / "media"）。
     *
     * 为什么需要这个标记：BleScanService 要判断「这次采集恢复是不是熄火拉起的」，
     * 好关掉恢复直通。只看「最近 60 秒内有没有断开记录」不够 —— 迟到的 ACL 广播
     * （深睡时排队几十秒甚至几分钟才投递）会把一次**跟断开无关**的恢复（WiFi 停采恢复 /
     * 系统冻结后唤醒）也扣上「媒体断开」的帽子，于是人到车边、信号在线上方却不解锁，
     * 正好打死 3.21.54 / 3.24.06 修的那两个现场。
     *
     * 只有「媒体连着」这条判据立起来的停采，解除时**必然**是车机蓝牙断了（熄火）——
     * 也只有这种恢复，才该关掉恢复直通。
     */
    @Volatile private var pausedByMedia = false

    /** 最近一次「媒体停采」解除的时刻（0 = 本次进程内没发生过）。 */
    @Volatile var lastMediaPauseReleaseAt: Long = 0L
        private set

    /** [ms] 毫秒内是否有一次「媒体停采」刚被解除（= 熄火把采集叫醒）。 */
    fun mediaPauseReleasedWithin(ms: Long): Boolean {
        if (ms <= 0L) return false
        val t = lastMediaPauseReleaseAt
        return t > 0L && System.currentTimeMillis() - t <= ms
    }

    /**
     * ★ 3.24.46：本次停采期间，「媒体连着」这条判据是否压着（只读，无副作用）。
     * ⚠ `want == had` 早退分支也要刷新 —— 否则「先 WiFi 停采、上车后蓝牙连上、
     *   开走时 WiFi 掉出覆盖」这条链上，停采从头到尾没离开过，`pausedByMedia`
     *   就永远停在停采开始时那个 false，熄火时白白漏掉这一刀。
     */
    private fun mediaPauseCond(ctx: Context): Boolean = try {
        tempParkReadOnly(ctx) || supAllReadOnly(ctx)
    } catch (_: Throwable) { false }

    /**
     * 定时停扫 → 按「时段结束时刻」排恢复闹钟。
     * ⚠ 只对**定时**条件负责；WiFi 的恢复靠 NetworkCallback（没有"到点"可言）。
     * ⚠ 若服务此刻在跑（理论上不会——刚 stop 过），这颗闹钟多响一次无害：
     *   服务幂等，且 bgPaused 若仍为 true 会被 onStartCommand 自己拒掉。
     */
    fun scheduleResume(ctx: Context, why: String) {
        // WiFi-only 的停扫没有"到点"，交给 NetworkCallback
        if (!com.qinl.car.pub.wui.BleRuntime.schedPauseActive(ctx)) return
        try {
            // ★★★ 3.20.68：多场景之后不能再拿"第一个时段"当答案 ——
            //   必须找**当前真正命中的那几段**，取它们里**最早**的结束时刻。
            //   取最早是保守方向：多响一次无害（服务幂等，`bgPaused` 若仍为 true 会被
            //   onStartCommand 自己拒掉）；取最晚则会让人在中间那段结束时白停几分钟。
            val nowMin = com.qinl.car.pub.BgScene.nowMin()
            /* ★ 3.24.41：过滤也要带星期 —— 否则「只在工作日停扫」的场景在周末照样被算成
               "当前命中"，会白排一颗恢复闹钟（无害但会让日志/时序看着像在停）。 */
            val dow = com.qinl.car.pub.BgScene.nowDow()
            val hitEnd = com.qinl.car.pub.BgScene.times(ctx)
                .filter { it.usable && com.qinl.car.pub.BgScene.timeHit(it, nowMin, dow) }
                .map { com.qinl.car.pub.BgScene.endEpoch(it.start, it.end) }
                .filter { it > 0L }
                .minOrNull() ?: return
            // ★★★ 3.20.82（补半截）：触发时刻必须**跨过**时段结束的闭区间边界，
            //   否则到点那一分钟 receiver 判"仍在时段内"，把恢复闹钟重排到明天（见 RESUME_GRACE_MS）。
            //   相邻/重叠时段不受影响：结束+90s 若落进下一段，仍判"仍该停"→ 重排下一段的结束时刻+宽限。
            val at = hitEnd + RESUME_GRACE_MS
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = resumePi(ctx) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                } catch (e: SecurityException) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                }
            } else {
                am.set(AlarmManager.RTC_WAKEUP, at, pi)
            }
            val hhmm = try {
                java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(at))
            } catch (_: Throwable) {
                "?"
            }
            AppLog.add("已排自动恢复闹钟（$why 命中时段的结束时刻）：$hhmm")
        } catch (_: Throwable) {
        }
    }

    /**
     * ★★★ 3.20.82（用户）：恢复闹钟的 PendingIntent —— 改用**广播接收器**（与 WiFi 复核同一写法）。
     *
     * 旧写法 `getForegroundService(... ACTION_AUTO_RESUME)` 在 Android 12+（本 App targetSdk 34）
     * 会被系统拒绝从「后台 / Doze 下的闹钟」直接拉起前台服务
     * （ForegroundServiceStartNotAllowedException / SecurityException），表现就是
     * 「定时结束后没拉起后台，只有重新打开 App 才吊起保活」—— 和 3.20.72 之前 WiFi 那个毛病一模一样。
     * WiFi 当时改成广播接收器 + setExactAndAllowWhileIdle 修好了；定时这条虽然 3.20.68 也用了
     * setExactAndAllowWhileIdle（保证到点响），却漏了 FGS 那半截，依旧走 getForegroundService，
     * 于是后台拉不起。
     *
     * 现在与 WiFi 完全一致：闹钟到点 → BgRecheckReceiver.onReceive（后台可跑）→ 重新判定，
     * 定时段已结束且 WiFi 没拦、总开关开着 ⇒ AutoPause.sync 把服务拉回来。
     */
    fun resumePi(ctx: Context): PendingIntent? = try {
        val i = Intent(ctx, com.qinl.car.pub.BgRecheckReceiver::class.java)
            .setAction(com.qinl.car.pub.BgRecheckReceiver.ACTION_RECHECK)
        PendingIntent.getBroadcast(
            ctx, RESUME_REQ, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    } catch (_: Throwable) {
        null
    }

    /**
     * ★ 3.20.63：排一次「WiFi 信号复核」。
     *
     * ★★★ 3.20.68（用户 2026-10-30）：「现在这个定时和 WiFi 限制的扫描。但是我们 APP
     * 最耗电的是 CPU 唤醒。能不能在限制的情况下把 CPU 也降低？」
     *
     * 旧写法是 `PendingIntent.getForegroundService(BleScanService, AUTO_RECHECK)` ——
     * 每 5 分钟**把整个前台服务拉起来一次**：onCreate 全套（恢复接近状态、建通知渠道、
     * 起扫描看门狗、连巴法云 MQTT、读凭据…）+ onStartCommand → 发现还在停扫 → stopSelf。
     * 也就是说"停扫期间最耗电的恰恰是复核本身"：为了判断该不该停，先把整个 App 启动一遍。
     *
     * 现在改成**广播接收器 + 自适应退避**：
     *   · 只拉起进程（Application），跑一个 receiver —— 不建前台服务、不建通知、不连 MQTT；
     *   · 间隔按"连续几次结论都是仍该停"往后放：5 → 10 → 20 分钟；
     *   · 信号已经贴到门槛边上（|rssi − hold| < 8dB，人正在门口/楼道）**不退避**，
     *     保持 5 分钟 —— 这一段最需要及时恢复扫描，退避等于把自动解锁掐掉。
     *
     * ⚠ 只在 WiFi 这一条停扫生效时排；定时停扫有它自己的"到点恢复"闹钟，不需要这个。
     */
    fun scheduleWifiRecheck(ctx: Context) {
        try {
            if (!com.qinl.car.pub.wui.BleRuntime.wifiPauseActive(ctx)) return
            // 用户总开关关着 ⇒ 不排：服务本来就该停，信号变强变弱都一样，
            // 排了只会白唤醒一次进程。
            if (com.qinl.car.pub.wui.BleRuntime.userPauseOn(ctx)) return
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = wifiRecheckBcPi(ctx) ?: return
            val gap = recheckIntervalMs(
                ctx,
                chargeStop = com.qinl.car.pub.wui.BleRuntime.chargePauseActive(ctx),
                wifiStop = true,
                schedStop = com.qinl.car.pub.wui.BleRuntime.schedPauseActive(ctx)
            )
            // ★★★ 3.20.72（用户「WiFi 定时停扫 只有 App 开着才有反应，关了 App 就没动静」）：
            //   原 setAndAllowWhileIdle 不要求精确闹钟权限，但 App 被杀 + 设备进 Doze 时，
            //   这个闹钟会被系统批处理、严重延迟（华为等激进省电 ROM 甚至几小时不响）。
            //   结果：人走出 WiFi 覆盖区后，后台扫描该恢复却迟迟不恢复 —— 体感就是
            //   「关了 App 就没反应，只有重新打开 App 才吊起保活」。
            //   改成 setExactAndAllowWhileIdle（与 scheduleResume 同一条系统豁免路径），
            //   Doze 下也准时唤醒；无精确闹钟权限时回退 setAndAllowWhileIdle（仍可用，仅被延迟）。
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + gap, pi)
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + gap, pi)
                }
            } catch (e: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + gap, pi)
            }
        } catch (_: Throwable) {
        }
    }

    // ── ★ 3.20.68：复核退避（连续"仍该停"越多，间隔越松）──────────────────

    private const val KEY_RECHECK_STREAK = "bg_recheck_streak"

    /**
     * ★★★ 3.21.32：**上次判定"仍该停"的原因**。
     *
     * 为什么必须记下来：恢复那一刻三条条件**全都是 false**，当场再算一次只会得到"未知"，
     * 日志就成了「条件已解除（未知）→ 恢复后台采集」—— 等于没交代。真正想知道的是
     * 「刚才是什么在挡着采集，现在它怎么了」，那个答案只在"仍该停"的那一次里存在。
     */
    private const val KEY_PAUSE_REASON = "bg_pause_reason"

    fun setPauseReason(ctx: Context, why: String) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_PAUSE_REASON, why).apply()
        } catch (_: Throwable) {
        }
    }

    fun pauseReason(ctx: Context): String = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PAUSE_REASON, "") ?: ""
    } catch (_: Throwable) {
        ""
    }

    private fun streakOf(ctx: Context): Int = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_RECHECK_STREAK, 0)
    } catch (_: Throwable) {
        0
    }

    /** 复核 receiver 判定"仍该停"后调用：连续次数 +1（上限 8，再大也没意义）。 */
    fun bumpRecheckStreak(ctx: Context): Int {
        val n = (streakOf(ctx) + 1).coerceAtMost(8)
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_RECHECK_STREAK, n).apply()
        } catch (_: Throwable) {
        }
        return n
    }

    /** 复核 receiver 判定"不该停"后调用（真正恢复扫描了，下次从 5 分钟重新数）。 */
    fun resetRecheckStreak(ctx: Context) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_RECHECK_STREAK, 0).apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * 本次复核该隔多久。
     * ⚠ 贴边的（|rssi − 本场景门槛| < 8dB）**永远 5 分钟**：这一段人正在走出去，
     *   退避到 20 分钟等于让自动解锁最多迟滞 20 分钟才恢复。
     *
     * ★★★ 3.21.32：**三条停采条件由调用方算好传进来，这里不再自己读一遍**。
     *   原来这个函数内部重新调 `chargePauseActive / wifiPauseActive / schedPauseActive`，
     *   而调用方（[BgRecheckReceiver]）几行前刚算过同样的东西 —— 两次读取之间条件一变，
     *   「该排几分钟」和「日志说的原因」就会互相矛盾（日志写"手机正在充电"、间隔却按 WiFi 退避算）。
     *   现在只消费一份事实。
     */
    fun recheckIntervalMs(
        ctx: Context,
        chargeStop: Boolean = false,
        wifiStop: Boolean = false,
        schedStop: Boolean = false,
    ): Long {
        return try {
            // ★★★ 3.21.21：**充电停采不吃 WiFi 的退避阶梯**。
            //   WiFi 的 5→10→20 分钟退避是按"人在家里、信号就在那儿"设计的；
            //   充电场景是"拔线"这个离散动作，退避到 20 分钟等于让人站在车边干等。
            val chargeOnly = chargeStop && !wifiStop && !schedStop
            if (chargeOnly) return CHARGE_RECHECK_MS
            if (com.qinl.car.pub.wui.BleRuntime.wifiNearEdge) return WIFI_RECHECK_MS
            when (streakOf(ctx)) {
                in 0..1 -> WIFI_RECHECK_MS
                in 2..3 -> WIFI_RECHECK_MS * 2
                else -> WIFI_RECHECK_MS * 4
            }
        } catch (_: Throwable) {
            WIFI_RECHECK_MS
        }
    }

    fun cancelWifiRecheck(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            // ★ 3.20.68：两种都撤 —— 新的（广播）与 3.20.63 遗留的（FGS）。
            //   升级上来的用户手里可能还挂着旧那颗，不撤它会在 5 分钟后把整个服务拉起来一次。
            wifiRecheckBcPi(ctx)?.let { am.cancel(it) }
            wifiRecheckPi(ctx)?.let { am.cancel(it) }
        } catch (_: Throwable) {
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // ★★★ 3.21.15：充电停采的兜底复核
    //
    // 正常路径是系统广播 ACTION_POWER_CONNECTED / DISCONNECTED（ChargeReceiver）
    // —— 这两个是 Android 8+ **隐式广播豁免名单**里的，静态注册也能收到。
    // 但国产 ROM 仍有吞广播的情况，所以在停采期间每 15 分钟轻量复核一次
    // （与 WiFi 那条同一个 receiver，只拉进程、不起服务）。
    // ══════════════════════════════════════════════════════════════════
    private const val CHARGE_RECHECK_REQ = 4522

    /**
     * 充电停采期间的兜底复核周期。
     * ★★★ 3.21.21：15 分钟 → **2 分钟**。
     *   插拔本该由系统广播即时通知，但现场（diag-20261104-203510）小米 Android 16
     *   把 `ACTION_POWER_DISCONNECTED` 吞了：20:13 插电停采 → 20:34 拔线后仍不恢复，
     *   中间唯一的一颗兜底闹钟还是 15 分钟。拔线是**秒级事件**，让人等 15 分钟没有道理。
     *   2 分钟一次的 onReceive 只读一个 prefs + BatteryManager，开销可忽略。
     */
    const val CHARGE_RECHECK_MS = 2 * 60_000L

    /**
     * ★★★ 3.21.35：「临时下车停采」的保底复核周期。
     *
     * 正常情况下它永远不会被用到 —— 媒体蓝牙断开的广播会当场把采集叫醒。
     * 它只管三种异常：
     *   ① 广播被 ROM 吞掉 / 注册失败 ⇒ 没人叫醒；
     *   ② 媒体 proxy 被系统回收 ⇒ 状态卡在「连着」；
     *   ③ 用户忘了取消勾选、而车又没熄火（比如在车里睡觉）。
     * 10 分钟一次 onReceive 只读两个 prefs + 一次 binder，成本可忽略。
     */
    const val TEMPPARK_RECHECK_MS = 10 * 60_000L
    private const val TEMPPARK_RECHECK_REQ = 4523

    fun scheduleTempParkRecheck(ctx: Context) {
        try {
            if (!tempParkMediaActive(ctx)) return
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = tempParkRecheckPi(ctx) ?: return
            val at = System.currentTimeMillis() + TEMPPARK_RECHECK_MS
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, at, pi)
                }
            } catch (_: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
        } catch (_: Throwable) {
        }
    }

    fun cancelTempParkRecheck(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            tempParkRecheckPi(ctx)?.let { am.cancel(it) }
        } catch (_: Throwable) {
        }
    }

    private fun tempParkRecheckPi(ctx: Context): PendingIntent? = try {
        val i = Intent(ctx, com.qinl.car.pub.BgRecheckReceiver::class.java)
            .setAction(com.qinl.car.pub.BgRecheckReceiver.ACTION_RECHECK)
        PendingIntent.getBroadcast(
            ctx, TEMPPARK_RECHECK_REQ, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    } catch (_: Throwable) {
        null
    }

    fun scheduleChargeRecheck(ctx: Context) {
        try {
            if (!com.qinl.car.pub.wui.BleRuntime.chargePauseActive(ctx)) return
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = chargeRecheckPi(ctx) ?: return
            val at = System.currentTimeMillis() + CHARGE_RECHECK_MS
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, at, pi)
                }
            } catch (_: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
        } catch (_: Throwable) {
        }
    }

    fun cancelChargeRecheck(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            chargeRecheckPi(ctx)?.let { am.cancel(it) }
        } catch (_: Throwable) {
        }
    }

    private fun chargeRecheckPi(ctx: Context): PendingIntent? = try {
        val i = Intent(ctx, com.qinl.car.pub.BgRecheckReceiver::class.java)
            .setAction(com.qinl.car.pub.BgRecheckReceiver.ACTION_RECHECK)
        PendingIntent.getBroadcast(
            ctx, CHARGE_RECHECK_REQ, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    } catch (_: Throwable) {
        null
    }

    /** ★ 3.20.68：轻量复核的 PendingIntent（广播，拉起进程但**不起服务**）。 */
    private fun wifiRecheckBcPi(ctx: Context): PendingIntent? = try {
        val i = Intent(ctx, com.qinl.car.pub.BgRecheckReceiver::class.java)
            .setAction(com.qinl.car.pub.BgRecheckReceiver.ACTION_RECHECK)
        PendingIntent.getBroadcast(
            ctx, WIFI_RECHECK_REQ, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    } catch (_: Throwable) {
        null
    }

    /** 3.20.63 的 FGS 版 —— 现在**只用于 cancel**（撤掉升级残留的那颗）。 */
    private fun wifiRecheckPi(ctx: Context): PendingIntent? = try {
        val i = Intent(ctx, BleScanService::class.java).setAction(BleScanService.ACTION_AUTO_RECHECK)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(ctx, WIFI_RECHECK_REQ, i, flags)
        } else {
            PendingIntent.getService(ctx, WIFI_RECHECK_REQ, i, flags)
        }
    } catch (_: Throwable) {
        null
    }
}

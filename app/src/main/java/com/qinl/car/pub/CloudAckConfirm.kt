package com.qinl.car.pub

import android.content.Context
import com.qinl.car.pub.byd.BydLocal
import com.qinl.car.pub.cloud.WatchCloud
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ★★★ 3.20.11（用户 2026-10-25：「云端操作什么都是未回执」→「改」）
 *
 * # 云控的「结果确认」—— 不再等回执，改看车况
 *
 * ## 为什么必须换路（3.20.10 实测定案，别再回头试回执）
 * 比亚迪的 `/control/remoteControlResult` **不下发执行终态**：
 *   · watch 域（扫码）：`remoteControl` 响应**没有 `uuid`**，用我们自己的 `requestSerial`
 *     去查它，100% 回 `code=2 网络繁忙`（diag-20261025-021349，4/4）；
 *   · 账户域：`byd/BydCar.kt` 里有 163 次核对 —— 响应永远是 `code=0` + 4 个字段，
 *     这 4 个键里**不含** `controlState` / `res`。
 * ⇒ 不是字段名错、不是 serial 传法错，是**这个 HTTP 接口本身不给结果**。
 *   原厂 App 拿「车已执行」靠的是 **MQTT 推送**，那是另一条我们没接的通道。
 *
 * ## 现在怎么做：用「车况」反推
 * 车况通道是**一直好用**的（同一份诊断里 `车况 OK` 82/82，每次 106 + 66 字段）。
 * 所以云控下发后等车端执行完（[FIRST_DELAY_MS]），拉一次**新鲜车况**，比对期望状态：
 *   · 达成   → 台账改判「**成功**」（via 带「·已确认」），绿
 *   · 未达成 → 台账改判「**未确认**」（黄色）＋ detail 写明车况原文，**不谎报成功**
 *   · 拉不到 / 字段没上报 → **一个字都不改**，保留原来那条「已下发给云端」
 *
 * 这比云端回执还准：回执只能说"车收到了"，车况能说"**门真的开了**"。
 *
 * ## 三条设计约束（都是踩过的坑）
 * 1. **绝不拖慢主流程**：`schedule()` 立刻返回，确认全程在后台协程跑。
 *    台账先写「已下发」（毫秒级），十来秒后**原地改判**，用户只看到结论变绿。
 * 2. **绝不请求放大**：[gate] 串行化确认任务 + 车况缓存带「必须晚于本次指令」的新鲜度判断
 *    ⇒ 连发 4 条只拉 1 次车况。这是 **code=2 网络繁忙**（云端限流）的根因防治。
 * 3. **判不出就不判**：字段是 null / 空壳车况（`stale=true`）/ 读数早于指令时刻 ⇒ 一律当"没判据"，
 *    保留原结论。宁可留一条"已下发"，也绝不因为"没看到"就报失败。
 */
object CloudAckConfirm {

    private const val TAG = "云控确认"

    /**
     * 下发后等多久再拉车况。
     *
     * 6 秒 = 车端执行（3~5 秒）+ 状态上报云端（1~2 秒）的经验值；
     * 与 [com.qinl.car.pub.BleScanService] 自动复核的 `AUTO_RECHECK_DELAY_MS` 同量级。
     * 再快就是拿旧状态判"没锁上"，再慢用户已经离开台账页了。
     */
    private const val FIRST_DELAY_MS = 6_000L

    /** 单次拉车况的总超时（brief 内部是"触发 + 多轮轮询 + 空调快照"，正常 4~6 秒）。 */
    private const val FETCH_TIMEOUT_MS = 25_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 确认任务串行：同一时刻只拉一份车况，后面的直接用它的结果（防请求放大）。 */
    private val gate = Mutex()

    @Volatile
    private var appCtx: Context? = null

    /** 最近一份成功拉到的车况 + 时刻（供 [gate] 后面的任务复用）。 */
    @Volatile
    private var lastBrief: Map<String, Any?>? = null

    @Volatile
    private var lastBriefAt: Long = 0L

    /** ★ 3.20.12：最近一次「已推到界面」的那份车况的时刻（同一份不重复推）。 */
    @Volatile
    private var lastAppliedBriefAt: Long = 0L

    /** 在 [QinlApp.onCreate] 里登记一次（云控队列本身不持有 Context）。 */
    fun attach(ctx: Context) {
        appCtx = ctx.applicationContext
        try { WatchCloud.attach(ctx) } catch (swE: Throwable) { AppLog.swallow("cloud.ack:84", swE) }
    }

    // ───────────────────────── 动作 → 期望状态 ─────────────────────────

    /**
     * 这个动作能不能用车况确认？返回判定用的「期望项」，null = 不可确认。
     *
     * 只收「车况里真有、且语义唯一」的几项：
     *   · `lock` / `unlock` → `locked`
     *   · `ac_on` / `ac_off` → `air_on`
     *   · `windows`（关窗） / `air_vent`（透气开窗） → `windows_open_n` + `windows_known`
     *   · `off` → 按实际通道判（3.26.175 起）：account 只认 `engine_on`（真熄火）、
     *     watch 只认 `air_on`（CLOSEAIR 只关空调），见 [reached] 里说明
     *
     * **故意不收**：`find` / `flash` / `trunk_open` / `trunk_close` / `start` / `booking_air`
     *   —— 车况里没有对应字段（闪灯鸣笛是一次性动作、后备箱在 brief 里口径未实证、
     *   预约空调根本不是即时状态）。给它们编一个"确认"就是编数据。
     */
    private fun wanted(action: String): String? = when (action) {
        "lock", "unlock", "ac_on", "ac_off", "windows", "air_vent", "off" -> action
        else -> null
    }

    fun supports(action: String): Boolean = wanted(action) != null

    /** 期待里给用户看的说法（写进台账 detail）。via = 实际走的通道（见 [CloudRoute.command] 的 `_via`）；
     *  offMode = off 在账户域内的实际指令型（见 [schedule]）。 */
    private fun wantText(action: String, via: String, offMode: String = ""): String = when (action) {
        "lock" -> "已锁车"
        "unlock" -> "已解锁"
        "ac_on" -> "空调已开"
        "ac_off" -> "空调已关"
        // ★★★ 3.26.175：off 两条线能力不同，说法必须跟实际通道走——
        //   账户域 REMOTEPOWER = 真熄火；扫码域 CLOSEAIR 只关空调不动发动机，
        //   以前统一写「已熄火/已关空调」，扫码域用户按「熄火」看到「已熄火」就是谎报。
        // ★★★ 3.26.181：账户域空调开着时也只发 CLOSEAIR（车端自动下电），文案如实注明。
        "off" -> when {
            via == "watch" -> "已关空调（该通道不熄火）"
            offMode == "closeair" -> "空调已关（车端将自动熄火）"
            else -> "已熄火"
        }
        "windows" -> "车窗已关"
        "air_vent" -> "车窗已开"
        else -> "已执行"
    }

    /**
     * 车况是否达成期望。
     *
     * @return true = 达成；false = **有判据**且未达成；null = **没判据**（字段没上报 / 空壳），
     *         调用方遇到 null 必须**保留原结论**，不许当失败。
     */
    private fun reached(action: String, b: Map<String, Any?>, via: String, offMode: String = ""): Boolean? {
        // ★ 空壳车况（REQUEST 的占位报文：onlineStatus=-1 / 全零）一律不算判据。
        //   不挡住的话会把"还没上报"读成"没锁上"，直接误报一堆未确认。
        if (b["stale"] == true) return null
        val locked = b["locked"] as? Boolean
        val airOn = b["air_on"] as? Boolean
        val engineOn = b["engine_on"] as? Boolean
        return when (action) {
            "lock" -> locked?.let { it }
            "unlock" -> locked?.let { !it }
            "ac_on" -> airOn?.let { it }
            "ac_off" -> airOn?.let { !it }
            /* ★★★ 3.26.175（工单 QL-20261209 反馈实锤：车况核实「空调关、发动机开」
               却判「已确认：已熄火/已关空调 成功」）：旧宽判「任一满足」是谎报根源——
               账户域熄火（REMOTEPOWER 真下电）复核到「发动机开」时，只要空调恰好关着
               就被 airOn==false 判成成功，用户第二天发现发动机还开着。
               旧注释说「宁可少报未达成，也不误报」，方向对，但写反了：
               airOn==false 恰恰**制造了**误报成功，而不是避免。
               现在按实际通道（`_via`，见 [CloudRoute.command]）判：
                 · account（真下电）：只认 engine_on。engine_on 缺失时空调关**不能**证明
                   发动机停了（无法区分「本来就关」和「随下电关的」）→ 没判据，保留原结论。
                 · watch（CLOSEAIR 只关空调）：只认 air_on——这条线的能力边界就是关空调，
                   发动机开是预期行为，文案如实注明。
               ★★★ 3.26.188：账户域 off **一律只发 CLOSEAIR**（车端自动下电，不发下电指令）
               → 判据同 watch：只认 air_on。下电有几十秒延迟，
               拿 engine_on 判必然误报「熄火未生效」骗用户重发。 */
            "off" -> if (via == "watch" || offMode == "closeair") {
                when {
                    airOn == false -> true
                    airOn == true -> false
                    else -> null
                }
            } else {
                when {
                    engineOn == false -> true
                    engineOn == true -> false
                    else -> null
                }
            }
            "windows", "air_vent" -> {
                // ★ 必须"车机真上报过至少一扇窗"才算有判据（同 BydLocal.stateReached 的口径）：
                //   窗口编码 1=关 / -1=关 / 2=开 / 0=未上报。
                val known = (b["windows_known"] as? Number)?.toInt() ?: 0
                val opened = (b["windows_open_n"] as? Number)?.toInt() ?: 0
                if (known <= 0) null
                else if (action == "windows") opened == 0
                else opened > 0
            }
            else -> null
        }
    }

    /** 把车况里跟本次动作有关的实测值摘出来，写进 detail 让用户看得见依据。 */
    private fun actualText(b: Map<String, Any?>): String {
        val sb = StringBuilder()
        (b["locked"] as? Boolean)?.let { sb.append(if (it) "已锁" else "未锁") }
        (b["air_on"] as? Boolean)?.let {
            if (sb.isNotEmpty()) sb.append("、")
            sb.append(if (it) "空调开" else "空调关")
        }
        (b["engine_on"] as? Boolean)?.let {
            if (sb.isNotEmpty()) sb.append("、")
            sb.append(if (it) "发动机开" else "已熄火")
        }
        val known = (b["windows_known"] as? Number)?.toInt() ?: 0
        if (known > 0) {
            val opened = (b["windows_open_n"] as? Number)?.toInt() ?: 0
            if (sb.isNotEmpty()) sb.append("、")
            sb.append(if (opened == 0) "窗已关" else "窗开${opened}扇")
        }
        return sb.toString()
    }

    // ───────────────────────── 主流程 ─────────────────────────

    /**
     * 调度一次「结果确认」（非阻塞，立刻返回）。
     *
     * @param action  动作名（与 [CloudCmdQueue.submit] 一致）
     * @param fromTs  台账记录的时间戳下限 —— 传 CloudCmdQueue 里 **onDone 回调之前**那一瞬的
     *                `System.currentTimeMillis()`；台账是调用方在 onDone 里紧接着写的，
     *                所以 `[fromTs-50, fromTs+3000]` 一定罩得住那一条。
     * @param offMode ★★★ 3.26.181：off 在账户域内部的实际指令型（"closeair"=只发了关空调 /
     *                "poweroff"=发了 REMOTEPOWER 真下电，见 BydLocal.command 的 `_off_mode`）。
     *                判据跟实际指令走：closeair 只认空调关（车端自动下电有延迟，拿发动机
     *                判会误报未熄火）；poweroff 只认发动机。
     */
    fun schedule(action: String, fromTs: Long, via: String = "", offMode: String = "") {
        val what = wanted(action) ?: return
        val ctx = appCtx ?: return
        scope.launch {
            delay(FIRST_DELAY_MS)
            gate.withLock {
                try {
                    confirm(action, what, ctx, fromTs, via, offMode)
                } catch (t: Throwable) {
                    AppLog.add("[$TAG] $action 确认异常：" + (t.message ?: t.javaClass.simpleName))
                }
            }
        }
    }

    private suspend fun confirm(action: String, what: String, ctx: Context, fromTs: Long, via: String, offMode: String) {
        val b = briefReusing(fromTs)
        if (b == null || b.isEmpty()) {
            AppLog.add("[$TAG] $action → 拉不到车况，台账保留原结论（不猜）")
            return
        }
        // ★★★ 3.20.12（用户：「既然都拉车况了，把主界面一起更新了呗」）：
        //   既然为了确认已经把车况拉上来了，就**顺手把界面/门控/锁屏卡一起刷掉** ——
        //   否则同一次操作里，台账说"已确认"，主界面上那颗按钮还停在旧状态。
        applyBriefEverywhere(b)
        val ok = reached(what, b, via, offMode)
        if (ok == null) {
            AppLog.add("[$TAG] $action → 车况没带判定字段（$what/$via），保留原结论：" + actualText(b))
            return
        }
        val act = actualText(b)
        val hit = if (ok) {
            CmdLogStore.reviseRecent(
                ctx, action, fromTs - 50, fromTs + 3_000,
                true, viaConfirmed(action, via, offMode),
                "已确认：${wantText(action, via, offMode)}（车况核实：$act）",
                uncertain = false,
            )
        } else {
            // ★ 有判据但没达成：如实记「未确认」（黄色），**不写失败** ——
            //   云端确实受理了，只是车况还没变（可能车端延迟 / 指令被车机拒了）。
            //   ★★★ 3.26.175：账户域熄火复核到「发动机开」必须一句话说破——
            //     这是用户实测踩过的谎报现场（车况「发动机开」却标成功），
            //     不能套泛泛的「车况未见变化」让用户自己对照括号里的字。
            //   ★ 3.26.181：closeair 型不发下电指令（等车端自动熄），发动机开是预期，
            //     不套「熄火未生效」的话术，只报空调没关。
            val unmetText = if (action == "off" && via != "watch" && offMode != "closeair" && b["engine_on"] == true) {
                "发动机仍在运行（实测：$act）—— 熄火未生效，可重发熄火，或到车边用蓝牙/钥匙关"
            } else {
                "车况未见变化（实测：$act）—— 指令已下发，可稍后看车辆状态再决定是否重发"
            }
            CmdLogStore.reviseRecent(
                ctx, action, fromTs - 50, fromTs + 3_000,
                false, viaUnmet(action, via, offMode),
                unmetText,
                uncertain = true,
            )
        }
        val tail = if (hit) "" else "；台账窗口内没找到记录，只在日志里留结论"
        AppLog.add(
            "[$TAG] $action → " + (if (ok) "✓ 车况确认达成" else "✗ 车况未见变化") +
                "（$act）" + tail
        )
    }

    private fun viaConfirmed(action: String, via: String, offMode: String = ""): String = when (action) {
        "lock" -> "云端·已确认锁车"
        "unlock" -> "云端·已确认解锁"
        "windows" -> "云端·已确认关窗"
        "air_vent" -> "云端·已确认开窗"
        // ★ 3.26.175：off 按通道拆名——「熄火」和「关空调」是两件事，不许再共用一个标签
        // ★ 3.26.181：账户域 closeair 型同拆（实际只发了关空调）
        "off" -> if (via == "watch" || offMode == "closeair") "云端·已确认关空调" else "云端·已确认熄火"
        "ac_on", "ac_off" -> "云端·已确认空调"
        else -> "云端·已确认"
    }

    private fun viaUnmet(action: String, via: String, offMode: String = ""): String =
        viaConfirmed(action, via, offMode).replace("已确认", "未达成")

    /**
     * ★★★ 3.20.12：把这份车况**用到所有会显示它的地方**。
     *
     * 三个落点，缺一个就会出现"台账说已确认、界面还是旧的"这种自相矛盾：
     *   ① **主界面**（WebView）：推 `onStatus`，按钮/状态栏当场变 —— 主界面不在就跳过；
     *   ② **门控缓存**（[CarStateGate]）：主界面不在（锁屏卡 / 通知栏 / 后台）时也得写，
     *      否则下一次控车前的门控还在拿几分钟前的旧状态判"要不要发"；
     *   ③ **锁屏卡 / 通知栏**：`requestNotifyRefresh()` 幂等，界面在不在都刷一次。
     *
     * 同一份读数只推一次（多指令连发时 [briefReusing] 会复用同一份）。
     */
    private fun applyBriefEverywhere(b: Map<String, Any?>) {
        val stamp = lastBriefAt
        if (stamp > 0L && stamp == lastAppliedBriefAt) {
            AppLog.add("[$TAG] 这份车况刚推过界面，不重复推")
            return
        }
        lastAppliedBriefAt = stamp
        /* ★★★ 3.23.8（用户 2026-11-13「多种渠道获取到的车况信息没有及时反馈到桌面卡片」）：
           这里原来**只**推主界面 + 写门控缓存 + 刷通知 —— **桌面卡片一个字都没动**。
           而这条链恰恰是「点了锁屏卡/通知栏按钮 → 云端复核拿到真车况」的主路径，
           也就是最需要桌面卡片跟着变的那一刻：人不在 App 里，卡片停在旧状态。
           ⇒ 先走 [BleBriefSink.publishCloud]（落盘 + 桌面卡片 + 通知一次做完），
             再推主界面。主界面在时 `applyBriefFromConfirm` 会再落一次盘，幂等。 */
        var published = false
        if (b["stale"] != true) {
            try {
                // ★ 3.24.64：mapToJson 保数组类型（见 BleBriefSink 注释）
                val jo = BleBriefSink.mapToJson(b)
                published = com.qinl.car.pub.BleBriefSink.publishCloud(
                    com.qinl.car.pub.QinlApp.appContext, jo)
            } catch (swE: Throwable) { AppLog.swallow("cloud.ack:289", swE) }
        }
        // ① 主界面（活着才推；内部会落盘 + 登记门控 + 写占用缓存）
        val uiOk = try {
            com.qinl.car.pub.wui.WebBridge.pushBriefFromConfirm(b)
        } catch (t: Throwable) {
            AppLog.add("[$TAG] 推主界面失败：" + (t.message ?: t.javaClass.simpleName))
            false
        }
        // ② 主界面不在 → 自己登记门控（否则下次控车前的门控拿的是旧状态）
        if (!uiOk && b["stale"] != true) {
            try {
                // ★ 3.24.64：mapToJson 保数组类型（见 BleBriefSink 注释）
                val jo = BleBriefSink.mapToJson(b)
                CarStateGate.record(jo.toString(), System.currentTimeMillis())
            } catch (swE: Throwable) { AppLog.swallow("cloud.ack:304", swE) }
        }
        // ③ 锁屏卡 / 通知栏（publishCloud 已刷过就不重复；stale 时它不推，这里兜住）
        if (!published) {
            try { BleScanService.requestNotifyRefresh() } catch (swE: Throwable) { AppLog.swallow("cloud.ack:308", swE) }
        }
    }

    /**
     * 拿一份车况：能复用就复用，不能就现拉。
     *
     * ★ 3.26.208（审查 13-4）：复用条件改为「**车机快照时刻**晚于本次指令」（`snapMsOf > fromTs`）。
     *   原来只看拉取时刻 `lastBriefAt > fromTs` —— 拉取晚于指令 ≠ 读数晚于指令：
     *   车把数据推上云要 3~6 秒，快照里的状态可能仍是**动作前**的。
     *   现场：连发两条指令，第二条的确认会复用第一条拉的那份动作前快照，
     *   把「已达成」判成「未达成」（或反向误判）。
     *   没带 ts/time 的老线路拿不到快照时刻，退回拉取时刻弱复用（口径同旧版，不比旧版更严）。
     */
    private suspend fun briefReusing(fromTs: Long): Map<String, Any?>? {
        val cached = lastBrief
        if (cached != null) {
            val snapMs = snapMsOf(cached)
            val reusable = if (snapMs > 0L) snapMs > fromTs else lastBriefAt > fromTs
            if (reusable) {
                AppLog.add("[$TAG] 复用 ${(System.currentTimeMillis() - lastBriefAt) / 1000}s 前的车况（快照时刻晚于本次指令）")
                return cached
            }
            AppLog.add("[$TAG] 缓存车况快照早于本次指令（快照 ${
                if (snapMs > 0L) "${(System.currentTimeMillis() - snapMs) / 1000}s 前" else "无时刻·拉取偏旧"
            }）→ 现拉新读数")
        }
        val fresh = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            try {
                // ★ 3.22.21：统一走 CloudRoute（账号 或 扫码，内部自选）
                com.qinl.car.pub.cloud.CloudRoute.brief(force = true)
            } catch (t: Throwable) {
                AppLog.add("[$TAG] 拉车况失败：" + (t.message ?: t.javaClass.simpleName))
                null
            }
        }
        if (fresh != null && fresh.isNotEmpty()) {
            /* ★★★ 3.21.95（用户 2026-11-10 诊断包：备车 10:24:43 受理、车 10:24:48 已上电，
               却在 10:24:50 被判「车况未见变化（空调关）」）：
               拿到的这份车况**是车机 24 分钟前推上云的缓存**（同一次日志里
               「✗ 丢弃缓存快照：车机上报时间比本次刷新早 1460s」）。
               拿它判「没执行」就是拿历史当现在 —— 而这正是上一波误报失败的真因。
               口径与 [CarStateGate.record] 的闸门**完全一致**（同一个配置项 carstate.cloudStaleMs）：
               超时就标 stale=true → reached() 返回 null → 保留原结论（“已下发”），不再误报“未达成”。 */
            val marked = staleIfLagging(fresh)
            lastBrief = marked
            lastBriefAt = System.currentTimeMillis()
            return marked
        }
        return fresh
    }

    /**
     * 车况快照里的**车机上报时刻**（毫秒）。没带 ts/time 的老线路返回 0。
     * ★ 3.26.208（审查 13-4）：从 [staleIfLagging] 提出来共用 —— 复用闸也要看它，
     *   单位自动识别秒/毫秒，口径与 [com.qinl.car.pub.CarStateGate.record] 一致。
     */
    private fun snapMsOf(b: Map<String, Any?>): Long {
        val raw = when {
            b["ts"] is Number -> (b["ts"] as Number).toLong()
            b["time"] is Number -> (b["time"] as Number).toLong()
            else -> 0L
        }
        if (raw <= 0L) return 0L
        return if (raw < 100_000_000_000L) raw * 1000L else raw
    }

    /**
     * 车况快照里的车机时间比现在早太多 ⇒ 这是缓存，不能做判据。
     * 条件与 [com.qinl.car.pub.CarStateGate.record] 一致：读 `ts` / `time`，单位自动识别秒/毫秒。
     * 没带时间戳的老线路保持原样（不标）。
     */
    private fun staleIfLagging(b: Map<String, Any?>): Map<String, Any?> {
        if (b["stale"] == true) return b
        val snapMs = snapMsOf(b)
        if (snapMs <= 0L) return b
        val lag = System.currentTimeMillis() - snapMs
        val maxLag = try {
            AdvancedConfig.long("carstate.cloudStaleMs")
        } catch (_: Throwable) { 5000L }
        if (maxLag <= 0L || lag <= maxLag) return b
        AppLog.add("[$TAG] 车况滞后 ${lag / 1000}s（闸门 ${maxLag / 1000}s）→ 不作为确认判据")
        val copy = LinkedHashMap<String, Any?>(b)
        copy["stale"] = true
        copy["stale_lag_ms"] = lag
        return copy
    }
}

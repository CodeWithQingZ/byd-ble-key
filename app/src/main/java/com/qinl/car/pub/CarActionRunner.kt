package com.qinl.car.pub

import android.content.Context
import com.qinl.car.pub.bluetooth.BleDirectSession
import com.qinl.car.pub.bluetooth.BydBleKeyManager
import com.qinl.car.pub.bluetooth.BydBleSignClient
import com.qinl.car.pub.bluetooth.BydNativeBtBridge
import com.qinl.car.pub.bluetooth.LegacyBleFrames
import com.qinl.car.pub.wui.BleRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ★★★ 3.15.86（用户 2026-10-12）：「锁屏控车卡片」的执行器。
 *
 * ## 它解决什么
 * 锁屏/通知栏按钮**没有 Activity** —— 主界面那套 `WebBridge`（构造需要 Activity + WebView）
 * 在这里用不了。所以把「手动执行一个控车动作」这件事抽成本 object：只依赖 ApplicationContext。
 *
 * ## 执行顺序（与手动路径同源，不另起一套判据）
 *   1. **车况门控** [CarStateGate] —— 车辆运行中一律不执行；目标状态已达成则跳过。
 *   2. **蓝牙直控优先（带物理连接门控）** —— 有车钥匙（新/老）、已知 MAC、**且 GATT 链路
 *      真的活着**（与主界面 bleLive 同源）才发蓝牙帧；人不在车边直接走云端，不白等 15s。
 *   3. **云端兜底** —— 蓝牙不可用 / 失败 → [CloudCmdQueue]。
 *
 * 台账 [CmdLogStore] / 通知+音效 [ActionFeedback] 与主界面手动控车完全相同。
 */
object CarActionRunner {

    const val ACTION_UNLOCK = "unlock"
    const val ACTION_LOCK = "lock"
    const val ACTION_TRUNK = "trunk_open"

    /** 卡片第四格：自动化总开关（走近解锁 + 离开锁车），不是控车指令。 */
    const val ACTION_AUTO = "auto_toggle"

    /** ★ 3.16：媒体卡「下一曲」键改成「临时下车」开关（暂停走近解锁/离开锁车），不是控车指令。 */
    const val ACTION_TEMP_PARK = "temp_park_toggle"

    /** ★ 3.16.90 二修（用户「包括…靠近解锁是否生效的选项」）：走近解锁 / 离开锁车单独开关 */
    const val ACTION_NEAR = "near_unlock_toggle"
    const val ACTION_FAR = "far_lock_toggle"

    /** 卡片四个格子，顺序固定：解锁 / 锁车 / 开后备箱 / 自动化。 */
    val SLOTS = listOf(ACTION_UNLOCK, ACTION_LOCK, ACTION_TRUNK, ACTION_AUTO)

    // 车控码回落值（硬编码标定表；★ 3.16.74 起改为「官方 so 优先、取不到才用它」）
    private const val BLE_UNLOCK = 0x05
    private const val BLE_LOCK = 0x07
    private const val BLE_TRUNK = 0x1a
    private const val BLE_TRUNK_CLOSE = 0x18   // 已真机标定
    private const val BLE_LOCATE = 0x0a        // 闪灯鸣笛 = 寻车

    /**
     * ★★★ 3.20.3（用户 2026-10-24：「主页上 8 个按钮，都有蓝牙和云端指令，不可能没有，这个是测试过的」）：
     *   **不是协议不行，是这个执行器漏了 8 个动作的码。**
     *
     *   主界面 `WebBridge.cmd()` 一直对**全部**动作走蓝牙 —— 码来自官方 so
     *   （`BydNativeBtBridge.getCommandCodes()` 的 11 个键：空调开/关、锁车、解锁、
     *   尾箱开/关、升窗、闪灯、寻车、启动、熄火）。
     *   而这里原来只放行「解锁 / 锁车 / 开后备箱」三码（见下方旧注释），其余 8 个
     *   被判成「蓝牙无此指令码」强制走云端 ⇒ 锁屏卡片点开空调 / 关窗 / 闪灯
     *   要白等云端 2~3 秒。
     *
     *   ⇒ 判定口径改成与主界面**逐条一致**：能取到码就走蓝牙，取不到（so 未加载
     *     或返回 ≤0）才回落云端。
     *   ⚠ 参数限制不变：蓝牙控制帧 DATA 只有一个指令字节，放不下 temp / min / wind
     *     ⇒ 蓝牙开空调按车机上次设定开；精切温度 / 时长仍走云端（失败自动回落）。
     *   ⚠ 尾箱开 / 寻车 沿用真机标定值（so 里没有对得上的导出，不动）。
     */
    private fun bleCodeOf(action: String): Int? = try {
        val m = BydNativeBtBridge.getCommandCodes()
        fun so(k: String): Int? = m[k]?.takeIf { it in 1..0xFF }
        when (action) {
            ACTION_UNLOCK -> so("UNLOCK_FOUR_DOORS") ?: BLE_UNLOCK
            ACTION_LOCK -> so("LOCK") ?: BLE_LOCK
            ACTION_TRUNK -> BLE_TRUNK                        // 0x1a 已真机标定
            "trunk_close" -> BLE_TRUNK_CLOSE                 // 0x18 已真机标定
            "find" -> BLE_LOCATE                             // 0x0a 闪灯鸣笛
            "flash" -> so("FLASH_LIGHT")                     // 实测 0x16
            "windows" -> so("RISE_AUTO_WINDOW")              // 关车窗
            "start" -> so("START_ENGINE")                    // 远程启动
            "off" -> so("STALL_VEHICLE")                     // 熄火
            "ac_on" -> so("TURN_ON_AC")                      // 开空调
            "ac_off" -> so("TURN_OFF_AC")                    // 关空调
            else -> null
        }
    } catch (_: Throwable) {
        // so 未加载 / JNI 异常：仍保底那三个已真机标定过的码
        when (action) {
            ACTION_UNLOCK -> BLE_UNLOCK
            ACTION_LOCK -> BLE_LOCK
            ACTION_TRUNK -> BLE_TRUNK
            else -> null
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun cn(action: String): String = when (action) {
        ACTION_UNLOCK -> "解锁"
        ACTION_LOCK -> "锁车"
        ACTION_TRUNK -> "开后备箱"
        ACTION_AUTO -> "自动化"
        ACTION_TEMP_PARK -> "临时下车"
        ACTION_NEAR -> "走近解锁"
        ACTION_FAR -> "离开锁车"
        else -> ActionFeedback.cn(action)
    }

    /** 锁屏/通知卡片按钮点击的入口。非阻塞，执行结果走台账 + 通知。 */
    fun run(ctx: Context, action: String, trigger: String = "锁屏卡") {
        val app = ctx.applicationContext
        if (action == ACTION_AUTO) {
            val on = BleRuntime.setAutoAll(app, !BleRuntime.autoAll(app))
            AppLog.add("$trigger：自动化 → ${if (on) "开" else "关"}（走近解锁 + 离开锁车）")
            CmdLogStore.add(app, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = ACTION_AUTO, cn = "自动化",
                via = "开关", ok = true, detail = if (on) "已开启（走近解锁 + 离开锁车）" else "已关闭",
                costMs = 0L, trigger = trigger, rssi = 0,
                phone = CmdLogStore.phoneState(app)))
            ActionFeedback.report(app, ACTION_UNLOCK, true, "自动化",
                if (on) "走近解锁 / 离开锁车 已开启" else "走近解锁 / 离开锁车 已关闭")
            return
        }
        if (action == ACTION_TEMP_PARK) {
            val on = !BleRuntime.tempPark(app)
            BleRuntime.setTempPark(app, on)
            AppLog.add("$trigger：临时下车 → ${if (on) "开" else "关"}（暂停走近解锁 + 离开锁车）")
            CmdLogStore.add(app, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = ACTION_TEMP_PARK, cn = "临时下车",
                via = "开关", ok = true,
                detail = if (on) "已开启（暂停走近解锁 / 离开锁车）" else "已关闭（恢复自动控制）",
                costMs = 0L, trigger = trigger, rssi = 0,
                phone = CmdLogStore.phoneState(app)))
            ActionFeedback.report(app, ACTION_TEMP_PARK, true, "开关",
                if (on) "临时下车已开启（暂停走近解锁 / 离开锁车）" else "临时下车已关闭（恢复自动控制）")
            return
        }
        if (action == ACTION_NEAR) {
            val on = !BleRuntime.autoNear(app)
            BleRuntime.setAutoNear(app, on)
            AppLog.add("$trigger：走近解锁 → ${if (on) "开" else "关"}")
            CmdLogStore.add(app, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = ACTION_NEAR, cn = "走近解锁",
                via = "开关", ok = true,
                detail = if (on) "走近解锁已开启" else "走近解锁已关闭（离开锁车不受影响）",
                costMs = 0L, trigger = trigger, rssi = 0,
                phone = CmdLogStore.phoneState(app)))
            ActionFeedback.report(app, ACTION_NEAR, true, "开关",
                if (on) "走近解锁已开启" else "走近解锁已关闭（离开锁车不受影响）")
            return
        }
        if (action == ACTION_FAR) {
            val on = !BleRuntime.autoFar(app)
            BleRuntime.setAutoFar(app, on)
            AppLog.add("$trigger：离开锁车 → ${if (on) "开" else "关"}")
            CmdLogStore.add(app, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = ACTION_FAR, cn = "离开锁车",
                via = "开关", ok = true,
                detail = if (on) "离开锁车已开启" else "离开锁车已关闭（走近解锁不受影响）",
                costMs = 0L, trigger = trigger, rssi = 0,
                phone = CmdLogStore.phoneState(app)))
            ActionFeedback.report(app, ACTION_FAR, true, "开关",
                if (on) "离开锁车已开启" else "离开锁车已关闭（走近解锁不受影响）")
            return
        }
        scope.launch { execute(app, action, trigger) }
    }

    private suspend fun execute(app: Context, action: String, trigger: String) {
        val t0 = System.currentTimeMillis()
        // ★ 3.16.39：本路径（锁屏卡 / 通知动作）不一定启动过主界面 ⇒ 云端通道的 ctx 得就地补上，
        //   否则 WatchCloud 会抛「App 上下文未就绪」。
        try { com.qinl.car.pub.cloud.WatchCloud.attach(app) } catch (_: Throwable) {}
        val phoneSt = try { CmdLogStore.phoneState(app) } catch (_: Throwable) { "" }
        val name = cn(action)

        // ── 1) 车况门控（与手动 / 自动路径同源） ──
        when (val g = try { CarStateGate.gate(action) } catch (_: Throwable) { null }) {
            is CarStateGate.Decision.Block -> {
                // ★★★ 3.16.82（用户 2026-10-22「B」）：后备箱被拦时现拉一次车况 ——
                //   记忆窗里那个「开」可能是旧的，刚关好箱就该立刻能锁。逻辑与 WebBridge 同口径。
                if (action == "lock" && g.why.contains("后备箱")) {
                    AppLog.add("$trigger$name → 门控说后备箱开着 → 现拉一次车况确认…")
                    val fresh = try {
                        withTimeoutOrNull(8_000L) { com.qinl.car.pub.cloud.WatchCloud.brief() }
                    } catch (_: Throwable) { null }
                    if (fresh != null && fresh.isNotEmpty() && fresh["stale"] != true) {
                        val at = System.currentTimeMillis()
                        try {
                            val jo = org.json.JSONObject()
                            for ((k, v) in fresh) runCatching { jo.put(k, v) }
                            CarStateGate.record(jo.toString(), at)
                        } catch (_: Throwable) {}
                        val stillOpen = when {
                            fresh["trunk_open"] != null -> fresh["trunk_open"] == true
                            else -> try { CarStateGate.trunkOpenKnown() } catch (_: Throwable) { null } == true
                        }
                        if (!stillOpen) {
                            AppLog.add("$trigger$name → 现拉车况显示后备箱**已关** → 解除拦截，继续控车")
                        } else {
                            val why = "后备箱开启中 → 不执行锁车（刚现拉车况确认仍开着，请先关好后备箱）"
                            AppLog.add("$trigger$name → 已阻止：$why")
                            CmdLogStore.add(app, CmdLogStore.Item(
                                ts = System.currentTimeMillis(), action = action, cn = name,
                                via = "已阻止·车况门控", ok = false, detail = why,
                                costMs = 0L, trigger = trigger, rssi = 0, phone = phoneSt))
                            ActionFeedback.report(app, action, false, "车况门控", why)
                            return
                        }
                    } else {
                        AppLog.add("$trigger$name → 已阻止：${g.why}（现拉车况失败，维持拦截）")
                        CmdLogStore.add(app, CmdLogStore.Item(
                            ts = System.currentTimeMillis(), action = action, cn = name,
                            via = "已阻止·车况门控", ok = false, detail = g.why,
                            costMs = 0L, trigger = trigger, rssi = 0, phone = phoneSt))
                        ActionFeedback.report(app, action, false, "车况门控", g.why)
                        return
                    }
                } else {
                    AppLog.add("$trigger$name → 已阻止：${g.why}")
                    CmdLogStore.add(app, CmdLogStore.Item(
                        ts = System.currentTimeMillis(), action = action, cn = name,
                        via = "已阻止·车况门控", ok = false, detail = g.why,
                        costMs = 0L, trigger = trigger, rssi = 0, phone = phoneSt))
                    ActionFeedback.report(app, action, false, "车况门控", g.why)
                    return
                }
            }
            is CarStateGate.Decision.Done -> {
                AppLog.add("$trigger$name → 跳过：${g.why}")
                return
            }
            else -> {}
        }

        // ── 2) 蓝牙直控优先（带物理连接门控） ──
        val mac = try { CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim() }
        catch (_: Throwable) { "" }
        val keyOk = try {
            BydBleKeyManager.getInstance(app).isKeyReady || LegacyBleFrames.isLegacyReady()
        } catch (_: Throwable) { false }

        // ★★★ 3.15.89（用户 2026-10-13 锁屏日志实证：「用户都不在车旁边哪来的蓝牙」）：
        //   3.15.86 这里只判「有 MAC + 钥匙就绪」就发蓝牙帧 —— 车不在蓝牙范围时
        //   链路超时白等 15s 才转云端（实测车：锁屏解锁 15s 超时 + 2.3s 云端）。
        //   主界面手动路径早有同款门控（WebBridge bleLive，3.14.66 用户就提过），
        //   锁屏执行器漏了。判据与主界面同源：GATT 连接活着 + RSSI 有效（bleValid）。
        //   不满足 ⇒ 跳过蓝牙直接云端（云端 2~3s），锁屏场景一次就成。
        // ★★★ 3.16.69（用户 2026-10-21「纯直连 + 蓝牙验证」）：
        //   第一优先是**直连常连会话**（BleDirectSession）—— 已认证的活连接，直接写帧，
        //   不用建连、不用重跑认证、不等云端确认。控车结果只看蓝牙回执（parseCtrlCmdResult==1）。
        //   直连没就绪才回落到「一次性会话」老路径（BydBleSignClient，每次建连+认证+800ms 后断）。
        val directLive = try { BleDirectSession.isLive() } catch (_: Throwable) { false }

        val bleLive = directLive || (
            BleScanService.isRunning &&
                (BleScanService.lastFound || BleScanService.handshakeVerified)
            )

        var bleWhy = ""
        /* ★ 3.20.3：判定口径与主界面 `WebBridge.cmd()` 完全一致 —— 取得到蓝牙码就走蓝牙。
           原来这里写死「只认解锁/锁车/开后备箱三码」，把空调/关窗/闪灯/寻车/启动/熄火/
           关尾箱 8 个明明有码的动作全赶去云端（用户 2026-10-24 实测纠正）。 */
        val bleCode = bleCodeOf(action)
        if (bleCode == null) {
            AppLog.add("$trigger$name → 无蓝牙指令码（so 未就绪）→ 直接走云端")
        } else if (mac.isNotEmpty() && keyOk && bleLive) {
            val code = bleCode
            BydNativeBtBridge.dumpCodesOnce("卡片控车 action=$action")
            AppLog.add("$trigger$name → 蓝牙码 0x%02x".format(code))
            val r = try {
                // ★ 3.16.77：复用长连接失败 ⇒ 立刻改用「新建连接 + 认证」重发一次
                //   （长连接可能已被车机回收，见 BleLinkage 同款说明）
                if (directLive) {
                    val first = BleDirectSession.sendCommand(code)
                    if (first.isFailure) {
                        AppLog.add("$trigger$name → 复用长连接失败（${first.exceptionOrNull()?.message ?: "未知"}）→ 改新建连接重发")
                        BydBleSignClient.getInstance(app).executeSignedCommand(mac, code)
                    } else first
                } else BydBleSignClient.getInstance(app).executeSignedCommand(mac, code)
            } catch (t: Throwable) {
                Result.failure(t)
            }
            val via = if (directLive) "蓝牙直连" else "蓝牙直控"
            val ok = r.isSuccess && r.getOrNull()?.isNotBlank() == true
            val d = r.getOrNull() ?: FriendlyError.fromException(r.exceptionOrNull())
            if (ok) {
                AppLog.add("$trigger$name → $via 成功")
                CmdLogStore.add(app, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = action, cn = name,
                    via = via, ok = true, detail = d,
                    costMs = System.currentTimeMillis() - t0,
                    trigger = trigger, rssi = 0, phone = phoneSt))
                ActionFeedback.report(app, action, true, via, d)
                refreshStateAfterAction(action)
                return
            }
            bleWhy = d
            AppLog.add("$trigger$name → $via 失败：$d，转云端兜底")
            CmdLogStore.add(app, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = action, cn = name,
                via = "$via·失败", ok = false, detail = d,
                costMs = System.currentTimeMillis() - t0,
                trigger = trigger, rssi = 0, phone = phoneSt))
        } else {
            AppLog.add("$trigger$name → 蓝牙不可用（" +
                (when {
                    mac.isEmpty() -> "未发现车钥匙"
                    !keyOk -> "钥匙未授权"
                    else -> "车机蓝牙链路未连接（人车不在同一范围），跳过蓝牙直走云端"
                }) + "）")
            // ⚠ 跳过蓝牙 ≠ 蓝牙失败：bleWhy 保持空，台账 via 仍显示「云端」，
            //   云端失败文案里也不混入蓝牙原因（蓝牙根本没试，谈不上失败）。
        }

        // ── 3) 云端兜底（配了服务器 ⇒ 由服务器下发） ──
        CloudCmdQueue.submit(action, emptyMap(), object : CloudCmdQueue.Callback {
            override fun onQueued(id: Int, ahead: Int) {
                if (ahead > 0) AppLog.add("$trigger$name 已排队（前面还有 $ahead 条）")
            }

            override fun onRunning(id: Int) {
                AppLog.add("$trigger$name 开始下发")
            }

            override fun onDone(
                id: Int, ok: Boolean, note: String, detail: String,
                cancelled: Boolean, costMs: Long
            ) {
                val cloudD = when {
                    cancelled -> CloudCmdQueue.CANCEL_TEXT
                    detail.isNotBlank() -> detail
                    note.isNotBlank() -> "$note（${costMs}ms）"
                    ok -> "已下发云端（${costMs}ms）"
                    else -> "未执行"
                }
                val d = if (!ok && !cancelled && bleWhy.isNotBlank())
                    "蓝牙：$bleWhy ｜ 云端：$cloudD" else cloudD
                AppLog.add("$trigger$name → ${if (ok && !cancelled) "成功" else "失败"}：$d")
                CmdLogStore.add(app, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = action, cn = name,
                    via = if (bleWhy.isNotBlank()) "蓝牙失败→云端" else "云端",
                    ok = ok && !cancelled, uncertain = false, detail = d,
                    costMs = if (costMs > 0) costMs else System.currentTimeMillis() - t0,
                    trigger = trigger, rssi = 0, phone = phoneSt))
                ActionFeedback.report(app, action, ok && !cancelled, "云端", d)
                if (ok && !cancelled) refreshStateAfterAction(action)
            }
        }, guarded = false)   // 锁屏 = 用户主动点击 ⇒ 不受「靠近自动」那套风控保护
    }

    /**
     * ★★★ 3.20.4（用户 2026-10-25）：「中间的播放和暂停按一次后要**调用云端车况、
     *   ���新按钮状态**，不然会重复操作」。
     *
     * 事故形态：锁屏媒体卡片没有界面，按了解锁/锁车之后卡片上**一个字都不变** ——
     *   用户看不出到底成没成，只能再点一次，于是同一动作发两遍（还可能把刚开的锁又锁上）。
     *
     * 修复分两步，先快后准：
     *   ① **乐观更新**（毫秒级）：[CarStateGate.markLocal] 只改这个动作必然导致的那个键，
     *      立刻刷新通知 ⇒ 媒体卡标题当场从「已锁车」变「未锁车」；
     *   ② **云端真值校正**（2~3 秒）：拉一次 `WatchCloud.brief()`，成功就覆盖写入
     *      [CarStateGate] 再刷一次；拉不到（未登录/网络差）就**保留 ① 的值**，
     *      不清零、不回退 —— 停在旧状态才是用户重复操作的根源。
     */
    private fun refreshStateAfterAction(action: String) {
        // ① 先本地改，让卡片立刻有反馈
        try {
            CarStateGate.markLocal(action)
            BleScanService.requestNotifyRefresh()
        } catch (_: Throwable) {}
        // ② 再拉云端校正
        scope.launch {
            try {
                val fresh = withTimeoutOrNull(8_000L) {
                    com.qinl.car.pub.cloud.WatchCloud.brief()
                } ?: return@launch
                if (fresh.isEmpty() || fresh["stale"] == true) return@launch
                val jo = org.json.JSONObject()
                for ((k, v) in fresh) runCatching { jo.put(k, v) }
                CarStateGate.record(jo.toString(), System.currentTimeMillis())
                AppLog.add("卡片状态已刷新（$action）：锁车=${fresh["locked"]} 尾箱=${fresh["trunk_open"]}")
                BleScanService.requestNotifyRefresh()
            } catch (_: Throwable) {}
        }
    }
}

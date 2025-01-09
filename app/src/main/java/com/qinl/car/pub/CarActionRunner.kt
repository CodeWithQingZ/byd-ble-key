package com.qinl.car.pub

import android.content.Context
import com.qinl.car.pub.bluetooth.BydBleKeyManager
import com.qinl.car.pub.bluetooth.BydBleSignClient
import com.qinl.car.pub.bluetooth.LegacyBleFrames
import com.qinl.car.pub.wui.BleRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * ★★★ 3.15.86（需求方 2026-10-12）：「锁屏控车卡片」的执行器。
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

    /** 卡片四个格子，顺序固定：解锁 / 上锁 / 开后备箱 / 自动化。 */
    val SLOTS = listOf(ACTION_UNLOCK, ACTION_LOCK, ACTION_TRUNK, ACTION_AUTO)

    // 车控码（与 WebBridge 里那套标定值同源：0x05 解锁 / 0x07 上锁 / 0x1a 开尾箱）
    private const val BLE_UNLOCK = 0x05
    private const val BLE_LOCK = 0x07
    private const val BLE_TRUNK = 0x1a

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun cn(action: String): String = when (action) {
        ACTION_UNLOCK -> "解锁"
        ACTION_LOCK -> "上锁"
        ACTION_TRUNK -> "开后备箱"
        ACTION_AUTO -> "自动化"
        ACTION_TEMP_PARK -> "临时下车"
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
                AppLog.add("$trigger$name → 已阻止：${g.why}")
                CmdLogStore.add(app, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = action, cn = name,
                    via = "已阻止·车况门控", ok = false, detail = g.why,
                    costMs = 0L, trigger = trigger, rssi = 0, phone = phoneSt))
                ActionFeedback.report(app, action, false, "车况门控", g.why)
                return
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
        val bleLive = BleScanService.isRunning &&
            (BleScanService.lastFound || BleScanService.handshakeVerified)

        var bleWhy = ""
        if (mac.isNotEmpty() && keyOk && bleLive) {
            val code = when (action) {
                ACTION_UNLOCK -> BLE_UNLOCK
                ACTION_LOCK -> BLE_LOCK
                else -> BLE_TRUNK
            }
            val r = try {
                BydBleSignClient.getInstance(app).executeSignedCommand(mac, code)
            } catch (t: Throwable) {
                Result.failure(t)
            }
            val ok = r.isSuccess && r.getOrNull()?.isNotBlank() == true
            val d = r.getOrNull() ?: FriendlyError.fromException(r.exceptionOrNull())
            if (ok) {
                AppLog.add("$trigger$name → 蓝牙直控成功")
                CmdLogStore.add(app, CmdLogStore.Item(
                    ts = System.currentTimeMillis(), action = action, cn = name,
                    via = "蓝牙直控", ok = true, detail = d,
                    costMs = System.currentTimeMillis() - t0,
                    trigger = trigger, rssi = 0, phone = phoneSt))
                ActionFeedback.report(app, action, true, "蓝牙直控", d)
                return
            }
            bleWhy = d
            AppLog.add("$trigger$name → 蓝牙直控失败：$d，转云端兜底")
            CmdLogStore.add(app, CmdLogStore.Item(
                ts = System.currentTimeMillis(), action = action, cn = name,
                via = "蓝牙直控·失败", ok = false, detail = d,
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
            }
        }, guarded = false)   // 锁屏 = 用户主动点击 ⇒ 不受「靠近自动」那套风控保护
    }
}

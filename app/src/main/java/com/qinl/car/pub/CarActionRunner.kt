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
 * ★★★ 3.15.86（用户 2026-10-12）：「锁屏控车卡片」的执行器。
 *
 * ## 它解决什么
 * 锁屏/通知栏按钮**没有 Activity** —— 主界面那套 `WebBridge`（构造需要 Activity + WebView）
 * 在这里用不了。所以把「手动执行一个控车动作」这件事抽成本 object：只依赖 ApplicationContext。
 *
 * ## 执行顺序（与手动路径同源，不另起一套判据）
 *   1. **车况门控** [CarStateGate] —— 车辆运行中一律不执行；目标状态已达成则跳过。
 *   2. **蓝牙直控优先** —— 有车钥匙（新/老）且已知 MAC 就直接发蓝牙帧，秒级、不走网。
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
        else -> ActionFeedback.cn(action)
    }

    /** 锁屏通知点击的入口。非阻塞，执行结果走台账 + 通知。 */
    fun run(ctx: Context, action: String, trigger: String = "锁屏") {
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
        scope.launch { execute(app, action, trigger) }
    }

    private suspend fun execute(app: Context, action: String, trigger: String) {
        val t0 = System.currentTimeMillis()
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

        // ── 2) 蓝牙直控优先 ──
        val mac = try { CredentialManager.get(CredentialManager.BLE_TARGET_MAC, "").trim() }
        catch (_: Throwable) { "" }
        val keyOk = try {
            BydBleKeyManager.getInstance(app).isKeyReady || LegacyBleFrames.isLegacyReady()
        } catch (_: Throwable) { false }

        var bleWhy = ""
        if (mac.isNotEmpty() && keyOk) {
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
                (if (mac.isEmpty()) "未发现车钥匙" else "钥匙未授权") + "），直接走云端")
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

package com.qinl.car.pub.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils
import com.byd.aeri.projectCore.bluetooth.bean.RandomExchangeCmdResultResp
import com.byd.ble.channel.CarConditionStatus
import com.qinl.car.pub.CredentialManager
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume

/**
 * 原厂数字签名蓝牙通信与验证客户端
 *
 * 握手时序（对齐官方车机协议）：
 *   connectGatt(TRANSPORT_LE) -> discoverServices
 *   -> setCharacteristicNotification(recv) + writeDescriptor(2902 使能 notify)
 *   -> 【必须等 onDescriptorWrite 回调成功后再】 writeCharacteristic(AppRnd)
 *   -> 车机经 notify 回传 VehicleRnd -> createAuthKaFrame(ka,userId,vRnd)
 *   -> 车机经 notify 回 authResult -> createCtrlCmdFrameWithUserInfo 下发控制帧
 *
 * ★ 3.5.3 关键修复：之前在 onServicesDiscovered 里 writeDescriptor 之后立刻 writeCharacteristic(AppRnd)，
 *   没有等 2902 描述符真正写入完成，导致车机回的 VehicleRnd 因 notify 未使能而丢失，握手永远卡在第一步。
 */
class BydBleSignClient private constructor(private val context: Context) {

    // ★ 3.14.12：GATT 会话 WakeLock（90s 自动过期，见 executeSignedCommand）
    private var gattWakeLock: android.os.PowerManager.WakeLock? = null

    companion object {
        private const val TAG = "BydBleSignClient"

        /**
         * ★★★ 3.16.78：新建连接前「等长连接就绪」的上限。
         *   长连接正在握手/认证时不要打断它（认证完直接复用是几十毫秒，重来一遍要 1.5~3s）。
         *   等不到才走新建连接 —— 不设上限会在车机拒凭据时白卡住。
         */
        private const val DIRECT_READY_WAIT_MS = 4_000L

        // ═══════════════════════════════════════════════════════════════════
        // ★ 3.16.x：收帧判定 / 车况复核 / 失败分类 —— 全部交回官方 so，
        //   软件侧不再按字节偏移手写解析（此前手写偏移只对本车型凑巧成立）。
        // ═══════════════════════════════════════════════════════════════════

        /** 响应类型码 0x24（控车指令响应）—— 运行时从官方 so 动态取。 */
        private val CODE_CTRL_CMD: Int by lazy {
            try { BtJniUtils.getBtResponseCodeCtrlCmd().toInt() and 0xFF } catch (_: Throwable) { 0x24 }
        }

        /** 响应类型码 0x3D（车况状态）—— 运行时从官方 so 动态取。 */
        private val CODE_CAR_CONDITION: Int by lazy {
            try { BtJniUtils.getBtResponseCodeCarConditionStatus().toInt() and 0xFF } catch (_: Throwable) { 0x3D }
        }

        /** 让 so 解析下行 payload 的响应类型码（异常时 -1）。 */
        private fun respTypeOf(payload: ByteArray): Int =
            try { BtJniUtils.parseRespTypeCodeResult(payload).toInt() and 0xFF } catch (_: Throwable) { -1 }

        /** 取 so 的 byte 返回值（异常时 -1），避免 JNI 未就绪时崩。 */
        private fun soByte(block: () -> Byte): Int =
            try { block().toInt() and 0xFF } catch (_: Throwable) { -1 }

        /** 控车成功文案（锁车时附「门未关」提示；门位低 6 位 = 左前/右前/左后/右后/后备箱/前盖）。 */
        private fun ctrlOkText(echo: Int, doors: Int): String =
            "车机执行成功（回显=0x%02x 结果=1）".format(echo) +
                if (doors != 0) "；注意：门位=0x%02x（有门未关）".format(doors) else ""

        /** 失败分类（对齐官方 VehicleControlExecutor.tryBleCommand）。 */
        private fun ctrlFailText(result: Int, doors: Int): String {
            val gearCode = soByte { BtJniUtils.getTroubleGearNotOFF() }
            return when {
                gearCode in 0..255 && result == gearCode -> "车机拒绝：挡位未在 P 档"
                result == 0x41 -> "车机拒绝：车端操作失败(0x41)"
                result == 0x42 -> "车机拒绝：多设备蓝牙冲突(0x42)"
                else -> "车机拒绝执行，code=$result" + if (doors != 0) "（门位=0x%02x）".format(doors) else ""
            }
        }

        // ★ 2026-10-09 废弃清理：原「双闪测试」用的 `lastHazFrame` / `lastHazFrameAt`
        //   （3.15.0 临时物，过测即撤）已删除。
        //   ── 结论留档：**双闪状态全链路不可得** —— 云端 hazardLightStatus 实测恒为 0，
        //   蓝牙 3d00 车况帧开双闪前后逐字节相同，公开资料亦无线索。

        // ★ 2026-10-09 废弃清理：原 `LEGACY_INPROC_DIAG` 开关（3.14.151 起恒为 false、
        //   从未执行）与 `LegacyBleDiag` 诊断类已整块删除。
        //   ── 原设计留档：libJniBtLib.so 是进程级全局有状态的黑盒（createKaFrame 覆写
        //   会话 G_dh，setSocG2/checkIkeyValid 改会话态），这些态**跨握手持久** ⇒ 诊断一旦
        //   跑过，后续握手会连环失败（10-04 实测：跑过诊断 134 次挂 130 次，没跑过 34 次过 33 次）。
        //   官方 BydAutoKey 用 `:probe` 独立进程（NativeProbeService）隔离正是这个原因。
        //   完整实现见 本地备份 qinl-car-pub-bak-20261009-174243。

        // ★ 3.8.5：20s → 45s。前置序列本身就是 3 帧×2 遍 = 6 次写，
        //   其中 WakeUp 两遍都不应答、各要等满 3s，最坏 18s；
        //   之后还有 AppRnd(最多两遍) → AuthKa → authResult → 控制帧。
        private const val TIMEOUT_MS = 45000L

        /**
         * ★★★ 3.16.56（2026-10-19 实测根因）：**收到执行回显后保持连接 800ms 再断开。**
         *
         * 现场（PLATE_0010，22:33:49 自动解锁）：
         *   GATT 连接 ✓ → MTU 247 ✓ → DK 认证 ✓ → 控制帧 0x05 发出 ✓
         *   → 车机回 `0x24 回显=0x05 结果=1` ✓（1469ms）
         *   → App 立即 finishOnce + 断开
         *   → **5 秒后实时云端车况 locked 仍为 true，车根本没解锁**，被迫走云端兜底。
         *
         * 判读：`0x24 result=1` 只代表**车机受理了这条指令**，不代表车身控制器已执行。
         *   受理后车机还要把它下发到 BCM/门锁模块，这段通常数百毫秒。
         *   原实现在拿到回显的同一帧里就 disconnect，等于**在执行途中把链路抽掉** ——
         *   车机执行快就成功、执行慢就被打断，表现正是「有时候蓝牙解锁失败」。
         *
         * ⇒ 拿到 result=1 后不再立即收尾：保活 [CTRL_HOLD_MS] 让车机把指令下发完再断开。
         *   · 期间若车机主动断开，视为正常收尾（见 onConnectionStateChange 的 gotConfirm 分支）；
         *   · 期间到达的 0x3d 车况帧照常解析记录，可看到锁位真实变化；
         *   · 800ms 为用户 2026-10-19 指定值。
         */
        private const val CTRL_HOLD_MS = 800L

        /**
         * ★★★ 3.16.68（测试车 现场 2026-10-21 01:32:48）：**MTU 与 discoverServices 必须串行**。
         *
         * 现场（锁车联动 windows → lock，息屏）：
         *   `01:32:42 >> 请求 MTU=247（结果 true）`
         *   `01:32:42 gatt.discoverServices()`          ← 背靠背，没等 MTU 回调
         *   `01:32:48 << MTU 协商结果: 23（status=133）` ← GATT_ERROR
         *   `01:32:48 === 车机 GATT 服务/特征 ===` 后面**一条 SVC 都没列**（服务表空）
         *   → `✗ 未找到任何可用车控服务` → 关车窗失败
         *   → 联动链判链路级失败短路 ⇒ 锁车重试成功，**关车窗永久丢失**（10171ms，`关车窗✗ → 锁车✓`）
         *
         * 根因：Android 的 GATT **同一时刻只允许一个 pending 操作**。requestMtu() 是异步的，
         *   它还没回调就调 discoverServices()，后者被丢弃 / 回到空表，MTU 也跟着 133。
         *   同一份日志 1 秒后的第 2 次连接：MTU 247(status=0) → 服务命中 → 握手通过 ——
         *   差别只是那次时序碰巧错开了。
         *
         * ⇒ 改串行：CONNECTED 时只 requestMtu，**服务发现挪到 onMtuChanged 里**；
         *   MTU 回调不来（部分机型不回调）由 [DISC_TIMEOUT_MS] 兜底强拉。
         *   **不新增任何连接**，只是把原来的并发改成串行。
         */
        private const val DISC_TIMEOUT_MS = 1200L

        /**
         * ★★★ 3.16.68：服务表为空时的**原地重拉**次数（不重连，只再 discoverServices 一次）。
         *   串行化之后若仍拿到空表，说明车机 ATT 表还没编织好，隔 [DISC_RETRY_DELAY_MS]
         *   再拉一次即可 —— 复用同一条 GATT 连接，**不产生新的连接会话、不碰扫描配额**。
         */
        private const val DISC_RETRY_MAX = 2
        private const val DISC_RETRY_DELAY_MS = 350L

        /**
         * ★★★ 3.14.37：GATT 会话 WakeLock 持有时长。
         *   必须 ≥ TIMEOUT_MS(45s) 并留足余量 —— 否则锁过期后 CPU 又睡回去，
         *   恰好把「认证帧已发出、正等车机应答」这段最怕休眠的窗口暴露出来。
         *   90s = 45s × 2；acquire(90_000) 到期自动释放，不会泄漏。
         */
        private const val WAKE_LOCK_MS = 90_000L

        // ★★★ 3.14.125（方案二瘦身）：删除连接态 RSSI 探测常量（PROBE_TIMEOUT_MS / PROBE_SAMPLES /
        //   PROBE_SAMPLE_GAP_MS）—— 随 probeConnectionRssi 一并移除（判定期零连接后无调用者）。

        /**
         * ★★★ 3.14.38：**车控码白名单（动态）**。
         *
         * 原实现写死 `0x05/0x07/0x1a/0x18/0x0a` —— 那 5 个只是当时真机标定过的。
         * 用户要求「**主界面的所有功能优先蓝牙控制**」之后，闪灯 / 关窗 / 启动 / 熄火 / 空调
         * 也都要走蓝牙，而这些码的值只能由**官方 so** 给出：
         * 协议导出文档里 0x03(开空调) / 0x08(熄火) 全是"【推断】未实车验证"，
         * 而 so 是比亚迪自己的实现，返回值就是车端认的码。
         *
         * ⇒ 白名单改为「固定的 5 个标定码 **∪** 官方 so 返回的全部车控码」。
         *
         * ⚠ **fail-safe**：so 未加载、或所有函数都返回 -1 时，集合自动退化成那 5 个标定码；
         *   其余动作在 WebBridge 层就取不到码 → 直接回落云端。**绝不会盲发未知码**
         *   （错码有可能触发完全相反的动作，最坏情况是把车解锁）。
         */
        private val CALIBRATED_CODES = intArrayOf(0x05, 0x07, 0x1a, 0x18, 0x0a)

        @Volatile
        private var nativeCodesCache: IntArray? = null

        private fun nativeCtrlCodes(): IntArray {
            nativeCodesCache?.let { return it }
            val a = try {
                BydNativeBtBridge.getCommandCodes()
                    .values.filter { it in 1..0xFF }.toSet().toIntArray()
            } catch (_: Throwable) {
                IntArray(0)
            }
            nativeCodesCache = a
            Log.i(TAG, "车控码白名单 = 标定5码 + 内置码(" + a.size + " 个)" +
                (if (a.isEmpty()) "" else "：" + a.joinToString(" ") { "0x%02x".format(it) }))
            return a
        }


        private val CLIENT_CONFIG_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /**
         * ★ 比亚迪第三代 BLE 数字钥匙（"BYD BLE3"）车机广播特征（公开实测，非敏感信息）：
         *   - 设备名          : "BYD BLE3"
         *   - 广播 Service UUID: 42594420-4155-544F-E0A9-E50E24DCCA9E
         *                        （前 8 字节 = ASCII "BYD AUTO" 42 59 44 20 41 55 54 4F）
         *   - 厂商数据 ID     : 0x3494（比亚迪私有 Company ID）
         *
         * ★ 这就是"官方手表 App 扫描为什么合理"的核心：它按此**精确过滤**发现车机，
         *   而不是 startScan(null) 扫全部设备再逐个 connectGatt 试握手。
         */
        val BYD_CAR_SERVICE_UUID: UUID = UUID.fromString("42594420-4155-544F-E0A9-E50E24DCCA9E")
        /**
         * ★ 3.6.1：写/通知特征 UUID —— 由 3.6.0 真机自检实测得到（native 返回的正是这组值），
         * 这里固化为**兜底常量**：万一某次 native 调用返回空，通道匹配还能靠它命中。
         */
        val BYD_SEND_CHAR_UUID: UUID = UUID.fromString("42590002-4155-544F-E0A9-E50E24DCCA9E")
        val BYD_RECV_CHAR_UUID: UUID = UUID.fromString("42590003-4155-544F-E0A9-E50E24DCCA9E")
        const val BYD_MANUFACTURER_ID = 0x3494

        /**
         * ★★★ 3.15.67（2026-10-11，仰望 U8「扫不到车」）：
         *   **新车机（U8 等）的第二套服务 UUID** —— 官方 autokey `BydBle` 里写死：
         *     `SERVICE_UUID    = "00003008-427D-EE7D-6974-7DC1FA381C07"`
         *     `SERVICE_UUID_16 = "00003008-0000-1000-8000-00805F9B34FB"`
         *   而它的广播/老协议 UUID（`ADV_SERVICE_UUID`）才是我们原先唯一认识的 `42594420-…`。
         *
         *   ⇒ U8 这类车若广播的是 `00003008` 系，**官方认得（classify 命中 "uuid128"/"uuid16"）、我们不认**
         *     → 进不了「扫描附近车机」列表、也匹配不到 GATT 服务 → 表现就是「蓝牙钥匙有、但找不到车」。
         *   本版补齐：扫描识别 + 服务通道匹配都认这两套。
         */
        val BYD_SERVICE_UUID_NEW: UUID = UUID.fromString("00003008-427D-EE7D-6974-7DC1FA381C07")
        val BYD_SERVICE_UUID_NEW16: UUID = UUID.fromString("00003008-0000-1000-8000-00805F9B34FB")

        // ═══════════════════════════════════════════════════════════════
        // ★★★ 3.9.17 方向纠正 ★★★
        //   3.9.0 写的"上行 a5 5a / 下行 5a a5"是**完全反的**，这是几十版全部失败的根因。
        //   由 btsnoop 的 ATT opcode 方向标志实证（btsnoop_hci_260918_213812 /
        //   btsnoop_hci_260919_131348，零反例）：
        //     手机→车机 (ATT Write,  handle 0x000d)：帧头 5a a5 或 5b b5
        //     车机→手机 (ATT Notify, handle 0x000f)：帧头 a5 5a
        //   so 各 createXxxFrame 的返回值就是「要整帧写出去的帧」，不需要任何重拼：
        //     createWakeUpFrame()             -> 5aa5d50000f5fa  (7B)
        //     createAppRndFrame()             -> 5aa5d6xx…       (20B)
        //     createCtrlCmdFrameWithUserInfo() -> 5bb5xx…        (20B)
        //   车机收到后回 a5 5a 帧：2201 身份 / 2ad6 挑战 / 2bd8 状态 / 24e5 认证 / 3d00 执行确认。
        //   （历史：曾有私有 buildUpFrame() 拼 a5 5a 车机格式，已删除，禁止再发此类帧。）
        // ═══════════════════════════════════════════════════════════════

        /** CRC-8，poly=0x07 init=0x00，对 frame[0:17] 计算 */
        private fun crc8(d: ByteArray, end: Int): Int {
            var c = 0
            for (i in 0 until end) {
                c = c xor (d[i].toInt() and 0xff)
                for (k in 0 until 8) c = if (c and 0x80 != 0) ((c shl 1) xor 0x07) and 0xff else (c shl 1) and 0xff
            }
            return c
        }

        /** 命令字 → b16 常量表（抓包验证恒定） */
        private fun b16For(cmd: Int): Int = when (cmd) {
            0x2201 -> 0x4b
            0x24e5 -> 0xbf
            0x3d00 -> 0x00
            else   -> 0xff  // 2ad6 / 2bd8 等默认 0xff
        }

        /** 依据广播内容判断一台设备是否像比亚迪车机钥匙（服务 UUID / 厂商 ID / 名字 三选一） */
        fun looksLikeBydCar(name: String?, serviceUuids: Collection<UUID>?, mfrIds: Collection<Int>?): Boolean {
            if (serviceUuids?.any { it == BYD_CAR_SERVICE_UUID } == true) return true
            // ★ 3.15.67：新车机（U8 等）的第二套服务 UUID。
            if (serviceUuids?.any { it == BYD_SERVICE_UUID_NEW || it == BYD_SERVICE_UUID_NEW16 } == true) return true
            if (mfrIds?.contains(BYD_MANUFACTURER_ID) == true) return true
            val n = (name ?: "").uppercase()
            return n.contains("BYD") || n.contains("BLE3")
        }

        /**
         * ★★★ 3.15.67（仰望 U8「下发的钥匙 MAC 压根不存在」）：
         *   **从广播里取车机的「真身」MAC**。
         *
         *   实测（U8，2026-10-11 13:32 云端日志 `车机广播采样`）：
         *     raw = 020106 1106 9ECADC240EE5A9E04F54554120445942 07 FF D3 54 DA 57 FA AD 00…
         *     即：BYD 广播服务 `42594420-…` + 厂商数据 6 字节 = `D3 54 DA 57 FA AD`。
         *   Android 会把厂商数据解析成「companyId = 前 2 字节小端（0x54D3）」+「payload = 后 4 字节」，
         *   所以这里把 keyAt(i) 还原成前 2 字节、再拼上 4 字节 payload，合成 6 字节 MAC。
         *
         *   ⇒ 车机的**广播地址**是随机的、每次会变（实测同一真身出现过
         *     `02:00:00:00:00:26` / `02:00:00:00:00:27` 两个地址），但这段「真身」不变；
         *     云端下发的 `bluetoothMacAddress` 正是这个真身。
         *     **以前把它当「连接地址」用 ⇒ 永远找不到车**（用户原话：「压根就不存在」）。
         *
         *   只认携带 BYD 广播服务 UUID 的广播，避免误读别家厂商数据。取不到返回 ""。
         */
        fun mfrIdentityMac(rec: android.bluetooth.le.ScanRecord?): String {
            if (rec == null) return ""
            val hasBydSvc = rec.serviceUuids?.any { it.uuid == BYD_CAR_SERVICE_UUID } == true
            if (!hasBydSvc) return ""
            val m = rec.manufacturerSpecificData ?: return ""
            for (i in 0 until m.size()) {
                val v = m.valueAt(i) ?: continue
                if (v.size != 4) continue      // 2(companyId) + 4(payload) = 6 字节 = 一个 MAC
                val key = m.keyAt(i)
                val b = byteArrayOf(
                    (key and 0xFF).toByte(), ((key shr 8) and 0xFF).toByte(),
                    v[0], v[1], v[2], v[3]
                )
                if (b.all { it == 0.toByte() }) continue
                return b.joinToString(":") { "%02X".format(it) }
            }
            return ""
        }


        /**
         * ★★★ 2026-09-30（用户：「问题是蓝牙控制也慢的要死」）—— **全局 GATT 互斥**。
         *
         * 根因：Android BLE 栈对**同一台外设**只允许一条 GATT 连接 ——
         *   第二个 `connectGatt` 要么被栈内部串行化、要么直接 `status=133` 失败。
         * 而本 App 有两条路会连**同一台车机**：
         *   · 首次「认车」的 `verifyVehicleHandshake`（仅在 MAC 未绑定时由 autoLearn 跑一次，属**绑定动作**）
         *   · 用户点控车 / 靠近自动解锁锁车的 `executeSignedCommand`（真正要快的那条）
         * ★★★ 3.14.124：**判定期的周期性握手已删除**（原每 HANDSHAKE_EVERY_N 轮一次）——
         *   原则改为「连接只服务动作、判定只靠广播」；本互斥锁保留，仍用于认车与控车之间。
         * 二者并发 ⇒ 控车被迫排在后台握手之后（实测多等 1~2 秒，握手不顺时更久）——
         * 用户看到的就是「蓝牙控制慢」。
         *
         * 规则：
         *   · 控车 [executeSignedCommand] → `withLock`，**优先**且独占，串行排队不抢；
         *   · 认车 [verifyVehicleHandshake]（autoLearn 一次性调用）→ `tryLock`，
         *     **拿不到就直接跳过本轮**，绝不排队、绝不占用 —— 跳过零损失。
         */
        private val gattMutex = Mutex()

        /**
         * 是否有控车/握手正在占用 GATT（界面/诊断可读，用于解释"为什么跳过"）。
         */
        @Volatile
        var gattBusy: Boolean = false

        /**
         * ★★★ 3.16.54（用户 2026-10-18「不管是哪个模式，控制前必须断开重连」）：
         * 等**上一条 GATT 会话**真正收尾（[gattBusy] 落回 false）。控车连接「用完即断」
         * （finish 里 disconnect+close），收尾是异步的 —— 新动作链若抢跑，connectGatt
         * 会撞上还没断干净的旧连接（与常连探针撞车同机理）。
         * 200ms 步进轮询，≤timeoutMs 兜底放行（最坏退回旧行为，不会更糟）。
         * 控车前由 BleScanService.beginAction 统一调用（常连/广播两模式同一入口）。
         */
        suspend fun waitForIdle(timeoutMs: Long = 2_000L) {
            val t0 = System.currentTimeMillis()
            while (gattBusy && System.currentTimeMillis() - t0 < timeoutMs) {
                delay(100L)
            }
        }

        @Volatile
        private var instance: BydBleSignClient? = null

        fun getInstance(context: Context): BydBleSignClient {
            return instance ?: synchronized(this) {
                instance ?: BydBleSignClient(context.applicationContext).also { instance = it }
            }
        }
    }

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }

    /** 调试页实时步骤回调：设置后，所有 writeDiag 日志会同步推到 UI（如 BleDebugActivity 的实时日志框） */
    var onStep: ((String) -> Unit)? = null

    /** 规范化 UUID：去连字符、转小写，便于模糊/精确比较 */
    private fun normUuid(u: String?): String = (u ?: "").lowercase().replace("-", "").trim()

    /** 把车机真实服务/特征 UUID 落盘，便于排障（设置页「发送日志」会带上） */
    private fun writeDiag(text: String) {
        try {
            File(context.filesDir, "ble_diag.txt").appendText(text + "\n")
        } catch (_: Throwable) {
        }
        Log.i(TAG, text)
        // ★★★ 2026-09-26（用户报「日志里看不到蓝牙内部任何一步」）：
        //   以前这里只写文件 + Logcat，**不进 AppLog** ⇒「发送日志到邮箱」导出的运行日志里
        //   一行蓝牙诊断都没有（3.13.1 加的认证帧/2bd8 诊断等于白加，白折腾好几轮）。
        //   现在同步进 AppLog，导出的日志就能看到握手 → 认证 → 控车的每一步。
        try {
            com.qinl.car.pub.AppLog.add("[蓝牙] " + text.trim())
        } catch (_: Throwable) {
        }
        onStep?.invoke(text)
    }

    /** ★★★ 3.16.x（2026-10-15「授权账户扫码后握手没过」根因）：
     *   createAppRndFrame(byte) 的入参不是「受理标志」，而是 empowerBluetoothKeyNo（授权蓝牙钥匙号）。
     *   官方参考实现 keyNoByte()：
     *     `coerceIn(empowerBluetoothKeyNo, 0, 255).toByte()` 再传给 createAppRndFrame。
     *   我们此前硬传 0 —— 车端登记的授权钥匙 keyNo≠0 时，AppRnd 帧 keyNo=0 会让车机按
     *   0 号钥匙上下文派生 carRnd，与后续用授权钥匙 dk 构造的认证帧对不上 ⇒ 2bd8 60 拒。
     *   现在改为读本机已存的 empowerBluetoothKeyNo（扫码/登录备料时写入 BLE_KEY_NO）。
     */
    private fun keyNoByte(): Byte {
        val cur = CredentialManager.get(CredentialManager.BLE_KEY_NO, "0").trim().toLongOrNull() ?: 0L
        // ★★★ 3.16.31：keyNo 只能对它被写下的那把钥匙有效。
        //   指纹对不上（换过车 / 换过钥匙 / 旧版没记指纹的脏值）→ 按 0 起手，
        //   后面的 keyState=0 自愈重试会再兜一次（BleAuthSession.keyNoCandidates）。
        val dkNow = CredentialManager.get(CredentialManager.BLE_DK_KEY, "").trim()
            .ifEmpty { CredentialManager.get(CredentialManager.BLE_KA_KEY, "").trim() }
        val fpAt = CredentialManager.get(CredentialManager.BLE_KEY_NO_FP, "").trim()
        if (fpAt.isNotEmpty() && dkNow.isNotEmpty() && !dkNow.uppercase().startsWith(fpAt.uppercase())) {
            val fpNow = dkNow.uppercase().take(8)
            writeDiag("   · keyNo 指纹不匹配（存=$fpAt 当前=$fpNow）→ 该 keyNo 不属于当前钥匙，本次按 0 起手")
            return 0
        }
        return cur.coerceIn(0L, 255L).toByte()
    }

    private fun logServices(gatt: BluetoothGatt) {
        val sb = StringBuilder()
        sb.append("=== 车机 GATT 服务/特征 (${gatt.device.address}) ===")
        gatt.services.forEach { s ->
            sb.append("\nSVC: ${s.uuid}  (${s.characteristics.size} chr)")
            s.characteristics.forEach { c ->
                val props = mutableListOf<String>()
                if ((c.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) props.add("R")
                if ((c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) props.add("W")
                if ((c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) props.add("WNR")
                if ((c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) props.add("N")
                if ((c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) props.add("I")
                sb.append("\n  CHR[${props.joinToString("")}] ${c.uuid}")
            }
        }
        writeDiag(sb.toString())
    }

    /** 选出的读写通道 */
    private class Channels(
        val service: BluetoothGattService,
        val send: BluetoothGattCharacteristic,
        val recv: BluetoothGattCharacteristic?
    )

    /**
     * ★ 精确挑选车控服务/特征通道，修复旧版三处缺陷：
     *   1. 旧代码用 normUuid(x).contains(sdkUuid)，当 sdkUuid 为空串时 "" 被任何串包含 → 误选第一个服务；
     *   2. 旧代码兜底 `it.characteristics.size >= 2` 属于乱选，车机根本不认；
     *   3. 未利用车机广播 UUID 兜底。
     * 新策略（严格、可诊断，绝不静默乱选）：
     *   A. 先按 native SVC/SEND/RECV 精确匹配（为空则不参与）；
     *   B. 再按公开实测的车机广播 UUID 精确匹配；
     *   C. 最后仅在"某服务同时含可写特征 + notify 特征对"时采用，并打印依据；
     *   D. 全部失败 → 返回 null 交由调用方报错（而非随便选一个）。
     */
    private fun pickChannels(gatt: BluetoothGatt): Channels? {
        // ★ 3.6.1：native 返回空时回落到内置实测常量，避免通道匹配整段失效
        val sdkSvc = normUuid(runCatching { BtJniUtils.getServiceUUID() }.getOrNull())
            .ifBlank { normUuid(BYD_CAR_SERVICE_UUID.toString()) }
        val sdkSend = normUuid(runCatching { BtJniUtils.getSendCharacteristicUUID() }.getOrNull())
            .ifBlank { normUuid(BYD_SEND_CHAR_UUID.toString()) }
        val sdkRecv = normUuid(runCatching { BtJniUtils.getReceiveCharacteristicUUID() }.getOrNull())
            .ifBlank { normUuid(BYD_RECV_CHAR_UUID.toString()) }
        val bydSvc = normUuid(BYD_CAR_SERVICE_UUID.toString())
        // ★ 3.15.67：新车机（U8 等）的第二套服务 UUID（官方 autokey SERVICE_UUID）。
        val bydSvcNew = normUuid(BYD_SERVICE_UUID_NEW.toString())
        val bydSvcNew16 = normUuid(BYD_SERVICE_UUID_NEW16.toString())
        writeDiag("── 通道匹配依据 ──")
        writeDiag("native SVC=${sdkSvc.ifBlank { "<空>" }} SEND=${sdkSend.ifBlank { "<空>" }} RECV=${sdkRecv.ifBlank { "<空>" }}")
        writeDiag("内置 BYD 广播 SVC=$bydSvc / 新车机 SVC=$bydSvcNew(+$bydSvcNew16)")

        fun matchSvc(vararg keys: String): BluetoothGattService? {
            val ks = keys.filter { it.isNotBlank() }
            if (ks.isEmpty()) return null
            return gatt.services.firstOrNull { svc ->
                val u = normUuid(svc.uuid.toString())
                ks.any { u == it || u.endsWith(it) || it.endsWith(u) }
            }
        }

        var service = matchSvc(sdkSvc, bydSvc, bydSvcNew, bydSvcNew16)
        var how = if (service != null) "UUID 精确匹配" else null

        if (service == null) {
            service = gatt.services.firstOrNull { svc ->
                val hasW = svc.characteristics.any {
                    (it.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ||
                        (it.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                }
                val hasN = svc.characteristics.any {
                    (it.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ||
                        (it.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                }
                hasW && hasN
            }
            if (service != null) how = "按 WRITE+NOTIFY 特征对推断"
        }
        val svc = service
        if (svc == null) {
            writeDiag("✗ 未找到任何可用车控服务（无 SDK/内置 UUID 匹配，也无 WRITE+NOTIFY 特征对）")
            return null
        }
        writeDiag("命中服务: ${svc.uuid}  [$how]")

        fun pickChr(key: String, needProps: Int): BluetoothGattCharacteristic? {
            if (key.isNotBlank()) {
                // ★ 3.6.1：在**全车机服务范围**内精确找特征。实测 native 给出的 send/recv
                //   （42590002/42590003）与首选服务（42594420）前缀就不一样，说明它们未必挂在
                //   同一个服务节点下；只在 svc.characteristics 里找会漏。writeCharacteristic()
                //   和 getDescriptor() 都只依赖特征自身，不依赖我们挑的服务，故全局匹配安全。
                for (s in gatt.services) {
                    s.characteristics.firstOrNull {
                        val u = normUuid(it.uuid.toString())
                        u == key || u.endsWith(key) || key.endsWith(u)
                    }?.let { return it }
                }
            }
            // 回退：无精确 UUID 命中时，才在首选服务内按属性挑
            return svc.characteristics.firstOrNull { (it.properties and needProps) != 0 }
        }

        val send = pickChr(
            sdkSend,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        )
        if (send == null) {
            writeDiag("✗ 选中服务内无可写特征")
            return null
        }
        val recv = pickChr(
            sdkRecv,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE
        )
        writeDiag("选中 SEND=${send.uuid}  RECV=${recv?.uuid ?: "<无 notify 特征>"}")
        return Channels(svc, send, recv)
    }

    /**
     * 智能验证并匹配该蓝牙设备是否为真正的BYD车钥匙硬件。
     * 过程：连接GATT -> 发现服务 -> 使能 notify(2902) -> 发送 AppRnd -> 验证车机是否回合法 VehicleRnd。
     * @return Result<Boolean> true 表示匹配验证通过，确认是真车钥匙！
     */
    @SuppressLint("MissingPermission")
    /**
     * 后台握手验证（只喂界面角标，不参与任何判定 —— 3.14.15 定案）。
     *
     * ★★★ 3.14.68（用户：「蓝牙控制也慢的要死」）：
     *   改为 [Mutex.tryLock] **非阻塞** —— 有控车在跑时**直接跳过本轮**，
     *   而不是排队去抢同一台车机的 GATT 连接。
     *   改之前：它和 [executeSignedCommand] 并发 `connectGatt` 同一台车机，
     *   Android BLE 栈对同设备只允许一条连接 ⇒ 控车被迫排在后台握手后面（慢 1~2 秒）。
     *   跳过零损失（角标下一轮就补上），抢连接却直接拖慢用户的操作。
     */
    suspend fun verifyVehicleHandshake(targetMac: String): Result<Boolean> {
        if (!gattMutex.tryLock()) {
            writeDiag("· 后台握手验证跳过：GATT 正被控车占用（不排队、不打扰）")
            return Result.failure(Exception("GATT 忙（控车/其他握手进行中），跳过本轮验证"))
        }
        try {
            return verifyVehicleHandshakeLocked(targetMac)
        } finally {
            gattMutex.unlock()
        }
    }

    private suspend fun verifyVehicleHandshakeLocked(targetMac: String): Result<Boolean> = withContext(Dispatchers.IO) {
        // 新老钥匙三条件（authBluetoothProtocol==1 && state==1 && dk 非空 ⇒ 新钥匙）
        val carDkForHandshake = CredentialManager.get(CredentialManager.BLE_KA_KEY).trim()
        val carProtoForHandshake = CredentialManager.get(CredentialManager.BLE_AUTH_PROTO).trim()
        val carProtoStateForHandshake = CredentialManager.get(CredentialManager.BLE_AUTH_PROTO_STATE).trim()
        val goLegacy = CredentialManager.explicitlyLegacy()
        writeDiag("──── 握手验证（纯 so）：authBluetoothProtocol=${carProtoForHandshake.ifEmpty { "(未知)" }} " +
            "state=${carProtoStateForHandshake.ifEmpty { "(未知)" }} dk=${if (carDkForHandshake.isEmpty()) "无" else "有"} " +
            "→ ${if (goLegacy) "老钥匙" else "新钥匙"} ────")
        if (goLegacy && LegacyBleFrames.resolveLogin(context) != null) {
            return@withContext legacyHandshakeLocked(targetMac)
        }

        val adapter = bluetoothAdapter ?: return@withContext Result.failure(Exception("蓝牙不可用"))
        if (!adapter.isEnabled) return@withContext Result.failure(Exception("蓝牙未开启"))

        return@withContext suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            var isResumed = false
            var testGatt: BluetoothGatt? = null
            var authStarted = false
            var session: BleAuthSession? = null
            var rxSink: ((ByteArray) -> Unit)? = null
            val assembler = BleFrameAssembler()
            var sChar: BluetoothGattCharacteristic? = null

            fun finish(res: Result<Boolean>) {
                if (isResumed) return
                isResumed = true
                try { session?.cancel() } catch (_: Throwable) {}
                try { handler.removeCallbacksAndMessages(null) } catch (_: Throwable) {}
                try { testGatt?.disconnect() } catch (_: Exception) {}
                try { testGatt?.close() } catch (_: Exception) {}
                continuation.resume(res)
            }

            val timeoutRunnable = Runnable {
                finish(Result.failure(Exception("车机握手无应答(${TIMEOUT_MS / 1000}s超时)——请检查：车机是否已通电/人是否在车旁/2902 notify 是否使能。诊断已保存到日志。")))
            }
            handler.postDelayed(timeoutRunnable, TIMEOUT_MS)

            /** 握手入口：帧全部由 so 生成，原样整条写出（不切帧/不改帧/不重算校验）。 */
            fun startAuth(g: BluetoothGatt) {
                if (authStarted) return
                authStarted = true
                val io = object : BleAuthIo {
                    override fun write(frame: ByteArray) {
                        val sc = sChar ?: return
                        try {
                            sc.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                            sc.value = frame
                            g.writeCharacteristic(sc)
                        } catch (_: Throwable) {}
                    }
                    override fun attachRx(listener: (ByteArray) -> Unit) { rxSink = listener }
                    override fun detachRx() { rxSink = null }
                }
                val sess = BleAuthSession(
                    io, handler,
                    { writeDiag("   · $it") },
                    { ok, detail ->
                        if (ok) {
                            writeDiag("   ✓✓ 握手验证通过（$detail）")
                            finish(Result.success(true))
                        } else {
                            finish(Result.failure(Exception("蓝牙握手未通过：$detail")))
                        }
                    }
                )
                session = sess
                sess.start(
                    carDkForHandshake.ifEmpty { null },
                    carProtoForHandshake.toIntOrNull(),
                    carProtoStateForHandshake.toIntOrNull(),
                    (keyNoByte().toLong() and 0xFFL),
                    null, null
                )
            }

            try {
                val dev = adapter.getRemoteDevice(targetMac)
                testGatt = dev.connectGatt(context, false, object : BluetoothGattCallback() {
                    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            writeDiag("已连接车机 GATT: ${gatt.device.address}")
                            try { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Throwable) {}
                            gatt.discoverServices()
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            writeDiag("车机 GATT 断开 (status=$status)")
                            finish(Result.failure(Exception("连接断开")))
                        }
                    }

                    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            finish(Result.failure(Exception("服务发现失败: $status")))
                            return
                        }
                        logServices(gatt)
                        val ch = pickChannels(gatt)
                        if (ch == null) {
                            finish(Result.failure(Exception("无匹配车控通道（已打印全部 UUID 到诊断）")))
                            return
                        }
                        sChar = ch.send
                        val r = ch.recv
                        if (r == null) {
                            writeDiag("无 notify 特征，直接开始握手")
                            startAuth(gatt)
                            return
                        }
                        gatt.setCharacteristicNotification(r, true)
                        val desc = r.getDescriptor(CLIENT_CONFIG_UUID)
                        if (desc == null) {
                            writeDiag("recv 特征无 2902 描述符，直接开始握手")
                            startAuth(gatt)
                        } else {
                            desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            writeDiag(">> 写 2902 描述符以使能 notify ...")
                            gatt.writeDescriptor(desc)
                        }
                    }

                    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                        writeDiag("<< 2902 描述符写入结果 status=$status —— 开始握手")
                        startAuth(gatt)
                    }

                    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                        val data = characteristic.value ?: return
                        writeDiag("<< 原始帧 ${data.size}B: " + data.take(64).joinToString("") { "%02x".format(it) } + if (data.size > 64) "…" else "")
                        // 拼帧 → 16B payload → 整块喂 so（认证会话消费）
                        val sink = rxSink ?: return
                        for (p in assembler.feed(data)) sink(p)
                    }
                }, BluetoothDevice.TRANSPORT_LE)
            } catch (t: Throwable) {
                finish(Result.failure(t))
            }
        }
    }

    // ★★★ 3.14.125（方案二瘦身）：删除已停用的 probeConnectionRssi（连接态 RSSI 探测）——
    //   3.14.124「判定期零连接」后它已无任何调用者，属死代码。判定期一律走广播 RSSI。

    /**
     * 向车机直接下发带数字签名的控制指令。
     *
     * ★★★ 3.14.68：外层套 [gattMutex] —— 同一时刻**只允许一条 GATT 会话**连车机。
     *   后台的 [verifyVehicleHandshake] 拿不到锁会**直接跳过**（tryLock），
     *   绝不排队、绝不和这条抢连接 —— 这是「蓝牙控制慢」的根治点。
     */
    @SuppressLint("MissingPermission")
    suspend fun executeSignedCommand(targetMac: String, cmdCode: Int): Result<String> {
        // ★★★ 3.16.78（用户 2026-10-21）——**方向反转：能复用就绝不新建**。
        //
        // 用户原话：「不应该让控制指令走正在连接中的路吗？这条路是唯一认证的呀。为什么非要断掉重新连？」
        //
        // 3.16.77 曾在这里**无条件** `yieldToExternal()`（主动断长连接 + 暂停重连 12s），方向反了 ——
        // 那是让「长连接给新建连接让路」。后果三条：
        //   ① 已认证的快路径（复用，几十毫秒）被主动毁掉；
        //   ② 让路期 12s 内 BleDirectSession 一律非 LIVE ⇒ WebBridge 的 bleLive 门控判"蓝牙没连"
        //      ⇒ 之后所有手动控车直接跳云端（用户实测「第一次能锁、后面强制走云端」）；
        //   ③ 新建连接要 MTU + 服务发现 + 认证 1.5~3s，还吃车机「未认证连接 24s 清理墙」配额。
        //
        // 现在三段式：
        //   ① LIVE        → 直接复用 sendCommand（唯一认证过的快路径）；
        //   ② 连接/认证中  → 等它就绪（≤ DIRECT_READY_WAIT_MS）再复用，**绝不打断**；
        //   ③ 压根没在跑   → 才走下面的新建连接。
        // 复用失败（回执超时 / 假 LIVE）仍落回新建连接重发 —— 兜底不丢，功能不焊死。
        try {
            val tag = "[签名] cmd=0x%02x".format(cmdCode and 0xFF)
            if (!BleDirectSession.isLive() && BleDirectSession.isRunning()) {
                // 正在连接 / 认证中：等它，不要 stop()、不要抢。认证中的连接是最贵的资产。
                val until = System.currentTimeMillis() + DIRECT_READY_WAIT_MS
                while (System.currentTimeMillis() < until && !BleDirectSession.isLive()) {
                    delay(120L)
                }
                if (!BleDirectSession.isLive()) {
                    com.qinl.car.pub.AppLog.add("$tag 等 ${DIRECT_READY_WAIT_MS}ms 长连接仍未就绪 → 改新建连接")
                }
            }
            if (BleDirectSession.isLive()) {
                com.qinl.car.pub.AppLog.add("$tag 长连接 LIVE → 复用直连发送（不新建连接）")
                val r = BleDirectSession.sendCommand(cmdCode)
                if (r.isSuccess) return r
                com.qinl.car.pub.AppLog.add("$tag 复用失败（${r.exceptionOrNull()?.message ?: "?"}）→ 回落新建连接重发")
            }
        } catch (_: Throwable) {
        }
        return gattMutex.withLock {
            gattBusy = true
            try {
                executeSignedCommandLocked(targetMac, cmdCode)
            } finally {
                gattBusy = false
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun executeSignedCommandLocked(targetMac: String, cmdCode: Int): Result<String> = withContext(Dispatchers.IO) {
        // ★ 3.14.12（照林枢 BYD-BLE:GattAttempt）：GATT 会话期间持 PARTIAL WakeLock，
        //   防止熄屏后 CPU 休眠把连接/认证/控车流程冻在中途 —— 用户报「熄屏后直接不执行」。
        //   setReferenceCounted(false) + acquire(90s)：90 秒后自动过期，绝不泄漏。
        try {
            val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            gattWakeLock?.release()
            gattWakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "qinl:GattAttempt")
                .apply { setReferenceCounted(false); acquire(WAKE_LOCK_MS) }
            writeDiag("   · 已持 PARTIAL WakeLock ${WAKE_LOCK_MS / 1000}s（防息屏后 CPU 休眠）")
        } catch (t: Throwable) {
            // ★★★ 3.14.37：原来是 `catch (_: Throwable) {}` —— 整个异常被静默吞掉。
            //   而 AndroidManifest 里长期缺 android.permission.WAKE_LOCK，
            //   newWakeLock() 抛的 SecurityException 被吃掉 ⇒「持锁防熄屏休眠」
            //   从头到尾**从未生效过**，日志里连一行线索都没有。
            //   现在失败必须留痕，并且能一眼看出是不是权限问题。
            writeDiag("   ⚠ 申请 WakeLock 失败：" + t.javaClass.simpleName + ": " + t.message +
                " —— 息屏后控车可能超时（检查 AndroidManifest 的 WAKE_LOCK 权限）")
        }
        // ★★★ 3.16.x（2026-10-15 定案）：走哪条握手由 explicitlyLegacy() 按**手表端三条件**决定
        //   （authBluetoothProtocol==1 && authBluetoothProtocolState==1 && dk非空 ⇒ 新钥匙；
        //     任一不中 ⇒ 老钥匙）。三个字段全部来自云端同一次扫码/登录下发，不猜、不降级。
        //   实测定性：测试车 proto=1+state=1+dk ⇒ 新钥匙；PLATE_0010 state 未下发 ⇒ 老钥匙。
        val protoMode = CredentialManager.get(CredentialManager.BLE_PROTO_MODE).trim()
        val carProto = CredentialManager.get(CredentialManager.BLE_AUTH_PROTO).trim()
        val carProtoState = CredentialManager.get(CredentialManager.BLE_AUTH_PROTO_STATE).trim()
        val carDk = CredentialManager.get(CredentialManager.BLE_KA_KEY).trim()
        // ★★★ 3.16.x：carIsDk = isNewBtKeyAuthMode()（三条件全中），与 legacy 入口严格互斥。
        val carIsDk = CredentialManager.isNewBtKeyAuthMode()
        // ★★★ 3.14.129：入口从 `!wantsDk()` 改为 `explicitlyLegacy()` —— **协议未知时不再误走 legacy**
        //   （旧条件在协议未知时为 true ⇒ 对 DK 车走 legacy ⇒ setBluetoothVersion(1) 污染车机会话，
        //    后果见认车路径同款注释 / 记忆 qinl-dk-legacy-pollution.md）。
        val goLegacy = CredentialManager.explicitlyLegacy()
        writeDiag("──── 协议选择（新老钥匙三条件）：authBluetoothProtocol=${carProto.ifEmpty { "(未知)" }} " +
            "authBluetoothProtocolState=${carProtoState.ifEmpty { "(未知)" }} " +
            "dk=${if (carDk.isEmpty()) "无" else "有"} " +
            "⇒ 本次走${if (goLegacy) "老钥匙" else "新钥匙"}链路（开关=${if (protoMode.isBlank()) "auto" else "已设置"}）；" +
            "车端族=${if (carIsDk) "DK 新钥匙" else "老钥匙"} ────")
        if (goLegacy && LegacyBleFrames.resolveLogin(context) != null) {
            return@withContext executeLegacyLocked(targetMac, cmdCode)
        }

        val keyMgr = BydBleKeyManager.getInstance(context)
        if (!keyMgr.isKeyReady) {
            // ★ 3.14.3：以前这里**静默 return**，日志里一行说明都没有，
            //   只看到「连接 GATT → 2ad6 受理 → 收到 VehicleRnd」循环却始终没有认证帧，
            //   完全看不出是"没钥匙"。现在必须把原因写进日志。
            writeDiag("✗ 本机没有蓝牙钥匙（未扫码授权）→ 不发认证帧、不下控车指令。" +
                "请到设置页填好比亚迪账号密码并保存（App 会自动获取钥匙）。")
            return@withContext Result.failure(Exception("蓝牙数字钥匙未激活，请到设置页填好比亚迪账号密码并保存（App 会自动获取钥匙）"))
        }

        // ★ 3.14.5：不再调白盒 so 的 activateBleKey —— 认证/车控帧改按协议族选路
        //   （3.15.116 修正，见 sendAuthFrame：DK 车走原厂 so，legacy 走软件手表算法）。
        //   3.14.4 日志证明：so 激活全通（428 字符往返自检过、createAuthenticationFrame 出 20B）
        //   车机仍 2bd8 60 —— 是帧的**算法 + 协议版本**不对，不是材料不对。
        writeDiag("──── 认证/车控按协议族选路（车端族=${if (carIsDk) "DK 新钥匙" else "标准/legacy"}）────")
        // ★★★ 3.16.x（2026-10-15，按官方序列重写）：so 协议版本在握手**入口**统一设置，
        //   与官方握手入口序列逐字同款：
        //     新钥匙(DK) → setBluetoothVersion(getBleTransitionProtocol())
        //     老钥匙     → setBluetoothVersion(getBleProtocol())
        //   紧接着 clearVerifyCode()。so 是进程级全局有状态黑盒，协议版本决定它内部
        //   造帧走哪套密钥/格式 —— 必须在任何 create*Frame 之前设好。
        //   ⚠ 历史教训（10-14/10-15 反复）：曾按「软件帧不设协议版本」做过特殊处理，
        //     那是把单点实证凌驾于官方序列之上的臆断，已废除。
        try {
            val ver = if (carIsDk) BtJniUtils.getBleTransitionProtocol() else BtJniUtils.getBleProtocol()
            val r = BtJniUtils.setBluetoothVersion(ver)
            BtJniUtils.clearVerifyCode()
            writeDiag("   · so 协议版本 → $ver（${if (carIsDk) "DK 过渡协议 getBleTransitionProtocol" else "标准协议 getBleProtocol"}，setBluetoothVersion 返回 $r）+ clearVerifyCode ✅")
        } catch (t: Throwable) {
            writeDiag("   ⚠ setBluetoothVersion 异常：${t.javaClass.simpleName}: ${t.message}")
        }

        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            return@withContext Result.failure(Exception("手机蓝牙未开启"))
        }
        if (targetMac.isEmpty()) {
            return@withContext Result.failure(Exception("未配置目标车机蓝牙 MAC 地址"))
        }

        return@withContext suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            var isResumed = false
            var currentGatt: BluetoothGatt? = null
            var sendChar: BluetoothGattCharacteristic? = null
            var recvChar: BluetoothGattCharacteristic? = null
            var isHandshakeDone = false
            // ★★★ 3.16.x（2026-10-15，按参考实现接线）：DK 握手改走 BleAuthSession。
            //   收帧一律先过帧重组器（20B → crc8 校验 → 16B payload），再交给 so 解析；
            //   软件侧不再切帧/改帧/重算 CRC。
            val frameAssembler = BleFrameAssembler()
            var authRxSink: ((ByteArray) -> Unit)? = null
            var authStarted = false
            // ★ 3.7.1：握手阶段标记 —— 发出 AuthKa 之前只期待 VehicleRnd，之后才期待 authResult。
            //   3.7.0 实测发现：VehicleRnd 解析失败时，同一帧又被当成 authResult 解析了一次
            //   （日志里同一条 hex 出现两遍），既误导判断也可能误触发流程，故显式分阶段。

            // ★★★ 3.16.68（测试车 01:32:48 现场）：GATT 操作**串行化** —— MTU 与 discoverServices 不许并发。
            //   Android 的 GATT 同一时刻只允许一个 pending 操作。requestMtu() 还没回调就调
            //   discoverServices()，后者会被丢弃 / 回到空表，MTU 也跟着 status=133。
            //   现象链：服务表 0 个服务 → 「未找到车控通道」→ 关车窗失败 → 联动链短路
            //          → 锁车重试成功、**关车窗永久丢失**（10171ms，`关车窗✗ → 锁车✓`）。
            //   改法：CONNECTED 只发 requestMtu；服务发现由 onMtuChanged 触发；
            //        MTU 回调不来（部分机型不回调）由 DISC_TIMEOUT_MS 兜底强拉。
            //   ★ **全程仍是同一条 GATT 会话 —— 不新增连接、不碰扫描配额。**
            var discoveryKicked = false
            var discRetry = 0
            var discTimeout: Runnable? = null
            fun kickDiscovery(g: BluetoothGatt, why: String) {
                if (discoveryKicked) return
                discoveryKicked = true
                discTimeout?.let { handler.removeCallbacks(it) }
                writeDiag(">> 拉服务表（$why）")
                try {
                    g.discoverServices()
                } catch (t: Throwable) {
                    writeDiag("⚠ discoverServices 异常：${t.javaClass.simpleName}: ${t.message}")
                }
            }
            discTimeout = Runnable {
                currentGatt?.let { kickDiscovery(it, "MTU 回调 ${DISC_TIMEOUT_MS}ms 未到 → 兜底强拉") }
            }

            fun finishOnce(result: Result<String>) {
                if (!isResumed) {
                    isResumed = true
                    try {
                        discTimeout?.let { handler.removeCallbacks(it) }
                    } catch (_: Throwable) {}
                    try {
                        currentGatt?.disconnect()
                        currentGatt?.close()
                    } catch (_: Exception) {}
                    continuation.resume(result)
                }
            }

            val timeoutRunnable = Runnable {
                Log.w(TAG, "蓝牙数字签名指令执行超时")
                finishOnce(Result.failure(Exception("蓝牙通信超时，车机未响应（诊断已保存）")))
            }
            handler.postDelayed(timeoutRunnable, TIMEOUT_MS)


            val sendQueue = java.util.concurrent.ConcurrentLinkedQueue<Pair<ByteArray, String>>()
            var isWriting = false

            fun pumpQueue() {
                val sc = sendChar ?: return
                val g = currentGatt ?: return
                if (isWriting) return
                val next = sendQueue.poll() ?: return
                isWriting = true
                // ★★★ 3.9.48（破案48，btsnoop 逐帧对照）：官方整条控车链路用的是 **Write Command**
                //   （ATT opcode 0x52 = WRITE_TYPE_NO_RESPONSE），不是 Write Request（0x12）。
                //   实证 bt2.log 同一条 d500+AppRnd+控制帧序列：
                //     · 官方源（0x52）→ 车机回 a55a2bd8**01**（受理，进入控车阶段）
                //     · 我们  （0x12）→ 车机回 a55a2bd8**60**（拒绝）
                //   帧字节、顺序、时间间隔都一致，**唯一差别就是这个 ATT 写方式**。
                sc.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                sc.value = next.first
                val fr = next.first
                val cmd = if (fr.size >= 4) "%02x%02x".format(fr[2], fr[3]) else "??"
                val ok = g.writeCharacteristic(sc)
                writeDiag(">> ${next.second} cmd=$cmd ${fr.size}B ${fr.joinToString("") { "%02x".format(it) }}${if (!ok) " ⚠write=false" else ""}")
                // NO_RESPONSE 不保证回调 onCharacteristicWrite → 固定 40ms 推进队列
                //（官方相邻帧间隔 <1ms，40ms 是安全余量；回调不再驱动队列，避免竞争重复发送）
                if (!ok) {
                    isWriting = false
                    handler.postDelayed({ pumpQueue() }, 50)
                } else {
                    handler.postDelayed({ isWriting = false; pumpQueue() }, 40)
                }
            }

            /** 写一帧到车机（排队写入，确保不堵塞） */
            fun writeUp(fr: ByteArray, tag: String) {
                sendQueue.offer(Pair(fr, tag))
                pumpQueue()
            }

            var gotConfirm = false
            // ★ 3.16.56：收到 result=1 后延迟收尾（CTRL_HOLD_MS）的防重入标记。
            //   车机可能连发两帧 0x24（重放/订阅重放），只允许调度一次延迟收尾。
            var exitHoldScheduled = false
            var ctrlSent = false
            // ★ 3.16.88：控制帧**实际写出**的时刻。只认这之后的 0x3D（见 ingestCarCondition 调用点）
            var ctrlSentAt = 0L
            var ctrlCounter = 1                        // 车控帧计数器（DATA 里的 counter，BE16，从 1 起）
            var dkSess: BleAuthSession? = null         // DK 会话引用（认证后取会话随机数给控制帧）


            /**
             * 控制帧 = so 的 getCmdCtrlCode(functionId) → createCtrlCmdFrameLocal(cmd)。
             * （与参考实现 OfficialBtKeyUtils.functionId2BtFrameArray 逐字同款）
             */
            fun sendCtrlFrame(tag: String) {
                if (ctrlSent) return
                // ★★★ 3.16.2（2026-10-15，秦L 测试车 实机日志铁证）：控制帧改回「软件手表算法优先」，
                //   与认证帧同源 —— 整链照抄 3.15.103 那条唯一被实机验证成功过的链，不做混合链。
                //   铁证：3.15.103 认证帧+控制帧都用软件手表算法 → 认证 2bd8=[1,255] 通过 +
                //         控制帧回 24e5 执行结果=1 控车成功；3.16.1 两者都用原厂 so → 认证 2bd8=60 拒绝。
                //   DATA = e5 ‖ cmd ‖ counter(BE16) ‖ ff×8；cmd 就是上层车控码本体
                //   （0x05 解锁/0x07 上锁/0x1a 开尾箱/0x18 关尾箱/0x0a 闪灯，与 CALIBRATED_CODES 同域）。
                //   会话随机数取自本次 DK 会话（BleAuthSession.carRnd8/appRnd8）。
                //   原厂 so 保留作对照 —— 仅当软件帧造不出来时才用它。
                val car8 = dkSess?.carRnd8
                val app8 = dkSess?.appRnd8
                val dkHex = CredentialManager.get(CredentialManager.BLE_KA_KEY).trim()
                val swFr = try {
                    if (car8 != null && app8 != null && dkHex.isNotEmpty())
                        WatchBleCrypto.buildCtrlFrame(dkHex, car8, app8, cmdCode, ctrlCounter)
                    else null
                } catch (t: Throwable) {
                    writeDiag("   ⚠ 控制帧(软件手表算法) 异常：${t.javaClass.simpleName}: ${t.message}")
                    null
                }
                val nativeFr = try {
                    val cmdC = BtJniUtils.getCmdCtrlCode(cmdCode)
                    if (cmdC.toInt() == -1) null else BtJniUtils.createCtrlCmdFrameLocal(cmdC)
                } catch (_: Throwable) { null }
                writeDiag("   · 控制帧对照 cmd=0x%02x counter=%d：软件手表算法=".format(cmdCode, ctrlCounter) +
                    (swFr?.let { "${it.size}B " + it.joinToString("") { b -> "%02x".format(b) } } ?: "(null)") +
                    " ｜ 原厂 so=" + (nativeFr?.let { "${it.size}B " + it.joinToString("") { b -> "%02x".format(b) } } ?: "(null)"))
                val fr: ByteArray? = swFr?.takeIf { it.isNotEmpty() } ?: nativeFr
                if (fr == null || fr.isEmpty()) {
                    writeDiag("   ✗ 软件与原厂都没产出控制帧（cmd=0x%02x）".format(cmdCode))
                    finishOnce(Result.failure(Exception("软件与原厂都没产出控制帧（cmd=0x%02x）".format(cmdCode))))
                    return
                }
                writeDiag("   · 本次实发控制帧来源 = " + (if (swFr?.takeIf { it.isNotEmpty() } != null) "软件手表算法" else "原厂 so"))
                ctrlCounter++
                ctrlSent = true
                ctrlSentAt = System.currentTimeMillis()
                writeUp(fr, tag)
                    // ★★★ 3.14.97（用户：「蓝牙解锁到下发云端的中间停留时间太长了」）：
                    //   控制帧发出后**只等 3 秒**要执行结果帧；等不到就立刻收工回落云端。
                    //   实测车机对解锁的执行结果帧在 **100ms 内**就回（13:36:48 同秒），3 秒余量充足。
                    //   原来要干等到 7000ms 的总超时才判失败 —— 这段空白就是用户说的"停留太久"。
                    handler.postDelayed({
                        if (!gotConfirm) {
                            writeDiag("   · 控制帧发出后 3s 未收到执行结果帧（24xx/3d00）→ 提前结束，尽快回落云端")
                            // ★★★ 3.14.173（用户：「把「未回执行结果」报红改成中性提示」）：
                            //   措辞改成**中性** —— 事实是「指令已发出去、只是没等到车端回执」，
                            //   不等于执行失败（车机对**幂等**动作如前 12 秒刚解锁过的启动，本就不回执）。
                            //   ⚠ **关键字「未回执行结果」必须保留**：`BleLinkage.tolerantNoAck` 的判据
                            //     就是 `why.contains("未回执行结果")`（熄火步骤宽容无回执），改掉会连累锁车链。
                            finishOnce(Result.failure(Exception("指令已发出，车机未回执行结果(0x24xx)，已等 3s —— 请确认车辆状态")))
                        }
                    }, 3000)
            }




            /**
             * ★★★ 3.16.x（2026-10-15，按参考实现接线）：启动 DK 认证会话。
             *   唤醒帧 / AppRnd / 认证帧全部由 so 生成、**原样整帧写出**（不切帧、不改帧、不重算 CRC）；
             *   车端帧先过帧重组器（20B → crc8 校验 → 16B payload），再整块喂回 so 解析。
             *   握手通过 → 发控制帧；失败 → 直接结束并带出原因。
             */
            fun startAuth(gatt: BluetoothGatt) {
                if (authStarted) return
                authStarted = true
                val io = object : BleAuthIo {
                    override fun write(frame: ByteArray) { writeUp(frame, "认证帧(so)") }
                    override fun attachRx(listener: (ByteArray) -> Unit) { authRxSink = listener }
                    override fun detachRx() { authRxSink = null }
                }
                val sess = BleAuthSession(
                    io, handler,
                    { writeDiag("   · $it") },
                    { ok, detail ->
                        if (ok) {
                            writeDiag("   ✓✓ 蓝牙握手通过（$detail）→ 发控制帧")
                            handler.postDelayed({ sendCtrlFrame("控制帧(0x%02x)".format(cmdCode)) }, 30)
                        } else {
                            finishOnce(Result.failure(Exception("蓝牙握手未通过：$detail")))
                        }
                    }
                )
                dkSess = sess   // ★ 3.16.2：保存会话引用，供控制帧取 carRandom8/appRandom8
                sess.start(
                    carDk.ifEmpty { null },
                    carProto.toIntOrNull(),
                    carProtoState.toIntOrNull(),
                    (keyNoByte().toLong() and 0xFFL),
                    null, null
                )
            }

            // ★ 3.8.6：前置序列整段删除（旧 HandshakePreSequence 类已于 2026-10-09 清理）。
            //   官方流程：连接 → 订阅 notify → **直接** createAppRndFrame → parseVehicleRndFrame
            //            → createAuthKaFrame(ka,userId,vRnd) → parseAuthResultFrame → 控制帧

            try {
                val device = adapter.getRemoteDevice(targetMac)
                Log.i(TAG, "开始连接车机蓝牙: ${device.address} 进行数字签名加签...")
                currentGatt = device.connectGatt(context, false, object : BluetoothGattCallback() {
                    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            Log.i(TAG, "已连上车机 GATT，开始发现服务...")
                            // ★★★ 2026-10-02（用户：「让蓝牙解锁反应更快一点」）：
                            //   请求**高优先级连接**。默认（balanced）的连接间隔约 30~50ms，
                            //   而整条握手（AppRnd → 2ad6 → 认证帧 → 2bd8 → 控制帧 → 结果帧）
                            //   有 6~8 个往返 ⇒ 光"连接间隔"就吃掉 200~400ms。
                            //   改成 CONNECTION_PRIORITY_HIGH（间隔 ~11.25ms）后往返几乎立刻回来。
                            //   ⚠ HIGH 更耗电，所以**只在本次控车期间**要 —— 本函数收尾会 disconnect，
                            //     不会让手机长期挂着高功耗链路。
                            try {
                                val okPri = gatt.requestConnectionPriority(
                                    BluetoothGatt.CONNECTION_PRIORITY_HIGH
                                )
                                writeDiag(">> 请求连接优先级 HIGH（缩短握手往返）: $okPri")
                            } catch (t: Throwable) {
                                writeDiag("⚠ requestConnectionPriority 异常: ${t.javaClass.simpleName}")
                            }
                            // ★★★ 2026-09-26：**必须协商 MTU** —— 这是本轮第二个独立根因。
                            //   默认 ATT MTU = 23 ⇒ 单次 writeCharacteristic 的有效载荷只有 20 字节。
                            //   我们的控制帧（5bb5 + AES 密文）比 20 字节长 → 后段被截断 →
                            //   车机解不开 → 回 2bd8 60「控制被拒」，现象与「未认证」**完全一样**，
                            //   所以之前一直误判成认证问题。
                            //   协议分析文档第 148 行明确写了：「若没做 MTU 协商，长控制帧可能被截断
                            //   → 也表现为 2bd8 60，建议显式 requestMtu(247)」。
                            val mtuReq = gatt.requestMtu(247)
                            writeDiag(">> 请求 MTU=247（结果 $mtuReq；默认 23 会截断长控制帧）")
                            // ★★★ 3.16.68：**这里不再紧跟着 discoverServices()**。
                            //   两个 GATT 操作背靠背并发 ⇒ 系统只受理一个，另一个被丢 / 回空表，
                            //   现场就是 `MTU status=133 + 服务表 0 个服务`。
                            //   正常路径：onMtuChanged 里再拉服务表；MTU 回调不来则 DISC_TIMEOUT_MS 兜底。
                            discTimeout?.let { handler.postDelayed(it, DISC_TIMEOUT_MS) }
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            Log.i(TAG, "车机 GATT 连接断开")
                            // ★★★ 3.16.56：保活窗口（CTRL_HOLD_MS）内车机执行完主动断开是**正常收尾**。
                            //   原实现一律 finishOnce(failure) ⇒ 会把已经成功的结果改判成「连接已断开」，
                            //   等于白改保活。只有还没拿到执行结果时才算真失败。
                            if (gotConfirm) {
                                writeDiag("   · 保活期间车机主动断开 → 按成功收尾（执行结果已拿到）")
                                finishOnce(Result.success("车机执行成功（已收到执行回显，车机随后断开连接）"))
                            } else {
                                finishOnce(Result.failure(Exception("车机蓝牙连接已断开")))
                            }
                        }
                    }

                    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                        writeDiag("<< MTU 协商结果: $mtu（status=$status）" +
                                if (mtu >= 100) "  ✓ 够长帧" else "  ⚠ 偏小，长控制帧仍可能被截断")
                        // ★★★ 3.16.68：MTU 谈完（无论成/败）才开始拉服务表 —— 串行，不并发。
                        //   这正是治「服务表空 → 关车窗丢失」的那一刀。
                        kickDiscovery(gatt, "MTU 已回调 status=$status")
                    }

                    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            finishOnce(Result.failure(Exception("GATT 服务发现失败: $status")))
                            return
                        }
                        logServices(gatt)

                        val ch = pickChannels(gatt)
                        if (ch == null) {
                            val svcN = try { gatt.services?.size ?: 0 } catch (_: Throwable) { 0 }
                            // ★★★ 3.16.68（测试车 01:32:48）：服务表**为空** = 车机 ATT 表还没编织好
                            //   （刚被闹钟/CDM 唤醒）。这时**不重连**，就在这条 GATT 上原地再拉一次 ——
                            //   复用同一条会话 ⇒ 零新增连接、不碰扫描配额、不打断常连探针的让路时序。
                            if (svcN == 0 && discRetry < DISC_RETRY_MAX) {
                                discRetry++
                                writeDiag("⚠ 服务表为空（0 个服务）→ ${DISC_RETRY_DELAY_MS}ms 后" +
                                    "原地重拉第 $discRetry/$DISC_RETRY_MAX 次（同一条连接，不重连）")
                                handler.postDelayed({
                                    try {
                                        gatt.discoverServices()
                                    } catch (t: Throwable) {
                                        writeDiag("⚠ 重拉 discoverServices 异常：${t.javaClass.simpleName}")
                                    }
                                }, DISC_RETRY_DELAY_MS)
                                return
                            }
                            writeDiag(
                                if (svcN == 0)
                                    "✗ 服务表为空（0 个服务），原地重拉 $DISC_RETRY_MAX 次仍未拿到 → 本帧放弃"
                                else
                                    "✗ 服务表有 $svcN 个服务，但没有可用车控通道（UUID 不匹配，重连无用）"
                            )
                            finishOnce(Result.failure(Exception("未找到匹配的比亚迪车控通道（已打印全部 UUID）")))
                            return
                        }
                        sendChar = ch.send
                        recvChar = ch.recv

                        if (recvChar != null) {
                            val okNotify = gatt.setCharacteristicNotification(recvChar, true)
                            writeDiag(">> setCharacteristicNotification: $okNotify")
                            val desc = recvChar!!.getDescriptor(CLIENT_CONFIG_UUID)
                            if (desc != null) {
                                desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                writeDiag(">> 写 2902 描述符以使能 notify ...")
                                val okDesc = gatt.writeDescriptor(desc)
                                writeDiag(">> writeDescriptor 提交结果: $okDesc")
                                if (!okDesc) {
                                    writeDiag("⚠ writeDescriptor 提交失败，延迟 300ms 直接发握手")
                                    handler.postDelayed({ startAuth(gatt) }, 300)
                                }
                            } else {
                                writeDiag("recv 特征无 2902 描述符，延迟 300ms 直接发握手")
                                handler.postDelayed({ startAuth(gatt) }, 300)
                            }
                        } else {
                            writeDiag("无 notify 特征，直接发握手")
                            startAuth(gatt)
                        }
                    }

                    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                        writeDiag("<< 2902 描述符写入结果 status=$status —— 开始握手")
                        startAuth(gatt)
                    }

                    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                        // ★ 3.9.48：队列改由 pumpQueue 内的 postDelayed 驱动。
                        //   NO_RESPONSE 模式下该回调不一定来，若在此再推进会与定时器竞争 → 重复发送。
                        if (status != BluetoothGatt.GATT_SUCCESS) writeDiag("   ⚠ onCharacteristicWrite status=$status")
                    }

                    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                        val data = characteristic.value ?: return
                        writeDiag("<< 收到 Notify 原始数据 ${data.size}B: " + data.joinToString("") { "%02x".format(it) })

                        // ★ 3.16.x：下行帧一律先过帧重组器（20B → [so 校验 crc8] → 16B payload），
                        //   再整块交回官方 so 解析；软件侧不再按字节偏移手写解析。
                        val payloads = frameAssembler.feed(data)

                        // ① 认证期间：payload 整块喂认证会话（帧序/时序由 BleAuthSession 驱动）
                        val sinkNow = authRxSink
                        if (sinkNow != null) {
                            for (p in payloads) {
                                writeDiag("   → payload16 " + p.joinToString("") { "%02x".format(it) })
                                sinkNow(p)
                            }
                            return
                        }

                        // ② 控制阶段：官方 so 判响应类型 → 按类型取字段（不再手写偏移）
                        for (pl in payloads) {
                            writeDiag("   → payload16 " + pl.joinToString("") { "%02x".format(it) })
                            val type = respTypeOf(pl)

                            // 控车指令响应：指令回显 / 结果码 / 门位图 全部由 so 解析
                            if (type == CODE_CTRL_CMD) {
                                val echo = soByte { BtJniUtils.parseCmdType(pl) }
                                val result = soByte { BtJniUtils.parseCtrlCmdResult(pl) }
                                val doors = soByte { BtJniUtils.parseDoorStates(pl) } and 0x3F
                                writeDiag("   · 控车响应 0x24：回显=0x%02x 结果=%d 门位=0x%02x".format(echo, result, doors))
                                if (!ctrlSent) {
                                    writeDiag("   · 结果帧但本会话尚未发出控制帧 → 仅记录（上一步残留/订阅重放）")
                                } else if (echo != (cmdCode and 0xFF)) {
                                    writeDiag("   · 回显 0x%02x ≠ 本次动作 0x%02x → 忽略（防串帧）".format(echo, cmdCode and 0xFF))
                                } else if (result == 1) {
                                    gotConfirm = true
                                    isHandshakeDone = true
                                    handler.removeCallbacks(timeoutRunnable)
                                    // ★★★ 3.16.56：**不再立即断开** —— result=1 只是「车机受理」，
                                    //   车身控制器还没执行完。保活 CTRL_HOLD_MS 再 finishOnce，
                                    //   否则执行途中抽掉链路 ⇒ 车机回执成功但车不动（见 CTRL_HOLD_MS 注释）。
                                    if (!exitHoldScheduled) {
                                        exitHoldScheduled = true
                                        val okText = ctrlOkText(echo, doors)
                                        writeDiag(
                                            "   · 已拿到执行结果（回显=0x%02x 结果=1）→ 保持连接 %dms 再断开（让车机把指令下发完）"
                                                .format(echo, CTRL_HOLD_MS)
                                        )
                                        handler.postDelayed({ finishOnce(Result.success(okText)) }, CTRL_HOLD_MS)
                                    } else {
                                        writeDiag("   · 重复的执行结果帧（回显=0x%02x）→ 已在等待收尾，忽略".format(echo))
                                    }
                                    return
                                } else {
                                    finishOnce(Result.failure(Exception(ctrlFailText(result, doors))))
                                    return
                                }
                                continue
                            }

                            // 车况状态：解进 CarConditionStatus（供车况复核 / 日志）
                            // ★★★ 3.16.88（A 方案）：**不再丢弃** —— 交回直连单例统一落库，
                            //   界面/门控/自动复核对「手动操作后的车况」与长连接一视同仁。
                            //   只认控制帧**写出之后**的帧：订阅使能瞬间车机常会先补推一帧旧状态，
                            //   那帧若被当成"执行后的真值"，会让自动复核把成功判成失败再补发一次。
                            if (type == CODE_CAR_CONDITION) {
                                val st = CarConditionStatus()
                                val ok = try { BtJniUtils.parseCarConditionStatus(st, pl) } catch (_: Throwable) { false }
                                if (ok) {
                                    writeDiag("   · 车况状态：${st.toChineseSummary()}")
                                    val nowMs = System.currentTimeMillis()
                                    if (ctrlSentAt > 0L && nowMs >= ctrlSentAt) {
                                        BleDirectSession.ingestCarCondition(pl)
                                        writeDiag("   · 车况帧已落库（控车后 +${nowMs - ctrlSentAt}ms）")
                                    } else {
                                        writeDiag("   · 车况帧早于本次控制帧 → 只记录不落库（防旧状态误判复核）")
                                    }
                                } else writeDiag("   · 车况状态帧解析失败（so 返回 false）")
                                continue
                            }

                            writeDiag("   · 下行帧 type=0x%02x（本会话不关心，已记录）".format(type))
                        }
                    }
                }, BluetoothDevice.TRANSPORT_LE)
            } catch (t: Throwable) {
                handler.removeCallbacks(timeoutRunnable)
                finishOnce(Result.failure(t))
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 老钥匙（legacy）控车链路 —— 与 DK 路径同一套：帧全部由 so 生成、
    //   原样整条写出；车端下行帧先过帧重组器（20B → crc8 校验 → 16B payload），
    //   再整块喂回 so 解析。软件侧不造帧、不切帧、不改字节、不重算校验。
    //
    //   序列（BleAuthSession 老钥匙链）：
    //     唤醒① → 唤醒② → 400ms → 版本帧 → [parseVersion==1] → 200ms → KA 帧
    //     → [parseG2/parseVerifyCode + checkIkeyValid==1 + setSocG2] → 180ms
    //     → UserId 帧 → 180ms → Pwd 帧 → [isUserInfoAuthPass==1]
    //     → 控制帧（so: getCmdCtrlCode → createCtrlCmdFrameLocal）→ 等执行结果
    // ══════════════════════════════════════════════════════════════════════════
    @SuppressLint("MissingPermission")
    private suspend fun executeLegacyLocked(targetMac: String, cmdCode: Int): Result<String> =
        legacyRunLocked(targetMac, cmdCode, sendControl = true)

    /** 只跑握手、不发控制帧 —— 供「发现疑似车钥匙」的密码学验证用。 */
    private suspend fun legacyHandshakeLocked(targetMac: String): Result<Boolean> =
        if (legacyRunLocked(targetMac, 0, sendControl = false).isSuccess) Result.success(true)
        else Result.failure(Exception("蓝牙握手未通过"))

    @SuppressLint("MissingPermission")
    private suspend fun legacyRunLocked(targetMac: String, cmdCode: Int, sendControl: Boolean): Result<String> =
        withContext(Dispatchers.IO) {
            val loginC = LegacyBleFrames.resolveLoginCandidates()
                ?: return@withContext Result.failure(Exception("本机没有蓝牙钥匙材料（未扫码授权，也没手填账号密码），蓝牙链路不可用"))
            val uidCands = loginC.first
            val pwd14 = loginC.second
            val pwdHex = LegacyBleFrames.hexOf(pwd14)
            val adapter = bluetoothAdapter ?: return@withContext Result.failure(Exception("蓝牙不可用"))
            if (!adapter.isEnabled) return@withContext Result.failure(Exception("手机蓝牙未开启"))
            if (targetMac.isEmpty()) return@withContext Result.failure(Exception("未配置目标车机蓝牙 MAC 地址"))

            writeDiag("═══ 老钥匙蓝牙链路（纯 so）═══")
            writeDiag("   · uid 候选（${uidCands.size} 个，认证被拒自动换）= ${uidCands.joinToString(" | ")}")
            writeDiag("   · pwd=${pwdHex.take(8)}…（${pwd14.size}B / hex ${pwdHex.length}）")

            var lastDetail = "未执行"
            uidCands.forEachIndexed { idx, uid11 ->
                if (idx > 0) writeDiag("   · 换 uid 候选 #${idx + 1}/${uidCands.size} = $uid11 重新握手")
                val r = legacyAttemptOnce(adapter, targetMac, cmdCode, sendControl, uid11, pwdHex, pwd14)
                if (r.isSuccess) return@withContext r
                lastDetail = r.exceptionOrNull()?.message ?: "未知"
                writeDiag("   ✗ uid=$uid11 本轮失败：$lastDetail")
            }
            // ★★★ 3.16.13（用户 2026-10-16「部分用户扫码无法使用蓝牙」）：
            //   所有 uid 候选都被车机**明确拒掉**（认证帧 code=40/41、isUserInfoAuthPass=0）
            //   —— 这是「凭据不被车机认可」，不是链路故障。典型人群 = **授权账户**
            //   （非车主本人账号：云端挖到的手机号/密码与车机认的车主号对不上，见日志
            //    90AB96D4ED2D / EFC8E2977A6E 的 code=40）。
            //   这类用户**唯一有效出路 = 扫码授权**（扫码下发的 shared_bt_phone / shared_bt_password
            //   才是车机认的那一份）。所以把失败文案写成**可执行的下一步**，并带「重新扫码」
            //   这个关键词 —— 前端 onBle 命中它会自动弹出扫码窗，用户不用自己去账户页翻入口。
            val authRejected = lastDetail.contains("isUserInfoAuthPass") ||
                lastDetail.contains("认证") ||
                Regex("code=4[01]").containsMatchIn(lastDetail) ||
                lastDetail.contains("凭据")
            return@withContext Result.failure(
                Exception(
                    if (authRejected)
                        "老钥匙蓝牙链路失败：车机拒绝了本机凭据（uid/密码不被认可，常见于「授权账号」）" +
                            " —— 请点「扫码授权钥匙」重新扫码授权（授权账号请让**车主本人**用他的比亚迪账号扫）"
                    else "老钥匙蓝牙链路失败：$lastDetail"
                )
            )
        }

    /**
     * 老钥匙单轮握手 + 控车（一条 GATT 会话）。全部帧由 so 生成、原样写出。
     */
    @SuppressLint("MissingPermission")
    private suspend fun legacyAttemptOnce(
        adapter: BluetoothAdapter,
        targetMac: String,
        cmdCode: Int,
        sendControl: Boolean,
        uid11: String,
        pwdHex: String,
        pwd14: ByteArray,
    ): Result<String> = suspendCancellableCoroutine { cont ->
        val h = Handler(Looper.getMainLooper())
        val timeoutMs = 15000L
        var gatt: BluetoothGatt? = null
        var resumed = false
        var session: BleAuthSession? = null
        var rxSink: ((ByteArray) -> Unit)? = null
        val assembler = BleFrameAssembler()
        var writeCh: BluetoothGattCharacteristic? = null
        var writing = false
        var ctrlSent = false
        // ★ 3.16.88：控制帧写出时刻（只认这之后的 0x3D）
        var ctrlSentAt = 0L
        // ★ 3.16.56：与主通道同源 —— 拿到 result=1 后保活 CTRL_HOLD_MS 再收尾，
        //   避免「车机受理了但还没下发到车身控制器」就被断链打断。
        var gotConfirmL = false
        var exitHoldScheduledL = false
        // ★ 3.16.20：老钥匙控制帧序号（照 3.14.163 `var ctrlSeq = 1`）——
        //   原厂库造不出帧时的纯软件降级分支要用它。
        var ctrlSeq = 1
        val writeQueue = ArrayDeque<Pair<ByteArray, String>>()

        fun fin(r: Result<String>) {
            if (resumed) return
            resumed = true
            try { session?.cancel() } catch (_: Throwable) {}
            try { h.removeCallbacksAndMessages(null) } catch (_: Throwable) {}
            try { gatt?.disconnect() } catch (_: Throwable) {}
            try { gatt?.close() } catch (_: Throwable) {}
            cont.resume(r)
        }

        /** 写一笔等 40ms 再写下一笔（NO_RESPONSE 不保证回调；官方相邻帧间隔 <1ms，40ms 是安全余量）。 */
        fun pumpWrites() {
            if (resumed || writing) return
            val g = gatt ?: return
            val c = writeCh ?: return
            val job = writeQueue.removeFirstOrNull() ?: return
            writing = true
            val (fr, tag) = job
            val ok = try {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                c.value = fr
                g.writeCharacteristic(c)
            } catch (t: Throwable) {
                writeDiag("   ⚠ 写帧异常：${t.javaClass.simpleName}: ${t.message}")
                false
            }
            writeDiag(">> $tag ${fr.size}B ${LegacyBleFrames.hexOf(fr)}" + if (!ok) " ⚠write=false" else "")
            h.postDelayed({ if (!resumed) { writing = false; pumpWrites() } }, 40)
        }

        fun wr(fr: ByteArray, tag: String) {
            writeQueue.addLast(fr to tag)
            pumpWrites()
        }

        /**
         * ★★★ 3.16.20（照 3.14.163 的 3.14.161「决定性修复」原样搬回）：
         *   触发 = 用户 2026-10-16 实机截图
         *   「解锁失败：老钥匙蓝牙链路失败：so 未产出控制帧（functionId=0x05）」
         *   + 「你复制一条完整的老用户扫码路有这么难吗？」
         *
         *   §真因§ 老钥匙（legacy）本机**没有 dk**，而控制帧原先只走
         *     `getCmdCtrlCode → createCtrlCmdFrameLocal` —— 那是 **DK 本地物料**路径，
         *     so 里没 dk 时直接返回空 ⇒ 报「so 未产出控制帧」，老用户永远控不了车。
         *
         *   §正确顺序§（3.14.163 真机验证过的那条）：
         *     ① 原厂库加密（**带 uid11**）：`createCtrlCmdFrameWithUserInfo(cmdCode, uid11, pwdHex)`
         *        → 形态 20B / `5B B5 … F5 FA`。这正是官方 BydBle 扫码(watch)路径的最高优先分支
         *        `byNativeKey.buildLegacyControlFrame(cmd, bleWatchUserId, bleWatchPwd)`。
         *     ② 降级：纯软件 `LegacyBleFrames.ctrlFrameCrc(cmdCode, ctrlSeq, uid11, pwd14)`
         *        ⚠ 明文版车机实测**零响应**（不认），只保证「不发崩」并留下日志证据。
         */
        fun sendCtrl() {
            if (ctrlSent) return
            val fr: ByteArray? = try {
                BtJniUtils.createCtrlCmdFrameWithUserInfo(cmdCode.toByte(), uid11, pwdHex)
            } catch (t: Throwable) {
                writeDiag("   ⚠ 控制帧(原厂库) 异常：${t.javaClass.simpleName}: ${t.message}")
                null
            }
            val shaped = fr != null && fr.size == 20 &&
                fr[0] == 0x5B.toByte() && fr[1] == 0xB5.toByte() &&
                fr[18] == 0xF5.toByte() && fr[19] == 0xFA.toByte()
            val use: ByteArray
            if (shaped) {
                use = fr!!
                writeDiag("   · 控制帧(原厂库加密 cmd=0x%02x) ${use.size}B: ".format(cmdCode) + LegacyBleFrames.hexOf(use))
            } else {
                writeDiag(
                    "   ⚠ 原厂控制帧造不出（uid=$uid11 pwdHex=${pwdHex.length}字符 → 产出 ${fr?.size ?: -1}B）" +
                        " → 回落纯软件明文版（车机实测不认，仅保底不发崩）"
                )
                use = LegacyBleFrames.ctrlFrameCrc(cmdCode, ctrlSeq, uid11, pwd14)
            }
            if (use.isEmpty()) {
                fin(Result.failure(Exception("控制帧生成失败（uid=$uid11；原厂库与软件版均产出空帧）")))
                return
            }
            ctrlSeq++
            ctrlSent = true
            ctrlSentAt = System.currentTimeMillis()
            wr(use, "控制帧(0x%02x)".format(cmdCode))
            // 控制帧发出后 3s 未回执行结果 → 尽快收工回落云端
            // （措辞中性，保留「未回执行结果」关键字供 tolerantNoAck 判定）
            h.postDelayed({
                if (!resumed) fin(Result.failure(Exception("指令已发出，车机未回执行结果(0x24xx)，已等 3s —— 请确认车辆状态")))
            }, 3000)
        }

        fun startAuth(g: BluetoothGatt) {
            val io = object : BleAuthIo {
                override fun write(frame: ByteArray) { wr(frame, "认证帧(so)") }
                override fun attachRx(listener: (ByteArray) -> Unit) { rxSink = listener }
                override fun detachRx() { rxSink = null }
            }
            val sess = BleAuthSession(
                io, h,
                { writeDiag("   · $it") },
                { ok, detail ->
                    if (ok) {
                        writeDiag("   ✓✓ 蓝牙握手通过（$detail）")
                        if (sendControl) h.postDelayed({ sendCtrl() }, 30)
                        else fin(Result.success("握手通过"))
                    } else {
                        fin(Result.failure(Exception("蓝牙握手未通过：$detail")))
                    }
                }
            )
            session = sess
            sess.start(null, null, null, null, uid11, pwdHex)
        }

        val timeoutRunnable = Runnable {
            // ★ 3.16.56：已拿到执行结果、正在保活收尾时超时不算失败（结果已经拿到了）
            if (gotConfirmL) {
                writeDiag("   · 链路超时触发，但执行结果已拿到 → 按成功收尾")
                fin(Result.success("车机执行成功（已收到执行回显，保活超时兜底收尾）"))
            } else {
                fin(Result.failure(Exception("蓝牙链路超时（${timeoutMs / 1000}s）")))
            }
        }
        h.postDelayed(timeoutRunnable, timeoutMs)

        try {
            val dev = adapter.getRemoteDevice(targetMac)
            gatt = dev.connectGatt(context, false, object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        writeDiag("已连接车机 GATT：${g.device.address}")
                        g.discoverServices()
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        writeDiag("车机 GATT 断开 (status=$status)")
                        // ★ 3.16.56：已拿到执行结果后再断开 = 正常收尾（同主通道）
                        if (gotConfirmL) {
                            writeDiag("   · 保活期间车机主动断开 → 按成功收尾（执行结果已拿到）")
                            fin(Result.success("车机执行成功（已收到执行回显，车机随后断开连接）"))
                        } else {
                            fin(Result.failure(Exception("连接断开（蓝牙链路）")))
                        }
                    }
                }

                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        fin(Result.failure(Exception("服务发现失败：$status")))
                        return
                    }
                    logServices(g)
                    val ch = pickChannels(g)
                    if (ch == null) {
                        fin(Result.failure(Exception("无匹配车控通道（蓝牙链路）")))
                        return
                    }
                    writeCh = ch.send
                    val r = ch.recv
                    if (r == null) {
                        writeDiag("   · 无 notify 特征，直接开始握手")
                        startAuth(g)
                        return
                    }
                    g.setCharacteristicNotification(r, true)
                    val desc = r.getDescriptor(CLIENT_CONFIG_UUID)
                    if (desc == null) {
                        writeDiag("   · recv 无 2902，直接开始握手")
                        startAuth(g)
                    } else {
                        desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        writeDiag(">> 写 2902 描述符以使能 notify ...")
                        g.writeDescriptor(desc)
                    }
                }

                override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                    writeDiag("<< 2902 写入结果 status=$status —— 开始握手")
                    startAuth(g)
                }

                override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                    val d = characteristic.value ?: return
                    writeDiag("<< 车机下行 ${d.size}B ${LegacyBleFrames.hexOf(d)}")

                    // ★ 3.16.x：下行帧先过帧重组器（20B → [so 校验 crc8] → 16B payload），
                    //   再整块交回官方 so 解析；软件侧不再手写切帧/偏移。
                    val payloads = assembler.feed(d)

                    // ① 认证期间：payload 整块喂认证会话
                    val sink = rxSink
                    if (sink != null) {
                        for (p in payloads) sink(p)
                        return
                    }

                    // ② 控制阶段：官方 so 判响应类型 → 按类型取字段
                    for (pl in payloads) {
                        val type = respTypeOf(pl)

                        if (type == CODE_CTRL_CMD) {
                            if (!ctrlSent) continue
                            val echo = soByte { BtJniUtils.parseCmdType(pl) }
                            val result = soByte { BtJniUtils.parseCtrlCmdResult(pl) }
                            val doors = soByte { BtJniUtils.parseDoorStates(pl) } and 0x3F
                            writeDiag("   · 控车响应 0x24：回显=0x%02x 结果=%d 门位=0x%02x".format(echo, result, doors))
                            if (echo != (cmdCode and 0xFF)) {
                                writeDiag("   · 回显 0x%02x ≠ 本次动作 0x%02x → 忽略".format(echo, cmdCode and 0xFF))
                                continue
                            }
                            if (result == 1) {
                                gotConfirmL = true
                                // ★ 3.16.56：受理≠执行完成 —— 保活 CTRL_HOLD_MS 再断开
                                if (!exitHoldScheduledL) {
                                    exitHoldScheduledL = true
                                    val okText = ctrlOkText(echo, doors)
                                    writeDiag(
                                        "   · 已拿到执行结果（回显=0x%02x 结果=1）→ 保持连接 %dms 再断开（让车机把指令下发完）"
                                            .format(echo, CTRL_HOLD_MS)
                                    )
                                    h.postDelayed({ fin(Result.success(okText)) }, CTRL_HOLD_MS)
                                } else {
                                    writeDiag("   · 重复的执行结果帧（回显=0x%02x）→ 已在等待收尾，忽略".format(echo))
                                }
                            } else fin(Result.failure(Exception(ctrlFailText(result, doors))))
                            return
                        }

                        if (type == CODE_CAR_CONDITION) {
                            val st = CarConditionStatus()
                            val ok = try { BtJniUtils.parseCarConditionStatus(st, pl) } catch (_: Throwable) { false }
                            if (ok) {
                                writeDiag("   · 车况状态：${st.toChineseSummary()}")
                                // ★ 3.16.88（A 方案）：同 DK 路径 —— 只落「控制帧之后」的帧
                                val nowMs = System.currentTimeMillis()
                                if (ctrlSentAt > 0L && nowMs >= ctrlSentAt) {
                                    BleDirectSession.ingestCarCondition(pl)
                                    writeDiag("   · 车况帧已落库（控车后 +${nowMs - ctrlSentAt}ms）")
                                } else {
                                    writeDiag("   · 车况帧早于本次控制帧 → 只记录不落库（防旧状态误判复核）")
                                }
                            }
                            continue
                        }
                    }
                }
            }, BluetoothDevice.TRANSPORT_LE)
        } catch (t: Throwable) {
            fin(Result.failure(t))
        }
    }

}

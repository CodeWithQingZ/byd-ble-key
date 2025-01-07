package com.qinl.car.pub.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils
import com.byd.ble.channel.param.BtcBlueToothKeyStatInfo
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
 * 握手时序（对齐手表 app / libJniBtLib.so 真实协议）：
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
        //   其中 WakeUp 两遍都不应答、各要等满 FRAME_WAIT_MS(3s)，最坏 18s；
        //   之后还有 AppRnd(最多两遍) → AuthKa → authResult → 控制帧。
        private const val TIMEOUT_MS = 45000L

        /** ★ 3.8.1：候选帧枚举 / 前置序列里，每一帧最多等多久（没响应就推进到下一帧） */
        private const val FRAME_WAIT_MS = 3000L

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
            Log.i(TAG, "车控码白名单 = 标定5码 + 官方so码(" + a.size + " 个)" +
                (if (a.isEmpty()) "" else "：" + a.joinToString(" ") { "0x%02x".format(it) }))
            return a
        }

        /** 该车控码是否允许下发（标定码 ∪ 官方 so 码）。 */
        fun isSupportedCtrlCode(code: Int): Boolean {
            if (CALIBRATED_CODES.contains(code)) return true
            return nativeCtrlCodes().contains(code)
        }

        /** 白名单快照（诊断用）。 */
        fun supportedCtrlCodes(): IntArray =
            (CALIBRATED_CODES.toSet() + nativeCtrlCodes().toSet()).toIntArray()

        private val CLIENT_CONFIG_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /**
         * ★ 比亚迪第三代 BLE 数字钥匙（"BYD BLE3"）车机广播特征（公开实测，非敏感信息）：
         *   - 设备名          : "BYD BLE3"
         *   - 广播 Service UUID: 42594420-4155-544F-E0A9-E50E24DCCA9E
         *                        （前 8 字节 = ASCII "BYD AUTO" 42 59 44 20 41 55 54 4F）
         *   - 厂商数据 ID     : 0x3494（比亚迪私有 Company ID）
         *
         * ★ 这就是"手表 app 扫描为什么合理"的核心：它按此**精确过滤**发现车机，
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
        //   buildUpFrame() 拼的是 a5 5a（车机格式），已弃用，禁止再用于发送。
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

        /**
         * 手工拼一帧上行帧（机→车）。
         * @param cmdByte0 命令字第1字节（大端序如 0x22，写在 [2]）
         * @param cmdByte1 命令字第2字节（大端序如 0x01，写在 [3]）
         * @param flag 帧标志字节 [4]（0x01 有数据 / 0x00 空 / 0x60 状态）
         * @param body 负载，写入 [5..15]（最多11字节，不足补 0xff）
         */
        private fun buildUpFrame(cmdByte0: Int, cmdByte1: Int, flag: Int, body: ByteArray): ByteArray {
            val f = ByteArray(20)
            f[0] = 0xa5.toByte(); f[1] = 0x5a.toByte()
            f[2] = cmdByte0.toByte(); f[3] = cmdByte1.toByte()
            f[4] = flag.toByte()
            for (i in 5..15) f[i] = if (i - 5 < body.size) body[i - 5] else 0x00.toByte()
            val cmdKey = ((cmdByte0 and 0xff) shl 8) or (cmdByte1 and 0xff)
            f[16] = b16For(cmdKey).toByte()
            f[17] = crc8(f, 17).toByte()
            f[18] = 0xf5.toByte(); f[19] = 0xfa.toByte()
            return f
        }

        /** 设备身份帧 2201 的恒定负载（抓包：c68c5319dfa66c32f8bf85，本车已激活钥匙身份） */
        private val DEVICE_IDENTITY = byteArrayOf(
            0xc6.toByte(), 0x8c.toByte(), 0x53.toByte(), 0x19.toByte(), 0xdf.toByte(),
            0xa6.toByte(), 0x6c.toByte(), 0x32.toByte(), 0xf8.toByte(), 0xbf.toByte(), 0x85.toByte()
        )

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
         * ★★★ 3.15.87（用户：「多车场景扫描慢一定要解决」）—— **按「真身」做硬件过滤**。
         *
         * 背景：随机地址车型（BLE3 等）广播地址每次会话都变，**不能用 MAC filter**，
         *   只能挂比亚迪通用 Service-UUID filter ⇒ 车多场景把附近**所有**比亚迪车都收进来，
         *   再靠 onScanResult 逐条按真身排他 ⇒ 慢。
         *
         * 解法：比亚迪车机把 6 字节「真身 MAC」写进广播的厂商数据（实测 raw=…07FF D3 54 DA 57 FA AD）：
         *   · Android 把厂商数据拆成 companyId（前 2 字节小端，如 D3 54 → 0x54D3）+ payload（后 4 字节）。
         *   · `setManufacturerData(companyId, payload, mask)` 即可在**芯片/栈层**精确匹配「厂商数据=我的真身」，
         *     命中即回调、入口就干净（不再收别的比亚迪车），随机地址车型也能享受 MAC 过滤同款效果。
         *
         * @param identityMac 6 字节「真身」MAC（如 02:00:00:00:00:28，来自 BLE_CAR_IDENTITY）。
         * @return 构造好的 ScanFilter；真身非法/不完整时返回 null（调用方回落 UUID 过滤）。
         */
        fun buildIdentityFilter(identityMac: String): android.bluetooth.le.ScanFilter? {
            val b = try {
                identityMac.split(':').map { it.trim().toInt(16) }
            } catch (_: Throwable) { return null }
            if (b.size != 6 || b.any { it < 0 || it > 255 }) return null
            // companyId = 前 2 字节小端（与 mfrIdentityMac 的还原方向一致）
            val companyId = b[0] or (b[1] shl 8)
            // payload = 后 4 字节，mask 全 FF（精确匹配整段真身）
            val payload = byteArrayOf(b[2].toByte(), b[3].toByte(), b[4].toByte(), b[5].toByte())
            val mask = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
            return try {
                android.bluetooth.le.ScanFilter.Builder()
                    .setManufacturerData(companyId, payload, mask)
                    .build()
            } catch (_: Throwable) { null }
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
        // ★ 3.14.79：老钥匙模式下，「握手验证」就用老钥匙握手本身 ——
        //   车机回 0x21 E2 01（认证通过）即密码学证明"这确实是我的车"，与认车语义完全一致。
        // ★★★ 3.14.91（2026-10-02 实机日志定位）：这里原来是 `.ifEmpty { "legacy" }` 且**没有**
        //   车端协议族兜底 ⇒ `BLE_PROTO_MODE` 全项目零写入（恒为空）时，认车**永远**走 legacy。
        //   而车是 DK（authBluetoothProtocol=1）⇒ 03:27 起 25 次 `模式=legacy`，认车这一关全废。
        //   改为与控车路径**共用** CredentialManager.wantsDk() 同一判据。
        val protoMode = CredentialManager.get(CredentialManager.BLE_PROTO_MODE).trim()
        val carProtoForHandshake = CredentialManager.get(CredentialManager.BLE_AUTH_PROTO).trim()
        // ★★★ 3.14.129（用户 2026-10-04 定案）：**只有「明确是老钥匙车」才走 legacy**
        //   （判据见 CredentialManager.explicitlyLegacy）。
        //   旧条件 `!wantsDk()` 在车端协议**未知**时也为 true ⇒ 对 **DK 车**误走 legacy 握手
        //   ⇒ setBluetoothVersion(1) 污染车机会话 ⇒ 此后 DK 认证帧(2bd8)全被拒。
        //   实机：19:16 一次误握手 ⇒ 19:17 起认证 40 次 0 成功，**重启 App 无效**，须重扫码恢复。
        //   协议未知 → 不走 legacy，落到 DK 路径（干净失败，不污染）。
        val goLegacy = CredentialManager.explicitlyLegacy()
        if (!goLegacy) {
            writeDiag("──── 握手验证：改走备用通道（车端协议=${carProtoForHandshake.ifEmpty { "(未知)" }}）────")
        }
        if (goLegacy && LegacyBleFrames.resolveLogin(context) != null) {
            writeDiag("──── 握手验证：蓝牙密钥握手（模式=${if (protoMode.isBlank()) "auto" else "已设置"}" +
                "，车端协议=${carProtoForHandshake.ifEmpty { "(未知)" }}）────")
            return@withContext legacyHandshakeLocked(targetMac)
        }
        val adapter = bluetoothAdapter ?: return@withContext Result.failure(Exception("蓝牙不可用"))
        if (!adapter.isEnabled) return@withContext Result.failure(Exception("蓝牙未开启"))

        return@withContext suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            var isResumed = false
            var testGatt: BluetoothGatt? = null
            var sChar: BluetoothGattCharacteristic? = null
            var rChar: BluetoothGattCharacteristic? = null
            // ★★★ 3.8.5：自检路径与解锁路径**共用同一个前置序列驱动器**，
            //   保证两条路子不会再出现"只改一半"的分叉（3.8.3 就吃过这个亏）。
            // ★ 3.8.6：前置序列已全部移除（官方流程就是"连接后第一步发 AppRnd"）

            fun finish(res: Result<Boolean>) {
                if (!isResumed) {
                    isResumed = true
                    try {
                        testGatt?.disconnect()
                        testGatt?.close()
                    } catch (_: Exception) {}
                    continuation.resume(res)
                }
            }

            val timeoutRunnable = Runnable {
                finish(Result.failure(Exception("车机握手无应答(${TIMEOUT_MS / 1000}s超时)——请检查：车机是否已通电/人是否在车旁/2902 notify 是否使能。诊断已保存到日志。")))
            }
            handler.postDelayed(timeoutRunnable, TIMEOUT_MS)

            /**
             * 按 3.8.1 枚举的方式写帧：**每次都显式指定 writeType**。
             * 注意 WRITE_TYPE_NO_RESPONSE 会"粘"在特征对象上，不重设就会污染后续写入。
             */
            fun writeFrame(frame: ByteArray, noResponse: Boolean) {
                val sc = sChar ?: return
                sc.writeType = if (noResponse) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                               else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                sc.value = frame
                val ok = testGatt?.writeCharacteristic(sc) ?: false
                if (!ok) writeDiag("     ⚠ writeCharacteristic 返回 false（上一笔 GATT 操作还没完成？）")
            }

            /**
             * ★★★ 3.8.7：把一段字节按 a55a…f5fa 帧边界切成独立的 BLE 写。
             *   抓包证实：官方对**每一个命令帧单独 writeCharacteristic**（2201/2bd8/2ad6 各一条 20B 写），
             *   而不是把整串一次性 write。若 createAppRndFrame() 返回多帧，必须切开逐帧发。
             */
            fun splitFrames(buf: ByteArray): List<ByteArray> {
                val out = ArrayList<ByteArray>()
                var i = 0
                while (i + 1 < buf.size) {
                    // 找帧头 a5 5a
                    if (buf[i] == 0xa5.toByte() && buf[i + 1] == 0x5a.toByte()) {
                        // 找帧尾 f5 fa
                        var e = i + 2
                        var end = -1
                        while (e + 1 < buf.size) {
                            if (buf[e] == 0xf5.toByte() && buf[e + 1] == 0xfa.toByte()) { end = e + 2; break }
                            e++
                        }
                        if (end > 0) { out.add(buf.copyOfRange(i, end)); i = end; continue }
                    }
                    i++
                }
                if (out.isEmpty() && buf.isNotEmpty()) out.add(buf) // 找不到帧边界就整段发
                return out
            }

            /**
             * ★ 3.9.37（2026-09-23）：AppRnd 帧 [11] 受理开关修正。
             *
             * 对 4 个 btsnoop 全量反证，零反例：
             *   [11]=0x40 → 车机 a55a2ad6 flag=00、body 全 ff（拒绝），17/17
             *   [11]=0x00 → 车机 a55a2ad6 flag=01 + 8B 有效随机数（受理），24/24
             * so 的 createAppRndFrame() 固定吐 0x40 —— 这就是历次失败的唯一根因。
             * btsnoop_hci_260919_131348.log 里自研 App 曾成功 3 次，那 3 次的 [11] 全是 0x00。
             *
             * ⛔ 旧注释「so 会自动把 idx11 设成 0」是错的，已作废 —— 必须手动改写并重算 CRC。
             */
            fun fixAppRndFlag(frame: ByteArray): ByteArray {
                if (frame.size < 20) return frame
                if (frame[0] != 0x5a.toByte() || frame[1] != 0xa5.toByte()) return frame
                if (frame[2] != 0xd6.toByte()) return frame              // 只处理 AppRnd（cmd = d6xx）
                if (frame[11] == 0x00.toByte()) {
                    writeDiag("   ✓ AppRnd[11] 已是 0x00，无需修正")
                    return frame
                }
                writeDiag("   ★ 修正 AppRnd[11] 0x%02x → 0x00，重算校验字节(frame[0:17])".format(frame[11].toInt() and 0xff))
                val f = frame.copyOf()
                f[11] = 0x00
                f[17] = crc8(f, 17).toByte()
                writeDiag("     修正前 ${frame.joinToString("") { "%02x".format(it) }}")
                writeDiag("     修正后 ${f.joinToString("") { "%02x".format(it) }}")
                return f
            }

            fun sendAppRnd(gatt: BluetoothGatt) {
                val sc = sChar
                if (sc == null) {
                    finish(Result.failure(Exception("无可用写特征（车控服务匹配失败）")))
                    return
                }
                val appRnd = try {
                    BtJniUtils.createAppRndFrame(0.toByte())
                } catch (t: Throwable) {
                    finish(Result.failure(Exception("createAppRndFrame 异常: ${t.javaClass.simpleName}: ${t.message}")))
                    return
                }
                if (appRnd == null || appRnd.isEmpty()) {
                    finish(Result.failure(Exception("createAppRndFrame 返回空帧")))
                    return
                }
                writeDiag(">> AppRnd 原始返回 ${appRnd.size} 字节: " + appRnd.joinToString("") { "%02x".format(it) })
                // ★ 按帧边界切开，逐帧独立写 —— 与官方一致
                // ★ 3.9.37：每帧过一遍 [11] 修正（AppRnd 必须 [11]=0x00，否则车机必拒）
                val frames = splitFrames(appRnd).map { fixAppRndFlag(it) }
                writeDiag("   切出 ${frames.size} 帧，逐帧发送：")
                frames.forEachIndexed { idx, fr ->
                    val cmd = if (fr.size >= 4) "%02x%02x".format(fr[2], fr[3]) else "??"
                    writeDiag("     [$idx] cmd=$cmd ${fr.size}B ${fr.joinToString("") { "%02x".format(it) }}")
                    writeFrame(fr, noResponse = false)
                }
            }

            // ★ 3.8.6：前置序列已删除 —— 官方 SDK 注释明确写 createAppRndFrame 是"连接后第一步发出"，
            //   而 3.8.1~3.8.5 实测的三种前置组合（1 帧 / 3 帧 / 3 帧×2 遍）**全部失败**，该方向已证伪。
            //   旧实现（HandshakePreSequence 类）已于 2026-10-09 废弃清理中整块删除
            //   （完整留档见 本地备份 qinl-car-pub-bak-20261009-174243）。

            try {
                val dev = adapter.getRemoteDevice(targetMac)
                // ★ TRANSPORT_LE 强制纯 BLE，绝不调车机免提电话(HFP)
                testGatt = dev.connectGatt(context, false, object : BluetoothGattCallback() {
                    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            writeDiag("已连接车机 GATT: ${gatt.device.address}")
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
                        rChar = ch.recv

                        if (rChar != null) {
                            gatt.setCharacteristicNotification(rChar, true)
                            val desc = rChar!!.getDescriptor(CLIENT_CONFIG_UUID)
                            if (desc != null) {
                                desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                writeDiag(">> 写 2902 描述符以使能 notify ...")
                                gatt.writeDescriptor(desc)
                                // ★ 关键：不在这里发 AppRnd！等 onDescriptorWrite 回调成功后再发
                            } else {
                                writeDiag("recv 特征无 2902 描述符，直接走前置序列")
                                sendAppRnd(gatt)
                            }
                        } else {
                            writeDiag("无 notify 特征，直接走前置序列")
                            sendAppRnd(gatt)
                        }
                    }

                    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                        writeDiag("<< 2902 描述符写入结果 status=$status —— 开始自检前置序列（3.8.1 同款：3 帧×2 遍=6 次写）")
                        // 无论成功与否都尝试（部分车机不严格校验 2902）
                        sendAppRnd(gatt)
                    }

                    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                        val data = characteristic.value ?: return
                        // ★ 3.8.5：前置序列进行中 → 响应先由驱动器消费，不计入业务解析
                        // 3.8.6：不再有前置序列，车机响应直接进业务解析
                        // ★ 3.7.0：补输出缓冲（so 内部是 (in, out) 两个缓冲）+ 先落盘原始帧
                        writeDiag("<< 原始帧 ${data.size}B: " + data.take(64).joinToString("") { "%02x".format(it) } + if (data.size > 64) "…" else "")

                        // ★★★ 2026-09-26 修复（用户报「日志显示握手通过、自动绑定了钥匙，
                        //   但随后解锁没反应」）：
                        //   旧代码对**任何**下行帧都喂 parseVehicleRndFrame，只看 so 回填的
                        //   mCarRandomData 是否非空就判「握手成功」—— 于是
                        //     · 2bd8 / 3d00 这类**不含 vRnd**的帧被喂进去；若 so 返回非空，
                        //       就被误判成"拿到 VehicleRnd"；
                        //     · 更糟的是车机**拒绝**帧（2ad6 data[4]=0x00、数据段全 ff）
                        //       里的 ff ff … 也可能被当随机数回填 → 把「车机拒绝」误报成
                        //       「握手通过」，于是把一个**没有验证成功**的 MAC 绑定下来。
                        //   正解（skill 里的抓包实证：0x40→拒绝 17/17，0x00→受理 24/24）：
                        //   只有 a5 5a **2a d6** 且 data[4]==0x01 才算「受理」，
                        //   此时 data[5..12] 才是有效 vRnd。
                        if (data.size < 5 || data[0] != 0xa5.toByte() || data[1] != 0x5a.toByte()) {
                            writeDiag("   · 非 a55a 下行帧，忽略")
                            return
                        }
                        if (data[2] != 0x2a.toByte() || data[3] != 0xd6.toByte()) {
                            val dcmd0 = "%02x%02x".format(data[2], data[3])
                            val fl = data[4].toInt() and 0xff
                            val hint = when (dcmd0) {
                                "2bd8" -> "（状态帧 flag=%02x —— %s）".format(
                                    fl, if (fl == 0x01) "已进入控车阶段" else "未唤醒/初始化阶段")
                                "3d00" -> "（执行确认帧，握手阶段不需要）"
                                "2201" -> "（身份帧）"
                                "24e5" -> "（认证结果帧）"
                                else -> ""
                            }
                            writeDiag("   · 下行帧 $dcmd0 不是 2ad6 受理帧，不参与握手判定 $hint")
                            return
                        }
                        // ★ 3.9.27：第 1 参改传状态对象 BtcBlueToothKeyStatInfo，第 2 参传帧（去 a55a 头）
                        val accepted = data[4] == 0x01.toByte()
                        val statInfo = BtcBlueToothKeyStatInfo()
                        // ★ 3.9.30：返回类型 byte[] → int（so 返回 w0=1/0 状态码），
                        //   vRnd 从 statInfo.mCarRandomData 读（so 写进对象的字段）。
                        val retCode = BtJniUtils.parseVehicleRndFrame(statInfo, data.copyOfRange(2, minOf(18, data.size)))
                        val carRand = statInfo.mCarRandomData
                        writeDiag("   parse -> ret=$retCode" +
                            "  mCarRandomData=" + (carRand?.take(32)?.joinToString("") { "%02x".format(it) } ?: "null") +
                            "  mKeyState=" + String.format("%02x", statInfo.mKeyState))
                        writeDiag("   " + (if (accepted)
                            "✓ 车机受理 2ad6（data[4]=0x01）"
                        else
                            "✗ 车机**拒绝**了 AppRnd（data[4]=0x00，数据段全 ff）—— 不是本车，或钥匙材料没激活"))
                        val vRnd = carRand
                        // ★★★ 受理 + 有随机数，两个条件都满足才算真握手成功。
                        if (accepted && vRnd != null && vRnd.isNotEmpty()) {
                            writeDiag("<< 收到 VehicleRnd (${vRnd.size} 字节) —— 握手第一步成功！")
                            handler.removeCallbacks(timeoutRunnable)
                            finish(Result.success(true))
                        }
                    }
                }, BluetoothDevice.TRANSPORT_LE)
            } catch (t: Throwable) {
                handler.removeCallbacks(timeoutRunnable)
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
    suspend fun executeSignedCommand(targetMac: String, cmdCode: Int): Result<String> =
        gattMutex.withLock {
            gattBusy = true
            try {
                executeSignedCommandLocked(targetMac, cmdCode)
            } finally {
                gattBusy = false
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
        // ★★★ 3.14.79：**老钥匙（legacy/CRC）链路优先**。
        //   原由（用户 2026-10-01「官方 App 只登录就能蓝牙解锁，为什么我们非走手表」）：
        //   官方 BydAutoKey 3.45.7 的 BLE 控车第 3 条优先路 = `ctrlProtocol==1 && crcReady()`
        //   → `ctrlFrameCrc(cmd, seq, uid11, pwd14)`，**只要手机号+密码**，不要 dk、不要扫码；
        //   其抓包实证（BleGoldenTranscript SES_A）也确实是老钥匙握手
        //   （版本帧 → KA 帧 → UserId 帧 → Pwd 帧 → 认证 0x21E2=01）。
        //   而本机那条 **DK（手表钥匙）路径**依赖的 dk 只有扫码才拿得到，正是死路。
        //   ⇒ 默认走老钥匙；只有显式把 BLE_PROTO_MODE 设成 "dk" 时才回旧路。
        // ★★★ 3.14.88：**按车端上报的协议族自动选路**。
        //   官方 autokey 的判据（BydWatchLogin / BydBle）：
        //     `isOldKeyProtocol(protocol)` ⇒ 0 = 老钥匙（密码认证），非 0 = **新钥匙 / DK**。
        //   我们这台车云端 `bt.state` 里的 `authBluetoothProtocol=1` ⇒ 是 DK 车。
        //   但 3.14.79 起把这条判据丢了，只要"有账号密码"就**永远**走老钥匙 —— 逐条日志证实
        //   `bluetoothSynState=0`(密钥材料未同步到本机) 且 UserId/Pwd 帧车机**零应答**。
        //   ⇒ 车端协议族是 DK 时，必须走 DK 链，否则再怎么调老钥匙都是白费。
        val protoMode = CredentialManager.get(CredentialManager.BLE_PROTO_MODE).trim()
        val carProto = CredentialManager.get(CredentialManager.BLE_AUTH_PROTO).trim()
        val carIsDk = carProto.isNotEmpty() && carProto != "0"
        // ★ 3.14.91：与认车路径共用判据（原来这里是单独一份）。
        // ★★★ 3.14.129：入口从 `!wantsDk()` 改为 `explicitlyLegacy()` —— **协议未知时不再误走 legacy**
        //   （旧条件在协议未知时为 true ⇒ 对 DK 车走 legacy ⇒ setBluetoothVersion(1) 污染车机会话，
        //    后果见认车路径同款注释 / 记忆 qinl-dk-legacy-pollution.md）。
        val goLegacy = CredentialManager.explicitlyLegacy()
        writeDiag("──── 协议选择：车端 authBluetoothProtocol=${carProto.ifEmpty { "(未知)" }} " +
            "⇒ 本次走${if (goLegacy) "标准" else "备用"}密钥（开关=${if (protoMode.isBlank()) "auto" else "已设置"}）；" +
            "车端族=${if (carIsDk) "备用" else "标准"} ────")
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

        // ★ 3.14.5：不再调白盒 so 的 activateBleKey/createAuthenticationFrame ——
        //   认证/车控帧全部改用官方手表端纯软件算法（WatchBleCrypto，照 watchkit §2.6 搬）。
        //   3.14.4 日志证明：so 激活全通（428 字符往返自检过、createAuthenticationFrame 出 20B）
        //   车机仍 2bd8 60 —— 是帧的**算法**不对，不是材料不对。
        writeDiag("──── 认证/车控改用官方手表端纯软件算法（3.14.5）────")
        writeDiag("   · 算法自检: " + (WatchBleCrypto.selfTest() ?: "通过"))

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
            // ★ 3.7.1：握手阶段标记 —— 发出 AuthKa 之前只期待 VehicleRnd，之后才期待 authResult。
            //   3.7.0 实测发现：VehicleRnd 解析失败时，同一帧又被当成 authResult 解析了一次
            //   （日志里同一条 hex 出现两遍），既误导判断也可能误触发流程，故显式分阶段。
            var sentAuthKa = false
            // ★★★ 3.8.5：★实测确认的握手前置序列（3.8.1 成功配方，逐项对齐后照搬）★
            //   3.8.1 枚举实验（同一台车、同一通道、同样的帧字节）：
            //     AppRnd 之前车机先后收到 WakeUp×2 → Version×2 → StatusInquiry×2（共 6 次写入）
            //     → AppRnd 响应 a55a2ad6【01】ff12cd13c79de9ad01ffffffd2f5fa
            //       （标志=01，含 8 字节数据；第二轮同位置为 eccac82b6f7ec59c，
            //        **两轮互不相同** → 确实是车机新生成的随机数 VehicleRnd）
            //   失败反例（帧字节/车机响应/写方式/间隔都已逐项比对，差异只有"每帧写几遍"）：
            //     3.8.4 主流程：每帧只写 1 遍（共 3 次写）→ AppRnd 回标志=00、数据全 ff ❌
            //     3.8.2 主流程：只发 1 帧 Version（共 1 次写）→ 同样标志=00 ❌
            //   ⇒ 结论：前置序列既要**顺序完整**（3 帧），又要**每帧发两遍**（有响应写+无响应写）。
            //     一个都不能减 —— 这是踩过两次的坑。
            var sentAppRnd = false
            // ★ 3.8.5：前置序列驱动器（与自检路径共用同一个类，避免两条路再次分叉）
            // ★ 3.8.6：前置序列已全部移除（官方流程就是"连接后第一步发 AppRnd"）
            // ★ 3.8.5：AppRnd 已发次数。第一遍若仍回标志=00，补发第二遍（3.8.1 枚举里第 7、8 次写双双成功）
            var appRndRound = 0
            // ★★★ 3.9.43（破案44，btsnoop 实证）：官方握手 = 「反复发 AppRnd，直到车机回 2ad6 01+8B vRnd」。
            //   实证 btsnoop_hci_260919_035449：AppRnd→2ad6 00 → AppRnd→2ad6 00 → AppRnd→2ad6 01+vRnd → CTRL→2bd8 01 ✓
            //   车机前几轮回 00 属正常"未就绪"，必须重试，不能判失败。
            val MAX_APPRND_RETRY = 8

            fun finishOnce(result: Result<String>) {
                if (!isResumed) {
                    isResumed = true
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

            /** ★ 3.8.7：按 a55a…f5fa 帧边界切段，逐帧独立 write（与官方一致）。 */
            fun splitFrames(buf: ByteArray): List<ByteArray> {
                val out = ArrayList<ByteArray>()
                var i = 0
                while (i + 1 < buf.size) {
                    if (buf[i] == 0xa5.toByte() && buf[i + 1] == 0x5a.toByte()) {
                        var e = i + 2; var end = -1
                        while (e + 1 < buf.size) {
                            if (buf[e] == 0xf5.toByte() && buf[e + 1] == 0xfa.toByte()) { end = e + 2; break }
                            e++
                        }
                        if (end > 0) { out.add(buf.copyOfRange(i, end)); i = end; continue }
                    }
                    i++
                }
                if (out.isEmpty() && buf.isNotEmpty()) out.add(buf)
                return out
            }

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

            var appRndBytes: ByteArray? = null
            var gotConfirm = false
            var ctrlSent = false
            // ★ 2026-09-26：认证步的进度标记与认证帧缓存（见 sendAuthFrame 的说明）
            var authSent = false
            var authFrameBytes: ByteArray? = null
            var downLinkLog = ""
            // ★★★ 3.9.21：车机 2ad6 帧缓存 —— 官方控制帧(5bb5 密文)每次都不同，
            //   而我们的永远固定 5bb53950...。根因：so 的 createCtrlCmdFrameWithUserInfo
            //   内部依赖 VehicleRnd（车机随机数），该值由 parseVehicleRndFrame 喂进 so
            //   全局状态；我们从未喂过，故 so 走固定/空 vRnd 分支 → 控制帧恒定 → 车机不认。
            var vehicleRndFrame: ByteArray? = null

            // ★★★ 3.14.5：官方手表端纯软件会话态（照 watchkit §2.6 搬，不再依赖白盒 so）。
            //   appRandom8 = 本机 AppRnd 帧里的 8 字节随机数（so 生成的帧 [3..11)）；
            //   carRandom8 = 车机 2ad6 受理帧里的 8 字节随机数（data[5..13)）。
            //   认证帧/车控帧 = WatchBleCrypto 用 dk + 这两个随机数纯软件构造。
            var sessionAppRnd: ByteArray? = null
            var sessionCarRnd: ByteArray? = null
            var ctrlCounter = 1   // ctrl 帧计数器（BE16 进 DATA；官方车控 DATA=e5‖cmd‖counter‖ff×8）


            /**
             * ★★★ 3.14.5 重写：控制帧改为 **官方手表端纯软件构造**（watchkit §2.6/§2.7）。
             *   DATA = e5 ‖ cmd ‖ counter(BE16) ‖ ff×8；cmd=0x05 解锁 / 0x07 上锁（真机标定）。
             *   不再走 so 的 createCtrlCmdFrameWithUserInfo —— 那是 DiLink 手机 App 链路，
             *   而扫码授权拿到的是手表端钥匙，车端期待的是手表端算法的帧。
             */
            fun sendCtrlFrame(tag: String) {
                if (ctrlSent) return
                val dkBytes = try { keyMgr.getKaBytes() } catch (t: Throwable) { null }
                if (dkBytes == null || dkBytes.isEmpty()) {
                    writeDiag("   ⚠ 本地无 dk（未扫码授权），无法构造控制帧")
                    finishOnce(Result.failure(Exception("本地无蓝牙钥匙（未扫码授权）")))
                    return
                }
                val car = sessionCarRnd
                val app = sessionAppRnd
                if (car == null || app == null) {
                    writeDiag("   ⚠ 会话随机数不全（car=${car?.size ?: "null"} app=${app?.size ?: "null"}），无法构造控制帧")
                    finishOnce(Result.failure(Exception("会话随机数缺失，先完成握手")))
                    return
                }
                try {
                    val dkHex = dkBytes.joinToString("") { "%02X".format(it) }
                    // ★ 3.14.6：cmdCode 现在就是 watchkit §2.7 的车控码本体（0x05 解锁/0x07 上锁/
                    //   0x1a 开尾箱/0x18 关尾箱/0x0a 闪灯鸣笛），上层传什么发什么。
                    //   旧代码 `if (cmdCode == 5) 0x05 else 0x07` 是两值硬编码 —— WebBridge 传
                    //   0x01/0x03 时解锁实际也发了 0x07（上锁），隐患巨大，已修正。
                    // ★★★ 3.14.38：白名单改为**动态**（标定码 ∪ 官方 so 返回的全部车控码）——
                    //   用户要求「主界面的所有功能优先蓝牙控制」，闪灯/关窗/启动/熄火/空调
                    //   都要走蓝牙，写死 5 个码就把它们全挡在门外了。
                    //   安全性靠 isSupportedCtrlCode 的 fail-safe 保证：so 取不到码就不放行，
                    //   由上层回落云端，绝不盲发未知码。
                    val cmdByte = if (isSupportedCtrlCode(cmdCode)) cmdCode else {
                        writeDiag("   ✗ 不允许的车控码 0x%02x（不在标定码与官方 so 码表内）".format(cmdCode))
                        finishOnce(Result.failure(Exception("不支持的车控码 0x%02x".format(cmdCode))))
                        return
                    }
                    val fr = WatchBleCrypto.buildCtrlFrame(dkHex, car, app, cmdByte, ctrlCounter)
                    writeDiag("   · 控制帧(官方手表算法) cmd=0x%02x counter=%d ${fr.size}B: %s"
                        .format(cmdByte, ctrlCounter, fr.joinToString("") { "%02x".format(it) }))
                    ctrlCounter++
                    ctrlSent = true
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
                } catch (t: Throwable) {
                    writeDiag("   ⚠ 构造控制帧(官方) 异常: ${t.javaClass.simpleName}: ${t.message}")
                }
            }

            /**
             * ★★★ 3.14.5 重写：认证帧 = **官方手表端纯软件构造**（watchkit §2.6，照官方搬）。
             *
             * 为什么彻底抛弃 so 路径（这一版的关键决策，用户拍板「人家确定可以就搬过来」）：
             *   3.14.4 真机日志（12:55:42）证明：扫码 → dk 就位 → spVehiclieBtDKs 428 字符
             *   往返自检通过 → createAuthenticationFrame 返回 20 字节 —— 材料链路全通，
             *   但车机仍然 2bd8 flag=60。结论：白盒 so 的 createAuthenticationFrame 是
             *   DiLink 手机 App 那条链路；而**扫码授权拿到的是手表端钥匙**，车端在等的是
             *   手表端算法的帧：SK/CK=SHA256(dk‖carRnd‖appRnd)，DATA=d8‖ff×11，
             *   明文=DATA‖CMAC(CK,DATA)[0:4]，密文=AES-128(SK, IV=carRnd‖appRnd)，5bb5 帧。
             *   另外两个判据修正：认证成功=payload[1]==1（不是看 3d00）；0x3d 只是车端推车况。
             *
             *   本帧不含 CRC；握手帧（wake/AppRnd）沿用已被车机实证受理的现有 so 路径。
             */
            fun sendAuthFrame(gatt: BluetoothGatt, ctrlTag: String) {
                if (authSent || ctrlSent) return
                authSent = true
                val dkBytes = try { keyMgr.getKaBytes() } catch (_: Throwable) { null }
                val car = sessionCarRnd
                val app = sessionAppRnd
                if (dkBytes == null || dkBytes.isEmpty()) {
                    writeDiag("   ✗ 本机没有蓝牙钥匙（未扫码授权）→ 无法构造认证帧。请到设置页填好比亚迪账号密码并保存（App 会自动获取钥匙）。")
                    sendCtrlFrame(ctrlTag)
                    return
                }
                if (car == null || app == null) {
                    writeDiag("   ✗ 会话随机数不全（car=${car?.size ?: "null"} app=${app?.size ?: "null"}）→ 无法构造认证帧")
                    sendCtrlFrame(ctrlTag)
                    return
                }
                try {
                    val dkHex = dkBytes.joinToString("") { "%02X".format(it) }
                    // ★★★ 3.14.96：认证帧**改回软件手表算法优先** —— 这是唯一被实机验证成功过的配置。
                    //
                    //   铁证（三份日志交叉，同一算法换钥匙则结果反转 ⇒ 变量是钥匙，不是算法）：
                    //   · 09-30 20:21:55：dk=（实机值，不落仓库）（**扫码授权**的手表域钥匙）+ 软件手表算法
                    //       → 车机 2bd8 payload=[1,255] **认证通过** → 控制帧 → 3d00 执行确认 → 成功。
                    //       当时跑的源码（`src0926` v3.14.20 起）里 `sendAuthFrame` **只有这一条路**：
                    //       `val fr = WatchBleCrypto.buildAuthFrame(dkHex, car, app)`，没有原厂 so 分支。
                    //   · 10-01 15:30–16:07：dk=（实机值，不落仓库）（**登录直查**主域）+ **同一个软件手表算法**
                    //       → 车机回 2bd8 payload=[96,255]（0x60 拒绝）—— 说明软件帧**能触达车机**。
                    //   · 10-02 全天 27 次：dk=（实机值，不落仓库） + **原厂 so** → 2bd8 **零回应/超时**。
                    //
                    //   3.14.88 以"登录下发走的是 DiLink 手机链路、不是手表钥匙"为由把原厂 so 提为主路，
                    //   该判断从无实测支撑，且它恰好把**唯一成功过的那条路**降级成了兜底。
                    //
                    //   结论：软件手表算法优先；原厂 so 保留作对照打印（仅当软件帧造不出来时才用它）。
                    val swFr = try { WatchBleCrypto.buildAuthFrame(dkHex, car, app) } catch (_: Throwable) { null }
                    val nativeFr = try {
                        com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils
                            .createAuthenticationFrame(dkHex)
                    } catch (t: Throwable) {
                        writeDiag("   ⚠ 原厂 createAuthenticationFrame 异常: ${t.javaClass.simpleName}: ${t.message}")
                        null
                    }
                    writeDiag("   · 认证帧对照（dk指纹=${dkHex.take(6)}…）：" +
                        "软件手表算法=" + (swFr?.let { "${it.size}B " + it.joinToString("") { b -> "%02x".format(b) } } ?: "(null)") +
                        " ｜ 原厂 so=" + (nativeFr?.let { "${it.size}B " + it.joinToString("") { b -> "%02x".format(b) } } ?: "(null)"))
                    val fr = swFr?.takeIf { it.isNotEmpty() } ?: nativeFr
                    if (fr == null || fr.isEmpty()) {
                        writeDiag("   ✗ 软件与原厂都没造出认证帧 → 直接发控制帧")
                        sendCtrlFrame(ctrlTag); return
                    }
                    writeDiag("   · 本次实发认证帧来源 = " +
                        (if (swFr?.takeIf { it.isNotEmpty() } != null) "软件手表算法" else "原厂 so"))
                    authFrameBytes = fr
                    writeUp(fr, "认证帧")
                    handler.postDelayed({
                        if (!ctrlSent && !gotConfirm) {
                            writeDiag("   · 1.5s 内未收到认证结果帧(2bd8)，兜底：直接发控制帧")
                            sendCtrlFrame(ctrlTag)
                        }
                    }, 1500)
                } catch (t: Throwable) {
                    writeDiag("   ⚠ 构造认证帧(官方) 异常: ${t.javaClass.simpleName}: ${t.message}")
                    sendCtrlFrame(ctrlTag)
                }
            }

            /**
             * ★★★ 2026-09-26：认证结果的**广谱识别**。
             *
             * 为什么需要它：官方链路里认证响应的「响应类型码」**不是固定值** ——
             * `b9` 是 `BtJniUtils.getBtResponseCodeNewBtKeyAuth() & 255`（运行时从 so 动态取），
             * 再由 `a9.java` 注册成等待器；认证结果本身由 `z8.java case 1` 调
             * `parseAuthResultFrame(payload) == 1` 判定。
             *
             * 旧代码把命令码**硬编码成 0x24e5**（是猜的）⇒ 车机真正回的认证帧落进后面的 else
             * 被静默丢弃（只 writeDiag，而 writeDiag 又不进 AppLog）⇒ 永远等不到认证结果
             * ⇒ 400ms 兜底照发控制帧 ⇒ 车机回 2bd8 60「未授权」。现象与「认证帧没发」一模一样。
             *
             * 现在不再猜命令码：只要认证帧已发出、控制帧还没发，就把**每一个**未知下行帧
             * 按多候选参数喂给 `parseAuthResultFrame`，返回 1 即认定认证通过。
             */
            fun probeAuthResult(data: ByteArray): Int {
                val cands = ArrayList<Pair<String, ByteArray>>()
                cands.add("整帧" to data)
                if (data.size > 6) cands.add("去头(a55a)" to data.copyOfRange(2, data.size))
                if (data.size > 8) cands.add("去头尾(f5fa)" to data.copyOfRange(2, data.size - 2))
                var last = -99
                for ((name, c) in cands) {
                    val r = try { BtJniUtils.parseAuthResultFrame(c) } catch (_: Throwable) { -97 }
                    writeDiag("   · parseAuthResultFrame($name ${c.size}B) = $r")
                    if (r == 1) {
                        writeDiag("   ✓✓ parseAuthResultFrame($name) == 1 —— 认证通过")
                        return 1
                    }
                    if (r != -97) last = r
                }
                return last
            }

            fun sendAppRnd(gatt: BluetoothGatt) {
                val sc = sendChar
                if (sc == null) {
                    finishOnce(Result.failure(Exception("无可用写特征")))
                    return
                }
                sentAppRnd = true
                appRndRound++

                // ★★★ 3.9.17 方向纠正：so 生成什么就整帧发什么，一个字都不要改 ★★★
                //   手机→车机 = 5a a5 / 5b b5 头；车机→手机 = a5 5a 头（抓包方向标志实证）
                //   旧版手工拼 a5 5a 帧发送 = 用车机的应答格式对车机说话 → 一律被丢弃。
                // ★★★ 3.9.47（破案47，btsnoop 铁证，**推翻 3.8.6 的「破案26」**）：控车前必须先发唤醒帧！
                //   证据 = 车机 HCI 全量抓包（76 帧，本机 17:37 导出）逐条对齐，零反例：
                //     · 6 次「d500 + AppRnd」序列  → 车机一律回 2bd8 **01**（已进入控车阶段）
                //     · 唯一 1 次「裸 AppRnd（无 d500）」→ 回 2bd8 **60**（未唤醒，仍初始化阶段，拒绝）
                //     · 唯一收到 3d00 执行确认的完整成功序列，前面同样有 d500
                //   ⇒ 2bd8 的 flag 直接反映"车机是否被唤醒"：01=可执行 / 60=未唤醒。
                //   3.8.6 的采样恰好漏看了 d500 帧（只抓了 AppRnd 之后的片段），据此删掉唤醒帧 = 本次失败根因。
                //   ⚠ 唤醒帧与 AppRnd 必须一前一后进同一条串行队列（pumpQueue 保证顺序）。
                try {
                    val wakeFr = try { BtJniUtils.createWakeUpFrame() } catch (_: Throwable) { null }
                    if (wakeFr != null && wakeFr.isNotEmpty()) {
                        writeDiag("   · 唤醒帧(so): " + wakeFr.joinToString("") { "%02x".format(it) })
                        writeUp(wakeFr, "唤醒帧(so)")
                    } else {
                        writeDiag("   ⚠ createWakeUpFrame 返回空 —— 无唤醒帧可能被 2bd8(60) 拒")
                    }
                    // ★★★ 破案5：官方签名 createAppRndFrame(byte flag)，flag=0 受理。
                    //   so 会自动把 idx11 设成 0（不再手动改写 + 重算 CRC）。
                    val rndFr = BtJniUtils.createAppRndFrame(0.toByte())
                    if (rndFr != null && rndFr.size >= 20) {
                        writeDiag("   · createAppRndFrame(0) 返回 ${rndFr.size}B：${rndFr.joinToString("") { "%02x".format(it) }}")
                        appRndBytes = rndFr
                        // ★ 3.14.5：从帧里提取 appRandom8（5a a5 d6 ‖ rnd8 ‖ …）供官方算法派生会话密钥
                        if (rndFr[0] == 0x5a.toByte() && rndFr[1] == 0xa5.toByte() && rndFr[2] == 0xd6.toByte()) {
                            sessionAppRnd = rndFr.copyOfRange(3, 11)
                            writeDiag("   · appRandom8(本帧)= " + sessionAppRnd!!.joinToString("") { "%02x".format(it) })
                        }
                        writeUp(rndFr, "AppRnd帧(so,flag=00)")
                    } else {
                        writeDiag("   ⚠ createAppRndFrame 返回 null 或长度异常")
                    }
                } catch (t: Throwable) {
                    writeDiag("   ⚠ createAppRndFrame 异常: ${t.javaClass.simpleName}: ${t.message}")
                }

                // 车机通常会在 AppRnd 之后回 a5 5a 2a d6（挑战）。
                // 收到 2ad6 01 → onCharacteristicChanged 里解析并「立刻」下发控制帧；
                // ★★★ 3.9.43（破案44）：1.2s 内**完全没收到** 2ad6 应答 → 重发 AppRnd，
                //   绝不能在无 vRnd 的情况下硬发控制帧（那样必被 2bd8 60 拒，与官方失败反例一致）。
                handler.postDelayed({
                    if (!ctrlSent && !gotConfirm) {
                        if (appRndRound < MAX_APPRND_RETRY) {
                            writeDiag("   · 1.2s 内未收到 2ad6 应答，重发 AppRnd（第 ${appRndRound + 1} 轮）")
                            sendAppRnd(gatt)
                        } else {
                            writeDiag("   · AppRnd 重发 $MAX_APPRND_RETRY 轮仍无 2ad6 应答，终止")
                            finishOnce(Result.failure(Exception("车机连续 $MAX_APPRND_RETRY 轮无 2ad6 应答（未进入握手）")))
                        }
                    }
                }, 1200)

                // ★ 3.14.5：成功判定 = 车机回 0x24xx 且 result==1（3d00 分支保留作兼容）。
                handler.postDelayed({
                    if (!gotConfirm) {
                        // ★★★ 3.14.173：同上，措辞中性（关键字「未回执行结果」保留，供 tolerantNoAck 判定）。
                        finishOnce(Result.failure(Exception("指令已发出，车机未回执行结果(0x24xx)。本次收到的下行帧 cmd = [$downLinkLog]" +
                            (if (authSent) "；认证帧已发（官方手表算法）" else "；认证帧未发"))))
                    }
                }, 7000)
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
                            gatt.discoverServices()
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            Log.i(TAG, "车机 GATT 连接断开")
                            finishOnce(Result.failure(Exception("车机蓝牙连接已断开")))
                        }
                    }

                    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                        writeDiag("<< MTU 协商结果: $mtu（status=$status）" +
                                if (mtu >= 100) "  ✓ 够长帧" else "  ⚠ 偏小，长控制帧仍可能被截断")
                    }

                    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            finishOnce(Result.failure(Exception("GATT 服务发现失败: $status")))
                            return
                        }
                        logServices(gatt)

                        val ch = pickChannels(gatt)
                        if (ch == null) {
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
                                    handler.postDelayed({ sendAppRnd(gatt) }, 300)
                                }
                            } else {
                                writeDiag("recv 特征无 2902 描述符，延迟 300ms 直接发握手")
                                handler.postDelayed({ sendAppRnd(gatt) }, 300)
                            }
                        } else {
                            writeDiag("无 notify 特征，直接发握手")
                            sendAppRnd(gatt)
                        }
                    }

                    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                        writeDiag("<< 2902 描述符写入结果 status=$status —— 开始握手")
                        sendAppRnd(gatt)
                    }

                    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                        // ★ 3.9.48：队列改由 pumpQueue 内的 postDelayed 驱动。
                        //   NO_RESPONSE 模式下该回调不一定来，若在此再推进会与定时器竞争 → 重复发送。
                        if (status != BluetoothGatt.GATT_SUCCESS) writeDiag("   ⚠ onCharacteristicWrite status=$status")
                    }

                    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                        val data = characteristic.value ?: return
                        writeDiag("<< 收到 Notify 原始数据 ${data.size}B: " + data.joinToString("") { "%02x".format(it) })

                        // ★ 3.9.17：车机下行帧头是 a5 5a（抓包方向标志实证），命令码在 [2..3]。
                        //   旧版这里判的是 5a a5 + data[2]==0xd1 —— 方向和命令码都错了，
                        //   所以 VehicleRnd 永远解析不出来，握手必然卡死。
                        if (data.size < 4 || data[0] != 0xa5.toByte() || data[1] != 0x5a.toByte()) {
                            writeDiag("   · 非 a55a 下行帧，忽略")
                            return
                        }
                        val dcmd = "%02x%02x".format(data[2], data[3])
                        if (!downLinkLog.contains(dcmd)) downLinkLog = (downLinkLog + " " + dcmd).trim()

                        // ★★★ 2026-09-26：认证结果广谱识别（详见 probeAuthResult 注释）。
                        //   旧代码只认硬编码的 0x24e5 → 车机真正回的认证帧被静默丢弃 → 永远等不到
                        //   认证结果。现在对**每一个未知下行帧**都试一次；一旦认证通过立刻发控制帧。
                        if (authSent && !ctrlSent && !gotConfirm) {
                            val known = dcmd == "2ad6" || dcmd == "2bd8" || dcmd == "3d00" || dcmd == "24e5"
                            if (!known) {
                                if (probeAuthResult(data) == 1) {
                                    writeDiag("   ✓✓ 认证通过（来自下行帧 $dcmd）→ 立刻发控制帧")
                                    sendCtrlFrame("控制帧(0x%02x)".format(cmdCode))
                                    return
                                }
                                writeDiag("   · 下行帧 $dcmd 认证解析未通过，继续等待…")
                            }
                        }

                        // 车机回 2ad6 = 对本机 AppRnd 的应答。
                        //   data[4]==0x01 → 受理（数据段是有效随机数）
                        //   data[4]==0x00 → 拒绝（数据段全 ff），说明 AppRnd 仍未被认可
                        if (data[2] == 0x2a.toByte() && data[3] == 0xd6.toByte()) {
                            val accepted = data.size > 4 && data[4] == 0x01.toByte()
                            writeDiag("   " + (if (accepted) "✓ 车机受理 2ad6（data[4]=0x01）" else "✗ 车机拒绝了 AppRnd（2ad6 data[4]=0x00，数据段全 ff）"))

                            // ★★★ 3.9.22：仅受理时才缓存 2ad6 帧（含有效 vRnd）供 sendCtrlFrame 喂 so。
                            //   拒绝帧里没有有效 vRnd，喂进去只会得到固定控制帧 → 必被 2bd8(60) 拒。
                            //   3.9.20 定案：受理后官方直接发控制帧(5bb5)，中间没有任何 AuthKa 帧。
                            if (accepted) {
                                vehicleRndFrame = data
                                // ★ 3.14.5：提取 carRandom8（a5 5a 2a d6 ‖ p0=keyState ‖ rnd8 ‖ …）
                                //   实测帧 a55a2ad601557ba17a6a48497101…：data[5..13) = 557ba17a6a484971
                                if (data.size >= 14) {
                                    sessionCarRnd = data.copyOfRange(5, 13)
                                    writeDiag("   · carRandom8(本帧)= " + sessionCarRnd!!.joinToString("") { "%02x".format(it) })
                                }
                                // ★★ 2026-09-26 改顺序（用户报「死活解不了锁」的根因修复）：
                                //   原来这里写的是「拿到 2ad6 01 + vRnd 后**立刻**发控制帧，中间不插任何帧」——
                                //   而这恰恰跳过了官方链路里必做的**认证步**（createAuthenticationFrame），
                                //   车机会话从未进入「已认证」态 → 控制帧被 2bd8 拒 / 永远等不到 3d00。
                                //   现在：先发认证帧 → 等车机回认证结果（24e5）→ 再发控制帧。
                                //   （sendAuthFrame 内部有 400ms 兜底，收不到认证结果也会发控制帧，不会卡死。）
                                val tag = "控制帧(0x%02x)".format(cmdCode)
                                sendAuthFrame(gatt, tag)
                            } else {
                                // ★★★ 3.9.43（破案44）：data[4]=00 = 车机"本轮未就绪"，不是选错车！
                                //   官方做法 = 立即重发 AppRnd（换新随机数），直到回 01 才发控制帧。
                                //   旧版在此直接 finishOnce(failure) 终止 → 永远走不到成功分支，是 2bd8 60 的直接根因。
                                if (appRndRound < MAX_APPRND_RETRY) {
                                    writeDiag("   · 第 $appRndRound 轮未受理，150ms 后重发 AppRnd（上限 $MAX_APPRND_RETRY 轮）")
                                    handler.postDelayed({
                                        if (!ctrlSent && !gotConfirm) sendAppRnd(gatt)
                                    }, 150)
                                } else {
                                    writeDiag("   · AppRnd 重发 $MAX_APPRND_RETRY 轮仍未被受理，终止（选错车或钥匙不匹配）")
                                    finishOnce(Result.failure(Exception("车机连续 $MAX_APPRND_RETRY 轮未受理 AppRnd。请确认连接的是自己的车或钥匙凭据是否正确。")))
                                }
                            }
                            return
                        }

                        // 车机回 3d00 = 执行确认，data[5] 是动作码（解锁 0x01 / 闭锁 0x03）
                        //
                        // ★★★ 3.14.144（用户 2026-10-06「自动锁车报成功车没锁」）：
                        //   **必须等本会话真的发出过控制帧**才认这个确认。
                        //
                        //   实测 phone-20261006.log 12:50:10 / 13:43:30：车机在我们刚写完 2902
                        //   描述符、**握手都还没开始**时，就会先推一个 3d00 过来（上一步的残留，
                        //   或订阅时的主动上报）。旧代码照单全收当作「执行确认」⇒ finishOnce(success)
                        //   ⇒ 立刻 disconnect ⇒ onDescriptorWrite 回调被取消 ⇒ sendAppRnd / 认证 /
                        //   控制帧**一帧都没发出去**，而上层已经记成「完成」。
                        //   12:50:10 那条链的 熄火 / 关车窗 / 锁车 三步全被这么吃掉（全天只发出 1 帧
                        //   控制帧 = 关空调 0x08），车根本没锁；13:43:30 又吃掉 熄火 / 关车窗 两步。
                        //   ⇒ 未发控制帧时只记录、**不结束**，让握手继续走完。
                        //
                        //   （**不要**加 action == cmdCode 的校验：10-03 实测熄火发出 0x09、车机回
                        //     0x0b，两者本来就不相等，硬校验会把本来正常的成功也判死。）
                        if (data[2] == 0x3d.toByte() && data[3] == 0x00.toByte()) {
                            val action = if (data.size > 5) data[5].toInt() and 0xff else -1
                            if (ctrlSent) {
                                writeDiag("   ★★ 车机执行确认 3d00，action=0x%02x".format(action))
                                gotConfirm = true
                                isHandshakeDone = true
                                handler.removeCallbacks(timeoutRunnable)
                                finishOnce(Result.success("车机已确认执行，action=0x%02x".format(action)))
                            } else {
                                writeDiag("   · 车机推送 3d00（action=0x%02x）但本会话尚未发出控制帧" +
                                    " → 仅记录，不结束（继续握手）".format(action))
                            }
                            return
                        }

                        // ★★★ 3.14.97（用户报「蓝牙解锁完还会下发一次云端、中间停留太久」）：
                        //   **偏移量读错一位** —— 这是本轮唯一的根因，车其实早就执行成功了。
                        //
                        //   实测帧（phone-20261002.log 13:36:48，控制帧 cmd=0x05 发出后车机应答）：
                        //     a5 5a | 24 e5 | 05 | 01 | 00 c6 8c 53 19 df a6 6c 32 f8 bf d8 | f5 fa
                        //      头     命令码  回显  结果         16 字节密文                    尾
                        //     data[4] = 0x05 = 指令回显（正是我们发出的解锁码）
                        //     data[5] = 0x01 = **执行结果 = 1 = 成功**
                        //   旧代码却读 data[5] 当回显、data[6] 当结果 ⇒ 结果读到 0x00 ⇒ 判「非成功」
                        //   ⇒ 不置 gotConfirm ⇒ 死等 7 秒超时 ⇒ 明明车已解锁，却报「蓝牙直控失败」再发一次云端。
                        //
                        //   偏移与同一回调里 2bd8 的解析口径对齐（两者 payload 都从 data[4] 起）。
                        //   0x3d00 分支保留作兼容（部分固件用 3d00 当执行确认）。
                        if (data[2] == 0x24.toByte()) {
                            val echo = if (data.size > 4) data[4].toInt() and 0xff else -1
                            val result = if (data.size > 5) data[5].toInt() and 0xff else -1
                            writeDiag("   · 车控结果帧 24%02x：指令回显=0x%02x 执行结果=%d（1=成功）"
                                .format(data[3].toInt() and 0xff, echo, result))
                            if (result == 1 && !gotConfirm && ctrlSent) {
                                gotConfirm = true
                                isHandshakeDone = true
                                handler.removeCallbacks(timeoutRunnable)
                                finishOnce(Result.success("车机执行成功（0x24xx result=1，指令=0x%02x）".format(echo)))
                            } else if (result == 1 && !ctrlSent) {
                                // ★★★ 3.15.71（用户 2026-10-11）：与 legacy 路径同因 —— 本会话尚未发出控制帧时
                                //   收到的 24E5 result=1 是**上一步残留 / 订阅 notify 时的 replay**，
                                //   只记录、不结束（对齐上方 3d00 分支 3.14.144 的 `if (ctrlSent)` 判据）。
                                writeDiag("   · 车控结果帧 24%02x result=1 但本会话尚未发出控制帧 → 仅记录，不结束（上一步残留/订阅重放）".format(data[3].toInt() and 0xff))
                            }
                            return
                        }

                        // ★★★ 3.14.5：2bd8 = **认证结果帧**（watchkit §2.6 口径）。
                        //   payload 对齐（实测帧 a55a2bd860ffff…）：data[4]=payload[0]=结果码（60=拒），
                        //   data[5]=payload[1]=**认证结果（1=成功）**，data[6..]恒 ff。
                        //   旧解读「flag=01 已进入控车阶段 / 60 未唤醒」是把结果码当状态位，方向反了。
                        if (data[2] == 0x2b.toByte() && data[3] == 0xd8.toByte()) {
                            val p0 = if (data.size > 4) data[4].toInt() and 0xff else -1
                            val p1 = if (data.size > 5) data[5].toInt() and 0xff else -1
                            if (authSent && !ctrlSent && !gotConfirm) {
                                if (p0 == 1 || p1 == 1) {
                                    writeDiag("   ✓✓ 车机认证通过（2bd8 payload=[$p0,$p1]）→ 立刻发控制帧(官方)")
                                    sendCtrlFrame("控制帧(0x%02x)".format(cmdCode))
                                } else {
                                    // ★★★ 3.15.3（2026-10-09，用户「Ab」）：认证**明确被拒 ⇒ 当场定案**，
                                    //   不再"兜底发一次控制帧供判读"。
                                    //   原行为的代价（实机 EEF69C61EF12 2026-10-09 15:30:31 实测）：
                                    //     认证被拒 → 兜底发控制帧 → 车机当然不回 → 3s 超时
                                    //     ⇒ 最终上报成 173 那条中性文案「指令已发出，车机未回执行结果(0x24xx)」
                                    //     ⇒ **"车机不认这把钥匙"被说成了"指令已发出、车机没回"**，
                                    //       用户从控制日志根本分不清是钥匙问题还是车机问题。
                                    //   新口径：当场返回**专用原因**。文案里**刻意不含**"未回执行结果"——
                                    //   那个词是 `BleLinkage.tolerantNoAck`（熄火宽容无回执）与 `WebBridge`
                                    //   的 `bleNoAck` 判据，带上会被误当成"宽容无回执"而放行。
                                    //   ⚠ 认证通过（p0/p1==1）那条分支不动 —— 09-30 的成功路径就是它。
                                    writeDiag("   ✗ 车机认证**拒绝**（2bd8 payload=[$p0,$p1]，0x60/0xff=失败）" +
                                        " —— 官方算法帧被拒 ⇒ 钥匙本身不被车端认（dk 失效/车端未登记该钥匙）。")
                                    handler.removeCallbacks(timeoutRunnable)
                                    finishOnce(Result.failure(Exception(
                                        // ★★★ 3.15.5（用户 2026-10-09）：旧文案只说「请重新扫码授权」——
                                        //   实测（同日同车）：**主账号**扫码 ⇒ 蓝牙直控成功；**授权账号**扫码 ⇒
                                        //   云端只会再发一次同一把兜底钥匙（dk=（实机值，不落仓库）），扫多少次都一样。
                                        //   ⇒ 对授权账号那句是**死循环**，改成能指明真因的。
                                        "车机不认这把蓝牙钥匙（车端拒绝认证，2bd8 payload=[$p0,$p1]）" +
                                            "—— 该钥匙未在车端登记。若当前登录的不是车主账号（而是被授权的家人账号），" +
                                            "云端没给这把钥匙（多为非车主账号）；请改用车主账号登录，或确认该账号能在比亚迪官方 App 里控车")))
                                }
                            } else {
                                writeDiag("   · 车机 2bd8 payload=[$p0,$p1]（非认证等待阶段，仅记录）")
                            }
                            return
                        }

                        writeDiag("   · 下行帧 $dcmd（已记录）")
                    }
                }, BluetoothDevice.TRANSPORT_LE)
            } catch (t: Throwable) {
                handler.removeCallbacks(timeoutRunnable)
                finishOnce(Result.failure(t))
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // ★★★ 3.14.79：老钥匙（legacy / CRC）控车链路
    //
    //   为什么（用户 2026-10-01，两次质问，他是对的）：
    //     「比亚迪官方 APP 只需要登录账户密码，就可以蓝牙解锁车辆，为什么我们非要走手表通道？」
    //   官方 BydAutoKey 3.45.7 的 BLE 控车 4 条优先路里，第 3 条是
    //     `ctrlProtocol==1 && crcReady()` → `ctrlFrameCrc(cmd, seq, uid11, pwd14)`；
    //   `crcReady()` 只要「手机号(11位) + md5(密码)[0:14]」—— 与 dk、与扫码、与手表料全都无关。
    //   官方抓包（BleGoldenTranscript SES_A，btsnoop 实证）走的正是这条的握手：
    //     版本帧 → 车回 0x22 → KA 帧 → 车回 0x20 → UserId 帧 → Pwd 帧 → 车回 0x21E2 code=01
    //     → 控制帧 → 车回执行结果。
    //
    //   本函数把这条链路原样搬到本机：帧全部来自 [LegacyBleFrames]（纯软件，已用官方 so
    //   自带的自检向量逐项比对），只有 KA 应答的解析借了一下本机同名原厂库（拿不到也不影响）。
    // ══════════════════════════════════════════════════════════════════════════
    @SuppressLint("MissingPermission")
    private suspend fun executeLegacyLocked(targetMac: String, cmdCode: Int): Result<String> =
        legacyRunLocked(targetMac, cmdCode, sendControl = true)

    /**
     * ★ 3.14.79：只跑握手、不发控制帧 —— 供「发现疑似车钥匙」的密码学验证用。
     *   老钥匙握手本身就有密码学证明（车机回 0x21E2=01 才算过），拿它当"这确实是我的车"足够了。
     */
    private suspend fun legacyHandshakeLocked(targetMac: String): Result<Boolean> =
        if (legacyRunLocked(targetMac, 0, sendControl = false).isSuccess) Result.success(true)
        else Result.failure(Exception("蓝牙握手未通过"))

    @SuppressLint("MissingPermission")
    private suspend fun legacyRunLocked(targetMac: String, cmdCode: Int, sendControl: Boolean): Result<String> = withContext(Dispatchers.IO) {
        val loginC = LegacyBleFrames.resolveLoginCandidates()
            ?: return@withContext Result.failure(Exception("本机没有蓝牙钥匙材料（未扫码授权，也没手填账号密码），蓝牙链路不可用"))
        // ★★★ 3.14.162：**uid 候选序列** —— 认证失败时逐个自动换，不再死磕同一个 uid。
        //   真机复盘（2026-10-07 18:38）：BLE_WATCH_PHONE 为空时 uid11 静默退化成 superId 前 11 位
        //   ⇒ code=40；而「号码候选(BLE_WATCH_PHONE_CANDS)」里就有正确号（13800138000，17:11 实证 code=1）。
        //   ⇒ 主链路改为遍历候选（含 CANDS 兜底），一次上机就能自动试出正确 uid。
        val uidCands = loginC.first
        val pwd14 = loginC.second
        var uidIdx = 0
        var uid11 = uidCands[0]
        val pwdHex = LegacyBleFrames.hexOf(pwd14)

        writeDiag("═══ 蓝牙控制链路 ═══")
        writeDiag("   · uid11=$uid11（来源：${LegacyBleFrames.uid11Source()}）")
        if (uidCands.size > 1) writeDiag("   · uid 候选序列（${uidCands.size} 个，失败自动换）= ${uidCands.joinToString(" | ")}")
        writeDiag("   · pwd14=${pwdHex.take(6)}…（${pwd14.size}B，来源：${LegacyBleFrames.pwdSource()}）")
        val st = LegacyBleFrames.selfTest()
        writeDiag("   · 帧算法自检：" + (st ?: "通过（与官方 so 自检向量逐项一致）"))
        if (st != null) return@withContext Result.failure(Exception("蓝牙帧算法自检失败：$st"))

        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) return@withContext Result.failure(Exception("手机蓝牙未开启"))
        if (targetMac.isEmpty()) return@withContext Result.failure(Exception("未配置目标车机蓝牙 MAC 地址"))

        return@withContext suspendCancellableCoroutine { cont ->
            val h = Handler(Looper.getMainLooper())
            var gatt: BluetoothGatt? = null
            var writeCh: BluetoothGattCharacteristic? = null
            var resumed = false
            var ctrlSeq = 1
            var ctrlSends = 0
            var stage = 0          // 0=等版本应答 1=等 KA 应答 2=等认证应答 3=等执行结果
            var retry = 0
            // ★ 3.14.160：认证被拒时「重发 KA 帧取车机新挑战」的次数（见 onDown 的 0x21 分支）。
            var kaReask = 0
            // ★ 3.14.160：:probe 独立进程凭据校验只触发一次（重试时不反复起进程）。
            var probeLaunched = false
            // ★ 3.14.82：重发节奏收紧 —— 车机对版本帧/KA 帧的应答都是 <100ms 级的，
            //   1.6s×4 纯属干等。改 0.9s×3 ⇒ 认证不通时 ~2.7s 就收工回落云端，
            //   不再出现「点解锁要等 14 秒才转云端」。
            val maxRetry = 3
            val STEP_MS = 900L

            fun fin(r: Result<String>) {
                if (resumed) return
                resumed = true
                // ★★★ 3.14.166 起：蓝牙链路**当场失败**就立刻回传一次日志 —— 把问题现场第一时间送回来，
                //   而不是干等下一个 6 小时周期（见 LogUploader.autoUpload）。
                // ★★★ 3.14.173（用户：「所有用户蓝牙解锁失败…都自动上传」）：
                //   · 不再限定老钥匙用户（所有用户都传）；
                //   · **解锁失败**单独标一个原因（`cmdCode == 0x05`，＝官方 v2CmdOf 的 OPENDOOR=5），
                //     接收端一眼能挑出"解锁失败"那批，别的链路失败照旧归"蓝牙链路失败"。
                //   1 小时内已传过的话内部直接 return，这里多调无妨。
                if (r.isFailure) {
                    // ★★★ 3.15.65（用户 2026-10-11）：「蓝牙控车失败 → 自动上传日志」。
                    //   改走**分类即时上传**（group=ble，3 分钟内同类只传一次）—— 不再受
                    //   "每天最多一次"那把 24 小时锁拖累（否则当天已传过一次，这里的失败就丢了）。
                    //   ⚠ 覆盖**全部**蓝牙控车失败（不止解锁）：cmdCode==0x05 单独标「解锁」，
                    //     其余按车控码标注，接收端一眼能挑出是哪类动作。
                    val tag = if (cmdCode == 0x05) "蓝牙控车失败（解锁）"
                              else "蓝牙控车失败（cmd=0x%02x）".format(cmdCode)
                    try {
                        com.qinl.car.pub.LogUploader.autoUploadOnFailure(tag, "ble")
                    } catch (_: Throwable) {}
                }
                try { h.removeCallbacksAndMessages(null) } catch (_: Throwable) {}
                try { gatt?.disconnect() } catch (_: Throwable) {}
                try { gatt?.close() } catch (_: Throwable) {}
                cont.resume(r)
            }

            // ★★★ 3.14.80：写队列 —— 同一时刻车机写特征**只能挂一笔 GATT 操作**。
            //
            //   3.14.79 真机实测（phone-20261001.log 18:09:28）：
            //     连续 wr(UserId帧) + wr(Pwd帧) 时，**第二帧必然 `⚠write=false`**
            //     （第一笔还没走完，栈直接拒收）→ 车机只收到 UserId、永远等不到 Pwd
            //     → 认证静默失败（`车机对 UserId/Pwd 帧无应答`）。
            //   现在一律「写一笔 → 等 onCharacteristicWrite → 再写下一笔」，回调 300ms
            //   不来也放行（车机忙时不至于把整条链路卡死）。
            class WriteJob(val fr: ByteArray, val tag: String) { var attempts = 0 }
            val writeQueue = ArrayDeque<WriteJob>()
            var writing = false
            var writingTag = ""
            var writingGen = 0

            fun pumpWrites() {
                if (resumed || writing) return
                val g = gatt ?: return
                val c = writeCh ?: return
                val job = writeQueue.removeFirstOrNull() ?: return
                writing = true
                writingTag = job.tag
                job.attempts++
                val myGen = ++writingGen
                val ok = try {
                    c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    c.value = job.fr
                    g.writeCharacteristic(c)
                } catch (t: Throwable) {
                    writeDiag("   ⚠ 写帧异常：${t.javaClass.simpleName}: ${t.message}")
                    false
                }
                writeDiag(">> ${job.tag} ${job.fr.size}B ${LegacyBleFrames.hexOf(job.fr)}" + if (!ok) " ⚠write=false" else "")
                // 写被拒（上一笔刚走完的典型窗口）→ 塞回队首重写，但**最多 3 次**，防死循环
                if (!ok && job.attempts < 3) writeQueue.addFirst(job)
                h.postDelayed({
                    if (resumed || myGen != writingGen || !writing) return@postDelayed
                    writeDiag("   · ${job.tag} 未收到 onCharacteristicWrite（300ms 兜底放行，第 ${job.attempts} 次尝试）")
                    writing = false
                    pumpWrites()
                }, 300)
            }

            fun wr(fr: ByteArray, tag: String) {
                writeQueue.addLast(WriteJob(fr, tag))
                pumpWrites()
            }

            // ★★★ 3.14.108：**版本帧用常量、KA 帧必须动态生成**（详见下方 3.14.108 说明）。
            var versionFr: ByteArray = LegacyBleFrames.VERSION_FRAME
            var kaFr: ByteArray = LegacyBleFrames.KA_FRAME   // 占位，稍后被 createKaFrame 结果覆盖
            fun sendVersion() { stage = 0; wr(versionFr, "版本帧") }
            fun sendKa() { stage = 1; wr(kaFr, "KA帧") }

            // ★ 2026-10-04：KA 应答缓存 —— 诊断改到「认证失败收尾」时才跑，
            //   让真实握手走**纯净的官方顺序**（诊断会调 setSocG2(altG2)/checkIkeyValid 等，
            //   对 so 这种黑盒无法保证 [13] 的"还原"与"从没跑过"完全等效）。
            var lastKaPl: ByteArray? = null

            /** 把车机 KA 应答喂进本机原厂库（只为让 createAuth*Frame 拿到会话态；失败不影响纯软件帧）。 */
            fun feedKa(pl: ByteArray) {
                try {
                    BtJniUtils.clearVerifyCode()
                    val g2 = BtJniUtils.parseG2(pl)
                    val vc = try { BtJniUtils.parseVerifyCode(pl) } catch (_: Throwable) { Int.MIN_VALUE }
                    BtJniUtils.setSocG2(g2)
                    writeDiag("   · KA 应答已喂库：g2=0x%08X vc=0x%08X".format(g2, vc))
                } catch (t: Throwable) {
                    writeDiag("   ⚠ 喂 KA 应答异常（不影响纯软件帧）：${t.javaClass.simpleName}: ${t.message}")
                }
                // ★ 2026-10-04：诊断**不再插在握手中途** —— 官方生产流程里没有任何诊断，
                //   而诊断内部的 setSocG2(altG2) / checkIkeyValid / createAuth*Frame 会搅动 so 会话态。
                //   只把 KA 应答缓存下来，等「认证失败收尾」时再跑完整诊断（见 ticker 失败分支）。
                lastKaPl = pl
            }

            /** 密文帧外形：20B，`5B B5 … F5 FA`（与官方 so / 抓包一致）。 */
            fun shapedCipher(f: ByteArray?): Boolean =
                f != null && f.size == 20 &&
                    f[0] == 0x5B.toByte() && f[1] == 0xB5.toByte() &&
                    f[18] == 0xF5.toByte() && f[19] == 0xFA.toByte()

            /**
             * ★★★ 3.14.82：User/Pwd 帧改用**原厂库的密文帧**（这是本次真正的根因修复）。
             *
             *   铁证 —— 官方三场真机抓包（BleGoldenTranscript SES_A/B/C，来源 btsnoop hci log）
             *   里车机收到的 UserId/Pwd 帧**全是「5B B5 + 16B 密文 + F5 FA」**：
             *     SES_A uid = 5B B5 F5 89 7E 39 64 56 54 19 37 30 FF EC 45 59 6C 73 F5 FA
             *     SES_B uid = 5B B5 E1 70 13 73 92 B8 79 96 2E E1 77 64 21 8D 66 59 F5 FA
             *     SES_C uid = 5B B5 0C D9 9D DE 7C 53 87 20 8E A9 17 23 78 23 58 42 F5 FA
             *   参考实现 BydNativeKey 也写明：原厂 createUserIdFrame 出的是「5B B5+16B 密文形态」，
             *   与「明文 E1」**不同**。
             *
             *   而 3.14.79/80 我们发的是纯软件「明文 E1 + 手机号 + FF FF FF + crc8」——
             *   长度 20B、头 5B B5、尾 F5 FA 全对，外形检查能过，但**不是车机要的密文**
             *   ⇒ 车机对这两帧一言不发（19:07 真机日志：重发 4 次零应答），认证永远过不去。
             *
             *   教训：3.14.80 因为 native 版「返回 5BB5DFD3…、看着不像 E1/E2」而把它当垃圾删掉，
             *   其实那**正是密文形态**；当时是**缺了 setBluetoothVersion(1) 前置**才产出错帧。
             *   老钥匙帧算法自检（selfTest）只证明「Kotlin 自己跟自己一致」，**证明不了车机认**。
             */
            fun sendUidPwd() {
                stage = 2
                val uidFr = try { BtJniUtils.createUserIdFrame(uid11) } catch (t: Throwable) {
                    writeDiag("   ⚠ createUserIdFrame 异常：${t.javaClass.simpleName}: ${t.message}"); null
                }
                val pwdFr = try { BtJniUtils.createPwdFrame(pwdHex) } catch (t: Throwable) {
                    writeDiag("   ⚠ createPwdFrame 异常：${t.javaClass.simpleName}: ${t.message}"); null
                }
                if (!shapedCipher(uidFr) || !shapedCipher(pwdFr)) {
                    writeDiag("   ✗ 原厂密文帧造不出（uid=${uidFr?.size ?: -1}B / pwd=${pwdFr?.size ?: -1}B，期望 20B 且 5B B5…F5 FA）")
                    fin(Result.failure(Exception("原厂库未就绪：生成不了密文 User/Pwd 帧（蓝牙认证走不通）")))
                    return
                }
                writeDiag("   · User/Pwd 帧 = 原厂密文形态 ✅（5B B5 + 16B + F5 FA）")
                wr(uidFr!!, "UserId帧")
                wr(pwdFr!!, "Pwd帧")
            }

            fun sendCtrl() {
                if (ctrlSends >= 3) return
                // ★★★ 3.14.161（决定性修复）：控制帧必须走**原厂库加密**，不能发明文 ctrlFrameCrc。
                //
                //   官方 BydBle 扫码(watch)路径的最高优先分支：
                //     `byNativeKey.buildLegacyControlFrame(cmd, bleWatchUserId, bleWatchPwd)`
                //       → JNI `createCtrlCmdFrameWithUserInfo((byte)cmd, uid11, pwdHex)`
                //     （`ctrlFrameCrc` 只是 `ctrlProtocol==1 && !watchKeyMaterialReady()` 的降级分支）
                //
                //   实证（官方 btsnoop_hci_261007_110817，同一台车/同一把钥匙）：
                //     · 真机发的控制帧 = `5BB5 | 16B 密文 | F5FA`，第 3 字节随机（≠0xE5）⇒ 加密。
                //     · 用本会话密钥（g2 + KA 帧参数派生 mKeys → TEA/encryptBuffer）解密 7 帧，
                //       全部得到 `E5 cmd seqHi seqLo FF×7 crc32(uid11‖pwd14) crc8` ——
                //       与我们 ctrlFrameCrc 的 16B 明文块**逐字节一致**，唯一差别 = 没加密。
                //     · 车机对官方密文帧每次回 `A55A24E5 <cmd回显> 01`（01=执行成功）；
                //       对我们的明文帧 `5BB5E5070001…` **零字节响应**（2026-10-07 真机日志）。
                //   ⇒ 这就是「认证 code=1 过了、控车却一直失败」的根因。
                val fr: ByteArray? = try {
                    BtJniUtils.createCtrlCmdFrameWithUserInfo(cmdCode.toByte(), uid11, pwdHex)
                } catch (t: Throwable) {
                    writeDiag("   ⚠ createCtrlCmdFrameWithUserInfo 异常：${t.javaClass.simpleName}: ${t.message}")
                    null
                }
                val shaped = fr != null && fr.size == 20 &&
                    fr[0] == 0x5B.toByte() && fr[1] == 0xB5.toByte() &&
                    fr[18] == 0xF5.toByte() && fr[19] == 0xFA.toByte()
                val use: ByteArray
                if (shaped) {
                    use = fr!!
                } else {
                    // 兜底：原厂库不可用（未就绪/会话前置不全）时退回纯软件明文版。
                    // 注意：明文版车机**不认**（实测零响应），仅保证「不发崩」，并留下日志证据。
                    writeDiag("   ⚠ 原厂控制帧造不出（${fr?.size ?: -1}B）→ 回落纯软件明文版（车机不会认，仅保底不发崩）")
                    use = LegacyBleFrames.ctrlFrameCrc(cmdCode, ctrlSeq, uid11, pwd14)
                }
                ctrlSends++
                stage = 3
                wr(use, (if (shaped) "控制帧(加密 cmd=0x%02x)" else "控制帧(降级 cmd=0x%02x seq=%d)").format(cmdCode, ctrlSeq))
                ctrlSeq++
            }

            /** ★ 3.14.79：认证通过后的分歧点 —— 控车就发控制帧；只做握手验证就直接收工。 */
            fun afterAuth() {
                if (sendControl) sendCtrl()
                else { writeDiag("   ✓✓ 蓝牙握手通过（本次只验证、不控车）"); fin(Result.success("握手通过")) }
            }

            val ticker = object : Runnable {
                override fun run() {
                    if (resumed) return
                    if (retry >= maxRetry) {
                        val why = when (stage) {
                            0 -> "车机对版本帧无应答"
                            1 -> "车机对 KA 帧无应答"
                            2 -> "车机对 UserId/Pwd 帧无应答 —— 版本帧/KA 帧都通了、只有认证不通 ⇒ 属「凭据/密文输入」问题，见上方 [0]~[14] 逐步诊断"
                            else -> "车机未回执行结果"
                        }
                        // ★★★ 3.14.151（2026-10-06）：**生产路径彻底停用进程内诊断**。
                        //
                        //   铁证 = phone-20261004.log 真实车机、171 次老钥匙握手（10-04 全天）：
                        //     · 本轮和上一轮都没跑过诊断 → 33/34 通过（97%）
                        //     · 只要本轮或上一轮跑过诊断 → 130/134 失败（97%）
                        //     · 15:48:28~16:12:15 出现过连续 37 次 100% 通过 —— 那一段全程零诊断
                        //   原因：libJniBtLib.so 是**进程级全局有状态**的黑盒：
                        //     createKaFrame 覆写会话 G_dh；setSocG2 / checkIkeyValid /
                        //     createUserIdFrame 都改会话态；而这些状态**跨握手持久**——
                        //     下一轮开头只做 setBluetoothVersion(1)+clearVerifyCode+createKaFrame，
                        //     并不能把被搅乱的态完整复位。
                        //   ⇒ 一次失败触发诊断 ⇒ 污染下一轮 ⇒ 下一轮必失败 ⇒ 又触发诊断……
                        //     形成**失败自锁**（这正是 15:22~15:48 连挂 80 次、16:17~16:19 连挂 13 次的样子）。
                        //   官方 BydAutoKey 就是为此把原厂库自检放进**独立进程**：
                        //     AndroidManifest.xml → NativeProbeService，`android:process=":probe"`。
                        //   ⇒ 结论：握手进程里**一个诊断调用都不许跑**。
                        //   ★ 2026-10-09 废弃清理：`LEGACY_INPROC_DIAG` 开关与 `LegacyBleDiag`
                        //     诊断类已整块删除（该开关自 3.14.151 起恒为 false、从未执行）。
                        //     完整实现见 本地备份 qinl-car-pub-bak-20261009-174243。
                        // ★★★ 3.14.173：stage=3（控制帧已发出去、只是没等到车端回执）改用**中性**措辞 ——
                        //   车机对**幂等**动作（如"前 12 秒刚解锁过、又点启动"）本就不回执，报"失败"是误伤。
                        //   ⚠ 关键字「未回执行结果」必须保留：`BleLinkage.tolerantNoAck` 靠它判「熄火宽容无回执」。
                        fin(Result.failure(Exception(
                            if (stage == 3) "指令已发出，车机未回执行结果（已重发 $maxRetry 次）—— 请确认车辆状态"
                            else "蓝牙链路失败：$why"
                        )))
                        return
                    }
                    retry++
                    when (stage) {
                        0 -> { writeDiag("   · ${STEP_MS}ms 未见版本应答，重发版本帧（$retry/$maxRetry）"); sendVersion() }
                        1 -> { writeDiag("   · 未见 KA 应答，重发 KA 帧（$retry/$maxRetry）"); sendKa() }
                        2 -> {
                            // ★★★ 3.15.66（2026-10-11）：「认证帧无应答」不再重发**同一对**密文帧。
                            //
                            //   证据 = 0060379E8E2F（纯电秦L EV，正常车主/正常凭据）全天 6 成 6 败：
                            //     · 成功序列：UserId/Pwd 帧发出去车机不回 → 重发后车机回的**不是 0x21 认证应答，
                            //       而是全新的 0x20（KA 应答）** → 代码 feedKa(新 g2) → sendUidPwd() 用**新挑战**
                            //       重出密文帧 ⇒ 0x21 code=1 通过。
                            //     · 失败序列：连发 4 次**字节完全相同**的密文帧（native 对固定会话态是确定性的，
                            //       同 g2 ⇒ 同帧）→ 车机一个包都不回 ⇒ 耗尽重试、转云端。
                            //   ⇒ 车机对「重复密文帧」大概率去重/不理；要它动，必须给它一个新挑战。
                            //   故无应答一律改走「重发 KA 帧取新挑战」，与 3.14.160 的 code≠1 分支同构。
                            if (kaReask < maxRetry) {
                                kaReask++
                                writeDiag("   · 未见认证应答 → 重发 KA 帧取车机新挑战（第 $kaReask 次，$retry/$maxRetry）")
                                sendKa()
                            } else {
                                writeDiag("   · 未见认证应答（新挑战已用尽），重发 UserId/Pwd 帧（$retry/$maxRetry）")
                                sendUidPwd()
                            }
                        }
                        else -> { writeDiag("   · 未见执行结果，重发控制帧（$retry/$maxRetry）"); sendCtrl() }
                    }
                    h.postDelayed(this, STEP_MS)
                }
            }

            // ★ 3.14.82：老钥匙链路总超时单独收紧（原 45s 是 DK 路径的）。
            //   认证不通时不该让用户干等 —— 15s 足够走完 版本→KA→认证→控制 四步。
            val LEGACY_TIMEOUT_MS = 15000L
            val timeoutRunnable = Runnable { fin(Result.failure(Exception("蓝牙链路超时（${LEGACY_TIMEOUT_MS / 1000}s），诊断已保存"))) }
            h.postDelayed(timeoutRunnable, LEGACY_TIMEOUT_MS)

            fun onDown(data: ByteArray) {
                writeDiag("<< 车机下行 ${data.size}B ${LegacyBleFrames.hexOf(data)}")
                if (stage == 2) writeDiag("   ★ 认证阶段（已发 UserId/Pwd 帧）收到车机下行 —— 这是判定\"授权过没过\"的关键证据")
                val pl = LegacyBleFrames.payload(data) ?: run {
                    writeDiag("   · 非 a55a…f5fa 帧，忽略")
                    return
                }
                if (pl.isEmpty()) return
                // 原厂自带的应答解析（失败只记一行，不影响主流程）
                if (stage == 2) {
                    try {
                        writeDiag("   · parseAuthResultFrame = ${BtJniUtils.parseAuthResultFrame(data)}")
                    } catch (t: Throwable) {
                        writeDiag("   · parseAuthResultFrame 异常：${t.javaClass.simpleName}")
                    }
                }
                when (pl[0].toInt() and 0xFF) {
                    0x22 -> {
                        writeDiag("   ✓ 版本应答 (0x22) → 发 KA 帧")
                        retry = 0; sendKa()
                    }
                    0x20 -> {
                        writeDiag("   ✓ KA 应答 (0x20) → 喂库并发 UserId/Pwd 帧")
                        feedKa(pl)
                        retry = 0; sendUidPwd()
                    }
                    0x21 -> {
                        val code = if (pl.size > 2) pl[2].toInt() and 0xFF else -1
                        writeDiag("   · 认证应答 (0x21E2) code=$code" + if (code == 1) "  ⇒ 车机认可我们的 uid/pwd ✅" else "  ⇒ 车机**拒了**：凭据或密文不对")
                        if (code == 1) {
                            writeDiag("   ✓✓ 蓝牙认证通过")
                            retry = 0; afterAuth()
                        } else if (uidIdx + 1 < uidCands.size) {
                            // ★★★ 3.14.162：**先换 uid 候选** —— 这是「一次上机就过」的关键。
                            //   每个 uid 都要配一轮**新的 KA 挑战**（车机 vc 随本轮 G 变），
                            //   所以换 uid 等价于「换个身份重新握手」，而不是重发同一对帧（那样必被拒）。
                            uidIdx++
                            uid11 = uidCands[uidIdx]
                            kaReask = 0
                            writeDiag("   ✗ 认证码非 1 → 换 uid 候选 #${uidIdx + 1}/${uidCands.size} = $uid11（本机号码候选，重发 KA 帧要新挑战）")
                            sendKa()
                        } else if (kaReask < 2) {
                            // ★★★ 3.14.160：首轮被拒 ≠ 凭据错 —— 改成「重发 KA 帧取车机新挑战」。
                            //
                            //   铁证 = 2026-10-04 同一台车、同一把钥匙的**成功**序列：
                            //     第一轮 g2 出的 uid/pwd 帧被车机拒（code=40）；
                            //     **重发 KA 帧**后车机回一个新 `A5 5A 20`（新 g2）；
                            //     用新挑战重新出帧 ⇒ 车机回 code=1 通过。
                            //   而 3.14.152/153 收到 code≠1 后做的是「重发同一对 UserId/Pwd 帧」——
                            //   native 对固定会话态是**确定性**的，重发 = 必然再被拒（真机实测 3 次全 40）。
                            //   ⇒ 先取新挑战；新挑战也不认（kaReask 用尽）才退回重发密文帧。
                            kaReask++; retry = 0
                            writeDiag("   ✗ 认证码非 1 → 重发 KA 帧取车机新挑战（第 $kaReask 次）")
                            sendKa()
                        } else if (retry < maxRetry) {
                            writeDiag("   ✗ 认证码非 1（新挑战也未被认），重试 UserId/Pwd 帧")
                            retry++; sendUidPwd()
                        }
                    }
                    0x2B -> {
                        val flag = if (pl.size > 2) pl[2].toInt() and 0xFF else -1
                        writeDiag("   · 2bd8 flag=0x%02x（0x60=车机拒；1=进入控车阶段）".format(flag))
                        if (flag == 1) { writeDiag("   ✓ 2bd8=01 已进入控车阶段"); retry = 0; afterAuth() }
                        else if (stage == 2) writeDiag("   ✗ 认证被拒（2bd8=0x%02x）⇒ 凭据/密文不被车机接受".format(flag))
                    }
                    0x24 -> {
                        // ★★★ 3.15.71（用户 2026-10-11，用户反馈「锁车报成功、但车实际没锁」）：
                        //   判定**必须**加两道校验，否则上一步的结果帧会被当成本次动作成功。
                        //
                        //   实测 60EFAB265C7B 18:11:09：锁车那轮刚写完 2902 订阅 notify（stage 还停在 0）、
                        //   一帧控制帧都没发，就收到上一步（熄火 cmd=0x09）的结果帧 `A55A24E5 09 01`
                        //   ⇒ 旧代码只看「帧=0x24 且 code=1」⇒ finishOnce(success) ⇒
                        //     锁车帧从未发出、车没锁，却给用户报「锁车✓」。
                        //   成因：每一步动作都重开独立 GATT 链路，Android 在**订阅 notify 那一刻**
                        //   会把该特征上一次的值 replay 一次（与 DK 路径 3.14.144 同因，那里用 ctrlSent 兜）。
                        //   对照正常车 70AC08EC1AAA 14:01:40：关窗 `>> cmd=0x0C` → 回 24E5 **0C** 01；
                        //     锁车 `>> cmd=0x07` → 回 24E5 **07** 01 —— 回显与动作码一一对应。
                        //   ⚠ 与 3d00 不同：0x24 的第 3 字节是「指令回显」= 我方发出的 cmd
                        //     （官方实测 phone-20261002.log 13:36:48：发 0x05 回 05）⇒ 可硬校验；
                        //     3d00 的 action 是车机语义码（熄火发 09 回 0b，见 1393 注释）⇒ 不可校验。
                        //   宁可如实报「未回执行结果」，也绝不把上一步的帧当本步成功。
                        val echo = if (pl.size > 2) pl[2].toInt() and 0xFF else -1
                        val code = if (pl.size > 3) pl[3].toInt() and 0xFF else -1
                        if (stage < 3) {
                            writeDiag("   · 收到执行结果 0x24E5（指令回显=0x%02x）但本轮尚未发出控制帧 ⇒ 判定为上一步残留/订阅重放帧，忽略".format(echo))
                        } else if (echo != (cmdCode and 0xFF)) {
                            writeDiag("   · 收到执行结果 0x24E5（指令回显=0x%02x ≠ 本次动作 0x%02x）⇒ 非本动作结果，忽略".format(echo, cmdCode))
                        } else {
                            writeDiag("   ★ 执行结果 (0x24E5) code=$code（指令回显=0x%02x = 本次动作 ✓）".format(echo))
                            if (code == 1) fin(Result.success("蓝牙直控成功")) else fin(Result.failure(Exception("车机拒绝执行，code=$code")))
                        }
                    }
                    0x3D -> {
                        // ★ 3.15.71：同上 —— 未发控制帧时收到的 3d00 也是上一步残留/订阅重放
                        //   （对齐 DK 路径 :1395 的 `if (ctrlSent)` 判据）。⚠ 3d00 的 action 不可与
                        //   cmd 比对（1393 注释：熄火发 0x09、车机回 0x0b），故这里只查「有没有发过帧」。
                        if (stage < 3) {
                            writeDiag("   · 收到 3d00 但本轮尚未发出控制帧 ⇒ 判定为上一步残留/订阅重放帧，忽略")
                        } else {
                            writeDiag("   ★★ 车机执行确认 3d00")
                            fin(Result.success("蓝牙直控成功"))
                        }
                    }
                    else -> writeDiag("   · 下行帧 0x%02x（已记录）".format(pl[0].toInt() and 0xFF))
                }
            }

            // ★★★ 3.14.82：官方 `prepareLegacyHandshake()` = `setBluetoothVersion(1)` + `clearVerifyCode()`。
            //
            //   这一步**必须在造任何帧之前做**，否则 so 还停在别的协议版本上：
            //     · 3.14.79 实测 createAuthUserIdFrame 直接返回空、createAuthPwdFrame 产出错帧；
            //     · 只补 setBluetoothVersion(1) 之后，原厂 createUserIdFrame/createPwdFrame
            //       才会按老钥匙协议吐「5B B5 + 16B 密文 + F5 FA」。
            try {
                val ver = BtJniUtils.setBluetoothVersion(1)
                BtJniUtils.clearVerifyCode()
                writeDiag("   · so 协议版本 → 1（prepareLegacyHandshake，setBluetoothVersion 返回 $ver）+ clearVerifyCode ✅")
            } catch (t: Throwable) {
                writeDiag("   ⚠ setBluetoothVersion(1) 异常（继续尝试，密文帧可能造不出）：${t.javaClass.simpleName}: ${t.message}")
            }

            // ★★★ 3.14.108 修复（用户 2026-10-03 用户反馈：老钥匙扫完码后蓝牙仍不解锁）：
            //   **KA 帧改回动态生成** —— 3.14.84 把它写成抓包常量是本轮真正的回归。
            //
            //   为什么 3.14.84 判断错了（当时只看"帧是否逐字节一致"，没分清两种帧的性质）：
            //     · 官方 `buildLegacyVersionFrame()`（BydNativeKey 实现）**优先返回抓包常量** ——
            //       版本帧是"协议版本声明"，内容本就固定，所以三场抓包一致、车端接受。✅ 我们照做没错。
            //     · 官方 `buildLegacyKaFrame()`（:883）**只调 `createKaFrame(0,0,0)`，没有常量分支** ——
            //       KA 是密钥协商，官方参考实现 `BydKeyFrame.kaFrame()`（:305）里 bArr[3..14] 共 12 字节
            //       全部来自 `SecureRandom`（rb=nextInt(256) / rs=nextInt(65536)）。
            //       三场抓包的 kaReq 一致，只是**样本恰好同源**，不代表协议允许固定。
            //     ⇒ 固定常量 KA 帧 = 重放帧，车机新鲜性校验不过 → 直接沉默。
            //
            //   真机对照（同一台车、同一台手机）：
            //     · 3.14.82/83 发 so 动态 KA 帧 → 车机回 `A5 5A 20 …` ✅（原诊断工具注释存档）
            //     · 3.14.84~107 发常量 KA 帧 → 车机对 KA 帧**完全无应答** ❌（2026-10-03 日志）
            //   结论：这一步是"能过 → 过不去"的退化，回退到官方口径。
            versionFr = LegacyBleFrames.VERSION_FRAME
            kaFr = try {
                val f = BtJniUtils.createKaFrame(0, 0, 0)
                if (f != null && f.size == 20 &&
                    f[0] == 0x5A.toByte() && f[1] == 0xA5.toByte() && f[2] == 0xD0.toByte()
                ) {
                    writeDiag("   · KA 帧  = 原厂动态帧 ${LegacyBleFrames.hexOf(f)}（createKaFrame(0,0,0)，官方口径）")
                    f
                } else {
                    writeDiag("   ⚠ createKaFrame 外形不符（${f?.size ?: -1}B，期望 20B 5A A5 D0…）→ 回退抓包常量")
                    LegacyBleFrames.KA_FRAME
                }
            } catch (t: Throwable) {
                writeDiag("   ⚠ createKaFrame 异常（${t.javaClass.simpleName}: ${t.message}）→ 回退抓包常量")
                LegacyBleFrames.KA_FRAME
            }
            writeDiag("   · 版本帧 = 抓包常量 ${LegacyBleFrames.hexOf(versionFr)}（官方 buildLegacyVersionFrame 优先常量）")

            // ★ 2026-10-04：不再在主流程跑诊断（会搅动 so 会话态）——
            //   真实握手只保留纯净官方顺序；完整诊断（含凭据枚举）移到失败收尾时跑。
            //   凭据摘要已在上面那两行打过（uid11 / pwd14 来源）。

            try {
                val dev = adapter.getRemoteDevice(targetMac)
                gatt = dev.connectGatt(context, false, object : BluetoothGattCallback() {
                    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            writeDiag("已连接车机 GATT：${g.device.address}")
                            g.discoverServices()
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            writeDiag("车机 GATT 断开 (status=$status)")
                            fin(Result.failure(Exception("连接断开（蓝牙链路）")))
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
                            writeDiag("   · 无 notify 特征，直接发版本帧")
                            sendVersion()
                            h.postDelayed(ticker, STEP_MS)
                            return
                        }
                        g.setCharacteristicNotification(r, true)
                        val desc = r.getDescriptor(CLIENT_CONFIG_UUID)
                        if (desc == null) {
                            writeDiag("   · recv 无 2902，直接发版本帧")
                            sendVersion()
                            h.postDelayed(ticker, STEP_MS)
                        } else {
                            desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            writeDiag(">> 写 2902 描述符以使能 notify ...")
                            g.writeDescriptor(desc)
                        }
                    }

                    override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                        writeDiag("<< 2902 写入结果 status=$status —— 开始蓝牙握手（版本帧）")
                        sendVersion()
                        h.postDelayed(ticker, STEP_MS)
                    }

                    /**
                     * ★★★ 3.14.80：**写完成回调 —— 老钥匙写队列靠它放行下一帧**（见 pumpWrites）。
                     *
                     * 3.14.79 就是缺了这一步：UserId/Pwd 两帧背靠背写，第二帧必然 `⚠write=false`，
                     * 车机收不到 Pwd → 认证静默失败。
                     * ⚠ NO_RESPONSE 写**不保证**回调一定来，所以 pumpWrites 里还有 300ms 兜底。
                     */
                    override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                        if (!writing) return
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            writeDiag("   ⚠ $writingTag 写入回调 status=$status")
                        }
                        writing = false
                        // 帧间留一条缝：两帧贴太近，车机侧偶发吞帧
                        h.postDelayed({ if (!resumed) pumpWrites() }, 40)
                    }

                    override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                        val d = characteristic.value ?: return
                        onDown(d)
                    }
                }, BluetoothDevice.TRANSPORT_LE)
            } catch (t: Throwable) {
                fin(Result.failure(t))
            }
        }
    }

    /**
     * ★ 3.8.1：候选帧枚举 —— 连接车机后，把一串候选帧**依次**发出去，逐个记录车机响应。
     *
     * 背景：3.7.2 真机实测，发出 AppRnd 后 582ms 车机回的是一帧**固定不变、数据长度字段=0** 的帧，
     *   parseVehicleRndFrame 返回 null 且 outBuf 全零 → 该帧根本不是 VehicleRnd。
     *   公开论坛/资料查不到 BYD BLE3 协议层细节，故改为**枚举**：用 so 里真实存在的各个
     *   "首帧"构造函数逐个发给车机，看哪一个能换来**非空数据**的应答 —— 让车机自己给答案。
     *
     * @param frames 形如 [(名称, 帧字节)]，由调试页从"已生成的候选帧"文件读出
     */
    @SuppressLint("MissingPermission")
    suspend fun probeFrames(targetMac: String, frames: List<Pair<String, ByteArray>>): Result<Unit> = withContext(Dispatchers.IO) {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) return@withContext Result.failure(Exception("手机蓝牙未开启"))
        if (frames.isEmpty()) return@withContext Result.failure(Exception("候选帧为空 —— 请先点「① 生成候选帧」"))

        return@withContext suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            var isResumed = false
            var gattRef: BluetoothGatt? = null
            var sChar: BluetoothGattCharacteristic? = null
            var idx = 0
            var waiting = false
            var sentAt = 0L

            // ★ 3.8.1：每条帧都试两种写方式 —— 除"帧本身"之外最可能的变量。
            //   实测车机写特征 42590002 同时支持 WRITE 与 WRITE_NO_RESPONSE，
            //   Android 默认走"有响应写"，而车机侧可能只把"无响应写"当作真正的控车事务。
            val items: List<Triple<String, ByteArray, Boolean>> = frames.flatMap { (n, d) ->
                listOf(
                    Triple("$n 【有响应写】", d, false),
                    Triple("$n 【无响应写】", d, true)
                )
            }

            fun finish(res: Result<Unit>) {
                if (!isResumed) {
                    isResumed = true
                    handler.removeCallbacksAndMessages(null)
                    try { gattRef?.disconnect(); gattRef?.close() } catch (_: Exception) {}
                    cont.resume(res)
                }
            }

            // 局部函数支持自递归，故可直接在超时分支里调用 next()
            fun next() {
                if (isResumed) return
                if (idx >= items.size) {
                    writeDiag("════ 候选帧枚举结束（共 ${items.size} 次发送，已全部发出）════")
                    finish(Result.success(Unit))
                    return
                }
                val sc = sChar
                if (sc == null) { finish(Result.failure(Exception("无可用写特征"))); return }
                val (name, data, noResp) = items[idx]
                val myIdx = idx
                writeDiag("──── [${idx + 1}/${items.size}] 发送 $name (${data.size}B): " + data.joinToString("") { "%02x".format(it) })
                waiting = true
                sentAt = System.currentTimeMillis()
                sc.writeType = if (noResp) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                               else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                sc.value = data
                val okWrite = gattRef?.writeCharacteristic(sc) ?: false
                if (!okWrite) writeDiag("     ⚠ writeCharacteristic 返回 false")
                // 这一帧最多等 FRAME_WAIT_MS；到点没响应就推进到下一帧
                handler.postDelayed({
                    if (!isResumed && waiting && idx == myIdx) {
                        writeDiag("     ⏱ 本帧无响应（${FRAME_WAIT_MS}ms 超时），继续下一帧")
                        waiting = false
                        idx++
                        next()
                    }
                }, FRAME_WAIT_MS)
            }

            try {
                val dev = adapter.getRemoteDevice(targetMac)
                gattRef = dev.connectGatt(context, false, object : BluetoothGattCallback() {
                    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            writeDiag("已连接车机 GATT: ${gatt.device.address}")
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
                        if (ch == null) { finish(Result.failure(Exception("无匹配车控通道"))); return }
                        sChar = ch.send
                        val r = ch.recv
                        if (r != null) {
                            gatt.setCharacteristicNotification(r, true)
                            val desc = r.getDescriptor(CLIENT_CONFIG_UUID)
                            if (desc != null) {
                                desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                writeDiag(">> 写 2902 描述符以使能 notify ...")
                                gatt.writeDescriptor(desc)
                            } else {
                                writeDiag("recv 无 2902 描述符，直接开始枚举")
                                next()
                            }
                        } else {
                            writeDiag("无 notify 特征，直接开始枚举")
                            next()
                        }
                    }

                    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                        writeDiag("<< 2902 描述符写入结果 status=$status —— 开始枚举候选帧")
                        next()
                    }

                    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                        val data = characteristic.value ?: return
                        val dt = System.currentTimeMillis() - sentAt
                        writeDiag("     ⬅ 车机响应 (+${dt}ms) ${data.size}B: " + data.joinToString("") { "%02x".format(it) })
                        if (waiting) {
                            waiting = false
                            idx++
                            next()
                        } else {
                            writeDiag("     （上一帧已超时推进，这条算额外推送）")
                        }
                    }
                }, BluetoothDevice.TRANSPORT_LE)
            } catch (t: Throwable) {
                finish(Result.failure(t))
            }
        }
    }

    /**
     * 仅连接 + 发现服务 + 列出车机真实全部 UUID（含与 SDK 期望 UUID 的对比）。
     * 不需要钥匙，用于排查「握手失败 / 智能匹配不到」是不是 UUID 不对。
     */
    @SuppressLint("MissingPermission")
    suspend fun diagnoseServices(targetMac: String): Result<Unit> = withContext(Dispatchers.IO) {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            return@withContext Result.failure(Exception("手机蓝牙未开启"))
        }
        return@withContext suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            var isResumed = false
            var testGatt: BluetoothGatt? = null
            fun finish(res: Result<Unit>) {
                if (!isResumed) {
                    isResumed = true
                    try { testGatt?.disconnect(); testGatt?.close() } catch (_: Exception) {}
                    continuation.resume(res)
                }
            }
            val timeoutRunnable = Runnable { finish(Result.failure(Exception("连接车机超时(10s)"))) }
            handler.postDelayed(timeoutRunnable, TIMEOUT_MS)
            try {
                val dev = adapter.getRemoteDevice(targetMac)
                testGatt = dev.connectGatt(context, false, object : BluetoothGattCallback() {
                    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            writeDiag("✅ 已连接车机 GATT: ${gatt.device.address}")
                            gatt.discoverServices()
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            writeDiag("⚠ 车机 GATT 断开 (status=$status)")
                            finish(Result.failure(Exception("连接被断开")))
                        }
                    }
                    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            finish(Result.failure(Exception("服务发现失败: $status")))
                            return
                        }
                        handler.removeCallbacks(timeoutRunnable)
                        logServices(gatt)
                        val srv = runCatching { BtJniUtils.getServiceUUID() }.getOrDefault("?")
                        val send = runCatching { BtJniUtils.getSendCharacteristicUUID() }.getOrDefault("?")
                        val recv = runCatching { BtJniUtils.getReceiveCharacteristicUUID() }.getOrDefault("?")
                        writeDiag("── SDK(libJniBtLib.so) 期望的 UUID ──")
                        writeDiag("SVC =$srv")
                        writeDiag("SEND=$send")
                        writeDiag("RECV=$recv")
                        // ★ 修复旧版空串 contains 陷阱（srv 为空时 contains("") 恒真 → 误报 ✅）
                        val srvNorm = normUuid(srv)
                        val bydNorm = normUuid(BYD_CAR_SERVICE_UUID.toString())
                        val newNorm = normUuid(BYD_SERVICE_UUID_NEW.toString())
                        val newNorm16 = normUuid(BYD_SERVICE_UUID_NEW16.toString())
                        val hitSdk = srvNorm.isNotBlank() && gatt.services.any { normUuid(it.uuid.toString()) == srvNorm }
                        val hitByd = gatt.services.any {
                            val u = normUuid(it.uuid.toString())
                            u == bydNorm || u == newNorm || u == newNorm16
                        }
                        if (hitSdk) writeDiag("✅ 车机包含 native 期望的车控服务")
                        else if (hitByd) writeDiag("✅ 车机包含【内置 BYD 车控服务（老 $BYD_CAR_SERVICE_UUID / 新 $BYD_SERVICE_UUID_NEW）】")
                        else writeDiag("⚠ native 期望服务未命中，且车机不含内置 BYD 车控服务——请把上面的全部 SVC/CHR UUID 发给开发者定位")
                        finish(Result.success(Unit))
                    }
                }, BluetoothDevice.TRANSPORT_LE)
            } catch (t: Throwable) {
                handler.removeCallbacks(timeoutRunnable)
                finish(Result.failure(t))
            }
        }
    }
}

package com.qinl.car.pub.bluetooth
import com.qinl.car.pub.AppLog

import android.os.Handler
import android.os.SystemClock
import com.byd.aeri.projectCore.bluetooth.bean.RandomExchangeCmdResultResp
import com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils
import com.qinl.car.pub.CredentialManager
import com.qinl.car.pub.cloud.WatchChan

/**
 * 与车机做蓝牙认证时用的收发通道（由 BLE 客户端实现）。
 *
 * 铁律：写出去的就是 so 返回的整帧，一个字节都不改（不切帧、不改帧、不重算校验）。
 */
interface BleAuthIo {
    /** 原样写一帧给车机。 */
    fun write(frame: ByteArray)
    /** 订阅「车端完整帧」（20B：a55a/5b5b 头 + f5fa 尾）。回调在 BLE 线程，需自行切主线程。 */
    fun attachRx(listener: (ByteArray) -> Unit)
    fun detachRx()
}

/**
 * 车端收帧器：把 BLE 通知的分片拼回 20 字节完整帧，校验后交付 16 字节 payload。
 *
 * 规则与参考实现对齐：
 *   · 帧固定 20B
 *   · 头 [0..1] = 0xA55A 或 0xB55B（咚咚 HEADER_A=-23206 / HEADER_B=-19109）
 *   · 尾 [18..19] = 0xF5FA
 *   · crc8(frame, 0, 16) == frame[17]，不通过即丢弃
 *   · 交付 payload = frame[2..18)（16B）
 */
class BleFrameAssembler {
    private var pending = ByteArray(0)

    fun reset() { pending = ByteArray(0) }

    fun feed(chunk: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        pending = pending + chunk
        var i = 0
        while (true) {
            val r = extractOne(pending, i) ?: break
            out.add(r.first)
            i = r.second
        }
        if (i > 0) pending = pending.copyOfRange(i, pending.size)
        if (pending.size > 4096) pending = pending.copyOfRange(pending.size - 64, pending.size)
        return out
    }

    private fun extractOne(buf: ByteArray, from: Int): Pair<ByteArray, Int>? {
        var i = from
        while (i + 20 <= buf.size) {
            val h = ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            if (h != 0xA55A && h != 0xB55B) { i++; continue }
            val t = ((buf[i + 18].toInt() and 0xFF) shl 8) or (buf[i + 19].toInt() and 0xFF)
            if (t != 0xF5FA) { i++; continue }
            val frame = buf.copyOfRange(i, i + 20)
            val crc = try { BtJniUtils.crc8(frame, 0, 16) } catch (_: Throwable) { -1 }
            if (crc != (frame[17].toInt() and 0xFF)) { i++; continue }
            return Pair(frame.copyOfRange(2, 18), i + 20)
        }
        return null
    }
}

/**
 * 蓝牙认证会话 —— 参考实现 BleVehicleAuthSession 的原样移植。
 *
 * 两条链（全部走 so，软件侧不构造任何帧）：
 *
 *  DK 新钥匙：
 *    唤醒帧 → 200ms → AppRnd(keyNo) → [收应答码==ExchangeRandom → parseVehicleRndFrame → crc8==1 && keyState==1]
 *    → 180ms → createAuthenticationFrame(dk) → [收应答码==NewBtKeyAuth → parseAuthResultFrame==1] → 通过
 *
 *  老钥匙：
 *    唤醒帧 → 唤醒帧 → 400ms → createVersionFrame → [应答码==Version → parseVersion==1]
 *    → 200ms → createKaFrame → [应答码==KA → parseG2/parseVerifyCode/checkIkeyValid → setSocG2]
 *    → 180ms → createUserIdFrame(phone) → 180ms → createPwdFrame(pwd)
 *    → [应答码==BtKeyUserInfo && parseRespCtrlCodeResult==ReqCodePwdCheck && isUserInfoAuthPass==1] → 通过
 */
class BleAuthSession(
    private val io: BleAuthIo,
    private val handler: Handler,
    private val log: (String) -> Unit,
    private val onResult: (ok: Boolean, detail: String) -> Unit,
) {
    private companion object {
        /* ★★★ 3.26.26（用户 2026-11-24「再看一下原厂微动开关实现方案 老钥匙和dk的认证思路
           检查我们为什么慢？」）：**把固定延时压到原厂水平。**

           原厂链路的节奏（实测口径，逐条对齐）：
             · 唤醒① → 200ms → AppRnd / 唤醒②        （我们本来就一样）
             · 唤醒② → **200ms** → 版本帧             （我们 400ms，慢 200）
             · **版本应答到 → 立刻** KA                （我们 200ms，慢 200）
             · **KA 应答到 → 立刻** UserId             （我们 180ms，慢 180）
             · **UserId → 立刻** Pwd                   （我们 180ms，慢 180）
             · **carRnd 到 → 立刻** Authentication     （我们 180ms，慢 180）
           ⇒ 老钥匙一轮我们比原厂多 ~760ms，新钥匙多 ~180ms。这里全部压到 60ms
             （不是 0：留一点 ATT 写通道回收的余量，避免下一帧撞 mDeviceBusy 又补发 40ms）。 */
        /* ★★★ 3.26.100：下面这些「等多久」不再写死，也不让用户调 ——
           全部走 [AuthTuning]：下限 = 原厂协议值（版本/KA/认证结果 3000ms、随机数 2000ms、
           帧间隔 60ms），上限随这台车的实测应答自己长、连续成功后自己回落，按 VIN 落盘。
           现场依据：每台车回包速度不一样，写死一个紧值就会出现「车机只是慢半拍，我们先判死」。 */
        val AUTH_INTERVAL_MS: Long get() = AuthTuning.gapMs()      // 应答 → 下一帧
        val VERSION_TO_KA_MS: Long get() = AuthTuning.gapMs()      // 版本应答 → KA（同上）
        val WAKE_TO_APPRND_MS: Long get() = AuthTuning.wakeMs()      // 唤醒① → ② / AppRnd
        val SECOND_WAKE_TO_VERSION_MS: Long get() = AuthTuning.wakeMs() // 唤醒② → 版本帧（原厂 200）
        const val RETRY_APPRND_MS = 200L         // keyState≠1 → 换 keyNo 重发 AppRnd 的间隔

        /* ★★★ 3.21.30：**逐帧应答超时**（对应原厂 CommandDurationManager 的帧级预算）。
           数值见 [AuthTuning]：下限 3s/2s 对齐原厂，上限按本车实测自动长。 */
        val STEP_FAST_MS: Long get() = AuthTuning.appRndMs()      // 随机数交换
        val STEP_VER_MS: Long get() = AuthTuning.verMs()          // 老钥匙版本帧
        val STEP_KA_MS: Long get() = AuthTuning.kaMs()            // 老钥匙 KA
        val STEP_SLOW_MS: Long get() = AuthTuning.authMs()        // 口令帧 / DK 认证结果
    }

    @Volatile private var cancelled = false

    /** ★ 3.21.30：本条会话是否已交过结论（成功/失败只许一次，防止超时表与正常分支重复回调）。 */
    @Volatile private var finished = false

    private var sessionId = 0
    private var rx: ((ByteArray) -> Unit)? = null

    /** ★ 3.26.100：上一条帧写出的时刻 —— 只用来量「车机多久才回」，喂给 [AuthTuning]。 */
    private var sentAt = 0L

    /** 认证帧统一从这里出：记时刻 + 原样写（铁律：帧内容一个字节都不改）。 */
    private fun send(frame: ByteArray) {
        sentAt = SystemClock.elapsedRealtime()
        io.write(frame)
    }

    /** 最近一次 [send] 到现在的毫秒数（没有则 0）。 */
    private fun latencyMs(): Long =
        if (sentAt > 0L) SystemClock.elapsedRealtime() - sentAt else 0L

    /* ★★★ 3.20.71（diag-20261030-145204 定案）：**回调代次**。
       现场：4 轮认证里 3 轮「每一步都发两份帧」（版本→KA→用户ID→口令 全部 ×2），
       车机只认第一份，第二份把它推到下一格 ⇒ 两边错位 ⇒ 车机不再回包 ⇒ 15s 超时断开。
       根因不在 CAS（`authStarted` 只挡"开始认证"重入），而在 [attach]：
         `io.attachRx { handler.post { listener(payload) } }` —— 下行帧被重复上报一次时，
         两条都**已经 post 进 handler 队列**；`detach()` 只把 `rx` 置空，
         挡不住队列里已经排好的那一条。等它执行时 listener 还是旧闭包，
         于是又把状态机推进一步（并且把**下一步刚 attach 的** sink 一起 detach 掉）。
       ⇒ 每次 attach / detach 都换一代，回调执行时校验代次，过期一律丢弃。
         同一帧的第二份到达时，第一份已经 detach 过（代次已变）⇒ 第二份无效。 */
    @Volatile private var rxToken = 0

    /** ★ 3.16.2：本次 DK 会话的两个 8 字节随机数
     *  （carRandom8 取自车端 2ad6 应答 payload[3:11]；appRandom8 取自 AppRnd 帧[3:11]）。
     *  认证帧/控制帧要按「软件手表算法」构造时，需要它们与 dk 一起派生会话密钥。 */
    @Volatile var carRnd8: ByteArray? = null
    @Volatile var appRnd8: ByteArray? = null

    /* ★ 3.23.5：原厂 so 帧与 kaKey 帧已删除（113 次尝试 0 次成功），
       这里不再需要「原厂优先 + 软件回落」的两段式状态。认证帧唯一来源 = 软件手表算法。 */

    /** 收到新会话就废弃旧会话。 */
    fun cancel() {
        cancelled = true
        sessionId++
        detach()
    }

    private fun detach() {
        rxToken++            // ★ 3.20.71：让已 post 进 handler 队列的旧回调立即失效
        cancelStepTimeout()  // ★ 3.21.30：不再等这一步的回包了，短表一起撤
        rx?.let { io.detachRx() }
        rx = null
    }

    private fun alive(sid: Int) = !cancelled && sessionId == sid

    /* ★★★ 3.21.30：逐帧应答超时表。
       语义：**发出这一帧之后，多久之内必须收到对应 type 的回包**。
       到点没收到 → 直接判这一步失败（fail），由上层决定同连接重跑还是断开。
       只做超时检测，**不重发** —— 重发会在弱信号抖动时给车机塞两份帧，
       3.20.71 已经踩过「每一步发两份 → 车机只认第一份 → 两侧错位 → 永不再回包」的坑。 */
    private var stepTimer: Runnable? = null

    private fun cancelStepTimeout() {
        stepTimer?.let { handler.removeCallbacks(it) }
        stepTimer = null
    }

    private fun armStepTimeout(sid: Int, step: String, label: String, timeoutMs: Long) {
        cancelStepTimeout()
        val token = rxToken
        val r = Runnable {
            stepTimer = null
            if (!alive(sid) || rxToken != token || cancelled) return@Runnable
            // ★ 3.26.100：这一步真的超时了 ⇒ 教 [AuthTuning] 下次多给一点（只抬上限，不重发帧）
            AuthTuning.onTimeout(step)
            fail("$label 超时 ${timeoutMs}ms 无车机应答")
        }
        stepTimer = r
        handler.postDelayed(r, timeoutMs)
    }

    /**
     * 发起认证。
     * @param dk 蓝牙钥匙 dk（老钥匙可空）
     * @param authProto / authProtoState 云端下发的认证协议字段
     * @param empowerKeyNo 授权钥匙号（AppRnd 入参）
     */
    fun start(
        dk: String?,
        authProto: Int?,
        authProtoState: Int?,
        empowerKeyNo: Long?,
        phone: String?,
        pwd: String?,
    ) {
        cancel()
        cancelled = false
        finished = false
        val sid = ++sessionId

        try { BtJniUtils.clearVerifyCode() } catch (swE: Throwable) { AppLog.swallow("ble.auth:224", swE) }

        val dkBlank = dk.isNullOrBlank()
        val newKey = authProto == 1 && authProtoState == 1 && !dkBlank
        val proto = try {
            if (newKey) BtJniUtils.getBleTransitionProtocol() else BtJniUtils.getBleProtocol()
        } catch (_: Throwable) { -1 }
        val setVer = try { BtJniUtils.setBluetoothVersion(proto) } catch (_: Throwable) { -999 }
        log("newKey=$newKey authProto=$authProto state=$authProtoState hasDk=${!dkBlank} bleProto=$proto setVerResult=$setVer dkEmpty=$dkBlank")

        if (newKey) {
            ensureSpDks(dk!!, empowerKeyNo ?: 0L)
            sendFirstWakeNewKey(sid, dk, empowerKeyNo ?: 0L)
        } else sendFirstWakeOldKey(sid, phone, pwd)
    }

    /**
     * ★★★ 3.21.70：开跑前补齐 spVehiclieBtDKs。
     *
     * `createAuthenticationFrame(spVehiclieBtDKs)` 内部要做白盒解密，入参必须是那份
     * 「纯 base64、长度 4 的倍数」的加密钥匙串。这份件过去只在**扫码授权**时才重建，
     * 所以从未扫码过（或 3.14.0 之前的老装机）的本机一直是空 → so 解不出密钥 →
     * 认证帧必废 → 车机 2bd8=60。这正是「原厂帧被拒」的物理原因，跟钥匙域无关。
     *
     * 重建是纯本地白盒加密（wb_enc0 + libwbsk_crypto_tool），不联网。
     */
    private fun ensureSpDks(dk: String, keyNo: Long) {
        try {
            if (BydBleKeyManager.hasRealSpVehicleBtDks()) {
                // ★ 3.21.71：把 spDks 里真正参与 Algorithm2 派生的三要素打出来。
                //   原厂帧被 2bd8=60 拒，只剩「spDks 内容与本机 dk/userId 不匹配」这一个未排除变量。
                dumpSpDks("已就绪")
                return
            }
            val uid = CredentialManager.get(CredentialManager.BLE_WATCH_USER_ID, "").trim()
                .ifEmpty { CredentialManager.get(CredentialManager.BYD_USERNAME, "").trim() }
            val vin = CredentialManager.get(CredentialManager.BYD_VIN, "").trim()
            if (uid.isEmpty() || vin.isEmpty()) {
                log("⚠ spDks 缺失，且本机缺 userId/vin → 无法重建（仍走软件手表帧）")
                return
            }
            BydBleKeyManager.rebuildSpVehicleBtDks(uid, vin, dk, keyNo)
            val now = CredentialManager.get(CredentialManager.BLE_SP_VEHICLE_BT_DKS, "").trim()
            log("✓ spDks 已本地重建：${now.length} 字符（4 的倍数=${now.length % 4 == 0}）")
            dumpSpDks("重建后")
        } catch (t: Throwable) {
            log("⚠ spDks 重建异常：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * ★ 3.21.71：体检 spDks 的内容 —— 只打指纹，不打明文凭据。
     *
     * 目的：原厂帧（Algorithm2）被 2bd8=60 拒之后，剩下的唯一未排除变量就是
     * 「spDks 里的 userId / keyNumber / dk 是否与本机当前这把钥匙一致」。
     * so 是拿这份件做白盒解密再派生的，件里写错了，帧就一定对不上车机。
     */
    private fun dumpSpDks(tag: String) {
        try {
            val enc = CredentialManager.get(CredentialManager.BLE_SP_VEHICLE_BT_DKS, "").trim()
            val plain = WatchChan.c(enc)
            val o = org.json.JSONObject(plain)
            val uid = o.optString("userId")
            val arr = o.optJSONArray("btDKeyInfoList")
            val items = StringBuilder()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val e = arr.getJSONObject(i)
                    val d = e.optString("dk")
                    val v = e.optString("vin")
                    items.append("[").append(i).append("] keyNo=")
                        .append(e.optLong("keyNumber", -1))
                        .append(" dk指纹=").append(if (d.length >= 6) d.take(6) else d)
                        .append(" dk长度=").append(d.length)
                        .append(" vin尾4=").append(if (v.length >= 4) v.takeLast(4) else v)
                        .append("; ")
                }
            }
            val localDk = CredentialManager.get(CredentialManager.BLE_DK_KEY, "").trim()
            log("spDks($tag) len=${enc.length} userId=${if (uid.length > 6) uid.take(6) + "…" + uid.takeLast(4) else uid} " +
                "条目=${arr?.length() ?: 0} ${items}｜本机dk指纹=${localDk.take(6)}")
        } catch (t: Throwable) {
            log("⚠ spDks 体检失败：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ───────────────────────── DK 新钥匙 ─────────────────────────

    private fun sendFirstWakeNewKey(sid: Int, dk: String, keyNo: Long) {
        val wake = try { BtJniUtils.createWakeUpFrame() } catch (t: Throwable) { fail("createWakeUpFrame: ${t.message}"); return }
        if (wake == null || wake.isEmpty()) { fail("createWakeUpFrame null"); return }
        log("唤醒帧 len=${wake.size} hex=${hex(wake)}")
        send(wake)
        // 参考：onWriteSuccess → postDelayed(200ms) → createAppRndFrame(keyNo)
        handler.postDelayed({
            if (!alive(sid)) return@postDelayed
            // ★ =96 死循环根本修复：用「候选列表 + 当前下标」驱动整轮握手。
            //   keyState≠1 与 认证结果≠1(=96 拒签) 都推进下标换下一 keyNo，
            //   候选耗尽才判死 —— 不再只在 keyState≠1 时才换槽。
            val cands = keyNoCandidates(keyNo.toInt())
            log("DK 候选 keyNo 序列：${cands.joinToString("/")}（存值=${keyNo.toInt() and 0xFF}）")
            startDkHandshake(sid, dk, cands, 0)
        }, WAKE_TO_APPRND_MS)
    }

    /** 用候选列表第 [idx] 个 keyNo 发起一轮「AppRnd 交换 → 认证帧」握手。
     *  失败（keyState≠1 或 认证=96 拒签）由各自回调推进 [idx] 重发下一候选，同连接复用。 */
    private fun startDkHandshake(sid: Int, dk: String, cands: List<Int>, idx: Int) {
        val k = cands[idx].coerceIn(0, 255).toByte()
        val appRnd = try { BtJniUtils.createAppRndFrame(k) } catch (t: Throwable) { fail("createAppRndFrame: ${t.message}"); return }
        if (appRnd == null || appRnd.isEmpty()) { fail("createAppRndFrame null"); return }
        log("AppRnd len=${appRnd.size} keyNo=${k.toInt() and 0xFF} hex=${hex(appRnd)}")
        expectNewKeyRandomThenAuth(sid, dk, cands, idx, appRnd)
    }

    /**
     * ★★★ 3.16.31（2026-10-17，PLATE_0013 02:00:00:00:00:13 实机日志铁证）：
     *   **keyNo 脏值自愈** —— 车机回 keyState=0x00 时不再直接判死，换槽位重试。
     *
     *   证据：同一台车、同一把 dk（15DB4A…C443）
     *     · v3.14.198（硬传 keyNo=0）→ keyState=0x1 → 解锁/熄火/锁车/关窗 全成功；
     *     · v3.16.27（读 BLE_KEY_NO=2）→ 车机回 `a55a2ad6 00 ffffffffffffffff 01…`
     *       （keyState=0 且 carRandom 全 FF = 车机拒绝，未生成随机数）。
     *   根因：云端不给 empowerBluetoothKeyNo 时 `saveWatchAuth` 沿用历史残留值，
     *   而重建 spVehiclieBtDKs 用的是 `keyNo ?: 0` ⇒ 两处口径打架。
     *
     *   候选序（全量日志实测的合法槽位）：[存值] → 0 → 1。keyNo=0/1 都验证过能过。
     *   同一 GATT 连接内重发，成功后回写 BLE_KEY_NO 并重建 spDks，下次零成本。
     */
    private fun expectNewKeyRandomThenAuth(sid: Int, dk: String, cands: List<Int>, idx: Int, appRnd: ByteArray) {
        val expect = codeOf { BtJniUtils.getBtResponseCodeExchangeRandom() }
        attach(sid, "appRnd", "AppRnd 随机数应答", STEP_FAST_MS) { payload ->
            val type = codeOf { BtJniUtils.parseRespTypeCodeResult(payload) }
            if (type != expect) return@attach
            val resp = RandomExchangeCmdResultResp()
            val ok = try { BtJniUtils.parseVehicleRndFrame(resp, payload) } catch (_: Throwable) { false }
            val crc = resp.crc8CheckResult.toInt() and 0xFF
            val ks = resp.keyState.toInt() and 0xFF
            log("随机数应答 type=0x${type.toString(16)} parseOk=$ok crc8=0x${crc.toString(16)} keyState=0x${ks.toString(16)}")
            if (!ok || crc != 1) { fail("随机数交换失败 parseOk=$ok crc8=$crc"); return@attach }
            if (ks != 1) {
                // 车机明确说「这个槽位没有钥匙」→ 换下一个候选 keyNo 再问一次
                val bad = cands[idx]
                if (idx + 1 >= cands.size) {
                    fail("钥匙未激活 keyState=0x${ks.toString(16)} —— keyNo 候选 ${cands.joinToString("/")} 全部被车机拒绝")
                    return@attach
                }
                val next = cands[idx + 1]
                log("⚠ keyState=0x${ks.toString(16)}：keyNo=$bad 车机不认 → 换 keyNo=$next 重发 AppRnd（同连接）")
                // ★ 审查报告8-1（3.26.207）：重试前先 detach —— attach 着的回调还活着时，
                //   车机再来一份重复通知会再排一个 200ms 重试 → 同一连接并行两轮握手。
                //   成功路径（下面 ks==1）本来就有同款 detach；重发前没有任何在途帧，detach 是安全的。
                detach()
                handler.postDelayed({
                    if (!alive(sid)) return@postDelayed
                    startDkHandshake(sid, dk, cands, idx + 1)
                }, RETRY_APPRND_MS)
                return@attach
            }
            detach()
            AuthTuning.noteLatency("appRnd", latencyMs())
            if (idx > 0) learnKeyNo(dk, cands[idx])
            val goodAppRnd = appRnd
            handler.postDelayed({
                if (!alive(sid)) return@postDelayed
                /* ★★★ 3.23.5（用户 2026-11-13「原厂帧纯粹没用，直接删除」）：
                   **原厂 so 帧 + kaKey 帧这两条造帧路径整条删除，只留软件手表算法。**

                   依据是 65 个诊断包、113 次尝试的统计，不是感觉：
                     · 3.21.70 引入原厂帧之前（3.20.83 ~ 3.21.66）：190 次认证全走软件帧，0 次失败；
                     · 3.21.70 之后：原厂帧 113 次尝试、**0 次成功**。每一台车的节奏都是
                       原厂帧 → 2bd8=60(96) → 回落软件帧 → 通过；成功次数与被拒次数一一对应。
                   它宣称的收益（进手机域拿 0x23/0x26 的 5Hz 推送）**一次也没兑现过** ——
                   所有包里都没出现过 5Hz 的 0x23。代价倒是实打实：
                     ① 每次认证多烧 1.6 秒；
                     ② 96 那一下会把会话关掉，遇到"被拒就关会话"的车机
                        （realme / PLATE_0022），后手软件帧也一并死 —— 13 分钟 77 轮全灭。
                   ⇒ 删。以后想再试手机域，另起一条独立实验，不要再挂在认证主路径上。 */
                val car8 = if (payload.size >= 11) payload.copyOfRange(3, 11) else null
                val app8 = if (goodAppRnd.size >= 11) goodAppRnd.copyOfRange(3, 11) else null
                carRnd8 = car8
                appRnd8 = app8
                val authFrame = try {
                    if (car8 != null && app8 != null) WatchBleCrypto.buildAuthFrame(dk, car8, app8) else null
                } catch (t: Throwable) {
                    log("⚠ 软件手表算法异常：${t.javaClass.simpleName}: ${t.message}"); null
                }
                if (authFrame == null || authFrame.isEmpty()) {
                    fail("软件手表算法没造出认证帧"); return@postDelayed
                }
                log("认证帧=软件手表算法 ${authFrame.size}B " + hex(authFrame))
                expectNewKeyAuthResult(sid, dk, cands, idx)
                send(authFrame)
            }, AUTH_INTERVAL_MS)
        }
        send(appRnd)
    }

    private fun expectNewKeyAuthResult(sid: Int, dk: String, cands: List<Int>, idx: Int) {
        val expect = codeOf { BtJniUtils.getBtResponseCodeNewBtKeyAuth() }
        attach(sid, "auth", "DK 认证结果", STEP_SLOW_MS) { payload ->
            val type = codeOf { BtJniUtils.parseRespTypeCodeResult(payload) }
            if (type != expect) return@attach
            val r = try { BtJniUtils.parseAuthResultFrame(payload) and 0xFF } catch (_: Throwable) { -1 }
            if (r != 1) {
                // ★ =96 死循环根本修复：认证帧被拒(签名不过) 时也换下一个候选 keyNo 重试，
                //   不再只在 keyState≠1 时才换槽。槽是活的(keyState=1)但密钥不匹配时，
                //   必须换 keyNo 让车机用对应槽的密钥验签（C346BEEA7FE2 实测 keyNo=3 死循环、
                //   keyNo=2 一次过 —— 候选必须覆盖 2/3）。
                val bad = cands[idx]
                if (idx + 1 >= cands.size) {
                    fail("新钥匙认证结果=$r（成功应为 1）—— keyNo 候选 ${cands.joinToString("/")} 全部被车机拒签")
                    return@attach
                }
                val next = cands[idx + 1]
                log("⚠ 认证结果=$r：keyNo=$bad 车机拒签 → 换 keyNo=$next 重发 AppRnd（同连接）")
                handler.postDelayed({
                    if (!alive(sid)) return@postDelayed
                    startDkHandshake(sid, dk, cands, idx + 1)
                }, RETRY_APPRND_MS)
                return@attach
            }
            detach()
            AuthTuning.noteLatency("auth", latencyMs())
            log("DK 认证通过 parseAuthResultFrame=1")
            ok("DK 认证通过")
        }
    }

    // ───────────────────────── 老钥匙 ─────────────────────────

    private fun sendFirstWakeOldKey(sid: Int, phone: String?, pwd: String?) {
        val wake = try { BtJniUtils.createWakeUpFrame() } catch (t: Throwable) { fail("createWakeUpFrame: ${t.message}"); return }
        if (wake == null || wake.isEmpty()) { fail("createWakeUpFrame null"); return }
        log("唤醒① len=${wake.size} hex=${hex(wake)}")
        send(wake)
        /* ★★★ 3.24.15（用户 2026-11-17「看一下老钥匙认证思路 我感觉我们的有问题」）：
           **唤醒①→② 原来只等 50ms，太快了。**
           DK 新钥匙这条路走的是 [WAKE_TO_APPRND_MS]=200ms（下方 sendFirstWakeNewKey 用的就是它），
           只有老钥匙这里写死 50ms。车机刚被第一条唤醒帧叫醒，ATT 层还在恢复，
           第二条 50ms 就到 —— 很可能被当成重复帧丢掉。
           而版本帧紧跟在第二条后面 400ms 发出，车机状态机没进到「等版本帧」那一格，
           于是版本帧发出去、一个字节都不回（现场 90 次开始 / 304 次版本帧超时就是这么来的）。
           ⇒ 与 DK 路径、原厂节奏统一成 200ms。 */
        handler.postDelayed({
            if (!alive(sid)) return@postDelayed
            sendSecondWakeOldKey(sid, phone, pwd)
        }, WAKE_TO_APPRND_MS)
    }

    private fun sendSecondWakeOldKey(sid: Int, phone: String?, pwd: String?) {
        val wake = try { BtJniUtils.createWakeUpFrame() } catch (t: Throwable) { fail("createWakeUpFrame②: ${t.message}"); return }
        if (wake == null || wake.isEmpty()) { fail("createWakeUpFrame② null"); return }
        log("唤醒② len=${wake.size} hex=${hex(wake)}")
        send(wake)
        handler.postDelayed({
            if (!alive(sid)) return@postDelayed
            sendVersionFrame(sid, phone, pwd)
        }, SECOND_WAKE_TO_VERSION_MS)
    }

    private fun sendVersionFrame(sid: Int, phone: String?, pwd: String?) {
        val f = try { BtJniUtils.createVersionFrame() } catch (t: Throwable) { fail("createVersionFrame: ${t.message}"); return }
        if (f == null || f.isEmpty()) { fail("createVersionFrame null"); return }
        log("版本帧 len=${f.size} hex=${hex(f)}")
        val expect = codeOf { BtJniUtils.getBtResponseCodeVersion() }
        attach(sid, "ver", "版本帧应答", STEP_VER_MS) { payload ->
            val type = codeOf { BtJniUtils.parseRespTypeCodeResult(payload) }
            if (type != expect) return@attach
            val ver = try { BtJniUtils.parseVersion(payload) } catch (_: Throwable) { -1 }
            if (ver != 1) { fail("版本号 ver=$ver（应为 1）"); return@attach }
            detach()
            AuthTuning.noteLatency("ver", latencyMs())
            handler.postDelayed({
                if (!alive(sid)) return@postDelayed
                sendKaAgreement(sid, phone, pwd)
            }, VERSION_TO_KA_MS)
        }
        send(f)
    }

    private fun sendKaAgreement(sid: Int, phone: String?, pwd: String?) {
        val f = try { BtJniUtils.createKaFrame() } catch (t: Throwable) { fail("createKaFrame: ${t.message}"); return }
        if (f == null || f.isEmpty()) { fail("createKaFrame null"); return }
        log("KA 帧 len=${f.size} hex=${hex(f)}")
        val expect = codeOf { BtJniUtils.getBtResponseCodeKA() }
        attach(sid, "ka", "KA 帧应答", STEP_KA_MS) { payload ->
            val type = codeOf { BtJniUtils.parseRespTypeCodeResult(payload) }
            if (type != expect) return@attach
            val g2 = try { BtJniUtils.parseG2(payload) } catch (_: Throwable) { -1 }
            val verify = try { BtJniUtils.parseVerifyCode(payload) } catch (_: Throwable) { -1 }
            log("KA 应答 g2=$g2 verify=$verify len=${payload.size}")
            if (g2 == -1 || g2 == 0 || verify == -1 || verify == 0) { fail("KA 应答解析失败 g2=$g2 verify=$verify"); return@attach }
            if (payload.size > 9) {
                val st = payload[9].toInt() and 0xFF
                if (st != 0 && st != 0xFF) { fail("KA 应答 status[9]=0x${st.toString(16)}"); return@attach }
            }
            if (phone.isNullOrEmpty() || pwd.isNullOrEmpty()) { fail("KA 后需用户鉴权：缺 phone/pwd"); return@attach }
            // ★★★ 3.16.17（2026-10-16 PLATE_0002 实锤）★
            //   老钥匙链路**不做** checkIkeyValid 本地自检拦截 —— 它的 crc 只对内置钥匙物料有效，
            //   真实扫码钥匙恒返回 0（当日日志 12/12 全 0）。在 KA 之后 fail+return 会把随后的
            //   「用户ID帧 / 口令帧」整条掐掉 ⇒ 车机永远收不到认证帧
            //   （日志实证：用户ID帧 / 口令帧 / 0x21E2 / isUserInfoAuthPass 出现次数**全为 0**）。
            //   对照 3.15.83：老钥匙链 feedKa() 只做 clearVerifyCode + parseG2 + parseVerifyCode + setSocG2，
            //   全程不调 checkIkeyValid；其 build.gradle:177-179 原文
            //   「checkIkeyValid 的 crc(-842905528) 只对内置钥匙有效 → 真实钥匙下跳过该本地自检
            //     （它本来就不阻断流程）」，并以车机 0x21E2==1 / isUserInfoAuthPass==1 为唯一判据。
            //   ⇒ 这里只记一行日志，无论取值多少都**继续**发 UserId/Pwd 帧。
            val ck = try { BtJniUtils.checkIkeyValid(phone, pwd, verify) } catch (_: Throwable) { -1000 }
            log("checkIkeyValid → $ck（仅记录，不拦截；老钥匙以车机应答为准）")
            // ★ 注意：setSocG2 仍是**必需**的（喂会话 G_dh，供 createUserIdFrame/createPwdFrame 派生密文），
            //   失败也不 return —— 让它照常往下走，由车机应答决定成败。
            try { BtJniUtils.setSocG2(g2) } catch (t: Throwable) { log("⚠ setSocG2 异常（继续）：${t.message}") }
            detach()
            AuthTuning.noteLatency("ka", latencyMs())
            handler.postDelayed({
                if (!alive(sid)) return@postDelayed
                sendUserIdThenPwd(sid, phone, pwd)
            }, AUTH_INTERVAL_MS)
        }
        send(f)
    }

    private fun sendUserIdThenPwd(sid: Int, phone: String, pwd: String) {
        val f = try { BtJniUtils.createUserIdFrame(phone) } catch (t: Throwable) { fail("createUserIdFrame: ${t.message}"); return }
        if (f == null || f.isEmpty()) { fail("createUserIdFrame null"); return }
        log("用户ID帧 len=${f.size} hex=${hex(f)}")
        send(f)
        handler.postDelayed({
            if (!alive(sid)) return@postDelayed
            sendPwdFrame(sid, pwd)
        }, AUTH_INTERVAL_MS)
    }

    private fun sendPwdFrame(sid: Int, pwd: String) {
        val f = try { BtJniUtils.createPwdFrame(pwd) } catch (t: Throwable) { fail("createPwdFrame: ${t.message}"); return }
        if (f == null || f.isEmpty()) { fail("createPwdFrame null"); return }
        log("口令帧 len=${f.size} hex=${hex(f)}")
        val expectType = codeOf { BtJniUtils.getBtResponseCodeBtKeyUserInfo() }
        val expectCtrl = codeOf { BtJniUtils.getBtReqCodePwdCheck() }
        log("口令帧已发；等认证应答（type 期望 0x${expectType.toString(16)} / ctrl 期望 0x${expectCtrl.toString(16)}）")
        attach(sid, "auth", "口令帧认证应答", STEP_SLOW_MS) { payload ->
            val type = codeOf { BtJniUtils.parseRespTypeCodeResult(payload) }
            // ★ 3.16.17：认证阶段把每一帧都记下来 —— 车机认/拒的唯一证据就在这几行。
            log("认证阶段下行 type=0x${type.toString(16)} len=${payload.size}")
            if (type != expectType) return@attach
            val ctrl = try { BtJniUtils.parseRespCtrlCodeResult(payload).toInt() and 0xFF } catch (_: Throwable) { -1 }
            if (ctrl != expectCtrl) return@attach
            val pass = try { BtJniUtils.isUserInfoAuthPass(payload) } catch (_: Throwable) { 0 }
            if (pass != 1) { fail("isUserInfoAuthPass=$pass"); return@attach }
            detach()
            AuthTuning.noteLatency("auth", latencyMs())
            log("老钥匙用户鉴权通过 isUserInfoAuthPass=1")
            ok("老钥匙认证通过")
        }
        send(f)
    }

    // ───────────────────────── 工具 ─────────────────────────

    /** keyNo 候选序列：先把存值放最前（零成本命中），再穷举全部合法槽位 0/1/2/3。
     *  ★ 旧版只列 [存值,0,1]，漏掉 keyNo=2/3 —— 实测有车机的授权槽恰在 2/3
     *   （C346BEEA7FE2：keyNo=3 恒定拒签、keyNo=2 一次过），导致换槽自愈永远试不到对的槽。
     *   现在穷举全部 4 槽，任一槽被车机受理即停。 */
    private fun keyNoCandidates(stored: Int): List<Int> {
        val out = LinkedHashSet<Int>()
        out.add(stored.coerceIn(0, 255))
        for (s in listOf(0, 1, 2, 3)) out.add(s)
        return out.toList().take(5)
    }

    /**
     * 重试成功 → 把生效的 keyNo 钉进本机，并按同一 keyNo 重建 spVehiclieBtDKs。
     * 必须成对更新：`createAuthenticationFrame` 从 spDks 里取 dk 时按 keyNumber 索引，
     * 两处不一致会重演 2bd8 拒绝。
     */
    private fun learnKeyNo(dk: String, no: Int) {
        try {
            CredentialManager.put(CredentialManager.BLE_KEY_NO, no.toString())
            CredentialManager.put(CredentialManager.BLE_KEY_NO_FP, dk.trim().take(8).uppercase())
            val uid = CredentialManager.get(CredentialManager.BLE_WATCH_USER_ID, "").trim()
            val vin = CredentialManager.get(CredentialManager.BLE_WATCH_VIN, "").trim()
                .ifEmpty { CredentialManager.get(CredentialManager.BYD_VIN, "").trim() }
            if (uid.isNotEmpty() && vin.isNotEmpty()) {
                BydBleKeyManager.rebuildSpVehicleBtDks(uid, vin, dk, no.toLong())
                log("✓ keyNo 自愈成功 = $no（已回写本机 + spVehiclieBtDKs 按 $no 重建）")
            } else {
                log("✓ keyNo 自愈成功 = $no（已回写本机；缺 uid/vin，spDks 未重建）")
            }
        } catch (t: Throwable) {
            log("⚠ keyNo 自愈回写失败：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * ★ 3.21.30：等回包 + 逐帧超时。
     * @param label 这一步叫什么（日志用，超时行会带上）
     * @param timeoutMs 多久没等到对应回包就判这一步失败；<=0 表示不设表（老行为）
     */
    private fun attach(
        sid: Int,
        step: String,
        label: String,
        timeoutMs: Long,
        listener: (ByteArray) -> Unit,
    ) {
        detach()
        rx = listener
        val token = ++rxToken
        io.attachRx { payload ->
            /* ★ 3.20.71：代次校验必须在 handler **执行时**做（不能只在 post 时）——
               同一帧重复上报的第二份，是在第一份触发 detach 之前就排进队列的。 */
            handler.post { if (alive(sid) && rxToken == token) listener(payload) }
        }
        if (timeoutMs > 0) armStepTimeout(sid, step, label, timeoutMs)
    }

    private inline fun codeOf(block: () -> Byte): Int =
        try { block().toInt() and 0xFF } catch (_: Throwable) { -1 }

    private fun ok(detail: String) {
        if (finished) return
        finished = true
        cancelStepTimeout()
        AuthTuning.onSuccess()
        onResult(true, detail)
    }

    private fun fail(detail: String) {
        // ★ 3.21.30：一次会话只允许交一次结论 —— 超时短表和正常失败可能同时到点。
        if (finished) return
        finished = true
        cancelStepTimeout()
        log("认证失败：$detail")
        onResult(false, detail)
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
}

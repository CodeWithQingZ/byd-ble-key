package com.qinl.car.pub.byd
import com.qinl.car.pub.AppLog

import com.qinl.car.pub.AdvancedConfig

import kotlinx.coroutines.delay
import java.util.UUID

/**
 * 比亚迪云 **业务层**：控车 + 车况 + 空调状态。
 *
 * 参照服务器上真正跑的那份 `qinl-srv/byd_service.py`（1011 行），
 * 不是 2026-09-13 的旧稿 —— 两者在 `off` / 唤醒 / timeSpan 默认值上**不一致**，
 * 差异与取舍记录在 `byd_kotlin/移植蓝图.md` §4.2.1。
 *
 * ★ 本文件只做「拼报文 + 编排时序」，加密与传输全在 [BydCloud]。
 * ★ 每个 inner 的字段顺序都是**逐条参照**的：字节序一变签名就错。
 */
internal object BydCar {

    // ── 动作表（`byd_service.py:94`，逐条参照）─────────────────────────
    private val CMDS: Map<String, Pair<String, String?>> = mapOf(
        "lock" to ("LOCKDOOR" to "1005"),
        "unlock" to ("OPENDOOR" to "1006"),
        // ★ 开空调 = OPENAIR 直接开启（remoteMode=4）。带 functionNo 会被云回 code=2。
        "ac_on" to ("OPENAIR" to null),
        "ac_off" to ("CLOSEAIR" to "1001"),
        "flash" to ("FLASHLIGHTNOWHISTLE" to "1008"),
        "find" to ("FINDCAR" to "1007"),
        "windows" to ("CLOSEWINDOW" to "1026"),
        // ★★★ 3.16.30 修复：车窗透气（DOWNWINDOW）。
        //   3.15.114 只给 **watch/扫码通道** 补了这一项（WatchCloud.kt），
        //   账户直连的 BydCar.CMDS 一直漏收 ⇒ 账号模式点「车窗透气」必抛
        //   `unknown_cmd 未知指令：air_vent`（3.16.29 全量日志里 100% 复现，非偶发）。
        //   动作名与 watch 域一致，云端不带 functionNo。
        //   ⚠ 云端对 DOWNWINDOW 只在熄火态放行，回 code=283 属正常业务拒绝，不是协议错。
        "air_vent" to ("DOWNWINDOW" to null),
        "start" to ("RUNENGINENODRIVE" to null),
        // ⚠ 这个值**实际用不到**：name=="off" 走 [powerOff] 独立分支（REMOTEPOWER）。
        //   保留是为了与 Python 的 CMDS 表一致，`cmdNames()` 里也仍然列出 off。
        "off" to ("VPDREMOTEPOWER" to null),
        "trunk_open" to ("OPENTRUNK" to null),
        // ★★★ 3.15.69（用户 2026-10-11 拿官方 App 截图纠正："他明显是支持的"）：
        //   **云端本来就有「关后备箱」** —— RemoteCommand 枚举里
        //   `CLOSEAIR / CLOSETRUNK / CLOSEWINDOW` 三个相邻（同一枚举、字符串池字母序连排），
        //   其他成熟实现也把 `CLOSETRUNK` 当一等动作（BydCommands.CLOSE_TRUNK，蓝牙帧 24=0x18）。
        //   ⇒ 之前的"云端无此指令"是**我方动作表漏收**，不是云端限制。现已补上。
        "trunk_close" to ("CLOSETRUNK" to null),
        /* ★★★ 3.26.146：**前备箱**（FRONTHATCH / CLOSEFRONTHATCH）。
           名字不是编的 —— 3.24.51 从官方 dex 对表拿到（`FRONTHATCH` 命中、
           当时猜的 `OPENFRUNK` 0 次命中）。官方 App 同族能力组叫
           `POWER_FRUNK_CONTROLS_WITH_CONFIRMATION`，说明"前备箱"在官方是一等动作。
           ⚠ 3.24.53 用这两个词在实车试过没成功，11-20 整块删掉了；
             但那次**没有区分"词不对"和"这台车没有前备箱"**（车况 forehold 恒 0）。
             现在恢复了车况位解析（BydLocal.frunk_open），失败会明确落在"车没这个功能"上，
             不再是黑盒。close 还带一个候选链（见 CMD_ALT）—— CLOSEFRONTHATCH 是 9.18.1
             才有的新词，老云端不认时退回 FRONTHATCH 由车机自己判方向。 */
        "frunk_open" to ("FRONTHATCH" to null),
        "frunk_close" to ("CLOSEFRONTHATCH" to null),
        "booking_air" to ("BOOKINGAIR" to null),
        "BOOKINGAIR" to ("BOOKINGAIR" to null),
        // ★★★ 3.21.83：座椅加热 / 座椅通风 / 方向盘加热（`VENTILATIONHEATING`）。
        //   枚举值来自协议字段表的 RemoteCommand（同名），参数见 [seatParams]。
        "seat_climate" to ("VENTILATIONHEATING" to null),
    )

    /** 只有这些码才算「这版接口/参数不被接受」→ 值得换下一套接口再试（预约充电 v3 → v1）。
     *  其余（如 3=PIN 错、780=没填 PIN、283=要熄火）换接口也没用，直接抛。 */
    private val RETRYABLE_CODES = setOf("", "2", "226", "230", "240", "242")

    /**
     * ★★★ 3.26.146：**命令词候选链** —— 只给「同一个动作在云端有多个可能的 commandType」用。
     *
     * 现在只有一条：`frunk_close`。官方 9.18.1 才有 `CLOSEFRONTHATCH`，老云端可能不认
     * （回 226/230/242 = 没这个枚举）；退回 `FRONTHATCH` 让车机按当前状态自己判方向
     * （**我方推测、未经验证**：前备箱可能一个词开合两用 —— 没有实车证据，
     *   只是"没有第二个词可选"时的退路；它可能把「关」变成「再开一次」，故必须在日志里
     *   记 `alt_used`，回执也按实际发出去的词查，失败要如实报，不能当成关成功）。
     *   ⚠ 副作用已知：真走到退路且车确实执行了 FRONTHATCH，这次「关」实际是「开」。
     *     卡片会按回执如实刷新（云端车况 forehold=1），不会假装关上。
     *
     * ⚠ 只在 [RETRYABLE_CODES] 时换词 —— PIN 错 / 没填 PIN / 车端明确拒绝时换词重发
     *   只是把同一个错动作再发一遍，还会多扣一次配额。
     */
    private val CMD_ALT: Map<String, List<String>> = mapOf(
        "frunk_close" to listOf("CLOSEFRONTHATCH", "FRONTHATCH"),
    )

    /**
     */

    /** 控制 inner 固定补的三项（协议标定口径）。 */
    private val CONTROL_EXTRA = arrayOf(
        "source" to "app",
        "tboxVersion" to "3",
        "asyncControl" to "1",
    )

    /**
     * ★ 2026-10-01 删除「分钟 → timeSpan 档(1~5)」映射表。
     *
     * 新版参考实现（实车验证）证明 **timeSpan 的单位就是分钟数**
     * （`BydAirParams.minutesToSpan` = clamp(分钟, 1, 60)）。
     * 旧映射等于「设 20 分钟只开 3 分钟」—— 直接发分钟数即可，不再需要这张表。
     */

    const val DEFAULT_TEMP_C = 21.0
    const val DEFAULT_MINUTES = 20

    /** `OnlineState.OFFLINE`（models/realtime.py:23）。⚠ 是 2，不是 0。 */
    private const val OFFLINE_VALUE = 2.0

    // ── 车况轮询参数（`byd_service.py:317`）─────────────────────────────
    private val REALTIME_POLL_TIMES: Int get() = AdvancedConfig.int("cloud.realtimePollTimes")

    /**
     * ★★★ 3.14.68：2000 → **1500**，**对齐服务端参考实现**。
     *
     * 服务端参考实现的 get_vehicle_realtime() 签名就是
     * `poll_interval: float = 1.5` —— 这是比亚迪云「车机把数推上来」的实测经验值。
     * 本地化时手写成 2 秒，凭空多等 0.5 秒/轮（`brief()` 一轮轮询 1~3 次 ⇒ 多等 0.5~1.5 秒）。
     * 对齐库值不改变任何行为语义，纯粹是"别比原厂实现还慢"。
     */
    private const val REALTIME_POLL_MS = 1_500L
    private const val TRUNK_PRE_UNLOCK_WAIT_MS = 2_000L
    /**
     * ★ 3.14.101：PIN 校验撞上 224（网络繁忙）时的退避重试间隔。
     * 见 [verifyPinWithRetry] —— 只重试一次，1 秒足够让云端那口"忙"缓过去。
     */
    private const val VERIFY_224_RETRY_MS = 1_000L

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.14.182（用户 2026-10-08 授权改法「A」）：PIN **10 分钟免密缓存**
    // ══════════════════════════════════════════════════════════════════════
    //
    // ── 参考实现（PIN 免密缓存，与原厂行为一致）──
    //     private static final long PIN_TTL_MS = 600000;
    //     private final boolean pinVerifiedRecently(String vin, String pin) {
    //         Long last = PIN_OK_CACHE.get(vin + "|" + md5Hex(pin));
    //         return last != null && (now - last < PIN_TTL_MS);
    //     }
    //     // send() 里：
    //     if (pin.length() > 0 && !pinVerifiedRecently(vin, pin)) {
    //         VerifyPasswordResult r = core.verifyControlPassword(session, vin, pin);
    //         if (r.code != "0") throw BydException("操作码校验失败: code=" + r.code);
    //         PIN_OK_CACHE.put(vin + "|" + md5Hex(pin), now);
    //     }
    //   ⇒ 官方口径两条：① PIN 为空 ⇒ **直接不验**；
    //                    ② 验过一次成功 ⇒ 此后 **10 分钟**内所有控车都不再验。
    //     我们两条都照做（见 [sendCommand] 第 1 步）。
    //
    // ── 我们改之前的病 ──
    //   我们**每一步都验**。锁车联动（3.14.194 起为「熄火 → 关窗 → 锁车」三步）= 一次动作
    //   打 **3 次** `verifyControlPassword`（`CloudLockChain` 每步一个 `sendCommand` → 各验一次），
    //   云端 PIN 配额很快见底 ⇒ 用户看到「还剩 2 次 / 1 次机会」，点两三次就当天用光。
    //
    // ── 为什么 key 要带 md5(pin) ──
    //   用户改了 PIN ⇒ key 自然不同 ⇒ 旧缓存**自动失效**，不需要任何额外的清理逻辑。
    //   （这一点很重要：`WebBridge.saveConfig` 改了 PIN 会清云会话，但这里不能依赖它。）
    //
    // ── 为什么用内存 Map 而不是落盘 ──
    //   照官方（官方也是纯内存 `PIN_OK_CACHE`）。TTL 只有 10 分钟，
    //   而"进程被杀 → 缓存丢失"最多让用户多验一次，代价可接受；落盘反而多一处状态要维护。
    private val PIN_TTL_MS: Long get() = AdvancedConfig.long("cloud.pinTtlMs")

    /** `"<vin>|<md5Hex(pin)>" -> 最近一次校验成功的时刻(ms)`。照官方 `PIN_OK_CACHE`。 */
    private val PIN_OK_CACHE = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun pinCacheKey(vin: String, pwdHash: String) = vin + "|" + pwdHash

    /** 照官方 `pinVerifiedRecently`：这个 (vin, PIN) 组合在 [PIN_TTL_MS] 内验过吗。 */
    private fun pinVerifiedRecently(vin: String, pwdHash: String): Boolean {
        val at = PIN_OK_CACHE[pinCacheKey(vin, pwdHash)] ?: return false
        return System.currentTimeMillis() - at < PIN_TTL_MS
    }

    /** 校验成功后登记（照官方 `PIN_OK_CACHE[...] = now`）。 */
    private fun markPinVerified(vin: String, pwdHash: String) {
        PIN_OK_CACHE[pinCacheKey(vin, pwdHash)] = System.currentTimeMillis()
    }

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.26.142（工单 QL-20261206-007）：240「该端点需要车主认证」记忆
    // ══════════════════════════════════════════════════════════════════════
    //
    // 授权账号（非车主）在这台车上 `verifyControlPassword` 恒回 240 —— 端点级权限问题，
    // 与 PIN 真假无关（同一 PIN 27 秒前登录探测回 code=0，控车链路 240 → idt=2 → code=3）。
    // 既然 240 不阻断控车（见 [sendCommand] 的 `bypassed_240`），再送验一次只会：
    //   ① 白打一次请求；② 被云端计入当日 PIN 配额（diag-20261206-181420：还有3次→2次）。
    // ⇒ 记住这个 vin「verify 恒 240」，TTL 与免密缓存同值（10 分钟）。
    //   ⚠ 只在 **idt=0 与 idt=2 都 240** 时登记（见 catch 分支），不是一遇 240 就记。
    //   ⚠ 账号变了 / PIN 变了都不影响：key 只有 vin，但真正的判定仍在 remoteControl，
    //     就算误跳过一次送验，错的 PIN 也会在那一步被云端拒掉并如实提示。
    private val PIN_240_VIN = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun pin240Recently(vin: String): Boolean {
        val at = PIN_240_VIN[vin] ?: return false
        return System.currentTimeMillis() - at < PIN_TTL_MS
    }

    private fun markPin240(vin: String) {
        PIN_240_VIN[vin] = System.currentTimeMillis()
    }

    // ── 控车「执行确认」轮询参数（官方 `poll_remote_control` 的本地对应物）───
    /**
     * ★★★ 3.14.179（用户 2026-10-08：「云端解锁，客户反应太慢了。基本都四联动下来 1 分钟了。
     *   这个能不能检测一下就是云端只要返回值出来就立马下发第二条。」）：**8 → 2**。
     *
     *   ★ 依据是**全量日志核对**，不是拍脑袋：
     *     · 我们**从来没有**拿到过执行终态 —— 全库（pub-logs + pub-logs-test）搜 `controlState=`
     *       **0 命中**；
     *     · `/control/remoteControlResult` 的响应**永远是 `code=0 4字段`**（163 次），
     *       这 4 个键里**不含** `controlState` / `res`（否则上一行就该有命中）；
     *     · ⇒ 原来 8 轮里，**第 2~8 轮 100% 白等**：`d` 非空 → 取不到状态 → `return@repeat`。
     *     · 实测每步耗时（成功链的 `锁车联动：… 完成` 行，`FAD01F2C52DE` / `unbound-anon0006`）：
     *       **11~12 秒/步**，四步 ≈ 48 秒 —— 用户报的「1 分钟」就是它，且**几乎全是空等**。
     *
     *   ⇒ 压到 2 轮（300 + 800ms ≈ 1.1 秒）：真给出终态时第 1 轮就能拿到（语义不变），
     *     拿不到的不再白等 10 秒。四步从 ~48 秒降到 ~9 秒。
     *   ⚠ 关窗在云端有「必须先熄火」的前置校验（code=283）—— 提速后可能撞上，
     *     已在 [com.qinl.car.pub.CloudLockChain.run] 里加**撞 283 自动退避重试**兜住。
     *
     *   （`poll_attempts=10` 是"云端会给终态"前提下的值；我们这里**实测拿不到**，
     *    照搬 10 轮只会让每一步都白等满 —— 这才是"慢"的根因。）
     */
    private val CONTROL_POLL_TIMES: Int get() = AdvancedConfig.int("cloud.pollTimes")
    /** 轮询间隔：对齐协议 `poll_interval=1.5` 秒。 */
    private val CONTROL_POLL_MS: Long get() = AdvancedConfig.long("cloud.pollMs")

    /**
     * ★ 2026-10-02：轮询**首轮**的等待（比正轮短得多）。
     * 车端执行很快，首轮就能覆盖"命令已生效"的常见情况，让「已执行」反馈提前返回。
     * ★ 3.14.173（用户：「云端 / 小爱解锁特别慢」）：400 → 300ms，并新增第 2/3 轮的短等待（见下）。
     */
    private const val CONTROL_POLL_FIRST_MS = 300L
    /**
     * ★ 3.14.173（用户：「云端 / 小爱解锁特别慢，看能不能再优化一下」）：
     * 第 2、3 轮的等待（800 / 1200ms，比正轮 1500ms 短）—— 车端常在 1~3 秒内执行完，
     * 把前几轮拉密能让「已执行」反馈**平均提前约 1 秒**返回。
     * ⚠ **成功语义不变** —— 只是把"其实早就好了、却在按 1.5 秒一下干等"的那点时间省掉。
     * ★ 3.14.179 起总轮数已由 [CONTROL_POLL_TIMES] 从 8 改成 **2**（拿不到终态的**不再**退避到 8 轮，
     *   见那个常量的注释：实测云端压根不下发执行状态）。因此第 3 轮（1200ms）已用不到，
     *   [CONTROL_POLL_EARLY3_MS] 保留只为不动 [CONTROL_POLL_EARLY2_MS] 的语义。
     */
    private const val CONTROL_POLL_EARLY2_MS = 800L
    private const val CONTROL_POLL_EARLY3_MS = 1_200L

    fun cmdNames(): Set<String> = CMDS.keys

    /** 32 位大写 hex —— 等价 Python `uuid.uuid4().hex.upper()`。 */
    fun newSerial(): String = UUID.randomUUID().toString().replace("-", "").uppercase()

    /**
     * 控车密码 = `MD5(PIN).upper()`（`client.py:272`）。
     *
     * ★★★ 3.14.182（用户 2026-10-08 授权改法「B」）：**PIN 为空不再抛异常，改为返回 null**。
     *
     *   Why：官方**主 App** 里可以「关掉远程控制密码」——那是**比亚迪账号级设置**，
     *   关掉之后云端不再要求 PIN。而这里原来是
     *   `if (p.isEmpty()) throw BydException("no_pin", …)`
     *   ⇒ 用户把 PIN 留空后，我们**连请求都发不出去**（报"未配置控车 PIN"），
     *   根本到不了云端，官方关没关都无从判定。
     *
     *   现在：PIN 为空 → 返回 null ⇒
     *     · 上层**跳过** `verifyControlPassword`（没有 PIN 可验）；
     *     · 控车请求下发 `commandPwd: ""`（**照官方逐字行为**，见 [buildControlInner]）；
     *     · 由**云端**去判定 —— 官方关了 PIN 就能免 PIN 控车，没关则由云端拒绝。
     *   ⚠ 前提：原厂链路里确实**没有**"关闭 PIN"的接口（只有 3 个
     *     vehicleswitch 端点），所以那个开关只在官方主 App 的账号设置里，我们替不了。
     *   ★ 返回 null 只表示"没有 PIN"，**不是**"跳过校验的开关" —— 是否校验由
     *     [sendCommand] 按官方口径判定（PIN 空 或 10 分钟内验过 ⇒ 不验）。
     */
    fun commandPwd(pin: String?): String? {
        val raw = pin?.trim().orEmpty()
        if (raw.isEmpty()) return null
        // ★★★ 3.14.184：**全角 → 半角归一化**。
        //   2026-10-08 查证：有用户「官方 App 同一 PIN 能过、我们回 code=16 操作密码错误」。
        //   协议层已逐条比对官方（md5 大写 / 端点 / inner 键 / outer 键序 / identifierType 规则
        //   / trim 口径），没有任何差异 ⇒ 差异只可能在**用户实际输入的字符**上。
        //   最典型的一类：中文输入法在密码框里把数字打成**全角**（１２３４５６，U+FF11…）——
        //   肉眼看上去一模一样，但 md5 完全不同 ⇒ 云端永远判"密码错误"，
        //   而官方主 App 用的是 NumberPassword 键盘（只能出半角）⇒ 同一串数字它就能过。
        //   ⇒ 这里按半角归一化后再算 md5；**没检测到全角时逐字不变**（对已正常使用的用户零影响）。
        val p = normalizeAsciiFullWidth(raw)
        if (p != raw) {
            com.qinl.car.pub.AppLog.add("[PIN] 检测到全角字符 → 已按半角归一化后计算 md5")
        }
        return BydCrypto.md5Hex(p)
    }

    /**
     * 全角 → 半角（只覆盖"全角 ASCII 区" U+FF01..U+FF5E 与全角空格 U+3000）。
     *
     * 没检测到全角字符时**原样返回**（零开销、零语义变化）。
     */
    private fun normalizeAsciiFullWidth(s: String): String {
        if (s.none { it.code in 0xFF01..0xFF5E || it == '\u3000' }) return s
        val sb = StringBuilder(s.length)
        for (ch in s) {
            val c = ch.code
            sb.append(
                when {
                    c in 0xFF01..0xFF5E -> (c - 0xFEE0).toChar()
                    ch == '\u3000' -> ' '
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    /**
     * ★★★ 3.14.184：PIN **形态**诊断（**绝不含明文**，md5 不可逆，仅用于与官方采集对拍）。
     *
     * 背景：2026-10-08 排查「官方同 PIN 能过、我们 code=16」时发现，
     * 日志里**看不到我们送验的 commandPwd 到底是什么** —— 于是只能猜"是协议错还是输入错"。
     * 补上这一行，下次出问题一眼就能判定：
     *   · `md5前8` 与官方采集一致 ⇒ 我们发得没错，问题在别处（配额/账号）；
     *   · 不一致 ⇒ 用户输入的字面量与我们理解的不同（全角 / 多余字符 / 长度不对）。
     */
    private fun pinDiag(pin: String?): String {
        val raw = pin?.trim().orEmpty()
        val norm = normalizeAsciiFullWidth(raw)
        val md5 = BydCrypto.md5Hex(norm)
        val pureDigits = raw.isNotEmpty() && raw.all { it in '0'..'9' }
        val nonAscii = raw.any { it.code > 127 }
        val fullWidth = raw.any { it.code in 0xFF01..0xFF5E || it == '\u3000' }
        return "len=${raw.length}｜纯半角数字=${if (pureDigits) "是" else "否"}" +
            "｜含非ASCII=${if (nonAscii) "是" else "否"}" +
            "｜含全角=${if (fullWidth) "是" else "否"}" +
            "｜md5前8=${md5.take(8)}"
    }

    // ── 空调参数（`byd_service.py:136`）────────────────────────────────

    /**
     * 开空调的参数集 —— ★ 2026-10-01 逐字对齐参考实现，**固定 5 个键**。
     *
     * - 温度档 `scale = clamp(17,33,℃) - 16`（档位 1~17），照 `BydAirParams.tempToScale`
     * - `remoteMode` 4=直接开 / 1=预约（预约需 bookingTime）
     * - `timeSpan` = **分钟数** clamp(1,60)，照 `BydAirParams.minutesToSpan`
     * - `cycleMode` 1=内循环 2=外循环（默认 2）
     * - ★ **没有风量字段** —— 整包 2272 个中文串里"风量"零命中，协议层不可写。
     */
    @Suppress("UNUSED_PARAMETER")
    /**
     * 空调参数集（`controlParamsMap`）。
     *
     * ★★★ 3.21.93（用户 2026-11-10 实车：设 24℃、车上只到 22℃ + 日志报失败）：
     *   **回到原厂口径的 5 键集**。证据（云端远控链路协议分析，
     *   对应原厂 APK 控车参数组装段）：
     *
     *     `{"mainSettingTemp":t-16, "copilotSettingTemp":t-16, "cycleMode":2,
     *       "remoteMode":4, "timeSpan":1}`，t 限 16–30℃
     *
     *   三个关键结论（上一版全都错了）：
     *     ① **timeSpan 是档位码 1~5**（1=10min 2=15 3=20 4=25 5=30），
     *        不是分钟数。即时开默认写死 `timeSpan=1`；
     *        我们之前发 20 → 超出 1~5 → 整包被判非法 → 温度/循环全部被丢，
     *        车机按**默认 22℃** 开了空调 —— 正是用户截图那个 22℃。
     *        （旧注释称"实车对拍=分钟数"，那条是在一个并未真正验证时长的实验里得出的，不如协议标定可信。）
     *     ② **airConditioningMode / airAccuracy / airSet 一个都不能带**。
     *        OPENAIR 只有上面 5 个键。我在 3.21.89 按一个实验脚本
     *        （`ac_final.py`）补了这三个，实证不但没解决循环，还让整包更容易被拒。
     *     ③ **温度 scale = ℃ - 16**（这个原本就对）。合法区间 **17–33℃** ——
     *        3.21.93 曾按旧注释改成 16–30，与协议常量
     *        `AirCloudRepository.AIR_TEMP_MIN/MAX = 17/33`（见 WatchCloud.kt）冲突，
     *        且用户 3.21.87 明确要求过 17–33。3.21.96 统一回 17–33，
     *        三个地方（前端滑条 / Params.from / 这里）不再各说各话。
     */
    /**
     * 车窗透气参数集（`controlParamsMap`）。
     *
     * ★★★ 3.24.68（2026-11-20 实测定案：云端受理但车不动）：
     *   五个诊断片段（21:42:40 / 21:43:43 / 21:45:37 / 21:47:15 / 21:49:03）全都是
     *   `云控 air_vent → 云端已受理（该通道不回执）：{}` + `车况未见变化（窗已关）`。
     *   ⇒ 云端 code=0 只代表「收下了」，**不带参数就照样不执行**。
     *
     *   原厂 APK 参数组装段（RemoteControlParams）：
     *   ```
     *   if ("DOWNWINDOW".equals(str)) {
     *       putIfAbsent("downWindowsYh", "5");   // 右后
     *       putIfAbsent("downWindowsZh", "5");   // 左后
     *       putIfAbsent("downWindowsZq", "5");   // 左前
     *       putIfAbsent("downWindowsYq", "5");   // 右前
     *   }
     *   ```
     *   四个窗各降「5」（协议口径就写死 "5"，是透气档，不是全降）。
     *
     *   ⚠ 请求体里**没有 functionNo**（只有 commandPwd /
     *   commandType / vin / controlParamsMap / source）—— 3.24.67 猜的 `1027` 已被
     *   协议分析证伪，那条重试已删。
     */
    fun downWindowParams(): LinkedHashMap<String, Any?> = linkedMapOf(
        "downWindowsZq" to "5",
        "downWindowsYq" to "5",
        "downWindowsZh" to "5",
        "downWindowsYh" to "5",
    )

    fun acParams(
        tempC: Double? = null,
        minutes: Int? = null,
        remoteMode: Int = 4,
        bookingTime: Long? = null,
        wind: Any? = null,
        cycle: Any? = null,
        windLevel: Int? = null,
        bookingId: Long? = null,
    ): LinkedHashMap<String, Any?> {
        val t = (tempC ?: DEFAULT_TEMP_C).coerceIn(17.0, 33.0)
        val scale = (pyRound(t) - 16).coerceIn(1, 17)
        val m = (minutes ?: DEFAULT_MINUTES).coerceIn(1, 60)
        val scheduled = remoteMode != 4

        val p = BydJson.obj(
            "mainSettingTemp" to scale,
            "copilotSettingTemp" to scale,
            "cycleMode" to 2,
            "remoteMode" to remoteMode,
            /* 即时开用档位码（官方口径）；预约分支保留分钟数（3.14 实车有效版本就是这么发的） */
            "timeSpan" to if (scheduled) m else spanCode(m),
        )
        if (bookingTime != null) p["bookingTime"] = bookingTime
        val c = cycle?.toString()?.trim()?.toIntOrNull()
        if (c == 1 || c == 2) p["cycleMode"] = c
        if (!scheduled && windLevel != null) p["windLevel"] = windLevel.coerceIn(1, 7)
        if (bookingId != null) p["bookingId"] = bookingId
        return p
    }

    /** 分钟数 → 官方档位码：1=10min 2=15 3=20 4=25 5=30（不足 10 按 10 算）。 */
    fun spanCode(minutes: Int): Int = when {
        minutes <= 10 -> 1
        minutes <= 15 -> 2
        minutes <= 20 -> 3
        minutes <= 25 -> 4
        else -> 5
    }

    /**
     * ★★★ 3.21.83：座椅 / 方向盘加热参数（功能码 `VENTILATIONHEATING`）。
     *
     * 照协议参数表 SeatClimateParams 逐字段复刻。三个要点：
     *   ① **必须整包下发** —— 云端要求所有座位字段一次带全，漏一个判非法；
     *   ② 命令档位与状态回读**方向相反**：1=高 2=低 3=关，`0` 表示"该车无此功能"；
     *   ③ `chairType` 决定本次改哪个座位（"1"主驾 / "2"副驾 / "5"方向盘）。
     */
    fun seatParams(opt: SeatOptions?): LinkedHashMap<String, Any?> {
        val o = opt ?: SeatOptions()
        /* ★★★ 3.22.04（用户 diag-20261110「座椅通风测试是加热 / 加热档位不可靠」）：
           逐字段对齐协议参数表 `SeatClimateParams` 的**默认值**，别自己发挥：
             加热通道（mainHeat / copilotHeat / steeringWheelHeatState）默认 **3 = 关**；
             通风通道（mainVentilation / copilotVentilation）默认 **0 = 这一路不参与**；
             后排四路默认 **0**（原来 lrHeat/rrHeat 写的 3，等于每次都替用户关后排）。
           3 和 0 不是同义词：3 是"去关它"，0 是"别动它"。发错就会顺手改掉用户没要求的东西。 */
        val p = BydJson.obj(
            "mainHeat" to (o.mainHeat ?: 3).coerceIn(0, 3),
            "mainVentilation" to (o.mainVent ?: 0).coerceIn(0, 3),
            /* ★ 3.24.54：副驾默认 3 = **关**，
               每动一次主驾就把副驾关一次。改 0（不参与）。 */
            "copilotHeat" to (o.copilotHeat ?: 0).coerceIn(0, 3),
            "copilotVentilation" to (o.copilotVent ?: 0).coerceIn(0, 3),
            "lrSeatHeatState" to (o.lrHeat ?: 0).coerceIn(0, 3),
            "lrSeatVentilationState" to (o.lrVent ?: 0).coerceIn(0, 3),
            "rrSeatHeatState" to (o.rrHeat ?: 0).coerceIn(0, 3),
            "rrSeatVentilationState" to (o.rrVent ?: 0).coerceIn(0, 3),
            /* ★★★ 3.26.145：**第三排四路以前整块漏发**。
               协议字段表里有 `lrThreeRowSeatHeatState / lrThreeRowSeatVentilationState /
               rrThreeRowSeatHeatState / rrThreeRowSeatVentilationState` 四个键
               （BydLocal 的字段清单和另一份实车实现都在用），而"整包下发"要求的正是
               **所有座位字段一次带全**。我们只发了二排 4 个，三排 4 个缺失 ——
               与官方/实车实现相比就是残包。这台车虽没有三排 UI，也必须补 0（不参与）。 */
            "lrThreeRowSeatHeatState" to 0,
            "lrThreeRowSeatVentilationState" to 0,
            "rrThreeRowSeatHeatState" to 0,
            "rrThreeRowSeatVentilationState" to 0,
            /* ★ 3.26.145：方向盘默认 3（关）→ 0（不参与）。
               3 是"去把它关掉"：任何只指定主驾座椅的调用方（SeatOptions.swHeat 留空）
               都会顺手把方向盘加热关掉 —— 3.24.54 在备车链路里绕过了，但通用入口没绕。 */
            "steeringWheelHeatState" to (o.swHeat ?: 0).coerceIn(0, 3),
            /* ★★★ 3.26.204：remoteMode 按调用方意图（DriveLink 实证：开加热=1，其余=0）。
               默认仍 1 —— 兼容没传 remoteMode 的旧调用点（WebBridge 座椅面板等）。 */
            "remoteMode" to (o.remoteMode ?: 1),
        )
        val ct = o.chairType?.trim()
        if (!ct.isNullOrEmpty()) p["chairType"] = ct
        return p
    }

    /** Python 的 `round()` 是**银行家舍入**（.5 取偶），Kotlin 的 `Math.round` 不是。 */
    private fun pyRound(d: Double): Int {
        val floor = Math.floor(d)
        val diff = d - floor
        val f = floor.toInt()
        return when {
            diff < 0.5 -> f
            diff > 0.5 -> f + 1
            else -> if (f % 2 == 0) f else f + 1
        }
    }

    // ── inner 构造（各端点按蓝图 §4.9 落地）───────────────────────

    /** 校验控车 PIN：`base(vin)` + `commandPwd` + `functionType`。 */
    fun buildVerifyPinInner(
        config: BydConfig, vin: String, pwd: String,
        nowMs: Long, randomHex: String,
    ): LinkedHashMap<String, Any?> {
        val inner = BydCloud.buildCnInnerBase(config, nowMs, vin = vin, randomHex = randomHex)
        inner["commandPwd"] = pwd
        inner["functionType"] = "remoteControl"
        return inner
    }

    /** 唤醒车辆：**只有** base(vin, serial) —— 无 commandPwd、无参数。 */
    fun buildAwakeInner(
        config: BydConfig, vin: String, serial: String,
        nowMs: Long, randomHex: String,
    ): LinkedHashMap<String, Any?> =
        BydCloud.buildCnInnerBase(config, nowMs, vin = vin, requestSerial = serial, randomHex = randomHex)

    /**
     * 远控指令：`base` + `commandPwd` + `commandType` + (`functionNo`) + (`controlParamsMap`) + 固定三项。
     *
     * ⚠ `controlParamsMap` 的 JSON **必须 `sort_keys=True`**
     *   （`json.dumps(params, separators=(",",":"), sort_keys=True)`）——
     *   这是全项目唯一一处排序的 JSON，其它地方都保插入序。
     */
    fun buildControlInner(
        config: BydConfig, vin: String, serial: String, pwd: String?,
        commandType: String, functionNo: String?, params: Map<String, Any?>?,
        nowMs: Long, randomHex: String,
    ): LinkedHashMap<String, Any?> {
        val inner = BydCloud.buildCnInnerBase(config, nowMs, vin = vin, requestSerial = serial, randomHex = randomHex)
        // ★★★ 3.14.182（改法「B」）：PIN 为空 ⇒ 下发 **空串** `""`。
        //   —— 这是**官方的逐字行为**，不是我们猜的：
        //     · postControl（协议参考）：
        //         `buildControlEnvelope(…, string.length() > 0 ? md5Hex(string) : "", …)`
        //       `string = getConfig().getControlPin().orEmpty()` ⇒ PIN 空 → 传 `""`；
        //     · buildControlEnvelope（协议参考）：
        //         `linkedHashMap.put("commandPwd", str4)` —— **无条件 put**（字段必在）。
        //   ⇒ 官方口径 = 「PIN 空 → `commandPwd: ""`」，**不是**"省略这个字段"。
        //   （改法 B 的原设想是"不放字段"；对拍协议后改成空串，语义等价。）
        inner["commandPwd"] = pwd ?: ""
        inner["commandType"] = commandType
        if (!functionNo.isNullOrEmpty()) inner["functionNo"] = functionNo
        if (params != null) {
            inner["controlParamsMap"] = BydJson.compact(params.toSortedMap())
        }
        for ((k, v) in CONTROL_EXTRA) inner[k] = v
        return inner
    }

    fun buildRealtimeInner(
        config: BydConfig, vin: String, serial: String?,
        nowMs: Long, randomHex: String,
    ): LinkedHashMap<String, Any?> {
        val inner = BydCloud.buildCnInnerBase(config, nowMs, vin = vin, requestSerial = serial, randomHex = randomHex)
        inner["energyType"] = "0"
        inner["tboxVersion"] = config.tboxVersion
        return inner
    }

    // ── 单步请求 ───────────────────────────────────────────────────────

    /**
     * ★★★ 2026-10-02（用户：「你先把云端反馈修好」）：控车反馈 = **受理 + 轮询确认**两段式。
     *
     * ## 原厂语义（服务端 control 接口，逐条对照）
     *   · `/control/rc/remoteControl` 只负责**触发/受理** —— `_fetch_control_endpoint`
     *     拿到响应后**从不看载荷空不空**，只看能不能拿到 requestSerial，随后立刻转轮询；
     *   · 真正的执行结果来自 `/control/remoteControlResult` 轮询（或 MQTT 回执）：
     *       `controlState`：0=进行中 / 1=成功 / 2=失败（terminal）
     *       兼容字段 `res`：1=进行中 / 2=成功 / 其它=失败
     *     （依据 `models/control.py:42` ControlState、`:70-83` res 归一化、
     *      `_api/control.py:122-140` `_is_remote_control_ready`）
     *
     * ## 3.14.92 的 requireAck 是误判（本版删除）
     *   它把「触发响应载荷解密为空」当成"未收到执行回执"直接判失败。但：
     *     · 同一时刻车况接口（`vehicleRealTimeResult`）能正常解出 117 字段 ⇒ contentKey 没漂；
     *     · `/control/` 触发端点**本来就回空载荷** —— 这是受理语义，不是失败。
     *   后果：原本可用的云端解锁被报成「未确认执行」，反馈反而不可信
     *   （用户 10-02：「云端解锁反馈也出问题了」）。
     *
     * ## 现在的契约
     *   · `postTokenJson` 不抛（code=0）⇒ **已受理**，[send] / [powerOff] 正常返回；
     *   · 受理后由 [pollControlResult] 轮询执行确认：
     *       终态成功 → `"success"`；
     *       终态失败（controlState=2 / res∉{1,2}）→ 抛 `BydException("ctrl_failed")`；
     *       轮完仍无终态 → `"unconfirmed"`（界面如实说"未确认"，**既不谎报成功也不谎报失败**）。
     *
     * ⚠ 3.14.92 要防的「熄火假成功」（界面报成功、`powerGear` 仍是 3）由轮询终态来解决，
     *   而不是靠"把受理当失败"这种因噎废食的判据。
     */

    suspend fun verifyPin(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String, pwd: String,
        nowMs: Long = System.currentTimeMillis(), randomHex: String = BydCloud.randomHex(),
    ): Any? {
        val r = try {
            BydCloud.postTokenJson(
                http, config, session, BydCloud.EP_VERIFY_PIN,
                buildVerifyPinInner(config, vin, pwd, nowMs, randomHex), nowMs, nowMs,
                // ★ 3.14.185：验 PIN 属**控车链路** → 按官方口径（有 vin → 0），不吃身份档记忆。
                controlPath = true,
            )
        } catch (e: BydException) {
            /* ★ 3.26.143（QL-20261206-007 复核补口）：登录流程的这次「探测」也会撞 240。
               原来只有 `sendCommand` 的 catch 会 `markPin240`，于是：
               登录探测撞 240（内部已完成 240→idt2 的重发，云端已计一次配额）
               → 抛错 → 下次控车**再送验一次** → 又计一次配额。
               ⇒ 探测路径同样登记：这个 vin 的 verifyControlPassword 对本账号恒 240。
               只登记 240 这一档；3/15/16 是 PIN 真错，不登记（否则会把错误 PIN 的结论固化）。 */
            if (e.code == "240") {
                markPin240(vin)
                com.qinl.car.pub.AppLog.add(
                    "PIN 探测：verifyControlPassword 回 240（该端点要求车主认证）" +
                        "→ 记住本车 10 分钟，期间控车不再重复送验、不再消耗配额"
                )
            }
            throw e
        }
        /* ★ 3.26.142（QL-20261206-007）：验过一次成功就登记免密缓存。
           原先只有 [sendCommand] 内部那条路径会 `markPinVerified`，
           登录流程里的这次「探测」验完就算数不算账 ⇒ 登录后第一次控车必然再验一次
           （多打一次请求，还可能被云端计入配额）。官方语义正是「验过一次成功 ⇒
           10 分钟内不再验」，这里补齐。 */
        markPinVerified(vin, pwd)
        return r
    }

    /**
     * ★ 3.14.101：PIN 校验的 **224 单次退避重试**。
     *
     * ## 为什么只重试这一步
     *   `verifyControlPassword` **纯校验、无任何副作用**（幂等）—— 重发一次最坏多花 1 秒。
     *   而后面两步绝对不能重试：
     *     · `/control/rc/remoteControl`（[send]）/ `/control/powerOff` —— **一旦受理就真下发了**，
     *       重试 = 把解锁/熄火/开空调真发两遍；
     *     · 轮询（[pollControlResult]）本来就自带 N 次重试。
     *
     * ## 日志实测（phone-20261002 14:51~14:52）
     *   那一批 `code=224` 全部打在 `verifyControlPassword` 上；224 的成因里有一类就是
     *   "上一发请求刚过去、云端还在忙"—— 退 1 秒再来一次往往就过了，
     *   用户不用重新喊一遍（省下的是"这一整条链"的时间）。
     *
     * ⚠ 只重试 **1** 次：224 也可能是"参数/状态不被接受"，无限重试就是拿云端当靶子打
     *   （见 [BydCloud.postTokenJson] 里 224 两种成因那段注释）。
     */
    private suspend fun verifyPinWithRetry(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String, pwd: String,
        nowMs: Long, randomHex: String, sleep: suspend (Long) -> Unit,
    ): Any? = try {
        verifyPin(http, config, session, vin, pwd, nowMs, randomHex)
    } catch (e: BydException) {
        if (e.code != "224") throw e
        com.qinl.car.pub.AppLog.add("控车：PIN 校验被云端回 224（网络繁忙）→ 等 1 秒重试一次")
        sleep(VERIFY_224_RETRY_MS)
        // 时间戳/随机串必须刷新（签名有时效），不能沿用上一次的注入值
        verifyPin(http, config, session, vin, pwd, System.currentTimeMillis(), BydCloud.randomHex())
    }

    /** 唤醒。失败**不抛**（照 Python：唤醒只是提高成功率，失败不阻塞后续指令）。 */
    suspend fun awake(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        serial: String = newSerial(),
        nowMs: Long = System.currentTimeMillis(), randomHex: String = BydCloud.randomHex(),
    ): Map<String, Any?> = try {
        val r = BydCloud.postTokenJson(
            http, config, session, BydCloud.EP_AWAKE,
            buildAwakeInner(config, vin, serial, nowMs, randomHex), nowMs, nowMs,
            controlPath = true,   // ★ 3.14.185 控车链路：按官方口径
        )
        linkedMapOf<String, Any?>("sent" to true, "resp" to r)
    } catch (e: Exception) {
        linkedMapOf("sent" to false, "err" to (e.message ?: e.javaClass.simpleName))
    }

    /** ⚠ 3.14.182（改法「B」）：`pwd` 可为 null —— 空 PIN 时 [buildControlInner] 不带 `commandPwd`。 */
    suspend fun send(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String, pwd: String?,
        commandType: String, functionNo: String?, params: Map<String, Any?>?,
        serial: String = newSerial(),
        nowMs: Long = System.currentTimeMillis(), randomHex: String = BydCloud.randomHex(),
    ): Map<String, Any?> {
        val inner = buildControlInner(config, vin, serial, pwd, commandType, functionNo, params, nowMs, randomHex)
        val r = BydCloud.postTokenJson(
            http, config, session, BydCloud.EP_REMOTE_CONTROL, inner, nowMs, nowMs,
            controlPath = true,   // ★ 3.14.185 控车链路：按官方口径
        )
        // ★★★ 2026-10-02：**受理即成功** —— `/control/` 触发端点回空载荷是正常语义，
        //   真正的执行确认交给 [pollControlResult] 轮询（见本文件顶部契约说明）。
        return linkedMapOf("sent" to true, "serial" to serial, "resp" to r)
    }

    /** 熄火：独立端点 + commandType=**REMOTEPOWER**（不是 CMDS 表里的 VPDREMOTEPOWER）。 */
    suspend fun powerOff(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String, pwd: String?,
        serial: String = newSerial(),
        nowMs: Long = System.currentTimeMillis(), randomHex: String = BydCloud.randomHex(),
    ): Map<String, Any?> {
        val inner = buildControlInner(config, vin, serial, pwd, "REMOTEPOWER", null, null, nowMs, randomHex)
        val r = BydCloud.postTokenJson(
            http, config, session, BydCloud.EP_POWER_OFF, inner, nowMs, nowMs,
            controlPath = true,   // ★ 3.14.185 控车链路：按官方口径
        )
        // ★★★ 2026-10-02：熄火此前是"假成功"的重灾区（界面报成功、车没熄火）。
        //   现在受理照常返回，由 [pollControlResult] 轮询 `remoteControlResult` 拿终态：
        //   终态失败会抛、拿不到终态会如实标 "unconfirmed"，**不再凭空报成功**。
        return linkedMapOf("sent" to true, "serial" to serial, "resp" to r)
    }

    // ════════════════ ★★★ 3.24.36：智能充电 / 预约充电（账户域）══════════════════
    //   海外域同源协议（实车验证），逐字段标定：
    //     · saveOrUpdate：startChargeTime / endChargeTime（"HH:MM" 或哨兵 "full"=充到满）
    //       + chargeWay（"s" 单次 / "e" 每天 / "0,1,2,…" 周索引 0=周一）+ status（"1" 启用）
    //       + timeZone（空串，官方采集原样）；
    //     · 受理 → changeResult 轮询（res: 1=进行中 2=成功终态 其它=失败终态）；
    //     · homePage：读当前预约（smartChargeDto）。
    //   ⚠ 与 remoteControl 不同：smartCharge 不带 commandPwd / commandType / functionNo
    //    （采集原样 —— 不走控制链，无需 PIN）。
    //   ⚠ 仅账户域可用（需账号密码）；扫码会话域无此端点 —— 前端须如实提示。

    /** 预约充电的三代接口，按顺序试：v3（用户模拟器实测的现行写接口）→ v1（3.24.36 起一直能用的）。 */
    private val CHARGE_API_FAMILIES = listOf(
        Triple("v3", BydCloud.EP_SMART_CHARGE_SAVE3, BydCloud.EP_SMART_CHARGE_RESULT3),
        Triple("v1", BydCloud.EP_SMART_CHARGE_SAVE, BydCloud.EP_SMART_CHARGE_RESULT),
    )

    /**
     * 保存预约充电计划。res=2 终态成功；被拒（res≠1/2）抛错；轮询耗尽标 unconfirmed。
     *
     * ★★★ 3.24.52（用户「这个充电改了吗？」）：上一版把写接口从 v1 直接切到 v3，**没有回退** ——
     *   万一这版云端不认 v3，原来能用的预约就废了。现在改成「v3 优先、协议类错误整套退回 v1」：
     *   保存端点和轮询端点必须同族一起换（v3 的 serial 拿去 v1 查是查不到的）。
     *   ⚠ 车端明确拒绝（`charge_rejected`）**不换族重发** —— 那是车真的不接受这个计划，
     *     换接口重发只会把同一份错误计划发两遍。
     */
    suspend fun saveChargingSchedule(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        startHm: String, endHm: String, chargeWay: String, enabled: Boolean,
        nowMs: Long = System.currentTimeMillis(), randomHex: String = BydCloud.randomHex(),
    ): Map<String, Any?> {
        var first: BydException? = null
        var last: BydException? = null
        val tried = StringBuilder()
        for ((tag, saveEp, resEp) in CHARGE_API_FAMILIES) {
            try {
                return saveChargingScheduleOn(http, config, session, vin, startHm, endHm, chargeWay,
                    enabled, saveEp, resEp, tag, nowMs, randomHex)
            } catch (e: BydException) {
                if (first == null) first = e
                last = e
                tried.append(tag).append(" ")
                if (e.code !in RETRYABLE_CODES) throw e
                com.qinl.car.pub.AppLog.add("[预约充电] $tag 被拒（code=${e.code}）→ 换下一套接口重试")
            }
        }
        /* ★ 3.26.199（QL-20261211-007 实锤）：报错抛「最后一族」的错误并注明已试过哪些 ——
           v3 端点在当前云端已下线（pybyd 官方同款构造对任意账号恒回 code=2「网络繁忙」，
           v1 同时刻 code=0 正常），first 恒是 v3 的错 —— 原来抛 first，用户看到的报错
           是「saveOrUpdate3 失败」，与「保存没成功」的真实原因（最后一族 v1 的结果）对不上。 */
        throw (last ?: first ?: BydException("charge_schedule", "",
            "预约充电保存失败（已试 ${tried.toString().trim()} 接口）"))
    }

    private suspend fun saveChargingScheduleOn(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        startHm: String, endHm: String, chargeWay: String, enabled: Boolean,
        saveEp: String, resEp: String, tag: String,
        nowMs: Long, randomHex: String,
    ): Map<String, Any?> {
        val serial = newSerial()
        val inner = BydCloud.buildCnInnerBase(config, nowMs, vin = vin, requestSerial = serial, randomHex = randomHex)
        inner["startChargeTime"] = startHm
        inner["endChargeTime"] = endHm
        inner["chargeWay"] = chargeWay
        inner["status"] = if (enabled) "1" else "0"
        inner["timeZone"] = ""
        val r = BydCloud.postTokenJson(http, config, session, saveEp, inner, nowMs, nowMs)
        /* 受理后轮询同族 changeResult（最多 6 轮 × 2s）。
           ★ 3.24.51：res 为 null 不再当"被拒" —— 受理响应未必带 res，
             拿 null 抛"被拒"会把「已下发、只是结果还没回」误报成失败。 */
        var lastRes: Any? = null
        for (i in 0 until 6) {
            delay(2000L)
            lastRes = chargeChangeResult(http, config, session, vin, serial, nowMs + (i + 1) * 2000L, resEp)
            when (val code = (lastRes as? Number)?.toInt()) {
                2 -> return linkedMapOf("sent" to true, "ok" to true, "serial" to serial,
                    "resp" to r, "api" to tag)
                1, null -> continue
                else -> throw BydException(
                    "charge_schedule", "charge_rejected",
                    "预约充电下发被拒（res=$code）—— 车端/云端未接受该计划")
            }
        }
        return linkedMapOf("sent" to true, "ok" to false, "unconfirmed" to true,
            "serial" to serial, "lastRes" to lastRes, "resp" to r, "api" to tag)
    }

    /** changeResult 轮询一条（返回 res 值；云端没回 res 返回 null）。`resEp` 必须与保存端点同族。 */
    private suspend fun chargeChangeResult(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        serial: String, nowMs: Long, resEp: String, randomHex: String = BydCloud.randomHex(),
    ): Any? {
        val inner = BydCloud.buildCnInnerBase(config, nowMs, vin = vin, requestSerial = serial, randomHex = randomHex)
        val r = BydCloud.postTokenJson(http, config, session, resEp, inner, nowMs, nowMs)
        return (r as? Map<*, *>)?.get("res")
    }

    /** 读预约充电计划 + 实时充电状态（homePage，smartChargeDto / smartJourneyDto 原样回传）。 */
    suspend fun chargingHome(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        nowMs: Long = System.currentTimeMillis(), randomHex: String = BydCloud.randomHex(),
    ): Map<String, Any?> {
        val inner = BydCloud.buildCnInnerBase(config, nowMs, vin = vin, requestSerial = newSerial(), randomHex = randomHex)
        val r = BydCloud.postTokenJson(http, config, session, BydCloud.EP_SMART_CHARGE_HOME, inner, nowMs, nowMs)
        val m = r as? Map<*, *> ?: return linkedMapOf("raw" to (r?.toString() ?: ""))
        @Suppress("UNCHECKED_CAST")
        return m as Map<String, Any?>
    }

    /**
     * ★★★ 3.24.51（用户 2026-11-19 模拟器实测）：**预约列表** —— `/control/rc/getBookingList`。
     *
     * 实测响应：`{"allowSetting":1,"configData":0,"listInfo":[]}`
     *   · allowSetting=1 → 这辆车支持预约设置；
     *   · listInfo 为空  → 当前没有预约记录。
     * 与 [chargingHome]（homePage → smartChargeDto）不是同一个东西：
     *   homePage 是「当前那一条计划」的快照，本接口是「列表 + 是否允许设置」。
     * 账户域专用（rc 域与 getStatusNow 同族），扫码域没有。
     */
    suspend fun bookingList(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        nowMs: Long = System.currentTimeMillis(), randomHex: String = BydCloud.randomHex(),
    ): Map<String, Any?> {
        val inner = BydCloud.buildCnInnerBase(config, nowMs, vin = vin, requestSerial = newSerial(), randomHex = randomHex)
        val r = BydCloud.postTokenJson(http, config, session, BydCloud.EP_BOOKING_LIST, inner, nowMs, nowMs)
        @Suppress("UNCHECKED_CAST")
        return (r as? Map<String, Any?>) ?: linkedMapOf("raw" to (r?.toString() ?: ""))
    }

    /** ★★★ 3.24.51：预约**受理结果列表** —— `/control/rc/getBookingResultList`（实测返回 `[]`）。 */
    suspend fun bookingResultList(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        nowMs: Long = System.currentTimeMillis(), randomHex: String = BydCloud.randomHex(),
    ): Any? {
        val inner = BydCloud.buildCnInnerBase(config, nowMs, vin = vin, requestSerial = newSerial(), randomHex = randomHex)
        return BydCloud.postTokenJson(http, config, session, BydCloud.EP_BOOKING_RESULT_LIST, inner, nowMs, nowMs)
    }

    /**
     * ★★★ 2026-10-02（用户：「你先把云端反馈修好」）：控车**执行确认**轮询。
     *
     * 官方 `poll_remote_control`（`_api/control.py:193`）的本地对应物 ——
     * 触发受理之后，用**同一个 requestSerial** 去 `/control/remoteControlResult`
     * 反复问「到底执行成没成」。判定口径逐条标定：
     *
     * | 字段           | 进行中（继续轮） | 成功（终态） | 失败（终态） |
     * |----------------|------------------|--------------|--------------|
     * | `controlState` | 0                | 1            | 2            |
     * | `res`          | 1                | 2            | 其它值       |
     *
     * （依据 `models/control.py:42-47` ControlState、`:70-83` res→controlState 归一化、
     *   `_api/control.py:122-140` `_is_remote_control_ready`）
     *
     * @return `"success"` = 拿到终态成功；`"unconfirmed"` = 轮完仍无终态
     *         （**如实说"未确认"：既不谎报成功，也不把受理当失败**）；
     *         终态失败直接抛 [BydException]（code=`ctrl_failed`），由上层翻译成中文。
     *
     * ⚠ requestSerial 必须与触发时**完全一致** —— 它是"同一次触发"的关联键，
     *   中途换号云端会当成另一次请求、永远查无结果（车况轮询踩过这个坑，
     *   见 [fetchRealtime] 里那段注释）。
     */
    suspend fun pollControlResult(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        commandType: String, serial: String,
        pollTimes: Int = CONTROL_POLL_TIMES,
        sleep: suspend (Long) -> Unit = { delay(it) },
    ): String {
        repeat(pollTimes) { round ->
            // ★★★ 2026-10-02（用户：「让云端解锁反应更快一点」）：
            //   原来每轮**都先 sleep 1.5 秒**再查 —— 车端其实常常 1 秒内就执行完了，
            //   这种情况下也要白等满 1.5 秒才第一次问。
            //   现在首轮只等 400ms（车端最快一回就拿到终态），之后按 1.5 秒正常退避。
            // ★ 3.14.173：前 3 轮拉密（300 / 800 / 1200ms），第 4 轮起按官方的 1.5 秒退避。
            sleep(
                when (round) {
                    0 -> CONTROL_POLL_FIRST_MS
                    1 -> CONTROL_POLL_EARLY2_MS
                    2 -> CONTROL_POLL_EARLY3_MS
                    else -> CONTROL_POLL_MS
                }
            )
            // 每轮换新的时间戳/随机数 —— 复用同一信封会被云端按 nonce 去重当重复丢弃，
            // 车况轮询就为此白轮了 10 次（见 fetchRealtime 的注释）。
            // ⚠ requestSerial **不换**，它才是"同一次触发"的关联键。
            val t = System.currentTimeMillis()
            val rnd = BydCloud.randomHex()
            val inner = buildControlInner(
                config, vin, serial, commandPwd(config.controlPin), commandType, null, null, t, rnd
            )
            val d: Map<String, Any?> = try {
                @Suppress("UNCHECKED_CAST")
                (BydCloud.postTokenJson(
                    http, config, session, BydCloud.EP_REMOTE_RESULT, inner, t, t,
                    controlPath = true,   // ★ 3.14.185 控车链路：按官方口径（与验 PIN/下发同一身份）
                ) as? Map<String, Any?>) ?: emptyMap()
            } catch (e: BydException) {
                // ★★★ 3.26.194(1144)：对齐官方 poll 语义 —— 查询失败一律继续轮，不再上抛。
                //   旧逻辑「224/2 立刻上抛」是在死路径端点（404 解出空壳）语境下定的；
                //   换真端点后假 serial 实测稳定回 code=2（查询类「暂无结果/查无记录」），
                //   若照旧上抛会把「车端执行中」谎报成失败，比 unconfirmed 更糟。
                //   官方 pybyd `_api/control.py` 轮询对 BydApiError 就是 debug 日志后继续轮
                //   （只 BydSessionExpiredError 例外），轮完如实 unconfirmed → 上层走车况复核兜底。
                BydCloud.tr("控车·确认第 ${round + 1}/$pollTimes 轮：查询被拒 code=${e.code} → 继续轮")
                if (round == 0) com.qinl.car.pub.AppLog.add(
                    "[云] 控车·确认 rc端点 code=${e.code}（暂无结果，继续轮）"
                )
                emptyMap()
            }
            if (d.isEmpty()) {
                BydCloud.tr("控车·确认第 ${round + 1}/$pollTimes 轮：空响应（云端已受理、暂无结果）")
                return@repeat
            }
            // ★★★ 3.14.179：**把响应里的字段名原样记下来**（每步只记第 1 轮，避免刷屏）。
            //   背景：全库搜 `controlState=` 是 0 命中 ⇒ 这里回的 `code=0 4字段` 到底有哪 4 个键，
            //   从没被记录过（`interesting` 白名单里没有它们，日志只写"4字段"）。
            //   记下来才能判断到底是"云端不下发执行状态"，还是"字段名跟我们猜的不一样"。
            if (round == 0) {
                // ⚠ 本文件不 import AppLog（见上面 :308 的同款写法）—— 用全限定名。
                com.qinl.car.pub.AppLog.add("控车·确认字段（$commandType）：${d.keys.joinToString(",")}")
            }
            val state = numOrNull(d["controlState"])
            val res = numOrNull(d["res"])
            BydCloud.tr("控车·确认第 ${round + 1}/$pollTimes 轮：controlState=${state ?: "-"} res=${res ?: "-"}")
            val why = d["message"]?.toString()?.takeIf { it.isNotBlank() }
                ?: d["msg"]?.toString()?.takeIf { it.isNotBlank() }
            if (state != null) {
                when (state.toInt()) {
                    0 -> Unit                       // PENDING：命令已收到、还在执行
                    1 -> return "success"
                    else -> throw BydException(
                        "ctrl_failed", BydCloud.EP_REMOTE_RESULT, "车端执行失败：${why ?: "controlState=$state"}"
                    )
                }
            } else if (res != null) {
                // 成功终态只有 res==2；res>=3 也是终态但是失败（9-3：原 >= 2.0 把失败终态 3 判成成功）
                if (res == 2.0) return "success"
                // res == 1 进行中继续轮；其它值在官方口径里是失败终态
                if (res != 1.0) throw BydException(
                    "ctrl_failed", BydCloud.EP_REMOTE_RESULT, "车端执行失败：${why ?: "res=$res"}"
                )
            }
            // 既无 controlState 也无 res：报文不含状态字段，记录后继续轮
        }
        BydCloud.tr("控车·确认：$pollTimes 轮都没等到终态 → 如实报「未确认」")
        return "unconfirmed"
    }

    /** 取数值字段；缺失/非数值 → null（**不能用 0 兜底** —— 0 是合法的 PENDING）。 */
    private fun numOrNull(v: Any?): Double? = when (v) {
        null -> null
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull()
        else -> null
    }

    // ── 完整控车流程（`byd_service.py:237` do_cmd）─────────────────────

    data class CommandOptions(
        val tempC: Double? = null,
        val minutes: Int? = null,
        val bookingTime: Long? = null,
        val wind: Any? = null,
        val cycle: Any? = null,
        /** ★★★ 3.21.83：预约模式 —— 1=新建 2=改签(需 bookingId) 3=取消(需 bookingId)。 */
        val bookingMode: Int = 1,
        /** ★★★ 3.21.83：风量档位（0~7，0=不吹）。null = 不下发，保持旧行为。 */
        val windLevel: Int? = null,
        /** ★★★ 3.21.83：预约单号 —— `remoteMode=2/3` 的修改/取消必须带。 */
        val bookingId: Long? = null,
        /** ★★★ 3.21.83：座椅/方向盘参数，走 `VENTILATIONHEATING`。 */
        val seat: SeatOptions? = null,
    )

    /**
     * ★★★ 3.21.83（用户 2026-11-09 定案「全做」）：**座椅加热 / 座椅通风 / 方向盘加热**。
     *
     * 参数取自成熟参考实现的 `SeatClimateParams`，
     * 与协议字段表里的字段名一一对应：
     *   `mainHeat / mainVentilation / copilotHeat / copilotVentilation /
     *    lrSeatHeatState / lrSeatVentilationState / rrSeatHeatState / rrSeatVentilationState /
     *    steeringWheelHeatState / chairType`
     *
     * ── 取值语义（注意与「状态回读」相反）──
     *   命令侧：**1=高档 2=低档 3=关**，`0` = 该车没有这个功能（不是"关"）。
     *   所以「没传」不能当 0 发，必须显式发 3（关）。
     *
     * ── 必须整包下发 ──
     *   云端要求**每次**把所有座位字段带全，漏一个就判参数非法。
     *   因此这里对所有未指定的字段给「关」的默认值，而不是省略。
     */
    data class SeatOptions(
        /** 本次要改哪个座位：`"1"`=主驾 `"2"`=副驾 `"5"`=方向盘。 */
        val chairType: String? = null,
        val mainHeat: Int? = null,
        val mainVent: Int? = null,
        val copilotHeat: Int? = null,
        val copilotVent: Int? = null,
        val lrHeat: Int? = null,
        val lrVent: Int? = null,
        val rrHeat: Int? = null,
        val rrVent: Int? = null,
        val swHeat: Int? = null,
        /* ★★★ 3.26.204（唐DM-p 座椅不执行）：remoteMode 不再恒 1。
           DriveLink 实证四动作映射：OPENSEATHEAT=(1,3,1) 用 1，其余三个动作全用 0
           （B1/r.java case 3 → MainActivity.B(1,3,1)/B(0,3,3)/B(0,1,3)/B(0,3,3)）。
           旧口径「pybyd 注释恒 1」当时无失败证据所以没动；现在唐车上
           remoteMode=1+0 通道的包车端不执行，断点在参数包本身 —— 按 DriveLink 实证值走。 */
        val remoteMode: Int? = null,
    )

    /**
     * 完整控车：PIN 校验 → （开类）唤醒 → （开尾箱）先解锁 → 下发。
     *
     * ★★★ 2026-10-01 删除「带 wind 改走 BOOKINGAIR」（用户：「云端控制的风量调节没啥用」）：
     *   参考实现实车证明开空调唯一生效方案 = OPENAIR + controlParamsMap + timeSpan=分钟，
     *   且官方 App 从不用 BOOKINGAIR；旧实现一见 wind 就改道、还塞了个不存在的 firstWind 键
     *   ⇒ 用户只要拖过风量，开空调本身就会失败。现在 wind 一律忽略，永远走原指令。
     *
     * @param serialProvider 每条子请求各取一个 serial；测试里注入固定序列才能对拍
     */
    suspend fun sendCommand(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        name: String, options: CommandOptions = CommandOptions(),
        nowMs: Long = System.currentTimeMillis(),
        serialProvider: () -> String = { newSerial() },
        randomHex: String = BydCloud.randomHex(),
        sleep: suspend (Long) -> Unit = { delay(it) },
    ): Map<String, Any?> {
        val entry = CMDS[name] ?: throw BydException(
            "unknown_cmd", "", "未知指令：$name（可用：${cmdNames().sorted()}）"
        )
        val commandType = entry.first
        val functionNo = entry.second
        val bookingTime = options.bookingTime

        // ★ 2026-10-01：`options.wind` 不再参与任何路由判定 —— 比亚迪空调协议里没有风量字段，
        //   既不能靠它改道 BOOKINGAIR，也不能塞进参数集。（保留入参只为兼容老调用方。）
        val params: LinkedHashMap<String, Any?>? = when (commandType) {
            "OPENAIR" -> acParams(
                options.tempC, options.minutes, 4, null,
                options.wind, options.cycle, options.windLevel, null
            )
            "BOOKINGAIR" -> acParams(
                options.tempC, options.minutes, options.bookingMode,
                bookingTime ?: (nowMs / 1000 + 5), options.wind, options.cycle,
                options.windLevel, options.bookingId
            )
            "VENTILATIONHEATING" -> seatParams(options.seat)
            // ★ 3.24.68：官方 DOWNWINDOW 必须带四个车窗字段，见 [downWindowParams]
            "DOWNWINDOW" -> downWindowParams()
            else -> null
        }

        val pwd = commandPwd(config.controlPin)

        val out = LinkedHashMap<String, Any?>()
        out["ok"] = true
        out["cmd"] = name
        out["params"] = params

        /* ★★★ 3.21.89（用户 2026-11-10「内外循环照样没用」）：
           把**真正发出去的 controlParamsMap** 原样落一行日志。
           空调参数这事已经来回改了三版，每次都在猜"发了什么、云端认不认"——
           直接打出来，下次用户贴日志就能一眼对拍（`cycleMode=2` 到底发没发出去、
           `airConditioningMode` 在不在、`timeSpan` 是 20 还是 3）。 */
        if (params != null) {
            try {
                com.qinl.car.pub.AppLog.add(
                    "控车参数 $commandType → " + params.entries.joinToString(",") {
                        "${it.key}=${it.value ?: "null"}"
                    }
                )
            } catch (swE: Throwable) { AppLog.swallow("car.state:1062", swE) }
        }

        // ── 1) 校验控车 PIN（★★★ 3.14.182 改法 A+B）────────────────────
        //   A：**10 分钟免密缓存**（协议参考 `PIN_TTL_MS=600000`）——
        //      同一个 (vin, md5(PIN)) 验过一次成功，10 分钟内所有控车都跳过重复校验。
        //      改前的病：锁车联动每步各验一次 ⇒ 一次动作打多次配额 ⇒ 用户点两三次就
        //      「还剩 1 次机会」⇒ 用完即 code=15。
        //   B：**PIN 为空不阻断** —— 官方主 App 关掉远程控制密码后，我们跟着不带
        //      `commandPwd`，交给云端按账号设置判定（见 [commandPwd] 的注释）。
        if (pwd == null) {
            out["verify"] = "skipped"
            com.qinl.car.pub.AppLog.add(
                "控车：未配置 PIN（或主 App 已关远程控制密码）→ 跳过 PIN 校验，直接下发由云端判定"
            )
        } else if (pinVerifiedRecently(vin, pwd)) {
            out["verify"] = "cached"
            com.qinl.car.pub.AppLog.add(
                "控车：PIN 10 分钟内已校验通过（免密缓存）→ 跳过重复校验，不消耗剩余尝试次数"
            )
        } else if (pin240Recently(vin)) {
            /* ★ 3.26.142：这个 vin 10 分钟内已确认「verifyControlPassword 对本账号恒 240」
               → 直接跳过送验，既不误报密码错，也不再白扣一次配额。 */
            out["verify"] = "bypassed_240_cached"
            com.qinl.car.pub.AppLog.add(
                "控车：10 分钟前已确认本账号的 verifyControlPassword 回 240（端点要求车主认证）" +
                    "→ 跳过送验、不消耗配额；PIN 交由 remoteControl 判定"
            )
        } else {
            // ★ 3.14.101：撞上 224（网络繁忙）时退避 1 秒重试一次 —— 只在这一步，
            //   因为它是唯一幂等、无副作用的（见 [verifyPinWithRetry]）。
            //   ⚠ markPinVerified 放在**成功之后**：verifyPinWithRetry 抛异常时不会走到，
            //     校验失败（含 code=1/15）不会被错误地缓存成"已验证"。
            // ★★★ 3.14.184：送验前先记一行**形态**诊断（无明文，见 [pinDiag]）——
            //   与紧随其后的 `[云] → verifyControlPassword` / `[云] ❌ code=…` 配对，
            //   一旦云端回"操作密码错误"，就能立刻分辨是"我们发错了"还是"用户输入的字面量不同"。
            com.qinl.car.pub.AppLog.add("[PIN] 送验：" + pinDiag(config.controlPin))
            try {
                out["verify"] = verifyPinWithRetry(http, config, session, vin, pwd, nowMs, randomHex, sleep)
                markPinVerified(vin, pwd)
            } catch (e: BydException) {
                // ★★★ 3.14.186：`240 该功能需要车主认证` **不阻断控车**。
                //
                //   现场（2026-10-08 22:40，用户实测，装了 185 之后）：
                //     [PIN] 送验：len=6｜纯半角数字=是｜含非ASCII=否｜含全角=否｜md5前8=C3D65D22
                //     [云] → verifyControlPassword … idt=-（控车·官方口径）
                //     [云] ❌ code=240 msg=该功能需要车主认证 respondData=无
                //   ⇒ PIN 干净、身份档已按官方口径、协议层逐字一致 ⇒ **240 不是"我们发错了"**。
                //
                //   240 的语义是「**该功能**需要车主认证」—— 指的是
                //   `/vehicle/vehicleswitch/verifyControlPassword` **这个端点**对"非车主/被授权"
                //   账号不开放（端点名里的 vehicleswitch = 车辆切换，那是车主权限）。
                //   **它不等于"这台车不能控"** —— 用户实测官方 App 用**授权账号可以云控**。
                //
                //   ★ 官方自己也有"完全不调 verify 直接下发"的路径（`BydControl.send()`）：
                //       `if (pin.length() > 0 && !pinVerifiedRecently(vin, pin)) { verify…; if(code!="0") throw; }`
                //       —— 10 分钟免密缓存命中时**整段跳过**，直接 `triggerAndPoll` 发 remoteControl，
                //          而 `buildControlEnvelope(…, md5Hex(pin), …)` 里 **commandPwd 照样带**。
                //     ⇒ **verify 只是"提前挡一道、让用户早点看到错误"，不是协议必需**；
                //       PIN 的真正判定在 remoteControl 自己那一步。
                //
                //   ⇒ 所以这里放行：`out["verify"] = "bypassed_240"`，继续用**真 PIN 的 md5** 下发。
                //     云端的判定结果会在后面 `[控制] … 失败｜…` 那行如实记下来。
                //   ⚠ 只放行 240：`code=3/16/15` 是**PIN 真的错/被锁**，继续发只会白发一次请求，
                //     仍然照旧上抛（那些才是用户需要立刻看到的）。
                //
                //   ★★★ 3.14.188 起语义收紧了：`BydCloud.postTokenJson` 在 240 时**会先用
                //     `identifierType=2` 再发一次**（`canRetryIdt2` 分支）⇒ 走到这里意味着
                //     **idt=0 与 idt=2 两条身份都被云端拒了**，240 是真实结论、不是"试得不够"。
                if (e.code != "240") throw e
                out["verify"] = "bypassed_240"
                markPin240(vin)
                com.qinl.car.pub.AppLog.add(
                    "控车：verifyControlPassword 在 idt=0 与 idt=2 下**都**回 240（该功能需要车主认证）" +
                        " → 不阻断，仍用真 PIN 的 md5 下发，由云端在 remoteControl 时判定"
                )
            }
        }

        // 2) 先唤醒（失败不阻塞）
        //
        // ★★★ 3.14.187（2026-10-08）：从"白名单（只有 ac_on/start）"改成**无条件发**，对齐官方。
        //
        //   官方依据（`BydControl.triggerAndPoll`，官方同款逻辑）：
        //     if (endpointFamily.getAwake() == null || (options.skipAwake && !options.forceAwake)) {
        //         /* 不唤醒 */
        //     } else {
        //         postControl(endpointFamily.getAwake(), session, vin, command, null, null, style);
        //     }
        //   `BydControlOptions.skipAwake` 默认 false ⇒ **只要这套 family 带 awake 端点
        //   （rc 有 = `/control/rc/remoteAwakeRequest`；control/vehicleswitch 没有），
        //   官方**每个**控车动作都会先打一次唤醒**，与 commandType 无关 —— 源码里没有任何
        //   按动作分支的写法。
        //
        //   为什么要改（现场铁证，`unbound-anon0004` 2026-10-08 22:52，3.14.186）：
        //     [PIN] 送验 → verifyControlPassword 回 240（186 已按官方"免密缓存命中"路径放行）
        //       → 【直接】→ remoteControl 也回 240（`/control/rc/remoteControl`）
        //   而全库 `remoteAwakeRequest` 请求计数 = **0** —— 闪灯 `flash` 不在旧白名单里，
        //   我们**从来没发过唤醒**就直奔 remoteControl。这是目前查出的**唯一**一处
        //   我方与官方在控车链路上的行为差异（协议字段/header/常量已逐条比对一致）。
        //
        //   ⚠ 唤醒失败**不阻塞**后续指令（[awake] 内部 try/catch 吞掉，照官方 `onAwakeError` 语义）。
        out["awake"] = awake(http, config, session, vin, serialProvider(), nowMs, randomHex)

        // 3) 开后备箱必须先解锁，再等 2 秒
        if (commandType == "OPENTRUNK") {
            out["pre_unlock"] = try {
                send(http, config, session, vin, pwd, "OPENDOOR", "1006", null,
                    serialProvider(), nowMs, randomHex)
            } catch (e: Exception) {
                linkedMapOf<String, Any?>("sent" to false, "err" to (e.message ?: e.javaClass.simpleName))
            }
            sleep(TRUNK_PRE_UNLOCK_WAIT_MS)
        }

        // 4) 下发（受理）
        var serialSent = serialProvider()
        var usedType = commandType
        out["result"] = if (name == "off") {
            powerOff(http, config, session, vin, pwd, serialSent, nowMs, randomHex)
        } else if (CMD_ALT[name] != null) {
            /* ★ 3.26.146：候选词链（现只有 frunk_close）。换词时**换新 serial** ——
               云端按 requestSerial 做幂等，沿用同一个号会把第二词当成重复请求丢掉。 */
            var lastErr: BydException? = null
            var accepted: Map<String, Any?>? = null
            for (t in CMD_ALT[name]!!) {
                val s = if (lastErr == null) serialSent else serialProvider().also { serialSent = it }
                try {
                    accepted = send(http, config, session, vin, pwd, t, functionNo, params, s, nowMs, randomHex)
                    usedType = t
                    out["alt_used"] = t
                    com.qinl.car.pub.AppLog.add("控车候选词：$name → $t 受理成功")
                    break
                } catch (e: BydException) {
                    lastErr = e
                    if (e.code !in RETRYABLE_CODES) throw e
                    com.qinl.car.pub.AppLog.add(
                        "控车候选词：$t 被云端拒绝（code=${e.code} ${e.endpoint}）→ 换下一个候选词"
                    )
                }
            }
            accepted ?: throw (
                lastErr ?: BydException("unknown_cmd", "", "前备箱指令下发失败（所有候选词均未受理）")
                )
        } else {
            try {
                send(http, config, session, vin, pwd, commandType, functionNo, params,
                    serialSent, nowMs, randomHex)
            } catch (e: BydException) {
                /* ★★★ 3.24.67 在这里试过「换 functionNo=1027 重发」，3.24.68 删除。
                   协议核对证明云端控车请求体只有
                   commandPwd / commandType / vin / controlParamsMap / source(+设备字段)，
                   **没有 functionNo 这个概念**；commandType 枚举里
                   DOWNWINDOW 就是第 7 项，纯靠字符串区分。
                   真正的病因是 controlParamsMap 少了四个 downWindows* 字段 —— 已在
                   [downWindowParams] 补齐（3.24.68）。这里只剩「283 = 要熄火」的翻译。 */
                if (name == "air_vent" && e.code == "283") {
                    /* 云端明确要求「先熄火」。原文案是云端返回的 283 提示，用户看不出该怎么办，
                       这里翻成可执行的一句 —— 不是"车不支持"，是这个动作的硬前置条件。 */
                    throw BydException(
                        e.code, e.endpoint,
                        "车窗透气要求车辆处于「已熄火」状态（云端 code=283）—— 请先熄火，再点透气",
                        e
                    )
                }
                throw e
            }
        }

        // 5) ★★★ 2026-10-02：受理之后**必须**轮询执行确认 —— 这就是「修好云端反馈」的核心一步。
        //    终态失败会在这里抛（上层翻成中文）；轮完无终态则如实标 "unconfirmed"。
        //    有了它，界面既不会假成功（3.14.92 之前的病），也不会把"受理"误报成失败
        //    （3.14.92 的病）。
        out["ack"] = pollControlResult(
            http, config, session, vin,
            // ★ 3.26.146：候选词链换过词时，回执要按**实际发出去的那个词**查（usedType）。
            commandType = if (name == "off") "REMOTEPOWER" else usedType,
            serial = serialSent,
            sleep = sleep,
        )
        return out
    }

    // ── 车况（`byd_service.py:291` do_status）──────────────────────────

    /**
     * 车况「就绪」判定（`models/realtime.py` `is_ready_raw`）：
     * 非空 且 onlineState != OFFLINE 且（任一轮胎压 >0 或 time >0 或 enduranceMileage >0）。
     *
     * ⚠ `OnlineState` 枚举值是 **UNKNOWN=-1 / ONLINE=1 / OFFLINE=2** ——
     *   **OFFLINE 不是 0**（空壳报文里那个 -1 / 0 是 UNKNOWN，不能被当成离线直接否掉）。
     *   这里直接比数值，不引枚举是为了不把整个 models 层搬进来。
     */
    fun isReadyRaw(d: Map<*, *>?): Boolean {
        if (d.isNullOrEmpty()) return false
        if (num(d["onlineState"]) == OFFLINE_VALUE) return false
        val tires = listOf(
            "leftFrontTirepressure", "rightFrontTirepressure",
            "leftRearTirepressure", "rightRearTirepressure"
        )
        if (tires.any { num(d[it]) > 0.0 }) return true
        if (num(d["time"]) > 0.0) return true
        return num(d["enduranceMileage"]) > 0.0
    }

    private fun num(v: Any?): Double = when (v) {
        null -> 0.0
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull() ?: 0.0
        else -> 0.0
    }

    /**
     * 触发 + 轮询车况。
     *
     * ⚠ 为什么必须轮询：车把数据推上云要 3~6 秒，只查一次永远拿空壳
     *   （全 0、onlineState=-1、时间戳 1970）。最多 10 次 × 2 秒。
     *   20 秒仍无数据 → **如实返回最后一帧，不伪造**。
     *
     * @param sleep 注入的等待（测试里传不阻塞的实现）
     */
    suspend fun fetchRealtime(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        nowMs: Long = System.currentTimeMillis(),
        randomHex: String = BydCloud.randomHex(),
        pollTimes: Int = REALTIME_POLL_TIMES,
        sleep: suspend (Long) -> Unit = { delay(it) },
        serialProvider: () -> String = { newSerial() },
    ): Map<String, Any?> {
        fun asMap(v: Any?): Map<String, Any?> =
            if (v is Map<*, *>) v as Map<String, Any?> else emptyMap()

        var serial: String? = serialProvider()
        BydCloud.tr("车况·触发：本端生成 serial=$serial")
        val first = asMap(
            BydCloud.postTokenJson(
                http, config, session, BydCloud.EP_REALTIME_REQUEST,
                buildRealtimeInner(config, vin, serial, nowMs, randomHex), nowMs, nowMs
            )
        )
        if (first.isEmpty()) {
            BydCloud.tr("车况·触发：响应为空")
            return linkedMapOf("raw" to emptyMap<String, Any?>())
        }
        // ★★★ 2026-09-30 实测确认（用户的诊断流水，铁证）：
        //   云端在触发响应里回的 requestSerial **才是取结果的钥匙**。
        //   改之前这一步没读，后面每次轮询都拿本端那个 UUID 去问 →
        //   云端固定回 `code=29 暂无车况数据`，异常被 runCatching 吞掉 →
        //   最后一帧永远是触发响应那份"114 个字段全 0"的空壳。
        //   界面上看到的就是"登录成功、但车况全是 0"，骗了我三个版本。
        val backSerial = first["requestSerial"]?.toString()
        BydCloud.tr("车况·触发：云端回的 requestSerial=${backSerial ?: "（响应里没有这个字段）"}")
        if (!backSerial.isNullOrEmpty() && backSerial != serial) {
            BydCloud.tr("   ✅ 换成云端的 serial（本端那个云端不认）")
            serial = backSerial
        }
        if (isReadyRaw(first)) {
            BydCloud.tr("车况·触发：首帧就有数据，直接返回")
            return first
        }
        BydCloud.tr("车况·触发：首帧是空壳（isReady=false），开始轮询取结果")

        var last = first
        repeat(pollTimes) {
            sleep(REALTIME_POLL_MS)
            // ★★ 2026-09-30 修：轮询时**每次都要换新的时间戳和随机数**。
            //   改之前 11 次请求复用同一个 nowMs / randomHex，整条信封（timeStamp/random/
            //   sign/reqTimestamp/serviceTime）**逐字节相同** —— 云端极可能按 nonce 去重，
            //   直接把第一次的空壳原样返回，于是"轮询 10 次"其实只拿到了同一份空数据。
            //   实测症状完全吻合：114 个字段全 0、onlineStatus=-1，一次都没变过。
            //   ⚠ requestSerial 必须保持同一个（它才是"同一次触发"的关联键）。
            val t2 = System.currentTimeMillis()
            val r2 = BydCloud.randomHex()
            BydCloud.tr("车况·轮询第 ${it + 1}/$pollTimes 次：用 serial=$serial")
            val d2 = try {
                asMap(
                    BydCloud.postTokenJson(
                        http, config, session, BydCloud.EP_REALTIME_RESULT,
                        buildRealtimeInner(config, vin, serial, t2, r2), t2, t2
                    )
                )
            } catch (e: Throwable) {
                val c = (e as? BydException)?.code
                BydCloud.tr("   结果：请求失败 code=${c ?: "?"}（${e.message?.take(70) ?: ""}）")
                // ★★★ 3.14.65：**224 / 2 不许再被吞掉**。
                //   以前这里是 `runCatching{…}.getOrDefault(emptyMap())` —— 异常整个被吃掉，
                //   只在下面留一句"结果：空（或请求失败，多为 code=29）"。后果有两层：
                //     ① 诊断里**看不到真实 code**，224 被伪装成"暂无数据"，无从排查；
                //     ② 那句兜底文案里含 "code=29"，而诊断第 7 步用 `f.contains("code=29")`
                //        判定 —— 于是**诊断被自己的文案骗了**，把 224 报成"仍回 code=29"
                //        （用户那份报告的结论就是这么错的，实际全程 224）。
                //   224 = 请求被云端拒绝，继续轮询零意义 ⇒ 立刻上抛，让调用方如实报错。
                if (c == "224" || c == "2") throw e
                emptyMap()
            }
            if (d2.isNotEmpty()) {
                last = d2
                // ⚠ 这里**不能再换 serial**：serial 是"同一次触发"的关联键，
                //   中途换成响应里新给的号，云端会当成另一次触发 → 依旧查无此结果。
                BydCloud.tr("   结果：${d2.size} 字段 isReady=${isReadyRaw(d2)}")
                if (isReadyRaw(d2)) return d2
            } else {
                // 云端受理了但暂时没数据（车机还没把数推上去）—— 继续等，不算失败。
                BydCloud.tr("   结果：空（云端已受理、暂无数据）")
            }
        }
        BydCloud.tr("车况：${pollTimes} 次轮询都没拿到数据，返回最后一帧（${last.size} 字段）")
        return last
    }

    // ★★★ 收敛：原 fetchVehicleLocation()（与 fetchGps() 逐字等价、端点相同）已删除。
    //   统一用官方 170 的 fetchGps() + EP_GPS_LOCATION；围栏侧经 VehicleLocation 取数。

    /**
     * ★★★ 3.14.65 诊断探针：用**指定的 identifierType** 打一次 `vehicleRealTimeResult`，
     * 原样返回 `(code, message, 是否有载荷)`，**不抛错、不做 240 降级、不记忆**。
     *
     * 为什么必须单独做这个：`BydCloud.preferIdentifierType2` 一旦置位，会把**整个会话**
     * 所有请求都锁成 `identifierType=2`。于是"Result 换个身份会不会成功"这件事
     * **永远测不出来** —— 日志里只看到 `idt=2 → 224`，无法区分：
     *   · 这个端点/身份不被接受（参数类 224），还是
     *   · 这一刻的请求被整体拒绝（频次类 224）。
     * 用**同一个 serial**、在同一次实验内换身份各打一次，差异就只剩"身份"一个变量。
     *
     * @return Triple(code, message, payload)；payload=true 表示响应里带了 respondData
     */
    suspend fun probeResult(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        serial: String, idType: Int?, nowMs: Long = System.currentTimeMillis(),
        randomHex: String = BydCloud.randomHex(),
    ): Triple<String, String, Boolean> {
        val resp = try {
            BydCloud.postTokenJson(
                http, config, session, BydCloud.EP_REALTIME_RESULT,
                buildRealtimeInner(config, vin, serial, nowMs, randomHex),
                nowMs, nowMs, forceIdType = idType, raw = true,
            )
        } catch (e: Throwable) {
            return Triple("(异常)", e.javaClass.simpleName + "：" + (e.message ?: "").take(60), false)
        }
        val m = resp as? Map<*, *> ?: return Triple("(空响应)", "", false)
        return Triple(
            m["code"]?.toString() ?: "",
            m["message"]?.toString() ?: "",
            (m["respondData"]?.toString() ?: "").isNotEmpty(),
        )
    }

    /** 空调/座舱实时状态 —— realtime 接口**不推**空调字段，必须单独查这个端点。 */
    suspend fun fetchHvac(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        nowMs: Long = System.currentTimeMillis(),
        randomHex: String = BydCloud.randomHex(),
        serial: String = newSerial(),
    ): Map<String, Any?> {
        val inner = BydCloud.buildCnInnerBase(config, nowMs, vin = vin, requestSerial = serial, randomHex = randomHex)
        val decoded = BydCloud.postTokenJson(
            http, config, session, BydCloud.EP_STATUS_NOW, inner, nowMs, nowMs
        )
        return if (decoded is Map<*, *>) decoded as Map<String, Any?> else emptyMap()
    }

    /**
     * 车辆能耗（电耗 / 油耗）—— `/vehicleInfo/vehicle/getEnergyConsumption`。
     *
     * ★ 3.15.17（#226「充电记录 / 加油记录」）：这是车云域里**确有其数据**、且公开项目
     *   （服务端能耗接口）有完整记录的那个端点。返回四大块：
     *     · `selfGraph.energyConsumption[]`  最近 7 天逐日消耗（按 powerType 决定单位）
     *     · `cumulativeEnergyConsumption`    终身**平均**消耗率（不是累计总量）
     *     · `nearestEnergyConsumption`       最近 50km：电耗/油耗/等效油耗 + 电驱/空调占比
     *     · `autoModelGraph`                 同车型平均对比（不传车型名时全 0）
     *
     * 请求体比通用 inner 多两个字段（照协议原样，见参考实现注释）：
     *   · `powerType`      "0"=纯电视图 / "1"=燃油视图 / "2"=混动合并
     *   · `requestType`    固定 0（官方也发，用途未明）
     *
     * ⚠ 返回字段名以云端原文为准（camelCase，如 `nearestEnergyConsumption`）；
     *   调用侧会把原始字段名打进运行日志，便于日后核对/纠偏。
     */
    suspend fun fetchEnergy(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        powerType: String = "2",
        nowMs: Long = System.currentTimeMillis(),
        randomHex: String = BydCloud.randomHex(),
    ): Map<String, Any?> {
        val inner = BydCloud.buildCnInnerBase(config, nowMs, vin = vin, randomHex = randomHex)
        inner["powerType"] = powerType
        inner["requestType"] = 0
        val decoded = BydCloud.postTokenJson(
            http, config, session, BydCloud.EP_ENERGY_CONSUMPTION, inner, nowMs, nowMs
        )
        return if (decoded is Map<*, *>) decoded as Map<String, Any?> else emptyMap()
    }

    /**
     * 云端车辆定位 —— `/vehicleInfo/gps/locationRequestService`（见 [BydCloud.EP_GPS_LOCATION]）。
     *
     * ★ 3.26.158（用户 2026-12-07「先把云端位置正常显示」）：pybyd_china 中国分支实证
     *   （单请求、data 嵌套 latitude/longitude/speed/direction/gpsTimeStamp）。
     *   字段名以云端原文为准，调用侧把原始键名打进运行日志，便于核对/纠偏。
     *   失败原样上抛：车库无卫星（code 6051）是**暂态**，调用方如实显示、不落盘停用。
     */
    suspend fun fetchGps(
        http: BydHttp, config: BydConfig, session: BydSession, vin: String,
        nowMs: Long = System.currentTimeMillis(),
        randomHex: String = BydCloud.randomHex(),
    ): Map<String, Any?> {
        val inner = BydCloud.buildCnInnerBase(config, nowMs, vin = vin, randomHex = randomHex)
        val decoded = BydCloud.postTokenJson(
            http, config, session, BydCloud.EP_GPS_LOCATION, inner, nowMs, nowMs
        )
        return if (decoded is Map<*, *>) decoded as Map<String, Any?> else emptyMap()
    }

    // ── brief（`byd_service.py:371`）───────────────────────────────────

    /** App 界面真正吃的那一小撮字段。 */
    fun brief(d: Map<String, Any?>, hvac: Map<String, Any?>? = null): Map<String, Any?> {
        fun g(vararg ks: String): Any? {
            for (k in ks) {
                val v = d[k]
                if (v is Int || v is Long || v is Double || v is Float || v is String || v is Boolean) return v
            }
            return null
        }
        // ★ 两处都对齐 Python 版的**原样语义**，包括它的"怪癖"：
        //   · locked：all(空) == true ⇒ 没有 doors 数据时结果是 **true**（原版如此，别"修"）
        //   · 字段筛选用的是 `"door" in k`（**区分大小写**），不是 lower() 后匹配
        val doors = (d["doors"] as? Map<*, *>)?.entries
            ?.filter { (it.key as? String)?.lowercase()?.contains("lock") == true }
            ?: emptyList()
        val out = linkedMapOf<String, Any?>(
            "battery" to g("elecPercent", "elec_percent", "soc"),
            "ev_range" to g("enduranceMileage", "endurance_mileage", "ev_range"),
            "fuel" to g("oilPercent", "oil_percent", "fuel_level"),
            "fuel_range" to g("oilEndurance", "oil_endurance"),
            "mileage" to g("totalMileage", "total_mileage"),
            "locked" to doors.all { (it.value as? Number)?.toInt() == 2 },
            "doors" to d.filterKeys { it.contains("door") },
            "windows" to d.filterKeys { it.contains("window") },
            "tire" to d.filterKeys { it.contains("tire") || it.contains("tyre") },
            // ★ 服务器 brief() 里有这一项（sorted(d.keys())[:40]），App 日志/排障靠它看云端到底回了哪些字段
            "raw_keys" to d.keys.sorted().take(40),
        )
        if (hvac != null) {
            fun h(vararg ks: String): Any? {
                for (k in ks) {
                    val v = hvac[k]
                    if (v != null) return v
                }
                return null
            }
            val ac = h("ac_switch")
            out["air_on"] = if (ac is Number) ac.toInt() == 1 else ac
            out["ac_set_temp"] = h("main_setting_temp_new", "main_setting_temp")
            out["temp_in_car"] = h("temp_in_car")
            out["temp_out_car"] = h("temp_out_car")
            out["in_car_temp"] = out["temp_in_car"]        // App 用的别名
            out["out_car_temp"] = out["temp_out_car"]
            out["ac_wind_pos"] = h("wind_position")
            out["ac_cycle"] = h("cycle_choice")
            out["ac_front_defrost"] = h("front_defrost_status")
            val raw = hvac["raw"] as? Map<*, *>
            for (w in listOf("firstWind", "secondWind")) {
                val v = raw?.get(w)
                if (v != null) {
                    out["ac_wind"] = v
                    break
                }
            }
        }
        return out
    }
}

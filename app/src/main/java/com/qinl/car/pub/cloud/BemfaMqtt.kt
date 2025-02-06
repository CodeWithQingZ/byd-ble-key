package com.qinl.car.pub.cloud

import android.content.Context
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CloudCmdQueue
import com.qinl.car.pub.CredentialManager
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * ★★★ 2026-09-29 本地化：**巴法云 MQTT 搬进 App**（原来跑在服务器 bridge.py 里）。
 *
 * 链路变化：
 *   旧：小爱 → 巴法云 → 服务器 bridge（MQTT 订阅 + 调 8787）→ 比亚迪云
 *   新：小爱 → 巴法云 → **App 自己**（MQTT 订阅 + 直连比亚迪云）
 * 服务器这台中间人没了，小爱语音照样能控车，而且少一跳、少一个挂点。
 *
 * ## 为什么手写一个 MQTT 而不是引 paho
 *   工程是离线构建（gradle --offline），加 `org.eclipse.paho` 这种新依赖拉不下来；
 *   而且我们只需要 5 个报文（CONNECT/CONNACK/SUBSCRIBE/PUBLISH/PINGREQ），
 *   MQTT 3.1.1 的报文格式是固定的，两百行就能写死，比拖一个 400KB 的库轻得多。
 *
 * ## 三条硬规矩（照着用户踩过的坑定）
 * 1. **动作表单一功能**：2026-09-27 那次「一个主题的 on/off 干两件事」是误触发元凶，
 *    现在每个主题只干一件事，表里没有的 payload 一律不动作。
 * 2. **2 秒防抖**：巴法云会对同一条指令重复推好几次，不去重就是连发 N 次控车 → 风控。
 * 3. **方向不设门槛**（★ 3.14.66 改）：原来只认 `on`，`off`/`0` 全忽略 ——
 *    但米家的「关空调」卡在"关"这一下发的是 off/0，被丢掉后**喊了没反应**（用户报的）。
 *    表是"一主题一动作"，payload 本就不参与决策，方向不该当门槛；
 *    重复推送由下面的 2 秒防抖兜住，不会连发。现在任何**非空** payload 都触发。
 *
 * ⚠ 本类只负责「连 + 收 + 翻译」，真正的下发走 [CloudCmdQueue] ——
 *   排队、30 秒超时、业务码翻译全部复用手动点按钮那一套，不另起炉灶。
 */
object BemfaMqtt {

    private const val HOST = "bemfa.com"
    private const val PORT = 9501
    /**
     * ★ 3.14.101：心跳 60 → 30 秒。
     *   60 秒意味着"连接死了"最长要一分钟才被发现；手机息屏 + 基站切换后
     *   这个窗口里所有指令都收不到（表现就是"延迟高/喊了没反应"）。30 秒砍一半。
     */
    private const val KEEPALIVE_SEC = 30
    /**
     * ★ 3.14.101：读超时 30 → 15 秒。
     *   这是"多久发一次心跳"的节拍器。15 秒一轮，配合下面的死链判定，
     *   最坏 45 秒内必能发现僵尸连接并重连（原来两轮就是 60 秒，还没算 TCP 重传）。
     */
    private const val SO_TIMEOUT_MS = 15_000
    /**
     * ★ 3.14.101：**连续多少轮心跳没收到任何回包就判定连接已死**。
     *   手机息屏后 socket 常常变成"半开"：本端写 PINGREQ 不报错、对端也没回应，
     *   一直等到 TCP 自己超时（可能几分钟）才醒。光靠写不报错判断不了，
     *   必须反过来看"有没有收到东西" —— 3 轮（≈45 秒）没收到任何字节就直接重连。
     */
    private const val DEAD_ROUNDS = 3
    private const val DEBOUNCE_MS = 2_000L

    /**
     * ★ 3.15.86（用户 2026-10-12「巴法云后台存活时卡片离线」）：**单条补订 SUBSCRIBE 最多等多久 SUBACK**。
     *   后台 Doze 重连时，初次订阅可能有个别主题 SUBACK 超时 → 该卡片离线。
     *   主循环心跳期会自动补订；一条补订超过这个时长没等到 SUBACK 就算丢包、放回待订下次再试。
     */
    private const val RESUB_TIMEOUT_MS = 10_000L

    /**
     * ★★★ 3.14.168：**连接"活过这么久"才算真的稳**，否则视为「连上即断」。
     *
     *   2026-10-07 用户日志（`FC6EBABF3D64` v3.14.165）实证：21:23:53~21:24:32 出现
     *   「正在连接 → 已在线(12 主题) → 断开」**每 2 秒一轮、连续 32 轮、从不自愈**；
     *   而**同一时刻**车机 GATT 正常（`♥ 心跳 OK #6`、RSSI -88）、云端车况全量正常
     *   ⇒ 唯一异常就是 MQTT「连上即被对端关掉」。
     *   MQTT 协议层：**同一个 clientId（= 巴法云私钥 UID）只允许一个连接在线**，
     *   新连接会把旧连接踢掉 ⇒ **两处用同一个私钥的客户端互相踢，谁也别想稳住**。
     *   （我们这个 clientId 就是 UID，见 [connectPacket]。）
     */
    private const val STABLE_ALIVE_MS = 15_000L
    private const val MAX_BACKOFF_MS = 30_000L

    /**
     * ★ 3.14.168：连续多少轮「连上即断」。
     *   <p>为什么要有它：原来 `backoff` 在"连上"那一刻就重置回 2 秒 ⇒ 死循环时
     *   变成「每 2 秒握手一次」的靶机，一路刷日志、一路耗电，而且把 broker 也打着。
     *   现在**只有活够 [STABLE_ALIVE_MS] 才重置退避**；短命连接让退避一路涨到 [MAX_BACKOFF_MS]，
     *   并在第 1/2 次、之后每 20 次打一条**明确的诊断**（告诉用户去关掉另一头）。
     */
    private var shortLivedRounds = 0

    /** 最近一次"网络变化主动重连"的时刻（那种断是正常的，不该算进「连上即断」）。 */
    @Volatile private var netWakeAt = 0L

    // ── 外部回调（都在 MQTT 线程里回调，调用方自己切线程）─────────────

    /** 连接状态变化：connected=true 表示已连上并订阅完成 */
    @Volatile var onState: ((connected: Boolean, note: String) -> Unit)? = null

    /** 收到一条指令（已过防抖）：topic / payload / 要执行的动作名 */
    @Volatile var onCommand: ((topic: String, payload: String, action: String) -> Unit)? = null

    /**
     * ★ 主题 → 动作表（2026-09-27 服务器那版的权威表，一字不改搬过来）。
     * 每个主题**只映射一个动作**，杜绝"on/off 干两件事"式的误触发。
     * 空调三档温度做成三张独立卡，而不是一张卡带温度载荷（载荷会污染指令）。
     *
     * ★★★ 3.14.102（用户：「所有卡片都建成开关形式，不要窗帘那种，命令只有开」）：
     *   · `cardoor009` → **`cardoor006`** —— 009 是巴法云的**窗帘**类型（实推 `on#0`），
     *     006 才是**开关**（实推 `on`）。中文名「解锁」不变。
     *   · 方向只认 **on**（见 [handlePublish]）：off 不绑任何命令。
     */
    private val TOPIC_ACTIONS: Map<String, List<Map<String, String>>> = mapOf(
        "carstart006" to listOf(mapOf("action" to "start")),
        "carpower006" to listOf(mapOf("action" to "off")),
        /* ★★★ 3.24.22（用户 2026-11-17）：「小爱卡片里面的开后备箱 指令有问题 改」。
           原来只发一条 `trunk_open`（云端 OPENTRUNK）。车门还锁着时这条会被车机拒掉
           （官方 App 也是先解锁再开箱），小爱那边表现就是"点了没反应"。
           固定卡描述本来就写着「内部先解锁再开箱」——现在真的照做：**解锁 → 开箱**两步。
           ⚠ 顺序不能反：先开箱后解锁，车机按锁止态直接回失败。 */
        "cartunk006" to listOf(
            mapOf("action" to "unlock"),
            mapOf("action" to "trunk_open"),
        ),
        "carac18006" to listOf(acArgs("18")),
        "carac006" to listOf(acArgs("25")),
        "carac30006" to listOf(acArgs("30")),
        "caracoff006" to listOf(mapOf("action" to "ac_off")),
        "carflash006" to listOf(mapOf("action" to "flash")),
        "carfind006" to listOf(mapOf("action" to "find")),
        "cardoor006" to listOf(mapOf("action" to "unlock")),
        // ★★★ 3.14.177（用户 2026-10-08：「锁车四联动。必须要保证蓝牙云端小爱这三个控制指令
        //   都是这个按钮控制」）：**carlock006 从这张静态表里移除了** ——
        //   它原来是**硬编码的三步**（off → windows → lock），完全不读界面配置，
        //   所以用户在界面上改锁车动作，小爱这条路根本不听（"三边统一"卡就卡在这）。
        //   现在改由 [actsFor] 走 [lockChainActs] **每次实时按配置生成**。
        "carwin006" to listOf(mapOf("action" to "windows")),
    )

    /** ★ 3.14.177：锁车那条 topic —— 从静态表移出、改为动态生成（见 [lockChainActs]）。 */
    private const val TOPIC_LOCK = "carlock006"

    /**
     * ★★★ 3.14.177：锁车链的**动态**动作表 —— 每次收到指令现从
     * [CredentialManager.lockSteps] 算，与蓝牙 / 云端两条通道共用**同一份**界面配置。
     *
     *   · 勾了熄火 / 关车窗 → 按「熄火 → 关车窗」的**固定顺序**下发；
     *   · **锁车永远在最后**（必选，不受配置影响）；
     *   · 都没勾 → 只有一条 `lock`（等价于旧开关的"只锁车"）。
     *
     * ★ 3.14.194（用户 2026-10-09）：**去掉「关空调」** —— 比亚迪熄火即关空调，这一步冗余
     *   ⇒ 四联动改三联动。⚠ 只删链里这一步：小爱自己的关空调卡片 `caracoff006` 照旧有效。
     *
     * ⚠ 顺序不能乱：云端「关车窗」要求车辆**已熄火**，否则固定回 code=283。
     *   固定顺序由 [CredentialManager.lockSteps] 保证，这里只管映射成动作表。
     */
    private fun lockChainActs(): List<Map<String, String>> {
        // ★★★ 3.20.39（用户 2026-10-27）：「锁车和熄火的顺序做成可调的…云端和蓝牙都要做出相对应的变化」。
        //   小爱走的就是云端腿 ⇒ 顺序同样由 [CredentialManager.lockChainOrder] 给出，
        //   与蓝牙 / CloudLockChain 完全同源（关车窗永远最后）。
        return CredentialManager.lockChainOrder().map { mapOf("action" to it) }
    }

    /**
     * ★ 3.14.177：取某主题要执行的动作表。
     * 只有锁车那条 topic 是**动态**的（因为它受界面多选配置控制），其余查静态表。
     *
     * ★ 3.16.30：**自定义卡**排最后 —— 用户自己选的动作，一条链只有一个动作。
     *   ⚠ 查不到就是 null（[handlePublish] 会如实记「未配置的主题」）。
     */
    private fun actsFor(topic: String): List<Map<String, String>>? {
        if (topic == TOPIC_LOCK) return lockChainActs()
        TOPIC_ACTIONS[topic]?.let { return it }
        val ctx = appCtx ?: return null
        val c = try {
            BemfaCards.customByTopic(ctx, topic)
        } catch (_: Throwable) {
            null
        } ?: return null
        val m = LinkedHashMap<String, String>()
        m["action"] = c.action
        for ((k, v) in c.args) m[k] = v
        /* ★ 3.24.22：自定义卡选「开后备箱」时同样先补一步解锁 —— 与固定卡
           cartunk006 同口径，否则锁着车时这条指令一样会被车机拒掉。 */
        if (c.action == "trunk_open") {
            return listOf(mapOf("action" to "unlock"), m)
        }
        return listOf(m)
    }

    /** ★ 3.16.30：当前该订阅的全部主题 = 静态 11 条 + 锁车 1 条 + 自定义卡。 */
    private fun subscribeTopics(): List<String> {
        val base: List<String> = TOPIC_ACTIONS.keys.toList() + TOPIC_LOCK
        val ctx = appCtx ?: return base
        val custom = try {
            BemfaCards.customs(ctx).map { it.topic }
        } catch (_: Throwable) {
            emptyList()
        }
        return base + custom
    }

    /**
     * ★ 3.14.102：**只认「开」**。
     *
     *   用户：「命令只有开，关不绑定任何命令」。
     *   米家/小爱对开关设备：只有值**从 off 变成 on** 才产生一次"打开"事件；
     *   一直停在 on 时再说"打开"，小爱会当成无效操作、根本不发消息。
     *   所以每收到一次 on，我们立刻把开关写回 off（见 [resetSwitch]）——
     *   卡片永远显示"关"，用户每次点/每次喊都是干净的一次触发。
     *
     *   ⚠ 这就推翻了 3.14.66 的"任何非空 payload 都触发"：
     *     那条是为治"关空调关不掉"（米家关空调卡在"关"这一下发的是 off）。
     *     现在"关空调"是**自己的开关卡**（caracoff006），用户点它的「开」就关空调，
     *     不再依赖 off 方向 ⇒ 只认 on 不会丢功能。
     */
    private fun isOnCmd(payload: String): Boolean {
        val p = payload.trim().lowercase()
        // `on` 与窗帘/灯/风扇那类带参数的 `on#...` 都算「开」，兼容用户账号里的历史卡
        return p == "on" || p.startsWith("on#")
    }

    /**
     * ★★★ 3.24.35（用户 2026-11-18：「小爱同学巴法云的关后备箱指令还是有问题」）：
     * **反向语义卡** —— 动作本身是「关」（trunk_close）的卡片。
     *
     *   根因（架构性，两条路全死）：
     *     ① 3.14.102 定案「所有卡只认 on、执行后自复位成 off」⇒ 关后备箱卡永远停在 off；
     *     ② 米家/小爱对开关设备只在**值变化**时产生事件 —— 卡片停在 off 时用户喊
     *        「关闭后备箱」，小爱当成无效操作**根本不发消息**；
     *     ③ 就算收到 off，[handlePublish] 的「只认 on」也直接忽略。
     *
     *   修法 —— 这类卡**整体反过来**：
     *     · 只认「关」（payload 恰为 `off`；`off#...` 是我们自己的执行回执，不算指令）；
     *     · 执行前把开关复位成 **on**（armed 待关态，见 [resetSwitch]），
     *       订阅成功时也主动补一次 on（否则新卡第一次喊「关」永远没事件）；
     *     · 执行回执写 `on#ok` / `on#err:…`（保持 armed，见 [submitStep]）。
     */
    private val OFF_OK_ACTIONS = setOf("trunk_close")

    /** [OFF_OK_ACTIONS] 卡判断：链的第一个动作是反向语义动作即为真。 */
    private fun offOkCard(acts: List<Map<String, String>>?): Boolean =
        acts?.firstOrNull()?.get("action")?.let { it in OFF_OK_ACTIONS } ?: false

    /**
     * ★ 3.24.35：**自己刚写出去的 payload 的回投防护**。
     * topic → (我们写的内容, 时间)。broker 会把自己发的 PUBLISH 回投给订阅者，
     * armed 复位写出的 `on` 一旦被当成指令就会再执行一轮（关后备箱卡写 on → 回投 on → 又关一次）。
     * **精确匹配**才忽略（4s 内同 payload）：只挡自己刚写的那个值的回声，
     * 期间用户真发来的反方向指令不受影响（写的是 on，用户发的 off 照常执行）。
     */
    private val selfPub = HashMap<String, Long>()
    private val SELF_PUB_GUARD_MS = 4000L
    private fun selfPubHit(topic: String, payload: String): Boolean {
        val p = payload.trim().lowercase()
        synchronized(selfPub) {
            val at = selfPub["$topic\u0000$p"] ?: return false
            return System.currentTimeMillis() - at < SELF_PUB_GUARD_MS
        }
    }
    private fun markSelfPub(topic: String, payload: String) {
        synchronized(selfPub) { selfPub["$topic\u0000${payload.trim().lowercase()}"] = System.currentTimeMillis() }
    }

    private fun isOffCmd(payload: String): Boolean {
        val p = payload.trim().lowercase()
        return p == "off" || p.startsWith("off#")
    }

    private fun acArgs(temp: String): Map<String, String> =
        mapOf("action" to "ac_on", "temp" to temp, "min" to "10", "wind" to "3")

    // ── 生命周期 ───────────────────────────────────────────────────────

    @Volatile private var running = false
    @Volatile private var connected = false
    private var thread: Thread? = null

    /** 最近一次收到同一主题指令的时间（防抖用，只在 MQTT 线程里访问） */
    private val lastFired = HashMap<String, Long>()

    /**
     * ★ 3.14.101：**正在执行的指令链**（键 = topic）。
     *
     *   为什么要有它（用户：「巴法云控制延迟好高」）：carlock006 是一条三动作链
     *   （off → windows → lock），而"锁车"这种动作在 14:51~14:52 被触发了 8 次 ——
     *   8 条链 × 3 个动作 = 24 个任务全塞进同一个串行队列，最后进来的 ac_on
     *   从入队到跑完整整 50 秒。
     *
     *   ⚠ 这里**只对"整条链"去重，不碰 2 秒防抖**（用户：「小爱只会执行一次，
     *     刚才是手动点的」）—— 手动连点时丢掉重复的整条链，避免把队列撑爆。
     *   链跑完（成功 / 失败 / 被拒）都会移除，所以**下一次真的想再锁一次**不会被挡。
     */
    private val activeChains = HashSet<String>()

    /**
     * ★ 3.20.41：「联动步骤间隔」的定时器。
     *   必须走 postDelayed —— MQTT 读循环里 `Thread.sleep` 会把心跳/订阅一起卡住。
     */
    private val gapHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** ★ 3.14.101：当前 socket —— 网络一变就关掉它，主循环读阻塞立刻返回 → 马上重连 */
    @Volatile private var activeSock: Socket? = null

    /**
     * ★★★ 客户需求（2026-10-29）「巴法云要双向」：**当前 socket 的输出流**，供任意线程发消息。
     *
     *   为什么必须存这个引用：原来 `out` 是 [loop] 里的局部变量，只有 MQTT 线程自己能写，
     *   于是 App **从来没有一条主动发给巴法云的消息**（只有收到 on 之后自复位那条 off）。
     *   要在"车况变了 / 指令执行完了"这类**别的线程**触发时上报，就必须有一个能拿到的写口。
     *
     * ⚠ 并发写：MQTT 报文是**字节流**，两个线程各写半条就彻底乱套。
     *   所以所有写操作（含主循环自己的 CONNECT/SUBSCRIBE/PINGREQ）统一走 [send]，内部 `synchronized(out)`。
     */
    @Volatile private var activeOut: java.io.DataOutputStream? = null

    /**
     * 向巴法云发一条消息（**任何线程都可调**）。返回 false = 当前没连上（调用方自己决定要不要补发）。
     *
     * ⚠ 用 QoS0（publishPacket 里首字节 0x30），不占 packetId、不等 PUBACK ——
     *   状态上报丢一条无所谓，不值得为它引入重传队列。
     */
    fun publish(topic: String, payload: String): Boolean {
        if (!connected) return false
        val out = activeOut ?: return false
        return try {
            send(out, publishPacket(topic, payload, nextPacketId()))
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 唯一的 socket 写口（串行化，见 [activeOut] 的说明）。 */
    private fun send(out: java.io.DataOutputStream, bytes: ByteArray) {
        synchronized(out) {
            out.write(bytes)
            out.flush()
        }
    }

    /** 网络变化回调（需要用 Context 注册，stop 时注销） */
    private var netCb: android.net.ConnectivityManager.NetworkCallback? = null
    @Volatile private var appCtx: Context? = null

    /**
     * ★ 3.15.86（用户「巴法云后台存活时卡片离线」的治本）：**连接存活期间持 PARTIAL_WAKE_LOCK**。
     *
     *   根因：Doze 冻结 CPU 时，socket 的 `read()` 超时（SO_TIMEOUT=15s）会一起被拉长到几分钟，
     *   PINGREQ 停摆 ⇒ broker 端按 30s keepalive 超时踢线 ⇒ 卡片全部离线；而 App 端 socket 没报错，
     *   `connected` 还停在 true（日志停在「已在线」）—— 就是"后台明明活着、卡片却离线"。
     *   前台服务的 CPU 豁免不是绝对的，只有 WakeLock 能让心跳线程在 Doze 下也准时醒。
     *   ⚠ 只在「连接 + 订阅 + 心跳」全程持有；断开（finally / stop）即释放，退避 sleep 期间不持锁。
     */
    @Volatile private var wakeLock: android.os.PowerManager.WakeLock? = null

    fun isRunning(): Boolean = running
    fun isConnected(): Boolean = connected

    /** UID（clientId）。没填就是没启用。 */
    fun uid(): String = CredentialManager.get(CredentialManager.BEMFA_UID).trim()

    /**
     * 启动长连。**幂等**：已经在跑就不重复起。
     * 没填 UID 直接返回 false（不开线程、不耗一点电）。
     *
     * ⚠ 调用方应把它挂在已有的常驻前台服务上（BleScanService），
     *   不要自己再起一个服务 —— 多一个常驻进程就多一份耗电。
     */
    /**
     * ★★★ 3.16.30 修复（用户 2026-10-17：「新版本巴法云离线的」）：
     *   这里的门控原来**只认比亚迪账号+密码**（`BydLocal.isConfigured()`），
     *   但只走「扫码 / 手表」通道的车（有 watch 会话、没填账号密码）一样能控车 ——
     *   [CloudCmdQueue] 早就把 `WatchQrService.hasSession()` 当有效通道了（3.15.111），
     *   唯独这一处漏判 ⇒ MQTT 一个线程都不起 ⇒ 巴法云/米家**全部卡片永久离线**。
     *
     *   实证（PLATE_0001 · 2026-10-17）：
     *     18:19:34 / 18:20:11 两行「小爱语音：未登录账户，不启动 MQTT」
     *     19:22:06 「自动锁车：… 但**未配云端账号** —— 仍试蓝牙」
     *     ⇒ 该车根本没账号，只有扫码会话；而 3.16.29 界面显示车况正常（走 WatchCloud）。
     *
     *   修法：门控与 [CloudCmdQueue] **对齐** —— 账号 或 扫码会话，有其一即启动。
     *   ⚠ 两个都没有仍是一个线程都不起（零耗电、零收发），这条底线不动。
     */
    @Synchronized
    fun start(ctx: Context): Boolean {
        // ★ 3.22.21：判据收敛到 CloudRoute.ready()（账号 或 **严格版**扫码会话）。
        //   原来这里分别取 isConfigured() 与 WatchQrService.hasSession()，后者是宽松版
        //   （key 非空即 true）—— 会话过期后仍会起 MQTT，连上也发不动指令。
        if (!com.qinl.car.pub.cloud.CloudRoute.ready()) {
            if (running) stop()
            AppLog.add("小爱语音：还没有授权（无账号、无有效扫码会话），不启动 MQTT")
            return false
        }
        val u = uid()
        if (u.isEmpty()) {
            AppLog.add("小爱语音：没填巴法云 UID，不启动 MQTT")
            return false
        }
        if (running) return true
        appCtx = ctx.applicationContext
        registerNetwork()
        running = true
        thread = Thread({
            try {
                loop(u)
            } catch (_: Throwable) {
            } finally {
                running = false
            }
        }, "bemfa-mqtt").apply { isDaemon = true }
        thread?.start()
        return true
    }

    @Synchronized
    fun stop() {
        running = false
        connected = false
        unregisterNetwork()
        releaseWakeLock()
        // ★ 3.14.101：光 interrupt 打不断阻塞中的 socket read —— 必须先关掉 socket，
        //   否则 stop 之后线程还挂在 read() 上，重连要等它自己超时（最长 45 秒）。
        try { activeSock?.close() } catch (_: Throwable) {}
        try { thread?.interrupt() } catch (_: Throwable) {}
        thread = null
    }

    /** 连接存活期间持锁（防 Doze 冻结心跳）；失败只记日志、不打断连接。 */
    private fun acquireWakeLock() {
        try {
            val w = wakeLock
            if (w == null) {
                val ctx = appCtx ?: return
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                wakeLock = pm.newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK, "qinl:BemfaMqtt"
                ).apply { setReferenceCounted(false) }
            }
            if (!wakeLock!!.isHeld) wakeLock!!.acquire()
        } catch (t: Throwable) {
            AppLog.add("小爱语音：申请 WakeLock 失败（${t.javaClass.simpleName}）—— 后台心跳可能被 Doze 冻结")
        }
    }

    private fun releaseWakeLock() {
        try {
            val w = wakeLock ?: return
            if (w.isHeld) w.release()
        } catch (_: Throwable) {
        }
    }

    /**
     * ★ 3.14.101：**网络一变就立刻重连**。
     *
     *   原来只在 socket 报错后才重连 —— 而手机从 Wi-Fi 切 4G / 息屏后基站切换时，
     *   旧 socket 往往变成"半开"：不报错、也收不到东西（日志里那几条
     *   「巴法云断开，准备重连」「连接失败：bemfa.com」就是它）。
     *   期间小爱发来的指令**全部丢掉**（clean session=true，broker 不留离线消息）。
     *   挂上这个回调：网络一变化就把当前 socket 关掉 → 主循环立刻走重连分支。
     */
    private fun registerNetwork() {
        if (netCb != null) return
        val ctx = appCtx ?: return
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager ?: return
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) { wakeUp("网络可用") }
                override fun onLost(network: android.net.Network) { wakeUp("网络断开") }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCb = cb
        } catch (_: Throwable) {
            // 个别 ROM 限制注册 —— 拿不到就算了，还有心跳死链检测兜底
        }
    }

    private fun unregisterNetwork() {
        val cb = netCb ?: return
        netCb = null
        val ctx = appCtx ?: return
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Throwable) {
        }
    }

    /** 网络变化 → 关掉当前 socket，让主循环立刻重连（幂等：没连时什么也不做） */
    private fun wakeUp(why: String) {
        val s = activeSock ?: return
        netWakeAt = System.currentTimeMillis()      // ★ 3.14.168：这种断是正常的，别算进「连上即断」
        AppLog.add("小爱语音：$why → 立即重连 MQTT")
        try { s.close() } catch (_: Throwable) {}
    }

    /** UID 变了要重连（界面改配置后调用） */
    fun restart(ctx: Context) {
        stop()
        shortLivedRounds = 0      // ★ 3.14.168：用户主动改过配置 ⇒ 重新开始计数（也算给了他一次干净的重试）
        start(ctx)
    }

    // ── 主循环 ─────────────────────────────────────────────────────────

    private fun loop(uid: String) {
        var backoff = 2_000L
        while (running) {
            var sock: Socket? = null
            /** ★ 3.14.168：本轮「连上」的时刻（0 = 本轮压根没连上，别算进存活时长）。 */
            var connAt = 0L
            var livedMs = 0L
            // ★ 3.14.168：已经连续多轮「连上即断」⇒ 这一轮的常规状态行静音（汇总由下面打），
            //   否则就是每 2 秒两行的刷屏。前两轮照实报，方便一眼看出问题起点。
            val quiet = shortLivedRounds >= 2
            try {
                setState(false, "正在连接巴法云…", quiet)
                sock = Socket()
                sock.connect(InetSocketAddress(HOST, PORT), 8_000)
                sock.soTimeout = SO_TIMEOUT_MS
                val out = DataOutputStream(sock.getOutputStream())
                val inp = DataInputStream(sock.getInputStream())
                activeSock = sock
                activeOut = out

                send(out, connectPacket(uid))
                val ca = readPacket(inp)
                if (ca == null || ca.type != 2) throw java.io.IOException("CONNACK 不对：${ca?.type}")

                // ★ 3.15.86：连上后立即持 WakeLock —— 订阅 + 心跳全程护住，
                //   否则 Doze 冻结会让 SUBACK 超时（卡片离线）与 PINGREQ 停摆（broker 踢线）。
                acquireWakeLock()

                // ★★★ 3.14.191（2026-10-08，用户「每次都有一个卡片离线」）：**订阅清单要把锁车那条补回来**。
                //   `TOPIC_ACTIONS` 只有 11 条（`carlock006` 在 3.14.177 为「锁车动作可多选、
                //   走 `lockChainActs()` 动态生成」被**移出了静态表**），而这里原来只遍历
                //   `TOPIC_ACTIONS.keys` ⇒ **`carlock006` 从来没被 SUBSCRIBE 过**。
                //   后果有两层，第二层更严重：
                //     ① 巴法云/小爱里「锁车」那张卡片**永远显示离线**（订阅状态就是它的在线判据）
                //        —— 用户报的「每次都有一个卡片离线」就是它，而且是**稳定复现的那一个**；
                //     ② **小爱说「锁车」时车机侧根本收不到那条 on**（没订阅＝不入站），
                //        锁车指令整条失效。
                //   证据：日志里「小爱语音已在线（**12** 个主题）」是 177 以前（含 carlock006），
                //         「（**11** 个主题）」是 177 以后；且 177+ 的机器**再没有任何**
                //         `carlock006 收到「on」` 记录（最后一条在 v3.14.174 的 `385CFB036BDF`）。
                //   ⚠ 动作仍然走 `actsFor()`（锁车那条动态生成），这里只是**订阅**，两件事别混。
                // ★★★ 3.15.84（用户 2026-10-12「小爱语音反复 SUBACK 未收到、小爱离线」）：
                //   **单个主题的 SUBACK 迟到/丢失，不再拖垮整条连接。**
                //   旧行为：任一主题 15s 内没回 SUBACK（或订阅期间对端插了个 PUBLISH 让 type≠9）
                //   ⇒ 抛异常 ⇒ 整条连接作废 ⇒ 重连 ⇒ 再订阅又可能同样失败（退避一路涨到 30s）。
                //   现象 = 日志反复「订阅 carstart006 未收到 SUBACK」+ 小爱离线。
                //   新行为：① 逐主题订阅，**容忍订阅期间插入的 PUBLISH/PINGRESP**（读到就正常处理 / 忽略，
                //           只有真正 SO_TIMEOUT 才算该主题失败）；② 失败**重试 1 次**；
                //           ③ 单主题仍失败 ⇒ **如实记录该卡片离线、继续订阅其余主题**；
                //           ④ 只有**一个主题都没订上**才抛异常重连。
                //   ⚠ 底线不变（3.14.168）：**如实报在线数，绝不谎报**。
                // ★ 3.16.30：订阅清单多了**自定义卡**（见 [subscribeTopics]）。
                val topics = subscribeTopics()
                val okTopics = mutableListOf<String>()
                for (t in topics) {
                    var subOk = false
                    for (attempt in 1..2) {
                        if (!running) break
                        send(out, subscribePacket(t, nextPacketId()))
                        // 等这条的 SUBACK。期间对端可能插 PUBLISH（并发到达的指令）/ PINGRESP ——
                        // 一并处理，只有 SO_TIMEOUT_MS 内什么都没等到才算这次订阅失败。
                        while (running) {
                            val p = try { readPacket(inp) } catch (_: java.net.SocketTimeoutException) { break }
                            if (p == null) throw java.io.IOException("订阅阶段对端关闭了连接")
                            when (p.type) {
                                9 -> { subOk = true }                    // SUBACK
                                3 -> handlePublish(p.body, p.qos, out)   // 订阅期间到达的指令，照常处理
                                13 -> {}                                 // PINGRESP
                                14 -> throw java.io.IOException("订阅阶段对端发来 DISCONNECT")
                                else -> {}                               // 其余忽略
                            }
                            if (subOk) break
                        }
                        if (subOk) break
                        AppLog.add("小爱语音：订阅 $t 第 $attempt 次未收到 SUBACK，重试…")
                    }
                    if (subOk) okTopics.add(t)
                    else AppLog.add("小爱语音：⚠ 主题「$t」订阅失败（该卡片会显示离线，其余主题不受影响）")
                    // ★★★ 3.24.35：反向语义卡（关后备箱）订阅成功后**主动补 armed 态（on）**。
                    //   米家/小爱只在开关「值变化」时产生事件：新卡停在 off 时喊「关闭后备箱」
                    //   根本不发消息 —— 每次连接都补一次 on，保证卡片随时停在「待关」位置。
                    //   写出的 on 若卡在 off 卡上也不会误执行（反向卡只认恰为 `off` 的指令）。
                    if (subOk && offOkCard(actsFor(t))) {
                        try {
                            send(out, publishPacket(t, "on", nextPacketId()))
                            markSelfPub(t, "on")
                            AppLog.add("小爱语音：$t 已补 armed 态（关后备箱卡停在「开」才收得到「关」）")
                        } catch (_: Throwable) {}
                    }
                }
                if (okTopics.isEmpty()) {
                    throw java.io.IOException("所有主题都未收到 SUBACK（${topics.size} 个）")
                }
                if (okTopics.size < topics.size) {
                    AppLog.add("小爱语音：⚠ 有主题订阅失败（在线 ${okTopics.size}/${topics.size}）：" +
                        "未订上的 " + topics.filter { it !in okTopics }.joinToString("、"))
                }
                connected = true
                connAt = System.currentTimeMillis()
                setState(true, "小爱语音已在线（${okTopics.size}/${topics.size} 个主题）", quiet)

                // ★ 3.15.86：初次没订上的主题，连接稳定后由主循环自动补订（治「后台重连时部分卡片离线」）。
                val pendingResub = topics.filter { it !in okTopics }.toMutableList()

                // ★ 3.14.101：连续无回包轮数。收到**任何**报文就清零，
                //   连续 DEAD_ROUNDS 轮（每轮 SO_TIMEOUT_MS）什么都没有 ⇒ 判定僵尸连接。
                var silent = 0
                // ★ 3.15.86：补订状态 —— 一次只补订一个主题，等它的 SUBACK 确认成功再订下一个。
                var resubTopic: String? = null
                var resubPid = 0
                var resubAt = 0L
                while (running) {
                    val readStartAt = System.currentTimeMillis()
                    val p = try {
                        readPacket(inp)
                    } catch (e: java.net.SocketTimeoutException) {
                        silent++
                        if (silent >= DEAD_ROUNDS) {
                            // 写 PINGREQ 也不报错、却一直收不到任何回包 ——
                            // 这就是"半开连接"，只能主动断掉重来。
                            throw java.io.IOException("心跳 ${silent} 轮无任何回包，判定连接已死")
                        }
                        send(out, byteArrayOf(0xC0.toByte(), 0x00))   // PINGREQ
                        val nowMs = System.currentTimeMillis()
                        // ★ 3.15.86 冻结自检：本轮 read 超时的**实际耗时**远超 SO_TIMEOUT(15s)
                        //   ⇒ 系统冻结了 CPU（WakeLock 没保住 / ROM 强杀 Doze），broker 大概率已按
                        //   30s keepalive 踢线（卡片已离线）。继续傻等只会让 App 端自欺「还在线」，
                        //   主动断掉重连才是正解。
                        if (nowMs - readStartAt >= KEEPALIVE_SEC * 1500L) {
                            throw java.io.IOException(
                                "心跳被系统冻结 ${(nowMs - readStartAt) / 1000}s（正常 15s）→ 主动重连"
                            )
                        }
                        // 上一条补订等了 RESUB_TIMEOUT_MS 还没等到 SUBACK ⇒ 视为丢包，放回待订
                        if (resubTopic != null && nowMs - resubAt >= RESUB_TIMEOUT_MS) {
                            resubTopic = null
                        }
                        // 补订：心跳间隙把没订上的主题重新订上（订阅失败 = 卡片离线，必须拉回来）
                        if (pendingResub.isNotEmpty() && resubTopic == null) {
                            resubAt = nowMs
                            val t = pendingResub.first()
                            resubTopic = t
                            resubPid = nextPacketId()
                            send(out, subscribePacket(t, resubPid))
                            AppLog.add("小爱语音：补订主题「$t」（初次订阅未成功）")
                        }
                        continue
                    }
                    if (p == null) break                       // 连接被对端关了
                    silent = 0                                 // ★ 收到东西 = 链路活着
                    when (p.type) {
                        3 -> handlePublish(p.body, p.qos, out)  // PUBLISH
                        13 -> {}                               // PINGRESP
                        9 -> {                                 // ★ 3.15.86：SUBACK（补订的确认）
                            val rt = resubTopic
                            if (rt != null && p.body.size >= 2) {
                                val pid = ((p.body[0].toInt() and 0xff) shl 8) or (p.body[1].toInt() and 0xff)
                                if (pid == resubPid) {
                                    val rc = if (p.body.size >= 3) (p.body[2].toInt() and 0xff) else 0
                                    resubTopic = null
                                    pendingResub.remove(rt)
                                    if (rc == 0x80) {
                                        AppLog.add("小爱语音：补订主题「$rt」被云端拒绝(0x80)，放弃")
                                    } else {
                                        AppLog.add("小爱语音：补订主题「$rt」成功，卡片恢复在线")
                                    }
                                }
                            }
                        }
                        14 -> { running = false }              // DISCONNECT
                        else -> {}                             // 4=PUBACK 等，无需处理
                    }
                }
                connected = false
                livedMs = if (connAt > 0L) System.currentTimeMillis() - connAt else 0L
                setState(false, "巴法云断开，准备重连", quiet)
            } catch (e: InterruptedException) {
                break
            } catch (t: Throwable) {
                connected = false
                livedMs = if (connAt > 0L) System.currentTimeMillis() - connAt else 0L
                setState(false, "巴法云连接失败：${t.message ?: t.javaClass.simpleName}", quiet)
            } finally {
                releaseWakeLock()
                if (activeSock === sock) activeSock = null
                // 断线后输出流立刻作废 —— 留着它，publish() 会往死 socket 上写（写不报错但也不会到达）
                activeOut = null
                try { sock?.close() } catch (_: Throwable) {}
            }
            if (!running) break
            // ★★★ 3.14.168：**退避只在"真的稳了"才重置**。
            //   原来 `backoff = 2_000L` 写在"连上"那一刻 ⇒ 「连上即断」时退避永远回到 2 秒
            //   ⇒ 每 2 秒一轮的握手风暴（实测 32 轮/64 秒）。现在：
            //     · 活够 STABLE_ALIVE_MS（真的稳）→ 清零并回到 2 秒；
            //     · 连上但活不够      → 判为「连上即断」，退避一路涨到 30 秒，
            //       并在第 1/2 次、之后每 20 次打一条**能指明方向**的诊断。
            //   ⚠ 「网络变化主动重连」（wakeUp）造成的短断不算 —— 那是我们自己关的。
            val recentNetWake = netWakeAt > 0L &&
                System.currentTimeMillis() - netWakeAt < STABLE_ALIVE_MS
            if (connAt > 0L && livedMs >= STABLE_ALIVE_MS) {
                shortLivedRounds = 0
                backoff = 2_000L
            } else if (connAt > 0L && !recentNetWake) {
                shortLivedRounds++
                if (shortLivedRounds == 1 || shortLivedRounds == 2 || shortLivedRounds % 20 == 0) {
                    AppLog.add("小爱语音：⚠ 连续 $shortLivedRounds 轮「连上即断」（上轮只活了 " +
                        "${livedMs / 1000}s）—— 巴法云上**同一个私钥只允许一个连接在线**，" +
                        "后连上的会把先连上的踢掉。请确认**没有别的设备 / 别的 App（含车机端）" +
                        "在用同一个巴法云私钥**；只保留一处即可恢复。")
                }
            }
            try { Thread.sleep(backoff) } catch (_: InterruptedException) { break }
            backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)   // 2s → 4s → … → 30s 封顶
        }
        connected = false
    }

    /** 收到一条指令：翻译 → 挡回投 → 方向过滤（普通卡只认「开」/ 反向卡只认「关」）→ 复位开关 → 防抖/去重 → 交给 [CloudCmdQueue] 排队执行 */
    private fun handlePublish(body: ByteArray, qos: Int, out: DataOutputStream) {
        val head = readStr2(body, 0) ?: return
        val topic = head.second
        // QoS0：payload 紧跟 topic；QoS1：中间还夹一个 2 字节 packet id，要跳过去
        var off = head.first
        if (qos > 0) off += 2
        if (off > body.size) return
        val text = String(body, off, body.size - off, Charsets.UTF_8)
        // ★★★ 3.24.35：**自己刚写出的同 payload 回投，先挡掉**（见 [selfPubHit]）——
        //   armed 复位写出的 `on` 被回投时，若不挡会被下面当指令再执行一轮。
        if (selfPubHit(topic, text)) return
        // ★★★ 3.14.66：**没配置的主题也记一条**。
        //   原来 `?: return` 静默丢掉 —— 万一用户那边小爱/米家的主题名跟我们表里的对不上，
        //   现象就是"喊了没反应、日志里一条都没有"，根本没法排查。现在原文留痕。
        // ★ 3.14.177：走 [actsFor] —— 锁车那条 topic 每次现按界面配置生成，其余查静态表。
        val acts = actsFor(topic)
        if (acts == null) {
            AppLog.add("小爱语音：收到未配置的主题「$topic」=「$text」，已忽略（主题名对不上？）")
            return
        }
        // ★ 3.24.35：反向语义卡（关后备箱）**只认「关」**—— 恰为 `off` 才是用户指令；
        //   `off#...` 是自己的执行回执、`on*` 是 armed 态回声/误喊，一律不执行。
        // ★★★ 3.14.102（用户：「命令只有开，关不绑定任何命令」）：其余卡**只认「开」**。
        //   3.14.66 那套"任何非空 payload 都触发"在此作废 —— 见 [isOnCmd] 的说明：
        //   现在"关空调"是它自己的开关卡（caracoff006），用户点「开」就关空调，
        //   不再需要靠 off 方向兜底。
        val offOk = offOkCard(acts)
        if (offOk) {
            if (text.trim().lowercase() != "off") {
                AppLog.add("小爱语音：$topic 收到「$text」—— 关后备箱卡只认「关」（忽略）")
                return
            }
        } else if (!isOnCmd(text)) {
            AppLog.add("小爱语音：$topic 收到「$text」—— 只绑「开」，该方向无任何动作（忽略）")
            return
        }
        // ★★★ 3.14.102：**先把开关复位，再执行**（见 [resetSwitch]）。
        //   复位必须抢在防抖/去重判断之前 —— 哪怕这条因为重复被丢，
        //   也要保证开关最终停在可再次触发的位置，否则米家/小爱下次会说"打开/关闭"
        //   被当成无效操作、根本不发指令。
        //   ★ 3.24.35：反向卡复位成 **on**（armed 待关），其余复位成 off。
        resetSwitch(out, topic, offOk)
        val now = System.currentTimeMillis()
        val last = lastFired[topic] ?: 0L
        if (now - last < DEBOUNCE_MS) {
            AppLog.add("小爱语音：$topic 2 秒内重复指令，已去重")
            return
        }
        // ★★★ 3.14.101（用户：「巴法云控制延迟好高」的治本一招）：
        //   **同一条链还在跑，就丢掉重复的整条链**（见 [activeChains]）。
        //   日志实测：carlock006（off→windows→lock）被触发 8 次 = 24 个任务排队，
        //   后面的 ac_on 足足等了 50 秒才跑完。链一结束就释放，不影响"过一会儿真想再锁一次"。
        synchronized(activeChains) {
            if (!activeChains.add(topic)) {
                AppLog.add("小爱语音：$topic 上一次指令链还在执行，丢弃这次重复指令")
                return
            }
        }
        lastFired[topic] = now
        val firstAction = acts.first()["action"]
        if (firstAction == null) {
            releaseChain(topic)
            return
        }
        AppLog.add("小爱语音：$topic 收到「$text」→ 执行 " +
            acts.joinToString("→") { it["action"] ?: "?" })
        onCommand?.invoke(topic, text, firstAction)
        runChain(acts, 0, topic)
    }

    /**
     * ★★★ 3.14.102：**把开关写回可再次触发的位置（自复位）**。
     *
     *   为什么非做不可：米家/小爱对开关设备只在**值变化**时产生一次事件。
     *   普通卡（只认「开」）：收到 on 立即写回 off —— 卡片永远显示「关」，
     *   每次操作都是干净的一次触发。
     *   ★ 3.24.35 反向卡（关后备箱，[OFF_OK_ACTIONS]）：收到 off 立即写回 **on**
     *   （armed 待关态）—— 卡片停在「开」，用户下次喊「关闭后备箱」才有 off 事件可发。
     *
     *   本方法只在 MQTT 线程里调用（`out` 是主循环那个 socket 的输出流），
     *   与 PINGREQ / SUBSCRIBE 共用同一条写路径，不存在并发写。
     *   自己写出的 payload 会被 broker 回投，但 [handlePublish] 开头的
     *   [selfPubHit]（4s 内同 payload 精确匹配）会把回声挡掉，无回环。
     */
    private fun resetSwitch(out: DataOutputStream, topic: String, armed: Boolean = false) {
        try {
            val payload = if (armed) "on" else "off"
            send(out, publishPacket(topic, payload, nextPacketId()))
            markSelfPub(topic, payload)
            AppLog.add("小爱语音：$topic 已自动复位为「${if (armed) "开(待关)" else "关"}」")
        } catch (t: Throwable) {
            AppLog.add("小爱语音：$topic 复位失败（${t.javaClass.simpleName} ${t.message ?: ""}）")
        }
    }

    /** 串行执行一条链（锁车链 off→windows→lock）。每条走队列，排队+超时规则完全一致。 */
    private fun runChain(acts: List<Map<String, String>>, idx: Int, chainKey: String) {
        if (idx >= acts.size) { releaseChain(chainKey); return }
        // ★★★ 3.20.41（用户 2026-10-28「联动锁车三个线路统一用锁车联动延时」）：
        //   蓝牙（[com.qinl.car.pub.bluetooth.BleLinkage.runLockChain]）和云端
        //   （[com.qinl.car.pub.CloudLockChain.run]）从 3.20.27 起都读 `linkage.stepGapMs`，
        //   只有小爱这条链是"上一跳 onDone 立刻发下一跳" —— 三条线路里唯一没有间隔的一条，
        //   于是同一条锁车联动，喊小爱和用 App 有**两种节奏**。
        //   现在同样现读同一个值（`BleLinkage.lockStepGapMs()`，0~3000 夹取，默认 500）：
        //     · 单步链（只勾了锁车）不受影响：gap 只在 idx>0 时生效；
        //     · 等待期间链占用（[activeChains]）不解 —— 重复触发照样被丢掉，不会堆队列；
        //     · 主线程 postDelayed，不阻塞 MQTT 读循环（sleep 会把心跳/订阅一起卡住）。
        val gapMs = com.qinl.car.pub.bluetooth.BleLinkage.lockStepGapMs()
        if (idx > 0 && gapMs > 0L) {
            AppLog.add("小爱语音：与上一跳间隔 ${gapMs}ms（联动步骤间隔，与蓝牙/云端同一个值）")
            gapHandler.postDelayed({ submitStep(acts, idx, chainKey) }, gapMs)
        } else {
            submitStep(acts, idx, chainKey)
        }
    }

    /** 真正下发第 [idx] 跳。拆出来只为让 [runChain] 能按联动间隔延时。 */
    private fun submitStep(acts: List<Map<String, String>>, idx: Int, chainKey: String) {
        if (idx >= acts.size) { releaseChain(chainKey); return }
        val a = acts[idx]
        val name = a["action"]
        if (name == null) { releaseChain(chainKey); return }
        val args = a.filterKeys { it != "action" }
        AppLog.add("小爱语音：下发 $name${if (args.isEmpty()) "" else " $args"}")
        CloudCmdQueue.submit(name, args, object : CloudCmdQueue.Callback {
            override fun onQueued(id: Int, ahead: Int) {}
            override fun onRunning(id: Int) {}
            override fun onDone(
                id: Int, ok: Boolean, note: String, detail: String,
                cancelled: Boolean, costMs: Long
            ) {
                AppLog.add("小爱语音：$name → ${if (ok && !cancelled) "成功" else "失败（$detail）"}")
                /* ★★★ 客户需求（2026-10-29）「巴法云要双向」：**执行结果写回原来那张卡**。
                   格式 `off#ok` / `off#err:<原因>`（★ 3.24.35 反向卡写 `on#…` 保持 armed）：
                     · 前缀必须是 `off`/`on` —— 巴法云开关卡的合法值；
                       写回去的消息不会被自己当指令执行（方向过滤 + [selfPubHit] 双保险）；
                     · `#` 后面是附带信息，巴法云 App 里能直接看到"成 / 没成 + 原因"。
                   为什么别用状态 topic 代劳：状态 topic 是车况快照（5 分钟一次），
                   用户点完卡片的 3 秒内要看到结果，等不到下一次车况。 */
                val armed = offOkCard(acts)
                val ackText = if (ok && !cancelled)
                    (if (armed) "on#ok" else "off#ok")
                else (if (armed) "on#err:" else "off#err:") +
                    (if (cancelled) "超时/被取消" else detail.ifBlank { "失败" })
                        .replace("\n", " ").take(40)
                try { publish(chainKey, ackText) } catch (_: Throwable) {}
                // 只有真正跑成功才继续下一跳；失败/被拒/超时一律**结束整条链并释放**，
                // 否则重复的链会把后面每一跳都堆进队列（正是延迟高的成因）。
                if (ok && !cancelled) runChain(acts, idx + 1, chainKey) else releaseChain(chainKey)
            }
        })
    }

    /** 释放链占用（成功 / 失败 / 被拒 都要调，漏了就会再也收不到这条 topic 的指令） */
    private fun releaseChain(key: String) {
        synchronized(activeChains) { activeChains.remove(key) }
    }

    /**
     * 连接状态变化。
     *
     * ★ 3.14.168：加 [quiet] —— 「连上即断」死循环时**不再每 2 秒刷两行**。
     *   静音只掐**日志与回调**，[connected] 状态照样如实更新（界面读的是它，不是日志）。
     *   真正的问题汇总由 [loop] 里那条「⚠ 连续 N 轮『连上即断』」负责，信息不会丢。
     */
    private fun setState(c: Boolean, note: String, quiet: Boolean = false) {
        connected = c
        if (quiet) return
        AppLog.add("小爱语音：$note")
        try { onState?.invoke(c, note) } catch (_: Throwable) {}
    }

    // ── MQTT 报文编解码（3.1.1）────────────────────────────────────────

    @Volatile private var packetId = 0
    private fun nextPacketId(): Int {
        packetId = (packetId + 1) and 0x7fff
        if (packetId == 0) packetId = 1
        return packetId
    }

    private fun connectPacket(clientId: String): ByteArray {
        val id = clientId.toByteArray(Charsets.UTF_8)
        val body = ByteArrayOutputStream()
        body.write(0x00); body.write(0x04)
        body.write('M'.code); body.write('Q'.code); body.write('T'.code); body.write('T'.code)
        body.write(0x04)                       // protocol level 4 = MQTT 3.1.1
        body.write(0x02)                       // clean session
        body.write(KEEPALIVE_SEC shr 8); body.write(KEEPALIVE_SEC and 0xff)
        body.write(id.size shr 8); body.write(id.size and 0xff)
        body.write(id)
        return packet(1, body.toByteArray())
    }

    private fun subscribePacket(topic: String, pid: Int): ByteArray {
        val t = topic.toByteArray(Charsets.UTF_8)
        val body = ByteArrayOutputStream()
        body.write(pid shr 8); body.write(pid and 0xff)
        body.write(t.size shr 8); body.write(t.size and 0xff)
        body.write(t)
        body.write(0x01)                       // QoS 1
        return packet(8, body.toByteArray())
    }

    /** 固定头：type<<4 | flags(=0) + 变长长度 */
    private fun packet(type: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(type shl 4)
        var n = body.size
        do {
            var b = n % 128
            n /= 128
            if (n > 0) b = b or 0x80
            out.write(b)
        } while (n > 0)
        out.write(body)
        return out.toByteArray()
    }

    /**
     * ★ 3.14.102：**PUBLISH 报文（QoS 1）** —— 用来把开关写回 off（见 [resetSwitch]）。
     *
     *   固定头第一字节 = type(3)<<4 | flags；QoS 1 的 flags = 0b0010 ⇒ 0x32（不再左移，见 [packetRaw]）。
     *   变长体 = topic 长度(2) + topic + packetId(2) + payload。
     *   broker 会回 PUBACK（报文类型 4），主循环的 `when` 走 else 忽略即可。
     */
    private fun publishPacket(topic: String, payload: String, pid: Int): ByteArray {
        val t = topic.toByteArray(Charsets.UTF_8)
        val p = payload.toByteArray(Charsets.UTF_8)
        val body = ByteArrayOutputStream()
        body.write(t.size shr 8); body.write(t.size and 0xff)
        body.write(t)
        body.write(pid shr 8); body.write(pid and 0xff)
        body.write(p)
        return packetRaw(0x32, body.toByteArray())
    }

    /** 与 [packet] 同样的长度编码，但首字节**原样写入**（已经含 flags，不能再 shl 4）。 */
    private fun packetRaw(first: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(first)
        var n = body.size
        do {
            var b = n % 128
            n /= 128
            if (n > 0) b = b or 0x80
            out.write(b)
        } while (n > 0)
        out.write(body)
        return out.toByteArray()
    }

    private class Packet(val type: Int, val qos: Int, val body: ByteArray)

    /** 读一个完整报文；连接断开返回 null（超时抛 [java.net.SocketTimeoutException]，由调用方处理心跳） */
    private fun readPacket(inp: DataInputStream): Packet? {
        val b0 = try { inp.read() } catch (e: java.net.SocketTimeoutException) { throw e }
        catch (_: Throwable) { return null }
        if (b0 < 0) return null
        val type = b0 shr 4
        val qos = (b0 shr 1) and 0x03          // PUBLISH 的 QoS 在第 1~2 位
        var mult = 1
        var len = 0
        while (true) {
            val b = try { inp.read() } catch (_: Throwable) { return null }
            if (b < 0) return null
            len += (b and 0x7f) * mult
            if ((b and 0x80) == 0) break
            mult *= 128
        }
        if (len <= 0) return Packet(type, qos, ByteArray(0))
        val body = ByteArray(len)
        var got = 0
        while (got < len) {
            val r = try { inp.read(body, got, len - got) } catch (_: Throwable) { return null }
            if (r < 0) return null
            got += r
        }
        return Packet(type, qos, body)
    }

    /** 从 offset 读一个 2 字节长度前缀的字符串。@return (结束位置, 字符串) */
    private fun readStr2(b: ByteArray, off: Int): Pair<Int, String>? {
        if (off + 2 > b.size) return null
        val n = (b[off].toInt() and 0xff shl 8) or (b[off + 1].toInt() and 0xff)
        if (off + 2 + n > b.size) return null
        return Pair(off + 2 + n, String(b, off + 2, n, Charsets.UTF_8))
    }

}

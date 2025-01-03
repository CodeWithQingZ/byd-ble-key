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
        "cartunk006" to listOf(mapOf("action" to "trunk_open")),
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
        val steps = CredentialManager.lockSteps()
        return buildList {
            // ★★★ 3.15.62（用户 2026-10-11）：`ac_off` 以「熄火候选」之名**加回**小爱锁车链
            //   （熄火 → 熄火候选 → 关车窗 → 锁车）。默认不勾 ⇒ 与蓝牙/云端三通道行为一致。
            if (steps.contains("off")) add(mapOf("action" to "off"))
            if (steps.contains("ac_off")) add(mapOf("action" to "ac_off"))
            if (steps.contains("windows")) add(mapOf("action" to "windows"))
            add(mapOf("action" to "lock"))          // ★ 必选：永远在
        }
    }

    /**
     * ★ 3.14.177：取某主题要执行的动作表。
     * 只有锁车那条 topic 是**动态**的（因为它受界面多选配置控制），其余查静态表。
     */
    private fun actsFor(topic: String): List<Map<String, String>>? =
        if (topic == TOPIC_LOCK) lockChainActs() else TOPIC_ACTIONS[topic]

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

    /** ★ 3.14.101：当前 socket —— 网络一变就关掉它，主循环读阻塞立刻返回 → 马上重连 */
    @Volatile private var activeSock: Socket? = null

    /** 网络变化回调（需要用 Context 注册，stop 时注销） */
    private var netCb: android.net.ConnectivityManager.NetworkCallback? = null
    @Volatile private var appCtx: Context? = null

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
    @Synchronized
    fun start(ctx: Context): Boolean {
        // ★★★ 3.15.35（用户 2026-10-10）：「没有登录账户 / 退出了账号 → 不自动进行任何网络收发」。
        //   小爱语音 MQTT 是**后台常驻长连接**（订阅 + 30s 心跳），是"自动网络接收"的典型代表 ——
        //   未登录时**一个线程都不起**（零耗电、零收发）；退出账户时由 WebBridge.logoutAccount() 主动 stop()。
        //   重新登录后 WebBridge.saveConfig 里的 restart() 会再把它拉起。
        //   ⚠ 已在跑（running=true）但账号被清时，这里顺手 stop()，确保不会"残留一条长连接"。
        if (!com.qinl.car.pub.byd.BydLocal.isConfigured()) {
            if (running) stop()
            AppLog.add("小爱语音：未登录账户，不启动 MQTT（已停止任何网络收发）")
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
        // ★ 3.14.101：光 interrupt 打不断阻塞中的 socket read —— 必须先关掉 socket，
        //   否则 stop 之后线程还挂在 read() 上，重连要等它自己超时（最长 45 秒）。
        try { activeSock?.close() } catch (_: Throwable) {}
        try { thread?.interrupt() } catch (_: Throwable) {}
        thread = null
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

                out.write(connectPacket(uid)); out.flush()
                val ca = readPacket(inp)
                if (ca == null || ca.type != 2) throw java.io.IOException("CONNACK 不对：${ca?.type}")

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
                for (t in TOPIC_ACTIONS.keys + TOPIC_LOCK) {
                    out.write(subscribePacket(t, nextPacketId())); out.flush()
                    // ★★★ 3.14.168：**SUBACK 必须核**。
                    //   原来这里 `readPacket(inp)` 连返回值都不看 —— 订阅阶段连接被对端关掉时
                    //   （正是「连上即断」的情形），照样往下走 ⇒ `connected = true` +
                    //   打一条「已在线」= **谎报在线**，用户以为小爱能用，其实一条指令都收不到。
                    val sa = readPacket(inp)
                    if (sa == null || sa.type != 9) {
                        throw java.io.IOException("订阅 $t 未收到 SUBACK（type=${sa?.type}）")
                    }
                }
                connected = true
                connAt = System.currentTimeMillis()
                setState(true, "小爱语音已在线（${TOPIC_ACTIONS.size + 1} 个主题）", quiet)

                // ★ 3.14.101：连续无回包轮数。收到**任何**报文就清零，
                //   连续 DEAD_ROUNDS 轮（每轮 SO_TIMEOUT_MS）什么都没有 ⇒ 判定僵尸连接。
                var silent = 0
                while (running) {
                    val p = try {
                        readPacket(inp)
                    } catch (e: java.net.SocketTimeoutException) {
                        silent++
                        if (silent >= DEAD_ROUNDS) {
                            // 写 PINGREQ 也不报错、却一直收不到任何回包 ——
                            // 这就是"半开连接"，只能主动断掉重来。
                            throw java.io.IOException("心跳 ${silent} 轮无任何回包，判定连接已死")
                        }
                        out.write(byteArrayOf(0xC0.toByte(), 0x00)); out.flush()   // PINGREQ
                        continue
                    }
                    if (p == null) break                       // 连接被对端关了
                    silent = 0                                 // ★ 收到东西 = 链路活着
                    when (p.type) {
                        3 -> handlePublish(p.body, p.qos, out)  // PUBLISH
                        13 -> {}                               // PINGRESP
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
                if (activeSock === sock) activeSock = null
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

    /** 收到一条指令：翻译 → 只认「开」→ 复位开关 → 防抖/去重 → 交给 [CloudCmdQueue] 排队执行 */
    private fun handlePublish(body: ByteArray, qos: Int, out: DataOutputStream) {
        val head = readStr2(body, 0) ?: return
        val topic = head.second
        // QoS0：payload 紧跟 topic；QoS1：中间还夹一个 2 字节 packet id，要跳过去
        var off = head.first
        if (qos > 0) off += 2
        if (off > body.size) return
        val text = String(body, off, body.size - off, Charsets.UTF_8)
        // ★★★ 3.14.66：**没配置的主题也记一条**。
        //   原来 `?: return` 静默丢掉 —— 万一用户那边小爱/米家的主题名跟我们表里的对不上，
        //   现象就是"喊了没反应、日志里一条都没有"，根本没法排查。现在原文留痕。
        // ★ 3.14.177：走 [actsFor] —— 锁车那条 topic 每次现按界面配置生成，其余查静态表。
        val acts = actsFor(topic)
        if (acts == null) {
            AppLog.add("小爱语音：收到未配置的主题「$topic」=「$text」，已忽略（主题名对不上？）")
            return
        }
        // ★★★ 3.14.102（用户：「命令只有开，关不绑定任何命令」）：**只认「开」**。
        //   3.14.66 那套"任何非空 payload 都触发"在此作废 —— 见 [isOnCmd] 的说明：
        //   现在"关空调"是它自己的开关卡（caracoff006），用户点「开」就关空调，
        //   不再需要靠 off 方向兜底。
        if (!isOnCmd(text)) {
            AppLog.add("小爱语音：$topic 收到「$text」—— 只绑「开」，该方向无任何动作（忽略）")
            return
        }
        // ★★★ 3.14.102：**先把开关复位成 off，再执行**（见 [resetSwitch]）。
        //   复位必须抢在防抖/去重判断之前 —— 哪怕这条因为重复被丢，
        //   也要保证开关最终停在「关」，否则米家/小爱下次说"打开"会被当成无效操作、根本不发指令。
        resetSwitch(out, topic)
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
     * ★★★ 3.14.102：**把开关写回 off（自复位）**。
     *
     *   为什么非做不可：米家/小爱对开关设备只在**值从 off 变成 on** 时产生一次"打开"事件。
     *   卡片若一直停在 on，用户再说"打开解锁"，小爱会当成无效操作 —— **压根不发消息**，
     *   现象就是"点了/喊了没反应"。
     *   所以每收到一次 on，立即把它写回 off：卡片永远显示「关」，每次操作都是干净的触发。
     *
     *   本方法只在 MQTT 线程里调用（`out` 是主循环那个 socket 的输出流），
     *   与 PINGREQ / SUBSCRIBE 共用同一条写路径，不存在并发写。
     *   自己发出的 `off` 会被 broker 回投给我们，但 [isOnCmd] 只认 on ⇒ 天然无回环。
     */
    private fun resetSwitch(out: DataOutputStream, topic: String) {
        try {
            out.write(publishPacket(topic, "off", nextPacketId())); out.flush()
            AppLog.add("小爱语音：$topic 已自动复位为「关」")
        } catch (t: Throwable) {
            AppLog.add("小爱语音：$topic 复位失败（${t.javaClass.simpleName} ${t.message ?: ""}）")
        }
    }

    /** 串行执行一条链（锁车链 off→windows→lock）。每条走队列，排队+超时规则完全一致。 */
    private fun runChain(acts: List<Map<String, String>>, idx: Int, chainKey: String) {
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

    private fun readStr(b: ByteArray, off: Int): String? = readStr2(b, off)?.second
}

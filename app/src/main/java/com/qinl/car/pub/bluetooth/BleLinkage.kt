package com.qinl.car.pub.bluetooth

import android.content.Context
import android.util.Log

import com.qinl.car.pub.CredentialManager

import kotlinx.coroutines.withTimeoutOrNull

/**
 * ★★★ 3.14.38：蓝牙侧「锁车联动」。
 *
 * 用户 2026-09-28 原话：
 *   「蓝牙上锁 —— 为什么我的只是上锁？我不是要求了联动吗。
 *     蓝牙不需要云端那么久的延时，不牵扯风控。」
 *
 * ── 问题 ──
 *   服务器侧 `qinl_actions.py` 的锁车链是
 *       carlock006 的「关」= ["off", "ac_off", "windows", "lock"]
 *   即 **先熄火 → 关空调 → 关车窗 → 最后锁车**（2026-09-25 用户定案，
 *   原顺序 ["lock","off","windows"] 是反的，已修正）。
 *   ★ 2026-10-04 用户定案：锁车走**联动**，顺序为
 *       关空调 → 熄火 → 关车窗 → 锁车
 *     （相比服务器原链，把「关空调」提早到「熄火」之前）。
 *   ★★★ 2026-10-09（3.14.194）用户又定案：**去掉「关空调」**（比亚迪熄火即关空调，这一步冗余），
 *     ⇒ 最终顺序 = **熄火 → 关车窗 → 锁车**（三联动）。见 [lockChain] 的完整说明。
 *   而蓝牙直控此前**只发一个 0x07（上锁）** —— 两条通道行为不一致，
 *   这就是用户看到的「蓝牙上锁只是上锁」。
 *
 * ── 本模块做的事 ──
 *   把同一条链搬到蓝牙侧：**全部在手机本地用 BLE 直控逐条发送**，
 *   不经过云端、不进风控队列、不需要服务器的 `CHAIN_GAP=2s` +
 *   `WINDOW_AFTER_OFF_WAIT=8s`（云端为了等车真熄火防 code=283 额外加的 8 秒）。
 *
 * ── 两个必须保留的约束 ──
 *   ① **顺序不能乱，但不要空等**：三条是三个独立的 GATT 会话
 *      （一次会话只允许发一帧车控 —— 见 `BydBleSignClient.sendCtrlFrame` 的 `ctrlSent` 门闩），
 *      本来就是**串行 await**：上一步拿到执行结果帧才发下一步 —— 天然有序、不会并发。
 *      ★ 3.14.104（用户：「联动指令中间不要加延时了」）：**去掉了原来步骤间 3 秒的等待**。
 *      每步 `executeSignedCommand` 自己就会等到车端回执行结果帧才返回，
 *      再额外空等 3 秒只是白慢（整条锁车链白慢 6 秒，解锁体感最明显）。
 *      现在：上一步一返回，立刻发下一步。
 *   ② **降级绝不盲发**：任一动作的车控码取不到（so 未加载 / 返回 ≤0）就**跳过该条**
 *      并在结果里如实说明。错码可能触发完全相反的动作 —— 宁少做，不冒险。
 *
 * ── 顺序为什么不能颠倒 ──
 *   先锁车再熄火 → 部分车型会拒绝熄火（车已锁）；先关窗后熄火 → 车端 code=283 拒关窗。
 *   所以熄火必须在关窗之前；本链顺序：**off → windows → lock**（3.14.194 起去掉了 ac_off）。
 */
object BleLinkage {

    private const val TAG = "BleLinkage"

    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.16.84（用户 2026-10-22 原话：「只要把蓝牙锁车控制到3秒内就行 云端照常复核」）
    //   ⚠ 3.16.87 起「整链 3 秒 + 给锁车预留窗口」这套**已被换顺序取代**（见下方 3.16.87 说明）：
    //     锁车排第一步后不需要预留，也不需要 `⊘预算` 跳过中间步。下面保留历史背景。
    //
    // 背景：3.16.83 的链是「每步等到车机回执才发下一步」，回执上限 CMD_TIMEOUT_MS=8 秒；
    //   弱信号下一次超时就把整链拖长，而自动锁车发生在人已走远、链路随时会断的时刻。
    //
    // 定案：**整链硬预算 3 秒**，预算不够就少做中间步骤，把时间留给锁车：
    //   · 熄火 / 熄火候选 / 关窗：每步最多等 [STEP_WAIT_MS]（700ms）；
    //   · 锁车：必选步，**哪怕预算已尽也要发**；
    //   · 超预算一律如实记失败 ⇒ 上层 5 秒复核拿真车况裁决，不达成由云端兜底整链再跑
    //     （`BleScanService.scheduleAutoRecheck`，那条线本版**一行没动**）。
    //
    // 为什么不在这里等车况确认：车机不答主动查询（只回 0x2b），只会在状态变化后主动推 0x3D，
    //   等它没有时间上限 ⇒ 必然顶破 3 秒。真伪裁决交给 5 秒复核，那里蓝牙车况 + 云端车况都有。
    // ══════════════════════════════════════════════════════════════════════
    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.16.85（用户 2026-10-22「Ac 做完后发布」）：方案 A + C。
    //
    // ── 84 版发生了什么（用户截图 2026-10-22 11:58）──
    //   自动上锁 → `5秒复核发现【没锁上】→ 云端兜底：熄火✓ 关窗✓ 锁车✗`（7.0s），
    //   紧接着一分钟内第二次请求被并发/频率挡掉。根因不是"锁车码错"，是**预算分配错了**：
    //   弱信号（-91dBm）下熄火/关窗每步 700ms 必然等不到回执 ⇒ 两步烧掉 1.4s
    //   ⇒ 锁车只剩几百毫秒 ⇒ 必然超时 ⇒ 整条蓝牙链判失败 ⇒ 全部负载推到云端（再撞车）。
    //
    // ── 方案 A：中间步「写帧即发出」，不等回执 ──
    //   · 熄火 / 熄火候选 / 关窗：`sendCommandNoWait`（写帧 + 帧间隔 ≈ 300ms）⇒ 记 ✓(已发出)
    //   · 锁车：**照旧等回执 + 重发一次** —— 它是必选步，值得独占剩下的 ~2.4 秒
    //   · 真伪裁决不在链里：5 秒复核拿真车况（蓝牙优先、云端兜底）判断，
    //     这一步本来就不该由"回执"来决定（`result=1` 只代表车机受理，3.16.56 已实锤）
    //
    // ── 方案 C：蓝牙链失败不再立刻整链重打云端 ──
    //   见 `BleScanService.autoAction`：非超时失败也统一交给 `scheduleAutoRecheck`，
    //   由 5 秒复核那一条路决定要不要云端兜底 ⇒ 同一分钟不会出现两轮请求。
    // ══════════════════════════════════════════════════════════════════════
    // ══════════════════════════════════════════════════════════════════════
    // ★★★ 3.16.87（用户 2026-10-22 定案）：**锁车排第一步 + 预算不再共享**。
    //
    //   用户原话：「蓝牙上锁联动改成 先锁车。后熄火。最后再关窗。这样就不涉及到时长了。」
    //
    //   84/85 两版一直在"给锁车抢时间"（预留窗口、fire-and-forget 中间步），但只要锁车
    //   还排在最后，弱信号下它就永远是被挤的那一个。根治的办法不是继续挤时间，是**换顺序**：
    //     · 锁车 = 第一步 ⇒ 独占 [CHAIN_BUDGET_MS] 满额 3 秒，谁都挤不到它；
    //     · 熄火 / 熄火候选 / 关窗 = 后面各拿 [STEP_WAIT_MS]，不再看剩余预算、不再 `⊘预算` 跳过。
    //   整链时长上限 ≈ 3s + (n-1)×0.7s ≈ 5.1s —— 锁车早已在第一秒内做完，后面慢不影响锁没锁上。
    // ══════════════════════════════════════════════════════════════════════
    /** ★ 3.16.87：**锁车步独占的预算**（原"整链预算"，锁车已排第一步，实际就是给它的）。 */
    private const val CHAIN_BUDGET_MS = 3_000L
    /** 中间步（熄火 / 熄火候选 / 关窗）走"新建连接"时的单步等待。 */
    private const val STEP_WAIT_MS = 700L
    /** ★ 3.16.85：中间步「写帧即发出」的记账成本（写 40ms + 帧间隔 260ms + 余量）。 */
    private const val FIRE_COST_MS = 400L
    /** ★ 3.16.85：写帧这一步的外层兜底超时（蓝牙栈卡死时不至于拖垮整链）。 */
    private const val FIRE_WAIT_MS = 1_200L

    /**
     * 联动链里的一步。
     *
     * ★★★ 3.16.37（用户：「失败就是失败，成功就是成功」）：**删掉了 `tolerantNoAck`**。
     *   旧版给「熄火」开宽容，把"车机没回执"记成「跳过 / 视为已熄火」—— 既含糊又不成立
     *   （同一条 0x09，实机里有回 1、回 65(0x41)、完全不回三种，返回码反推不了车辆状态）。
     *   现在：没拿到执行结果就是**失败**；但「未回执行结果」不算链路级失败，
     *   **不会连坐后面的关车窗和锁车**（见 [isLinkLevelFail]）。
     */
    data class Step(
        val action: String,
        val label: String,
        val code: Int,
    )

    /** 一次联动的执行结果。 */
    data class Outcome(
        val okCount: Int,
        val total: Int,
        val detail: String,
        /** 关键步（lock）是否成功 —— 上层据此决定要不要回落云端。 */
        val keyOk: Boolean
    )

    /** 官方 so 是车控码唯一真值来源；取不到返回 null。 */
    private fun codeOf(nativeName: String): Int? =
        try {
            BydNativeBtBridge.getCommandCodes()[nativeName]?.takeIf { it in 1..0xFF }
        } catch (_: Throwable) {
            null
        }

    /**
     * ★★★ 3.16.35：**这条失败是不是「链路级」**（连不上 / 握手不过 / 服务发现失败 / 超时 / 断开）。
     *
     * 只有链路级失败才值得短路后续步骤 —— 链路都不通，后面每步都要重新建连握手，
     * 只会重复失败、白等（每步最长 45s）。而**业务级失败**（指令发出去了、车机没回执 /
     * 码不认识 / 动作被拒）说明链路是好的，后面该发的照发：
     * 用户 2026-10-18 截图里 `熄火候选✗ → 关车窗⊘跳过` 就是被业务失败连坐的窗口。
     *
     * 判定用异常文案关键字（[BydBleSignClient] 的原文案，改动那边要同步这里）：
     *   · 链路级：连接断开 / 服务发现失败 / 无匹配车控通道 / 握手 / 超时 / GATT /
     *            蓝牙不可用 / 蓝牙未开启 / 未激活 / 未配置 MAC / 没有蓝牙钥匙材料
     *   · 业务级：「指令已发出，车机未回执行结果」「软件与原厂都没产出控制帧」等 ⇒ 返回 false
     */
    /**
     * ★ 3.16.44（用户 2026-10-18 修「链路级失败没被识别」）：改为 **public** ——
     *   BleScanService 的自动动作重试（3.16.44）要用同一份分类，两处口径必须一致。
     *
     *   ⚠ 漏匹配实锤（diag-20261018-164035 / 16:39:16）：「车机蓝牙连接**已**断开」
     *   不含旧关键词「连接断开」（中间多个「已」字）⇒ isLinkLevelFail 误判为业务级
     *   ⇒ 联动链没短路，关车窗/锁车每步干等 23~24 秒，总 69.7s。
     */
    fun isLinkLevelFail(why: String): Boolean {
        val s = why.lowercase()
        val linkKeys = listOf(
            "连接断开", "连接已断开", "断开（蓝牙链路）", "服务发现失败", "无匹配车控通道", "未找到匹配",
            "握手", "超时", "timeout", "gatt", "status=133", "status=8",
            "蓝牙不可用", "蓝牙未开启", "未激活", "未配置目标车机", "没有蓝牙钥匙材料",
        )
        return linkKeys.any { s.contains(it) }
    }

    /**
     * 锁车联动链：**熄火 → 关车窗 → 锁车**（★3.14.194 起为**三联动**）。
     *
     * ── 3.14.194（用户 2026-10-09）：「比亚迪的熄火，和关空调的执行结果是一样。
     *    所以锁车联动中去掉关空调，只留熄火关窗锁车，四联动全部改成三联动。」──
     *   「关空调」这一步**已从链里删除**：比亚迪上熄火本身就把空调关掉，它是冗余的。
     *   代价还不小 —— 蓝牙侧每一步都是一次**完整重连 + 握手**，弱信号下最常挂的正是第一步
     *   （实测锁车链失败里第一步占大头），去掉它就少一次白等的机会。
     *   ⚠ 删的只是链里这一步：手动按钮 / 小爱 `caracoff006` 照旧能单独关空调。
     *
     * 关窗 / 熄火的码缺失时会自动从链中剔除（并在 [Outcome.detail] 里说明），
     * 但**锁车这一步永远在**（0x07 已真机标定）。
     *
     * ★★★ 3.14.177（用户 2026-10-08：「锁车是必选项，剩下的三个按钮是多选项」）：
     *   受**多选配置** [CredentialManager.LOCK_STEPS]（经 [CredentialManager.lockSteps] 读）控制 ——
     *   勾了哪步就发哪步；都不勾 = 只发一条 0x07 上锁。
     *   与云端侧 [com.qinl.car.pub.CloudLockChain] 共用**同一份**配置。
     *
     *   ⚠ 老用户兼容在 [CredentialManager.lockSteps] 里：没写过新键就回落旧开关
     *     （开 = 全勾，关 = 只锁车）。老配置里遗留的 `ac_off` 会在那里被自动过滤掉。
     */
    fun lockChain(): List<Step> {
        val steps = CredentialManager.lockSteps()
        return buildList {
            // ★★★ 3.16.87（用户 2026-10-22 定案）：**锁车提到第一步**。
            //
            //   原顺序「熄火 → 熄火候选 → 关窗 → 锁车」的致命问题是**锁车排最后**：
            //   整链只有 3 秒预算，前面的可选项各吃掉 400~700ms，留给锁车的常常只剩
            //   600~900ms（`remainingMs.coerceIn(LOCK_MIN_MS, …)`），而车机回 0x24 执行
            //   结果帧通常要 1.2~3 秒 ⇒ 锁车步必然超时 ⇒ `锁车✗`。
            //   更糟的是「复用长连接失败 → 新建连接重发」要求 `stepBudgetMs >= 1600`，
            //   900ms 连重发的资格都没有（见下方 runLockChain 里的判据）。
            //
            //   锁车是链里**唯一"不做就出事"**的一步（可选项失败只是少做了点收拾），
            //   把它排第一 ⇒ 它拿满 3 秒独立预算，再也不会被前面的步骤挤掉。
            //   用户原话：「先锁车。后熄火。最后再关窗。这样就不涉及到时长了。」
            //
            // ★★★ 3.16.74：锁车码用「官方 so 优先」。实车已验证闪灯用 so 的码（0x16）能成功，
            //   而手工标定表里同一项写的是 0x0a（错）⇒ 0x07「上锁」同样可疑
            //   （实车：解锁/熄火/上电/闪灯全过，唯独上锁永远无 0x24 回执）。
            add(Step("lock", "锁车", codeOf("LOCK") ?: 0x07))     // ★ 必选：永远在，且永远第一
            // ★ 3.14.194：`ac_off`（关空调）曾从链里移除（"熄火即关空调"）。
            // ★ 3.15.11 起的旧注释保留背景：部分车在**已熄火**时对熄火帧(0x09)零应答
            //   （同会话 0x05/0x0c/0x07 都秒回），会显示「熄火失败」。
            // ★ 3.16.37（用户）：不再用宽容去掩盖 —— 没回执就记失败；不连坐后续靠 isLinkLevelFail。
            if (steps.contains("off")) codeOf("STALL_VEHICLE")?.let { add(Step("off", "熄火", it)) }
            // ★★★ 3.15.62（用户 2026-10-11「部分车型熄火命令执行不了，只有关空调命令才能熄火」）：
            //   恢复 `ac_off` 这一步，界面显示名「熄火候选」—— 发的仍是**关空调**蓝牙码（TURN_OFF_AC）。
            if (steps.contains("ac_off")) codeOf("TURN_OFF_AC")?.let {
                // ★★★ 3.16.36（用户质疑「返回值是不是一样」后撤回上版改动）：
                //   上一版（3.16.35）给这一步加了 tolerantNoAck，前提是「车已熄火时车机零回执」。
                //   实机打脸：车已熄火时有的车**回 65(0x41) 车端操作失败**，不是不回；
                //   拿"没回执"或"非 1 的码"推"已熄火"都是错的 ⇒ **不加宽容**，如实报。
                //   关车窗不再被连坐，靠的是下面 isLinkLevelFail 的短路收紧（那条与返回码无关）。
                add(Step("ac_off", "熄火候选", it))
            }
            if (steps.contains("windows")) codeOf("RISE_AUTO_WINDOW")?.let { add(Step("windows", "关车窗", it)) }
        }
    }

    /**
     * 逐条执行锁车联动链。
     *
     * @param ctx    Android Context
     * @param mac    已绑定的车机 MAC
     * @param onStep 每完成一步回调一行人话（写日志 / 通知用），可空
     * @param manual ★★★ 3.16.52（用户 2026-10-18：「手动只锁车 自动保持联动」——
     *   3.16.44 那轮只改了云端腿、蓝牙腿漏改，本参数补上）：
     *   true = 手动点「锁车」⇒ **只发单条 0x07**，忽略 LOCK_STEPS 里的熄火/关窗多选
     *   （与官方 APP、云端 manual 路径同一口径）；false（默认）= 自动路径，照读配置联动。
     */
    suspend fun runLockChain(
        ctx: Context,
        mac: String,
        onStep: ((String) -> Unit)? = null,
        manual: Boolean = false
    ): Outcome {
        // ★ 3.16.52：手动 ⇒ 单条锁车（0x07 恒在，等价于「都不勾」的链）。
        //   ★ 3.16.74：码值改取官方 so（见 lockChain 里同款说明）。
        val lockCode = codeOf("LOCK") ?: 0x07
        val chain = if (manual) listOf(Step("lock", "锁车", lockCode)) else lockChain()
        val client = BydBleSignClient.getInstance(ctx)
        var okCount = 0
        var lockOk = false
        /** ★ 3.14.181：链内短路标记 —— 一旦判定链路不通，后面的步骤一步都不发。 */
        var aborted = false
        val notes = ArrayList<String>(chain.size)
        /** ★ 3.16.84：整链 3 秒硬预算的起算时刻。 */
        val chainStart = System.currentTimeMillis()

        chain.forEachIndexed { i, step ->
            // ★★★ 3.14.181（用户 2026-10-08 授权改法「A」）：**链内短路**。
            //
            //   用户实测现场（控制台账）：
            //     锁车（自动·离开）蓝牙联动·失败 `关空调✗→熄火✗→关车窗✗→锁车✗` **123.2s** · 信号 -95 dBm
            //   —— 123.2s ≈ 4 × 45s（[BydBleSignClient.TIMEOUT_MS]），即**四步全在等超时**，
            //   期间车一直没锁上，用户干等两分钟。
            //
            //   判据：链路级失败（连不上 / 握手不通 / 认证被拒 / 超时）意味着**后续每一步都要
            //   重新建连 + 握手**，弱信号下只会更慢、更不可能成功 —— 继续发就是纯白等。
            //   已判定不通 ⇒ 整条链立即中止，把控制权尽快交给云端兜底。
            //
            //   兜底保证（车不会漏锁）：上层在蓝牙失败后必然转「蓝牙失败→云端」——
            //     · 自动：见 `BleScanService.autoAction` → `reportGate("far")` → `CloudLockChain.run`（含 lock）
            //     · 手动：见 `WebBridge` 控车 lock 失败分支 → 远程链路 `CloudLockChain.run`（含 lock）
            //   云端链里同样有「锁车」这一步，所以这里跳过 lock 不会让车漏锁，只是换了通道。
            // ★★★ 3.14.192（用户 2026-10-09「**蓝牙 80-99 锁车失败，这个问题要处理**」）：
            //   **链内短路不许把「锁车」一起吃掉**。
            //
            //   为什么必须改：锁车是**必选步**（关空调 / 熄火 / 关车窗 都只是可选项），
            //   而且是整条链里**唯一"不做就出事"**的一步 —— 车没锁 = 真丢了。
            //   用"前面某步失败"去连坐它，等于拿最关键的步骤给最不关键的步骤陪葬。
            //
            //   现场（pub-logs 2026-10-07~09 全量统计）：
            //     · 判定「远离」→ 蓝牙锁车链：**失败 25 次，其中「锁车✗」23 次（92%）**
            //     · 弱信号区（RSSI -80~-99）尤其严重：第一步「关空调」握手就要撞
            //       GATT 133（`2902 描述符写入结果 status=133`）/ 断开（`status=8`）
            //       —— 全库两天 `status=133` 出现 6372 次
            //     · 一步失败 ⇒ 181 的短路把它**后面全部跳过**（锁车也在内）⇒ `lockOk=false`
            //       ⇒ 转云端；而**云端链当时也有同样的短路**（同样吃掉锁车）
            //       ⇒ 两条路都没锁上（两天里"蓝牙失败 + 云端也失败"共 12 次）
            //
            //   改动语义：短路只用来省掉**中间三个可选项**的白等（181 的初衷：别白等 123 秒）；
            //   **「锁车」永远照发**。代价最多是这一步的一次握手 / 一次超时（≤45s），
            //   换来"车一定被锁"—— 这笔账怎么算都值。
            if (aborted && step.action != "lock") {
                notes.add(step.label + "⊘跳过")
                onStep?.invoke("${step.label} 跳过：蓝牙链路已不通，不再逐个白等（每步最长 45 秒）")
                return@forEachIndexed
            }
            if (aborted) {
                // 能走到这里 = aborted 且这一步是「锁车」：前面虽然放弃了，锁车单独再试一次。
                onStep?.invoke("锁车：（前面步骤已放弃）锁车是必选步，仍单独再试一次")
            }
            // ★ 3.14.104（用户：「联动指令中间不要加延时了」）：**步骤间不再等待**。
            //   顺序仍严格保证 —— 每步是独立 GATT 会话，且 executeSignedCommand 会等到
            //   车端回执行结果帧（最长 3 秒）才返回，所以下一步天然排在上一步之后，
            //   不会并发、不会乱序，只是不再额外空等。
            //
            // ★★★ 3.16.84：现在还要守住 **整链 3 秒**（见文件头常量说明）。
            //   每步的等待预算从这里分配；中间步"发完就不剩时间锁车"时直接跳过。
            val isLockStep = step.action == "lock"
            // ★★★ 3.16.85（方案 A）：**中间步在长连接上不等回执**（见文件头 3.16.85 说明）。
            //   前提是长连接此刻真的活着 —— 链路不活时只能走"新建连接 + 认证"，
            //   那条路必须等到车端结果帧才回来，没法 fire-and-forget。
            val fireAndForget = !isLockStep && BleDirectSession.isLive()
            val stepCostMs = if (fireAndForget) FIRE_COST_MS else STEP_WAIT_MS
            // ★★★ 3.16.87（用户 2026-10-22 定案「先锁车。后熄火。最后再关窗。这样就不涉及到时长了」）：
            //
            //   旧模型：整链共享 3 秒预算，每一步从 `remainingMs` 里抠，抠不够就 `⊘预算` 跳过。
            //   锁车排最后 ⇒ 前面几步把预算吃光，锁车只剩 600~900ms ⇒ 必然超时 `锁车✗`。
            //
            //   新模型（配合 [lockChain] 把锁车排第一）：
            //     · **锁车步拿满 [CHAIN_BUDGET_MS]（3 秒）**，不与任何步骤共享，也不会被挤压；
            //     · **中间步（熄火/熄火候选/关窗）各自固定 [STEP_WAIT_MS]**，不再看剩余预算、
            //       不再因为"锁车还没跑"就被跳过 —— 锁车已经先做完了，它们没有理由让位。
            //
            //   代价：整链上限从 3 秒变成 ≈ 3s + (n-1)×0.7s ≈ 5.1s（弱信号时慢约 2 秒）。
            //   收益：**锁车这一步再也不会因为时长被判失败** —— 而它是链里唯一不做就出事的一步。
            //   ⚠ 锁车已经锁上之后，后面两步慢一点无所谓（人已经在走远了）。
            val stepBudgetMs: Long = if (isLockStep) {
                CHAIN_BUDGET_MS
            } else {
                stepCostMs
            }
            val r: Result<String> = if (fireAndForget) {
                // ★★★ 3.16.85（方案 A）：「写帧成功就算发出」。
                //   判据从"车机回了 result=1"降级为"帧真的交给蓝牙栈了" —— 这两步的结果
                //   本来就该由**车况**来判（熄火没熄火 / 窗关没关），5 秒复核会查。
                //   把省下的 1.4 秒全部让给锁车：它才是必须等回执的那一步。
                withTimeoutOrNull(FIRE_WAIT_MS) { BleDirectSession.sendCommandNoWait(step.code) }
                    ?.map { "已发出（不等回执，以车况复核为准）" }
                    ?: Result.failure(Exception("写帧超时（${FIRE_WAIT_MS}ms 内没写出去）"))
            } else try {
                // ★ 3.16.84：单步整体也套预算 —— 新建连接那条路（executeSignedCommand）自带
                //   45 秒超时，没有这层它会把"3 秒链"变成"45 秒链"。
                withTimeoutOrNull(stepBudgetMs) {
                    // ★★★ 3.16.69（用户「纯直连 + 蓝牙验证」）：直连会话已认证 ⇒ 整链复用同一条连接，
                    //   每步只写一帧、只看蓝牙回执（parseCtrlCmdResult==1），不再每步建连+认证，
                    //   也不等云端确认。整条锁车链从「N 次握手」变成「N 次写帧」。
                    // ★★★ 3.16.77（2026-10-21 21:17:40 铁证：cmd=0x07 写出后零下行帧）：
                    //   复用长连接**只在它真的活着**时才划算。车机只接受一条 BLE 连接，任何
                    //   "新建连接"的动作（手动解锁/闪灯/寻车/关窗）都会把它踢掉，而本进程不一定
                    //   收得到断开回调 ⇒ isLive() 可能还在撒谎。所以：**复用失败就立刻改用
                    //   "新建连接 + 认证"重发同一码**（那条路本次会话里 4 个动作全部实测成功）。
                    //   代价最坏多一次 1.5s 握手，换"锁车一定发得出去"。
                    // ★ 3.16.84：重发一次要 1.5s 握手，预算不足 1.6s 时**不再重发** ——
                    //   发不出去就如实失败，让 5 秒复核 + 云端兜底接手，别把链拖过 3 秒。
                    val directFirst = BleDirectSession.isLive()
                    var rr = if (directFirst) BleDirectSession.sendCommand(step.code, stepBudgetMs)
                    else client.executeSignedCommand(mac, step.code)
                    if (directFirst && rr.isFailure && stepBudgetMs >= 1_600L) {
                        val why0 = rr.exceptionOrNull()?.message ?: "未知"
                        onStep?.invoke("${step.label}：复用长连接失败（$why0）→ 改走新建连接重发一次")
                        rr = client.executeSignedCommand(mac, step.code)
                    } else if (directFirst && rr.isFailure) {
                        onStep?.invoke("${step.label}：复用长连接失败（预算 ${stepBudgetMs}ms 不够新建连接，不重发）")
                    }
                    rr
                } ?: Result.failure(Exception("3 秒预算内未完成（本步上限 ${stepBudgetMs}ms）"))
            } catch (t: Throwable) {
                Result.failure(t)
            }
            val good = r.isSuccess && r.getOrNull()?.isNotBlank() == true
            val why = r.getOrNull()?.takeIf { it.isNotBlank() }
                ?: r.exceptionOrNull()?.message ?: "未知"
            // ★ 3.15.11：这一步宽容 + 失败原因确为「未回执行结果」（控制帧已发出、车机没回结果帧）。
            // ⚠ 连接断开 / 认证不通 / 码被拒（why 是别的）**仍走 else 报失败**，真故障绝不能被吞。
            // ★★★ 3.16.37（用户：「失败就是失败，成功就是成功」）：
            //   取消「宽容无回执 ⇒ 记跳过」这一档 —— 没拿到车端执行结果就是**失败**，如实记 ✗。
            //   它**不会**再连坐后面（短路只看 isLinkLevelFail，「未回执行结果」不属于链路级），
            //   所以关车窗/锁车照常执行。
            when {
                good -> {
                    okCount++
                    if (step.action == "lock") lockOk = true
                    notes.add(step.label + "✓")
                    // ★ 3.16.85：中间步只是"发出去了"，别在控制台/通知里说成"完成"
                    //   （用户最烦的就是"提示成功但其实没做"）。
                    onStep?.invoke(
                        if (fireAndForget) "${step.label} 已发出（不等回执，看车况复核）"
                        else "${step.label} 完成"
                    )
                }
                else -> {
                    notes.add("${step.label}✗")
                    onStep?.invoke("${step.label} 失败：$why")
                    // ★★★ 3.14.181（改法「A」）：**链路不通即中止整条链**（省掉白等）。
                    // ★★★ 3.16.35（用户 2026-10-18 截图：`熄火候选✗ → 关车窗⊘跳过 → 锁车✓`）：
                    //   **短路判据收紧为「链路级失败」** —— 旧实现是"任何失败都短路"，
                    //   于是一步业务失败（车机对某条指令零回执 / 码被拒）就把后面**关车窗**
                    //   一起吃掉，用户看到"锁上了、窗没关"。业务失败 = 这一步没做成，
                    //   不代表链路不通 ⇒ 后面该发的照发（与云端链的语义对齐：
                    //   CloudLockChain 里也只有「超时取消」才短路）。
                    // ★ 3.16.84：**预算到点造成的"超时"不算链路级失败**。
                    //   链路可能是好的，只是我们为守 3 秒没等够 ⇒ 不许用它短路掉后面的
                    //   关窗 / 锁车（那正是用户要的两步）。真链路级（断开/握手/GATT）照旧短路。
                    val budgetTimeout = why.contains("超时") && stepBudgetMs < 8_000L
                    if (i < chain.lastIndex && isLinkLevelFail(why) && !budgetTimeout) {
                        aborted = true
                        onStep?.invoke("蓝牙链路已不通，后面 ${chain.size - i - 1} 步不再白等，立即转云端兜底")
                    } else if (i < chain.lastIndex) {
                        onStep?.invoke("${step.label} 是单步失败（链路正常），继续执行后续步骤")
                    }
                }
            }
            Log.i(TAG, "锁车联动 ${i + 1}/${chain.size} ${step.label}(0x%02x) -> ${if (good) "OK" else "FAIL"}"
                .format(step.code))
        }

        // ★ 3.14.150 / 3.14.177：**没勾**的步骤不该报"码未取到，本步跳过"
        //   （那会让人误以为漏做了联动）。只有勾了、且码确实缺失时才如实说明。
        // ★ 3.16.15：`ac_off`（熄火候选）已加回联动链，它缺码时同样要如实说明。
        val want = CredentialManager.lockSteps()
        val skipped = buildList {
            if (want.contains("off") && codeOf("STALL_VEHICLE") == null) add("熄火")
            if (want.contains("ac_off") && codeOf("TURN_OFF_AC") == null) add("熄火候选")
            if (want.contains("windows") && codeOf("RISE_AUTO_WINDOW") == null) add("关车窗")
        }
        val detail = buildString {
            append(notes.joinToString(" → "))
            if (skipped.isNotEmpty()) {
                append("（")
                append(skipped.joinToString("/"))
                append(" 的蓝牙码未取到，本步跳过）")
            }
        }
        // ★ 3.16.84：把整链耗时写进日志与人话，方便用户在诊断包里一眼看有没有超 3 秒。
        val costMs = System.currentTimeMillis() - chainStart
        Log.i(TAG, "锁车联动结束：$detail 耗时 ${costMs}ms（预算 ${CHAIN_BUDGET_MS}ms）")
        onStep?.invoke("联动结束：耗时 ${costMs}ms（预算 ${CHAIN_BUDGET_MS}ms）")
        return Outcome(okCount, chain.size, detail, lockOk)
    }
}

package com.qinl.car.pub

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * ★★★ 3.15.82（用户 2026-10-11）：「整一个高级设置。把所有能调的参数放出来，并且附上说明。
 *   连点关于 5 次才能调出。」
 *
 * ## 它是什么
 *   全 App 里那些**原本写死在代码里的可调参数**（扫描窗口 / 超时 / 重试 / 周期 / 阈值 …）的
 *   **统一存储 + 元数据表**。做这件事是为了：现场调参不用再改代码 → 重新打包 → 重装，
 *   在车里点几下就生效（绝大部分参数是**每轮现读**，改完下一轮即用，不用重启 App）。
 *
 * ## 怎么生效（这是关键，别以为只有界面）
 *   各模块的常量已从 `const val X = 200` 改成 `val X: Long get() = AdvancedConfig.long("scan.advFallbackMs")`
 *   —— 即**读常量 = 读这里的 prefs**。所以：
 *     · 界面上改一个值 → 写进 prefs → 下一次代码读该常量时就是新值；
 *     · 恢复默认 = 从 prefs 删掉该键 → getter 自动回落到表里的 `def`（= 代码原本的硬编码值）。
 *   ⇒ 表里的 `def` **必须**与该参数在代码里原先的硬编码值逐字一致，否则"恢复默认"会漂。
 *
 * ## 为什么不放在 CredentialManager
 *   这些不是凭据，走 Keystore 加密是浪费；而且 [BleScanService] 的 200ms 判定循环要频繁读它，
 *   必须是**最便宜**的一层（普通 SharedPreferences，值全在内存 map 里）。
 *
 * ## 边界（什么**不**放进来）
 *   协议地基类常量——车控码标定表、厂商 ID、服务/特征 UUID、云端端点 EP_*、上报的 App 版本号——
 *   **一律不放开**：它们不是"可调参数"，改错 = 控车直接失效。本表只收「改了有意义、且改错能自查」的量。
 */
object AdvancedConfig {

    const val PREFS = "qinl_advanced"

    /** ★ 3.16.82：一次性迁移标记（trunkMemoMs 默认 900000 → 120000），见 [migrate31682]。 */
    private const val KEY_MIG_31682 = "mig.31682.trunkMemo"

    /** 参数值类型（前端据此选控件）。 */
    enum class Kind { INT, LONG, BOOL, DOUBLE, TEXT }

    /**
     * 一条可调参数。
     *
     * @param key   存储键（也是前端与桥方法的唯一标识，稳定不变）
     * @param group 分组 id（见 [GROUPS]）
     * @param label 界面显示名
     * @param desc  一句话说明：它管什么、调大调小各有什么后果（**必填，这就是"附上说明"**）
     * @param kind  值类型
     * @param def   默认值（**= 代码里原本硬编码的值**，字符串形式；"恢复默认"即回落它）
     * @param unit  单位（展示用，如 ms / 次 / dBm）
     * @param min   最小值（数值型；空 = 不限，前端不夹但后端仍夹防手改）
     * @param max   最大值（同上）
     * @param step  步进（数值型；空 = 1）
     */
    data class Param(
        val key: String,
        val group: String,
        val label: String,
        val desc: String,
        val kind: Kind,
        val def: String,
        val unit: String = "",
        val min: String = "",
        val max: String = "",
        val step: String = ""
    )

    /** 分组（前端按这个顺序折叠展示）。 */
    data class Group(val id: String, val label: String)

    val GROUPS: List<Group> = listOf(
        Group("scan",  "蓝牙扫描"),
        // ★ 3.16.72（用户 2026-10-21）：「不用区分直连和公用了」+「直连专属里面那几个
        //   自定义设置好像也没用了吧」⇒ `gatt` 组（直连采样间隔 / 单次保持连接 / 断开后重连间隔）
        //   **整组删除**。这三项固化回 BleDirectSession 的硬编码值（500 / — / 300），不再放开。
        Group("trend", "信号净化与曲率"),
        Group("pocket", "口袋遮挡补偿"),
        // ★ 3.20.63：后台停扫（WiFi 信号门槛）。只登记给诊断/重置用 ——
        //   设置页的编辑入口是蓝牙页「后台扫描抑制 → 到家（WiFi）」下面那个输入框。
        Group("bgstop", "后台停扫"),
        Group("gate",  "运动与门控"),
        // ★★★ 3.20.26（用户 2026-10-26）：锁车联动。**只为本表/诊断包可读**而登记 ——
        //   前端设置页的渲染是白名单（app.js TUNE_ITEMS），不含本组 ⇒ 高级设置页不会重复出现，
        //   它的唯一编辑入口是设置页「锁车动作」卡的「步骤间隔（毫秒）」输入框。
        Group("linkage", "锁车联动"),
        Group("cloud", "云端命令"),
        Group("log",   "日志与上报")
    )

    // ═══════════════════════════════════════════════════════════════════════
    // 参数总表。⚠ 每条 def 必须与代码里原本的硬编码值一致（见类注释"怎么生效"）。
    // ═══════════════════════════════════════════════════════════════════════
    private val PARAMS: List<Param> = listOf(

        // ── 蓝牙扫描（BleScanService）──────────────────────────────────────
        /* ★★★ 3.20.9（用户 2026-10-25：「那就把这个自定义输入框放出来。最小值100。最大值1000。默认500」）：
           **息屏采样频率**终于放开了 —— 但它调的**不是广播扫描**（3.16.70 起已绑定车机后
           广播扫描整条停掉），而是纯直连唯一数据源 `BluetoothGatt.readRemoteRssi()` 的轮询周期。

           为什么调这个有意义（3.20.8 之前的现场）：
             · 采样间隔直接决定 `ProximityRssiFilter.leastSlope()` / `pathBend()` 有没有样本可用。
               稀疏车（实测测试车、PLATE_0006 约 4s 一点）下，5s 曲率窗里只有 1~2 点，
               `CURV_D2_MAX_GAP_MS` 门一挡、`n<2` 直接返回 0 ⇒ **锁车侧曲率整条失效**，
               只剩「相对建窗净涨 3dB」一条兜底 ⇒ 慢速掉头必然漏判（锁了又解）。
             · 采样密了以后最小二乘斜率的标准误 ∝ σ/√n：10 点→20 点，抖动假坡度明显变小，
               0.7~1.2dB/s 这个判决边界从「随机」变成「可判」。
             ⚠ 它**不会**让物理坡度变陡（+0.5dB/s 永远是 0.5），所以只解决「判据不工作/不准」，
               解决不了「坡度本身太缓」，后者要动锁车判据，不在这里。
           ⚠ 代价 = 息屏 CPU 唤醒次数。500→250ms 约等于翻倍唤醒，实测续航量级 2~4%/天。
             所以下限 100ms 只是「允许」，不建议常态用。 */
        Param("scan.rssiPollMs", "scan", "信号采样间隔", "★★★ 3.20.9：**息屏时多久读一次车机信号**。已绑定车机后判定/控车/车况全走直连（`readRemoteRssi`），本项就是它的轮询周期，也是主判定循环的节奏 —— 改完**下一轮就生效**，不用重启。<br>· 调小（100~300）＝ 采样更密：曲率/坡度判据样本更足、抖动更小，慢速走远和掉头更容易判准；代价是息屏唤醒次数变多、更耗电。<br>· 调大（700~1000）＝ 更省电：但 5 秒曲率窗里的点数会掉到 5~7 个，慢速动作的判决变粗，可能「锁得晚」或「该拦的没拦住」。<br>⚠ 它不是广播扫描频率（已绑定车机后根本不扫），也不占系统 5 次/30s 的扫描配额 —— 走 HCI 层，不受息屏限制。<br>默认 500。范围 100~1000。", Kind.INT, "500", "ms", "100", "1000", "50"),
        // ★ 3.16.72（用户 2026-10-21「看一下还有什么功能是没有用的？也去掉」）：
        //   `scan.discoverWindowMs` / `scan.discoverGapMs`（发现扫描窗口 / 间隔）**删除** ——
        //   3.16.x 删掉「窗口扫」之后，`DISCOVER_SCAN_WINDOW_MS` / `DISCOVER_SCAN_GAP_MS`
        //   两个 getter 全仓库零引用（纯死参数，改了什么都不会发生）。留着只会误导人。
        Param("scan.advFallbackMs", "scan", "广播样本新鲜期", "★★★ 纯广播模式最关键的一个参数：最近一次本车广播的 RSSI 在这么久内都当作有效判定样本。★ 3.15.97 实证（你的车日志）：车机未连接时约每 30 秒才广播一帧（实测 30/32/54s），而旧默认只有 3.5 秒 ⇒ 两次广播之间有 26 秒判定源「无样本」（波形平线、判定断流、易被零星弱帧误判）。默认已改为 45 秒以覆盖广播间隔。调大＝判定更黏（不怕广播稀疏）但人真走远后判锁变慢；调小＝更灵敏但广播一稀疏就断流。0=关闭（判定恒无样本，勿关）。", Kind.LONG, "45000", "ms", "0", "300000", "1000"),
        // ★ 3.16.x（用户定案）：`scan.stallMs`（扫描卡死重建阈值）已删除 —— 固定 10s（BleScanService.SCAN_STALL_MS），取消用户自定义。
        Param("scan.rebuildMinGapMs", "scan", "重建扫描最小间隔", "两次重建扫描之间的最小间隔（防抖）。太小会变成「重建→失败→再重建」的耗电死循环。", Kind.LONG, "20000", "ms", "2000", "300000", "1000"),
        // ★ 3.16.x（用户定案）：`scan.warmupMs`（开扫零回调判定）已删除 —— 固定 6s（BleScanService.SCAN_WARMUP_MS），取消用户自定义。
        Param("scan.warmupRebuildMax", "scan", "预热最大重建次数", "同一次进程内「开扫零回调」最多重建几次（防止附近真没设备时无限重建）。", Kind.INT, "5", "次", "1", "50", "1"),
        Param("scan.watchdogMs", "scan", "扫描看门狗周期", "主线程上无条件跑、检查「扫描协程还在不在」的周期。", Kind.LONG, "30000", "ms", "5000", "300000", "1000"),
        Param("scan.notifRefreshMs", "scan", "通知刷新间隔", "前台通知栏/锁屏上「信号在跳」的刷新频率。调小更实时、更费电。★ 3.15.107：默认 2s→5s —— 通知上的信号值 5s 一刷肉眼无差，省电。", Kind.LONG, "5000", "ms", "500", "60000", "500"),
        Param("scan.autoActionCooldownMs", "scan", "云端自动动作冷却", "靠近/离开**自动**触发的云端动作之间的最小间隔（蓝牙不受它影响）。", Kind.LONG, "15000", "ms", "1000", "300000", "1000"),
        Param("scan.connLostLockMs", "scan", "广播失联判锁宽限", "曾经扫到过本车、但广播失联超过这么久 → 判「人走远」→ 锁车。用来区分「真走远」和「偶尔丢几帧广播」。★ 3.15.107 修「30s vs 新鲜期 45s 不自洽（一失联立刻锁车）」：实际宽限 = max(本参数, 广播样本新鲜期 + 半个广播周期)，默认 60s —— 样本还新鲜就锁车是逻辑矛盾；本车广播 30s 一帧，偶发丢 1~2 帧（Doze/扫描卡顿/遮挡）不再误锁。真走远由阈值路径（净化值渐弱判锁）负责，不受本参数变慢影响。", Kind.LONG, "60000", "ms", "3000", "600000", "1000"),
        // ★ 3.16.x（用户 2026-10-15 定案）：`scan.lostStrongRssi` / `scan.lostStrongFactor`
        //   （失联强信号线 + 强信号宽限倍数）已整体删除 —— 判定无用，失联判锁只看单一门限。
        Param("scan.lockCooldownMs", "scan", "自动锁车最小间隔", "★★ 3.15.108（车内误锁实锤）：两次**成功**的自动锁车之间至少隔这么久（写入本机存储，跨重启/跨服务实例生效）。09:32:45 现场：一次误锁链（熄火+关窗+锁车）完成后 0 秒又触发第二次——同状态被判定循环重复触发 / START_STICKY 与看门狗拉起两个实例各判一次。本项让「熄火+关窗」这类不可逆动作绝不连做。0＝不限制。", Kind.LONG, "60000", "ms", "0", "600000", "1000"),
        Param("scan.connWindow", "scan", "信号平均窗样本数", "功率域平均窗长度（界面信号动画 + 诊断对照用；★ 3.15.103 起**不参与判定**——判定只看净化值）。", Kind.INT, "6", "个", "1", "20", "1"),
        // ★ 3.16.72（用户 2026-10-21）：「息屏保活这个设置也去掉。因为必须得熄屏保活嘛。
        //   不让用户自定义了。」⇒ `keepalive.screenScan` 参数**删除**，
        //   BleScanService.updateScreenKeepAlive() 恒定持锁（屏灭 + 车在身边即持 PARTIAL_WAKE_LOCK）。
        //   理由：这不只是「体验差异」—— 关掉就等于息屏后判定链被系统冻结、自动解锁/自动锁车失效，
        //   直接砸「静默执行」这条死命令。既然必须开，就不该给用户关掉的入口。
        // ★ 3.15.103：`scan.connNearConfirm`（解锁确认轮数）已删除 —— 用户指令「去掉解锁和锁车防抖和轮数」。
        // ★ 3.16.x（用户定案）：`scan.macFilter` / `scan.mfrFilter` 已删除 —— MAC/真身过滤带
        //   地址/厂商数据、**无法 offload**，熄屏后零投递（罚站元凶）。进程内扫描已一律改走
        //   可 offload 的服务 UUID 过滤（见 BleScanService.inAppFilters）。

        // ── RSSI 净化 + 曲率闸（ProximityRssiFilter）──
        //   ★ 3.15.103：这套参数是**防误触发的主力**（连续确认轮数已删，判定=单帧命中即触发）。
        /* ★★★ 3.20.71（用户 2026-10-30）：「曲率可以不用设置了。只用判断正负就行。
           曲率设置默认关，在关闭的状态不显示曲率的设置输入。打开的时候才显示。
           不判断曲率，直接判断上穿或者下穿。」
           ⇒ 曲率从「必过的一道闸」降级为**可选开关**，默认关：
             · 关（默认）＝ 判定完全不看曲率：上穿进入阈值就解锁、下穿离开阈值就锁车，
               只留「单步跳变门限」拦突变（那是抗干扰，不是曲率）；净化层的急拐回拉也一并停用；
             · 开 ＝ 曲率只看**正负**（不再比大小）：走近上穿那一步不许是下弯（d2 < 0 拒判），
               走远下穿那一步不许是上弯（d2 > 0 拒判）。
           为什么降级：用户反馈信号已经稳定，量值区间那套（基准×0.6 净涨下限、坡度上下限）
           在稳定链路上只会制造「该开不开」，而它原本要解决的问题（信号飘）已经不存在。 */
        Param("prox.curvEnable", "trend", "曲率判定",
            "默认关。关＝只看信号上穿/下穿阈值，不判曲率；开＝再加一道方向校验（走近不能是下弯、走远不能是上弯）。信号稳定就别开。",
            Kind.BOOL, "0"),
        Param("prox.emaAlpha", "trend", "EMA 平滑系数", "RSSI 指数平滑系数（默认 0.2）。调小＝更平滑更稳但更滞后；调大＝更跟手但更抖。", Kind.DOUBLE, "0.2", "", "0.02", "1", "0.02"),
        Param("prox.regWindow", "trend", "回归窗口点数", "线性回归外推用的最近样本数（默认 12）。外推预测「当前时刻」的 RSSI，补偿采集延迟。", Kind.INT, "12", "点", "3", "30", "1"),
        Param("prox.outlierDb", "trend", "野值剔除门限", "实测值与回归预测值相差超过这么多 dB 就判为野值（默认 8dB），用降 alpha 阻尼。", Kind.INT, "8", "dB", "2", "30", "1"),
        Param("prox.curvFilterDb", "trend", "波形曲率平滑", "★★ 3.16.32 澄清：本项在**净化层**动手，是**唯一会改变判定曲线本身**的曲率项 —— 它把尖峰抹平，所以**会**影响解锁快慢：调小＝抑制更狠，真实走近的爬升被压平，judged 涨得慢，趋势解锁更难达标（等于变严）；调大＝波形更原始，判定更跟手，但毛刺也更容易进曲线。它是「抗噪」旋钮，不是「灵敏度」旋钮——想调解锁灵敏度请改「趋势跨度」。样本不足 3 帧时不生效。", Kind.INT, "12", "dB", "2", "60", "1"),
        /* ★★★ 3.16.43（用户 2026-10-18）：**曲率只剩一个旋钮**。
           用户原话：「3 让曲率变成真正的曲率。拦截突变，也不能让太平缓的作为信号。
           用户只需要设定一个曲率，我们就应该生成一个曲率范围。只动作曲率范围内的，
           这个范围，并且要大。」
           ⇒ 原来的三条（走近·曲率准入 8dB / 走远·曲率准入 25dB / 曲率尖峰门 10dB）
             **全部删除**，改为本项一个基准值，由它按当前趋势跨度自动生成区间：
               · 最小净涨幅 = max(3dB, 基准 × 0.6)      ← 拦「太平缓」（平线/漂移）
               · 最缓坡度   = 最小净涨幅 ÷ 跨度(s)      ← 每秒至少涨这么多
               · 最陡坡度   = 最缓 × 3                  ← 拦「突变」（台阶/断档跳变）
               · 弯折上限   = 基准 × 2（**不低于 14dB**）← 拦「掏手机」式拐点
             区间宽度 = 3 倍坡度 + 2 倍弯折，刻意放宽（范围要大），只排除「根本不是坡」的形态。
           ⚠ 老用户 prefs 里残留的三个旧键不再被读取，无害。 */
        Param("prox.curvBaseDb", "trend", "解锁曲率基准", "★★★ 3.16.43 定案、3.16.51 起解锁方向只有一个旋钮：**调这一个就够**。系统按它自动生成全部解锁侧曲率判据：<br>· **太缓的不算** —— 窗内净涨幅至少要 基准×0.6（默认 8 → 4.8dB）。平线上 2dB 的抖动、站着漂移，全部不判；<br>· **太陡的不算** —— 每秒涨幅超过「最缓坡度×3」视为突变（台阶、断档跳变、掏手机），拒判；<br>· **拐太急的不算** —— 窗内二阶差分超过 基准×2（**不低于 14dB**：偏移兜底，基准调到 3~6 时弯折上限仍按 14 算，否则人贴车站定的 11~14dB 正常抖动会被当成台阶）拒判；<br>· **绕路的不算** —— 绕路比上限也由基准推导（基准×2，默认 R≤1.6）。<br>全部按「趋势跨度」自动换算，跨度改了不用重调。<br>⚠ 3.18.1 起本项<b>只负责解锁（走近）</b>，锁车（走远）改用下面独立的「锁车曲率基准」。<br>调大 = 更严（要求信号变化更明确，代价是慢走近可能解不开）；调小 = 更松。默认 8。", Kind.INT, "8", "dB", "3", "30", "1"),
        /* ★★★ 3.18.1（用户 2026-10-24：「拆开 解锁和上锁的曲率分开 确定要用曲率判定」）：
           新增**锁车专属**曲率基准。走近 / 走远的 RSSI 曲线形状不对称（走远 = 衰减 + 人体遮挡 +
           多径三重叠加，同一段距离掉得比走近更缓更碎，还夹着回头/绕车尾/开后备箱造成的上行段），
           共用一个基准必然二选一：按走近定 ⇒ 慢慢走远攒不齐；按走远定 ⇒ 走近的平台被当成走远。
           ⇒ 两套独立基准（本项 + prox.curvBaseDb），锁车侧所有阈值（净跌下限、坡度上下限、
             弯折上限）全部由本项单独推导，不再借解锁侧任何一个量。 */
        Param("prox.curvBaseDbLock", "trend", "锁车曲率基准", "★★★ 3.18.1：**锁车方向专用的曲率基准**，和解锁那个完全独立。走近和走远的信号形状本来就不对称（走远是信号衰减＋人体遮挡＋多径三重叠加，掉得比走近更缓更碎），共用一个就必然牺牲一头。<br>系统按本值单独生成锁车区间：<br>· **净跌下限** = 本值×0.6（默认 6 → 3.6dB）—— 没跌够＝没在走；<br>· **坡度下限** = 净跌下限 ÷ 窗长 —— 每秒至少掉这么多，贴着阈值线抖不算走远；<br>· **坡度上限** = 下限×8 —— 拦一帧窜下去的突变（真的瞬跳由「单步跳变门限」先拦）；<br>· **弯折上限** = 本值×2。<br>锁车**必须**落在区间里 —— 3.18.1 起「已经掉得够深」不再能免检曲线（那正是「人走近却先锁车」的根因）。<br>调大＝更严（要走得更干脆才锁，慢走散可能锁不上）；调小＝更松（慢慢走散也能锁，但站着漂移的也可能被当成走远）。默认 6。", Kind.INT, "6", "dB", "3", "30", "1"),
        Param("prox.stepJumpDb", "trend", "单步跳变门限", "★ 相邻两个净化样本之差超过本值 ⇒ 判为突变并拦掉（手机翻面/反射/旁边别的 BLE 源）。与曲率区间叠加：单步 |dy|、坡度区间、弯折上限都要过。调大＝更宽松（更灵敏，野值更易通过）；调小＝更严（可能把真·快速走近也拦下）。", Kind.INT, "20", "dB", "2", "60", "1"),
        Param("prox.maxReject", "trend", "连续野值上限", "连续这么多次被判野值后，强制接受并清空回归窗口（默认 3 次，防真实突变被一直当噪声压住）。", Kind.INT, "3", "次", "1", "20", "1"),
        Param("prox.farConfirmMs", "trend", "锁车持续确认", "★★ 3.15.108（用户在车里被误锁两次·熄火+关窗）：判定信号要**持续**低于离开阈值这么久，才真正锁车。兜里遮挡造成的 10~20s 缓降（-62→-81）单帧超阈 1dB 就会触发——本项让这类「降下去又回来」不再锁车。只加在锁车方向，解锁不受影响（走近该多快还是多快）。调大＝更不怕遮挡，真走远后锁车稍慢；0＝回到单帧即锁。", Kind.LONG, "5000", "ms", "0", "120000", "1000"),

        /* ★★★ 3.20.62（用户 2026-10-29 23:24「加入口袋遮挡自动调节信号值功能」）：
           同一位置，手机揣兜比拿在手上 RSSI 低 10~15dB（用户实测 -63 → -73~-78），
           固定阈值必然一头"罚站"一头"放太松"。这一组让补偿量按**真实遮挡量**自动调：
             · "在不在兜里"由距离传感器判（息屏 + 遮挡才算，见 PocketSense）；
             · "兜里衰减多少 dB"由翻转前后各 3 秒的中位数之差学出来（不是猜的常数）；
             · 生效方式：进/离两条阈值**同时**下移同样的量，迟滞带宽度不变。
           ⚠ 本机没有距离/光感传感器 ⇒ 整组不生效，行为与 3.20.61 完全一致。 */
        Param("pocket.enable", "pocket", "口袋遮挡自动补偿",
            "手机揣兜/放包里（息屏 + 距离传感器被挡住）时，把进入/离开阈值**一起下移**，掏出立刻还原。下移量默认自动学（见下一项）。关掉＝完全按原来的固定阈值判定。",
            Kind.BOOL, "1"),
        Param("pocket.unlockOnly", "pocket", "仅解锁（锁车不补偿）",
            "开启后，口袋遮挡补偿**只作用于解锁方向**（进阈值下移），锁车方向用基准离开阈值 —— 揣兜锁车不会被下移的阈值漏锁。关＝补偿对进/离两条都生效（原行为）。默认关。",
            Kind.BOOL, "0"),
        Param("pocket.offsetDb", "pocket", "固定补偿量", "填 0＝**自动学习**（推荐）：每次塞进/掏出时比较前后信号，学出这台手机的实际衰减量。填 1~30＝不再学，恒定下移这么多 dB（你觉得自动学得不准时再用手动）。", Kind.INT, "0", "dB", "0", "30", "1"),
        Param("pocket.maxOffsetDb", "pocket", "补偿上限", "自动学习最多把阈值下移多少 dB。上限越大＝兜里越容易解锁（但站着口袋朝向车时也更容易误开）。默认 12（实测衰减 10~15dB，取略保守）。", Kind.INT, "12", "dB", "3", "25", "1"),
        Param("pocket.guardMs", "pocket", "翻转静默期", "手机塞进兜/掏出来那一两秒，信号会台阶式跳 10~15dB —— 这段时间**两个方向都不判**，并重建净化窗，防「塞兜被当成走远而锁车」「掏出被当成走近而解锁」。默认 3000ms；0＝不静默（不建议）。", Kind.LONG, "3000", "ms", "0", "15000", "500"),

        /* ★★★ 3.20.63（用户 2026-10-29 23:42「Wifi启停加入信号值判定」）：
           WiFi 停扫（连上家里 SSID 就停后台）原来只凭 SSID 判，站在楼道里挂在 -78dBm 的
           弱信号上照样停 ⇒ 人往外走这一路自动解锁是死的。加一道信号值门槛：
           只有「SSID 对得上 **且** 信号 >= 门槛」才停扫，掉下去就照常扫描。
           判定实现在 BleRuntime.wifiPauseActive（带 5dB 迟滞，退出用门槛 − 5）。 */
        Param("bgstop.wifiRssi", "bgstop", "WiFi 停扫信号门槛",
            "连上名单里的 WiFi **并且** 信号不弱于这个值，才停后台扫描（视为人确实在家里）。WiFi 边缘那种「还连着但已经很弱」的情况（-75 以下）不再停 —— 那通常是人正在往车那边走。<br>调大（如 -60）＝只有紧贴路由器才停，最保守；调小（如 -82）＝几乎只要连上就停（回到旧行为，容易在楼道误停）。<br>默认 -70，范围 -95~-40。恢复扫描另走迟滞：掉到「门槛 − 5dB」以下才恢复，防门口反复启停。",
            Kind.INT, "-70", "dBm", "-95", "-40", "1"),
        // ★★★ 3.16.33（用户定案）：「**趋势解锁**」改为 R=L/D 绕路比判据（速度无关、无 dB 幅度门槛）。
        //   六条判据：①D>0 ②R≤绕路比门限 ③单步≤stepJump ④judged>动态地板 ⑤空档≤2.5s+两窗确认 ⑥窗内曲率尖峰<尖峰门。
        //   ⚠ **只在蓝牙页的「趋势解锁」开关打开时生效**（开关默认关；「趋势跨度」输入框也在蓝牙页）。
        //   ★★★ 3.16.51（用户 2026-10-18 20:05 发火「我要的是一个曲率」）：「绕路比上限」独立旋钮
        //   **从设置页删除** —— 绕路比门限改为**由「曲率基准」自动推导**（基准×2，默认 8→R≤1.6，
        //   与原默认完全一致）。用户视角只有一个曲率旋钮；旧 prefs 里残留的 trendBendMaxX10
        //   自定义值不再被读取（无害）。

        // ── 门控（CarStateGate / OccupancyCache）────────
        Param("carstate.freshMs", "gate", "车况新鲜窗", "控车前置校验里，车况数据超过这么久就算「陈旧」不可信。", Kind.LONG, "20000", "ms", "3000", "600000", "1000"),
        Param("carstate.trunkMemoMs", "gate", "后备箱记忆窗", "记住「后备箱刚开过」的时长 —— <b>只做兜底</b>。<br>★★★ 3.16.82（用户 2026-10-22）：默认 <b>15 分钟 → 2 分钟</b>。原因：原来这是判断后备箱开合的唯一依据，只由云端车况刷新更新，关闭后最长 15 分钟仍拦锁（用户体感＝「延时」）。现在多了两条实时通道：① <b>蓝牙车况帧的尾门位</b>（doorRearDoor，1=关/2=开，每次 0x3d 都会更新）；② <b>被拦时现拉一次车况</b>，新读数说已关就立刻放行。⇒ 本窗只剩「蓝牙不在线 + 云端也拉不到」时的兜底，2 分钟足够覆盖「下车绕到车尾关箱再走」。", Kind.LONG, "120000", "ms", "60000", "7200000", "60000"),
        Param("carstate.engineMemoMs", "gate", "熄火记忆窗（已不参与判定）", "⚠ 3.16.32 更正：**本项当前不影响锁车行为**。3.16.29 起「临时下车」豁免改为「必须真实取到车况」—— 优先用 20 秒新鲜读数，没有就现拉一次扫码车况（8 秒超时），**拉不到就不豁免、照常锁车**（宁可锁上也不盲信）。本项只剩「上次车况上报已熄火」的长时间记忆，供诊断读取；改大改小都不会让它重新变成豁免依据（旧文案「超过则判不出，维持豁免」是已作废的 3.16.13 行为）。", Kind.LONG, "900000", "ms", "60000", "7200000", "60000"),
        Param("occupancy.freshMs", "gate", "座椅占用缓存期", "座椅有人/无人的缓存新鲜期。", Kind.LONG, "600000", "ms", "10000", "7200000", "10000"),
        Param("ble.ccrPollMs", "gate", "蓝牙主动查车况周期", "★★★ 3.16.75（用户 2026-10-21 定案）：默认 <b>0 = 不发查询帧，纯被动收车机主动推的 0x3d</b>。<br>依据（diag-20261021-204008 硬证据）：直连常连 6 分钟内发了 <b>30+ 次</b> op=0x01 车况查询，车机<b>全部只回 0x2b、0 次 0x3d</b>；而老路径从来不发查询也照样能拿到车况 ⇒ <b>这台车机不答查询帧，只在状态变化时主动上报</b>。原 10 秒一轮纯属刷屏＋耗电。保留本项只为「万一将来车机固件改了口径」能一键开回来：填 >0 即按该周期查询（认证通过后仍会各查一次）。", Kind.LONG, "0", "ms", "0", "300000", "1000"),

        /* ★★★ 3.20.26（用户 2026-10-26）：「联动 500 毫秒间隔」+「加个自定义输入框，让用户根据
           他自己的车辆去自定义」，随后定案：「**默认值是 3.20.25 版本的默认值**」
           ⇒ 联动链**步骤之间的等待**从写死（3.14.104 起是 0）改成用户可填，**默认 0 = 不等待**
             （与 3.20.25 的既有行为逐字一致，老用户升级后体感不变；觉得熄火/关窗被拒的人再自己填）。
           依据（2026-10-25 07:28 用户本车 pub-logs）：
             · 0x07 锁车 result=1 → **40ms** 后发 0x09 熄火 → **结果=65（0x41 车端操作失败）**
             · 同一台车、同样状态，锁车后隔 **2 秒** 再发 0x09 → **结果=1，车真熄火**
           ⇒ 车机执行完一条指令有个处理窗口，紧跟的第二条会被拒。不同车型这个窗口长短不一
             （有的 200ms 就够，有的要 1.5~2s），所以本值必须放开给用户自己填。
           ⚠ 每隔一步就叠加本值 ⇒ 整链变长 (步数-1)×本值，自动锁车时人已在走远、链路随时会断，
             所以上限压到 3000ms。★ 3.20.33（用户 2026-10-27）默认改为 500ms —— 3.20.25 的 0
             在PLATE_0004 这类车机上会让"熄火→关窗→锁车"背靠背连写，后面几条容易被车机丢掉。
           ⚠ 挂 "linkage" 组，本组**已登记进 [GROUPS]** —— 目的只是让 dump()/exportText() 带上它
             （诊断包里必须看得到用户填了多少）。前端高级设置页是**白名单渲染**（app.js TUNE_ITEMS），
             不含本组 ⇒ 那一页不会重复出现。唯一编辑入口 = 设置页「锁车动作」卡的
             「步骤间隔（毫秒）」输入框（桥 setLockGap / st.lockGapMs；
             BleLinkage.lockStepGapMs() 每轮现读，改完下一次锁车即生效）。 */
        Param("linkage.stepGapMs", "linkage", "联动步骤间隔", "**蓝牙锁车 / 云端锁车 / 小爱语音锁车 —— 三条线路统一按这一个值**（3.20.41 起小爱线也补上）。锁车联动每一步之间等多久再发下一条。**默认 500 = 每步之间留半秒，范围 0~3000**。<br>· 有的车机刚执行完一条指令（尤其刚锁车）就拒收紧跟的第二条，回「车端操作失败（0x41）」—— 这时把本值调到 <b>1000~2000</b> 通常就好了（实测 500ms 往往还不够）。<br>· 填 0 ＝ 步骤之间立刻发下一条（3.20.25 的老行为，背靠背连写容易被车机丢帧）。<br>⚠ 本值会给整条链叠加 (步数-1)×间隔 的时间；自动锁车发生在人已走远、链路随时会断的时刻，别调太大。", Kind.LONG, "500", "ms", "0", "3000", "100"),

        // ── 云端命令（CloudCmdQueue / BydCar）────────────────────────────
        Param("cloud.timeoutMs", "cloud", "单条命令超时", "一条云端指令从入队到放弃等待的总时限。调大＝白等；调小＝可能误判「失败」。", Kind.LONG, "30000", "ms", "5000", "180000", "1000"),
        Param("cloud.maxWaiting", "cloud", "队列上限", "云端命令最多排队这么多条，超过直接如实拒绝（不再假装已受理）。", Kind.INT, "8", "条", "1", "99", "1"),
        Param("cloud.guardMs", "cloud", "自动动作最小间隔", "**仅自动路径**：同动作短时间内重复会被拦在入队之前（不打云端，避免撞风控）。", Kind.LONG, "10000", "ms", "500", "120000", "500"),
        Param("cloud.riskCooldownMs", "cloud", "风控冷却", "**仅自动路径**：撞上云台风控后，这么久内不再重复打（越打越黑）。到点自动放行。", Kind.LONG, "20000", "ms", "1000", "600000", "1000"),
        Param("cloud.pollTimes", "cloud", "控车确认轮数", "下发控车后轮询「执行结果」的总轮数。实测车端终态回得慢，调大＝白等。（见 BydCar 注释）", Kind.INT, "2", "轮", "1", "20", "1"),
        Param("cloud.pollMs", "cloud", "控车轮询间隔", "控车确认的轮询间隔（默认 1.5s）。", Kind.LONG, "1500", "ms", "200", "20000", "100"),
        Param("cloud.pinTtlMs", "cloud", "PIN 免密缓存", "控车 PIN 的本地免密缓存时长。调小＝更安全但更频繁走 PIN 校验、消耗配额。", Kind.LONG, "600000", "ms", "60000", "3600000", "60000"),
        Param("cloud.realtimePollTimes", "cloud", "车况轮询次数", "刷新车况时的轮询次数。", Kind.INT, "10", "次", "1", "60", "1"),
        /* ★★★ 3.20.25（用户 2026-10-26「取消云端复核的自动学习。把车复合时间放出来，让用户自己填写」）：
           **锁车复核延时** 从代码里（3.20.21 曾做过"自动学习"，实测一次都没生效）改为用户可填。
           它决定「蓝牙锁车指令发出后，等多久去拉云端车况判锁没锁上」：
             · 太短 → 车云同步还没跟上，云端回的是旧状态 ⇒ 判成"没锁上"→ 白补发一次；
             · 太长 → 台账/通知上的锁车结论出得慢（不会有安全后果，车早就锁了）。
           ⚠ 3.20.25 起等待方式是「边等边瞄」：车机回执（0x07 result=1）一到就立刻判达成，
             不会等满本值 ⇒ **正常情况下体感与填多少无关**，本值只管"回执没来时最多等多久"。 */
        Param("auto.recheckLockMs", "cloud", "锁车复核延时", "★ 3.20.25 用户可填：**蓝牙锁车指令发出后，最多等多久去拉云端车况复核**（默认 3000ms，范围 500~20000）。<br>· 调小（500~1500）＝ 有回执时没差别，没回执时更快拿到结论；但车云同步没跟上时，可能把「已经锁上了」判成「没锁上」→ 白补发一次云端锁车。<br>· 调大（4000~8000）＝ 更稳，几乎不会误判；代价是没回执时要等更久台账才落笔。<br>⚠ 车机回执一到就立刻判达成、**不会等满本值**，所以调大不会拖慢日常体感。<br>⚠ 3.20.25 起解锁不做云端复核，本项只作用于锁车。", Kind.LONG, "3000", "ms", "500", "20000", "500"),

        // ── 日志与上报（LogUploader / AppLog）────────────────────────────
        Param("log.keepDays", "log", "日志保留天数", "本机日志文件保留多少天（超期自动清理）。", Kind.INT, "7", "天", "1", "90", "1"),
        // ★★★ 3.16.83（用户 2026-10-22「把日志的时长拉到 20 分钟，现在的日志可用的信息太少了」）：
        //   500 → 8000。原来 500 行被「靠近诊断」**每秒一条**在 8 分钟内吃光（500s ≈ 8 分钟），
        //   加上直连/云端/控车零散行，实际可用窗口只有 5~7 分钟 —— 用户点完锁车、
        //   过几分钟再导包就只剩"失败"看不到"为什么"（3.16.75 的码表就是这么被刷掉的）。
        //   8000 行 ≈ 20~40 分钟（按每秒 1 条诊断 + 零散日志实测密度），内存约 1MB，可接受。
        Param("log.maxLines", "log", "内存日志行数", "内存里保留的最近日志行数（导出/上传的内容窗口）。默认 8000 行 ≈ 20~40 分钟（「靠近诊断」每秒 1 条是主要消耗）；调小省内存，调大能留更久。", Kind.INT, "8000", "行", "100", "20000", "100"),
        Param("log.autoPeriodMs", "log", "自动上传周期", "后台自动上传运行日志的周期（默认 24 小时）。", Kind.LONG, "86400000", "ms", "600000", "604800000", "60000"),
        Param("log.autoFirstDelayMs", "log", "首次上传延迟", "启动后多久做第一次自动上传。", Kind.LONG, "90000", "ms", "5000", "900000", "5000"),
        // ★ 此 key 有专用开关 #swMediaStyle 全链路活（index.html/app.js/setMediaStyle 桥），不走 dump 白名单（挂 "notify" 组、不在 GROUPS），勿删。
        Param("notify.mediaStyle", "notify", "通知改媒体形态", "开启后：常驻通知变成「媒体控制卡片」形态，锁屏直接露出 解锁/锁车/后备箱/自动化 四颗大按钮（部分国产 ROM 后台保活不住时，媒体会话能多拿一层 Doze 豁免）。默认关。⚠ 会顶掉原通知的多行状态仪表盘，且系统媒体面板会把它当「在播放」，介意别开。", Kind.BOOL, "0"),
        // ★★★ 2026-11-02：锁车「没锁好」报警自定义铃声。
        //   专用开关 #swLockAlarmSound + 选择音效按钮 #btnLockAlarmSoundPick（index.html/app.js），
        //   音效文件走既有的 pickSound("lock_alarm") 机制（WebBridge 拷到 filesDir/btn_custom_sound__lock_alarm）。
        //   挂 "notify" 组、不在 GROUPS ⇒ 高级设置页不重复出现，只在锁车/口袋卡里露一次。
        Param("notify.lockAlarmSoundEnable", "notify", "锁车没锁好·自定义铃声", "开启后：锁车复核发现「车门没锁好 / 锁车没做完」时，用你在「选择音效」里挑的那段音频代替系统默认提示音播放（通知照常弹、照常振动）。关＝走系统默认报警提示音。默认关。", Kind.BOOL, "0"),
        Param("notify.lockAlarmSoundName", "notify", "锁车报警铃声文件名", "仅记录用：最近一次为锁车报警挑的自定义音效文件名（展示用，真实文件在私有目录）。", Kind.TEXT, ""),

        // ★★★ 3.16.86（用户 2026-10-22）：「低频扫描 做成保活设置里可选项」。
        //   专用开关 #swLowScan（保活卡）全链路活：index.html / app.js / WebBridge.setLowScan。
        //   挂 "keepalive" 组且**不在 GROUPS 里** ⇒ 高级设置页不重复出现，只在保活卡露一次。
        Param("keepalive.lowScan", "keepalive", "低频扫描保活", "开启后：已绑定车机、走纯直连时<b>仍保留一路低频（BALANCED）广播扫描</b>当「喂活源」。<br>它不是判定主源（判定仍看直连连接态 RSSI），作用是让进程持续有蓝牙回调可干活 —— 在系统的省电/冻结评分里不算「闲着」，息屏被冻住后也更快解冻，靠近解锁的第一帧来得更早。<br>依据：3.15.27 之所以保活明显更好，是因为它长期挂着带过滤的常驻扫描、车机广播每几秒一帧持续驱动回调。<br>⚠ 代价：多一路常驻扫描注册 + 息屏略耗电（车机被连着时不广播，这项主要救「断连空窗」）。默认关。", Kind.BOOL, "0"),
        // ── ★ 3.16.90（用户 2026-10-23）：卡片中心 —— 媒体卡片按钮 / 桌面卡片。
        //    挂 "card" 组且不进 GROUPS ⇒ 不在高级设置页出现；专用 UI 在设置页「卡片中心」卡
        //    （WebBridge.cardCfg / setCardCfg 桥），这里只做存储与白名单。
        Param("media.btn1", "card", "媒体卡·键1", "锁屏媒体卡片通知第 1 颗按钮执行的动作。", Kind.TEXT, "unlock"),
        Param("media.btn2", "card", "媒体卡·键2", "锁屏媒体卡片通知第 2 颗按钮执行的动作。", Kind.TEXT, "lock"),
        Param("media.btn3", "card", "媒体卡·键3", "锁屏媒体卡片通知第 3 颗按钮执行的动作。", Kind.TEXT, "trunk_open"),
        Param("media.btn4", "card", "媒体卡·键4", "锁屏媒体卡片通知第 4 颗按钮执行的动作。", Kind.TEXT, "auto_toggle"),
        // ★ 3.16.90 修订（用户）：媒体会话播放/暂停/上一首/下一首不再单独配置，
        //   一律映射通知四钮（MediaCardCfg.sesAction）；桌面卡片开关/显示项整组撤销
        //   （卡片本身可由用户添加/移除，设置项无意义；按钮自定义在卡片自己的设置页）。
    )

    private val INDEX: Map<String, Param> = PARAMS.associateBy { it.key }

    @Volatile
    private var prefs: SharedPreferences? = null

    /** 幂等；在 [QinlApp.onCreate] 调一次即可。任何入口进来前都已就绪。 */
    fun init(ctx: Context) {
        if (prefs != null) return
        prefs = try {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            null
        }
        migrate31682()
    }

    /**
     * ★ 3.16.82 迁移：`carstate.trunkMemoMs` 默认 **900000 → 120000**。
     *
     * 为什么需要迁移：getter 的优先级是「prefs 里有值就用 prefs，否则用新默认」，
     * 而老用户里凡是点过设置页保存、或旧版 UI 写过全量的，prefs 里都存着 `900000`
     * ⇒ 光改默认值对他们**不生效**，后备箱延时照旧。
     *
     * 只搬「正好等于旧默认 900000」的值（= 从没真正改过它），自定义过的值一律不动。
     * 一次性：迁移过就打标记，之后用户再手动调 900000 也不会被反复覆盖。
     */
    private fun migrate31682() {
        try {
            val p = prefs ?: return
            if (p.getBoolean(KEY_MIG_31682, false)) return
            if (p.getString("carstate.trunkMemoMs", null) == "900000") {
                p.edit().remove("carstate.trunkMemoMs").apply()
            }
            p.edit().putBoolean(KEY_MIG_31682, true).apply()
        } catch (_: Throwable) {
        }
    }

    // ── 读（热路径入口：ctx 未就绪时一律回落默认值，绝不抛）────────────────

    /** 原始字符串；null = 从未设置过（用默认）。 */
    private fun raw(key: String): String? = try {
        prefs?.getString(key, null)
    } catch (_: Throwable) {
        null
    }

    private fun defOf(key: String): String = INDEX[key]?.def ?: ""

    fun long(key: String): Long = raw(key)?.toLongOrNull() ?: defOf(key).toLongOrNull() ?: 0L

    fun int(key: String): Int = raw(key)?.toIntOrNull() ?: defOf(key).toIntOrNull() ?: 0

    fun double(key: String): Double = raw(key)?.toDoubleOrNull() ?: defOf(key).toDoubleOrNull() ?: 0.0

    /** 布尔用 "1"/"0" 存。 */
    fun bool(key: String): Boolean {
        val v = raw(key) ?: return defOf(key) == "1" || defOf(key).equals("true", true)
        return v == "1" || v.equals("true", true)
    }

    /** 文本：空串视为「用默认」（正则/路径这类，空值是无效配置）。 */
    fun text(key: String): String {
        val v = raw(key)
        return if (v.isNullOrEmpty()) defOf(key) else v
    }

    // ── 写 ────────────────────────────────────────────────────────────────

    /** 写入一个参数（会按表里的 min/max 夹取数值；未知 key 忽略）。返回是否成功。 */
    fun set(key: String, value: String): Boolean {
        val p = INDEX[key] ?: return false
        val v = when (p.kind) {
            Kind.INT, Kind.LONG -> {
                val n = value.trim().toLongOrNull() ?: return false
                clampLong(n, p.min, p.max).toString()
            }
            Kind.DOUBLE -> {
                val n = value.trim().toDoubleOrNull() ?: return false
                clampDouble(n, p.min, p.max).toString()
            }
            Kind.BOOL -> if (value == "1" || value.equals("true", true)) "1" else "0"
            Kind.TEXT -> value
        }
        return try {
            prefs?.edit()?.putString(key, v)?.apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 单条恢复默认（= 从 prefs 删掉该键，getter 自动回落 def）。 */
    fun reset(key: String) {
        try {
            prefs?.edit()?.remove(key)?.apply()
        } catch (_: Throwable) {
        }
    }

    /** 全部恢复默认。 */
    fun resetAll() {
        try {
            prefs?.edit()?.clear()?.apply()
        } catch (_: Throwable) {
        }
    }

    /** 某参数当前是否被改过（与默认不同）。 */
    fun isDirty(key: String): Boolean = raw(key) != null

    private fun clampLong(n: Long, minS: String, maxS: String): Long {
        var v = n
        minS.toLongOrNull()?.let { if (v < it) v = it }
        maxS.toLongOrNull()?.let { if (v > it) v = it }
        return v
    }

    private fun clampDouble(n: Double, minS: String, maxS: String): Double {
        var v = n
        minS.toDoubleOrNull()?.let { if (v < it) v = it }
        maxS.toDoubleOrNull()?.let { if (v > it) v = it }
        return v
    }

    // ── 给界面用 ──────────────────────────────────────────────────────────

    /** 全部参数（含当前值）导成 JSON，供「高级设置」页渲染。 */
    fun dump(): String = try {
        val groupsArr = JSONArray()
        for (g in GROUPS) {
            val items = JSONArray()
            for (p in PARAMS) {
                if (p.group != g.id) continue
                items.put(JSONObject().apply {
                    put("key", p.key)
                    put("kind", p.kind.name)
                    put("min", p.min)
                    put("max", p.max)
                    put("def", p.def)
                    put("value", curValue(p))
                })
            }
            groupsArr.put(JSONObject().apply {
                put("id", g.id)
                put("items", items)
            })
        }
        JSONObject().put("groups", groupsArr).toString()
    } catch (t: Throwable) {
        JSONObject().put("error", t.message ?: "dump failed").toString()
    }

    // ═══════════════════════════════════════════════════════════════════════
    // ★★★ 3.16.42（用户 2026-10-18）：「日志文件要把用户自定义设置也搭配上。
    //   并且附上这个配置有什么用。」—— 导出诊断包用，纯文本、给人也给 AI 看。
    //
    //   为什么用 desc 原样带：这张表的 desc 本来就是这个用途（"它管什么、调大调小
    //   各有什么后果"），另写一份必然与界面上的说明不同步。
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * 全部参数 → 纯文本（分组 / 显示名 / 当前值 / 默认值 / 范围 / 说明）。
     * 与 [dump] 的区别：dump 给前端渲染控件（JSON、不含文案），本函数给人读。
     */
    fun exportText(): String {
        val sb = StringBuilder()
        for (g in GROUPS) {
            val list = PARAMS.filter { it.group == g.id }
            if (list.isEmpty()) continue
            sb.append("【").append(g.label).append("】\n")
            for (p in list) {
                sb.append("  · ").append(p.label).append(" = ").append(curValue(p))
                if (p.unit.isNotEmpty()) sb.append(" ").append(p.unit)
                sb.append(if (isDirty(p.key)) "   ★已改（默认 " else "   （默认 ")
                sb.append(p.def)
                if (p.unit.isNotEmpty() && p.def.isNotEmpty()) sb.append(" ").append(p.unit)
                sb.append("）")
                if (p.min.isNotEmpty() || p.max.isNotEmpty()) {
                    sb.append("   范围 ").append(p.min.ifEmpty { "-∞" })
                        .append(" ~ ").append(p.max.ifEmpty { "+∞" })
                }
                sb.append("\n      说明：").append(p.desc.replace("\n", " ")).append("\n")
            }
            sb.append("\n")
        }
        return sb.toString()
    }

    /**
     * 只列**用户动过的**参数（写过就算，哪怕写成默认值）。
     *
     * 排查时的第一顺位：绝大多数"行为跟别人不一样"都来自这里。
     * 每条后面只附说明的**第一句** —— 完整说明在 [exportText] 的第三节，这里要能一眼扫完。
     */
    fun exportDirtyText(): String {
        val sb = StringBuilder()
        for (p in PARAMS) {
            if (!isDirty(p.key)) continue
            sb.append("  · ").append(p.label).append(" = ").append(curValue(p))
            if (p.unit.isNotEmpty()) sb.append(" ").append(p.unit)
            sb.append("（默认 ").append(p.def)
            if (p.unit.isNotEmpty() && p.def.isNotEmpty()) sb.append(" ").append(p.unit)
            sb.append("）  ").append(firstSentence(p.desc)).append("\n")
        }
        return sb.toString()
    }

    /** 取一句说明（到第一个句号为止，最长 80 字）—— 用于"只需一句"的场合。 */
    private fun firstSentence(s: String): String {
        val t = s.replace("\n", " ").trim()
        val i = t.indexOf('。')
        val one = if (i > 0) t.substring(0, i + 1) else t
        return if (one.length > 80) one.take(80) + "…" else one
    }

    private fun curValue(p: Param): String = when (p.kind) {
        Kind.INT  -> int(p.key).toString()
        Kind.LONG -> long(p.key).toString()
        Kind.DOUBLE -> double(p.key).toString()
        Kind.BOOL -> if (bool(p.key)) "1" else "0"
        Kind.TEXT -> text(p.key)
    }
}

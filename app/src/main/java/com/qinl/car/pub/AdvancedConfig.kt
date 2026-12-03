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

    /** ★ 3.22.12：一次性迁移标记（rssiPollMs 默认 500 → 1200），见 [migrate32212]。 */
    private const val KEY_MIG_32212 = "mig.32212.rssiPoll"

    /** ★ 3.22.22：一次性迁移标记（rssiPollMs 清键回固定 500 + 删 lockCooldownMs），见 [migrate32222]。 */
    private const val KEY_MIG_32222 = "mig.32222.rssiPollFixed"

    /**
     * ★★★ 3.26.99：一次性迁移标记（微动整体删除）。
     * 清掉所有 `micro.*` 残留键，并把 `micro.brakePower` 搬到 `brake.power`。
     */
    private const val KEY_MIG_32699 = "mig.32699.microGone"

    /**
     * ★★★ 3.26.141：状态订阅默认关闭（回到 06 不订阅、纯被动 0x3d）。
     * 老用户 prefs 里可能已存 `ble.stateSubEnable=1`，而 getter 是「prefs 有值就用 prefs」，
     * 光改表里的 def 对升级安装无效 ⇒ 必须一次性清键让它回落到新默认 0，见 [migrate326141]。
     */
    private const val KEY_MIG_326141 = "mig.326141.stateSubOff"

    /** ★ 3.23.51：一次性迁移标记（清掉已删功能残留在 prefs 里的参数键），见 [migrate32351]。 */
    private const val KEY_MIG_32351 = "mig.32351.deadParams"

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
        Group("trend", "信号净化"),
        Group("pocket", "口袋遮挡补偿"),
        // ★ 3.20.63：后台停扫（WiFi 信号门槛）。只登记给诊断/重置用 ——
        //   设置页的编辑入口是蓝牙页「后台扫描抑制 → 到家（WiFi）」下面那个输入框。
        Group("bgstop", "后台停扫"),
        Group("gate",  "运动与门控"),
        // ★★★ 3.20.85：蓝牙卡死自愈（③ 看门狗 / ⑤ 云端兜底 / 日志开关）。
        //   登记进 GROUPS 是为了 dump()/advSet() 可读写（诊断包导出 + 桥改值）；
        //   前端设置页由 TUNE_ITEMS 白名单渲染（app.js 已同步加三行）。
        Group("blerecov", "蓝牙卡死自愈"),
        // ★★★ 3.20.26（用户 2026-10-26）：锁车联动。**只为本表/诊断包可读**而登记 ——
        //   前端设置页的渲染是白名单（app.js TUNE_ITEMS），不含本组 ⇒ 高级设置页不会重复出现，
        //   它的唯一编辑入口是设置页「锁车动作」卡的「步骤间隔（毫秒）」输入框。
        Group("linkage", "锁车联动"),
        Group("cloud", "云端命令"),
        Group("log",   "日志与上报"),
        // ★★★ 3.26.99：微动整体删除，本组只留「刹车自动上电」（独立功能）。
        Group("startup", "上电与启动"),
        Group("ble5", "BLE5 扩展广播")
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
               稀疏车（实测PLATE_0001、PLATE_0006 约 4s 一点）下，5s 曲率窗里只有 1~2 点，
               `CURV_D2_MAX_GAP_MS` 门一挡、`n<2` 直接返回 0 ⇒ **锁车侧曲率整条失效**，
               只剩「相对建窗净涨 3dB」一条兜底 ⇒ 慢速掉头必然漏判（锁了又解）。
             · 采样密了以后最小二乘斜率的标准误 ∝ σ/√n：10 点→20 点，抖动假坡度明显变小，
               0.7~1.2dB/s 这个判决边界从「随机」变成「可判」。
             ⚠ 它**不会**让物理坡度变陡（+0.5dB/s 永远是 0.5），所以只解决「判据不工作/不准」，
               解决不了「坡度本身太缓」，后者要动锁车判据，不在这里。
           ⚠ 代价 = 息屏 CPU 唤醒次数。500→250ms 约等于翻倍唤醒，实测续航量级 2~4%/天。
             所以下限 100ms 只是「允许」，不建议常态用。 */
        /* ★★★ 3.22.22（用户 2026-11-12）：「把采样时间 取消自定义 默认500ms 多发射信号，
           这个取消显示」⇒ 固定 500，**从界面撤掉入口**（app.js TUNE_ITEMS 已删该行）。
           为什么固定 500：这是「取数够密」与「不重复采样」的实测平衡点 —— 再密就是同一个
           连接事件里的重复值（点变多、信息量不变，还挤占 ATT 时隙）；再疏则 5 秒判定窗样本不足。
           参数本体保留：dump()/诊断包/advSet 仍可读写，只是用户不再有旋钮。 */
        Param("scan.rssiPollMs", "scan", "信号采样间隔", "固定 500ms，不再开放自定义（界面已撤掉入口）。", Kind.INT, "500", "ms", "500", "3000", "100"),
        // ★ 3.16.72（用户 2026-10-21「看一下还有什么功能是没有用的？也去掉」）：
        //   `scan.discoverWindowMs` / `scan.discoverGapMs`（发现扫描窗口 / 间隔）**删除** ——
        //   3.16.x 删掉「窗口扫」之后，`DISCOVER_SCAN_WINDOW_MS` / `DISCOVER_SCAN_GAP_MS`
        //   两个 getter 全仓库零引用（纯死参数，改了什么都不会发生）。留着只会误导人。
        Param("scan.advFallbackMs", "scan", "广播样本新鲜期", "★★★ 纯广播模式最关键的一个参数：最近一次本车广播的 RSSI 在这么久内都当作有效判定样本。<br>★ 3.24.91 起连接态优先：连接读数 10 秒内出现过就只信连接，本项只在连接彻底没有读数时兜底 —— 防的正是「广播路突然来一帧、比同一秒的连接读数高 20 多 dB」被当成走近（diag-20261122-034118：连接 -81，广播 -55；那帧还可能是芯片 offload 缓存里的旧帧）。<br>★ 3.15.97 实证（你的车日志）：车机未连接时约每 30 秒才广播一帧（实测 30/32/54s），而旧默认只有 3.5 秒 ⇒ 两次广播之间有 26 秒判定源「无样本」（波形平线、判定断流、易被零星弱帧误判）。默认 45 秒以覆盖广播间隔。<br>调大＝判定更黏（不怕广播稀疏）但人真走远后判锁变慢；调小＝更灵敏但广播一稀疏就断流。0=关闭（判定恒无样本，勿关）。", Kind.LONG, "45000", "ms", "0", "300000", "1000"),
        // ★ 3.16.x（用户定案）：`scan.stallMs`（扫描卡死重建阈值）已删除 —— 固定 10s（BleScanService.SCAN_STALL_MS），取消用户自定义。
        Param("scan.rebuildMinGapMs", "scan", "重建扫描最小间隔", "两次重建扫描之间的最小间隔（防抖）。太小会变成「重建→失败→再重建」的耗电死循环。", Kind.LONG, "20000", "ms", "2000", "300000", "1000"),
        // ★ 3.16.x（用户定案）：`scan.warmupMs`（开扫零回调判定）已删除 —— 固定 6s（BleScanService.SCAN_WARMUP_MS），取消用户自定义。
        Param("scan.warmupRebuildMax", "scan", "预热最大重建次数", "同一次进程内「开扫零回调」最多重建几次（防止附近真没设备时无限重建）。", Kind.INT, "5", "次", "1", "50", "1"),
        Param("scan.watchdogMs", "scan", "扫描看门狗周期", "主线程上无条件跑、检查「扫描协程还在不在」的周期。", Kind.LONG, "30000", "ms", "5000", "300000", "1000"),
        Param("scan.notifRefreshMs", "scan", "通知刷新间隔", "前台通知栏/锁屏上「信号在跳」的刷新频率。调小更实时、更费电。★ 3.15.107：默认 2s→5s —— 通知上的信号值 5s 一刷肉眼无差，省电。", Kind.LONG, "5000", "ms", "500", "60000", "500"),
        /* ★★★ 3.22.22（用户 2026-11-12）：「取消两次动作间隔 显示 这个没有生效
           这个拦截默认值10秒」⇒ 界面撤掉，固定 10 秒。
           「没生效」的真相：它只拦**云端**自动动作（lastCloudActionAt），蓝牙路径完全不看它 ——
           用户改了以为能拖慢蓝牙，实际毫无变化。既然这个名字天然误导，就不该留在界面上。 */
        Param("scan.autoActionCooldownMs", "scan", "云端自动动作冷却", "固定 10 秒（界面已撤掉入口）。只管云端自动动作，蓝牙路径不受它约束。", Kind.LONG, "10000", "ms", "1000", "300000", "1000"),
        Param("scan.connLostLockMs", "scan", "广播失联判锁宽限", "曾经扫到过本车、但广播失联超过这么久 → 判「人走远」→ 锁车。用来区分「真走远」和「偶尔丢几帧广播」。★ 3.15.107 修「30s vs 新鲜期 45s 不自洽（一失联立刻锁车）」：实际宽限 = max(本参数, 广播样本新鲜期 + 半个广播周期)，默认 60s —— 样本还新鲜就锁车是逻辑矛盾；本车广播 30s 一帧，偶发丢 1~2 帧（Doze/扫描卡顿/遮挡）不再误锁。真走远由阈值路径（净化值渐弱判锁）负责，不受本参数变慢影响。", Kind.LONG, "60000", "ms", "3000", "600000", "1000"),
        // ★ 3.16.x（用户 2026-10-15 定案）：`scan.lostStrongRssi` / `scan.lostStrongFactor`
        //   （失联强信号线 + 强信号宽限倍数）已整体删除 —— 判定无用，失联判锁只看单一门限。
        /* ★★★ 3.22.22（用户「取消两次锁车间隔 删除代码」）：`scan.lockCooldownMs` **整条删除**。
           护栏本身没删 —— 固定在 BleScanService.LOCK_COOLDOWN_MS = 60s 硬编码。
           理由：它挡的是「熄火+关窗+锁车」在 1 秒内连做两次（双实例/重复触发），
           是保险丝不是旋钮；删旋钮就够了，删保险丝会直接造成不可逆动作连做。 */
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
        /* ★★★ 3.22.22（用户 2026-11-12「曲率判定 趋势解锁取消 代码删除」）：
           `prox.curvEnable` / `prox.curvFilterDb` / `prox.curvBaseDb` / `prox.curvBaseDbLock`
           **四个参数全部删除**（界面入口也在同一版撤掉）。
           判定侧恒关（BleScanService 3.24.05 已把 curvOn / trendOn 等常量一并物理删除，
           只留 nearCrossSlopeOk 要用的 slopeHi 推导），净化层的曲率回拉整段删除。
           老用户 prefs 里的这四个键不再被任何代码读取，无害。 */
        Param("prox.emaAlpha", "trend", "EMA 平滑系数", "RSSI 指数平滑系数（默认 0.2）。调小＝更平滑更稳但更滞后；调大＝更跟手但更抖。", Kind.DOUBLE, "0.2", "", "0.02", "1", "0.02"),
        Param("prox.regWindow", "trend", "回归窗口点数", "线性回归外推用的最近样本数（默认 12）。外推预测「当前时刻」的 RSSI，补偿采集延迟。", Kind.INT, "12", "点", "3", "30", "1"),
        Param("prox.outlierDb", "trend", "野值剔除门限", "实测值与回归预测值相差超过这么多 dB 就判为野值（默认 8dB），用降 alpha 阻尼。", Kind.INT, "8", "dB", "2", "30", "1"),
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
        /* ★★★ 3.18.1（用户 2026-10-24：「拆开 解锁和上锁的曲率分开 确定要用曲率判定」）：
           新增**锁车专属**曲率基准。走近 / 走远的 RSSI 曲线形状不对称（走远 = 衰减 + 人体遮挡 +
           多径三重叠加，同一段距离掉得比走近更缓更碎，还夹着回头/绕车尾/开后备箱造成的上行段），
           共用一个基准必然二选一：按走近定 ⇒ 慢慢走远攒不齐；按走远定 ⇒ 走近的平台被当成走远。
           ⇒ 两套独立基准（本项 + prox.curvBaseDb），锁车侧所有阈值（净跌下限、坡度上下限、
             弯折上限）全部由本项单独推导，不再借解锁侧任何一个量。 */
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
        /* ★★★ 3.22.22（用户「口袋模式…默认仅解锁 取消这个选项 锁车不补偿」）：
           `pocket.unlockOnly` 参数删除 —— 补偿**恒为仅解锁**（锁车方向永不补偿）。
           判定侧已写死（BleScanService：pocketUnlockOnly = pocketOn / exitThresholdNow 同口径）。 */
        Param("pocket.offsetDb", "pocket", "固定补偿量", "填 0＝**自动学习**（推荐）：每次塞进/掏出时比较前后信号，学出这台手机的实际衰减量。填 1~30＝不再学，恒定下移这么多 dB（你觉得自动学得不准时再用手动）。", Kind.INT, "0", "dB", "0", "30", "1"),
        Param("pocket.maxOffsetDb", "pocket", "补偿上限", "自动学习最多把阈值下移多少 dB。上限越大＝兜里越容易解锁（但站着口袋朝向车时也更容易误开）。★3.23.18 起默认 8（原先 12，学到的值偏大，补偿过猛）。", Kind.INT, "8", "dB", "3", "25", "1"),
        Param("pocket.guardMs", "pocket", "翻转静默期", "手机塞进兜/掏出来那一两秒，信号会台阶式跳 10~15dB —— 这段时间**两个方向都不判**，并重建净化窗，防「塞兜被当成走远而锁车」「掏出被当成走近而解锁」。默认 3000ms；0＝不静默（不建议）。", Kind.LONG, "3000", "ms", "0", "15000", "500"),

        /* ★★★ 3.20.63（用户 2026-10-29 23:42「Wifi启停加入信号值判定」）：
           WiFi 停扫（连上家里 SSID 就停后台）原来只凭 SSID 判，站在楼道里挂在 -78dBm 的
           弱信号上照样停 ⇒ 人往外走这一路自动解锁是死的。加一道信号值门槛：
           只有「SSID 对得上 **且** 信号 >= 门槛」才停扫，掉下去就照常扫描。
           判定实现在 BleRuntime.wifiPauseActive（带 5dB 迟滞，退出用门槛 − 5）。 */
        Param("bgstop.wifiRssi", "bgstop", "WiFi 停扫信号门槛",
            "连上名单里的 WiFi **并且** 信号不弱于这个值，才停后台扫描（视为人确实在家里）。WiFi 边缘那种「还连着但已经很弱」的情况（-75 以下）不再停 —— 那通常是人正在往车那边走。<br>调大（如 -60）＝只有紧贴路由器才停，最保守；调小（如 -82）＝几乎只要连上就停（回到旧行为，容易在楼道误停）。<br>默认 -70，范围 -95~-40。恢复扫描另走迟滞：掉到「门槛 − 5dB」以下才恢复，防门口反复启停。",
            Kind.INT, "-70", "dBm", "-95", "-40", "1"),
        // ── 门控（CarStateGate / OccupancyCache）────────
        Param("carstate.freshMs", "gate", "车况新鲜窗", "控车前置校验里，车况数据超过这么久就算「陈旧」不可信。", Kind.LONG, "20000", "ms", "3000", "600000", "1000"),
        Param("carstate.trunkMemoMs", "gate", "后备箱记忆窗", "记住「后备箱刚开过」的时长 —— <b>只做兜底</b>。<br>★★★ 3.16.82（用户 2026-10-22）：默认 <b>15 分钟 → 2 分钟</b>。原因：原来这是判断后备箱开合的唯一依据，只由云端车况刷新更新，关闭后最长 15 分钟仍拦锁（用户体感＝「延时」）。现在多了两条实时通道：① <b>蓝牙车况帧的尾门位</b>（doorRearDoor，1=关/2=开，每次 0x3d 都会更新）；② <b>被拦时现拉一次车况</b>，新读数说已关就立刻放行。⇒ 本窗只剩「蓝牙不在线 + 云端也拉不到」时的兜底，2 分钟足够覆盖「下车绕到车尾关箱再走」。", Kind.LONG, "120000", "ms", "60000", "7200000", "60000"),
        Param("carstate.engineMemoMs", "gate", "熄火记忆窗（自学习复核用）", "「启动/熄火自学习复核」判「这一趟动作有没有生效」用的长记忆窗口，默认 <b>900000 = 15 分钟</b>。<br>⚠ 3.23.10 起它<b>不再</b>给「临时下车」判熄火用 —— 那条走独立的 15 秒窗口（见下面「临时下车·熄火判据窗」）。", Kind.LONG, "900000", "ms", "60000", "7200000", "60000"),
        // ★★★ 3.23.10（用户 2026-11-13）：「0x3d云端都15秒内」。
        //   「临时下车」判熄火只认 15 秒内的结论（0x3D 与云端两路同窗），超时就走现拉云端 / 媒体蓝牙兜底。
        Param("carstate.tempparkEngineFreshMs", "gate", "临时下车·熄火判据窗", "「临时下车」判「车熄没熄火」只采信 <b>这个时长内</b> 的车况结论（0x3D 帧与云端 brief 两条路共用同一个窗口）。默认 <b>15000 = 15 秒</b>。<br>超时 ⇒ 判不出，继续走下一条判据（现拉云端 → 媒体蓝牙链路）。<br>⚠ 调大会让「很久以前车没熄火」也能豁免这次的自动锁车。", Kind.LONG, "15000", "ms", "3000", "300000", "1000"),
        // ★★★ diag-122339（2026-11-03）：「临时下车」现拉车况的**云端快照新鲜闸**。
        //   判「是否已熄火」只信足够新的快照：time 早于「现在 - 本值」的快照一律丢弃重拉
        //   （旧快照多为上一段行程的熄火态，会把着车的车误判成已熄火 → 勾了临时下车仍被锁）。
        //   默认 120 秒 = 挡掉跨行程旧快照，又容忍车机时钟偏差/慢推；8 秒窗口内拿不到新鲜
        //   快照仍按 3.16.29 口径不豁免、照常锁车。填 0 = 关闭闸门（退回旧行为）。
        //   ★★★ 3.23.9（用户 2026-11-13「新鲜闸刀10秒」）：默认 **120000 → 10000**。
        //     2 分钟足以把「上一段行程熄火推的快照」当成本次的判据，那正是要挡的东西；
        //     判据顺序也已改成「0x3D → 云端 → 媒体蓝牙」，云端这一级必须足够新才配优先于蓝牙。
        Param("carstate.tempparkSnapFreshMs", "gate", "临时下车·快照新鲜闸", "「临时下车」现拉云端车况判熄火时，只采信 <b>time 距今不超过本值</b> 的快照；过期快照丢弃并换新串号重触发，8 秒窗口内拿不到新鲜快照 → 看媒体蓝牙链路兜底。默认 <b>10000 = 10 秒</b>（3.23.9 由 2 分钟收紧）：快照只要旧到能把上一段行程的熄火态当「现在」就不采信。填 0 = 关闭闸门（旧行为）。", Kind.LONG, "10000", "ms", "0", "600000", "1000"),
        // ★★★ 3.21.18（用户 2026-11-04）：「云端不是能判断最后更新时间吗？在所有需要判定的工作中
        //   调取的云端信息如果最后更新时间跟我们刷新的时间差 5 秒以上视为缓存信息，不作为判据」
        //   ⇒ 全局云端快照新鲜闸。CarStateGate.record 落库前先比对「快照 time」与「本次收到的时刻」，
        //     差超过本值就整份丢弃（不更新锁位/门/箱/熄火/车速任何一项判定依据），只留一行日志。
        //   ⚠ 填 0 = 关闭闸门（退回旧行为）。车机时钟明显偏慢的车型需要调大，否则会一直判过期。
        Param("carstate.cloudStaleMs", "gate", "云端快照新鲜闸（全局）", "所有<b>判定用</b>的云端车况，落库前先看车机上报时间：比本次刷新时刻早超过本值 ⇒ 视为<b>缓存快照</b>，整份丢弃、不作为任何判据（锁位 / 门 / 后备箱 / 熄火 / 车速全部不更新）。默认 <b>5000 = 5 秒</b>。<br>⚠ 车机时钟与手机不同步的车型（偏差 > 本值）会一直判过期 —— 那种情况把这个值调大，或填 0 关闭闸门。", Kind.LONG, "5000", "ms", "0", "300000", "1000"),
        Param("occupancy.freshMs", "gate", "座椅占用缓存期", "座椅有人/无人的缓存新鲜期。", Kind.LONG, "600000", "ms", "10000", "7200000", "10000"),
        Param("ble.ccrPollMs", "gate", "蓝牙主动查车况周期", "★★★ 3.16.75（用户 2026-10-21 定案）：默认 <b>0 = 不发查询帧，纯被动收车机主动推的 0x3d</b>。<br>依据（diag-20261021-204008 硬证据）：直连常连 6 分钟内发了 <b>30+ 次</b> op=0x01 车况查询，车机<b>全部只回 0x2b、0 次 0x3d</b>；而老路径从来不发查询也照样能拿到车况 ⇒ <b>这台车机不答查询帧，只在状态变化时主动上报</b>。原 10 秒一轮纯属刷屏＋耗电。保留本项只为「万一将来车机固件改了口径」能一键开回来：填 >0 即按该周期查询（认证通过后仍会各查一次）。", Kind.LONG, "0", "ms", "0", "300000", "1000"),
        /* ★★★ 3.26.141：订阅默认关闭 —— 回到 06（3.26.06）那种**不订阅、纯被动收 0x3d**的模式。
           原因：订阅帧在本车（DK）会触发 0x60 拒绝 → 会话作废 → 重认证风暴（3.26.07 那 30 轮），
           且订阅来的 0x23 车况帧喂给「车况判车内」后会把走近解锁整段抑制（电梯出来堵墙罚站）。
           关掉后车况只剩 0x3d 被动推 + 云端快照；代价是档位/车门/锁态实时性下降，
           但这台车实测本就不推 0x3d、查询也不答（ble.ccrPollMs 默认 0）。
           要恢复订阅：本项置 1（历史订阅实现完整保留，随时可开回）。 */
        Param("ble.stateSubEnable", "gate", "状态帧订阅（车况实时）", "认证通过后自动订阅车况帧，车机按 interval 连推 —— 档位、启动熄火、车门、锁态全在帧里。<br>★★★ 3.26.141 起<b>默认关</b>：本车订阅帧会触发 0x60 拒绝 → 重认证风暴，且 0x23 车况帧喂给「车况判车内」会抑制走近解锁（堵墙罚站）。关掉后车况只走 0x3d 被动推 + 云端。<br>要恢复设 1。<br><b>订阅面（按钥匙类型）</b>：<br>· 老钥匙：<b>0x23 + 0x28 + 0x32 + 0x36</b>（走 so 密封，与原厂链路同一条路）<br>· DK 新钥匙：<b>0x23 + 0x32 + 0x36</b>，另<b>补订 0x28</b>（只为车门开合位图）<br>⚠ 若车机不接受某一条订阅（回一次拒绝），只停那一条并把原因写进日志，其余不受影响。<br>⚠ 本项只影响「订不订阅」，不改变任何判定规则。", Kind.BOOL, "0"),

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

        // ── 日志（AppLog 内存环形数组）────────────────────────────────────
        // ★★★ 3.21.77：`log.keepDays` / `log.autoPeriodMs` / `log.autoFirstDelayMs`
        //   三个参数**已删除**。它们对应的能力（落盘保留 7 天 / 定时自动上传 / 首次延迟上传）
        //   在 3.21.76 就整条停掉了，留着只是让高级设置页多出三个点了没反应的项。
        //   ⚠ 旧配置里的这三个键仍在 SharedPreferences 里，但已经没有任何代码读它们，无害。
        // ★★★ 3.16.83（用户 2026-10-22「把日志的时长拉到 20 分钟，现在的日志可用的信息太少了」）：
        //   500 → 8000。原来 500 行被「靠近诊断」**每秒一条**在 8 分钟内吃光（500s ≈ 8 分钟），
        //   加上直连/云端/控车零散行，实际可用窗口只有 5~7 分钟 —— 用户点完锁车、
        //   过几分钟再导包就只剩"失败"看不到"为什么"（3.16.75 的码表就是这么被刷掉的）。
        //   ★ 3.21.76：不再落盘后改回 2000 行（约 5~15 分钟），内存占用从 8000×2000 字符
        //   降到 2000×1000 字符，上限 4MB。
        Param("log.maxLines", "log", "内存日志行数", "★ 3.21.76 起日志**只存在内存**（不落盘、不上传，只有「导出诊断包」能取走），本项 = 内存窗口大小。默认 2000 行（约 5~15 分钟）；「靠近诊断」每秒 1 条是主要消耗，调大能留更久但更吃内存。", Kind.INT, "2000", "行", "100", "20000", "100"),
        // ★★★ 2026-11-02：锁车「没锁好」报警自定义铃声。
        //   专用开关 #swLockAlarmSound + 选择音效按钮 #btnLockAlarmSoundPick（index.html/app.js），
        //   音效文件走既有的 pickSound("lock_alarm") 机制（WebBridge 拷到 filesDir/btn_custom_sound__lock_alarm）。
        //   挂 "notify" 组、不在 GROUPS ⇒ 高级设置页不重复出现，只在锁车/口袋卡里露一次。
        //   ★★★ 3.26.03（用户「后备箱没关有提醒，但是手机不报警铃声没有响」）：
        //   本开关**不再决定报警响不响**，只决定用哪段音：
        //     · 开 + 选过音效 ⇒ 播你选的那段；
        //     · 关 / 开了但没选 ⇒ 播系统默认铃声（AlarmCenter.playSystemRingtoneFallback）；
        //     · 顶栏音效总开关关 ⇒ 一律不响。
        Param("notify.lockAlarmSoundEnable", "notify", "锁车没锁好·自定义铃声", "只管<b>音源</b>，不管响不响 —— 报警一定会响。<br>· 开 + 已选音效 ＝ 播你选的那段；<br>· 关 / 开了但没选音效 ＝ 播<b>系统默认铃声</b>（不会再出现「有提醒但没声音」）。<br>单条报警最长播 10 秒；同类报警 60 秒内只响一次。想彻底静音请关顶栏音效总开关。", Kind.BOOL, "0"),
        Param("notify.lockAlarmSoundName", "notify", "锁车报警铃声文件名", "仅记录用：最近一次为锁车报警挑的自定义音效文件名（展示用，真实文件在私有目录）。", Kind.TEXT, ""),
        // ★ 3.20.86（用户「锁车警告加入震动选择按钮」）：锁车报警是否震动。
        //   与「自定义铃声」正交：铃声管响不响、本项管震不震。专用开关 #swLockAlarmVibrate（index.html/app.js）。
        Param("notify.lockAlarmVibrate", "notify", "锁车报警·震动", "锁车复核发现「车门没锁好 / 锁车没做完」报警时是否震动。开＝通知弹出时震两下（[0,300,160,300]，默认）；关＝只弹通知不震。与「自定义铃声」相互独立。默认开。", Kind.BOOL, "1"),

        // ★★★ 3.16.86（用户 2026-10-22）：「低频扫描 做成保活设置里可选项」。
        //   专用开关 #swLowScan（保活卡）全链路活：index.html / app.js / WebBridge.setLowScan。
        //   挂 "keepalive" 组且**不在 GROUPS 里** ⇒ 高级设置页不重复出现，只在保活卡露一次。
        // ★★★ 3.24.21（用户 2026-11-17）：语义从「稀疏采样加强档」换成「3.15 常驻扫描档」。
        Param("keepalive.lowScan", "keepalive", "常驻扫描（3.15 方式）", "开启后按 <b>3.15 的方式</b>跑：进程内广播扫描<b>一直挂着不停</b>（LOW_LATENCY 快档），车机广播一到立刻拿到信号，<b>扫到车即发起连接</b>；连上之后控车 / 车况仍走现在的直连模式（和平时完全一样）。<br>★ 正常用户<b>不需要开</b>：关着也会在该扫的时候自动扫（直连没连上、或连着但 45 秒没有信号/回帧，才挂一路 LOW_POWER 芯片级采样）。<br>★ 什么时候开：走到车边一直没反应、亮屏之后才恢复的机型。<br>★ BLE5 车机另有一套自动稀疏采样（代码强制，与本开关无关），所以本开关任何车都能点。<br>⚠ 代价：多一路满速常驻扫描，耗电明显。<b>默认关</b>。", Kind.BOOL, "0"),
        // ★★★ 3.23.98（用户 2026-11-16「红米 K50/K70、华为部分机型 息屏靠近不解锁」）：
        //   **已绑定 + 直连挂不上时，自动挂一路芯片级稀疏采样。**
        //   这是 3.16.70「已绑定就停扫」的唯一例外口子：直连 LIVE 时立刻停；
        //   只有「直连不 LIVE 且 15s 内没有本车帧」才开（见 BleScanService.SPARSE_TRIGGER_MS）。
        //   挂 "keepalive" 组且不在 GROUPS 里 ⇒ 界面不出现，只作为内部/诊断可关项（默认开）。
        Param("ble.offloadSample", "keepalive", "息屏稀疏采样", "开 = 已绑定车机、直连没连上、且 15 秒内没收到本车广播时，自动起一路 <b>LOW_POWER（芯片 offload）</b> 广播扫描。<br>目的：让「手机在兜里、屏幕黑着、人走到车边」这一刻仍能拿到 RSSI 样本 —— 否则只剩一条息屏下连不上的直连，靠近判定完全没有输入（现场 5 分钟以上息屏 connectGatt 成功率 0/67）。<br>直连连上后自动停，不影响亮屏路径。默认开。", Kind.BOOL, "1"),
        // ── ★★★ 3.23.8（用户 2026-11-13）：媒体卡片整条删除。
        //   `notify.mediaStyle` 与 `media.btn1..4` 五个参数一并移除（连同 MediaCardCfg 类、
        //   通知的 MediaStyle 形态、卡片的四钮自定义 UI）。旧值仍留在 SharedPreferences 里，
        //   但已无任何代码读取，无害。

        // ── ★★★ 3.20.85：蓝牙卡死自愈（blerecov 组）────────────────────────
        //   ② 退避爬升已在 3.20.84 落死（DISCO_FAIL_REBUILD_AFTER 阶梯，无开关）；
        //   本组是 ③ 看门狗 / ⑤ 云端兜底两个行为开关 + 一个日志开关 —— 先落开关、
        //   现场可独立回退任意一项，不一把梭。
        Param("ble.liveWatchdog", "blerecov", "连上未认证强制重建", "GATT 已连上车机后 5 秒仍未完成服务发现+认证（未进 LIVE）→ 判这条连接卡死，强制销毁重建干净客户端。治「连上了却永远发不出帧」的整夜锁死（11-01 夜：连上 14 次/发现零回调/退避卡 300ms）。只动已连上的废链路，「连不上不销毁」铁律不变。0=关（回旧行为：干等托管自愈）。默认开。", Kind.BOOL, "1"),
        Param("ble.unlockCloudFallback", "blerecov", "自动解锁云端兜底", "自动解锁时蓝牙帧**没写出去**（车机一个字节都没收到：长连接未就绪/写帧被拒/重连补发也没成）→ 立即走云端补发一次解锁（吃同一把云端冷却闸）。车机**明确拒绝**（SessionRevoked）不补发 —— 收到并拒绝 ≠ 没收到。0=关（回旧行为：只记失败日志）。默认开。", Kind.BOOL, "1"),
        Param("ble.fastConnect", "blerecov", "连接加速（老钥匙）",
            "<b>默认关</b>。开 = 把「走到车边」到「开始认证」这一段收紧，专治<b>老钥匙连接慢</b>：<br><br>" +
            "· <b>常驻快扫</b>：进程内 LOW_LATENCY 广播扫描一直挂着（等价于单开「常驻扫描（3.15 方式）」），" +
            "车机广播一到就催建连 —— 原来默认档要「直连没连上 + 15 秒无本车帧」才挂一路低功耗采样（约 4~5 秒才一帧），" +
            "第一帧就可能晚好几秒；<br>" +
            "· <b>重连更密</b>：断线后重试 1.2 秒 → <b>0.8 秒</b>，连续失败后 3 秒 → <b>2 秒</b>；" +
            "盲连阶梯前几档从 3/3/5/5 压到 <b>2/2/3/3</b>（息屏同理）。<br><br>" +
            "<b>代价</b>：满速扫描 + 更密的连接尝试，<b>耗电明显</b>（与「常驻扫描」同量级，或略高）。<br>" +
            "⚠ <b>认证时序不归这个开关管，也不开放给用户调</b>：每一步等多久由 App 按这台车的实际应答自动学习" +
            "（原厂 3 秒为下限、按 VIN 记住、连续成功后回落）。每台车回包速度不一样，写死或手调都会让慢车刚连上就判死。",
            Kind.BOOL, "0"),
        Param("ble.recoveryVerbose", "blerecov", "自愈路径详细日志", "本轮新增恢复路径的诊断日志开关：看门狗布防/触发（[直连] ⏱）、云端兜底动作、退避阶梯抬升都会各留一行。排查卡死问题期间开着；确认稳定后可关，不影响任何行为。0=关。默认开。", Kind.BOOL, "1"),
        // ── 上电与启动（startup 组）────────────────────────────────────────
        //   ★ 3.26.48（用户 2026-11-24「老钥匙车辆 在解锁这个标签里面加一个可选择按钮
        //     刹车自动上电。前提是车辆必须是熄火状态。踩刹车自动上电。」）
        //   ★ 3.26.49（用户「三个上电统一云端上电」）：发送通道从蓝牙直发改云端上电。
        //   ★ 3.26.99：微动整体删除后，本项独立保留（实现见 BrakeStart）。
        Param("brake.power", "startup", "刹车自动上电（老钥匙）",
            "<b>默认关</b>。只对<b>老钥匙车</b>生效。<br><br>" +
            "<b>开了之后发生了什么</b>：车辆<b>熄火</b>状态（0x23 电源挡位=OFF）下，" +
            "检测到你<b>踩了一脚刹车</b>（车机 0x23 状态帧的刹车位，一脚实踩才触发，" +
            "刚连上时的空帧不算）→ <b>走云端给车上电</b>（与拉门上电/解锁上电同一条云端通道）。<br><br>" +
            "<b>边界</b>：<br>" +
            "· 只发一次，<b>不重试</b>；没发成等下一脚刹车（20 秒冷却）。<br>" +
            "· 车已上电/已启动 ⇒ 这颗不动（前提就是熄火）。<br>" +
            "· 云端受理后车辆 2~4 秒内上电（取决于网络）。<br><br>" +
            "<b>代价</b>：踩刹车到车上电之间有 2~4 秒云端时延；熄火后上车多一脚刹车就多一次指令。",
            Kind.BOOL, "0"),

        // ── BLE5 扩展广播（多发射器融合 3.23.51 删除：现场 0 次识别到第二个发射器，纯空转）──
        Param("ble5.extScan", "ble5", "BLE5 扩展广播",
            "开 = 扫描时同时接收 <b>BLE5 扩展广播（extended advertising）</b>，不再只收传统广播。<br>" +
            "· 车机若用扩展广播，能拿到更完整的广播包与更快的上报；<br>" +
            "· 车机若用传统广播，行为完全不变（扩展模式是超集，传统广播照样上报）。<br>" +
            "⚠ Android 8.0 以下不支持，自动忽略。默认开。",
            Kind.BOOL, "1"),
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
        migrate32212()
        migrate32222()
        migrate32351(ctx)
        migrate32699()
        migrate326141()
    }

    /**
     * ★★★ 3.26.99（用户「删除微动所有相关代码」）：**微动整体删除，清掉 prefs 里的残留键。**
     *
     * ## 清什么
     *   `micro.mode` / `micro.sendChannel` / `micro.turnUnsupported` / `micro.unlockEnable` /
     *   `micro.winClose` / `micro.rssiMin` / `micro.rssi` / `micro.pairMs` / `micro.skipTurn` /
     *   `micro.noLight` / `micro.lightCode` —— 代码里已无人读取，留着只会在排查时误导。
     * ## 搬什么
     *   `micro.brakePower` → `brake.power`（刹车自动上电是独立功能，继续保留用户选择）。
     * ## 一次性
     *   迁移过就打标记，之后不再覆盖任何值。
     */
    private fun migrate32699() {
        try {
            val p = prefs ?: return
            if (p.getBoolean(KEY_MIG_32699, false)) return
            val e = p.edit()
            val brake = p.getString("micro.brakePower", null)
            if (brake != null) {
                e.remove("micro.brakePower")
                if (p.getString("brake.power", null) == null) e.putString("brake.power", brake)
            }
            for (k in arrayOf(
                "micro.mode", "micro.sendChannel", "micro.turnUnsupported", "micro.unlockEnable",
                "micro.responseEnable",
                "micro.winClose", "micro.rssiMin", "micro.rssi", "micro.pairMs",
                "micro.skipTurn", "micro.noLight", "micro.lightCode"
            )) e.remove(k)
            e.putBoolean(KEY_MIG_32699, true).apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * ★★★ 3.26.141：状态订阅默认从「开」改成「关」（回到 06 不订阅、纯被动 0x3d 模式）。
     *
     * 为什么必须迁移：getter 优先级是「prefs 有值就用 prefs，否则用新默认」。老用户里
     * 凡是进过设置页保存过、或旧版 UI 写过全量的，prefs 里都存着 `ble.stateSubEnable=1`
     * ⇒ 只改表里的 def 对他们**不生效**，订阅照发、罚站照旧。这里一次性清键，
     * 让它回落到新默认 0。
     *
     * 注意：只清 `ble.stateSubEnable`（订阅开关），不动任何判定参数；用户若想恢复订阅，
     * 到高级设置把「状态帧订阅」重新打开即可（写回 1，与本迁移标记无关）。
     */
    private fun migrate326141() {
        try {
            val p = prefs ?: return
            if (p.getBoolean(KEY_MIG_326141, false)) return
            p.edit()
                .remove("ble.stateSubEnable")
                .putBoolean(KEY_MIG_326141, true)
                .apply()
        } catch (_: Throwable) {
        }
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

    /**
     * ★★★ 3.22.12 迁移：`scan.rssiPollMs` 默认 **500 → 1200**（用户 2026-11-11
     * 「把采样时间默认强制改到 1200ms，开放 500~3000。采样不是越低越好」）。
     *
     * 为什么需要迁移：同 [migrate31682]，getter 是「prefs 有值就用 prefs」，
     * 老用户只要在设置页保存过一次全量，prefs 里就钉着 `500` ⇒ 光改默认值对他们无效，
     * 仍然是 500ms 一读（重复采样 + 挤占 ATT 时隙）。
     *
     * 只搬「正好等于旧默认 500」的值，用户自己调过的一律不动（比如有人特意设了 700）。
     * 一次性：迁过打标记，之后用户再手动调 500 不会被反复覆盖。
     */
    private fun migrate32212() {
        // ★★★ 3.22.22（用户 2026-11-12「采样时间 取消自定义 默认500ms」）：
        //   这一版又把采样间隔固定回 500 并**从界面撤掉**（不再给自定义入口），
        //   所以 3.22.12 那次「500 → 1200」的迁移整体作废 —— 由 [migrate32222] 兜底清键。
        //   这里只保留标记写入，避免老装机上这两个迁移互相打架。
        try {
            val p = prefs ?: return
            if (p.getBoolean(KEY_MIG_32212, false)) return
            p.edit().putBoolean(KEY_MIG_32212, true).apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * ★★★ 3.22.22 迁移：`scan.rssiPollMs` **一律清键，回到固定 500**。
     *
     * 用户 2026-11-12：「把采样时间 取消自定义 默认500ms 多发射信号，这个取消显示」。
     * 界面已撤销入口 ⇒ 用户再也改不了它，那么 prefs 里任何残留值都必须抹掉，
     * 否则一部分人永久停在 1200（旧默认）、一部分停在 3000（自己调的），
     * 而我们以为「所有人都是 500」，判定节拍对不上。
     */
    private fun migrate32222() {
        try {
            val p = prefs ?: return
            if (p.getBoolean(KEY_MIG_32222, false)) return
            p.edit()
                .remove("scan.rssiPollMs")
                .remove("scan.lockCooldownMs")   // 本版整项删除（连判定代码一起）
                .putBoolean(KEY_MIG_32222, true)
                .apply()
        } catch (_: Throwable) {
        }
    }


    /**
     * ★★★ 3.23.51 迁移：把**已删除功能**残留在 prefs 里的参数键一律清掉。
     *
     * 为什么清：参数表（[PARAMS]）里已经没有它们 ⇒ 读写层再也不会碰，
     * 但 SharedPreferences 里仍躺着用户当年点下来的值。留着有两个坏处：
     *   ① 排查时 grep prefs 会看到一堆「代码里根本不存在」的键，白费工夫；
     *   ② 将来同名参数被重新加回表里时，会**直接继承**旧值（= 幽灵配置复活）。
     *
     * 清的是这两版删掉的功能：门把手手势（3.23.50）、多发射器融合 / 遥控通道监听 /
     * 车自己回锁补解锁（3.23.51）。另外把标定模块 `RssiCalib` 的**整个私有 prefs 文件**
     * （`qinl_rssi_calib`）一起抹掉 —— 它随 3.23.50 删除，文件里只剩没人读的旧采样点。
     */
    private fun migrate32351(ctx: Context) {
        try {
            val p = prefs ?: return
            if (!p.getBoolean(KEY_MIG_32351, false)) {
                p.edit()
                    // 门把手手势（3.23.50 整条链删除）
                    .remove("dhMag.enable").remove("dhMag.hitUt")
                    .remove("dhMag.doorPeak").remove("dhMag.trunkPeak")
                    .remove("dhMag.unlock").remove("dhMag.lock").remove("dhMag.trunk")
                    .remove("dhMag.rssiMin").remove("dhMag.rssiMax")
                    // 多发射器融合（3.23.51）
                    .remove("ble5.multiSrc").remove("ble5.corrMin")
                    .remove("ble5.maxGapDb").remove("ble5.envTtlMs")
                    // 遥控通道监听 / 车自己回锁补解锁（3.23.51）
                    .remove("ble.remoteChannelWatch").remove("ble.reUnlockSelfRelock")
                    .putBoolean(KEY_MIG_32351, true)
                    .apply()
                // 独立 prefs 文件：RssiCalib 已删，里面只剩无人读的采样点，整份清空。
                ctx.applicationContext
                    .getSharedPreferences("qinl_rssi_calib", Context.MODE_PRIVATE)
                    .edit().clear().apply()
            }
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

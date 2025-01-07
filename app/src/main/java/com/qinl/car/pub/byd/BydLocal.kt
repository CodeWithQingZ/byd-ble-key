package com.qinl.car.pub.byd

import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CredentialManager
import com.qinl.car.pub.DeviceFingerprint
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * ★★★ 2026-09-29「全部本地化、砍掉服务器」的**唯一入口**。
 *
 * 之前 App 的车况 / 控车 / 门禁全都发给自己服务器（8788 云桥 → 8787 比亚迪云），
 * 这台机器一挂、一改、一风控，App 就全瞎。现在这一层把链路压成一条：
 *
 *      App（本机） ──直连──> 比亚迪云 dilinksuperappserver-cn.byd.auto
 *
 * 底下已经对拍通过的几块（合计 51/51）在这里被组装成"能直接用"的两个动作：
 *   · [BydCloud]  登录 / 信封 / postTokenJson（传输层）
 *   · [BydCar]    车况 / 空调 / 控车（业务层）
 *   · [BydSessionStore]  会话的本机加密持久化
 *
 * ## ⚠ 三条硬规矩
 * 1. **密码不落这一层**：只在 [config] 里从 [CredentialManager] 现读现用，
 *    会话只存令牌（signToken / encryToken），磁盘上永远是密文（死命令三）。
 * 2. **VIN 免手填**：云端每个请求都要 vin，但用户不用填 —— 登录成功后由 [ensureVin]
 *    从「车辆列表」自动取回并加密落盘。真取不到就如实报"账号名下没找到车辆"，
 *    绝不拿假 VIN 去撞接口（撞多了就是风控）。
 * 3. **会话过期自动重登一次**：收到 1002/1005/1010 就清掉旧会话重登再试一遍；
 *    再失败才把真实原因抛上去 —— 不吞错、也不无限重试。
 */
object BydLocal {

    /** 还没配齐（账号 / 密码缺一样都算没配；VIN 由云端自动下发，不计入） */
    class NotConfigured(msg: String) : Exception(msg)

    private val http: BydHttp = BydHttpUrlConnection()
    private val loginGate = Mutex()

    /**
     * 车况「触发 + 轮询」串行锁。
     *
     * ★★ 2026-09-30 实测：诊断流水里 1 秒内冒出好几个新的 requestSerial ——
     *   后台定时刷新和诊断在**并发触发**同一辆车。云端对一辆车只维护"当前那次触发"，
     *   后一次触发会把前一次的 serial 顶掉 ⇒ 前一次流程去取结果时，
     *   拿着的是已被作废的号（甚至拿到的是别人那次还没上报的），恒回 code=29。
     *   这里强制串行：同一时刻只允许一个车况流程在跑。
     */
    private val realtimeGate = Mutex()

    // ── 配置 ───────────────────────────────────────────────────────────

    /**
     * 车辆 VIN。
     * ★ 3.14.72：不再要求用户手填 —— 登录成功后由云端「车辆列表」自动下发并加密落盘
     *   （见 [ensureVin]）。这里只负责"读"，读到空说明还没登录过一次或账号名下没车。
     *   读取顺序：本机自动落盘值 → 扫码授权带回的值。
     */
    fun vin(): String = CredentialManager.get(CredentialManager.BYD_VIN).trim()
        .ifEmpty { CredentialManager.get(CredentialManager.BLE_WATCH_VIN).trim() }

    /**
     * ★ 3.15.45：确保本机有 VIN —— 没有就**当场**登录并从云端车辆列表拉一次并落盘。
     *
     *   复用 [withSession] 内已有的「VIN 空 → resolveVinFromCloud 落盘」逻辑，不新写取 VIN 代码。
     *   取钥匙（BydLoginKeyFetch.prepareLegacyLogin）此前只读 [vin]，而落盘时机被**并发**的车况刷新
     *   抢先 ⇒ 保存账号后常读到空 VIN 而静默失败。现在由它自己兜底拉取，不再依赖别人先跑。
     *
     *   ⚠ 必须在 IO 线程调用（内部走网络，且 [withSession] 有主线程断言）。
     *   @return 拉取后的 VIN；仍取不到返回 ""（不抛）。
     */
    suspend fun ensureVin(): String {
        val cur = vin()
        if (cur.isNotEmpty()) return cur
        return try {
            withSession { _, _ -> }
            vin()
        } catch (_: Throwable) {
            vin()
        }
    }

    /**
     * 凭据是否够用。
     * ★ 3.14.72：**不再要求 VIN** —— VIN 是登录后云端自动下发的，用户无从填写。
     *   有账号 + 密码即可登录；VIN 在首次云会话里由 [ensureVin] 取回。
     */
    fun isConfigured(): Boolean =
        CredentialManager.get(CredentialManager.BYD_USERNAME).isNotBlank() &&
            CredentialManager.get(CredentialManager.BYD_PASSWORD).isNotBlank()

    /** 从本机凭据组装 [BydConfig]。没配齐返回 null。 */
    fun config(): BydConfig? {
        val user = CredentialManager.get(CredentialManager.BYD_USERNAME).trim()
        val pass = CredentialManager.get(CredentialManager.BYD_PASSWORD).trim()
        val pin = CredentialManager.get(CredentialManager.BYD_PIN).trim()
        if (user.isEmpty() || pass.isEmpty()) return null
        // ★★★ 3.14.74 根因修复（用户：「登录失败了」）：
        //   这里是**唯一**读取设备指纹的地方，而它以前直接读
        //   `CredentialManager.DEVICE_FP`、**读到空就回落到 `DeviceProfile()` 默认值**
        //   —— 那套默认值的 `imeiMd5` 是 32 个 0。
        //
        //   问题在于：全库**没有任何地方调用过 `DeviceFingerprint.get()`** 去首建这份指纹
        //   （只有 QinlApp 调了 `attach()` 注入 Context）。所以：
        //     · 09-29 本地化之前，指纹是**服务器时代写进加密存储的存量值** → 一直能用；
        //     · 3.14.73 轮换签名 → 安卓强制**卸载重装** → 加密存储清空、存量指纹丢失
        //       → 再没有任何代码会重建它 → 每条请求都带 `imeiMD5=000…0`
        //       → 云端判「异常设备」→ 登录直接回 `code=2 网络繁忙`。
        //   这与 [com.qinl.car.pub.DeviceFingerprint] 类头注释里 2026-09-26 已实锤的现象**一字不差**：
        //   「全 0 imeiMd5 ⇒ 怎么填都登不上、换账号也没用」。
        //
        //   修复：**现取现建**。`DeviceFingerprint.get()` 自带「读缓存 → 没有就按稳定种子派生
        //   一份合法指纹并加密落盘」，返回值保证非空、格式合法（Luhn 合法 IMEI + 自洽 TAC）。
        val fp = runCatching { DeviceFingerprint.get() }.getOrDefault("")
        val profile = if (fp.isBlank()) DeviceProfile() else BydDevice.fromFingerprintJson(fp)
        // ★★★ 3.14.85：**对齐官方设备身份**（用户："我肯定是要跟官方的这个对齐的"）。
        //
        //   官方 `BydConfig`：`imeiMd5 = md5Hex(username)`，username = 账号手机号
        //   （`x0/a`：`this.f2812n0 = cloudPhone`），`md5Hex` 是**大写** hex。
        //   而我们过去一直上报「派生假 IMEI 的 md5」——同一个账号、云端看到的是**另一个设备**。
        //
        //   官方还有个旁证：`imei`/`mac` 两个字段官方自己就写死假值
        //   （`BANGCLE01234` / `00:00:00:00:00:00`），说明这俩不参与身份判定，
        //   **真正参与的就是 `imeiMd5`**。所以只对齐它。
        //
        //   ⚠ 这会改变所有请求里带的设备身份 → 若云端把它当"陌生设备"回拒，
        //     表现为登录 `code=2`。实机一测即知（日志会打印新旧两值）。
        val aligned = profile.copy(imeiMd5 = BydCrypto.md5Hex(user))
        com.qinl.car.pub.AppLog.add(
            "[身份] imeiMd5 对齐官方 = md5Hex(账号)（旧前6=${profile.imeiMd5.take(6)} 新前6=${aligned.imeiMd5.take(6)}）"
        )
        return BydConfig(
            username = user,
            password = pass,
            controlPin = pin.ifEmpty { null },
            device = aligned,
        )
    }

    // ── 会话 ───────────────────────────────────────────────────────────

    fun clearSession() {
        BydSessionStore.clear()
        cloudVerified = null
        // ★★★ 3.14.69：这里**不再**清「本账号走 identifierType=2」的记忆。
        //   理由：**作废会话 ≠ 换账号**。原来在 clearSession() 里一并清掉，
        //   导致用户每次点「保存并测试连接」（哪怕只改了日志地址）都会把身份档记忆抹掉，
        //   下一次刷新又要多撞一次 224 才能重新探明 —— 纯属自己给自己添堵。
        //   真正的「换账号」判定收窄到 WebBridge.saveConfig（用户名确实变了才清）。
        // ★ 2026-09-30：换账号/换车 → 车牌/车型缓存必须作废，否则会显示上一个账号的车牌。
        vehPlate = ""; vehModel = ""; vehAt = 0L; vehOk = false
    }

    /**
     * 有可用的（未过期）会话吗 —— 界面拿它显示"云直连：已登录 / 未登录"。
     *
     * ★ 3.14.81：不再只看"本地落盘会话没超时"。云端可能早就把会话踢了
     *   （code=22 无载荷），此时本地 TTL 还剩一小时 ⇒ 界面会谎报"已登录"、
     *   而所有下发都石沉大海。现在叠加 [cloudVerified]：
     *   只有云端**明确说过"要重登"**（=false）才显示未登录，其余（含"尚未验证"=null）照旧。
     */
    fun hasSession(): Boolean = BydSessionStore.hasValid() && cloudVerified != false

    private fun loginNow(cfg: BydConfig): BydSession {
        val s = BydCloud.login(http, cfg)
        BydSessionStore.save(s)
        return s
    }

    /**
     * 取一个可用会话：缓存有效就直接用，否则登录。
     * ⚠ 多个协程（车况轮询 + 控车）可能同时进来 → 用 [loginGate] 串行，
     *   否则会并发打出好几次登录请求，比亚迪云直接回风控。
     */
    suspend fun session(forceRelogin: Boolean = false): BydSession {
        val cfg = config() ?: throw NotConfigured("还没填比亚迪账号 / 密码")
        if (!forceRelogin) {
            BydSessionStore.load()?.takeIf { !it.isExpired }?.let { return it }
        }
        return loginGate.withLock {
            // 双重检查：排队期间可能已经有别人登录好了
            if (!forceRelogin) {
                BydSessionStore.load()?.takeIf { !it.isExpired }?.let { return@withLock it }
            }
            loginNow(cfg)
        }
    }

    /**
     * 带「会话过期自动重登一次」的执行包装。
     * 非会话类错误（风控 code=2、参数不支持 224、PIN 错 3008 …）原样抛出，绝不吞。
     */
    /**
     * ★★★ 2026-09-30 防呆（补上一个真实事故）：
     * `BydHttpUrlConnection` 走 `java.net.URL(url).openConnection()`，**同步阻塞、内部不切线程**，
     * 而 [WebBridge] 的 scope 是 `Dispatchers.Main`。车况刷新那条路当初漏了
     * `withContext(Dispatchers.IO)` ⇒ 抛 `NetworkOnMainThreadException`，
     * 它的 message 不含中文 ⇒ 界面只剩「操作没成功，原因不明」，日志也是空的，查了很久。
     *
     * 现在在这里**主动拦住**：谁在主线程调比亚迪云，直接给出可执行的报错，
     * 而不是甩一个"原因不明"。
     */
    private fun assertNotMainThread() {
        try {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                throw IllegalStateException(
                    "比亚迪云请求必须在 IO 线程：调用方要把 BydLocal.* 包进 withContext(Dispatchers.IO)"
                )
            }
        } catch (e: IllegalStateException) {
            throw e
        } catch (_: Throwable) {
            // 单元测试环境（android.jar stub）拿不到 Looper，忽略
        }
    }

    private suspend fun <T> withSession(
        block: suspend (BydConfig, BydSession) -> T
    ): T {
        assertNotMainThread()
        val cfg = config() ?: throw NotConfigured("还没填比亚迪账号 / 密码")
        // ★★★ 3.14.72：VIN 不再手填 —— 登录后从云端「车辆列表」自动取回并落盘。
        //   顺序：① 本机已有（自动落盘 / 扫码授权）直接用；② 没有 → 登录一次把 VIN 取回来。
        //   ⚠ 取 VIN 的车辆列表接口不依赖 VIN 本身，所以这里"先登录、再取 VIN"不会死循环。
        var s = session()
        if (vin().isBlank()) {
            val auto = resolveVinFromCloud(cfg, s)
            if (auto.isNullOrBlank()) {
                throw NotConfigured("账号名下没找到车辆 —— 请确认已在该比亚迪账号里绑定车辆并激活车联网")
            }
            CredentialManager.put(CredentialManager.BYD_VIN, auto.trim().uppercase())
            // ★ 3.14.73（安全审计）：日志脱敏 —— 这行会被明文上传，VIN 不能进日志。
            AppLog.add("车况：车辆 VIN 已由云端自动下发（${AppLog.maskId(auto.trim().uppercase())}）")
        }
        return try {
            block(cfg, s).also { cloudVerified = true }
        } catch (e: BydException) {
            // ★★★ 3.14.69 定案（两轮排查后的最终结论，日志铁证）：
            //   用户现象「划掉后台重开必须重新登录一次」的**真根因不是会话过期**，
            //   而是 `identifierType` 档位记忆只存在内存里（见 BydCloud.preferIdentifierType2）：
            //     · 20:21:06 手动登录后 `idt=2` → `code=0`（一切正常）；
            //     · 21:04:46 / 21:11:21 重启后 `idt=-` → `code=224`（死）。
            //   修复落在 BydCloud 两处：① 档位记忆**永久落盘**（重启第一轮就用对）；
            //                          ② 降级触发条件从「只认 240」扩到「240 或 224」。
            //   ⇒ 本函数只需处理**真正的会话过期**（1002/1005/1010）。
            //
            //   ⚠ 上一版曾在这里加过「224 + 会话够老 → 也重登一次」的补丁，**已删除**。
            //     理由：实测 224 有两种互不相干的成因 ——
            //       (a) 身份档不对（重启后）→ 已被 BydCloud 修复点②兜住；
            //       (b) **真·请求太频繁**（日志 20:22 那批：25 秒一轮 ×6 请求把云端打毛了）。
            //     (b) 场景下重登 = 白白多打一个 login 请求 = 火上浇油，
            //     更糟的是它会把「真限流」写成「会话失效」，让日志再也看不出真相。
            if (!e.isSessionExpired) throw e
            // ★★★ 3.14.81：走到这里说明**云端已经把我们这个会话踢了**（1002/1005/1010，
            //   或 22 无载荷 —— 见 BydCloud.postTokenJson 里那段注释）。
            //   本地那份落盘会话的 TTL 还有一个小时，所以界面此前一直显示"已登录"，
            //   但每条请求都被云端当空气 —— 这就是用户说的
            //   「后台强行结束一次之后它显示的是已登录，但是他们没有下发成功」。
            //   现在：先把这个"看起来已登录"的假象摘掉，再重登拿新会话重试一次。
            cloudVerified = false
            AppLog.add("会话已被云端顶掉（code=${e.code}）→ 自动重登一次再试")
            s = session(forceRelogin = true)
            block(cfg, s).also { cloudVerified = true }
        }
    }

    /**
     * ★★★ 3.14.81：「云直连：已登录」到底可不可信。
     *
     *   `null` = 还没验证过（刚装/刚重启，本地有未过期的落盘会话）；
     *   `true` = 最近一次云请求真的成功了；
     *   `false` = 最近一次云请求被判定为"会话已被顶掉"（code=22 无载荷 / 1002/1005/1010）。
     *
     *   ⚠ 刻意做成三态而不是布尔：刚启动时**不能**因为"还没打过请求"就显示未登录
     *     （网络暂时不通 ≠ 未登录），但一旦云端明说要重登，就必须如实显示。
     */
    @Volatile
    private var cloudVerified: Boolean? = null

    /**
     * ★ 3.14.72：登录后从云端「车辆列表」自动取回车辆 VIN（免手填）。
     *
     *   数据源与 [refreshVehicleInfo] 同一端点 `getAllListByUserId`：响应是个包装对象，
     *   车列表藏在 `diLinkAutoInfoList` 里。整份响应摊平后取第一个长度 ≥ 17 且键名含 "vin" 的字符串。
     *   取不到返回 null（→ 上层如实报"账号名下没找到车辆"，不伪造）。
     */
    private suspend fun resolveVinFromCloud(cfg: BydConfig, s: BydSession): String? {
        val res = runCatching {
            BydCloud.postTokenJson(
                http, cfg, s, BydCloud.EP_VEHICLE_LIST,
                BydCloud.buildCnInnerBase(cfg, System.currentTimeMillis())
            )
        }.getOrNull() ?: return null
        val maps = ArrayList<Map<*, *>>()
        fun collect(any: Any?, depth: Int = 0) {
            if (depth > 5 || any == null) return
            when (any) {
                is Map<*, *> -> { maps.add(any); any.values.forEach { collect(it, depth + 1) } }
                is Iterable<*> -> any.forEach { collect(it, depth + 1) }
                is Array<*> -> any.forEach { collect(it, depth + 1) }
            }
        }
        collect(res)
        for (m in maps) {
            for ((k, any) in m) {
                val key = k?.toString() ?: continue
                val str = any?.toString()?.trim() ?: continue
                if (key.contains("vin", true) && str.length >= 17) return str
            }
        }
        return null
    }

    // ── 车况 ───────────────────────────────────────────────────────────

    /**
     * 拉一份完整车况（含空调/座舱）。
     *
     * ⚠ 车把数据推上云要 3~6 秒，所以里面是「触发 + 最多 10 次 × 2 秒轮询」，
     *   最坏 20 秒才返回 —— 调用方必须在 IO 线程、且别放在 UI 刷新关键路径上死等。
     *   20 秒仍无数据 → 如实返回最后一帧（哪怕是全 0 空壳），**不伪造**。
     */
    suspend fun brief(force: Boolean = false): Map<String, Any?> = withSession { cfg, s ->
        // ⚠ 整段串行（见 [realtimeGate]）：并发触发会互相顶掉云端的 requestSerial。
        realtimeGate.withLock {
            val v = vin()
            // ★★★ 3.14.62 请求放大治理（用户「界面从一开始就没成功取到过车况」的真因）：
            //
            //   原实现：pollTimes=5；没数据 → **唤醒 + 再打一轮 pollTimes=8**。
            //   单次刷新的逻辑请求 = 1触发 + 5轮询 + 1唤醒 + 1触发 + 8轮询 + 1空调 = 17 个，
            //   再乘上 identifierType 降级重发（每个 ×2）⇒ **峰值 34 个 HTTP**。
            //   而同一个触发接口，诊断（diag）只打 10 个 —— 界面比诊断重 3.4 倍，
            //   必然更容易撞上 code=224（**笼统业务码**：可能是请求太频繁，也可能是参数/状态
            //   不被接受 —— 云端不细分，别断言成"限流"），而且失败后 3 秒又打一轮，
            //   形成「永远在被限流」的死循环 ⇒ 界面从来没成功过。
            //
            //   现在：
            //     · 首轮轮询 **3 次**（与诊断默认值对齐，车把数推上云要 3~6 秒，3 次×2 秒够看第一波）；
            //     · **唤醒加 5 分钟节流** —— 车真在休眠时才唤醒，不是每次刷新都唤醒；
            //     · 唤醒后只再取 4 次，不再 8 次。
            //   常规一轮 = 1触发 + 3轮询 + 1空调 = 5 个逻辑请求，与诊断持平。
            var raw = BydCar.fetchRealtime(http, cfg, s, v, pollTimes = 3)
            if (!readyOf(raw)) {
                val now = System.currentTimeMillis()
                // ★★★ 3.14.78（用户：「登录只能获取一次信息，后面获取到的都是假数据」）：
                //   原来**不论谁在要数据**都套同一个 5 分钟闸 —— 于是用户手动下拉、
                //   点右上角刷新、从后台切回来，全都一样被拦，界面就永远停在登录那一次的结果上。
                //
                //   事实（phone-logs/phone-20261001.log，一天 27 条）：
                //     `车况：本次没取到数据（唤醒节流中，2xx 秒内不重复唤醒）`
                //   而**车真在休眠时**，只有"唤醒 + 再取"这一条路能拿到新数据；
                //   第一轮 3 次轮询（6 秒）对休眠车是不够的 —— 必然进到这里。
                //
                //   现在分两档：
                //     · 主动刷新（force，= 手动下拉/刷新按钮/回前台/控车后）→ 30 秒短地板；
                //     · 静默轮询（自动、每 1~20 秒一次）→ 仍守 5 分钟，防止请求放大被云端限流。
                //   30 秒地板已经远高于 MIN_REFRESH_MS(8s)，连点/反复切前后台都不会打爆云端。
                val gap = if (force) AWAKE_FORCE_GAP_MS else AWAKE_MIN_GAP_MS
                if (now - lastAwakeAt >= gap) {
                    lastAwakeAt = now
                    val woke = runCatching { BydCar.awake(http, cfg, s, v) }.getOrNull()
                    AppLog.add("车况：首轮无数据 → 唤醒车机（${if (woke?.get("sent") == true) "已发" else "失败"}）后再取一次")
                    raw = BydCar.fetchRealtime(http, cfg, s, v, pollTimes = 4)
                } else {
                    val wait = (gap - (now - lastAwakeAt)) / 1000
                    AppLog.add(
                        "车况：本次没取到数据（唤醒节流中，${wait} 秒内不重复唤醒；" +
                            (if (force) "手动刷新" else "自动轮询") + "；避免请求放大被云端限流）"
                    )
                }
            }
            // 空调字段 realtime 不推，必须单独查一次；失败不影响主体车况（hvac=null）
            val hvac = runCatching { BydCar.fetchHvac(http, cfg, s, v) }.getOrNull()
            // ★ 车牌/车型不在车况里，顺手取一次（带 1 小时缓存，失败静默、绝不拖慢车况）
            runCatching { refreshVehicleInfo(cfg, s, v) }
            // ★★★ 3.15.62：顺带拉一次「车辆能力表」（每 VIN 一次、落盘），供主页后备箱按钮判两态。
            runCatching { ensureCapabilities(cfg, s, v) }
            val briefOut = toAppBrief(raw, hvac).toMutableMap()
            briefOut["power_trunk"] = powerTrunkSupported()
            briefOut
        }
    }

    // ── 云端锁车「每步前拉状态」探测（★ 3.15.83+）────────────────────────

    /**
     * ★★★ 3.15.83+（用户 2026-10-12）：「云端上锁必须检测状态。先拉一下车辆数据，
     *   看车辆是否处于 熄火 / 关窗 / 上锁 —— 因为有可能上锁时车已经熄火、已经关窗、
     *   或者用户手动锁了。这三步每一步都要等前一步做完再做，必须等到回执再进行下一步。」
     *
     * 语义：**触发一次**车况，然后**每秒轮询一次结果**，最多 [timeoutMs]（默认 10 秒）；
     *   期间一旦 [what] 对应的目标状态达成 → 立即返回 true（上层据此跳过该步）；
     *   超时 / 拉不到 → 返回 false（上层照常下发，绝不因"查不到状态"漏锁）。
     *
     * 为什么不用 [brief(force=true)]：
     *   · brief 每次都「触发 + 3 次轮询 + 拉空调 + 车辆能力表 + 唤醒地板」，一次 4.5~6 秒，
     *     且带 [realtimeGate] 串行锁 + 30 秒唤醒地板 —— 每秒调一次既做不到、又会撞唤醒节流。
     *   · 这里只关心熄火/关窗/锁车三个字段，触发一次 + 同 serial 每秒轮询结果即可，
     *     轻量、不请求放大、不受唤醒地板影响。
     *
     * @param what      "off"(熄火) / "ac_off"(熄火候选=关空调) / "windows"(关车窗) / "lock"(锁车)
     */
    suspend fun awaitState(
        what: String,
        timeoutMs: Long = 10_000L,
        intervalMs: Long = 1_000L
    ): Boolean = withSession { cfg, s ->
        realtimeGate.withLock {
            val v = vin()
            if (v.isEmpty()) return@withLock false

            fun asMap(x: Any?): Map<String, Any?> =
                if (x is Map<*, *>) x as Map<String, Any?> else emptyMap()

            // 空调字段来自 hvac（不是 realtime），拉一次备用（「熄火候选」ac_off 的判定要用 air_on）。
            val hvac = runCatching { BydCar.fetchHvac(http, cfg, s, v) }.getOrNull()

            val now0 = System.currentTimeMillis()
            val rand0 = BydCloud.randomHex()
            var serial = BydCar.newSerial()

            // 触发（一次）
            val first = try {
                asMap(BydCloud.postTokenJson(
                    http, cfg, s, BydCloud.EP_REALTIME_REQUEST,
                    BydCar.buildRealtimeInner(cfg, v, serial, now0, rand0), now0, now0
                ))
            } catch (e: Throwable) {
                BydCloud.tr("锁车状态检测·触发失败：${e.message?.take(70) ?: ""}")
                emptyMap<String, Any?>()
            }
            val backSerial = first["requestSerial"]?.toString()
            if (!backSerial.isNullOrEmpty() && backSerial != serial) serial = backSerial

            // 首帧就达标 → 立即返回
            if (first.isNotEmpty() && stateReached(what, toAppBrief(first, hvac))) {
                BydCloud.tr("锁车状态检测：$what 首帧已达标，跳过")
                return@withLock true
            }

            // 每秒轮询结果（最多 timeoutMs）
            val deadline = System.currentTimeMillis() + timeoutMs
            var poll = 0
            while (System.currentTimeMillis() < deadline) {
                delay(intervalMs)
                poll++
                val t2 = System.currentTimeMillis()
                val r2 = BydCloud.randomHex()
                val d2 = try {
                    asMap(BydCloud.postTokenJson(
                        http, cfg, s, BydCloud.EP_REALTIME_RESULT,
                        BydCar.buildRealtimeInner(cfg, v, serial, t2, r2), t2, t2
                    ))
                } catch (e: Throwable) {
                    BydCloud.tr("锁车状态检测·轮询第 $poll 次失败：${e.message?.take(70) ?: ""}")
                    emptyMap<String, Any?>()
                }
                if (d2.isNotEmpty() && stateReached(what, toAppBrief(d2, hvac))) {
                    BydCloud.tr("锁车状态检测：$what 第 $poll 次轮询已达标，跳过")
                    return@withLock true
                }
            }
            BydCloud.tr("锁车状态检测：$what ${timeoutMs / 1000}s 内未达标，照常下发")
            false
        }
    }

    /** 目标状态是否已达成（字段 null = 未上报，不算达成）。 */
    private fun stateReached(what: String, b: Map<String, Any?>): Boolean = when (what) {
        "off" -> b["engine_on"] == false
        "ac_off" -> b["air_on"] == false
        "windows" -> (b["windows_open_n"] as? Number)?.toInt() == 0
        "lock" -> b["locked"] == true
        else -> false
    }

    /**
     * ★ 3.14.62：唤醒车机的节流间隔。
     * 唤醒是「让车机现在就开始上报」的重动作，每次刷新都唤醒 = 请求量爆炸。
     * 5 分钟内最多唤醒一次：真休眠的车在这段时间内也足够醒过来并上报。
     */
    @Volatile
    private var lastAwakeAt = 0L
    private const val AWAKE_MIN_GAP_MS = 5 * 60_000L

    /**
     * ★★★ 3.14.78：**主动刷新**（[brief] 的 force=true）用的短地板。
     *
     * 为什么要有它：5 分钟闸是为"自动轮询"设计的，但用户手动要数据时它把人也拦了 ——
     * 表现就是"登录后只能取到一次、之后全是旧数据"。这里给主动刷新开一条 30 秒的路：
     * 足够让用户"点一下就能看到新数"，又远高于 MIN_REFRESH_MS(8s)，连点也不会打爆云端。
     */
    private const val AWAKE_FORCE_GAP_MS = 30_000L

    /**
     * ★★★ 3.14.78：把唤醒节流计时归零。
     *
     * 只给**用户明确的动作**用 —— 目前是「保存并测试连接」（登录）。理由：
     * 刚刚登录 = 用户此刻就想看到车况，之前那次唤醒的配额不该继续压着这次。
     * 自动轮询路径**绝不调用它**，否则 5 分钟闸就形同虚设。
     */
    fun resetAwakeThrottle() {
        lastAwakeAt = 0L
    }

    // ── 车辆能力（★ 3.15.62：电动尾门）────────────────────────────────────
    //
    //   用户 2026-10-11：「拉车况的时候应该能识别这个车辆支不支持电动尾门；支持电动后备箱的，
    //   一个后备箱按钮控制两种动作」。（⚠ 不是"把熄火按钮换成关后备箱" —— 熄火按钮一字不动。）
    //
    //   数据源：`/vehicle/vehicleswitch/getLatestConfig`（与 pybyd 同端点）—— 返回本车
    //   「最新功能配置表」（cfFixedList，每个节点带 functionNo）。判据：**functionNo 10020003 = trunk**。
    //   ⇒ 配置表里有它 = 该车后备箱支持电控（可遥控开 / 关）。**每 VIN 只拉一次**（结果落盘），
    //     不放在车况热路径上反复打云。
    //
    //   ⚠ 判据存疑（如实留档，勿删）：pybyd 把 10020003 只标注为「trunk（后备箱）」，未必等价于
    //     「电动尾门」—— 若实机日志里**所有车都带 10020003**，则此判据不成立，需按
    //     「[能力] functionNo=…」那行的真实返回另定判据。
    //   ⚠ 另一硬约束：**关后备箱只有蓝牙通道**（云端无 CLOSETRUNK 指令，见 WebBridge）。
    //     没连蓝牙时点"关"会失败 —— 如实报错即可，不因此把"关"这一态藏起来。
    @Volatile private var capPowerTrunk: Boolean? = null
    @Volatile private var capTrunkVin: String = ""

    /** 车辆是否支持电动尾门（可遥控关闭后备箱）。null = 还没拿到能力表 / 未知。 */
    fun powerTrunkSupported(): Boolean? {
        val v = vin()
        if (v.isBlank()) return null
        if (capTrunkVin == v) capPowerTrunk?.let { return it }
        val diskVin = CredentialManager.get(CredentialManager.BYD_CAP_TRUNK_VIN)
        val diskVal = CredentialManager.get(CredentialManager.BYD_CAP_TRUNK)
        // ★ 3.15.84：**判据版本必须一致**才认旧结果 —— 端点/口径改过之后，
        //   旧版落盘的 "0"/"1" 不再可信（否则老用户被旧判定永久钉死）。
        if (diskVin == v && capRuleMatches() && (diskVal == "1" || diskVal == "0")) {
            capTrunkVin = v
            capPowerTrunk = (diskVal == "1")
            return capPowerTrunk
        }
        return null
    }

    /** ★ 3.15.84：当前能力判据版本。**判据（端点/参数/口径）一变就抬它** ⇒ 旧落盘结果自动作废重拉。 */
    private const val CAP_RULE_V = "2"

    /** 落盘的能力结果是否出自**当前**判据版本。 */
    private fun capRuleMatches(): Boolean =
        CredentialManager.get(CredentialManager.BYD_CAP_TRUNK_RULE) == CAP_RULE_V

    /** ★★★ 3.15.84：最近一次「能力表」请求失败的时刻（失败退避用）。 */
    @Volatile private var capLastFailAt: Long = 0L

    /** ★★★ 3.15.84：能力表失败后的静默期（原来从未成功 ⇒ 每轮车况都白打一次云）。 */
    private const val CAP_FAIL_BACKOFF_MS = 10 * 60_000L

    /**
     * 拉一次「车辆能力表」并落盘（每 VIN 一次）。与 [brief] 同会话（[withSession]）内调用。
     *
     * ★★★ 3.15.84（2026-10-12 实机定案）：**失败不再静默**。
     *   原实现是 `runCatching{}.getOrNull() ?: return` —— 异常被吞得**一点痕迹都不留**。
     *   实机证据（`00603768508A-PLATE_1005` / v3.15.72 / 2026-10-12）：同一轮车况里
     *   另外三个接口都成对出现 `[云] → x` + `[云] ← code=0 …`，而 `getLatestConfig`
     *   **15 次调用 → 0 条 ←、0 条 ❌、0 条 ⚠** ⇒ 请求必失败，失败点在被吞掉的那个 try 里。
     *   ⇒ 「有电动尾门的车，闪灯不变成关后备箱」就是这么来的：
     *     能力永远判不出来 ⇒ `power_trunk` 恒缺 ⇒ 前端 `b.power_trunk === true` 恒假。
     *   现在：异常记一条（类型 + message，message 里带云端响应片段），并做 10 分钟失败退避。
     */
    private suspend fun ensureCapabilities(cfg: BydConfig, s: BydSession, v: String) {
        if (v.isBlank()) return
        if (capTrunkVin == v && capPowerTrunk != null) return
        val diskVin = CredentialManager.get(CredentialManager.BYD_CAP_TRUNK_VIN)
        if (diskVin == v && capRuleMatches()) {
            val diskVal = CredentialManager.get(CredentialManager.BYD_CAP_TRUNK)
            if (diskVal == "1" || diskVal == "0") {
                capTrunkVin = v; capPowerTrunk = (diskVal == "1"); return
            }
        }
        val nowMs = System.currentTimeMillis()
        if (capLastFailAt > 0L && nowMs - capLastFailAt < CAP_FAIL_BACKOFF_MS) return
        // ★★★ 3.15.84（2026-10-12 官方实证）：**端点与参数此前都是错的**。
        //   旧形态（`/vehicle/vehicleswitch/getLatestConfig` + `appConfigVersion`/`terminalType`/
        //   `vinList` 字符串）整段来自 pybyd 参考实现；但官方 App 的 dex 里
        //   **`appConfigVersion` 和 `cfFixedList` 一次都没出现**（`getLatestConfig` 却在
        //   `app/config/getLatestConfig` 上）⇒ 参考实现自造了端点与参数名。
        //   现在按官方形态发：只带公共信封字段 + `vinList`（**JSON 数组**，
        //   与官方响应里的 `vinListResultVos` 成对；写成字符串 `"[\"VIN\"]"` 不是官方口径）。
        val inner = BydCloud.buildCnInnerBase(cfg, System.currentTimeMillis())
        inner["vinList"] = listOf(v)
        val res = try {
            BydCloud.postTokenJson(http, cfg, s, BydCloud.EP_LATEST_CONFIG, inner)
        } catch (t: Throwable) {
            capLastFailAt = nowMs
            AppLog.add(
                "[能力] ❌ 车辆能力表(getLatestConfig)请求失败 → 本次无法判电动尾门" +
                    "（${CAP_FAIL_BACKOFF_MS / 60_000} 分钟内不再重试）：" +
                    t.javaClass.simpleName + "：" + (t.message ?: "(无 message)")
            )
            return
        }
        val fns = collectFunctionNos(res)
        if (fns.isEmpty()) {
            capLastFailAt = nowMs
            AppLog.add(
                "[能力] 车辆能力表为空 / 取不到 —— 暂不判定电动尾门" +
                    "（${CAP_FAIL_BACKOFF_MS / 60_000} 分钟内不再重试）"
            )
            return
        }
        capLastFailAt = 0L
        val has = fns.contains("10020003")
        capTrunkVin = v
        capPowerTrunk = has
        CredentialManager.put(CredentialManager.BYD_CAP_TRUNK_VIN, v)
        CredentialManager.put(CredentialManager.BYD_CAP_TRUNK, if (has) "1" else "0")
        CredentialManager.put(CredentialManager.BYD_CAP_TRUNK_RULE, CAP_RULE_V)   // ★ 3.15.84：连同判据版本一起落盘
        AppLog.add("[能力] functionNo 共 ${fns.size} 个：" + fns.sorted().take(40).joinToString(","))
        AppLog.add(
            "[能力] 电动尾门(functionNo 10020003)=" + (if (has) "有" else "无") +
                " ⇒ 主页后备箱按钮" + (if (has) "可开可关（两态）" else "仅可开")
        )
    }

    /** 在返回的任意层级里收集全部 functionNo（camelCase / snake_case 都认，不受嵌套层级影响）。 */
    private fun collectFunctionNos(any: Any?): Set<String> {
        val out = LinkedHashSet<String>()
        fun walk(x: Any?, depth: Int) {
            if (x == null || depth > 8) return
            when (x) {
                is Map<*, *> -> for ((k, vv) in x) {
                    val key = k?.toString()?.lowercase()?.replace("_", "") ?: ""
                    if (key == "functionno") {
                        vv?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
                    }
                    walk(vv, depth + 1)
                }
                is Iterable<*> -> for (e in x) walk(e, depth + 1)
                is Array<*> -> for (e in x) walk(e, depth + 1)
            }
        }
        walk(any, 0)
        return out
    }

    // ── 车牌 / 车型（★ 2026-09-30：用户「车牌号没获取到」）────────────────────
    //
    //   车牌**不在车况接口里**（114 个字段都没有它）—— BYD 把它放在**车辆列表**
    //   `/app/auth/getAllListByUserId` 里，源字段叫 `autoPlate`、车型叫 `modelName`。
    //   这条结论不是我猜的：服务器时代的 `byd_service.py:780` 就写死了这两个字段名。
    //   本地化重写后这段丢了 → 界面只能读本机手填值（而设置页压根没有车牌输入框）
    //   → 车牌永远空。这里把它补回来，并带缓存（车牌不会变，别每次刷新都问一遍）。
    @Volatile private var vehPlate: String = ""
    @Volatile private var vehModel: String = ""
    @Volatile private var vehAt: Long = 0L
    @Volatile private var vehOk: Boolean = false
    private const val VEH_TTL_OK = 60 * 60_000L      // 成功：1 小时
    private const val VEH_TTL_FAIL = 5 * 60_000L     // 失败：5 分钟内不重试（别拖慢每次刷新）

    // ★★★ 3.14.168：**「车况全量」那一行的降噪**。
    //
    //   原来每次车况刷新都把全部 110+ 字段打一整行（实测单次 4000+ 字符 / 78 行共 134 KB）。
    //   而这一行的用途是「**发现云端新给了哪些字段**」—— 字段集合没变时它只是重复刷屏，
    //   直接把 500 行的上传窗口顶满（实测多个用户上传的日志里连 `Application 就绪`（版本号）
    //   都被挤出去了，排障时连用户版本都读不到）。
    //   现在：**字段集合一变就立刻打**（保住它原本的用途），否则每 10 分钟保底打一条。
    @Volatile private var fullDumpKeysSig: String = ""
    @Volatile private var fullDumpAt: Long = 0L
    private const val FULL_DUMP_INTERVAL_MS = 10 * 60_000L

    /**
     * ★ 3.14.171：车型名净化。
     *
     * 比亚迪云「车辆列表」(`getAllListByUserId`) 对**部分车**返回的 `modelName` 会把
     * **生产型号代码**一起塞进来，形如 `秦L (HA3HL HA3HK HA3HU)` —— 界面上就是车名后面
     * 跟一长串字母数字（用户 2026-10-07 截图反馈：「车型后面跟的这一长串数字。修复一下呗。」）。
     * 实测其他车是干净的（`秦L DM-i` / `2023款秦PLUS DM-i` / `宋PLUS DM-i` / `驱逐舰05`）。
     *
     * 规则（**只做减法，宁可少删**）：
     * - 删掉**括号内不含中日韩文字、且含空格（多段代码）**的括号段 —— 这是型号代码的形态；
     * - **保留**有意义的括号：含中文的（如「（冠军版）」）、单段的（如「（120KM）」「（DM-i）」）
     *   —— 后者与"版本/续航"没法可靠区分，删了反而丢信息；
     * - 清理后若为空（整串都是代码）则**原样保留**，绝不让车名变空。
     */
    private fun cleanModelName(raw: String): String {
        val s0 = raw.trim()
        if (s0.isEmpty()) return ""
        val cleaned = Regex("[（(]\\s*([^)）]*?)\\s*[)）]").replace(s0) { m ->
            val inner = m.groupValues[1]
            val hasCjk = inner.any { it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF }
            val hasLower = inner.any { it in 'a'..'z' }
            val hasDigit = inner.any { it in '0'..'9' }
            // ★ 3.15.41：型号代码的三种形态都要认 ——
            //   空格分段 `HA3HL HA3HK HA3HU`、下划线分段 `HA3HL_HA3HK_HA3HU`、
            //   纯大写字母代号 `SNHB`（实机「腾势N8L（SNHB）」）；
            //   而 `120KM`（含数字）/`DM-i`（含小写）/`冠军版`（含中文）一律保留。
            val hasSep = inner.contains(' ') || inner.contains('_')
            val allUpper = !hasDigit && inner.length >= 4 && inner.all { it in 'A'..'Z' }
            if (!hasCjk && !hasLower && (hasSep || allUpper)) " " else m.value
        }
        return cleaned.replace(Regex("\\s+"), " ").trim().ifEmpty { s0 }
    }

    /**
     * 拉一次「车牌 / 车型」并缓存。失败静默（车牌拿不到绝不影响车况主链路）。
     * 与 [brief] 同处一个会话（[withSession]）里调用。
     */
    private suspend fun refreshVehicleInfo(cfg: BydConfig, s: BydSession, v: String) {
        val age = System.currentTimeMillis() - vehAt
        if (vehAt > 0L && age < (if (vehOk) VEH_TTL_OK else VEH_TTL_FAIL)) return
        vehAt = System.currentTimeMillis()
        vehOk = false
        val res = runCatching {
            BydCloud.postTokenJson(
                http, cfg, s, BydCloud.EP_VEHICLE_LIST,
                BydCloud.buildCnInnerBase(cfg, System.currentTimeMillis())
            )
        }.getOrNull() ?: return
        // 响应是**包装对象**，真车列表藏在 `diLinkAutoInfoList` 里 —— 摊平找含 VIN 的那条。
        val maps = ArrayList<Map<*, *>>()
        fun collect(any: Any?, depth: Int = 0) {
            if (depth > 5 || any == null) return
            when (any) {
                is Map<*, *> -> { maps.add(any); any.values.forEach { collect(it, depth + 1) } }
                is Iterable<*> -> any.forEach { collect(it, depth + 1) }
                is Array<*> -> any.forEach { collect(it, depth + 1) }
            }
        }
        collect(res)
        fun vinOf(m: Map<*, *>): String {
            for ((k, any) in m) {
                val key = k?.toString() ?: continue
                val str = any?.toString()?.trim()
                if (key.contains("vin", true) && !str.isNullOrEmpty() && str.length >= 17) return str
            }
            return ""
        }
        val pick = maps.firstOrNull { vinOf(it).equals(v, true) }
            ?: maps.firstOrNull { vinOf(it).isNotEmpty() }
            ?: return
        // 键名可能藏在这条记录的下一层（vehicleInfo 之类）—— 做一次有限深度的深搜
        fun deep(vararg keys: String): String {
            val stack = ArrayDeque<Any?>()
            stack.add(pick)
            var guard = 0
            while (stack.isNotEmpty() && guard++ < 2000) {
                when (val cur = stack.removeFirst()) {
                    is Map<*, *> -> {
                        for (k in keys) {
                            val x = (cur[k] as? String)?.trim()
                            if (!x.isNullOrEmpty() && x != "null") return x
                        }
                        cur.values.forEach { stack.add(it) }
                    }
                    is Iterable<*> -> cur.forEach { stack.add(it) }
                    is Array<*> -> cur.forEach { stack.add(it) }
                }
            }
            return ""
        }
        vehPlate = deep("autoPlate", "plateNo", "plateNumber", "plate", "licensePlate", "auto_plate")
        // ★★★ 3.15.72（用户：「日志按车牌 + MAC 存」）：车牌**持久化**。
        //   原来 vehPlate 只是本对象的内存变量 —— 进程一重启就没了，日志上传（LogUploader）
        //   又在任意时刻跑、读不到它 ⇒ relay 目录名永远只有车机 MAC，凭车牌查不到日志。
        //   现在落到 CredentialManager("car_plate")：上传时带上，relay 用它拼「<MAC>-<车牌>」目录。
        //   （BydLocal:1098 的 brief 兜底也读这个键，原来没有写入点、等于永远空 —— 一并补上。）
        if (vehPlate.isNotEmpty()) try {
            CredentialManager.put("car_plate", vehPlate)
        } catch (_: Throwable) {}
        // ★ 3.14.171：云端对部分车会把生产型号代码塞进 modelName（`秦L (HA3HL HA3HK HA3HU)`），
        //   这里统一净化（见 cleanModelName），界面/日志/缓存一起干净。
        vehModel = cleanModelName(deep("modelName", "displayModelName", "vehicleName", "model", "model_name"))
        // ★ 3.15.41：品牌锚定到「当前车」——车辆记录自带品牌号 `vehicleBrand`
        //   （实机「唐 DM-i」该字段=1 佐证），用它校正 [BrandOverride]，
        //   修掉「多品牌账号仅凭 rel 表猜键 ⇒ 腾势车判成仰望」的误判。
        AppLog.add("[品牌诊断] 车辆列表记录键=" + pick.keys.joinToString(",") { it.toString() })
        // ★ 3.15.43：原来只 dump 键名、判不了品牌；现在把品牌相关字段的**值**也 dump 出来
        //   （下一轮可据此把品牌判据做得更硬：优先数字字段，其次车型名）。
        fun topV(k: String): String = (pick[k] as? String)?.trim().orEmpty()
        AppLog.add("[品牌诊断] 车辆记录值 → userId=" + topV("userId") +
            " carSeries=" + topV("carSeries") + " cCarType=" + topV("cCarType") +
            " outModelType=" + topV("outModelType") + " autoStyleName=" + topV("autoStyleName") +
            " modelName=" + topV("modelName"))
        val vehBrandField = deep("vehicleBrand", "vehicle_brand", "brandFlag", "brandName", "brand_name")
        val rawModelName = deep("modelName", "displayModelName", "vehicleName", "model", "model_name")
        if (vehBrandField.isNotEmpty()) {
            AppLog.add("[品牌诊断] 当前车品牌字段=$vehBrandField")
            BrandOverride.setBrandOverrideByVehicle(vehBrandField)
        } else {
            // 车辆列表**没有** vehicleBrand 字段（实机确认）⇒ 按车型名关键词判品牌（见 BrandOverride）。
            BrandOverride.setBrandOverrideByModel(rawModelName)
        }
        vehOk = vehPlate.isNotEmpty() || vehModel.isNotEmpty()
        if (vehOk) AppLog.add("车况：车牌/车型已取到（${vehPlate.ifEmpty { "?" }} / ${vehModel.ifEmpty { "?" }}）")
        else AppLog.add("车况：车辆列表里没找到 autoPlate / modelName")
    }

    /** [BydCar.fetchRealtime] 的返回可能是 `{"raw": {...}}` 包装，取里面那层判定 */
    private fun readyOf(raw: Map<String, Any?>?): Boolean {
        val inner = (raw?.get("raw") as? Map<*, *>) ?: raw
        return BydCar.isReadyRaw(inner)
    }

    /**
     * 只取空调/座舱那一块（[brief] 里已经带上，这里是给"车况拿到了但空调字段为空"时
     * 后台单独补拉一次用的）。返回的是 [toAppBrief] 的同款 brief，只是只有空调相关键。
     */
    suspend fun hvacBrief(): Map<String, Any?> = withSession { cfg, s ->
        toAppBrief(null, BydCar.fetchHvac(http, cfg, s, vin()))
    }

    /**
     * 车辆能耗（电耗 / 油耗）—— `/vehicleInfo/vehicle/getEnergyConsumption`（见 [BydCar.fetchEnergy]）。
     *
     * ★ 3.15.17（#226「充电记录 / 加油记录」）：
     *   官方 App 那种「充电订单记录」（时间 / 地点 / 金额 / 充了多少度）走的是**充电地图 /
     *   充电订单**体系，不在本工程已验证的车云域内，公开资料里也查不到端点 —— 不猜、不试。
     *   这里接的是车云域里**确实存在**的能耗数据：最近 50km 电耗/油耗、终身平均、7 天曲线。
     *
     * @param powerType "0"=纯电视图 / "1"=燃油视图 / "2"=混动合并（默认）
     * @throws Throwable 原样上抛：让调用方能把「接口不支持」和「暂时没数据」分开显示，
     *                   吞掉就会变成用户看到一片空白却不知道为什么。
     */
    suspend fun energy(powerType: String = "2"): Map<String, Any?> = withSession { cfg, s ->
        BydCar.fetchEnergy(http, cfg, s, vin(), powerType = powerType)
    }

    /**
     * ★ 3.14.86：把蓝牙端点返回的**全部字段名 + 值**写进日志（凭证类只留长度/前4位）。
     * 之前日志只记「15 字段」，字段名一个没有 —— 所以「云端给没给蓝牙凭证」判不了。
     */
    private fun dumpBtFields(tag: String, m: Map<*, *>?) {
        if (m == null) { AppLog.add("[云] bt.$tag = null"); return }
        val sb = StringBuilder("[云] bt.$tag (${m.size}) ")
        for ((k, value) in m) {
            val ks = k?.toString() ?: "?"
            val s = value?.toString() ?: ""
            val vv = if (ks.contains("password", true) || ks.contains("pwd", true) || ks == "dk") {
                if (s.isEmpty()) "(空)" else "${s.length}字符 ${AppLog.maskId(s)}"
            } else if (s.length > 60) s.take(60) + "…" else s
            sb.append(ks).append('=').append(vv).append("  ")
        }
        AppLog.add(sb.toString())
    }

    /** 诊断里"关键字段优先"的那几个（其余字段排除掉它们再打印） */
    private val KEY_FIELDS = setOf(
        "powerGear", "pwr", "engineStatus", "onlineStatus", "onlineState",
        "speed", "elecPercent", "oilPercent", "totalMileage", "evEndurance",
        "enduranceMileage", "chargeState", "time"
    )

    /**
     * ★ 3.14.88：与 [pickDeepStr] 同，但**数字/布尔也接受**（云端很多字段是数字，
     *   例如 `authBluetoothProtocol=1`；pickDeepStr 只认 String 会把它整条丢掉）。
     */
    private fun pickDeepScalar(o: Map<*, *>?, vararg names: String): String =
        pickDeepScalar0(o, names.toList(), 0)

    private fun pickDeepScalar0(o: Map<*, *>?, names: List<String>, depth: Int): String {
        if (o == null || depth > 3) return ""
        for (n in names) {
            when (val v = o[n]) {
                is String -> { val t = v.trim(); if (t.isNotEmpty() && t != "null") return t }
                is Number -> return v.toString()
                is Boolean -> return v.toString()
            }
        }
        for (v in o.values) {
            (v as? Map<*, *>)?.let {
                val r = pickDeepScalar0(it, names, depth + 1)
                if (r.isNotEmpty()) return r
            }
        }
        return ""
    }

    /** 返回可能平铺、也可能包 data/result —— 逐层找第一个非空字符串。 */
    private fun pickDeepStr(o: Map<*, *>?, vararg names: String): String =
        pickDeepStr0(o, names.toList(), 0)

    private fun pickDeepStr0(o: Map<*, *>?, names: List<String>, depth: Int): String {
        if (o == null || depth > 3) return ""
        for (n in names) {
            val v = (o[n] as? String)?.trim()
            if (!v.isNullOrEmpty() && v != "null") return v
        }
        for (v in o.values) {
            (v as? Map<*, *>)?.let {
                val r = pickDeepStr0(it, names, depth + 1)
                if (r.isNotEmpty()) return r
            }
        }
        return ""
    }

    private fun pickDeepLong(o: Map<*, *>?, vararg names: String): Long {
        if (o == null) return 0L
        for (n in names) {
            val v = o[n] ?: continue
            val l = when (v) {
                is Number -> v.toLong()
                is String -> v.trim().toLongOrNull()
                else -> null
            }
            if (l != null && l > 0) return l
        }
        return 0L
    }

    /**
     * ★★ 把比亚迪原始车况报文翻成**界面那一套 brief**。
     *
     * 为什么不用 [BydCar.brief]：那份是照 8787 `byd_service.brief()` 抄的（字段很少，
     * 是给服务器之间用的）。界面真正吃的是 8788 云桥 `car_status()` 归一化出来的那一版
     * （多出 engine_on / trunk_open / tires / charging / coolant_temp / doors[4] / windows[4] …）。
     * 现在服务器没了，这份归一化必须在 App 里重做 —— 否则界面半屏都是 "--"。
     *
     * ## ⚠ 键名：这里全是**比亚迪原始驼峰名**
     * `fetchRealtime` 解出来的是云端 `respondData` 的原文（elecPercent / leftFrontDoorLock …），
     * 不是 pybyd 那个 snake_case 模型；空调那份（`getStatusNow`）同理。
     * 老版本字段名可能变，所以关键字段都做了多候选 + 兜底 null，**绝不编数据**。
     *
     * ## ⚠ 门锁 / 车窗的编码（踩过的坑）
     * 门锁 **2 = 已锁、1 = 未锁**；车窗 **1 = 已关、0/2 = 未关**。
     * 写成 `== 1` 会把锁状态整个反过来（用户原话："我车锁住他说是开的"）。
     */
    fun toAppBrief(raw: Map<String, Any?>?, hvac: Map<String, Any?>?): Map<String, Any?> {
        val r = raw ?: emptyMap()
        // ★★★ 3.14.93（2026-10-02）车况**全量字段核对** —— 这是当前最后一块盲区。
        //
        //   起因（用户：「车熄火却显示已启动」「胎压温度一直没有」）：现有日志只在
        //   `[云] ← code=0 N字段 onlineStatus=… elecPercent=… powerGear=…` 里打 **7 个**
        //   精选字段，其余 110 个**从未露过面**。于是「云端到底给没给 pwr / vehicleState /
        //   leftFrontTirepressure」这件事**根本查不动** —— grep 出来 0 命中，但那只能说明
        //   "没打印"，不能说明"云端没给"（我先前就差点据此下错结论）。
        //
        //   判据本身已在 3.14.94 定案（见下方 `engine_on`，依据 pybyd 官方
        //   `PowerGear{OFF=1, ON=3}`）。这三行核对的意义是**持续复核** ——
        //   哪一天云端补了 `vehicleState` / 胎压温度字段，一眼就能看见，不必再靠推断。
        //   （教训来自 autokey 的 `"1"=已启动/"2"=已熄火` 映射：它实测从来不给 2，
        //     与 pybyd 官方枚举直接冲突 —— 只盯一份参考实现就容易信错，要交叉验证。）
        //
        //   三行核对（零推断、只记录）：①电源专项 ②轮胎/温度专项 ③全量兜底。
        if (r.isNotEmpty()) {
            AppLog.add("[车况] 电源字段（共 ${r.size} 字段）：" + listOf(
                "powerGear", "pwr", "engineStatus", "vehicleState", "startState",
                "powerState", "powerSystem", "isStart", "engineStart", "speed"
            ).joinToString(" ") { "$it=${r[it]}" })
            val tireKeys = r.keys.filter {
                val k = it.toString().lowercase()
                k.contains("tire") || k.contains("tyre") || k.contains("tpr") || k.contains("temp")
            }.sorted()
            AppLog.add("[车况] 轮胎/温度字段：" + if (tireKeys.isEmpty()) {
                "(云端没给任何 tire/tyre/tpr/temp 字段)"
            } else {
                tireKeys.joinToString(" ") { "$it=${r[it]}" }
            })
            // ★ 3.14.168：见 [fullDumpKeysSig] —— 集合没变就 10 分钟才打一条（原来每次都打）。
            val keysSig = r.keys.map { it.toString() }.sorted().joinToString(",")
            val nowMs = System.currentTimeMillis()
            val keysChanged = keysSig != fullDumpKeysSig
            if (keysChanged || nowMs - fullDumpAt >= FULL_DUMP_INTERVAL_MS) {
                fullDumpKeysSig = keysSig
                fullDumpAt = nowMs
                val whyTag = if (keysChanged) "字段集合变化" else "10 分钟保底"
                r.entries.sortedBy { it.key.toString() }
                    .joinToString("  ") { "${it.key}=${it.value}" }
                    .chunked(3000)
                    .forEachIndexed { i, chunk ->
                        AppLog.add("[车况] 全量#${i + 1}（$whyTag）：$chunk")
                    }
            }
        }
        fun rawNum(vararg keys: String, def: Double = 0.0): Double {
            for (k in keys) {
                val v = r[k] ?: continue
                val d = when (v) {
                    is Number -> v.toDouble()
                    is String -> v.trim().toDoubleOrNull()
                    else -> null
                }
                if (d != null && d.isFinite()) return d
            }
            return def
        }
        fun rawInt(vararg keys: String): Int? {
            for (k in keys) {
                val v = r[k] ?: continue
                val i = when (v) { is Number -> v.toInt(); is String -> v.trim().toIntOrNull(); else -> null }
                if (i != null) return i
            }
            return null
        }
        fun hvacAny(vararg keys: String): Any? {
            if (hvac == null) return null
            for (k in keys) {
                val v = hvac[k]
                if (v != null) return v
            }
            return null
        }
        fun hvacNum(vararg keys: String): Double? {
            for (k in keys) {
                val v = hvacAny(k) ?: continue
                val d = when (v) { is Number -> v.toDouble(); is String -> v.trim().toDoubleOrNull(); else -> null }
                if (d != null && d.isFinite()) return d
            }
            return null
        }

        /**
         * ★★★ 2026-09-30：**哨兵值过滤**。
         *
         * 比亚迪云对"这个传感器没数据 / 未上报"不给 null，而是给一串魔法数字：
         * 温度类 `-129`（tempInCarAccuracy=-129）与 `-999`（pm25StateOutCar=-999）。
         * 不过滤的话，界面就会出现「车内温度 -999℃」这种鬼话 ——
         * 用户这次的诊断里 `in_car_temp = -999.0` 就是这么来的。
         *
         * 判据取得很保守：只看"明显不可能"的区间，不碰合法值
         * （零下 40 度到 200 度之间的温度照常显示，`-1℃` 是合法的）。
         */
        fun saneTemp(v: Double?): Double? =
            if (v == null || !v.isFinite() || v <= -100.0 || v >= 200.0) null else v

        // ★★★ 2026-10-01（用户：「主界面显示『已锁车』，最下面车门却显示『4 扇开启』」）：
        //   根因 = **「门锁」和「车门开合」在界面里被当成了同一件事**。
        //
        //   报文里这是两套完全独立的键（权威来源 pybyd_china/models/realtime.py:289-304）：
        //     · leftFrontDoorLock … : LockState     0=未上报 / 1=未锁 / 2=已锁
        //     · leftFrontDoor     … : DoorOpenState 0=关 / 1=开 / -1=未上报
        //
        //   而 App 的 `doors[]` 是从 **门锁** 来的（`== 2` ⇒ true），
        //   界面却拿它去数"开着几扇" ⇒ 四个门都锁着时恰好四个 true ⇒ 显示「4 扇开启」。
        //   **数据没错，是口径用错了。** 从此严格分工，别再混：
        //     · doors[] / locked      = **门锁**（true = 已锁）
        //     · door_open_n / _known  = **车门开合**（数"开着几扇"）
        val lockKeys = listOf("leftFrontDoorLock", "rightFrontDoorLock", "leftRearDoorLock", "rightRearDoorLock")
        val winKeys = listOf("leftFrontWindow", "rightFrontWindow", "leftRearWindow", "rightRearWindow")
        val openKeys = listOf("leftFrontDoor", "rightFrontDoor", "leftRearDoor", "rightRearDoor")
        val locks = lockKeys.map { rawInt(it) }
        val wins = winKeys.map { rawInt(it) }
        // 车门开合：只认 0(关) / 1(开)，其余（-1 / 2 / 字段缺失）一律算"没上报" ——
        //   **绝不把"没上报"渲染成"关着"或"开着"**（这是上一版 doors 恒为 4 扇开启的同类错误）。
        val opens = openKeys.map { rawInt(it) }
        val openKnown = opens.count { it == 0 || it == 1 }
        val openN = opens.count { it == 1 }

        // 剩余充电时间：remainingHours / remainingMinutes（两个都在才算得出来）
        val h = rawInt("remainingHours")
        val m = rawInt("remainingMinutes")
        val leftMin = if (h != null && m != null) h * 60 + m else null

        val out = LinkedHashMap<String, Any?>()
        out["battery"] = rawNum("elecPercent")
        out["ev_range"] = rawNum("evEndurance", "enduranceMileage")
        out["fuel"] = rawNum("oilPercent")
        out["fuel_range"] = rawNum("oilEndurance")
        out["mileage"] = rawNum("totalMileage")
        out["hev_mileage"] = rawNum("hevMileage")
        // 门锁：一个都没上报时返回 null（界面显示「--」），
        //   否则"全 null ⇒ all{} = false ⇒ 显示未锁车"就是凭空造了一个"没锁"的假状态。
        out["locked"] = if (locks.any { it != null }) locks.all { it == 2 } else null   // ⚠ 2 = 已锁
        // ★★★ 3.14.175（用户：「车窗他确定已经关了，但是上面显示未关」）：
        //   **车窗补「未上报」防护** —— 与门锁（上面那行 locks.any{}）、车门（door_open_known）对齐。
        //
        //   旧代码 `windows_closed = wins.all { it == 1 }` + `windows = wins.map { it == 1 }`：
        //   四扇窗的字段**一个都没上报**时，`rawInt` 返回 null，而 `null == 1` 恒为 false
        //   ⇒ `windows = [false,false,false,false]` ⇒ 前端按 `x === false` 计数得 4
        //   ⇒ **界面必然报「4 扇开启」**。这不是车机说的，是判据造出来的假告警。
        //   实证：同一天另一台车（PLATE_1001 宋Pro DM-i）的 117 字段全量 dump 里
        //         leftFrontWindow/rightFrontWindow/leftRearWindow/rightRearWindow **全是 1（已关）**
        //         ⇒ 字段名没错、编码没错（1 = 已关），错的只是"缺字段时的兜底"。
        //
        //   windows_known = 车机**真的上报了**几扇（0~4）。=0 ⇒ 前端显示 "--"，绝不硬报。
        //   前端对没有这个字段的旧版原生做兼容（回退到 wins.length），所以是纯加法、不会倒退。
        // ★★★ 3.15.59（用户 2026-10-11，车「PLATE_1004 / 秦L」实测）：
        //   **「未上报(-1)」绝不能算作「已上报」** —— 这是 3.14.175 那个修复漏掉的一半。
        //
        //   车窗编码（《比亚迪云端车况字段对照与诊断.md》）：**1 = 已关 / 2 = 未关 / -1 = 未上报**
        //   （实测同一台车：10-08 有 5 次 leftFrontWindow=-1、10-09 有 1 次 —— 车机掉线/未唤醒时报 -1）。
        //
        //   旧写法 `winKnown = wins.count { it != null }`：**-1 不是 null** ⇒ 被当成"已上报"；
        //   再 `it == 1` ⇒ false ⇒ 前端按 `x === false` 数出 4 ⇒ **界面硬报「4 扇开启」**，
        //   而车主看着车、窗全是关的 —— 这就是"实际关着却显示开启"。
        //   （对照：车门开合那行 `openKnown = opens.count { it == 0 || it == 1 }` 一开始就只认 0/1，
        //    所以车门从没出过这个错；车窗补上同样的口径即可。）
        // ★★★ 3.15.60（用户 2026-10-11「车窗返回 -1。也认定为关」）：
        //   **-1 从"未上报"改判「关」** —— 车机未上报窗口时（实测 -1 很常见）实车窗户通常就是关的；
        //   显示"关"比显示"--"更贴实况（此前 -1 一律 "--"，用户看着像异常）。
        //   窗口编码（pybyd WindowState）：**1 = 关 / 2 = 开 / -1 = 关**；唯 2 算开；null / 0 仍按"未上报"。
        //   ⚠ 第三方 autokey 把 0 记作"全开"，但 pybyd 未定义 0、实测 0 仅个位数（疑噪声），**不采信**。
        val winKnown = wins.count { it == 1 || it == -1 || it == 2 }   // 1=关 / -1=关 / 2=开
        out["windows_known"] = winKnown
        out["windows_open_n"] = wins.count { it == 2 }          // 明确"开着"的窗数（只有 2 算开）
        out["windows_closed"] = if (winKnown > 0) wins.none { it == 2 } else null   // 已知的都没开 = 已关
        out["doors"] = locks.map { it == 2 }           // ⚠ 这数组是【门锁】，true = 已锁，不是"开着"
        out["door_lock_locked_n"] = locks.count { it == 2 }     // 已锁的门数
        out["door_lock_unlocked_n"] = locks.count { it == 1 }   // 明确"未锁"的门数（0/缺失都算没上报，不算未锁）
        // ⚠ 未上报(-1/0/缺失) 给 **null**（不是 false）—— 前端只数"明确的 false(= 2 未关)"，
        //   这样"未上报"再也不会被算成"开着"。
        out["windows"] = wins.map { if (it == 2) false else if (it == 1 || it == -1) true else null }
        // 车门开合（新增）：界面「车门」那一行只认这两个数，不再借用 doors[]。
        out["door_open_n"] = openN            // 开着的门数 0~4
        out["door_open_known"] = openKnown    // 车机真的上报了几扇 0~4；=0 ⇒ 界面整行不显示
        out["trunk_open"] = rawInt("trunkLid") == 1
        out["skylight"] = rawInt("skylight")?.takeIf { it == 1 || it == 2 }?.let { it == 1 }
        // ★ 3.15.59：前备箱同样只认 0(关)/1(开)；未上报(-1/缺失) ⇒ null（界面整行隐藏），
        //   别把"不知道"渲染成"已关闭"。
        out["forehold"] = rawInt("forehold")?.takeIf { it == 0 || it == 1 }?.let { it == 1 }
        out["tires"] = listOf(
            rawInt("leftFrontTirepressure"), rawInt("rightFrontTirepressure"),
            rawInt("leftRearTirepressure"), rawInt("rightRearTirepressure")
        )
        // ★★★ 2026-09-30（用户：「轮胎温度我日志里都看到了，你为什么说没有？」）：
        //   教训 —— 我先前只 grep 了 SKILL 和服务器源码就下结论"没胎温字段"，
        //   **既没查他的实际数据，还把诊断的字段列表截断在"前 60 个"**（剩下的从没露过面）。
        //   所以这里**不猜字段名**：比亚迪的胎压叫 `leftFrontTirepressure`（小写 p），
        //   胎温命名无法预设，就用「键名含 tire/tyre + 含 temp + 位置词」三条件去 raw 里捞，
        //   捞到就显示、捞不到就 null（如实显示"未上报"，绝不编）。
        fun tireTempOf(parts: List<String>, suffix: String): Double? {
            for ((k, v) in r) {
                val key = k.toString().lowercase()
                if (!key.contains("temp")) continue
                // ★ 2026-09-30 放宽：不强制键名里带 tire/tyre ——
                //   有些版本写成 `flTemp` / `leftFrontTemp` / `tprFlTemp`，
                //   只要"含温度词"且"命中位置词（left/front/… 或 fl/fr/rl/rr）"就算胎温候选。
                val tireWord = key.contains("tire") || key.contains("tyre") || key.contains("tpr")
                val posWord = parts.all { key.contains(it) } || key.endsWith(suffix) ||
                    key.startsWith(suffix) || key.contains(suffix + "temp") ||
                    key.contains("temp" + suffix)
                if (!(tireWord || posWord)) continue
                val d = (v as? Number)?.toDouble() ?: v?.toString()?.trim()?.toDoubleOrNull()
                if (d != null && d.isFinite() && d > -100.0 && d < 200.0) return d
            }
            return null
        }
        out["tire_temp"] = listOf(
            tireTempOf(listOf("left", "front"), "fl"),
            tireTempOf(listOf("right", "front"), "fr"),
            tireTempOf(listOf("left", "rear"), "rl"),
            tireTempOf(listOf("right", "rear"), "rr")
        )
        // ★★★ 3.15.30（用户 2026-10-10）：充电不再压成 Yes/No ——
        //   实测 chargeState 有 6 种取值（15/1/0/2/9/5），旧写法 ==1 把「枪已插但未充(15)」也显示成“未充电”。
        //   分档：1=CHARGING；15/枪已连=CONNECTED；0=NOT_CHARGING；其余=未知。
        val chargeStateRaw = rawInt("chargeState")
        val gunConnected = rawInt("chargeGunConnectStatus") == 1
        val chargePhase = when {
            chargeStateRaw == 1 -> "charging"
            chargeStateRaw == 15 || gunConnected -> "gun"
            chargeStateRaw == 0 -> "off"
            else -> "unknown"
        }
        out["charging"] = chargeStateRaw == 1
        out["charge_phase"] = chargePhase
        out["charge_gun"] = if (chargeStateRaw == null && rawInt("chargeGunConnectStatus") == null) null else gunConnected
        out["charge_state_raw"] = chargeStateRaw
        val rateRaw = rawInt("rate")
        out["charge_rate"] = if (chargePhase == "charging" && rateRaw != null && rateRaw >= 0) rateRaw else null
        out["charge_tip"] = (r["smallUiSmartChargeTips"] as? String) ?: ""
        out["charge_left_min"] = leftMin
        out["speed"] = rawNum("speed")
        // ★★★ 3.14.94（2026-10-02）**定案修正**：`powerGear >= 1` 是错的 —— 它把
        //   「1 = 已熄火（OFF）」也判成了「已启动」，这正是用户「车熄火却显示已启动」的根因。
        //
        //   权威依据（pybyd_china 官方字段模型 `pybyd_china/models/realtime.py:91-96`）：
        //       class PowerGear(BydEnum):  UNKNOWN = -1 / **OFF = 1** / **ON = 3**
        //       is_vehicle_on  ⇒  `self.power_gear == PowerGear.ON`   # 即 == 3
        //   实测两天日志（phone-20261001/02）powerGear 只见 **0 / 1 / 3**，从未出现 2，
        //   与该枚举完全吻合，据此三态定值：
        //       · 3 = ON  → 已上电   （10-01 07:17 车在线时正是 3）
        //       · 1 = OFF → 已熄火   （10-01 08:25 车离线后正是 1 ← 被 >=1 误判成"已启动"）
        //       · 0 = 空壳（114 字段全 0 的未上报壳，onlineStatus=-1）→ 不编
        //
        //   ⚠ 顺带纠正两处旧兜底（都是错的，一并去掉）：
        //     · `pwr` 在官方模型里是 **Power warning**（0=normal / >0=warning），**不是电源开关**
        //       （SKILL 里"pwr 1=ON"是 8787 服务器时代的推断，与官方模型冲突，以官方为准）；
        //     · `engineStatus` 在 DM-i 纯电下恒 0，写了等于没写。
        //   注：autokey 参考实现那套「1=已启动 / 2=已熄火」（BydVehicle 实现）**不适用本车**
        //       —— 实测从来不给 2，且与 pybyd 官方枚举直接冲突，不作为依据。
        val powerGear = rawInt("powerGear")
        out["power_gear"] = powerGear
        out["engine_on"] = when (powerGear) {
            3 -> true      // PowerGear.ON  —— 已上电
            1 -> false     // PowerGear.OFF —— 已熄火
            else -> null   // -1 / 0 / 缺失 → 不编，界面如实显示 "--"
        }
        // ★ 2026-09-30：能耗字段在不同版本里叫法不同，且可能给数字（energyConsumption=17.0）
        //   或带单位的字符串（totalConsumptionEn="6.7kW·h/100km"）。统一转成字符串。
        val consu = r["totalConsumption"] ?: r["total_consumption"] ?: r["consumption"]
            ?: r["totalConsumptionEn"] ?: r["energyConsumption"]
        out["consumption"] = when (consu) {
            null -> ""
            is String -> consu
            else -> consu.toString()
        }
        // 在线：老版本给 onlineStatus，新版本给 onlineState（ONLINE=1）
        val onlineState = rawInt("onlineState")
        val onlineStatus = rawInt("onlineStatus")
        out["online"] = (onlineStatus == 1) || (onlineState == 1)
        out["online_known"] = (onlineStatus != null) || (onlineState != null)
        out["coolant_temp"] = saneTemp(rawNum("ectValue"))
        // ★ 2026-09-30 新增（用户要"日志里有、界面没有"的那批字段）：
        //   车机信号强度。负数（-1 / -2）是"无信号 / 未上报"的哨兵，不能当信号格数显示。
        out["signal"] = rawInt("signalStrength")?.takeIf { it >= 0 }
        out["ts"] = r["time"]
        out["vehicle_state"] = rawInt("vehicleState")
        val net = (r["networkType"] as? String)?.trim().orEmpty().ifEmpty { rawInt("networkType")?.toString().orEmpty() }
        out["network"] = net.ifEmpty { null }
        out["epb"] = rawInt("epb")?.takeIf { it >= 0 }
        out["ok_light"] = rawInt("okLight")?.let { it != 0 }
        out["tire_leak"] = rawInt("rapidTireLeak")?.takeIf { it >= 0 }?.let { it != 0 }
        val warnMap = listOf(
            "abs" to "ABS", "svs" to "SVS", "srs" to "气囊", "eps" to "转向助力",
            "esp" to "ESP", "brakingSystem" to "制动系统", "steeringSystem" to "转向系统",
            "oilPressureSystem" to "机油压力", "chargingSystem" to "充电系统", "powerSystem" to "动力系统"
        )
        out["warnings"] = warnMap.mapNotNull { (k, cn) -> rawInt(k)?.takeIf { it > 0 }?.let { cn } }
        // 是否有"任一告警位被上报" —— 用来区分「无告警」与「该车根本不上报告警位」，
        //   否则界面对一辆从不上报告警位的车会说"无告警"（那是编的）。
        out["warning_known"] = warnMap.any { rawInt(it.first) != null }
        // ★ 2026-10-09 废弃清理：原「双闪测试」用的 `out["hazard"] = rawInt("hazardLightStatus")`
        //   已删除。该字段实测**恒为 0**（开双闪也不变）⇒ 云端不上报双闪状态，留着无用。

        // ── 空调 / 座舱（hvac 拿不到就整组 null，界面显示"未上报"，不写"已关闭"）──
        // ⚠ 空调开关的编码（2026-09-16 实测，SKILL 里有记录）：**1 = 关 / 2 = 开**。
        //   写成 ==1 会把空调状态整个反过来（车里空调明明开着，界面显示已关）。
        val acSwitch = hvacNum("ac_switch", "acSwitch", "airRunState")
        out["air_on"] = if (acSwitch == null) null else (acSwitch.toInt() == 2)
        out["in_car_temp"] = saneTemp(hvacNum("temp_in_car", "tempInCar", "tempInCarAccuracy"))
        out["out_car_temp"] = saneTemp(hvacNum("temp_out_car", "tempOutCar", "tempOutCarAccuracy"))
        out["ac_set_temp"] = saneTemp(hvacNum("main_setting_temp_new", "mainSettingTempNew",
            "main_setting_temp", "mainSettingTemp", "tempMainSettingTempAccuracy"))
        out["ac_wind_pos"] = hvacNum("wind_position", "windPosition")
        out["ac_cycle"] = hvacNum("cycle_choice", "cycleChoice")
        out["ac_front_defrost"] = hvacNum("front_defrost_status", "frontDefrostStatus")
        // 真实风量档（1-7）：接口放在 hvac 的 raw 里。**只在 1~7 之间才算真值**
        //（0 表示"没开风"，-1 之类是哨兵，都不能当档位显示）
        val hvacRaw = hvac?.get("raw") as? Map<*, *>
        val wind = listOf("firstWind", "secondWind").firstNotNullOfOrNull { hvacRaw?.get(it) }
            ?: hvacNum("firstWind", "windLevel")
        out["ac_wind"] = (wind as? Number)?.toDouble()?.takeIf { it >= 1.0 && it <= 7.0 }
            ?: (wind?.toString()?.trim()?.toDoubleOrNull()?.takeIf { it >= 1.0 && it <= 7.0 })

        // 车牌 / 车型：车况接口不给 —— 来自「车辆列表」的 autoPlate / modelName（见 refreshVehicleInfo）。
        //   取不到才退回本机手填值（老版本可能在设置页填过）。两者都没有就 null（界面显示"——"）。
        out["plate"] = vehPlate.ifBlank { CredentialManager.get("car_plate").trim() }.ifEmpty { null }
        out["model"] = cleanModelName(vehModel.ifBlank { CredentialManager.get("car_model").trim() }).ifEmpty { null }
        // ★ 本次取数时间（界面"刷新于 HH:MM:SS"靠它，每次刷新都不同）
        out["fetch_ts"] = System.currentTimeMillis()
        return out
    }

    // ── 一键诊断 ───────────────────────────────────────────────────────

    /**
     * ★★ 跑一遍完整链路，把每一步的**真实返回**写成文本给界面显示 / 复制出来。
     *
     * 为什么要它：本地化之后车况走的是新写的一整条链（配置 → 登录 → 触发 → 轮询 → 归一化），
     * 中间任何一环不对都表现为"界面全 --"，光看界面根本分不清是哪一环。
     * 以前能 ssh 到服务器翻日志，现在服务器没了，这个就是**现场唯一的听诊器**。
     *
     * ⚠ 死命令三：**账号/密码/PIN 一个字都不打出来**，只报"填了没 + 几位"。
     *
     * @param pollTimes 实时数据轮询次数（诊断时给 3 次就够，别让用户等 20 秒）
     */
    suspend fun diag(pollTimes: Int = 3): String = buildString {
        fun line(s: String) { append(s).append('\n') }

        // ★★ 挂上请求流水钩子：把这一轮诊断里**每一次** HTTP 请求/响应收进来，
        //   末尾整段输出。没有它，只能看到"最终结果全 0"这种结论，看不出过程。
        val flow = StringBuilder()
        BydCloud.trace = { flow.append(it).append('\n') }
        fun mask(s: String, head: Int = 3, tail: Int = 2): String {
            if (s.isEmpty()) return "（空）"
            if (s.length <= head + tail) return s.length.toString() + " 位"
            return s.take(head) + "…" + s.takeLast(tail) + "（共 " + s.length + " 位）"
        }

        line("══ 1. 本机配置 ══")
        val user = CredentialManager.get(CredentialManager.BYD_USERNAME).trim()
        val pass = CredentialManager.get(CredentialManager.BYD_PASSWORD).trim()
        val pin = CredentialManager.get(CredentialManager.BYD_PIN).trim()
        val v = vin()
        val fp = CredentialManager.get(CredentialManager.DEVICE_FP).trim()
        line("账号：" + if (user.isEmpty()) "❌ 没填" else "✅ " + mask(user))
        line("密码：" + if (pass.isEmpty()) "❌ 没填" else "✅ 已填（" + pass.length + " 位）")
        line("PIN ：" + if (pin.isEmpty()) "⚠ 没填（远程控车会用不了）" else "✅ 已填（" + pin.length + " 位）")
        line("VIN ：" + if (v.isEmpty()) "❌ 没填 —— 车况和控车都取不到！" else "✅ " + mask(v, 4, 4))
        line("设备指纹：" + if (fp.isEmpty()) "⚠ 没生成（首次登录时自动建）" else "✅ " + fp.length + " 字节")
        val cfg = config()
        line("配置组装：" + if (cfg == null) "❌ 账号/密码缺，组不出配置" else "✅ OK")

        line("")
        line("══ 2. 登录比亚迪云 ══")
        var sess: BydSession? = null
        if (cfg == null) {
            line("（跳过：配置不全）")
        } else {
            val r = runCatching { session(forceRelogin = true) }
            sess = r.getOrNull()
            if (sess != null) {
                line("✅ 登录成功（令牌 " + sess.effectiveApiIdentifier.length + " 位）")
            } else {
                val e = r.exceptionOrNull()
                line("❌ 登录失败：" + (e?.message ?: "未知"))
                line("   类型：" + (e?.javaClass?.simpleName ?: ""))
                if (e is BydException) line("   云端 code=" + e.code)
            }
        }

        line("")
        line("══ 2.5 账号名下的车辆（核对 VIN）══")
        if (cfg == null || sess == null) {
            line("（跳过：前面没通）")
        } else {
            val lr = runCatching {
                BydCloud.postTokenJson(
                    http, cfg, sess, BydCloud.EP_VEHICLE_LIST,
                    BydCloud.buildCnInnerBase(cfg, System.currentTimeMillis())
                )
            }
            val list = lr.getOrNull()
            if (list == null) {
                line("⚠ 没取到车辆列表：" + (lr.exceptionOrNull()?.message ?: "未知"))
            } else {
                // ★★ 2026-09-30 实测（用户诊断输出为证）：这个端点回的**不是车辆数组**，
                //   而是一个包装对象，真车列表藏在 `diLinkAutoInfoList` 里。
                //   之前按 list/vehicles/data 取，取到的是外层壳 → 误报"VIN 不在账号名下"。
                //   改成：把整份响应**摊平成所有 Map**，逐个找 vin，一层都不放过。
                val maps = ArrayList<Map<*, *>>()
                fun collect(any: Any?, depth: Int = 0) {
                    if (depth > 5 || any == null) return
                    when (any) {
                        is Map<*, *> -> {
                            maps.add(any)
                            any.values.forEach { collect(it, depth + 1) }
                        }
                        is Iterable<*> -> any.forEach { collect(it, depth + 1) }
                        is Array<*> -> any.forEach { collect(it, depth + 1) }
                    }
                }
                collect(list, 0)
                fun vinOf(m: Map<*, *>): String {
                    for ((k, any) in m) {
                        val key = k?.toString() ?: continue
                        val s = any?.toString()?.trim()
                        if (key.contains("vin", true) && !s.isNullOrEmpty() && s.length >= 17) return s
                    }
                    return ""
                }
                val found = LinkedHashMap<String, Map<*, *>>()
                maps.forEach { m ->
                    val s = vinOf(m)
                    if (s.isNotEmpty()) found.putIfAbsent(s, m)
                }
                line("摊平后含 VIN 的对象数：" + found.size)
                var hit = false
                found.forEach { (vv, m) ->
                    val mine = vv.equals(v, true)
                    if (mine) hit = true
                    // ★ 2026-09-30 修正键名：车牌真名是 autoPlate（不是 plateNo/plate），
                    //   车型是 modelName —— 与 refreshVehicleInfo 同源，别再各写各的。
                    line("   " + (if (mine) "👉 " else "   ") + mask(vv, 4, 4) +
                        "  车型=" + (m["modelName"] ?: m["displayModelName"] ?: m["vehicleName"] ?: m["model"] ?: "?").toString() +
                        "  车牌=" + (m["autoPlate"] ?: m["plateNo"] ?: m["plateNumber"] ?: m["plate"] ?: "?").toString() +
                        if (mine) "   ← 本机填的就是这辆" else "")
                }
                if (found.isEmpty()) {
                    // 找不到就**把键名全列出来**，下次一眼就知道该读哪个字段。
                    line("   ⚠ 整份响应里都没找到 VIN。顶层键名：")
                    (list as? Map<*, *>)?.keys?.forEach { k ->
                        val vv = list[k]
                        line("     " + k?.toString() + " → " +
                            if (vv is Iterable<*>) "数组(${vv.toList().size} 项)" else "对象/值")
                    }
                } else {
                    line(if (hit) "✅ 本机 VIN 在账号名下"
                    else "❌ VIN **不在**这个账号名下！确认该账号已在比亚迪 App 里绑定这台车")
                }
            }
        }

        line("")
        line("══ 3. 拉实时车况 ══")
        var probeSerial = ""        // ★ 3.14.65：留给 3.5 的 identifierType 对照实验用
        if (cfg == null || sess == null || v.isEmpty()) {
            line("（跳过：前面没通）")
        } else {
            // 与后台刷新互斥（见 [realtimeGate]）：否则诊断刚触发完，
            // 后台刷新的下一次触发就把云端的 serial 顶掉了，诊断只能看到别人的空壳。
            val rr = runCatching {
                realtimeGate.withLock {
                    BydCar.fetchRealtime(
                        http = http, config = cfg, session = sess, vin = v,
                        pollTimes = pollTimes,
                    )
                }
            }
            val raw = rr.getOrNull()
            if (raw == null) {
                val e = rr.exceptionOrNull()
                line("❌ 请求失败：" + (e?.message ?: "未知"))
                if (e is BydException) line("   云端 code=" + e.code + "（" + e.endpoint + "）")
            } else {
                val inner = (raw["raw"] as? Map<*, *>) ?: raw
                // ★ 3.14.65：把云端回的 requestSerial 留到 3.5 对照实验用
                probeSerial = inner["requestSerial"]?.toString() ?: ""
                line("返回字段数：" + inner.size + "，判据 isReady=" + BydCar.isReadyRaw(inner))
                if (inner.isEmpty()) {
                    line("❌ 云端一个字段都没给 —— 通常是车机离线/未上报，或 VIN 不对")
                } else {
                    // ★ 关键字段优先：全 0 空壳和"真有数据"全靠这几个分辨，
                    //   按字母序打印的话它们被埋在 114 个字段里根本看不见。
                    line("关键字段：")
                    listOf("powerGear", "pwr", "engineStatus", "onlineStatus", "onlineState",
                        "speed", "elecPercent", "oilPercent", "totalMileage", "evEndurance",
                        "enduranceMileage", "chargeState", "time"
                    ).forEach { k ->
                        if (inner.containsKey(k)) line("   " + k + " = " + inner[k]?.toString())
                    }
                    // ★ 云端数据的采集时刻：判断"这份数据新不新"全靠它。
                    //   0 = 空壳（车机没上报过）；否则换算成可读时间 + 距今多少秒。
                    val tSec = (inner["time"] as? Number)?.toLong() ?: 0L
                    if (tSec <= 0L) {
                        line("数据时间：⛔ 0（空壳 —— 车机没上报过）")
                    } else {
                        val ago = System.currentTimeMillis() / 1000 - tSec
                        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.CHINA)
                        line("数据时间：" + fmt.format(java.util.Date(tSec * 1000)) +
                            "（距今 " + ago + " 秒" + (if (ago > 600) " ⚠ 偏旧" else "") + "）")
                    }
                    // ★★★ 2026-09-30（用户要加轮胎温度）：**全量列出，不再截断**。
                    //   原来"前 60"是省篇幅，结果每次都要猜"剩下 45 个里有没有我要的字段"。
                    //   114 个字段不算多，一次摊开，以后不用再来回问。
                    val rest = inner.entries.filter { it.key.toString() !in KEY_FIELDS }
                    line("其余 " + rest.size + " 个字段（全量）：")
                    rest.forEach { (k, vv) ->
                        line("   " + k + " = " + (vv?.toString()?.take(40) ?: "null"))
                    }
                    // 轮胎 / 温度相关单拎一段 —— 找胎温、胎压、各类温度时一眼可见
                    line("")
                    line("★ 轮胎/温度相关字段（全量，找胎温看这段）：")
                    val tireish = inner.filter { (k, _) ->
                        val s = k.toString().lowercase()
                        s.contains("tire") || s.contains("tyre") || s.contains("temp") ||
                            s.contains("pressure") || s.contains("thermal")
                    }
                    if (tireish.isEmpty()) line("   （一个都没有 —— 该车/该版本不上报这类字段）")
                    else tireish.forEach { (k, vv) ->
                        line("   " + k + " = " + (vv?.toString()?.take(40) ?: "null"))
                    }
                }
            }
        }

        line("")
        line("══ 3.5 identifierType 对照实验（224 定性用）══")
        if (cfg == null || sess == null || v.isEmpty()) {
            line("（跳过：前面没通）")
        } else {
            // ★★★ 3.14.65：224 到底是不是"身份用错"，只有这一步能回答。
            //   背景：preferIdentifierType2 会把整个会话锁成 identifierType=2，
            //   所以我们**从来没试过**用 0 / 1 去打 Result —— 日志里只有「idt=2 → 224」，
            //   既不能证明是身份问题，也不能排除。
            //   做法：**同一个 serial、同一次实验内**换身份各打一次（间隔 3 秒，避开频次干扰）。
            //     · 某个 idt 回 0 ⇒ 224 = 身份/参数不被接受（可修）
            //     · 全部 224      ⇒ 与本次身份无关（账号/端点/时间层面）
            val ps = probeSerial.takeIf { it.isNotEmpty() } ?: BydCloud.randomHex()
            line("serial=" + ps.take(12) + "（" + (if (probeSerial.isEmpty()) "本端生成" else "云端返回") + "）")
            line("同一 serial、间隔 3 秒，换身份各打一次 /vehicleRealTimeResult：")
            listOf<Int?>(0, 1, 2, null).forEach { idt ->
                if (idt != 0) kotlinx.coroutines.delay(3_000)
                val r = runCatching { BydCar.probeResult(http, cfg, sess, v, ps, idt) }.getOrNull()
                val nm = if (idt == null) "默认(有VIN→0)" else "idt=$idt"
                if (r == null) line("   " + nm + " → （探针异常）")
                else line("   " + nm + " → code=" + r.first + " msg=" + r.second +
                    " 载荷=" + (if (r.third) "有" else "无"))
            }
            line("⇒ 某个 idt 回 0 = 224 是身份/参数不被接受；全部 224 = 与身份无关。")
            if (flow.toString().contains("响应：code=224")) {
                line("⚠ 本次第 3 步已是 224，本实验可能整体处在「被拒窗口」内 ——")
                line("   若 4 个身份全 224，请**静置 10 分钟后，再单独跑一次诊断**看 3.5，才能定案。")
            }
        }

        line("")
        line("══ 4. 拉空调/座舱 ══")
        if (cfg == null || sess == null || v.isEmpty()) {
            line("（跳过：前面没通）")
        } else {
            val hr = runCatching { BydCar.fetchHvac(http, cfg, sess, v) }
            val hv = hr.getOrNull()
            if (hv == null) line("⚠ 没取到（不影响主体车况）：" + (hr.exceptionOrNull()?.message ?: "未知"))
            else {
                line("返回字段数：" + hv.size)
                hv.entries.take(20).forEach { (k, vv) ->
                    line("   " + k + " = " + (vv?.toString()?.take(40) ?: "null"))
                }
            }
        }

        line("")
        line("══ 5. 归一化成界面 brief ══")
        val br = runCatching { brief() }.getOrNull()
        if (br == null) line("❌ 归一化失败（见第 3 步原因）")
        else {
            // ★ 2026-09-30：把"界面能看到的那批"全列出来（新增的车速/胎压/温度/信号也在这），
            //   以后核对"有数据但界面没显示"时不用来回猜。
            listOf("battery", "ev_range", "fuel", "fuel_range", "mileage", "hev_mileage",
                "speed", "tires", "tire_temp", "locked", "doors",
                "door_lock_locked_n", "door_lock_unlocked_n", "door_open_n", "door_open_known",
                "windows", "windows_known", "windows_open_n", "trunk_open", "skylight", "forehold",
                "charging", "charge_tip", "charge_left_min", "engine_on", "power_gear",
                "online", "signal", "air_on", "in_car_temp", "out_car_temp", "ac_set_temp",
                "ac_wind", "coolant_temp", "consumption", "plate"
            ).forEach { k -> line("   " + k + " = " + (br[k]?.toString() ?: "null")) }
        }
        // 收钩子，把流水附在最后 —— 这是整份诊断里最能说明问题的一段
        BydCloud.trace = null
        line("")
        line("══ 6. 请求流水（每一次请求发出什么、云端回了什么）══")
        if (flow.isBlank()) line("（没有流水：请求根本没发出去）")
        else append(flow)
        line("")
        line("══ 7. 自动结论 ══")
        val f = flow.toString()
        // 轮询里每次用的 serial（取最后一次）与云端给的 serial 是否一致
        val pollSerial = Regex("轮询第 \\d+/\\d+ 次：用 serial=([0-9A-Fa-f]+)").findAll(f)
            .lastOrNull()?.groupValues?.get(1) ?: ""
        val backSerial = Regex("云端回的 requestSerial=([0-9A-Fa-f]+)").findAll(f)
            .lastOrNull()?.groupValues?.get(1) ?: ""
        val usedCloudSerial = backSerial.isNotEmpty() && pollSerial.equals(backSerial, true)
        when {
            // ⚠ 判定顺序有讲究：「取到了」必须排最前。
            f.contains("isReady=true") ->
                line("🟢 车况**取到了**（流水里有 isReady=true）。")
                    .also {
                        line("   若界面显示仍是 0 / --，那是归一化或前端渲染的问题，跟云端链路无关。")
                    }
            //   ★★★ 3.14.65 二次修正：曾经用 contains("29") → 时间戳含 29 会误报；
            //   改成 contains("code=29") 之后**仍然错** —— 因为轮询那段兜底文案里就写着
            //   "多为 code=29"，于是**诊断被自己的文案骗了**：全程 224 却报成"仍回 code=29"
            //   （用户 2026-09-30 那份报告就是这么错的，实际一次 29 都没有）。
            //   ⇒ 现在只匹配**真实响应行** `响应：code=NNN`（兜底文案没有这个前缀）。
            f.contains("响应：code=224") ->
                line("🔴 **轮询取结果被云端拒绝：code=224（云端原话「网络繁忙，请稍后再试」，无数据载荷）**。")
                    .also {
                        line("   这不是「暂无数据」，是**请求被拒** —— 所以后续每次轮询、空调接口、")
                        line("   再次触发**全都 224**（流水里可以逐条对上）。")
                        line("   ⇒ 定性看第 3.5 节 identifierType 对照实验：")
                        line("     · 某个 idt 回 0 ⇒ 224 = 身份/参数不被接受（可修）")
                        line("     · 全部 224     ⇒ 与身份无关（账号/端点/时间层面）")
                    }
            usedCloudSerial && f.contains("响应：code=29") ->
                line("🟡 已经用云端返回的 serial 去取结果了，云端仍回 **code=29 暂无车况数据**。")
                    .also {
                        line("   ⇒ serial 这条已经排除。下一步查 result 端点本身：")
                        line("     ① 车机此刻是否在线；")
                        line("     ② energyType / tboxVersion 参数与触发帧是否一致；")
                        line("     ③ 也可能云端就是慢，把轮询次数/间隔再加大试试。")
                    }
            usedCloudSerial ->
                line("🟢 轮询已改用云端 serial（这是上一版的核心 bug，已修）。")
            f.contains("云端 serial 与本端不同") || f.contains("换成云端的 serial") && !usedCloudSerial ->
                line("🔴 根因锁定：取结果时用的是**本端生成的 serial**，而云端触发响应里给的是另一个。")
                    .also { line("   换用云端返回的 serial 再去取结果，大概率就有数据了。") }
            f.contains("（响应里没有这个字段）") ->
                line("🟡 云端触发响应里**没有** requestSerial 字段。")
                    .also {
                        line("   轮询仍全部返回空壳 → 疑点转向 result 端点本身（参数 energyType / tboxVersion）")
                        line("   或车机确实没上报。下一步要拿 code 与字段数逐次对比。")
                    }
            f.contains("❌ 抛错") ->
                line("🔴 链路中途报错了（看流水里的 code），不是空壳问题。")
            else ->
                line("🟡 全程 code=0、每次都返回同样大小的空壳 → 云端受理了但一直没给数据。")
                    .also { line("   请把这份诊断整段发给作者，流水里能看出到底是哪一步没对上。") }
        }
        // ★★★ 2026-09-30（用户发火：「让你打印日志，发你好几次了」）：
        //   诊断**自带本机日志尾巴** —— 以后一次复制就把"失败原因 + 请求流水"全带走，
        //   不用再让他去设置页点「读取日志」再复制第二遍。
        line("")
        line("══ 8. 本机日志（最近 30 条，整条保留——堆栈不会被切掉）══")
        val logs = runCatching { AppLog.recent(30) }.getOrDefault("")
        if (logs.isBlank()) line("（暂无日志）") else append(logs).append('\n')
        line("")
        line("══ 完 ══")
    }

    // ── 控车 ───────────────────────────────────────────────────────────

    /**
     * 下发一条控车指令。
     * @param name 动作名（与 [BydCar.CMDS] 一致：lock / unlock / ac_on / windows / off …）
     * @param args 界面传来的参数（temp / min / wind / bookingTime / cycle），键名沿用旧服务器那套
     */
    suspend fun command(name: String, args: Map<String, String>): Map<String, Any?> =
        withSession { cfg, s ->
            BydCar.sendCommand(
                http = http,
                config = cfg,
                session = s,
                vin = vin(),
                name = name,
                options = BydCar.CommandOptions(
                    tempC = args["temp"]?.trim()?.takeIf { it.isNotEmpty() }?.toDoubleOrNull(),
                    minutes = args["min"]?.trim()?.takeIf { it.isNotEmpty() }?.toIntOrNull()
                        ?: args["minutes"]?.trim()?.takeIf { it.isNotEmpty() }?.toIntOrNull(),
                    bookingTime = args["bookingTime"]?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull()
                        ?: args["booking_time"]?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull(),
                    wind = args["wind"]?.trim()?.takeIf { it.isNotEmpty() },
                    cycle = args["cycle"]?.trim()?.takeIf { it.isNotEmpty() },
                ),
            )
        }

    /**
     * ★ 关窗前置检查：云端远程关窗**要求车辆熄火**，否则固定回 code=283。
     *   这里把"要不要先熄火"的判断暴露给调用方（界面可以据此给提示）。
     * @return true = 车还启动着，关窗前必须先熄火
     */
    suspend fun needPowerOffBeforeWindows(): Boolean = try {
        val b = brief()
        b["engine_on"] == true
    } catch (_: Throwable) {
        false      // 判断不了就别挡着用户，照发（云端会给真实原因）
    }
}

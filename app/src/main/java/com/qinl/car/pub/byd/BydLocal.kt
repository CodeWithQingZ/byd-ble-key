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
        // ★★★ 3.14.85：**对齐原厂设备身份**（用户："我肯定是要跟官方的这个对齐的"）。
        //
        //   协议标定：`imeiMd5 = md5Hex(username)`，username = 账号手机号
        //   （cloudPhone 即登录手机号），`md5Hex` 是**大写** hex。
        //   而我们过去一直上报「派生假 IMEI 的 md5」——同一个账号、云端看到的是**另一个设备**。
        //
        //   旁证：`imei`/`mac` 两个字段原厂自己就写死假值
        //   （`BANGCLE01234` / `00:00:00:00:00:00`），说明这俩不参与身份判定，
        //   **真正参与的就是 `imeiMd5`**。所以只对齐它。
        //
        //   ⚠ 这会改变所有请求里带的设备身份 → 若云端把它当"陌生设备"回拒，
        //     表现为登录 `code=2`。实机一测即知（日志会打印新旧两值）。
        val aligned = profile.copy(imeiMd5 = BydCrypto.md5Hex(user))
        com.qinl.car.pub.AppLog.add(
            "[身份] imeiMd5 对齐账号 = md5Hex(账号)（旧前6=${profile.imeiMd5.take(6)} 新前6=${aligned.imeiMd5.take(6)}）"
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
        // ★ 3.26.191：能源类型锁定值同属车辆身份 —— 重新登录/换凭据即作废重取
        //   （用户口径：第一次登录后默认不变，除非重新登录或扫码）。
        vehPlate = ""; vehModel = ""; vehEnergyType = ""; vehAt = 0L; vehOk = false
        try {
            CredentialManager.remove("car_energy_type")
            CredentialManager.remove("car_energy_vin")
        } catch (swE: Throwable) { AppLog.swallow("cloud.local:clearSession", swE) }
    }

    /** 扫码换车时只作废能源类型锁定值（不清云会话——扫码不等于账户重登）。3.26.191 */
    fun invalidateEnergyType() {
        vehEnergyType = ""
        try {
            CredentialManager.remove("car_energy_type")
            CredentialManager.remove("car_energy_vin")
        } catch (_: Throwable) {}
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
    suspend fun brief(force: Boolean = false, wake: Boolean = true): Map<String, Any?> = withSession { cfg, s ->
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
                // ★ 3.26.141+ 省电：wake=false 时（后台静默取数）绝不唤醒车机。
                //   仅靠 force=false 不够 —— 它只放宽地板到 5min，后台 15min 一拍必然越过，
                //   车休眠时仍会每 15min 被叫醒一次（耗电+扰民）。这里直接短路唤醒分支。
                if (wake && now - lastAwakeAt >= gap) {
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
            // ★★★ 2026-12-07（用户「桌面组件车模型没加载」+ 反编译 117/129 佐证）：
            //   官方车型图 URL 藏在**车况响应的嵌套 JSON** 里（数字 key "45"=45°车模 / "0"），
            //   复刻的 CarImageStore.extract 就是为此写的。但 probeCarImage 以前只在 watch 域
            //   （WatchApiClient）车况解密后调用；账号登录走 BydLocal.brief，从不抽取 ⇒ 车型图永远空。
            //   这里补上账号域的抽取：车况 raw 直接喂 extract（它接受 Map），命中即持久化，
            //   走同一套去重/换车型判断。失败静默、不拖慢车况（与 watch 线一致）。
            probeAccountCarImage(raw)
            val briefOut = toAppBrief(raw, hvac).toMutableMap()
            briefOut["power_trunk"] = powerTrunkSupported()
            briefOut
        }
    }

    /**
     * ★★★ 2026-12-07：账号域车况 → 抽取嵌套 JSON 里的 45° 车模图 URL 并持久化。
     *
     * 与 watch 线 [com.qinl.car.pub.cloud.WatchApiClient.probeCarImage] 同构，
     * 区别只是数据源：账号域车况是 Map（fetchRealtime 解密后的 respondData），
     * extract 直接接受 Map，按 "45"/"0" 数字 key 与 carImg/autoImg/picUrl 等字段递归命中。
     * 命中后用 CarImageStore.persist 走同一套去重/换车型逻辑，桌面小组件下次渲染即可显示。
     */
    private fun probeAccountCarImage(raw: Map<String, Any?>?) {
        if (raw.isNullOrEmpty()) return
        try {
            val url = com.qinl.car.pub.CarImageStore.extract(raw, 8)
            if (url.isEmpty()) return
            val fp = listOf(vehModel, vehPlate, vin()).filter { it.isNotEmpty() }.joinToString("|")
            com.qinl.car.pub.CarImageStore.persist(url, fp, false)
            AppLog.add("[车型图] 账号域车况命中：${url.take(120)}")
        } catch (t: Throwable) {
            AppLog.add("[车型图] 账号域车况抽取失败：${t.javaClass.simpleName}")
        }
    }

    // ── 云端锁车「每步前拉状态」探测（★ 3.15.83+）────────────────────────

    /**
     * ★★★ 3.15.83+（用户 2026-10-12）：「云端锁车必须检测状态。先拉一下车辆数据，
     *   看车辆是否处于 熄火 / 关窗 / 锁车 —— 因为有可能锁车时车已经熄火、已经关窗、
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
            // ★ 3.16.31：首轮压到 300ms —— REQUEST 的响应天生是占位空壳（见 toAppBrief 的 stale），
            //   必然要落到这里取真数据；不让它白等满 1 秒。
            val deadline = System.currentTimeMillis() + timeoutMs
            var poll = 0
            while (System.currentTimeMillis() < deadline) {
                delay(if (poll == 0) 300L else intervalMs)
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

    /**
     * 云端「主驾驶门」探测结果。
     *
     * @param open     读到过 `leftFrontDoor == 1`（门开）
     * @param powered   命中那一帧里的上电状态：true = 已上电（powerGear==3）/ false = 未上电 /
     *                  null = 没上报 —— 用于保住 3.20.22 的「已上电不补发 0x02」安全闸。
     * @param polls     实际读了几次报文（1..maxPolls），失败/未命中时也如实返回
     * @param aborted   ★ 3.26.172：**通道失效导致提前中止**（不是"整窗读完没命中"）。
     *                  扫码线 9002/9003、账户线取不到会话 / 端点不可用都归这里。
     *                  调用方据此**不许把整条布防撤掉** —— 同一窗里还有蓝牙 0x23/0x3D 门沿在等。
     *                  诊断 拉门-20261208-174835 的根因就是这个语义没区分开：
     *                  17:44:22 布防 → 17:44:23 扫码会话 9003 → 判据 1 秒就"整窗结束"并撤防
     *                  → 17:44:26 门真的开了，蓝牙门沿已经在 `armedAt == 0L` 上空转。
     */
    data class DoorProbeResult(
        val open: Boolean,
        val powered: Boolean?,
        val polls: Int,
        val aborted: Boolean = false,
    )

    /* ★ 用户 2026-10-26（诊断 diag-20261026-235333）：这里的 `awaitDriverDoorOpen` 曾在
       3.20.26 整条删除 —— 当时的产品前提是「不要账号、只有扫码会话」（3.16.32 定案），
       账户域恒报「还没填比亚迪账号 / 密码」。
       ★★★ 3.26.172（用户 2026-12-08）：「云端优先走账户线路，登录账户了就用账户的云端，
       不用手表端的；没登录账户再降级用扫码线」。账户登录自 3.26.131 起已是主线，
       3.16.32 那条前提已翻转 ⇒ 账户线判据按下面的 [awaitDriverDoorOpenAccount] 重建，
       通道由 `CloudRoute.awaitDriverDoorOpen()` 统一选（账户优先、扫码兜底）。 */

    /** ★ 3.26.172：账户线拉门判据的新鲜度闸（秒）/ 首帧宽限轮数 —— 与扫码线同口径。 */
    private const val ACCT_DOOR_STALE_SEC = 30L
    private const val ACCT_DOOR_FIRST_GRACE_POLLS = 3

    /**
     * ★★★ 3.26.172：**账户线的「主驾驶门」探测**（登录账户后拉门上电的首选判据）。
     *
     * 与扫码线 [com.qinl.car.pub.cloud.WatchCloud.awaitDriverDoorOpen] 完全同语义，只是通道不同：
     *   · 触发 `EP_REALTIME_REQUEST` 拿云端回的 `requestSerial`，再轮询 `EP_REALTIME_RESULT`；
     *   · **每读到一份有效快照就换新串号重新触发**（同一串号永远是同一份快照，3.20.38 的老坑）；
     *   · 只认「关(0) → 开(1)」的沿；本窗第一份就是 1 只在前 3 轮认（用户拉门比布防快）；
     *   · `time` 换成数据龄，超过 30 秒的陈旧快照不采信。
     *
     * 走 [realtimeGate] 串行锁 —— 与 [brief] / [awaitState] 共用同一把，避免并发触发互相顶掉串号。
     */
    suspend fun awaitDriverDoorOpenAccount(
        maxPolls: Int = 30,
        intervalMs: Long = 1_000L,
    ): DoorProbeResult = withSession { cfg, s ->
        realtimeGate.withLock {
            val v = vin()
            if (v.isEmpty()) return@withLock DoorProbeResult(false, null, 0, aborted = true)

            fun asMap(x: Any?): Map<String, Any?> =
                if (x is Map<*, *>) x as Map<String, Any?> else emptyMap()

            fun intOf(m: Map<String, Any?>, k: String): Int? {
                val raw = m[k] ?: return null
                return (raw as? Number)?.toInt() ?: raw.toString().trim().toIntOrNull()
            }

            var serial: String = BydCar.newSerial()
            var needNewSerial = true
            var poll = 0
            var lastDoor: Int? = null
            var stalePolls = 0
            var freshPolls = 0
            var reqOk = 0

            while (poll < maxPolls) {
                if (poll > 0) delay(intervalMs)
                poll++

                var frame: Map<String, Any?> = emptyMap()
                if (needNewSerial) {
                    val now0 = System.currentTimeMillis()
                    frame = try {
                        asMap(
                            BydCloud.postTokenJson(
                                http, cfg, s, BydCloud.EP_REALTIME_REQUEST,
                                BydCar.buildRealtimeInner(cfg, v, serial, now0, BydCloud.randomHex()),
                                now0, now0
                            )
                        )
                    } catch (e: Throwable) {
                        AppLog.add("[云·拉门] 第 $poll 次触发失败：${e.message?.take(70) ?: ""}")
                        emptyMap<String, Any?>()
                    }
                    val back = frame["requestSerial"]?.toString()
                    if (!back.isNullOrEmpty() && back != serial) serial = back
                    needNewSerial = false
                    if (frame.isNotEmpty()) reqOk++
                }

                // 触发响应本身可能就是一份真数据；不是就按同一个串号去查结果
                var m = frame
                if (m.isEmpty() || !BydCar.isReadyRaw(m)) {
                    val t2 = System.currentTimeMillis()
                    m = try {
                        asMap(
                            BydCloud.postTokenJson(
                                http, cfg, s, BydCloud.EP_REALTIME_RESULT,
                                BydCar.buildRealtimeInner(cfg, v, serial, t2, BydCloud.randomHex()),
                                t2, t2
                            )
                        )
                    } catch (e: Throwable) {
                        AppLog.add("[云·拉门] 第 $poll 次取车况失败：${e.message?.take(70) ?: ""}")
                        needNewSerial = true
                        continue
                    }
                }
                if (m.isEmpty() || !BydCar.isReadyRaw(m)) {
                    // 云端已受理但车机还没推上来 —— 同一串号下一轮再看，不浪费触发
                    continue
                }

                val t = (m["time"] as? Number)?.toLong()
                    ?: m["time"]?.toString()?.trim()?.toLongOrNull() ?: 0L
                if (t <= 0L) { needNewSerial = true; continue }
                val ageSec = System.currentTimeMillis() / 1000 - t
                val d = intOf(m, "leftFrontDoor")
                val lk = intOf(m, "leftFrontDoorLock")
                val pg = intOf(m, "powerGear")
                val pw = pg?.let { it == 3 }
                val otherOpen = listOf(
                    intOf(m, "rightFrontDoor"),
                    intOf(m, "leftRearDoor"),
                    intOf(m, "rightRearDoor"),
                ).count { it == 1 }

                if (ageSec > ACCT_DOOR_STALE_SEC) {
                    stalePolls++
                    if (stalePolls == 1 || poll == maxPolls || poll % 10 == 0) {
                        AppLog.add(
                            "[云·拉门] 第 $poll/$maxPolls 次：读到 ${ageSec}s 前的陈旧快照" +
                                "（门=$d 锁=$lk 上电=$pg）→ 不采信，重新触发"
                        )
                    }
                    needNewSerial = true
                    continue
                }
                freshPolls++

                if (d == 1) {
                    val isEdge = lastDoor == 0
                    val firstGrace = lastDoor == null && poll <= ACCT_DOOR_FIRST_GRACE_POLLS
                    if (isEdge || firstGrace) {
                        AppLog.add(
                            "[云·拉门] 第 $poll 次：leftFrontDoor 0→1（主驾驶门开）→ 命中" +
                                (if (otherOpen > 0) "｜同帧另有 $otherOpen 扇门开着（多门齐开）" else "") +
                                "｜上电=$pg 锁=$lk 数据龄=${ageSec}s 串号=${serial.take(8)}…"
                        )
                        return@withLock DoorProbeResult(true, pw, poll)
                    }
                    if (poll == 1 || poll % 10 == 0) {
                        AppLog.add(
                            "[云·拉门] 第 $poll 次：leftFrontDoor=1，但" +
                                (if (lastDoor == null) "布防时门就已经开着" else "上一份是 $lastDoor，没有 0→1 的沿") +
                                "→ 不认（只认本窗内「关→开」；上电=$pg 锁=$lk 其它门开=$otherOpen）"
                        )
                    }
                    lastDoor = d
                    needNewSerial = true
                    continue
                }
                if (lastDoor != d && poll <= 5) {
                    AppLog.add(
                        "[云·拉门] 第 $poll 次：leftFrontDoor=$d 锁=$lk 上电=$pg 数据龄=${ageSec}s"
                    )
                }
                lastDoor = d
                needNewSerial = true   // 这份快照用过了，下一轮换新的
            }

            AppLog.add(
                "[云·拉门] 整窗结束：$poll 次里采信 $freshPolls 次（陈旧 $stalePolls 次），" +
                    "共触发 $reqOk 次串号"
            )
            DoorProbeResult(false, null, poll)
        }
    }

    /**
     * 目标状态是否已达成（字段 null = 未上报，不算达成）。
     *
     * ★ 3.22.21：`private` → `internal`。扫码线 [com.qinl.car.pub.cloud.WatchCloud.awaitState]
     * 要复用同一套判定口径 —— brief 是 `toAppBrief` 产出的**同构 Map**，字段名与账户线一字不差，
     * 判定逻辑没有任何理由写两遍（写两遍就一定会有一天两边不一致）。
     */
    internal fun stateReached(what: String, b: Map<String, Any?>): Boolean {
        // ★★★ 3.16.31：空壳车况（onlineStatus=-1 / 全零占位）一律不算达成 ——
        //   否则「锁车联动」会拿 REQUEST 的占位报文判「已熄火 / 已关窗」并跳过下发。
        if (b["stale"] == true) return false
        return when (what) {
            "off" -> b["engine_on"] == false
            "ac_off" -> b["air_on"] == false
            // ★★★ 3.16.31：必须「车机真的上报过至少一扇窗」才算已关。
            //   旧写法只看 `windows_open_n == 0`，而四窗全 0（未上报）时它也是 0 ⇒ 误判已关。
            //   窗口编码：1=关 / -1=关 / 2=开 / 0=未上报（见 toAppBrief 里的 windows_known）。
            "windows" -> {
                val known = (b["windows_known"] as? Number)?.toInt() ?: 0
                val opened = (b["windows_open_n"] as? Number)?.toInt() ?: 0
                known > 0 && opened == 0
            }
            "lock" -> b["locked"] == true
            else -> false
        }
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
    //   数据源：`/vehicle/vehicleswitch/getLatestConfig`（原厂同端点）—— 返回本车
    //   「最新功能配置表」（cfFixedList，每个节点带 functionNo）。判据：**functionNo 10020003 = trunk**。
    //   ⇒ 配置表里有它 = 该车后备箱支持电控（可遥控开 / 关）。**每 VIN 只拉一次**（结果落盘），
    //     不放在车况热路径上反复打云。
    //
    //   ⚠ 判据存疑（如实留档，勿删）：参考实现把 10020003 只标注为「trunk（后备箱）」，未必等价于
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
     *   实机证据（`00603768508A` / v3.15.72 / 2026-10-12）：同一轮车况里
     *   另外三个接口都成对出现 `[云] → x` + `[云] ← code=0 …`，而 `getLatestConfig`
     *   **15 次调用 → 0 条 ←、0 条 ❌、0 条 ⚠** ⇒ 请求必失败，失败点在被吞掉的那个 try 里。
     *   ⇒ 「有电动尾门的车，闪灯不变成关后备箱」就是这么来的：
     *     能力永远判不出来 ⇒ `power_trunk` 恒缺 ⇒ 前端 `b.power_trunk === true` 恒假。
     *   现在：异常记一条（类型 + message，message 里带云端响应片段），并做 10 分钟失败退避。
     */
    // ★★★ 收敛：原 vehicleLocation()（与 gps() 逐字等价）已删除，统一走
    //   com.qinl.car.pub.VehicleLocation.fetch() —— 有账户复用本文件 gps()，无账户走 watch 兜底。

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
        //   `vinList` 字符串）整段来自服务端参考实现；但原厂注册表里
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
    /** 当前 vehModel 是否来自用户自定义别名(autoAlias)——用于顶栏有别名时隐藏年款(24款)。 */
    @Volatile private var vehModelIsAlias: Boolean = false
    /** ★ 3.26.191：云端车辆列表自带能源类型 energyType（实测：秦L DM-i="2"），
     *    0=纯电 / 1=燃油 / 2=混动。前端油量/油耗/布局全走这个字段，不再拿车型名猜。 */
    @Volatile private var vehEnergyType: String = ""
    @Volatile private var vehAt: Long = 0L
    @Volatile private var vehOk: Boolean = false
    /** 上次「空调开/关」判定链，用于日志去重（3.20.87）。 */
    @Volatile private var lastAcJudge: String = ""
    /** HVAC 字段清单是否已记过一次（3.20.89，只记一次，别刷屏）。 */
    @Volatile private var hvacKeysLogged: Boolean = false
    /** ★ 3.26.144：能源字段留痕（QL-011 燃油车油量不显示）—— 只记相关键，值变了才打一条。 */
    @Volatile private var lastEnergyTag: String = ""
    /** ★ 3.26.189：能源留痕的上次打印时刻 —— 加 10 分钟保底（与全量 dump 同款）：
     *  PLATE_0046 12-11 诊断包证明「只变化才打」会在长日志窗里滚没，oilPercent 真值整包查不到。 */
    @Volatile private var lastEnergyTagAt: Long = 0L
    /** ★ 3.22.11：座椅/方向盘原始值上一次的快照 —— 值变了才打日志，避免每轮刷屏。 */
    @Volatile private var lastSeatDump: String = ""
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
        // ★ 9-5（审查报告）：删「列表第一辆有 VIN 的车」兜底 —— 多车账号 VIN 匹配不上时，
        //   原来会把第一辆车的车牌/车型/品牌/能源类型串到本机落盘（跨进程持久化）。
        //   取不到就静默放弃（本函数契约本来就是「失败静默，不影响车况主链路」）。
        val pick = maps.firstOrNull { vinOf(it).equals(v, true) } ?: run {
            AppLog.add("[车辆信息] 车辆列表 ${maps.size} 条中无 VIN 匹配（本机 VIN 前6=${AppLog.maskId(v).take(6)}）→ 不落盘（防串车）")
            return
        }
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
        } catch (swE: Throwable) { AppLog.swallow("cloud.local:811", swE) }
        // ★ 3.14.171：云端对部分车会把生产型号代码塞进 modelName（`秦L (HA3HL HA3HK HA3HU)`），
        //   这里统一净化（见 cleanModelName），界面/日志/缓存一起干净。
        // ★ 车名显示优先级：用户在官方 App 自定义的别名(autoAlias，如「小灰灰」) 优先；
        //   取不到用车系字段 carSeries/outModelType（如「宋L DM-i」）；
        //   最后才回退官方 modelName（cleanModelName 净化掉 SA5H 之类生产代码）。
        //   实测：改车名落在 diLinkAutoInfoList[].autoAlias，modelName 始终为官方固定值。
        val aliasName = deep("autoAlias")
        val seriesName = deep("carSeries", "outModelType")
        val modelRaw = deep("modelName", "displayModelName", "vehicleName", "model", "model_name")
        vehModel = when {
            aliasName.isNotEmpty() -> cleanModelName(aliasName)
            seriesName.isNotEmpty() -> cleanModelName(seriesName)
            else -> cleanModelName(modelRaw)
        }
        // 顶栏口径：有自定义别名(小灰灰)时不显示 VIN 推算的年款(24款)——别名已是私人叫法，
        // 再挂官方年款多余；无别名时照旧显示年款。用 brief 字段传给 WebBridge，与显示解耦。
        vehModelIsAlias = aliasName.isNotEmpty()
        AppLog.add("[车名诊断] autoAlias=$aliasName carSeries=$seriesName modelName=$modelRaw → 显示=$vehModel isAlias=$vehModelIsAlias")
        // ★ 3.26.191（用户：「纯电混动燃油这三个车型拉云端肯定能拉到车型区分，你为什么要自己判断」）：
        //   云端车辆记录自带 energyType —— 实测秦L DM-i（插混）= "2"（0=纯电/1=燃油/2=混动）。
        //   前端油量/油耗/布局判定全部改走这个字段；这里取到就持久化 + 留痕。
        vehEnergyType = deep("energyType", "energy_type", "powerType", "enPowerType").trim()
        if (vehEnergyType.isNotEmpty()) try {
            // ★ 3.26.191（用户定案）：第一次登录取到后就锁定为默认值，以后一直用它；
            //   只有重新登录（clearSession）或扫码换车（saveKey 按 VIN 比对）才重取。
            //   这里记录「锁定值属于哪台车」—— 扫码时据此判断是不是换车了。
            CredentialManager.put("car_energy_type", vehEnergyType)
            CredentialManager.put("car_energy_vin", deep("vin", "vehicleVin", "autoVin").trim())
            AppLog.add("车辆能源类型=$vehEnergyType（0=纯电/1=燃油/2=混动）")
        } catch (swE: Throwable) { AppLog.swallow("cloud.local:984", swE) }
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
        // 品牌识别必须基于官方车型名(modelRaw)，不能用自定义别名(小灰灰)——否则识别不出品牌。
        val rawModelName = modelRaw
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

        // ★★★ 2026-12-07（用户「桌面组件车模型没加载」）：账号域车辆列表里就带车型图 URL，
        //   但 CarImageStore 的写入以前只有 watch 域/扫码两条路，账号登录主线从不写 ⇒ widget 永远空。
        //   ★★★ 2026-12-07 终版（用户「官方可以百分百匹配 / 按 117 解码代码分析」）：
        //   反编译 117 证实——官方车型图 100% 来自 watch 域 probeCarImage()，extract() 第一优先
        //   取 picMain 的数字 key "45"（服务端按车型+配色结构化下发，百分百准）；官方账号域
        //   BydLocal 里车型图逻辑为 0，从不写 diFansVehicleImg。故本账号域兜底路径严格对齐：
        //     · 只认 picMain["45"]/["0"] 与 picUrl/carImg 等实车图字段；
        //     · diFansVehicleImg（官方通用宣传图/蓝色唐）一律不写、递归全值兜底一律取消——
        //       宁可本次不写（保留正确旧图），也绝不再把蓝图当实车图覆盖进去（上一版「蓝色唐」根因）。
        //   pickImage 同时处理 String / Map / List / JSONArray / JSONObject，只认图片后缀，过滤 .zip。
        fun isImageUrl(u: String): Boolean {
            val low = u.trim().lowercase()
            if (!(low.startsWith("http://") || low.startsWith("https://") || low.startsWith("//"))) return false
            return low.contains(".png") || low.contains(".jpg") || low.contains(".jpeg") ||
                low.contains(".webp") || low.contains(".gif")
        }
        fun pickImage(node: Any?, depth: Int): String {
            if (node == null || depth < 0) return ""
            return when (node) {
                is String -> {
                    val s = node.trim()
                    if (isImageUrl(s)) com.qinl.car.pub.CarImageStore.normalize(s) else ""
                }
                is Map<*, *> -> {
                    // ★★★ 对齐官方 117：车型图只认「本账号实车图字段」，绝不碰 diFansVehicleImg。
                    //   diFansVehicleImg = 官方通用宣传图（dilink_admin/，所有同款一个样、与配色无关），
                    //   117 的 CarImageStore 从未把它当车型图；上一版把它当兜底写进去，正是「蓝色唐」的根因。
                    //   picMain 按 117 pickMain() 取数字 key "45"（无则 "0"）——服务端结构化下发，配色/角度百分百准。
                    val pm = node["picMain"] ?: node["pic_set"] ?: node["picSet"]
                    if (pm != null) {
                        when (pm) {
                            is Map<*, *> -> {
                                val r = pickImage(pm["45"], depth - 1).ifEmpty { pickImage(pm["0"], depth - 1) }
                                if (r.isNotEmpty()) return r
                            }
                            is org.json.JSONObject -> {
                                val r = pickImage(pm.opt("45"), depth - 1).ifEmpty { pickImage(pm.opt("0"), depth - 1) }
                                if (r.isNotEmpty()) return r
                            }
                            else -> { val r = pickImage(pm, depth - 1); if (r.isNotEmpty()) return r }
                        }
                    }
                    // 实车图字段：picUrl 数组第一张通常就是 45°
                    for (k in arrayOf("picUrl", "carImgUrl", "autoImg", "carImg", "vehicleImg", "imageUrl", "imgUrl")) {
                        val r = pickImage(node[k], depth - 1); if (r.isNotEmpty()) return r
                    }
                    // ★ 不再递归所有值、不再兜底 diFansVehicleImg：宁可这次不写（保留正确旧图），也不写错图。
                    ""
                }
                is Iterable<*> -> {
                    for (v in node) { val r = pickImage(v, depth - 1); if (r.isNotEmpty()) return r }; ""
                }
                is Array<*> -> {
                    for (v in node) { val r = pickImage(v, depth - 1); if (r.isNotEmpty()) return r }; ""
                }
                is org.json.JSONArray -> {
                    for (i in 0 until node.length()) { val r = pickImage(node.opt(i), depth - 1); if (r.isNotEmpty()) return r }; ""
                }
                is org.json.JSONObject -> {
                    val it = node.keys()
                    while (it.hasNext()) { val r = pickImage(node.opt(it.next()), depth - 1); if (r.isNotEmpty()) return r }; ""
                }
                else -> ""
            }
        }
        // ★★★ 2026-12-07 实测定案（用户「账号域肯定是有的，你尝试下」——用真 token 请求证实）：
        //   账号域车辆列表 getAllListByUserId 的**顶层**有个 `autoPicConfigResultList`（不在车辆记录里！），
        //   结构：autoPicConfigResultList[] { vin, configName, configDetailList[] { moduleId, moduleName, attachType, picUrl } }
        //   官方按「车型+外观色配置」下发整套实车图（45°/侧面/顶视/车辆状态 zip），picUrl 就是时光灰实车图，
        //   且 moduleId=1011 / moduleName="45°图" 精确标出 45°。这才是"官方百分百匹配"的真正数据源。
        //   之前 pickImage(pick) 只搜含 vin 的车辆记录（那里只有 diFansVehicleImg 蓝图），从没读过这个顶层字段 ⇒ 没图。
        fun pick45FromConfig(res: Any?, vin: String): String {
            if (res == null) return ""
            fun asMap(o: Any?) = o as? Map<*, *>
            fun asList(o: Any?): List<*>? = when (o) {
                is Iterable<*> -> o.toList()
                is Array<*> -> o.toList()
                is org.json.JSONArray -> (0 until o.length()).map { o.opt(it) }
                else -> null
            }
            // 递归找名为 autoPicConfigResultList 的字段
            fun findList(o: Any?, depth: Int): List<*>? {
                if (depth > 6 || o == null) return null
                val m = asMap(o) ?: return null
                m.forEach { (k, vv) ->
                    if (k?.toString() == "autoPicConfigResultList") {
                        val l = asList(vv); if (l != null && l.isNotEmpty()) return l
                    }
                }
                m.values.forEach { vv -> val l = findList(vv, depth + 1); if (l != null) return l }
                return null
            }
            val cfgList = findList(res, 0) ?: return ""
            // ① 优先 vin 精确匹配的那组配置
            val groups = cfgList.mapNotNull { asMap(it) }
            val mine = groups.filter { g ->
                val gv = g["vin"]?.toString().orEmpty()
                gv.isEmpty() || gv.equals(vin, true)   // 没带 vin 的也接受（兼容）
            }
            fun urlOf45(g: Map<*, *>): String {
                var firstImg = ""
                val details = asList(g["configDetailList"]) ?: return ""
                for (d in details) {
                    val dm = asMap(d) ?: continue
                    val url = dm["picUrl"]?.toString()?.trim().orEmpty()
                    if (!isImageUrl(url)) continue          // 过滤 .zip（车辆状态图）
                    val mid = dm["moduleId"]?.toString().orEmpty()
                    val mname = dm["moduleName"]?.toString().orEmpty()
                    if (mid == "1011" || mname.contains("45")) return com.qinl.car.pub.CarImageStore.normalize(url)
                    if (firstImg.isEmpty()) firstImg = com.qinl.car.pub.CarImageStore.normalize(url)
                }
                return firstImg   // 没有 45° 标记就退第一张实车图
            }
            for (g in mine) { val u = urlOf45(g); if (u.isNotEmpty()) return u }
            for (g in groups) { val u = urlOf45(g); if (u.isNotEmpty()) return u }
            return ""
        }
        // 账号域实车图优先级：autoPicConfigResultList 的 45°实车图 > 车辆记录里的 picMain/picUrl。
        val imgUrl = pick45FromConfig(res, v).ifEmpty { pickImage(pick, 8) }
        if (imgUrl.isNotEmpty()) {
            val fp = listOf(vehModel, vehPlate, v).filter { it.isNotEmpty() }.joinToString("|")
            try {
                com.qinl.car.pub.CarImageStore.persist(imgUrl, fp, true)  // force=true：从旧图换成实车图必须覆盖
                AppLog.add("[车型图] 账号域车辆列表命中(实车优先)：${imgUrl.take(90)}")
            } catch (t: Throwable) {
                AppLog.add("[车型图] 账号域持久化失败：${t.javaClass.simpleName}")
            }
        }
    }

    /** [BydCar.fetchRealtime] 的返回可能是 `{"raw": {...}}` 包装，取里面那层判定 */
    private fun readyOf(raw: Map<String, Any?>?): Boolean {
        val inner = (raw?.get("raw") as? Map<*, *>) ?: raw
        return BydCar.isReadyRaw(inner)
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

    /** 云端车辆定位（见 [BydCar.fetchGps]）。失败原样上抛 —— 车库无卫星（6051）是暂态，不落盘停用。 */
    suspend fun gps(): Map<String, Any?> = withSession { cfg, s ->
        BydCar.fetchGps(http, cfg, s, vin())
    }

    /** 诊断里"关键字段优先"的那几个（其余字段排除掉它们再打印） */
    private val KEY_FIELDS = setOf(
        "powerGear", "pwr", "engineStatus", "onlineStatus", "onlineState",
        "speed", "elecPercent", "oilPercent", "totalMileage", "evEndurance",
        "enduranceMileage", "chargeState", "time"
    )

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
     * 不是服务端那个 snake_case 模型；空调那份（`getStatusNow`）同理。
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
        //   判据本身已在 3.14.94 定案（见下方 `engine_on`，依据协议枚举
        //   `PowerGear{OFF=1, ON=3}`）。这三行核对的意义是**持续复核** ——
        //   哪一天云端补了 `vehicleState` / 胎压温度字段，一眼就能看见，不必再靠推断。
        //   （教训来自另一参考的 `"1"=已启动/"2"=已熄火` 映射：它实测从来不给 2，
        //     与协议枚举直接冲突 —— 只盯一份来源就容易信错，要交叉验证。）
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
        //   报文里这是两套完全独立的键（权威来源：服务端字段模型 realtime 段）：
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
        // ★★★ 3.16.31（2026-10-17，PLATE_0007 02:00:00:00:00:07 实机日志铁证）：
        //   **空壳车况必须标记为 stale，绝不能拿去判「已达成」。**
        //   实证（同一次自动锁车，相隔 2 秒的两份报文）：
        //     · EP_REALTIME_REQUEST 的响应 → 114 字段、onlineStatus=-1、time=0、elecPercent=0、
        //       四窗全 0、powerGear=0  ⇒ 这是"受理回执 + 占位"，不是车况；
        //     · 随后的 EP_REALTIME_RESULT → 118 字段、onlineStatus=1、time=1792240587、
        //       elecPercent=82、leftFrontWindow=2（真开着）。
        //   旧逻辑拿第一份去判 `windows_open_n==0` ⇒ 「关车窗⊘已达成」→ 跳过下发 ⇒
        //   用户看到「锁上了、窗没关」。熄火候选（air_on）同理中招。
        //   判据取两条同时成立才算空壳（单条异常字段不足以定罪）：
        //     ① onlineStatus == -1（明确"未在线/无数据"）；或
        //     ② time 字段存在且为 0，且 电量/续航 全为 0（三重全零 = 占位报文）。
        val onlineNow = when (val os = r["onlineStatus"]) {
            is Number -> os.toInt()
            is String -> os.trim().toIntOrNull()
            else -> null
        }
        val staleShell = onlineNow == -1 ||
            (r.containsKey("time") && rawNum("time") == 0.0 &&
                rawNum("elecPercent") == 0.0 && rawNum("enduranceMileage") == 0.0)
        out["stale"] = staleShell
        out["battery"] = rawNum("elecPercent")
        out["ev_range"] = rawNum("evEndurance", "enduranceMileage")
        /* ★★★ 3.26.144（QL-20261206-011 宋Pro 燃油「油量电量续航不显示」）：
           燃油两格被前端 `isPureEv` 藏掉了 —— 判据是「油量/燃油续航/HEV 里程 没有任何一项 > 0」，
           而燃油车云端回的是 `elecPercent=0 / enduranceMileage=0`，油量字段若缺失或为哨兵值
           ⇒ 三项全不 >0 ⇒ 被判成纯电 ⇒ 油量格隐藏，只剩「电量 0% / 纯电续航 0km」。

           这里补两件事：
           ① 官方模型语义：`oil_percent / oil_endurance` 的 **-1 = 该车没有这项数据**（不是 -1% 油），
              归一成 null，别让 -1 一路传到界面变「--」还占着"有油量"的位。
           ② 给出 `oil_known` = 云端报文里到底有没有这两个键 —— 前端用它区分
              「燃油车但这次没上报」和「纯电车根本没有这项」，不再靠 >0 猜。 */
        out["fuel"] = rawNum("oilPercent")?.takeIf { it >= 0 }
        out["fuel_range"] = rawNum("oilEndurance")?.takeIf { it >= 0 }
        out["oil_known"] = r.containsKey("oilPercent") || r.containsKey("oilEndurance")
        /* ★ 3.26.144：能源字段留痕。诊断包的「全量」一行在 ~1020 字处会被截断，
           燃油车的 oilPercent 按字母序正好落在截断之外 ⇒ 出问题只能猜。
           这里只摘与电量/油量/续航有关的键，变化时打一条，下一次诊断能直接看到原值。 */
        run {
            val tag = listOf(
                "elecPercent", "evEndurance", "enduranceMileage",
                "oilPercent", "oilEndurance", "hevMileage", "totalMileage"
            ).joinToString(" ") { k -> "$k=${r[k] ?: "缺失"}" }
            /* ★ 3.26.189：变化才打 → 变化才打 + 10 分钟保底。
               只变化才打时，轮次长期不变（比如油量恒 -1）⇒ 长日志窗里一行都看不到，
               诊断包里「云端到底给没给油量」永远悬案（PLATE_0046 12-11 实证）。 */
            if (tag != lastEnergyTag ||
                System.currentTimeMillis() - lastEnergyTagAt >= FULL_DUMP_INTERVAL_MS) {
                lastEnergyTag = tag
                lastEnergyTagAt = System.currentTimeMillis()
                AppLog.add("车况能源字段：$tag")
            }
        }
        out["mileage"] = rawNum("totalMileage")
        // ★★★ 3.16.34（用户 2026-10-18 报「里程问题依旧错误，改了好几次了」）：
        //   实锤：PLATE_0025 云端原始报文 `hevMileage=114754 > totalMileage=45190` ——
        //   **比亚迪云端自己把混动里程发成脏数据**（比总里程还大，物理不可能）。
        //   前端「纯电 = 总 − 混动」如实计算 ⇒ 显示 −69508。App 不造数，但也不该把
        //   云端的脏数据原样摆到界面上。兜底：**混动 > 总里程 ⇒ 判为云端脏值，丢弃**：
        //   混动卡显示 "--"、纯电跟着显示 "--"，绝不显示负数。
        //   ⚠ 不做"用总里程顶替"之类的猜数 —— 没有可靠数据源时如实显示无数据。
        out["hev_mileage"] = rawNum("hevMileage")?.let { hev ->
            val total = rawNum("totalMileage")
            if (total != null && hev > total) null else hev
        }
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
        //   实证：同一天另一台车（宋Pro DM-i）的 117 字段全量 dump 里
        //         leftFrontWindow/rightFrontWindow/leftRearWindow/rightRearWindow **全是 1（已关）**
        //         ⇒ 字段名没错、编码没错（1 = 已关），错的只是"缺字段时的兜底"。
        //
        //   windows_known = 车机**真的上报了**几扇（0~4）。=0 ⇒ 前端显示 "--"，绝不硬报。
        //   前端对没有这个字段的旧版原生做兼容（回退到 wins.length），所以是纯加法、不会倒退。
        // ★★★ 3.15.59（用户 2026-10-11，车「秦L」实测）：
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
        //   窗口编码（协议 WindowState）：**1 = 关 / 2 = 开 / -1 = 关**；唯 2 算开；null / 0 仍按"未上报"。
        //   ⚠ 其他参考把 0 记作"全开"，但协议未定义 0、实测 0 仅个位数（疑噪声），**不采信**。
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
        // ★★★ 3.24.35：**逐门开合**（卡片自绘车模四门描边用）。
        //   顺序与 openKeys 一致 = 左前 / 右前 / 左后 / 右后；语义 0=关(false) / 1=开(true) /
        //   -1 或缺失 = 未上报(null)。与 door_open_n 同一条数据源，绝不把"没上报"渲染成"关着"。
        out["doors_open"] = org.json.JSONArray(
            openKeys.map { rawInt(it)?.takeIf { v -> v == 0 || v == 1 }?.let { v -> v == 1 } }
        )
        /* ★ 3.26.91：**不再把「车没报」写成 false**。
           旧写法 `rawInt("trunkLid") == 1`：车不报该字段时 rawInt 返回 null，
           `null == 1` 得 false ⇒ 云端永远说「后备箱已关」⇒
             ① 布防的 trunkOpen 永远不是 null，看似放行，实则后备箱真开着也会去锁（被车机拒）；
             ② 界面 / 卡片把未上报显示成「已关闭」。
           改成 null 透传（与 doors_open / skylight 同一个口径）：
           没标定也没有云端字段 ⇒ CarStateGate.trunkEverKnown()=false ⇒ 该维度不参与布防放行，
           而不是用一个假值掺和判断。 */
        out["trunk_open"] = rawInt("trunkLid")?.let { it == 1 }
        /* ★★★ 3.26.146：**前备箱**（forehold）—— 云端实时车况里本来就有这个字段，
           65 份诊断包的「全量#1」都能看到 `forehold=0`，只是我们一直没解析。
           语义与 trunkLid 同一个枚举（DoorOpenState）：-1 未知 / 0 关 / 1 开。
           口径照 trunk_open：没上报给 null，不写成 false（否则卡片会把"没报"画成"已关"）。 */
        out["frunk_open"] = rawInt("forehold")?.let { it == 1 }
        out["skylight"] = rawInt("skylight")?.takeIf { it == 1 || it == 2 }?.let { it == 1 }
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
        //
        // ★★★ 3.16.29（用户 2026-10-17「桌面卡片充电状态不对，一直显示已插枪」）**修正 15 的语义**：
        //   多台公版车几十天真实分布：chargeState=15 出现 1629 次（95%+ 的时间），
        //   而真插枪信号 chargeGunConnectStatus=1 只有 219 次 —— 车不可能 95% 时间插着枪。
        //   ⇒ **15 是「充电系统空闲/未充电」的常态值，不是"已插枪"**（海外社区 byd_charge_logger
        //     也实证 chargeState==15 = connected but not charging 仅在插枪时短暂出现，且他们的
        //     15 是少数；国内云的 15 是常态空闲值，两者不可混用）。
        //   新判定：charging 只认 ==1；「已插枪未充」只信 chargeGunConnectStatus==1；
        //   15 与 0 一样归为「未充电」；2/9/5 等少见值维持 unknown（widget 显示能耗，不冒充插枪）。
        val chargeStateRaw = rawInt("chargeState")
        val gunConnected = rawInt("chargeGunConnectStatus") == 1
        val chargePhase = when {
            chargeStateRaw == 1 -> "charging"
            gunConnected -> "gun"
            chargeStateRaw == 0 || chargeStateRaw == 15 -> "off"
            else -> "unknown"
        }
        out["charging"] = chargeStateRaw == 1
        out["charge_phase"] = chargePhase
        out["charge_gun"] = if (chargeStateRaw == null && rawInt("chargeGunConnectStatus") == null) null else gunConnected
        out["charge_state_raw"] = chargeStateRaw
        // ★ 3.26.209（QL-20261212-007/008）：充电功率的真字段是 chargingPower（整数 kW，
        //   云端实测 8 台车只有 0/1/2/3/17 —— 2.8 在云端就已经取整成 3，App 侧拿不到小数）。
        //   旧读 rate：充电中恒为垃圾值（实测 -3/-999），通知要么不显示功率、要么显示错数。
        //   chargingPower 缺字段的车回退 rate（充电中同样是垃圾值，被 >=0 闸挡住，行为同旧）。
        val rateRaw = rawInt("chargingPower") ?: rawInt("rate")
        out["charge_rate"] = if (chargePhase == "charging" && rateRaw != null && rateRaw >= 0) rateRaw else null
        out["charge_tip"] = (r["smallUiSmartChargeTips"] as? String) ?: ""
        out["charge_left_min"] = leftMin
        out["speed"] = rawNum("speed")
        // ★★★ 3.14.94（2026-10-02）**定案修正**：`powerGear >= 1` 是错的 —— 它把
        //   「1 = 已熄火（OFF）」也判成了「已启动」，这正是用户「车熄火却显示已启动」的根因。
        //
        //   权威依据（服务端字段模型 realtime 段）：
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
        //   注：另一参考那套「1=已启动 / 2=已熄火」**不适用本车**
        //       —— 实测从来不给 2，且与协议枚举直接冲突，不作为依据。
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
        /* ★★★ 3.26.95（工单「锁车为什么失败 日志没显示 也没警报」·PLATE_0001 13:08~13:10）：
           **车机连接态必须原样透传。** connectState=-1 = TBOX 离线，此时云端那份
           `leftFrontDoor/rightFrontDoor/...` 是**最后一次上报的冻结快照**，门位不会更新。
           现场：connectState 连续 -1，报文却写「2 扇开着」；车况门控据此把锁车拦了 30 秒 ×
           15 轮（13:08:55~13:10:47 两次），用户门早就关了，App 自己把锁车锁死。
           以前这个字段代码里零引用、只在全量 dump 里露过脸 —— 判据一直缺这一维。
           写成 null 表示「这车型/这份报文没报」，绝不能把"没报"当"在线"。 */
        out["connect_state"] = rawInt("connectState")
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
        // ★★★ 3.20.89：判据全部收回到 **HVAC 子树**，并改用协议模型里的真实字段名。
        //   依据 HVAC 协议模型：
        //     · `status`               HvacOverallStatus      **ON=1 / OFF=2** ← 空调总开关（库函数 is_ac_on 读它）
        //     · `air_conditioning_mode` AirConditioningMode   **OFF=0 / AUTO=1 / MANUAL=2**
        //     · `wind_position`        HvacWindPosition       **OFF=0 / POSITION_1..7** ← 风量档位（0=没吹）
        //     · `ac_switch`            AcSwitch              枚举只定义 UNKNOWN=-1（语义不明，只作末位兜底）
        //   两个致命坑（都是这次"空调关着却显示开"的嫌疑）：
        //   ① 官方 `HvacStatus._unwrap_status_now()` 明写：**真正 HVAC 数据在 `statusNow` 子树里**。
        //      顶层若还有 `status`，那是**业务状态码（1=成功）** —— 拿它判空调必然恒「开」。
        //      ⇒ 只在「确认含 HVAC 专属字段」的节点里取 status。
        //   ② `firstWind` 是**控制指令**里的设定风量（关空调后仍保留上次档位），不是状态；
        //      状态侧要用 `wind_position`（OFF=0）。
        //   ③ `air_run_state` 官方语义是 AirCirculationMode（内外循环），**永远不参与开关判定**。
        //   ★ 3.26.144 追加 ④：`mode` / `wind_position` 也是**设定值**，关空调后仍保留上次档位
        //       ⇒ 一律不准当运行态判据（详见下方 air_on 判定处的实测统计）。
        val hvacNode: Map<*, *>? = when {
            hvac == null -> null
            hvac["statusNow"] is Map<*, *> -> hvac["statusNow"] as Map<*, *>
            hvac["raw"] is Map<*, *> -> hvac["raw"] as Map<*, *>
            else -> hvac
        }
        val hvacMarkKeys = listOf(
            "wind_position", "windPosition", "ac_switch", "acSwitch",
            "air_conditioning_mode", "airConditioningMode", "cycle_choice", "cycleChoice",
            "main_setting_temp", "mainSettingTemp", "temp_in_car", "tempInCar",
        )
        val nodeHasHvac = hvacNode != null && hvacMarkKeys.any { hvacNode.containsKey(it) }
        fun nodeNum(vararg ks: String): Double? {
            if (hvacNode == null) return null
            for (k in ks) {
                val v = hvacNode[k] ?: continue
                val d = when (v) { is Number -> v.toDouble(); is String -> v.trim().toDoubleOrNull(); else -> null }
                if (d != null && d.isFinite()) return d
            }
            return null
        }
        /** HVAC 子树优先，取不到再回落到顶层 hvac（兼容两种返回层级）。 */
        fun acNum(vararg ks: String): Double? = nodeNum(*ks) ?: hvacNum(*ks)

        val hStatus = if (nodeHasHvac) nodeNum("status") else null
        val hMode = nodeNum("air_conditioning_mode", "airConditioningMode")
        val hWindPos = nodeNum("wind_position", "windPosition")
        val hAcSw = nodeNum("ac_switch", "acSwitch")
        /* ★★★ 3.26.144（QL-20261206 车辆没启动显示运行中 / diag 20261206-201902）：
           **只有 `status` 能判空调开关，其余字段一律不许当判据。**

           依据（同一份诊断包里 20:05:31 / 20:12:53 / 20:15:01 三条判定）：
             · 车熄火停在楼下，云端仍回 `status=0.0 mode=1.0 windPos=0.0 acSwitch=1.0`
               ⇒ 旧链落到 `mode>=1` 那一档，判成 `air_on=true`，首页写「运行中」。
             · 全量统计（历史 130+ 条判定）：`status=2.0 mode=1.0` 出现 56 次、
               `status=2.0 mode=0.0 windPos=4.0` 出现 2 次 —— **车已关空调时 mode / windPos
               仍保留上次的档位**（它们是"设定值"，不是"运行态"）。
             · 官方库 `HvacStatus.is_ac_on` 也只认 `status == ON(1)`，多出来的兜底是我们自己加的。

           ⇒ status=1 开 / status=2 关 / 其它（0、-1、缺失）= **未上报，给 null**。
             界面照旧写「状态未上报」，绝不拿设定值冒充运行态。 */
        out["air_on"] = when {
            hStatus == 1.0 -> true
            hStatus == 2.0 -> false
            else -> null
        }
        // 判定链留痕（结论变化才记一条）+ 首次把 HVAC 键名摊开 —— 再不对就不用猜了，直接看日志。
        run {
            val tag = "status=$hStatus mode=$hMode windPos=$hWindPos acSwitch=$hAcSw hasHvac=$nodeHasHvac → air_on=${out["air_on"]}"
            if (tag != lastAcJudge) {
                lastAcJudge = tag
                AppLog.add("空调判定：$tag")
                if (hvacNode != null && !hvacKeysLogged) {
                    hvacKeysLogged = true
                    AppLog.add("空调字段清单（${hvacNode.size} 项）：" + hvacNode.keys.joinToString(","))
                }
            }
        }
        out["in_car_temp"] = saneTemp(acNum("temp_in_car", "tempInCar", "tempInCarAccuracy"))
        out["out_car_temp"] = saneTemp(acNum("temp_out_car", "tempOutCar", "tempOutCarAccuracy"))
        out["ac_set_temp"] = saneTemp(acNum("main_setting_temp_new", "mainSettingTempNew",
            "main_setting_temp", "mainSettingTemp", "tempMainSettingTempAccuracy"))
        out["ac_wind_pos"] = acNum("wind_position", "windPosition")
        out["ac_cycle"] = acNum("cycle_choice", "cycleChoice")
        out["ac_front_defrost"] = acNum("front_defrost_status", "frontDefrostStatus")
        // 风量档（1-7）显示值；0 / 越界 / null 都不当档位显示（判定已在上面 air_on 用 wind_position）
        out["ac_wind"] = hWindPos?.takeIf { it >= 1.0 && it <= 7.0 }

        /* ★★★ 3.22.04（用户「加热档位不可靠 应该是代码问题」）：
           把座椅 / 方向盘**回读值**带出来。命令侧与状态侧的方向是相反的
           （命令 1=高 2=低 3=关；状态 1=关 2=低 3=高），所以只要能看到这三个数，
           就能一眼判断"我发了高档、车上到底是高档还是关了"——不用再靠体感猜。
           取不到就不给这个键（界面/日志按"未上报"处理，不编造）。 */
        out["seat_heat"] = acNum("main_seat_heat_state", "mainSeatHeatState")
        out["seat_vent"] = acNum("main_seat_ventilation_state", "mainSeatVentilationState")
        out["sw_heat"] = acNum("steering_wheel_heat_state", "steeringWheelHeatState")

        /* ★★★ 3.22.11（2026-11-11 用户「座椅通风不支持的，为什么不写：没有此功能 方向盘不支持的写了」）：
           **主驾座椅的"当前档位"在云端根本不存在。**
           证据：diag-20261105-135445 的「空调字段清单（66 项）」里，座椅相关只有
             mainSeatType / copilotSeatType / lrSeatType / rrSeatType          ← 四个**能力类型**
             lrSeatHeatState / rrSeatHeatState                                ← 只有**后排**有状态
             lrSeatVentilationState / rrSeatVentilationState
             lr/rrThreeRowSeatHeatState / ...VentilationState（三排）
             steeringWheelHeatState                                            ← 方向盘有状态
           逐项核对：**没有** mainSeatHeatState、也没有 mainSeatVentilationState（协议字段表里
           这两个字符串出现 0 次，只有 getMainSeatHeatType / getMainSeatVentilationType 这类
           取"能力"的方法）。⇒ 上面那两行 `acNum("main_seat_heat_state", …)` 永远取不到值，
           主驾座椅加热/通风的档位**任何 App 都读不回来**（原厂也只能靠"我刚发了什么"回显）。

           能读的只有「支不支持」：`mainSeatType`。所以这里把它单独带出去，
           界面据此区分「该车没有这个功能」和「有功能但车机不报当前档位」——
           前者写「无此功能」，后者写「未上报」，不再一律显示 "--"。
           ⚠ `mainSeatType` 的**具体编码**还没定（0=无？位图？），代码里只按
             「存在且 > 0 ⇒ 这台车有主驾座椅模块」这一条最保守的判据用，不猜档位语义。 */
        out["seat_type"] = acNum("mainSeatType")
        out["copilot_seat_type"] = acNum("copilotSeatType")

        /* 座椅/方向盘原始值一次性摊开（值变化才打一条）—— 下一份诊断就能把
           mainSeatType 的编码、以及后排状态到底有没有值定死，不用再猜。 */
        run {
            val dump = listOf(
                "mainSeatType" to "mainSeatType",
                "copilotSeatType" to "copilotSeatType",
                "lrSeatType" to "lrSeatType",
                "rrSeatType" to "rrSeatType",
                "lrSeatHeatState" to "lrSeatHeatState",
                "rrSeatHeatState" to "rrSeatHeatState",
                "lrSeatVentilationState" to "lrSeatVentilationState",
                "rrSeatVentilationState" to "rrSeatVentilationState",
                "steeringWheelHeatState" to "steeringWheelHeatState"
            ).joinToString("｜") { (k, _) ->
                k + "=" + (acNum(k)?.let { if (it == Math.floor(it)) it.toInt().toString() else it.toString() }
                    ?: "无此字段")
            }
            if (dump != lastSeatDump) {
                lastSeatDump = dump
                AppLog.add("座椅/方向盘原始值：$dump")
            }
        }

        // ★★★ 3.21.83（用户 2026-11-09）：「首先要确认车辆支不支持这些功能 不支持的显示灰色不可选」。
        //   座椅加热 / 座椅通风 / 方向盘加热 **没有**能力位可查（functionNo 表里没有已知对应码，
        //   硬猜会把不支持的车点亮成可用）。这里用最保守、可自证的判据：
        //   **云端车况里是否真的带回了座椅/方向盘相关的状态字段**。
        //     有 ⇒ 这台车有该模块，界面可点；
        //     没有 ⇒ 整块置灰，文案写「车辆未上报」（不编造"支持"）。
        //   `seatbelt`（安全带）不算 —— 它跟座椅加热不是一回事。
        val seatKeyNames = (r.keys.map { it.toString() } +
            (hvac?.keys?.map { it.toString() } ?: emptyList()))
            .filter { k ->
                val l = k.lowercase().replace("_", "")
                (l.contains("seat") && !l.contains("seatbelt")) ||
                    l.contains("chair") || l.contains("steering")
            }
        out["seat_cap"] = seatKeyNames.isNotEmpty()

        // 车牌 / 车型：车况接口不给 —— 来自「车辆列表」的 autoPlate / modelName（见 refreshVehicleInfo）。
        //   取不到才退回本机手填值（老版本可能在设置页填过）。两者都没有就 null（界面显示"——"）。
        out["plate"] = vehPlate.ifBlank { CredentialManager.get("car_plate").trim() }.ifEmpty { null }
        out["model"] = cleanModelName(vehModel.ifBlank { CredentialManager.get("car_model").trim() }).ifEmpty { null }
        // 车名是否来自自定义别名(autoAlias)：顶栏据此决定要不要显示 VIN 年款(24款)。
        out["model_is_alias"] = vehModelIsAlias
        // ★ 3.26.191：能源类型透传给前端（0=纯电/1=燃油/2=混动）—— 油量兜底/能耗视图/布局三链统一判据。
        out["energyType"] = vehEnergyType.ifBlank { CredentialManager.get("car_energy_type").trim() }.ifEmpty { null }
        // ★ 本次取数时间（界面"刷新于 HH:MM:SS"靠它，每次刷新都不同）
        out["fetch_ts"] = System.currentTimeMillis()
        return out
    }



    // ── 控车 ───────────────────────────────────────────────────────────

    /**
     * 下发一条控车指令。
     * @param name 动作名（与 [BydCar.CMDS] 一致：lock / unlock / ac_on / windows / off …）
     * @param args 界面传来的参数（temp / min / wind / bookingTime / cycle），键名沿用旧服务器那套
     */
    suspend fun command(name: String, args: Map<String, String>): Map<String, Any?> =
        withSession { cfg, s ->
            /* ★★★ 3.26.187（用户 2026-12-10 晚定案，一句原话：「把云端所有发送熄火的指令
               换成关空调的指令，就这么简单的个事情」）：**off 一律发 CLOSEAIR（关空调），
               任何分支都不再发 REMOTEPOWER**。
               181 版还有个尾巴：空调判关 / 判不出时照发 REMOTEPOWER（兜底）——晚间 diag
               证明这个兜底发出去车端也不执行（未锁+人在车内必拒），且用户根本不要兜底，
               要的就是「熄火指令=关空调指令」一条道走到黑。
               机制依据（3.15.112 扫码域同款定案）：比亚迪远程会话里关空调=结束会话=
               车端自动下电。空调没开时发 CLOSEAIR 受理无害（幂等），车况复核会如实报。
               返回 Map 带 `_off_mode = "closeair"`（CloudCmdQueue 透传给 CloudAckConfirm，
               复核只认 air_on，不拿「发动机还开」误报熄火失败）。 */
            if (name == "off") {
                AppLog.add("控车 off → 发关空调（CLOSEAIR）；远程会话中关空调=车端自动下电，不再发下电指令")
                val r = BydCar.sendCommand(
                    http = http,
                    config = cfg,
                    session = s,
                    vin = vin(),
                    name = "ac_off",
                    options = BydCar.CommandOptions(),
                )
                return@withSession LinkedHashMap(r).apply { put("_off_mode", "closeair") }
            }
            val r = BydCar.sendCommand(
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
                    // ★★★ 3.21.83：风量 / 预约单号 / 预约模式 / 座椅
                    windLevel = args["windLevel"]?.trim()?.takeIf { it.isNotEmpty() }?.toIntOrNull()
                        ?: args["wind_level"]?.trim()?.takeIf { it.isNotEmpty() }?.toIntOrNull(),
                    bookingId = args["bookingId"]?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull()
                        ?: args["booking_id"]?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull(),
                    bookingMode = args["bookingMode"]?.trim()?.takeIf { it.isNotEmpty() }?.toIntOrNull()
                        ?: args["booking_mode"]?.trim()?.takeIf { it.isNotEmpty() }?.toIntOrNull()
                        ?: 1,
                    seat = args.takeIf { it["chairType"] != null || it["heat"] != null || it["vent"] != null }
                        ?.let { a ->
                            BydCar.SeatOptions(
                                chairType = a["chairType"],
                                mainHeat = a["heat"]?.toIntOrNull(),
                                mainVent = a["vent"]?.toIntOrNull(),
                                copilotHeat = a["copilotHeat"]?.toIntOrNull(),
                                copilotVent = a["copilotVent"]?.toIntOrNull(),
                                lrHeat = a["lrHeat"]?.toIntOrNull(),
                                lrVent = a["lrVent"]?.toIntOrNull(),
                                rrHeat = a["rrHeat"]?.toIntOrNull(),
                                rrVent = a["rrVent"]?.toIntOrNull(),
                                swHeat = a["swHeat"]?.toIntOrNull(),
                                /* ★ 3.26.204：remoteMode 按意图透传（开加热=1 / 其余=0，DriveLink 实证）。 */
                                remoteMode = a["remoteMode"]?.toIntOrNull(),
                            )
                        },
                ),
            )
            return@withSession r
        }

    // ════════════════ ★★★ 3.24.36：智能充电 / 预约充电（账户域封装）══════════════════
    //   端点 / 参数 / 轮询见 BydCar.saveChargingSchedule 注释（海外域同源协议）。
    //   ⚠ 仅账户域可用（需账号密码）；扫码会话域无此端点 —— 调用方如实报错即可。

    /**
     * 保存预约充电计划。
     * @param startHm "HH:MM"
     * @param endHm "HH:MM" 或 "full"（窗口内充到满）
     * @param chargeWay "s" 单次 / "e" 每天 / "0,1,2,…" 周索引（0=周一）
     */
    suspend fun saveChargingSchedule(
        startHm: String, endHm: String, chargeWay: String, enabled: Boolean,
    ): Map<String, Any?> = withSession { cfg, s ->
        BydCar.saveChargingSchedule(http, cfg, s, vin(), startHm, endHm, chargeWay, enabled)
    }

    /** 读预约充电计划 + 实时充电状态（homePage 原始响应）。 */
    suspend fun chargingHome(): Map<String, Any?> = withSession { cfg, s ->
        BydCar.chargingHome(http, cfg, s, vin())
    }

    /** ★ 3.24.51：预约列表 + 是否允许设置（rc/getBookingList，见 BydCar.bookingList）。 */
    suspend fun bookingList(): Map<String, Any?> = withSession { cfg, s ->
        BydCar.bookingList(http, cfg, s, vin())
    }

}

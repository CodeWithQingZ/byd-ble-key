package com.qinl.car.pub

import android.content.Context
import com.qinl.car.pub.wui.BleRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ★★★ 3.24.82（用户 2026-11-21）——**WiFi 补锁**。
 *
 * ══ 需求来源 ══
 *   抖音评论原话：「希望增加一个连上 wifi 之后，如果还没锁车且已熄火就补锁车的功能，
 *   这样可以在锁车失败回家或者到公司之后马上补上锁车」。
 *   用户定案：「看用户在 WiFi 停扫界面配置的什么就用什么。他要是选任意 WiFi，就用任意 WiFi。
 *   他要是选特定 WiFi，就用特定 WiFi。放到锁车卡片里面。」
 *
 * ══ 它能救什么 / 救不了什么（别把它当万能兜底）══
 *   ✅ 指令压根没发出去（没网 / 蓝牙断 / 服务被杀 / 判定没跑到）；
 *   ✅ 指令发了但车机没执行（车机休眠、被风控丢弃）；
 *   ❌ 门/后备箱没关好 —— 车根本锁不上，这里只能报警，不能硬锁；
 *   ❌ 地库没信号 —— 连 WiFi 都连不上，触发不了。
 *
 * ══ 为什么必须"先查再补"而不是无脑补 ══
 *   连上 WiFi 时人已经离开车了，手机不知道车况。无脑发锁车指令会：
 *     · 车本来就锁着 → 白发一条（云端指令有成本，还会进风控队列）；
 *     · 车门开着 → 车拒锁并鸣笛，用户在家莫名其妙听到车叫；
 *     · 车还上电 → 锁了也会被下次上电解开，等于没做。
 *   ⇒ 一律先拉一份云端车况，按「锁位 / 熄火 / 门箱」三分支处理。
 *
 * ══ 触发口径 ══
 *   唯一触发点：`QinlApp` 的 WiFi `NetworkCallback.onAvailable`（同一处已经在做「WiFi 停扫」校准）。
 *   **匹配口径完全复用「WiFi 停扫」的配置**：
 *     · 那边勾了「任意 WiFi」（[BleRuntime.bgWifiAny]）→ 连上任何真 WiFi 都算；
 *        热点由 [BleRuntime.wifiLink] 统一排除（接口名 / DNS / 默认路由三条判据）；
 *     · 否则逐条比「WiFi 停扫」里的场景 SSID（[BleRuntime.wifiSceneMatch]，精确 + 频段后缀）。
 *   不在配置里 ⇒ 一次云端请求都不发。
 *
 * ══ 保险（缺一条就会变成"乱锁车"）══
 *   ① 人在车内（信标）或「临时下车」窗口内 → 不动；
 *   ② 蓝牙还连着车机（车就在旁边）→ 不动，交给「离开自动锁车」；
 *   ③ 云端不可用 → 如实记一行，不猜；
 *   ④ 熄火 / 锁位 / 门 / 箱 任一判不出 → **不补**（判不出不等于没锁）；
 *   ⑤ 同一轮 10 分钟内只补一次（WiFi 掉线重连很常见，不能每次都发指令）；
 *   ⑥ 门/箱明确开着 → 只报警，不补（此时补也锁不上）。
 *
 * ⚠ 本类**不做**二次复核：锁没锁上由 `CarActionRunner` → `CmdLogStore` / `ActionFeedback`
 *   既有链路记账与通知，这里再加一层轮询只会把云端请求翻倍。
 */
object WifiRelock {

    private const val TAG = "WiFi补锁"

    /** 实际补过锁 / 报过警之后，这么久之内不再重复（持久化，进程重建也记得）。 */
    private const val COOLDOWN_MS = 10 * 60 * 1000L

    /** 只防抖、不落盘：同一进程里两次触发的最小间隔（WiFi 抖动重连用）。 */
    private const val REENTRY_GAP_MS = 90 * 1000L

    /** 拉车况的硬上限。`BydLocal.brief` 最坏 20 秒+，到点按"取不到"处理，不干等。 */
    private const val BRIEF_TIMEOUT_MS = 25_000L

    private val KEY_LAST_ACT_AT = "wifi_relock_last_at"

    /** ★ 3.26.04：停采补判的「尝试」时刻（与 [KEY_LAST_ACT_AT] 的「已处理」分开 ——
     *  查不到云端时不写 ACT，否则一次失败就把后面 10 分钟都锁死）。 */
    private val KEY_LAST_TRY_AT = "wifi_relock_last_try"

    /** 停采补判的尝试冷却：停采复核 2 分钟一次，这里压到 5 分钟一次。 */
    private const val TRY_GAP_MS = 5 * 60 * 1000L

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile private var busy = false

    @Volatile private var lastTryAt = 0L

    // ────────────────────────── 开关 ──────────────────────────

    fun on(ctx: Context): Boolean = BleRuntime.wifiRelockOn(ctx)

    fun setOn(ctx: Context, v: Boolean) {
        BleRuntime.setWifiRelockOn(ctx, v)
        AppLog.add("$TAG：开关 → ${if (v) "开（连上配置里的 WiFi 后查一次车况，没锁且已熄火就补锁）" else "关"}")
    }

    // ────────────────────────── 触发 ──────────────────────────

    /**
     * WiFi 连上了 —— 由 `QinlApp` 的 `onAvailable` 调用（**主线程**，内部自己切 IO）。
     *
     * ⚠ 注册 NetworkCallback 时系统会立刻对**已存在的** WiFi 网络补发一次 onAvailable，
     *   所以"进程被拉起来时 WiFi 已经连着"这条路径也会走到这里 —— 这是想要的行为
     *   （否则进程被杀期间连上的 WiFi 永远等不到触发）。
     */
    fun onWifiAvailable(ctx: Context) {
        val app = ctx.applicationContext
        if (!on(app)) return
        if (busy) return

        val now = System.currentTimeMillis()
        if (now - lastTryAt < REENTRY_GAP_MS) return

        // ① 现在的 WiFi 链路（热点已被 wifiLink 内部排除）
        val link = try {
            BleRuntime.wifiLink(app)
        } catch (_: Throwable) {
            null
        }
        if (link == null) return

        // ② 与「WiFi 停扫」同一套配置口径
        val ssid = matchedSsid(app, link) ?: return

        // ③ 10 分钟冷却（持久化）—— 已经补过/报过就不再打扰
        val lastAct = try {
            BleRuntime.prefs(app).getLong(KEY_LAST_ACT_AT, 0L)
        } catch (_: Throwable) {
            0L
        }
        if (now - lastAct < COOLDOWN_MS) return

        busy = true
        lastTryAt = now
        scope.launch {
            try {
                check(app, ssid)
            } catch (t: Throwable) {
                AppLog.add("$TAG：异常（${t.javaClass.simpleName}：${t.message ?: ""}）")
            } finally {
                busy = false
            }
        }
    }

    /**
     * ★★★ 3.26.04：**进入 WiFi 停采时补一刀**（不是"WiFi 刚连上"那一刻）。
     *
     * 现场（diag-20261123-123703，PLATE_0041 / 3.24.93）——「不锁车」的完整链条：
     *   · 12:29:08 WiFi 连上 → [onWifiAvailable] → 判「蓝牙仍连着车机，交给离开自动锁车」→ 放手；
     *   · 12:29:11~13 净化 -81 / -82 已越过锁车线 -80，但 5 秒确认窗只攒了 2~3 秒；
     *   · 12:29:13~50 **进程被杀/重启**（`服务启动#38` + `判定协程不在运行 → 重新启动`），
     *     判定中断、`farSinceAt` 被空窗恢复清零；恢复首轮判「疑似解冻恢复」→ 断联判锁豁免；
     *   · 12:29:55 WiFi 又以 -39dBm 连回来 → **停扫生效，判定协程整个停掉**；
     *   · 12:34:01 云端查到 `lock=0` —— 这 5 分钟车一直是没锁的。
     *   ⇒ 「交给离开自动锁车」这句承诺**没有兑现**：它被停扫掐死在半路，而且停扫之后
     *     再没有任何代码会去判锁车。补锁是这条链唯一还站着的出口。
     *
     * 口径：
     *   · 只在**WiFi 导致的停采**时调用（别的停采原因不涉及"连上 WiFi 就该到家了"的语义）；
     *   · 冷却沿用 [COOLDOWN_MS]（10 分钟，持久化）—— 停扫每 2 分钟复核一次不会反复查云端；
     *   · 延 2 秒再查：给 `enterIdle` 的 Intent 落地 + 直连断开留时间（[check] 的保险 ② 靠它）。
     */
    fun onEnterWifiPause(ctx: Context) {
        val app = ctx.applicationContext
        if (!on(app)) return
        if (busy) return

        val link = try {
            BleRuntime.wifiLink(app)
        } catch (_: Throwable) {
            null
        } ?: return

        val ssid = matchedSsid(app, link) ?: return

        val now = System.currentTimeMillis()
        val lastAct = try {
            BleRuntime.prefs(app).getLong(KEY_LAST_ACT_AT, 0L)
        } catch (_: Throwable) {
            0L
        }
        if (now - lastAct < COOLDOWN_MS) return

        /* ★ 3.26.04：停采复核每 2 分钟一次，这里再压一道「尝试」冷却 ——
           查不到云端（地库没网 / 车云没同步）时 `check()` 不会 markActed，
           没有这道闸就会每 2 分钟打一次云请求，容易进风控。 */
        val lastTry = try {
            BleRuntime.prefs(app).getLong(KEY_LAST_TRY_AT, 0L)
        } catch (_: Throwable) {
            0L
        }
        if (now - lastTry < TRY_GAP_MS) return
        try {
            BleRuntime.prefs(app).edit().putLong(KEY_LAST_TRY_AT, now).apply()
        } catch (_: Throwable) {
        }

        busy = true
        lastTryAt = now
        AppLog.add("$TAG：进入 WiFi 停采（$ssid）→ 停采后不再判锁车，补判一次")
        scope.launch {
            try {
                kotlinx.coroutines.delay(2_000L)
                check(app, ssid)
            } catch (t: Throwable) {
                AppLog.add("$TAG：异常（${t.javaClass.simpleName}：${t.message ?: ""}）")
            } finally {
                busy = false
            }
        }
    }

    /**
     * 当前 WiFi 是否算「配置里的那个」。
     *
     * @return 命中的 SSID（名字读不到时返回空串，**不是** null —— 名字读不到但确实连着，
     *         任意模式下照样要补；场景模式下没有名字就无从匹配，返回 null）
     */
    private fun matchedSsid(ctx: Context, link: BleRuntime.WifiLink): String? {
        val any = try {
            BleRuntime.bgWifiAny(ctx)
        } catch (_: Throwable) {
            false
        }
        if (any) return link.ssid        // 可能为空串：名字读不到，但链路已确认是真 STA
        if (link.ssid.isEmpty()) return null
        return if (BleRuntime.wifiSceneMatch(ctx, link.ssid)) link.ssid else null
    }

    // ────────────────────────── 判定 ──────────────────────────

    private suspend fun check(ctx: Context, ssid: String) {
        val wifi = if (ssid.isEmpty()) "WiFi（名字读不到）" else ssid

        /* ★ 3.24.82：**「离开自动锁车」关着就不补**。
           补锁是"自动锁车没成功"的补丁，不是第二条独立的自动锁车。
           用户明确关掉离开自动锁车（比如人在车边干活、不想被锁），
           这里再补一刀就是打脸 —— 而且这种意外锁车最难解释。 */
        if (!BleRuntime.autoFar(ctx)) {
            AppLog.add("$TAG：$wifi —— 「离开自动锁车」是关的，补锁不生效（补锁只是它的补丁）")
            return
        }

        // ① 人在车里 / 「临时下车」窗口内 —— 这时候用户就是不想锁
        try {
            if (InCarProbe.inCarNow()) {
                AppLog.add("$TAG：$wifi —— 信标判在车内（${InCarProbe.inCarWhy()}），不补锁")
                return
            }
            if (InCarProbe.tempAwayActive()) {
                AppLog.add("$TAG：$wifi —— 处于「临时下车」窗口内，不补锁")
                return
            }
        } catch (_: Throwable) {
        }

        // ② 蓝牙还连着车机 = 车就在旁边，交给「离开自动锁车」，这边不插手
        /* ★★★ 3.26.04：**但停采期间这条不成立。**
           停采 = 判定协程整个停掉，没人再去判「离开」⇒ 把责任推给一个已经停摆的模块
           等于不补（现场 12:29:55 停扫后 5 分钟车一直没锁，就是这么来的）。
           ⇒ 只有在「判定还活着」时，才允许把这件事交给它。 */
        try {
            val paused = com.qinl.car.pub.BleScanService.isIdleNow()
            if (!paused && com.qinl.car.pub.bluetooth.BleDirectSession.isConnected()) {
                AppLog.add("$TAG：$wifi —— 蓝牙仍连着车机（车就在旁边），交给「离开自动锁车」，本次不补")
                return
            }
            if (paused) {
                AppLog.add("$TAG：$wifi —— 服务在停采态（判定已停摆，不会再判「离开」）→ 不再推给它，继续补判")
            }
        } catch (_: Throwable) {
        }

        // ③ 云端通道
        if (!com.qinl.car.pub.cloud.CloudRoute.ready()) {
            AppLog.add("$TAG：$wifi —— 云端通道不可用（账号/扫码都没会话），查不了车况，本次不补")
            return
        }

        AppLog.add("$TAG：已连 $wifi → 查一次云端车况（通道=${com.qinl.car.pub.cloud.CloudRoute.label()}）")
        val t0 = System.currentTimeMillis()
        val f = try {
            withTimeoutOrNull(BRIEF_TIMEOUT_MS) {
                com.qinl.car.pub.cloud.CloudRoute.brief(force = true)
            }
        } catch (t: Throwable) {
            AppLog.add("$TAG：取车况失败（${t.javaClass.simpleName}：${t.message ?: ""}），本次不补")
            null
        }
        if (f == null) {
            AppLog.add("$TAG：取车况超时/为空（等了 ${(System.currentTimeMillis() - t0) / 1000}s），本次不补")
            return
        }
        if (f["stale"] == true) {
            AppLog.add("$TAG：云端返回的是缓存快照（stale=true），不当判据，本次不补")
            return
        }

        // 把这份车况落进既有链路：界面/桌面卡片/门控记忆一起更新，别让这次查询白拉
        try {
            val jo = BleBriefSink.mapToJson(f)
            val at = System.currentTimeMillis()
            CarStateGate.record(jo.toString(), at)
            BleBriefSink.publishCloud(ctx, jo, at)
        } catch (_: Throwable) {
        }

        val locked = f["locked"] as? Boolean
        val engineOn = f["engine_on"] as? Boolean
        val doorN = (f["door_open_n"] as? Number)?.toInt()
        val doorKnown = (f["door_open_known"] as? Number)?.toInt()
        val trunk = f["trunk_open"] as? Boolean

        // ④ 锁位
        when (locked) {
            true -> {
                AppLog.add("$TAG：$wifi → 车已锁，不补（上一次锁车是成功的）")
                return
            }
            null -> {
                AppLog.add("$TAG：$wifi → 云端没给锁位（locked=null），判不出，本次不补")
                return
            }
            false -> Unit
        }

        // ⑤ 熄火
        when (engineOn) {
            true -> {
                AppLog.add("$TAG：$wifi → 车未熄火（engine_on=true），不补锁")
                return
            }
            null -> {
                AppLog.add("$TAG：$wifi → 云端没给电源状态（engine_on=null），判不出，本次不补")
                return
            }
            false -> Unit
        }

        // ⑥ 门 / 后备箱：明确开着 ⇒ 只报警（补也锁不上）；记忆里开着也算
        val briefDoorOpen = (doorKnown ?: 0) > 0 && (doorN ?: 0) > 0
        val memDoorOpen = try {
            CarStateGate.anyDoorOpenKnown() == true
        } catch (_: Throwable) {
            false
        }
        val memTrunkOpen = try {
            CarStateGate.trunkOpenKnown() == true
        } catch (_: Throwable) {
            false
        }
        if (briefDoorOpen || memDoorOpen || trunk == true || memTrunkOpen) {
            val why = when {
                trunk == true || memTrunkOpen -> "后备箱没关"
                else -> "车门没关好" + if ((doorN ?: 0) > 0) "（${doorN} 扇）" else ""
            }
            markActed(ctx)
            AlarmCenter.raise(
                ctx,
                AlarmCenter.alarmKeyLockBlocked,
                "WiFi 补锁被拦：$why",
                "连上 $wifi 时查到车没锁、已熄火，但$why —— 现在补锁也锁不上，请先关好再锁。" +
                    "（WiFi 补锁 · 3.24.82）"
            )
            return
        }

        // ⑦ 门态判不出：记一行，仍补 —— 车锁指令本身还有一层门控，且用户的诉求就是"补上"
        if ((doorKnown ?: 0) == 0) {
            AppLog.add("$TAG：$wifi → 云端没给车门状态（door_open_known=0），无法排除门开着；仍补锁，由锁车车控再拦一次")
        }

        // ⑧ 补锁
        markActed(ctx)
        AppLog.add("$TAG：$wifi → 车没锁 + 已熄火 + 门/箱无异常 → 补发锁车（只走云端）")
        try {
            CarActionRunner.run(ctx, CarActionRunner.ACTION_LOCK, TAG, forceCloud = true)
        } catch (t: Throwable) {
            AppLog.add("$TAG：补锁下发异常（${t.javaClass.simpleName}：${t.message ?: ""}）")
        }
    }

    private fun markActed(ctx: Context) {
        try {
            BleRuntime.prefs(ctx).edit().putLong(KEY_LAST_ACT_AT, System.currentTimeMillis()).apply()
        } catch (_: Throwable) {
        }
    }
}

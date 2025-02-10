package com.qinl.car.pub.bluetooth

import com.qinl.car.pub.CredentialManager
import org.json.JSONObject

/**
 * 认证时序的「按车自学习」档 —— **用户不可调，也不写死一个死值**。
 *
 * 依据（用户 2026-11-27）：
 *   「不能让用户自己调认证频率、等回执的时间。每台车回应不一样，写死会导致刚开始连不上。」
 *
 * 口径：
 *   · **下限 = 原厂协议值**（版本 / KA / 认证结果 3000ms，随机数 2000ms，帧间隔 60ms）——
 *     这是官方 App 的实测节奏，任何时候都不再往下压；
 *   · **上限按这台车自己长**：某一步的应答已经吃掉当前上限的 70%，或真超时了一次，
 *     就把这一步抬到「实测 + 1.2s / 当前 + 1s」，封顶 6000ms；帧间隔 60→100→140… 封顶 250ms；
 *   · **连续 5 次认证成功**逐档回落（500ms / 40ms 一档），不会因为一次弱信号永久变慢；
 *   · 按 VIN 落盘（换车自动复位），同一台车冷启动直接沿用。
 *
 * 硬边界：看门狗预算 [roundBudgetMs] 跟着这些值一起长 —— 它只负责「一个回调都没有」的死链，
 * 绝不再出现「看门狗比协议自己的超时还短」把自己人判死的情况。
 */
object AuthTuning {
    private const val KEY = "ble.authTune"

    // ── 原厂下限（任何情况下不再调低）──
    private const val FLOOR_VER = 3_000L
    private const val FLOOR_KA = 3_000L
    private const val FLOOR_AUTH = 3_000L
    private const val FLOOR_APPRND = 2_000L
    private const val FLOOR_GAP = 60L
    private const val FLOOR_WAKE = 200L

    // ── 上限（再慢的车也不能无限等：车机自己约 10s 不认证就踢）──
    private const val CAP_STEP = 6_000L
    private const val CAP_GAP = 250L
    private const val CAP_WAKE = 600L

    private const val DECAY_OK_STREAK = 5

    private data class P(
        var vin: String = "",
        var verMs: Long = FLOOR_VER,
        var kaMs: Long = FLOOR_KA,
        var authMs: Long = FLOOR_AUTH,
        var appRndMs: Long = FLOOR_APPRND,
        var gapMs: Long = FLOOR_GAP,
        var wakeMs: Long = FLOOR_WAKE,
        var okStreak: Int = 0,
    )

    private val p: P by lazy { load() }

    fun verMs(): Long = p.verMs
    fun kaMs(): Long = p.kaMs
    fun authMs(): Long = p.authMs
    fun appRndMs(): Long = p.appRndMs
    fun gapMs(): Long = p.gapMs

    /**
     * 唤醒后等多久再发下一帧。
     * 3.24.15 的现场结论：50ms 时车机把第二条唤醒当重复帧丢掉，拉到 200ms 才好。
     * 所以这是本档唯一的「车机刚被叫醒，还没进状态机」的补偿；某些车 200ms 仍偏紧，
     * 由 [onTimeout] 在版本帧/随机数第一次没回时自动 +100ms（按车记住）。
     */
    fun wakeMs(): Long = p.wakeMs

    /** 一整轮认证的合法上限（唤醒两段 + 三段应答 + 三段间隔 + 1.5s 余量）。 */
    fun roundBudgetMs(): Long =
        p.wakeMs * 2 + p.gapMs * 3 + p.verMs + p.kaMs + p.authMs + 1_500L

    /** 诊断用一行话。 */
    fun describe(): String =
        "唤醒间隔=${p.wakeMs}ms gap=${p.gapMs}ms 版本=${p.verMs} KA=${p.kaMs} 认证=${p.authMs} 随机数=${p.appRndMs}" +
            if (p.okStreak > 0) "（连成 ${p.okStreak}）" else ""

    /**
     * 某一步成功收到应答：用实测时延校准上限。
     * 只在「实测已经吃掉上限 70%」时才抬 —— 正常快车一帧 200ms，不会因此被无谓加时间。
     */
    fun noteLatency(step: String, ms: Long) {
        if (ms <= 0L) return
        val cur = get(step)
        if (ms * 10L < cur * 7L) return
        val want = (ms + 1_200L).coerceAtMost(CAP_STEP)
        if (want > cur) {
            set(step, want)
            p.okStreak = 0
            save()
        }
    }

    /** 某一步超时：这一步 +1s、帧间隔 +40ms —— 下次别再判这么急。 */
    fun onTimeout(step: String) {
        set(step, (get(step) + 1_000L).coerceAtMost(CAP_STEP))
        p.gapMs = (p.gapMs + 40L).coerceAtMost(CAP_GAP)
        // 第一步（版本 / 随机数）没回，多半是车机刚被叫醒、状态机还没起来 ⇒ 唤醒后多等一点
        if (step == "ver" || step == "appRnd") {
            p.wakeMs = (p.wakeMs + 100L).coerceAtMost(CAP_WAKE)
        }
        p.okStreak = 0
        save()
    }

    /** 认证成功：连成 5 次后逐档回落，避免一次弱信号把时序永久拖慢。 */
    fun onSuccess() {
        p.okStreak++
        if (p.okStreak < DECAY_OK_STREAK) { save(); return }
        p.okStreak = 0
        p.verMs = decay(p.verMs, FLOOR_VER)
        p.kaMs = decay(p.kaMs, FLOOR_KA)
        p.authMs = decay(p.authMs, FLOOR_AUTH)
        p.appRndMs = decay(p.appRndMs, FLOOR_APPRND)
        p.gapMs = (p.gapMs - 40L).coerceAtLeast(FLOOR_GAP)
        p.wakeMs = (p.wakeMs - 50L).coerceAtLeast(FLOOR_WAKE)
        save()
    }

    private fun decay(v: Long, floor: Long) = (v - 500L).coerceAtLeast(floor)

    private fun get(step: String): Long = when (step) {
        "ver" -> p.verMs
        "ka" -> p.kaMs
        "auth" -> p.authMs
        "appRnd" -> p.appRndMs
        else -> FLOOR_AUTH
    }

    private fun set(step: String, v: Long) {
        when (step) {
            "ver" -> p.verMs = v
            "ka" -> p.kaMs = v
            "auth" -> p.authMs = v
            "appRnd" -> p.appRndMs = v
        }
    }

    private fun vinNow(): String = try {
        CredentialManager.get(CredentialManager.BLE_WATCH_VIN, "").trim()
            .ifEmpty { CredentialManager.get(CredentialManager.BYD_VIN, "").trim() }
    } catch (_: Throwable) { "" }

    private fun load(): P {
        val vin = vinNow()
        return try {
            val raw = CredentialManager.get(KEY, "")
            if (raw.isBlank()) return P(vin = vin)
            val o = JSONObject(raw)
            val savedVin = o.optString("vin", "")
            if (savedVin.isNotEmpty() && vin.isNotEmpty() && savedVin != vin) {
                // 换了车：上一台车的时序不能套到新车上
                return P(vin = vin)
            }
            P(
                vin = vin,
                verMs = o.optLong("verMs", FLOOR_VER).coerceIn(FLOOR_VER, CAP_STEP),
                kaMs = o.optLong("kaMs", FLOOR_KA).coerceIn(FLOOR_KA, CAP_STEP),
                authMs = o.optLong("authMs", FLOOR_AUTH).coerceIn(FLOOR_AUTH, CAP_STEP),
                appRndMs = o.optLong("appRndMs", FLOOR_APPRND).coerceIn(FLOOR_APPRND, CAP_STEP),
                gapMs = o.optLong("gapMs", FLOOR_GAP).coerceIn(FLOOR_GAP, CAP_GAP),
                wakeMs = o.optLong("wakeMs", FLOOR_WAKE).coerceIn(FLOOR_WAKE, CAP_WAKE),
                okStreak = o.optInt("okStreak", 0),
            )
        } catch (_: Throwable) {
            P(vin = vin)
        }
    }

    private fun save() {
        try {
            p.vin = vinNow()
            val o = JSONObject()
                .put("vin", p.vin)
                .put("verMs", p.verMs)
                .put("kaMs", p.kaMs)
                .put("authMs", p.authMs)
                .put("appRndMs", p.appRndMs)
                .put("gapMs", p.gapMs)
                .put("wakeMs", p.wakeMs)
                .put("okStreak", p.okStreak)
            CredentialManager.put(KEY, o.toString())
        } catch (_: Throwable) {}
    }
}

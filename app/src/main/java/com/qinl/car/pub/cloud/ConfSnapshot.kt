package com.qinl.car.pub.cloud

import android.content.Context
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CredentialManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本机配置快照 —— 只服务 `/sdcard/Download/qinl-car-conf.json` 的自动备份与自动恢复。
 *
 * 背景（2026-10-30 用户）：「所有的自定义只保存，重装自动读取」。
 * 原实现挂在云同步存档里（连带把勾选表 / 自定义卡表一起打进存档）；云同步整条链路删除后，
 * 这里只保留**与云无关**的那一半：
 *   · `qinl_advanced`    高级设置参数
 *   · `qinl_runtime`     音效 / 通知开关 / 停扫场景 / 图标变体
 *   · `qinl_widget_cfg`  桌面小组件配置
 *   · `qinl_prefs`       原生弹层配色
 *   · 加密库白名单项（VIN / 阈值 / 认车结果 / 车控开关 —— 凭据一律不进）
 *   · 前端 localStorage 快照（主题 / 音效 / 车牌隐藏 / 行程）
 *
 * 凭据（比亚迪账号密码、控制 PIN、蓝牙钥匙材料、AI API Key）**绝不进存档**。
 */
object ConfSnapshot {

    /** 存档格式版本（保持 2，兼容历史文件）。 */
    private const val VERSION = 2

    /** 缓存前端 localStorage 快照的 prefs。⚠ 文件名是历史遗留，改名会让老用户的快照丢失，不再动。 */
    private const val PREFS_LS = "qinl_bemfa"
    private const val KEY_LS = "ls_snapshot"

    private val PREF_FILES = arrayOf(
        "qinl_advanced",
        "qinl_runtime",
        "qinl_widget_cfg",
        "qinl_prefs",
    )

    /** 允许超过 [MAX_STR] 的键（自定义桌面图标的 128px base64 小样）。 */
    private val BIG_KEYS = setOf("icon_custom_b64")
    private const val MAX_BIG = 24_000
    private const val MAX_STR = 3000

    /** 加密库白名单：只备份用户自定义值 / 阈车结果 / 行为开关，凭据一个都不进。 */
    private val SECURE_KEYS = arrayOf(
        CredentialManager.BYD_VIN,
        CredentialManager.BYD_IDT2,
        CredentialManager.BYD_CAP_TRUNK_VIN,
        CredentialManager.BYD_CAP_TRUNK,
        CredentialManager.BYD_CAP_TRUNK_RULE,
        CredentialManager.LOGIN_GET_BLE_KEY,
        CredentialManager.LOG_HOST,
        CredentialManager.LOG_PORT,
        CredentialManager.BLE_TARGET_NAME,
        CredentialManager.BLE_TARGET_MAC,
        CredentialManager.BLE_CAR_IDENTITY,
        CredentialManager.BLE_PROTO_MODE,
        CredentialManager.BLE_AUTH_PROTO,
        CredentialManager.RSSI_ENTER,
        CredentialManager.RSSI_EXIT,
        CredentialManager.RSSI_MEDIA_SUPPRESS,
        CredentialManager.CAR_BT_SUPPRESS,
        CredentialManager.CAR_BT_RETRY_MAX,
        CredentialManager.CAR_BT_RETRY_MS,
        CredentialManager.CAR_BT_CHANNEL,
        CredentialManager.CAR_BT_MAC,
        CredentialManager.CAR_BT_NAME,
        CredentialManager.CAR_NAME_OVERRIDE,
        CredentialManager.ENERGY_UNSUPPORTED,
        CredentialManager.LOCK_CHAIN,
        CredentialManager.LOCK_STEPS,
        CredentialManager.LOCK_ORDER,
    )

    private const val GROUP_SECURE = "secure"
    private val SECURE_SET = SECURE_KEYS.toSet()

    private val BLOCK_EXACT = setOf(
        "byd_username", "byd_password", "byd_pin",
        "login_ready", "login_get_ble_key",
        "device_fp",
        "last_brief", "last_brief_at",
        "bg_recheck_streak",
    )

    private val BLOCK_PREFIX = arrayOf("ble_watch_", "server_", "byd_login")

    private val BLOCK_WORDS = arrayOf(
        "pwd", "password", "passwd", "token", "secret", "pin",
        "api_key", "apikey", "credential", "cert",
        "dk_key", "ka_key", "kd_key", "key_no", "encry",
    )

    data class Result(
        val ok: Boolean,
        val msg: String,
        /** 恢复了多少个本机配置项。 */
        val cfgCount: Int = 0,
        /** 前端 localStorage 快照（JSON 文本；空 = 存档里没有）。 */
        val lsJson: String = "",
        /** 逐项明细。 */
        val detail: List<String> = emptyList(),
    )

    // ── 前端快照 ────────────────────────────────────────────────────────

    fun putLsSnapshot(ctx: Context, json: String) {
        try {
            if (json.length > 60_000) return
            ctx.getSharedPreferences(PREFS_LS, Context.MODE_PRIVATE)
                .edit().putString(KEY_LS, json).apply()
        } catch (_: Throwable) {
        }
    }

    private fun lsSnapshot(ctx: Context): String = try {
        ctx.getSharedPreferences(PREFS_LS, Context.MODE_PRIVATE).getString(KEY_LS, "") ?: ""
    } catch (_: Throwable) {
        ""
    }

    // ── 导出 ────────────────────────────────────────────────────────────

    /** 当前配置 → JSON 文本（给 [ConfFile] 写 Download 用）。 */
    fun snapshotJson(ctx: Context): String = try {
        build(ctx).toString()
    } catch (_: Throwable) {
        ""
    }

    private fun build(ctx: Context): JSONObject {
        val cfg = JSONObject()
        for (name in PREF_FILES) {
            val one = dumpPrefs(ctx, name) ?: continue
            if (one.length() > 0) cfg.put(name, one)
        }
        val sec = dumpSecure()
        if (sec.length() > 0) cfg.put(GROUP_SECURE, sec)

        var lsObj: JSONObject? = null
        val lsRaw = lsSnapshot(ctx)
        if (lsRaw.isNotEmpty()) {
            lsObj = try { JSONObject(lsRaw) } catch (_: Throwable) { null }
        }

        val out = JSONObject()
            .put("v", VERSION)
            .put("cfg", cfg)
        if (lsObj != null) out.put("ls", lsObj)
        out.put("ts", System.currentTimeMillis() / 1000)
        return out
    }

    private fun dumpPrefs(ctx: Context, name: String): JSONObject? {
        val sp = try { ctx.getSharedPreferences(name, Context.MODE_PRIVATE) } catch (_: Throwable) { return null }
        val out = JSONObject()
        val skipped = ArrayList<String>()
        for ((k, v) in sp.all) {
            if (v == null) continue
            if (isBlocked(k)) { skipped.add(k); continue }
            val e = JSONObject()
            when (v) {
                is Boolean -> e.put("t", "b").put("v", v)
                is Int -> e.put("t", "i").put("v", v)
                is Long -> e.put("t", "j").put("v", v)
                is Float -> e.put("t", "f").put("v", v.toDouble())
                is String -> {
                    val cap = if (k in BIG_KEYS) MAX_BIG else MAX_STR
                    if (v.length > cap) { skipped.add(k); continue }
                    e.put("t", "s").put("v", v)
                }
                is Set<*> -> {
                    val arr = JSONArray()
                    for (x in v) if (x is String) arr.put(x)
                    e.put("t", "ss").put("v", arr)
                }
                else -> { skipped.add(k); continue }
            }
            out.put(k, e)
        }
        if (skipped.isNotEmpty()) {
            AppLog.add("配置备份：$name 里 ${skipped.size} 项不备份 → ${skipped.joinToString(",")}")
        }
        return out
    }

    private fun dumpSecure(): JSONObject {
        val out = JSONObject()
        var hit = 0
        for (k in SECURE_KEYS) {
            val v = try { CredentialManager.get(k) } catch (_: Throwable) { "" }
            if (v.isEmpty() || v.length > MAX_STR) continue
            out.put(k, JSONObject().put("t", "s").put("v", v))
            hit++
        }
        AppLog.add("配置备份：加密库白名单 ${hit}/${SECURE_KEYS.size} 项有值（凭据类不进存档）")
        return out
    }

    private fun isBlocked(key: String): Boolean {
        val k = key.lowercase()
        if (k in BLOCK_EXACT) return true
        for (p in BLOCK_PREFIX) if (k.startsWith(p)) return true
        for (w in BLOCK_WORDS) if (k.contains(w)) return true
        return false
    }

    // ── 恢复 ────────────────────────────────────────────────────────────

    /**
     * 存档 → 本机。
     * @return null = 内容读不懂（版本不符 / 结构坏了），调用方按"没有备份"处理
     */
    fun restoreFromFile(ctx: Context, raw: String): Result? {
        val o = try { JSONObject(raw) } catch (_: Throwable) { return null }
        val ver = o.optInt("v", -1)
        if (ver != 1 && ver != 2) return null

        var cfgN = 0
        var nAdv = 0
        var nRun = 0
        var nWid = 0
        var nSec = 0
        var nTheme = 0
        o.optJSONObject("cfg")?.let { cfg ->
            for (name in PREF_FILES) {
                val one = cfg.optJSONObject(name) ?: continue
                val n = applyPrefs(ctx, name, one)
                cfgN += n
                when (name) {
                    "qinl_advanced" -> nAdv = n
                    "qinl_widget_cfg" -> nWid = n
                    "qinl_prefs" -> nTheme = n
                    else -> nRun = n
                }
            }
            cfg.optJSONObject(GROUP_SECURE)?.let { nSec = applySecure(it); cfgN += nSec }
        }

        /* 图片类配置：自定义桌面图标存档里带 128px 小样 ⇒ 立刻重建文件；
           小组件自定义背景图不进存档，只回落到纯色。 */
        var customIconBack = false
        try {
            com.qinl.car.pub.IconSwitcher.restoreCustom(ctx)
            customIconBack = com.qinl.car.pub.IconSwitcher.customReady(ctx)
        } catch (_: Throwable) {
        }
        var bgNeedsRepick = false
        try {
            val w = ctx.getSharedPreferences("qinl_widget_cfg", Context.MODE_PRIVATE)
            if (w.getInt("bg_type", 0) == 1 &&
                com.qinl.car.pub.widget.WidgetCfg.bgRawFile(ctx).length() <= 0L &&
                com.qinl.car.pub.widget.WidgetCfg.bgFile(ctx).length() <= 0L
            ) {
                w.edit().putInt("bg_type", 0).putString("bg_src", "").apply()
                bgNeedsRepick = true
            }
        } catch (_: Throwable) {
        }

        val lsObj = o.optJSONObject("ls")
        val lsJson = lsObj?.toString() ?: ""
        val lsN = lsObj?.length() ?: 0
        val lsNames = ArrayList<String>()
        lsObj?.let { for (k in it.keys()) if (lsNames.size < 12) lsNames.add(k) }

        val msg = "已从本地备份恢复：本机配置 $cfgN 项" +
                (if (lsJson.isNotEmpty()) "、界面设置 $lsN 项" else "")
        AppLog.add("配置备份：$msg")

        val detail = ArrayList<String>()
        detail.add("高级参数 ${nAdv} 项" + if (nAdv == 0) "（存档里没有）" else "")
        detail.add("车机/账号设置 ${nSec} 项" + if (nSec == 0) "（存档里没有）" else "")
        detail.add("桌面小组件 ${nWid} 项" + if (nWid == 0) "（存档里没有）" else "")
        detail.add(
            when {
                customIconBack -> "桌面图标：自定义图已恢复"
                nTheme > 0 -> "桌面图标 / 配色 ${nTheme} 项"
                else -> "桌面图标：未恢复（存档里没带自定义图）"
            }
        )
        if (bgNeedsRepick) detail.add("小组件自定义背景图不在存档里 → 已回落纯色底")
        detail.add(
            if (lsN > 0) "界面设置 ${lsN} 项：" + lsNames.joinToString("、")
            else "界面设置 0 项（存档里没有）"
        )
        if (nRun > 0) detail.add("运行开关 ${nRun} 项")

        return Result(true, msg, cfgN, lsJson, detail)
    }

    private fun applyPrefs(ctx: Context, name: String, one: JSONObject): Int {
        if (one.length() == 0) return 0
        var n = 0
        try {
            val sp = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
            val ed = sp.edit()
            for (k in one.keys()) {
                val e = one.optJSONObject(k) ?: continue
                when (e.optString("t")) {
                    "b" -> { ed.putBoolean(k, e.optBoolean("v")); n++ }
                    "i" -> { ed.putInt(k, e.optInt("v")); n++ }
                    "j" -> { ed.putLong(k, e.optLong("v")); n++ }
                    "f" -> { ed.putFloat(k, e.optDouble("v").toFloat()); n++ }
                    "s" -> { ed.putString(k, e.optString("v")); n++ }
                    "ss" -> {
                        val a = e.optJSONArray("v") ?: continue
                        val set = LinkedHashSet<String>()
                        for (i in 0 until a.length()) {
                            val s = a.optString(i, "")
                            if (s.isNotEmpty()) set.add(s)
                        }
                        ed.putStringSet(k, set); n++
                    }
                }
            }
            ed.apply()
        } catch (t: Throwable) {
            AppLog.add("配置备份：写回 $name 失败 ${t.javaClass.simpleName}")
        }
        return n
    }

    /** 写回加密库（只认 [SECURE_SET]）。必须在 CredentialManager.init() 之后调。 */
    private fun applySecure(o: JSONObject): Int {
        var n = 0
        for (k in o.keys()) {
            if (k !in SECURE_SET) continue
            val e = o.optJSONObject(k) ?: continue
            if (e.optString("t") != "s") continue
            val v = e.optString("v", "")
            if (v.isEmpty() || v.length > MAX_STR) continue
            try { CredentialManager.put(k, v); n++ } catch (_: Throwable) {}
        }
        return n
    }
}

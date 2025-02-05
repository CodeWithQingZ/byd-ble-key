package com.qinl.car.pub.cloud

import android.content.Context
import android.util.Base64
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CredentialManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * ★★★ 客户需求（2026-10-29，用户原话，两轮）：
 *   ① 「八法云同步的意思是 用户卸载重装之后，每次都要重新配置 重新训练小爱。
 *      我的意思是用户卸载重装后，填入 ID 之后点同步就把八法云的配置拉到我们 APP。」
 *   ② 「所有的自定义只保存重装自动读取这个赶紧做完。」
 *
 * ══ 到底什么丢了 ══
 *   · 云端那 12 张卡（topic + 中文名）**不会丢**，它们建在巴法云账号里，
 *     小爱训练绑的是**设备名** ⇒ 只要 App 重新订阅上，小爱一条训练都不用改。
 *   · 丢的是**本机**那三处 + 前端：
 *       qinl_secure_prefs（加密库 —— **只按白名单**备份 UID / VIN / 阈值 / 认车结果 /
 *                          车控开关，见 [SECURE_KEYS]；账号密码钥匙一律不进）
 *       qinl_advanced    （高级设置里那几十个可调参数）
 *       qinl_runtime     （音效开关 / 通知开关 / 卡片勾选表 / 自定义卡表）
 *       localStorage     （主题 / 防误触 / 每个按钮的音效 id 与音量 / 车牌隐藏…）
 *   ⇒ 同步 = 把这堆打进一条存档，存进用户**自己的巴法云账号**；重装后填 UID 自动拉回来。
 *
 * ══ 什么**绝不**进存档（死命令三：凭据不落别人机器）══
 *   比亚迪账号 / 密码 / 控制密码、登录状态标记、设备指纹、
 *   蓝牙钥匙那一整套密钥（dk / kaKey / cert / signToken / encryToken / keyNo…）、
 *   AI API Key、ble_watch_*（服务器登记的手机号 / 用户 id / imei），
 *   以及任何 key 里带 pwd / password / token / secret / pin / api_key / credential / cert 的项。
 *   ⇒ 用户重装后**仍需自己登录一次比亚迪账号、自己扫一次钥匙**，这是故意的。
 *
 * ══ 存档主题 ══
 *   `qinlcarconf`（11 位字母；末三位 `onf` 不是设备类型码 ⇒ 米家不会冒出一张假设备）。
 *
 * ══ 传输（为什么是分片）══
 *   全量配置压缩 + Base64 之后通常 1~3 KB，但巴法云单条消息长度没有公开保证，
 *   所以按 700 字符切片，每片带 `QC2:run:i:n:` 前缀，读的时候把最新那个 run 的片拼回来。
 *   老版本（3.20.47/3.20.48）存的是**单条纯 JSON**，读取侧两种格式都认。
 *
 * ══ 接口（2026-10-29 查官方文档确认）══
 *   · 发：POST https://apis.bemfa.com/va/postmsg  form: uid/topic/type=1/msg
 *   · 取：GET  https://apis.bemfa.com/va/getmsg?uid=&topic=&type=1&num=N
 *     → {"code":0,"data":[{"msg":"...","time":"...","unix":...}]}
 *   · 存档主题必须真实存在，否则 getmsg 回 40004 ⇒ 读写前先建卡。
 *
 * ⚠ 只增不减：同步**只读云端、只写本机**，绝不动云端任何设备卡、绝不删任何设备。
 */
object BemfaSync {

    /** 配置存档主题（不与 12 张车控卡、也不与状态卡 carstat04 冲突）。 */
    const val TOPIC = "qinlcarconf"

    /** 存档主题在巴法云控制台里显示的名字。 */
    const val NAME = "App配置存档"

    /** 存档格式版本：1 = 只有 sel/cs（3.20.47 那一版）；2 = 全量配置。 */
    private const val VERSION = 2

    /** 缓存前端 localStorage 快照的 prefs（单开一个，别混进加密库/参数表）。 */
    private const val PREFS_LS = "qinl_bemfa"
    private const val KEY_LS = "ls_snapshot"

    /**
     * 要打包的**普通** prefs（名字即存档里的分组名）。
     *
     * ★★★ 3.20.68（用户 2026-10-30「**在检查所有新增的配置。有没有同步到配置自动保存和读取**」）：
     *   逐项对过全工程的 prefs 之后补了两处**漏网**（都是"用户自己选的"却没人备份）：
     *   · `qinl_widget_cfg` —— 桌面小组件的全部配置：4 个键位绑什么功能、4 个数据格子选哪几项、
     *     背景不透明度 / 主题 / 是不是自定义背景图。重装后用户得把它们全部重选一遍，这是实打实的丢；
     *   · `qinl_prefs` —— 原生弹层（小组件设置页 / 主题）用的那套配色 id。
     *
     *   同一轮**明确不进**的（理由都是"不该跨重装"）：
     *   · `qinl_cmdlog`   —— 控车台账，是历史记录不是配置；
     *   · `qinl_keepalive`—— 保活计数（被清理次数 / 启动次数），重装正是要归零；
     *   · `byd_ble_key_prefs` —— 蓝牙钥匙材料，凭据，**绝不**出本机（死命令三）。
     */
    private val PREF_FILES = arrayOf(
        "qinl_advanced",       // 高级设置参数表
        "qinl_runtime",        // 音效/通知开关、卡片勾选表、自定义卡表、图标变体、停扫场景
        "qinl_widget_cfg",     // ★ 3.20.68：桌面小组件配置
        "qinl_prefs",          // ★ 3.20.68：原生弹层配色
    )

    /**
     * ★★★ 3.20.68：**允许超过 [MAX_STR] 的那几个 key**（截图/图标这类小图片的 base64）。
     *
     * 为什么单独开这个口子：`icon_custom_b64` 是"用户自定义桌面图标"的唯一可恢复来源
     * （192/128px 小样）。它天然是几千到一万多字符 —— 被 [MAX_STR]=3000 一刀切掉，
     * 表现就是「用户换了自己的图，重装后变回内置图标」，而这正是用户要根治的那类丢配置。
     *
     * ⚠ 上限 24KB 是**算过**的，不是随手写：存档按 700 字符分片，读回时取最近 40 条消息，
     *   也就是约 28KB 总量。图标小样（128px WebP，典型 4~8KB base64）+ 其余配置（gzip 后 1~3KB）
     *   压缩再 Base64 后约 8~14KB ⇒ 20 片上下，安全窗内。
     *   真顶到 24KB 就说明图片格式又变回去了（PNG 之类），那时该修的是压缩方式、不是放宽上限。
     */
    private val BIG_KEYS = setOf("icon_custom_b64")
    private const val MAX_BIG = 24_000

    /**
     * ★★★ 加密库（`qinl_secure_prefs`）里**允许**进存档的 key —— 白名单制。
     *
     * 为什么不能像上面那样整库 dump：
     *   它是 `EncryptedSharedPreferences`，**键名和值都是密文**
     *   （`PrefKeyEncryptionScheme.AES256_SIV` + `PrefValueEncryptionScheme.AES256_GCM`，
     *   MasterKey 在本机 Android Keystore 里，卸载 App 即销毁）。
     *   ⇒ 用 `getSharedPreferences()` 直接读只会拿到一堆乱码键名 + 密文，
     *     写回去也解不开（新装的 Keystore 密钥不一样）。
     *   ⇒ 必须经 [CredentialManager.get] / [CredentialManager.put] 走**明文**读写。
     *
     * 白名单 = 用户自定义值 / 认车结果 / 阈值 / 行为开关。
     * **凭据一个都不进**（账号、密码、控制密码、蓝牙钥匙那一整套 dk/ka/cert/token、
     * AI API Key、登录态）—— 死命令三。用户重装后仍需自己登录一次、自己扫一次钥匙。
     *
     * `bemfa_uid` 例外要说明：它等同密钥，但**它本身就是存档的取件凭证** ——
     * 藏在自己的巴法云账号里、只有本账号私钥能读，风险面没有变化；
     * 而用户明确要求「包括八法云 UID」，否则重装后连存档都找不到。
     */
    private val SECURE_KEYS = arrayOf(
        CredentialManager.BEMFA_UID,          // 巴法云 UID（用户明确要求）
        CredentialManager.BYD_VIN,            // VIN
        CredentialManager.BYD_IDT2,           // 账号档位（省一次降级探测，避免重装后卡"取不到车况"）
        CredentialManager.BYD_CAP_TRUNK_VIN,  // 电动尾门能力判定（按 VIN）
        CredentialManager.BYD_CAP_TRUNK,
        CredentialManager.BYD_CAP_TRUNK_RULE,
        CredentialManager.LOGIN_GET_BLE_KEY,  // 「登录时自动取钥匙」勾选
        CredentialManager.LOG_HOST,
        CredentialManager.LOG_PORT,
        // ⚠ 这里原本还写了 AI_BASE_URL / AI_MODEL —— 已删：App 里根本没有 AI 功能，
        //   那三个 AI 常量（含 AI_API_KEY）是早期遗留的死代码，全工程零读取者、
        //   界面上也没有输入框，永远是空值。备份一个空键毫无意义，只会误导。
        CredentialManager.BLE_TARGET_NAME,    // 认车结果
        CredentialManager.BLE_TARGET_MAC,
        CredentialManager.BLE_CAR_IDENTITY,
        CredentialManager.BLE_PROTO_MODE,     // 老钥匙 / DK 协议选择
        CredentialManager.BLE_AUTH_PROTO,
        CredentialManager.RSSI_ENTER,         // 进/离阈值
        CredentialManager.RSSI_EXIT,
        CredentialManager.RSSI_MEDIA_SUPPRESS,
        CredentialManager.CAR_BT_SUPPRESS,    // 媒体闭环校验
        CredentialManager.CAR_BT_RETRY_MAX,
        CredentialManager.CAR_BT_RETRY_MS,
        CredentialManager.CAR_BT_CHANNEL,
        CredentialManager.CAR_BT_MAC,
        CredentialManager.CAR_BT_NAME,
        CredentialManager.CAR_NAME_OVERRIDE,  // 顶栏车型自定义名
        CredentialManager.ENERGY_UNSUPPORTED,
        CredentialManager.LOCK_CHAIN,         // 锁车联动（新老两套键都带上）
        CredentialManager.LOCK_STEPS,
        CredentialManager.LOCK_ORDER,
    )

    /** 存档里「加密库白名单」那一组的分组名。 */
    private const val GROUP_SECURE = "secure"

    /**
     * 白名单的集合形式（restore 用）。
     * ⚠ 只认白名单内的 key：存档在用户自己的账号里，理论上可信，
     *   但读侧照样不接受 `byd_password` / `ble_ka_key` 这种 —— 万一有人往存档主题里塞、
     *   或者哪天代码里不小心把凭据 dump 进去，也不会被写回本机。
     */
    private val SECURE_SET = SECURE_KEYS.toSet()

    /**
     * 明确不备份的 key（账号、登录态、设备指纹）。
     * ⚠ 只作用于 [dumpPrefs]（普通 prefs）；加密库里同名的键走 [SECURE_KEYS] 白名单、不经这里 ——
     *   所以 `login_get_ble_key` 在下面出现、在白名单里也出现，是**故意的**：
     *   普通 prefs 里那份（历史残留）不备份，加密库里那份（真正在用的）要备份。
     */
    private val BLOCK_EXACT = setOf(
        "byd_username", "byd_password", "byd_pin",
        "login_ready", "login_get_ble_key",
        "device_fp",
        // ★★★ 3.20.68（用户「新增配置同步检查」）：**车况缓存不许进存档**。
        //   它住在 `qinl_runtime` 里，会被整库 dump 顺手带走 —— 而它是"上一辆车在上一次运行时的读数"。
        //   重装/换手机后恢复出来，界面第一屏就是几百公里外、几小时前的电量与门锁状态，
        //   而且 `last_brief_at` 也跟着回填 ⇒ 看起来"新鲜"。这不是配置，是缓存，必须挡。
        "last_brief", "last_brief_at",
        // 停扫复核的运行时计数（不是用户设置，跟着重装归零才对）
        "bg_recheck_streak",
    )

    /** 明确不备份的 key 前缀（整族都不要）。 */
    private val BLOCK_PREFIX = arrayOf(
        "ble_watch_", "server_", "byd_login",
    )

    /** key 里出现这些词就排除 —— 兜住以后新加的凭据类字段。 */
    private val BLOCK_WORDS = arrayOf(
        "pwd", "password", "passwd", "token", "secret", "pin",
        "api_key", "apikey", "credential", "cert",
        "dk_key", "ka_key", "kd_key", "key_no", "encry",
    )

    /** 单个字符串值超过这个长度就不进存档（大概率是 base64 图片 / 大 JSON）。 */
    private const val MAX_STR = 3000

    /** 分片大小（字符）。 */
    private const val CHUNK = 700

    /** 一次读回多少条消息（够覆盖十几片 + 历史）。 */
    private const val GET_NUM = 40

    data class Result(
        val ok: Boolean,
        val msg: String,
        /** 从云端存档恢复 = true；云端没存档、按账号现有卡片推断 = false。 */
        val fromArchive: Boolean = false,
        val selCount: Int = 0,
        val customCount: Int = 0,
        /** 恢复了多少个本机配置项（跨三个 prefs 合计）。 */
        val cfgCount: Int = 0,
        /** 前端 localStorage 快照（JSON 文本；空 = 存档里没有）。 */
        val lsJson: String = "",
        /**
         * ★ 3.20.64：逐项明细（「高级参数 43 项」「界面设置 12 项」…）。
         *
         * 为什么要有：用户 2026-10-30「清数据后没读到」—— 原来的回执只有一句
         * 「已从云端恢复：勾选 5 张、自定义卡 2 张、本机配置 43 项」，**看不出哪一类是 0**。
         * 现在把每一类单独列一行，缺哪一类当场就能看见，不用再猜。
         */
        val detail: List<String> = emptyList(),
    )

    // ── 前端快照（心跳上报，push 时一起带走）────────────────────────────

    /** 前端把筛过的 localStorage 快照丢进来（30 秒一次 / 页面隐藏时）。 */
    fun putLsSnapshot(ctx: Context, json: String) {
        try {
            if (json.length > 60_000) return              // 防御：不该这么大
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

    // ── 上传：本机配置 → 云端存档 ────────────────────────────────────────

    /**
     * 把本机配置推到云端存档（幂等，随时可调）。
     *
     * 调用时机：勾选/自定义卡变化、App 启动一次、恢复完成后、以及 App 侧 10 分钟心跳。
     * **启动那次很关键**：升级上来的老用户本机早有配置、云端还没存档，
     * 不补推一次，他将来重装就白丢 —— 而这正是这条需求要根治的事。
     */
    fun push(ctx: Context, uid: String): Boolean {
        if (uid.isEmpty()) return false
        return try {
            val json = build(ctx)
            if (!BemfaCards.ensureTopic(uid, TOPIC, NAME)) {
                AppLog.add("巴法云同步：存档主题建不出来（$TOPIC），本次不上传")
                return false
            }
            val packed = pack(json.toString())
            if (packed == null) {
                AppLog.add("巴法云同步：配置压缩失败，本次不上传")
                return false
            }
            val run = System.currentTimeMillis().toString()
            val parts = ArrayList<String>()
            var i = 0
            while (i < packed.length) {
                val end = minOf(i + CHUNK, packed.length)
                parts.add(packed.substring(i, end))
                i = end
            }
            for ((idx, part) in parts.withIndex()) {
                val msg = "QC2:" + run + ":" + idx + ":" + parts.size + ":" + part
                val body = "uid=" + enc(uid) + "&topic=" + enc(TOPIC) + "&type=1&msg=" + enc(msg)
                val txt = http(
                    "POST",
                    "https://apis.bemfa.com/va/postmsg",
                    body,
                    "application/x-www-form-urlencoded; charset=utf-8"
                ) ?: return false
                val code = try { JSONObject(txt).optInt("code", -1) } catch (_: Throwable) { -1 }
                if (code != 0) {
                    AppLog.add("巴法云同步：第 ${idx + 1}/${parts.size} 片存档失败 code=$code ${txt.take(100)}")
                    return false
                }
            }
            var cfgN = 0
            json.optJSONObject("cfg")?.let { c ->
                for (k in c.keys()) cfgN += (c.optJSONObject(k)?.length() ?: 0)
            }
            val lsN = json.optJSONObject("ls")?.length() ?: 0
            AppLog.add(
                "巴法云同步：配置已存档（${parts.size} 片 / ${packed.length} 字符 / 本机配置 $cfgN 项 / 前端 $lsN 项）"
            )
            true
        } catch (t: Throwable) {
            AppLog.add("巴法云同步：存档异常 ${t.javaClass.simpleName} ${t.message ?: ""}")
            false
        }
    }

    /**
     * ★★★ 3.20.66：把当前配置打成 JSON 文本 —— 给 [ConfFile] 写 `/sdcard/Download` 用。
     * 与云端存档**同一份结构**（同一个 [build]），所以恢复口径天然一致。
     */
    fun snapshotJson(ctx: Context): String = try {
        build(ctx).toString()
    } catch (_: Throwable) {
        ""
    }

    /**
     * ★★★ 3.20.66：从**本地文件**里的存档恢复（用户：「每次 APP 清除数据或者卸载重装，
     * 都先从这个里面扫一下配置」）。
     *
     * 与 [pull] 的区别：不联网、不需要 UID，因此拿不到"账号里真实存在哪些 topic"的列表。
     * 勾选的白名单改成「存档自己声明的 topic + 本机已知 topic」——
     * 宁可多订阅一个空主题（界面上是灰的，用户自己会去掉），
     * 也不能在清完数据后一张卡都恢复不出来。等用户填了 UID 点同步，会以云端为准自动纠正。
     *
     * @return null = 内容读不懂（版本不符 / 结构坏了）⇒ 调用方按"没有备份"处理
     */
    fun restoreFromFile(ctx: Context, raw: String): Result? {
        val o = try {
            JSONObject(raw)
        } catch (_: Throwable) {
            return null
        }
        val known = HashSet<String>()
        known.addAll(BemfaCards.ALL.map { it.topic })
        known.addAll(BemfaCards.RETIRED)
        known.addAll(BemfaCards.customs(ctx).map { it.topic })
        o.optJSONArray("cs")?.let { arr ->
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i)?.optString("t", "") ?: ""
                if (t.isNotEmpty()) known.add(t)
            }
        }
        return restore(ctx, raw, known.toList())
    }

    /** 本机配置 → 存档 JSON。 */
    private fun build(ctx: Context): JSONObject {        val sel = BemfaCards.selected(ctx)
        val cs = JSONArray()
        for (c in BemfaCards.customs(ctx)) {
            val o = JSONObject()
                .put("t", c.topic).put("n", c.name).put("a", c.action)
            if (c.args.isNotEmpty()) {
                val g = JSONObject()
                for ((k, v) in c.args) g.put(k, v)
                o.put("g", g)
            }
            cs.put(o)
        }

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
            .put("sel", sel.joinToString(","))
            .put("cs", cs)
            .put("cfg", cfg)
        if (lsObj != null) out.put("ls", lsObj)
        out.put("ts", System.currentTimeMillis() / 1000)
        return out
    }

    /** 一个 prefs 文件 → {"key":{"t":类型,"v":值}}；敏感项与大对象在这里被挡掉。 */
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
                    // ★ 3.20.68：图片类小样（icon_custom_b64）走单独的大上限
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
            // 只记 key 名（值是凭据，不进日志）
            AppLog.add("巴法云同步：$name 里 ${skipped.size} 项不备份 → ${skipped.joinToString(",")}")
        }
        return out
    }

    /** 加密库白名单项 → {"key":{"t":"s","v":明文}}；必须走 CredentialManager 拿明文。 */
    private fun dumpSecure(): JSONObject {
        val out = JSONObject()
        var hit = 0
        for (k in SECURE_KEYS) {
            val v = try {
                CredentialManager.get(k)
            } catch (_: Throwable) {
                ""
            }
            if (v.isEmpty() || v.length > MAX_STR) continue
            out.put(k, JSONObject().put("t", "s").put("v", v))
            hit++
        }
        AppLog.add("巴法云同步：加密库白名单 ${hit}/${SECURE_KEYS.size} 项有值（凭据类一律不进存档）")
        return out
    }

    /** 这条 key 要不要挡掉。 */
    private fun isBlocked(key: String): Boolean {
        val k = key.lowercase()
        if (k in BLOCK_EXACT) return true
        for (p in BLOCK_PREFIX) if (k.startsWith(p)) return true
        for (w in BLOCK_WORDS) if (k.contains(w)) return true
        return false
    }

    // ── 下载：云端存档 → 本机配置 ────────────────────────────────────────

    /**
     * 从云端把配置拉回本机（阻塞，勿在主线程调）。
     *
     * ⚠ 顺序死规定：**先写自定义卡表，再写勾选**。
     *   `BemfaCards.selected()` 会把"既不在固定表、也不在自定义表"的 topic 当场过滤掉，
     *   顺序反了，自定义卡的勾选一个都存不下来。
     */
    fun pull(ctx: Context, uid: String): Result {
        if (uid.isEmpty()) return Result(false, "请先填巴法云 UID")
        val cloud = BemfaCards.cloudTopics(uid)
            ?: return Result(false, "连不上巴法云（UID 或网络有问题）")
        // 存档主题不在 ⇒ 建一张空的，这次没有可恢复的、但下次就有了
        if (TOPIC !in cloud) {
            val made = BemfaCards.createTopic(uid, TOPIC, NAME)
            AppLog.add("巴法云同步：存档主题 ${if (made) "已建" else "建失败"}（$TOPIC）")
        }
        val raw = fetchArchive(uid)
            ?: return Result(false, "读云端存档失败（网络不通）")
        if (raw.isNotEmpty()) {
            restore(ctx, raw, cloud)?.let { return it }
            AppLog.add("巴法云同步：云端存档解析失败，改按账号现有卡片推断")
        }
        return infer(ctx, uid, cloud)
    }

    /**
     * 读存档主题里的最新一份存档（分片拼接 / 兼容老版单条 JSON）。
     * @return null = 请求失败（断网/超时）；"" = 读到了但里面没消息（从没存过）；其余 = 存档原文
     */
    private fun fetchArchive(uid: String): String? {
        val url = "https://apis.bemfa.com/va/getmsg?uid=" + enc(uid) +
                "&topic=" + enc(TOPIC) + "&type=1&num=" + GET_NUM
        val txt = http("GET", url, null, null) ?: return null

        data class Item(val msg: String, val unix: Long, val order: Int)
        data class Part(val idx: Int, val n: Int, val data: String)

        val items = ArrayList<Item>()
        try {
            val o = JSONObject(txt)
            val code = o.optInt("code", -1)
            // 40004 = 私钥或主题错误 = 主题还没建/没有消息 ⇒ 当"没有存档"，不当网络失败
            if (code != 0) return if (code == 40004) "" else null
            val arr = o.optJSONArray("data") ?: return ""
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val m = it.optString("msg", "")
                if (m.isEmpty()) continue
                items.add(Item(m, it.optLong("unix", 0L), i))
            }
        } catch (_: Throwable) {
            return null
        }
        if (items.isEmpty()) return ""

        // ① 分片格式：按 run 归组，取 unix 最大（同 unix 取出现靠后）的那一组
        val groups = LinkedHashMap<String, MutableList<Part>>()
        val runUnix = HashMap<String, Long>()
        val runOrder = HashMap<String, Int>()
        var legacy = ""
        var legacyUnix = -1L
        for (it in items) {
            if (!it.msg.startsWith("QC2:")) {
                if (it.msg.startsWith("{") && it.unix >= legacyUnix) {
                    legacy = it.msg
                    legacyUnix = it.unix
                }
                continue
            }
            val sp = it.msg.split(":", limit = 5)
            if (sp.size < 5) continue
            val run = sp[1]
            val idx = sp[2].toIntOrNull() ?: continue
            val n = sp[3].toIntOrNull() ?: continue
            groups.getOrPut(run) { ArrayList() }.add(Part(idx, n, sp[4]))
            if (it.unix > (runUnix[run] ?: -1L)) runUnix[run] = it.unix
            if (it.order > (runOrder[run] ?: -1)) runOrder[run] = it.order
        }
        var best: String? = null
        var bestScore = -1L
        for (run in groups.keys) {
            val score = (runUnix[run] ?: 0L) * 1000L + (runOrder[run] ?: 0).toLong()
            if (score > bestScore) { bestScore = score; best = run }
        }
        if (best != null) {
            val parts = groups[best] ?: emptyList()
            val n = parts.firstOrNull()?.n ?: 0
            if (n > 0 && parts.size >= n) {
                val ordered = parts.sortedBy { it.idx }
                if (ordered.map { p -> p.idx }.distinct().size == n) {
                    val sb = StringBuilder()
                    for (p in ordered) sb.append(p.data)
                    val out = unpack(sb.toString())
                    if (out != null) return out
                    AppLog.add("巴法云同步：存档分片解压失败（$n 片）")
                }
            }
            AppLog.add("巴法云同步：最新一组存档不完整（${parts.size}/$n 片），本次忽略")
        }
        // ② 老格式：单条纯 JSON
        return legacy
    }

    /** 存档 → 本机。返回 null = 这份存档读不懂（版本不符 / 结构坏了），交给调用方回退。 */
    private fun restore(ctx: Context, raw: String, cloud: List<String>): Result? {
        val o = try { JSONObject(raw) } catch (_: Throwable) { return null }
        val ver = o.optInt("v", -1)
        if (ver != 1 && ver != 2) return null

        // ① 自定义卡表
        val list = ArrayList<BemfaCards.Custom>()
        val arr = o.optJSONArray("cs")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val t = c.optString("t", "").trim()
                val n = c.optString("n", "").trim()
                val a = c.optString("a", "").trim()
                if (t.isEmpty() || n.isEmpty() || a.isEmpty()) continue
                val g = LinkedHashMap<String, String>()
                c.optJSONObject("g")?.let { ja ->
                    for (k in ja.keys()) g[k] = ja.optString(k, "")
                }
                list.add(BemfaCards.Custom(t, n, a, g))
            }
        }
        BemfaCards.setCustoms(ctx, list)

        // ② 勾选（必须在上一步之后）—— 只认账号里**真实存在**的 topic，
        //    否则会订阅一堆空主题，巴法云照样判失败、米家里全是离线。
        val selRaw = o.optString("sel", "")
        val wanted = selRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val alive = wanted.filter { it in cloud }.toSet()
        var note = ""
        if (alive.isNotEmpty()) {
            BemfaCards.setSelected(ctx, alive)
        } else if (wanted.isNotEmpty()) {
            note = "；存档里的卡片在云端已不存在，勾选未改动"
        }
        val dead = wanted.size - alive.size
        if (dead > 0) note += "；$dead 张云端已删"

        // ③ 本机三处 prefs（v2 才有）—— ★ 3.20.64：分门别类记账，回执要能逐项看见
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

        // ★★★ 3.20.68：**图片类配置只有"标记"没有"图"** —— 恢复完必须校验一遍
        //   ① 自定义桌面图标：存档里带 128px 小样（icon_custom_b64）⇒ 立刻重建出文件，
        //      否则图标设置里显示"自定义"但图是空白的；
        //   ② 桌面小组件背景图：**整张图不进存档**（几百 KB，塞进去会把分片数顶爆），
        //      只恢复了"用户选过自定义背景"这个标记 —— 图不在就如实回落纯色，并在回执里讲清楚。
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

        // ④ 前端 localStorage 快照（交给前端自己写回，原生不碰 WebView）
        val lsObj = o.optJSONObject("ls")
        val lsJson = lsObj?.toString() ?: ""
        val lsN = lsObj?.length() ?: 0
        val lsNames = ArrayList<String>()
        lsObj?.let { for (k in it.keys()) if (lsNames.size < 12) lsNames.add(k) }

        val ns = BemfaCards.selected(ctx).size
        val msg = "已从云端恢复：勾选 $ns 张、自定义卡 ${list.size} 张" +
                (if (cfgN > 0) "、本机配置 $cfgN 项" else "") +
                (if (lsJson.isNotEmpty()) "、界面设置 $lsN 项" else "") + note
        AppLog.add("巴法云同步：$msg")

        // ★ 3.20.64：逐项明细 —— 0 项的那一类也要列出来（"没恢复"比"少恢复"更需要被看见）
        val detail = ArrayList<String>()
        detail.add("卡片勾选 ${ns} 张" + if (list.isNotEmpty()) " / 自定义卡 ${list.size} 张" else "")
        detail.add("高级参数 ${nAdv} 项" + if (nAdv == 0) "（存档里没有）" else "")
        detail.add("车机/账号设置 ${nSec} 项" + if (nSec == 0) "（存档里没有）" else "")
        // ★ 3.20.68：小组件配置 + 图标 + 主题 —— 这三类是"用户自己调过、重装最想找回来"的
        detail.add("桌面小组件 ${nWid} 项" + if (nWid == 0) "（存档里没有 —— 键位/数据格要重选）" else "（键位 / 数据格 / 背景）")
        detail.add(
            when {
                customIconBack -> "桌面图标：自定义图已恢复"
                nTheme > 0 -> "桌面图标 / 配色 ${nTheme} 项（图标走的是内置那套或存档里没带自定义图）"
                else -> "桌面图标：未恢复（存档里没带自定义图）"
            }
        )
        if (bgNeedsRepick) detail.add("小组件自定义背景图不在存档里 → 已回落纯色底，需要重选一张图")
        detail.add(
            if (lsN > 0) "界面设置 ${lsN} 项：" + lsNames.joinToString("、")
            else "界面设置 0 项（存档里没有 —— 说明上传时前端还没把快照交上来）"
        )
        if (nRun > 0) detail.add("运行开关 ${nRun} 项（音效 / 通知 / 停扫场景 / WiFi-定时多场景等）")
        if (note.isNotEmpty()) detail.add(note.trimStart('；', ';'))

        return Result(true, msg, true, ns, list.size, cfgN, lsJson, detail)
    }

    /** 写回一个 prefs 文件，返回写了几项。 */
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
            AppLog.add("巴法云同步：写回 $name 失败 ${t.javaClass.simpleName}")
        }
        return n
    }

    /**
     * 写回加密库（只认 [SECURE_SET]）。
     *
     * ⚠ 必须在 `CredentialManager.init()` 之后调 —— pull 是在工作线程跑的，
     *   而 init 在 Application.onCreate 第一行就做了，正常顺序没问题。
     * ⚠ 写 `bemfa_uid` 时用户可能在界面上填了另一个 UID（他要从 A 账号存档恢复到 B 账号），
     *   那种情况**以存档为准**：他点同步的对象就是存档里的那份配置，跟着走才对。
     */
    private fun applySecure(one: JSONObject): Int {
        var n = 0
        var refused = 0
        for (k in one.keys()) {
            if (k !in SECURE_SET) { refused++; continue }
            val e = one.optJSONObject(k) ?: continue
            if (e.optString("t") != "s") continue
            val v = e.optString("v")
            if (v.isEmpty()) continue
            try {
                CredentialManager.put(k, v)
                n++
            } catch (_: Throwable) {
            }
        }
        if (refused > 0) AppLog.add("巴法云同步：存档里有 $refused 个非白名单项，已拒绝写回")
        return n
    }

    /**
     * 云端没有存档时的退路：按账号里**现有哪些卡**推断勾选。
     *
     * 升级上来的老用户第一次点同步就走这条 —— 自定义卡的执行动作在云端存不下来
     * （存档还没有），所以只能恢复固定卡；恢复完立刻补推一份存档，下次就是完整恢复。
     */
    private fun infer(ctx: Context, uid: String, cloud: List<String>): Result {
        val known = BemfaCards.ALL.map { it.topic }.toSet() +
                BemfaCards.RETIRED +
                BemfaCards.customs(ctx).map { it.topic }.toSet()
        val hit = cloud.filter { it in known }.toSet()
        if (hit.isEmpty()) {
            return Result(false, "账号里没有本 App 的卡片（${cloud.size} 个其它设备），无需同步")
        }
        BemfaCards.setSelected(ctx, hit)
        val ns = BemfaCards.selected(ctx).size
        val msg = "云端还没有配置存档，已按账号现有卡片恢复勾选 $ns 张（自定义卡的执行动作要重新选一次）"
        AppLog.add("巴法云同步：$msg")
        // 立刻补一份存档，下次重装就是完整恢复
        try { push(ctx, uid) } catch (_: Throwable) {}
        // ★ 3.20.64：这里必须说清楚"没有存档"—— 否则用户会以为其他三类也该恢复
        val detail = arrayListOf(
            "卡片勾选 $ns 张（按账号里现有卡片推断，不是存档）",
            "高级参数 0 项 —— 云端还没有存档，无从恢复",
            "界面设置 0 项 —— 云端还没有存档，无从恢复",
            "已顺手补推一份存档；以后重装/清数据再同步就是完整恢复",
        )
        return Result(true, msg, false, ns, BemfaCards.customs(ctx).size, 0, "", detail)
    }

    // ── 压缩 / Base64 ────────────────────────────────────────────────────

    private fun pack(s: String): String? = try {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(s.toByteArray(Charsets.UTF_8)) }
        Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    } catch (_: Throwable) {
        null
    }

    private fun unpack(b64: String): String? = try {
        val raw = Base64.decode(b64, Base64.NO_WRAP)
        GZIPInputStream(raw.inputStream()).use { String(it.readBytes(), Charsets.UTF_8) }
    } catch (_: Throwable) {
        null
    }

    // ── HTTP（离线构建不加任何依赖）──────────────────────────────────────

    private fun enc(s: String): String = try {
        URLEncoder.encode(s, "UTF-8")
    } catch (_: Throwable) {
        s
    }

    private fun http(method: String, urlStr: String, body: String?, contentType: String?): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection)
            conn.requestMethod = method
            conn.connectTimeout = 12_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "qinl-car")
            if (body != null) {
                conn.doOutput = true
                if (contentType != null) conn.setRequestProperty("Content-Type", contentType)
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        } catch (t: Throwable) {
            AppLog.add("巴法云同步：请求失败 ${t.javaClass.simpleName} ${t.message ?: ""}")
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }
}

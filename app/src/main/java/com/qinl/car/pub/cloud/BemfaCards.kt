package com.qinl.car.pub.cloud

import android.content.Context
import com.qinl.car.pub.AppLog
import com.qinl.car.pub.CredentialManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * ★★★ 2026-10-02（用户：「巴法云 ID 配置之后下面应该有个设置界面，他想点配置几个卡片，
 *   选上就行，选完之后显示正在建立或者是已开启状态。如果关闭一次再重新点开，就重新建立一次；
 *   重新建立的时候要保证卡片名称不能变，不然还得去小爱自定义训练里面重新配置」）。
 *
 * 把原先只在**服务器** bridge.py 里干的事搬进 App：
 *   · 建卡  POST https://pro.bemfa.com/v1/createTopic   {"uid","topic","type":1,"name"}
 *   · 删卡  POST https://pro.bemfa.com/v1/deleteTopic   {"uid","topic","type":1}
 *   · 列表  GET  https://apis.bemfa.com/vb/api/v2/allTopic?openID=<UID>&type=1
 * （参考实现见仓库 cloud/rebuild_cards.py，接口 2026-10-02 实测仍然有效。）
 *
 * ══ 三条硬约束 ══
 * 1. **卡名固定不变**：[ALL] 里的中文名与 动作表 的 CARD_NAMES 逐字一致。
 *    小爱自定义训练的「指令 → 设备」绑定认的就是这个名字，改名 = 训练全部失效。
 *    所以**已存在的卡一律跳过**，绝不 createTopic 覆盖 —— 连用户手改过的名字也不动
 *    （动作表 原话：「已存在的卡不覆盖，用户手改过的名字保持不动」）。
 * 2. **只碰表内的 topic**：删卡时若 topic 不在 [ALL] 里，直接跳过。
 *    用户在巴法云账号里可能还有别的设备，误删一次就是灾难。
 * 3. **建卡前先探针**：照 cloud/rebuild_cards.py 的安全顺序 ——
 *    先建一张探针卡并复查它真的出现在云端，不通过就**中止且不建任何卡**，
 *    避免「以为建好了、其实链路不通」。
 *
 * ⚠ 单张卡 = 单一功能，「关」方向一律无动作（动作表 定案）：
 *   这是防米家批量复位误触发的硬规则，建卡时不用管方向，语义由 App 侧 TOPIC_ACTIONS 决定。
 */
object BemfaCards {

    data class Card(val topic: String, val name: String, val desc: String)

    /**
     * ★ 固定卡片表（12 张）—— topic 与中文名必须与 动作表 的 T / CARD_NAMES 一致。
     *   改这里任何一个字，等于让用户的小爱训练失效。
     *
     * ★★★ 3.14.102（用户：「把所有卡片都建立成开关形式，不要做窗帘的那种开关，那种没用」）：
     *   巴法云/米家**按 topic 名字后三位判设备类型**（官方文档 speaker_mi.html）：
     *     001=插座 002=灯泡 003=风扇 004=传感器 005=空调 **006=开关** **009=窗帘**
     *   原先「解锁」用的是 `cardoor009` ⇒ 被当成**窗帘设备**，米家推送的是 `on#0`（带百分比位置），
     *   没有"点一下就动作"的按钮语义（实测日志 `cardoor009 收到「on#0」`）。
     *   现在改成 `cardoor006` = **开关**，其余 11 张本来就是 006。
     *   ⚠ **中文名「解锁」一个字没动** —— 小爱训练绑的是设备名，不是 topic。
     */
    val ALL: List<Card> = listOf(
        Card("carstart006", "启动车辆", "上电启动"),
        Card("carpower006", "熄火", "纯熄火，不捆绑其他动作"),
        Card("cartunk006", "开后备箱", "内部先解锁再开箱"),
        Card("carac18006", "空调18度", "18℃ / 10 分钟 / 3 档"),
        Card("carac006", "空调25度", "25℃ / 10 分钟 / 3 档"),
        Card("carac30006", "空调30度", "30℃ / 10 分钟 / 3 档"),
        Card("caracoff006", "关空调", "关闭空调"),
        Card("carflash006", "闪灯", "只闪灯，不鸣笛"),
        Card("carfind006", "寻车", "闪灯 + 鸣笛"),
        Card("cardoor006", "解锁", "开车门锁（★ 3.14.102 由 009 改为 006：开关设备）"),
        Card("carlock006", "锁车", "熄火 → 关空调 → 关窗 → 落锁"),
        Card("carwin006", "关车窗", "关闭四窗"),
    )

    /**
     * ★ 3.14.102：**已废弃的旧 topic → 新 topic**（改名对照表）。
     *
     *   `cardoor009` 是「解锁」的老名字（窗帘型）。改名的同时必须把旧卡删掉，
     *   否则巴法云账号里会同时存在"窗帘型的解锁"和"开关型的解锁"两张同名设备，
     *   米家里出现两个「解锁」，小爱训练会选错。
     *
     *   ⚠ 只删这一张老的；账号里其它设备一律不碰。
     */
    private val RETIRED_MAP: Map<String, String> = mapOf("cardoor009" to "cardoor006")

    /** 要清理的旧 topic 集合（见 [RETIRED_MAP]）。 */
    val RETIRED: Set<String> = RETIRED_MAP.keys

    private const val PREFS = "qinl_runtime"
    private const val KEY_SEL = "cards_selected"

    /**
     * 探针主题（与 12 张车控卡不冲突）。
     * ★ 3.14.102：`carprobe009` → **`carprobe006`** —— 009 是**窗帘**类型，
     *   建卡探针虽然几秒后就删，但那几秒里会被同步进米家、多出一个"重建探针"设备。
     *   改成 006（开关）后探针也干净。
     */
    private const val PROBE_TOPIC = "carprobe006"
    private const val PROBE_NAME = "重建探针"

    fun byTopic(t: String): Card? = ALL.firstOrNull { it.topic == t }

    /** 巴法云 UID（= MQTT clientId = 账号私钥）。 */
    fun uid(): String = try {
        CredentialManager.get(CredentialManager.BEMFA_UID).trim()
    } catch (_: Throwable) {
        ""
    }

    // ── 勾选（用户意图，只存本机）───────────────────────────────────────

    /**
     * 用户勾了哪几张卡；从未勾选过 → 默认全选（第一次用一键建齐）。
     *
     * ★ 3.14.102：**老配置自动迁移**。用户上次存的勾选里若有已废弃的 topic
     *   （`cardoor009`），在这里换成新 topic（`cardoor006`）——
     *   否则改名后那张卡会被 `byTopic != null` 过滤掉，
     *   用户不重新勾一次就永远建不出新的「解锁」。
     */
    fun selected(ctx: Context): Set<String> = try {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SEL, null)
        if (raw == null) {
            ALL.map { it.topic }.toSet()
        } else {
            val set = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
            for ((old, new) in RETIRED_MAP) if (set.remove(old)) set.add(new)
            set.filter { byTopic(it) != null }.toSet()
        }
    } catch (_: Throwable) {
        ALL.map { it.topic }.toSet()
    }

    fun setSelected(ctx: Context, topics: Set<String>) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_SEL, topics.joinToString(",")).apply()
        } catch (_: Throwable) {}
    }

    /** 给界面渲染用：12 张卡 + 本地勾选态（不联网）。 */
    fun tableJson(ctx: Context): String = try {
        val sel = selected(ctx)
        val arr = JSONArray()
        for (c in ALL) {
            arr.put(
                JSONObject()
                    .put("topic", c.topic)
                    .put("name", c.name)
                    .put("desc", c.desc)
                    .put("sel", sel.contains(c.topic))
            )
        }
        JSONObject().put("cards", arr).toString()
    } catch (_: Throwable) {
        "{\"cards\":[]}"
    }

    // ── 云端读写 ──────────────────────────────────────────────────────

    /** 拉云端已有卡（阻塞，勿在主线程调）。失败（UID 错/网络不通）返回 null。 */
    fun cloudTopics(uid: String): List<String>? {
        if (uid.isEmpty()) return null
        val txt = http(
            "GET",
            "https://apis.bemfa.com/vb/api/v2/allTopic?openID=$uid&type=1",
            null
        ) ?: return null
        return try {
            val root = JSONObject(txt)
            var node: Any? = root.opt("data")
            if (node is JSONObject) node = node.opt("data")   // 有的版本套两层 data
            val arr = node as? JSONArray
            if (arr != null) {
                val out = ArrayList<String>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val t = o.optString("topic", "")
                    if (t.isNotEmpty()) out.add(t)
                }
                out
            } else if (root.optInt("code", -1) == 0) {
                emptyList()          // 成功但账号里一张卡都没有
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun create(uid: String, topic: String, name: String): Boolean {
        val body = JSONObject()
            .put("uid", uid).put("topic", topic).put("type", 1).put("name", name)
            .toString()
        val txt = http("POST", "https://pro.bemfa.com/v1/createTopic", body) ?: return false
        return try { JSONObject(txt).optInt("code", -1) == 0 } catch (_: Throwable) { false }
    }

    private fun delete(uid: String, topic: String): Boolean {
        val body = JSONObject().put("uid", uid).put("topic", topic).put("type", 1).toString()
        val txt = http("POST", "https://pro.bemfa.com/v1/deleteTopic", body) ?: return false
        return try { JSONObject(txt).optInt("code", -1) == 0 } catch (_: Throwable) { false }
    }

    // ── 开启 / 关闭 ───────────────────────────────────────────────────

    /**
     * 开启：把 [want] 里**云端缺的**卡建出来（已有的跳过，名字原样不动）。
     * @param onStep (topic, 文案, 是否成功, 已完成数, 总数)
     * @return 全部成功 = true
     */
    fun enable(
        uid: String,
        want: List<String>,
        onStep: (String, String, Boolean, Int, Int) -> Unit
    ): Boolean {
        val total = want.size
        if (total == 0) {
            onStep("", "没有勾选任何卡片", false, 0, 0)
            return false
        }
        val cloud = cloudTopics(uid)
        if (cloud == null) {
            onStep("", "读不到云端卡片列表 —— 巴法云 UID 是否正确？网络通不通？", false, 0, total)
            return false
        }
        val missing = want.filter { it !in cloud }
        onStep("", "云端已有 ${cloud.size} 张，本次需新建 ${missing.size} 张", true, 0, total)

        // ★ 3.14.102：先清掉**已废弃的旧 topic**（改名前的窗帘型「解锁」= cardoor009），
        //   否则米家里会同时冒出两个「解锁」。
        val retired = cloud.filter { it in RETIRED }
        for (t in retired) {
            if (delete(uid, t)) {
                onStep(t, "已清理改名前的老卡「$t」", true, 0, total)
                AppLog.add("小爱卡片：已删除废弃 topic $t")
            } else {
                onStep(t, "老卡「$t」删除失败，请在巴法云控制台手动删除，否则米家会有两个同名设备", false, 0, total)
            }
            try { Thread.sleep(350) } catch (_: InterruptedException) {}
        }

        // ★ 探针：先证明「建卡」这条路真的通，再动真格（照 rebuild_cards.py 的安全顺序）
        if (missing.isNotEmpty()) {
            val created = create(uid, PROBE_TOPIC, PROBE_NAME)
            val seen = if (created) cloudTopics(uid)?.contains(PROBE_TOPIC) == true else false
            try { delete(uid, PROBE_TOPIC) } catch (_: Throwable) {}
            if (!seen) {
                onStep("", "建卡链路自检失败，已中止（一张卡都没动，旧配置安全）", false, 0, total)
                return false
            }
        }

        var done = 0
        var allOk = true
        for (t in want) {
            val c = byTopic(t) ?: continue          // 只认表内的卡
            if (t in cloud) {
                done++
                onStep(t, "已存在，保持原名不动", true, done, total)
                continue
            }
            if (create(uid, c.topic, c.name)) {
                done++
                onStep(t, "已建立「${c.name}」", true, done, total)
            } else {
                allOk = false
                onStep(t, "建立失败（云端没接受）", false, done, total)
            }
            try { Thread.sleep(350) } catch (_: InterruptedException) {}
        }

        // 复查：建完再拉一次列表，缺一张都算没成功
        val after = cloudTopics(uid)
        if (after != null) {
            val miss = want.filter { it !in after }
            if (miss.isNotEmpty()) {
                allOk = false
                onStep("", "复查仍有 ${miss.size} 张没建上：${miss.joinToString("、")}", false, done, total)
            }
        }
        AppLog.add("小爱卡片：开启完成 ok=$allOk 目标=${want.size} 张")
        return allOk
    }

    /**
     * 关闭：删除 [want] 里的卡（再开启时会按**固定名字**重建）。
     * ⚠ 只删 [ALL] 表内的 topic —— 账号里其它设备一律不动。
     */
    fun disable(
        uid: String,
        want: List<String>,
        onStep: (String, String, Boolean, Int, Int) -> Unit
    ): Boolean {
        val targets = want.filter { byTopic(it) != null }
        val total = targets.size
        if (total == 0) {
            onStep("", "没有勾选任何卡片", false, 0, 0)
            return false
        }
        var done = 0
        var allOk = true
        for (t in targets) {
            val c = byTopic(t)!!
            if (delete(uid, c.topic)) {
                done++
                onStep(t, "已删除「${c.name}」", true, done, total)
            } else {
                allOk = false
                onStep(t, "删除失败", false, done, total)
            }
            try { Thread.sleep(350) } catch (_: InterruptedException) {}
        }
        AppLog.add("小爱卡片：关闭完成 ok=$allOk 目标=$total 张")
        return allOk
    }

    // ── HTTP（HttpURLConnection，离线构建不加依赖）──────────────────────

    private fun http(method: String, urlStr: String, body: String?): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection)
            conn.requestMethod = method
            conn.connectTimeout = 12_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "qinl-car")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        } catch (t: Throwable) {
            AppLog.add("小爱卡片：请求失败 ${t.javaClass.simpleName} ${t.message ?: ""}")
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }
}

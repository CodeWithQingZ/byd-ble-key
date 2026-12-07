package com.qinl.car.pub

import android.text.TextUtils
import org.json.JSONArray
import org.json.JSONObject

/**
 * 车型图 URL 仓库（复刻官方 3.26.117）。
 *
 * 车况 JSON 里会夹带车型图片 URL（字段散布在 picMain / pic_set / autoImg / carImg /
 * 数字 key "45" 等位置）。本类负责：
 *  1. [extract] 从任意深度的车况 JSON 里把图片 URL 抽出来；
 *  2. [persist] 去重 + 换车型判断后写入 [CredentialManager]（car_img_url / car_img_model）；
 *  3. [get] 供桌面小组件 [CarWidgetProvider] 读取并下载显示。
 *
 * 只存 URL 字符串，不下载、不解码 —— 下载与位图缓存归 Provider 管，职责分离。
 */
object CarImageStore {
    private const val K_URL = "car_img_url"
    private const val K_MODEL = "car_img_model"
    private const val K_FETCH_AT = "car_img_fetch_at"

    /** ★ 老配对补图（用户 2026-12-06「本地没有这个的时候才调用一次就好，不要每次车况都拿」）：
     *  本次进程是否已主动补拉过一次车型图。老配对用户 plate/model 都已存在 → 117 原生
     *  那条 `fetchKeyMaterial → getVehicleInfo` 路不会走 → 车型图 URL 永远进不来。
     *  现在本地无图时补拉一次 vehicleInfo()；无论成功失败都只拉这一次，绝不每次车况都拉。
     *  进程重启后自动重置（失败的话下次开 App 再给一次机会）。内存态，不落盘。 */
    @Volatile var backfillTried: Boolean = false

    /** 明确的车型图字段名（命中即高分）。顺序即优先级。 */
    private val IMG_KEYS = arrayOf(
        "picMain", "pic_set", "picSet",
        "autoImg", "autoImage", "carImg", "carImage", "vehicleImg", "vehicleImage",
        "modelImg", "modelImage", "imgUrl", "imageUrl", "picUrl", "picture",
        "frontImage", "frontImg", "carPicture", "autoPicture", "photoUrl",
        "bannerImg", "bgImg", "homeImg", "posterUrl", "coverUrl",
    )
    /** 泛化图片字段名（次优先）。 */
    private val GENERIC_KEYS = arrayOf("image", "img", "pic", "photo", "banner", "bg", "home", "logo", "icon", "thumb", "poster", "cover", "avatar")

    /** 从车况 JSON 抽取车型图 URL；depth 限制递归深度（默认 8）。 */
    @JvmOverloads
    fun extract(node: Any?, depth: Int = 8): String {
        if (node == null || depth < 0) return ""
        // 优先取明确的车型图字段
        when (node) {
            is JSONObject -> {
                for (k in IMG_KEYS) {
                    if (node.isNull(k)) continue
                    val v = extractUrlLoose(node.opt(k), depth - 1)
                    if (!TextUtils.isEmpty(v)) return v
                }
                // 数字 key（官方车况里 45° 车模常挂在 key "45" / "0"）
                for (k in arrayOf("45", "0")) {
                    if (node.isNull(k)) continue
                    val v = extractUrlLoose(node.opt(k), depth - 1)
                    if (!TextUtils.isEmpty(v)) return v
                }
                if (depth <= 0) return ""
                // 递归所有字段（宽松兜底）
                val it = node.keys()
                while (it.hasNext()) {
                    val k = it.next() ?: continue
                    val v = extractAny(node.opt(k), depth - 1)
                    if (!TextUtils.isEmpty(v)) return v
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val v = extractUrl(node.opt(i), depth - 1)
                    if (!TextUtils.isEmpty(v)) return v
                }
            }
            is Map<*, *> -> {
                for (k in IMG_KEYS) {
                    val v = extractUrlLoose(node[k], depth - 1)
                    if (!TextUtils.isEmpty(v)) return v
                }
                for (k in arrayOf("45", "0")) {
                    val v = extractUrlLoose(node[k], depth - 1)
                    if (!TextUtils.isEmpty(v)) return v
                }
                if (depth <= 0) return ""
                for ((_, value) in node) {
                    val v = extractAny(value, depth - 1)
                    if (!TextUtils.isEmpty(v)) return v
                }
            }
            is Collection<*> -> {
                for (value in node) {
                    val v = extractUrl(value, depth - 1)
                    if (!TextUtils.isEmpty(v)) return v
                }
            }
            is String -> {
                // ★ 3.26.117 严格对齐：值若是以 { / [ 开头的 JSON 字符串（如车况里的
                //   vehicleConfig.latestConfig / vehicleSet 那段嵌套 JSON 文本），
                //   117 的 extract 会 new JSONObject(s)/JSONArray(s) 再递归进去。
                //   release 旧实现只 normalize 判 URL，永远穿不透这层 → 车型图抽不到。
                val v = fromJsonString(node, depth)
                if (!TextUtils.isEmpty(v)) return v
                return normalize(node)
            }
        }
        return ""
    }

    /** ★ 3.26.117：把以 { / [ 开头的字符串当 JSON 再递归解析（穿透 latestConfig 这类嵌套串）。 */
    private fun fromJsonString(s: String, depth: Int): String {
        if (depth <= 0) return ""
        val t = s.trim()
        if (t.isEmpty()) return ""
        return try {
            when {
                t.startsWith("{") -> extract(JSONObject(t), depth - 1)
                t.startsWith("[") -> extract(JSONArray(t), depth - 1)
                else -> ""
            }
        } catch (_: Throwable) { "" }
    }

    /** 单个值是否是一个合法图片 URL —— 或直接就是字符串 URL，或在容器里继续找。 */
    private fun extractUrl(value: Any?, depth: Int): String {
        if (value == null || depth < 0) return ""
        if (value is String) {
            val s = normalize(value)
            return if (looksLikeImage(s)) s else ""
        }
        // 容器里可能嵌着 {45: "...jpg"}，继续递归但只认图片
        return when (value) {
            is JSONObject, is JSONArray, is Map<*, *>, is Collection<*> -> extractImageOnly(value, depth)
            else -> ""
        }
    }

    /** 只找图片 URL 的递归（用于字段值），跳过对泛字段名的宽松匹配。 */
    private fun extractImageOnly(value: Any?, depth: Int): String {
        if (value == null || depth < 0) return ""
        when (value) {
            is JSONObject -> {
                for (k in IMG_KEYS) {
                    if (value.isNull(k)) continue
                    val s = normalize(value.opt(k) as? String ?: "")
                    if (looksLikeImage(s)) return s
                }
                for (k in arrayOf("45", "0")) {
                    val s = normalize(value.opt(k) as? String ?: "")
                    if (looksLikeImage(s)) return s
                }
                val it = value.keys()
                while (it.hasNext()) {
                    val r = extractImageOnly(value.opt(it.next()), depth - 1)
                    if (!TextUtils.isEmpty(r)) return r
                }
            }
            is JSONArray -> {
                for (i in 0 until value.length()) {
                    val r = extractImageOnly(value.opt(i), depth - 1)
                    if (!TextUtils.isEmpty(r)) return r
                }
            }
            is Map<*, *> -> {
                for ((_, v) in value) {
                    if (v is String) {
                        val s = normalize(v)
                        if (looksLikeImage(s)) return s
                    } else {
                        val r = extractImageOnly(v, depth - 1)
                        if (!TextUtils.isEmpty(r)) return r
                    }
                }
            }
            is Collection<*> -> {
                for (v in value) {
                    val r = extractImageOnly(v, depth - 1)
                    if (!TextUtils.isEmpty(r)) return r
                }
            }
            is String -> {
                // ★ 3.26.117：picMain/lastestConfig 的值可能是 JSON 字符串，二次解析递归
                return fromJsonString(value, depth - 1)
            }
        }
        return ""
    }

    /** 明确字段命中：只要是 http(s) URL 就接受（不强制图片后缀）。 */
    private fun extractUrlLoose(value: Any?, depth: Int): String {
        if (value == null || depth < 0) return ""
        if (value is String) {
            val s = normalize(value)
            val low = s.lowercase()
            return if (low.startsWith("http://") || low.startsWith("https://")) s else ""
        }
        return extractImageOnly(value, depth - 1)
    }

    /** 宽松抽取（递归兜底）：找任意 http(s) 图片。 */
    private fun extractAny(value: Any?, depth: Int): String {
        if (value == null || depth < 0) return ""
        if (value is String) {
            val s = normalize(value)
            if (looksLikeImage(s)) return s
            // ★ 3.26.117：JSON 字符串（latestConfig 等）二次解析后递归
            return fromJsonString(value, depth - 1)
        }
        val r = extractImageOnly(value, depth)
        if (!TextUtils.isEmpty(r)) return r
        return when (value) {
            is JSONObject -> {
                val it = value.keys()
                while (it.hasNext()) {
                    val x = extractAny(value.opt(it.next()), depth - 1)
                    if (!TextUtils.isEmpty(x)) return x
                }
                // ★ 3.26.117 打分兜底：递归都没命中时，对 {key:url} 逐项打分取最高分，
                //   避免抽到 banner/icon/thumb 这类装饰图。
                val cands = ArrayList<Pair<String, String>>()
                val arr = value.keys()
                while (arr.hasNext()) {
                    val k = arr.next() ?: continue
                    cands.add(k to (value.opt(k)?.toString()?.trim() ?: ""))
                }
                scorePick(cands)
            }
            is JSONArray -> {
                for (i in 0 until value.length()) {
                    val x = extractAny(value.opt(i), depth - 1)
                    if (!TextUtils.isEmpty(x)) return x
                }
                ""
            }
            is Map<*, *> -> {
                for ((k, v) in value) {
                    val x = extractAny(v, depth - 1)
                    if (!TextUtils.isEmpty(x)) return x
                }
                scorePick(value.map { (k, v) -> (k?.toString() ?: "") to (v?.toString()?.trim() ?: "") })
            }
            else -> ""
        }
    }

    /** ★ 3.26.117 选图打分：按字段名 + URL 特征给候选打分，取最高分。
     *  正向词 car/model/vehicle/auto；泛图词 img/pic/photo/banner…；图片后缀；BYD 官方域。 */
    private fun imageScore(key: String, url: String): Int {
        val k = key.lowercase()
        val u = url.lowercase()
        val isCarWord = listOf("car", "model", "vehicle", "auto").any { k.contains(it) }
        val isImgWord = listOf("img", "pic", "photo", "image", "banner", "bg", "home", "logo", "icon", "thumb", "poster", "cover", "avatar").any { k.contains(it) }
        val isImgExt = listOf(".jpg", ".jpeg", ".png", ".webp", ".gif").any { u.contains(it) }
        val isBydDomain = u.contains("byd.auto") || u.contains("bydauto") || (u.contains("byd") && u.contains("cdn"))
        return when {
            isCarWord && isImgExt -> 5
            isCarWord -> 4
            isImgWord && isImgExt -> 3
            !isImgWord && !isImgExt -> if (isBydDomain) 1 else 0
            else -> 2
        }
    }

    /** 打分选择器：从 (key,value) 候选里取 imageScore 最高且是合法 http(s) URL 的那个。 */
    private fun scorePick(candidates: List<Pair<String, String>>): String {
        var best = ""
        var bestScore = -1
        for ((k, v) in candidates) {
            if (!isHttpUrl(v)) continue
            val sc = imageScore(k, v)
            if (sc > bestScore) {
                bestScore = sc
                best = normalize(v)
            }
        }
        return best
    }

    private fun isHttpUrl(s: String): Boolean {
        val low = s.lowercase()
        return low.startsWith("http://") || low.startsWith("https://")
    }

    /** 是否像一个 http(s) 图片地址。 */
    private fun looksLikeImage(s: String): Boolean {
        if (s.isEmpty()) return false
        val low = s.lowercase()
        if (!(low.startsWith("http://") || low.startsWith("https://"))) return false
        return low.contains(".webp") || low.contains(".gif") || low.contains(".jpg") ||
            low.contains(".jpeg") || low.contains(".png") || low.contains("image") ||
            low.contains("/pic") || low.contains("car") || low.contains("byd")
    }

    /** URL 规范化：//host → https://host，去掉首尾空白。 */
    fun normalize(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return ""
        if (s.startsWith("//")) s = "https:$s"
        return s
    }

    /** 已抽取并持久化的车型图 URL（空串=还没有）。 */
    fun get(): String = try { CredentialManager.get(K_URL, "").trim() } catch (_: Throwable) { "" }

    /** 当前车型指纹（用于判断是否换车型）。 */
    fun modelFp(): String = try { CredentialManager.get(K_MODEL, "").trim() } catch (_: Throwable) { "" }

    /**
     * 持久化抽到的 URL。
     * @param url 抽到的图片 URL（空串=本次未抽到，保留旧图）
     * @param modelFp 车型指纹
     * @param force true=忽略换车型/TTL 判断直接覆盖
     * @return 实际写入的 URL
     */
    @JvmOverloads
    fun persist(url: String, modelFp: String, force: Boolean = false): String {
        val old = get()
        val normalized = normalize(url)
        if (normalized.isEmpty()) {
            // 本次没抽到：保留旧图，只打点
            try { CredentialManager.put(K_FETCH_AT, System.currentTimeMillis().toString()) } catch (_: Throwable) {}
            AppLog.add("[车型图] 本次未抽到 URL → 保留旧图(${if (old.isEmpty()) "无" else "已在用"})")
            return old
        }
        val modelChanged = !modelFp.isBlank() && modelFp != modelFp()
        // ★ 3.26.117 原生语义：force=false 时「已有旧图 + 同车型」一律不覆盖，
        //   与新旧 URL 是否相同无关。原实现只有在 URL 完全相同时才跳过，导致
        //   probeAccountCarImage（force=false）用 117 打分抽出的蓝唐通用图
        //   覆盖掉 refreshVehicleInfo（force=true）刚写入的实车图。改回 117 语义后，
        //   只有 force=true（主动换实车图）或换车型才能覆盖。
        if (!force && !modelChanged && old.isNotEmpty()) {
            AppLog.add("[车型图] 命中但未覆盖（force=false / 已有旧图 / 同车型）")
            return old
        }
        try {
            CredentialManager.put(K_URL, normalized)
            CredentialManager.put(K_MODEL, modelFp)
            CredentialManager.put(K_FETCH_AT, System.currentTimeMillis().toString())
            AppLog.add("[车型图] 写入 45° 车模图：${normalized.take(120)}")
        } catch (e: Throwable) {
            AppLog.add("[车型图] 落盘失败：${e.message}")
        }
        return normalized
    }

    fun clear() {
        try {
            CredentialManager.put(K_URL, "")
            CredentialManager.put(K_MODEL, "")
            CredentialManager.put(K_FETCH_AT, "")
        } catch (_: Throwable) {}
        // ★ 换账号/换车后重置补图标记：给新账号一次重新补拉车型图的机会。
        backfillTried = false
    }
}

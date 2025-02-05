package com.qinl.car.pub

import android.content.Context
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

/**
 * ★★★ 3.21.37（用户 2026-11-06）：
 *   「把更新日志做成服务器实时更新的，不内置固定死，每次打开 APP 拉一下。
 *    如果服务器不可用，就显示服务器故障，暂时不可用。
 *    把 Q&A 文件在设置里面做一个常见问题解答按钮，点开之后就是这个文件，
 *    把这个文件放到服务器，和日志一样，服务器更新。」
 *
 * ══════════════════ 为什么不在前端直接拉 ══════════════════
 *   页面跑在 WebView 里，origin 是 file://（或 appassets）—— 直接 XHR 到
 *   `http://YOUR_SERVER_IP/...` 是跨域，服务端没有 CORS 头，会被浏览器直接拦掉，
 *   而且报错信息只有一句 "Failed to fetch"，用户看到的就是白屏。
 *   ⇒ 一律走原生：原生拿、原生校验、原生落盘，前端只读结果。
 *
 * ══════════════════ 缓存策略（用户的「服务器故障就明说」）══════════════════
 *   · 拉到了   → 覆盖本地，state=ok
 *   · 拉不到、本地有上次的 → state=stale，前端照常显示旧内容，但顶部挂一行
 *     「服务器暂时连不上，下面是上次取到的内容」—— 不假装成功。
 *   · 拉不到、本地什么都没有（首次安装 / 刚清过数据）→ state=fail，
 *     前端整块替换成「服务器故障，暂时不可用」+ 重试按钮。
 *   ★ 不做「内置一份兜底数据」—— 那正是用户要去掉的「固定死」。
 *
 * ══════════════════ 体积 ══════════════════
 *   changelog.json 96KB（gzip 39KB）、qa.json 13KB（gzip 5.7KB）。
 *   服务端支持 gzip，这里带上 Accept-Encoding 并自己解。
 */
object DocsStore {

    const val CHANGELOG = "changelog"
    const val QA = "qa"

    private const val BASE = "http://YOUR_SERVER_IP/YOUR_RELAY_TOKEN"
    private const val CONNECT_MS = 8_000
    private const val READ_MS = 12_000
    private const val MAX_BYTES = 512 * 1024
    private const val DIR = "docs"

    private val exec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "docs-fetch").apply { isDaemon = true }
    }

    @Volatile private var busy = false
    @Volatile private var lastTryAt = 0L

    /** 进程内缓存：避免每次桥调用都去读 96KB 文件。 */
    private val memBody = HashMap<String, String>()
    private val memAt = HashMap<String, Long>()
    private val memErr = HashMap<String, String>()

    private fun dir(ctx: Context): File = File(ctx.applicationContext.filesDir, DIR).apply { mkdirs() }

    private fun fileOf(ctx: Context, kind: String): File = File(dir(ctx), if (kind == CHANGELOG) "changelog.json" else "qa.json")

    private fun metaOf(ctx: Context, kind: String): File = File(dir(ctx), if (kind == CHANGELOG) "changelog.meta" else "qa.meta")

    // ───────────────────────── 读 ─────────────────────────

    /** 文档正文；没有则空串。 */
    fun body(ctx: Context, kind: String): String {
        memBody[kind]?.let { return it }
        val s = try {
            val f = fileOf(ctx, kind)
            if (f.isFile && f.length() in 1..MAX_BYTES.toLong()) f.readText(Charsets.UTF_8) else ""
        } catch (_: Throwable) {
            ""
        }
        memBody[kind] = s
        return s
    }

    /** 上次成功拉到的时间（毫秒）；0 = 从未成功。 */
    fun savedAt(ctx: Context, kind: String): Long {
        memAt[kind]?.let { return it }
        val t = try { metaOf(ctx, kind).readText().trim().toLongOrNull() ?: 0L } catch (_: Throwable) { 0L }
        memAt[kind] = t
        return t
    }

    /** 上次失败原因；空 = 上次是成功的。 */
    fun lastError(ctx: Context, kind: String): String {
        memErr[kind]?.let { return it }
        val e = try {
            val f = File(dir(ctx), (if (kind == CHANGELOG) "changelog" else "qa") + ".err")
            if (f.isFile) f.readText(Charsets.UTF_8).trim() else ""
        } catch (_: Throwable) {
            ""
        }
        memErr[kind] = e
        return e
    }

    /**
     * 给 WebBridge.docs() 用的一整包状态 —— 前端一次拿全，不用来回问。
     * 同步、只读内存/本地文件，不联网。
     */
    fun json(ctx: Context): String = try {
        val out = org.json.JSONObject()
        out.put("base", BASE)
        for (k in listOf(CHANGELOG, QA)) {
            val b = body(ctx, k)
            val at = savedAt(ctx, k)
            val err = lastError(ctx, k)
            val o = org.json.JSONObject()
            o.put("state", when {
                b.isNotEmpty() && err.isEmpty() -> "ok"      // 拉到了，且上次是成功的
                b.isNotEmpty() -> "stale"                    // 有内容，但最近一次没拉到
                err.isNotEmpty() -> "fail"                   // 什么都没有，最近一次也失败
                else -> "empty"                              // 还没开始拉
            })
            o.put("at", at)
            o.put("err", err)
            o.put("bytes", b.length)
            o.put("body", b)
            out.put(k, o)
        }
        out.toString()
    } catch (t: Throwable) {
        org.json.JSONObject().put("error", t.message ?: "docs failed").toString()
    }

    // ───────────────────────── 拉 ─────────────────────────

    /**
     * 后台把两份都拉一遍。多次调用会合并（busy 期间直接忽略）。
     * ★ 不重试、不轮询：「打开 App 时拉一次」+「6 点 / 19 点各一次」就是全部时机，
     *   失败就等下一次，绝不在后台反复打自己的服务器。
     */
    fun refreshAll(ctx: Context, why: String, minIntervalMs: Long = 0L) {
        val app = ctx.applicationContext
        if (busy) return
        /* ★ 进程可能一天被重建几十次（后台服务被拉起、被系统清理后自愈），
           每次重建都算「打开 App」—— 96KB 反复拉就成了白烧流量。
           10 分钟内已经成功过就不再拉；用户感知不到（还是同一份内容）。 */
        if (minIntervalMs > 0) {
            val lastOk = maxOf(savedAt(app, CHANGELOG), savedAt(app, QA))
            if (lastOk > 0L && System.currentTimeMillis() - lastOk < minIntervalMs) return
        }
        busy = true
        lastTryAt = System.currentTimeMillis()
        exec.execute {
            try {
                val a = fetchAndStore(app, CHANGELOG)
                val b = fetchAndStore(app, QA)
                AppLog.add("文档拉取（$why）：更新日志 " + (if (a) "成功" else "失败") +
                    " · 常见问题 " + (if (b) "成功" else "失败"))
            } catch (t: Throwable) {
                AppLog.add("文档拉取异常（$why）：" + (t.message ?: t.javaClass.simpleName))
            } finally {
                busy = false
            }
        }
    }

    /** 上一次尝试的时间，前端「重试」按钮用它做节流提示。 */
    fun lastTry(ctx: Context): Long = lastTryAt

    private fun fetchAndStore(ctx: Context, kind: String): Boolean {
        val path = if (kind == CHANGELOG) "/changelog" else "/qa"
        val s = fetch(BASE + path)
        return try {
            if (s != null) {
                val f = fileOf(ctx, kind)
                val tmp = File(f.parentFile, f.name + ".tmp")
                tmp.writeText(s, Charsets.UTF_8)
                if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
                metaOf(ctx, kind).writeText(System.currentTimeMillis().toString())
                File(dir(ctx), (if (kind == CHANGELOG) "changelog" else "qa") + ".err").delete()
                memBody[kind] = s
                memAt[kind] = System.currentTimeMillis()
                memErr[kind] = ""
                true
            } else {
                File(dir(ctx), (if (kind == CHANGELOG) "changelog" else "qa") + ".err")
                    .writeText("连不上服务器")
                memErr[kind] = "连不上服务器"
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** 拉一个 URL，返回正文；任何异常 / 非 200 / 超长 / 不是 JSON 一律 null。 */
    private fun fetch(url: String): String? {
        var c: HttpURLConnection? = null
        try {
            c = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_MS
                readTimeout = READ_MS
                instanceFollowRedirects = true
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("User-Agent", "qinl-car-docs/" + Build.VERSION.SDK_INT)
            }
            if (c.responseCode != 200) return null
            val gz = c.contentEncoding?.contains("gzip", ignoreCase = true) == true
            val input = if (gz) GZIPInputStream(c.inputStream) else c.inputStream
            val buf = ByteArrayOutputStream(64 * 1024)
            input.use { i ->
                val b = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = i.read(b)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_BYTES) return null
                    buf.write(b, 0, n)
                }
            }
            val s = String(buf.toByteArray(), Charsets.UTF_8)
            // 服务端已经校验过一次；这里再判一遍，防中间被插了别的东西。
            org.json.JSONObject(s)
            return s
        } catch (_: Throwable) {
            return null
        } finally {
            try { c?.disconnect() } catch (_: Throwable) {}
        }
    }
}

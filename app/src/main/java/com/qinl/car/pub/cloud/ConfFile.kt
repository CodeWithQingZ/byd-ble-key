package com.qinl.car.pub.cloud

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.qinl.car.pub.AppLog
import java.io.File

/**
 * ★★★ 3.20.66（用户 2026-10-30 原话）：
 *   「你把备份后的配置记录文件放到 **sdcard/download** 目录下呀。每次 APP 清除数据或者卸载重装。
 *     都先从这个里面扫一下配置。**我没有配置 就默认没有**。」
 *
 * ══ 为什么要有它（云端存档已经做了，为什么再加一份本地）══
 *   · 巴法云存档要**先填 UID、再点同步** —— 清完数据打开 App 是一片空白，用户得先想起 UID。
 *   · 本地文件不依赖任何账号、任何网络：清数据/重装后第一次打开，App 自己就去 Download 里找。
 *   ⇒ 两份互为备份：本地文件先兜（免配置），巴法云存档兜"换手机 / 文件被删"。
 *
 * ══ 为什么能跨"卸载重装"活下来 ══
 *   `/sdcard/Download` 是**公共目录**，不属于 App 私有空间，卸载不会删。
 *   Android 10+ 用 MediaStore.Downloads 写入（**不需要任何权限**，
 *   也不需要 MANAGE_EXTERNAL_STORAGE —— 千万别为了这个去申请"所有文件访问"，
 *   那会过应用商店审核且吓用户）；Android 9 及以下退回直接写文件（要 WRITE_EXTERNAL_STORAGE）。
 *
 * ══ ⚠ 里面装什么 ══
 *   与巴法云存档**完全同一份 JSON**（[BemfaSync] 的 build 结果）：
 *   卡片勾选 / 自定义卡 / 高级参数 / 运行时开关 / 界面设置快照。
 *   凭据（比亚迪账号密码、蓝牙钥匙密钥）**一律不进** —— 那是 [BemfaSync.SECURE_KEYS] 白名单在把关，
 *   本地文件复用同一个 build，所以口径天然一致（死命令三：凭据不落盘）。
 *
 * ══ ⚠ 什么情况下**不**恢复（用户：「我没有配置 就默认没有」）══
 *   文件不存在 / 空 / 解析不出来 / 版本不认识 ⇒ 直接当作"没有备份"，一个字都不改本机配置，
 *   日志里如实写「没有本地备份」。绝不拿"默认值"去覆盖、也绝不假装恢复成功。
 */
object ConfFile {

    /** 固定文件名（用户能在文件管理器里直接看到、自己删掉就等于"不要恢复"）。 */
    const val NAME = "qinl-car-conf.json"

    /** 明文 JSON 的 MIME。 */
    private const val MIME = "application/json"

    /**
     * ★★★ 3.21.24（用户 2026-11-04「卸载后我新装没有给我恢复之前的设置，然后又生成了一个那个文件」）：
     *
     * **启动恢复没跑完之前，一个字都不许往 Download 写。**
     *
     * 原来是一条真竞态（而且必然发生）：
     *   `QinlApp.onCreate` 里「启动恢复」扔在后台线程，而「自动备份」由 WebView 起来后
     *   前端的第一次 `bemfaTouch` 触发；后者比前者快的时候，会先用**当前（默认）配置**
     *   把 `Download/qinl-car-conf.json` 就地覆盖，接着恢复线程才去读 —— 读到的就是
     *   刚写进去的那份默认值，于是"恢复成功但配置是空的"，用户看起来就是"没恢复"。
     *
     * 修法：进程启动即为 true，`autoRestore` 无论走哪个分支都必须在 finally 里置 false。
     * 这期间 `save()` 直接跳过并记日志（日志里能清楚看到"因为恢复未完成而跳过"）。
     */
    @Volatile
    private var bootRestorePending = true

    /** 兜底用：超过这个时长恢复线程还没收尾，就认为它没了，别再挡备份。 */
    private val gateAt = android.os.SystemClock.elapsedRealtime()
    private const val GATE_MAX_MS = 30_000L

    /** 上一次 `load()` 是否发生了**异常**（区别于"文件不存在"，后者正常返回 null）。 */
    @Volatile
    private var lastLoadError: String = ""

    /** 恢复是否已经做过（存在 prefs 里；清数据会一起清掉，正好是我们想要的）。 */
    private const val PREFS = "qinl_runtime"
    private const val KEY_DONE = "conf_file_restored_at"
    private const val KEY_REPORT = "conf_file_restore_report"
    private const val KEY_REPORT_OK = "conf_file_restore_ok"
    private const val KEY_LS_PENDING = "conf_file_restore_ls"

    /**
     * ★★★ 3.20.67（用户 2026-10-30）：「**app 首次安装第一次启动自动读取备份**」。
     *
     * 本机"第一次启动"标记。只要它不在，就说明这台手机上这个 App 从没跑过
     * （首装 / 清数据 / 卸载重装都算；升级上来的老用户如果 qinl_runtime 里没这个键，
     *  也会走一次恢复 —— 而那份备份就是他自己的配置，等于原样读回，不会丢东西）。
     */
    private const val KEY_FIRST_BOOT = "conf_first_boot_at"

    // ── 写 ──────────────────────────────────────────────────────────────

    /**
     * 把配置 JSON 写到 Download。幂等：同名文件直接覆盖（不留 `(1)(2)` 副本，
     * 否则重装后不知道该读哪个）。
     *
     * @return 写到哪儿了（给日志用）；null = 失败
     */
    fun save(ctx: Context, json: String): String? {
        // ★★★ 3.21.24：恢复还没跑完 ⇒ 这次不写。见 bootRestorePending 的说明。
        //   30 秒兜底：万一恢复线程根本没被拉起来，也不能让备份永远停摆。
        if (bootRestorePending &&
            android.os.SystemClock.elapsedRealtime() - gateAt < GATE_MAX_MS) {
            AppLog.add("配置备份：启动恢复尚未完成 → 本次跳过写盘（避免把旧备份覆盖成当前值）")
            return null
        }
        return try {
            /* ★★★ 3.21.24：拿到「所有文件访问」就直接用 File API 写 —— 这是唯一能让备份
               在**卸载后存活**的写法。MediaStore 那条路写出来的文件 owner 是本包，
               卸载时会被 MediaProvider 连文件一起清掉（这正是"重装后又生成一个新文件"的成因）。 */
            if (hasAllFiles()) saveDirect(ctx, json)
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) saveMediaStore(ctx, json)
            else saveLegacy(ctx, json)
        } catch (t: Throwable) {
            AppLog.add("配置备份：写 Download 失败 ${t.javaClass.simpleName} ${t.message ?: ""}")
            null
        }
    }

    // ── 「所有文件访问」直写通道（卸载后仍存活）──────────────────────────

    /** 是否已授予 MANAGE_EXTERNAL_STORAGE（Android 11+ 才能查；10 及以下一律走 MediaStore）。 */
    fun hasAllFiles(): Boolean = try {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()
    } catch (_: Throwable) {
        false
    }

    private fun dlDir(): File {
        @Suppress("DEPRECATION")
        return Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    }

    /**
     * 直写 Download（需 MANAGE_EXTERNAL_STORAGE）。
     *
     * ⚠ 顺序很关键：**必须先用临时文件写好内容，再摘掉 MediaStore 里的旧条目**。
     *   `ContentResolver.delete()` 会把物理文件一起删掉 —— 先删再写，万一写失败备份就没了。
     *   摘条目的原因：只要这个文件还挂在 MediaStore 里、owner 是本包，
     *   卸载时系统照样会删它，直写就白做了。
     */
    private fun saveDirect(ctx: Context, json: String): String? {
        val dir = dlDir()
        if (!dir.exists() && !dir.mkdirs()) return null
        val f = File(dir, NAME)
        val tmp = File(dir, "$NAME.tmp")
        tmp.writeText(json, Charsets.UTF_8)
        detachFromMediaStore(ctx)          // 摘掉本包名下的旧条目（会连旧文件一起删）
        if (!tmp.renameTo(f)) {
            // rename 失败（跨挂载点 / 被占用）→ 直接覆盖写，再删临时文件
            f.writeText(json, Charsets.UTF_8)
            tmp.delete()
        }
        return f.absolutePath
    }

    /** 删掉 MediaStore 里 owner = 本包的备份条目，让文件变成"系统不认领"的普通文件。 */
    private fun detachFromMediaStore(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val ids = ArrayList<Long>()
            ctx.contentResolver.query(
                base,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.OWNER_PACKAGE_NAME),
                "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                arrayOf("qinl-car-conf%.json"),
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val owner = try { c.getString(1) } catch (_: Throwable) { null } ?: ""
                    if (owner == ctx.packageName) ids.add(c.getLong(0))
                }
            }
            for (id in ids) {
                try {
                    ctx.contentResolver.delete(
                        Uri.withAppendedPath(base, id.toString()), null, null
                    )
                } catch (_: Throwable) {}
            }
            if (ids.isNotEmpty()) {
                AppLog.add("配置备份：已摘掉 ${ids.size} 个 MediaStore 旧条目（让文件在卸载后存活）")
            }
        } catch (t: Throwable) {
            AppLog.add("配置备份：摘 MediaStore 条目失败 ${t.javaClass.simpleName}")
        }
    }

    /** Android 10+：走 MediaStore.Downloads（免权限、卸载不清）。 */
    private fun saveMediaStore(ctx: Context, json: String): String? {
        val resolver = ctx.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val bytes = json.toByteArray(Charsets.UTF_8)

        // 先找已有的同名条目：找到就**就地覆盖**（openOutputStream "wt" 会截断）
        findUri(ctx)?.let { uri ->
            val ok = try {
                resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                true
            } catch (_: Throwable) {
                false
            }
            if (ok) return "Download/$NAME"
            // 覆盖失败（条目被系统归档 / 只读）→ 删掉重建
            try { resolver.delete(uri, null, null) } catch (_: Throwable) {}
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, NAME)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = resolver.insert(collection, values) ?: return null
        resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: return null
        // 写完才把 IS_PENDING 清掉（Q+ 才有；直接 insert 写入的条目默认已可读，这里兜一层）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (_: Throwable) {}
        }
        return "Download/$NAME"
    }

    /** Android 9 及以下：直接写文件（需要 WRITE_EXTERNAL_STORAGE，manifest 里已有）。 */
    private fun saveLegacy(ctx: Context, json: String): String? {
        @Suppress("DEPRECATION")
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists() && !dir.mkdirs()) return null
        val f = File(dir, NAME)
        f.writeText(json, Charsets.UTF_8)
        return f.absolutePath
    }

    // ── 读 ──────────────────────────────────────────────────────────────

    /** 读回配置 JSON。null = 没有备份 / 读不出来（调用方据此"就默认没有"）。 */
    fun load(ctx: Context): String? {
        lastLoadError = ""
        return try {
            /* ★★★ 3.21.24：有「所有文件访问」就**先直读** —— 那份是卸载后活下来的真备份；
               MediaStore 里那份（如果还有）是旧的、可能已被清掉。 */
            if (hasAllFiles()) {
                val f = File(dlDir(), NAME)
                if (f.exists() && f.length() > 0L) {
                    AppLog.add("配置备份：直读 Download/$NAME（${f.length()} 字节）")
                    return f.readText(Charsets.UTF_8)
                }
                AppLog.add("配置备份：直读没找到 Download/$NAME → 再试 MediaStore")
            }
            val txt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) loadMediaStore(ctx) else loadLegacy()
            if (txt.isNullOrBlank()) null else txt
        } catch (t: Throwable) {
            /* ★ 3.21.24：这里必须把"读取异常"和"文件不存在"分开记 ——
               前者可能是 MediaStore 还没就绪（刚开机/刚装完），重试一次就好；
               后者才是真的没有备份。混在一起会让一次偶发异常永久放弃恢复。 */
            lastLoadError = t.javaClass.simpleName + " " + (t.message ?: "")
            AppLog.add("配置备份：读 Download 失败 $lastLoadError")
            null
        }
    }

    private fun loadMediaStore(ctx: Context): String? {
        val uri = findUri(ctx) ?: return null
        return ctx.contentResolver.openInputStream(uri)?.use { String(it.readBytes(), Charsets.UTF_8) }
    }

    private fun loadLegacy(): String? {
        @Suppress("DEPRECATION")
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val f = File(dir, NAME)
        return if (f.exists() && f.length() > 0) f.readText(Charsets.UTF_8) else null
    }

    /**
     * 在 MediaStore 里找我们那个文件。
     *
     * ★★★ 3.21.24：**先精确同名，再退回前缀模糊。**
     *   原来只有一条 `LIKE 'qinl-car-conf%.json'` + `DATE_MODIFIED DESC` ——
     *   目录里只要存在 `qinl-car-conf(1).json` 这种副本（用户手动复制/文件管理器另存），
     *   而它的修改时间更新，就会**读到副本**而不是主文件。主文件才是自动备份持续在写的那份。
     */
    private fun findUri(ctx: Context): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val col = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        fun queryOne(nameSel: String, args: Array<String>, order: String?): Uri? = try {
            ctx.contentResolver.query(base, col, nameSel, args, order)?.use { c ->
                if (!c.moveToFirst()) null
                else Uri.withAppendedPath(
                    base, c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)).toString()
                )
            }
        } catch (_: Throwable) {
            null
        }
        // ① 精确同名（自动备份写的就是这个，永远优先）
        queryOne("${MediaStore.MediaColumns.DISPLAY_NAME} = ?", arrayOf(NAME), null)?.let { return it }
        // ② 退回前缀匹配（用户手动复制出来的 (1) 副本也认，取最新的那个）
        return queryOne(
            "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
            arrayOf("qinl-car-conf%.json"),
            "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
        )
    }

    // ── 首次运行自动恢复 ────────────────────────────────────────────────

    /**
     * 是不是"第一次启动"。
     *
     * ★ 3.20.67 改口径（用户：「app 首次安装第一次启动自动读取备份」）：
     *   判据只有一条 —— `qinl_runtime` 里没有 [KEY_FIRST_BOOT]。
     *   清数据 / 卸载重装后 prefs 清零 ⇒ 立刻变回"第一次"；而正常运行过的机器一定有这个键，
     *   所以要恢复到只可能发生在"真的没跑过"的时候。
     *
     * ⚠ 3.20.66 用的"加密库里没有 ble_target_mac"这条判据**已撤**：
     *   它把"从没认过车"当成了"新装"，而认车跟清数据没有必然关系（用户可能装了很久还没配对车），
     *   于是老用户的配置会被判成新装。（本条是用户明确要求改的，不要再退回去。）
     */
    fun looksLikeFreshInstall(ctx: Context): Boolean {
        return try {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val done = sp.getLong(KEY_DONE, 0L) > 0L
            val booted = sp.getLong(KEY_FIRST_BOOT, 0L) > 0L
            !done && !booted
        } catch (_: Throwable) {
            false
        }
    }

    /** 记下"本机已经启动过一次"，之后不再自动恢复（除非再清数据）。 */
    private fun markFirstBoot(ctx: Context) {
        try {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (sp.getLong(KEY_FIRST_BOOT, 0L) <= 0L) {
                sp.edit().putLong(KEY_FIRST_BOOT, System.currentTimeMillis()).apply()
            }
        } catch (_: Throwable) {}
    }

    /**
     * 首次运行 → 去 Download 找备份并恢复。**必须在后台线程调**（要读文件 + 写 prefs + 解密）。
     *
     * ★★★ 3.21.24 两个真 Bug 在这里一起修掉（用户 2026-11-04
     *   「卸载后我新装没有给我恢复之前的设置，然后又生成了一个那个文件」）：
     *
     *   ① **顺序反了**：原来先 `markFirstBoot` 再 `load`。`load` 一旦抛异常（刚装完
     *      MediaStore 还没索引完、或 Downloads 集合暂时不可查询），被 catch 成 null，
     *      就走到"没有本地备份 → markDone"这条路上 —— 一次性窗口被白白消耗，
     *      下次启动 `looksLikeFreshInstall` 已经为 false，**永远不会再试**。
     *      现在：先读，读到了再标记；读取**异常**（不是"不存在"）时重试 3 次。
     *
     *   ② **会被自己覆盖**：见 [bootRestorePending]。恢复没跑完之前 [save] 直接跳过。
     *
     * @return true = 真恢复了
     */
    fun autoRestore(ctx: Context): Boolean {
        try {
            return autoRestoreInner(ctx)
        } finally {
            bootRestorePending = false
        }
    }

    private fun autoRestoreInner(ctx: Context): Boolean {
        if (!looksLikeFreshInstall(ctx)) {
            AppLog.add("配置备份：本机不是首次启动 → 跳过自动恢复（Download/$NAME 不动）")
            return false
        }
        AppLog.add("配置备份：判定为首次启动 → 开始查 Download/$NAME")

        /* 最多 3 次：只在"读取异常"时重试（文件不存在不重试，那是真的没有）。 */
        var raw: String? = null
        var reads = 0
        while (reads < 3) {
            reads++
            raw = load(ctx)
            if (raw != null) break
            if (lastLoadError.isEmpty()) break            // 正常返回 null = 文件不存在
            AppLog.add("配置备份：第 $reads 次读取异常（$lastLoadError）→ 2 秒后重试")
            try { Thread.sleep(2000L) } catch (_: InterruptedException) { break }
        }

        if (raw == null) {
            markFirstBoot(ctx)
            if (lastLoadError.isNotEmpty()) {
                // 真读不出来：**不写 done**，只是这次没恢复成；下次清数据/重装还有机会
                markFail(ctx, "读 Download 出错：$lastLoadError")
            } else {
                markDone(ctx, "没有本地备份（Download/$NAME 不存在）", ok = false)
            }
            return false
        }

        val r = try { BemfaSync.restoreFromFile(ctx, raw) } catch (t: Throwable) {
            AppLog.add("配置备份：恢复过程异常 ${t.javaClass.simpleName} ${t.message ?: ""}")
            null
        }
        if (r == null) {
            markFirstBoot(ctx)
            markDone(ctx, "本地备份读不懂（格式/版本不认识），已忽略", ok = false)
            AppLog.add("配置备份：$NAME 解析失败 → 按新装处理，不改任何配置")
            return false
        }

        markFirstBoot(ctx)
        markDone(ctx, r.msg, ok = true)
        AppLog.add("配置备份：✅ 已从 Download/$NAME 恢复 → ${r.msg}")
        // ★ 3.20.67：自定义图标是**文件**（filesDir/icon_custom.png），重装后没了；
        //   存档里带的是 192px 小样（qinl_runtime/icon_custom_b64）⇒ 恢复完立刻重建文件。
        try { com.qinl.car.pub.IconSwitcher.restoreCustom(ctx) } catch (_: Throwable) {}
        // 界面设置快照留给前端取走（开机时 WebView 还没起，不能就地写 localStorage）
        if (r.lsJson.isNotEmpty()) {
            try {
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_LS_PENDING, r.lsJson).apply()
            } catch (_: Throwable) {}
        }
        return true
    }

    private fun markDone(ctx: Context, report: String, ok: Boolean) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_DONE, System.currentTimeMillis())
                .putString(KEY_REPORT, report)
                .putBoolean(KEY_REPORT_OK, ok)
                .apply()
        } catch (_: Throwable) {}
    }

    /** 只写报告、不写 done —— 用于"读取异常"这种还可以再试的情况。 */
    private fun markFail(ctx: Context, report: String) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_REPORT, report)
                .putBoolean(KEY_REPORT_OK, false)
                .apply()
        } catch (_: Throwable) {}
    }

    /**
     * 前端启动后来取一次「本次开机从本地备份恢复了什么」。
     * 返回 {"report":"…","ls":"…","ok":0/1,"pending":0/1}（取过一次就清掉，避免每次进设置页都弹）。
     *
     * ★ 3.21.24：加 `ok` —— 前端原来不管成败都弹「已从手机备份恢复：…」，
     *   失败时屏幕上会变成「已从手机备份恢复：没有本地备份（Download/… 不存在）」，自相矛盾。
     * 加 `pending` —— 恢复线程还没跑完时前端来取会拿到空，此时前端应稍后再取（见 app.js 的轮询）。
     */
    fun takePending(ctx: Context): String {
        return try {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val report = sp.getString(KEY_REPORT, "") ?: ""
            val ls = sp.getString(KEY_LS_PENDING, "") ?: ""
            val ok = sp.getBoolean(KEY_REPORT_OK, false)
            if (report.isNotEmpty() || ls.isNotEmpty()) {
                sp.edit().remove(KEY_REPORT).remove(KEY_LS_PENDING).remove(KEY_REPORT_OK).apply()
            }
            org.json.JSONObject()
                .put("report", report)
                .put("ls", ls)
                .put("ok", if (ok) 1 else 0)
                .put("pending", if (bootRestorePending) 1 else 0)
                .toString()
        } catch (_: Throwable) {
            "{\"report\":\"\",\"ls\":\"\",\"ok\":0,\"pending\":0}"
        }
    }

    /* ★ 3.20.67：「立即备份」按钮已删（用户：「修改完自动保存备份」）。
       原 backupNow(ctx) 是那个按钮的唯一调用方，一并删除；写文件的能力仍在 [save]，
       由 WebBridge.bemfaArchive 在每次配置改动后自动调用。 */
}

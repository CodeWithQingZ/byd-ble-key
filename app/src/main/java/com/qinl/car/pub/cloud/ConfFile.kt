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
 * ══ 为什么要有它 ══
 *   · 本地文件不依赖任何账号、任何网络：清数据/重装后第一次打开，App 自己就去 Download 里找。
 *
 * ══ 为什么能跨"卸载重装"活下来 ══
 *   `/sdcard/Download` 是**公共目录**，不属于 App 私有空间，卸载不会删。
 *   Android 10+ 用 MediaStore.Downloads 写入（**不需要任何权限**，
 *   也不需要 MANAGE_EXTERNAL_STORAGE —— 千万别为了这个去申请"所有文件访问"，
 *   那会过应用商店审核且吓用户）；Android 9 及以下退回直接写文件（要 WRITE_EXTERNAL_STORAGE）。
 *
 * ══ ⚠ 里面装什么 ══
 *   高级参数 / 运行时开关 / 桌面小组件配置 / 界面设置快照（[ConfSnapshot] 的 build 结果）。
 *   凭据（比亚迪账号密码、蓝牙钥匙密钥）**一律不进** —— 那是 [ConfSnapshot] 的白名单在把关
 *   （死命令三：凭据不落盘）。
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
     *   前端的第一次 `putLsSnapshot` 触发；后者比前者快的时候，会先用**当前（默认）配置**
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
    private const val KEY_TRIES = "conf_file_restore_tries"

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
            /* ★★★ 3.21.38：先写**免权限**那份（Android/media），它是"卸载重装 + 没授权"
               唯一确定能读回来的副本 —— 详见 [mediaDir] 的说明。Download 那份照旧写，
               两份互为兜底：media 被 ROM 清掉时靠 Download，Download 读不到时靠 media。 */
            var path: String? = null
            try {
                path = saveMediaSide(ctx, json)
            } catch (t: Throwable) {
                AppLog.add("配置备份：写 Android/media 失败 ${t.javaClass.simpleName} ${t.message ?: ""}")
            }
            try {
                /* ★★★ 3.21.24：拿到「所有文件访问」就直接用 File API 写 —— 这是唯一能让备份
                   在**卸载后存活**的写法。MediaStore 那条路写出来的文件 owner 是本包，
                   卸载时会被 MediaProvider 连文件一起清掉（这正是"重装后又生成一个新文件"的成因）。 */
                val dl = if (hasAllFiles()) saveDirect(ctx, json)
                else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) saveMediaStore(ctx, json)
                else saveLegacy(ctx, json)
                if (path == null) path = dl
            } catch (t: Throwable) {
                AppLog.add("配置备份：写 Download 失败 ${t.javaClass.simpleName} ${t.message ?: ""}")
            }
            path
        } catch (t: Throwable) {
            AppLog.add("配置备份：写盘失败 ${t.javaClass.simpleName} ${t.message ?: ""}")
            null
        }
    }

    // ── 免权限通道：Android/media/<pkg> ──────────────────────────────────

    /**
     * ★★★ 3.21.38（用户 2026-11-06「授权了文件管理，卸载之后配置还是不可以恢复」）：
     *
     * 真根因是**两条断链同时成立**，所以只开权限救不回来：
     *
     *   ① 重装后「所有文件访问」**被系统撤销**（特殊权限，卸载即清），[hasAllFiles] = false
     *      ⇒ 直读 Download 那条路整条跳过。
     *   ② 3.21.24 为了"让文件在卸载后存活"，[saveDirect] 会调 [detachFromMediaStore] 把
     *      MediaStore 条目摘掉（`ContentResolver.delete` 连物理文件一起删）。条目没了，
     *      而我们**没有声明 READ_EXTERNAL_STORAGE**（manifest 里 WRITE 也是 maxSdk=28），
     *      Android 10+ 按包隔离 ⇒ MediaStore 查询返回 0 行，**不是异常，是空**。
     *   ③ 空结果走到 [autoRestoreInner] 的"真的没有备份"分支 ⇒ 写死 done + first_boot
     *      ⇒ [looksLikeFreshInstall] 永远 false，用户**之后再去授权也不会重试**。
     *
     * 修法：加一条**不依赖任何授权**的通道 —— `Android/media/<pkg>/`。
     *   · 免权限：这是 App 自己的 media 目录，File API 直接读写，不需要 MANAGE / READ；
     *   · 卸载不清：系统只清 `Android/data` 与 `Android/obb`，`Android/media` 保留；
     *   · 重装首启即可读，不用用户先去点授权。
     *
     * ⚠ 不保证所有 ROM 都守规矩（个别定制 ROM 会顺带清 media）⇒ 所以是**双写**，
     *   Download 那份仍是主备份，这条只是"更快、更稳、免授权"的那条命。
     */
    @Suppress("DEPRECATION")
    private fun mediaDir(ctx: Context): File? = try {
        ctx.getExternalMediaDirs()?.firstOrNull { it != null }
    } catch (_: Throwable) {
        null
    }

    /**
     * ★ 3.21.38：启动时确保 media 副本存在。
     *
     * 场景：用户从 3.21.37 及更早升级上来，磁盘上只有 Download 里那份（owner=本包）。
     * 如果他**升级后没改任何设置**就直接卸载，media 那份从来没被写过 —— 白修。
     * 所以进程启动补一次。已有就跳过（不重复写盘）。
     *
     * @return true = 这次补写了
     */
    @Synchronized
    fun ensureMediaCopy(ctx: Context): Boolean {
        return try {
            val d = mediaDir(ctx) ?: return false
            val f = File(d, NAME)
            if (f.exists() && f.length() > 0L) return false
            val j = ConfSnapshot.snapshotJson(ctx)
            if (j.isEmpty() || j.length < 8) return false
            /* ⚠ 只在**真的配置过**的时候才落盘：全新安装的机器也会打出一份"默认配置"，
               写下去之后重装会读回来并提示"已恢复"，其实一个值都没变 —— 那是骗人。
               所以要求 cfg 里至少有一项。 */
            val cfgN = try {
                val o = org.json.JSONObject(j)
                var n = 0
                o.optJSONObject("cfg")?.let { c ->
                    for (k in c.keys()) n += (c.optJSONObject(k)?.length() ?: 0)
                }
                n
            } catch (_: Throwable) {
                0
            }
            if (cfgN <= 0) return false
            val p = saveMediaSide(ctx, j)
            if (p != null) AppLog.add("配置备份：已在 Android/media 补建一份副本（$p）")
            p != null
        } catch (t: Throwable) {
            AppLog.add("配置备份：补建 media 副本失败 ${t.javaClass.simpleName}")
            false
        }
    }

    private fun saveMediaSide(ctx: Context, json: String): String? {
        val d = mediaDir(ctx) ?: return null
        if (!d.exists() && !d.mkdirs()) return null
        val f = File(d, NAME)
        val tmp = File(d, "$NAME.tmp")
        tmp.writeText(json, Charsets.UTF_8)
        if (!tmp.renameTo(f)) {
            f.writeText(json, Charsets.UTF_8)
            tmp.delete()
        }
        return f.absolutePath
    }

    private fun loadMediaSide(ctx: Context): String? {
        val d = mediaDir(ctx) ?: return null
        val f = File(d, NAME)
        return if (f.exists() && f.length() > 0L) f.readText(Charsets.UTF_8) else null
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
                // ★ 条10（审查报告）：openOutputStream 返回 null 时原来无异常 → ok=true
                //   → 备份没写却报成功、还跳过「删掉重建」分支。null 也算失败，走重建。
                val os = resolver.openOutputStream(uri, "wt")
                    ?: throw java.io.IOException("openOutputStream=null")
                os.use { it.write(bytes) }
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
            /* ★★★ 3.21.38：**免权限副本优先**。这是"卸载重装 + 用户还没授权"时唯一能读到的
               一份（media 目录不需要任何权限）。文件不存在就往下走，不算异常。 */
            val media = try { loadMediaSide(ctx) } catch (t: Throwable) {
                lastLoadError = "media:" + t.javaClass.simpleName + " " + (t.message ?: "")
                AppLog.add("配置备份：读 Android/media 失败 ${t.javaClass.simpleName}")
                null
            }
            if (!media.isNullOrBlank()) {
                AppLog.add("配置备份：读到 Android/media 副本（${media.length} 字符）")
                return media
            }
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
    @Synchronized
    fun autoRestore(ctx: Context): Boolean {
        try {
            return autoRestoreInner(ctx, force = false)
        } finally {
            bootRestorePending = false
        }
    }

    /**
     * ★★★ 3.21.38：上次没恢复成功时，允许再来一次。
     *
     * 为什么必须有：3.21.24 之前的写法里，只要 [load] 返回 null（哪怕是因为**没权限、
     * MediaStore 按包隔离查不到**这种"不是异常的空"），就会被当成"真的没有备份"，
     * 当场写死 done —— 之后用户再去开「所有文件访问」也永远不会重试。
     * 用户 2026-11-06 报的「授权了文件管理，卸载之后配置还是不可以恢复」就是这条。
     *
     * 调用点：进程启动（[QinlApp]）、用户从系统设置授权回来（WebBridge 的 confRestoreNow）。
     * 上限 5 次，避免用户真的没备份时每次开机都白读一遍。
     */
    @Synchronized
    fun retryIfPending(ctx: Context): Boolean {
        return try {
            if (bootRestorePending) return false
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (sp.getLong(KEY_DONE, 0L) > 0L) return false
            val tries = sp.getInt(KEY_TRIES, 0)
            if (tries >= 5) {
                AppLog.add("配置备份：已重试 $tries 次仍未恢复成功 → 不再自动重试")
                return false
            }
            sp.edit().putInt(KEY_TRIES, tries + 1).apply()
            AppLog.add("配置备份：上次没恢复成功 → 第 ${tries + 1}/5 次重试")
            /* ★ 恢复期间必须重新关掉写盘闸门，否则前端的 confArchive 会拿"还没恢复的
               当前配置"把备份覆盖掉 —— 那正是 3.21.24 修掉的那条竞态。 */
            bootRestorePending = true
            try {
                autoRestoreInner(ctx, force = true)
            } finally {
                bootRestorePending = false
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * ★ 3.21.38：用户主动点「立刻从手机备份恢复一次」。
     *
     * 与 [retryIfPending] 的区别：不看次数上限（用户亲手点的，就给他试）；
     * 但**恢复成功过就不再动** —— 否则会把用户现在改好的配置冲回旧存档。
     *
     * @return `{"ok":0/1,"already":0/1,"report":"…"}`
     */
    @Synchronized
    fun restoreNow(ctx: Context): String {
        val sp = try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            null
        }
        val doneBefore = sp?.getLong(KEY_DONE, 0L) ?: 0L
        val okBefore = sp?.getBoolean(KEY_REPORT_OK, false) ?: false
        if (doneBefore > 0L && okBefore) {
            return "{\"ok\":0,\"already\":1,\"report\":\"这台手机已经恢复过一次了\"}"
        }
        val ok = try {
            bootRestorePending = true
            autoRestoreInner(ctx, force = true)
        } catch (_: Throwable) {
            false
        } finally {
            bootRestorePending = false      // 手动跑完也要放开写盘闸门
        }
        val report = try { sp?.getString(KEY_REPORT, "") ?: "" } catch (_: Throwable) { "" }
        val err = lastLoadError
        val j = org.json.JSONObject()
            .put("ok", if (ok) 1 else 0)
            .put("already", 0)
            .put("report", if (report.isNotEmpty()) report else if (err.isNotEmpty()) "读取出错：$err" else "没有找到备份文件")
        return j.toString()
    }

    private fun autoRestoreInner(ctx: Context, force: Boolean): Boolean {
        if (!force && !looksLikeFreshInstall(ctx)) {
            AppLog.add("配置备份：本机不是首次启动 → 跳过自动恢复（Android/media 与 Download 都不动）")
            return false
        }
        AppLog.add("配置备份：开始查备份（Android/media → Download → MediaStore）")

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
            if (lastLoadError.isNotEmpty()) {
                /* ★★★ 3.21.38：读**出错**时绝不能写 first_boot —— 那是"以后别再试了"的意思。
                   只记失败并保留窗口，等下次进程启动 / 用户授权回来再走 [retryIfPending]。 */
                markFail(ctx, "读备份出错：$lastLoadError")
                AppLog.add("配置备份：读取出错，保留重试窗口（不写 first_boot）")
            } else {
                markFirstBoot(ctx)
                markDone(ctx, "没有本地备份（Android/media 与 Download 都没有 $NAME）", ok = false)
            }
            return false
        }

        val r = try { ConfSnapshot.restoreFromFile(ctx, raw) } catch (t: Throwable) {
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
        AppLog.add("配置备份：✅ 已从本地备份恢复（$NAME）→ ${r.msg}")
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
                .remove(KEY_TRIES)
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
            /* ★★★ 3.26.80（用户 2026-11-27「自定义配置：会反复自己恢复」）：
               ⚠ 这里原来连 KEY_REPORT_OK 一起删了 —— 那是**唯一**能证明
               「这台手机已经成功恢复过」的持久事实。删掉之后：
                 · [restoreNow] 的 already 判据（done>0 && ok）永远不成立
                   ⇒ 已经恢复过的机器再触发一次恢复，就会拿备份里的旧值
                     把用户**当前**配置整份盖回去（注释写着"恢复成功过就不再动"，
                     实现却做不到）；
                 · 设置页 confBakState 的 ok 变 0 ⇒ 明明恢复成功过，界面却显示
                   「没找到备份文件」，按钮也重新变可点。
               只清一次性的提示（report / ls），ok 留着。 */
            if (report.isNotEmpty() || ls.isNotEmpty()) {
                sp.edit().remove(KEY_REPORT).remove(KEY_LS_PENDING).apply()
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

    /**
     * ★ 3.21.38：设置页要能看见「到底恢复没恢复、为什么没恢复」。
     * 原来只有一个开关状态，用户报"没恢复"时界面上什么都看不到，只能导出日志。
     *
     * @return `{"done":0/1,"ok":0/1,"report":"…","tries":n,"allFiles":0/1,"media":"<路径>"}`
     */
    fun stateJson(ctx: Context): String {
        return try {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val media = mediaDir(ctx)?.let { File(it, NAME).absolutePath } ?: ""
            org.json.JSONObject()
                .put("done", if (sp.getLong(KEY_DONE, 0L) > 0L) 1 else 0)
                .put("ok", if (sp.getBoolean(KEY_REPORT_OK, false)) 1 else 0)
                .put("report", sp.getString(KEY_REPORT, "") ?: "")
                .put("tries", sp.getInt(KEY_TRIES, 0))
                .put("allFiles", if (hasAllFiles()) 1 else 0)
                .put("media", media)
                .toString()
        } catch (_: Throwable) {
            "{\"done\":0,\"ok\":0,\"report\":\"\",\"tries\":0,\"allFiles\":0,\"media\":\"\"}"
        }
    }

    /* ★ 3.20.67：「立即备份」按钮已删（用户：「修改完自动保存备份」）。
       原 backupNow(ctx) 是那个按钮的唯一调用方，一并删除；写文件的能力仍在 [save]，
       由 WebBridge.confArchive 在每次配置改动后自动调用。 */
}

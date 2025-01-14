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

    /** 恢复是否已经做过（存在 prefs 里；清数据会一起清掉，正好是我们想要的）。 */
    private const val PREFS = "qinl_runtime"
    private const val KEY_DONE = "conf_file_restored_at"
    private const val KEY_REPORT = "conf_file_restore_report"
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
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) saveMediaStore(ctx, json)
            else saveLegacy(ctx, json)
        } catch (t: Throwable) {
            AppLog.add("配置备份：写 Download 失败 ${t.javaClass.simpleName} ${t.message ?: ""}")
            null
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
        return try {
            val txt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) loadMediaStore(ctx) else loadLegacy()
            if (txt.isNullOrBlank()) null else txt
        } catch (t: Throwable) {
            AppLog.add("配置备份：读 Download 失败 ${t.javaClass.simpleName} ${t.message ?: ""}")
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

    /** 在 MediaStore 里找我们那个文件（可能被重名成 `qinl-car-conf(1).json`，按前缀匹配取最新）。 */
    private fun findUri(ctx: Context): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val col = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        return try {
            ctx.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                col,
                "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                arrayOf("qinl-car-conf%.json"),
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { c ->
                if (!c.moveToFirst()) return null
                val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                // 优先精确同名，其次最新的那个（用户手动复制出来的 (1) 副本也认）
                Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString())
            }
        } catch (_: Throwable) {
            null
        }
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
     * @return true = 真恢复了
     */
    fun autoRestore(ctx: Context): Boolean {
        if (!looksLikeFreshInstall(ctx)) return false
        // 先把"启动过一次"记下来：即使下面恢复失败/文件不存在，这次启动也算跑过了
        // （否则每次启动都去扫一遍 Download，日志里会反复出现"没有本地备份"）。
        markFirstBoot(ctx)
        val raw = load(ctx)
        if (raw == null) {
            AppLog.add("配置备份：Download 里没有 $NAME → 按新装处理（默认配置，不假装恢复）")
            markDone(ctx, "没有本地备份（Download/$NAME 不存在）")
            return false
        }
        val r = BemfaSync.restoreFromFile(ctx, raw)
        if (r == null) {
            AppLog.add("配置备份：$NAME 解析失败（格式/版本不认识）→ 按新装处理，不改任何配置")
            markDone(ctx, "本地备份读不懂，已忽略")
            return false
        }
        markDone(ctx, r.msg)
        AppLog.add("配置备份：已从 Download/$NAME 恢复 → ${r.msg}")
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

    private fun markDone(ctx: Context, report: String) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_DONE, System.currentTimeMillis())
                .putString(KEY_REPORT, report)
                .apply()
        } catch (_: Throwable) {}
    }

    /**
     * 前端启动后来取一次「本次开机从本地备份恢复了什么」。
     * 返回 {"report":"…","ls":"…"}（报告取过一次就清掉，避免每次进设置页都弹）。
     */
    fun takePending(ctx: Context): String {
        return try {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val report = sp.getString(KEY_REPORT, "") ?: ""
            val ls = sp.getString(KEY_LS_PENDING, "") ?: ""
            if (report.isNotEmpty() || ls.isNotEmpty()) {
                sp.edit().remove(KEY_REPORT).remove(KEY_LS_PENDING).apply()
            }
            org.json.JSONObject().put("report", report).put("ls", ls).toString()
        } catch (_: Throwable) {
            "{\"report\":\"\",\"ls\":\"\"}"
        }
    }

    /* ★ 3.20.67：「立即备份」按钮已删（用户：「修改完自动保存备份」）。
       原 backupNow(ctx) 是那个按钮的唯一调用方，一并删除；写文件的能力仍在 [save]，
       由 WebBridge.bemfaArchive 在每次配置改动后自动调用。 */
}

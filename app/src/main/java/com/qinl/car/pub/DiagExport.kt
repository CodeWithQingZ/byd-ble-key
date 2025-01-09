package com.qinl.car.pub

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * ★★★ 3.16.42（需求方 2026-10-18）：「做一个导出日志的按钮。导出日志的时候，
 *   顺便把示波器真实的渲染图也导出一张。用户可以直接把图和日志文件给 ai
 *   让用户可以自己去诊断问题。日志文件要把用户自定义设置也搭配上。
 *   并且附上这个配置有什么用。」
 *
 * ── 这个包是什么 ──────────────────────────────────────────────────────
 *   一次导出 = 一个目录、三个文件 + 一个 zip：
 *     · `diag-<时间>.txt`  诊断正文（环境 + 你改过的设置 + 全部参数含说明 + 运行日志）
 *     · `scope-<时间>.png` 导出那一刻示波器的**真实渲染画面**（前端 canvas 直接 toDataURL，
 *                          不是重新画的示意图 —— 曲线 / 采样点 / 阈值线 / 触发竖线一个不差）
 *     · `diag-<时间>.zip`  上面两个 + README（一次发全，微信/邮件都认）
 *
 * ── 为什么设置要连「说明」一起导出 ────────────────────────────────────
 *   只看 `scan.advFallbackMs=3000` 这种键值对，人和 AI 都不知道它是什么、改小了会怎样。
 *   [AdvancedConfig] 的 Param.desc 本来就是写给人看的（"它管什么、调大调小各有什么后果"），
 *   现成的直接带上 —— 不另写一份，避免两处文案打架（死命令六：先挖现成）。
 *
 * ── 落在哪 ────────────────────────────────────────────────────────────
 *   `getExternalFilesDir("diag")` = `/sdcard/Android/data/com.qinl.car.pub/files/diag/`
 *   免存储权限（App 自己的外部目录），文件管理器能直接看到、能拷到 U 盘。
 *   分享走 FileProvider（authority 见 AndroidManifest 的 `${applicationId}.diagfile`）。
 */
object DiagExport {

    private const val DIR = "diag"
    private const val AUTHORITY_SUFFIX = ".diagfile"

    /**
     * 生成诊断包。
     *
     * @param pngDataUrl 前端 `canvas.toDataURL(...)` 的**原文**（`data:image/png;base64,xxx` 或 jpeg）
     *                   空串 = 示波器还没画过（没开蓝牙页 / 未连接）→ 包里就只放文本
     * @param metaJson   示波器视窗元数据（前端组装：跨度 / 起止时间 / 纵轴 / 阈值 / 点数 / 断档数）
     * @return JSON：`{"ok":1,"dir":..,"txt":..,"png":..,"zip":..,"kb":..}` 或 `{"ok":0,"err":..}`
     */
    fun export(ctx: Activity, pngDataUrl: String?, metaJson: String?): String {
        return try {
            val now = Date()
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)
            // ★ 外部存储不可用（车机偶尔会这样）时退回内部目录 —— 分享照常，只是路径变了
            val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            val dir = File(base, DIR).apply { if (!exists()) mkdirs() }
            if (!dir.exists() || !dir.canWrite()) {
                return err("导出目录不可写：${dir.absolutePath}")
            }

            // ① 示波器画面（先落盘，正文里要写它的文件名）
            val pngFile = writeScopeImage(dir, stamp, pngDataUrl)
            val txtFile = File(dir, "diag-$stamp.txt")

            // ② 正文
            val body = buildText(ctx, now, stamp, pngFile?.name ?: "", metaJson)
            txtFile.writeText(body, Charsets.UTF_8)

            // ③ zip（一次发全；README 说明这堆文件怎么用）
            val zipFile = File(dir, "diag-$stamp.zip")
            runCatching { buildZip(zipFile, txtFile, pngFile, stamp) }

            // ④ 弹选择框让用户选发哪个（车机上文件管理器难用，直接分享最省事）
            val shareable = ArrayList<Pair<String, File>>()
            if (pngFile != null && pngFile.exists()) shareable.add("发送图片（示波器画面）" to pngFile)
            shareable.add("发送日志文本（diag.txt）" to txtFile)
            if (zipFile.exists()) shareable.add("发送打包（zip，含图+日志）" to zipFile)
            askShare(ctx, shareable, dir)

            JSONObject().apply {
                put("ok", 1)
                put("dir", dir.absolutePath)
                put("txt", txtFile.name)
                put("png", pngFile?.name ?: "")
                put("zip", if (zipFile.exists()) zipFile.name else "")
                put("kb", (txtFile.length() + (pngFile?.length() ?: 0L)) / 1024L)
            }.toString()
        } catch (t: Throwable) {
            err(t.message ?: t.javaClass.simpleName)
        }
    }

    private fun err(msg: String) = JSONObject().apply {
        put("ok", 0); put("err", msg)
    }.toString()

    // ═══════════════════ ① 示波器画面落盘 ═══════════════════

    /**
     * 把前端 canvas 的 dataURL 写成真图。
     *
     * ⚠ 不重新绘制、不截屏整个 WebView —— 直接用 canvas 自己导出的像素，
     *   看到的和导出的就是同一张（含双指缩放后的视窗、阈值线、触发竖线）。
     */
    private fun writeScopeImage(dir: File, stamp: String, dataUrl: String?): File? {
        val s = dataUrl?.trim().orEmpty()
        if (s.length < 64 || !s.startsWith("data:image/")) return null
        val comma = s.indexOf(',')
        if (comma <= 0) return null
        val head = s.substring(0, comma)
        val ext = when {
            head.contains("png", true) -> "png"
            head.contains("jpeg", true) || head.contains("jpg", true) -> "jpg"
            else -> "png"
        }
        val bytes = try {
            android.util.Base64.decode(s.substring(comma + 1), android.util.Base64.DEFAULT)
        } catch (_: Throwable) {
            return null
        }
        if (bytes.isEmpty()) return null
        val f = File(dir, "scope-$stamp.$ext")
        f.writeBytes(bytes)
        return f
    }

    // ═══════════════════ ② 正文 ═══════════════════

    private fun buildText(ctx: Activity, now: Date, stamp: String, pngName: String, metaJson: String?): String {
        val sb = StringBuilder()
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(now)

        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine(" 秦L 车机助手 · 诊断包")
        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine()
        sb.appendLine("导出时间 ：$ts")
        sb.appendLine("App 版本 ：${AppLog.appVersion}")
        sb.appendLine("Android  ：${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
        sb.appendLine("机型     ：${AppLog.deviceModel()}")
        sb.appendLine("车牌     ：${carPlate()}")
        sb.appendLine("车架号   ：${AppLog.maskId(runCatching { CredentialManager.get(CredentialManager.BYD_VIN) }.getOrDefault(""))}")
        sb.appendLine("车机 MAC ：${carMac()}")
        sb.appendLine()
        sb.appendLine("── 这个包里有什么 ─────────────────────────────────────────")
        sb.appendLine(" 1) 本文件                 ：环境 + 你的设置（含每项说明）+ 运行日志")
        if (pngName.isNotEmpty()) {
            sb.appendLine(" 2) $pngName ：导出那一刻示波器的真实画面")
            sb.appendLine("    对图用：横轴 = 时间（见下方「示波器画面参数」），纵轴 = 信号强度 dBm。")
            sb.appendLine("    蓝色实线 = App 判定用的净化值；橙点 = 每次真实收到的广播采样；")
            sb.appendLine("    绿/橙横虚线 = 靠近/离开阈值；竖虚线 = 那次自动解锁/上锁。")
        }
        sb.appendLine()
        sb.appendLine("── 怎么用 ─────────────────────────────────────────────────")
        sb.appendLine(" 把本文件（最好连图一起）发给 AI，说清「什么时候、看到什么、期望什么」即可。")
        sb.appendLine(" 例：『14:02 那条 1 分钟的下坡，人一直在车上没动，为什么锁了车？』")
        sb.appendLine()

        // ── 示波器画面参数 ──
        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine(" 一、示波器画面参数（对图用）")
        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine(scopeMetaText(metaJson))
        sb.appendLine()

        // ── 用户改过的设置 ──
        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine(" 二、你改过的设置（★ 只列非默认值 —— 排查时先看这里）")
        sb.appendLine("════════════════════════════════════════════════════════════")
        val dirty = runCatching { AdvancedConfig.exportDirtyText() }.getOrDefault("")
        if (dirty.isBlank()) {
            sb.appendLine(" （高级设置全部为默认值）")
        } else {
            sb.append(dirty)
        }
        sb.appendLine()
        sb.appendLine(businessSettingsText(ctx))
        sb.appendLine()

        // ── 全部参数 + 说明 ──
        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine(" 三、全部可调参数与说明（含默认值 / 取值范围）")
        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine(" 格式：· 显示名 = 当前值 单位   ★已改/（默认 X）   范围 a~b")
        sb.appendLine("       说明：它管什么、调大调小各有什么后果")
        sb.appendLine()
        sb.append(runCatching { AdvancedConfig.exportText() }.getOrDefault("（参数表读取失败）\n"))
        sb.appendLine()

        // ── 日志 ──
        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine(" 四、运行日志（按时间正序，越靠后越新）")
        sb.appendLine("════════════════════════════════════════════════════════════")
        val maxLines = runCatching { AdvancedConfig.int("log.maxLines") }.getOrDefault(500)
        val logText = try {
            LogUploader.flushAsync()
            Thread.sleep(180)   // 让 flush 落盘（flushAsync 是异步的，不等就可能读到旧文件）
            LogUploader.readRecent(maxLines.coerceIn(200, 20000))
        } catch (_: Throwable) {
            runCatching { AppLog.recent(500) }.getOrDefault("")
        }
        if (logText.isBlank()) {
            sb.appendLine("（没有日志 —— 可能刚清空过，或日志服务未启动）")
        } else {
            sb.appendLine("（共 ${logText.lines().size} 行；本机日志文件保留 ${runCatching { AdvancedConfig.int("log.keepDays") }.getOrDefault(7)} 天）")
            sb.appendLine()
            sb.appendLine(logText)
        }
        sb.appendLine()
        sb.appendLine("════════ 诊断包结束 $stamp ════════")
        return sb.toString()
    }

    /** 示波器视窗元数据 → 中文说明行（前端传什么就写什么，缺项写"未知"） */
    private fun scopeMetaText(metaJson: String?): String {
        val o = try { JSONObject(metaJson ?: "{}") } catch (_: Throwable) { JSONObject() }
        fun s(k: String, d: String = "未知"): String =
            if (o.has(k) && !o.isNull(k)) o.optString(k, d) else d
        fun sec(msKey: String): String {
            if (!o.has(msKey)) return "未知"
            val ms = o.optLong(msKey, 0L)
            if (ms <= 0L) return "未知"
            return SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date(ms))
        }
        val sb = StringBuilder()
        sb.appendLine("  显示窗口 ：${s("spanTxt")}（${s("viewSpanMs")} ms）")
        sb.appendLine("  视窗起点 ：${sec("t0")}")
        sb.appendLine("  视窗终点 ：${sec("t1")}")
        sb.appendLine("  纵轴范围 ：${s("top")} dBm（上） ~ ${s("bot")} dBm（下）")
        sb.appendLine("  靠近阈值线：${s("enter")} dBm       离开阈值线：${s("exit")} dBm")
        sb.appendLine("  趋势解锁 ：${s("trendTxt")}")
        sb.appendLine("  缓冲点数 ：${s("points")} 点    视窗内可见：${s("visible")} 点    视窗内断档标记：${s("gaps")} 处")
        sb.appendLine("  画布像素 ：${s("cw")} × ${s("ch")}（dpr ${s("dpr")}）")
        sb.appendLine("  当前信号 ：${s("liveRssi")}    判定态：${s("state")}")
        val note = s("note", "")
        if (note.isNotEmpty()) sb.appendLine("  备注     ：$note")
        return sb.toString()
    }

    /**
     * **业务开关**（不在 AdvancedConfig 表里的那些）。
     *
     * 为什么不并进 AdvancedConfig：那些是「用户天天点的开关」，这里是「导出来给人看」的快照，
     * 两者的生命周期不同（开关跟着 BleRuntime / CredentialManager 走）。
     * 每条都写清「开/关分别意味着什么」—— 需求方要的就是这个。
     */
    private fun businessSettingsText(ctx: android.content.Context): String {
        val sb = StringBuilder()
        sb.appendLine("【自动控制开关】（这些决定“该不该动手”，不决定信号怎么算）")
        fun row(label: String, value: String, desc: String) {
            sb.appendLine("  · $label = $value")
            sb.appendLine("      说明：$desc")
        }
        val autoNear = runCatching { com.qinl.car.pub.wui.BleRuntime.autoNear(ctx) }.getOrDefault(true)
        val autoFar = runCatching { com.qinl.car.pub.wui.BleRuntime.autoFar(ctx) }.getOrDefault(true)
        val tempPark = runCatching { com.qinl.car.pub.wui.BleRuntime.tempPark(ctx) }.getOrDefault(false)
        val trend = runCatching { com.qinl.car.pub.wui.BleRuntime.nearTrend(ctx) }.getOrDefault(false)
        val trendWin = runCatching { com.qinl.car.pub.wui.BleRuntime.nearTrendWinMs(ctx) / 1000L }.getOrDefault(0L)
        val alwaysConn = runCatching { com.qinl.car.pub.wui.BleRuntime.alwaysConnected(ctx) }.getOrDefault(false)

        row("靠近自动解锁", onOff(autoNear),
            "开 = 判定“人走近了”就自动发解锁。关掉后波形照画、只显示不控车（排查时建议关掉，避免它真的动车）。")
        row("离开自动锁车", onOff(autoFar),
            "开 = 判定“人走远了”就自动熄火/关窗/上锁（按下面的联动步骤）。关掉后不会自动锁。")
        row("临时下车", onOff(tempPark),
            "开 = 暂停**自动锁车**（人在车边临时下车买水这类场景）。★ 只拦锁车方向，走近照样解锁。")
        row("趋势解锁", onOff(trend),
            "开 = 解锁改用“形状判定”（看信号是不是一路走近的坡，绕路比 R ≤ 上限），不要求涨够多少 dB，速度无关。关 = 回到固定阈值判定（曲线穿过靠近阈值线即解锁）。")
        row("趋势跨度", "$trendWin 秒",
            "趋势判定看多长的窗口。调长 = 更稳但更慢；调短 = 更快但更容易被抖动骗。")
        row("常连模式", onOff(alwaysConn),
            "开 = 不再靠广播扫，改成一直连着车机读连接态信号（每 500ms 一个值）。广播稀疏的车型更稳，但更费电、且控车时要先断开。")
        row("媒体蓝牙抑制", onOff(runCatching { MediaBtProbe.enabled() }.getOrDefault(false)),
            "开 = 车机媒体蓝牙（音乐/电话）连着时不自动解锁（人在车里听歌、手机在兜里晃，别把车反复解锁）。★ 只抑制解锁，不抑制锁车。")

        sb.appendLine()
        sb.appendLine("【判定阈值】")
        val en = runCatching { CredentialManager.getInt(CredentialManager.RSSI_ENTER, -70) }.getOrDefault(-70)
        val ex = runCatching { CredentialManager.getInt(CredentialManager.RSSI_EXIT, -80) }.getOrDefault(-80)
        row("靠近阈值（进入）", "$en dBm",
            "净化值升到这条线以上 = 认为车在附近。数值越大（越接近 0）= 要求越近才认。")
        row("离开阈值", "$ex dBm",
            "净化值掉到这条线以下并持续若干秒 = 认为人走远。数值越小 = 要求离得更远才锁。")
        sb.appendLine()
        sb.appendLine("【锁车联动步骤】（锁车指令必发，下面这些是附加动作）")
        val steps = runCatching { CredentialManager.lockSteps() }.getOrDefault(emptyList())
        sb.appendLine("  · 当前 = ${if (steps.isEmpty()) "只锁车（不做附加动作）" else steps.joinToString(" + ")}")
        sb.appendLine("      说明：勾了哪几项，每次（蓝牙/云端/小爱任一路）锁车都会顺带做。熄火与“关空调熄火”互斥。")
        return sb.toString()
    }

    private fun onOff(b: Boolean) = if (b) "开" else "关"

    private fun carPlate(): String = try {
        CredentialManager.get("car_plate").trim().ifEmpty { "未取到" }
    } catch (_: Throwable) { "未取到" }

    private fun carMac(): String = try {
        val m = CredentialManager.get(CredentialManager.BLE_TARGET_MAC).trim()
        if (m.isEmpty()) "未绑定" else m
    } catch (_: Throwable) { "未绑定" }

    // ═══════════════════ ③ zip ═══════════════════

    private fun buildZip(zipFile: File, txt: File, png: File?, stamp: String) {
        ZipOutputStream(zipFile.outputStream().buffered()).use { zos ->
            fun put(name: String, bytes: ByteArray) {
                zos.putNextEntry(ZipEntry(name)); zos.write(bytes); zos.closeEntry()
            }
            put(txt.name, txt.readBytes())
            png?.let { if (it.exists()) put(it.name, it.readBytes()) }
            put("README.txt", readme(stamp).toByteArray(Charsets.UTF_8))
        }
    }

    private fun readme(stamp: String): String = """
        秦L 车机助手 · 诊断包（$stamp）
        ─────────────────────────────────────
        diag-$stamp.txt   诊断正文：环境 / 你的设置（含每项说明）/ 运行日志
        scope-$stamp.png  导出那一刻示波器的真实画面
                          （蓝线=判定值，橙点=真实采样，横虚线=阈值，竖虚线=自动动作）

        怎么用：把这两个文件（或整个 zip）发给 AI，说清现象即可。
        例：『14:02 那段 1 分钟的下坡，人一直在车上，为什么锁了车？』
    """.trimIndent()

    // ═══════════════════ ④ 分享 ═══════════════════

    private fun askShare(act: Activity, items: List<Pair<String, File>>, dir: File) {
        if (items.isEmpty()) return
        act.runOnUiThread {
            try {
                val labels = items.map { it.first }.toTypedArray() +
                    arrayOf("只关闭（文件已存在 ${dir.name}/ 目录）")
                AlertDialog.Builder(act)
                    .setTitle("诊断包已生成")
                    .setItems(labels) { _, which ->
                        if (which < items.size) shareOne(act, items[which].second)
                    }
                    .setCancelable(true)
                    .show()
            } catch (_: Throwable) {}
        }
    }

    private fun shareOne(act: Activity, f: File) {
        try {
            val uri: Uri = FileProvider.getUriForFile(
                act, act.packageName + AUTHORITY_SUFFIX, f
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = when (f.extension.lowercase(Locale.US)) {
                    "png" -> "image/png"
                    "jpg", "jpeg" -> "image/jpeg"
                    "zip" -> "application/zip"
                    else -> "text/plain"
                }
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, f.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            act.startActivity(Intent.createChooser(send, "发送 ${f.name}"))
        } catch (t: Throwable) {
            AppLog.add("诊断包分享失败：${t.message}")
        }
    }
}

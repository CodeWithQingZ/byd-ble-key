package com.qinl.car.pub

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * ★★★ 3.16.42（用户 2026-10-18）：「做一个导出日志的按钮。导出日志的时候，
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
 * ── 落在哪（★ 3.16.65 用户改：要放到公共下载目录）──────────────────────
 *   用户原话（2026-10-20）：「把导出日志的目录变一下，sdcard/download/ 下」
 *
 *   落两处：
 *     ① `/sdcard/Download/`（= `DIRECTORY_DOWNLOADS`）—— **给用户看的**。
 *        文件管理器、数据线 MTP 都能直接看到、能拷走。这是本次改动的重点。
 *     ② `/sdcard/Android/data/<pkg>/files/diag/`（沙盒）—— **给分享用的**。
 *        先在这里生成（File 操作最稳，zip 需要实体文件），再复制到 ①。
 *        分享也优先用 ① 的 content:// Uri，沙盒只是兜底。
 *
 *   ⚠ 为什么不用 `new File("/sdcard/Download")` 直写：
 *      targetSdk 34（车机 API 36）下作用域存储强制生效，无存储权限直写公共目录必失败。
 *      API 29+ 走 **MediaStore.Downloads**（免权限、自动落进 /sdcard/Download/）；
 *      API < 29 才退回 `getExternalStoragePublicDirectory` + File（老机器有 WRITE 权限即可）。
 *      两条都失败 → 只留沙盒，并把真实路径如实回给前端，不谎报。
 *   分享走 FileProvider（authority 见 AndroidManifest 的 `${applicationId}.diagfile`），
 *   白名单见 res/xml/diag_paths.xml（已含 Download/ 一条）。
 */
object DiagExport {

    private const val DIR = "diag"
    private const val AUTHORITY_SUFFIX = ".diagfile"

    /** 公共下载目录的展示路径（实际落盘由 MediaStore 决定，这里是给人看/给前端显示的） */
    private const val PUBLIC_DIR_TXT = "/sdcard/Download/"

    /** 一项可分享产物：优先用公共目录的 content:// Uri，拿不到才退回 FileProvider */
    private class ShareItem(val label: String, val file: File, val uri: Uri?)

    /**
     * 生成诊断包。
     *
     * @param pngDataUrl 前端 `canvas.toDataURL(...)` 的**原文**（`data:image/png;base64,xxx` 或 jpeg）
     *                   空串 = 示波器还没画过（没开蓝牙页 / 未连接）→ 包里就只放文本
     * @param metaJson   示波器视窗元数据（前端组装：跨度 / 起止时间 / 纵轴 / 阈值 / 点数 / 断档数）
     * @return JSON：`{"ok":1,"dir":..,"txt":..,"png":..,"zip":..,"kb":..}` 或 `{"ok":0,"err":..}`
     */
    fun export(
        ctx: Activity,
        pngDataUrl: String?,
        metaJson: String?,
        issueTitle: String = "",
        issueDesc: String = "",
    ): String {
        return try {
            val now = Date()
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)
            /* ★★★ 3.24.26（用户 2026-11-18：「我让你把日志的名字换成标题
               你为什么导出的还是以前的那种数字英文格式？」）：
               3.24.15 只把标题写进了**正文**，文件名仍是 `diag-<时间>` —— 在文件管理器 /
               微信里看到的还是 `diag-20261118-082817.txt`，标题等于没起作用。
               ⇒ 现在文件名 = `<标题>-<时间戳>`。
               · 保留时间戳是**必须**的：同名导出会把上一份直接覆盖，而同一问题往往要导好几份；
               · 清洗掉 「\ / : * ? " < > |」 与控制符（Windows 拷回电脑解压会失败），
                 连续空白压成一个空格，截到 40 字（ColorOS 文件管理器显示不完）；
               · 标题为空时退回旧格式 `diag-<时间>`（比如老版本前端没传标题）。 */
            val titleTag = issueTitle.trim()
                .replace(Regex("[\\/:*?\"<>|\r\n\t]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .let { if (it.length > 40) it.substring(0, 40) else it }
                .trim()
            val nameBase = if (titleTag.isEmpty()) "diag-$stamp" else "$titleTag-$stamp"
            // ★ 外部存储不可用（车机偶尔会这样）时退回内部目录 —— 分享照常，只是路径变了
            val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            val dir = File(base, DIR).apply { if (!exists()) mkdirs() }
            if (!dir.exists() || !dir.canWrite()) {
                return err("导出目录不可写：${dir.absolutePath}")
            }

            // ① 示波器画面（先落盘，正文里要写它的文件名）
            val pngFile = writeScopeImage(dir, stamp, pngDataUrl)
            val txtFile = File(dir, "$nameBase.txt")

            // ② 正文
            val body = buildText(ctx, now, nameBase, pngFile?.name ?: "", metaJson, issueTitle, issueDesc)
            txtFile.writeText(body, Charsets.UTF_8)

            // ③ zip（一次发全；README 说明这堆文件怎么用）
            val zipFile = File(dir, "$nameBase.zip")
            runCatching { buildZip(zipFile, txtFile, pngFile, nameBase) }

            // ④ 复制到公共下载目录 —— 3.16.65：用户要能在文件管理器里直接看到
            val order = ArrayList<File>()
            pngFile?.let { if (it.exists()) order.add(it) }
            order.add(txtFile)
            if (zipFile.exists()) order.add(zipFile)
            val pubUris = publishToDownload(ctx, order)          // 文件名 → content:// Uri
            /* ★ 审查报告11-6（3.26.207）：publicOk 从「复制成功一个就算」改成**全部复制成功才算**
               —— 只成 1 个时原来照样报 Download 路径，用户去文件管理器找不到 zip/png。
               部分失败时 dir 仍报沙箱目录（那里文件齐全），published 数照实说。 */
            val publicOk = order.isNotEmpty() && order.all { pubUris.containsKey(it.name) }

            // ⑤ 弹选择框让用户选发哪个（车机上文件管理器难用，直接分享最省事）
            val shareable = ArrayList<ShareItem>()
            pngFile?.let {
                if (it.exists()) shareable.add(ShareItem("发送图片（示波器画面）", it, pubUris[it.name]))
            }
            shareable.add(ShareItem("发送日志文本（${txtFile.name}）", txtFile, pubUris[txtFile.name]))
            if (zipFile.exists()) shareable.add(ShareItem("发送打包（zip，含图+日志）", zipFile, pubUris[zipFile.name]))
            askShare(ctx, shareable, if (publicOk) PUBLIC_DIR_TXT else dir.absolutePath)

            JSONObject().apply {
                put("ok", 1)
                put("dir", if (publicOk) PUBLIC_DIR_TXT else dir.absolutePath)
                put("sandbox", dir.absolutePath)
                put("published", if (publicOk) pubUris.size else 0)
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

    private fun buildText(
        ctx: Activity, now: Date, stamp: String, pngName: String, metaJson: String?,
        issueTitle: String = "", issueDesc: String = "",
    ): String {
        val sb = StringBuilder()
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(now)

        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine(" 秦L 车机助手 · 诊断包")
        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine()
        /* ★★★ 3.24.15（用户 2026-11-17）：「导出日志加一个 问题描述」，导出前必填。
           为什么放最上面：AI 先看到的就是这两行，不用再从几千行日志里猜现象。 */
        if (issueTitle.isNotBlank() || issueDesc.isNotBlank()) {
            sb.appendLine("── 问题描述 ───────────────────────────────────────────────")
            sb.appendLine("标题 ：${issueTitle.trim()}")
            sb.appendLine("内容 ：${issueDesc.trim()}")
            sb.appendLine()
        }
        sb.appendLine("导出时间 ：$ts")
        sb.appendLine("App 版本 ：${AppLog.appVersion}")
        /* ★★★ 2026-12-05（用户要求）：包版本 / 是否支持 GMS 这类**静态环境信息**，
           放导出头部一次说清，不再塞进每 5min 一次的高频流水日志里（那些只留核心事件）。 */
        val vc = runCatching {
            @Suppress("DEPRECATION")
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode
        }.getOrDefault(-1)
        sb.appendLine("包名     ：${ctx.packageName}")
        sb.appendLine("versionCode ：$vc")
        sb.appendLine("GMS 服务 ：${if (GeoFence.gmsAvailable(ctx)) "可用（系统级围栏生效）" else "不可用（围栏走手机定位距离判定）"}")
        sb.appendLine("Android  ：${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
        sb.appendLine("机型     ：${AppLog.deviceModel()}")
        sb.appendLine("车牌     ：${carPlate()}")
        sb.appendLine("车架号   ：${AppLog.maskId(runCatching { CredentialManager.get(CredentialManager.BYD_VIN) }.getOrDefault(""))}")
        sb.appendLine("车机 MAC ：${carMac()}")
        sb.appendLine()
        /* ★★★ 3.26.58（用户 2026-11-25「诊断日志做的稍微详细一点。现在太乱了。诊断太费劲了」）：
           新增「当前现场快照」——导出那一刻的活对象状态一次性摊平，放正文最前面。
           流水日志是「过去发生了什么」，诊断最常问的是「现在是什么状态」；
           这些活状态在流水里只有碎片还会被刷掉，必须导出时向各单例现问现答。 */
        sb.appendLine("── 〇 当前现场快照（导出那一刻的活状态，诊断先看这里）──────")
        sb.append(snapshotText(ctx))
        sb.appendLine()
        /* ★ 3.26.116-diag：车型图 URL 探测小结 + 车况 JSON 原文（zip 内 vehicle_probe.json）。
           用户要「车型图到底有没有 URL」时，这里直接给结论，不用再从几千行日志里翻。 */
        sb.appendLine("── 车型图 URL 探测（桌面小组件白色SUV图）──────────────")
        sb.append(vehicleProbeText(ctx))
        sb.appendLine()
        sb.appendLine("── 蓝牙车控码（native 运行时真值）────────────────────────")
        sb.appendLine(bleCodeTableText())
        sb.appendLine()
        sb.appendLine("── 保活诊断（冻结 / 深睡 / 被杀）──────────────────────────")
        sb.appendLine(runCatching { FreezeWatch.reportText() }.getOrElse { " （读取失败）" })
        sb.appendLine()
        sb.appendLine("── 这个包里有什么 ─────────────────────────────────────────")
        sb.appendLine(" 1) 本文件：环境 + 当前现场快照（导出那一刻的活状态，先看这里）+")
        sb.appendLine("    你的设置（含每项说明）+ 运行日志（先错误索引/主题分段，后完整流水）")
        if (pngName.isNotEmpty()) {
            sb.appendLine(" 2) $pngName ：导出那一刻示波器的真实画面")
            sb.appendLine("    对图用：横轴 = 时间（见下方「示波器画面参数」），纵轴 = 信号强度 dBm。")
            sb.appendLine("    蓝色实线 = App 判定用的净化值（**图上唯一的连线**）；")
            sb.appendLine("    蓝灰点 = 每次真实采样；橙点 = 车外增强信标自己的读数（没配就不出现）；")
            sb.appendLine("    ★ 3.23.83 起采样只画点不连线 —— 两个采样时刻之间没有测到任何东西，")
            sb.appendLine("      连线等于凭空编一段信号出来，会把噪声画成尖刺。")
            sb.appendLine("    绿/橙横虚线 = 靠近/离开阈值；竖虚线 = 那次自动解锁/锁车。")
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

        // ── 日志（3.26.58 起拆两段：先「精华」——错误索引 + 按主题分段；再「完整流水」）──
        val maxLines = runCatching { AdvancedConfig.int("log.maxLines") }.getOrDefault(2000)
        val logText = runCatching {
            AppLog.recent(maxLines.coerceIn(100, 20_000))
        }.getOrDefault("")
        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine(" 四、运行日志 · 精华（错误索引 + 按主题分段；完整流水见第五节）")
        sb.appendLine("════════════════════════════════════════════════════════════")
        if (logText.isBlank()) {
            sb.appendLine("（内存里暂无日志 —— 可能刚清空过，或服务还没跑起来）")
        } else {
            sb.append(logSectionsText(logText))
        }
        sb.appendLine()
        // ── 吞异常统计（2026-12-08 可观测化）────────────────────────────
        // 以前这些异常是彻底丢掉的，日志里一个字都不留；这里把账本单独摊开，
        // 便于红蓝对抗时直接看"哪一处最会吞"，不用再去猜。
        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine(" 四点五、被就地吞掉的异常统计（本轮运行 · 站点 + 异常类 · 累计次数）")
        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine(runCatching { AppLog.swallowStats(15) }.getOrDefault("（统计读取失败）"))
        sb.appendLine()
        sb.appendLine("════════════════════════════════════════════════════════════")
        sb.appendLine(" 五、运行日志 · 完整流水（按时间正序，越靠后越新）")
        sb.appendLine("════════════════════════════════════════════════════════════")
        if (logText.isBlank()) {
            sb.appendLine("（空）")
        } else {
            sb.appendLine("（共 ${logText.lines().size} 行；日志只存在内存，退出 App 即清空）")
            sb.appendLine()
            sb.appendLine(logText)
        }
        sb.appendLine()
        sb.appendLine("════════ 诊断包结束 $stamp ════════")
        return sb.toString()
    }

    // ═══════════════════ ⓪ 当前现场快照（3.26.58） ═══════════════════

    /**
     * ★★★ 3.26.58（用户 2026-11-25「现在太乱了。诊断太费劲了」）：
     * 导出那一刻的**活对象状态**一次性摊平。
     *
     * 全部走现成只读出口 —— 与车内车外测试页（InCarTestActivity.buildSnapshot）同一套
     * 读法，零新逻辑：InCarProbe（车内外判定/信标逐台/磁力）、CarStateGate（0x23）、
     * MicroRemoteGate（微动闸门）、CloudRoute（云端通道）、MediaBtProbe（媒体抑制）、
     * BleDirectSession.phase（直连状态）。每项独立 runCatching：坏一个不拖全包。
     */
    private fun snapshotText(ctx: Context): String {
        val sb = StringBuilder()
        fun item(head: String, body: String) {
            sb.appendLine("  · $head")
            for (l in body.lines()) sb.appendLine("      $l")
        }
        runCatching {
            item("蓝牙直连状态", com.qinl.car.pub.bluetooth.BleDirectSession.phase.name)
        }
        runCatching {
            val cur = InCarProbe.inCarStateCode()
            val curTxt = when (cur) { "in" -> "车内"; "out" -> "车外"; else -> "判不出" }
            val b = try { InCarProbe.beaconVerdict() } catch (_: Throwable) { "" }
            val bTxt = when (b) { "in" -> "车内"; "out" -> "车外"; else -> "判不出/无信标" }
            item("App 车内外判定（信标+0x23 合并）", "$curTxt ｜ 信标源=$bTxt")
        }
        runCatching {
            /* ★ 3.26.206（QL-20261212-002）：这里原来打 `cabinVerdict()`（裸锁存）——
               结论早已过期、闸门实际放行，快照却仍写「车内（刹车踩下 i6=0xF7）」，
               连续几单（QL-20261130-006 / QL-20261201-007 / 本单）都被这一行带偏。
               改打**闸门真正用的** live 结论，过期时把原因写在同一行。 */
            val c23 = CarStateGate.cabinVerdictLive()
            val why = CarStateGate.cabinWhy
            val note = CarStateGate.cabinStaleNote()
            val cTxt = when (c23) { 1 -> "车内"; 2 -> "车外"; else -> "判不出" }
            item("0x23 车况帧判定（刹车 / 主驾门刚关就上电=车内；P/N+主驾门开=车外；已锁+熄火+门全关=车外清场）",
                "$cTxt" + (if (why.isNotBlank()) "（$why）" else "") +
                    (if (note.isNotBlank()) " ｜ $note" else ""))
        }
        runCatching {
            val ls = InCarProbe.beaconEvidenceLines()
            item("信标逐台证据", if (ls.isEmpty()) "（无信标在采样）" else ls.joinToString("\n"))
        }
        runCatching { item("微动闸门", MicroRemoteGate.stateLine()) }
        runCatching {
            runCatching { item("微动闸门", com.qinl.car.pub.MicroRemoteGate.stateLine()) }
            item("云端通道", if (com.qinl.car.pub.cloud.CloudRoute.ready())
                "可用（${com.qinl.car.pub.cloud.CloudRoute.label()}）" else
                if (com.qinl.car.pub.cloud.CloudRoute.hasAccount() || com.qinl.car.pub.cloud.CloudRoute.hasWatch())
                    "已判定失效（3.26.169 收口：不再跳云端，请重新登录）"
                else "不可用（无账号且无扫码会话）")
        }
        /* ★ 3.26.141+（对齐官方 NetworkErrorInfo）：后台自动刷新上次结果/失败原因——
           上次"卡片时间停旧值"的诊断包看不出为什么没刷，现在这里直接给结论。 */
        runCatching {
            item("后台自动刷新（桌面卡片取数）", com.qinl.car.pub.BriefAutoSync.statusText(ctx))
        }
        /* ★★★ 3.26.62（工单 QL-20261125-009）：把「车辆启动时拦截自动锁车」摊进包。
           上一单（QL-20261125-007）卡在证据缺口：这颗开关不在任何导出里，
           无法从包证明用户到底勾没勾，只能靠「改前勾了也不会拦」推定。
           现在开关 / 此刻判定 / 判据来源一次写全，下一份包直接定责：
           没勾 → 开关=关；勾了但车况读不到 → 判不出 + 无新鲜帧；勾了且读到启动 → 启动。 */
        runCatching {
            val on = com.qinl.car.pub.wui.BleRuntime.engineGuardLock(ctx)
            val live = try { CarStateGate.poweredFresh() } catch (_: Throwable) { null }
            val run = com.qinl.car.pub.wui.BleRuntime.engineRunningNow()
            val curTxt = when (run) {
                true -> "启动（拦自动锁车）"
                false -> "熄火（不拦）"
                else -> "判不出（不拦）"
            }
            val srcTxt = when {
                live != null -> CarStateGate.powerWhy.ifBlank { "四源说启动/熄火" }
                run != null -> "0x3D 快照"
                else -> "0x23/0x36/0x32 均无 15 秒内的帧，0x3D 快照也过期"
            }
            item("车辆启动时拦截自动锁车", "开关=${onOff(on)} ｜ 此刻车=$curTxt ｜ 判据=$srcTxt")
        }
        runCatching {
            var line = "暂无（采集没在跑或还没落过诊断行）"
            for (l in AppLog.recent(240).split("\n").reversed()) {
                if (l.contains("靠近诊断 方案=")) { line = l.substringAfter("] ", l); break }
            }
            item("靠近诊断（最新一条，每 5s 落一条）", line)
        }
        return sb.toString()
    }

    // ═══════════════════ 日志分段（3.26.58） ═══════════════════

    /**
     * ★★★ 3.26.58（用户「现在太乱了。诊断太费劲了」）：
     * 流水日志几千行混流是诊断费劲的根源 —— 每个模块的行按时间穿插，
     * 找一条蓝牙断连要在一堆车况刷新里翻。导出时自动分两道菜：
     *
     * ① **关键行索引**：含 失败/异常/超时/断开/未回执 的行单独拎出来（最近 80 条）
     *    —— 大多数问题到这里就能定位；
     * ② **按主题分段**：一行按关键词归入第一个命中的主题（控车动作/微动/车内外判定/
     *    蓝牙直连/云端账号/保活守护），段内保持时间序，每段最多 500 行（超出截断注明）。
     *    完整混流流水原样保留在第五节，分错不丢信息。
     */
    private val LOG_SECTIONS: List<Pair<String, List<String>>> = listOf(
        "控车动作（锁车/解锁/熄火/上电/空调/关窗…）" to
            listOf("锁车", "解锁", "熄火", "上电", "关窗", "后备箱", "空调", "寻车", "鸣笛", "闪灯"),
        "微动" to listOf("微动"),
        "车内外判定（信标/磁力/靠近/远离/标定）" to
            listOf("信标", "靠近", "远离", "磁力", "车内", "车外", "标定", "口袋", "增强", "示波器", "判定"),
        "蓝牙直连（连接/断开/认证/写帧）" to
            listOf("直连", "GATT", "连接", "断开", "认证", "发现服务", "MTU", "写帧", "读探针", "status"),
        "云端·账号·车况（扫码/登录/车况查询）" to
            listOf("云端", "扫码", "账号", "手表", "token", "登录", "车况", "code="),
        "保活与守护（冻结/自启/临停/唤醒）" to
            listOf("保活", "冻结", "守护", "自启", "临停", "唤醒", "前台服务"),
    )
    private val ERR_WORDS = listOf("失败", "异常", "超时", "错误", "断开", "未回", "重试")
    private const val SECTION_CAP = 500
    private const val ERR_CAP = 80

    private fun logSectionsText(logText: String): String {
        val ls = logText.split("\n")
        val sb = StringBuilder()

        // ① 错误索引（时间正序，只显示最近 ERR_CAP 条）
        val errs = ls.filter { l -> ERR_WORDS.any { l.contains(it) } }
        sb.appendLine("── ① 关键行索引（含 失败/异常/超时/断开/未回/重试）──")
        if (errs.isEmpty()) {
            sb.appendLine("  （没有 —— 全部日志里没筛到失败类关键词）")
        } else {
            sb.appendLine("  共 ${errs.size} 条，下面是最近 ${errs.takeLast(ERR_CAP).size} 条：")
            sb.appendLine()
            for (l in errs.takeLast(ERR_CAP)) sb.appendLine("  $l")
        }
        sb.appendLine()

        // ② 主题分段（一行只归第一个命中主题；段内时间正序；每段最多 SECTION_CAP 行）
        sb.appendLine("── ② 按主题分段（一行只归第一个命中的主题；完整流水见第五节）──")
        val used = HashSet<Int>()
        for ((name, kws) in LOG_SECTIONS) {
            val idx = ArrayList<Int>()
            for ((i, l) in ls.withIndex()) {
                if (i in used) continue
                if (kws.any { l.contains(it) }) { idx.add(i) }
            }
            if (idx.isEmpty()) continue
            idx.forEach { used.add(it) }
            val cap = idx.takeLast(SECTION_CAP)
            sb.appendLine()
            sb.appendLine("  【$name】共 ${idx.size} 条" +
                (if (idx.size > SECTION_CAP) "（只显示最近 $SECTION_CAP 条）" else "") + "：")
            sb.appendLine()
            for (i in cap) sb.appendLine("  ${ls[i]}")
        }
        // 其余未归类
        val rest = ls.withIndex().filter { it.index !in used }
        if (rest.isNotEmpty()) {
            sb.appendLine()
            val cap = rest.takeLast(SECTION_CAP)
            sb.appendLine("  【其他】共 ${rest.size} 条" +
                (if (rest.size > SECTION_CAP) "（只显示最近 $SECTION_CAP 条）" else "") + "：")
            sb.appendLine()
            for ((_, l) in cap) sb.appendLine("  $l")
        }
        return sb.toString()
    }

    /**
     * ★★★ 3.16.75（用户 2026-10-21 定案）：车控码表写进**环境段**，不进日志流。
     *
     * ── 为什么必须挪出来 ─────────────────────────────────────────────────
     *   3.16.74 把码表打在 AppLog 里（`[码表] native：LOCK=0x.. …`），指望"导包就能看到"。
     *   但诊断正文的日志段只取最近 `log.maxLines`（默认 500）行 —— 而直连每 10 秒一条
     *   车况查询＋收发帧日志，**一两分钟就能把窗口刷掉**。用户点完锁车、过几分钟再导包，
     *   就只剩"锁车失败"、看不到"该用几号" ⇒ 校验手段等于失效。
     *   放这里 = 跟「App 版本 / 机型 / 车架号」同级，**任何时刻导包都在**，一次校验永久有效。
     *
     * ── 为什么要打这张表 ─────────────────────────────────────────────────
     *   手工标定表已被证伪：闪灯写 0x0a（实际是"闪灯鸣笛"的推断值），so 真值 **0x16**；
     *   同理锁车硬编码的 0x07 也不可信（实车唯一失败项）。so 是加密的（正文区熵 7.8、
     *   节头被清零），静态取不到码 ⇒ **只能运行时取、再打进包里回头看**。
     */
    private fun bleCodeTableText(): String = try {
        val m = com.qinl.car.pub.bluetooth.BydNativeBtBridge.getCommandCodes()
        if (m.isEmpty()) {
            " （native 层未加载或取不到码 —— 此时所有动作都会回落到硬编码值，可靠性未知）"
        } else {
            val body = m.entries.chunked(3).joinToString("\n") { row ->
                " " + row.joinToString("   ") { (k, v) ->
                    if (v in 1..0xFE) "%s=0x%02x".format(k, v) else "%s=--".format(k)
                }
            }
            body + "\n ★ 取不到（--）或不在本表里的动作，才会用硬编码兜底；" +
                "手工标定表已证伪（闪灯曾写 0x0a，so 真值 0x16），兜底值仅供参考。"
        }
    } catch (_: Throwable) {
        " （码表读取失败）"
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
     * 每条都写清「开/关分别意味着什么」—— 用户要的就是这个。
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
        row("靠近自动解锁", onOff(autoNear),
            "开 = 判定“人走近了”就自动发解锁。关掉后波形照画、只显示不控车（排查时建议关掉，避免它真的动车）。")
        row("离开自动锁车", onOff(autoFar),
            "开 = 判定“人走远了”就自动熄火/关窗/锁车（按下面的联动步骤）。关掉后不会自动锁。")
        /* ★ 3.26.152：拉门上电两个开关不在 AdvancedConfig 表里（存 BleRuntime 自己的 prefs），
           以前诊断包**看不到**它们 —— 排查「拉门不上电」时第一步就无法确认开关状态。
           现在连同指令与判据来源一起导出。 */
        run {
            val ds = runCatching { com.qinl.car.pub.wui.BleRuntime.doorStart(ctx) }.getOrDefault(false)
            val us = runCatching { com.qinl.car.pub.wui.BleRuntime.unlockStart(ctx) }.getOrDefault(false)
            val dCmd = runCatching {
                com.qinl.car.pub.wui.BleRuntime.doorStartCmdCn(
                    com.qinl.car.pub.wui.BleRuntime.doorStartCmd(ctx))
            }.getOrDefault("上电")
            val dSrc = runCatching {
                com.qinl.car.pub.wui.BleRuntime.doorStartSourceCn(ctx)
            }.getOrDefault("蓝牙车况")
            row("拉门自动上电", "${onOff(ds)}（指令=$dCmd｜判据=$dSrc）",
                "开 = App 解锁（界面 / 小部件 / 锁屏卡 / 通知 / 走近自动）或车辆被外部解锁（NFC / 实体钥匙）后" +
                    " 30 秒内，主驾门「关→开」就发一次" + dCmd + "；一次布防只发一次。" +
                    "★ 3.26.152 起外部解锁（NFC/钥匙）也布防；但「已上电」或车内外判定=车内时不布防。" +
                    "外部解锁靠 0x32 锁态帧观察：App 必须连着车机且「订阅 0x32」开着，断链时看不到（只能等 App 自己解锁）。" +
                    "★ 3.26.155：外部解锁观察到布防时门已开 = 用户已拉门（解锁到看到锁态翻转有 0.5~2s 延迟）→ 直接上电，不再放弃。" +
                    "★ 3.26.163 下车冷却期（3.26.164 起 15 分钟 → 3 分钟）：熄火沿（电源 ON→OFF）后 3 分钟内一律不布防 —— 行车落锁的车「下车开门解联」也会翻转锁态，" +
                    "那不是「人回来上车」；冷启动首帧即熄火不记沿，停车几小时后回来上车不受影响。" +
                    "注：若用户为修 NFC 把 0x32/0x36 关了，外部解锁这条路自然失效（App 内解锁不受影响），属预期取舍。")
            row("解锁即上电", onOff(us),
                "与「拉门自动上电」二选一：开 = 解锁指令发出 1.5 秒后直接发一次" + dCmd + "，不等拉门。" +
                    "切到这一项会自动关掉拉门上电（反之亦然）。")
        }
        // ★ 3.26.155：订阅通道四态 —— 「NFC 刷不开 / 靠近不解锁」的排查第一步就是看这四条，
        //   以前诊断包里没有，只能靠用户口述「我关了哪条」。
        run {
            fun sb(k: String) = runCatching { com.qinl.car.pub.AdvancedConfig.bool(k) }.getOrDefault(true)
            row("车况订阅通道",
                "0x23=${onOff(sb("ble.stateSub23"))}｜0x28=${onOff(sb("ble.stateSub28"))}｜" +
                    "0x32=${onOff(sb("ble.stateSub32"))}｜0x36=${onOff(sb("ble.stateSub36"))}",
                "关掉的那条不再解析、重连后也不再下发。" +
                    "NFC 刷不开的实测定案 = 关 0x32 与 0x36 即恢复（0x23/0x28 可继续开着）；" +
                    "代价：外部解锁（NFC/钥匙）的拉门上电观察失效，App 内解锁不受影响。")
        }
        // ★★★ 3.26.154：签到 —— 以前诊断包里没有这一段，用户说「自动签到没自己签」只能靠
        //   日志里那几行 [签到] 猜；现在开关、今日状态、凭据有无、最近 7 天账目、下次重试都在这里。
        run {
            val sOn = runCatching { com.qinl.car.pub.sign.SignInClient.autoOn(ctx) }.getOrDefault(true)
            val snap = runCatching {
                com.qinl.car.pub.sign.SignInClient.snapshot(ctx)
            }.getOrElse { JSONObject() }
            val lg = runCatching {
                com.qinl.car.pub.sign.SignInClient.ledgerOf(ctx, 7)
            }.getOrElse { org.json.JSONArray() }
            val days = StringBuilder()
            for (i in 0 until lg.length()) {
                val o = lg.optJSONObject(i) ?: continue
                if (days.isNotEmpty()) days.append("｜")
                days.append(o.optString("d")).append(" ")
                days.append(
                    if (o.optInt("ok") == 1)
                        (if (o.optInt("dup") == 1) "已签" else "+" + o.optInt("gain"))
                    else "未签"
                )
            }
            val atMs = snap.optString("at").toLongOrNull() ?: 0L
            val atTxt = if (atMs > 0L) SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(atMs)) else "无"
            val nextTxt = snap.optString("next").ifEmpty { "" }
            row("每日自动签到",
                "${onOff(sOn)}（今日=${if (snap.optString("today") == "1") "已签" else "未签"}" +
                    "｜凭据=${if (snap.optString("loggedIn") == "1") "有" else "无"}）",
                "开 = 每天第一次打开 App 或服务心跳时自动签一次；今天已签、凭据不可用、或正在退避就跳过。" +
                    "上次=$atTxt ${snap.optString("msg").ifEmpty { "无" }}" +
                    (if (nextTxt.isEmpty()) "" else "；下次重试 $nextTxt") +
                    "。最近 7 天：" + (days.toString().ifEmpty { "无记录" }) +
                    "。★ 3.26.154 起打开 App 也会补签（以前只靠后台服务心跳，没保活就永远不签）。")
        }
        // ★★★ 3.16.70：不再有「常连模式」开关（已固定纯直连），导出里如实写连接方式，
        //   免得排查时看到"常连=开/关"还以为能切。
        row("连接方式", "纯直连（固定）",
            "App 直接连车机蓝牙并完成认证，用连接态信号强度判走近 / 离开；控车与车况都走这一条连接。" +
                "广播扫描只在**未绑定车机地址**时用于认车，绑定后整条停掉。")

        // ★ 3.21.81：「启动/熄火突然不试蓝牙了」必须能在这张表里一眼看到原因
        run {
            val seen3d = runCatching { com.qinl.car.pub.wui.BleRuntime.cond3dSeen(ctx) }.getOrDefault(false)
            val dkLive = runCatching { com.qinl.car.pub.CarStateGate.dkLiveSeen() }.getOrDefault(false)
            val su = runCatching { com.qinl.car.pub.wui.BleRuntime.bleStartUnsupported(ctx) }.getOrDefault(false)
            val of = runCatching { com.qinl.car.pub.wui.BleRuntime.bleOffUnsupported(ctx) }.getOrDefault(false)
            row("启动/熄火自学",
                "新车机=${if (seen3d || dkLive) 1 else 0}（见过0x3D=${if (seen3d) 1 else 0}" +
                    " 见过DK订阅帧=${if (dkLive) 1 else 0}）｜不支持蓝牙启动=${if (su) 1 else 0}" +
                    "｜不支持蓝牙熄火=${if (of) 1 else 0}",
                "新车机 = 见过 0x3D 或见过 DK 专属订阅帧（0x32/0x36）⇒ 永不参与学习（学习分支第一行就退出）。" +
                    "★ 3.26.51：订阅时代 DK 基本不再推 0x3D，见过标记补订阅帧口径（否则 DK 丢帧会被误学「不支持」）。" +
                    "「不支持」= 连续 3 次「写出去了但车机无回执、且动作前车况未达成」，之后该动作直接走云端、不再试蓝牙；" +
                    "蓝牙成功一次会自动清零并撤销。换车/换钥匙会重新学（resetPowerLearn）。")
        }

        // ★★★ 3.20.65：「切了图标桌面没看到」最容易扯皮 —— 这里把三套别名的**系统状态**和
        //   系统报告的入口数一起写出来：入口数=1 说明包是有图标的（桌面自己没刷新/没放回去），
        //   入口数=0 说明组件真被禁光了（App 会在下次启动自愈）。
        sb.appendLine()
        sb.appendLine("【桌面图标】")
        runCatching {
            row("图标入口", com.qinl.car.pub.IconSwitcher.stateText(ctx),
                "三套图标靠 activity-alias 的启用状态切换，同一时刻只该有 1 个启用。" +
                    "「系统入口数」是问系统这个包有几个桌面入口：1 = 正常（桌面没显示就是桌面没刷新，从应用列表拖回即可）；" +
                    "0 = 组件全被禁用（下次启动 App 会自动恢复）；>1 = 重复，自愈时会只留当前那套。")
        }

        sb.appendLine()
        sb.appendLine("【判定阈值】")
        val en = runCatching { CredentialManager.getInt(CredentialManager.RSSI_ENTER, -70) }.getOrDefault(-70)
        val ex = runCatching { CredentialManager.getInt(CredentialManager.RSSI_EXIT, -80) }.getOrDefault(-80)
        row("靠近阈值（进入）", "$en dBm",
            "净化值升到这条线以上 = 认为车在附近。数值越大（越接近 0）= 要求越近才认。")
        row("离开阈值", "$ex dBm",
            "净化值掉到这条线以下并持续若干秒 = 认为人走远。数值越小 = 要求离得更远才锁。")
        // ★★★ 3.20.62：口袋遮挡补偿 —— 上面两条是**基准值**，实际判定用的是"基准 − 补偿"。
        //   现场复盘「日志里写着阈值 -70，为什么 -78 就开门了」时，答案就在这里。
        runCatching {
            val pocketDb = com.qinl.car.pub.PocketSense.offsetDb()
            row("口袋遮挡补偿",
                if (pocketDb > 0) "-$pocketDb dB（基准 $en/$ex → 实际判定 ${en - pocketDb}/${ex - pocketDb} dBm）"
                else "0 dB（当前未生效）",
                "手机揣兜/放包里（息屏 + 距离传感器被挡）时把两条阈值一起下移。下移量自动学习（基准见「固定补偿量」，0=自动）。状态：" +
                    com.qinl.car.pub.PocketSense.stateLabel())
        }
        // ★★★ 3.20.63：后台停扫（WiFi 信号门槛）—— 排查「到家了怎么还在扫/怎么不扫了」必看。
        runCatching {
            val st = com.qinl.car.pub.wui.BleRuntime
            val cfg = st.bgWifiSsids(ctx)
            val thr = st.bgWifiRssi(ctx)
            val link = st.wifiLink(ctx)
            val on = st.wifiPauseActive(ctx)
            val sig = when {
                link == null -> "未连 WiFi"
                !link.rssiKnown -> "信号值不可读"
                else -> "${link.rssi} dBm"
            }
            /* ★ 3.24.32：任意 WiFi 名模式也是一条完整路径（有门槛、有判定），
               不能因为名单空就写「未设置」。 */
            val anyOn = st.bgWifiAny(ctx)
            /* ★ 3.24.65：名单模式的门槛是**当前命中那条场景**的，不是全局值。
               原来这里两种模式都打全局，才出现「诊断写 -80、实际按 -70 判」的复盘困惑。 */
            val hitThr = if (anyOn) null else try {
                val ss = link?.ssid ?: ""
                if (ss.isEmpty()) null else com.qinl.car.pub.BgScene.wifi(ctx)
                    .firstOrNull {
                        it.usable && (ss == it.ssid || ss.endsWith(it.ssid) || it.ssid.endsWith(ss))
                    }?.rssi
            } catch (_: Throwable) {
                null
            }
            val listThr = hitThr ?: thr
            row("后台停扫（WiFi）",
                if (anyOn) "任意 WiFi ｜ 当前=${link?.ssid ?: "-"}（$sig）｜ 门槛 $thr（退出 ${thr - com.qinl.car.pub.wui.BleRuntime.BG_WIFI_RSSI_HYST}）｜ " +
                    (if (on) "正在停扫" else "照常扫描")
                else if (cfg.isEmpty()) "未设置"
                else "名单=$cfg ｜ 当前=${link?.ssid ?: "-"}（$sig）｜ 门槛 $listThr（退出 ${listThr - com.qinl.car.pub.wui.BleRuntime.BG_WIFI_RSSI_HYST}）｜ " +
                    (if (on) "正在停扫" else "照常扫描"),
                "连上 WiFi 且信号不弱于门槛才停后台扫描（省电）——两套门槛各管各的：「任意名字」用全局门槛（蓝牙页开关下面那个输入框），「名单」用每条场景自己的门槛；迟滞都是 5dB。名单模式需定位权限，任意模式不需要。WiFi 边缘（还连着但信号已弱）不停 —— 那通常是人正往车那边走，停了会让自动解锁整段失效。")
            if (st.wifiVerdict.isNotEmpty()) sb.appendLine("  · 判定 = ${st.wifiVerdict}")
            /* ★★★ 3.26.88（用户 2026-11-27「各种停止采集 详细检查」）：
               **导出补上总开关 / 充电停采 / 当前停采原因。**

               旧版这一整块只有 WiFi 一条 —— 用户报「充电不停止采集」时，
               导出包里根本没有「充电停采开关」的值，也没写「此刻是不是插着电」，
               只能靠猜是开关没开、判据失效，还是服务被别的入口拉起来了。
               三行补上，「停没停、因为什么停、为什么没停」一眼可判。 */
            row(
                "后台采集总开关",
                if (st.userPauseOn(ctx)) "已关闭（后台全部停止）" else "已开启",
                "桌面卡/设置页那颗「开采集 / 关采集」。关掉 = 服务真停、长连接断开、看门狗拉起也立刻退出（3.26.88 起 onCreate 早退还会顺手清残留直连与传感器）。"
            )
            row(
                "充电时停止采集",
                if (st.chargePauseOn(ctx)) "已开启" else "已关闭（充电也照常采集）",
                "开启后：插着充电器就停采，拔掉立即恢复。判的是「线插着没有」（EXTRA_PLUGGED），不是「电池此刻在不在进电」—— 快充涓流阶段后者会短暂变 false。"
            )
            row(
                "此刻电源 / 是否因此停采",
                "插着=${if (st.isPlugged(ctx)) "是" else "否"}" +
                    " ｜ 充电停采=${if (st.chargePauseActive(ctx)) "生效中" else "未生效"}",
                "两个值都拆开写：开关开着但「插着=否」说明系统没读到电源状态；两边都是「是/生效中」却还在采集，就是停采链路（AutoPause/服务）没跑。"
            )
            val stopCode = runCatching { com.qinl.car.pub.AutoPause.stopReasonCode(ctx) }.getOrDefault("")
            /* ★★★ 2026-12-07 补回 141 升级遗漏：围栏停采码 geofence 已在 stopReasonCode
               里返回，但这里的原因说明文字一直没列它 —— 诊断包里看到 geofence 却查不到
               含义。按短路链顺序补齐：wifi → geofence → sched → charge。 */
            row(
                "当前停采原因",
                if (stopCode.isEmpty()) "没在停（正在采集）" else stopCode,
                "manual=总开关关 ｜ wifi=WiFi 信号够 ｜ geofence=离开地理围栏 ｜ sched=定时时段 ｜ charge=充电中。空 = 都不成立。"
            )
        }
        /* ★★★ 3.26.92：**被动帧台账** —— 车机主动推了哪些类型、各多少帧、最后一帧长什么样。
           旧版对不认识的类型只打一行「（忽略）」就丢，于是「这台车报不报后备箱 / 门位在哪条帧」
           只能靠改代码去试。台账只收已到的帧、不订阅任何东西，标定页的数据源就是按它列的。 */
        runCatching {
            val lines = com.qinl.car.pub.PassiveFrameBook.detailLines()
            if (lines.isNotEmpty()) {
                sb.appendLine()
                lines.forEach { sb.appendLine(it) }
            }
        }
        sb.appendLine()
        /* ★★★ 3.26.122（工单「左前门开着走远，App 没提示也没锁」）：
           **门态数据源（标定）** —— 门控/布防到底有没有原料。

           以前诊断包只有「被动帧台账」，能看到车机推了哪些帧，但看不到
           「后备箱位标定过没有」。而这台车后备箱位不在协议固定字段里，
           未标定 = 这一维不存在（锁车不拦、布防不等）。
           结果每次都要反问用户「标定页量过没」，一份包答不了。 */
        sb.appendLine("【门态数据源（标定）】（门控/布防有没有原料）")
        runCatching {
            val mask = CabinCalib.doorAllMask()
            row("四门位图掩码",
                if (mask == 0) "未标定（按低 4 位 bit0~3 = 四门）" else "0x%02X（本车标定值）".format(mask),
                "0x23 第 5 字节（i4）/ 0x28 的 mCarDoorState 按这个掩码数「几扇门开着」。未标定用协议默认的低 4 位。")
            val cal = CabinCalib.trunkCalibText()
            if (cal.isNotEmpty()) {
                val at = CabinCalib.trunkAt()
                val whenTxt = if (at > 0L)
                    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(at))
                else "时间未知"
                row("后备箱位（蓝牙）", "已标定：$cal（$whenTxt）",
                    "0x23/0x32/0x36 里这一位 = 后备箱开合。标定过才参与锁车门控与布防等待。")
            } else {
                row("后备箱位（蓝牙）",
                    "未标定 → 这一维没有数据源",
                    "蓝牙帧里后备箱位不是协议固定字段，必须在标定页用「开箱前后逐位差分」量出来。" +
                        "未标定 = 锁车不因后备箱拦、布防也不等后备箱；此时只剩云端 trunkLid 一路（车机离线就没有）。")
            }
        }
        sb.appendLine()
        sb.appendLine("【锁车联动步骤】（锁车指令必发，下面这些是附加动作）")
        val steps = runCatching { CredentialManager.lockSteps() }.getOrDefault(emptyList())
        sb.appendLine("  · 当前 = ${if (steps.isEmpty()) "只锁车（不做附加动作）" else steps.joinToString(" + ")}")
        sb.appendLine("      说明：勾了哪几项，每次（蓝牙 / 云端任一路）锁车都会顺带做。熄火与“关空调熄火”互斥。")
        // ★★★ 3.20.39：**实际执行顺序**也打出来 —— 顺序可调后，"勾了什么"已经不足以复盘，
        //   排查「先锁车还是先熄火」必须看这一行（关车窗永远最后）。
        val seq = runCatching { CredentialManager.lockChainOrder() }.getOrDefault(listOf("lock"))
        val cn = mapOf("lock" to "锁车", "off" to "熄火", "ac_off" to "熄火候选", "windows" to "关车窗")
        sb.appendLine("  · 执行顺序 = " + seq.map { cn[it] ?: it }.joinToString(" → ") +
            "（用户设置：${if (runCatching { CredentialManager.lockOrder() }.getOrDefault("lock") == "off") "先熄火" else "先锁车"}" +
            "；关车窗固定最后）")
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

    /** 车型图探测小结：读落盘的 vehicle_probe.json，给出是否有图片 URL 的结论。 */
    private fun vehicleProbeText(ctx: android.content.Context): String = buildString {
        val f = java.io.File(ctx.filesDir, "vehicle_probe.json")
        if (!f.exists() || f.length() == 0L) {
            appendLine("  车况 JSON：未落盘（本次会话还没成功解密过车况，或用的是旧版本）")
            appendLine("  车型图 URL：无法判定 —— 请连一次车/刷新车况后再导出")
            return@buildString
        }
        val txt = try { f.readText(Charsets.UTF_8) } catch (_: Throwable) { "" }
        appendLine("  车况 JSON：已落盘（${txt.length} 字符，zip 内 vehicle_probe.json 是完整原文）")
        val stored = try { CredentialManager.get("car_img_url").trim() } catch (_: Throwable) { "" }
        appendLine("  抽取到的车型图 URL：${stored.ifEmpty { "（空 —— 抽取未命中，车况里没有可用的图片字段）" }}")
        // 列出 JSON 里所有像图片 URL 的值，供人工判断字段名
        val hits = ArrayList<String>()
        try {
            fun looksImg(s: String) = s.contains("http", true) &&
                (s.contains(".jpg", true) || s.contains(".png", true) || s.contains(".jpeg", true) ||
                 s.contains(".webp", true) || s.contains("image", true) || s.contains("pic", true))
            fun walk(n: Any?, d: Int) {
                if (n == null || d > 8 || hits.size >= 30) return
                when (n) {
                    is org.json.JSONObject -> {
                        val it = n.keys()
                        while (it.hasNext()) {
                            val k = it.next() ?: continue
                            val v = n.opt(k)
                            if (v is String && looksImg(v)) hits.add("$k = ${v.take(160)}")
                            else walk(v, d + 1)
                        }
                    }
                    is org.json.JSONArray -> for (i in 0 until n.length()) walk(n.opt(i), d + 1)
                }
            }
            walk(org.json.JSONObject(txt), 0)
        } catch (_: Throwable) {}
        if (hits.isEmpty()) {
            appendLine("  JSON 内疑似图片 URL 字段：无（车况里可能真的不返回车型图）")
        } else {
            appendLine("  JSON 内疑似图片 URL 字段（前 30）：")
            for (h in hits) appendLine("      $h")
        }
    }

    // ═══════════════════ ③ zip ═══════════════════

    private fun buildZip(zipFile: File, txt: File, png: File?, nameBase: String) {
        ZipOutputStream(zipFile.outputStream().buffered()).use { zos ->
            fun put(name: String, bytes: ByteArray) {
                zos.putNextEntry(ZipEntry(name)); zos.write(bytes); zos.closeEntry()
            }
            put(txt.name, txt.readBytes())
            png?.let { if (it.exists()) put(it.name, it.readBytes()) }
            // ★ 3.26.116-diag：附上车况 JSON 原文（车型图 URL 排查用）
            val probeFile = try {
                java.io.File(com.qinl.car.pub.QinlApp.Companion.appContext!!.filesDir, "vehicle_probe.json")
            } catch (_: Throwable) { null }
            probeFile?.let { if (it.exists() && it.length() > 0) put("vehicle_probe.json", it.readBytes()) }
            // ★ 诊断增强：vehicleInfo / watchBlueInfo 原始响应各自独立落盘，排查车型图 URL 到底在不在云端返回里
            val ctx = try { com.qinl.car.pub.QinlApp.Companion.appContext } catch (_: Throwable) { null }
            if (ctx != null) {
                for (n in arrayOf("probe_vehicleInfo.json", "probe_watchBlueInfo.json")) {
                    val pf = java.io.File(ctx.filesDir, n)
                    if (pf.exists() && pf.length() > 0) put(n, pf.readBytes())
                }
            }
            put("README.txt", readme(nameBase, txt.name, png?.name ?: "", probeFile != null && probeFile.exists() && probeFile.length() > 0).toByteArray(Charsets.UTF_8))
        }
    }

    private fun readme(nameBase: String, txtName: String, pngName: String, probeInZip: Boolean = false): String = buildString {
        appendLine("秦L 车机助手 · 诊断包（$nameBase）")
        appendLine("─────────────────────────────────────")
        appendLine("$txtName     诊断正文：环境 / 你的设置（含每项说明）/ 运行日志")
        if (pngName.isNotEmpty()) {
            appendLine("$pngName    导出那一刻示波器的真实画面")
            appendLine("                        （蓝线=过滤后的判定值，点是采样，横虚线=阈值，竖虚线=自动动作）")
        }
        appendLine()
        if (probeInZip) {
            appendLine("vehicle_probe.json    车况 JSON 原文（排查桌面小组件车型图 URL 用）")
        }
        appendLine()
        appendLine("怎么用：把这几个文件（或整个 zip）发给 AI，说清现象即可。")
        appendLine("例：『14:02 那段 1 分钟的下坡，人一直在车上，为什么锁了车？』")
    }

    // ═══════════════════ ④ 复制到公共下载目录 ═══════════════════

    /**
     * 把沙盒里生成的文件复制一份到 `/sdcard/Download/`。
     *
     * - API 29+ ：MediaStore.Downloads（免存储权限；IS_PENDING 保证复制完才对外可见，
     *              文件管理器不会看到半截文件）
     * - API < 29：getExternalStoragePublicDirectory + File（老系统靠 WRITE_EXTERNAL_STORAGE）
     * - 任一步失败：跳过该文件，**不中断其余文件**，最后整体返回空 Map（调用方回退显示沙盒路径）
     *
     * @return 文件名 → content:// Uri（只含复制成功的）
     */
    private fun publishToDownload(ctx: Context, files: List<File>): Map<String, Uri> {
        if (files.isEmpty()) return emptyMap()
        return try {
            if (Build.VERSION.SDK_INT >= 29) publishViaMediaStore(ctx, files)
            else publishViaPublicFile(ctx, files)
        } catch (t: Throwable) {
            AppLog.add("诊断包复制到 Download 失败：${t.message}")
            emptyMap()
        }
    }

    @RequiresApi(29)
    private fun publishViaMediaStore(ctx: Context, files: List<File>): Map<String, Uri> {
        val res = ctx.contentResolver
        val out = LinkedHashMap<String, Uri>()
        for (f in files) {
            if (!f.exists() || f.length() <= 0L) continue
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(f.name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = runCatching {
                res.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            }.getOrNull() ?: continue

            val wrote = runCatching {
                val os = res.openOutputStream(uri) ?: return@runCatching false
                os.use { o -> f.inputStream().use { i -> i.copyTo(o, 64 * 1024) } }
                true
            }.getOrDefault(false)

            if (!wrote) {
                runCatching { res.delete(uri, null, null) }
                continue
            }
            // 收尾：置 IS_PENDING=0，文件才真正出现在 /sdcard/Download/
            runCatching {
                res.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null)
            }
            out[f.name] = uri
        }
        return out
    }

    private fun publishViaPublicFile(ctx: Context, files: List<File>): Map<String, Uri> {
        @Suppress("DEPRECATION")
        val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            ?: return emptyMap()
        if (!pub.exists() && !pub.mkdirs()) return emptyMap()
        val out = LinkedHashMap<String, Uri>()
        for (f in files) {
            if (!f.exists()) continue
            val dst = File(pub, f.name)
            val ok = runCatching {
                f.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o, 64 * 1024) } }
            }.isSuccess
            if (!ok) continue
            val uri = runCatching {
                FileProvider.getUriForFile(ctx, ctx.packageName + AUTHORITY_SUFFIX, dst)
            }.getOrNull() ?: continue
            out[f.name] = uri
        }
        return out
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.US)) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "zip" -> "application/zip"
        else -> "text/plain"
    }

    // ═══════════════════ ⑤ 分享 ═══════════════════

    private fun askShare(act: Activity, items: List<ShareItem>, dirHint: String) {
        if (items.isEmpty()) return
        act.runOnUiThread {
            try {
                val labels = items.map { it.label }.toTypedArray() +
                    arrayOf("只关闭（文件已存在 $dirHint 目录）")
                AlertDialog.Builder(act)
                    .setTitle("诊断包已生成")
                    .setItems(labels) { _, which ->
                        if (which < items.size) shareOne(act, items[which])
                    }
                    .setCancelable(true)
                    .show()
            } catch (_: Throwable) {}
        }
    }

    private fun shareOne(act: Activity, item: ShareItem) {
        val f = item.file
        try {
            // 优先公共目录的 content:// Uri（文件已经在 /sdcard/Download/ 里，谁都能读）
            val uri: Uri = item.uri ?: FileProvider.getUriForFile(
                act, act.packageName + AUTHORITY_SUFFIX, f
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mimeOf(f.name)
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

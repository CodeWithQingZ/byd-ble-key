package com.qinl.car.pub

import android.content.Context
import java.io.File

/**
 * ★★★ 3.21.76（用户 2026-11-09）：「取消日志自动上传，取消日志自动保存功能，
 *   清理用户手机上历史的日志。我发现占用内存非常高。只保留导出诊断日志。」
 *
 * ═══════════════ 本类现在是**空壳** ═══════════════
 *
 *   历史上这里承担三件事，现在**全部停掉**：
 *     · 写盘（`filesDir/logs/app-yyyyMMdd.txt`，每 30 秒 flush 一次）—— 停；
 *     · 自动上传（启动 90 秒后首次、之后每天一次、失败即时触发）—— 停；
 *     · 手动上传（设置页按钮 / 长按「关于作者」）—— 停。
 *
 *   为什么保留这个类而不直接删：全仓有十来处调用点（WebBridge / DiagExport /
 *   UpdateChecker / QinlApp）。直接把类删掉会让所有调用点编译失败，改动面从
 *   「一个类」扩散到「十个文件 + 前端」—— 风险远大于收益。
 *   现在**签名全保留、行为全变空**，调用点一个都不用动，语义上也不会再往外发一个字节。
 *
 * ═══════════════ 唯一还活着的能力 ═══════════════
 *   · [purgeLegacyFiles]：启动时删除历史日志文件（用户明确要求"清理用户手机上历史的日志"）；
 *   · [readRecent]：从 **AppLog 内存**读 —— 给「导出诊断包」用，不再读文件；
 *   · [clearLocal]：清空内存日志 + 顺手再删一遍残留文件。
 *
 *   ⇒ 日志的实际存储 = AppLog 的内存环形数组（[AdvancedConfig] `log.maxLines` 控制行数）。
 *     退出 App 即消失，不占存储、不留痕迹。
 */

object LogUploader {

    /**
     * ★★★ 3.21.76：**启动时清理历史日志文件**（用户指令「清理用户手机上历史的日志」）。
     *
     *   删三类：
     *     ① `filesDir/logs/app-*.txt` —— 旧的按天日志（最大的一块，以前能攒到几十 MB）；
     *     ② `filesDir/logs/` 下的其它残留文件（.tmp / 旧版本命名）；
     *     ③ 整个 `logs` 目录（删完文件后若为空就一并删掉，别留空壳）。
     *
     *   ⚠ 每次冷启动都执行 —— 幂等且极便宜（就是一次 listFiles）。
     *     不做"只清一次"的标记：万一某天有代码路径又把文件写回来，下次启动还能扫掉。
     */
    fun purgeLegacyFiles(ctx: Context) {
        try {
            val d = File(ctx.filesDir, "logs")
            if (!d.exists()) return
            var removed = 0
            var bytes = 0L
            d.listFiles()?.forEach { f ->
                try {
                    if (f.isFile) {
                        bytes += f.length()
                        if (f.delete()) removed++
                    } else if (f.isDirectory) {
                        f.listFiles()?.forEach { sub ->
                            try {
                                bytes += sub.length()
                                if (sub.delete()) removed++
                            } catch (_: Throwable) {}
                        }
                        f.delete()
                    }
                } catch (_: Throwable) {}
            }
            // 目录空了就删掉，别在用户手机上留一个空文件夹。
            try { d.delete() } catch (_: Throwable) {}
            if (removed > 0) {
                try {
                    AppLog.add("已清理历史日志文件 ${removed} 个（${bytes / 1024 / 1024} MB）—— 本版起日志只存在内存")
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    /** 由 QinlApp.onCreate 调一次。做且仅做两件事：记住 context、清理历史落盘日志。 */
    fun start(ctx: Context) {
        attach(ctx)
        purgeLegacyFiles(ctx.applicationContext)
    }

    // ───────────────── 以下全部为空实现（原来的自动上传 / 写盘） ─────────────────

    /** 原：入缓冲 → 30 秒后写盘。现：直接丢弃。★ 别改回来。 */
    fun enqueue(line: String) { }

    /** 原：把缓冲写盘。现：无事可做（没有文件了）。 */
    fun flushAsync() { }

    /** 原：用户点「上传日志」。现：已取消 —— 唯一出口是「导出诊断包」。 */
    fun uploadNow() { }

    /** 原：定时自动上传。现：已取消。 */
    fun autoUpload(reason: String) { }

    /** 原：失败即时上传。现：已取消。 */
    fun autoUploadOnFailure(reason: String, group: String) { }

    /** 接收地址已不再使用（上传能力整体移除）。保留空串供旧界面字段显示。 */
    fun logHost(): String = ""
    fun logPort(): String = ""

    /** 设置页状态行用。 */
    fun lastNote(): String = "已取消（本版日志只存内存，需要时请「导出诊断包」）"

    /**
     * 读最近日志 —— **从 AppLog 内存取**，不再读文件。
     *
     * 签名保持不变（调用方按"最多读多少行"传参），语义变成"内存里最近 N 条"。
     */
    fun readRecent(maxLines: Int = 400): String {
        return try {
            val n = maxLines.coerceIn(1, 20_000)
            AppLog.recent(n)
        } catch (_: Throwable) { "" }
    }

    /**
     * 清空日志。
     *
     * 现在只需要清一件事：AppLog 的内存数组。
     * 另外顺手再扫一遍残留文件 —— 万一有历史残留，清按钮也能一并带走。
     */
    fun clearLocal() {
        try { AppLog.clear() } catch (_: Throwable) {}
        try {
            val ctx = ctxRef
            if (ctx != null) purgeLegacyFiles(ctx)
        } catch (_: Throwable) {}
    }

    /**
     * 给 [clearLocal] 用的 context。
     *
     * ⚠ 单独存一份而不是复用原来的 appCtx —— 原来的 appCtx 只在 start() 里赋值，
     *   而 start() 现在只做清理。这里保持"随时可清"的语义。
     */
    @Volatile private var ctxRef: Context? = null

    /** 记录 applicationContext（QinlApp 侧或任意早期调用点都可以补一下）。 */
    fun attach(ctx: Context) {
        try { ctxRef = ctx.applicationContext } catch (_: Throwable) {}
    }
}

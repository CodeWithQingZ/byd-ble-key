package com.qinl.car.pub

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ★★★ 3.23.47（用户 2026-11-14「鸿蒙 4.0 用卓易通 后台不能保活…这是日志」）：
 *
 *   **死前现场快照 —— 只留最后一次死亡，覆盖写，不写日常日志。**
 *
 * ## 为什么必须有（这次是真的被卡住了）
 *   3.21.76 按用户要求「取消日志自动保存」之后，`AppLog` 只在内存里滚 ——
 *   进程一被系统清掉，**被杀前的全部证据一起消失**。
 *   diag-20261113-193516 就是活例子：用户报"后台保活不住"，
 *   包里的日志正文只有 **61 行 / 30 秒**，全是刚冷启动的那一下；
 *   前一个进程活了 10281 秒，那 2 小时 51 分钟里发生过什么，一个字都没有。
 *   ⇒ 没有现场就没法定位，只能靠猜版本、猜厂商、猜设置。
 *
 * ## 和「取消日志自动保存」不冲突
 *   · 不是按天写、不是逐条写、不上传、不累积 —— 只有**一个文件**，每次覆盖；
 *   · 只写最近 [KEEP_LINES] 行，最多 ~250KB，且只在「进程可能要被干掉」的信号上写；
 *   · 下次冷启动**读完即删**，并入当前日志，导出诊断包时才被带出去。
 *   本质是"事故现场快照"，不是"日志持久化"。
 *
 * ## 触发点（都是系统给的最后一次说话机会）
 *   · `Application.onTrimMemory`（RUNNING_LOW 以上）—— 内存压力，lowmemorykiller 的前奏；
 *   · `Service.onTaskRemoved` —— 用户从最近任务划掉；
 *   · `Service.onDestroy` —— 服务被回收 / 被 stop。
 *   ⚠ 部分 ROM（小米 HyperOS、鸿蒙容器）这些回调**一个都不派**，进程直接被抹 ——
 *     那种情况本机制也无能为力，只能靠下一次冷启动的「上一个进程活了 N 秒」反推。
 *     所以它是"派到就赚到"，不是"一定能拿到"。
 */
object DeathSnapshot {

    private const val FILE_NAME = "last_death.log"
    private const val TMP_NAME = "last_death.log.tmp"

    /** 保留多少行。250 行 ≈ 4~5 分钟的正常节奏（含每秒一条的「靠近诊断」）。 */
    private const val KEEP_LINES = 250

    /** 两个信号挨着来时（划掉 → onDestroy）只写第一份，避免把更早、更有价值的那份覆盖掉。 */
    private const val MIN_GAP_MS = 5_000L

    @Volatile private var lastSaveAt = 0L

    /** 落盘一次现场。[why] 会写进文件头，下次启动时一眼看出是哪种死法。 */
    fun save(ctx: Context?, why: String) {
        val c = ctx?.applicationContext ?: return
        val now = System.currentTimeMillis()
        if (now - lastSaveAt < MIN_GAP_MS) return
        lastSaveAt = now
        try {
            val body = AppLog.tail(KEEP_LINES)
            if (body.isBlank()) return
            val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(now))
            val f = File(c.filesDir, FILE_NAME)
            val tmp = File(c.filesDir, TMP_NAME)
            tmp.writeText("# 上个进程最后现场｜$ts｜$why\n$body", Charsets.UTF_8)
            // 原子替换：先删目标再改名，避免 rename 在部分 ROM 上因目标存在而失败。
            if (!tmp.renameTo(f)) {
                try { f.delete() } catch (_: Throwable) {}
                tmp.renameTo(f)
            }
        } catch (_: Throwable) {
        }
    }

    /** 冷启动时把上一次的现场并入 [AppLog]，读完即删。 */
    fun consumeInto(ctx: Context) {
        try {
            val f = File(ctx.applicationContext.filesDir, FILE_NAME)
            if (!f.isFile || f.length() <= 0L) return
            val txt = try { f.readText(Charsets.UTF_8) } catch (_: Throwable) {
                try { f.delete() } catch (_: Throwable) {}
                return
            }
            try { f.delete() } catch (_: Throwable) {}
            if (txt.isBlank()) return

            var why = ""
            val body = StringBuilder()
            for (ln in txt.lineSequence()) {
                if (ln.startsWith("# 上个进程最后现场")) {
                    val parts = ln.split("｜")
                    if (parts.size >= 3) why = parts[2].trim()
                    continue
                }
                if (ln.isNotBlank()) body.append(ln).append('\n')
            }
            if (body.isEmpty()) return

            AppLog.add(
                "═══ 上个进程的死前现场（${why.ifEmpty { "未知原因" }}；以下 ${body.count { it == '\n' }} 行是它最后一次落盘的内容，" +
                    "进程随后被系统清掉）═══"
            )
            for (ln in body.lineSequence()) {
                if (ln.isNotBlank()) AppLog.raw(ln)
            }
            AppLog.add("═══ 上个进程现场结束（以下为本次启动）═══")
        } catch (_: Throwable) {
        }
    }
}

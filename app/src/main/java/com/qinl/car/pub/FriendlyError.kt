package com.qinl.car.pub

import android.util.Log

/**
 * 技术错误 → 中文人话。
 *
 * ★ 用户要求（2026-09-18）：「给用户看的日志不需要显示明文」。
 *   界面上永远只出现中文人话；URL / HTTP 状态码 / 响应体片段 / 异常类名一律不外露。
 *   需要排查时看 Logcat（TAG=QinLFriendly），那里保留完整原始信息。
 */
object FriendlyError {

    private const val TAG = "QinLFriendly"

    /** 含中文 = 服务器已经翻译成人话了（见服务器端 byd_service.py 的 _friendly()） */
    private fun isHuman(s: String): Boolean =
        s.isNotBlank() && s.any { it.code in 0x4E00..0x9FFF }

    /** 服务器人话里若还挂着「原始错误：...」尾巴，剪掉 */
    private fun trim(s: String): String {
        val cut = s.indexOf("原始错误")
        return (if (cut > 0) s.substring(0, cut) else s).trim().trimEnd('，', ',', '。', '：', ':')
    }

    /**
     * @param code      HTTP 状态码；<= 0 表示压根没连上
     * @param serverErr 服务器返回的 err 字段
     * @param rawBody   原始响应体，只用于补充判断，绝不外露
     */
    fun fromHttp(code: Int, serverErr: String? = null, rawBody: String? = null): String {
        val human = serverErr?.trim().orEmpty()
        if (isHuman(human)) return trim(human)

        val low = (human + " " + (rawBody ?: "")).lowercase()
        Log.w(TAG, "fromHttp code=$code err=$human body=${(rawBody ?: "").take(400)}")

        if (code <= 0) return "连不上服务器，检查手机能不能上网、以及设置页的服务器地址对不对"
        if (code == 401 || code == 403 || low.contains("bad key")) {
            return "连接密钥不对，回设置页核对「连接密钥」（一个字符都不能差）"
        }
        if (code == 404) return "服务器上没有这个功能，可能服务器版本旧了，联系作者更新"
        if (code == 408 || code == 504) return "服务器响应太慢，稍等一下再试"
        if (code in 500..599) return "服务器内部出错了，稍后再试；一直这样就联系作者"
        if (low.contains("timeout")) return "等服务器回话超时了，稍后再试"
        if (low.contains("json") || low.contains("unexpected")) {
            return "服务器返回的内容看不懂，检查设置页的服务器地址是不是填成了别的服务"
        }
        return "操作没成功，请稍后重试；一直不行就把日志发给作者（your@email.com）"
    }

    /**
     * ★★★ 2026-09-30（用户发火：「让你打印日志，发你好几次了，你找到问题了吗」）：
     * 原始技术详情 —— **只进 [AppLog]，不上界面**。这是排查的唯一凭据。
     *
     * 起因：`fromException` 兜底返回"原因不明"，把真实的异常类和 message **扔掉了**，
     * 而调用方（车况刷新）又只把中文文案推给界面、一个字都没写进日志 ⇒
     * 出来的只有"原因不明"，日志里也是空的，于是只能瞎猜。
     * 以后任何 catch → 一律先 `AppLog.add(FriendlyError.detail(e))`。
     */
    fun detail(e: Throwable?): String {
        if (e == null) return "（异常对象为 null —— 说明某处 catch 到的不是真异常）"
        val sw = java.io.StringWriter()
        e.printStackTrace(java.io.PrintWriter(sw))
        return sw.toString().take(2000)
    }

    /** 把任意异常翻译成人话 */
    fun fromException(e: Throwable?): String {
        if (e == null) return "操作没成功（异常为空，看日志）"
        Log.w(TAG, "fromException " + e.javaClass.name + ": " + e.message, e)

        val name = e.javaClass.simpleName
        val msg = e.message.orEmpty().lowercase()
        return when {
            name.contains("UnknownHost") || msg.contains("unable to resolve host") ->
                "连不上服务器，检查手机能不能上网、以及设置页的服务器地址对不对"
            name.contains("Connect") || msg.contains("connection refused") ->
                "服务器没响应，可能正在重启，稍后再试"
            name.contains("SocketTimeout") || msg.contains("timeout") ->
                "等服务器回话超时了，稍后再试"
            name.contains("SSL") -> "安全连接失败，检查服务器地址填得对不对"
            name.contains("JSON") -> "服务器返回的内容看不懂，检查服务器地址有没有填错"
            else -> {
                // ★ 兜底也要说出**是什么错**。原来一律"原因不明"，等于把线索删了。
                val raw = e.message.orEmpty().trim()
                when {
                    isHuman(raw) -> trim(raw)
                    raw.isEmpty() -> "操作没成功（$name，异常本身没带 message）"
                    else -> "操作没成功（$name：" + raw.take(120) + "）"
                }
            }
        }
    }
}

package com.qinl.car.pub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * ★★★ 3.21.83（用户 2026-11-09）：备车闹钟的落点。
 *
 * 只有一个动作 [ACTION_TICK]：到「预约时刻 - 10 分钟」时把计划交给云端。
 * 闹钟本身是**非精确**的（`setAndAllowWhileIdle`）—— 用户原话「要什么精确闹钟」，
 * 晚几分钟也无所谓，因为真正准点执行的是云端预约。
 */
class CarPrepReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_TICK = "com.qinl.car.pub.PREP_TICK"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_TICK) return
        val app = context.applicationContext
        try {
            CredentialManager.init(app)
        } catch (_: Throwable) {}
        try {
            CarPrep.fire(app)
        } catch (t: Throwable) {
            AppLog.add("备车：闹钟处理异常（${t.javaClass.simpleName}：${t.message ?: ""}）")
        }
    }
}

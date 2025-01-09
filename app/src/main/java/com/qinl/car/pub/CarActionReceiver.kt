package com.qinl.car.pub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * ★★★ 3.15.86（需求方 2026-10-12）：**锁屏 / 通知栏 控车按钮**的落点。
 *
 * 为什么需要它：通知里的 action 按钮只能挂 PendingIntent，而 PendingIntent 起不了
 * 我们自己的「执行逻辑」——必须落在一个 BroadcastReceiver / Service / Activity 上。
 * 用 Activity 会在锁屏上弹界面，用 Service 又会被 Android 12+ 的后台启动限制绊住，所以走广播。
 *
 * ⚠ 广播接收器**只做转发**，一行执行逻辑都不写 —— 全部在 [CarActionRunner]。
 */
class CarActionReceiver : BroadcastReceiver() {

    companion object {
        /** 统一动作名。 */
        const val ACTION = "com.qinl.car.pub.CAR_ACTION"

        /** 要执行的动作：[CarActionRunner] 的四个常量之一。 */
        const val EXTRA_ACTION = "car_action"

        /** 台账里的触发来源。 */
        const val EXTRA_TRIGGER = "car_trigger"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val act = intent.getStringExtra(EXTRA_ACTION)?.trim().orEmpty()
        if (act.isEmpty()) return
        val trigger = intent.getStringExtra(EXTRA_TRIGGER)?.trim().orEmpty().ifEmpty { "锁屏卡" }
        CarActionRunner.run(context.applicationContext, act, trigger)
    }
}

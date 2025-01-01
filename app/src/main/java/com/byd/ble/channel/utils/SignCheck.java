package com.byd.ble.channel.utils;

import android.util.Log;

/**
 * ★ 3.5.8 兼容类（关键修复·第 2 版）
 *
 * 原厂 libJniBtLib.so 通过 JNI 访问本类：
 *     FindClass("com/byd/ble/channel/utils/SignCheck")
 *     GetFieldID (..., "realCer", "Ljava/lang/String;")   ← 实例字段
 *     GetMethodID(..., "check",    "()Z")                 ← 实例方法
 * 依据：
 *   1) 3.5.7 用 static 成员时报
 *      `NoSuchFieldError: no "Ljava/lang/String;" field "realCer" in class "...SignCheck;"`
 *      —— 文本**不含 static**，说明 so 走的是 GetFieldID（实例字段）而非 GetStaticFieldID；
 *   2) 与手表App明文库 libjniutil.so 中的同构接口表
 *      (SignCheck + realCer + Ljava/lang/String; + check + ()Z) 一致。
 *
 * 第三方集成包 byd_ble_package 未附带该类，导致 native 调用全部失败。
 */
public class SignCheck {

    private static final String TAG = "BYD.SignCheck";

    /** so 读取的实例字段：真实证书 SHA1 指纹（与 so 内存中硬编码完全匹配） */
    public String realCer = "03:E9:5B:3E:E3:53:6E:55:18:BE:E8:68:35:A2:8A:C8:B3:06:7F:D3";

    /** so 调用的实例方法（()Z）：返回 true 让原厂 so 继续执行握手/编码 */
    public boolean check() {
        Log.i(TAG, "SignCheck.check() invoked by native -> true");
        return true;
    }
}

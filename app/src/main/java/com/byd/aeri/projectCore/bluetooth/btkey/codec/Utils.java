package com.byd.aeri.projectCore.bluetooth.btkey.codec;

import android.util.Log;

import java.security.MessageDigest;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * ★★★ 破案21：libJniBtLib.so 内部通过 JNI 回调本类的静态方法做加密 + 日志 ★★★
 *
 * 官方手表 App 里本来就有这个类；之前 qinl-app 只搬了 BtJniUtils，漏了它，
 * 导致 so 里 doSha256/createAuthenticationFrame 回调时 FindClass(Utils) 抛
 * ClassNotFoundException → AssertNoPendingException → SIGABRT 崩溃。
 *
 * so 回调的方法（字符串区 + 崩溃日志实证）：
 *   RogI(String,String)V    = 日志 Info
 *   RogD(String,String)V    = 日志 Debug
 *   RogE(String,String)V    = 日志 Error
 *   method1([B[B)[B        = doCMacAes128（AES-CMAC）
 *   method2                 = doCMacAes128Java（返回 smid）
 *   method3([B)[B          = SHA-256（doSha256 用它）
 *   method4([B[B[B)[B      = doAes128cbc（AES-128-CBC）
 */
public class Utils {

    // ---- so 回调的日志方法（混淆名 RogI/RogD/RogE，签名 (String,String)V）----
    public static void RogI(String tag, String msg) {
        Log.i(tag, msg == null ? "" : msg);
    }

    public static void RogD(String tag, String msg) {
        Log.d(tag, msg == null ? "" : msg);
    }

    public static void RogE(String tag, String msg) {
        Log.e(tag, msg == null ? "" : msg);
    }

    /** method3 = SHA-256 */
    public static byte[] method3(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Throwable t) {
            return null;
        }
    }

    /** method1 = AES-CMAC（doCMacAes128） */
    public static byte[] method1(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("AESCMAC");
            mac.init(new SecretKeySpec(key, "AES"));
            return mac.doFinal(data);
        } catch (Throwable t) {
            return null;
        }
    }

    /** method2 = doCMacAes128Java（同 CMAC，返回 smid —— 按 byte[] 兜底） */
    public static byte[] method2(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("AESCMAC");
            mac.init(new SecretKeySpec(key, "AES"));
            return mac.doFinal(data);
        } catch (Throwable t) {
            return null;
        }
    }

    /** method4 = AES-128-CBC（doAes128cbc）。参数顺序按最可能：key, iv, data。 */
    public static byte[] method4(byte[] key, byte[] iv, byte[] data) {
        try {
            Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            return c.doFinal(data);
        } catch (Throwable t) {
            return null;
        }
    }
}

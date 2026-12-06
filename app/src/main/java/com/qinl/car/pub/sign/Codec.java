package com.qinl.car.pub.sign;

import org.json.JSONObject;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.Locale;

/** 报文里用到的散列、对称加密与签名拼接。 */
public final class Codec {

    private static final byte[] IV = new byte[16];

    private Codec() {
    }

    public static byte[] bytes(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < s.length(); i += 2) {
            out[i / 2] = (byte) ((Character.digit(s.charAt(i), 16) << 4)
                    | Character.digit(s.charAt(i + 1), 16));
        }
        return out;
    }

    public static String hexUpper(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(String.format(Locale.ROOT, "%02X", x & 0xFF));
        }
        return sb.toString();
    }

    public static String md5(String s) {
        try {
            return hexUpper(MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte x : d) {
                sb.append(String.format(Locale.ROOT, "%02x", x & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 摘要转十六进制后逐位大小写交替，再丢掉偶数位上的 0。 */
    public static String signHash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(d.length * 2);
            for (byte x : d) {
                String one = String.format(Locale.ROOT, "%02x", x & 0xFF);
                for (int i = 0; i < 2; i++) {
                    hex.append(i % 2 == 0 ? Character.toUpperCase(one.charAt(i)) : one.charAt(i));
                }
            }
            StringBuilder out = new StringBuilder(hex.length());
            for (int i = 0; i < hex.length(); i++) {
                char c = hex.charAt(i);
                if (c == '0' && i % 2 == 0) {
                    continue;
                }
                out.append(c);
            }
            return out.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String encrypt(String plain, String keyHex) {
        try {
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(bytes(keyHex), "AES"), new IvParameterSpec(IV));
            return hexUpper(c.doFinal(plain.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String decrypt(String hexData, String keyHex) {
        try {
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(bytes(keyHex), "AES"), new IvParameterSpec(IV));
            return new String(c.doFinal(bytes(hexData)), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 键名自然排序后拼成 k=v&...&password=key。 */
    public static String canonical(String key, JSONObject obj) {
        ArrayList<String> keys = new ArrayList<>();
        Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            keys.add(it.next());
        }
        Collections.sort(keys);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                sb.append('&');
            }
            String k = keys.get(i);
            sb.append(k).append('=');
            Object v = obj.opt(k);
            sb.append(v == null || v == JSONObject.NULL ? "null" : v.toString());
        }
        sb.append("&password=").append(key);
        return sb.toString();
    }

    public static String nonce() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        return hexUpper(b);
    }
}

package com.qinl.car.pub.sign;

/** 紧凑 Base64：输出带补齐，输入兼容 -_ 与缺失补齐。 */
public final class B64 {

    private static final char[] SET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final int[] REV = new int[128];

    static {
        for (int i = 0; i < 128; i++) REV[i] = -1;
        for (int i = 0; i < SET.length; i++) REV[SET[i]] = i;
    }

    private B64() {
    }

    public static String encode(byte[] src) {
        StringBuilder sb = new StringBuilder((src.length + 2) / 3 * 4);
        int i = 0;
        for (; i + 2 < src.length; i += 3) {
            int v = ((src[i] & 255) << 16) | ((src[i + 1] & 255) << 8) | (src[i + 2] & 255);
            sb.append(SET[(v >>> 18) & 63]).append(SET[(v >>> 12) & 63])
              .append(SET[(v >>> 6) & 63]).append(SET[v & 63]);
        }
        int rest = src.length - i;
        if (rest == 1) {
            int v = (src[i] & 255) << 16;
            sb.append(SET[(v >>> 18) & 63]).append(SET[(v >>> 12) & 63]).append("==");
        } else if (rest == 2) {
            int v = ((src[i] & 255) << 16) | ((src[i + 1] & 255) << 8);
            sb.append(SET[(v >>> 18) & 63]).append(SET[(v >>> 12) & 63])
              .append(SET[(v >>> 6) & 63]).append('=');
        }
        return sb.toString();
    }

    public static byte[] decode(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t') continue;
            if (c == '-') c = '+';
            else if (c == '_') c = '/';
            sb.append(c);
        }
        int n = sb.length();
        while (n % 4 != 0) {
            sb.append('=');
            n++;
        }
        int pad = 0;
        if (n >= 1 && sb.charAt(n - 1) == '=') pad++;
        if (n >= 2 && sb.charAt(n - 2) == '=') pad++;

        byte[] out = new byte[n / 4 * 3 - pad];
        int w = 0;
        for (int i = 0; i < n; i += 4) {
            int v = (val(sb.charAt(i)) << 18) | (val(sb.charAt(i + 1)) << 12)
                    | (val(sb.charAt(i + 2)) << 6) | val(sb.charAt(i + 3));
            if (w < out.length) out[w++] = (byte) ((v >>> 16) & 255);
            if (w < out.length) out[w++] = (byte) ((v >>> 8) & 255);
            if (w < out.length) out[w++] = (byte) (v & 255);
        }
        return out;
    }

    private static int val(char c) {
        return c == '=' ? 0 : (c < 128 ? Math.max(REV[c], 0) : 0);
    }
}

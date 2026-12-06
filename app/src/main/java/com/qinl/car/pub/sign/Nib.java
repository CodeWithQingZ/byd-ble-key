package com.qinl.car.pub.sign;

/** 半字节置换与报文补位。 */
public final class Nib {

    /** 主置换。 */
    static final int[] R = {0, 8, 4, 12, 1, 9, 5, 13, 2, 10, 6, 14, 3, 11, 7, 15};
    /** 伴生置换。 */
    static final int[] B = {0, 4, 8, 12, 2, 6, 10, 14, 1, 5, 9, 13, 3, 7, 11, 15};
    /** 补位域置换，由主置换复合得到。 */
    static final int[] P = new int[16];

    static {
        for (int i = 0; i < 16; i++) P[i] = R[R[i ^ 8]];
    }

    private Nib() {
    }

    /**
     * 对每个字节的上下半字节各做 times 次 map 映射。
     */
    public static byte[] pass(byte[] src, int[] map, int times) {
        byte[] out = new byte[src.length];
        for (int i = 0; i < src.length; i++) {
            int lo = src[i] & 15;
            int hi = (src[i] >>> 4) & 15;
            for (int k = 0; k < times; k++) {
                lo = map[lo];
                hi = map[hi];
            }
            out[i] = (byte) (lo | (hi << 4));
        }
        return out;
    }

    /** 按 16 字节边界补位，补位字节在补位域内取值。 */
    public static byte[] pad(byte[] src) {
        int add = 16 - src.length % 16;
        int fill = (P[add >>> 4] << 4) | P[add & 15];
        byte[] out = new byte[src.length + add];
        System.arraycopy(src, 0, out, 0, src.length);
        for (int i = src.length; i < out.length; i++) out[i] = (byte) fill;
        return out;
    }

    /** 去掉尾部补位；结构不合法时原样返回。 */
    public static byte[] trim(byte[] src) {
        if (src.length == 0) return src;
        int n = src[src.length - 1] & 255;
        if (n < 1 || n > 16) return src;
        for (int i = src.length - n; i < src.length; i++) {
            if ((src[i] & 255) != n) return src;
        }
        byte[] out = new byte[src.length - n];
        System.arraycopy(src, 0, out, 0, out.length);
        return out;
    }
}

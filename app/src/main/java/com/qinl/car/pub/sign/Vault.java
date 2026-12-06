package com.qinl.car.pub.sign;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 报文封装器：装载表资源，按 16 字节分组做链式变换。
 */
public final class Vault {

    /** 业务侧四个通道号。 */
    public static final int CH_IN_E = 0;
    public static final int CH_OUT_E = 1;
    public static final int CH_IN_D = 2;
    public static final int CH_OUT_D = 3;

    private static final int MARK = 0x514C4231;
    private static final int ROUNDS = 14;

    private static final int S_SBOX = 0, S_D2 = 1, S_E1 = 2, S_EFIN = 3,
            S_DINIT = 4, S_E3 = 5, S_DFIN = 6, S_DROUND = 7,
            S_E0 = 8, S_DSBOX = 9, S_EROUND = 10, S_D0 = 11,
            S_EINIT = 12, S_D3 = 13, S_E2 = 14, S_D1 = 15;

    private static final boolean[] WIDE = {false, true, true, false, false, true, false, false,
            true, false, false, true, false, true, true, true};

    private static final int[] FIN_E = {0, 5, 10, 15, 4, 9, 14, 3, 8, 13, 2, 7, 12, 1, 6, 11};
    private static final int[] FIN_D = {0, 13, 10, 7, 4, 1, 14, 11, 8, 5, 2, 15, 12, 9, 6, 3};
    private static final int[] P1 = {5, 9, 13, 1};
    private static final int[] P2 = {10, 14, 2, 6};
    private static final int[] P3 = {15, 3, 7, 11};
    private static final int[] Q1 = {13, 1, 5, 9};
    private static final int[] Q2 = {10, 14, 2, 6};
    private static final int[] Q3 = {7, 11, 15, 3};

    private static final String[] SEED = {
            "4iruhbn5twVgcDFXSOJBlJTOaTtQxc0614bvT9RbnGdkpmVOeNdzbLbkiWggUxOJsJx5qrouFRrH77SPsOk2koLwEqwxpMQqlZqoqMKTPsTv6rHiH47msnImHPdlh6R/ZUhIvPZ5OUxx+RR3GHGhEMfMw9xypW3NWmHSAWWd8yzB9cOsBZ1BeiZ1jlfwVsQU+fMk3p7Xq7CeHfarjApdYxUUVBaaC07GxigayQggdHiUZduXURP6NJRWVh1mBlPWxf+oyiXJc1aRlMPHEscSHEGyV4BK5Pd31Oz5wRw08bXgLSvkgpUM7Ghf+2jRwibX",
            "D1+fXbFSeMvJq8dahpLvvkuVcs7foXYjSikDKF6qfGjP12Gn3N+yjrD53474fnr60GECClMqK3NDWXwOSKlaQ1s7di7TKWvqzxoZLg3OyR4laZoeJ6nLyLWqE/MrWRPqrZuhBvbPIDYOf/zfUBYAZlYD3c8psbRdTQHi9rQDtEb+U+AUX8CKrAYTvPEIXak1cHCwXwxrV1hiQO/wc28V6L56Trq2EB4Mql/lz7hYnUQSfBl8nbMWd4wvvpQ7quypAmc6z6vUrvFb1ZwMtdtSZtDAPVRO36NwFToI96gaN9btCxlolI0yMp0Jve05j7zD",
            "JtLVLkc6cCDjaJXjjbfcizcVm7myMwk6GNcEISy+HgyNeSr7OC/HJVK66DSEqm+a6KoR9tD629qDvWRSDzQnG4sp0Deg/4Z/I+AbUJz57MtGKtz1Xbmsh/us2uHk0S591u+JUDN/8QGbmr4appDBo1mb1z616hncAvwdD5obSKT3gRFRvKnR9sCwoyIubwPVrJ8gC0X0p7DOnW2Y0TGQQ3McGQClMakADvAef4y6SU4ZmDgpB+OSw/Lho31zxJgSycywDur72WlCFt464K+ejU400/gn8sODUG4o1ygdIlsn2S9KEZEbeubG/WujJ60+",
            "InUB4z5C9/cycRIi8UgQtPvlswDnXTsaS/y1rP4zjBYzk12t9qQg1h70Wb3AMtARV0VaTpjW0C84Ct/dxhYX06+t3+0cLzgVO7kwNewc4ITfm1w+iy3v3cmXak6UJ6FnVBOIbtievMbx7235QYxJoHMsi+r1oti/K6PgLzSpokR2vRKq5kEfy4X9ukbJCE2wqaGSRyqU9yB/aF3pWmN30zlWCgupVGZUDcSA/iVQXFGowPlqmi3g0vCWA7AQYhNTT8gg7IloB/pNqYEHFqWeAxgFP9QuiJDR76WLNzmfKUt4aDhiHWfDtbFVu2lMNygf"
    };

    private final int[][] tab = new int[16][];
    private final int[][] key = new int[4][];

    private Vault() {
    }

    public static Vault load(InputStream in) throws IOException {
        DataInputStream din = new DataInputStream(in);
        if (din.readInt() != MARK) {
            throw new IOException("bad vault resource");
        }
        int n = din.readUnsignedByte();
        int[] at = new int[n];
        for (int i = 0; i < n; i++) at[i] = din.readInt();
        byte[] pool = new byte[din.readInt()];
        din.readFully(pool);

        Vault v = new Vault();
        for (int i = 0; i < n; i++) {
            int size = WIDE[i] ? 1024 : 256;
            int mask = pool[at[i]] & 255;
            byte[] raw = new byte[size];
            for (int k = 0; k < size; k++) {
                raw[k] = (byte) ((((pool[at[i] + 1 + k] & 255) - (k % 7) * 3) & 255) ^ mask);
            }
            int[] dst = new int[256];
            if (WIDE[i]) {
                for (int k = 0; k < 256; k++) {
                    int b0 = raw[k * 4] & 255, b1 = raw[k * 4 + 1] & 255;
                    int b2 = raw[k * 4 + 2] & 255, b3 = raw[k * 4 + 3] & 255;
                    dst[k] = (b3 << 24) | b0 | (b1 << 8) | (b2 << 16);
                }
            } else {
                for (int k = 0; k < 256; k++) dst[k] = raw[k] & 255;
            }
            v.tab[i] = dst;
        }
        for (int i = 0; i < SEED.length; i++) {
            byte[] raw = B64.decode(SEED[i]);
            int[] rk = new int[raw.length];
            for (int k = 0; k < raw.length; k++) rk[k] = (raw[k] ^ 0x5A) & 255;
            v.key[i] = rk;
        }
        return v;
    }

    public byte[] encrypt(byte[] src, int ch, byte[] iv) {
        byte[] out = new byte[src.length];
        byte[] prev = iv.clone();
        for (int off = 0; off + 16 <= src.length; off += 16) {
            encBlock(src, off, out, off, ch, prev);
            System.arraycopy(out, off, prev, 0, 16);
        }
        return out;
    }

    public byte[] decrypt(byte[] src, int ch, byte[] iv) {
        byte[] out = new byte[src.length];
        byte[] prev = iv.clone();
        byte[] keep = new byte[16];
        for (int off = 0; off + 16 <= src.length; off += 16) {
            System.arraycopy(src, off, keep, 0, 16);
            decBlock(src, off, out, off, ch, prev);
            System.arraycopy(keep, 0, prev, 0, 16);
        }
        return out;
    }

    private void encBlock(byte[] in, int at, byte[] out, int to, int ch, byte[] prev) {
        int[] rk = key[ch];
        int[] s = new int[16];
        for (int i = 0; i < 16; i++) {
            s[i] = mix((in[at + i] & 255) ^ (prev[i] & 255), rk[i], tab[S_EINIT]);
        }
        for (int r = 1; r < ROUNDS; r++) {
            int[] a = new int[16];
            int[] b = new int[16];
            for (int c = 0; c < 4; c++) put(tab[S_E0][s[c * 4]], a, c * 4);
            for (int c = 0; c < 4; c++) put(tab[S_E1][s[P1[c]]], b, c * 4);
            for (int i = 0; i < 16; i++) a[i] = mix(a[i], b[i], tab[S_EROUND]);
            for (int c = 0; c < 4; c++) put(tab[S_E2][s[P2[c]]], b, c * 4);
            for (int i = 0; i < 16; i++) a[i] = mix(a[i], b[i], tab[S_EROUND]);
            for (int c = 0; c < 4; c++) put(tab[S_E3][s[P3[c]]], b, c * 4);
            for (int i = 0; i < 16; i++) a[i] = mix(a[i], b[i], tab[S_EROUND]);
            for (int i = 0; i < 16; i++) s[i] = mix(a[i], rk[r * 16 + i], tab[S_EROUND]);
        }
        int[] f = new int[16];
        for (int i = 0; i < 16; i++) f[i] = tab[S_SBOX][s[FIN_E[i]]];
        for (int i = 0; i < 16; i++) {
            out[to + i] = (byte) mix(f[i], rk[ROUNDS * 16 + i], tab[S_EFIN]);
        }
    }

    private void decBlock(byte[] in, int at, byte[] out, int to, int ch, byte[] prev) {
        int[] rk = key[ch];
        int[] s = new int[16];
        for (int i = 0; i < 16; i++) s[i] = mix(in[at + i] & 255, rk[i], tab[S_DINIT]);
        for (int r = 1; r < ROUNDS; r++) {
            int[] a = new int[16];
            int[] b = new int[16];
            for (int c = 0; c < 4; c++) put(tab[S_D0][s[c * 4]], a, c * 4);
            for (int c = 0; c < 4; c++) put(tab[S_D1][s[Q1[c]]], b, c * 4);
            for (int i = 0; i < 16; i++) a[i] = mix(a[i], b[i], tab[S_DROUND]);
            for (int c = 0; c < 4; c++) put(tab[S_D2][s[Q2[c]]], b, c * 4);
            for (int i = 0; i < 16; i++) a[i] = mix(a[i], b[i], tab[S_DROUND]);
            for (int c = 0; c < 4; c++) put(tab[S_D3][s[Q3[c]]], b, c * 4);
            for (int i = 0; i < 16; i++) a[i] = mix(a[i], b[i], tab[S_DROUND]);
            for (int i = 0; i < 16; i++) s[i] = mix(a[i], rk[r * 16 + i], tab[S_DROUND]);
        }
        int[] f = new int[16];
        for (int i = 0; i < 16; i++) f[i] = tab[S_DSBOX][s[FIN_D[i]]];
        for (int i = 0; i < 16; i++) {
            out[to + i] = (byte) (mix(f[i], rk[ROUNDS * 16 + i], tab[S_DFIN]) ^ (prev[i] & 255));
        }
    }

    private static void put(int v, int[] dst, int at) {
        dst[at] = (v >>> 24) & 255;
        dst[at + 1] = (v >>> 16) & 255;
        dst[at + 2] = (v >>> 8) & 255;
        dst[at + 3] = v & 255;
    }

    private static int mix(int a, int b, int[] t) {
        return ((t[((a & 15) << 4) ^ (b & 15)] >>> 4) & 15)
                | (t[(((a >>> 4) << 4) ^ (b >>> 4)) & 255] & 240);
    }
}

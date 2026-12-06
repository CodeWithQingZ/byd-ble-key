package com.qinl.car.pub.sign;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 报文封装：把业务明文包成一段可传输文本，或把响应文本还原。
 */
public final class Sealer {

    private static final byte[] IV1 = hex("a8bb9ab895ba95363a81b1949da68184");
    private static final byte[] IV2 = hex("91339992399838993130933138923692");
    private static final byte[] IV3 = hex("54cc5558c551c155c4c05cc4c158ca58");

    private final Vault vault;

    public Sealer(Vault vault) {
        this.vault = vault;
    }

    /** 明文 -> 传输文本。 */
    public String seal(String text) {
        byte[] stage1 = Nib.pad(Nib.pass(text.getBytes(StandardCharsets.UTF_8), Nib.P, 1));
        byte[] box1 = vault.encrypt(stage1, Vault.CH_IN_E, IV1);

        byte[] tail = concat(B64.encode(Nib.pass(box1, Nib.R, 2)).getBytes(StandardCharsets.ISO_8859_1),
                Nib.pass(IV1, Nib.R, 2));
        byte[] stage2 = Nib.pad(Nib.pass(tail, Nib.P, 1));
        byte[] box2 = vault.encrypt(stage2, Vault.CH_OUT_E, IV2);

        return B64.encode(Nib.pass(box2, Nib.R, 2));
    }

    /** 传输文本 -> 明文。 */
    public String open(String text) {
        byte[] carrier = B64.decode(text.trim());
        byte[] flat = vault.decrypt(concat(Nib.pass(carrier, Nib.R, 1), new byte[256]),
                Vault.CH_OUT_D, IV3);

        byte[] head = Arrays.copyOf(flat, carrier.length);
        byte[] merged = Nib.trim(Nib.pass(head, Nib.B, 1));

        int cut = merged.length - 16;
        byte[] inner = Arrays.copyOf(merged, cut);
        byte[] iv4 = Arrays.copyOfRange(flat, cut, cut + 16);

        byte[] innerRaw = B64.decode(new String(inner, StandardCharsets.ISO_8859_1));
        byte[] flat2 = vault.decrypt(concat(Nib.pass(innerRaw, Nib.R, 1), new byte[256]),
                Vault.CH_IN_D, iv4);

        byte[] body = Arrays.copyOf(flat2, innerRaw.length);
        return new String(Nib.trim(Nib.pass(body, Nib.B, 1)), StandardCharsets.UTF_8);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) ((Character.digit(s.charAt(i * 2), 16) << 4)
                    | Character.digit(s.charAt(i * 2 + 1), 16));
        }
        return out;
    }
}

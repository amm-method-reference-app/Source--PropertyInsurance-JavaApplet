package com.pinsure.common;

/** Minimal Base64 (RFC 4648) for Java 6, which has no java.util.Base64. Used for document upload and download. */
public final class Base64Codec {
    private static final char[] ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final int[] REVERSE = new int[128];

    static {
        for (int i = 0; i < REVERSE.length; i++) {
            REVERSE[i] = -1;
        }
        for (int i = 0; i < ALPHABET.length; i++) {
            REVERSE[ALPHABET[i]] = i;
        }
    }

    private Base64Codec() {
    }

    public static String encode(byte[] data) {
        StringBuilder sb = new StringBuilder((data.length + 2) / 3 * 4);
        for (int i = 0; i < data.length; i += 3) {
            int b0 = data[i] & 0xff;
            int b1 = i + 1 < data.length ? data[i + 1] & 0xff : 0;
            int b2 = i + 2 < data.length ? data[i + 2] & 0xff : 0;
            sb.append(ALPHABET[b0 >> 2]);
            sb.append(ALPHABET[((b0 & 3) << 4) | (b1 >> 4)]);
            sb.append(i + 1 < data.length ? ALPHABET[((b1 & 15) << 2) | (b2 >> 6)] : '=');
            sb.append(i + 2 < data.length ? ALPHABET[b2 & 63] : '=');
        }
        return sb.toString();
    }

    /** Decodes Base64 text (padding required, whitespace ignored). Throws IllegalArgumentException on bad input. */
    public static byte[] decode(String text) {
        StringBuilder clean = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != ' ' && c != '\r' && c != '\n' && c != '\t') {
                clean.append(c);
            }
        }
        if (clean.length() % 4 != 0) {
            throw new IllegalArgumentException("Base64 length is not a multiple of 4");
        }
        int pad = 0;
        if (clean.length() > 0 && clean.charAt(clean.length() - 1) == '=') {
            pad++;
            if (clean.charAt(clean.length() - 2) == '=') {
                pad++;
            }
        }
        byte[] out = new byte[clean.length() / 4 * 3 - pad];
        int o = 0;
        for (int i = 0; i < clean.length(); i += 4) {
            int[] v = new int[4];
            for (int k = 0; k < 4; k++) {
                char c = clean.charAt(i + k);
                if (c == '=') {
                    if (i + 4 != clean.length() || k < 2) {
                        throw new IllegalArgumentException("Misplaced Base64 padding");
                    }
                    v[k] = 0;
                } else if (c < 128 && REVERSE[c] >= 0) {
                    v[k] = REVERSE[c];
                } else {
                    throw new IllegalArgumentException("Illegal Base64 character");
                }
            }
            int n = (v[0] << 18) | (v[1] << 12) | (v[2] << 6) | v[3];
            if (o < out.length) {
                out[o++] = (byte) (n >> 16);
            }
            if (o < out.length) {
                out[o++] = (byte) (n >> 8);
            }
            if (o < out.length) {
                out[o++] = (byte) n;
            }
        }
        return out;
    }
}

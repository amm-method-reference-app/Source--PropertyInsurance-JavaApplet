package com.pinsure.server;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Password storage: PBKDF2WithHmacSHA1 (available in the Java 6 runtime) with a random 16 byte salt per user
 * and a stored iteration count. Login verifies against the stored salt and hash. Nothing here logs a password.
 */
public final class Passwords {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int KEY_BITS = 160;
    private static final String ALPHABET = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private Passwords() {
    }

    public static String newSalt() {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        return toHex(salt);
    }

    public static String hash(String password, String saltHex, int iterations) {
        char[] chars = password.toCharArray();
        PBEKeySpec spec = new PBEKeySpec(chars, fromHex(saltHex), iterations, KEY_BITS);
        try {
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1");
            return toHex(f.generateSecret(spec).getEncoded());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("PBKDF2WithHmacSHA1 is not available in this Java runtime");
        } finally {
            spec.clearPassword();
            java.util.Arrays.fill(chars, ' ');
        }
    }

    /** Checks a password against the stored salt, iteration count and hash (constant-time comparison). */
    public static boolean verify(String password, String saltHex, int iterations, String expectedHashHex) {
        String actual = hash(password, saltHex, iterations);
        if (actual.length() != expectedHashHex.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < actual.length(); i++) {
            diff |= actual.charAt(i) ^ expectedHashHex.charAt(i);
        }
        return diff == 0;
    }

    /** A random temporary password (12 characters, mixed case and digits, no look-alike characters). */
    public static String generate() {
        while (true) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 12; i++) {
                sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
            }
            if (policyViolation(sb.toString(), 10) == null) {
                return sb.toString();
            }
        }
    }

    /** Null when the password meets the policy, otherwise a message: minimum length, a letter and a digit. */
    public static String policyViolation(String password, int minLength) {
        if (password == null || password.length() < minLength) {
            return "The password must be at least " + minLength + " characters long.";
        }
        boolean letter = false;
        boolean digit = false;
        for (int i = 0; i < password.length(); i++) {
            char c = password.charAt(i);
            if (Character.isLetter(c)) {
                letter = true;
            } else if (Character.isDigit(c)) {
                digit = true;
            }
        }
        if (!letter || !digit) {
            return "The password must contain at least one letter and one digit.";
        }
        return null;
    }

    public static String toHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (int i = 0; i < data.length; i++) {
            int v = data[i] & 0xff;
            sb.append(Character.forDigit(v >> 4, 16)).append(Character.forDigit(v & 15, 16));
        }
        return sb.toString();
    }

    public static byte[] fromHex(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}

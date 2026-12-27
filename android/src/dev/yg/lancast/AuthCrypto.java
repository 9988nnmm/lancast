package dev.yg.lancast;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Challenge-response helpers for the LanCast handshake (pure Java, unit testable on the JVM).
 * HMAC-SHA256(key = UTF-8(pairing code without dashes), msg = UTF-8(nonce string)).
 */
public final class AuthCrypto {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private AuthCrypto() {
    }

    public static String hex(byte[] data) {
        char[] out = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            int v = data[i] & 0xff;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0f];
        }
        return new String(out);
    }

    /** 16 random bytes as 32 lowercase hex characters. */
    public static String newNonce() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return hex(b);
    }

    public static String randomHex(int byteCount) {
        byte[] b = new byte[byteCount];
        RANDOM.nextBytes(b);
        return hex(b);
    }

    public static String hmacHex(String pairingCode, String nonce) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pairingCode.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return hex(mac.doFinal(nonce.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /** Constant-time comparison of the client supplied hex HMAC with the expected one. */
    public static boolean verify(String pairingCode, String nonce, String clientHex) {
        if (clientHex == null) {
            return false;
        }
        String provided = clientHex.trim().toLowerCase(Locale.ROOT);
        byte[] expected = hmacHex(pairingCode, nonce).getBytes(StandardCharsets.US_ASCII);
        byte[] actual = provided.getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, actual);
    }
}

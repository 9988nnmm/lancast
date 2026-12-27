package dev.yg.lancast;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;

/** Persistent host settings: pairing code, fps, bitrate, audio toggle. */
public final class LanCastPrefs {
    private static final String FILE = "lancast";
    private static final String KEY_PAIRING = "pairing_code";
    private static final String KEY_FPS = "fps";
    private static final String KEY_BITRATE = "bitrate_mbps";
    private static final String KEY_AUDIO = "audio_enabled";

    public static final int DEFAULT_FPS = 60;
    public static final int DEFAULT_BITRATE_MBPS = 16;

    /** RFC 4648 base32 alphabet (uppercase). 10 chars = 50 bits. */
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final SecureRandom RANDOM = new SecureRandom();

    private LanCastPrefs() {
    }

    public static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static synchronized String getPairingCode(Context context) {
        SharedPreferences p = prefs(context);
        String code = p.getString(KEY_PAIRING, null);
        if (code == null || code.length() != 10) {
            code = generateCode();
            p.edit().putString(KEY_PAIRING, code).apply();
        }
        return code;
    }

    public static synchronized String resetPairingCode(Context context) {
        String code = generateCode();
        prefs(context).edit().putString(KEY_PAIRING, code).apply();
        return code;
    }

    private static String generateCode() {
        StringBuilder sb = new StringBuilder(10);
        for (int i = 0; i < 10; i++) {
            sb.append(BASE32.charAt(RANDOM.nextInt(BASE32.length())));
        }
        return sb.toString();
    }

    /** Displays the 10-char code as XXXX-XXXX-XX. */
    public static String formatCode(String code) {
        if (code == null || code.length() != 10) {
            return String.valueOf(code);
        }
        return code.substring(0, 4) + "-" + code.substring(4, 8) + "-" + code.substring(8, 10);
    }

    public static int getFps(Context context) {
        int v = prefs(context).getInt(KEY_FPS, DEFAULT_FPS);
        return v == 30 ? 30 : 60;
    }

    public static int getBitrateMbps(Context context) {
        int v = prefs(context).getInt(KEY_BITRATE, DEFAULT_BITRATE_MBPS);
        return (v == 8 || v == 16 || v == 24) ? v : DEFAULT_BITRATE_MBPS;
    }

    public static boolean getAudioEnabled(Context context) {
        return prefs(context).getBoolean(KEY_AUDIO, true);
    }

    public static void save(Context context, int fps, int bitrateMbps, boolean audioEnabled) {
        prefs(context).edit()
                .putInt(KEY_FPS, fps)
                .putInt(KEY_BITRATE, bitrateMbps)
                .putBoolean(KEY_AUDIO, audioEnabled)
                .apply();
    }
}

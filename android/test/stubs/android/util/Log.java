package android.util;

/** Minimal JVM stub so the pure-Java server test can compile StreamServer without android.jar. */
public final class Log {
    private Log() {
    }

    public static int d(String tag, String msg) {
        return 0;
    }

    public static int i(String tag, String msg) {
        return 0;
    }

    public static int w(String tag, String msg) {
        return 0;
    }
}

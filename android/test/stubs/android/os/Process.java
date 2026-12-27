package android.os;

/** Minimal JVM stub for thread-priority calls. */
public final class Process {
    public static final int THREAD_PRIORITY_DISPLAY = -4;
    public static final int THREAD_PRIORITY_URGENT_AUDIO = -19;

    private Process() {
    }

    public static void setThreadPriority(int priority) {
        // no-op on the JVM
    }
}

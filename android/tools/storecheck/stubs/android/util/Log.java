package android.util;

/** Minimal stand-in: the desktop JVM check has no logcat. */
public final class Log {

    private Log() {
    }

    public static int d(String tag, String message) {
        return 0;
    }

    public static int w(String tag, String message) {
        return 0;
    }
}

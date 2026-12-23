package ph.sti.elmscache;

/**
 * Minimal stand-in: the store check does not exercise the in-app log.
 * DebugLogCheck compiles the real class separately against android.util.Log.
 */
final class DebugLog {

    private DebugLog() {
    }

    static void setEnabled(boolean value) {
    }

    static boolean isEnabled() {
        return false;
    }

    static void d(String message) {
    }

    static void w(String message) {
    }

    static String dump() {
        return "";
    }
}

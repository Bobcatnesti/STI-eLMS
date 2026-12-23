package ph.sti.elmscache;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * Tiny in-app debug log: a 300-line ring buffer mirrored to logcat, shown by
 * the "Debug log" menu entry. Disabled by default - every write is a no-op
 * until the user turns "Debug logging" on.
 * Messages can contain URLs and titles verbatim: redact before sharing (F-30).
 */
final class DebugLog {

    private static final String TAG = "STIeLMS";
    private static final int MAX_LINES = 300;
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final SimpleDateFormat TIME =
            new SimpleDateFormat("HH:mm:ss", Locale.US);

    private static volatile boolean enabled;

    private DebugLog() {
    }

    static void setEnabled(boolean value) {
        enabled = value;
        if (!value) {
            // Off means off: drop what was collected so the dialog is empty.
            clear();
        }
    }

    static boolean isEnabled() {
        return enabled;
    }

    static void d(String message) {
        if (!enabled) {
            return;
        }
        Log.d(TAG, message);
        append("D", message);
    }

    static void w(String message) {
        if (!enabled) {
            return;
        }
        Log.w(TAG, message);
        append("W", message);
    }

    private static synchronized void append(String level, String message) {
        if (!enabled) {
            // setEnabled(false) may have cleared the buffer after the caller's
            // check: do not repopulate it from an in-flight write.
            return;
        }
        LINES.addLast(TIME.format(new Date()) + " " + level + " " + message);
        while (LINES.size() > MAX_LINES) {
            LINES.removeFirst();
        }
    }

    private static synchronized void clear() {
        LINES.clear();
    }

    static synchronized String dump() {
        StringBuilder sb = new StringBuilder();
        for (String line : LINES) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }
}

package ph.sti.elmscache;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * Tiny in-app debug log: a 300-line ring buffer mirrored to logcat,
 * shown by the "Debug log" menu entry.
 */
final class DebugLog {

    private static final String TAG = "STIeLMS";
    private static final int MAX_LINES = 300;
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final SimpleDateFormat TIME =
            new SimpleDateFormat("HH:mm:ss", Locale.US);

    private DebugLog() {
    }

    static void d(String message) {
        Log.d(TAG, message);
        append("D", message);
    }

    static void w(String message) {
        Log.w(TAG, message);
        append("W", message);
    }

    static void e(String message) {
        Log.e(TAG, message);
        append("E", message);
    }

    private static synchronized void append(String level, String message) {
        LINES.addLast(TIME.format(new Date()) + " " + level + " " + message);
        while (LINES.size() > MAX_LINES) {
            LINES.removeFirst();
        }
    }

    static synchronized String dump() {
        StringBuilder sb = new StringBuilder();
        for (String line : LINES) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    static synchronized void clear() {
        LINES.clear();
    }
}

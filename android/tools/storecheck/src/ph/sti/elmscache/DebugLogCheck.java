package ph.sti.elmscache;

/**
 * Exercises the real DebugLog on the desktop JVM (android.util.Log stub):
 * - disabling logging clears the buffer, writes stay out and re-enabling
 *   starts empty;
 * - the buffer keeps only the newest 300 lines.
 */
public final class DebugLogCheck {

    private static int failures;

    private DebugLogCheck() {
    }

    public static void main(String[] args) {
        disableClears();
        ringKeepsNewestLines();
        System.out.println(failures == 0
                ? "ALL DEBUG LOG CHECKS PASSED"
                : failures + " DEBUG LOG CHECK(S) FAILED");
        if (failures != 0) {
            System.exit(1);
        }
    }

    private static void disableClears() {
        System.out.println("-- disabling logging clears the buffer");
        DebugLog.setEnabled(true);
        DebugLog.d("first");
        DebugLog.w("second");
        check(DebugLog.dump().contains("first"), "enabled: D line is buffered");
        check(DebugLog.dump().contains("second"), "enabled: W line is buffered");

        DebugLog.setEnabled(false);
        check(DebugLog.dump().isEmpty(), "disabled: buffer is empty");
        DebugLog.d("after disable");
        check(DebugLog.dump().isEmpty(), "disabled: writes stay out of the buffer");

        DebugLog.setEnabled(true);
        check(DebugLog.dump().isEmpty(), "re-enabled: buffer starts empty");
    }

    private static void ringKeepsNewestLines() {
        System.out.println("-- the ring buffer keeps the newest 300 lines");
        for (int i = 0; i < 305; i++) {
            DebugLog.d("line " + i);
        }
        String[] lines = DebugLog.dump().split("\n");
        check(lines.length == 300, "305 writes keep 300 lines (got " + lines.length + ")");
        check(lines[0].endsWith("line 5"), "oldest kept line is line 5");
        check(lines[299].endsWith("line 304"), "newest line is line 304");
        DebugLog.setEnabled(false);
    }

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "ok: " : "FAIL: ") + what);
        if (!ok) {
            failures++;
        }
    }
}

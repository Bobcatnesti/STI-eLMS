#!/bin/bash
# GUI smoke test for the Linux app: run it for ~10 seconds on a private
# Xvfb display inside a private D-Bus session (like a real desktop), capture
# the window tree and stderr, then make sure nothing is left running.
# Does not touch the real HOME. Needs xvfb, x11-utils, dbus, procps and
# util-linux (setsid).
set -u
cd "$(dirname "$0")/.." || exit 1

work=gui-home
out=gui.out
err=gui.err
session_err=gui.session.err
windows=gui.windows
pidfile=gui.pid
sidfile=gui.sid

cleanup() {
    rm -rf "$work" "$out" "$err" "$session_err" "$windows" "$pidfile" "$sidfile"
}
trap cleanup EXIT

rm -rf "$work" "$out" "$err" "$session_err" "$windows" "$pidfile" "$sidfile"
mkdir -p "$work"
export HOME=$PWD/$work
export XDG_DATA_HOME=$HOME/.local/share
export XDG_CACHE_HOME=$HOME/.cache
export XDG_CONFIG_HOME=$HOME/.config
export XDG_RUNTIME_DIR=$HOME/run
mkdir -p "$XDG_RUNTIME_DIR"
chmod 700 "$XDG_RUNTIME_DIR"

for tool in xvfb-run dbus-run-session xwininfo pgrep pkill ps setsid; do
    if ! command -v "$tool" > /dev/null 2>&1; then
        echo "FAIL: missing required tool: $tool" >&2
        exit 1
    fi
done
if [ ! -x ./sti-elms ]; then
    echo "FAIL: ./sti-elms not built (run make first)" >&2
    exit 1
fi

# Without a session bus, GApplication never activates under Xvfb (a plain
# GtkApplication probe hangs the same way), so give the app one.
# The app runs in its own session (setsid): its pid and session id are saved
# so leftovers can be scoped to the app and its descendants only.
if ! dbus-run-session -- xvfb-run -a --server-args="-screen 0 1280x900x24" bash -c '
    setsid timeout --signal=TERM --kill-after=3 10 ./sti-elms > gui.out 2> gui.err &
    runner=$!
    echo "$runner" > gui.pid
    ps -o sid= -p "$runner" | tr -d " " > gui.sid
    sleep 6
    xwininfo -root -tree > gui.windows 2>&1
    wait $runner
    status=$?
    echo "timeout wrapper exit: $status (124 = app survived the full 10s)"
    exit $((status != 124))
' 2> "$session_err"; then
    echo "FAIL: GUI session did not run the app for the full 10s" >&2
    cat "$session_err" >&2
    exit 1
fi

if ! grep -q "STI eLMS" "$windows"; then
    echo "FAIL: main window not found in the xwininfo tree" >&2
    sed -n '1,60p' "$windows" >&2
    exit 1
fi

echo "===== stdout ====="
cat "$out"
echo "===== stderr (app only) ====="
cat "$err"

echo "===== leftovers ====="
sid=""
if [ -f "$sidfile" ]; then
    sid=$(tr -d '[:space:]' < "$sidfile")
fi
case "$sid" in
    ''|*[!0-9]*) sid="" ;;
esac
session_processes() {
    if [ -z "$sid" ]; then
        return 0
    fi
    ps -eo pid=,sid=,args= | awk -v s="$sid" '$2 == s'
}
leftover=$(session_processes)
if [ -n "$leftover" ]; then
    echo "$leftover"
    # Only the app's own session (it and its WebKit children): never kill
    # another WebKit stack of this user.
    pkill -TERM -s "$sid" || true
    sleep 1
    if ps -eo sid= | awk -v s="$sid" '$1 == s { found = 1 } END { exit !found }'; then
        pkill -KILL -s "$sid" || true
        sleep 1
    fi
    leftover=$(session_processes)
fi
if [ -n "$leftover" ]; then
    echo "FAIL: processes still running after cleanup:" >&2
    echo "$leftover" >&2
    exit 1
fi
echo none
echo "PASS: window shown, app survived 10s, no leftover processes"

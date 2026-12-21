#!/bin/bash
# GUI smoke test for the Linux app: run it for ~10 seconds on a private
# Xvfb display inside a private D-Bus session (like a real desktop), capture
# the window tree and stderr, then make sure nothing is left running.
# Does not touch the real HOME. Needs xvfb, x11-utils, dbus and procps.
set -u
cd "$(dirname "$0")/.." || exit 1

work=gui-home
out=gui.out
err=gui.err
session_err=gui.session.err
windows=gui.windows
patterns='sti-elms|WebKitWebProcess|WebKitNetworkProcess|WebKitGPUProcess'

cleanup() {
    rm -rf "$work" "$out" "$err" "$session_err" "$windows"
}
trap cleanup EXIT

rm -rf "$work" "$out" "$err" "$session_err" "$windows"
mkdir -p "$work"
export HOME=$PWD/$work
export XDG_DATA_HOME=$HOME/.local/share
export XDG_CACHE_HOME=$HOME/.cache
export XDG_CONFIG_HOME=$HOME/.config
export XDG_RUNTIME_DIR=$HOME/run
mkdir -p "$XDG_RUNTIME_DIR"
chmod 700 "$XDG_RUNTIME_DIR"

for tool in xvfb-run dbus-run-session xwininfo pgrep pkill; do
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
if ! dbus-run-session -- xvfb-run -a --server-args="-screen 0 1280x900x24" bash -c '
    timeout --signal=TERM --kill-after=3 10 ./sti-elms > gui.out 2> gui.err &
    runner=$!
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
leftover=$(pgrep -u "$USER" -af "$patterns" | grep -v pgrep || true)
if [ -n "$leftover" ]; then
    echo "$leftover"
    # Only this user's processes: never kill another user's browser stack.
    pkill -u "$USER" -f "sti-elms" || true
    pkill -u "$USER" -f "WebKitWebProcess" || true
    pkill -u "$USER" -f "WebKitNetworkProcess" || true
    pkill -u "$USER" -f "WebKitGPUProcess" || true
    sleep 1
    leftover=$(pgrep -u "$USER" -af "$patterns" | grep -v pgrep || true)
fi
if [ -n "$leftover" ]; then
    echo "FAIL: processes still running after cleanup:" >&2
    echo "$leftover" >&2
    exit 1
fi
echo none
echo "PASS: window shown, app survived 10s, no leftover processes"

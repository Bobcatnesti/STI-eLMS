#!/bin/bash
# GUI smoke test for the Linux app: run it for ~10 seconds on a private
# Xvfb display inside a private D-Bus session (like a real desktop), capture
# the window tree and stderr, then make sure nothing is left running.
# Does not touch the real HOME.
set -u
cd "$(dirname "$0")/.." || exit 1
rm -rf gui-home
mkdir -p gui-home
export HOME=$PWD/gui-home
export XDG_DATA_HOME=$HOME/.local/share
export XDG_CACHE_HOME=$HOME/.cache
export XDG_CONFIG_HOME=$HOME/.config
export XDG_RUNTIME_DIR=$HOME/run
mkdir -p "$XDG_RUNTIME_DIR"
chmod 700 "$XDG_RUNTIME_DIR"

# Without a session bus, GApplication never activates under Xvfb (a plain
# GtkApplication probe hangs the same way), so give the app one.
dbus-run-session -- xvfb-run -a --server-args="-screen 0 1280x900x24" bash -c '
    timeout --signal=TERM --kill-after=3 10 ./sti-elms > gui.out 2> gui.err &
    runner=$!
    sleep 6
    echo "===== windows at 6s ====="
    xwininfo -root -tree 2>&1 | sed -n "4,40p"
    wait $runner
    echo "timeout wrapper exit: $? (124 = app survived the full 10s)"
' 2> gui.session.err

echo "===== stdout ====="
cat gui.out
echo "===== stderr (app only) ====="
cat gui.err

echo "===== leftovers ====="
leftover=$(pgrep -af "sti-elms|WebKitWebProcess|WebKitNetworkProcess|WebKitGPUProcess" | grep -v pgrep)
if [ -n "$leftover" ]; then
    echo "$leftover"
    pkill -f "sti-elms" 2>/dev/null
    pkill -f "WebKitWebProcess" 2>/dev/null
    pkill -f "WebKitNetworkProcess" 2>/dev/null
    pkill -f "WebKitGPUProcess" 2>/dev/null
    sleep 1
    echo "-- after kill --"
    pgrep -af "sti-elms|WebKitWebProcess|WebKitNetworkProcess|WebKitGPUProcess" || echo none
else
    echo none
fi

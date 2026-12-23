#!/bin/bash
# GUI smoke test for the Linux app: run it for ~10 seconds on a private
# Xvfb display inside a private D-Bus session (like a real desktop), capture
# the window tree and stderr, then make sure nothing is left running.
# Does not touch the real HOME. Needs xvfb, x11-utils, dbus, procps,
# util-linux (setsid) and coreutils (timeout).
set -u
cd "$(dirname "$0")/.." || exit 1

work=gui-home
out=gui.out
err=gui.err
session_err=gui.session.err
windows=gui.windows
pidfile=gui.pid
sidfile=gui.sid
runner_script=gui-runner.sh

cleanup() {
    rm -rf "$work" "$out" "$err" "$session_err" "$windows" "$pidfile" "$sidfile" "$runner_script"
}
trap cleanup EXIT

rm -rf "$work" "$out" "$err" "$session_err" "$windows" "$pidfile" "$sidfile" "$runner_script"
mkdir -p "$work"
export HOME=$PWD/$work
export XDG_DATA_HOME=$HOME/.local/share
export XDG_CACHE_HOME=$HOME/.cache
export XDG_CONFIG_HOME=$HOME/.config
export XDG_RUNTIME_DIR=$HOME/run
mkdir -p "$XDG_RUNTIME_DIR"
chmod 700 "$XDG_RUNTIME_DIR"

for tool in xvfb-run dbus-run-session xwininfo pgrep pkill ps setsid timeout; do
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
# The session id is written from *inside* the new session: reading it from the
# parent right after `&` races with setsid() and can capture the CI runner's
# own session (which must never be killed).
cat > "$runner_script" <<'RUNNER'
#!/bin/bash
ps -o sid= -p $$ | tr -d "[:space:]" > gui.sid
exec timeout --signal=TERM --kill-after=3 10 ./sti-elms
RUNNER
chmod +x "$runner_script"

if ! dbus-run-session -- xvfb-run -a --server-args="-screen 0 1280x900x24" bash -c '
    setsid --wait ./gui-runner.sh > gui.out 2> gui.err &
    runner=$!
    echo "$runner" > gui.pid
    for _ in $(seq 1 50); do
        [ -s gui.sid ] && break
        sleep 0.1
    done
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
# Safety net: never kill the session this test itself runs in (a bad capture
# would otherwise take down the whole CI runner).
own_sid=$(ps -o sid= -p $$ | tr -d '[:space:]')
if [ -n "$sid" ] && [ "$sid" = "$own_sid" ]; then
    echo "FAIL: captured app session $sid is the test session; refusing to kill it" >&2
    exit 1
fi
session_processes() {
    if [ -z "$sid" ]; then
        return 0
    fi
    # Zombies ([defunct]) are already dead: they hold no resources, cannot be
    # killed, and are reaped by their parent momentarily - not leftovers.
    ps -eo pid=,sid=,stat=,args= | awk -v s="$sid" '$2 == s && $3 !~ /^Z/'
}
leftover=$(session_processes)
if [ -n "$leftover" ]; then
    echo "$leftover"
    # Only the app's own session (it and its WebKit children): never kill
    # another WebKit stack of this user.
    pkill -TERM -s "$sid" || true
    sleep 1
    if ps -eo sid=,stat= | awk -v s="$sid" '$1 == s && $2 !~ /^Z/ { found = 1 } END { exit !found }'; then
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

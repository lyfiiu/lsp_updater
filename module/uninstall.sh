#!/system/bin/sh
PIDFILE="/data/adb/lsp_updater/daemon.pid"
if [ -f "$PIDFILE" ]; then
    P=$(cat "$PIDFILE" 2>/dev/null)
    [ -n "$P" ] && kill "$P" 2>/dev/null
    rm -f "$PIDFILE"
fi
rm -rf /data/local/tmp/lsp_updater_dl

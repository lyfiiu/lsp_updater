#!/system/bin/sh
MODDIR="${0%/*}"

# Wait for boot completion
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 3
done

# Give network and LSPosed daemon time to settle
sleep 25

# Launch single-instance scheduler daemon
nohup "$MODDIR/bin/lsp-updaterd" </dev/null >/dev/null 2>&1 &

#!/system/bin/sh
MODDIR="${0%/*}"
export PATH="/data/adb/ksu/bin:/system/bin:/system/xbin:/vendor/bin:$PATH"

echo "========================================="
echo "  LSP 模块自动更新器 - 手动触发"
echo "========================================="

# Ensure background scheduler daemon is running
PIDFILE="/data/adb/lsp_updater/daemon.pid"
NEED_START=1
if [ -f "$PIDFILE" ]; then
    P=$(cat "$PIDFILE" 2>/dev/null)
    if [ -n "$P" ] && [ -d "/proc/$P" ] && grep -q "lsp-updaterd" "/proc/$P/cmdline" 2>/dev/null; then
        NEED_START=0
    fi
fi
if [ "$NEED_START" = "1" ]; then
    nohup "$MODDIR/bin/lsp-updaterd" </dev/null >/dev/null 2>&1 &
    echo "[守护进程] 已启动后台定时守护"
fi

"$MODDIR/bin/lsp-updater" auto --pretty
RC=$?
echo "========================================="
exit $RC

#!/system/bin/sh
MODVER=$(grep '^version=' "$MODPATH/module.prop" 2>/dev/null | head -n 1 | cut -d= -f2-)
ui_print "========================================="
ui_print "  LSP Updater (lsp_updater) ${MODVER:-v1.0.3}"
ui_print "========================================="

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/action.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm "$MODPATH/bin/lsp-updater" 0 0 0755
set_perm "$MODPATH/bin/lsp-updaterd" 0 0 0755

mkdir -p /data/adb/lsp_updater
chmod 0700 /data/adb/lsp_updater

if [ ! -f /data/adb/lspd/config/modules_config.db ] && [ ! -f /data/misc/lspd/config/modules_config.db ]; then
    ui_print "! 提示：暂未检测到 LSPosed 配置数据库，运行时将自动扫描已安装的 Xposed 模块"
fi

ui_print "- 配置与日志保留于 /data/adb/lsp_updater/"
ui_print "- 重启后自动启动后台定时检查守护，也可在模块页点 WebUI / Action 立即使用"

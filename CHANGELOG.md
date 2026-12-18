# Changelog

## v1.0.2 (102)
- Filter out non-module bundled host APKs (`nonroot`, `embedded`, `official`, `lspatch`) whenever normal module APKs exist in a release, and cap fallback asset attempts to 3.
- Add automatic retry and detailed error logging for APK downloads.
- Fix `daemon.pid` cleanup race condition when restarting `lsp-updaterd`, and add process-table fallback detection in `SystemBridge.isDaemonRunning()`.
- Prepare repository metadata (`module.yaml`, GPL-3.0 license, reproducible CI build & immutable release workflow) for KernelSU Modules catalog.

## v1.0.1 (101)
- Restore Android ART runtime environment (`BOOTCLASSPATH`, `ANDROID_ART_ROOT`, etc.) from `zygote64` in `bin/lsp-updater` so `lspctl` works reliably in stripped KernelSU WebUI / `service.sh` / `action.sh` environments.
- Fail fast instead of clearing `state.json` when `lspctl module list` returns non-zero.
- Isolate per-module exceptions and persist `state.json` after each module update.
- Switch WebUI batch updates to sequential per-module execution with live `(i/N)` progress feedback.

## v1.0.0 (100)
- Initial release: pure-Java DEX engine (`ApkInspector`, `RepoClient`, `SystemBridge`, `Store`, `Main`), KernelSU native WebUI, Action script, and 6-hour background daemon `lsp-updaterd`.
- Zero-API-rate-limit GitHub release discovery, CodeFloe support, strict no-downgrade & APK Signature Scheme v1/v2/v3/v3.1 SHA-256 verification, and manual soft-reboot reminder banner for `system`-scoped modules.

package lspupdater;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * CLI entry point for LSPosed Module Updater (KernelSU module).
 * Invoked by WebUI (via ksu.exec), action.sh, and the scheduled daemon lsp-updaterd.
 */
public final class Main {

    private static final String DL_DIR = "/data/local/tmp/lsp_updater_dl";

    public static void main(String[] args) {
        initDeviceTimeZone();
        Store.ensureDirs();
        boolean pretty = false;
        List<String> pos = new ArrayList<>();
        for (String a : args) {
            if ("--pretty".equals(a)) {
                pretty = true;
            } else {
                pos.add(a);
            }
        }
        String cmd = pos.isEmpty() ? "status" : pos.get(0);

        try {
            switch (cmd) {
                case "status":
                    cmdStatus();
                    break;
                case "check":
                    cmdCheck(pretty);
                    break;
                case "update":
                    if (pos.size() < 2) {
                        printError("missing target (package name or 'all')");
                        System.exit(1);
                    }
                    cmdUpdate(pos.get(1), pretty);
                    break;
                case "auto":
                    cmdAuto(pretty);
                    break;
                case "config-set":
                    if (pos.size() < 2) {
                        printError("missing base64 config payload");
                        System.exit(1);
                    }
                    cmdConfigSet(pos.get(1));
                    break;
                case "pin":
                    if (pos.size() < 3) {
                        printError("usage: pin <pkg> <on|off>");
                        System.exit(1);
                    }
                    cmdPin(pos.get(1), "on".equalsIgnoreCase(pos.get(2)) || "true".equalsIgnoreCase(pos.get(2)));
                    break;
                case "source":
                    if (pos.size() < 3) {
                        printError("usage: source <pkg> <spec|auto>");
                        System.exit(1);
                    }
                    cmdSource(pos.get(1), pos.get(2));
                    break;
                case "logs":
                    int tail = pos.size() >= 2 ? parseIntSafe(pos.get(1), 150) : 150;
                    cmdLogs(tail);
                    break;
                case "clear-logs":
                    Store.clearLogs();
                    JSONObject cl = new JSONObject();
                    cl.put("ok", true);
                    System.out.println(cl.toString());
                    break;
                case "test-notify":
                    SystemBridge.postNotification("lsp_updater_test",
                            "LSP 模块更新器通知正常",
                            "后台自动更新服务运行正常，每 " + Store.loadConfig().optInt("interval_hours", 6) + " 小时自动检查更新。");
                    Store.log("INFO sent test notification");
                    JSONObject tn = new JSONObject();
                    tn.put("ok", true);
                    System.out.println(tn.toString());
                    break;
                case "inspect-all":
                    cmdInspectAll();
                    break;
                default:
                    printError("unknown command: " + cmd);
                    System.exit(1);
            }
        } catch (Exception e) {
            Store.log("ERROR cmd=" + cmd + ": " + e);
            printError(e.toString());
            System.exit(1);
        }
    }

    // ==================== Commands ====================

    private static void cmdStatus() throws Exception {
        JSONObject cfg = Store.loadConfig();
        JSONObject state = Store.loadState();
        reconcileRebootBanner(state);
        // Merge live installed module info without hitting network
        List<SystemBridge.InstalledModule> installed = SystemBridge.listLspModules();
        mergeInstalledIntoState(state, installed, cfg);
        Store.saveState(state);

        JSONObject resp = buildStatusEnvelope(cfg, state);
        System.out.println(resp.toString());
    }

    private static void cmdCheck(boolean pretty) throws Exception {
        try (Store.RunLock lock = Store.RunLock.tryAcquire()) {
            if (lock == null) {
                if (pretty) {
                    System.out.println("[LSP更新器] 已有检查/更新任务正在运行，请稍后重试。");
                } else {
                    printError("BUSY");
                }
                return;
            }
            JSONObject cfg = Store.loadConfig();
            JSONObject state = Store.loadState();
            reconcileRebootBanner(state);

            int net = SystemBridge.getNetworkStatus();
            if (net == 0) {
                state.put("last_error", "当前无网络连接");
                Store.saveState(state);
                Store.log("WARN check skipped: offline");
                if (pretty) {
                    System.out.println("[LSP更新器] 当前无网络连接，无法检查更新。");
                } else {
                    printError("当前无网络连接");
                }
                return;
            }

            if (pretty) System.out.println("[LSP更新器] 正在并发扫描已安装的 LSPosed 模块...");
            CheckSummary sum = performCheck(cfg, state);
            Store.saveState(state);

            if (pretty) {
                System.out.println("[LSP更新器] 扫描完成：共 " + sum.total + " 个模块，官方/自定义源命中 "
                        + sum.matched + " 个，发现 " + sum.updatesAvailable + " 个可更新。");
                for (String line : sum.updateLines) {
                    System.out.println("  • " + line);
                }
            } else {
                JSONObject resp = buildStatusEnvelope(cfg, state);
                resp.put("updates_available", sum.updatesAvailable);
                System.out.println(resp.toString());
            }
        }
    }

    private static void cmdUpdate(String target, boolean pretty) throws Exception {
        try (Store.RunLock lock = Store.RunLock.tryAcquire()) {
            if (lock == null) {
                if (pretty) {
                    System.out.println("[LSP更新器] 已有任务正在运行，请稍后重试。");
                } else {
                    printError("BUSY");
                }
                return;
            }
            JSONObject cfg = Store.loadConfig();
            JSONObject state = Store.loadState();
            reconcileRebootBanner(state);

            // If state has no modules yet, run a check first
            if (state.optJSONArray("modules") == null || state.optJSONArray("modules").length() == 0) {
                performCheck(cfg, state);
            }

            List<SystemBridge.InstalledModule> installed = SystemBridge.listLspModules();
            Map<String, SystemBridge.InstalledModule> instMap = new HashMap<>();
            for (SystemBridge.InstalledModule m : installed) instMap.put(m.packageName, m);
            Set<String> pinned = toStringSet(cfg.optJSONArray("pinned"));

            List<JSONObject> targets = new ArrayList<>();
            JSONArray mods = state.optJSONArray("modules");
            if (mods != null) {
                for (int i = 0; i < mods.length(); i++) {
                    JSONObject m = mods.optJSONObject(i);
                    if (m == null) continue;
                    String pkg = m.optString("package");
                    if ("all".equalsIgnoreCase(target)) {
                        if ("UPDATE_AVAILABLE".equals(m.optString("status")) && !pinned.contains(pkg)) {
                            targets.add(m);
                        }
                    } else if (pkg.equals(target)) {
                        targets.add(m);
                        break;
                    }
                }
            }

            // If updating single package and it wasn't checked yet or had error, refresh its release info first
            if (!"all".equalsIgnoreCase(target) && targets.size() == 1) {
                JSONObject m = targets.get(0);
                if (m.optString("remote_tag").isEmpty() || "ERROR".equals(m.optString("status"))) {
                    SystemBridge.InstalledModule im = instMap.get(target);
                    if (im != null) {
                        checkSingleModule(im, cfg, state, m);
                    }
                }
            }

            UpdateBatchResult res = executeUpdates(targets, instMap, cfg, state, pretty);
            Store.saveState(state);

            if (res.updatedNames.size() > 0 && cfg.optBoolean("notify_on_update", true)) {
                sendUpdateNotification(res);
            }

            if (pretty) {
                printBatchPretty(res);
            } else {
                JSONObject resp = buildStatusEnvelope(cfg, state);
                resp.put("updated_count", res.updatedNames.size());
                resp.put("failed_count", res.failedNames.size());
                resp.put("updated", new JSONArray(res.updatedNames));
                resp.put("failed", new JSONArray(res.failedNames));
                resp.put("needs_soft_reboot", res.anySystemScopeUpdated);
                System.out.println(resp.toString());
            }
        }
    }

    private static void cmdAuto(boolean pretty) throws Exception {
        try (Store.RunLock lock = Store.RunLock.tryAcquire()) {
            if (lock == null) {
                if (pretty) System.out.println("[LSP更新器] 已有任务正在运行，跳过本次触发。");
                else printError("BUSY");
                return;
            }
            JSONObject cfg = Store.loadConfig();
            JSONObject state = Store.loadState();
            reconcileRebootBanner(state);

            if (!cfg.optBoolean("auto_update", true) && !pretty) {
                Store.log("INFO auto skipped: auto_update=false");
                JSONObject resp = buildStatusEnvelope(cfg, state);
                resp.put("skipped", "auto_update_disabled");
                System.out.println(resp.toString());
                return;
            }

            int net = SystemBridge.getNetworkStatus();
            boolean wifiOnly = cfg.optBoolean("wifi_only", false);
            if (net == 0) {
                Store.log("WARN auto skipped: offline");
                if (pretty) System.out.println("[LSP更新器] 当前无网络连接，稍后自动重试。");
                else {
                    JSONObject resp = new JSONObject();
                    resp.put("ok", false);
                    resp.put("error", "OFFLINE");
                    System.out.println(resp.toString());
                }
                return;
            }
            if (wifiOnly && net < 2) {
                Store.log("INFO auto skipped: wifi_only=true and currently on cellular");
                if (pretty) System.out.println("[LSP更新器] 已开启「仅 Wi-Fi 更新」，当前为移动数据，跳过本次更新。");
                else {
                    JSONObject resp = new JSONObject();
                    resp.put("ok", true);
                    resp.put("skipped", "wifi_only");
                    System.out.println(resp.toString());
                }
                return;
            }

            if (pretty) System.out.println("[LSP更新器] 开始检查并自动更新 LSPosed 模块...");
            CheckSummary sum = performCheck(cfg, state);
            state.put("last_auto_ts", System.currentTimeMillis() / 1000L);

            List<SystemBridge.InstalledModule> installed = SystemBridge.listLspModules();
            Map<String, SystemBridge.InstalledModule> instMap = new HashMap<>();
            for (SystemBridge.InstalledModule m : installed) instMap.put(m.packageName, m);

            Set<String> pinned = toStringSet(cfg.optJSONArray("pinned"));
            boolean enabledOnly = cfg.optBoolean("enabled_only", true);
            boolean autoSystem = cfg.optBoolean("auto_update_system_scope", true);

            List<JSONObject> eligible = new ArrayList<>();
            List<String> notifyOnlySystem = new ArrayList<>();
            JSONArray mods = state.optJSONArray("modules");
            if (mods != null) {
                for (int i = 0; i < mods.length(); i++) {
                    JSONObject m = mods.optJSONObject(i);
                    if (m == null) continue;
                    if (!"UPDATE_AVAILABLE".equals(m.optString("status"))) continue;
                    String pkg = m.optString("package");
                    if (pinned.contains(pkg)) continue;
                    if (enabledOnly && !m.optBoolean("enabled", false)) continue;
                    if (m.optBoolean("has_system_scope", false) && !autoSystem) {
                        notifyOnlySystem.add(m.optString("label", pkg) + " (" + m.optString("remote_vn") + ")");
                        continue;
                    }
                    eligible.add(m);
                }
            }

            UpdateBatchResult res = executeUpdates(eligible, instMap, cfg, state, pretty);
            Store.saveState(state);

            if (!res.updatedNames.isEmpty() && cfg.optBoolean("notify_on_update", true)) {
                sendUpdateNotification(res);
            } else if (!notifyOnlySystem.isEmpty() && cfg.optBoolean("notify_on_available", false)) {
                SystemBridge.postNotification("lsp_updater_avail",
                        "发现 " + notifyOnlySystem.size() + " 个系统框架模块可更新",
                        String.join("、", notifyOnlySystem) + "（已配置为仅提醒，请在 KernelSU WebUI 手动更新）");
            }

            if (pretty) {
                System.out.println("[LSP更新器] 检查完成：共 " + sum.total + " 个模块，发现 " + sum.updatesAvailable + " 个可更新。");
                printBatchPretty(res);
                if (!notifyOnlySystem.isEmpty()) {
                    System.out.println("  ℹ 仅提醒（system 作用域）：" + String.join("、", notifyOnlySystem));
                }
            } else {
                JSONObject resp = buildStatusEnvelope(cfg, state);
                resp.put("updates_available", sum.updatesAvailable);
                resp.put("updated_count", res.updatedNames.size());
                resp.put("failed_count", res.failedNames.size());
                resp.put("updated", new JSONArray(res.updatedNames));
                resp.put("failed", new JSONArray(res.failedNames));
                System.out.println(resp.toString());
            }
        }
    }

    private static void cmdConfigSet(String b64) throws Exception {
        byte[] decoded = Base64.getDecoder().decode(b64.trim());
        JSONObject incoming = new JSONObject(new String(decoded, StandardCharsets.UTF_8));
        JSONObject cfg = Store.loadConfig();

        String[] boolKeys = {
                "auto_update", "auto_update_system_scope", "enabled_only",
                "wifi_only", "allow_prerelease", "verify_signature",
                "notify_on_update", "notify_on_available"
        };
        for (String k : boolKeys) {
            if (incoming.has(k)) cfg.put(k, incoming.optBoolean(k));
        }
        if (incoming.has("interval_hours")) {
            int ih = Math.max(1, Math.min(168, incoming.optInt("interval_hours", 6)));
            cfg.put("interval_hours", ih);
        }
        if (incoming.has("github_proxy")) {
            cfg.put("github_proxy", incoming.optString("github_proxy", "").trim());
        }
        if (incoming.has("pinned") && incoming.optJSONArray("pinned") != null) {
            cfg.put("pinned", incoming.optJSONArray("pinned"));
        }
        if (incoming.has("custom_sources") && incoming.optJSONObject("custom_sources") != null) {
            cfg.put("custom_sources", incoming.optJSONObject("custom_sources"));
        }

        Store.saveConfig(cfg);
        Store.log("INFO config updated: auto=" + cfg.optBoolean("auto_update")
                + " interval=" + cfg.optInt("interval_hours") + "h wifi_only=" + cfg.optBoolean("wifi_only"));

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("config", cfg);
        System.out.println(resp.toString());
    }

    private static void cmdPin(String pkg, boolean pin) throws Exception {
        JSONObject cfg = Store.loadConfig();
        Set<String> set = toStringSet(cfg.optJSONArray("pinned"));
        if (pin) set.add(pkg); else set.remove(pkg);
        cfg.put("pinned", new JSONArray(set));
        Store.saveConfig(cfg);

        JSONObject state = Store.loadState();
        JSONArray mods = state.optJSONArray("modules");
        if (mods != null) {
            for (int i = 0; i < mods.length(); i++) {
                JSONObject m = mods.optJSONObject(i);
                if (m != null && pkg.equals(m.optString("package"))) {
                    m.put("pinned", pin);
                }
            }
            Store.saveState(state);
        }

        Store.log("INFO pin " + pkg + " -> " + pin);
        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("pinned", cfg.optJSONArray("pinned"));
        System.out.println(resp.toString());
    }

    private static void cmdSource(String pkg, String spec) throws Exception {
        JSONObject cfg = Store.loadConfig();
        JSONObject sources = cfg.optJSONObject("custom_sources");
        if (sources == null) sources = new JSONObject();
        String trimmed = spec.trim();
        if (trimmed.isEmpty() || "auto".equalsIgnoreCase(trimmed)) {
            sources.remove(pkg);
        } else {
            sources.put(pkg, trimmed);
        }
        cfg.put("custom_sources", sources);
        Store.saveConfig(cfg);
        Store.log("INFO custom source " + pkg + " -> " + (trimmed.isEmpty() ? "auto" : trimmed));

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("custom_sources", sources);
        System.out.println(resp.toString());
    }

    private static void cmdLogs(int tailLines) throws Exception {
        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("logs", Store.readLogs(tailLines));
        resp.put("history", Store.loadHistory());
        System.out.println(resp.toString());
    }

    private static void cmdInspectAll() {
        List<SystemBridge.InstalledModule> list = SystemBridge.listLspModules();
        System.out.println("Total installed LSP modules: " + list.size());
        for (SystemBridge.InstalledModule m : list) {
            String sig = m.certSha256.isEmpty() ? "NONE" : m.certSha256.iterator().next().substring(0, 12);
            System.out.println(String.format(Locale.US,
                    "  %-44s | %-18s | vc=%-10d | vn=%-22s | en=%-5s | sys=%-5s | sig=%s",
                    m.packageName, m.label, m.versionCode, m.versionName, m.enabled, m.hasSystemScope, sig));
        }
    }

    // ==================== Core Check & Update Engine ====================

    private static final class CheckSummary {
        int total;
        int matched;
        int updatesAvailable;
        List<String> updateLines = new ArrayList<>();
    }

    private static CheckSummary performCheck(JSONObject cfg, JSONObject state) throws Exception {
        List<SystemBridge.InstalledModule> installed = SystemBridge.listLspModules();
        Set<String> pinned = toStringSet(cfg.optJSONArray("pinned"));

        Map<String, JSONObject> prevByPkg = new HashMap<>();
        JSONArray prevMods = state.optJSONArray("modules");
        if (prevMods != null) {
            for (int i = 0; i < prevMods.length(); i++) {
                JSONObject o = prevMods.optJSONObject(i);
                if (o != null) prevByPkg.put(o.optString("package"), o);
            }
        }

        ExecutorService pool = Executors.newFixedThreadPool(6);
        List<Future<JSONObject>> futures = new ArrayList<>();
        for (SystemBridge.InstalledModule im : installed) {
            futures.add(pool.submit((Callable<JSONObject>) () -> {
                JSONObject entry = buildModuleBaseJson(im, cfg, pinned, prevByPkg.get(im.packageName));
                checkSingleModule(im, cfg, state, entry);
                return entry;
            }));
        }

        JSONArray resultArr = new JSONArray();
        CheckSummary sum = new CheckSummary();
        sum.total = installed.size();

        for (Future<JSONObject> f : futures) {
            JSONObject entry = f.get();
            resultArr.put(entry);
            String st = entry.optString("status");
            if (!"NOT_FOUND".equals(st) && !"ERROR".equals(st)) {
                sum.matched++;
            }
            if ("UPDATE_AVAILABLE".equals(st)) {
                sum.updatesAvailable++;
                sum.updateLines.add(entry.optString("label") + " (" + entry.optString("package") + "): "
                        + entry.optString("local_vn") + " -> " + entry.optString("remote_vn")
                        + (entry.optBoolean("has_system_scope") ? " [system]" : "")
                        + (entry.optBoolean("pinned") ? " [已跳过]" : ""));
            }
        }
        pool.shutdown();

        state.put("modules", resultArr);
        state.put("last_check_ts", System.currentTimeMillis() / 1000L);
        state.put("last_error", "");
        Store.log("INFO check completed: total=" + sum.total + " matched=" + sum.matched + " updates=" + sum.updatesAvailable);
        return sum;
    }

    private static void checkSingleModule(SystemBridge.InstalledModule im, JSONObject cfg,
                                          JSONObject state, JSONObject entry) throws Exception {
        JSONObject sources = cfg.optJSONObject("custom_sources");
        String customSrc = sources != null ? sources.optString(im.packageName, "") : "";
        boolean allowPre = cfg.optBoolean("allow_prerelease", false);
        String proxy = cfg.optString("github_proxy", "");

        RepoClient.ReleaseInfo rel = RepoClient.fetchLatest(im.packageName, customSrc, allowPre, proxy);
        entry.put("source", rel.source);
        entry.put("custom_source", customSrc);
        entry.put("remote_tag", rel.tag);
        entry.put("remote_vc", rel.remoteVersionCode);
        entry.put("remote_vn", rel.remoteVersionName);
        entry.put("published_at", rel.publishedAt);
        entry.put("release_url", rel.releaseUrl);
        entry.put("error", rel.error);

        if ("NOT_FOUND".equals(rel.status)) {
            entry.put("status", "NOT_FOUND");
            return;
        }
        if ("NO_RELEASE".equals(rel.status)) {
            entry.put("status", "NO_RELEASE");
            return;
        }
        if (!"FOUND".equals(rel.status)) {
            entry.put("status", "ERROR");
            return;
        }

        // Determine if update is available
        long rvc = rel.remoteVersionCode;
        if (rvc < 0) {
            // Check cached inspected versionCode for this custom-repo tag
            JSONObject cache = state.optJSONObject("tag_vc_cache");
            String cacheKey = im.packageName + "@" + rel.tag;
            if (cache != null && cache.has(cacheKey)) {
                rvc = cache.optLong(cacheKey, -1);
                entry.put("remote_vc", rvc);
            }
        }

        if (rvc >= 0) {
            if (rvc > im.versionCode) {
                entry.put("status", "UPDATE_AVAILABLE");
            } else if (rvc == im.versionCode) {
                entry.put("status", "UP_TO_DATE");
            } else {
                entry.put("status", "LOCAL_NEWER");
            }
        } else {
            // Tag has no numeric versionCode prefix (custom GitHub repo)
            String normLocal = RepoClient.normalizeVersion(im.versionName);
            String normRemote = RepoClient.normalizeVersion(rel.remoteVersionName);
            if (!normLocal.isEmpty() && normLocal.equals(normRemote)) {
                entry.put("status", "UP_TO_DATE");
            } else {
                entry.put("status", "UPDATE_AVAILABLE");
            }
        }
    }

    private static final class UpdateBatchResult {
        List<String> updatedNames = new ArrayList<>();
        List<String> failedNames = new ArrayList<>();
        List<String> skippedNames = new ArrayList<>();
        boolean anySystemScopeUpdated = false;
    }

    private static UpdateBatchResult executeUpdates(List<JSONObject> targets,
                                                    Map<String, SystemBridge.InstalledModule> instMap,
                                                    JSONObject cfg, JSONObject state,
                                                    boolean pretty) throws Exception {
        UpdateBatchResult res = new UpdateBatchResult();
        if (targets.isEmpty()) return res;

        int deviceSdk = SystemBridge.getDeviceSdk();
        boolean verifySig = cfg.optBoolean("verify_signature", true);
        String proxy = cfg.optString("github_proxy", "");

        File dlRoot = new File(DL_DIR);
        dlRoot.mkdirs();

        for (JSONObject entry : targets) {
            String pkg = entry.optString("package");
            String label = entry.optString("label", pkg);
            SystemBridge.InstalledModule im = instMap.get(pkg);
            try {
            if (im == null) {
                res.failedNames.add(label + " (未安装)");
                continue;
            }
            String source = entry.optString("source");
            String tag = entry.optString("remote_tag");
            if (tag.isEmpty()) {
                res.skippedNames.add(label + " (无发布版本)");
                continue;
            }

            if (pretty) {
                System.out.println("[更新] " + label + " (" + im.versionName + " -> " + entry.optString("remote_vn") + ")...");
                System.out.flush();
            }
            Store.log("INFO updating " + pkg + " from " + im.versionName + "(" + im.versionCode + ") to tag=" + tag);

            List<String> apkUrls = RepoClient.fetchGitHubReleaseApks(pkg, source, tag, proxy);
            if (apkUrls.isEmpty()) {
                String err = "Release 中未找到 APK 附件";
                entry.put("error", err);
                res.failedNames.add(label + " (" + err + ")");
                recordHistory(pkg, label, im.versionName, entry.optString("remote_vn"), "FAILED", err);
                Store.log("WARN " + pkg + ": " + err);
                Store.saveState(state);
                continue;
            }

            boolean installedOk = false;
            String lastFailure = "未找到匹配且合法的 APK";

            int maxAssets = Math.min(apkUrls.size(), 3);
            for (int idx = 0; idx < maxAssets; idx++) {
                String url = apkUrls.get(idx);
                File dlFile = new File(dlRoot, pkg + "_" + idx + ".apk");
                try {
                    if (!RepoClient.downloadFile(url, dlFile, proxy)) {
                        lastFailure = "APK 下载失败或超时";
                        continue;
                    }

                    ApkInspector.ApkInfo cand = ApkInspector.inspect(dlFile.getAbsolutePath());
                    if (!cand.isValid()) {
                        Store.log("WARN invalid APK manifest for " + pkg + ": " + url);
                        lastFailure = "APK 清单解析失败";
                        continue;
                    }

                    // Gate 1: Package name MUST match exactly (try next APK if release bundles helper APKs)
                    if (!pkg.equals(cand.packageName)) {
                        Store.log("INFO skipping non-matching APK asset (" + cand.packageName + " != " + pkg + "): " + url);
                        lastFailure = "附件包名不匹配 (" + cand.packageName + ")";
                        continue;
                    }

                    // Cache inspected real versionCode for custom repos
                    synchronized (state) {
                        JSONObject cache = state.optJSONObject("tag_vc_cache");
                        if (cache == null) {
                            cache = new JSONObject();
                            state.put("tag_vc_cache", cache);
                        }
                        cache.put(pkg + "@" + tag, cand.versionCode);
                    }
                    entry.put("remote_vc", cand.versionCode);
                    if (cand.versionName != null && !cand.versionName.isEmpty()) {
                        entry.put("remote_vn", cand.versionName);
                    }

                    // Gate 2: Strict no-downgrade
                    if (cand.versionCode <= im.versionCode) {
                        String msg = cand.versionCode == im.versionCode ? "已是最新版本" : "本地版本更高，跳过防降级";
                        entry.put("status", cand.versionCode == im.versionCode ? "UP_TO_DATE" : "LOCAL_NEWER");
                        entry.put("error", "");
                        res.skippedNames.add(label + " (" + msg + ")");
                        Store.log("INFO " + pkg + " skipped: candVc=" + cand.versionCode + " <= localVc=" + im.versionCode);
                        installedOk = true; // handled cleanly, not a failure
                        break;
                    }

                    // Gate 3: minSdk check
                    if (cand.minSdk > deviceSdk) {
                        lastFailure = "minSdk(" + cand.minSdk + ") 高于系统 API(" + deviceSdk + ")";
                        break;
                    }

                    // Gate 4: Signing certificate SHA-256 verification
                    if (verifySig && !im.certSha256.isEmpty()) {
                        if (!ApkInspector.signaturesMatch(im.certSha256, cand.certSha256)) {
                            lastFailure = "签名证书不一致，已拦截安装";
                            entry.put("status", "SIG_MISMATCH");
                            entry.put("error", lastFailure);
                            Store.log("WARN " + pkg + " BLOCKED: signature mismatch! installed=" + im.certSha256 + " cand=" + cand.certSha256);
                            break;
                        }
                    }

                    // Install via streamed pm install -r (no -d)
                    SystemBridge.ExecResult ir = SystemBridge.installApk(dlFile);
                    if (ir.code == 0 && ir.stdout.contains("Success")) {
                        String newVn = (cand.versionName != null && !cand.versionName.isEmpty())
                                ? cand.versionName : entry.optString("remote_vn");
                        String oldVn = im.versionName;
                        entry.put("local_vc", cand.versionCode);
                        entry.put("local_vn", newVn);
                        entry.put("status", "UP_TO_DATE");
                        entry.put("error", "");

                        String desc = label + " " + oldVn + " → " + newVn + (im.hasSystemScope ? " [system]" : "");
                        res.updatedNames.add(desc);
                        if (im.hasSystemScope) {
                            res.anySystemScopeUpdated = true;
                            markPendingReboot(state, pkg, label);
                        }
                        recordHistory(pkg, label, oldVn, newVn, "SUCCESS",
                                im.hasSystemScope ? "更新成功（含 system 作用域，需手动软重启生效）" : "更新成功");
                        Store.log("SUCCESS updated " + pkg + " " + oldVn + "(" + im.versionCode + ") -> " + newVn + "(" + cand.versionCode + ")");
                        if (pretty) {
                            System.out.println("  ✔ " + desc);
                            System.out.flush();
                        }
                        installedOk = true;
                        break;
                    } else {
                        String pmErr = (ir.stderr + " " + ir.stdout).trim().replace("\n", " ");
                        if (pmErr.length() > 140) pmErr = pmErr.substring(0, 140);
                        lastFailure = "安装失败: " + pmErr;
                        break;
                    }
                } catch (Throwable assetErr) {
                    lastFailure = "处理 APK 异常: " + assetErr.getMessage();
                    Store.log("WARN " + pkg + " asset[" + idx + "] error: " + assetErr);
                } finally {
                    if (dlFile.exists()) dlFile.delete();
                }
            }

            if (!installedOk) {
                if (!"SIG_MISMATCH".equals(entry.optString("status"))) {
                    entry.put("error", lastFailure);
                }
                res.failedNames.add(label + " (" + lastFailure + ")");
                recordHistory(pkg, label, im.versionName, entry.optString("remote_vn"), "FAILED", lastFailure);
                Store.log("ERROR update failed " + pkg + ": " + lastFailure);
                if (pretty) {
                    System.out.println("  ✘ " + label + ": " + lastFailure);
                    System.out.flush();
                }
            }
            Store.saveState(state);
            } catch (Throwable modErr) {
                String msg = "更新异常: " + modErr.getMessage();
                try { entry.put("error", msg); } catch (Exception ignored) {}
                res.failedNames.add(label + " (" + msg + ")");
                recordHistory(pkg, label, im != null ? im.versionName : "", entry.optString("remote_vn"), "FAILED", msg);
                Store.log("ERROR unhandled exception updating " + pkg + ": " + modErr);
                Store.saveState(state);
            }
        }

        // Clean temp download directory
        File[] rem = dlRoot.listFiles();
        if (rem != null) {
            for (File f : rem) f.delete();
        }
        return res;
    }

    // ==================== Helpers ====================

    private static JSONObject buildModuleBaseJson(SystemBridge.InstalledModule im, JSONObject cfg,
                                                  Set<String> pinned, JSONObject prev) throws Exception {
        JSONObject o = new JSONObject();
        o.put("package", im.packageName);
        o.put("label", im.label);
        o.put("local_vc", im.versionCode);
        o.put("local_vn", im.versionName);
        o.put("enabled", im.enabled);
        o.put("has_system_scope", im.hasSystemScope);
        o.put("scopes", new JSONArray(im.scopes));
        o.put("pinned", pinned.contains(im.packageName));
        o.put("sig_short", im.certSha256.isEmpty() ? "" : im.certSha256.iterator().next().substring(0, 12));

        JSONObject sources = cfg.optJSONObject("custom_sources");
        String customSrc = sources != null ? sources.optString(im.packageName, "") : "";
        o.put("custom_source", customSrc);
        o.put("source", customSrc.isEmpty() ? ("github:Xposed-Modules-Repo/" + im.packageName) : customSrc);

        if (prev != null) {
            o.put("status", prev.optString("status", "UNCHECKED"));
            o.put("remote_tag", prev.optString("remote_tag", ""));
            o.put("remote_vc", prev.optLong("remote_vc", -1));
            o.put("remote_vn", prev.optString("remote_vn", ""));
            o.put("published_at", prev.optString("published_at", ""));
            o.put("release_url", prev.optString("release_url", ""));
            o.put("error", prev.optString("error", ""));
            // Re-evaluate status against current local_vc in case user manually updated externally
            long rvc = o.optLong("remote_vc", -1);
            if (rvc >= 0 && ("UPDATE_AVAILABLE".equals(o.optString("status")) || "UP_TO_DATE".equals(o.optString("status")) || "LOCAL_NEWER".equals(o.optString("status")))) {
                if (rvc > im.versionCode) o.put("status", "UPDATE_AVAILABLE");
                else if (rvc == im.versionCode) o.put("status", "UP_TO_DATE");
                else o.put("status", "LOCAL_NEWER");
            }
        } else {
            o.put("status", "UNCHECKED");
            o.put("remote_tag", "");
            o.put("remote_vc", -1);
            o.put("remote_vn", "");
            o.put("published_at", "");
            o.put("release_url", "");
            o.put("error", "");
        }
        return o;
    }

    private static void mergeInstalledIntoState(JSONObject state, List<SystemBridge.InstalledModule> installed, JSONObject cfg) throws Exception {
        Set<String> pinned = toStringSet(cfg.optJSONArray("pinned"));
        Map<String, JSONObject> prevByPkg = new HashMap<>();
        JSONArray prevMods = state.optJSONArray("modules");
        if (prevMods != null) {
            for (int i = 0; i < prevMods.length(); i++) {
                JSONObject o = prevMods.optJSONObject(i);
                if (o != null) prevByPkg.put(o.optString("package"), o);
            }
        }
        JSONArray merged = new JSONArray();
        for (SystemBridge.InstalledModule im : installed) {
            merged.put(buildModuleBaseJson(im, cfg, pinned, prevByPkg.get(im.packageName)));
        }
        state.put("modules", merged);
    }

    private static void reconcileRebootBanner(JSONObject state) throws Exception {
        String currentSysPid = SystemBridge.getSystemServerPid();
        String savedSysPid = state.optString("pending_reboot_sys_pid", "");
        if (!savedSysPid.isEmpty() && !currentSysPid.isEmpty() && !savedSysPid.equals(currentSysPid)) {
            state.put("pending_reboot_sys_pid", "");
            state.put("pending_reboot_modules", new JSONArray());
            Store.saveState(state);
            Store.log("INFO system_server PID changed (" + savedSysPid + " -> " + currentSysPid + "), cleared pending soft-reboot banner");
        }
    }

    private static void markPendingReboot(JSONObject state, String pkg, String label) throws Exception {
        String sysPid = SystemBridge.getSystemServerPid();
        state.put("pending_reboot_sys_pid", sysPid);
        JSONArray arr = state.optJSONArray("pending_reboot_modules");
        if (arr == null) arr = new JSONArray();
        Set<String> items = toStringSet(arr);
        items.add(label + " (" + pkg + ")");
        state.put("pending_reboot_modules", new JSONArray(items));
    }

    private static JSONObject buildStatusEnvelope(JSONObject cfg, JSONObject state) throws Exception {
        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("daemon_running", SystemBridge.isDaemonRunning());
        resp.put("device_sdk", SystemBridge.getDeviceSdk());
        resp.put("system_server_pid", SystemBridge.getSystemServerPid());
        resp.put("network_status", SystemBridge.getNetworkStatus());
        resp.put("now_ts", System.currentTimeMillis() / 1000L);
        resp.put("config", cfg);
        resp.put("state", state);
        resp.put("history", Store.loadHistory());
        return resp;
    }

    private static void recordHistory(String pkg, String label, String oldVn, String newVn, String result, String detail) {
        try {
            JSONObject h = new JSONObject();
            h.put("ts", System.currentTimeMillis() / 1000L);
            h.put("time", new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date()));
            h.put("package", pkg);
            h.put("label", label);
            h.put("from", oldVn);
            h.put("to", newVn);
            h.put("result", result);
            h.put("detail", detail);
            Store.appendHistory(h);
        } catch (Exception ignored) {}
    }

    private static void sendUpdateNotification(UpdateBatchResult res) {
        String title = "LSP 模块已自动更新 " + res.updatedNames.size() + " 个";
        StringBuilder body = new StringBuilder();
        body.append(String.join("；", res.updatedNames));
        if (res.anySystemScopeUpdated) {
            body.append("\n含 system 作用域模块，请手动软重启以完全生效。");
        }
        if (!res.failedNames.isEmpty()) {
            body.append("\n失败：").append(String.join("；", res.failedNames));
        }
        SystemBridge.postNotification("lsp_updater_done", title, body.toString());
    }

    private static void printBatchPretty(UpdateBatchResult res) {
        if (!res.updatedNames.isEmpty()) {
            System.out.println("  ✅ 已更新 (" + res.updatedNames.size() + ")：");
            for (String s : res.updatedNames) System.out.println("     - " + s);
        }
        if (!res.skippedNames.isEmpty()) {
            System.out.println("  ⏭ 已跳过 (" + res.skippedNames.size() + ")：");
            for (String s : res.skippedNames) System.out.println("     - " + s);
        }
        if (!res.failedNames.isEmpty()) {
            System.out.println("  ❌ 失败 (" + res.failedNames.size() + ")：");
            for (String s : res.failedNames) System.out.println("     - " + s);
        }
        if (res.updatedNames.isEmpty() && res.failedNames.isEmpty() && res.skippedNames.isEmpty()) {
            System.out.println("  ✔ 所有已启用模块均为最新版本。");
        }
        if (res.anySystemScopeUpdated) {
            System.out.println("  ⚠ 注意：本次包含 system 系统框架作用域模块，请按需手动软重启生效（不会自动重启）。");
        }
    }

    private static Set<String> toStringSet(JSONArray arr) {
        Set<String> s = new LinkedHashSet<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String v = arr.optString(i, "").trim();
                if (!v.isEmpty()) s.add(v);
            }
        }
        return s;
    }

    private static void initDeviceTimeZone() {
        try {
            SystemBridge.ExecResult tzr = SystemBridge.exec(3, "/system/bin/getprop", "persist.sys.timezone");
            String tz = tzr.stdout.trim();
            if (!tz.isEmpty()) {
                TimeZone.setDefault(TimeZone.getTimeZone(tz));
            }
        } catch (Exception ignored) {}
    }

    private static int parseIntSafe(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    private static void printError(String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", msg);
            System.out.println(o.toString());
        } catch (Exception e) {
            System.out.println("{\"ok\":false,\"error\":\"internal\"}");
        }
    }
}

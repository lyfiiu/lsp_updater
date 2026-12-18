package lspupdater;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Interfaces with Android system tools (lspctl, pm, dumpsys, cmd notification, curl, getprop).
 */
public final class SystemBridge {

    public static final class ExecResult {
        public final int code;
        public final String stdout;
        public final String stderr;

        public ExecResult(int code, String stdout, String stderr) {
            this.code = code;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }

    public static final class InstalledModule {
        public String packageName;
        public String label;
        public String apkPath;
        public long versionCode;
        public String versionName;
        public boolean enabled;
        public List<String> scopes = new ArrayList<>();
        public boolean hasSystemScope;
        public Set<String> certSha256 = Collections.emptySet();
    }

    private static String resolveBin(String name, String... candidates) {
        for (String c : candidates) {
            File f = new File(c);
            if (f.exists() && f.canExecute()) return c;
        }
        return name;
    }

    public static String lspctlPath() {
        return resolveBin("lspctl",
                "/data/adb/ksu/bin/lspctl",
                "/data/adb/modules/zygisk_lsposed/lspctl",
                "/data/adb/modules/zygisk_lsposed/bin/lspctl");
    }

    public static String curlPath() {
        return resolveBin("curl",
                "/system/bin/curl",
                "/data/adb/ksu/bin/curl");
    }

    public static ExecResult exec(int timeoutSec, String... cmd) {
        return execWithFileStdin(timeoutSec, null, cmd);
    }

    public static ExecResult execWithFileStdin(int timeoutSec, File stdinFile, String... cmd) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            Map<String, String> env = pb.environment();
            String oldPath = env.get("PATH");
            String extra = "/data/adb/ksu/bin:/system/bin:/system/xbin:/vendor/bin";
            env.put("PATH", oldPath == null ? extra : extra + ":" + oldPath);
            p = pb.start();

            if (stdinFile != null) {
                final Process fp = p;
                Thread feeder = new Thread(() -> {
                    try (FileInputStream fis = new FileInputStream(stdinFile);
                         OutputStream os = fp.getOutputStream()) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = fis.read(buf)) != -1) {
                            os.write(buf, 0, n);
                        }
                        os.flush();
                    } catch (IOException ignored) {
                    }
                });
                feeder.setDaemon(true);
                feeder.start();
            } else {
                try { p.getOutputStream().close(); } catch (IOException ignored) {}
            }

            final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            final InputStream in = p.getInputStream();
            final InputStream err = p.getErrorStream();

            Thread tOut = new Thread(() -> drain(in, outBuf));
            Thread tErr = new Thread(() -> drain(err, errBuf));
            tOut.setDaemon(true);
            tErr.setDaemon(true);
            tOut.start();
            tErr.start();

            boolean ok = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!ok) {
                p.destroyForcibly();
                tOut.join(1000);
                tErr.join(1000);
                return new ExecResult(124,
                        outBuf.toString("UTF-8"),
                        errBuf.toString("UTF-8") + "\n[timeout after " + timeoutSec + "s]");
            }
            tOut.join(2000);
            tErr.join(2000);
            return new ExecResult(p.exitValue(), outBuf.toString("UTF-8"), errBuf.toString("UTF-8"));
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return new ExecResult(-1, "", e.toString());
        }
    }

    private static void drain(InputStream is, ByteArrayOutputStream out) {
        try {
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } catch (IOException ignored) {
        }
    }

    public static int getDeviceSdk() {
        ExecResult r = exec(5, "/system/bin/getprop", "ro.build.version.sdk");
        try {
            return Integer.parseInt(r.stdout.trim());
        } catch (Exception e) {
            return 35;
        }
    }

    public static String getSystemServerPid() {
        ExecResult r = exec(5, "/system/bin/pidof", "system_server");
        String s = r.stdout.trim();
        if (s.isEmpty()) return "";
        int sp = s.indexOf(' ');
        return sp > 0 ? s.substring(0, sp) : s;
    }

    public static boolean isDaemonRunning() {
        String pidStr = Store.readText(Store.DATA_DIR + "/daemon.pid");
        if (pidStr != null) {
            pidStr = pidStr.trim();
            if (!pidStr.isEmpty()) {
                File procCmd = new File("/proc/" + pidStr + "/cmdline");
                if (procCmd.exists()) {
                    String cmd = Store.readText(procCmd.getAbsolutePath());
                    if (cmd != null && cmd.contains("lsp-updaterd")) {
                        return true;
                    }
                }
            }
        }
        // Fallback: check live process table in case daemon.pid was momentarily missing
        ExecResult pr = exec(5, "/system/bin/pgrep", "-f", "lsp-updaterd");
        if (pr.code == 0 && !pr.stdout.trim().isEmpty()) {
            for (String line : pr.stdout.trim().split("\n")) {
                String p = line.trim();
                if (p.isEmpty()) continue;
                String cmd = Store.readText("/proc/" + p + "/cmdline");
                if (cmd != null && cmd.contains("lsp-updaterd") && !cmd.contains("pgrep")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Checks network status: returns 0 = offline, 1 = cellular/other online, 2 = Wi-Fi/ethernet online.
     */
    public static int getNetworkStatus() {
        ExecResult r = exec(8, "/system/bin/dumpsys", "connectivity");
        if (r.code == 0 && !r.stdout.isEmpty()) {
            String activeNetId = null;
            String[] lines = r.stdout.split("\n");
            for (String line : lines) {
                String t = line.trim();
                if (t.startsWith("Active default network:")) {
                    String rest = t.substring("Active default network:".length()).trim();
                    if (!rest.isEmpty() && !"none".equalsIgnoreCase(rest)) {
                        activeNetId = rest.split("\\s+")[0];
                    }
                    break;
                }
            }
            if (activeNetId != null) {
                String marker = "[" + activeNetId + "]";
                String marker2 = "NetworkAgentInfo{" + activeNetId;
                for (String line : lines) {
                    if ((line.contains("NetworkAgentInfo") && (line.contains("ni{") || line.contains("Transports:")))
                            && (line.contains(marker) || line.contains(marker2) || line.contains("netId=" + activeNetId) || line.contains(" " + activeNetId + " "))) {
                        if (line.contains("WIFI") || line.contains("ETHERNET")) return 2;
                        if (line.contains("CELLULAR") || line.contains("VPN")) return 1;
                    }
                }
                // Active default network exists even if format varied
                return isWifiInterfaceUp() ? 2 : 1;
            }
            // Fallback: look for any VALIDATED WIFI/CELLULAR line
            boolean anyValidated = false;
            for (String line : lines) {
                if (line.contains("VALIDATED") && line.contains("INTERNET")) {
                    if (line.contains("WIFI") || line.contains("ETHERNET")) return 2;
                    anyValidated = true;
                }
            }
            if (anyValidated) return 1;
        }
        // Final fallback via default route
        ExecResult ipr = exec(5, "/system/bin/ip", "route", "show", "default");
        if (ipr.stdout.trim().isEmpty()) return 0;
        return ipr.stdout.contains("wlan") ? 2 : 1;
    }

    private static boolean isWifiInterfaceUp() {
        ExecResult ipr = exec(5, "/system/bin/ip", "route", "show", "default");
        return ipr.stdout.contains("wlan");
    }

    public static Map<String, String> getInstalledApkPaths() {
        Map<String, String> map = new HashMap<>();
        ExecResult r = exec(15, "/system/bin/pm", "list", "packages", "-f", "--user", "0");
        if (r.code != 0 || r.stdout.isEmpty()) {
            r = exec(15, "/system/bin/pm", "list", "packages", "-f");
        }
        for (String line : r.stdout.split("\n")) {
            line = line.trim();
            if (!line.startsWith("package:")) continue;
            String rest = line.substring("package:".length());
            int eq = rest.lastIndexOf('=');
            if (eq > 0) {
                String path = rest.substring(0, eq);
                String pkg = rest.substring(eq + 1).trim();
                map.put(pkg, path);
            }
        }
        return map;
    }

    public static List<InstalledModule> listLspModules() {
        Map<String, String> apkMap = getInstalledApkPaths();
        String lspctl = lspctlPath();
        ExecResult r = exec(15, lspctl, "module", "list");
        if (r.code != 0) {
            throw new RuntimeException("lspctl module list failed (rc=" + r.code + "): " + (r.stderr + " " + r.stdout).trim());
        }
        Map<String, InstalledModule> byPkg = new LinkedHashMap<>();

        if (r.code == 0 && !r.stdout.isEmpty()) {
            List<String[]> rawEntries = new ArrayList<>();
            for (String line : r.stdout.split("\n")) {
                line = line.trim();
                if (line.isEmpty()) continue;
                String[] parts = line.split("\\s+");
                if (parts.length < 3) continue;
                String state = parts[0];
                String userId = parts[1];
                String pkg = parts[2];
                if (!"0".equals(userId)) continue;
                String apkPath = apkMap.get(pkg);
                if (apkPath == null || !new File(apkPath).exists()) {
                    continue;
                }
                rawEntries.add(new String[]{state, pkg, apkPath});
            }

            ExecutorService pool = Executors.newFixedThreadPool(8);
            List<Future<InstalledModule>> futures = new ArrayList<>();
            for (String[] e : rawEntries) {
                futures.add(pool.submit(() -> {
                    String state = e[0];
                    String pkg = e[1];
                    String apkPath = e[2];
                    InstalledModule m = new InstalledModule();
                    m.packageName = pkg;
                    m.enabled = "enabled".equalsIgnoreCase(state);
                    m.apkPath = apkPath;
                    try {
                        ApkInspector.ApkInfo ai = ApkInspector.inspect(apkPath);
                        m.versionCode = Math.max(0, ai.versionCode);
                        m.versionName = ai.versionName == null ? "" : ai.versionName;
                        m.label = (ai.label != null && !ai.label.isEmpty()) ? ai.label : shortPkgName(pkg);
                        m.certSha256 = ai.certSha256;
                    } catch (Exception ex) {
                        m.versionCode = 0;
                        m.versionName = "";
                        m.label = shortPkgName(pkg);
                    }

                    ExecResult sr = exec(8, lspctl, "scope", "list", pkg);
                    if (sr.code == 0 && !sr.stdout.isEmpty()) {
                        for (String sline : sr.stdout.split("\n")) {
                            sline = sline.trim();
                            if (sline.isEmpty()) continue;
                            String[] sp = sline.split("\\s+");
                            if (sp.length >= 2 && "0".equals(sp[0])) {
                                String target = sp[1];
                                m.scopes.add(target);
                                if ("system".equals(target) || "android".equals(target)) {
                                    m.hasSystemScope = true;
                                }
                            }
                        }
                    }
                    return m;
                }));
            }
            for (Future<InstalledModule> f : futures) {
                try {
                    InstalledModule m = f.get();
                    byPkg.put(m.packageName, m);
                } catch (Exception ignored) {}
            }
            pool.shutdown();
        }
        return new ArrayList<>(byPkg.values());
    }

    private static String shortPkgName(String pkg) {
        int dot = pkg.lastIndexOf('.');
        return dot >= 0 && dot + 1 < pkg.length() ? pkg.substring(dot + 1) : pkg;
    }

    /**
     * Streamed install via stdin (-S size), keeping app data (-r), never allowing downgrade (no -d).
     */
    public static ExecResult installApk(File apkFile) {
        long size = apkFile.length();
        ExecResult r = execWithFileStdin(120, apkFile,
                "/system/bin/pm", "install", "-r", "--user", "0", "-S", Long.toString(size));
        if (r.code == 0 && r.stdout.contains("Success")) {
            return r;
        }
        // Fallback: direct path install from /data/local/tmp
        return exec(120, "/system/bin/pm", "install", "-r", "--user", "0", apkFile.getAbsolutePath());
    }

    private static String shQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    public static void postNotification(String tag, String title, String text) {
        try {
            String suBin = resolveBin("su", "/system/bin/su", "/data/adb/ksu/bin/su", "/vendor/bin/su");
            String cmdPlain = "/system/bin/cmd notification post"
                    + " -t " + shQuote(title)
                    + " -S bigtext"
                    + " " + shQuote(tag) + " " + shQuote(text);
            // Android 13-17 requires com.android.shell (UID 2000) to enqueue shell_cmd notifications
            ExecResult r = exec(10, suBin, "2000", "-c", cmdPlain);
            if (r.code != 0) {
                Store.log("WARN postNotification failed rc=" + r.code + " err=" + r.stderr.trim());
            }
        } catch (Exception e) {
            Store.log("WARN postNotification failed: " + e.getMessage());
        }
    }
}

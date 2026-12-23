package lspupdater;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Interfaces with Android system tools (pm, dumpsys, cmd notification, curl, getprop)
 * and reads LSPosed's SQLite configuration database directly in read-only mode (no lspctl dependency).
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

    private static final String[] LSPD_DB_CANDIDATES = {
            "/data/adb/lspd/config/modules_config.db",
            "/data/misc/lspd/config/modules_config.db"
    };

    private static final class DbModuleRecord {
        boolean enabled;
        final Set<String> scopes = new LinkedHashSet<>();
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
        if (apkMap.isEmpty()) {
            throw new RuntimeException("pm list packages returned 0 packages");
        }

        Map<String, DbModuleRecord> dbRecords = readLspDatabase();
        List<String[]> rawEntries = new ArrayList<>();
        Map<String, DbModuleRecord> effectiveMeta = new HashMap<>();

        if (dbRecords != null) {
            List<String> sortedPkgs = new ArrayList<>(dbRecords.keySet());
            Collections.sort(sortedPkgs);
            for (String pkg : sortedPkgs) {
                String apkPath = apkMap.get(pkg);
                if (apkPath == null || !new File(apkPath).exists()) {
                    continue;
                }
                rawEntries.add(new String[]{pkg, apkPath});
                effectiveMeta.put(pkg, dbRecords.get(pkg));
            }
        } else {
            Store.log("WARN LSPosed modules_config.db unavailable; falling back to APK manifest scan");
            List<String[]> thirdParty = new ArrayList<>();
            for (Map.Entry<String, String> e : apkMap.entrySet()) {
                String path = e.getValue();
                if (path != null && path.startsWith("/data/app/") && new File(path).exists()) {
                    thirdParty.add(new String[]{e.getKey(), path});
                }
            }
            ExecutorService scanPool = Executors.newFixedThreadPool(8);
            List<Future<String[]>> scanFutures = new ArrayList<>();
            for (String[] item : thirdParty) {
                scanFutures.add(scanPool.submit(() -> ApkInspector.isXposedModule(item[1]) ? item : null));
            }
            List<String[]> found = new ArrayList<>();
            for (Future<String[]> f : scanFutures) {
                try {
                    String[] hit = f.get();
                    if (hit != null) found.add(hit);
                } catch (Exception ignored) {}
            }
            scanPool.shutdown();
            Collections.sort(found, (a, b) -> a[0].compareTo(b[0]));
            for (String[] item : found) {
                rawEntries.add(item);
                DbModuleRecord rec = new DbModuleRecord();
                rec.enabled = true;
                effectiveMeta.put(item[0], rec);
            }
        }

        Map<String, InstalledModule> byPkg = new LinkedHashMap<>();
        if (!rawEntries.isEmpty()) {
            ExecutorService pool = Executors.newFixedThreadPool(8);
            List<Future<InstalledModule>> futures = new ArrayList<>();
            for (String[] e : rawEntries) {
                futures.add(pool.submit(() -> {
                    String pkg = e[0];
                    String apkPath = e[1];
                    DbModuleRecord meta = effectiveMeta.get(pkg);
                    InstalledModule m = new InstalledModule();
                    m.packageName = pkg;
                    m.enabled = meta != null && meta.enabled;
                    m.apkPath = apkPath;
                    if (meta != null) {
                        for (String target : meta.scopes) {
                            m.scopes.add(target);
                            if ("system".equals(target) || "android".equals(target)) {
                                m.hasSystemScope = true;
                            }
                        }
                    }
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

    /**
     * Copies LSPosed's modules_config.db (along with -wal/-shm) to an isolated temp directory
     * and reads modules, enabled states, and scopes in read-only mode.
     * Supports both LSPosed v2/IT schema (modules_state table) and classic LSPosed/JingMatrix schema (mid + enabled in modules).
     */
    private static Map<String, DbModuleRecord> readLspDatabase() {
        File srcDb = null;
        for (String path : LSPD_DB_CANDIDATES) {
            File f = new File(path);
            if (f.exists() && f.isFile() && f.length() > 0) {
                srcDb = f;
                break;
            }
        }
        if (srcDb == null) return null;

        File tmpDir = new File("/data/local/tmp/lsp_updater_db_" + System.currentTimeMillis() + "_" + Thread.currentThread().getId());
        if (!tmpDir.mkdirs()) return null;

        SQLiteDatabase db = null;
        try {
            File dstDb = new File(tmpDir, "modules_config.db");
            copyFileBytes(srcDb, dstDb);
            File srcWal = new File(srcDb.getAbsolutePath() + "-wal");
            if (srcWal.exists() && srcWal.isFile()) {
                copyFileBytes(srcWal, new File(tmpDir, "modules_config.db-wal"));
            }
            File srcShm = new File(srcDb.getAbsolutePath() + "-shm");
            if (srcShm.exists() && srcShm.isFile()) {
                copyFileBytes(srcShm, new File(tmpDir, "modules_config.db-shm"));
            }

            db = SQLiteDatabase.openDatabase(dstDb.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);

            Set<String> tables = new HashSet<>();
            try (Cursor c = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null)) {
                while (c.moveToNext()) {
                    tables.add(c.getString(0));
                }
            }
            if (!tables.contains("modules")) {
                return null;
            }

            Map<String, DbModuleRecord> records = new LinkedHashMap<>();

            if (tables.contains("modules_state")) {
                // Schema V2 (LSPosed-IT / v2.x): modules(module_pkg_name), modules_state(module_pkg_name, user_id, enabled), scope(module_pkg_name, app_pkg_name, user_id)
                try (Cursor c = db.rawQuery("SELECT module_pkg_name FROM modules", null)) {
                    while (c.moveToNext()) {
                        String pkg = c.getString(0);
                        if (pkg != null && !pkg.isEmpty()) {
                            records.put(pkg, new DbModuleRecord());
                        }
                    }
                }
                try (Cursor c = db.rawQuery("SELECT module_pkg_name, enabled FROM modules_state WHERE user_id = 0", null)) {
                    while (c.moveToNext()) {
                        String pkg = c.getString(0);
                        DbModuleRecord rec = records.get(pkg);
                        if (rec != null) {
                            rec.enabled = c.getInt(1) != 0;
                        }
                    }
                }
                if (tables.contains("scope")) {
                    try (Cursor c = db.rawQuery("SELECT module_pkg_name, app_pkg_name FROM scope WHERE user_id = 0", null)) {
                        while (c.moveToNext()) {
                            String pkg = c.getString(0);
                            String app = c.getString(1);
                            DbModuleRecord rec = records.get(pkg);
                            if (rec != null && app != null && !app.isEmpty()) {
                                rec.scopes.add(app);
                            }
                        }
                    }
                }
            } else {
                // Schema V1 (Classic LSPosed / JingMatrix): modules(mid, module_pkg_name, apk_path, enabled), scope(mid, app_pkg_name, user_id)
                Set<String> modCols = new HashSet<>();
                try (Cursor c = db.rawQuery("PRAGMA table_info(modules)", null)) {
                    while (c.moveToNext()) {
                        modCols.add(c.getString(1));
                    }
                }
                boolean hasEnabled = modCols.contains("enabled");
                boolean hasMid = modCols.contains("mid");
                String sql = hasEnabled
                        ? "SELECT module_pkg_name, enabled FROM modules"
                        : "SELECT module_pkg_name, 0 FROM modules";
                try (Cursor c = db.rawQuery(sql, null)) {
                    while (c.moveToNext()) {
                        String pkg = c.getString(0);
                        if (pkg != null && !pkg.isEmpty()) {
                            DbModuleRecord rec = new DbModuleRecord();
                            rec.enabled = c.getInt(1) != 0;
                            records.put(pkg, rec);
                        }
                    }
                }
                if (tables.contains("scope")) {
                    String scopeSql = hasMid
                            ? "SELECT m.module_pkg_name, s.app_pkg_name FROM scope s JOIN modules m ON s.mid = m.mid WHERE s.user_id = 0"
                            : "SELECT module_pkg_name, app_pkg_name FROM scope WHERE user_id = 0";
                    try (Cursor c = db.rawQuery(scopeSql, null)) {
                        while (c.moveToNext()) {
                            String pkg = c.getString(0);
                            String app = c.getString(1);
                            DbModuleRecord rec = records.get(pkg);
                            if (rec != null && app != null && !app.isEmpty()) {
                                rec.scopes.add(app);
                            }
                        }
                    }
                }
            }

            return records;
        } catch (Throwable t) {
            Store.log("WARN readLspDatabase failed: " + t.getMessage());
            return null;
        } finally {
            if (db != null) {
                try { db.close(); } catch (Exception ignored) {}
            }
            deleteRecursive(tmpDir);
        }
    }

    private static void copyFileBytes(File src, File dst) throws IOException {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        f.delete();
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

package lspupdater;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Persistent storage manager under /data/adb/lsp_updater/.
 * Keeps user config, scan state, update history, and rotating logs safely outside module directory.
 */
public final class Store {

    public static final String DATA_DIR = "/data/adb/lsp_updater";
    public static final String CONFIG_FILE = DATA_DIR + "/config.json";
    public static final String STATE_FILE = DATA_DIR + "/state.json";
    public static final String HISTORY_FILE = DATA_DIR + "/history.json";
    public static final String LOG_FILE = DATA_DIR + "/updater.log";
    public static final String LOCK_FILE = DATA_DIR + "/.run.lock";

    public static void ensureDirs() {
        new File(DATA_DIR).mkdirs();
    }

    public static final class RunLock implements AutoCloseable {
        private final RandomAccessFile raf;
        private final FileChannel ch;
        private final FileLock lock;

        private RunLock(RandomAccessFile raf, FileChannel ch, FileLock lock) {
            this.raf = raf;
            this.ch = ch;
            this.lock = lock;
        }

        public static RunLock tryAcquire() {
            ensureDirs();
            try {
                RandomAccessFile raf = new RandomAccessFile(LOCK_FILE, "rw");
                FileChannel ch = raf.getChannel();
                FileLock lock = ch.tryLock();
                if (lock == null) {
                    ch.close();
                    raf.close();
                    return null;
                }
                return new RunLock(raf, ch, lock);
            } catch (Exception e) {
                return null;
            }
        }

        @Override
        public void close() {
            try { if (lock != null) lock.release(); } catch (Exception ignored) {}
            try { if (ch != null) ch.close(); } catch (Exception ignored) {}
            try { if (raf != null) raf.close(); } catch (Exception ignored) {}
        }
    }

    public static JSONObject defaultConfig() {
        JSONObject cfg = new JSONObject();
        try {
            cfg.put("auto_update", true);
            cfg.put("auto_update_system_scope", true);
            cfg.put("enabled_only", true);
            cfg.put("wifi_only", false);
            cfg.put("interval_hours", 6);
            cfg.put("allow_prerelease", false);
            cfg.put("verify_signature", true);
            cfg.put("notify_on_update", true);
            cfg.put("notify_on_available", false);
            cfg.put("github_proxy", "");

            JSONArray pinned = new JSONArray();
            cfg.put("pinned", pinned);

            JSONObject sources = new JSONObject();
            cfg.put("custom_sources", sources);
        } catch (Exception ignored) {}
        return cfg;
    }

    public static JSONObject loadConfig() {
        ensureDirs();
        JSONObject def = defaultConfig();
        String raw = readText(CONFIG_FILE);
        if (raw == null || raw.trim().isEmpty()) {
            saveConfig(def);
            return def;
        }
        try {
            JSONObject obj = new JSONObject(raw);
            // Fill any missing defaults forward-compatibly
            JSONArray names = def.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    String k = names.getString(i);
                    if (!obj.has(k)) {
                        obj.put(k, def.get(k));
                    }
                }
            }
            return obj;
        } catch (Exception e) {
            log("WARN config.json corrupt, recreating defaults: " + e.getMessage());
            saveConfig(def);
            return def;
        }
    }

    public static void saveConfig(JSONObject cfg) {
        ensureDirs();
        try {
            writeTextAtomic(CONFIG_FILE, cfg.toString(2) + "\n");
        } catch (Exception e) {
            log("ERROR saveConfig failed: " + e.getMessage());
        }
    }

    public static JSONObject loadState() {
        ensureDirs();
        String raw = readText(STATE_FILE);
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                return new JSONObject(raw);
            } catch (Exception ignored) {}
        }
        JSONObject empty = new JSONObject();
        try {
            empty.put("last_check_ts", 0L);
            empty.put("last_auto_ts", 0L);
            empty.put("last_error", "");
            empty.put("pending_reboot_sys_pid", "");
            empty.put("pending_reboot_modules", new JSONArray());
            empty.put("modules", new JSONArray());
            empty.put("tag_vc_cache", new JSONObject());
        } catch (Exception ignored) {}
        return empty;
    }

    public static void saveState(JSONObject state) {
        ensureDirs();
        try {
            writeTextAtomic(STATE_FILE, state.toString(2) + "\n");
        } catch (Exception e) {
            log("ERROR saveState failed: " + e.getMessage());
        }
    }

    public static JSONArray loadHistory() {
        ensureDirs();
        String raw = readText(HISTORY_FILE);
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                return new JSONArray(raw);
            } catch (Exception ignored) {}
        }
        return new JSONArray();
    }

    public static void appendHistory(JSONObject entry) {
        ensureDirs();
        JSONArray arr = loadHistory();
        JSONArray next = new JSONArray();
        next.put(entry);
        int limit = Math.min(arr.length(), 149);
        for (int i = 0; i < limit; i++) {
            next.put(arr.opt(i));
        }
        try {
            writeTextAtomic(HISTORY_FILE, next.toString(2) + "\n");
        } catch (Exception e) {
            log("ERROR appendHistory failed: " + e.getMessage());
        }
    }

    public static synchronized void log(String message) {
        ensureDirs();
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        String line = "[" + ts + "] " + message + "\n";
        try {
            File f = new File(LOG_FILE);
            if (f.exists() && f.length() > 262144) { // rotate > 256 KB
                String old = readText(LOG_FILE);
                if (old != null) {
                    String[] lines = old.split("\n");
                    StringBuilder kept = new StringBuilder();
                    int start = Math.max(0, lines.length - 400);
                    for (int i = start; i < lines.length; i++) {
                        kept.append(lines[i]).append('\n');
                    }
                    writeTextAtomic(LOG_FILE, kept.toString());
                }
            }
            try (FileOutputStream fos = new FileOutputStream(LOG_FILE, true)) {
                fos.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}
    }

    public static String readLogs(int tailLines) {
        String raw = readText(LOG_FILE);
        if (raw == null || raw.isEmpty()) return "";
        String[] lines = raw.split("\n");
        int start = Math.max(0, lines.length - tailLines);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < lines.length; i++) {
            sb.append(lines[i]).append('\n');
        }
        return sb.toString();
    }

    public static void clearLogs() {
        ensureDirs();
        try {
            writeTextAtomic(LOG_FILE, "");
        } catch (Exception ignored) {}
    }

    public static String readText(String path) {
        File f = new File(path);
        if (!f.exists()) return null;
        try (FileInputStream fis = new FileInputStream(f);
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = fis.read(buf)) != -1) {
                out.write(buf, 0, n);
                total += n;
                if (total >= 4 * 1024 * 1024) break;
            }
            return out.toString("UTF-8");
        } catch (IOException e) {
            return null;
        }
    }

    public static void writeTextAtomic(String path, String content) throws IOException {
        File target = new File(path);
        File tmp = new File(path + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
            }
            tmp.delete();
        }
    }
}

package lspupdater;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-GitHub-API-rate-limit release resolver and APK downloader.
 * Supports:
 *  - Default auto-discovery: Xposed-Modules-Repo/<packageName>
 *  - Custom GitHub repo: github:<owner>/<repo> (optional #<tagPrefix> filter)
 *  - Custom CodeFloe/Forgejo repo: codefloe:<owner>/<repo>
 */
public final class RepoClient {

    public static final class ReleaseInfo {
        public String source = "";
        public String status = "NOT_FOUND"; // FOUND, NOT_FOUND, NO_RELEASE, ERROR
        public String error = "";
        public String tag = "";
        public long remoteVersionCode = -1;
        public String remoteVersionName = "";
        public String publishedAt = "";
        public String releaseUrl = "";
        public List<String> apkUrls = new ArrayList<>();
    }

    private static final Pattern TAG_VC_VN = Pattern.compile("^(\\d+)-(.+)$");
    private static final Pattern ATOM_ENTRY = Pattern.compile("<entry>(.*?)</entry>", Pattern.DOTALL);
    private static final Pattern ATOM_TAG = Pattern.compile("/releases/tag/([^\"]+)");
    private static final Pattern ATOM_UPDATED = Pattern.compile("<updated>([^<]+)</updated>");
    private static final Pattern EXPANDED_APK = Pattern.compile("href=\"(/[^\"\\s]+/releases/download/[^\"\\s]+\\.apk)\"", Pattern.CASE_INSENSITIVE);

    public static ReleaseInfo fetchLatest(String pkg, String customSource, boolean allowPrerelease, String githubProxy) {
        String spec = (customSource == null || customSource.trim().isEmpty() || "auto".equalsIgnoreCase(customSource.trim()))
                ? ("github:Xposed-Modules-Repo/" + pkg)
                : customSource.trim();

        if (spec.startsWith("codefloe:")) {
            return fetchCodeFloe(spec.substring("codefloe:".length()), allowPrerelease);
        }
        if (spec.startsWith("github:")) {
            spec = spec.substring("github:".length());
        } else if (spec.startsWith("https://github.com/")) {
            spec = spec.substring("https://github.com/".length());
            if (spec.endsWith("/")) spec = spec.substring(0, spec.length() - 1);
        }

        String tagPrefix = "";
        int hash = spec.indexOf('#');
        if (hash > 0) {
            tagPrefix = spec.substring(hash + 1).trim();
            spec = spec.substring(0, hash).trim();
        }
        return fetchGitHub(pkg, spec, tagPrefix, allowPrerelease, githubProxy);
    }

    private static ReleaseInfo fetchGitHub(String pkg, String ownerRepo, String tagPrefix,
                                           boolean allowPrerelease, String githubProxy) {
        ReleaseInfo info = new ReleaseInfo();
        info.source = "github:" + ownerRepo + (tagPrefix.isEmpty() ? "" : "#" + tagPrefix);
        String baseUrl = "https://github.com/" + ownerRepo;

        try {
            String tag = null;
            String published = "";

            if (tagPrefix.isEmpty() && !allowPrerelease) {
                String latestUrl = applyProxy(baseUrl + "/releases/latest", githubProxy);
                SystemBridge.ExecResult r = SystemBridge.exec(20,
                        SystemBridge.curlPath(), "-sI",
                        "-A", "Mozilla/5.0 (Linux; Android 17)",
                        "--connect-timeout", "10", "--max-time", "18",
                        "-o", "/dev/null",
                        "-w", "%{http_code}\n%{redirect_url}",
                        latestUrl);
                if (r.code != 0) {
                    info.status = "ERROR";
                    info.error = "curl failed (" + r.code + "): " + firstLine(r.stderr);
                    return info;
                }
                String[] lines = r.stdout.trim().split("\n");
                int httpCode = 0;
                try { httpCode = Integer.parseInt(lines[0].trim()); } catch (Exception ignored) {}
                String redirect = lines.length > 1 ? lines[1].trim() : "";

                if (httpCode == 404) {
                    info.status = "NOT_FOUND";
                    return info;
                }
                if (httpCode == 302 || httpCode == 301) {
                    int idx = redirect.indexOf("/releases/tag/");
                    if (idx >= 0) {
                        tag = redirect.substring(idx + "/releases/tag/".length());
                        int q = tag.indexOf('?');
                        if (q >= 0) tag = tag.substring(0, q);
                    } else if (redirect.endsWith("/releases")) {
                        // Repo exists but has no non-prerelease latest release; inspect releases.atom
                        String[] atomRes = fetchLatestFromAtom(baseUrl, tagPrefix, githubProxy);
                        if (atomRes == null) {
                            info.status = "NO_RELEASE";
                            return info;
                        }
                        tag = atomRes[0];
                        published = atomRes[1];
                    }
                } else if (httpCode >= 400 || httpCode == 0) {
                    info.status = "ERROR";
                    info.error = "HTTP " + httpCode;
                    return info;
                }
            } else {
                String[] atomRes = fetchLatestFromAtom(baseUrl, tagPrefix, githubProxy);
                if (atomRes == null) {
                    // Check if repo exists at all
                    SystemBridge.ExecResult chk = SystemBridge.exec(15,
                            SystemBridge.curlPath(), "-sI", "-o", "/dev/null", "-w", "%{http_code}",
                            "--connect-timeout", "8", "--max-time", "14",
                            applyProxy(baseUrl, githubProxy));
                    info.status = "404".equals(chk.stdout.trim()) ? "NOT_FOUND" : "NO_RELEASE";
                    return info;
                }
                tag = atomRes[0];
                published = atomRes[1];
            }

            if (tag == null || tag.isEmpty()) {
                info.status = "NO_RELEASE";
                return info;
            }

            info.status = "FOUND";
            info.tag = urlDecode(tag);
            info.publishedAt = published;
            info.releaseUrl = baseUrl + "/releases/tag/" + tag;
            parseVersionFromTag(info);
            return info;
        } catch (Exception e) {
            info.status = "ERROR";
            info.error = e.getMessage();
            return info;
        }
    }

    /**
     * Fetches APK download URLs for a resolved release tag on demand (only when updating).
     */
    public static List<String> fetchGitHubReleaseApks(String pkg, String sourceSpec, String tag, String githubProxy) {
        if (sourceSpec.startsWith("codefloe:")) {
            ReleaseInfo cf = fetchCodeFloe(sourceSpec.substring("codefloe:".length()), true);
            return scoreAndSortApks(pkg, cf.apkUrls);
        }
        String ownerRepo = sourceSpec;
        if (ownerRepo.startsWith("github:")) ownerRepo = ownerRepo.substring("github:".length());
        int hash = ownerRepo.indexOf('#');
        if (hash > 0) ownerRepo = ownerRepo.substring(0, hash);

        List<String> urls = new ArrayList<>();
        try {
            String encTag = URLEncoder.encode(tag, "UTF-8").replace("+", "%20");
            String expandedUrl = applyProxy("https://github.com/" + ownerRepo + "/releases/expanded_assets/" + encTag, githubProxy);
            SystemBridge.ExecResult r = SystemBridge.exec(25,
                    SystemBridge.curlPath(), "-sSL",
                    "-A", "Mozilla/5.0 (Linux; Android 17)",
                    "--connect-timeout", "10", "--max-time", "22",
                    expandedUrl);
            if (r.code == 0 && !r.stdout.isEmpty()) {
                Set<String> dedup = new LinkedHashSet<>();
                Matcher m = EXPANDED_APK.matcher(r.stdout);
                while (m.find()) {
                    String rel = m.group(1);
                    dedup.add("https://github.com" + rel);
                }
                urls.addAll(dedup);
            }

            // Fallback to GitHub REST API if HTML layout ever changed
            if (urls.isEmpty()) {
                String apiUrl = "https://api.github.com/repos/" + ownerRepo + "/releases/tags/" + encTag;
                SystemBridge.ExecResult r2 = SystemBridge.exec(20,
                        SystemBridge.curlPath(), "-sSL",
                        "-A", "LSPUpdater/1.0",
                        "--connect-timeout", "10", "--max-time", "18",
                        apiUrl);
                if (r2.code == 0 && r2.stdout.trim().startsWith("{")) {
                    JSONObject obj = new JSONObject(r2.stdout);
                    JSONArray assets = obj.optJSONArray("assets");
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject a = assets.optJSONObject(i);
                            if (a == null) continue;
                            String name = a.optString("name", "");
                            String dl = a.optString("browser_download_url", "");
                            if (name.toLowerCase(Locale.US).endsWith(".apk") && !dl.isEmpty()) {
                                urls.add(dl);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            Store.log("WARN fetchGitHubReleaseApks(" + pkg + ") error: " + e.getMessage());
        }
        return scoreAndSortApks(pkg, urls);
    }

    private static String[] fetchLatestFromAtom(String baseUrl, String tagPrefix, String githubProxy) {
        String atomUrl = applyProxy(baseUrl + "/releases.atom", githubProxy);
        SystemBridge.ExecResult r = SystemBridge.exec(20,
                SystemBridge.curlPath(), "-sSL",
                "-A", "Mozilla/5.0 (Linux; Android 17)",
                "--connect-timeout", "10", "--max-time", "18",
                atomUrl);
        if (r.code != 0 || r.stdout.isEmpty() || !r.stdout.contains("<entry>")) {
            return null;
        }
        Matcher em = ATOM_ENTRY.matcher(r.stdout);
        while (em.find()) {
            String entry = em.group(1);
            Matcher tm = ATOM_TAG.matcher(entry);
            if (!tm.find()) continue;
            String rawTag = tm.group(1);
            String decTag = urlDecode(rawTag);
            if (!tagPrefix.isEmpty() && !decTag.startsWith(tagPrefix)) {
                continue;
            }
            String updated = "";
            Matcher um = ATOM_UPDATED.matcher(entry);
            if (um.find()) {
                updated = um.group(1);
                if (updated.length() >= 10) updated = updated.substring(0, 10);
            }
            return new String[]{rawTag, updated};
        }
        return null;
    }

    private static ReleaseInfo fetchCodeFloe(String ownerRepo, boolean allowPrerelease) {
        ReleaseInfo info = new ReleaseInfo();
        info.source = "codefloe:" + ownerRepo;
        try {
            String apiUrl = "https://codefloe.com/api/v1/repos/" + ownerRepo + "/releases?limit=5";
            SystemBridge.ExecResult r = SystemBridge.exec(20,
                    SystemBridge.curlPath(), "-sSL",
                    "-A", "LSPUpdater/1.0",
                    "--connect-timeout", "10", "--max-time", "18",
                    apiUrl);
            if (r.code != 0) {
                info.status = "ERROR";
                info.error = "curl failed (" + r.code + ")";
                return info;
            }
            String body = r.stdout.trim();
            if (!body.startsWith("[")) {
                info.status = "NOT_FOUND";
                return info;
            }
            JSONArray arr = new JSONArray(body);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject rel = arr.optJSONObject(i);
                if (rel == null) continue;
                if (rel.optBoolean("draft", false)) continue;
                if (!allowPrerelease && rel.optBoolean("prerelease", false)) continue;
                info.status = "FOUND";
                info.tag = rel.optString("tag_name", "");
                String pub = rel.optString("published_at", "");
                info.publishedAt = pub.length() >= 10 ? pub.substring(0, 10) : pub;
                info.releaseUrl = rel.optString("html_url", "https://codefloe.com/" + ownerRepo + "/releases");
                parseVersionFromTag(info);
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int j = 0; j < assets.length(); j++) {
                        JSONObject a = assets.optJSONObject(j);
                        if (a == null) continue;
                        String name = a.optString("name", "");
                        String dl = a.optString("browser_download_url", "");
                        if (name.toLowerCase(Locale.US).endsWith(".apk") && !dl.isEmpty()) {
                            info.apkUrls.add(dl);
                        }
                    }
                }
                return info;
            }
            info.status = "NO_RELEASE";
            return info;
        } catch (Exception e) {
            info.status = "ERROR";
            info.error = e.getMessage();
            return info;
        }
    }

    public static boolean downloadFile(String url, File dest, String githubProxy) {
        if (dest.getParentFile() != null) dest.getParentFile().mkdirs();
        String finalUrl = applyProxy(url, githubProxy);
        for (int attempt = 1; attempt <= 2; attempt++) {
            if (dest.exists()) dest.delete();
            SystemBridge.ExecResult r = SystemBridge.exec(180,
                    SystemBridge.curlPath(), "-sSL", "--fail",
                    "--retry", "2", "--retry-delay", "2",
                    "--speed-time", "25", "--speed-limit", "2048",
                    "-A", "Mozilla/5.0 (Linux; Android 17)",
                    "--connect-timeout", "15", "--max-time", "160",
                    "-o", dest.getAbsolutePath(),
                    finalUrl);
            if (r.code == 0 && dest.exists() && dest.length() > 4096) {
                return true;
            }
            Store.log("WARN downloadFile attempt " + attempt + " failed (rc=" + r.code + ") " + url
                    + (r.stderr != null && !r.stderr.trim().isEmpty() ? " err=" + firstLine(r.stderr) : ""));
            if (attempt < 2) {
                try { Thread.sleep(3000); } catch (InterruptedException ignored) { break; }
            }
        }
        return false;
    }

    private static void parseVersionFromTag(ReleaseInfo info) {
        if (info.tag == null) return;
        Matcher m = TAG_VC_VN.matcher(info.tag);
        if (m.matches()) {
            try {
                info.remoteVersionCode = Long.parseLong(m.group(1));
                info.remoteVersionName = m.group(2);
                return;
            } catch (Exception ignored) {}
        }
        info.remoteVersionCode = -1;
        info.remoteVersionName = info.tag;
    }

    public static String normalizeVersion(String s) {
        if (s == null) return "";
        String t = s.trim().toLowerCase(Locale.US);
        // strip common prefixes like "xposed-", "v", "release-"
        t = t.replaceFirst("^(xposed|release|lsp|ver)[-_.]*", "");
        t = t.replaceFirst("^v(?=[0-9])", "");
        return t;
    }

    private static List<String> scoreAndSortApks(String pkg, List<String> urls) {
        List<String> sorted = new ArrayList<>(urls);
        final boolean wantManager = pkg.toLowerCase(Locale.US).contains("manager");
        Collections.sort(sorted, Comparator.comparingInt((String u) -> -apkScore(u, wantManager)));
        // If at least one normal module APK exists, drop nonroot/embedded/official/lspatch bundled host APKs
        boolean hasCleanCandidate = false;
        for (String u : sorted) {
            if (apkScore(u, wantManager) > -100) {
                hasCleanCandidate = true;
                break;
            }
        }
        if (hasCleanCandidate) {
            List<String> filtered = new ArrayList<>();
            for (String u : sorted) {
                if (apkScore(u, wantManager) > -100) {
                    filtered.add(u);
                }
            }
            return filtered;
        }
        return sorted;
    }

    private static int apkScore(String url, boolean wantManager) {
        String name = url.substring(url.lastIndexOf('/') + 1).toLowerCase(Locale.US);
        int score = 0;
        if (name.contains("arm64") || name.contains("aarch64")) score += 40;
        if (name.contains("universal") || name.contains("all")) score += 30;
        if (name.contains("release")) score += 15;
        if (name.contains("lsp") || name.contains("xposed")) score += 10;
        if (name.contains("debug")) score -= 60;
        if (name.contains("nonroot") || name.contains("embedded") || name.contains("official") || name.contains("lspatch")) score -= 120;
        if (name.contains("armeabi") || name.contains("armv7") || name.contains("x86") || name.contains("mips")) score -= 50;
        if (!wantManager && (name.contains("manager") || name.contains("zygisk"))) score -= 35;
        if (name.contains("foss") || name.contains("play")) score += 5;
        return score;
    }

    private static String applyProxy(String url, String proxy) {
        if (proxy == null || proxy.trim().isEmpty()) return url;
        String p = proxy.trim();
        if (!url.startsWith("https://github.com/")) return url;
        if (!p.endsWith("/")) p += "/";
        return p + url;
    }

    private static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        String t = s.trim();
        int nl = t.indexOf('\n');
        return nl >= 0 ? t.substring(0, nl) : t;
    }
}

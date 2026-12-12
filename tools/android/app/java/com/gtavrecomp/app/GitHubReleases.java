package com.gtavrecomp.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads a public repository's GitHub releases (no account or token: the public API allows 60
 * requests an hour per network address) and downloads release assets. Used by the app updater and
 * the driver downloader. Call from a background thread.
 */
final class GitHubReleases {
    static final class Asset {
        final String name;
        final long size;
        final String url;

        Asset(String name, long size, String url) {
            this.name = name;
            this.size = size;
            this.url = url;
        }
    }

    static final class Release {
        final String tag;
        final String name;
        final String notes;
        final boolean prerelease;
        final List<Asset> assets = new ArrayList<>();

        Release(String tag, String name, String notes, boolean prerelease) {
            this.tag = tag;
            this.name = name;
            this.notes = notes;
            this.prerelease = prerelease;
        }
    }

    interface Progress {
        void onProgress(long done, long total);
    }

    private GitHubReleases() {}

    /** The newest releases first (drafts never appear without a token). */
    static List<Release> list(String repo, boolean includePrereleases, int max) throws Exception {
        if (!repo.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))
            throw new Exception("Not a GitHub repository name (owner/name): " + repo);
        String json = get("https://api.github.com/repos/" + repo + "/releases?per_page=" + Math.min(Math.max(max, 1), 30));
        JSONArray arr = new JSONArray(json);
        List<Release> out = new ArrayList<>();
        for (int i = 0; i < arr.length() && out.size() < max; i++) {
            JSONObject o = arr.getJSONObject(i);
            if (o.optBoolean("draft")) continue;
            boolean pre = o.optBoolean("prerelease");
            if (pre && !includePrereleases) continue;
            Release r = new Release(o.optString("tag_name"), o.optString("name"), o.optString("body"), pre);
            JSONArray assets = o.optJSONArray("assets");
            if (assets != null) {
                for (int j = 0; j < assets.length(); j++) {
                    JSONObject a = assets.getJSONObject(j);
                    r.assets.add(new Asset(a.optString("name"), a.optLong("size"), a.optString("browser_download_url")));
                }
            }
            out.add(r);
        }
        return out;
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "gtav-recomp-android");
        c.setRequestProperty("Accept", "application/vnd.github+json");
        return c;
    }

    static String get(String url) throws Exception {
        HttpURLConnection c = open(url);
        try {
            int code = c.getResponseCode();
            if (code == 403 || code == 429) throw new Exception("GitHub's rate limit was reached: try again in an hour.");
            if (code == 404) throw new Exception("Not found on GitHub: " + url);
            if (code != 200) throw new Exception("GitHub answered " + code + " for " + url);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                for (int n; (n = in.read(buf)) > 0;) b.write(buf, 0, n);
                return b.toString("UTF-8");
            }
        } finally {
            c.disconnect();
        }
    }

    /** Downloads `url` to `out` (replaced only when complete). */
    static void download(String url, File out, Progress progress, AtomicBoolean cancelled) throws Exception {
        File part = new File(out.getPath() + ".part");
        HttpURLConnection c = open(url);
        c.setRequestProperty("Accept", "application/octet-stream");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("Download failed (" + code + ")");
            long total = c.getContentLengthLong();
            long done = 0;
            try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(part)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0;) {
                    if (cancelled != null && cancelled.get()) throw new Exception("Cancelled.");
                    o.write(buf, 0, n);
                    done += n;
                    if (progress != null) progress.onProgress(done, total);
                }
            }
            if (total > 0 && done != total) throw new Exception("The download was cut off.");
            out.delete();
            if (!part.renameTo(out)) throw new Exception("Could not save " + out);
        } finally {
            c.disconnect();
            part.delete();
        }
    }

    /**
     * Compares version strings by their numbers ("v0.5.1" > "0.5.0-fork.3" > "0.5.0"): the digit
     * groups in order, a longer list winning when one is a prefix of the other.
     */
    static int compareVersions(String a, String b) {
        String[] x = a.replaceAll("[^0-9]+", " ").trim().split(" ");
        String[] y = b.replaceAll("[^0-9]+", " ").trim().split(" ");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = i < x.length ? number(x[i]) : -1;
            long q = i < y.length ? number(y[i]) : -1;
            if (p != q) return Long.compare(p, q);
        }
        return 0;
    }

    private static long number(String digits) {
        if (digits.isEmpty()) return -1;
        return digits.length() > 18 ? Long.MAX_VALUE : Long.parseLong(digits);
    }
}

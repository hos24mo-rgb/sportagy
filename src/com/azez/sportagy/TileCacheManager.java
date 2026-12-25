package com.azez.sportagy;

import android.content.Context;
import android.webkit.WebResourceResponse;

import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local disk cache for OpenStreetMap raster tiles.
 * Intercepts https://tile.openstreetmap.org/{z}/{x}/{y}.png inside WebView so
 * previously viewed or prefetched tiles load instantaneously offline.
 */
public class TileCacheManager {
    public interface ProgressCallback {
        void onProgress(int done, int total, int failed);
    }

    private static final String USER_AGENT = "Sportagy/9.0 (Android Car Dashboard; OSM offline cache)";
    private static final long MAX_CACHE_BYTES = 100L * 1024L * 1024L; // 100 MB
    private static final long MAX_TILE_AGE_MS = 30L * 24L * 60L * 60L * 1000L; // 30 days
    private static final int MAX_PREFETCH_TILES = 120;
    private static final Pattern TILE_URL_PATTERN = Pattern.compile(
            "^https://tile\\.openstreetmap\\.org/(\\d{1,2})/(\\d+)/(\\d+)\\.png$");

    private final File cacheRoot;
    private final ExecutorService prefetchPool = Executors.newSingleThreadExecutor();
    private volatile boolean cancelPrefetch = false;

    public TileCacheManager(Context context) {
        this.cacheRoot = new File(context.getCacheDir(), "osm_tiles");
        if (!cacheRoot.exists()) {
            //noinspection ResultOfMethodCallIgnored
            cacheRoot.mkdirs();
        }
    }

    public boolean isTileUrl(String url) {
        return url != null && TILE_URL_PATTERN.matcher(url).matches();
    }

    private File tileFile(String z, String x, String y) {
        File dir = new File(new File(cacheRoot, z), x);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return new File(dir, y + ".png");
    }

    public WebResourceResponse interceptTile(String url) {
        Matcher m = TILE_URL_PATTERN.matcher(url);
        if (!m.matches()) return null;
        File file = tileFile(m.group(1), m.group(2), m.group(3));

        // 1. Serve fresh cached file immediately
        if (file.exists() && file.length() > 0 &&
                (System.currentTimeMillis() - file.lastModified()) < MAX_TILE_AGE_MS) {
            try {
                // Touch modified time lazily for simple LRU feel
                return new WebResourceResponse("image/png", null, new FileInputStream(file));
            } catch (Exception ignored) {
            }
        }

        // 2. Try fetching from network and saving atomically
        byte[] data = downloadTile(url);
        if (data != null && data.length > 0) {
            saveAtomically(file, data);
            pruneIfNeeded();
            try {
                return new WebResourceResponse("image/png", null, new FileInputStream(file));
            } catch (Exception ignored) {
            }
        }

        // 3. Offline fallback: serve stale cached tile if it exists
        if (file.exists() && file.length() > 0) {
            try {
                return new WebResourceResponse("image/png", null, new FileInputStream(file));
            } catch (Exception ignored) {
            }
        }

        return null;
    }

    private byte[] downloadTile(String urlStr) {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(6000);
            conn.setUseCaches(false);
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) return null;
            in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    private void saveAtomically(File target, byte[] data) {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(tmp);
            fos.write(data);
            fos.flush();
            fos.close();
            fos = null;
            if (!tmp.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
                //noinspection ResultOfMethodCallIgnored
                tmp.renameTo(target);
            }
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        } finally {
            if (fos != null) try { fos.close(); } catch (Exception ignored) {}
        }
    }

    public void prefetch(String jsonUrls, final ProgressCallback callback) {
        cancelPrefetch = false;
        final List<String> urls = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(jsonUrls);
            int limit = Math.min(arr.length(), MAX_PREFETCH_TILES);
            for (int i = 0; i < limit; i++) {
                String u = arr.optString(i, "");
                if (TILE_URL_PATTERN.matcher(u).matches()) urls.add(u);
            }
        } catch (Exception ignored) {
            if (callback != null) callback.onProgress(0, 0, 0);
            return;
        }
        final int total = urls.size();
        if (total == 0) {
            if (callback != null) callback.onProgress(0, 0, 0);
            return;
        }
        prefetchPool.execute(() -> {
            int done = 0;
            int failed = 0;
            for (String u : urls) {
                if (cancelPrefetch) break;
                Matcher m = TILE_URL_PATTERN.matcher(u);
                if (!m.matches()) {
                    failed++;
                    done++;
                    continue;
                }
                File f = tileFile(m.group(1), m.group(2), m.group(3));
                if (!f.exists() || f.length() == 0) {
                    byte[] data = downloadTile(u);
                    if (data != null && data.length > 0) {
                        saveAtomically(f, data);
                    } else {
                        failed++;
                    }
                    // Polite delay so OSM tile servers are never hammered
                    try { Thread.sleep(180); } catch (InterruptedException ignored) { break; }
                }
                done++;
                if (callback != null) callback.onProgress(done, total, failed);
            }
            pruneIfNeeded();
        });
    }

    public String getStatsJson() {
        List<File> files = new ArrayList<>();
        collectFiles(cacheRoot, files);
        long total = 0L;
        for (File f : files) total += f.length();
        return String.format(Locale.US, "{\"count\":%d,\"bytes\":%d}", files.size(), total);
    }

    public boolean clearCache() {
        cancelPrefetch = true;
        List<File> files = new ArrayList<>();
        collectFiles(cacheRoot, files);
        boolean ok = true;
        for (File f : files) {
            if (!f.delete()) ok = false;
        }
        return ok;
    }

    private void pruneIfNeeded() {
        List<File> files = new ArrayList<>();
        collectFiles(cacheRoot, files);
        long total = 0L;
        for (File f : files) total += f.length();
        if (total <= MAX_CACHE_BYTES) return;
        File[] arr = files.toArray(new File[0]);
        Arrays.sort(arr, Comparator.comparingLong(File::lastModified));
        for (File f : arr) {
            if (total <= MAX_CACHE_BYTES * 8 / 10) break;
            long len = f.length();
            if (f.delete()) total -= len;
        }
    }

    private void collectFiles(File dir, List<File> out) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) collectFiles(f, out);
            else if (f.getName().endsWith(".png")) out.add(f);
        }
    }

    public void shutdown() {
        cancelPrefetch = true;
        prefetchPool.shutdownNow();
    }
}

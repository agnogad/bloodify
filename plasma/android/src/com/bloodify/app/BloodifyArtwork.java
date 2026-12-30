package com.bloodify.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.json.JSONArray;
import org.json.JSONObject;

final class BloodifyArtwork implements AutoCloseable {
    private static final int[] FALLBACK_PALETTE = {
        0x520508, 0x62060A, 0x450407, 0x6E070C,
        0x580609, 0x4B0508, 0x68060B, 0x5C0509
    };

    private final Engine engine;
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final LruCache<String, Integer> cache = new LruCache<>(128);
    private final Map<Integer, Future<?>> pending = new ConcurrentHashMap<>();
    private volatile boolean closed;

    BloodifyArtwork(Engine engine) {
        this.engine = engine;
    }

    boolean call(int token, String module, String method, JSONArray args) {
        if (!"artwork".equals(module) || !"dominant".equals(method)) return false;
        String url = args.optString(0, "").trim();
        if (url.isEmpty()) {
            engine.reply(token, true, 200, "{\"hex\":" + 0x520508 + "}");
            return true;
        }
        Integer cached = cache.get(url);
        if (cached != null) {
            engine.reply(token, true, 200, "{\"hex\":" + cached + "}");
            return true;
        }
        Future<?> task = pool.submit(() -> {
            try {
                Integer sampled = sampleDominant(url);
                int hex = sampled != null ? sampled : fallbackColorForUrl(url);
                cache.put(url, hex);
                if (!closed && engine.active(token)) {
                    engine.reply(token, true, 200, "{\"hex\":" + hex + "}");
                }
            } catch (Exception e) {
                int hex = fallbackColorForUrl(url);
                cache.put(url, hex);
                if (!closed && engine.active(token)) {
                    engine.reply(token, true, 200, "{\"hex\":" + hex + "}");
                }
            } finally {
                pending.remove(token);
            }
        });
        if (token != 0) pending.put(token, task);
        return true;
    }

    void cancel(int token) {
        Future<?> task = pending.remove(token);
        if (task != null) task.cancel(true);
    }

    @Override public void close() {
        closed = true;
        for (Future<?> f : pending.values()) f.cancel(true);
        pending.clear();
        pool.shutdownNow();
    }

    private static Integer sampleDominant(String urlString) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlString);
            conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(4500);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36");
            if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) return null;
            Bitmap decoded;
            try (InputStream in = conn.getInputStream()) {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = 4;
                opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                decoded = BitmapFactory.decodeStream(in, null, opts);
            }
            if (decoded == null) return null;
            Bitmap small = Bitmap.createScaledBitmap(decoded, 32, 32, true);
            if (small != decoded) decoded.recycle();
            int[] pixels = new int[32 * 32];
            small.getPixels(pixels, 0, 32, 0, 0, 32, 32);
            small.recycle();

            // 5-bit quantized RGB buckets matching Youtify's ArtworkColorService
            int[] count = new int[32768];
            int[] sumR = new int[32768];
            int[] sumG = new int[32768];
            int[] sumB = new int[32768];
            int[] usedKeys = new int[1024];
            int usedLen = 0;

            for (int px : pixels) {
                int a = (px >>> 24) & 0xFF;
                if (a < 128) continue;
                int r = (px >>> 16) & 0xFF;
                int g = (px >>> 8) & 0xFF;
                int b = px & 0xFF;
                int mx = Math.max(r, Math.max(g, b));
                int mn = Math.min(r, Math.min(g, b));
                if (mx < 26 || mn > 232) continue;
                int key = ((r >> 3) << 10) | ((g >> 3) << 5) | (b >> 3);
                if (count[key] == 0) usedKeys[usedLen++] = key;
                count[key]++;
                sumR[key] += r;
                sumG[key] += g;
                sumB[key] += b;
            }

            int bestR = -1, bestG = -1, bestB = -1;
            double bestScore = -1.0;
            for (int i = 0; i < usedLen; i++) {
                int key = usedKeys[i];
                int c = count[key];
                int ar = Math.round((float) sumR[key] / c);
                int ag = Math.round((float) sumG[key] / c);
                int ab = Math.round((float) sumB[key] / c);
                double mx = Math.max(ar, Math.max(ag, ab)) / 255.0;
                double mn = Math.min(ar, Math.min(ag, ab)) / 255.0;
                double sat = mx == 0.0 ? 0.0 : (mx - mn) / mx;
                double score = c * (0.35 + sat * 1.5);
                if (score > bestScore) {
                    bestScore = score;
                    bestR = ar;
                    bestG = ag;
                    bestB = ab;
                }
            }
            if (bestR < 0) return null;
            return clampMoodColor(bestR, bestG, bestB);
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static int clampMoodColor(int r, int g, int b) {
        double rn = r / 255.0, gn = g / 255.0, bn = b / 255.0;
        double mx = Math.max(rn, Math.max(gn, bn));
        double mn = Math.min(rn, Math.min(gn, bn));
        double l = (mx + mn) / 2.0;
        // Anchor Bloodify mood strictly into deep arterial blood crimson (zero pink/magenta washout),
        // varying warmth and depth subtly from the track artwork's luminance.
        double warmOffset = ((rn - bn) * 0.008); // tiny shift within pure red [357deg .. 4deg]
        double h = (1.0 + warmOffset) % 1.0;
        double cs = 0.86;
        double cl = Math.max(0.15, Math.min(0.24, 0.14 + l * 0.12));
        double q = cl * (1.0 + cs);
        double p = 2.0 * cl - q;
        int cr = (int) Math.round(hue2rgb(p, q, h + 1.0 / 3.0) * 255.0);
        int cg = (int) Math.round(hue2rgb(p, q, h) * 255.0);
        int cb = (int) Math.round(hue2rgb(p, q, h - 1.0 / 3.0) * 255.0);
        return ((cr & 0xFF) << 16) | ((cg & 0xFF) << 8) | (cb & 0xFF);
    }

    private static double hue2rgb(double p, double q, double t) {
        if (t < 0.0) t += 1.0;
        if (t > 1.0) t -= 1.0;
        if (t < 1.0 / 6.0) return p + (q - p) * 6.0 * t;
        if (t < 1.0 / 2.0) return q;
        if (t < 2.0 / 3.0) return p + (q - p) * (2.0 / 3.0 - t) * 6.0;
        return p;
    }

    private static int fallbackColorForUrl(String url) {
        int h = 0x811c9dc5;
        for (int i = 0; i < url.length(); i++) {
            h ^= url.charAt(i);
            h *= 16777619;
        }
        return FALLBACK_PALETTE[Math.abs(h) % FALLBACK_PALETTE.length];
    }
}

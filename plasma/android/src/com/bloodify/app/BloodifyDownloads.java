package com.bloodify.app;

import android.app.Activity;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Real offline downloader for Bloodify.
 *
 * Accepts either a direct HTTP(S) audio URL or a YouTube video id. YouTube ids are resolved
 * best-effort through the public web player / InnerTube player response to the highest quality
 * audio-only adaptive stream, then streamed to app-private storage in the background.
 * Progress is broadcast as JSON events to every subscribed "downloads.event" listener.
 */
final class BloodifyDownloads implements AutoCloseable {
    private static final String UA_DESKTOP = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";
    private static final String UA_ANDROID = "com.google.android.youtube/19.29.37 (Linux; U; Android 11) gzip";

    private final Activity activity;
    private final Engine engine;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final Set<Integer> eventTokens = new CopyOnWriteArraySet<>();
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private volatile List<String> cachedHosts;
    private volatile long hostsAt;
    private volatile boolean closed;

    BloodifyDownloads(Activity activity, Engine engine) {
        this.activity = activity;
        this.engine = engine;
    }

    boolean call(int token, String module, String method, JSONArray args) {
        if (!"downloads".equals(module)) return false;
        try {
            switch (method) {
                case "event":
                    if (token != 0) eventTokens.add(token);
                    return true;
                case "start": {
                    String id = text(args, 0);
                    String url = args.optString(1, "");
                    String title = args.optString(2, "");
                    String quality = args.optString(6, "high");
                    boolean wifiOnly = args.optBoolean(7, true);
                    // Best effort: cancel any stale job with the same id first.
                    Job old = jobs.remove(id);
                    if (old != null) old.cancel();
                    Job job = new Job(id, url, title, quality, wifiOnly);
                    jobs.put(id, job);
                    pool.submit(job);
                    if (token != 0) engine.reply(token, true, 200, "{\"ok\":true}");
                    return true;
                }
                case "cancel": {
                    String id = text(args, 0);
                    Job job = jobs.get(id);
                    if (job != null) job.cancel();
                    if (token != 0) engine.reply(token, true, 200, "{\"ok\":true}");
                    return true;
                }
                case "delete": {
                    String id = text(args, 0);
                    String path = args.length() > 1 ? args.optString(1, "") : "";
                    Job job = jobs.remove(id);
                    if (job != null) job.cancel();
                    deleteFile(path);
                    if (token != 0) engine.reply(token, true, 200, "{\"ok\":true}");
                    return true;
                }
                default:
                    return false;
            }
        } catch (Exception e) {
            if (token != 0) engine.reply(token, false, 400, "");
            return true;
        }
    }

    private static String text(JSONArray args, int index) {
        Object v = args.opt(index);
        if (!(v instanceof String) || ((String) v).isEmpty()) throw new IllegalArgumentException();
        return (String) v;
    }

    void cancel(int token) {
        eventTokens.remove(token);
    }

    @Override public void close() {
        closed = true;
        for (Job job : jobs.values()) job.cancel();
        jobs.clear();
        eventTokens.clear();
        pool.shutdownNow();
    }

    private Path folder() throws IOException {
        Path dir = activity.getFilesDir().toPath().resolve("BloodDownloads");
        Files.createDirectories(dir);
        return dir;
    }

    private static String safeName(String id) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < id.length() && b.length() < 80; i++) {
            char c = id.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_') b.append(c);
            else b.append('_');
        }
        if (b.length() == 0) b.append("track");
        return b.toString();
    }

    private void deleteFile(String path) {
        try {
            Path root = folder().toAbsolutePath().normalize();
            if (path != null && !path.isEmpty()) {
                Path target = new File(path).toPath().toAbsolutePath().normalize();
                if (target.startsWith(root)) {
                    Files.deleteIfExists(target);
                    Files.deleteIfExists(target.resolveSibling(target.getFileName().toString() + ".part"));
                }
            }
        } catch (Exception ignored) {}
    }

    private void emit(JSONObject obj) {
        if (closed) return;
        final String body = obj.toString();
        main.post(() -> {
            if (closed) return;
            for (int token : eventTokens) {
                if (engine.active(token)) engine.reply(token, true, 200, body, true);
            }
        });
    }

    private void emit(String id, String status, double progress, String path, String error, long sizeKb) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("status", status);
            o.put("progress", Math.max(0.0, Math.min(1.0, progress)));
            o.put("path", path == null ? "" : path);
            o.put("error", error == null ? "" : error);
            o.put("sizeKb", sizeKb);
            emit(o);
        } catch (Exception ignored) {}
    }

    private static final class Stream {
        final String url;
        final String ext;
        final long expectedBytes;
        Stream(String url, String ext) { this(url, ext, 0L); }
        Stream(String url, String ext, long expectedBytes) {
            this.url = url;
            this.ext = ext;
            this.expectedBytes = expectedBytes;
        }
    }

    private boolean onWifi() {
        try {
            ConnectivityManager cm = (ConnectivityManager) activity.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            if (caps == null) return false;
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
        } catch (Exception e) {
            return true;
        }
    }

    private final class Job implements Runnable {
        final String id;
        final String url;
        final String title;
        final String quality;
        final boolean wifiOnly;
        volatile boolean cancelled;
        volatile HttpURLConnection active;

        Job(String id, String url, String title, String quality, boolean wifiOnly) {
            this.id = id;
            this.url = url == null ? "" : url.trim();
            this.title = title == null ? "" : title;
            this.quality = quality == null ? "high" : quality;
            this.wifiOnly = wifiOnly;
        }

        void cancel() {
            cancelled = true;
            HttpURLConnection c = active;
            if (c != null) {
                try { c.disconnect(); } catch (Exception ignored) {}
            }
        }

        @Override public void run() {
            File part = null;
            try {
                if (cancelled) { emit(id, "cancelled", 0.0, "", "Cancelled", 0); return; }
                if (wifiOnly && !onWifi()) {
                    emit(id, "failed", 0.0, "", "Connect to Wi-Fi to download", 0);
                    return;
                }
                emit(id, "downloading", 0.0, "", "", 0);
                Stream stream;
                boolean youtube = false;
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    stream = new Stream(url, directExtension(url));
                } else {
                    stream = resolveYoutubeAudio(id, quality);
                    youtube = true;
                    if (stream == null || stream.url == null || stream.url.isEmpty()) throw new IOException("Could not find a downloadable audio stream");
                }
                String streamUrl = stream.url;
                if (cancelled) { emit(id, "cancelled", 0.0, "", "Cancelled", 0); return; }

                Path dir = folder();
                String base = safeName(id);
                Path target = dir.resolve(base + stream.ext);
                Path temp = dir.resolve(base + stream.ext + ".part");
                part = temp.toFile();
                HttpURLConnection conn = open(streamUrl, youtube);
                active = conn;
                int code = conn.getResponseCode();
                if (code != 200 && code != 206) {
                    // Some googlevideo links need a range request.
                    conn.disconnect();
                    conn = open(streamUrl, youtube);
                    conn.setRequestProperty("Range", "bytes=0-");
                    active = conn;
                    code = conn.getResponseCode();
                }
                if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
                long total = conn.getContentLengthLong();
                if (total <= 0) total = stream.expectedBytes;
                if (total <= 0) total = 1;
                long done = 0;
                long lastEmit = 0;
                try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(part)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (cancelled) throw new IOException("Cancelled");
                        out.write(buf, 0, n);
                        done += n;
                        long now = System.currentTimeMillis();
                        if (now - lastEmit > 150 || done >= total) {
                            lastEmit = now;
                            emit(id, "downloading", (double) done / (double) total, "", "", done / 1024L);
                        }
                    }
                }
                active = null;
                if (cancelled) { emit(id, "cancelled", 0.0, "", "Cancelled", 0); return; }
                long size = Files.size(temp);
                if (size < 1024) throw new IOException("Downloaded file is empty");
                Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                long kb = Math.max(1L, Files.size(target) / 1024L);
                emit(id, "done", 1.0, target.toAbsolutePath().toString(), "", kb);
            } catch (Exception e) {
                if (part != null) {
                    try { part.delete(); } catch (Exception ignored) {}
                }
                if (cancelled) emit(id, "cancelled", 0.0, "", "Cancelled", 0);
                else emit(id, "failed", 0.0, "", e.getMessage() != null ? e.getMessage() : "Download failed", 0);
            } finally {
                active = null;
                jobs.remove(id, this);
            }
        }
    }

    private HttpURLConnection open(String url, boolean youtube) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(30000);
        conn.setRequestProperty("User-Agent", youtube ? UA_DESKTOP : UA_DESKTOP);
        conn.setRequestProperty("Accept", "*/*");
        if (youtube) {
            conn.setRequestProperty("Referer", "https://www.youtube.com/");
            conn.setRequestProperty("Origin", "https://www.youtube.com");
        }
        return conn;
    }

    private static byte[] readAll(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            total += n;
            if (total > limit) break;
        }
        return out.toByteArray();
    }

    private Stream resolveYoutubeAudio(String videoId, String quality) {
        // Try the public Invidious API first: it returns proxied, directly downloadable
        // audio URLs that work even when YouTube asks the device for a proof-of-origin token.
        Stream fromInvidious = tryInvidious(videoId, quality);
        if (fromInvidious != null) return fromInvidious;
        Stream fromWatch = tryWatchPage(videoId, quality);
        if (fromWatch != null) return fromWatch;
        return tryInnertube(videoId, quality);
    }

    private List<String> invidiousHosts() {
        long now = System.currentTimeMillis();
        List<String> cached = cachedHosts;
        if (cached != null && now - hostsAt < 10 * 60 * 1000L) return cached;
        List<String> hosts = new ArrayList<>();
        hosts.add("https://yt.chocolatemoo53.com");
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://api.invidious.io/instances.json?sort_by=health");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("User-Agent", UA_DESKTOP);
            conn.setRequestProperty("Accept", "application/json");
            if (conn.getResponseCode() == 200) {
                String text = new String(readAll(conn.getInputStream(), 512 * 1024), StandardCharsets.UTF_8);
                JSONArray arr = new JSONArray(text);
                for (int i = 0; i < arr.length() && hosts.size() < 8; i++) {
                    JSONArray pair = arr.optJSONArray(i);
                    if (pair == null) continue;
                    JSONObject info = pair.optJSONObject(1);
                    if (info == null) continue;
                    if (!"https".equals(info.optString("type", ""))) continue;
                    if (!info.optBoolean("api", false)) continue;
                    String uri = info.optString("uri", "");
                    if (uri.startsWith("https://") && !hosts.contains(uri)) hosts.add(uri);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        cachedHosts = hosts;
        hostsAt = now;
        return hosts;
    }

    private Stream tryInvidious(String videoId, String quality) {
        List<String> hosts = invidiousHosts();
        for (String host : hosts) {
            HttpURLConnection conn = null;
            try {
                String endpoint = host + "/api/v1/videos/" + videoId + "?fields=title,adaptiveFormats&local=true";
                URL url = new URL(endpoint);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(9000);
                conn.setReadTimeout(12000);
                conn.setRequestProperty("User-Agent", UA_DESKTOP);
                conn.setRequestProperty("Accept", "application/json");
                if (conn.getResponseCode() != 200) continue;
                String text = new String(readAll(conn.getInputStream(), 4 * 1024 * 1024), StandardCharsets.UTF_8);
                Stream stream = bestInvidiousAudio(new JSONObject(text), host, quality);
                if (stream != null) return stream;
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }

    private static int intValue(JSONObject obj, String key, int fallback) {
        Object v = obj.opt(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v != null) {
            try { return Integer.parseInt(String.valueOf(v).trim()); } catch (Exception ignored) {}
        }
        return fallback;
    }

    private static long longValue(JSONObject obj, String key, long fallback) {
        Object v = obj.opt(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v != null) {
            try { return Long.parseLong(String.valueOf(v).trim()); } catch (Exception ignored) {}
        }
        return fallback;
    }

    private static Stream bestInvidiousAudio(JSONObject video, String host, String quality) {
        try {
            JSONArray formats = video.optJSONArray("adaptiveFormats");
            if (formats == null) return null;
            List<JSONObject> audio = new ArrayList<>();
            List<JSONObject> m4a = new ArrayList<>();
            for (int i = 0; i < formats.length(); i++) {
                JSONObject f = formats.optJSONObject(i);
                if (f == null) continue;
                String type = f.optString("type", f.optString("mimeType", ""));
                String url = f.optString("url", "");
                if (!type.startsWith("audio/") || url.isEmpty()) continue;
                audio.add(f);
                String container = f.optString("container", "").toLowerCase();
                if (type.contains("mp4") || container.equals("m4a") || container.equals("mp4")) m4a.add(f);
            }
            List<JSONObject> candidates = m4a.isEmpty() ? audio : m4a;
            if (candidates.isEmpty()) return null;
            int target = "low".equals(quality) ? 48000 : "medium".equals(quality) ? 128000 : 256000;
            JSONObject best = null;
            int bestAbove = Integer.MAX_VALUE;
            int bestBelow = -1;
            for (JSONObject f : candidates) {
                int bitrate = intValue(f, "bitrate", 0);
                if (bitrate >= target) {
                    if (bestAbove == Integer.MAX_VALUE || bitrate < bestAbove) bestAbove = bitrate;
                } else if (bitrate > bestBelow) {
                    bestBelow = bitrate;
                }
            }
            if (bestAbove != Integer.MAX_VALUE) {
                for (JSONObject f : candidates) {
                    if (intValue(f, "bitrate", 0) == bestAbove) { best = f; break; }
                }
            } else {
                for (JSONObject f : candidates) {
                    if (intValue(f, "bitrate", 0) == bestBelow) { best = f; break; }
                }
            }
            if (best == null) return null;
            String type = best.optString("type", best.optString("mimeType", ""));
            String container = best.optString("container", "").toLowerCase();
            String ext = (type.contains("webm") || container.equals("webm")) ? ".webm" : ".m4a";
            long size = longValue(best, "clen", 0L);
            if (size <= 0) size = longValue(best, "contentLength", 0L);
            String streamUrl = best.optString("url", "");
            if (streamUrl.startsWith("/")) streamUrl = host + streamUrl;
            return new Stream(streamUrl, ext, size);
        } catch (Exception e) {
            return null;
        }
    }

    private static String directExtension(String url) {
        try {
            String path = new URL(url).getPath();
            int slash = path.lastIndexOf('/');
            int dot = path.lastIndexOf('.');
            if (dot > slash && dot < path.length() - 1) {
                String ext = path.substring(dot).toLowerCase();
                if (ext.equals(".mp3") || ext.equals(".m4a") || ext.equals(".aac") || ext.equals(".webm")
                        || ext.equals(".ogg") || ext.equals(".opus") || ext.equals(".wav") || ext.equals(".flac")) {
                    return ext;
                }
            }
        } catch (Exception ignored) {}
        return ".m4a";
    }

    private Stream tryWatchPage(String videoId, String quality) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://www.youtube.com/watch?v=" + videoId + "&hl=en");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent", UA_DESKTOP);
            conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            conn.setRequestProperty("Cookie", "SOCS=CAI");
            if (conn.getResponseCode() != 200) return null;
            String html = new String(readAll(conn.getInputStream(), 6 * 1024 * 1024), StandardCharsets.UTF_8);
            JSONObject player = findPlayerResponse(html);
            if (player == null) return null;
            return bestAudio(player, quality);
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private Stream tryInnertube(String videoId, String quality) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://www.youtube.com/youtubei/v1/player?key=AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8&prettyPrint=false");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent", UA_ANDROID);
            conn.setRequestProperty("Content-Type", "application/json");
            JSONObject context = new JSONObject();
            JSONObject client = new JSONObject();
            client.put("clientName", "ANDROID");
            client.put("clientVersion", "19.29.37");
            client.put("androidSdkVersion", 30);
            client.put("hl", "en");
            client.put("gl", "US");
            context.put("client", client);
            JSONObject body = new JSONObject();
            body.put("context", context);
            body.put("videoId", videoId);
            body.put("contentCheckOk", true);
            body.put("racyCheckOk", true);
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = conn.getOutputStream()) { out.write(bytes); }
            if (conn.getResponseCode() != 200) return null;
            String text = new String(readAll(conn.getInputStream(), 4 * 1024 * 1024), StandardCharsets.UTF_8);
            return bestAudio(new JSONObject(text), quality);
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static JSONObject findPlayerResponse(String html) {
        int from = 0;
        while (from < html.length()) {
            int marker = html.indexOf("ytInitialPlayerResponse", from);
            if (marker < 0) return null;
            int brace = html.indexOf('{', marker);
            if (brace >= 0 && brace - marker < 120) {
                String json = extractJsonObject(html, brace);
                if (json.length() > 2) {
                    try {
                        JSONObject obj = new JSONObject(json);
                        if (obj.has("streamingData") || obj.has("videoDetails")) return obj;
                    } catch (Exception ignored) {}
                }
            }
            from = marker + 24;
        }
        return null;
    }

    private static String extractJsonObject(String text, int start) {
        int depth = 0;
        boolean inString = false;
        boolean escape = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escape) escape = false;
                else if (c == '\\') escape = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') { inString = true; continue; }
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return text.substring(start, i + 1);
            }
        }
        return "";
    }

    private static Stream bestAudio(JSONObject player, String quality) {
        try {
            JSONObject streaming = player.optJSONObject("streamingData");
            if (streaming == null) return null;
            List<JSONObject> formats = new ArrayList<>();
            JSONArray adaptive = streaming.optJSONArray("adaptiveFormats");
            if (adaptive != null) {
                for (int i = 0; i < adaptive.length(); i++) {
                    JSONObject f = adaptive.optJSONObject(i);
                    if (f != null) formats.add(f);
                }
            }
            JSONArray regular = streaming.optJSONArray("formats");
            if (regular != null) {
                for (int i = 0; i < regular.length(); i++) {
                    JSONObject f = regular.optJSONObject(i);
                    if (f != null) formats.add(f);
                }
            }
            // Prefer m4a/mp4 audio because it plays reliably in the system MediaPlayer.
            List<JSONObject> audio = new ArrayList<>();
            List<JSONObject> mp4 = new ArrayList<>();
            for (JSONObject f : formats) {
                String mime = f.optString("mimeType", f.optString("type", ""));
                if (!mime.startsWith("audio/")) continue;
                if (f.optString("url", "").isEmpty()) continue;
                audio.add(f);
                String container = f.optString("container", "").toLowerCase();
                if (mime.contains("mp4") || container.equals("m4a")) mp4.add(f);
            }
            List<JSONObject> candidates = mp4.isEmpty() ? audio : mp4;
            if (candidates.isEmpty()) return null;

            int target = "low".equals(quality) ? 96000 : "medium".equals(quality) ? 160000 : 320000;
            JSONObject best = null;
            int bestBitrate = -1;
            int bestAbove = Integer.MAX_VALUE;
            int bestBelow = -1;
            for (JSONObject f : candidates) {
                int bitrate = intValue(f, "bitrate", 0);
                if (bitrate >= target) {
                    if (best == null || bitrate < bestAbove) { best = f; bestAbove = bitrate; }
                } else if (bitrate > bestBelow) {
                    bestBelow = bitrate;
                    if (best == null || bestAbove == Integer.MAX_VALUE) best = f;
                }
            }
            if (best == null) return null;
            String mime = best.optString("mimeType", best.optString("type", ""));
            String ext = mime.contains("webm") ? ".webm" : mime.contains("mpeg") ? ".mp3" : ".m4a";
            long size = longValue(best, "contentLength", 0L);
            return new Stream(best.optString("url", ""), ext, size);
        } catch (Exception e) {
            return null;
        }
    }
}

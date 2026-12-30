package com.bloodify.app;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

final class BloodifySse implements AutoCloseable {
    private final Engine engine;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Map<Integer, Stream> active = new ConcurrentHashMap<>();
    private volatile boolean closed;

    BloodifySse(Engine engine) {
        this.engine = engine;
    }

    boolean call(int token, String module, String method, JSONArray args) {
        if (!"room_sse".equals(module)) return false;
        String argUrl = args != null && args.length() > 0 ? args.optString(0, "") : "";
        String url = (argUrl.startsWith("http://") || argUrl.startsWith("https://")) ? argUrl : method;
        if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
            return true;
        }
        Stream stream = new Stream(token, url);
        active.put(token, stream);
        pool.execute(stream);
        return true;
    }

    void cancel(int token) {
        Stream s = active.remove(token);
        if (s != null) s.stop();
    }

    @Override public void close() {
        closed = true;
        for (Stream s : active.values()) s.stop();
        active.clear();
        pool.shutdownNow();
    }

    private final class Stream implements Runnable {
        final int token;
        final String urlString;
        final AtomicBoolean stopped = new AtomicBoolean(false);
        volatile HttpURLConnection conn;

        Stream(int token, String urlString) {
            this.token = token;
            this.urlString = urlString;
        }

        void stop() {
            stopped.set(true);
            HttpURLConnection c = conn;
            if (c != null) {
                try { c.disconnect(); } catch (Exception ignored) {}
            }
        }

        @Override public void run() {
            while (!closed && !stopped.get() && engine.active(token)) {
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(urlString).openConnection();
                    conn = c;
                    c.setRequestMethod("GET");
                    c.setRequestProperty("Accept", "text/event-stream");
                    c.setRequestProperty("Cache-Control", "no-cache");
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(65000);
                    int status = c.getResponseCode();
                    if (status == 404) {
                        emit("ended", "{}");
                        return;
                    }
                    if (status < 200 || status >= 300) {
                        throw new Exception("HTTP " + status);
                    }
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                        String evName = "message";
                        StringBuilder data = new StringBuilder();
                        String raw;
                        while (!closed && !stopped.get() && (raw = reader.readLine()) != null) {
                            if (raw.isEmpty()) {
                                if (data.length() > 0) {
                                    emit(evName, data.toString());
                                    data.setLength(0);
                                }
                                evName = "message";
                            } else if (raw.startsWith("event:")) {
                                evName = raw.substring(6).trim();
                            } else if (raw.startsWith("data:")) {
                                if (data.length() > 0) data.append('\n');
                                data.append(raw.substring(5).trim());
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // Reconnect below unless stopped.
                } finally {
                    conn = null;
                    if (c != null) {
                        try { c.disconnect(); } catch (Exception ignored) {}
                    }
                }
                if (closed || stopped.get()) return;
                try { Thread.sleep(2500L); } catch (InterruptedException e) { return; }
            }
        }

        private void emit(String eventName, String payload) {
            if (closed || stopped.get()) return;
            try {
                JSONObject obj = new JSONObject();
                obj.put("event", eventName);
                obj.put("data", payload);
                engine.reply(token, true, 200, obj.toString(), true);
            } catch (Exception ignored) {}
        }
    }
}

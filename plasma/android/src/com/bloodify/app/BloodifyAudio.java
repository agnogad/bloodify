package com.bloodify.app;

import android.app.Activity;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.File;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import org.json.JSONArray;
import org.json.JSONObject;

final class BloodifyAudio implements AutoCloseable {
    private final Activity activity;
    private final Engine engine;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<Integer> stateTokens = new CopyOnWriteArraySet<>();
    private final Set<Integer> actionTokens = new CopyOnWriteArraySet<>();

    private String backend = "none"; // "none" | "yt-native" | "direct"
    private String lastVideoId = "";
    private String lastTitle = "Bloodify";
    private String lastArtist = "Bloodify";
    private String lastArtwork = "";
    private double knownDuration = 0.0;
    private boolean wantPlay = false;
    private long playPauseLockUntilMs = 0L;

    private boolean ytPlaying = false;
    private double ytPosition = 0.0;
    private double ytDuration = 0.0;
    private boolean ytEnded = false;
    private boolean ytLoading = false;
    private String ytError = "";

    private MediaPlayer directPlayer;
    private boolean directPrepared = false;
    private boolean directEnded = false;
    private boolean directLoading = false;
    private String directError = "";
    private float playbackSpeed = 1.0f;
    private boolean eqEnabled = false;
    private String eqPreset = "Flat";
    private int bassLevel = 0;
    private Equalizer equalizer;
    private BassBoost bassBoost;
    private volatile boolean closed;

    private final Runnable directTicker = new Runnable() {
        @Override public void run() {
            if (closed || !"direct".equals(backend)) return;
            broadcastState();
            if (directPlayer != null && (wantPlay || directLoading)) {
                main.postDelayed(this, 350L);
            }
        }
    };

    BloodifyAudio(Activity activity, Engine engine) {
        this.activity = activity;
        this.engine = engine;
        BloodifyAudioService.setStateListener(raw -> main.post(() -> {
            if (closed || !"yt-native".equals(backend)) return;
            applyYtState(raw);
        }));
        BloodifyAudioService.setMediaActionListener((action, value) -> main.post(() -> {
            if (closed) return;
            if ("pause".equals(action)) {
                wantPlay = false;
                playPauseLockUntilMs = SystemClock.elapsedRealtime() + 1200L;
            } else if ("play".equals(action)) {
                wantPlay = true;
                playPauseLockUntilMs = SystemClock.elapsedRealtime() + 1500L;
            }
            String payload = ("seek".equals(action) && value != null) ? ("seek:" + value) : action;
            for (int token : actionTokens) {
                if (engine.active(token)) engine.reply(token, true, 200, payload, true);
            }
        }));
    }

    boolean call(int token, String module, String method, JSONArray args) {
        if (!"audio".equals(module)) return false;
        switch (method) {
            case "state":
                if (token != 0) {
                    stateTokens.add(token);
                    engine.reply(token, true, 200, buildStateJson(), true);
                }
                return true;
            case "action":
                if (token != 0) actionTokens.add(token);
                return true;
            case "resolve":
                handleResolve(token, args);
                return true;
            case "load":
                handleLoad(token, args);
                return true;
            case "play":
                handlePlay(token, args);
                return true;
            case "pause":
                handlePause(token);
                return true;
            case "seek":
                handleSeek(token, args);
                return true;
            case "stop":
                handleStop(token);
                return true;
            case "speed":
                handleSpeed(token, args);
                return true;
            case "equalizer":
                handleEqualizer(token, args);
                return true;
            case "bass":
                handleBass(token, args);
                return true;
            case "current":
                engine.reply(token, true, 200, buildStateJson());
                return true;
            default:
                return false;
        }
    }

    void cancel(int token) {
        stateTokens.remove(token);
        actionTokens.remove(token);
    }

    private void handleResolve(int token, JSONArray args) {
        String videoId = args.optString(0, "").trim();
        String title = args.optString(1, "");
        String artist = args.optString(2, "");
        double duration = safeNum(args.optDouble(3, 0.0));
        String direct = args.optString(4, "").trim();
        try {
            JSONObject res = new JSONObject();
            if (direct.startsWith("http://") || direct.startsWith("https://")
                    || direct.startsWith("file://") || direct.startsWith("/")) {
                res.put("url", direct);
                res.put("duration", duration);
                res.put("title", title);
                res.put("artist", artist);
                res.put("source", direct.startsWith("/") || direct.startsWith("file://") ? "offline" : "direct");
                res.put("ok", true);
                engine.reply(token, true, 200, res.toString());
                return;
            }
            if (!videoId.isEmpty() && !videoId.startsWith("http")) {
                res.put("url", "youtube://" + videoId);
                res.put("duration", duration);
                res.put("title", title);
                res.put("artist", artist);
                res.put("source", "youtube:native");
                res.put("ok", true);
                engine.reply(token, true, 200, res.toString());
                return;
            }
            engine.reply(token, false, 404, "{\"ok\":false,\"error\":\"No audio source found\"}");
        } catch (Exception e) {
            engine.reply(token, false, 500, "{\"ok\":false,\"error\":\"Resolve failed\"}");
        }
    }

    private void handleLoad(int token, JSONArray args) {
        String url = args.optString(0, "").trim();
        boolean autoplay = args.optBoolean(1, true);
        double duration = safeNum(args.optDouble(2, 0.0));
        String title = args.optString(3, "");
        String artist = args.optString(4, "");
        String artwork = args.optString(5, "");
        double startSec = safeNum(args.optDouble(6, 0.0));

        wantPlay = autoplay;
        knownDuration = duration;
        if (!title.isEmpty()) lastTitle = title;
        if (!artist.isEmpty()) lastArtist = artist;
        lastArtwork = artwork;

        if (url.startsWith("youtube://")) {
            releaseDirectPlayer();
            String videoId = url.substring("youtube://".length()).trim();
            lastVideoId = videoId;
            backend = "yt-native";
            playPauseLockUntilMs = SystemClock.elapsedRealtime() + 2200L;
            ytPlaying = autoplay;
            ytPosition = startSec;
            ytDuration = duration;
            ytEnded = false;
            ytLoading = true;
            ytError = "";
            broadcastState();
            startYoutubeService(videoId, lastTitle, lastArtist, lastArtwork, autoplay, startSec);
            if (token != 0) engine.reply(token, true, 200, "{\"ok\":true,\"error\":\"\"}");
            return;
        }

        if ("yt-native".equals(backend)) {
            stopYoutubeService();
        }
        backend = "direct";
        loadDirectUrl(url, autoplay, startSec);
        if (token != 0) engine.reply(token, true, 200, "{\"ok\":true,\"error\":\"\"}");
    }

    private void handlePlay(int token, JSONArray args) {
        wantPlay = true;
        playPauseLockUntilMs = SystemClock.elapsedRealtime() + 2200L;
        String videoId = args != null && args.length() > 0 ? args.optString(0, "").trim() : "";
        String title = args != null && args.length() > 1 ? args.optString(1, "") : "";
        String artist = args != null && args.length() > 2 ? args.optString(2, "") : "";
        String artwork = args != null && args.length() > 3 ? args.optString(3, "") : "";
        double pos = args != null && args.length() > 4 ? safeNum(args.optDouble(4, ytPosition)) : ytPosition;

        String id = !videoId.isEmpty() ? videoId : lastVideoId;
        if (!id.isEmpty() && ("yt-native".equals(backend) || "none".equals(backend))) {
            backend = "yt-native";
            lastVideoId = id;
            if (!title.isEmpty()) lastTitle = title;
            if (!artist.isEmpty()) lastArtist = artist;
            if (!artwork.isEmpty()) lastArtwork = artwork;
            ytPlaying = true;
            ytEnded = false;
            ytLoading = false;
            ytError = "";
            broadcastState();
            if (BloodifyAudioService.isAliveFor(id)) {
                BloodifyAudioService.play();
            } else {
                startYoutubeService(id, lastTitle, lastArtist, lastArtwork, true, pos);
            }
            if (token != 0) engine.reply(token, true, 200, "{\"ok\":true}");
            return;
        }
        if (directPlayer != null && directPrepared) {
            try { directPlayer.start(); } catch (Exception ignored) {}
            directEnded = false;
            main.removeCallbacks(directTicker);
            main.postDelayed(directTicker, 250L);
        }
        broadcastState();
        if (token != 0) engine.reply(token, true, 200, "{\"ok\":true}");
    }

    private void handlePause(int token) {
        wantPlay = false;
        playPauseLockUntilMs = SystemClock.elapsedRealtime() + 1500L;
        if ("yt-native".equals(backend)) {
            BloodifyAudioService.pause();
            ytPlaying = false;
            ytLoading = false;
        } else if (directPlayer != null) {
            try { if (directPlayer.isPlaying()) directPlayer.pause(); } catch (Exception ignored) {}
        }
        broadcastState();
        if (token != 0) engine.reply(token, true, 200, "{\"ok\":true}");
    }

    private void handleSeek(int token, JSONArray args) {
        double sec = safeNum(args != null ? args.optDouble(0, 0.0) : 0.0);
        if ("yt-native".equals(backend)) {
            BloodifyAudioService.seek(sec);
            ytPosition = sec;
            ytEnded = false;
        } else if (directPlayer != null && directPrepared) {
            try { directPlayer.seekTo((int) Math.round(sec * 1000.0)); } catch (Exception ignored) {}
            directEnded = false;
        }
        broadcastState();
        if (token != 0) engine.reply(token, true, 200, "{\"ok\":true}");
    }

    private void handleStop(int token) {
        wantPlay = false;
        if ("yt-native".equals(backend)) {
            stopYoutubeService();
            ytPlaying = false;
            ytPosition = 0.0;
            ytDuration = 0.0;
            ytEnded = false;
            ytLoading = false;
            ytError = "";
        }
        releaseDirectPlayer();
        broadcastState();
        if (token != 0) engine.reply(token, true, 200, "{\"ok\":true}");
    }

    private void handleSpeed(int token, JSONArray args) {
        try {
            float speed = (float) safeNum(args != null ? args.optDouble(0, 1.0) : 1.0);
            if (speed < 0.25f) speed = 0.25f;
            if (speed > 4.0f) speed = 4.0f;
            playbackSpeed = speed;
            if (directPlayer != null && directPrepared && Build.VERSION.SDK_INT >= 23) {
                try {
                    PlaybackParams params = directPlayer.getPlaybackParams();
                    params.setSpeed(speed);
                    directPlayer.setPlaybackParams(params);
                } catch (Exception ignored) {}
            }
            if ("yt-native".equals(backend)) BloodifyAudioService.setSpeed(speed);
            if (token != 0) engine.reply(token, true, 200, "{\"ok\":true}");
        } catch (Exception e) {
            if (token != 0) engine.reply(token, false, 400, "");
        }
    }

    private void handleEqualizer(int token, JSONArray args) {
        eqPreset = args != null ? args.optString(0, "Flat") : "Flat";
        eqEnabled = !"Off".equalsIgnoreCase(eqPreset);
        applyAudioEffects();
        if (token != 0) engine.reply(token, true, 200, "{\"ok\":true}");
    }

    private void handleBass(int token, JSONArray args) {
        bassLevel = 0;
        try { bassLevel = Math.max(0, Math.min(100, args != null ? args.optInt(0, 0) : 0)); } catch (Exception ignored) {}
        applyAudioEffects();
        if (token != 0) engine.reply(token, true, 200, "{\"ok\":true}");
    }

    private void applyAudioEffects() {
        if (directPlayer == null || !directPrepared || Build.VERSION.SDK_INT < 9) return;
        try {
            int session = directPlayer.getAudioSessionId();
            if (eqEnabled && equalizer == null) {
                equalizer = new Equalizer(0, session);
            }
            if (bassLevel > 0 && bassBoost == null) {
                bassBoost = new BassBoost(0, session);
            }
            if (equalizer != null) {
                equalizer.setEnabled(eqEnabled);
                if (eqEnabled) {
                    short[] levels = new short[5];
                    short bands = equalizer.getNumberOfBands();
                    float strength = "Bass".equals(eqPreset) ? 1.0f : "Vocal".equals(eqPreset) ? 0.6f : "Treble".equals(eqPreset) ? 1.0f : 0.0f;
                    for (short b = 0; b < bands; b++) {
                        float weight = 0f;
                        if ("Bass".equals(eqPreset)) weight = b < 2 ? strength : (b == 2 ? 0.25f : -0.3f);
                        else if ("Vocal".equals(eqPreset)) weight = b == 2 ? strength : (b == 1 ? 0.3f : 0f);
                        else if ("Treble".equals(eqPreset)) weight = b >= 3 ? strength : (b == 2 ? -0.2f : 0f);
                        short[] range = equalizer.getBandLevelRange();
                        short max = range.length > 1 ? range[1] : 1500;
                        levels[Math.min(b, 4)] = (short) (weight * max * 0.7f);
                    }
                    for (short b = 0; b < bands; b++) equalizer.setBandLevel(b, levels[Math.min(b, 4)]);
                }
            }
            if (bassBoost != null) {
                if (bassBoost.getStrengthSupported()) {
                    bassBoost.setStrength((short) bassLevel);
                    bassBoost.setEnabled(bassLevel > 0);
                }
            }
        } catch (Exception ignored) {}
    }

    private void releaseAudioEffects() {
        try { if (equalizer != null) equalizer.release(); } catch (Exception ignored) {}
        try { if (bassBoost != null) bassBoost.release(); } catch (Exception ignored) {}
        equalizer = null;
        bassBoost = null;
    }

    private void startYoutubeService(String videoId, String title, String artist, String artwork, boolean autoplay, double startSec) {
        Intent intent = new Intent(activity, BloodifyAudioService.class);
        intent.setAction(BloodifyAudioService.ACTION_LOAD);
        intent.putExtra(BloodifyAudioService.EXTRA_VIDEO_ID, videoId);
        intent.putExtra(BloodifyAudioService.EXTRA_TITLE, title);
        intent.putExtra(BloodifyAudioService.EXTRA_ARTIST, artist);
        intent.putExtra(BloodifyAudioService.EXTRA_ARTWORK, artwork);
        intent.putExtra(BloodifyAudioService.EXTRA_AUTOPLAY, autoplay);
        intent.putExtra(BloodifyAudioService.EXTRA_START_SEC, startSec);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) activity.startForegroundService(intent);
            else activity.startService(intent);
        } catch (Exception e) {
            try { activity.startService(intent); } catch (Exception ignored) {}
        }
    }

    private void stopYoutubeService() {
        Intent intent = new Intent(activity, BloodifyAudioService.class);
        intent.setAction(BloodifyAudioService.ACTION_STOP);
        try { activity.startService(intent); } catch (Exception ignored) {}
    }

    private void loadDirectUrl(String url, boolean autoplay, double startSec) {
        releaseDirectPlayer();
        directEnded = false;
        directLoading = true;
        directError = "";
        broadcastState();
        try {
            MediaPlayer mp = new MediaPlayer();
            directPlayer = mp;
            mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build());
            if (url.startsWith("file://")) url = new File(android.net.Uri.parse(url).getPath()).getAbsolutePath();
            mp.setDataSource(url);
            mp.setOnPreparedListener(p -> {
                if (directPlayer != p) return;
                directPrepared = true;
                directLoading = false;
                if (p.getDuration() > 0) knownDuration = p.getDuration() / 1000.0;
                if (startSec > 0.0) {
                    try { p.seekTo((int) Math.round(startSec * 1000.0)); } catch (Exception ignored) {}
                }
                if (Build.VERSION.SDK_INT >= 23 && Math.abs(playbackSpeed - 1.0f) > 0.001f) {
                    try {
                        PlaybackParams params = p.getPlaybackParams();
                        params.setSpeed(playbackSpeed);
                        p.setPlaybackParams(params);
                    } catch (Exception ignored) {}
                }
                applyAudioEffects();
                if (wantPlay) {
                    try { p.start(); } catch (Exception ignored) {}
                    main.removeCallbacks(directTicker);
                    main.postDelayed(directTicker, 250L);
                }
                broadcastState();
            });
            mp.setOnCompletionListener(p -> {
                if (directPlayer != p) return;
                directEnded = true;
                directLoading = false;
                wantPlay = false;
                broadcastState();
            });
            mp.setOnErrorListener((p, what, extra) -> {
                if (directPlayer != p) return true;
                directLoading = false;
                wantPlay = false;
                directError = "Playback failed (" + what + ")";
                broadcastState();
                return true;
            });
            mp.prepareAsync();
        } catch (Exception e) {
            directLoading = false;
            wantPlay = false;
            directError = e.getMessage() != null ? e.getMessage() : "Playback error";
            broadcastState();
        }
    }

    private void releaseDirectPlayer() {
        main.removeCallbacks(directTicker);
        releaseAudioEffects();
        directPrepared = false;
        directLoading = false;
        if (directPlayer != null) {
            try { directPlayer.reset(); } catch (Exception ignored) {}
            try { directPlayer.release(); } catch (Exception ignored) {}
            directPlayer = null;
        }
    }

    private void applyYtState(String raw) {
        try {
            JSONObject obj = new JSONObject(raw);
            double dur = safeNum(obj.optDouble("duration", 0.0));
            if (dur > 0.0) knownDuration = dur;
            boolean rawPlaying = obj.optBoolean("playing", false);
            boolean rawLoading = obj.optBoolean("loading", false);
            long now = SystemClock.elapsedRealtime();
            boolean locked = now < playPauseLockUntilMs;
            if (locked && rawPlaying == wantPlay && !rawLoading) {
                playPauseLockUntilMs = 0L;
                locked = false;
            }
            ytPlaying = locked ? wantPlay : rawPlaying;
            ytPosition = safeNum(obj.optDouble("position", 0.0));
            ytDuration = dur > 0.0 ? dur : knownDuration;
            ytEnded = obj.optBoolean("ended", false);
            ytLoading = (locked && !wantPlay) ? false : rawLoading;
            ytError = obj.optString("error", "");
            broadcastState();
        } catch (Exception ignored) {}
    }

    private String buildStateJson() {
        try {
            JSONObject obj = new JSONObject();
            if ("yt-native".equals(backend)) {
                obj.put("playing", ytPlaying);
                obj.put("position", ytPosition);
                obj.put("duration", ytDuration > 0.0 ? ytDuration : knownDuration);
                obj.put("ended", ytEnded);
                obj.put("loading", ytLoading);
                obj.put("error", ytError);
            } else if ("direct".equals(backend) && directPlayer != null) {
                boolean playing = directPrepared && directPlayer.isPlaying();
                double pos = directPrepared ? Math.max(0.0, directPlayer.getCurrentPosition() / 1000.0) : 0.0;
                double dur = directPrepared && directPlayer.getDuration() > 0
                    ? directPlayer.getDuration() / 1000.0 : knownDuration;
                obj.put("playing", playing);
                obj.put("position", pos);
                obj.put("duration", dur);
                obj.put("ended", directEnded);
                obj.put("loading", directLoading);
                obj.put("error", directError);
            } else {
                obj.put("playing", false);
                obj.put("position", 0.0);
                obj.put("duration", knownDuration);
                obj.put("ended", false);
                obj.put("loading", false);
                obj.put("error", "");
            }
            return obj.toString();
        } catch (Exception e) {
            return "{\"playing\":false,\"position\":0,\"duration\":0,\"ended\":false,\"loading\":false,\"error\":\"\"}";
        }
    }

    private void broadcastState() {
        if (closed || stateTokens.isEmpty()) return;
        String payload = buildStateJson();
        for (int token : stateTokens) {
            if (engine.active(token)) engine.reply(token, true, 200, payload, true);
        }
    }

    private static double safeNum(double v) {
        return (Double.isFinite(v) && v >= 0.0) ? v : 0.0;
    }

    @Override public void close() {
        closed = true;
        BloodifyAudioService.setStateListener(null);
        BloodifyAudioService.setMediaActionListener(null);
        stateTokens.clear();
        actionTokens.clear();
        releaseDirectPlayer();
    }
}

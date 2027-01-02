package com.bloodify.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

public final class BloodifyAudioService extends Service {
    public static final String CHANNEL_ID = "bloodify_bg_playback";
    public static final int NOTIFICATION_ID = 4041;

    public static final String ACTION_LOAD = "com.bloodify.app.ACTION_LOAD";
    public static final String ACTION_STOP = "com.bloodify.app.ACTION_STOP";
    public static final String ACTION_PLAY_PAUSE = "com.bloodify.app.ACTION_PLAY_PAUSE";
    public static final String ACTION_NEXT = "com.bloodify.app.ACTION_NEXT";
    public static final String ACTION_PREV = "com.bloodify.app.ACTION_PREV";

    public static final String EXTRA_VIDEO_ID = "videoId";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_ARTIST = "artist";
    public static final String EXTRA_ARTWORK = "artwork";
    public static final String EXTRA_AUTOPLAY = "autoplay";
    public static final String EXTRA_START_SEC = "startSec";

    public interface StateListener {
        void onState(String stateJson);
    }

    public interface MediaActionListener {
        void onAction(String action, Double value);
    }

    private static volatile BloodifyAudioService instance;
    private static volatile StateListener stateListener;
    private static volatile MediaActionListener mediaActionListener;
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static final ExecutorService artExecutor = Executors.newSingleThreadExecutor();

    public static void setStateListener(StateListener listener) {
        stateListener = listener;
    }

    public static void setMediaActionListener(MediaActionListener listener) {
        mediaActionListener = listener;
    }

    public static boolean isAliveFor(String videoId) {
        BloodifyAudioService svc = instance;
        return svc != null && videoId != null && videoId.equals(svc.currentVideoId) && svc.hasLoadedPage;
    }

    public static void play() {
        mainHandler.post(() -> {
            BloodifyAudioService svc = instance;
            if (svc != null) svc.handlePlay();
        });
    }

    public static void pause() {
        mainHandler.post(() -> {
            BloodifyAudioService svc = instance;
            if (svc != null) svc.handlePause();
        });
    }

    public static void seek(double seconds) {
        mainHandler.post(() -> {
            BloodifyAudioService svc = instance;
            if (svc != null) svc.handleSeek(seconds);
        });
    }

    public static void setSpeed(float rate) {
        if (!(rate > 0f && rate < 4f)) return;
        mainHandler.post(() -> {
            BloodifyAudioService svc = instance;
            if (svc != null && svc.webView != null) {
                svc.webView.evaluateJavascript("var v=document.querySelector('video');if(v)v.playbackRate=" + rate + ";", null);
            }
        });
    }

    private static final class PersistentWebView extends WebView {
        PersistentWebView(Context context) {
            super(context);
        }
        @Override protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(View.VISIBLE);
        }
    }

    private PersistentWebView webView;
    private MediaSession mediaSession;

    private volatile String currentVideoId = "";
    private volatile boolean hasLoadedPage = false;
    private String currentTitle = "Bloodify";
    private String currentArtist = "Bloodify";
    private String currentArtworkUrl = null;
    private Bitmap currentBitmap = null;

    private volatile boolean desiredPlaying = false;
    private volatile boolean currentIsPlaying = false;
    private volatile boolean isLoading = false;
    private volatile boolean isEnded = false;
    private volatile String lastError = "";
    private volatile double currentPositionSec = 0.0;
    private volatile double currentDurationSec = 0.0;
    private volatile double lastKnownPosSec = 0.0;

    private int playbackGen = 0;
    private int lastEndedGen = -1;
    private boolean isPolling = false;
    private long playPauseLockUntilMs = 0L;
    private long seekLockUntilMs = 0L;
    private Double pendingSeekSec = null;
    private long lastProgressMs = 0L;
    private int stallRecoveryStage = 0;
    private boolean confirmedPlayingSinceResume = false;
    private int resumeKickCount = 0;

    private final Runnable pollRunnable = new Runnable() {
        @Override public void run() {
            pollPlayer();
            if (!currentVideoId.isEmpty() && instance == BloodifyAudioService.this) {
                mainHandler.postDelayed(this, 400L);
            }
        }
    };

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        ensureMediaSession();
        ensureWebView();
    }

    private void ensureMediaSession() {
        if (mediaSession != null) return;
        MediaSession session = new MediaSession(this, "BloodifyMediaSession");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() {
                handlePlay();
                dispatchMediaAction("play", null);
            }
            @Override public void onPause() {
                handlePause();
                dispatchMediaAction("pause", null);
            }
            @Override public void onSkipToNext() {
                dispatchMediaAction("next", null);
            }
            @Override public void onSkipToPrevious() {
                dispatchMediaAction("prev", null);
            }
            @Override public void onSeekTo(long pos) {
                double sec = pos / 1000.0;
                handleSeek(sec);
                dispatchMediaAction("seek", sec);
            }
        });
        session.setActive(true);
        mediaSession = session;
    }

    private void dispatchMediaAction(String action, Double value) {
        mainHandler.post(() -> {
            MediaActionListener l = mediaActionListener;
            if (l != null) l.onAction(action, value);
        });
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void ensureWebView() {
        if (webView != null) return;
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            String socs = "SOCS=CAESHAgBEhJnd3NfMjAyNTAxMDEtMF9SQzEaAmVuIAEaBgiA_LyaBg; Path=/; Domain=.youtube.com; Secure";
            cm.setCookie("https://www.youtube.com", socs);
            cm.setCookie("https://m.youtube.com", socs);
            cm.flush();
        } catch (Exception ignored) {}

        PersistentWebView wv = new PersistentWebView(getApplicationContext());
        WebSettings settings = wv.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }
        wv.measure(
            View.MeasureSpec.makeMeasureSpec(412, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(732, View.MeasureSpec.EXACTLY));
        wv.layout(0, 0, 412, 732);
        wv.setWebChromeClient(new WebChromeClient());
        wv.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (request != null && request.getUrl() != null) {
                    String url = request.getUrl().toString().toLowerCase();
                    if (isAdRequest(url)) {
                        return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }
            @Override public void onPageStarted(WebView view, String url, Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                injectAdBlockScript();
            }
            @Override public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                injectAdBlockScript();
                injectBackgroundPatch();
            }
        });
        webView = wv;
    }

    private static boolean isAdRequest(String url) {
        return url.contains("doubleclick.net")
            || url.contains("googlesyndication.com")
            || url.contains("googleadservices.com")
            || url.contains("adservice.google.")
            || url.contains("/pagead/")
            || url.contains("/api/stats/ads")
            || url.contains("/ptracking")
            || url.contains("/get_midroll_info");
    }

    private void injectAdBlockScript() {
        if (webView == null) return;
        webView.evaluateJavascript(
            "(function(){"
            + "if(window.__bloodifyAdBlockV1)return;"
            + "window.__bloodifyAdBlockV1=true;"
            + "function pruneAds(obj){if(!obj||typeof obj!=='object')return obj;"
            + "try{delete obj.adPlacements;delete obj.playerAds;delete obj.adSlots;delete obj.adBreakHeartbeatParams;}catch(e){}return obj;}"
            + "try{if(window.ytInitialPlayerResponse)pruneAds(window.ytInitialPlayerResponse);"
            + "var _ytResp=window.ytInitialPlayerResponse;"
            + "Object.defineProperty(window,'ytInitialPlayerResponse',{configurable:true,get:function(){return _ytResp;},set:function(v){_ytResp=pruneAds(v);}});}catch(e){}"
            + "setInterval(function(){try{"
            + "var p=document.getElementById('movie_player');"
            + "var v=document.querySelector('video');"
            + "var ad=(p&&(p.classList.contains('ad-showing')||p.classList.contains('ad-interrupting')))||!!document.querySelector('.ad-showing,.ad-interrupting');"
            + "if(ad&&v){v.muted=true;v.playbackRate=16;if(isFinite(v.duration)&&v.duration>0)v.currentTime=Math.max(0,v.duration-0.05);"
            + "var sk=document.querySelector('.ytp-skip-ad-button,.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-ad-skip-button__text');if(sk)sk.click();}"
            + "else if(v){if(v.muted)v.muted=false;if(v.volume<0.05)v.volume=1.0;if(v.playbackRate>2)v.playbackRate=1;}"
            + "}catch(e){}},300);})();",
            null);
    }

    private void injectBackgroundPatch() {
        if (webView == null) return;
        String playCall = desiredPlaying
            ? "if(p&&p.unMute)p.unMute();if(p&&p.setVolume)p.setVolume(100);if(p&&p.playVideo)p.playVideo();if(v){v.muted=false;v.volume=1;v.play().catch(function(){});}"
            : "";
        webView.evaluateJavascript(
            "(function(){"
            + "try{"
            + "Object.defineProperty(document,'hidden',{get:function(){return false;},configurable:true});"
            + "Object.defineProperty(document,'visibilityState',{get:function(){return 'visible';},configurable:true});"
            + "window.addEventListener('visibilitychange',function(e){e.stopImmediatePropagation();},true);"
            + "document.addEventListener('visibilitychange',function(e){e.stopImmediatePropagation();},true);"
            + "window.addEventListener('pagehide',function(e){e.stopImmediatePropagation();},true);"
            + "window.addEventListener('blur',function(e){e.stopImmediatePropagation();},true);"
            + "}catch(e){}"
            + "try{var cb=document.querySelector('form[action*=\"consent\"] button,button[aria-label*=\"Accept\"],button[aria-label*=\"Reject\"]');if(cb)cb.click();}catch(e){}"
            + "var p=document.getElementById('movie_player');var v=document.querySelector('video');"
            + playCall + "})();",
            null);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            currentVideoId = "";
            hasLoadedPage = false;
            playbackGen++;
            desiredPlaying = false;
            currentIsPlaying = false;
            isLoading = false;
            isEnded = false;
            lastError = "";
            mainHandler.removeCallbacks(pollRunnable);
            if (webView != null) {
                webView.evaluateJavascript(
                    "var p=document.getElementById('movie_player');if(p&&p.stopVideo)p.stopVideo();else if(p&&p.pauseVideo)p.pauseVideo();var v=document.querySelector('video');if(v)v.pause();",
                    null);
            }
            emitState();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_PLAY_PAUSE.equals(action)) {
            if (currentIsPlaying || desiredPlaying) {
                handlePause();
                dispatchMediaAction("pause", null);
            } else {
                handlePlay();
                dispatchMediaAction("play", null);
            }
            return START_NOT_STICKY;
        }
        if (ACTION_NEXT.equals(action)) {
            dispatchMediaAction("next", null);
            return START_NOT_STICKY;
        }
        if (ACTION_PREV.equals(action)) {
            dispatchMediaAction("prev", null);
            return START_NOT_STICKY;
        }

        String videoId = intent != null && intent.getStringExtra(EXTRA_VIDEO_ID) != null
            ? intent.getStringExtra(EXTRA_VIDEO_ID).trim() : "";
        String t = intent != null ? intent.getStringExtra(EXTRA_TITLE) : null;
        String a = intent != null ? intent.getStringExtra(EXTRA_ARTIST) : null;
        if (t != null && !t.trim().isEmpty()) currentTitle = t;
        if (a != null && !a.trim().isEmpty()) currentArtist = a;
        String artwork = intent != null ? intent.getStringExtra(EXTRA_ARTWORK) : null;
        boolean autoplay = intent == null || intent.getBooleanExtra(EXTRA_AUTOPLAY, true);
        double startSec = intent != null ? intent.getDoubleExtra(EXTRA_START_SEC, 0.0) : 0.0;

        if (artwork != null && !artwork.isEmpty() && !artwork.equals(currentArtworkUrl)) {
            currentArtworkUrl = artwork;
            currentBitmap = null;
            loadArtwork(artwork);
        }

        createChannel();
        ensureMediaSession();
        startForegroundSafe();

        if (!videoId.isEmpty()) {
            loadVideoInternal(videoId, autoplay, startSec);
        }
        return START_NOT_STICKY;
    }

    private void startForegroundSafe() {
        updateMediaSessionState();
        Notification notification = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception ignored) {}
    }

    private void loadVideoInternal(String videoId, boolean autoplay, double startSec) {
        ensureWebView();
        playbackGen++;
        lastEndedGen = -1;
        isPolling = false;
        currentVideoId = videoId;
        desiredPlaying = autoplay;
        currentIsPlaying = autoplay;
        isLoading = true;
        isEnded = false;
        lastError = "";
        currentPositionSec = Math.max(0.0, startSec);
        lastKnownPosSec = currentPositionSec;
        currentDurationSec = 0.0;
        pendingSeekSec = startSec > 0.0 ? startSec : null;
        long now = SystemClock.elapsedRealtime();
        playPauseLockUntilMs = now + 2400L;
        seekLockUntilMs = 0L;
        lastProgressMs = now;
        stallRecoveryStage = 0;
        confirmedPlayingSinceResume = false;
        resumeKickCount = 0;

        int secInt = (int) startSec;
        String url = secInt > 0
            ? "https://www.youtube.com/watch?v=" + videoId + "&t=" + secInt + "s"
            : "https://www.youtube.com/watch?v=" + videoId;

        updateMediaSessionState();
        notifySafe();
        emitState();

        if (webView != null) webView.loadUrl(url);
        hasLoadedPage = true;
        mainHandler.removeCallbacks(pollRunnable);
        mainHandler.postDelayed(pollRunnable, 400L);
    }

    private void handlePlay() {
        long now = SystemClock.elapsedRealtime();
        desiredPlaying = true;
        currentIsPlaying = true;
        isEnded = false;
        isLoading = false;
        lastError = "";
        confirmedPlayingSinceResume = false;
        resumeKickCount = 0;
        playPauseLockUntilMs = now + 2400L;
        lastProgressMs = now;
        stallRecoveryStage = 0;
        if (!currentVideoId.isEmpty() && (webView == null || webView.getUrl() == null || webView.getUrl().trim().isEmpty())) {
            loadVideoInternal(currentVideoId, true, lastKnownPosSec > 0.0 ? lastKnownPosSec : currentPositionSec);
            return;
        }
        if (webView != null) {
            webView.evaluateJavascript(
                "(function(){"
                + "var p=document.getElementById('movie_player');"
                + "var v=document.querySelector('video');"
                + "if(p&&typeof p.playVideo==='function'){"
                + "  if(typeof p.unMute==='function')p.unMute();"
                + "  if(typeof p.setVolume==='function')p.setVolume(100);"
                + "  p.playVideo();"
                + "}else if(v){v.muted=false;v.volume=1;v.play().catch(function(){});}"
                + "})();",
                null);
        }
        mainHandler.removeCallbacks(pollRunnable);
        mainHandler.postDelayed(pollRunnable, 300L);
        updateMediaSessionState();
        notifySafe();
        emitState();
    }

    private void handlePause() {
        long now = SystemClock.elapsedRealtime();
        desiredPlaying = false;
        currentIsPlaying = false;
        isLoading = false;
        confirmedPlayingSinceResume = false;
        resumeKickCount = 0;
        playPauseLockUntilMs = now + 1500L;
        if (webView != null) {
            webView.evaluateJavascript(
                "(function(){"
                + "var p=document.getElementById('movie_player');"
                + "var v=document.querySelector('video');"
                + "if(p&&typeof p.pauseVideo==='function'){p.pauseVideo();}else if(v){v.pause();}"
                + "})();",
                null);
        }
        updateMediaSessionState();
        notifySafe();
        emitState();
    }

    private void handleSeek(double seconds) {
        double clamped = currentDurationSec > 0.0
            ? Math.max(0.0, Math.min(currentDurationSec, seconds))
            : Math.max(0.0, seconds);
        long now = SystemClock.elapsedRealtime();
        seekLockUntilMs = now + 2500L;
        playPauseLockUntilMs = now + 2000L;
        pendingSeekSec = clamped;
        currentPositionSec = clamped;
        lastKnownPosSec = clamped;
        isEnded = false;
        isLoading = true;
        String playTail = desiredPlaying
            ? "if(p&&p.playVideo)p.playVideo();if(v)v.play().catch(function(){});" : "";
        if (webView != null) {
            webView.evaluateJavascript(
                "var p=document.getElementById('movie_player');var v=document.querySelector('video');"
                + "if(p&&p.seekTo){p.seekTo(" + clamped + ",true);}else if(v){v.currentTime=" + clamped + ";}"
                + playTail,
                null);
        }
        updateMediaSessionState();
        notifySafe();
        emitState();
    }

    private void pollPlayer() {
        PersistentWebView wv = webView;
        if (wv == null) return;
        String expectedId = currentVideoId;
        if (expectedId.isEmpty() || isPolling) return;
        isPolling = true;
        final int gen = playbackGen;
        String expectedJson = JSONObject.quote(expectedId);
        String wantJs = desiredPlaying ? "true" : "false";

        String script =
            "(function(){try{"
            + "var expectedId=" + expectedJson + ";"
            + "var wantPlay=" + wantJs + ";"
            + "var href=(window.location&&window.location.href)?window.location.href:'';"
            + "var p=document.getElementById('movie_player');"
            + "var v=document.querySelector('video');"
            + "if(!p&&!v){var cb=document.querySelector('form[action*=\"consent\"] button,button[aria-label*=\"Accept\"],button[aria-label*=\"Reject\"]');if(cb)cb.click();return '';}"
            + "var ad=!!((p&&(p.classList.contains('ad-showing')||p.classList.contains('ad-interrupting')))||document.querySelector('.ad-showing,.ad-interrupting'));"
            + "if(ad){if(v){v.muted=true;v.playbackRate=16;if(isFinite(v.duration)&&v.duration>0)v.currentTime=Math.max(0,v.duration-0.05);}"
            + "var sk=document.querySelector('.ytp-skip-ad-button,.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-ad-skip-button__text');if(sk)sk.click();"
            + "return JSON.stringify({ad:true,t:0,d:0,s:3});}"
            + "var vData=(p&&typeof p.getVideoData==='function')?p.getVideoData():null;"
            + "var vid=(vData&&vData.video_id)?vData.video_id:'';"
            + "if(vid&&vid!==expectedId)return '';"
            + "if(!vid&&href.indexOf(expectedId)===-1)return '';"
            + "var vPlaying=!!(v&&!v.paused&&!v.ended&&v.readyState>=2);"
            + "var state=(p&&typeof p.getPlayerState==='function')?p.getPlayerState():(v?(v.ended?0:(v.paused?2:(v.readyState<3?3:1))):-1);"
            + "if(state!==1&&vPlaying)state=1;"
            + "if(state===1&&v&&v.paused)state=2;"
            + "var t=(p&&typeof p.getCurrentTime==='function')?p.getCurrentTime():(v?v.currentTime:0);"
            + "if((!isFinite(t)||t<=0)&&v&&isFinite(v.currentTime)&&v.currentTime>0)t=v.currentTime;"
            + "var d=(p&&typeof p.getDuration==='function')?p.getDuration():(v?v.duration:0);"
            + "if((!isFinite(d)||d<=0)&&v&&isFinite(v.duration)&&v.duration>0)d=v.duration;"
            + "if(wantPlay&&(state===-1||state===5||state===2)){"
            + "  if(p&&typeof p.playVideo==='function'){if(typeof p.unMute==='function')p.unMute();if(typeof p.setVolume==='function')p.setVolume(100);p.playVideo();}"
            + "  else if(v){v.muted=false;v.volume=1;v.play().catch(function(){});}"
            + "  if(state===-1){var bp=document.querySelector('.ytp-large-play-button,.player-control-play-pause-icon,button.ytp-play-button');if(bp)bp.click();}"
            + "}else if(!wantPlay&&(state===1||(v&&!v.paused))){"
            + "  if(p&&typeof p.pauseVideo==='function')p.pauseVideo();else if(v)v.pause();"
            + "}"
            + "if(wantPlay&&v&&v.muted){v.muted=false;v.volume=1;var u=document.querySelector('.ytp-unmute');if(u)u.click();}"
            + "return JSON.stringify({ad:false,t:isFinite(t)?t:0,d:isFinite(d)?d:0,s:state});"
            + "}catch(e){return '';}})();";

        wv.evaluateJavascript(script, raw -> {
            if (gen != playbackGen || !expectedId.equals(currentVideoId)) {
                isPolling = false;
                return;
            }
            try {
                handlePollResult(raw, gen);
            } catch (Exception ignored) {
            } finally {
                if (gen == playbackGen) isPolling = false;
            }
        });
    }

    private void handlePollResult(String raw, int gen) throws Exception {
        long now = SystemClock.elapsedRealtime();
        if (raw == null || raw.trim().isEmpty() || "null".equals(raw) || "\"\"".equals(raw)) {
            checkStallRecovery(currentPositionSec, now);
            return;
        }
        String jsonStr = raw.trim();
        if (jsonStr.startsWith("\"") && jsonStr.endsWith("\"")) {
            jsonStr = new JSONObject("{\"v\":" + jsonStr + "}").optString("v", "");
        }
        if (jsonStr.trim().isEmpty()) {
            checkStallRecovery(currentPositionSec, now);
            return;
        }

        JSONObject obj = new JSONObject(jsonStr);
        if (obj.optBoolean("ad", false)) {
            isLoading = true;
            emitState();
            return;
        }

        double rawT = obj.optDouble("t", 0.0);
        double t = (Double.isFinite(rawT) && rawT >= 0.0) ? rawT : 0.0;
        double rawD = obj.optDouble("d", 0.0);
        double d = (Double.isFinite(rawD) && rawD >= 0.0) ? rawD : 0.0;
        int ytState = obj.optInt("s", -1);

        boolean endedNow = ytState == 0;
        boolean isPlayingState = ytState == 1;
        boolean pausedState = ytState == 2 || ytState == 5 || ytState == -1;

        if (d > 0.0 && Math.abs(currentDurationSec - d) > 0.25) {
            currentDurationSec = d;
            lastProgressMs = now;
        }

        boolean isTimeAdvancing = Math.abs(t - currentPositionSec) >= 0.1 && pendingSeekSec == null;
        if (isTimeAdvancing || !desiredPlaying) {
            lastProgressMs = now;
            stallRecoveryStage = 0;
        }
        if (isTimeAdvancing && t > 0.0 && pendingSeekSec == null) {
            lastKnownPosSec = t;
        }

        boolean suppressZeroReset = t == 0.0 && currentPositionSec > 0.0 && (pendingSeekSec != null || ytState != 1);
        Double seekTarget = pendingSeekSec;
        if (seekTarget != null) {
            boolean reached = Math.abs(t - seekTarget) <= 2.0;
            if (reached || now >= seekLockUntilMs) {
                pendingSeekSec = null;
                if (!suppressZeroReset) {
                    currentPositionSec = (currentDurationSec > 0.0 && t > currentDurationSec) ? currentDurationSec : t;
                }
            }
        } else if (now >= seekLockUntilMs && !suppressZeroReset) {
            currentPositionSec = (currentDurationSec > 0.0 && t > currentDurationSec) ? currentDurationSec : t;
        }

        boolean buffering = d <= 0.0
            || (pendingSeekSec != null && !isPlayingState)
            || (ytState == 3 && !isPlayingState && !isTimeAdvancing)
            || (desiredPlaying && !isPlayingState && !endedNow && now < playPauseLockUntilMs && currentPositionSec <= 0.0);
        isLoading = buffering;

        if (isPlayingState) {
            confirmedPlayingSinceResume = true;
            resumeKickCount = 0;
        }

        if (now >= playPauseLockUntilMs && pendingSeekSec == null) {
            boolean playingNow = isPlayingState || (desiredPlaying && ytState == 3);
            if (desiredPlaying && ytState == 2 && !confirmedPlayingSinceResume) {
                resumeKickCount++;
                if ((resumeKickCount == 2 || resumeKickCount == 4) && webView != null) {
                    webView.evaluateJavascript(
                        "(function(){var v=document.querySelector('video');if(v){v.muted=false;v.volume=1;v.play().catch(function(){});}"
                        + "var btn=document.querySelector('.ytp-play-button,.player-control-play-pause-icon');if(btn&&v&&v.paused)btn.click();})();",
                        null);
                } else if (resumeKickCount >= 8) {
                    resumeKickCount = 0;
                    double resumeAt = lastKnownPosSec > 0.0 ? lastKnownPosSec : currentPositionSec;
                    loadVideoInternal(currentVideoId, true, resumeAt);
                    return;
                }
            } else if (currentIsPlaying != playingNow && !pausedState) {
                currentIsPlaying = playingNow;
                desiredPlaying = playingNow;
            } else if (pausedState && currentIsPlaying && !desiredPlaying) {
                currentIsPlaying = false;
            } else if (ytState == 2 && currentIsPlaying && confirmedPlayingSinceResume && d > 0.0 && !buffering) {
                currentIsPlaying = false;
                desiredPlaying = false;
            }
        }

        boolean validEnd = endedNow && d > 0.0 && (t >= d - 2.0 || lastKnownPosSec > 1.0);
        if (validEnd && lastEndedGen != gen) {
            lastEndedGen = gen;
            isEnded = true;
            isLoading = false;
            currentIsPlaying = false;
            desiredPlaying = false;
            if (webView != null) {
                webView.evaluateJavascript(
                    "var p=document.getElementById('movie_player');if(p&&p.pauseVideo)p.pauseVideo();var v=document.querySelector('video');if(v)v.pause();",
                    null);
            }
        } else if (!validEnd) {
            checkStallRecovery(t, now);
        }

        updateMediaSessionState();
        notifySafe();
        emitState();
    }

    private void checkStallRecovery(double t, long now) {
        if (!desiredPlaying || currentVideoId.isEmpty() || isEnded) return;
        long stalledMs = now - lastProgressMs;
        if (stalledMs >= 22000L && stallRecoveryStage <= 2) {
            stallRecoveryStage = 3;
            lastProgressMs = now;
            double resume = lastKnownPosSec > 0.0 ? lastKnownPosSec : currentPositionSec;
            loadVideoInternal(currentVideoId, true, resume);
            return;
        }
        if (currentDurationSec <= 0.0) {
            if (stalledMs >= 5000L && stallRecoveryStage == 0) {
                stallRecoveryStage = 1;
                injectBackgroundPatch();
            }
            return;
        }
        if (stalledMs >= 8000L && stallRecoveryStage < 2) {
            stallRecoveryStage = 2;
            if (webView != null) {
                webView.evaluateJavascript(
                    "var p=document.getElementById('movie_player');var v=document.querySelector('video');"
                    + "if(p&&p.seekTo){p.seekTo(" + t + ",true);if(p.playVideo)p.playVideo();}else if(v){v.currentTime=" + t + ";v.play().catch(function(){});}",
                    null);
            }
            return;
        }
        if (stalledMs >= 4000L && stallRecoveryStage < 1) {
            stallRecoveryStage = 1;
            if (webView != null) {
                webView.evaluateJavascript(
                    "var p=document.getElementById('movie_player');if(p&&p.unMute)p.unMute();if(p&&p.playVideo)p.playVideo();var v=document.querySelector('video');if(v){v.muted=false;v.play().catch(function(){});}",
                    null);
            }
        }
    }

    private String buildStateJson() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("playing", currentIsPlaying);
            obj.put("position", currentPositionSec);
            obj.put("duration", currentDurationSec);
            obj.put("ended", isEnded);
            obj.put("loading", isLoading);
            obj.put("error", lastError);
            return obj.toString();
        } catch (Exception e) {
            return "{\"playing\":false,\"position\":0,\"duration\":0,\"ended\":false,\"loading\":false,\"error\":\"\"}";
        }
    }

    private void emitState() {
        StateListener l = stateListener;
        if (l != null) l.onState(buildStateJson());
    }

    private void loadArtwork(String urlString) {
        artExecutor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(urlString).openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                try (InputStream stream = conn.getInputStream()) {
                    Bitmap bmp = BitmapFactory.decodeStream(stream);
                    if (bmp != null) {
                        mainHandler.post(() -> {
                            if (urlString.equals(currentArtworkUrl)) {
                                currentBitmap = bmp;
                                updateMediaSessionState();
                                notifySafe();
                            }
                        });
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private void updateMediaSessionState() {
        MediaSession session = mediaSession;
        if (session == null) return;
        long actions = PlaybackState.ACTION_PLAY
            | PlaybackState.ACTION_PAUSE
            | PlaybackState.ACTION_PLAY_PAUSE
            | PlaybackState.ACTION_SEEK_TO
            | PlaybackState.ACTION_SKIP_TO_PREVIOUS
            | PlaybackState.ACTION_SKIP_TO_NEXT;
        PlaybackState state = new PlaybackState.Builder()
            .setActions(actions)
            .setState(
                currentIsPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                (long) (currentPositionSec * 1000.0),
                currentIsPlaying ? 1.0f : 0.0f)
            .build();
        session.setPlaybackState(state);

        MediaMetadata.Builder meta = new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, currentArtist)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, (long) (currentDurationSec * 1000.0));
        if (currentBitmap != null) meta.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, currentBitmap);
        session.setMetadata(meta.build());
    }

    private void notifySafe() {
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.notify(NOTIFICATION_ID, buildNotification());
        } catch (Exception ignored) {}
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Bloodify Background Playback", NotificationManager.IMPORTANCE_LOW);
                manager.createNotificationChannel(channel);
            }
        }
    }

    private PendingIntent serviceActionIntent(String action, int requestCode) {
        Intent intent = new Intent(this, BloodifyAudioService.class);
        intent.setAction(action);
        return PendingIntent.getService(
            this, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    @SuppressWarnings("deprecation")
    private Notification buildNotification() {
        Intent openIntent = getPackageManager().getLaunchIntentForPackage(getPackageName());
        PendingIntent pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Action prevAction = new Notification.Action.Builder(
            android.R.drawable.ic_media_previous, "Previous", serviceActionIntent(ACTION_PREV, 101)).build();
        Notification.Action playPauseAction = new Notification.Action.Builder(
            currentIsPlaying ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
            currentIsPlaying ? "Pause" : "Play",
            serviceActionIntent(ACTION_PLAY_PAUSE, 102)).build();
        Notification.Action nextAction = new Notification.Action.Builder(
            android.R.drawable.ic_media_next, "Next", serviceActionIntent(ACTION_NEXT, 103)).build();

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? new Notification.Builder(this, CHANNEL_ID)
            : new Notification.Builder(this);

        Notification.MediaStyle style = new Notification.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2);
        if (mediaSession != null) style.setMediaSession(mediaSession.getSessionToken());

        builder
            .setContentTitle(currentTitle)
            .setContentText(currentArtist)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pendingIntent)
            .setOngoing(currentIsPlaying)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(prevAction)
            .addAction(playPauseAction)
            .addAction(nextAction)
            .setStyle(style);
        if (currentBitmap != null) builder.setLargeIcon(currentBitmap);
        return builder.build();
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        desiredPlaying = false;
        currentIsPlaying = false;
        mainHandler.removeCallbacks(pollRunnable);
        if (webView != null) {
            webView.evaluateJavascript("var v=document.querySelector('video');if(v)v.pause();", null);
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        hasLoadedPage = false;
        mainHandler.removeCallbacks(pollRunnable);
        if (mediaSession != null) {
            mediaSession.release();
            mediaSession = null;
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        if (instance == this) instance = null;
        super.onDestroy();
    }
}

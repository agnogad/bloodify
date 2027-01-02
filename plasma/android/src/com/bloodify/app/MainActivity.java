package com.bloodify.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.FrameLayout;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONArray;

public final class MainActivity extends Activity {
    private Engine engine;
    private Renderer renderer;
    private Services services;
    private BloodifyAudio audio;
    private BloodifyArtwork artwork;
    private BloodifySse sse;
    private BloodifyDownloads downloads;
    private FrameLayout root;
    private int stateToken;
    private int linkToken;
    private boolean stopped;
    private AlertDialog failure;
    private final Map<Integer, AlertDialog> alerts = new HashMap<>();
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        } else {
            @SuppressWarnings("deprecation")
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }

        engine = new Engine(() -> handler.post(this::showFailure));
        engine.setFramesActive(false);

        root = new FrameLayout(this) {
            @Override public void onVisibilityAggregated(boolean visible) {
                super.onVisibilityAggregated(visible);
                engine.setFramesActive(visible && hasWindowFocus());
            }
            @Override public void onWindowFocusChanged(boolean focused) {
                super.onWindowFocusChanged(focused);
                engine.setFramesActive(focused && isShown() && getWindowVisibility() == VISIBLE);
            }
        };
        root.setBackgroundColor(0xFF0A0405);

        services = new Services(this, engine);
        audio = new BloodifyAudio(this, engine);
        artwork = new BloodifyArtwork(engine);
        sse = new BloodifySse(engine);
        downloads = new BloodifyDownloads(this, engine);
        renderer = new Renderer(root, engine);

        engine.onChange = renderer::render;
        engine.onCall = (token, name, method, args) -> {
            if ("linking".equals(name) && "url".equals(method)) linkToken = token;
            handler.post(() -> call(token, name, method, args));
        };
        engine.onCancel = token -> {
            AlertDialog alert = alerts.remove(token);
            if (alert != null) alert.dismiss();
            services.cancel(token);
            audio.cancel(token);
            artwork.cancel(token);
            sse.cancel(token);
            downloads.cancel(token);
            if (token == stateToken) stateToken = 0;
            if (token == linkToken) linkToken = 0;
        };

        root.addOnLayoutChangeListener((v, l, t, r, b, pl, pt, pr, pb) -> engine.update(v));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            handler.post(() -> engine.update(root));
            return insets;
        });
        setContentView(root);
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        engine.update(root);
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        if (!engine.back()) super.onBackPressed();
    }

    @Override protected void onStart() {
        super.onStart();
        if (stopped && stateToken != 0) engine.reply(stateToken, true, 200, "active", true);
        stopped = false;
    }

    @Override protected void onStop() {
        stopped = true;
        if (stateToken != 0) engine.reply(stateToken, true, 200, "background", true);
        super.onStop();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        Uri url = intent == null ? null : intent.getData();
        if (!isSupportedLink(url)) return;
        int token = linkToken;
        if (token != 0) {
            handler.post(() -> {
                if (linkToken == token) engine.reply(token, true, 200, url.toString(), true);
            });
        }
    }

    private static boolean isSupportedLink(Uri url) {
        if (url == null) return false;
        String scheme = url.getScheme();
        return "bloodify".equals(scheme) || "youtify".equals(scheme)
            || "http".equals(scheme) || "https".equals(scheme);
    }

    private void showFailure() {
        if (isFinishing() || isDestroyed() || failure != null) return;
        if (Engine.requiresRelaunch()) {
            failure = new AlertDialog.Builder(this)
                .setTitle("Bloodify stopped responding")
                .setMessage("Close and reopen Bloodify to continue.")
                .setCancelable(false)
                .setPositiveButton("Settings", (dialog, which) -> {
                    Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()));
                    try { startActivity(intent); } catch (ActivityNotFoundException ignored) {}
                    finishAndRemoveTask();
                })
                .setNegativeButton("Close", (dialog, which) -> finishAndRemoveTask())
                .show();
            return;
        }
        failure = new AlertDialog.Builder(this)
            .setTitle("Bloodify stopped responding")
            .setMessage("Restart to continue.")
            .setCancelable(false)
            .setPositiveButton("Restart", (dialog, which) -> {
                getIntent().setData(null);
                recreate();
            })
            .setNegativeButton("Close", (dialog, which) -> finish())
            .show();
    }

    @Override protected void onDestroy() {
        if (failure != null) failure.dismiss();
        handler.removeCallbacksAndMessages(null);
        services.close();
        audio.close();
        artwork.close();
        sse.close();
        downloads.close();
        engine.close();
        super.onDestroy();
    }

    private void call(int token, String name, String method, JSONArray args) {
        if (!engine.active(token)) return;
        String text = args != null ? args.optString(0, "") : "";
        try {
            switch (name + "." + method) {
                case "linking.url":
                    if (linkToken != token) return;
                    Uri url = getIntent() != null ? getIntent().getData() : null;
                    if (getIntent() != null) getIntent().setData(null);
                    if (isSupportedLink(url) && args != null && args.optBoolean(0)) {
                        engine.reply(token, true, 200, url.toString(), true);
                    }
                    return;
                case "app.state":
                    stateToken = token;
                    return;
                case "linking.openURL":
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(text)));
                    break;
                case "haptics.play": {
                    int effect = HapticFeedbackConstants.KEYBOARD_TAP;
                    if ("heavy".equals(text)) effect = HapticFeedbackConstants.LONG_PRESS;
                    if ("select".equals(text) || "light".equals(text)) effect = HapticFeedbackConstants.CLOCK_TICK;
                    if (Build.VERSION.SDK_INT >= 30) {
                        if ("success".equals(text)) effect = HapticFeedbackConstants.CONFIRM;
                        if ("error".equals(text) || "warning".equals(text)) effect = HapticFeedbackConstants.REJECT;
                    }
                    root.performHapticFeedback(effect);
                    break;
                }
                case "share.text":
                    startActivity(Intent.createChooser(
                        new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null));
                    break;
                case "alert.ask": {
                    JSONArray choices = args.optJSONArray(2);
                    AlertDialog.Builder builder = new AlertDialog.Builder(this)
                        .setTitle(text)
                        .setMessage(args.optString(1));
                    int[] buttons = {
                        DialogInterface.BUTTON_POSITIVE,
                        DialogInterface.BUTTON_NEGATIVE,
                        DialogInterface.BUTTON_NEUTRAL
                    };
                    AlertDialog dialog = builder.create();
                    if (choices != null) {
                        for (int i = 0; i < Math.min(3, choices.length()); i++) {
                            final int index = i;
                            String label = choices.optJSONArray(i).optString(0);
                            dialog.setButton(buttons[i], label, (d, which) -> engine.reply(token, true, index, label));
                        }
                    }
                    dialog.setOnCancelListener(d -> engine.reply(token, false, 0, ""));
                    dialog.setOnDismissListener(d -> alerts.remove(token));
                    dialog.show();
                    alerts.put(token, dialog);
                    return;
                }
                case "console.log":
                    android.util.Log.d("Bloodify", text);
                    break;
                case "blood-native:screen-reader.announce":
                    root.announceForAccessibility(text);
                    break;
                default:
                    if (audio.call(token, name, method, args)) return;
                    if (artwork.call(token, name, method, args)) return;
                    if (sse.call(token, name, method, args)) return;
                    if (downloads.call(token, name, method, args)) return;
                    if (!services.call(token, name, method, args)) engine.reply(token, false, 404, "");
                    return;
            }
            if (token != 0) engine.reply(token, true, 200, "");
        } catch (Exception e) {
            if (token != 0) engine.reply(token, false, 500, "");
        }
    }
}

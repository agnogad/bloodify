package com.bloodify.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.*;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.*;
import android.view.inputmethod.*;
import android.widget.*;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.*;
import com.bloodify.app.Engine.Node;

final class Renderer {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IMAGE_POOL = Executors.newFixedThreadPool(6);
    private static final LruCache<String, Bitmap> BITMAP_CACHE = new LruCache<String, Bitmap>(
            (int) Math.min(32 * 1024, Math.max(8 * 1024, Runtime.getRuntime().maxMemory() / 1024 / 8))) {
        @Override protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getByteCount() / 1024);
        }
    };

    private final FrameLayout root;
    private final Engine engine;
    private final float density;
    private final Map<Integer, View> views = new HashMap<>();
    private final Map<Integer, Node> live = new HashMap<>();
    private final Set<Integer> mounted = new HashSet<>();
    private final ArrayList<Node> layoutListeners = new ArrayList<>();
    private final ArrayList<View> orderedViews = new ArrayList<>();
    private final java.nio.ByteBuffer layoutCache = java.nio.ByteBuffer.allocateDirect(256 * 1024);
    private FrameLayout.LayoutParams[] params = new FrameLayout.LayoutParams[32];
    private View[] targets = new View[16];
    private int[] ends = new int[16];
    private int groups;
    private boolean needsDetails;
    private int[] pixels = new int[0];
    private float[] geometry = new float[0];
    private final Map<Integer, RectF> frames = new HashMap<>();
    private int provenance;
    private boolean rendering;

    Renderer(FrameLayout root, Engine engine) {
        this.root = root;
        this.engine = engine;
        density = root.getResources().getDisplayMetrics().density;
        engine.onMeasure = id -> {
            View view = views.get(id);
            if (view == null) return null;
            int[] at = new int[2], origin = new int[2];
            view.getLocationInWindow(at);
            root.getLocationInWindow(origin);
            float x = (at[0] - origin[0]) / density, y = (at[1] - origin[1]) / density;
            return new RectF(x, y, x + view.getWidth() / density, y + view.getHeight() / density);
        };
        engine.onCommand = this::command;
    }

    boolean back() { return engine.back(); }
    private int px(float dp) { return Math.round(dp * density); }

    private static int num(Node n, String k, int fallback) {
        Object val = n.props.get(k);
        return val instanceof Number ? ((Number) val).intValue() : fallback;
    }

    private static String str(Node n, String k) {
        Object val = n.props.get(k);
        return val instanceof String ? (String) val : "";
    }

    private static float dp(Node n, String k, float fallback) {
        Object val = n.props.get(k);
        return val instanceof Number ? ((Number) val).floatValue() : fallback;
    }

    private static Map<String, Object> data(Object... values) {
        Map<String, Object> map = new HashMap<>();
        for (int i = 0; i < values.length; i += 2) map.put((String) values[i], values[i + 1]);
        return map;
    }

    private void send(Node node, String name, Object... args) {
        if (live.get(node.id) == node && !rendering) engine.step(name, node.id, data(args));
    }

    private boolean touch(Node node, MotionEvent ev) {
        String event;
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: event = "topTouchStart"; break;
            case MotionEvent.ACTION_MOVE: event = "topTouchMove"; break;
            case MotionEvent.ACTION_UP: event = "topTouchEnd"; break;
            case MotionEvent.ACTION_CANCEL: event = "topTouchCancel"; break;
            default: return true;
        }
        int[] at = new int[2];
        root.getLocationOnScreen(at);
        List<?> touches = Collections.singletonList(data(
            "identifier", 1,
            "pageX", (ev.getRawX() - at[0]) / density,
            "pageY", (ev.getRawY() - at[1]) / density));
        boolean active = ev.getActionMasked() <= 2 && ev.getActionMasked() != MotionEvent.ACTION_UP;
        send(node, event, "changedTouches", touches, "touches", active ? touches : Collections.emptyList());
        return true;
    }

    private void command(int id, String name, JSONArray args) {
        View v = views.get(id);
        if (v == null) return;
        InputMethodManager ime = root.getContext().getSystemService(InputMethodManager.class);
        switch (name) {
            case "focus":
                v.requestFocus();
                if (ime != null) ime.showSoftInput(v, 0);
                break;
            case "blur":
                v.clearFocus();
                if (ime != null) ime.hideSoftInputFromWindow(v.getWindowToken(), 0);
                break;
            case "setTextAndSelection":
                if (v instanceof Field) ((Field) v).set(args.optString(1, ""), args.optInt(2, -1), args.optInt(3, -1));
                break;
            case "setValue": case "setNativeValue":
                if (v instanceof Switch) ((Switch) v).setChecked(args.optBoolean(0));
                break;
            case "scrollTo": case "scrollToEnd": {
                int x = px((float) args.optDouble(0, 0)), y = px((float) args.optDouble(1, 0));
                boolean end = name.equals("scrollToEnd"), animate = args.optBoolean(end ? 0 : 2);
                if (v instanceof ScrollView) {
                    View content = ((ScrollView) v).getChildAt(0);
                    if (end && content != null) y = content.getHeight();
                    if (animate) ((ScrollView) v).smoothScrollTo(x, y); else v.scrollTo(x, y);
                } else if (v instanceof HorizontalScrollView) {
                    View content = ((HorizontalScrollView) v).getChildAt(0);
                    if (end && content != null) x = content.getWidth();
                    if (animate) ((HorizontalScrollView) v).smoothScrollTo(x, y); else v.scrollTo(x, y);
                }
                break;
            }
            default: break;
        }
    }

    private final class Field extends EditText {
        int edits;
        final int plainInput;
        boolean internal;
        boolean didAutoFocus;
        boolean currentMulti;
        int currentIme = -1;
        int currentMaxLen = -1;
        String currentHint = null;
        int currentHintColor = 0;

        Field(Node n) {
            super(root.getContext());
            currentMulti = Boolean.TRUE.equals(n.props.get("multiline"));
            setSingleLine(!currentMulti);
            plainInput = getInputType();
            setBackground(null);
            setPadding(0, 0, 0, 0);
            set(n.props.get("text") instanceof String ? str(n, "text") : "", -1, -1);
            setOnFocusChangeListener((v, f) -> send(n, f ? "topFocus" : "topBlur"));
            setOnEditorActionListener((v, a, e) -> {
                send(n, "topSubmitEditing");
                return false;
            });
            addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                public void onTextChanged(CharSequence s, int start, int before, int count) {}
                public void afterTextChanged(Editable s) {
                    if (!internal) send(n, "topChange", "eventCount", ++edits, "text", s.toString());
                }
            });
        }

        void set(String text, int start, int end) {
            internal = true;
            if (!text.contentEquals(getText())) {
                setText(text);
                if (start < 0 || end < 0) setSelection(length());
            }
            if (start >= 0 && end >= 0) setSelection(Math.min(start, length()), Math.min(end, length()));
            internal = false;
        }
    }

    private final class PictureView extends ImageView {
        final Node node;
        String currentUri = "";
        int loadGen = 0;

        PictureView(Context context, Node node) {
            super(context);
            this.node = node;
            setScaleType(ScaleType.CENTER_CROP);
        }

        void bind(Node n) {
            String mode = str(n, "resizeMode");
            switch (mode) {
                case "contain": setScaleType(ScaleType.FIT_CENTER); break;
                case "stretch": setScaleType(ScaleType.FIT_XY); break;
                case "center": setScaleType(ScaleType.CENTER_INSIDE); break;
                default: setScaleType(ScaleType.CENTER_CROP); break;
            }
            int tint = num(n, "tintColor", 0);
            if (tint != 0) setColorFilter(tint, PorterDuff.Mode.SRC_IN);
            else clearColorFilter();

            String uri = extractUri(n.props.get("source"));
            if (uri.equals(currentUri)) return;
            currentUri = uri;
            int gen = ++loadGen;
            if (uri.isEmpty()) {
                setImageDrawable(null);
                return;
            }
            Bitmap cached = BITMAP_CACHE.get(uri);
            if (cached != null) {
                setImageBitmap(cached);
                if (Boolean.TRUE.equals(n.props.get("shouldNotifyLoadEvents"))) send(n, "topLoad");
                return;
            }
            setImageDrawable(null);
            if (!uri.startsWith("http://") && !uri.startsWith("https://")) {
                Bitmap asset = loadAssetBitmap(getContext(), uri);
                if (asset != null) {
                    BITMAP_CACHE.put(uri, asset);
                    setImageBitmap(asset);
                    if (Boolean.TRUE.equals(n.props.get("shouldNotifyLoadEvents"))) send(n, "topLoad");
                } else if (Boolean.TRUE.equals(n.props.get("shouldNotifyLoadEvents"))) {
                    send(n, "topError");
                }
                return;
            }
            IMAGE_POOL.execute(() -> {
                Bitmap bmp = fetchBitmap(uri);
                MAIN.post(() -> {
                    if (loadGen != gen || !uri.equals(currentUri)) return;
                    if (bmp != null) {
                        BITMAP_CACHE.put(uri, bmp);
                        setImageBitmap(bmp);
                        if (Boolean.TRUE.equals(n.props.get("shouldNotifyLoadEvents"))) send(n, "topLoad");
                    } else if (Boolean.TRUE.equals(n.props.get("shouldNotifyLoadEvents"))) {
                        send(n, "topError");
                    }
                });
            });
        }
    }

    private static String extractUri(Object source) {
        if (source instanceof String) return ((String) source).trim();
        if (source instanceof JSONArray) {
            JSONArray arr = (JSONArray) source;
            if (arr.length() > 0) {
                JSONObject first = arr.optJSONObject(0);
                if (first != null) return first.optString("uri", "").trim();
            }
        } else if (source instanceof JSONObject) {
            return ((JSONObject) source).optString("uri", "").trim();
        }
        return "";
    }

    private static Bitmap loadAssetBitmap(Context context, String name) {
        String clean = name.startsWith("asset:") ? name.substring(6) : name;
        String base = clean;
        String ext = "";
        int dot = clean.lastIndexOf('.');
        if (dot > 0) {
            base = clean.substring(0, dot);
            ext = clean.substring(dot);
        }
        String[] candidates = { base + "@3x" + ext, base + "@2x" + ext, clean };
        for (String candidate : candidates) {
            try (InputStream in = context.getAssets().open(candidate)) {
                Bitmap bmp = BitmapFactory.decodeStream(in);
                if (bmp != null) return bmp;
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static Bitmap fetchBitmap(String urlString) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlString);
            for (int hop = 0; hop < 5; hop++) {
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(10000);
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36");
                int code = conn.getResponseCode();
                String loc = conn.getHeaderField("Location");
                if (loc != null && (code == 301 || code == 302 || code == 303 || code == 307 || code == 308)) {
                    conn.disconnect();
                    url = new URL(url, loc);
                    continue;
                }
                if (code < 200 || code >= 300) return null;
                try (InputStream in = conn.getInputStream()) {
                    return BitmapFactory.decodeStream(in);
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private final class DragStart {
        final Node node;
        final int slop = ViewConfiguration.get(root.getContext()).getScaledTouchSlop();
        float initial;
        boolean dragging;

        DragStart(Node node) { this.node = node; }

        void track(MotionEvent event, float position, boolean intercepted) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                initial = position;
                dragging = false;
            } else if (action == MotionEvent.ACTION_MOVE && !dragging &&
                       (intercepted || Math.abs(position - initial) > slop)) {
                dragging = true;
                send(node, "topScrollBeginDrag");
            }
        }
    }

    private static boolean measureContent(View child) {
        ViewGroup.LayoutParams p = child.getLayoutParams();
        if (p.width < 0 || p.height < 0) return false;
        child.measure(View.MeasureSpec.makeMeasureSpec(p.width, View.MeasureSpec.EXACTLY),
                      View.MeasureSpec.makeMeasureSpec(p.height, View.MeasureSpec.EXACTLY));
        return true;
    }

    private FrameLayout scrollView(Context context, Node n) {
        DragStart drag = new DragStart(n);
        if (n.kind.equals("ScrollView")) return new ScrollView(context) {
            @Override protected void measureChildWithMargins(View child, int w, int usedW, int h, int usedH) {
                if (!measureContent(child)) super.measureChildWithMargins(child, w, usedW, h, usedH);
            }
            @Override public boolean onInterceptTouchEvent(MotionEvent e) {
                boolean handled = super.onInterceptTouchEvent(e);
                if (handled || e.getActionMasked() == MotionEvent.ACTION_DOWN) drag.track(e, e.getY(), true);
                return handled;
            }
            @Override public boolean onTouchEvent(MotionEvent e) {
                drag.track(e, e.getY(), false);
                return super.onTouchEvent(e);
            }
        };
        return new HorizontalScrollView(context) {
            @Override protected void measureChildWithMargins(View child, int w, int usedW, int h, int usedH) {
                if (!measureContent(child)) super.measureChildWithMargins(child, w, usedW, h, usedH);
            }
            @Override public boolean onInterceptTouchEvent(MotionEvent e) {
                boolean handled = super.onInterceptTouchEvent(e);
                if (handled || e.getActionMasked() == MotionEvent.ACTION_DOWN) drag.track(e, e.getX(), true);
                return handled;
            }
            @Override public boolean onTouchEvent(MotionEvent e) {
                drag.track(e, e.getX(), false);
                return super.onTouchEvent(e);
            }
        };
    }

    private View create(Node n) {
        Context context = root.getContext();
        View view;
        switch (n.kind) {
            case "RNSVGSvgViewAndroid": view = new Vector(context, n); break;
            case "Image": view = new PictureView(context, n); break;
            case "Paragraph": view = new TextView(context); break;
            case "AndroidTextInput": return new Field(n);
            case "AndroidSwitch": {
                Switch control = new Switch(context);
                control.setOnCheckedChangeListener((v, on) -> send(n, "topChange", "value", on));
                return control;
            }
            case "AndroidProgressBar": return new ProgressBar(context);
            case "ScrollView": case "AndroidHorizontalScrollView": {
                FrameLayout scroll = scrollView(context, n);
                scroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> {
                    View content = scroll.getChildAt(0);
                    if (content == null) return;
                    send(n, "topScroll",
                         "contentOffset", data("x", x / density, "y", y / density),
                         "layoutMeasurement", data("width", v.getWidth() / density, "height", v.getHeight() / density),
                         "contentSize", data("width", content.getWidth() / density, "height", content.getHeight() / density));
                });
                return scroll;
            }
            default: view = new FrameLayout(context);
        }
        view.setOnTouchListener((v, e) -> touch(n, e));
        return view;
    }

    private static boolean hasRichChildren(Node n) {
        for (Node child : n.children) {
            if ("VirtualText".equals(child.kind)) return true;
        }
        return false;
    }

    private static String plainContents(Node n) {
        if (n.kind.equals("RawText")) return str(n, "text");
        if (n.children.size() == 1) return plainContents(n.children.get(0));
        StringBuilder text = new StringBuilder();
        for (Node child : n.children) text.append(plainContents(child));
        return text.toString();
    }

    private CharSequence richContents(Node n) {
        if (!hasRichChildren(n)) return plainContents(n);
        SpannableStringBuilder sb = new SpannableStringBuilder();
        appendSpans(sb, n);
        return sb;
    }

    private void appendSpans(SpannableStringBuilder sb, Node n) {
        for (Node child : n.children) {
            if ("RawText".equals(child.kind)) {
                sb.append(str(child, "text"));
            } else if ("VirtualText".equals(child.kind)) {
                int start = sb.length();
                appendSpans(sb, child);
                int end = sb.length();
                if (end > start) {
                    int color = num(child, "color", 0);
                    if (color != 0) sb.setSpan(new ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    float size = dp(child, "fontSize", 0);
                    if (size > 0) sb.setSpan(new AbsoluteSizeSpan(px(size)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    String weight = str(child, "fontWeight");
                    if (weight.equals("700") || weight.equals("800") || weight.equals("900") || weight.equals("600")) {
                        sb.setSpan(new StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                }
            }
        }
    }

    private void appearance(Node n, View v) {
        v.setAlpha(dp(n, "opacity", 1));
        v.setTranslationZ(px(dp(n, "zIndex", 0)));
        float[] t = (float[]) n.props.get("transform");
        v.setTranslationX(t == null ? 0 : px(t[0]));
        v.setTranslationY(t == null ? 0 : px(t[1]));
        v.setScaleX(t == null ? 1 : t[2]);
        v.setScaleY(t == null ? 1 : t[2]);
        v.setRotation(t == null ? 0 : t[3]);
    }

    private static GradientDrawable.Orientation gradientOrientation(float angle) {
        float a = ((angle % 360f) + 360f) % 360f;
        if (a < 22.5f || a >= 337.5f) return GradientDrawable.Orientation.BOTTOM_TOP;
        if (a < 67.5f) return GradientDrawable.Orientation.BL_TR;
        if (a < 112.5f) return GradientDrawable.Orientation.LEFT_RIGHT;
        if (a < 157.5f) return GradientDrawable.Orientation.TL_BR;
        if (a < 202.5f) return GradientDrawable.Orientation.TOP_BOTTOM;
        if (a < 247.5f) return GradientDrawable.Orientation.TR_BL;
        if (a < 292.5f) return GradientDrawable.Orientation.RIGHT_LEFT;
        return GradientDrawable.Orientation.BR_TL;
    }

    private void update(Node n, View v, long box, boolean retained) {
        Map<String, Object> props = n.props;
        for (Map.Entry<String, Object> prop : props.entrySet()) {
            Object val = prop.getValue();
            if (val instanceof Float || val instanceof String) BloodLayout.style(box, prop.getKey(), val.toString());
        }
        if (retained && engine.updates != null && !engine.updates.contains(n)) {
            if (v.getClass() == FrameLayout.class || v instanceof PictureView) return;
            if (v.getClass() == TextView.class) {
                TextView label = (TextView) v;
                CharSequence value = richContents(n);
                if (!value.toString().contentEquals(label.getText())) label.setText(value);
                BloodLayout.measure(box, v);
                return;
            }
        }
        v.setContentDescription((String) props.get("accessibilityLabel"));
        v.setVisibility("none".equals(props.get("display")) ? View.GONE : View.VISIBLE);
        appearance(n, v);

        float baseRadius = dp(n, "borderRadius", 0);
        boolean hasRadius = baseRadius > 0
            || dp(n, "borderTopLeftRadius", 0) > 0
            || dp(n, "borderTopRightRadius", 0) > 0
            || dp(n, "borderBottomRightRadius", 0) > 0
            || dp(n, "borderBottomLeftRadius", 0) > 0;
        float strokeW = dp(n, "borderWidth", 0);
        if (strokeW <= 0) {
            strokeW = Math.max(
                Math.max(dp(n, "borderTopWidth", 0), dp(n, "borderBottomWidth", 0)),
                Math.max(dp(n, "borderLeftWidth", 0), dp(n, "borderRightWidth", 0)));
        }
        boolean hasBg = props.containsKey("backgroundColor")
            || strokeW > 0
            || props.containsKey("experimental_backgroundImage")
            || (hasRadius && ("hidden".equals(props.get("overflow")) || v instanceof PictureView));

        if (hasBg && !(v instanceof Switch)) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(num(n, "backgroundColor", Color.TRANSPARENT));
            if (strokeW > 0) {
                bg.setStroke(Math.max(1, px(strokeW)), num(n, "borderColor", Color.TRANSPARENT));
            }
            if (props.get("experimental_backgroundImage") instanceof Map) {
                Map<?, ?> gr = (Map<?, ?>) props.get("experimental_backgroundImage");
                int from = gr.get("from") instanceof Number ? ((Number) gr.get("from")).intValue() : Color.TRANSPARENT;
                int to = gr.get("to") instanceof Number ? ((Number) gr.get("to")).intValue() : Color.TRANSPARENT;
                float angle = gr.get("angle") instanceof Number ? ((Number) gr.get("angle")).floatValue() : 180f;
                bg.setColors(new int[]{ from, to });
                bg.setOrientation(gradientOrientation(angle));
            }
            float[] radii = new float[8];
            int i = 0;
            for (String corner : new String[]{"TopLeft", "TopRight", "BottomRight", "BottomLeft"}) {
                float r = px(dp(n, "border" + corner + "Radius", baseRadius));
                radii[i++] = r;
                radii[i++] = r;
            }
            bg.setCornerRadii(radii);
            v.setBackground(bg);
            boolean clipOutline = hasRadius && ("hidden".equals(props.get("overflow")) || v instanceof PictureView);
            v.setClipToOutline(clipOutline);
        } else if (!(v instanceof Switch)) {
            v.setBackground(null);
            v.setClipToOutline(false);
        }

        if (v instanceof PictureView) {
            ((PictureView) v).bind(n);
        } else if (v instanceof Vector) {
            v.invalidate();
        } else if (v instanceof ProgressBar) {
            int tint = num(n, "color", 0xFFE50914);
            ((ProgressBar) v).setIndeterminateTintList(ColorStateList.valueOf(tint));
        } else if (v instanceof TextView && !(v instanceof Switch)) {
            TextView text = (TextView) v;
            text.setIncludeFontPadding(false);
            float size = dp(n, "fontSize", 14);
            text.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size);
            text.setTextColor(num(n, "color", Color.WHITE));
            String font = str(n, "fontFamily");
            Typeface face = font.contains("mono") ? Typeface.MONOSPACE
                : font.contains("serif") ? Typeface.SERIF : Typeface.DEFAULT;
            String weight = str(n, "fontWeight");
            boolean italic = "italic".equals(props.get("fontStyle"));
            if (weight.matches("[1-9]00")) {
                face = Typeface.create(face, Integer.parseInt(weight), italic);
            } else if (italic) {
                face = Typeface.create(face, Typeface.ITALIC);
            }
            if (text instanceof Field) {
                Field field = (Field) text;
                boolean multi = Boolean.TRUE.equals(props.get("multiline"));
                if (multi != field.currentMulti) {
                    field.currentMulti = multi;
                    field.setSingleLine(!multi);
                }
                int type = field.plainInput;
                String kb = str(n, "keyboardType");
                if (Boolean.TRUE.equals(props.get("secureTextEntry"))) {
                    type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
                } else if ("email-address".equals(kb)) {
                    type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS;
                } else if ("number-pad".equals(kb)) {
                    type = InputType.TYPE_CLASS_NUMBER;
                } else if ("decimal-pad".equals(kb)) {
                    type = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL;
                } else if ("phone-pad".equals(kb)) {
                    type = InputType.TYPE_CLASS_PHONE;
                } else if ("url".equals(kb)) {
                    type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI;
                }
                if (multi) type |= InputType.TYPE_TEXT_FLAG_MULTI_LINE;
                if (field.getInputType() != type) {
                    int selStart = field.getSelectionStart();
                    int selEnd = field.getSelectionEnd();
                    field.setInputType(type);
                    if (selStart >= 0 && selEnd >= 0) {
                        field.setSelection(Math.min(selStart, field.length()), Math.min(selEnd, field.length()));
                    }
                }
                String rk = str(n, "returnKeyType");
                int imeAction = ("search".equals(rk) ? EditorInfo.IME_ACTION_SEARCH
                    : "send".equals(rk) ? EditorInfo.IME_ACTION_SEND
                    : "go".equals(rk) ? EditorInfo.IME_ACTION_GO
                    : "next".equals(rk) ? EditorInfo.IME_ACTION_NEXT
                    : EditorInfo.IME_ACTION_DONE) | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
                if (field.currentIme != imeAction) {
                    field.currentIme = imeAction;
                    field.setImeOptions(imeAction);
                }
                if (Boolean.TRUE.equals(props.get("autoFocus")) && !field.didAutoFocus) {
                    field.didAutoFocus = true;
                    field.post(() -> {
                        field.requestFocus();
                        InputMethodManager imm = root.getContext().getSystemService(InputMethodManager.class);
                        if (imm != null) imm.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
                    });
                }
            }
            text.setTypeface(face);
            String deco = str(n, "textDecorationLine");
            int pf = text.getPaintFlags() & ~(Paint.UNDERLINE_TEXT_FLAG | Paint.STRIKE_THRU_TEXT_FLAG);
            if ("underline".equals(deco)) pf |= Paint.UNDERLINE_TEXT_FLAG;
            else if ("line-through".equals(deco)) pf |= Paint.STRIKE_THRU_TEXT_FLAG;
            text.setPaintFlags(pf);
            text.setLetterSpacing(dp(n, "letterSpacing", 0) / Math.max(1, size));
            int hGravity = "center".equals(props.get("textAlign")) ? Gravity.CENTER_HORIZONTAL
                : "right".equals(props.get("textAlign")) ? Gravity.END : Gravity.START;
            int vGravity = (text instanceof Field && Boolean.TRUE.equals(props.get("multiline")))
                ? Gravity.TOP : Gravity.CENTER_VERTICAL;
            text.setGravity(hGravity | vGravity);
            if (text instanceof Field) {
                Field field = (Field) text;
                String hint = str(n, "placeholder");
                if (!hint.equals(field.currentHint)) {
                    field.currentHint = hint;
                    field.setHint(hint);
                }
                int hintColor = num(n, "placeholderTextColor", 0xFF888888);
                if (hintColor != field.currentHintColor) {
                    field.currentHintColor = hintColor;
                    field.setHintTextColor(hintColor);
                }
                boolean editable = !Boolean.FALSE.equals(props.get("editable"));
                if (field.isEnabled() != editable) field.setEnabled(editable);
                int limit = num(n, "maxLength", 0);
                if (limit != field.currentMaxLen) {
                    field.currentMaxLen = limit;
                    field.setFilters(limit > 0 ? new InputFilter[]{ new InputFilter.LengthFilter(limit) } : new InputFilter[0]);
                }
            } else {
                CharSequence label = richContents(n);
                if (!label.toString().contentEquals(text.getText()) || label instanceof Spanned) text.setText(label);
                int lines = num(n, "numberOfLines", 0);
                text.setMaxLines(lines == 0 ? Integer.MAX_VALUE : lines);
                text.setEllipsize(lines > 0 ? TextUtils.TruncateAt.END : null);
                int line = px(dp(n, "lineHeight", 0));
                text.setLineSpacing(0, 1);
                if (line > 0) {
                    text.setLineHeight(line);
                    text.setMinHeight(line);
                } else {
                    text.setMinHeight(0);
                }
            }
            BloodLayout.measure(box, v);
        } else if (v instanceof Switch) {
            Switch toggle = (Switch) v;
            toggle.setChecked(Boolean.TRUE.equals(props.get("on")));
            toggle.setEnabled(!Boolean.FALSE.equals(props.get("enabled")));
            toggle.setTrackTintList(ColorStateList.valueOf(num(n, "trackTintColor", 0xFF777777)));
            toggle.setThumbTintList(ColorStateList.valueOf(num(n, "thumbTintColor", Color.WHITE)));
            BloodLayout.measure(box, v);
        } else if (v instanceof ScrollView || v instanceof HorizontalScrollView) {
            v.setVerticalScrollBarEnabled(!Boolean.FALSE.equals(props.get("showsVerticalScrollIndicator")));
            v.setHorizontalScrollBarEnabled(!Boolean.FALSE.equals(props.get("showsHorizontalScrollIndicator")));
        }

        if (v instanceof FrameLayout && !(v instanceof ScrollView) && !(v instanceof HorizontalScrollView)) {
            ((FrameLayout) v).setClipChildren("hidden".equals(props.get("overflow")));
        }
    }

    private long build(Node n, ViewGroup parent, int index) {
        View view = views.get(n.id);
        boolean retained = live.get(n.id) == n;
        if (!retained) {
            if (view != null) discard(n.id);
            view = create(n);
            views.put(n.id, view);
            live.put(n.id, n);
        }
        if (view.getParent() != parent) {
            if (view.getParent() != null) ((ViewGroup) view.getParent()).removeView(view);
            if (parent instanceof ScrollView || parent instanceof HorizontalScrollView) parent.removeAllViews();
            parent.addView(view, index);
        }
        long box = BloodLayout.create();
        if (box == 0) throw new OutOfMemoryError("Layout node");
        try {
            return populate(n, view, box, retained);
        } catch (RuntimeException | Error failure) {
            BloodLayout.free(box);
            throw failure;
        }
    }

    private long populate(Node n, View view, long box, boolean retained) {
        mounted.add(n.id);
        Node listener = Boolean.TRUE.equals(n.props.get("onLayout")) ? n : null;
        layoutListeners.add(listener);
        needsDetails |= listener != null || view instanceof TextView;
        boolean plainLeaf = view.getClass() == FrameLayout.class && n.children.isEmpty()
                && view.getParent().getClass() == FrameLayout.class;
        if (!needsDetails) group(view, plainLeaf ? (View) view.getParent() : view, orderedViews.size());
        orderedViews.add(view);
        update(n, view, box, retained);
        if (!(view instanceof FrameLayout)) return box;
        FrameLayout container = (FrameLayout) view;
        JSONObject nav = (JSONObject) n.props.get("navStateRequest");
        String selected = nav == null ? "" : nav.optString("selectedScreenKey");
        boolean sheet = "formSheet".equals(str(n, "stackPresentation"));
        Node visibleHeader = null;
        int next = 0;
        boolean reorder = false;
        Node foreground = null;
        if ("RNSScreenStack".equals(n.kind)) {
            for (Node screen : n.children) {
                if ("RNSScreen".equals(screen.kind) && dp(screen, "sheetLargestUndimmedDetent", -1) < 0) foreground = screen;
            }
        }
        for (Node child : n.children) {
            if (child.kind.equals("RNSScreenStackHeaderConfig")) {
                if (sheet || !Boolean.TRUE.equals(child.props.get("hidden"))) visibleHeader = child;
                continue;
            }
            boolean tab = child.kind.equals("RNSTabsScreenAndroid");
            if (tab && !str(child, "screenKey").equals(selected)) continue;
            long sub = build(child, container, next++);
            BloodLayout.add(box, sub);
            View part = views.get(child.id);
            if ("RNSScreen".equals(child.kind)) {
                if (child == foreground) foreground = null;
                part.setImportantForAccessibility(foreground == null
                    ? View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                    : View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            }
            if (container.getChildAt(next - 1) != part) reorder = true;
            if (reorder) part.bringToFront();
            if (tab) BloodLayout.style(sub, "bottom", Integer.toString(58 + bottomInset()));
        }
        if (visibleHeader != null) header(container, n, visibleHeader, box, sheet);
        else if (container.getTag() instanceof View) {
            container.removeView((View) container.getTag());
            container.setTag(null);
        }
        if (n.kind.equals("RNSTabsHostAndroid")) tabs(container, n, selected);
        return box;
    }

    @SuppressWarnings("deprecation")
    private int topInset() {
        WindowInsets insets = root.getRootWindowInsets();
        if (insets == null) return 0;
        if (Build.VERSION.SDK_INT >= 30) {
            return insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()).top;
        }
        return insets.getSystemWindowInsetTop();
    }

    @SuppressWarnings("deprecation")
    private int bottomInset() {
        WindowInsets insets = root.getRootWindowInsets();
        if (insets == null) return 0;
        int raw = Build.VERSION.SDK_INT >= 30
            ? insets.getInsets(WindowInsets.Type.systemBars()).bottom
            : insets.getStableInsetBottom();
        return Math.round(raw / density);
    }

    private void header(FrameLayout container, Node n, Node header, long box, boolean sheet) {
        int inset = sheet ? 0 : topInset();
        if (sheet) {
            JSONArray stops = (JSONArray) n.props.get("sheetAllowedDetents");
            double size = stops == null ? 0.92 : stops.optDouble(0, 0.92);
            BloodLayout.style(box, "top", (100 * (1 - size)) + "%");
            GradientDrawable sheetBg = new GradientDrawable();
            sheetBg.setColor(0xFF1A080C);
            sheetBg.setStroke(px(1), 0x44C8102E);
            float r = px(24);
            sheetBg.setCornerRadii(new float[]{ r, r, r, r, 0, 0, 0, 0 });
            container.setBackground(sheetBg);
            container.setClipToOutline(true);
            container.setElevation(px(16));
        }
        BloodLayout.style(box, "paddingTop", Float.toString((sheet ? 44 : 52) + inset / density));

        LinearLayout bar = container.getTag() instanceof LinearLayout ? (LinearLayout) container.getTag() : null;
        if (bar == null) {
            if (container.getTag() instanceof View) container.removeView((View) container.getTag());
            bar = new LinearLayout(root.getContext());
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            container.addView(bar);
            container.setTag(bar);
        }
        bar.removeAllViews();
        if (!sheet) {
            bar.setBackgroundColor(num(header, "backgroundColor", 0xFF0A0405));
            bar.setPadding(px(4), inset, px(12), 0);
            bar.setLayoutParams(new FrameLayout.LayoutParams(-1, px(52) + inset, Gravity.TOP));
        } else {
            bar.setBackgroundColor(Color.TRANSPARENT);
            bar.setPadding(px(8), px(6), px(8), 0);
            bar.setLayoutParams(new FrameLayout.LayoutParams(-1, px(44), Gravity.TOP));
        }

        if (sheet) {
            View spacer = new View(root.getContext());
            bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
            TextView closeBtn = new TextView(root.getContext());
            closeBtn.setText("×");
            closeBtn.setGravity(Gravity.CENTER);
            closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 26);
            closeBtn.setTextColor(0xFFE8D5D8);
            closeBtn.setContentDescription("Close");
            closeBtn.setOnClickListener(v -> back());
            bar.addView(closeBtn, new LinearLayout.LayoutParams(px(40), px(40)));
        } else {
            TextView backBtn = new TextView(root.getContext());
            backBtn.setText("‹");
            backBtn.setGravity(Gravity.CENTER);
            backBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 32);
            backBtn.setTextColor(num(header, "color", 0xFFE50914));
            backBtn.setContentDescription("Back");
            backBtn.setOnClickListener(v -> back());
            bar.addView(backBtn, new LinearLayout.LayoutParams(px(44), px(44)));

            String title = str(header, "title");
            if (!title.isEmpty()) {
                TextView titleView = new TextView(root.getContext());
                titleView.setText(title);
                titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
                titleView.setTypeface(Typeface.create(Typeface.DEFAULT, 700, false));
                titleView.setTextColor(num(header, "titleColor", Color.WHITE));
                titleView.setSingleLine(true);
                titleView.setEllipsize(TextUtils.TruncateAt.END);
                titleView.setPadding(px(4), 0, px(8), 0);
                bar.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1f));
            }
        }
        bar.bringToFront();
    }

    private void tabs(FrameLayout container, Node n, String selected) {
        LinearLayout bar = container.getTag() instanceof LinearLayout ? (LinearLayout) container.getTag() : null;
        int bgColor = 0xFF0E0507;
        int activeColor = 0xFFE50914;
        int inactiveColor = 0xFF9E878D;
        for (Node child : n.children) {
            Object rawApp = child.props.get("standardAppearance");
            if (rawApp instanceof JSONObject) {
                JSONObject app = (JSONObject) rawApp;
                if (app.has("tabBarBackgroundColor")) bgColor = app.optInt("tabBarBackgroundColor", bgColor);
                JSONObject sel = app.optJSONObject("selected");
                if (sel != null && sel.has("tabBarItemIconColor")) {
                    activeColor = sel.optInt("tabBarItemIconColor", activeColor);
                }
                break;
            }
        }
        if (bar == null) {
            bar = new LinearLayout(root.getContext());
            bar.setOrientation(LinearLayout.HORIZONTAL);
            container.addView(bar);
            container.setTag(bar);
        }
        GradientDrawable barBg = new GradientDrawable();
        barBg.setColor(bgColor);
        bar.setBackground(barBg);
        bar.setElevation(px(8));
        bar.removeAllViews();
        int bottom = bottomInset();
        bar.setLayoutParams(new FrameLayout.LayoutParams(-1, px(58 + bottom), Gravity.BOTTOM));
        bar.setPadding(0, px(4), 0, px(bottom));

        for (Node child : n.children) {
            String key = str(child, "screenKey");
            boolean isSelected = key.equals(selected);
            int tint = isSelected ? activeColor : inactiveColor;

            LinearLayout item = new LinearLayout(root.getContext());
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setOnClickListener(v -> send(n, "topTabSelected",
                "selectedScreenKey", key,
                "provenance", ++provenance,
                "actionOrigin", "user"));

            String iconName = str(child, "imageIconResource");
            if (!iconName.isEmpty()) {
                String cacheKey = "tab:" + iconName;
                Bitmap iconBmp = BITMAP_CACHE.get(cacheKey);
                if (iconBmp == null) {
                    iconBmp = loadAssetBitmap(root.getContext(), iconName);
                    if (iconBmp != null) BITMAP_CACHE.put(cacheKey, iconBmp);
                }
                if (iconBmp != null) {
                    ImageView iv = new ImageView(root.getContext());
                    iv.setImageBitmap(iconBmp);
                    iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    iv.setColorFilter(tint, PorterDuff.Mode.SRC_IN);
                    LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(px(22), px(22));
                    ip.bottomMargin = px(2);
                    item.addView(iv, ip);
                }
            }

            TextView label = new TextView(root.getContext());
            label.setText(str(child, "title"));
            label.setGravity(Gravity.CENTER);
            label.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
            label.setTypeface(Typeface.create(Typeface.DEFAULT, isSelected ? 700 : 500, false));
            label.setTextColor(tint);
            label.setSingleLine(true);
            item.addView(label);

            bar.addView(item, new LinearLayout.LayoutParams(0, -1, 1f));
        }
        bar.bringToFront();
    }

    private boolean solve(long tree) {
        float w = root.getWidth() / density, h = root.getHeight() / density;
        if (needsDetails) return BloodLayout.layout(tree, w, h, layoutCache);
        int count = layoutListeners.size();
        if (pixels.length / 4 < count) pixels = new int[Math.max(count * 4, pixels.length * 2)];
        return BloodLayout.solvePixels(tree, w, h, layoutCache, pixels, count, density);
    }

    private void place(long tree) {
        int count = layoutListeners.size();
        if (!needsDetails) {
            placePixels();
            return;
        }
        if (geometry.length / 8 < count) geometry = new float[Math.max(count * 8, geometry.length * 2)];
        if (!BloodLayout.frames(tree, geometry, count)) throw new IllegalStateException("Layout tree mismatch");
        for (int i = 0; i < count; i++) place(layoutListeners.get(i), orderedViews.get(i), geometry, i * 8);
    }

    private void group(View view, View target, int index) {
        if (index == params.length) params = Arrays.copyOf(params, index * 2);
        params[index] = (FrameLayout.LayoutParams) view.getLayoutParams();
        if (groups == 0 || targets[groups - 1] != target) {
            if (groups == targets.length) {
                targets = Arrays.copyOf(targets, groups * 2);
                ends = Arrays.copyOf(ends, groups * 2);
            }
            targets[groups++] = target;
        }
        ends[groups - 1] = index + 1;
    }

    private void placePixels() {
        int[] f = pixels;
        FrameLayout.LayoutParams[] batch = params;
        int i = 0;
        for (int g = 0; g < groups; g++) {
            int end = ends[g];
            boolean changed = false;
            for (; i < end; i++) {
                FrameLayout.LayoutParams p = batch[i];
                int offset = i * 4;
                int left = f[offset], top = f[offset + 1], width = f[offset + 2], height = f[offset + 3];
                if (p.width == width && p.height == height && p.leftMargin == left && p.topMargin == top) continue;
                p.width = width;
                p.height = height;
                p.leftMargin = left;
                p.topMargin = top;
                changed = true;
            }
            if (changed) targets[g].requestLayout();
        }
    }

    private void place(Node n, View v, float[] f, int offset) {
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) v.getLayoutParams();
        int width = px(f[offset + 2]), height = px(f[offset + 3]), left = px(f[offset + 0]), top = px(f[offset + 1]);
        if (p.width != width || p.height != height || p.leftMargin != left || p.topMargin != top) {
            p.width = width;
            p.height = height;
            p.leftMargin = left;
            p.topMargin = top;
            v.requestLayout();
        }
        if (v instanceof TextView && !(v instanceof Switch)) {
            int l = px(f[offset + 4]), t = px(f[offset + 5]), r = px(f[offset + 6]), b = px(f[offset + 7]);
            if (v.getPaddingLeft() != l || v.getPaddingTop() != t || v.getPaddingRight() != r || v.getPaddingBottom() != b) {
                v.setPadding(l, t, r, b);
            }
        }
        if (n != null) {
            float x = f[offset + 0], y = f[offset + 1], w = f[offset + 2], h = f[offset + 3];
            RectF rect = new RectF(x, y, x + w, y + h);
            if (!rect.equals(frames.put(n.id, rect))) root.post(() -> {
                if (rect.equals(frames.get(n.id))) {
                    send(n, "topLayout", "layout", data("x", x, "y", y, "width", w, "height", h));
                }
            });
        }
    }

    private void discard(int id) {
        View view = views.remove(id);
        if (view != null && view.getParent() != null) ((ViewGroup) view.getParent()).removeView(view);
        live.remove(id);
        frames.remove(id);
    }

    private int renderedWidth = -1, renderedHeight = -1, renderedTop, renderedBottom;

    private boolean repaint(List<Node> changes) {
        if (changes == null || changes.isEmpty() || root.getWidth() != renderedWidth || root.getHeight() != renderedHeight ||
            topInset() != renderedTop || bottomInset() != renderedBottom) return false;
        for (Node n : changes) {
            if (live.get(n.id) != n || views.get(n.id) == null || views.get(n.id).getClass() != FrameLayout.class ||
                "formSheet".equals(str(n, "stackPresentation")) || n.props.containsKey("experimental_backgroundImage")) return false;
            if ((n.props.containsKey("backgroundColor") || n.props.containsKey("borderWidth")) &&
                !(views.get(n.id).getBackground() instanceof GradientDrawable)) return false;
        }
        for (Node n : changes) {
            View view = views.get(n.id);
            appearance(n, view);
            if (!n.props.containsKey("backgroundColor") && !n.props.containsKey("borderWidth")) view.setBackground(null);
            else ((GradientDrawable) view.getBackground()).setColor(num(n, "backgroundColor", Color.TRANSPARENT));
        }
        return true;
    }

    void render() {
        if (repaint(engine.paintChanges)) return;
        renderedWidth = -1;
        rendering = true;
        try {
            mounted.clear();
            int next = 0;
            for (Node n : engine.roots) {
                long tree = 0;
                try {
                    tree = build(n, root, next++);
                    if (solve(tree)) {
                        place(tree);
                        renderedWidth = root.getWidth();
                        renderedHeight = root.getHeight();
                        renderedTop = topInset();
                        renderedBottom = bottomInset();
                    } else {
                        android.util.Log.e("Bloodify", "Layout failed for root " + n.id);
                    }
                } finally {
                    needsDetails = false;
                    if (groups != 0) {
                        Arrays.fill(params, 0, ends[groups - 1], null);
                        Arrays.fill(targets, 0, groups, null);
                        groups = 0;
                    }
                    layoutListeners.clear();
                    orderedViews.clear();
                    if (tree != 0) BloodLayout.free(tree);
                }
            }
            for (int id : new ArrayList<>(views.keySet())) {
                if (!mounted.contains(id)) discard(id);
            }
        } finally {
            rendering = false;
        }
    }

    private static final class Vector extends View {
        private static final Pattern TOKEN = Pattern.compile("[a-zA-Z]|[-+]?(?:[0-9]*\\.[0-9]+|[0-9]+\\.?)(?:[eE][-+]?[0-9]+)?");
        final Node node;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Vector(Context context, Node node) {
            super(context);
            this.node = node;
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = dp(node, "vbWidth", 0), h = dp(node, "vbHeight", 0);
            if (w <= 0 || h <= 0 || getWidth() <= 0 || getHeight() <= 0) return;
            int currentColor = num(node, "color", Color.WHITE);
            String align = str(node, "align");
            int meetOrSlice = num(node, "meetOrSlice", 0);

            canvas.save();
            if ("none".equals(align)) {
                canvas.scale(getWidth() / w, getHeight() / h);
            } else {
                float sx = getWidth() / w, sy = getHeight() / h;
                float s = meetOrSlice == 1 ? Math.max(sx, sy) : Math.min(sx, sy);
                canvas.translate((getWidth() - s * w) * 0.5f, (getHeight() - s * h) * 0.5f);
                canvas.scale(s, s);
            }
            canvas.translate(-dp(node, "minX", 0), -dp(node, "minY", 0));
            drawChildren(canvas, node.children, currentColor, 1f);
            canvas.restore();
        }

        private void drawChildren(Canvas canvas, List<Node> children, int currentColor, float parentAlpha) {
            for (Node child : children) {
                float alpha = parentAlpha * dp(child, "opacity", 1f);
                if ("RNSVGGroup".equals(child.kind)) {
                    drawChildren(canvas, child.children, currentColor, alpha);
                    continue;
                }
                Path path = new Path();
                if ("RNSVGRect".equals(child.kind)) {
                    float x = dp(child, "x", 0), y = dp(child, "y", 0);
                    float rx = dp(child, "rx", 0), ry = dp(child, "ry", rx);
                    path.addRoundRect(x, y, x + dp(child, "width", 0), y + dp(child, "height", 0), rx, ry, Path.Direction.CW);
                } else if ("RNSVGCircle".equals(child.kind)) {
                    path.addCircle(dp(child, "cx", 0), dp(child, "cy", 0), dp(child, "r", 0), Path.Direction.CW);
                } else if ("RNSVGLine".equals(child.kind)) {
                    path.moveTo(dp(child, "x1", 0), dp(child, "y1", 0));
                    path.lineTo(dp(child, "x2", 0), dp(child, "y2", 0));
                } else if ("RNSVGPath".equals(child.kind)) {
                    if (!parse(str(child, "d"), path)) continue;
                } else {
                    continue;
                }

                if (child.props.containsKey("fillRule") && num(child, "fillRule", 1) == 0) {
                    path.setFillType(Path.FillType.EVEN_ODD);
                }

                int fillColor = resolveBrush(child.props.get("fill"), currentColor);
                if (fillColor != 0 && !"RNSVGLine".equals(child.kind)) {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(applyOpacity(fillColor, alpha * dp(child, "fillOpacity", 1f)));
                    canvas.drawPath(path, paint);
                }

                int strokeColor = resolveBrush(child.props.get("stroke"), currentColor);
                if (strokeColor != 0) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(dp(child, "strokeWidth", 1f));
                    int cap = num(child, "strokeLinecap", 0);
                    paint.setStrokeCap(cap == 1 ? Paint.Cap.ROUND : cap == 2 ? Paint.Cap.SQUARE : Paint.Cap.BUTT);
                    int join = num(child, "strokeLinejoin", 0);
                    paint.setStrokeJoin(join == 1 ? Paint.Join.ROUND : join == 2 ? Paint.Join.BEVEL : Paint.Join.MITER);
                    paint.setColor(applyOpacity(strokeColor, alpha * dp(child, "strokeOpacity", 1f)));
                    canvas.drawPath(path, paint);
                }
            }
        }

        private static int resolveBrush(Object brush, int currentColor) {
            if (brush == null) return 0;
            if (brush instanceof Number) return ((Number) brush).intValue();
            if ("currentColor".equals(brush)) return currentColor;
            return 0;
        }

        private static int applyOpacity(int color, float opacity) {
            if (opacity >= 0.999f) return color;
            if (opacity <= 0f) return 0;
            int a = Math.round(((color >>> 24) & 0xFF) * opacity);
            return (Math.max(0, Math.min(255, a)) << 24) | (color & 0x00FFFFFF);
        }

        private static boolean parse(String path, Path out) {
            Matcher tokens = TOKEN.matcher(path);
            float x = 0, y = 0, sx = 0, sy = 0, cx = 0, cy = 0, qx = 0, qy = 0;
            char op = 0, prevOp = 0;
            while (tokens.find()) {
                String token = tokens.group();
                if (Character.isLetter(token.charAt(0))) {
                    op = token.charAt(0);
                    if (op == 'Z' || op == 'z') {
                        out.close();
                        x = sx;
                        y = sy;
                        prevOp = op;
                        continue;
                    }
                    if (!tokens.find()) return true;
                    token = tokens.group();
                }
                char upper = Character.toUpperCase(op);
                boolean relative = upper != op;
                float dx = relative ? x : 0, dy = relative ? y : 0;
                int count;
                switch (upper) {
                    case 'M': case 'L': case 'T': count = 2; break;
                    case 'V': case 'H': count = 1; break;
                    case 'S': case 'Q': count = 4; break;
                    case 'C': count = 6; break;
                    case 'A': count = 7; break;
                    default: return false;
                }
                float[] values = new float[count];
                for (int i = 0; i < count; i++) {
                    if (i > 0 && !tokens.find()) return false;
                    String v = i == 0 ? token : tokens.group();
                    if (Character.isLetter(v.charAt(0))) return false;
                    values[i] = Float.parseFloat(v);
                }
                float endX = upper == 'V' ? x : dx + values[Math.max(0, count - 2)];
                float endY = upper == 'H' ? y : dy + values[count - 1];
                if (upper == 'M') {
                    out.moveTo(endX, endY);
                    sx = endX;
                    sy = endY;
                    op = relative ? 'l' : 'L';
                } else if (upper == 'C' || upper == 'S') {
                    boolean prevCubic = prevOp == 'C' || prevOp == 'c' || prevOp == 'S' || prevOp == 's';
                    float c1 = upper == 'S' ? (prevCubic ? 2 * x - cx : x) : dx + values[0];
                    float c2 = upper == 'S' ? (prevCubic ? 2 * y - cy : y) : dy + values[1];
                    cx = dx + values[count - 4];
                    cy = dy + values[count - 3];
                    out.cubicTo(c1, c2, cx, cy, endX, endY);
                } else if (upper == 'Q' || upper == 'T') {
                    boolean prevQuad = prevOp == 'Q' || prevOp == 'q' || prevOp == 'T' || prevOp == 't';
                    qx = upper == 'T' ? (prevQuad ? 2 * x - qx : x) : dx + values[0];
                    qy = upper == 'T' ? (prevQuad ? 2 * y - qy : y) : dy + values[1];
                    out.quadTo(qx, qy, endX, endY);
                } else if (upper == 'A') {
                    float u = endX - x, v = endY - y;
                    float chord = (float) Math.hypot(u, v);
                    if (chord > 0) {
                        float r = Math.max(Math.abs(values[0]), chord / 2);
                        float offset = (float) Math.sqrt(Math.max(0, r * r - chord * chord / 4)) / chord
                            * (values[3] == values[4] ? -1 : 1);
                        float mx = (x + endX) / 2 - v * offset, my = (y + endY) / 2 + u * offset;
                        float start = (float) Math.toDegrees(Math.atan2(y - my, x - mx));
                        float sweep = (float) Math.toDegrees(Math.atan2(endY - my, endX - mx)) - start;
                        if (values[4] != 0 && sweep < 0) sweep += 360;
                        if (values[4] == 0 && sweep > 0) sweep -= 360;
                        out.arcTo(mx - r, my - r, mx + r, my + r, start, sweep, false);
                    }
                } else {
                    out.lineTo(endX, endY);
                }
                prevOp = op;
                x = endX;
                y = endY;
                if (upper != 'C' && upper != 'S') { cx = x; cy = y; }
                if (upper != 'Q' && upper != 'T') { qx = x; qy = y; }
            }
            return true;
        }
    }
}

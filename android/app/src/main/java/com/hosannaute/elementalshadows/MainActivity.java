package com.hosannaute.elementalshadows;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.graphics.Rect;
import android.view.ActionMode;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import java.util.Arrays;

import androidx.webkit.WebViewAssetLoader;

public class MainActivity extends Activity {
    private static final String ENTRY_URL = "https://appassets.androidplatform.net/assets/www/index.html";
    private static final long BACK_DEBOUNCE_MS = 180L;
    private static final long BACK_EVAL_TIMEOUT_MS = 600L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WebView webView;
    private Vibrator vibrator;
    private WifiDuelManager wifiDuelManager;
    private WebViewAssetLoader assetLoader;
    private OnBackInvokedCallback backInvokedCallback;

    // Haptics run on a dedicated background thread so JS -> native calls never block
    // the WebView JavaBridge thread on Binder IPC during chaotic combat / tap spam.
    private HandlerThread hapticThread;
    private volatile Handler hapticHandler;
    private volatile boolean hasVibratorCached = false;
    private volatile long lastPulseAt = 0L;
    private volatile String cachedPackSeed = null;
    private static final long HAPTIC_MIN_GAP_MS = 32L;

    private static boolean sDataDirInitialized = false;
    private boolean webViewPaused = false;
    private int renderCrashCount = 0;
    private long lastRenderCrashAt = 0L;
    private boolean backEvalPending = false;
    private long lastBackHandledAt = 0L;
    private final Runnable backWatchdogRunnable = () -> backEvalPending = false;
    private final Runnable renderRecoveryRunnable = () -> {
        if (!isFinishing() && !isDestroyed() && webView == null) {
            initWebView();
            applyImmersiveFullscreen();
        }
    };

    private static final String PACK_PREFS = "es_pack_prefs";
    private static final String PACK_SEED_KEY = "pack_seed_v1";
    private static final String SAFE32 = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";

    private String getOrCreateNativePackSeed() {
        try {
            android.content.SharedPreferences prefs = getApplicationContext()
                    .getSharedPreferences(PACK_PREFS, Context.MODE_PRIVATE);
            String existing = prefs.getString(PACK_SEED_KEY, null);
            if (existing != null && existing.length() == 4) {
                return existing;
            }
            java.security.SecureRandom rng = new java.security.SecureRandom();
            StringBuilder sb = new StringBuilder(4);
            // Even index on first char marks authentic Android APK download pack
            sb.append(SAFE32.charAt((rng.nextInt(16)) * 2));
            sb.append(SAFE32.charAt(rng.nextInt(32)));
            sb.append(SAFE32.charAt(rng.nextInt(32)));
            sb.append(SAFE32.charAt(rng.nextInt(32)));
            String created = sb.toString();
            prefs.edit().putString(PACK_SEED_KEY, created).apply();
            return created;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private class HapticBridge {
        @JavascriptInterface
        public void pulse(int ms, int amp) {
            try {
                final Vibrator vib = vibrator;
                final Handler h = hapticHandler;
                if (vib == null || h == null || !hasVibratorCached) return;
                long now = SystemClock.uptimeMillis();
                if (now - lastPulseAt < HAPTIC_MIN_GAP_MS) return;
                lastPulseAt = now;
                final int dur = Math.max(8, Math.min(220, ms));
                final int strength = Math.max(20, Math.min(255, amp));
                h.post(() -> {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            vib.vibrate(VibrationEffect.createOneShot(dur, strength));
                        } else {
                            @SuppressWarnings("deprecation")
                            long d = dur;
                            vib.vibrate(d);
                        }
                    } catch (Throwable ignored) { }
                });
            } catch (Throwable ignored) { }
        }

        @JavascriptInterface
        public String getPackSeed() {
            String seed = cachedPackSeed;
            if (seed == null || seed.isEmpty()) {
                seed = getOrCreateNativePackSeed();
                cachedPackSeed = seed;
            }
            return seed;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (vm != null) vibrator = vm.getDefaultVibrator();
            } else {
                @SuppressWarnings("deprecation")
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                vibrator = v;
            }
        } catch (Throwable ignored) {
            vibrator = null;
        }
        try {
            hasVibratorCached = vibrator != null && vibrator.hasVibrator();
        } catch (Throwable ignored) {
            hasVibratorCached = false;
        }
        try {
            hapticThread = new HandlerThread("es-haptics");
            hapticThread.setDaemon(true);
            hapticThread.start();
            hapticHandler = new Handler(hapticThread.getLooper());
        } catch (Throwable ignored) {
            hapticHandler = null;
        }
        cachedPackSeed = getOrCreateNativePackSeed();

        try {
            Window window = getWindow();
            if (window != null) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    WindowManager.LayoutParams lp = window.getAttributes();
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                    window.setAttributes(lp);
                }
            }
        } catch (Throwable ignored) { }

        // Register Android 13-16 (targetSdk 35) Predictive Back callback (L-2)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                backInvokedCallback = this::handleSystemBack;
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        backInvokedCallback
                );
            } catch (Throwable ignored) {
                backInvokedCallback = null;
            }
        }

        // Proactively disable Chromium WebView background GPU/WebGL overhead on low-RAM Android devices
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !sDataDirInitialized) {
                // Keep single-process WebView memory footprint lean and never call twice per process
                sDataDirInitialized = true;
                WebView.setDataDirectorySuffix("es_dojo");
            }
        } catch (Throwable ignored) { }

        assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        try {
            wifiDuelManager = new WifiDuelManager(this);
        } catch (Throwable ignored) {
            wifiDuelManager = null;
        }
        initWebView();
        Window w = getWindow();
        if (w != null && w.getDecorView() != null) {
            w.getDecorView().post(this::applyImmersiveFullscreen);
        } else {
            applyImmersiveFullscreen();
        }
    }

    private final class DojoWebView extends WebView {
        private int lastExclW = -1;
        private int lastExclH = -1;

        DojoWebView(Context ctx) {
            super(ctx);
        }

        @Override
        public ActionMode startActionMode(ActionMode.Callback callback) {
            return null;
        }

        @Override
        public ActionMode startActionMode(ActionMode.Callback callback, int type) {
            return null;
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            updateGestureExclusion(w, h);
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            super.onLayout(changed, left, top, right, bottom);
            if (changed) {
                updateGestureExclusion(right - left, bottom - top);
            }
        }

        private void updateGestureExclusion(int w, int h) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || w <= 0 || h <= 0) return;
            if (w == lastExclW && h == lastExclH) return;
            lastExclW = w;
            lastExclH = h;
            try {
                int top = Math.max(0, h - dp(180));
                int sideW = Math.min(w / 2, dp(220));
                if (sideW <= 0 || top >= h) return;
                Rect leftRect = new Rect(0, top, sideW, h);
                Rect rightRect = new Rect(Math.max(sideW, w - sideW), top, w, h);
                setSystemGestureExclusionRects(Arrays.asList(leftRect, rightRect));
            } catch (Throwable ignored) { }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void initWebView() {
        try {
            // Activity context: an ApplicationContext WebView crashes with BadTokenException when
            // Chromium tries to show a popup / selection handle / magnifier window (long press or
            // frantic multi-finger tapping). The WebView is destroyed in onDestroy, so no leak.
            WebView wv;
            try {
                wv = new DojoWebView(this);
            } catch (Throwable fallback) {
                wv = new DojoWebView(getApplicationContext());
            }
            wv.setBackgroundColor(Color.parseColor("#0b0908"));
            wv.setOverScrollMode(View.OVER_SCROLL_NEVER);
            wv.setHorizontalScrollBarEnabled(false);
            wv.setVerticalScrollBarEnabled(false);
            wv.setFocusable(true);
            wv.setFocusableInTouchMode(true);
            // Frantic tapping must never trigger native long-press text selection / ActionMode,
            // view click sounds, or view-level haptics (all add main-thread work per tap).
            wv.setLongClickable(false);
            wv.setOnLongClickListener(v -> true);
            wv.setHapticFeedbackEnabled(false);
            wv.setSoundEffectsEnabled(false);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    wv.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
                    wv.setDefaultFocusHighlightEnabled(false);
                    wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true);
                } catch (Throwable ignored) { }
            }

            WebSettings settings = wv.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setMediaPlaybackRequiresUserGesture(false);
            settings.setUseWideViewPort(true);
            settings.setLoadWithOverviewMode(true);
            settings.setBuiltInZoomControls(false);
            settings.setDisplayZoomControls(false);
            settings.setSupportZoom(false);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try { settings.setSafeBrowsingEnabled(false); } catch (Throwable ignored) { }
            }

            wv.addJavascriptInterface(new HapticBridge(), "AndroidHaptics");
            if (wifiDuelManager != null) {
                wv.addJavascriptInterface(wifiDuelManager, "AndroidWifiDuel");
            }

            wv.setWebChromeClient(new WebChromeClient() {
                @Override
                public boolean onConsoleMessage(android.webkit.ConsoleMessage cm) {
                    return true;
                }

                @Override
                public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                    if (result != null) result.confirm();
                    return true;
                }

                @Override
                public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                    if (result != null) result.cancel();
                    return true;
                }

                @Override
                public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, JsPromptResult result) {
                    if (result != null) result.cancel();
                    return true;
                }
            });

            wv.setWebViewClient(new WebViewClient() {
                @Override
                public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                    try {
                        if (assetLoader == null || request == null || request.getUrl() == null) return null;
                        return assetLoader.shouldInterceptRequest(request.getUrl());
                    } catch (Throwable ignored) {
                        return null;
                    }
                }

                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    Uri uri = request != null ? request.getUrl() : null;
                    return uri == null || !"appassets.androidplatform.net".equals(uri.getHost());
                }

                @Override
                public void onPageFinished(WebView view, String url) {
                    super.onPageFinished(view, url);
                    if (renderCrashCount > 0 && SystemClock.elapsedRealtime() - lastRenderCrashAt > 30000L) {
                        renderCrashCount = 0;
                    }
                    if (wifiDuelManager != null && view == webView && url != null && url.startsWith("https://appassets.androidplatform.net/")) {
                        try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                WebMessagePort[] ports = view.createWebMessageChannel();
                                if (ports != null && ports.length >= 2) {
                                    wifiDuelManager.attachWebMessagePort(ports[0]);
                                    view.postWebMessage(new WebMessage("__es_wifi_port", new WebMessagePort[]{ports[1]}), Uri.parse(ENTRY_URL));
                                }
                            }
                        } catch (Throwable ignored) { }
                    }
                }

                @Override
                @android.annotation.TargetApi(Build.VERSION_CODES.O)
                public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                    if (view != webView) return true;
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastRenderCrashAt > 60000L) {
                        renderCrashCount = 1;
                    } else {
                        renderCrashCount++;
                    }
                    lastRenderCrashAt = now;
                    backEvalPending = false;
                    mainHandler.removeCallbacks(backWatchdogRunnable);
                    if (wifiDuelManager != null) wifiDuelManager.disconnect();
                    detachAndDestroyWebView();

                    if (isFinishing() || isDestroyed()) {
                        return true;
                    }
                    if (renderCrashCount <= 4) {
                        mainHandler.removeCallbacks(renderRecoveryRunnable);
                        mainHandler.postDelayed(renderRecoveryRunnable, 180L);
                    } else {
                        // Graceful native recovery screen when WebView crashes > 4 times in succession (L-5)
                        runOnUiThread(() -> {
                            if (!isFinishing() && !isDestroyed()) {
                                showRenderRecoveryFallback();
                                applyImmersiveFullscreen();
                            }
                        });
                    }
                    return true;
                }
            });

            webView = wv;
            webViewPaused = false;
            if (wifiDuelManager != null) wifiDuelManager.attachWebView(wv);
            setContentView(wv);
            try { wv.resumeTimers(); } catch (Throwable ignored) { }
            wv.loadUrl(ENTRY_URL);
        } catch (Throwable t) {
            detachAndDestroyWebView();
            if (!isFinishing() && !isDestroyed()) {
                showRenderRecoveryFallback();
            }
        }
    }

    private void showRenderRecoveryFallback() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#0b0908"));
        int pad = dp(28);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("ELEMENTAL SHADOWS");
        title.setTextColor(Color.parseColor("#f6dcb2"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.SERIF, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);

        TextView msg = new TextView(this);
        msg.setText("Android reclaimed graphics memory multiple times. Tap Relaunch Dojo to restore the arena.");
        msg.setTextColor(Color.parseColor("#d8c6ac"));
        msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        msg.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        msgLp.topMargin = dp(10);
        msgLp.bottomMargin = dp(20);
        msg.setLayoutParams(msgLp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);

        Button retryBtn = createStyledButton("RELAUNCH DOJO", true);
        retryBtn.setOnClickListener(v -> {
            if (!isFinishing() && !isDestroyed()) {
                renderCrashCount = 0;
                initWebView();
                applyImmersiveFullscreen();
            }
        });

        Button exitBtn = createStyledButton("EXIT", false);
        LinearLayout.LayoutParams exitLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        exitLp.leftMargin = dp(14);
        exitBtn.setLayoutParams(exitLp);
        exitBtn.setOnClickListener(v -> finish());

        btnRow.addView(retryBtn);
        btnRow.addView(exitBtn);
        root.addView(title);
        root.addView(msg);
        root.addView(btnRow);
        setContentView(root);
    }

    private Button createStyledButton(String label, boolean primary) {
        Button b = new Button(this);
        b.setAllCaps(true);
        b.setText(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTypeface(Typeface.SERIF, Typeface.BOLD);
        b.setTextColor(primary ? Color.parseColor("#180c06") : Color.parseColor("#f6dcb2"));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(6));
        bg.setColor(primary ? Color.parseColor("#e6a93c") : Color.parseColor("#1e1611"));
        bg.setStroke(dp(1), Color.parseColor("#e6c07b"));
        b.setBackground(bg);
        b.setPadding(dp(20), dp(11), dp(20), dp(11));
        return b;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()
        ));
    }

    private void detachAndDestroyWebView() {
        WebView wv = webView;
        webView = null;
        if (wifiDuelManager != null) {
            wifiDuelManager.attachWebMessagePort(null);
            wifiDuelManager.attachWebView(null);
        }
        if (wv != null) {
            try {
                wv.stopLoading();
                wv.onPause();
                wv.removeJavascriptInterface("AndroidHaptics");
                wv.removeJavascriptInterface("AndroidWifiDuel");
                wv.setWebChromeClient(null);
                wv.setWebViewClient(new WebViewClient());
                if (wv.getParent() instanceof ViewGroup) {
                    ((ViewGroup) wv.getParent()).removeView(wv);
                }
                wv.removeAllViews();
                wv.destroy();
            } catch (Throwable ignored) { }
        }
    }

    private void applyImmersiveFullscreen() {
        try {
            Window w = getWindow();
            if (w == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                w.setDecorFitsSystemWindows(false);
                WindowInsetsController controller = w.getInsetsController();
                if (controller != null) {
                    controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            } else {
                View decor = w.getDecorView();
                if (decor == null) return;
                @SuppressWarnings("deprecation")
                int flags = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
                decor.setSystemUiVisibility(flags);
            }
        } catch (Throwable ignored) { }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersiveFullscreen();
    }

    private void pauseWebViewIfNeeded() {
        if (webView != null && !webViewPaused) {
            webViewPaused = true;
            try {
                webView.evaluateJavascript("window.onAndroidLifecycle && window.onAndroidLifecycle('pause')", null);
                webView.onPause();
                webView.pauseTimers();
            } catch (Throwable ignored) { }
        }
    }

    private void resumeWebViewIfNeeded() {
        if (webView != null) {
            if (webViewPaused) {
                webViewPaused = false;
                try {
                    webView.onResume();
                    webView.resumeTimers();
                    webView.evaluateJavascript("window.onAndroidLifecycle && window.onAndroidLifecycle('resume')", null);
                } catch (Throwable ignored) { }
            } else {
                try {
                    webView.onResume();
                    webView.resumeTimers();
                } catch (Throwable ignored) { }
            }
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        resumeWebViewIfNeeded();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumeWebViewIfNeeded();
        if (wifiDuelManager != null) {
            try { wifiDuelManager.onResume(); } catch (Throwable ignored) { }
        }
        applyImmersiveFullscreen();
    }

    @Override
    protected void onPause() {
        boolean keepAliveForWifi = (wifiDuelManager != null && wifiDuelManager.hasActiveSession());
        if (wifiDuelManager != null) {
            try { wifiDuelManager.onPause(); } catch (Throwable ignored) { }
        }
        if (!keepAliveForWifi) {
            pauseWebViewIfNeeded();
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        pauseWebViewIfNeeded();
        super.onStop();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (webView != null && level >= TRIM_MEMORY_RUNNING_MODERATE) {
            try {
                if (level >= TRIM_MEMORY_RUNNING_LOW) webView.clearCache(false);
                webView.evaluateJavascript("window.onAndroidMemoryTrim && window.onAndroidMemoryTrim(" + level + ")", null);
            } catch (Throwable ignored) { }
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        if (webView != null) {
            try {
                webView.clearCache(false);
                webView.evaluateJavascript("window.onAndroidMemoryTrim && window.onAndroidMemoryTrim(80)", null);
            } catch (Throwable ignored) { }
        }
    }

    private void handleSystemBack() {
        if (isFinishing() || isDestroyed()) return;
        long now = SystemClock.uptimeMillis();
        if (backEvalPending || (now - lastBackHandledAt < BACK_DEBOUNCE_MS)) {
            return;
        }
        WebView wv = webView;
        if (wv != null) {
            backEvalPending = true;
            mainHandler.postDelayed(backWatchdogRunnable, BACK_EVAL_TIMEOUT_MS);
            try {
                wv.evaluateJavascript(
                        "(function(){ return window.onAndroidBack ? Boolean(window.onAndroidBack()) : false; })()",
                        value -> {
                            mainHandler.removeCallbacks(backWatchdogRunnable);
                            backEvalPending = false;
                            lastBackHandledAt = SystemClock.uptimeMillis();
                            if (!"true".equals(value) && !isFinishing() && !isDestroyed()) {
                                finish();
                            }
                        }
                );
            } catch (Throwable t) {
                mainHandler.removeCallbacks(backWatchdogRunnable);
                backEvalPending = false;
                finish();
            }
        } else {
            finish();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        handleSystemBack();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(backWatchdogRunnable);
        mainHandler.removeCallbacks(renderRecoveryRunnable);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backInvokedCallback != null) {
            try {
                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backInvokedCallback);
            } catch (Throwable ignored) { }
            backInvokedCallback = null;
        }
        if (wifiDuelManager != null) {
            wifiDuelManager.destroy();
            wifiDuelManager = null;
        }
        detachAndDestroyWebView();
        Handler h = hapticHandler;
        hapticHandler = null;
        if (h != null) h.removeCallbacksAndMessages(null);
        if (hapticThread != null) {
            try { hapticThread.quitSafely(); } catch (Throwable ignored) { }
            hapticThread = null;
        }
        super.onDestroy();
    }
}

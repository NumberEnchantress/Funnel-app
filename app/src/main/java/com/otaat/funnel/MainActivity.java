package com.otaat.funnel;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.app.PictureInPictureParams;
import android.app.RemoteAction;
import android.content.BroadcastReceiver;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.util.Log;
import android.util.Rational;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.ScriptHandler;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The YouTube screen: YouTube's phone site in a WebView, with the One Thing At A Time engine injected
 * at document start, and the Next / Later / Queue bar drawn by the app below the page.
 */
public class MainActivity extends Activity implements Bridge.Host {
    private static final int REQ_FOLDER = 1;

    private final App app = App.get();
    private WebView web;
    private FrameLayout root, barFrame;
    private LinearLayout bar, buttons;
    private TextView status, message, countChip, folderChip;
    private Button back, next, later, queue, undo;
    private TextView pageBack;
    private View customView;
    private WebChromeClient.CustomViewCallback customCallback;
    private ScriptHandler script;
    private String scriptSource;
    private Bridge bridge;
    /** A new secret per screen: only the script the app injects knows it (see Bridge). */
    private final String token = java.util.UUID.randomUUID().toString();
    private JavaScriptReplyProxy page;
    private JSONObject uiState = new JSONObject();
    private final Runnable hideMessage = () -> message.setVisibility(View.GONE);
    /** What the video is doing (js/media.js): watch, playing, width, height, title, … */
    private JSONObject media = new JSONObject();
    /** Between leaving picture-in-picture and the next onResume: if onStop comes first, it was closed. */
    private boolean pipJustClosed;
    /** The phone is sideways on a video: only the video shows, over the whole screen (see updateSideways). */
    private boolean sideways;
    private boolean started;
    private static final String PIP_ACTION = "com.otaat.funnel.PIP";
    private final BroadcastReceiver pipButtons = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            mediaCommand(i.getStringExtra("action"), 0);
        }
    };

    // ------------------------------------------------------------------ setup

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
                || !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            // Without these the feed can't be hidden before it is drawn: refuse rather than show it unlogged.
            TextView t = new TextView(this);
            t.setPadding(dp(24), dp(48), dp(24), dp(24));
            t.setTextSize(17);
            t.setText("Funnel needs a newer Android System WebView.\n\nUpdate \"Android System WebView\" (or Chrome) from the Play Store, then open Funnel again.");
            setContentView(t);
            return;
        }
        buildUi();
        setupWebView();
        app.youtube = this;
        IntentFilter f = new IntentFilter(PIP_ACTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(pipButtons, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(pipButtons, f);
        Bundle crashState = getIntent() == null ? null : getIntent().getBundleExtra("webState");
        if (saved == null && crashState != null) saved = crashState;
        if (saved != null && web.restoreState(saved) != null) {
            // back where we were
        } else {
            String url = urlFromIntent(getIntent());
            web.loadUrl(url != null ? url : Urls.HOME);
        }
        if (!app.welcomed() && app.folder() == null) welcome();
        refreshChips();
        app.io.execute(app::importNow);
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private boolean night() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private int bg() {
        return night() ? Color.rgb(15, 15, 15) : Color.WHITE;
    }

    private int fg() {
        return night() ? Color.rgb(241, 241, 241) : Color.rgb(15, 15, 15);
    }

    private int muted() {
        return night() ? Color.rgb(170, 170, 170) : Color.rgb(96, 96, 96);
    }

    private Button bigButton(String text, boolean primary, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setMinHeight(dp(48));
        // Five buttons share the row by weight: no 88dp minimum width, little side padding, one line.
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(6), 0, dp(6), 0);
        b.setSingleLine(true);
        b.setStateListAnimator(null);
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(24));
        d.setColor(primary ? (night() ? Color.rgb(241, 241, 241) : Color.rgb(15, 15, 15)) : (night() ? Color.rgb(39, 39, 39) : Color.rgb(242, 242, 242)));
        b.setBackground(d);
        b.setTextColor(primary ? bg() : fg());
        b.setOnClickListener(l);
        return b;
    }

    private TextView chip(String text, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(14);
        t.setTextColor(l == null ? muted() : fg());
        t.setGravity(l == null ? Gravity.CENTER_VERTICAL | Gravity.START : Gravity.CENTER);
        t.setPadding(dp(4), 0, dp(4), 0);
        t.setMinHeight(dp(40));
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if (l != null) {
            TypedValue tv = new TypedValue();
            getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
            t.setBackgroundResource(tv.resourceId);
            t.setOnClickListener(l);
        }
        return t;
    }

    private static LinearLayout.LayoutParams weighted(float weight) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(bg());
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        root.addView(column, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        web = new PlayerWebView(this, this::playsInBackground);
        column.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        // The bar's height only changes between feed pages (buttons) and other pages (no buttons). Messages
        // are drawn over the bar and the status goes in the link row, so pressing a button never resizes
        // the page (a page resizing mid-scroll could leave two Shorts half on screen).
        barFrame = new FrameLayout(this);
        column.addView(barFrame, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(bg());
        bar.setPadding(dp(8), dp(4), dp(8), 0);
        barFrame.addView(bar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        message = new TextView(this);
        message.setTextSize(14);
        message.setGravity(Gravity.CENTER_VERTICAL);
        message.setPadding(dp(14), dp(6), dp(14), dp(6));
        message.setVisibility(View.GONE);
        FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40), Gravity.BOTTOM);
        mlp.setMargins(dp(8), 0, dp(8), 0);
        barFrame.addView(message, mlp);

        status = new TextView(this); // (kept for the chip row's text; not shown on its own)

        buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setVisibility(View.GONE);
        // Back (extension fd1b911): first in the row, before Next. Shows the item before this one again,
        // logging nothing; Next then returns to where you were. Greyed out when there is nothing earlier.
        back = bigButton("← Back", false, v -> command("back"));
        back.setContentDescription("Back");
        back.setTooltipText("Back: look at the previous item again; Next returns");
        next = bigButton("Next →", true, v -> command("next"));
        later = bigButton("Later", false, v -> command("later"));
        queue = bigButton("Queue", false, v -> command("queue"));
        // Undo: a small button at the end, always there (greyed out when there is nothing to take back), so
        // the other buttons never move under your thumb.
        undo = bigButton("↶", false, v -> command("undo"));
        undo.setContentDescription("Undo");
        undo.setTextSize(20);
        undo.setPadding(0, 0, 0, 0);
        undo.setMinWidth(0);
        undo.setMinimumWidth(0);
        LinearLayout.LayoutParams lp;
        lp = new LinearLayout.LayoutParams(0, dp(48), 1.35f);
        lp.setMargins(dp(2), dp(2), dp(4), dp(2));
        buttons.addView(back, lp);
        lp = new LinearLayout.LayoutParams(0, dp(48), 1.6f);
        lp.setMargins(dp(4), dp(2), dp(4), dp(2));
        buttons.addView(next, lp);
        lp = new LinearLayout.LayoutParams(0, dp(48), 1.25f);
        lp.setMargins(dp(4), dp(2), dp(4), dp(2));
        buttons.addView(later, lp);
        lp = new LinearLayout.LayoutParams(0, dp(48), 1.2f);
        lp.setMargins(dp(4), dp(2), dp(4), dp(2));
        buttons.addView(queue, lp);
        lp = new LinearLayout.LayoutParams(dp(48), dp(48));
        lp.setMargins(dp(4), dp(2), dp(2), dp(2));
        buttons.addView(undo, lp);
        bar.addView(buttons);

        // Always there, one tap each: today's count, Logs, Watch later, Later list, History, Settings. The row always
        // fills the width exactly: the links share it evenly, and the count / status (on feeds) or the
        // "choose a folder" reminder takes the space left on the left. Nothing scrolls or gets cut off.
        LinearLayout links = new LinearLayout(this);
        links.setOrientation(LinearLayout.HORIZONTAL);
        // Previous page: always first on this row, on every page, so it is always in the same place. One step
        // back in this screen's history, like the back gesture, but it never closes the app (greyed out at the
        // start). Android's own back triangle, so it is not mixed up with the feed's "← Back" button above.
        pageBack = chip("◁", v -> goBackOneStep());
        pageBack.setTextSize(18);
        pageBack.setContentDescription("Previous page");
        pageBack.setTooltipText("Previous page");
        links.addView(pageBack, new LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT)); // fixed width: never moves
        folderChip = chip("⚠ Choose log folder", v -> chooseFolder());
        folderChip.setTextColor(Color.rgb(230, 140, 0));
        links.addView(folderChip, weighted(1.55f));
        countChip = chip("", null);
        links.addView(countChip, weighted(1.55f));
        links.addView(chip("Logs", v -> openPage("logs", "")), weighted(0.6f));
        links.addView(chip("Watch later", v -> web.loadUrl(Urls.WATCH_LATER)), weighted(1.25f));
        links.addView(chip("Later list", v -> openPage("later", "")), weighted(1.0f));
        TextView history = chip("↺", v -> openPage("history", ""));
        history.setTextSize(18);
        history.setContentDescription("History");
        links.addView(history, weighted(0.4f));
        TextView settings = chip("⚙︎", v -> openPage("options", ""));
        settings.setTextSize(18);
        settings.setContentDescription("Settings");
        links.addView(settings, weighted(0.4f));
        bar.addView(links, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        getWindow().setDecorFitsSystemWindows(false);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (customView != null) {
                v.setPadding(0, 0, 0, 0);
            } else {
                android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
                v.setPadding(sys.left, sys.top, sys.right, Math.max(sys.bottom, ime.bottom));
            }
            return WindowInsets.CONSUMED;
        });
        applySystemBarColors();

        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
        }
        updateBack();
    }

    private void applySystemBarColors() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        c.setSystemBarsAppearance(night() ? 0 : light, light);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void setupWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setUserAgentString(Urls.browserUserAgent(WebSettings.getDefaultUserAgent(this)));
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(s, Collections.emptySet());
        }
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);

        bridge = new Bridge(this, true);
        bridge.setToken(token);
        WebViewCompat.addWebMessageListener(web, "otaatNative", Urls.YOUTUBE_ORIGINS, bridge.listener(p -> {
            page = p;
            sendPlaybackConfig();
        }));
        registerScript();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                if (!req.isForMainFrame()) return false;
                if (req.isRedirect() && Urls.isYoutubeHost(String.valueOf(req.getUrl().getHost()))) return false;
                return route(req.getUrl());
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                // A whole new page: its own script will say what the bar shows.
                onUiUpdate(null);
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                updateBack(); // also called for YouTube's own in-page navigation (pushState)
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                Log.w(App.TAG, "WebView renderer gone; starting over");
                ViewGroup parent = (ViewGroup) web.getParent();
                if (parent != null) parent.removeView(web);
                Bundle state = new Bundle();
                web.saveState(state);
                web.destroy();
                web = null;
                // Start again with the same history (the activity is not recreated by Android here).
                Intent again = new Intent(MainActivity.this, MainActivity.class).putExtra("webState", state);
                finish();
                startActivity(again);
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                enterFullscreen(view, callback);
            }

            @Override
            public void onHideCustomView() {
                exitFullscreen();
            }
        });
    }

    /** The injected script, with the user's settings in it so the very first frame uses them. */
    private void registerScript() {
        if (scriptSource == null) scriptSource = asset("inject/youtube.js");
        String src = scriptSource.replace("/*@SETTINGS@*/null", app.settings().toString())
                .replace("'@TOKEN@'", "'" + token + "'");
        if (script != null) script.remove();
        script = WebViewCompat.addDocumentStartJavaScript(web, src, Urls.YOUTUBE_ORIGINS);
    }

    private String asset(String path) {
        try (InputStream in = getAssets().open(path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (IOException e) {
            throw new IllegalStateException("missing asset " + path, e);
        }
    }

    // ------------------------------------------------------------------ navigation

    /** true = handled here (not loaded in the WebView as it is). */
    private boolean route(Uri u) {
        Urls.Route r = Urls.route(u);
        switch (r.kind) {
            case LOAD:
                return false;
            case REWRITE:
                web.loadUrl(r.url);
                return true;
            case EXTERNAL:
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(r.url)).addCategory(Intent.CATEGORY_BROWSABLE));
                } catch (RuntimeException e) { // no app for it, or an address Android refuses (file:)
                    onToast("No app can open that link.", "warn", 3000);
                }
                return true;
            default:
                return true; // blocked (e.g. "open in the YouTube app" links)
        }
    }

    private String urlFromIntent(Intent intent) {
        if (intent == null) return null;
        if (Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) return Urls.toMobile(intent.getData());
        if (Intent.ACTION_SEND.equals(intent.getAction())) return Urls.findYoutubeUrl(intent.getStringExtra(Intent.EXTRA_TEXT));
        return null;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String url = urlFromIntent(intent);
        if (url != null && web != null) web.loadUrl(url);
    }

    private void goBack() {
        if (customView != null) {
            if (customCallback != null) customCallback.onCustomViewHidden();
            exitFullscreen();
        } else if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            finish();
        }
    }

    /** The bar's Back button: the same step back as the gesture, except that it never leaves the app. */
    private void goBackOneStep() {
        if (customView != null || (web != null && web.canGoBack())) goBack();
        updateBack();
    }

    private void updateBack() {
        if (pageBack == null) return;
        boolean can = web != null && web.canGoBack();
        pageBack.setEnabled(can);
        pageBack.setTextColor(can ? fg() : (muted() & 0x00ffffff) | 0x66000000);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        goBack(); // Android 11 and 12 (newer versions use the back callback)
    }

    private void enterFullscreen(View view, WebChromeClient.CustomViewCallback callback) {
        if (customView != null) {
            callback.onCustomViewHidden();
            return;
        }
        customView = view;
        customCallback = callback;
        root.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        root.requestApplyInsets();
        updateSideways(); // the player's own full screen takes over
    }

    private void exitFullscreen() {
        if (customView == null) return;
        root.removeView(customView);
        customView = null;
        customCallback = null;
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) c.show(WindowInsets.Type.systemBars());
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        root.requestApplyInsets();
        sideways = false; // the system bars are back: worked out again for the way the phone is held
        updateSideways();
    }

    // ------------------------------------------------------------------ talking to the page

    private void push(JSONObject m) {
        if (page == null) return;
        try {
            page.postMessage(m.toString());
        } catch (IllegalStateException e) {
            page = null; // that page is gone
        }
    }

    private void command(String name) {
        try {
            JSONObject inner = new JSONObject().put("type", "command").put("name", name);
            push(new JSONObject().put("type", "message").put("message", inner));
        } catch (JSONException ignored) {
            // not possible
        }
    }

    /** Settings changed (or the sorted list was reset): new pages get them at once, this one is told. */
    void settingsChanged() {
        if (web == null) return;
        registerScript();
        try {
            JSONObject change = new JSONObject().put("settings", new JSONObject().put("newValue", app.settings()));
            push(new JSONObject().put("type", "storage").put("changes", change));
        } catch (JSONException ignored) {
            // not possible
        }
    }

    /** Items sorted on another device: they leave the feed on screen too (the extension's sortedPing). */
    void sortedElsewhere(List<String> keys) {
        try {
            JSONObject ping = new JSONObject().put("keys", new JSONArray(keys)).put("ts", System.currentTimeMillis());
            JSONObject change = new JSONObject().put("sortedPing", new JSONObject().put("newValue", ping));
            push(new JSONObject().put("type", "storage").put("changes", change));
        } catch (JSONException ignored) {
            // not possible
        }
    }

    /** Items undone on another device: they may come up in the feed again (the extension's unsortedPing). */
    void unsortedElsewhere(List<String> keys) {
        try {
            JSONObject ping = new JSONObject().put("keys", new JSONArray(keys)).put("ts", System.currentTimeMillis());
            JSONObject change = new JSONObject().put("unsortedPing", new JSONObject().put("newValue", ping));
            push(new JSONObject().put("type", "storage").put("changes", change));
        } catch (JSONException ignored) {
            // not possible
        }
    }

    // ------------------------------------------------------------------ Bridge.Host

    @Override
    public void onUiUpdate(JSONObject state) {
        uiState = state == null ? new JSONObject() : state;
        boolean visible = uiState.optBoolean("visible", false);
        buttons.setVisibility(visible ? View.VISIBLE : View.GONE);
        next.setEnabled(uiState.optBoolean("nextEnabled"));
        later.setEnabled(uiState.optBoolean("laterEnabled"));
        queue.setVisibility(uiState.optBoolean("showQueue") ? View.VISIBLE : View.GONE);
        queue.setEnabled(uiState.optBoolean("queueEnabled"));
        back.setEnabled(uiState.optBoolean("backEnabled"));
        undo.setEnabled(uiState.optBoolean("undoEnabled"));
        // What it would take back ("Undo: take back the last Later"), shown on a long press and read out by
        // TalkBack (its label always starts "Undo"). The keyboard shortcut in the engine's title is desktop-only.
        String undoTitle = uiState.optString("undoTitle", "").replace(" (Alt+Shift+U)", "");
        undo.setContentDescription(undoTitle.startsWith("Undo") ? undoTitle : "Undo");
        undo.setTooltipText(undoTitle.isEmpty() ? "Undo" : undoTitle);
        for (Button b : new Button[] {back, next, later, queue, undo}) b.setAlpha(b.isEnabled() ? 1f : 0.4f);
        refreshChips();
    }

    private void refreshChips() {
        // Shown on feeds only (elsewhere the links get the whole row). "40 sorted today" → "40 today".
        boolean feed = uiState.optBoolean("visible");
        String count = uiState.optString("countText", "").replace(" sorted today", " today");
        String st = feed ? uiState.optString("status", "") : "";
        String text = !feed ? "" : st.isEmpty() ? count : count.isEmpty() ? st : st + " · " + count;
        countChip.setText(text);
        boolean needFolder = app.folder() == null;
        folderChip.setVisibility(needFolder ? View.VISIBLE : View.GONE);
        countChip.setVisibility(!needFolder && !text.isEmpty() ? View.VISIBLE : View.GONE);
    }

    @Override
    public void onToast(String text, String kind, int ms) {
        message.setText(text);
        int color = "err".equals(kind) ? Color.rgb(200, 40, 40) : "warn".equals(kind) ? Color.rgb(176, 96, 0) : night() ? Color.rgb(50, 50, 50) : Color.rgb(32, 32, 32);
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(8));
        d.setColor(color);
        message.setBackground(d);
        message.setTextColor(Color.WHITE);
        message.setVisibility(View.VISIBLE);
        message.removeCallbacks(hideMessage);
        message.postDelayed(hideMessage, Math.max(1500, Math.min(ms, 10000)));
    }

    @Override
    public void openPage(String page, String hash) {
        Intent i = new Intent(this, PagesActivity.class);
        i.putExtra("page", page);
        i.putExtra("hash", hash);
        startActivity(i);
    }

    @Override
    public void openUrl(String url) {
        Uri u = Bridge.parse(url);
        if (u != null && !route(u)) web.loadUrl(u.toString());
    }

    @Override
    public void exportFile(String filename, String text, String mime) {
        openPage("logs", ""); // exports are made from the Logs page
    }

    @Override
    public void chooseFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Documents"));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_FOLDER);
        } catch (ActivityNotFoundException e) {
            onToast("This phone has no folder picker.", "err", 4000);
        }
    }

    @Override
    public Context context() {
        return this;
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FOLDER && resultCode == RESULT_OK && data != null && data.getData() != null) {
            if (PagesActivity.keepFolder(this, data.getData())) {
                refreshChips();
                onToast("Log files will be written to " + data.getData().getLastPathSegment(), "ok", 3500);
            }
        }
    }

    private void welcome() {
        new AlertDialog.Builder(this)
                .setTitle("Where should your logs go?")
                .setMessage("Everything shown to you is logged. Choose a folder (for example Documents/OTAAT) and the app "
                        + "writes the same Markdown and JSONL files as the Firefox extension there, with \".phone\" in "
                        + "their names.\n\nUntil you choose, everything is kept safely inside the app.")
                .setPositiveButton("Choose folder", (d, w) -> {
                    app.setWelcomed();
                    chooseFolder();
                })
                .setNegativeButton("Not now", (d, w) -> app.setWelcomed())
                .show();
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        pipJustClosed = false;
        if (web == null) return;
        web.onResume();
        refreshChips();
        app.io.execute(app::importNow);
    }

    @Override
    protected void onPause() {
        if (web != null) {
            // In picture-in-picture, or playing on in the background, the video must not be paused.
            if (!isInPictureInPictureMode() && !playsInBackground()) web.onPause();
            app.scheduleSync(0); // get everything into the files now
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        started = false;
        if (web != null && pipJustClosed) {
            stopAfterPipClosed();
        } else if (web != null && !playsInBackground()) {
            web.onPause();
        }
        super.onStop();
    }

    /**
     * The page is kept going out of sight: a video plays with background play on, or is paused with its
     * notification still up (so its play button can start it again with the screen off).
     */
    private boolean playsInBackground() {
        return app.backgroundPlay() && media.optBoolean("watch")
                && (media.optBoolean("playing") || PlaybackService.isRunning());
    }

    /** The notification was closed, or the service stopped: the page may rest when out of sight. */
    void playbackStopped() {
        if (web instanceof PlayerWebView) ((PlayerWebView) web).release();
        if (web != null && !started && !playsInBackground()) web.onPause();
    }

    // ------------------------------------------------------------------ playing: picture-in-picture, background

    /** From the page (js/media.js), whenever the video starts, stops, changes or the address changes. */
    @Override
    public void onMediaState(JSONObject state) {
        media = state == null ? new JSONObject() : state;
        updatePip();
        updateSideways();
        if (app.backgroundPlay()) {
            PlaybackService.update(this, media, started);
        } else {
            PlaybackService.stop();
        }
        if (web instanceof PlayerWebView) ((PlayerWebView) web).release();
    }

    /** A button in the notification, on the lock screen or in the small window. */
    void mediaCommand(String action, int by) {
        if (action == null) return;
        try {
            JSONObject inner = new JSONObject().put("type", "media").put("action", action).put("by", by);
            push(new JSONObject().put("type", "message").put("message", inner));
        } catch (JSONException ignored) {
            // not possible
        }
    }

    /** Settings → Playing videos changed. */
    void playbackSettingsChanged() {
        if (!app.backgroundPlay()) PlaybackService.stop();
        else PlaybackService.update(this, media, started);
        if (web instanceof PlayerWebView) ((PlayerWebView) web).release();
        updatePip();
        updateSideways();
        sendPlaybackConfig();
    }

    /**
     * Sideways on a video page (and not in the small window, nor in the player's own full screen): the app's bar
     * and the system bars go, and the page lays the player over the whole window. A swipe from the edge brings
     * the system bars back for a moment; turning the phone back, or leaving the video, ends it.
     */
    private void updateSideways() {
        if (web == null) return;
        boolean want = app.sidewaysFull() && media.optBoolean("watch") && customView == null
                && !isInPictureInPictureMode()
                && getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        if (want == sideways) return;
        sideways = want;
        barFrame.setVisibility(want || isInPictureInPictureMode() ? View.GONE : View.VISIBLE);
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null && customView == null) {
            if (want) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            } else {
                c.show(WindowInsets.Type.systemBars());
            }
        }
        root.requestApplyInsets();
        try {
            JSONObject inner = new JSONObject().put("type", "media").put("action", "full").put("on", want);
            push(new JSONObject().put("type", "message").put("message", inner));
        } catch (JSONException ignored) {
            // not possible
        }
    }

    private void sendPlaybackConfig() {
        try {
            JSONObject inner = new JSONObject().put("type", "media").put("action", "config")
                    .put("backgroundPlay", app.backgroundPlay()).put("pip", isInPictureInPictureMode())
                    .put("full", sideways);
            push(new JSONObject().put("type", "message").put("message", inner));
        } catch (JSONException ignored) {
            // not possible
        }
    }

    private boolean pipWanted() {
        return app.pip() && media.optBoolean("watch") && media.optBoolean("playing");
    }

    private PictureInPictureParams pipParams() {
        PictureInPictureParams.Builder b = new PictureInPictureParams.Builder();
        int w = media.optInt("width", 16), h = media.optInt("height", 9);
        if (w <= 0 || h <= 0) {
            w = 16;
            h = 9;
        }
        // Android accepts 1:2.39 to 2.39:1.
        double r = Math.max(1 / 2.39, Math.min(2.39, (double) w / h));
        b.setAspectRatio(new Rational((int) Math.round(r * 1000), 1000));
        boolean playing = media.optBoolean("playing");
        Intent i = new Intent(PIP_ACTION).setPackage(getPackageName()).putExtra("action", playing ? "pause" : "play");
        PendingIntent pi = PendingIntent.getBroadcast(this, playing ? 11 : 12, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        ArrayList<RemoteAction> actions = new ArrayList<>();
        actions.add(new RemoteAction(Icon.createWithResource(this, playing ? R.drawable.ic_pause : R.drawable.ic_play),
                playing ? "Pause" : "Play", playing ? "Pause" : "Play", pi));
        b.setActions(actions);
        if (Build.VERSION.SDK_INT >= 31) {
            b.setAutoEnterEnabled(pipWanted());
            b.setSeamlessResizeEnabled(true);
        }
        return b.build();
    }

    private void updatePip() {
        try {
            setPictureInPictureParams(pipParams());
        } catch (RuntimeException e) {
            Log.w(App.TAG, "picture-in-picture params refused", e);
        }
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        // Android 12+ enters by itself (setAutoEnterEnabled); Android 11 needs to be asked.
        if (Build.VERSION.SDK_INT < 31 && pipWanted()) {
            try {
                enterPictureInPictureMode(pipParams());
            } catch (RuntimeException e) {
                Log.w(App.TAG, "picture-in-picture refused", e);
            }
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean inPip, Configuration c) {
        super.onPictureInPictureModeChanged(inPip, c);
        if (web == null) return;
        barFrame.setVisibility(inPip ? View.GONE : View.VISIBLE);
        if (!inPip) {
            // Closing the small window stops the activity: Android does that before this call (its own
            // recipe tells "closed" from "expanded" by the activity already being stopped), but onStop may
            // also come after, so both orders end the same way.
            if (!started) stopAfterPipClosed();
            else pipJustClosed = true;
        }
        try {
            JSONObject inner = new JSONObject().put("type", "media").put("action", "pip").put("on", inPip);
            push(new JSONObject().put("type", "message").put("message", inner));
        } catch (JSONException ignored) {
            // not possible
        }
        updateSideways();
    }

    /** The small window was closed: the video stops, as it does in YouTube's own app. */
    private void stopAfterPipClosed() {
        pipJustClosed = false;
        mediaCommand("pause", 0);
        // Not playing from here on, whatever the page says next: the view stops being held "visible", so
        // the browser pauses the video by itself even if the message above were lost.
        try {
            media.put("playing", false);
        } catch (JSONException ignored) {
            // not possible
        }
        PlaybackService.stop();
        if (web instanceof PlayerWebView) ((PlayerWebView) web).release();
        web.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (web != null) web.saveState(out);
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        if (web == null) return;
        root.setBackgroundColor(bg());
        bar.setBackgroundColor(bg());
        applySystemBarColors();
        updateSideways();
    }

    @Override
    protected void onDestroy() {
        if (app.youtube == this) app.youtube = null;
        PlaybackService.stop();
        try {
            unregisterReceiver(pipButtons);
        } catch (IllegalArgumentException ignored) {
            // never registered (old WebView screen)
        }
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}

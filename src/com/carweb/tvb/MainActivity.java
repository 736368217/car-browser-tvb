package com.carweb.tvb;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ClipboardManager;
import android.content.ClipData;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayDeque;

/**
 * 车览触摸车机浏览器，在上游 TV WebView 浏览器基础上扩展。
 *
 * 启动进本地首屏（assets/home.html：搜索框 + 收藏 + 最近打开），
 * 从首屏点开的网站一律开成**新标签页**：首屏留在最底下，返回键就是关掉
 * 当前标签页、原地回到上一个 —— 不会像"当前页跳转"那样重新加载一遍。
 *
 * 标签页栈的第一个永远是首屏，回收标签页时不会把它回收掉，
 * 主页根部返回只提示；退出由功能菜单显式确认，具体回退顺序见 handleAppBack()。
 */
public class MainActivity extends Activity implements BrowserWebView.Listener {

    public static final String TAG = "TvBrowser";

    /** 首屏：assets 里的本地页面 */
    public static final String HOME_URL = "file:///android_asset/home.html";

    /** 同时最多留几个标签页（电视盒子内存有限，太多了会被系统杀掉） */
    private static final int MAX_TABS = 5;

    /** "正在加载"提示最多显示多久（页面迟迟不 onPageFinished 时别一直挡着） */
    private static final long LOADING_TIMEOUT_MS = 6000L;

    private FrameLayout root;
    /** 标签页容器：一个标签页一个 WebView，只显示最上面那个 */
    private FrameLayout host;
    private TextView status;
    /** 顶部加载进度条 */
    private View loadBar;

    private final ArrayDeque<BrowserWebView> tabs = new ArrayDeque<>();
    /** 当前显示的是哪一个。不再靠"栈顶"表示，首屏才能被切到前面而不打乱标签顺序 */
    private BrowserWebView activeWeb;
    /** 首屏那一个，永远留在栈底 */
    private BrowserWebView homeView;

    /**
     * 标签缩略图：切走/关掉之前抓一张当前画面。
     *
     * 用 PixelCopy 直接抄屏幕上的硬件图层，比 WebView.draw(Bitmap) 靠谱 ——
     * 后者在硬件加速下经常只画出一张空白。只在标签可见时抓，所以不会掺进遮罩。
     */
    private final java.util.IdentityHashMap<BrowserWebView, Bitmap> tabThumbs =
            new java.util.IdentityHashMap<>();
    private final java.util.ArrayList<Bitmap> pendingThumbRecycle = new java.util.ArrayList<>();
    /** 上一次抓图的时间：同一标签短时间内连着触发（onPageCommitVisible + onPageFinished）只抓一次 */
    private final java.util.IdentityHashMap<BrowserWebView, Long> thumbStamps =
            new java.util.IdentityHashMap<>();

    private SiteStore store;

    private View fullscreenView;
    private BrowserWebView fullscreenOwner;
    private WebChromeClient.CustomViewCallback fullscreenCallback;

    private long lastExitAt = 0L;

    /* ---- 持久化界面状态 ---- */
    private static final String UI_PREFS = "ui_state";
    private static final String KEY_NIGHT = "night_mode";
    private static final String KEY_NO_IMAGE = "no_image_mode";
    private static final String KEY_AD_BLOCK = "ad_block";
    private static final String KEY_TEXT_ZOOM = "text_zoom";
    private static final String KEY_GESTURES = "edge_gestures";
    private static final String KEY_TAB_STRIP = "tab_strip";
    private static final String KEY_PENDING_DL = "pending_download_id";
    private static final String KEY_PENDING_SHA = "pending_download_sha";
    private static final String KEY_PENDING_SIZE = "pending_download_size";
    private static final String KEY_PENDING_VERSION = "pending_download_version";
    private static final String KEY_PENDING_VERSION_CODE = "pending_download_version_code";
    private static final int[] TEXT_ZOOM_PRESETS = {85, 100, 115, 130, 150};
    private SharedPreferences uiPrefs;
    private int webTextZoom = 100;
    private boolean gesturesEnabled = true;
    private boolean tabStripEnabled = true;
    private final java.util.ArrayDeque<PageFrame> pageParents = new java.util.ArrayDeque<>();
    private String currentPageRoute = "";
    private int currentPageScrollY;
    private long pageTransitionId;
    private boolean pageClosing = false;

    private static final class PageFrame {
        final View view;
        final String route;
        final int scrollY;
        PageFrame(View view, String route, int scrollY) {
            this.view = view;
            this.route = route;
            this.scrollY = scrollY;
        }
    }

    private void loadUiState() {
        nightMode = uiPrefs.getBoolean(KEY_NIGHT, false);
        noImageMode = uiPrefs.getBoolean(KEY_NO_IMAGE, false);
        AdBlock.setEnabled(uiPrefs.getBoolean(KEY_AD_BLOCK, true));
        int savedZoom = uiPrefs.getInt(KEY_TEXT_ZOOM, 100);
        webTextZoom = (savedZoom >= 75 && savedZoom <= 180) ? savedZoom : 100;
        gesturesEnabled = uiPrefs.getBoolean(KEY_GESTURES, true);
        tabStripEnabled = uiPrefs.getBoolean(KEY_TAB_STRIP, true);
        // 更新下载可能跨 Activity 重建：把待安装的下载 id 与期望校验值一起恢复
        pendingDownloadId = uiPrefs.getLong(KEY_PENDING_DL, -1L);
        pendingSha = uiPrefs.getString(KEY_PENDING_SHA, "");
        pendingSize = uiPrefs.getLong(KEY_PENDING_SIZE, 0L);
        pendingVersion = uiPrefs.getString(KEY_PENDING_VERSION, "");
        pendingVersionCode = uiPrefs.getInt(KEY_PENDING_VERSION_CODE, 0);
    }

    private void saveUiState() {
        if (uiPrefs == null) return;
        uiPrefs.edit().putBoolean(KEY_NIGHT, nightMode)
                .putBoolean(KEY_NO_IMAGE, noImageMode)
                .putBoolean(KEY_AD_BLOCK, AdBlock.isEnabled())
                .putInt(KEY_TEXT_ZOOM, webTextZoom)
                .putBoolean(KEY_GESTURES, gesturesEnabled)
                .putBoolean(KEY_TAB_STRIP, tabStripEnabled)
                .putLong(KEY_PENDING_DL, pendingDownloadId)
                .putString(KEY_PENDING_SHA, pendingSha == null ? "" : pendingSha)
                .putLong(KEY_PENDING_SIZE, pendingSize)
                .putString(KEY_PENDING_VERSION, pendingVersion == null ? "" : pendingVersion)
                .putInt(KEY_PENDING_VERSION_CODE, pendingVersionCode)
                .apply();
    }

    private void handleAppBack() {
        if (sheetLayer != null && sheetLayer.getVisibility() == View.VISIBLE) { hideSheet(); return; }
        if (pageVisible()) { closePage(); return; }
        if (findBar != null && findBar.getVisibility() == View.VISIBLE) { hideFindBar(); return; }
        if (toolbarHidden) { setFullscreen(false); return; }
        if (fullscreenView != null) {
            BrowserWebView owner = fullscreenOwner;
            if (owner != null) onFullscreenExit(owner);
            return;
        }
        if (addr != null && addr.hasFocus()) {
            addr.clearFocus();
            BrowserWebView focused = activeTab();
            if (focused != null) focused.requestFocus();
            return;
        }
        BrowserWebView web = activeTab();
        if (web == null || web == homeView || web.isHomePage()) {
            showStatus("已经在主页", 1500L);
            return;
        }
        if (web.canGoBack()) web.goBack();
        else closeCurrentTab();
        updateToolbarState();
    }

    /* ---- 车机工具条（B 线新增，见 buildChrome） ---- */

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        store = new SiteStore(this);
        uiPrefs = getSharedPreferences(UI_PREFS, MODE_PRIVATE);
        loadUiState();

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        host = new FrameLayout(this);
        buildChrome();
        uiHandler.postDelayed(addrSync, 500);
        root.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 顶部加载进度条：固定全宽 + scaleX 平滑推进，避免加载时频繁触发布局重排
        loadBar = new View(this);
        GradientDrawable barBg = new GradientDrawable();
        barBg.setColor(0xFF4DA3F0);
        loadBar.setBackground(barBg);
        loadBar.setAlpha(0f);
        loadBar.setPivotX(0f);
        loadBar.setScaleX(0f);
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, px(4f / 2880f));
        barLp.topMargin = px(TOOLBAR_H / 2880f);
        root.addView(loadBar, barLp);


        buildFindBar();
        FrameLayout.LayoutParams findLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, px(96f / 2880f));
        findLp.topMargin = px(TOOLBAR_H / 2880f);
        root.addView(findBar, findLp);

        buildAddrSuggestBar();
        buildGestureIndicators();

        status = new TextView(this);
        status.setTextColor(0xFFF2F4F8);
        // 车机提示条：全部按屏宽比例，不再用 SP / density（d160 与 d240 同物理尺寸）
        status.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(34f / 2880f));
        status.setGravity(Gravity.CENTER);
        status.setBackgroundColor(0xEE151C24);
        status.setPadding(px(0.018f), px(0.008f), px(0.018f), px(0.008f));
        status.setMinHeight(px(0.038f));
        status.setLineSpacing(px(0.003f), 1f);
        status.setVisibility(View.GONE);
        GradientDrawable statusBg = new GradientDrawable();
        statusBg.setColor(0xEE151C24);
        statusBg.setCornerRadius(px(0.012f));
        status.setBackground(statusBg);
        FrameLayout.LayoutParams statusParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        statusParams.bottomMargin = px(0.025f);
        root.addView(status, statusParams);

        // 全屏时工具条整条 GONE，必须留一个触屏好点的恢复入口，否则用户被困在网页里
        toolbarHandle = new ImageView(this);
        toolbarHandle.setImageDrawable(new GlyphIcon(getResources(), GlyphIcon.COLLAPSE, 0xFFE8EDF2));
        toolbarHandle.setContentDescription("退出全屏");
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setShape(GradientDrawable.OVAL);
        handleBg.setColor(0xCC18212C);
        handleBg.setStroke(Math.max(2, px(2f / 2880f)), 0x44FFFFFF);
        toolbarHandle.setBackground(handleBg);
        int handleSize = px(0.036f);
        toolbarHandle.setPadding(handleSize / 4, handleSize / 4, handleSize / 4, handleSize / 4);
        toolbarHandle.setElevation(px(0.004f));
        toolbarHandle.setVisibility(View.GONE);
        pressable(toolbarHandle);
        toolbarHandle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setFullscreen(false);
            }
        });
        FrameLayout.LayoutParams handleLp = new FrameLayout.LayoutParams(
                handleSize, handleSize, Gravity.TOP | Gravity.END);
        handleLp.topMargin = px(0.012f);
        handleLp.rightMargin = px(0.012f);
        root.addView(toolbarHandle, handleLp);
        buildPageLayer();
        buildDownloadShelf();
        buildSheet();
        registerUpdateReceiver();
        DownloadCenter.get(this).setListener(new DownloadCenter.Listener() {
            @Override public void onDownloadsChanged() { MainActivity.this.onDownloadsChanged(); }
        });
        setContentView(root);

        // 每次都从首屏开始：电视上"接着上次继续"的收益远不如"一打开就能搜"来得实在
        openHome();
    }

    /* ============================================================ 车机工具条 == */
    /*
     * 触摸车机工具条：导航、地址输入与常用操作分组，其他功能在整页和菜单中。
     *
     * 上游的设计是"首屏搜索 + 遥控器返回键"，没有地址栏 —— 在电视上用遥控器没问题，
     * 但车机是 17.3 寸触摸屏，用户会想在任意页面直接改地址、直接后退/刷新。
     *
     * 尺寸统一按屏宽比例算（分母 2880 = 车机屏宽），不按 dp：
     * 目标机 density 可能是 160 也可能是 240，用物理像素比例才能在两种密度下
     * 得到相同的视觉尺寸。
     */

    private LinearLayout column;
    private LinearLayout toolbar;
    private LinearLayout tabStrip;
    private LinearLayout addressGroup;
    private GradientDrawable addressBg;
    private EditText addr;
    private ImageView btnClearAddr;
    private ImageView btnStar;
    private ImageView btnBack;
    private ImageView btnFwd;
    private ImageView btnTabs;
    private TextView tabCountBadge;
    private ImageView btnReload;
    private GlyphIcon gReload;
    private GlyphIcon gStop;
    private boolean activePageLoading = false;
    /** 全屏（隐藏工具条）时右上角的恢复按钮 */
    private ImageView toolbarHandle;
    private GlyphIcon gBack;
    private GlyphIcon gFwd;
    private GlyphIcon gStar;
    private int screenW;
    private boolean addrEditing = false;
    private static final int TOOLBAR_H = 156;
    private static final int TAB_STRIP_H = 82;
    private static final android.view.animation.Interpolator MOTION_ENTER =
            new android.view.animation.PathInterpolator(0.16f, 1f, 0.3f, 1f);
    private static final android.view.animation.Interpolator MOTION_EXIT =
            new android.view.animation.PathInterpolator(0.4f, 0f, 0.7f, 1f);

    private boolean motionEnabled() {
        if (Build.VERSION.SDK_INT >= 26) return android.animation.ValueAnimator.areAnimatorsEnabled();
        return android.provider.Settings.Global.getFloat(getContentResolver(),
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f;
    }

    private static void resetMotion(View view) {
        view.animate().cancel();
        view.setAlpha(1f);
        view.setTranslationX(0f);
        view.setTranslationY(0f);
        view.setScaleX(1f);
        view.setScaleY(1f);
    }

    /** 地址栏跟随当前页面 URL：有些页面 onPageFinished 很晚甚至不来，靠 500ms 轮询兜底 */
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable addrSync = new Runnable() {
        @Override
        public void run() {
            syncAddressBar();
            uiHandler.postDelayed(this, 500);
        }
    };

    private int px(float ratio) {
        return Math.max(1, Math.round(screenW * ratio));
    }

    private void buildChrome() {
        screenW = getResources().getDisplayMetrics().widthPixels;
        final int tbH = px(TOOLBAR_H / 2880f);
        final int btnW = px(136f / 2880f);
        final int btnH = px(128f / 2880f);
        final int iconPx = px(70f / 2880f);
        final int pad = px(28f / 2880f);
        final int addrH = px(112f / 2880f);
        final int textPx = px(44f / 2880f);
        final int iconPad = Math.max(0, (btnW - iconPx) / 2);

        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);

        toolbar = new LinearLayout(this);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        toolbar.setBackgroundColor(0xFF10151B);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(pad, px(14f / 2880f), pad, px(14f / 2880f));

        btnBack = makeBtn(GlyphIcon.BACK, iconPad, "后退");
        gBack = (GlyphIcon) btnBack.getDrawable();
        btnFwd = makeBtn(GlyphIcon.FORWARD, iconPad, "前进");
        gFwd = (GlyphIcon) btnFwd.getDrawable();
        ImageView bHome = makeBtn(GlyphIcon.HOME, iconPad, "主页");
        btnTabs = makeBtn(GlyphIcon.TABS, iconPad, "标签页");

        LinearLayout nav = toolbarGroup();
        nav.addView(btnBack, new LinearLayout.LayoutParams(btnW, btnH));
        nav.addView(btnFwd, new LinearLayout.LayoutParams(btnW, btnH));
        nav.addView(bHome, new LinearLayout.LayoutParams(btnW, btnH));

        // 标签页按钮叠加轻量数量角标：仍保留原 Lucide 图标与 contentDescription
        FrameLayout tabsWrap = new FrameLayout(this);
        tabsWrap.addView(btnTabs, new FrameLayout.LayoutParams(btnW, btnH));
        tabCountBadge = new TextView(this);
        tabCountBadge.setText("1");
        tabCountBadge.setTextColor(0xFF0C1520);
        tabCountBadge.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(22f / 2880f));
        tabCountBadge.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tabCountBadge.setGravity(Gravity.CENTER);
        tabCountBadge.setIncludeFontPadding(false);
        tabCountBadge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(0xFF7CC4FF);
        badgeBg.setCornerRadius(px(0.01f));
        tabCountBadge.setBackground(badgeBg);
        int badgeSize = px(32f / 2880f);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(badgeSize, badgeSize, Gravity.TOP | Gravity.END);
        badgeLp.topMargin = px(18f / 2880f);
        badgeLp.rightMargin = px(16f / 2880f);
        tabsWrap.addView(tabCountBadge, badgeLp);
        nav.addView(tabsWrap, new LinearLayout.LayoutParams(btnW, btnH));

        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, btnH);
        navLp.rightMargin = px(0.006f);
        toolbar.addView(nav, navLp);

        addressGroup = toolbarGroup();
        addressBg = (GradientDrawable) addressGroup.getBackground();
        addressGroup.setGravity(Gravity.CENTER_VERTICAL);
        addressGroup.setPadding(px(0.008f), 0, px(0.004f), 0);

        ImageView pageMark = new ImageView(this);
        pageMark.setImageDrawable(new GlyphIcon(getResources(), GlyphIcon.SEARCH, 0xFF9FB0C3));
        pageMark.setContentDescription("网址或搜索");
        int mark = px(0.022f);
        pageMark.setPadding(mark / 5, mark / 5, mark / 5, mark / 5);
        addressGroup.addView(pageMark, new LinearLayout.LayoutParams(mark, mark));

        addr = new EditText(this);
        addr.setSingleLine(true);
        addr.setTextColor(0xFFE8EDF2);
        addr.setHintTextColor(0xFF7A8794);
        addr.setHint("输入网址或搜索");
        addr.setContentDescription("地址栏");
        addr.setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx);
        addr.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        addr.setImeOptions(EditorInfo.IME_ACTION_GO);
        addr.setPadding(px(0.005f), 0, px(0.006f), 0);
        addr.setBackgroundColor(Color.TRANSPARENT);
        // 仅首次聚焦时自动全选，便于直接输新网址；再次点击允许精准定位光标局部修改
        addr.setSelectAllOnFocus(true);
        addressGroup.addView(addr, new LinearLayout.LayoutParams(0, addrH, 1f));

        btnClearAddr = makeBtn(GlyphIcon.CLOSE, iconPad + px(6f / 2880f), "清除地址");
        btnClearAddr.setVisibility(View.GONE);
        btnClearAddr.setOnClickListener(v -> {
            addr.setText("");
            addr.requestFocus();
        });
        addressGroup.addView(btnClearAddr, new LinearLayout.LayoutParams(px(110f / 2880f), btnH));

        btnStar = makeBtn(GlyphIcon.STAR, iconPad, "收藏本页");
        gStar = (GlyphIcon) btnStar.getDrawable();
        addressGroup.addView(btnStar, new LinearLayout.LayoutParams(btnW, btnH));
        toolbar.addView(addressGroup, new LinearLayout.LayoutParams(0, btnH, 1f));

        LinearLayout actions = toolbarGroup();
        LinearLayout.LayoutParams actionLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, btnH);
        actionLp.leftMargin = px(0.006f);
        ImageView bDownloads = makeBtn(GlyphIcon.DOWN, iconPad, "下载");
        btnReload = makeBtn(GlyphIcon.REFRESH, iconPad, "刷新");
        gReload = (GlyphIcon) btnReload.getDrawable();
        gStop = new GlyphIcon(getResources(), GlyphIcon.CLOSE, 0xFFE8EDF2);
        ImageView bMenu = makeBtn(GlyphIcon.MENU, iconPad, "菜单");
        bDownloads.setOnClickListener(v -> { downloadFilter = 0; showDownloads(); });
        actions.addView(bDownloads, new LinearLayout.LayoutParams(btnW, btnH));
        actions.addView(btnReload, new LinearLayout.LayoutParams(btnW, btnH));
        actions.addView(bMenu, new LinearLayout.LayoutParams(btnW, btnH));
        toolbar.addView(actions, actionLp);

        tabStrip = new LinearLayout(this);
        tabStrip.setOrientation(LinearLayout.HORIZONTAL);
        tabStrip.setGravity(Gravity.CENTER_VERTICAL);
        tabStrip.setBackgroundColor(0xFF0E1319);
        tabStrip.setPadding(pad, px(8f / 2880f), pad, px(8f / 2880f));
        tabStrip.setVisibility(View.GONE);

        column.addView(toolbar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, tbH));
        column.addView(tabStrip, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, px(TAB_STRIP_H / 2880f)));
        column.addView(host, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        btnBack.setOnClickListener(v -> {
            BrowserWebView w = activeTab();
            if (w != null) onNativeBack(w, false);
        });
        btnFwd.setOnClickListener(v -> {
            BrowserWebView w = activeTab();
            if (w != null && w.canGoForward()) w.goForward();
            updateToolbarState();
        });
        bHome.setOnClickListener(v -> goHomeTab());
        btnReload.setOnClickListener(v -> {
            BrowserWebView w = activeTab();
            if (w == null) return;
            if (activePageLoading && !w.isHomePage()) {
                w.stopLoading();
                setReloadLoadingState(false);
                hideStatus();
            } else if (w.isHomePage()) {
                pushHomeData();
            } else {
                w.reload();
            }
        });
        btnStar.setOnClickListener(v -> toggleBookmark());
        btnTabs.setOnClickListener(v -> showTabsWithThumb(0));
        bMenu.setOnClickListener(v -> showSheet());

        addr.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(android.text.Editable s) {
                updateAddrClearVisibility();
                if (addrEditing) updateAddrSuggest(s == null ? "" : s.toString());
            }
        });
        addr.setOnFocusChangeListener((v, hasFocus) -> {
            addrEditing = hasFocus;
            styleAddressFocus(hasFocus);
            updateAddrClearVisibility();
            if (hasFocus) {
                showAddrSuggest();
            } else {
                hideAddrSuggest();
                hideKeyboard();
                updateToolbarState();
            }
        });
        addr.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                openFromAddressBar(addr.getText().toString());
                return true;
            }
            return false;
        });
    }

    private LinearLayout toolbarGroup() {
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.HORIZONTAL);
        group.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1A212B);
        bg.setCornerRadius(px(0.014f));
        bg.setStroke(Math.max(1, px(1f / 2880f)), 0x1AFFFFFF);
        group.setBackground(bg);
        return group;
    }

    private void styleAddressFocus(boolean focused) {
        if (addressBg == null) return;
        addressBg.setColor(focused ? 0xFF1E2938 : 0xFF1A212B);
        addressBg.setStroke(Math.max(2, px((focused ? 3f : 1f) / 2880f)),
                focused ? 0xFF5FA8E8 : 0x1AFFFFFF);
    }

    private void updateAddrClearVisibility() {
        if (btnClearAddr == null || addr == null) return;
        boolean show = addrEditing && addr.getText() != null && addr.getText().length() > 0;
        btnClearAddr.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void setReloadLoadingState(boolean loading) {
        activePageLoading = loading;
        if (btnReload == null || gReload == null || gStop == null) return;
        btnReload.setImageDrawable(loading ? gStop : gReload);
        btnReload.setContentDescription(loading ? "停止加载" : "刷新");
        if (Build.VERSION.SDK_INT >= 26) btnReload.setTooltipText(loading ? "停止加载" : "刷新");
    }

    /** Drop progress/status belonging to a tab that is no longer active. */
    private void clearTransientLoading() {
        setReloadLoadingState(false);
        hideStatus();
        if (loadBar != null) {
            loadBar.animate().cancel();
            loadBar.setScaleX(0f);
            loadBar.setAlpha(0f);
        }
    }

    private boolean isTabStripShown() {
        return tabStrip != null && tabStrip.getVisibility() == View.VISIBLE;
    }

    private int chromeTopOffset() {
        if (toolbarHidden) return 0;
        return px(TOOLBAR_H / 2880f) + (isTabStripShown() ? px(TAB_STRIP_H / 2880f) : 0);
    }

    private void syncChromeTopOffsets() {
        int top = chromeTopOffset();
        if (loadBar != null && loadBar.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) loadBar.getLayoutParams();
            if (lp.topMargin != top) {
                lp.topMargin = top;
                loadBar.setLayoutParams(lp);
            }
        }
        if (findBar != null && findBar.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) findBar.getLayoutParams();
            if (lp.topMargin != top) {
                lp.topMargin = top;
                findBar.setLayoutParams(lp);
            }
        }
        if (addrSuggestBar != null && addrSuggestBar.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) addrSuggestBar.getLayoutParams();
            int suggestTop = toolbarHidden ? 0 : px(TOOLBAR_H / 2880f);
            if (lp.topMargin != suggestTop) {
                lp.topMargin = suggestTop;
                addrSuggestBar.setLayoutParams(lp);
            }
        }
    }

    /** 顶部极简多标签切换条：仅在开启且同时有 ≥2 个标签且非全屏时显示 */
    private void refreshTabStrip() {
        if (tabStrip == null) return;
        boolean show = tabStripEnabled && !toolbarHidden && tabs.size() > 1;
        if (!show) {
            if (tabStrip.getVisibility() != View.GONE) {
                tabStrip.setVisibility(View.GONE);
                tabStrip.removeAllViews();
                syncChromeTopOffsets();
            }
            return;
        }
        tabStrip.setVisibility(View.VISIBLE);
        tabStrip.removeAllViews();
        BrowserWebView cur = activeTab();
        int idx = 0;
        for (final BrowserWebView w : tabs) {
            final boolean active = (w == cur);
            LinearLayout pill = new LinearLayout(this);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setPadding(px(0.01f), 0, px(0.005f), 0);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(active ? 0xFF1D2B3B : 0xFF151C24);
            bg.setCornerRadius(px(0.01f));
            bg.setStroke(Math.max(1, px((active ? 2f : 1f) / 2880f)),
                    active ? 0xFF5FA8E8 : 0xFF232C37);
            pill.setBackground(bg);

            String title = tabDisplayTitle(w);
            pill.setContentDescription((active ? "当前顶栏标签：" : "顶栏标签：") + title);
            pill.setClickable(true);
            pressable(pill);
            pill.setOnClickListener(v -> {
                if (w != activeTab()) switchToTab(w);
            });

            TextView tv = new TextView(this);
            tv.setText(title);
            tv.setTextColor(active ? 0xFFF2F6FA : 0xFF9AA8B8);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(28f / 2880f));
            tv.setSingleLine(true);
            tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            pill.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (w != homeView) {
                ImageView close = new ImageView(this);
                close.setImageDrawable(new GlyphIcon(getResources(), GlyphIcon.CLOSE,
                        active ? 0xFFC5D4E3 : 0xFF7D8B9B));
                close.setContentDescription("顶栏关闭标签：" + title);
                int cs = px(0.022f);
                close.setPadding(cs / 4, cs / 4, cs / 4, cs / 4);
                pressable(close);
                close.setOnClickListener(v -> closeTabInline(w));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(cs, cs);
                clp.leftMargin = px(0.004f);
                pill.addView(close, clp);
            }

            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (idx > 0) plp.leftMargin = px(0.005f);
            tabStrip.addView(pill, plp);
            idx++;
        }

        ImageView addBtn = new ImageView(this);
        addBtn.setImageDrawable(new GlyphIcon(getResources(), GlyphIcon.PLUS, 0xFF9DD4FF));
        addBtn.setContentDescription("顶栏新建标签");
        int addW = px(0.032f);
        addBtn.setPadding(px(0.006f), px(0.004f), px(0.006f), px(0.004f));
        GradientDrawable addBg = new GradientDrawable();
        addBg.setColor(0xFF16212C);
        addBg.setCornerRadius(px(0.01f));
        addBg.setStroke(Math.max(1, px(1f / 2880f)), 0xFF283747);
        addBtn.setBackground(addBg);
        pressable(addBtn);
        addBtn.setOnClickListener(v -> openTab(HOME_URL));
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(
                addW, ViewGroup.LayoutParams.MATCH_PARENT);
        addLp.leftMargin = px(0.006f);
        tabStrip.addView(addBtn, addLp);

        syncChromeTopOffsets();
    }

    private String tabDisplayTitle(BrowserWebView w) {
        if (w == null) return "标签";
        String url = w.getUrl();
        if (w == homeView || url == null || url.startsWith(HOME_URL)) return "首屏";
        String title = w.getTitle();
        if (title != null && !title.trim().isEmpty() && !title.startsWith("http")) return title.trim();
        return displayName(url);
    }

    private void closeTabInline(BrowserWebView w) {
        if (w == null || w == homeView) return;
        destroyTab(w);
        BrowserWebView next = activeTab();
        if (next != null && next.isHomePage()) pushHomeData();
        updateToolbarState();
    }

    /* -------------------------------------------------- 地址栏联想与快捷条 -- */

    private LinearLayout addrSuggestBar;
    private LinearLayout addrSuggestList;
    private static final String[] ADDR_SNIPPETS = {".com", ".cn", ".org", "www.", "/", "https://"};

    private void buildAddrSuggestBar() {
        addrSuggestBar = new LinearLayout(this);
        addrSuggestBar.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF8131922);
        bg.setCornerRadius(px(0.014f));
        bg.setStroke(Math.max(1, px(1.5f / 2880f)), 0xFF2C394A);
        addrSuggestBar.setBackground(bg);
        addrSuggestBar.setPadding(px(0.012f), px(0.008f), px(0.012f), px(0.008f));
        addrSuggestBar.setElevation(px(0.008f));
        addrSuggestBar.setClickable(true);
        addrSuggestBar.setVisibility(View.GONE);

        // 第一行：常用网址后缀快捷条 + 粘贴/收起
        LinearLayout snippets = new LinearLayout(this);
        snippets.setOrientation(LinearLayout.HORIZONTAL);
        snippets.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < ADDR_SNIPPETS.length; i++) {
            final String token = ADDR_SNIPPETS[i];
            TextView chip = makeSnippetChip(token, "补全：" + token, false,
                    v -> insertAddrSnippet(token));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, px(0.036f), 1f);
            lp.rightMargin = px(0.006f);
            snippets.addView(chip, lp);
        }
        TextView pasteChip = makeSnippetChip("粘贴", "粘贴剪贴板", true, v -> pasteToAddressBar());
        LinearLayout.LayoutParams pasteLp = new LinearLayout.LayoutParams(px(0.068f), px(0.036f));
        pasteLp.rightMargin = px(0.006f);
        snippets.addView(pasteChip, pasteLp);

        TextView closeChip = makeSnippetChip("收起", "收起联想栏", false, v -> {
            hideKeyboard();
            if (addr != null) addr.clearFocus();
            BrowserWebView cur = activeTab();
            if (cur != null) cur.requestFocus();
        });
        snippets.addView(closeChip, new LinearLayout.LayoutParams(px(0.068f), px(0.036f)));
        addrSuggestBar.addView(snippets, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        addrSuggestList = new LinearLayout(this);
        addrSuggestList.setOrientation(LinearLayout.VERTICAL);
        addrSuggestList.setPadding(0, px(0.006f), 0, 0);
        addrSuggestBar.addView(addrSuggestList, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = px(TOOLBAR_H / 2880f);
        lp.leftMargin = px(0.04f);
        lp.rightMargin = px(0.04f);
        root.addView(addrSuggestBar, lp);
    }

    private TextView makeSnippetChip(String text, String desc, boolean accent, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setContentDescription(desc);
        tv.setTextColor(accent ? 0xFF9DD4FF : 0xFFDCE4EC);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(28f / 2880f));
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(accent ? 0xFF1D3248 : 0xFF1B232E);
        bg.setCornerRadius(px(0.009f));
        bg.setStroke(Math.max(1, px(1f / 2880f)), accent ? 0xFF396188 : 0xFF2B3544);
        tv.setBackground(bg);
        pressable(tv);
        tv.setOnClickListener(click);
        return tv;
    }

    private void insertAddrSnippet(String snippet) {
        if (addr == null) return;
        android.text.Editable ed = addr.getText();
        if (ed == null) return;
        int start = Math.max(0, addr.getSelectionStart());
        int end = Math.max(0, addr.getSelectionEnd());
        if (start > end) { int tmp = start; start = end; end = tmp; }
        if (start == 0 && end == ed.length() && ed.length() > 0
                && (snippet.startsWith(".") || "/".equals(snippet))) {
            // 全选态点后缀（如 .com / .cn）：追到末尾而不是删掉刚输的词
            start = ed.length();
            end = ed.length();
        }
        ed.replace(start, end, snippet);
        addr.setSelection(start + snippet.length());
    }

    private void pasteToAddressBar() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null
                    && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence clip = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                if (clip != null) {
                    String s = clip.toString().trim();
                    if (!s.isEmpty() && addr != null) {
                        addr.setText(s);
                        addr.setSelection(s.length());
                        return;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        showStatus("剪贴板为空", 1200);
    }

    private void showAddrSuggest() {
        if (addrSuggestBar == null || pageVisible()
                || (sheetLayer != null && sheetLayer.getVisibility() == View.VISIBLE)) return;
        updateAddrSuggest(addr == null ? "" : addr.getText().toString());
        addrSuggestBar.setVisibility(View.VISIBLE);
        addrSuggestBar.bringToFront();
        if (status != null && status.getVisibility() == View.VISIBLE) status.bringToFront();
    }

    private void hideAddrSuggest() {
        if (addrSuggestBar != null && addrSuggestBar.getVisibility() == View.VISIBLE) {
            addrSuggestBar.setVisibility(View.GONE);
        }
    }

    private void updateAddrSuggest(String rawQuery) {
        if (addrSuggestList == null) return;
        addrSuggestList.removeAllViews();
        String q = rawQuery == null ? "" : rawQuery.trim();
        String low = q.toLowerCase(java.util.Locale.US);
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        int count = 0;
        final int maxItems = 5;

        // 1) 优先匹配书签
        for (String url : store.favorites()) {
            if (count >= maxItems) break;
            String key = SiteStore.canonical(url);
            if (seen.contains(key)) continue;
            String title = displayName(url);
            if (!low.isEmpty()
                    && !title.toLowerCase(java.util.Locale.US).contains(low)
                    && !url.toLowerCase(java.util.Locale.US).contains(low)) {
                continue;
            }
            seen.add(key);
            addrSuggestList.addView(makeSuggestRow(GlyphIcon.STAR, 0xFFF5C542, title, url,
                    v -> openFromAddressBar(url)));
            count++;
        }

        // 2) 再补历史记录
        for (SiteStore.Visit visit : store.visits()) {
            if (count >= maxItems) break;
            String key = SiteStore.canonical(visit.url);
            if (seen.contains(key)) continue;
            String title = (visit.title == null || visit.title.isEmpty() || visit.title.startsWith("http"))
                    ? displayName(visit.url) : visit.title;
            if (!low.isEmpty()
                    && !title.toLowerCase(java.util.Locale.US).contains(low)
                    && !visit.url.toLowerCase(java.util.Locale.US).contains(low)) {
                continue;
            }
            seen.add(key);
            addrSuggestList.addView(makeSuggestRow(GlyphIcon.CLOCK, 0xFF8FB4D8, title, visit.url,
                    v -> openFromAddressBar(visit.url)));
            count++;
        }

        // 3) 输入非空时，末尾提供直接访问或搜索项
        if (!q.isEmpty()) {
            final String input = q;
            String direct = normalizeInput(q);
            boolean isUrl = direct != null && !direct.equals(searchUrlFor(q));
            String label = isUrl ? ("访问 " + q) : ("搜索 “" + q + "”");
            addrSuggestList.addView(makeSuggestRow(GlyphIcon.SEARCH, 0xFF7CC4FF, label,
                    isUrl ? direct : ("使用" + engineName(store.engine()) + "搜索"),
                    v -> openFromAddressBar(input)));
        }
    }

    private View makeSuggestRow(int glyph, int iconColor, String title, String sub,
                                View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(0.008f), px(0.007f), px(0.008f), px(0.007f));
        addRowRipple(row);
        row.setClickable(true);
        row.setContentDescription("建议：" + title);
        row.setOnClickListener(click);

        ImageView iv = new ImageView(this);
        iv.setImageDrawable(new GlyphIcon(getResources(), glyph, iconColor));
        int s = px(0.018f);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(s, s);
        ilp.rightMargin = px(0.01f);
        row.addView(iv, ilp);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFE6EDF5);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(32f / 2880f));
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.rightMargin = px(0.012f);
        row.addView(t, tlp);

        TextView u = new TextView(this);
        u.setText(sub);
        u.setTextColor(0xFF7E8D9E);
        u.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(26f / 2880f));
        u.setSingleLine(true);
        u.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(u, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    /* -------------------------------------------------- 单手手势浮层指示 -- */

    private ImageView edgeIndicator;
    private GradientDrawable edgeIndicatorBg;
    private GlyphIcon edgeBackIcon;
    private GlyphIcon edgeFwdIcon;
    private LinearLayout pullIndicator;
    private GradientDrawable pullIndicatorBg;
    private ImageView pullIconView;
    private TextView pullTextView;

    private void buildGestureIndicators() {
        edgeIndicator = new ImageView(this);
        edgeBackIcon = new GlyphIcon(getResources(), GlyphIcon.BACK, 0xFFE8EDF2);
        edgeFwdIcon = new GlyphIcon(getResources(), GlyphIcon.FORWARD, 0xFFE8EDF2);
        edgeIndicator.setImageDrawable(edgeBackIcon);
        edgeIndicatorBg = new GradientDrawable();
        edgeIndicatorBg.setShape(GradientDrawable.OVAL);
        edgeIndicatorBg.setColor(0xE018222E);
        edgeIndicatorBg.setStroke(Math.max(2, px(2f / 2880f)), 0xFF3A4B5F);
        edgeIndicator.setBackground(edgeIndicatorBg);
        int es = px(0.044f);
        edgeIndicator.setPadding(es / 4, es / 4, es / 4, es / 4);
        edgeIndicator.setElevation(px(0.006f));
        edgeIndicator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        edgeIndicator.setVisibility(View.GONE);
        root.addView(edgeIndicator, new FrameLayout.LayoutParams(es, es, Gravity.START | Gravity.CENTER_VERTICAL));

        pullIndicator = new LinearLayout(this);
        pullIndicator.setOrientation(LinearLayout.HORIZONTAL);
        pullIndicator.setGravity(Gravity.CENTER_VERTICAL);
        pullIndicatorBg = new GradientDrawable();
        pullIndicatorBg.setColor(0xE818222E);
        pullIndicatorBg.setCornerRadius(px(0.02f));
        pullIndicatorBg.setStroke(Math.max(2, px(2f / 2880f)), 0xFF3A4B5F);
        pullIndicator.setBackground(pullIndicatorBg);
        pullIndicator.setPadding(px(0.014f), px(0.007f), px(0.016f), px(0.007f));
        pullIndicator.setElevation(px(0.006f));
        pullIndicator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        pullIndicator.setVisibility(View.GONE);

        pullIconView = new ImageView(this);
        pullIconView.setImageDrawable(new GlyphIcon(getResources(), GlyphIcon.REFRESH, 0xFFDCE6F2));
        int ps = px(0.018f);
        LinearLayout.LayoutParams pilp = new LinearLayout.LayoutParams(ps, ps);
        pilp.rightMargin = px(0.008f);
        pullIndicator.addView(pullIconView, pilp);

        pullTextView = new TextView(this);
        pullTextView.setText("下拉刷新");
        pullTextView.setTextColor(0xFFE6EEF6);
        pullTextView.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(28f / 2880f));
        pullIndicator.addView(pullTextView);

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        plp.topMargin = px(TOOLBAR_H / 2880f) + px(0.012f);
        root.addView(pullIndicator, plp);
    }

    @Override
    public void onEdgeSwipe(BrowserWebView web, int dir, float progress, boolean finished, boolean committed) {
        if (!isActiveTab(web) || edgeIndicator == null) return;
        if (finished) {
            edgeIndicator.animate().cancel();
            edgeIndicator.setVisibility(View.GONE);
            if (committed) {
                if (dir < 0) {
                    onNativeBack(web, false);
                    updateToolbarState();
                } else if (web.canGoForward()) {
                    web.goForward();
                    updateToolbarState();
                }
            }
            return;
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) edgeIndicator.getLayoutParams();
        int wantGravity = (dir < 0 ? Gravity.START : Gravity.END) | Gravity.CENTER_VERTICAL;
        if (lp.gravity != wantGravity) {
            lp.gravity = wantGravity;
            edgeIndicator.setLayoutParams(lp);
        }
        edgeIndicator.setImageDrawable(dir < 0 ? edgeBackIcon : edgeFwdIcon);
        boolean ready = progress >= 1f;
        edgeIndicatorBg.setColor(ready ? 0xEE1F4469 : 0xE018222E);
        edgeIndicatorBg.setStroke(Math.max(2, px(2f / 2880f)), ready ? 0xFF7CC4FF : 0xFF3A4B5F);
        float p = Math.min(1.2f, Math.max(0f, progress));
        float offset = px(0.01f) + px(0.026f) * p;
        edgeIndicator.setTranslationX(dir < 0 ? offset : -offset);
        float sc = 0.84f + 0.18f * Math.min(1f, p);
        edgeIndicator.setScaleX(sc);
        edgeIndicator.setScaleY(sc);
        edgeIndicator.setAlpha(Math.min(1f, 0.35f + p * 0.75f));
        if (edgeIndicator.getVisibility() != View.VISIBLE) {
            edgeIndicator.setVisibility(View.VISIBLE);
            edgeIndicator.bringToFront();
        }
    }

    @Override
    public void onPullRefresh(BrowserWebView web, float progress, boolean finished, boolean committed) {
        if (!isActiveTab(web) || pullIndicator == null) return;
        if (finished) {
            pullIndicator.animate().cancel();
            pullIndicator.setVisibility(View.GONE);
            if (committed && !web.isHomePage()) {
                web.reload();
                showStatus("正在刷新…", 1000);
            }
            return;
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) pullIndicator.getLayoutParams();
        int baseTop = chromeTopOffset() + px(0.008f);
        if (lp.topMargin != baseTop) {
            lp.topMargin = baseTop;
            pullIndicator.setLayoutParams(lp);
        }
        boolean ready = progress >= 1f;
        pullIndicatorBg.setColor(ready ? 0xEE1F4469 : 0xE818222E);
        pullIndicatorBg.setStroke(Math.max(2, px(2f / 2880f)), ready ? 0xFF7CC4FF : 0xFF3A4B5F);
        pullTextView.setText(ready ? "松手刷新" : "下拉刷新");
        pullIconView.setRotation(progress * 200f);
        float p = Math.min(1.25f, Math.max(0f, progress));
        pullIndicator.setTranslationY(px(0.026f) * p);
        pullIndicator.setAlpha(Math.min(1f, 0.3f + p * 0.8f));
        if (pullIndicator.getVisibility() != View.VISIBLE) {
            pullIndicator.setVisibility(View.VISIBLE);
            pullIndicator.bringToFront();
        }
    }

    private void applyTextZoom(BrowserWebView w) {
        if (w == null) return;
        try {
            w.getSettings().setTextZoom(w.isHomePage() ? 100 : webTextZoom);
        } catch (Throwable ignored) {
        }
    }

    private void setWebTextZoom(int zoom) {
        webTextZoom = zoom;
        saveUiState();
        for (BrowserWebView w : tabs) applyTextZoom(w);
        showStatus("网页字号：" + zoom + "%", 1500);
    }

    private void applyGesturesToAllTabs() {
        for (BrowserWebView w : tabs) {
            if (w != null) w.setGesturesEnabled(gesturesEnabled);
        }
    }

    /** 工具条按钮：统一按下反馈 + 可读 contentDescription（控件树/无障碍都能读到语义） */
    private ImageView makeBtn(int glyph, int iconPad, String desc) {
        ImageView v = new ImageView(this);
        v.setImageDrawable(new GlyphIcon(getResources(), glyph, 0xFFE8EDF2));
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.setPadding(iconPad, iconPad, iconPad, iconPad);
        v.setClickable(true);
        v.setFocusable(false);
        v.setContentDescription(desc);
        if (Build.VERSION.SDK_INT >= 26) v.setTooltipText(desc);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(px(0.011f));
        v.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x2EFFFFFF), null, mask));
        pressable(v);
        return v;
    }

    /**
     * 回主页：只把首屏切到前台。不再销毁其它标签页、也不重新加载首屏 ——
     * 首屏自己的状态（滚到的位置、展开状态）保得住；网页标签留在栈里，切标签还能回来。
     */
    private void goHomeTab() {
        hideAddrSuggest();
        hideKeyboard();
        if (addr != null) addr.clearFocus();
        BrowserWebView home = homeView;
        if (home == null) return;
        if (home != activeTab()) switchToTab(home);
    }

    private void toggleBookmark() {
        BrowserWebView w = activeTab();
        if (w == null) return;
        String url = w.getUrl();
        if (url == null || url.startsWith(HOME_URL)) {
            showStatus("先打开一个网页再加收藏", 1600);
            return;
        }
        if (store.isFavorite(url)) {
            store.removeFavorite(url);
            showStatus(getString(R.string.unfavorited), 1500);
        } else if (store.addFavorite(url)) {
            showStatus(getString(R.string.favorited), 1500);
        } else {
            showStatus(getString(R.string.fav_limit, SiteStore.MAX_FAVORITES), 2000);
        }
        pushHomeData();
        updateToolbarState();
    }

    /** 地址栏内容 → 真实 URL。不是网址就当搜索词（车机上多数时候是想搜点什么） */
    String normalizeInput(String input) {
        if (input == null) return null;
        String s = input.trim();
        if (s.length() == 0) return null;
        String low = s.toLowerCase();
        if (low.startsWith("http://") || low.startsWith("https://")
                || low.startsWith("file://") || low.startsWith("about:")) {
            return s;
        }
        if (!s.contains(" ") && looksLikeAddress(s)) {
            return "https://" + s;
        }
        return searchUrlFor(s);
    }

    /**
     * 像不像一个网址（不含协议）。
     *
     * 除了 example.com 这种，还得认 127.0.0.1:8099/hover.html、localhost:8080 这类
     * 调试地址 —— 之前只认「字母 TLD」，IP 和端口会被当成搜索词去搜，很反直觉。
     */
    private static boolean looksLikeAddress(String s) {
        if (s.matches("[\\w\\-.:]+\\.[a-zA-Z]{2,}(:\\d+)?(/.*)?")) return true;
        if (s.matches("\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?(/.*)?")) return true;
        if (s.matches("localhost(:\\d+)?(/.*)?")) return true;
        // 带端口的局域网名：nas:5000、router:8080
        if (s.matches("[\\w\\-]+:\\d+(/.*)?")) return true;
        return false;
    }

    /** 按设置里选的搜索引擎拼搜索地址（地址栏输入的纯文字走这里） */
    private String searchUrlFor(String q) {
        String id = store.engine();
        String prefix;
        if ("bing".equals(id)) {
            prefix = "https://cn.bing.com/search?q=";
        } else if ("sogou".equals(id)) {
            prefix = "https://www.sogou.com/web?query=";
        } else if ("google".equals(id)) {
            prefix = "https://www.google.com/search?q=";
        } else {
            prefix = "https://www.baidu.com/s?wd=";
        }
        return prefix + Uri.encode(q);
    }
    private void openFromAddressBar(String text) {
        String url = normalizeInput(text);
        if (url == null) return;
        hideAddrSuggest();
        hideKeyboard();
        addr.clearFocus();
        BrowserWebView w = activeTab();
        if (w == null) return;
        if (BrowserWebView.isDownloadableUrl(url)) {
            onDownload(w, url, w.getSettings().getUserAgentString(), null,
                    BrowserWebView.mimeOfUrl(url), -1);
        } else if (w.isHomePage()) {
            openTab(url);          // 首屏上开新标签，保住首屏
        } else {
            w.loadUrl(url);        // 网页上原地跳转（返回键还能回来）
        }
        // 关键：clearFocus() 之后 MuMu/部分车机会把焦点又还给地址栏，
        // 结果地址栏一直停在“用户刚才敲的那串字”，永远不跟着页面走。
        // 主动把焦点交给 WebView，地址栏才真正退出编辑态。
        BrowserWebView now = activeTab();
        if (now != null) now.requestFocus();
    }

    private void hideKeyboard() {
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && addr != null) {
                imm.hideSoftInputFromWindow(addr.getWindowToken(), 0);
            }
        } catch (Throwable ignored) {
        }
    }

    private void updateToolbarState() {
        BrowserWebView w = activeTab();
        if (w == null) return;
        String url = w.getUrl();
        if (addr != null && !addrEditing) {
            if (url == null || url.startsWith(HOME_URL)) addr.setText("");
            else addr.setText(url);
        }
        // 后退不只看 WebView 历史：当前页即使没有历史，也能回到主页/父页
        boolean canBack = w.canGoBack() || !w.isHomePage() || pageVisible();
        boolean canForward = w.canGoForward();
        if (gBack != null) gBack.setColor(canBack ? 0xFFE8EDF2 : 0xFF5D6875);
        if (gFwd != null) gFwd.setColor(canForward ? 0xFFE8EDF2 : 0xFF5D6875);
        if (btnBack != null) { btnBack.setEnabled(canBack); btnBack.setAlpha(canBack ? 1f : 0.55f); }
        if (btnFwd != null) { btnFwd.setEnabled(canForward); btnFwd.setAlpha(canForward ? 1f : 0.55f); }
        if (gStar != null) {
            boolean marked = url != null && !url.startsWith(HOME_URL) && store.isFavorite(url);
            gStar.setColor(marked ? 0xFFF5C542 : 0xFFE8EDF2);
        }
        if (tabCountBadge != null) {
            tabCountBadge.setText(String.valueOf(Math.max(1, tabs.size())));
        }
        if (w.isHomePage() && activePageLoading) {
            setReloadLoadingState(false);
        }
        refreshTabStrip();
    }

    /** 只负责把地址栏文字对齐到当前页真实 URL；正在输入时绝不打扰 */
    private void syncAddressBar() {
        try {
            if (addr == null || addr.hasFocus()) return;
            BrowserWebView w = activeTab();
            if (w == null) return;
            String url = w.getUrl();
            if (url == null || url.startsWith("about:") || url.startsWith("data:")) return;
            String shown = addr.getText().toString();
            if (url.startsWith(HOME_URL)) {
                if (!shown.isEmpty()) addr.setText("");
                return;
            }
            if (!url.equals(shown)) addr.setText(url);
        } catch (Throwable ignored) {
        }
    }

    /* ---------------------------------------------------------- 标签页 -- */
    /*
     * 上游有标签栈（最多 5 个、首屏永驻栈底），但车机上没有任何入口能看到它 ——
     * 用户只能靠"返回"一层层退。这里补一个标签列表，点一下就切。
     */
    /** 缩略图是不是有内容：整屏接近纯黑（页面还没画出来）就当没抓到 */
    private static boolean thumbUsable(Bitmap b) {
        if (b == null || b.isRecycled() || b.getWidth() < 2 || b.getHeight() < 2) return false;
        long sum = 0;
        int n = 0;
        int stepX = Math.max(1, b.getWidth() / 40);
        int stepY = Math.max(1, b.getHeight() / 40);
        for (int y = 0; y < b.getHeight(); y += stepY) {
            for (int x = 0; x < b.getWidth(); x += stepX) {
                int c = b.getPixel(x, y);
                sum += (((c >> 16) & 0xFF) + ((c >> 8) & 0xFF) + (c & 0xFF)) / 3;
                n++;
            }
        }
        long avg = n > 0 ? sum / n : 0;
        return n > 0 && avg >= 40;
    }
    /**
     * 抓一张标签缩略图。只在标签可见时调用（抓的是屏幕上的硬件图层），
     * 页面被遮住或已经切走就别抓，否则截到的是遮罩。
     */
    private void captureTabThumb(final BrowserWebView w, long delayMs, final Runnable after) {
        if (w == null) {
            if (after != null) after.run();
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // PixelCopy.request(Window, …) 是 API 26 起；低版本先不抓，卡片走占位图
            if (after != null) after.run();
            return;
        }
        Runnable job = new Runnable() {
            @Override public void run() {
                if (w.getWidth() <= 0 || w.getHeight() <= 0 || w.getVisibility() != View.VISIBLE) {
                    if (after != null) after.run();
                    return;
                }
                // 整页盖在上面或功能面板打开时别抓，抓到的会是遮罩/黑帧
                if (pageVisible() || (sheetLayer != null && sheetLayer.getVisibility() == View.VISIBLE)) {
                    if (after != null) after.run();
                    return;
                }
                // 标签已经被关掉/已经不在栈里就不抓了
                if (!tabs.contains(w)) {
                    if (after != null) after.run();
                    return;
                }
                // 同一个标签 1.2s 内只抓一次（onPageCommitVisible 和 onPageFinished 会连着来）
                Long last = thumbStamps.get(w);
                if (delayMs > 0 && last != null
                        && SystemClock.uptimeMillis() - last < 1200L) {
                    if (after != null) after.run();
                    return;
                }
                final int vw = w.getWidth();
                final int vh = w.getHeight();
                final int[] loc = new int[2];
                w.getLocationInWindow(loc);
                final int tw = Math.min(560, vw);
                final int th = Math.max(1, Math.round(tw * (float) vh / vw));
                final Bitmap small;
                try {
                    // PixelCopy 会按目标位图尺寸缩放，避免先申请整屏 17MB 再缩图。
                    small = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
                } catch (Throwable t) {
                    if (after != null) after.run();
                    return;
                }
                try {
                    PixelCopy.request(getWindow(),
                            new Rect(loc[0], loc[1], loc[0] + vw, loc[1] + vh), small,
                            new PixelCopy.OnPixelCopyFinishedListener() {
                                @Override public void onPixelCopyFinished(int result) {
                                    if (result == PixelCopy.SUCCESS && !isFinishing() && !isDestroyed()
                                            && tabs.contains(w) && thumbUsable(small)) {
                                        Bitmap old = tabThumbs.put(w, small);
                                        thumbStamps.put(w, SystemClock.uptimeMillis());
                                        if (old != null && old != small && !old.isRecycled()) {
                                            if (pageVisible()) pendingThumbRecycle.add(old);
                                            else old.recycle();
                                        }
                                    } else {
                                        small.recycle();
                                    }
                                    if (after != null && !isFinishing() && !isDestroyed()) after.run();
                                }
                            }, uiHandler);
                } catch (Throwable t) {
                    if (!small.isRecycled()) small.recycle();
                    if (after != null) after.run();
                }
            }
        };
        if (delayMs > 0) uiHandler.postDelayed(job, delayMs);
        else uiHandler.post(job);
    }

    /** 打开标签页之前先把当前画面抓下来，卡片里的缩略图才是最新的 */
    private void showTabsWithThumb(long delayMs) {
        captureTabThumb(activeTab(), delayMs, new Runnable() {
            @Override public void run() {
                showTabs();
            }
        });
    }
    private void showTabs() {
        final BrowserWebView[] arr = tabs.toArray(new BrowserWebView[0]);
        LinearLayout body = openPage("标签页 · " + arr.length, "新建", new View.OnClickListener() {
            @Override public void onClick(View v) {
                closePage();
                openTab(HOME_URL);
            }
        });
        if (arr.length == 0) {
            body.addView(pageEmpty("没有打开的标签页", "点右上角「新建」开一个"));
            return;
        }
        LinearLayout row = null;
        for (int i = 0; i < arr.length; i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                body.addView(row, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, px(0.23f), 1f);
            lp.rightMargin = (i % 3 == 2) ? 0 : px(0.008f);
            lp.bottomMargin = px(0.008f);
            row.addView(makeTabCard(arr[i], arr[i] == activeTab()), lp);
        }
        int rem = arr.length % 3;
        if (rem != 0 && row != null) {
            for (int i = rem; i < 3; i++) {
                row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
            }
        }

        // 标签多了以后，一个个点 ✕ 太慢：给一个「关闭其他」的兜底
        if (arr.length > 1) {
            TextView closeOthers = new TextView(this);
            closeOthers.setText("关闭其他标签页");
            closeOthers.setTextColor(0xFFFFB4AA);
            closeOthers.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(32f / 2880f));
            closeOthers.setGravity(Gravity.CENTER);
            closeOthers.setMinHeight(px(0.055f));
            GradientDrawable closeBg = new GradientDrawable();
            closeBg.setColor(0xFF241B20);
            closeBg.setCornerRadius(px(0.012f));
            closeOthers.setBackground(closeBg);
            closeOthers.setPadding(0, px(0.022f), 0, px(0.022f));
            pressable(closeOthers);
            closeOthers.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    askConfirm("关闭其他标签页", "只保留当前显示的这一页（首屏保留）。", "关闭", new Runnable() {
                        @Override public void run() {
                            BrowserWebView keep = activeTab();
                            boolean keepIsHome = keep != null && keep.isHomePage();
                            // 留下的本身就是首屏时，由它接管 homeView
                            if (keepIsHome) homeView = keep;
                            java.util.ArrayList<BrowserWebView> others = new java.util.ArrayList<>();
                            for (BrowserWebView w : tabs) {
                                if (w == keep) continue;
                                if (!keepIsHome && w == homeView) continue;
                                others.add(w);
                            }
                            for (BrowserWebView w : others) destroyTab(w);
                            showTabs();
                        }
                    });
                }
            });
            LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            closeLp.topMargin = px(0.02f);
            body.addView(closeOthers, closeLp);
        }
    }

    /** 标签卡片：标题 + 网址 + 右上角关闭 */
    private View makeTabCard(final BrowserWebView w, boolean active) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = px(0.012f);
        card.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(active ? 0xFF1A2937 : 0xFF151B23);
        bg.setCornerRadius(px(0.012f));
        bg.setStroke(Math.max(2, px((active ? 3f : 2f) / 2880f)),
                active ? 0xFF77B8E8 : 0xFF27313D);
        card.setBackground(bg);
        card.setContentDescription((active ? "当前标签：" : "标签：") + w.getTitle());
        pressable(card);
        card.setOnClickListener(v -> {
            switchToTab(w);
            closePage();
        });

        String url = w.getUrl();
        String title = w.getTitle();
        if (url == null || url.startsWith(HOME_URL)) {
            title = "首屏";
            url = "本地页面";
        } else if (title == null || title.trim().isEmpty()) {
            title = url;
        }

        int thumbH = px(0.12f);
        Bitmap thumb = tabThumbs.get(w);
        if (thumb != null && !thumb.isRecycled()) {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(thumb);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setClipToOutline(true);
            GradientDrawable ph = new GradientDrawable();
            ph.setColor(0xFF0E1218);
            ph.setCornerRadius(px(0.008f));
            iv.setBackground(ph);
            card.addView(iv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, thumbH));
        } else {
            TextView ph = new TextView(this);
            String letter = (title != null && title.length() > 0)
                    ? title.substring(0, 1).toUpperCase() : "·";
            ph.setText(letter);
            ph.setTextColor(active ? 0xFF77B8E8 : 0xFF536273);
            ph.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(104f / 2880f));
            ph.setGravity(Gravity.CENTER);
            GradientDrawable phBg = new GradientDrawable();
            phBg.setColor(active ? 0xFF15212C : 0xFF0E1218);
            phBg.setCornerRadius(px(0.008f));
            ph.setBackground(phBg);
            card.addView(ph, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, thumbH));
        }

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(0, px(0.008f), 0, 0);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFE6E9F0);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(38f / 2880f));
        t.setMaxLines(2);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        top.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (active) {
            TextView current = new TextView(this);
            current.setText("当前");
            current.setTextColor(0xFF9DD4FF);
            current.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(26f / 2880f));
            current.setGravity(Gravity.CENTER);
            current.setPadding(px(0.006f), px(0.004f), px(0.006f), px(0.004f));
            GradientDrawable badge = new GradientDrawable();
            badge.setColor(0xFF203648);
            badge.setCornerRadius(px(0.008f));
            current.setBackground(badge);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = px(0.008f);
            top.addView(current, lp);
        }

        ImageView close = new ImageView(this);
        close.setImageDrawable(new GlyphIcon(getResources(), GlyphIcon.CLOSE, 0xFFAAB7C5));
        int cs = px(0.042f);
        close.setContentDescription("关闭标签：" + title);
        close.setPadding(cs / 4, cs / 4, cs / 4, cs / 4);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setColor(0xFF222C37);
        closeBg.setCornerRadius(cs / 2f);
        close.setBackground(closeBg);
        pressable(close);
        close.setOnClickListener(v -> closeTabView(w));
        top.addView(close, new LinearLayout.LayoutParams(cs, cs));
        card.addView(top, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView u = new TextView(this);
        u.setText(url);
        u.setTextColor(0xFF8B98A8);
        u.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(28f / 2880f));
        u.setSingleLine(true);
        u.setEllipsize(android.text.TextUtils.TruncateAt.END);
        u.setPadding(0, px(0.006f), 0, 0);
        card.addView(u);
        return card;
    }
    private void destroyTab(BrowserWebView w) {
        if (w == null) return;
        boolean wasActive = (w == activeTab());
        tabs.remove(w);
        host.removeView(w);
        thumbStamps.remove(w);
        Bitmap dead = tabThumbs.remove(w);
        // 标签页正开着时卡片上的 ImageView 还在用这张图，先别 recycle
        if (dead != null && !dead.isRecycled()) {
            if (pageVisible()) pendingThumbRecycle.add(dead);
            else dead.recycle();
        }
        if (activeWeb == w) activeWeb = tabs.peekLast();
        try {
            w.destroy();
        } catch (Throwable ignored) {
        }
        if (wasActive) {
            BrowserWebView next = activeTab();
            if (next != null) {
                next.setVisibility(View.VISIBLE);
                next.onResume();
                if (!pageVisible()) next.requestFocus();
                next.resetBackPress();
            }
        }
    }

    /** 关掉某个标签页（不是只有栈顶那个） */
    private void closeTabView(BrowserWebView w) {
        if (w == null) return;
        if (w == homeView) {
            showStatus("首屏不能关闭", 1400);
            return;
        }
        destroyTab(w);
        updateToolbarState();
        showTabs();
    }

    /** 切到某个标签页：只改显示，不动标签顺序（首屏因此可以放心切到前面） */
    private void switchToTab(BrowserWebView target) {
        if (target == null || target == activeTab()) return;
        BrowserWebView cur = activeTab();
        if (cur != null) {
            cur.onPause();
            cur.setVisibility(View.GONE);
        }
        activeWeb = target;
        target.setVisibility(View.VISIBLE);
        resetMotion(target);
        if (motionEnabled()) {
            target.setAlpha(0.94f);
            target.setTranslationX(px(0.012f));
            target.animate().alpha(1f).translationX(0f).setDuration(140)
                    .setInterpolator(MOTION_ENTER).start();
        }
        target.onResume();
        if (!pageVisible()) target.requestFocus();
        target.resetBackPress();
        clearTransientLoading();
        if (target.isHomePage()) pushHomeData();
        updateToolbarState();
    }

    /* ------------------------------------------------------------ 菜单 -- */

    private void showMenu() {
        BrowserWebView w = activeTab();
        final boolean desktop = (w == null) || w.isDesktopUa();
        final String[] items = new String[]{
                desktop ? "切换为手机版网页" : "切换为桌面版网页",
                "搜索引擎",
                "刷新页面",
                "清除缓存",
                "关于"
        };
        new AlertDialog.Builder(this)
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        BrowserWebView cur = activeTab();
                        if (which == 0) {
                            if (cur != null) cur.setDesktopUa(!desktop);
                        } else if (which == 1) {
                            showEnginePicker();
                        } else if (which == 2) {
                            if (cur != null) cur.reload();
                        } else if (which == 3) {
                            if (cur != null) {
                                cur.clearCache(true);
                                showStatus("缓存已清除", 1600);
                            }
                        } else {
                            showAbout();
                        }
                    }
                })
                .show();
    }

    /* ------------------------------------------------------ 自动更新 -- */
    /*
     * 6.10：仓库公开后，检查更新走 GitHub Release API —— 匿名可读，APK 里不含任何 token。
     * 链路：检查 → DownloadManager 下载 → 校验 sha256 与大小 → 系统安装器。
     * 任何一步失败都给出可读原因，不伪装成功；旧源 dl.z736.vip 仍然永久停用。
     */

    private TextView updateStatusView;
    private TextView updateDetailView;
    private UpdateChecker.Result updateResult;
    private boolean updateChecking = false;
    private String updateStatusText = "未检查";
    private String updateErrorText = "";
    private long pendingDownloadId = -1L;
    private String pendingSha = "";
    private long pendingSize = 0L;
    private String pendingVersion = "";
    private int pendingVersionCode = 0;
    private long updateRequestGeneration = 0L;
    private boolean updateDownloadResolving = false;
    private boolean activityDestroyed = false;
    private BroadcastReceiver downloadReceiver;

    private TextView updateActionButton(String text, View.OnClickListener click) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(0xFF9CCBFF);
        b.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(34f / 2880f));
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(px(0.036f));
        b.setMinimumWidth(px(0.09f));
        b.setPadding(px(0.016f), px(0.009f), px(0.016f), px(0.009f));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C2733);
        bg.setCornerRadius(px(0.012f));
        b.setBackground(bg);
        b.setContentDescription(text);   // 语义标签，控件树/无障碍都能读到
        pressable(b);
        b.setOnClickListener(click);
        return b;
    }

    /** 下载完成广播：只在 Activity 存活期间注册，避免进程被杀后残留。 */
    private void registerUpdateReceiver() {
        if (downloadReceiver != null) return;
        downloadReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (intent == null
                        || !DownloadManager.ACTION_DOWNLOAD_COMPLETE.equals(intent.getAction())) return;
                long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L);
                if (pendingDownloadId <= 0 || id != pendingDownloadId) return;
                finishUpdateDownload(id);
            }
        };
        IntentFilter filter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                // 下载完成广播由系统 download provider 发出，必须用 EXPORTED 才收得到
                registerReceiver(downloadReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(downloadReceiver, filter);
            }
        } catch (Throwable t) {
            Log.w(TAG, "注册下载广播失败", t);
            downloadReceiver = null;
        }
    }

    private void unregisterUpdateReceiver() {
        if (downloadReceiver == null) return;
        try {
            unregisterReceiver(downloadReceiver);
        } catch (Throwable ignored) {
        }
        downloadReceiver = null;
    }

    /** 重进应用时续查一次待安装的下载：可能下载在后台已经完成。 */
    private void resumePendingUpdate() {
        if (pendingDownloadId <= 0) return;
        uiHandler.postDelayed(new Runnable() {
            @Override public void run() {
                if (pendingDownloadId > 0) finishUpdateDownload(pendingDownloadId);
            }
        }, 800L);
    }

    /** 工作线程请求 API，结果回主线程；不阻塞 UI。 */
    private void checkForUpdate(final boolean manual) {
        if (updateChecking) return;
        final long requestGeneration = ++updateRequestGeneration;
        updateChecking = true;
        updateErrorText = "";
        updateStatusText = "正在检查更新…";
        refreshUpdateCard();
        if (manual) showStatus("正在检查更新…", 1800);
        new Thread(new Runnable() {
            @Override public void run() {
                UpdateChecker.Result fetched = null;
                String error = "";
                try {
                    fetched = UpdateChecker.fetchLatest();
                } catch (Throwable t) {
                    error = (t.getMessage() == null || t.getMessage().isEmpty())
                            ? t.getClass().getSimpleName() : t.getMessage();
                }
                final UpdateChecker.Result result = fetched;
                final String err = error;
                uiHandler.post(new Runnable() {
                    @Override public void run() {
                        if (activityDestroyed || requestGeneration != updateRequestGeneration) return;
                        updateChecking = false;
                        if (result != null) {
                            updateResult = result;
                            updateErrorText = "";
                            int comparison = UpdateChecker.compareVersions(result.versionName, BuildConfig.VERSION_NAME);
                            if (comparison > 0) updateStatusText = "发现新版本 " + result.versionName;
                            else if (comparison < 0) {
                                updateStatusText = "发布通道版本过旧 " + result.versionName;
                                updateErrorText = "清单版本低于当前安装版本，请联系维护者";
                            } else updateStatusText = "已是最新 " + BuildConfig.VERSION_NAME;
                            if (manual) showStatus(updateStatusText, 2200);
                        } else {
                            updateResult = null;
                            updateStatusText = "检查失败";
                            updateErrorText = err;
                            if (manual) showStatus("检查更新失败：" + err, 3200);
                        }
                        refreshUpdateCard();
                    }
                });
            }
        }, "update-check").start();
    }

    /** 只刷新关于页卡片；别的页面（或卡片已被换掉）时什么都不做。 */
    private void refreshUpdateCard() {
        if (updateStatusView == null || !pageVisible()) return;
        int color = 0xFFD8E0E8;
        if (!updateErrorText.isEmpty()) {
            color = 0xFFFFC46B;
        } else if (updateResult != null && updateResult.isNewerThan(BuildConfig.VERSION_NAME)) {
            color = 0xFF7DDC9A;
        }
        updateStatusView.setText(updateStatusText);
        updateStatusView.setTextColor(color);
        if (updateDetailView == null) return;
        String detail;
        if (!updateErrorText.isEmpty()) {
            detail = "原因：" + updateErrorText + "\n可重试检查，或打开下载页手动下载。";
        } else if (updateResult == null) {
            detail = "检查 R2 发布通道的最新版本；下载后先校验 sha256，再交给系统安装器。";
        } else {
            StringBuilder sb = new StringBuilder();
            sb.append(updateResult.apkName);
            if (updateResult.size > 0) sb.append(" · ").append(mb(updateResult.size));
            if (!updateResult.sha256.isEmpty()) sb.append(" · SHA ").append(shortSha(updateResult.sha256));
            sb.append('\n');
            sb.append(updateResult.isNewerThan(BuildConfig.VERSION_NAME)
                    ? "点「下载并安装」直接更新。" : "已是最新；如需修复安装可重新下载。");
            detail = sb.toString();
        }
        updateDetailView.setText(detail);
    }

    private String shortSha(String sha) {
        if (sha == null) return "";
        return sha.length() <= 12 ? sha : sha.substring(0, 12);
    }

    /** 入队下载：目标放在应用私有下载目录，完成广播里再校验。 */
    private void startUpdateDownload() {
        if (updateResult == null) {
            showStatus("请先检查更新", 1600);
            return;
        }
        if (UpdateChecker.compareVersions(updateResult.versionName, BuildConfig.VERSION_NAME) < 0) {
            showStatus("发布通道版本过旧，已阻止安装降级包", 2800);
            return;
        }
        if (pendingDownloadId > 0) {
            showStatus("已有一次下载在进行", 1800);
            return;
        }
        if (updateDownloadResolving) {
            showStatus("正在验证下载地址", 1800);
            return;
        }
        final UpdateChecker.Result result = updateResult;
        if (result.versionCode <= 0 || result.sha256 == null
                || !result.sha256.matches("[0-9a-fA-F]{64}")) {
            updateStatusText = "无法自动安装：缺少完整身份";
            updateErrorText = "当前来源没有可验证的 SHA-256 或 versionCode，请打开官方手动下载页。";
            refreshUpdateCard();
            showStatus("当前来源缺少完整身份，请手动下载", 3200);
            return;
        }
        if (!UpdateChecker.isAllowedDownloadUrl(result.apkUrl)
                || !result.apkName.matches("[A-Za-z0-9][A-Za-z0-9._-]*\\.apk")) {
            updateStatusText = "下载地址无效";
            updateErrorText = "请重新检查更新，或打开官方手动下载页";
            refreshUpdateCard();
            return;
        }
        final long requestGeneration = updateRequestGeneration;
        updateDownloadResolving = true;
        updateStatusText = "正在验证下载地址…";
        updateErrorText = "";
        refreshUpdateCard();
        new Thread(() -> {
            String resolved = "";
            String error = "";
            try {
                resolved = UpdateChecker.resolveAllowedDownloadUrl(result.apkUrl);
            } catch (Throwable t) {
                error = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            }
            final String finalUrl = resolved;
            final String finalError = error;
            uiHandler.post(() -> {
                if (activityDestroyed || requestGeneration != updateRequestGeneration) return;
                updateDownloadResolving = false;
                if (finalUrl.isEmpty()) {
                    updateStatusText = "下载地址无效";
                    updateErrorText = "无法验证发布地址：" + finalError;
                    refreshUpdateCard();
                    showStatus("更新地址验证失败，已阻止下载", 3200);
                    return;
                }
                enqueueResolvedUpdateDownload(finalUrl, result);
            });
        }, "update-download-preflight").start();
    }

    private void enqueueResolvedUpdateDownload(String url, UpdateChecker.Result result) {
        DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
        if (dm == null) {
            showStatus("系统下载服务不可用", 2200);
            return;
        }
        try {
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.setMimeType("application/vnd.android.package-archive");
            req.addRequestHeader("Accept", "application/octet-stream");
            req.setTitle("车览浏览器 " + result.versionName);
            req.setDescription("正在下载更新");
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, result.apkName);
            pendingDownloadId = dm.enqueue(req);
            pendingSha = result.sha256;
            pendingSize = result.size;
            pendingVersion = result.versionName;
            pendingVersionCode = result.versionCode;
            saveUiState();
            updateStatusText = "正在下载 " + result.versionName + "…";
            updateErrorText = "";
            refreshUpdateCard();
            showStatus("开始下载 " + result.versionName, 2200);
        } catch (Throwable t) {
            pendingDownloadId = -1L;
            saveUiState();
            showStatus("下载失败：" + t.getMessage(), 2800);
        }
    }

    /** 下载完成：先看状态，再校验大小与 sha256，最后交给安装器。 */
    private void finishUpdateDownload(long id) {
        DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
        if (dm == null) return;
        int status = DownloadManager.STATUS_FAILED;
        long bytes = 0L;
        boolean queryValid = false;
        Cursor c = null;
        try {
            c = dm.query(new DownloadManager.Query().setFilterById(id));
            if (c != null && c.moveToFirst()) {
                queryValid = true;
                status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                bytes = c.getLong(c.getColumnIndexOrThrow(
                        DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        if (!queryValid) {
            updateStatusText = "正在确认下载状态";
            updateErrorText = "系统下载记录暂时不可读，稍后可重试确认。";
            refreshUpdateCard();
            showStatus("暂时无法读取下载状态，请稍后重试", 3000);
            return;
        }
        // 还在下就别当失败：重进应用时的续查会走到这里
        if (status == DownloadManager.STATUS_RUNNING
                || status == DownloadManager.STATUS_PENDING
                || status == DownloadManager.STATUS_PAUSED) {
            updateStatusText = "正在下载 " + (pendingVersion == null ? "" : pendingVersion) + "…";
            updateErrorText = "";
            refreshUpdateCard();
            return;
        }
        if (status != DownloadManager.STATUS_SUCCESSFUL) {
            clearPendingDownload();
            updateStatusText = "下载失败";
            updateErrorText = "下载未完成（已 " + mb(bytes) + "）";
            refreshUpdateCard();
            showStatus("更新下载失败，可重试", 2600);
            return;
        }
        String actual = sha256OfDownload(dm, id);
        String expected = pendingSha == null ? "" : pendingSha;
        if (!UpdateChecker.verifyDownloadedArtifact(pendingSize, expected, bytes, actual)) {
            try { dm.remove(id); } catch (Throwable ignored) { }
            clearPendingDownload();
            updateStatusText = "校验失败";
            updateErrorText = "下载字节数或 sha256 与发布清单不一致，已丢弃这次下载";
            refreshUpdateCard();
            showStatus("更新包校验失败，已丢弃", 3000);
            return;
        }
        if (!verifyDownloadedPackage(dm, id)) {
            try { dm.remove(id); } catch (Throwable ignored) { }
            clearPendingDownload();
            updateStatusText = "包身份不匹配";
            updateErrorText = "下载包不是车览浏览器的同版本安装包，已丢弃。";
            refreshUpdateCard();
            showStatus("更新包身份不匹配，已丢弃", 3200);
            return;
        }
        installDownloadedApk(dm, id, actual);
    }

    private String sha256OfDownload(DownloadManager dm, long id) {
        android.os.ParcelFileDescriptor pfd = null;
        InputStream in = null;
        try {
            pfd = dm.openDownloadedFile(id);
            in = new java.io.FileInputStream(pfd.getFileDescriptor());
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            byte[] out = md.digest();
            StringBuilder sb = new StringBuilder();
            for (byte b : out) sb.append(String.format(java.util.Locale.US, "%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            Log.w(TAG, "计算更新包哈希失败", t);
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void installDownloadedApk(final DownloadManager dm, final long id, String sha) {
        // canRequestPackageInstalls 是 API 26 起；API 21-25 直接走安装器
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            updateStatusText = "需要允许安装应用";
            updateErrorText = "";
            refreshUpdateCard();
            askConfirm("允许安装更新",
                    "系统要求先允许「车览浏览器」安装应用。点「去设置」打开开关，返回后再点一次安装。",
                    "去设置", new Runnable() {
                        @Override public void run() {
                            try {
                                Intent i = new Intent(
                                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:" + getPackageName()));
                                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                startActivity(i);
                            } catch (Throwable t) {
                                try {
                                    startActivity(new Intent(
                                            android.provider.Settings.ACTION_SECURITY_SETTINGS));
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    });
            return;
        }
        Uri uri = dm.getUriForDownloadedFile(id);
        if (uri == null) {
            showStatus("拿不到已下载的文件", 2400);
            return;
        }
        try {
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(uri, "application/vnd.android.package-archive");
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(view);
            updateStatusText = "已交给系统安装器";
            updateErrorText = "";
            refreshUpdateCard();
            Log.i(TAG, "更新包已交给安装器 sha=" + shortSha(sha));
            clearPendingDownload();
        } catch (Throwable t) {
            showStatus("无法启动安装器：" + t.getMessage(), 3000);
        }
    }

    private boolean verifyDownloadedPackage(DownloadManager dm, long id) {
        Cursor c = null;
        String path = "";
        try {
            c = dm.query(new DownloadManager.Query().setFilterById(id));
            if (c != null && c.moveToFirst()) {
                int fileColumn = c.getColumnIndex(DownloadManager.COLUMN_LOCAL_FILENAME);
                if (fileColumn >= 0 && !c.isNull(fileColumn)) path = c.getString(fileColumn);
                if (path == null || path.isEmpty()) {
                    int uriColumn = c.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI);
                    if (uriColumn >= 0 && !c.isNull(uriColumn)) {
                        Uri local = Uri.parse(c.getString(uriColumn));
                        if ("file".equalsIgnoreCase(local.getScheme())) path = local.getPath();
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "读取更新包路径失败", t);
        } finally {
            if (c != null) c.close();
        }
        File temp = null;
        try {
            if (path == null || path.isEmpty()) {
                Uri downloaded = dm.getUriForDownloadedFile(id);
                if (downloaded == null) return false;
                temp = new File(getCacheDir(), "update-identity-" + id + ".apk");
                try (InputStream in = getContentResolver().openInputStream(downloaded);
                     java.io.FileOutputStream out = new java.io.FileOutputStream(temp)) {
                    if (in == null) return false;
                    byte[] buffer = new byte[32768]; int n;
                    while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                }
                path = temp.getAbsolutePath();
            }
            PackageInfo info = getPackageManager().getPackageArchiveInfo(path, PackageManager.GET_META_DATA);
            if (info == null || !UpdateChecker.APPLICATION_ID.equals(info.packageName)) return false;
            if (pendingVersion == null || !pendingVersion.equals(info.versionName)) return false;
            return pendingVersionCode > 0 && info.versionCode == pendingVersionCode;
        } catch (Throwable t) {
            Log.w(TAG, "解析更新包身份失败", t);
            return false;
        } finally {
            if (temp != null) temp.delete();
        }
    }

    private void clearPendingDownload() {
        pendingDownloadId = -1L;
        pendingSha = "";
        pendingSize = 0L;
        pendingVersion = "";
        pendingVersionCode = 0;
        saveUiState();
    }

    private void copyReleasePageLink() {
        boolean ok = false;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(
                        "车览浏览器下载页", UpdateChecker.DOWNLOAD_PAGE_URL));
                ok = true;
            }
        } catch (Throwable ignored) {
        }
        showStatus(ok ? "下载页链接已复制" : "复制下载页链接失败", 2600);
    }

    private void openReleasePage() {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.DOWNLOAD_PAGE_URL));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Throwable t) {
            copyReleasePageLink();
        }
    }

    private void showAbout() {
        String engine = "";
        try {
            PackageInfo info = WebView.getCurrentWebViewPackage();
            engine = info == null ? "" : info.versionName;
        } catch (Throwable ignored) {
        }

        LinearLayout body = openPage("关于", null, null);
        TextView name = new TextView(this);
        name.setText("车览浏览器");
        name.setTextColor(0xFFF2F4F8);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(56f / 2880f));
        name.setPadding(0, px(0.014f), 0, 0);
        body.addView(name);

        TextView version = new TextView(this);
        version.setText("版本 " + BuildConfig.VERSION_NAME + "（" + BuildConfig.VERSION_CODE + "）");
        version.setTextColor(0xFFAAB7C5);
        version.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(30f / 2880f));
        version.setPadding(0, px(0.003f), 0, px(0.016f));
        body.addView(version);

        body.addView(pageLabel("更新"));
        LinearLayout release = new LinearLayout(this);
        release.setOrientation(LinearLayout.VERTICAL);
        release.setPadding(px(0.012f), px(0.01f), px(0.012f), px(0.012f));
        GradientDrawable releaseBg = new GradientDrawable();
        releaseBg.setColor(0xFF151C24);
        releaseBg.setCornerRadius(px(0.004f));
        release.setBackground(releaseBg);

        TextView title = new TextView(this);
        title.setText("R2 发布通道 · 自动更新");
        title.setTextColor(0xFFE5EBF0);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(36f / 2880f));
        release.addView(title);

        updateStatusView = new TextView(this);
        updateStatusView.setText(updateStatusText);
        updateStatusView.setTextColor(0xFFD8E0E8);
        updateStatusView.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(32f / 2880f));
        updateStatusView.setPadding(0, px(0.004f), 0, 0);
        release.addView(updateStatusView);

        updateDetailView = new TextView(this);
        updateDetailView.setText("");
        updateDetailView.setTextColor(0xFF9AA8B7);
        updateDetailView.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(30f / 2880f));
        updateDetailView.setLineSpacing(px(0.003f), 1f);
        updateDetailView.setPadding(0, px(0.004f), 0, px(0.008f));
        release.addView(updateDetailView);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actionLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionLp.rightMargin = px(0.008f);
        actions.addView(updateActionButton("检查更新", new View.OnClickListener() {
            @Override public void onClick(View v) { checkForUpdate(true); }
        }), actionLp);
        String installLabel = (updateResult != null
                && updateResult.isNewerThan(BuildConfig.VERSION_NAME))
                ? "下载并安装" : "重新下载安装";
        actions.addView(updateActionButton(installLabel, new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (updateResult == null) {
                    checkForUpdate(true);
                } else {
                    startUpdateDownload();
                }
            }
        }), actionLp);
        actions.addView(updateActionButton("手动下载", new View.OnClickListener() {
            @Override public void onClick(View v) { openReleasePage(); }
        }), actionLp);
        actions.addView(updateActionButton("复制链接", new View.OnClickListener() {
            @Override public void onClick(View v) { copyReleasePageLink(); }
        }), actionLp);
        release.addView(actions);
        body.addView(release);
        refreshUpdateCard();

        body.addView(pageLabel("运行环境"));
        body.addView(pageRow("Android System WebView", engine, null, false, null, null));
    }

    /** 多行说明文字（UA 这种一行放不下的） */
    private View pageNote(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(0xFFAAB7C5);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(30f / 2880f));
        t.setLineSpacing(px(8f / 2880f), 1f);
        t.setPadding(px(0.01f), px(0.006f), px(0.01f), px(0.02f));
        return t;
    }

    /* ------------------------------------------------------------ 下载 -- */
    private static final int REQ_DOWNLOAD_TREE = 0x5D1;
    private final java.util.LinkedHashMap<String, DownloadRowViews> downloadRows = new java.util.LinkedHashMap<>();
    private String downloadIds = "";
    private int downloadFilter = 0;
    private static final class DownloadRowViews {
        TextView name, state, action;
        android.widget.ProgressBar progress;
    }

    /* 下载浮条：下载时在页面底部留一条常驻进度，完成后可以直接打开。
       之前只有 2.4 秒的提示条，用户既不知道文件下到哪，也不方便打开。 */
    private View downloadShelf;
    private TextView shelfTitle;
    private TextView shelfAction;
    private String shelfTaskId = "";
    private final Runnable hideShelfTask = new Runnable() {
        @Override public void run() { dismissDownloadShelf(); }
    };

    private void buildDownloadShelf() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21A222B);
        bg.setCornerRadius(px(0.014f));
        bg.setStroke(Math.max(2, px(1f / 2880f)), 0x33FFFFFF);
        bar.setBackground(bg);
        bar.setPadding(px(0.016f), px(0.008f), px(0.008f), px(0.008f));
        bar.setVisibility(View.GONE);
        bar.setClickable(true);
        bar.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dismissDownloadShelf(); showDownloads(); }
        });

        shelfTitle = new TextView(this);
        shelfTitle.setTextColor(0xFFE6E9F0);
        shelfTitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(32f / 2880f));
        shelfTitle.setSingleLine(true);
        shelfTitle.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        bar.addView(shelfTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        shelfAction = updateActionButton("打开", new View.OnClickListener() {
            @Override public void onClick(View v) { onShelfAction(); }
        });
        shelfAction.setContentDescription("下载条目操作");
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(px(0.072f), px(0.042f));
        alp.leftMargin = px(0.008f);
        bar.addView(shelfAction, alp);

        ImageView close = new ImageView(this);
        close.setImageDrawable(new GlyphIcon(getResources(), GlyphIcon.CLOSE, 0xFFB9C4D0));
        close.setContentDescription("关闭下载提示");
        close.setPadding(px(0.006f), px(0.006f), px(0.006f), px(0.006f));
        pressable(close);
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dismissDownloadShelf(); }
        });
        bar.addView(close, new LinearLayout.LayoutParams(px(0.04f), px(0.04f)));

        downloadShelf = bar;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                px(0.70f), ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.leftMargin = px(0.02f);
        lp.rightMargin = px(0.02f);
        lp.bottomMargin = px(0.024f);
        root.addView(downloadShelf, lp);
    }

    private void refreshDownloadShelf() {
        if(downloadShelf == null) return;
        if(pageVisible() || (sheetLayer != null && sheetLayer.getVisibility() == View.VISIBLE)) {
            downloadShelf.setVisibility(View.GONE);
            return;
        }
        DownloadCenter center = DownloadCenter.get(this);
        DownloadCenter.Task t = shelfTaskId.isEmpty() ? null : center.byId(shelfTaskId);
        if(t == null) {
            for(DownloadCenter.Task c : center.tasks()) { if(c.active()) { t = c; shelfTaskId = c.id; break; } }
        }
        if(t == null) { downloadShelf.setVisibility(View.GONE); shelfTaskId = ""; return; }
        shelfTitle.setText(t.name + " · " + DownloadCenter.stateLine(t));
        shelfAction.setText(t.finished() ? "打开" : t.active() ? "取消" : "重试");
        boolean wasHidden = downloadShelf.getVisibility() != View.VISIBLE;
        downloadShelf.setVisibility(View.VISIBLE);
        downloadShelf.animate().cancel();
        downloadShelf.setAlpha(1f);
        if (wasHidden && motionEnabled()) {
            downloadShelf.setTranslationY(px(0.024f));
            downloadShelf.animate().translationY(0f).setDuration(180)
                    .setInterpolator(MOTION_ENTER).start();
        } else {
            downloadShelf.setTranslationY(0f);
        }
        downloadShelf.bringToFront();
        uiHandler.removeCallbacks(hideShelfTask);
        if(!t.active()) uiHandler.postDelayed(hideShelfTask, 8000L);
    }

    private void dismissDownloadShelf() {
        uiHandler.removeCallbacks(hideShelfTask);
        if(downloadShelf == null) return;
        downloadShelf.animate().cancel();
        if (motionEnabled() && downloadShelf.getVisibility() == View.VISIBLE) {
            downloadShelf.animate().alpha(0f).translationY(px(0.018f)).setDuration(140)
                    .setInterpolator(MOTION_EXIT)
                    .withEndAction(() -> {
                        if (downloadShelf != null) {
                            downloadShelf.setVisibility(View.GONE);
                            resetMotion(downloadShelf);
                        }
                    }).start();
        } else {
            downloadShelf.setVisibility(View.GONE);
            resetMotion(downloadShelf);
        }
        shelfTaskId = "";
    }

    private void onShelfAction() {
        DownloadCenter center = DownloadCenter.get(this);
        DownloadCenter.Task t = center.byId(shelfTaskId);
        if(t == null) { dismissDownloadShelf(); return; }
        if(t.finished()) { dismissDownloadShelf(); openDownloadedFile(t); return; }
        if(t.active()) center.cancel(t.id);
        else center.retry(t.id);
        refreshDownloadShelf();
    }

    @Override
    public void onDownload(BrowserWebView web, String url, String userAgent,
                           String contentDisposition, String mimeType, long contentLength) {
        try {
            DownloadCenter.Task t = DownloadCenter.get(this).enqueue(url, userAgent, null,
                    contentDisposition, mimeType, contentLength);
            shelfTaskId = t.id;
            refreshDownloadShelf();
        } catch (Throwable t) {
            showStatus(t.getMessage() == null ? "无法开始下载，请重试" : t.getMessage(), 3200);
        }
    }

    private String taskIds(java.util.List<DownloadCenter.Task> list) {
        StringBuilder ids = new StringBuilder();
        for (DownloadCenter.Task t : list) ids.append(t.id).append(':').append(t.status).append(';');
        return ids.toString();
    }

    private void showDownloads() {
        final DownloadCenter center = DownloadCenter.get(this);
        java.util.List<DownloadCenter.Task> all = center.tasks();
        int active = 0, done = 0, failed = 0;
        for (DownloadCenter.Task t : all) {
            if (t.active()) active++;
            else if (t.finished()) done++;
            else failed++;
        }
        java.util.List<DownloadCenter.Task> list = new java.util.ArrayList<>();
        for (DownloadCenter.Task t : all) {
            boolean match = downloadFilter == 0
                    || (downloadFilter == 1 && t.active())
                    || (downloadFilter == 2 && t.finished())
                    || (downloadFilter == 3 && !t.active() && !t.finished());
            if (match) list.add(t);
        }

        LinearLayout body = openPage("下载 · " + all.size(), "打开目录", v -> openDownloadFolder(null));
        downloadRows.clear();
        downloadIds = taskIds(all);

        // 保存位置直接做成一张可点的卡片，不必先读说明再找「更改」
        LinearLayout place = new LinearLayout(this);
        place.setOrientation(LinearLayout.HORIZONTAL);
        place.setGravity(Gravity.CENTER_VERTICAL);
        place.setPadding(px(0.014f), px(0.012f), px(0.008f), px(0.012f));
        GradientDrawable placeBg = new GradientDrawable();
        placeBg.setColor(0xFF151D27);
        placeBg.setCornerRadius(px(0.012f));
        place.setBackground(placeBg);
        place.setContentDescription("保存位置：" + center.destinationLabel(this));
        pressable(place);
        place.setOnClickListener(v -> showDownloadDestination());
        LinearLayout placeText = new LinearLayout(this);
        placeText.setOrientation(LinearLayout.VERTICAL);
        TextView pt = new TextView(this);
        pt.setText("保存到 " + center.destinationLabel(this));
        pt.setTextColor(0xFFE6E9F0);
        pt.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(38f / 2880f));
        placeText.addView(pt);
        TextView ps = new TextView(this);
        ps.setText(center.destinationDetail(this) + " · 点这里更改");
        ps.setTextColor(0xFF91A0B1);
        ps.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(28f / 2880f));
        ps.setSingleLine(true);
        ps.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        placeText.addView(ps);
        place.addView(placeText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView change = updateActionButton("更改", v -> showDownloadDestination());
        place.addView(change, new LinearLayout.LayoutParams(px(0.075f), px(0.046f)));
        body.addView(place);

        LinearLayout filters = new LinearLayout(this);
        filters.setOrientation(LinearLayout.HORIZONTAL);
        filters.setPadding(0, px(0.016f), 0, px(0.008f));
        String[] names = {"全部 " + all.size(), "进行中 " + active, "已完成 " + done, "失败/取消 " + failed};
        for (int i = 0; i < names.length; i++) {
            final int value = i;
            TextView chip = settingChoice(names[i], downloadFilter == i, v -> {
                downloadFilter = value;
                showDownloads();
            });
            chip.setContentDescription("筛选" + names[i]);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, px(0.052f), 1f);
            lp.rightMargin = i == names.length - 1 ? 0 : px(0.006f);
            filters.addView(chip, lp);
        }
        body.addView(filters);

        if (all.isEmpty()) {
            body.addView(pageEmpty("还没有下载", "网页里点文件链接后，这里会显示进度和打开入口"));
            return;
        }
        if (list.isEmpty()) {
            body.addView(pageEmpty("这一组没有文件", "切到「全部」查看其它状态的下载"));
            return;
        }
        for (DownloadCenter.Task t : list) body.addView(downloadRow(t));
        if (done + failed > 0) {
            body.addView(pageRow("清除已结束的记录", "只清列表，不删除已经下载的文件", "清除", false,
                    v -> askConfirm("清除下载记录", "仅清除已结束的记录，文件会保留。", "清除", () -> {
                        center.clearFinished();
                        showStatus("记录已清除，文件已保留", 2000);
                    }), null));
        }
    }

    private View downloadRow(final DownloadCenter.Task t) {
        DownloadRowViews h = new DownloadRowViews();
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(0.012f), px(0.014f), px(0.008f), px(0.014f));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(t.finished() ? 0xFF16231E : 0xFF141A21);
        bg.setCornerRadius(px(0.012f));
        row.setBackground(bg);

        // 文件类型一眼可辨，不必先看文件名猜它是什么
        ImageView kind = new ImageView(this);
        String mime = DownloadCenter.mimeFor(t.name, t.mime);
        String label = mime.equals("application/vnd.android.package-archive") ? "APK"
                : mime.startsWith("image/") ? "图片"
                : mime.startsWith("video/") ? "视频"
                : mime.startsWith("audio/") ? "音频"
                : mime.startsWith("text/") || mime.contains("json") ? "文本"
                : "文件";
        int fileGlyph = "APK".equals(label) ? GlyphIcon.APK : "图片".equals(label) ? GlyphIcon.FILE_IMAGE
                : "视频".equals(label) ? GlyphIcon.FILE_VIDEO : "音频".equals(label) ? GlyphIcon.FILE_AUDIO
                : "文本".equals(label) ? GlyphIcon.FILE_TEXT : GlyphIcon.FILE;
        kind.setImageDrawable(new GlyphIcon(getResources(), fileGlyph, t.finished() ? 0xFF8DE0AF : 0xFF9CC7EA));
        kind.setContentDescription("文件类型：" + label);
        int kindPad = px(28f / 2880f);
        kind.setPadding(kindPad, kindPad, kindPad, kindPad);
        GradientDrawable kindBg = new GradientDrawable();
        kindBg.setColor(t.finished() ? 0xFF1E3A2A : 0xFF1D2C3B);
        kindBg.setCornerRadius(px(0.01f));
        kind.setBackground(kindBg);
        LinearLayout.LayoutParams kindLp = new LinearLayout.LayoutParams(px(0.038f), px(0.038f));
        kindLp.rightMargin = px(0.014f);
        row.addView(kind, kindLp);

        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        h.name = new TextView(this);
        h.name.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(40f / 2880f));
        h.name.setTextColor(0xFFE6E9F0);
        h.name.setMaxLines(2);
        h.name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        text.addView(h.name);
        h.state = new TextView(this);
        h.state.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(30f / 2880f));
        h.state.setMaxLines(2);
        h.state.setPadding(0, px(0.005f), 0, px(0.005f));
        text.addView(h.state);
        h.progress = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        h.progress.setMax(1000);
        h.progress.setProgressTintList(android.content.res.ColorStateList.valueOf(0xFF77B8E8));
        h.progress.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF263240));
        LinearLayout.LayoutParams progressLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, px(0.005f));
        progressLp.topMargin = px(0.004f);
        text.addView(h.progress, progressLp);
        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        h.action = updateActionButton("打开", v -> onDownloadTap(t));
        LinearLayout.LayoutParams actionLp = new LinearLayout.LayoutParams(px(0.078f), px(0.05f));
        actionLp.leftMargin = px(0.012f);
        row.addView(h.action, actionLp);
        TextView more = updateActionButton("更多", v -> showDownloadMenu(t));
        more.setContentDescription("更多：" + t.name);
        more.setPadding(px(0.008f), px(0.009f), px(0.008f), px(0.009f));
        LinearLayout.LayoutParams moreLp = new LinearLayout.LayoutParams(px(0.06f), px(0.05f));
        moreLp.leftMargin = px(0.008f);
        row.addView(more, moreLp);

        row.setOnClickListener(v -> {
            if (t.finished()) openDownloadedFile(t);
            else showDownloadMenu(t);
        });
        row.setOnLongClickListener(v -> { showDownloadMenu(t); return true; });
        row.setContentDescription("下载文件：" + t.name);
        downloadRows.put(t.id, h);
        bindDownload(t, h);
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(row);
        wrap.addView(new View(this), new LinearLayout.LayoutParams(1, px(0.008f)));
        return wrap;
    }

    private void bindDownload(DownloadCenter.Task t, DownloadRowViews h) {
        h.name.setText(t.name);
        h.state.setText(DownloadCenter.stateLine(t));
        h.state.setTextColor(t.status == DownloadCenter.ST_FAILED ? 0xFFF09494
                : t.finished() ? 0xFF8DE0AF
                : t.active() ? 0xFF9CC7EA : 0xFFAFBBC8);
        String action = t.finished() ? "打开" : t.active() ? "取消"
                : t.status == DownloadCenter.ST_DELETING ? "删除中" : "重试";
        h.action.setText(action);
        h.action.setContentDescription(action + "：" + t.name);
        h.action.setEnabled(t.status != DownloadCenter.ST_DELETING);
        h.progress.setVisibility(t.active() ? View.VISIBLE : View.GONE);
        h.progress.setIndeterminate(t.total <= 0);
        if (t.total > 0) h.progress.setProgress((int) Math.min(1000, t.done * 1000 / t.total));
    }
    private void onDownloadTap(DownloadCenter.Task t) {
        if(t.finished()) openDownloadedFile(t);
        else if(t.active()) DownloadCenter.get(this).cancel(t.id);
        else if(t.status != DownloadCenter.ST_DELETING) DownloadCenter.get(this).retry(t.id);
    }

    private void openDownloadedFile(DownloadCenter.Task t) {
        DownloadCenter center = DownloadCenter.get(this);
        if(!center.fileExists(t)) {
            String message=t.dest==DownloadCenter.DEST_TREE
                    ? "无法访问自选文件，请检查授权或重试下载"
                    : "文件已不存在，可在更多中重试下载";
            showStatus(message, 3200);
            return;
        }
        String mime = DownloadCenter.mimeFor(t.name, t.mime);
        if("application/vnd.android.package-archive".equals(mime)) {
            installDownloadedApk(center,t); return;
        }
        // 图片和文本直接在应用内看：车机上「选择打开方式」既慢又难点，还常常只有一次性授权
        if(mime.startsWith("image/") || mime.startsWith("text/")
                || "application/json".equals(mime) || "application/xml".equals(mime)) {
            if(showDownloadPreview(t, mime)) return;
        }
        if(center.openFile(this,t)) return;
        showChoiceDialog("没有可用的查看器", new String[]{"分享文件", "复制文件位置"}, which -> {
            if(which == 0) { if(!center.shareFile(this,t)) showStatus("没有可分享的应用",2400); }
            else { DownloadCenter.copyText(this,"文件位置",center.fileLocation(t)); showStatus("文件位置已复制",2000); }
        });
    }

    /** 应用内预览：图片按屏宽降采样解码，文本最多读 200 KB。 */
    private boolean showDownloadPreview(DownloadCenter.Task t, String mime) {
        java.io.InputStream in = null;
        try {
            in = openTaskStream(t);
            if(in == null) return false;
            if(mime.startsWith("image/")) {
                byte[] bytes = readAllLimited(in, 24 * 1024 * 1024);
                in.close(); in = null;
                android.graphics.Bitmap bmp = decodeSampled(bytes, widthPx());
                if(bmp == null) return false;
                ImageView iv = new ImageView(this);
                iv.setAdjustViewBounds(true);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setImageBitmap(bmp);
                iv.setBackgroundColor(0xFF0B0E12);
                iv.setContentDescription("图片预览：" + t.name);
                LinearLayout body = openPage("预览 · " + t.name, "分享", v -> shareTask(t));
                body.setPadding(0, 0, 0, 0);
                body.addView(iv, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return true;
            }
            String text = readLimited(in, 200 * 1024);
            in.close(); in = null;
            TextView tv = new TextView(this);
            tv.setText(text);
            tv.setTextColor(0xFFDCE3EA);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(30f / 2880f));
            tv.setLineSpacing(px(10f / 2880f), 1f);
            tv.setTextIsSelectable(true);
            tv.setContentDescription("文本预览：" + t.name);
            LinearLayout body = openPage("预览 · " + t.name, "分享", v -> shareTask(t));
            body.addView(tv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return true;
        } catch(Throwable e) {
            showStatus("这个文件不能预览，已改为用系统应用打开", 2600);
            return false;
        } finally {
            if(in != null) { try { in.close(); } catch(Throwable ignored) { } }
        }
    }

    private void shareTask(DownloadCenter.Task t) {
        if(!DownloadCenter.get(this).shareFile(this, t)) showStatus("没有可分享的应用", 2400);
    }

    private java.io.InputStream openTaskStream(DownloadCenter.Task t) {
        return DownloadCenter.get(this).openReadStream(t);
    }

    private int widthPx() { return getResources().getDisplayMetrics().widthPixels; }

    private static byte[] readAllLimited(java.io.InputStream in, int max) throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int total = 0, n;
        while((n = in.read(buf)) > 0) {
            if(total + n >= max) { out.write(buf, 0, Math.max(0, max - total)); break; }
            out.write(buf, 0, n); total += n;
        }
        return out.toByteArray();
    }

    private static String readLimited(java.io.InputStream in, int max) throws java.io.IOException {
        return new String(readAllLimited(in, max), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static android.graphics.Bitmap decodeSampled(byte[] bytes, int targetWidth) {
        try {
            android.graphics.BitmapFactory.Options probe = new android.graphics.BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, probe);
            int sample = 1;
            if(probe.outWidth > 0) while(probe.outWidth / (sample * 2) >= targetWidth) sample *= 2;
            android.graphics.BitmapFactory.Options opt = new android.graphics.BitmapFactory.Options();
            opt.inSampleSize = sample;
            opt.inPreferredConfig = android.graphics.Bitmap.Config.RGB_565;
            return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opt);
        } catch(Throwable e) { return null; }
    }

    private void installDownloadedApk(final DownloadCenter center, final DownloadCenter.Task t) {
        if(Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            askConfirm("允许安装应用", "请在系统设置允许安装应用，返回后再次点击打开。", "去设置", () -> {
                try { startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()))); }
                catch(Throwable e) { showStatus("系统未提供此设置，请使用文件管理器打开 APK",3200); }
            }); return;
        }
        if(!center.openFile(this,t)) showStatus("系统没有可用的安装器，可在更多中分享 APK",2800);
    }

    private void openDownloadFolder(DownloadCenter.Task t) {
        DownloadCenter center = DownloadCenter.get(this);
        int dest = t == null ? center.destination() : t.dest;
        if(dest == DownloadCenter.DEST_PRIVATE) { showPrivateDownloads(); return; }
        boolean opened = t == null ? center.openFolder(this) : center.openFolder(this,t);
        if(!opened) {
            String path = t == null ? center.destinationDetail(this) : center.fileLocation(t);
            DownloadCenter.copyText(this,"保存位置",path); showStatus("没有可用的文件管理器，保存位置已复制",2800);
        }
    }

    private void showPrivateDownloads() {
        DownloadCenter center = DownloadCenter.get(this);
        LinearLayout body = openPage("应用内文件",null,null);
        File[] files = center.privateDir().listFiles(file -> file.isFile());
        if(files == null || files.length == 0) { body.addView(pageEmpty("目录里没有文件", "这里显示保存在应用内的下载文件")); return; }
        java.util.Arrays.sort(files,(a,b) -> Long.compare(b.lastModified(),a.lastModified()));
        for(File file : files) {
            DownloadCenter.Task item = new DownloadCenter.Task(); item.id = "local:"+file.getName(); item.name = file.getName();
            item.uri = file.getAbsolutePath(); item.dest = DownloadCenter.DEST_PRIVATE; item.status = DownloadCenter.ST_DONE;
            item.mime = DownloadCenter.mimeFor(item.name,null); item.done = file.length(); item.total = item.done;
            body.addView(pageRow(item.name, DownloadCenter.human(item.done),"打开",false,v -> openDownloadedFile(item),null));
        }
    }

    private void showDownloadMenu(final DownloadCenter.Task t) {
        DownloadCenter center = DownloadCenter.get(this);
        java.util.List<String> labels = new java.util.ArrayList<>(); java.util.List<Runnable> actions = new java.util.ArrayList<>();
        if(t.finished()) {
            labels.add("打开文件"); actions.add(() -> openDownloadedFile(t));
            labels.add("分享文件"); actions.add(() -> { if(!center.shareFile(this,t)) showStatus("没有可分享的应用",2200); });
            labels.add("打开所在目录"); actions.add(() -> openDownloadFolder(t));
            labels.add("复制文件位置"); actions.add(() -> { DownloadCenter.copyText(this,"文件位置",center.fileLocation(t));showStatus("文件位置已复制",1800); });
        } else if(t.active()) { labels.add("取消下载"); actions.add(() -> center.cancel(t.id)); }
        else if(t.status != DownloadCenter.ST_DELETING) { labels.add("重试下载"); actions.add(() -> center.retry(t.id)); }
        if(!t.active()) { labels.add("移除记录，保留文件"); actions.add(() -> center.forget(t.id)); }
        labels.add("删除文件和记录"); actions.add(() -> askConfirm("删除文件", "删除“"+t.name+"”及其记录？", "删除", () -> center.remove(t.id)));
        showChoiceDialog(t.name,labels.toArray(new String[0]),which -> actions.get(which).run());
    }

    private void showDownloadDestination() {
        DownloadCenter center = DownloadCenter.get(this);
        String publicLabel = Build.VERSION.SDK_INT >= 29 ? "系统下载目录" : "应用内目录";
        showChoiceDialog("下载保存位置",new String[]{publicLabel,"应用内目录","选择其他文件夹…"},which -> {
            if(which == 2) { pickDownloadFolder(); return; }
            center.setDestination(which == 0 && Build.VERSION.SDK_INT >= 29 ? DownloadCenter.DEST_PUBLIC : DownloadCenter.DEST_PRIVATE);
            afterDestinationChanged();
        });
    }

    private void pickDownloadFolder() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    |Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION|Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
            String tree = DownloadCenter.get(this).treeUri();
            if(!tree.isEmpty() && Build.VERSION.SDK_INT >= 26) i.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,Uri.parse(tree));
            startActivityForResult(i,REQ_DOWNLOAD_TREE);
        } catch(Throwable e) { showStatus("系统没有文件夹选择器，可使用系统下载目录",2800); }
    }

    private void afterDestinationChanged() {
        if("设置".equals(currentPageRoute)) showSettings();
        else if("下载".equals(currentPageRoute)) showDownloads();
        showStatus("保存位置已更改",1800);
    }

    @Override
    protected void onActivityResult(int requestCode,int resultCode,Intent data) {
        super.onActivityResult(requestCode,resultCode,data);
        if(requestCode != REQ_DOWNLOAD_TREE || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri tree = data.getData();
        try {
            int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            if((flags & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0) throw new SecurityException();
            getContentResolver().takePersistableUriPermission(tree,flags);
            DownloadCenter center = DownloadCenter.get(this); center.setTreeUri(tree.toString());center.setDestination(DownloadCenter.DEST_TREE);
            afterDestinationChanged();
        } catch(Throwable e) { showStatus("未获得文件夹写入权限，保存位置保持原样",2800); }
    }

    private void onDownloadsChanged() {
        refreshDownloadShelf();
        if(pageClosing) return;
        if(!pageVisible() || !"下载".equals(currentPageRoute)) return;
        java.util.List<DownloadCenter.Task> list = DownloadCenter.get(this).tasks();
        if(!taskIds(list).equals(downloadIds)) { showDownloads(); return; }
        for(DownloadCenter.Task t : list) { DownloadRowViews h = downloadRows.get(t.id); if(h != null) bindDownload(t,h); }
    }

    private void showChoiceDialog(String title,String[] labels,java.util.function.IntConsumer action) {
        int pad = px(0.016f);
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL);box.setPadding(pad,pad,pad,pad);
        GradientDrawable bg = new GradientDrawable();bg.setColor(0xFF18212B);bg.setCornerRadius(px(0.012f));box.setBackground(bg);
        TextView heading = new TextView(this);heading.setText(title);heading.setTextColor(0xFFF2F4F8);
        heading.setTextSize(TypedValue.COMPLEX_UNIT_PX,px(42f/2880f));heading.setMaxLines(2);
        heading.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);heading.setPadding(px(0.009f),0,0,px(0.012f));box.addView(heading);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        LinearLayout choices = new LinearLayout(this);choices.setOrientation(LinearLayout.VERTICAL);scroll.addView(choices);
        int rowHeight = px(0.047f);
        box.addView(scroll,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,Math.min(labels.length,6)*rowHeight));
        AlertDialog dialog = new AlertDialog.Builder(this).setView(box).create();
        for(int i=0;i<labels.length;i++) {
            final int index = i;TextView row = new TextView(this);row.setText(labels[i]);row.setContentDescription(labels[i]);
            row.setTextColor(0xFFE4ECF3);row.setTextSize(TypedValue.COMPLEX_UNIT_PX,px(36f/2880f));row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(px(0.012f),0,px(0.012f),0);pressable(row);row.setOnClickListener(v -> { dialog.dismiss();action.accept(index); });
            choices.addView(row,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,rowHeight));
        }
        TextView cancel = updateActionButton("取消",v -> dialog.dismiss());
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,px(0.042f));cancelLp.topMargin = px(0.009f);box.addView(cancel,cancelLp);
        dialog.show();styleDialog(dialog,1520f);
    }

    /* ------------------------------------------------- 功能页（底部面板） -- */
    /*
     * 原来点菜单是一个竖排 AlertDialog 列表，又窄又丑。
     * 改成参考 Via 的做法：从底部升起一页功能网格 —— 图标 + 文字、5 列两行，
     * 底部有分页圆点、关闭功能页按钮和翻页箭头。目标大、扫一眼就能点到。
     */

    private FrameLayout sheetLayer;
    private View sheetScrim;
    private LinearLayout sheetPanel;
    private View sheetPage1;
    private View sheetPage2;
    private View sheetDot1;
    private View sheetDot2;
    private ImageView sheetArrow;
    private int sheetPageIndex = 0;
    private boolean nightMode = false;
    private boolean toolbarHidden = false;
    private boolean noImageMode = false;
    private LinearLayout sheetTrack;   // 两页并排，靠 translationX 拖动
    private SheetPager sheetPager;
    private final java.util.HashMap<String, SheetItemViews> sheetItems = new java.util.HashMap<>();

    private static final class SheetItemViews {
        final LinearLayout box;
        final GlyphIcon icon;
        final TextView label;
        final GradientDrawable pillBg;
        SheetItemViews(LinearLayout box, GlyphIcon icon, TextView label, GradientDrawable pillBg) {
            this.box = box;
            this.icon = icon;
            this.label = label;
            this.pillBg = pillBg;
        }
    }

    private static final String[][] SHEET_PAGE1 = {
            {"新建标签", String.valueOf(GlyphIcon.NEW_TAB), "newtab"},
            {"标签页", String.valueOf(GlyphIcon.TABS), "tabs"},
            {"书签", String.valueOf(GlyphIcon.STAR), "bookmarks"},
            {"历史", String.valueOf(GlyphIcon.CLOCK), "history"},
            {"下载", String.valueOf(GlyphIcon.DOWN), "download"},
            {"分享", String.valueOf(GlyphIcon.SHARE), "share"},
            {"设置", String.valueOf(GlyphIcon.SETTINGS), "settings"},
            {"关于", String.valueOf(GlyphIcon.ABOUT), "about"},
            {"全屏", String.valueOf(GlyphIcon.EXPAND), "fullscreen"},
            {"退出", String.valueOf(GlyphIcon.POWER), "exit"}
    };

    private static final String[][] SHEET_PAGE2 = {
            {"页内查找", String.valueOf(GlyphIcon.SEARCH), "find"},
            {"阅读模式", String.valueOf(GlyphIcon.READER), "reader"},
            {"夜间模式", String.valueOf(GlyphIcon.MOON), "night"},
            {"无图模式", String.valueOf(GlyphIcon.NO_IMAGE), "noimage"},
            {"电脑模式", String.valueOf(GlyphIcon.DESKTOP), "desktop"},
            {"清除缓存", String.valueOf(GlyphIcon.ERASER), "clear"},
            {"广告过滤", String.valueOf(GlyphIcon.SHIELD), "adblock"},
            {"清除数据", String.valueOf(GlyphIcon.TRASH), "cleardata"},
            {"检查更新", String.valueOf(GlyphIcon.UPDATE), "updates"},
            {"关闭标签", String.valueOf(GlyphIcon.CLOSE), "closetab"}
    };

    private void buildSheet() {
        sheetLayer = new FrameLayout(this);
        sheetLayer.setVisibility(View.GONE);

        sheetScrim = new View(this);
        sheetScrim.setBackgroundColor(0x99000000);
        sheetScrim.setAlpha(0f);
        sheetScrim.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                hideSheet();
            }
        });
        sheetLayer.addView(sheetScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        sheetPanel = new LinearLayout(this);
        sheetPanel.setOrientation(LinearLayout.VERTICAL);
        int pad = px(0.012f);
        float r = px(0.018f);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF7141921);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        bg.setStroke(Math.max(1, px(1f / 2880f)), 0x26FFFFFF);
        sheetPanel.setBackground(bg);
        sheetPanel.setPadding(pad, px(0.008f), pad, pad / 2);

        // 顶部柔和把手条：提示可下滑/点空白收起，提升浮层层次感
        View grab = new View(this);
        GradientDrawable grabBg = new GradientDrawable();
        grabBg.setColor(0xFF394454);
        grabBg.setCornerRadius(px(0.004f));
        grab.setBackground(grabBg);
        LinearLayout.LayoutParams grabLp = new LinearLayout.LayoutParams(px(0.042f), px(0.003f));
        grabLp.gravity = Gravity.CENTER_HORIZONTAL;
        grabLp.bottomMargin = px(0.008f);
        sheetPanel.addView(grab, grabLp);

        // 两页并排放在一条轨道上：左右滑动 = 翻页，圆点/箭头切的是同一条轨道。
        // 每页必须是「一整屏宽」，否则两页会同时挤在可视区里（之前就是这么翻车的）。
        int pageW = px(1f) - pad * 2;
        sheetTrack = new LinearLayout(this);
        sheetTrack.setOrientation(LinearLayout.HORIZONTAL);
        sheetPage1 = buildSheetPage(SHEET_PAGE1);
        sheetPage2 = buildSheetPage(SHEET_PAGE2);
        sheetTrack.addView(sheetPage1, new LinearLayout.LayoutParams(
                pageW, ViewGroup.LayoutParams.WRAP_CONTENT));
        sheetTrack.addView(sheetPage2, new LinearLayout.LayoutParams(
                pageW, ViewGroup.LayoutParams.WRAP_CONTENT));

        sheetPager = new SheetPager(this);
        sheetPager.addView(sheetTrack, new FrameLayout.LayoutParams(
                pageW * 2, ViewGroup.LayoutParams.WRAP_CONTENT));
        sheetPanel.addView(sheetPager, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(pad / 2, pad / 4, pad / 2, pad / 4);

        int btn = px(0.038f);
        ImageView closeSheet = new ImageView(this);
        closeSheet.setImageDrawable(new GlyphIcon(getResources(), GlyphIcon.CLOSE, 0xFF9AA6B4));
        closeSheet.setContentDescription("关闭功能页");
        closeSheet.setPadding(btn / 4, btn / 4, btn / 4, btn / 4);
        pressable(closeSheet);
        closeSheet.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { hideSheet(); }
        });
        bar.addView(closeSheet, new LinearLayout.LayoutParams(btn, btn));

        LinearLayout dots = new LinearLayout(this);
        dots.setOrientation(LinearLayout.HORIZONTAL);
        dots.setGravity(Gravity.CENTER);
        // 圆点本身只有 20px，手指点不中；给整块 0.2 屏宽 × 109px 的横条当热区
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        LinearLayout.LayoutParams dotsLp = new LinearLayout.LayoutParams(px(0.2f), btn);
        bar.addView(dots, dotsLp);
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        int ds = px(0.007f);
        int dm = px(0.005f);
        // A wide accessible target makes the two dots practical on a touch screen.
        dots.setContentDescription("切换功能页");
        pressable(dots);
        dots.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchSheetPage(); }
        });

        sheetDot1 = makeDot(true);
        sheetDot2 = makeDot(false);
        LinearLayout.LayoutParams d1 = new LinearLayout.LayoutParams(ds, ds);
        d1.rightMargin = dm;
        dots.addView(sheetDot1, d1);
        dots.addView(sheetDot2, new LinearLayout.LayoutParams(ds, ds));

        sheetArrow = new ImageView(this);
        sheetArrow.setImageDrawable(new GlyphIcon(getResources(), GlyphIcon.CHEVRON_RIGHT, 0xFF9AA6B4));
        sheetArrow.setRotation(0f);
        sheetArrow.setContentDescription("下一页");
        sheetArrow.setPadding(btn / 4, btn / 4, btn / 4, btn / 4);
        pressable(sheetArrow);
        sheetArrow.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchSheetPage(); }
        });
        bar.addView(sheetArrow, new LinearLayout.LayoutParams(btn, btn));

        sheetPanel.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        sheetLayer.addView(sheetPanel, panelLp);
        root.addView(sheetLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private View makeDot(boolean on) {
        View v = new View(this);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(on ? 0xFFE8EDF2 : 0xFF3A4350);
        v.setBackground(d);
        return v;
    }

    /** 翻到第 index 页（0/1）。轨道靠 translationX 滑，所以拖动和点圆点共用同一条路径 */
    private void goSheetPage(int index, boolean animate) {
        sheetPageIndex = index;
        if (sheetTrack == null) return;
        int w = sheetPager.getWidth();
        if (w <= 0) w = sheetTrack.getChildAt(0).getLayoutParams().width;
        float target = -index * w;
        sheetTrack.animate().cancel();
        if (animate && motionEnabled()) {
            sheetTrack.animate().translationX(target).setDuration(200).setInterpolator(MOTION_ENTER).start();
        } else {
            sheetTrack.setTranslationX(target);
        }
        sheetDot1.setBackground(circle(index == 0 ? 0xFFE8EDF2 : 0xFF3A4350));
        sheetDot2.setBackground(circle(index == 1 ? 0xFFE8EDF2 : 0xFF3A4350));
        sheetArrow.setRotation(index == 0 ? 0f : 180f);
        sheetArrow.setContentDescription(index == 0 ? "下一页" : "上一页");
    }

    private void switchSheetPage() {
        if (!sheetClosing) goSheetPage(1 - sheetPageIndex, true);
    }

    private GradientDrawable circle(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    private View buildSheetPage(String[][] items) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int perRow = 5;
        for (int start = 0; start < items.length; start += perRow) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < perRow; i++) {
                int idx = start + i;
                if (idx < items.length) {
                    row.addView(makeSheetItem(items[idx][0], Integer.parseInt(items[idx][1]), items[idx][2]),
                            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                } else {
                    row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
                }
            }
            col.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        return col;
    }

    private View makeSheetItem(String label, int glyph, final String action) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setGravity(Gravity.CENTER);
        int padV = px(0.01f);
        int padH = px(0.006f);
        item.setPadding(padH, padV, padH, padV);
        item.setClickable(true);

        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(Color.TRANSPARENT);
        pillBg.setCornerRadius(px(0.012f));
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(px(0.012f));
        item.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x24FFFFFF), pillBg, mask));

        GlyphIcon iconDrawable = new GlyphIcon(getResources(), glyph, 0xFFE8EDF2);
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(iconDrawable);
        int s = px(0.027f);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(s, s);
        ip.bottomMargin = px(0.008f);
        item.addView(icon, ip);

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(0xFFB6C0CC);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(0.0125f));
        tv.setGravity(Gravity.CENTER);
        item.addView(tv);

        sheetItems.put(action, new SheetItemViews(item, iconDrawable, tv, pillBg));

        pressable(item);
        item.setOnClickListener(v -> {
            if (sheetClosing || sheetLayer.getVisibility() != View.VISIBLE) return;
            if ("fullscreen".equals(action) || "tabs".equals(action)) finishHideSheet();
            else hideSheet();
            runSheetAction(action);
        });
        return item;
    }

    /** 打开菜单时同步高亮已开启的模式（夜间/无图/电脑/广告过滤/全屏），避免盲切 */
    private void refreshSheetStates() {
        BrowserWebView w = activeTab();
        boolean desktop = w != null && w.isDesktopUa();
        setSheetItemActive("night", nightMode);
        setSheetItemActive("noimage", noImageMode);
        setSheetItemActive("desktop", desktop);
        setSheetItemActive("adblock", AdBlock.isEnabled());
        setSheetItemActive("fullscreen", toolbarHidden);
    }

    private void setSheetItemActive(String action, boolean active) {
        SheetItemViews v = sheetItems.get(action);
        if (v == null) return;
        v.icon.setColor(active ? 0xFF7CC4FF : 0xFFE8EDF2);
        v.label.setTextColor(active ? 0xFF9DD4FF : 0xFFB6C0CC);
        v.pillBg.setColor(active ? 0xFF1A2939 : Color.TRANSPARENT);
        v.pillBg.setStroke(active ? Math.max(1, px(1.5f / 2880f)) : 0,
                active ? 0xFF345675 : Color.TRANSPARENT);
    }

    private long sheetTransitionId;
    private boolean sheetClosing;

    private void showSheet() {
        if (sheetLayer == null || (sheetLayer.getVisibility() == View.VISIBLE && !sheetClosing)) return;
        hideAddrSuggest();
        hideKeyboard();
        if (addr != null) addr.clearFocus();
        dismissDownloadShelf();
        boolean reopening = sheetClosing;
        sheetTransitionId++;
        sheetClosing = false;
        sheetScrim.animate().cancel();
        sheetPanel.animate().cancel();
        refreshSheetStates();
        goSheetPage(0, false);
        sheetLayer.setVisibility(View.VISIBLE);
        sheetLayer.bringToFront();
        syncAccessibilityLayers();
        if (motionEnabled()) {
            if (!reopening) {
                sheetScrim.setAlpha(0f);
                sheetPanel.setAlpha(0.72f);
                sheetPanel.setTranslationY(px(0.018f));
            }
            sheetScrim.animate().alpha(1f).setDuration(170).setInterpolator(MOTION_ENTER).start();
            sheetPanel.animate().alpha(1f).translationY(0f).setDuration(190)
                    .setInterpolator(MOTION_ENTER).start();
        } else {
            sheetScrim.setAlpha(1f);
            resetMotion(sheetPanel);
        }
        if (status != null && status.getVisibility() == View.VISIBLE) status.bringToFront();
    }

    private void hideSheet() {
        if (sheetLayer == null || sheetClosing || sheetLayer.getVisibility() != View.VISIBLE) return;
        final long transition = ++sheetTransitionId;
        sheetClosing = true;
        sheetScrim.animate().cancel();
        sheetPanel.animate().cancel();
        if (!motionEnabled()) {
            finishHideSheet();
            return;
        }
        sheetScrim.animate().alpha(0f).setDuration(140).setInterpolator(MOTION_EXIT).start();
        sheetPanel.animate().alpha(0f).translationY(px(0.012f)).setDuration(140)
                .setInterpolator(MOTION_EXIT).withEndAction(() -> {
                    if (transition == sheetTransitionId) finishHideSheet();
                }).start();
    }

    private void finishHideSheet() {
        sheetLayer.setVisibility(View.GONE);
        sheetClosing = false;
        sheetTrack.animate().cancel();
        sheetScrim.animate().cancel();
        sheetScrim.setAlpha(0f);
        resetMotion(sheetPanel);
        syncAccessibilityLayers();
    }

    private void runSheetAction(String action) {
        BrowserWebView w = activeTab();
        if ("newtab".equals(action)) {
            openTab(HOME_URL);
        } else if ("tabs".equals(action)) {
            showTabsWithThumb(0);
        } else if ("bookmarks".equals(action)) {
            showBookmarks();
        } else if ("history".equals(action)) {
            showHistory();
        } else if ("download".equals(action)) {
            showDownloads();
        } else if ("share".equals(action)) {
            shareCurrent();
        } else if ("desktop".equals(action)) {
            if (w != null) {
                w.setDesktopUa(!w.isDesktopUa());
                showStatus(w.isDesktopUa() ? "桌面版网页" : "手机版网页", 1400);
            }
        } else if ("night".equals(action)) {
            toggleNightMode();
        } else if ("noimage".equals(action)) {
            toggleNoImage();
        } else if ("find".equals(action)) {
            showFindBar();
        } else if ("reader".equals(action)) {
            toggleReader();
        } else if ("adblock".equals(action)) {
            AdBlock.setEnabled(!AdBlock.isEnabled());
            saveUiState();
            showStatus(AdBlock.isEnabled() ? "广告过滤已开启" : "广告过滤已关闭", 1500);
            if (w != null && !w.isHomePage()) w.reload();
        } else if ("settings".equals(action)) {
            showSettings();
        } else if ("fullscreen".equals(action)) {
            setFullscreen(!toolbarHidden);
        } else if ("clear".equals(action)) {
            if (w != null) {
                long before = cacheSize();
                w.clearCache(true);
                showStatus(before > 0 ? "缓存已清除（约 " + mb(before) + "）" : "缓存已清除", 1600);
            }
        } else if ("cleardata".equals(action)) {
            confirmClearBrowsingData();
        } else if ("updates".equals(action)) {
            showAbout();
            checkForUpdate(true);
        } else if ("about".equals(action)) {
            showAbout();
        } else if ("closetab".equals(action)) {
            if (!closeCurrentTab()) showStatus("主页标签不能关闭", 1500);
        } else if ("exit".equals(action)) {
            askConfirm("退出车览浏览器", "确定退出吗？", "退出", new Runnable() {
                @Override public void run() { finish(); }
            });
        }
    }

    /* ------------------------------------------------------ 页内查找 -- */

    private LinearLayout findBar;
    private EditText findInput;
    private ImageView findClearBtn;
    private TextView findCountText;
    private int findTotal = 0;

    private void buildFindBar() {
        findBar = new LinearLayout(this);
        findBar.setOrientation(LinearLayout.HORIZONTAL);
        findBar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable findBarBg = new GradientDrawable();
        findBarBg.setColor(0xF5141A22);
        findBarBg.setStroke(Math.max(1, px(1f / 2880f)), 0x22FFFFFF);
        findBar.setBackground(findBarBg);
        int pad = px(0.014f);
        findBar.setPadding(pad, px(0.004f), pad, px(0.004f));
        findBar.setElevation(px(0.004f));
        findBar.setVisibility(View.GONE);

        LinearLayout inputWrap = new LinearLayout(this);
        inputWrap.setOrientation(LinearLayout.HORIZONTAL);
        inputWrap.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(0xFF1D2530);
        inputBg.setCornerRadius(px(0.012f));
        inputBg.setStroke(Math.max(1, px(1.5f / 2880f)), 0xFF334357);
        inputWrap.setBackground(inputBg);
        inputWrap.setPadding(px(0.01f), 0, px(0.004f), 0);

        findInput = new EditText(this);
        findInput.setSingleLine(true);
        findInput.setHint("在页面中查找");
        findInput.setHintTextColor(0xFF7A8794);
        findInput.setTextColor(0xFFE8EDF2);
        findInput.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(36f / 2880f));
        findInput.setInputType(InputType.TYPE_CLASS_TEXT);
        findInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        findInput.setBackgroundColor(0x00000000);
        findInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(android.text.Editable s) {
                String q = s == null ? "" : s.toString();
                if (findClearBtn != null) {
                    findClearBtn.setVisibility(q.isEmpty() ? View.GONE : View.VISIBLE);
                }
                doFind(q);
            }
        });
        findInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) {
                if (id == EditorInfo.IME_ACTION_SEARCH
                        || (e != null && e.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                    doFind(findInput.getText().toString());
                    hideKeyboard();
                    return true;
                }
                return false;
            }
        });
        inputWrap.addView(findInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        int clearBtnSize = px(0.03f);
        findClearBtn = glyphButton(GlyphIcon.CLOSE, 0f, v -> {
            findInput.setText("");
            findInput.requestFocus();
        });
        findClearBtn.setContentDescription("清除查找词");
        findClearBtn.setVisibility(View.GONE);
        inputWrap.addView(findClearBtn, new LinearLayout.LayoutParams(clearBtnSize, clearBtnSize));

        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(
                0, px(72f / 2880f), 1f);
        wrapLp.rightMargin = px(0.008f);
        findBar.addView(inputWrap, wrapLp);

        findCountText = new TextView(this);
        findCountText.setTextColor(0xFF9AA6B4);
        findCountText.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(30f / 2880f));
        findCountText.setPadding(px(0.006f), 0, px(0.01f), 0);
        findBar.addView(findCountText);

        int btn = px(0.04f);
        ImageView prev = glyphButton(GlyphIcon.CHEVRON_RIGHT, -90f, new View.OnClickListener() {
            @Override public void onClick(View v) { findStep(false); }
        });
        prev.setContentDescription("上一个匹配");
        findBar.addView(prev, new LinearLayout.LayoutParams(btn, btn));

        ImageView next = glyphButton(GlyphIcon.CHEVRON_RIGHT, 90f, new View.OnClickListener() {
            @Override public void onClick(View v) { findStep(true); }
        });
        next.setContentDescription("下一个匹配");
        findBar.addView(next, new LinearLayout.LayoutParams(btn, btn));

        ImageView close = glyphButton(GlyphIcon.CLOSE, 0f, new View.OnClickListener() {
            @Override public void onClick(View v) { hideFindBar(); }
        });
        close.setContentDescription("关闭查找");
        findBar.addView(close, new LinearLayout.LayoutParams(btn, btn));
    }

    private ImageView glyphButton(int glyph, float rotation, View.OnClickListener l) {
        ImageView v = new ImageView(this);
        v.setImageDrawable(new GlyphIcon(getResources(), glyph, 0xFFE8EDF2));
        v.setRotation(rotation);
        v.setPadding(px(0.008f), px(0.008f), px(0.008f), px(0.008f));
        pressable(v);
        v.setOnClickListener(l);
        return v;
    }

    private void showFindBar() {
        BrowserWebView w = activeTab();
        if (w == null || w.isHomePage()) {
            showStatus("先在网页里再查找", 1400);
            return;
        }
        findBar.setVisibility(View.VISIBLE);
        findInput.requestFocus();
        findInput.selectAll();
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(findInput, 0);
        } catch (Throwable ignored) {
        }
    }

    private void hideFindBar() {
        if (findBar == null) return;
        findBar.setVisibility(View.GONE);
        hideKeyboard();
        BrowserWebView w = activeTab();
        if (w != null) w.clearMatches();
        findCountText.setText("");
        findTotal = 0;
    }

    private void doFind(String q) {
        BrowserWebView w = activeTab();
        if (w == null) return;
        if (q == null || q.trim().isEmpty()) {
            w.clearMatches();
            findCountText.setText("");
            findTotal = 0;
            return;
        }
        w.findAllAsync(q);
    }

    private void findStep(boolean forward) {
        BrowserWebView w = activeTab();
        if (w == null || findTotal == 0) return;
        w.findNext(forward);
    }

    /* ------------------------------------------------------ 阅读模式 -- */

    private String assetText(String name) {
        java.io.InputStream in = null;
        try {
            in = getAssets().open(name);
            byte[] buf = new byte[(int) in.available()];
            int n = in.read(buf);
            return n <= 0 ? "" : new String(buf, 0, n, "UTF-8");
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) {
                try { in.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private void toggleReader() {
        BrowserWebView w = activeTab();
        if (w == null || w.isHomePage()) {
            showStatus("先打开一篇网页再进阅读模式", 1500);
            return;
        }
        String js = assetText("reader.js");
        if (js.isEmpty()) {
            showStatus("阅读模式脚本缺失", 1500);
            return;
        }
        w.evaluateJavascript(js, null);
    }

    /* -------------------------------------------------- 长按链接菜单 -- */

    @Override
    public void onLinkLongPress(BrowserWebView web, String url) {
        // 首页卡片自带长按（进编辑模式），别在上面再叠一层链接菜单
        String cur = web.getUrl();
        if (cur != null && cur.startsWith("file:///android_asset/")) return;
        showLinkMenu(url);
    }

    private void showLinkMenu(final String url) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = px(0.014f);
        box.setPadding(pad, pad, pad, pad / 2);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C1F26);
        bg.setCornerRadius(px(0.02f));
        bg.setStroke(Math.max(2, px(2f / 2880f)), 0xFF33383F);
        box.setBackground(bg);

        // 显示时把 %E7%99%BE%E5%BA%A6 这类百分号编码解回中文，长链接才好认
        String shown = url;
        try {
            shown = Uri.decode(url);
        } catch (Throwable ignored) {
        }
        TextView t = new TextView(this);
        t.setText(shown);
        t.setTextColor(0xFFAAB7C5);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(32f / 2880f));
        t.setMaxLines(2);
        t.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        t.setPadding(px(0.008f), px(0.004f), px(0.008f), px(0.012f));
        box.addView(t);

        final AlertDialog dlg = new AlertDialog.Builder(this).setView(box).create();

        box.addView(linkMenuRow("在新标签页打开", 0xFFE6E9F0, new View.OnClickListener() {
            @Override public void onClick(View v) {
                dlg.dismiss();
                openTab(url);
            }
        }));
        box.addView(linkMenuRow("复制链接", 0xFF6FA8FF, new View.OnClickListener() {
            @Override public void onClick(View v) {
                dlg.dismiss();
                copyLink(url);
            }
        }));
        box.addView(linkMenuRow("取消", 0xFF8C98A6, new View.OnClickListener() {
            @Override public void onClick(View v) { dlg.dismiss(); }
        }));

        dlg.show();
        styleDialog(dlg, 1200f);
    }

    private View linkMenuRow(String label, int color, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextColor(color);
        b.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(38f / 2880f));
        b.setPadding(px(0.008f), px(0.014f), px(0.008f), px(0.014f));
        pressable(b);
        b.setOnClickListener(l);
        return b;
    }

    /* ------------------------------------------------------ 整页容器 -- */
    /*
     * Via 的历史 / 书签 / 下载 / 设置都是「整页」而不是弹窗：
     * 顶部一条返回栏 + 可滚动列表。弹窗在车机上一是字小，二是长列表没法滚。
     * 这里做一个通用容器，各页面只管往里塞行。
     */

    private FrameLayout pageLayer;

    private void buildPageLayer() {
        pageLayer = new FrameLayout(this);
        pageLayer.setVisibility(View.GONE);
        pageLayer.setBackgroundColor(0xFF0D1117);
        root.addView(pageLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private boolean pageVisible() {
        return pageLayer != null && pageLayer.getVisibility() == View.VISIBLE;
    }

    /** Keep a stable page key when list titles include changing counts. */
    private String pageRoute(String title) {
        int split = title.indexOf(" · ");
        return split > 0 ? title.substring(0, split) : title;
    }

    private LinearLayout openPage(String title, String action, View.OnClickListener onAction) {
        if (pageLayer == null) return new LinearLayout(this);
        hideAddrSuggest();
        hideKeyboard();
        dismissDownloadShelf();
        if (addr != null) addr.clearFocus();
        // openPage() 会把这些引用换掉；非关于页时 refreshUpdateCard() 直接返回，不碰已分离的 View
        updateStatusView = null;
        updateDetailView = null;
        String route = pageRoute(title);
        int restoreScrollY = 0;
        boolean replace = pageVisible() && route.equals(currentPageRoute);
        if (pageVisible() && pageLayer.getChildCount() > 0) {
            View old = pageLayer.getChildAt(0);
            old.animate().cancel();
            int oldY = ((ViewGroup) old).getChildAt(1).getScrollY();
            if (replace) {
                restoreScrollY = oldY;
            } else {
                // A→B→A still retains B as its parent.
                pageParents.push(new PageFrame(old, currentPageRoute, oldY));
            }
        }
        currentPageScrollY = restoreScrollY;
        currentPageRoute = route;
        pageTransitionId++;
        pageClosing = false;
        pageLayer.removeAllViews();
        pageLayer.setVisibility(View.VISIBLE);

        final int barH = px(TOOLBAR_H / 2880f);
        final int btnW = px(136f / 2880f);
        final int pad = px(0.075f);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(0xFF0D1117);
        pageLayer.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xFF12161C);
        bar.setPadding(pad, 0, pad, 0);
        ImageView back = makeBtn(GlyphIcon.BACK,
                Math.max(0, (btnW - px(64f / 2880f)) / 2), "返回");
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { closePage(); }
        });
        bar.addView(back, new LinearLayout.LayoutParams(btnW, barH));

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFE8EDF2);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(44f / 2880f));
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setPadding(px(0.008f), 0, px(0.008f), 0);
        bar.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        if (action != null && onAction != null) {
            TextView a = new TextView(this);
            a.setText(action);
            a.setTextColor(0xFF8EC5FF);
            a.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(34f / 2880f));
            a.setGravity(Gravity.CENTER);
            a.setContentDescription(action);
            a.setPadding(px(0.012f), 0, px(0.012f), 0);
            pressable(a);
            a.setOnClickListener(onAction);
            bar.addView(a, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        col.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, barH));

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(pad, px(0.01f), pad, px(0.03f));
        sv.addView(body, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        final int restoreY = restoreScrollY;
        if (restoreY > 0) sv.post(new Runnable() {
            @Override public void run() { sv.scrollTo(0, restoreY); }
        });
        if (!replace) enterPageFrame(col, px(0.014f));
        syncAccessibilityLayers();
        return body;
    }

    private void enterPageFrame(View view, float offset) {
        resetMotion(view);
        if (!motionEnabled()) return;
        view.setAlpha(0.88f);
        view.setTranslationX(offset);
        view.animate().alpha(1f).translationX(0f).setDuration(175)
                .setInterpolator(MOTION_ENTER).start();
    }

    private void closePage() {
        if (!pageVisible() || pageClosing) return;
        View current = pageLayer.getChildAt(0);
        if (current != null) current.animate().cancel();
        if (!pageParents.isEmpty()) {
            // The parent is the only interactive frame as soon as Back is handled.
            PageFrame parent = pageParents.pop();
            pageLayer.removeAllViews();
            pageLayer.addView(parent.view, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            currentPageRoute = parent.route;
            restorePageScroll(parent.view, parent.scrollY);
            enterPageFrame(parent.view, -px(0.014f));
            syncAccessibilityLayers();
            pageLayer.requestFocus();
            return;
        }
        if (current == null || !motionEnabled()) {
            finishClosePage();
            return;
        }
        final long transition = ++pageTransitionId;
        pageClosing = true;
        current.animate().alpha(0.72f).translationX(px(0.012f)).setDuration(130)
                .setInterpolator(MOTION_EXIT).withEndAction(() -> {
                    if (transition == pageTransitionId) finishClosePage();
                }).start();
    }

    private void restorePageScroll(View frame, int y) {
        View scroll = ((ViewGroup) frame).getChildAt(1);
        // Reattach lays out the scroll range again. Apply before drawing the returning frame.
        scroll.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View view, int l, int t, int r, int b,
                    int oldL, int oldT, int oldR, int oldB) {
                view.removeOnLayoutChangeListener(this);
                view.scrollTo(0, y);
            }
        });
        scroll.scrollTo(0, y);
    }

    private void finishClosePage() {
        currentPageRoute = "";
        pageClosing = false;
        pageLayer.setVisibility(View.GONE);
        pageLayer.removeAllViews();
        recyclePendingThumbs();
        syncAccessibilityLayers();
        BrowserWebView current = activeTab();
        if (current != null) current.requestFocus();
    }

    private void recyclePendingThumbs() {
        for (Bitmap b : pendingThumbRecycle) {
            if (b != null && !b.isRecycled()) b.recycle();
        }
        pendingThumbRecycle.clear();
    }

    /** 覆盖层要真正接管焦点/读屏：否则下面的网页仍会出现在无障碍节点里，甚至抢走点击目标。 */
    private void syncAccessibilityLayers() {
        boolean sheet = sheetLayer != null && sheetLayer.getVisibility() == View.VISIBLE;
        boolean page = pageVisible();
        boolean covered = sheet || page;
        int below = covered ? View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                : View.IMPORTANT_FOR_ACCESSIBILITY_AUTO;
        if (column != null) {
            column.setImportantForAccessibility(below);
            // 仅整页不透明页面覆盖时隐藏底层；底部半透明菜单展开时保留底层页面可见，避免黑屏割裂感
            column.setVisibility(page ? View.INVISIBLE : View.VISIBLE);
        }
        for (BrowserWebView w : tabs) {
            if (w != null) w.setImportantForAccessibility(below);
        }
        if (pageLayer != null) pageLayer.setImportantForAccessibility(sheet
                ? View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                : View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
    }

    /** Feedback never owns the gesture: Android still handles click, scroll and cancel. */
    private void pressable(View v) {
        v.setOnTouchListener((view, event) -> {
            int action = event.getActionMasked();
            boolean down = action == android.view.MotionEvent.ACTION_DOWN;
            if (!down && action != android.view.MotionEvent.ACTION_UP
                    && action != android.view.MotionEvent.ACTION_CANCEL) return false;
            view.animate().cancel();
            float alpha = down ? 0.89f : 1f;
            if (motionEnabled()) {
                float scale = down ? 0.985f : 1f;
                view.animate().scaleX(scale).scaleY(scale).alpha(alpha)
                        .setDuration(down ? 55 : 120).setInterpolator(MOTION_ENTER).start();
            } else {
                view.setScaleX(1f);
                view.setScaleY(1f);
                view.setAlpha(alpha);
            }
            return false;
        });
    }

    private void addRowRipple(View row) {
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(px(0.01f));
        row.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x1EFFFFFF), null, mask));
    }

    private View pageRow(String title, String sub, String right, boolean danger,
                         View.OnClickListener click, View.OnClickListener rightClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(0.008f), px(0.007f), px(0.004f), px(0.007f));
        if (click != null) {
            addRowRipple(row);
            row.setClickable(true);
            row.setOnClickListener(click);
        }

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFE6E9F0);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(38f / 2880f));
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        col.addView(t);
        if (sub != null && !sub.isEmpty()) {
            TextView s = new TextView(this);
            s.setText(sub);
            s.setTextColor(0xFF98A5B3);
            s.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(30f / 2880f));
            s.setSingleLine(true);
            s.setEllipsize(android.text.TextUtils.TruncateAt.END);
            s.setPadding(0, px(0.004f), 0, 0);
            col.addView(s);
        }
        row.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if ("✕".equals(right) || "›".equals(right)) {
            ImageView r = new ImageView(this);
            r.setImageDrawable(new GlyphIcon(getResources(), danger ? GlyphIcon.TRASH : GlyphIcon.CHEVRON_RIGHT,
                    danger ? 0xFFE07070 : 0xFF8EC5FF));
            int w = px(0.08f), h = px(0.036f), size = px(40f / 2880f);
            r.setPadding((w-size)/2, (h-size)/2, (w-size)/2, (h-size)/2);
            r.setContentDescription((danger ? "删除：" : "打开：") + title);
            if (rightClick != null) { pressable(r); r.setOnClickListener(rightClick); }
            row.addView(r, new LinearLayout.LayoutParams(w, h));
        } else if (right != null) {
            TextView r = new TextView(this);
            r.setText(right);
            r.setTextColor(danger ? 0xFFE07070 : 0xFF8EC5FF);
            r.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(32f / 2880f));
            r.setGravity(Gravity.CENTER);
            r.setMinimumWidth(px(0.08f));
            r.setMinHeight(px(0.036f));
            r.setPadding(px(0.012f), px(0.006f), px(0.004f), px(0.006f));
            r.setContentDescription(right);
            if (rightClick != null) {
                pressable(r);
                r.setOnClickListener(rightClick);
            }
            row.addView(r);
        }
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View line = new View(this);
        line.setBackgroundColor(0xFF1B2129);
        wrap.addView(line, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, px(1f / 2880f))));
        return wrap;
    }

    private View pageLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(0xFF8A98A8);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(28f / 2880f));
        t.setPadding(px(0.008f), px(0.01f), 0, px(0.004f));
        return t;
    }

    private View pageEmpty(String title, String sub) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(px(0.03f), px(0.08f), px(0.03f), px(0.03f));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFB6C0CC);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(40f / 2880f));
        t.setGravity(Gravity.CENTER);
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(0xFF98A5B3);
        s.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(30f / 2880f));
        s.setGravity(Gravity.CENTER);
        s.setPadding(0, px(0.012f), 0, 0);
        box.addView(t);
        box.addView(s);
        return box;
    }

    /* ---------------------------------------------------------- 书签页 -- */

    private void showBookmarks() {
        final java.util.List<String> fav = store.favorites();
        LinearLayout body = openPage("书签 · " + fav.size(), null, null);
        if (fav.isEmpty()) {
            body.addView(pageEmpty("还没有书签", "在网页上点工具条的星标就能收藏"));
            return;
        }
        for (final String url : fav) {
            String name = displayName(url);
            body.addView(pageRow(name, url, "✕", true,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            closePage();
                            openFromAddressBar(url);
                        }
                    },
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            store.removeFavorite(url);
                            pushHomeData();
                            showBookmarks();
                        }
                    }));
        }
    }

    /** 常见站点给个中文名；用户改过名就用用户的名字 */
    private static final String[][] KNOWN_SITES = {
            {"baidu.com", "百度"},
            {"google.com", "Google"},
            {"youtube.com", "YouTube"},
            {"bilibili.com", "哔哩哔哩"},
            {"zhihu.com", "知乎"},
            {"taobao.com", "淘宝"},
            {"weibo.com", "微博"},
            {"douban.com", "豆瓣"},
            {"jd.com", "京东"},
            {"youku.com", "优酷"},
            {"iqiyi.com", "爱奇艺"},
            {"qq.com", "腾讯视频"},
            {"music.163.com", "网易云音乐"}
    };

    private String displayName(String url) {
        String custom = store.titleOf(url);
        if (custom != null && !custom.isEmpty()) return custom;
        String host = SiteStore.hostOf(url);
        for (String[] s : KNOWN_SITES) {
            if (host.endsWith(s[0])) return s[1];
        }
        return host.isEmpty() ? url : host;
    }

    /* ---------------------------------------------------------- 设置页 -- */

    private static final String[] ENGINE_IDS = {"baidu", "bing", "sogou", "google"};
    private static final String[] ENGINE_NAMES = {"百度", "必应", "搜狗", "谷歌"};

    private String engineName(String id) {
        for (int i = 0; i < ENGINE_IDS.length; i++) {
            if (ENGINE_IDS[i].equals(id)) return ENGINE_NAMES[i];
        }
        return ENGINE_NAMES[0];
    }

    private TextView settingChoice(String label, boolean selected,
                                  View.OnClickListener click) {
        TextView chip = new TextView(this);
        chip.setText(label);
        chip.setGravity(Gravity.CENTER);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(30f / 2880f));
        chip.setTextColor(selected ? 0xFFC6E6CC : 0xFFAFBAC5);
        chip.setContentDescription(label);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(selected ? 0xFF26372B : 0xFF171C22);
        bg.setCornerRadius(px(0.006f));
        bg.setStroke(Math.max(1, px(1f / 2880f)), selected ? 0xFF4B7654 : 0xFF29313A);
        chip.setBackground(bg);
        pressable(chip);
        chip.setOnClickListener(click);
        return chip;
    }

    private View pageToggleRow(String title, String subtitle, boolean checked,
                               android.widget.CompoundButton.OnCheckedChangeListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(0.008f), px(0.007f), px(0.004f), px(0.007f));
        addRowRipple(row);
        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(this);
        label.setText(title);
        label.setTextColor(0xFFE6E9F0);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(37f / 2880f));
        text.addView(label);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView detail = new TextView(this);
            detail.setText(subtitle);
            detail.setTextColor(0xFF98A5B3);
            detail.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(30f / 2880f));
            detail.setPadding(0, px(0.003f), 0, 0);
            text.addView(detail);
        }
        row.addView(text, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch toggle = new Switch(this);
        toggle.setShowText(false);
        toggle.setMinWidth(px(0.075f));
        toggle.setMinimumWidth(px(0.075f));
        toggle.setMinimumHeight(px(0.045f));
        toggle.setContentDescription(title);
        int[][] states = new int[][]{
                new int[]{android.R.attr.state_checked},
                new int[]{}
        };
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            toggle.setThumbTintList(new android.content.res.ColorStateList(states,
                    new int[]{0xFF8EC5FF, 0xFFB0BCC9}));
            toggle.setTrackTintList(new android.content.res.ColorStateList(states,
                    new int[]{0xFF2B4D6F, 0xFF28323E}));
        }
        toggle.setChecked(checked);
        toggle.setOnCheckedChangeListener(listener);
        row.setClickable(true);
        row.setOnClickListener(v -> toggle.setChecked(!toggle.isChecked()));
        toggle.setSwitchMinWidth(px(0.045f));
        row.addView(toggle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, px(0.05f)));
        View divider = new View(this);
        divider.setBackgroundColor(0xFF1B2129);
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(row);
        wrap.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, px(1f / 2880f))));
        return wrap;
    }

    private void showSettings() {
        BrowserWebView active = activeTab();
        boolean desktop = active != null && active.isDesktopUa();
        LinearLayout body = openPage("设置", null, null);

        body.addView(pageLabel("浏览"));
        body.addView(pageRow("搜索引擎", engineName(store.engine()), "›", false,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { showEnginePage(); }
                }, null));
        final View uaRow = pageRow("网页版本", desktop ? "桌面版" : "手机版", "切换", false,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        BrowserWebView cur = activeTab();
                        if (cur != null) {
                            boolean next = !cur.isDesktopUa();
                            cur.setDesktopUa(next);
                            showStatus(next ? "桌面版网页" : "手机版网页", 1400);
                            ViewGroup inner = (ViewGroup) ((ViewGroup) v).getChildAt(0);
                            if (inner != null && inner.getChildCount() > 1
                                    && inner.getChildAt(1) instanceof TextView) {
                                ((TextView) inner.getChildAt(1)).setText(next ? "桌面版" : "手机版");
                            }
                        }
                    }
                }, null);
        body.addView(uaRow);
        body.addView(pageToggleRow("边缘滑动与下拉手势", "左右边缘滑动后退/前进，顶部下拉刷新", gesturesEnabled,
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                        if (gesturesEnabled != checked) {
                            gesturesEnabled = checked;
                            saveUiState();
                            applyGesturesToAllTabs();
                            showStatus(checked ? "滑动手势已开启" : "滑动手势已关闭", 1500);
                        }
                    }
                }));

        body.addView(pageLabel("显示"));
        body.addView(makeZoomPresetRow());
        body.addView(pageToggleRow("多标签顶栏", "打开多个标签时在工具条下方显示切换条", tabStripEnabled,
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                        if (tabStripEnabled != checked) {
                            tabStripEnabled = checked;
                            saveUiState();
                            refreshTabStrip();
                            showStatus(checked ? "多标签顶栏已开启" : "多标签顶栏已关闭", 1500);
                        }
                    }
                }));
        // 开关就地切换，不销毁重建整个设置页，保留原生开关滑动动效且不闪跳
        body.addView(pageToggleRow("夜间模式", "对网页套用深色配色", nightMode,
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                        if (nightMode != checked) toggleNightMode();
                    }
                }));
        body.addView(pageToggleRow("无图模式", "减少网页图片流量", noImageMode,
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                        if (noImageMode != checked) toggleNoImage();
                    }
                }));
        body.addView(pageToggleRow("广告过滤", AdBlock.blockedCount() + " 个请求已拦截",
                AdBlock.isEnabled(), new android.widget.CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                        if (AdBlock.isEnabled() != checked) {
                            AdBlock.setEnabled(checked);
                            saveUiState();
                            BrowserWebView cur = activeTab();
                            if (cur != null && !cur.isHomePage()) cur.reload();
                            showStatus(checked ? "广告过滤已开启" : "广告过滤已关闭", 1500);
                        }
                    }
                }));


        body.addView(pageRow("下载目录",
                DownloadCenter.get(this).destinationLabel(this), "更改", false,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { showDownloadDestination(); }
                }, null));
        body.addView(pageLabel("数据"));
        body.addView(pageRow("清除缓存", mb(cacheSize()), "清除", false,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        BrowserWebView cur = activeTab();
                        if (cur != null) cur.clearCache(true);
                        showStatus("缓存已清除", 1500);
                        showSettings();
                    }
                }, null));
        body.addView(pageRow("清除浏览数据", "历史 · Cookie · 缓存", "清除", true,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { confirmClearBrowsingData(); }
                }, null));

        body.addView(pageLabel("更新与关于"));
        body.addView(pageRow("检查更新", "R2 发布通道 · 自动下载并校验", "检查", false,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { showAbout(); checkForUpdate(true); }
                }, null));
        body.addView(pageRow("关于车览浏览器", "版本 " + BuildConfig.VERSION_NAME, "›", false,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { showAbout(); }
                }, null));
    }

    private View makeZoomPresetRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(0.008f), px(0.007f), px(0.004f), px(0.007f));

        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        TextView label = new TextView(this);
        label.setText("网页字号");
        label.setTextColor(0xFFE6E9F0);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(37f / 2880f));
        text.addView(label);
        TextView sub = new TextView(this);
        sub.setText("调整外站正文字号倍率（不影响首屏）");
        sub.setTextColor(0xFF98A5B3);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(30f / 2880f));
        sub.setPadding(0, px(0.003f), 0, 0);
        text.addView(sub);
        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        final TextView[] views = new TextView[TEXT_ZOOM_PRESETS.length];
        for (int i = 0; i < TEXT_ZOOM_PRESETS.length; i++) {
            final int idx = i;
            final int zoom = TEXT_ZOOM_PRESETS[i];
            final TextView chip = settingChoice(zoom + "%", webTextZoom == zoom, v -> {
                setWebTextZoom(zoom);
                for (int k = 0; k < views.length; k++) {
                    boolean sel = (k == idx);
                    views[k].setTextColor(sel ? 0xFFC6E6CC : 0xFFAFBAC5);
                    GradientDrawable bg = new GradientDrawable();
                    bg.setColor(sel ? 0xFF26372B : 0xFF171C22);
                    bg.setCornerRadius(px(0.006f));
                    bg.setStroke(Math.max(1, px(1f / 2880f)), sel ? 0xFF4B7654 : 0xFF29313A);
                    views[k].setBackground(bg);
                }
            });
            chip.setContentDescription("网页字号 " + zoom + "%");
            views[i] = chip;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px(0.068f), px(0.044f));
            if (i > 0) lp.leftMargin = px(0.005f);
            chips.addView(chip, lp);
        }
        row.addView(chips, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View divider = new View(this);
        divider.setBackgroundColor(0xFF1B2129);
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(row);
        wrap.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, px(1f / 2880f))));
        return wrap;
    }

    private void showEnginePage() {
        LinearLayout body = openPage("搜索引擎", null, null);
        final String cur = store.engine();
        for (int i = 0; i < ENGINE_IDS.length; i++) {
            final String id = ENGINE_IDS[i];
            final String name = ENGINE_NAMES[i];
            body.addView(pageRow(name, i == 0 ? "默认" : null, id.equals(cur) ? "✓" : "", false,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            store.setEngine(id);
                            pushHomeData();
                            showStatus("搜索引擎：" + name, 1500);
                            showSettings();
                        }
                    }, null));
        }
    }

    private void confirmClearBrowsingData() {
        askConfirm("清除浏览数据", "会删掉全部历史记录、Cookie 与缓存，书签保留。", "清除",
                new Runnable() {
                    @Override public void run() {
                        store.clearVisits();
                        CookieManager cm = CookieManager.getInstance();
                        cm.removeAllCookies(null);
                        cm.flush();
                        for (BrowserWebView b : tabs) {
                            b.clearCache(true);
                            b.clearHistory();
                        }
                        pushHomeData();
                        showStatus("浏览数据已清除", 1600);
                        showSettings();
                    }
                });
    }

    private void toggleNoImage() {
        noImageMode = !noImageMode;
        saveUiState();
        for (BrowserWebView b : tabs) {
            try {
                b.getSettings().setBlockNetworkImage(noImageMode);
                if (!b.isHomePage()) b.reload();
            } catch (Throwable ignored) {
            }
        }
        showStatus(noImageMode ? "无图模式：开（不再加载图片）" : "无图模式：关", 1800);
    }

    /* ------------------------------------------------------ 确认小弹窗 -- */

    private void askConfirm(String title, String msg, String okText, final Runnable onOk) {
        int pad = px(56f / 2880f);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, px(20f / 2880f));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C1F26);
        bg.setCornerRadius(px(30f / 2880f));
        bg.setStroke(Math.max(2, px(2f / 2880f)), 0xFF33383F);
        box.setBackground(bg);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFF2F4F8);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(44f / 2880f));
        box.addView(t);

        TextView m = new TextView(this);
        m.setText(msg);
        m.setTextColor(0xFFB6C0CC);
        m.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(34f / 2880f));
        m.setLineSpacing(px(10f / 2880f), 1f);
        m.setPadding(0, px(18f / 2880f), 0, px(26f / 2880f));
        box.addView(m);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.END);

        final AlertDialog dlg = new AlertDialog.Builder(this).setView(box).create();

        TextView cancel = new TextView(this);
        cancel.setText("取消");
        cancel.setTextColor(0xFFB6C2CF);
        cancel.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(36f / 2880f));
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(px(0.022f), px(0.01f), px(0.022f), px(0.01f));
        GradientDrawable cancelBg = new GradientDrawable();
        cancelBg.setColor(0xFF232B36);
        cancelBg.setCornerRadius(px(0.012f));
        cancel.setBackground(cancelBg);
        pressable(cancel);
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dlg.dismiss(); }
        });
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cancelLp.rightMargin = px(0.012f);
        btns.addView(cancel, cancelLp);

        TextView ok = new TextView(this);
        ok.setText(okText);
        ok.setTextColor(0xFFFFB4B4);
        ok.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(36f / 2880f));
        ok.setGravity(Gravity.CENTER);
        ok.setPadding(px(0.024f), px(0.01f), px(0.024f), px(0.01f));
        GradientDrawable okBg = new GradientDrawable();
        okBg.setColor(0xFF3A1F25);
        okBg.setStroke(Math.max(1, px(1.5f / 2880f)), 0xFF6B343E);
        okBg.setCornerRadius(px(0.012f));
        ok.setBackground(okBg);
        pressable(ok);
        ok.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dlg.dismiss();
                onOk.run();
            }
        });
        btns.addView(ok);
        box.addView(btns);

        dlg.show();
        styleDialog(dlg, 1320f);
    }

    private void styleDialog(AlertDialog dlg, float widthPx) {
        android.view.Window win = dlg.getWindow();
        if (win == null) return;
        win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
        WindowManager.LayoutParams wlp = win.getAttributes();
        wlp.width = px(widthPx / 2880f);
        wlp.height = WindowManager.LayoutParams.WRAP_CONTENT;
        win.setAttributes(wlp);
    }
    /** 全屏 = 只隐藏我们自己的工具条（网页照常可用），并且必须留一个触屏能点的恢复入口 */
    private void setFullscreen(boolean on) {
        if (toolbarHidden == on) return;
        toolbarHidden = on;
        resetMotion(toolbar);
        resetMotion(toolbarHandle);
        // Change WebView bounds once. Only the chrome animates after the layout switch.
        toolbar.setVisibility(on ? View.GONE : View.VISIBLE);
        toolbarHandle.setVisibility(on ? View.VISIBLE : View.GONE);
        refreshTabStrip();
        syncChromeTopOffsets();
        if (motionEnabled()) {
            if (on) {
                toolbarHandle.setAlpha(0.74f);
                toolbarHandle.animate().alpha(1f).setDuration(155).setInterpolator(MOTION_ENTER).start();
            } else {
                toolbar.setAlpha(0.9f);
                toolbar.setTranslationY(-px(0.008f));
                toolbar.animate().alpha(1f).translationY(0f).setDuration(170)
                        .setInterpolator(MOTION_ENTER).start();
            }
        }
        applyImmersive();
        showStatus(on ? "已进入全屏 · 点右上角按钮恢复" : "工具条已显示", 1800);
    }

    private long cacheSize() {
        long total = dirSize(getCacheDir());
        File parent = getFilesDir() == null ? null : getFilesDir().getParentFile();
        if (parent != null) total += dirSize(new File(parent, "app_webview"));
        return total;
    }

    private long dirSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        File[] kids = f.listFiles();
        if (kids == null) return 0;
        long n = 0;
        for (File k : kids) n += dirSize(k);
        return n;
    }

    private String mb(long bytes) {
        return String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0);
    }

    private void showHistory() {
        final java.util.List<SiteStore.Visit> list = store.visits();
        LinearLayout body = openPage("历史记录 · " + list.size(),
                list.isEmpty() ? null : "清空", new View.OnClickListener() {
                    @Override public void onClick(View v) { confirmClearHistory(); }
                });
        if (list.isEmpty()) {
            body.addView(pageEmpty("还没有历史记录", "访问过的页面会按时间倒序排在这里"));
            return;
        }
        String lastKey = null;
        for (final SiteStore.Visit v : list) {
            String key = dayKey(v.time);
            if (!key.equals(lastKey)) {
                lastKey = key;
                body.addView(pageLabel(dayLabel(v.time)));
            }
            String title = (v.title == null || v.title.isEmpty() || v.title.startsWith("http"))
                    ? displayName(v.url) : v.title;
            body.addView(pageRow(title, timeLabel(v.time) + "  ·  " + v.url, "✕", true,
                    new View.OnClickListener() {
                        @Override public void onClick(View view) {
                            closePage();
                            openFromAddressBar(v.url);
                        }
                    },
                    new View.OnClickListener() {
                        @Override public void onClick(View view) {
                            store.deleteVisit(v.url);
                            showHistory();
                        }
                    }));
        }
    }

    private void confirmClearHistory() {
        askConfirm("清空历史记录", "会删掉全部 " + store.visits().size() + " 条记录，书签不受影响。", "清空",
                new Runnable() {
                    @Override public void run() {
                        store.clearVisits();
                        pushHomeData();
                        showStatus("历史记录已清空", 1500);
                        showHistory();
                    }
                });
    }

    private String dayKey(long ts) {
        java.text.SimpleDateFormat f =
                new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US);
        return f.format(new java.util.Date(ts <= 0 ? System.currentTimeMillis() : ts));
    }

    private String dayLabel(long ts) {
        long now = System.currentTimeMillis();
        String k = dayKey(ts);
        if (k.equals(dayKey(now))) return "今天";
        if (k.equals(dayKey(now - 86400000L))) return "昨天";
        java.text.SimpleDateFormat f =
                new java.text.SimpleDateFormat("M月d日", java.util.Locale.CHINA);
        return f.format(new java.util.Date(ts <= 0 ? now : ts));
    }

    private String timeLabel(long ts) {
        if (ts <= 0) return "";
        java.text.SimpleDateFormat f =
                new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US);
        return f.format(new java.util.Date(ts));
    }

    private void shareCurrent() {
        BrowserWebView w = activeTab();
        String url = (w == null) ? null : w.getUrl();
        if (url == null || url.startsWith(HOME_URL)) {
            showStatus("先打开一个网页再分享", 1600);
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        String title = w.getTitle();
        send.putExtra(Intent.EXTRA_SUBJECT, title == null ? url : title);
        send.putExtra(Intent.EXTRA_TEXT, url);
        if (send.resolveActivity(getPackageManager()) == null) {
            copyLink(url);
            return;
        }
        try {
            startActivity(Intent.createChooser(send, "分享到"));
        } catch (Throwable t) {
            copyLink(url);
        }
    }

    /** 车机上常常没有可分享的 App，退化成「复制链接」也算完成用户的目的 */
    private void copyLink(String url) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("链接", url));
                showStatus("已复制链接：" + url, 2000);
                return;
            }
        } catch (Throwable ignored) {
        }
        showStatus("没有可分享的应用", 1600);

    }
    /** 夜间模式：直接把网页反色。setForceDark 在车机深色主题下实测无效，改走 JS 注入。 */
    private static final String NIGHT_JS =
            "(function(){var d=document.documentElement;if(!d)return;"
                    + "if(!document.getElementById('__kb_night')){var s=document.createElement('style');"
                    + "s.id='__kb_night';s.textContent="
                    + "'html{filter:invert(1) hue-rotate(180deg)!important;background:#0b0e12!important}'+"
                    + "'img,video,picture,canvas,svg{filter:invert(1) hue-rotate(180deg)!important}';"
                    + "d.appendChild(s);}d.style.colorScheme='dark';})()";
    private static final String DAY_JS =
            "(function(){var s=document.getElementById('__kb_night');"
                    + "if(s&&s.parentNode)s.parentNode.removeChild(s);"
                    + "var d=document.documentElement;if(d)d.style.colorScheme='';})()";

    private void toggleNightMode() {
        nightMode = !nightMode;
        saveUiState();
        for (BrowserWebView b : tabs) applyNightMode(b);
        showStatus(nightMode ? "夜间模式：开" : "夜间模式：关", 1600);
    }

    private void applyNightMode(BrowserWebView web) {
        // 自家首屏本来就是深色，别再反成白底
        if (web == null || web.isHomePage()) return;
        try {
            web.evaluateJavascript(nightMode ? NIGHT_JS : DAY_JS, null);
        } catch (Throwable ignored) {
        }
    }
    /* ------------------------------------------------------------ 首屏 -- */

    private void openHome() {
        BrowserWebView web = createTabView();
        homeView = web;
        tabs.addLast(web);
        activeWeb = web;
        web.setVisibility(View.VISIBLE);
        web.loadUrl(HOME_URL);
        web.requestFocus();
    }

    /** 把收藏 / 最近打开 / 搜索引擎推给首屏（每个停在首屏的标签页都要推，否则新开的标签是空的） */
    void pushHomeData() {
        String json = store.toJson();
        String js = "window.tvHome && window.tvHome.setData(" + JSONObject.quote(json) + ")";
        boolean any = false;
        for (BrowserWebView w : tabs) {
            if (w != null && w.isHomePage()) {
                w.evaluateJavascript(js, null);
                any = true;
            }
        }
        if (!any && homeView != null && homeView.isHomePage()) {
            homeView.evaluateJavascript(js, null);
        }
    }

    /* ------------------------------------------------------------ 标签页 -- */

    BrowserWebView activeTab() {
        if (activeWeb != null && tabs.contains(activeWeb)) return activeWeb;
        return tabs.peekLast();
    }

    public boolean isActiveTab(BrowserWebView web) {
        return web != null && activeTab() == web;
    }

    private BrowserWebView createTabView() {
        BrowserWebView web = new BrowserWebView(this);
        BrowserBridge bridge = new BrowserBridge(this, web);
        web.addJavascriptInterface(bridge, "kbHost");
        web.setBridge(bridge);
        web.setListener(this);
        web.configure();
        // 无图模式下新开的标签也要跟着省流量；同步应用字号和手势设置
        web.getSettings().setBlockNetworkImage(noImageMode);
        web.setGesturesEnabled(gesturesEnabled);
        applyTextZoom(web);
        web.setFindListener(new WebView.FindListener() {
            @Override
            public void onFindResultReceived(int activeMatchOrdinal, int numberOfMatches,
                                             boolean isDoneCounting) {
                if (findCountText == null) return;
                findTotal = numberOfMatches;
                if (numberOfMatches == 0) {
                    findCountText.setText("无结果");
                    findCountText.setTextColor(0xFFF09494);
                } else {
                    // activeMatchOrdinal 是从 0 开始的，显示成 1/2 更符合直觉
                    findCountText.setText((activeMatchOrdinal + 1) + "/" + numberOfMatches);
                    findCountText.setTextColor(0xFF8EC5FF);
                }
            }
        });
        host.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        web.setVisibility(View.GONE);
        return web;
    }

    /** 把当前标签页藏到下面（不销毁），把新的这一页摆上来 */
    private void stackOn(BrowserWebView web) {
        BrowserWebView cur = activeTab();
        if (cur != null && cur != web) {
            cur.onPause();
            cur.setVisibility(View.GONE);
        }
        // 超过上限就回收最老的 —— 但首屏永远不回收，否则用户再也回不到搜索框
        while (tabs.size() >= MAX_TABS) {
            BrowserWebView victim = null;
            for (BrowserWebView cand : tabs) {
                if (cand != web && cand != cur && cand != homeView) {
                    victim = cand;      // ArrayDeque 是插入序，第一个命中的就是最老的
                    break;
                }
            }
            if (victim == null) break;
            destroyTab(victim);
        }
        tabs.addLast(web);
        activeWeb = web;
        web.resetBackPress();          // 新标签页重新开始算"连按两下返回"
        web.setVisibility(View.VISIBLE);
        web.onResume();
        web.requestFocus();
        updateToolbarState();
    }

    /** 打开一个新标签页并加载 url */
    private void openTab(String url) {
        BrowserWebView web = createTabView();
        stackOn(web);
        web.loadUrl(url);
    }

    /** 网页请求开新标签页（_blank / window.open 走这条路） */
    public void openTabFromWeb(BrowserWebView source, String url) {
        if (!isActiveTab(source) || url == null) return;
        if (!SiteStore.isHttpUrl(url)) return;
        openTab(url);
        Log.i(TAG, "新标签页: " + url);
    }

    /**
     * 关掉当前标签页（原来那一页原地还原，不会重新加载）。
     * 首屏不能关：它是标签页栈最底下那一层，关了用户就回不到搜索框了。
     */
    private boolean closeCurrentTab() {
        if (tabs.size() <= 1) return false;
        BrowserWebView cur = activeTab();
        if (cur == null || cur == homeView) return false;
        destroyTab(cur);
        clearTransientLoading();
        BrowserWebView next = activeTab();
        if (next != null && next.isHomePage()) pushHomeData();
        updateToolbarState();
        return true;
    }

    private BrowserWebView newWindowTab() {
        BrowserWebView web = createTabView();
        stackOn(web);
        return web;
    }

    /* ------------------------------------------------------- 测试用的入口 -- */

    /** 当前有几个标签页 */
    int tabCount() {
        return tabs.size();
    }

    /** 按下标取标签页（0 = 首屏） */
    BrowserWebView tabAt(int index) {
        int i = 0;
        for (BrowserWebView w : tabs) {
            if (i++ == index) return w;
        }
        return null;
    }

    /** 首屏那一个 */
    BrowserWebView homeTab() {
        return homeView;
    }

    SiteStore siteStore() {
        return store;
    }

    /* ------------------------------------------------------------ 首屏操作 -- */

    void favoriteFromHome(String url) {
        if (store.isFavorite(url)) {
            showStatus(getString(R.string.favorited), 1500);
        } else if (store.addFavorite(url)) {
            showStatus(getString(R.string.favorited), 1800);
        } else {
            showStatus(getString(R.string.fav_limit, SiteStore.MAX_FAVORITES), 2500);
        }
        pushHomeData();
    }

    void unfavoriteFromHome(String url) {
        showStatus(getString(R.string.unfavorited), 1800);
        store.removeFavorite(url);
        pushHomeData();
    }

    void forgetFromHome(String url) {
        store.forget(url);
        showStatus(getString(R.string.removed), 1800);
        pushHomeData();
    }

    void setEngineFromHome(String id) {
        store.setEngine(id);
        pushHomeData();
    }

    private EditText styledDialogInput(String text, String desc, int inputType) {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setText(text);
        et.setContentDescription(desc);
        et.setInputType(inputType);
        et.setTextColor(0xFFE8EDF2);
        et.setHintTextColor(0xFF7A8794);
        et.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(36f / 2880f));
        et.setPadding(px(0.012f), 0, px(0.012f), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF10161E);
        bg.setCornerRadius(px(0.01f));
        bg.setStroke(Math.max(1, px(1.5f / 2880f)), 0xFF2E3B4B);
        et.setBackground(bg);
        return et;
    }

    /** 首页「+ 添加网站」：手动添加快捷网站到首页常用网格 */
    void addFavoriteFromHome() {
        int pad = px(0.018f);
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable(); bg.setColor(0xFF18212B); bg.setCornerRadius(px(0.014f));
        bg.setStroke(Math.max(2, px(2f / 2880f)), 0xFF2D3947); box.setBackground(bg);
        TextView title = new TextView(this); title.setText("添加常用网站"); title.setTextColor(0xFFF2F4F8);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(44f / 2880f)); box.addView(title);
        box.addView(pageLabel("站点名称（可选）"));
        EditText nameIn = styledDialogInput("", "新站点名称", InputType.TYPE_CLASS_TEXT);
        nameIn.setHint("留空则自动使用域名");
        box.addView(nameIn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(0.048f)));
        box.addView(pageLabel("网址"));
        EditText urlIn = styledDialogInput("", "新站点网址",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlIn.setHint("例如 example.com 或 https://...");
        box.addView(urlIn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(0.048f)));
        AlertDialog dialog = new AlertDialog.Builder(this).setView(box).create();
        LinearLayout actions = new LinearLayout(this); actions.setGravity(Gravity.END); actions.setPadding(0, pad, 0, 0);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(px(0.085f), px(0.046f));
        cancelLp.rightMargin = px(0.01f);
        actions.addView(updateActionButton("取消", v -> dialog.dismiss()), cancelLp);
        TextView addBtn = updateActionButton("添加", v -> {
            String value = urlIn.getText().toString().trim();
            if (value.isEmpty()) { urlIn.setError("请输入网址"); urlIn.requestFocus(); return; }
            if (!value.contains("://")) value = "https://" + value;
            if (!SiteStore.isHttpUrl(value)) { urlIn.setError("请输入有效网址"); urlIn.requestFocus(); return; }
            if (!store.addFavorite(value)) {
                showStatus(getString(R.string.fav_limit, SiteStore.MAX_FAVORITES), 2000);
                return;
            }
            String custom = nameIn.getText().toString().trim();
            if (!custom.isEmpty()) store.rename(value, custom, value);
            pushHomeData();
            updateToolbarState();
            dialog.dismiss();
            showStatus("已添加到首页", 1600);
        });
        GradientDrawable addBg = new GradientDrawable();
        addBg.setColor(0xFF224262);
        addBg.setStroke(Math.max(1, px(1.5f / 2880f)), 0xFF4C86BD);
        addBg.setCornerRadius(px(0.012f));
        addBtn.setBackground(addBg);
        addBtn.setTextColor(0xFFD9EEFF);
        actions.addView(addBtn, new LinearLayout.LayoutParams(px(0.085f), px(0.046f)));
        box.addView(actions); dialog.show(); styleDialog(dialog, 1520f);
        urlIn.requestFocus();
    }

    /** 长按卡片「编辑」：改名字 / 改网址，位置不变 */
    void editFavoriteFromHome(final String url) {
        String canonical = SiteStore.canonical(url);
        int pad = px(0.018f);
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable(); bg.setColor(0xFF18212B); bg.setCornerRadius(px(0.014f));
        bg.setStroke(Math.max(2, px(2f / 2880f)), 0xFF2D3947); box.setBackground(bg);
        TextView title = new TextView(this); title.setText("编辑站点"); title.setTextColor(0xFFF2F4F8);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(44f / 2880f)); box.addView(title);
        box.addView(pageLabel("站点名称"));
        EditText nameIn = styledDialogInput(displayName(url), "站点名称", InputType.TYPE_CLASS_TEXT);
        box.addView(nameIn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(0.048f)));
        box.addView(pageLabel("网址"));
        EditText urlIn = styledDialogInput(canonical, "站点网址",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        box.addView(urlIn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(0.048f)));
        AlertDialog dialog = new AlertDialog.Builder(this).setView(box).create();
        LinearLayout actions = new LinearLayout(this); actions.setGravity(Gravity.END); actions.setPadding(0, pad, 0, 0);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(px(0.085f), px(0.046f));
        cancelLp.rightMargin = px(0.01f);
        actions.addView(updateActionButton("取消", v -> dialog.dismiss()), cancelLp);
        TextView saveBtn = updateActionButton("保存", v -> {
            String value = urlIn.getText().toString().trim();
            if (!value.contains("://")) value = "https://" + value;
            if (!SiteStore.isHttpUrl(value)) { urlIn.setError("请输入有效网址"); urlIn.requestFocus(); return; }
            if (!store.rename(url, nameIn.getText().toString().trim(), value)) { showStatus("网址已存在或无效，未保存", 2200); return; }
            pushHomeData(); dialog.dismiss(); showStatus("站点已保存", 1600);
        });
        GradientDrawable saveBg = new GradientDrawable();
        saveBg.setColor(0xFF224262);
        saveBg.setStroke(Math.max(1, px(1.5f / 2880f)), 0xFF4C86BD);
        saveBg.setCornerRadius(px(0.012f));
        saveBtn.setBackground(saveBg);
        saveBtn.setTextColor(0xFFD9EEFF);
        actions.addView(saveBtn, new LinearLayout.LayoutParams(px(0.085f), px(0.046f)));
        box.addView(actions); dialog.show(); styleDialog(dialog, 1520f);
    }

    private void showEnginePicker() { showEnginePage(); }

    /** 首屏调完「移动位置」把收藏顺序交回来 —— 顺序已经生效在页面上了，不用再回推 */
    void saveFavoritesFromHome(String json) {
        store.replaceFavorites(json);
    }

    /* ------------------------------------------------------------- 生命周期 -- */

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersive();
        resumePendingUpdate();
        BrowserWebView web = activeTab();
        if (web != null) {
            web.onResume();
            web.requestFocus();
        }
    }

    @Override
    protected void onPause() {
        BrowserWebView web = activeTab();
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersive();
    }

    @Override
    protected void onDestroy() {
        activityDestroyed = true;
        updateRequestGeneration++;
        if (fullscreenView != null) onFullscreenExit(fullscreenOwner);
        unregisterUpdateReceiver();
        uiHandler.removeCallbacksAndMessages(null);
        try {
            DownloadCenter.get(this).setListener(null);
        } catch (Throwable ignored) {
        }
        for (BrowserWebView web : tabs) {
            host.removeView(web);
            web.destroy();
        }
        tabs.clear();
        for (Bitmap b : tabThumbs.values()) {
            if (b != null && !b.isRecycled()) b.recycle();
        }
        tabThumbs.clear();
        recyclePendingThumbs();
        thumbStamps.clear();
        activeWeb = null;
        homeView = null;
        super.onDestroy();
    }

    private void applyImmersive() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    /* ---------------------------------------------------------------- 按键 -- */

    /**
     * 在 Activity 层统一截按键：这样不管 WebView 有没有焦点，遥控器都管用。
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK
                && sheetLayer != null && sheetLayer.getVisibility() == View.VISIBLE) {
            if (event.getAction() == KeyEvent.ACTION_UP) hideSheet();
            return true;
        }
        // 整页开着时，返回键先关页面（不然会去操作被盖住的网页）
        if (pageVisible() && event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (event.getAction() == KeyEvent.ACTION_UP) closePage();
            return true;
        }
        // 地址栏正在输入时，按键交给 EditText；但回车必须由我们直接提交。
        // 车机的物理键盘 / 遥控器只会发 KEYCODE_ENTER，很多 WebView 机型上 IME 不会
        // 触发 onEditorAction，光靠 setOnEditorActionListener 会出现「字打进去了但没跳转」。
        if (addr != null && addr.hasFocus()) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    hideAddrSuggest();
                    hideKeyboard();
                    addr.clearFocus();
                    BrowserWebView cur = activeTab();
                    if (cur != null) cur.requestFocus();
                }
                return true;
            }
            boolean enter = event.getAction() == KeyEvent.ACTION_DOWN
                    && (event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    || event.getKeyCode() == KeyEvent.KEYCODE_NUMPAD_ENTER);
            if (enter) {
                String text = addr.getText().toString();
                Log.i(TAG, "地址栏回车: " + text);
                openFromAddressBar(text);
                return true;
            }
            return super.dispatchKeyEvent(event);
        }
        BrowserWebView web = activeTab();
        boolean covered = pageVisible()
                || (sheetLayer != null && sheetLayer.getVisibility() == View.VISIBLE);
        if (!covered && web != null && web.handleRemoteKey(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    /* ------------------------------------------------------------ Listener -- */

    @Override
    public void onBridgeReady(BrowserWebView web) {
        if (!isActiveTab(web)) return;
        hideStatus();
        if (web.isHomePage()) pushHomeData();
    }

    @Override
    public void onExitRequest(boolean longPress) {
        if (longPress) {
            // 长按返回 / 连按两下返回 = 关掉当前标签页；只剩首屏时没得关，才直接退出应用
            if (closeCurrentTab()) return;
            finish();
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastExitAt < 2000) {
            finish();
            return;
        }
        lastExitAt = now;
        showStatus(getString(R.string.exit_hint), 2000);
    }

    @Override
    public void onProgress(BrowserWebView web, int progress) {
        if (!isActiveTab(web) || loadBar == null) return;
        float target = Math.max(0f, Math.min(1f, progress / 100f));
        loadBar.animate().cancel();
        loadBar.setAlpha(1f);
        if (progress >= 100) {
            if (motionEnabled()) {
                loadBar.animate().scaleX(1f).setStartDelay(0).setDuration(110)
                        .setInterpolator(MOTION_ENTER)
                        .withEndAction(() -> {
                            if (loadBar == null) return;
                            loadBar.animate().alpha(0f).setStartDelay(120).setDuration(200)
                                    .withEndAction(() -> {
                                        if (loadBar != null) loadBar.setScaleX(0f);
                                    }).start();
                        }).start();
            } else {
                loadBar.setScaleX(0f);
                loadBar.setAlpha(0f);
            }
            return;
        }
        if (motionEnabled()) {
            loadBar.animate().scaleX(target).setStartDelay(0).setDuration(90)
                    .setInterpolator(MOTION_ENTER).withEndAction(null).start();
        } else {
            loadBar.setScaleX(target);
        }
    }

    @Override
    public void onPageLoading(BrowserWebView web, boolean loading) {
        if (!isActiveTab(web)) return;
        setReloadLoadingState(loading && !web.isHomePage());
        if (loading) {
            // 有时间上限：页面一直不 onPageFinished 也不会把加载提示糊在屏幕上
            showStatus(getString(R.string.loading), LOADING_TIMEOUT_MS);
        } else {
            hideStatus();
            // onPageFinished 时 getUrl() 才是最终地址（含重定向），这里必须刷一次，
            // 否则地址栏会停在“上一页”或用户刚敲的那串字上。
            updateToolbarState();
            // 页面标题也是这一刻才准：历史记录里补上，别只剩一串网址
            try {
                String u = web.getUrl();
                String t = web.getTitle();
                if (u != null && t != null && !t.trim().isEmpty()) store.updateVisitTitle(u, t);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onPageVisible(BrowserWebView web) {
        if (!isActiveTab(web)) return;
        // 首屏画出来了就收掉提示：挡着画面不让看才是最慢的体验
        hideStatus();
        applyNightMode(web);
        applyTextZoom(web);
        if (web.isHomePage()) pushHomeData();
        updateToolbarState();
        // 页面稳定 0.8s 后抓一张缩略图，切标签时卡片里就有画面
        captureTabThumb(web, 1600, null);
    }

    @Override
    public void onPageVisited(BrowserWebView web, String url) {
        String title = null;
        try {
            title = web.getTitle();
        } catch (Throwable ignored) {
        }
        store.recordVisit(url, title);
        if (isActiveTab(web)) updateToolbarState();
    }

    @Override
    public void onPageError(BrowserWebView web, String message) {
        if (!isActiveTab(web)) return;
        showStatus(getString(R.string.page_error, message), 0);
    }

    @Override
    public void onNativeBack(BrowserWebView web, boolean doublePress) {
        if (!isActiveTab(web)) return;
        // 原生全屏还开着（网页那边没接住返回键时的兜底）：先把全屏退掉
        if (fullscreenView != null) {
            onFullscreenExit(web);
            return;
        }
        // 连按两下返回 = 长按返回：直接关标签页
        if (doublePress) {
            onExitRequest(true);
            return;
        }
        // 短按返回：先退这个标签页里的上一页（浏览器的习惯就是这样）
        if (web.canGoBack()) {
            web.goBack();
            return;
        }
        // 没有上一页了 → 关掉这个标签页（回到打开它之前那一页）
        if (closeCurrentTab()) return;
        // 只剩首屏：不关，先问一次要不要退出
        onExitRequest(false);
    }

    @Override
    public void onNewWindowRequest(BrowserWebView web, Message resultMsg) {
        // 后台标签里的广告 window.open 不能抢走前台：不是当前标签就丢掉
        if (!isActiveTab(web)) {
            try {
                WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(null);
                resultMsg.sendToTarget();
            } catch (Throwable ignored) {
            }
            return;
        }
        BrowserWebView child = newWindowTab();
        try {
            WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
            transport.setWebView(child);
            resultMsg.sendToTarget();
        } catch (Throwable t) {
            Log.w(TAG, "转交新窗口失败", t);
        }
    }

    @Override
    public void onNewTabRequest(BrowserWebView web, String url) {
        // 首屏里的 http 跳转：一律开成新标签页，不能把首屏顶掉
        openTabFromWeb(web, url);
    }

    @Override
    public void onFullscreen(BrowserWebView web, View view, WebChromeClient.CustomViewCallback callback) {
        // 后台标签的视频不许盖住当前页面
        if (!isActiveTab(web)) {
            if (callback != null) callback.onCustomViewHidden();
            return;
        }
        if (fullscreenView != null) {
            if (callback != null) callback.onCustomViewHidden();
            return;
        }
        fullscreenOwner = web;
        fullscreenView = view;
        fullscreenCallback = callback;
        if (!toolbarHidden) setFullscreen(true);
        host.setVisibility(View.GONE);
        root.addView(view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        toolbarHandle.bringToFront();
        applyImmersive();
    }

    @Override
    public void onFullscreenExit(BrowserWebView web) {
        // 只有全屏的发起者能退出全屏，别的标签不许把当前全屏收掉
        if (fullscreenView == null || (fullscreenOwner != null && web != fullscreenOwner)) return;
        fullscreenView.setVisibility(View.GONE);
        root.removeView(fullscreenView);
        fullscreenView = null;
        fullscreenOwner = null;
        host.setVisibility(View.VISIBLE);
        if (toolbarHidden) setFullscreen(false);
        if (fullscreenCallback != null) {
            fullscreenCallback.onCustomViewHidden();
            fullscreenCallback = null;
        }
        BrowserWebView active = activeTab();
        if (active != null) active.requestFocus();
        applyImmersive();
    }

    /* ---------------------------------------------------------------- 状态 -- */

    private final Runnable hideStatusTask = this::hideStatus;

    private void showStatus(String text, long autoHideMs) {
        if (status == null) return;
        status.removeCallbacks(hideStatusTask);
        status.setText(text);
        status.setVisibility(View.VISIBLE);
        // 整页层是后来才加进 root 的，不 bringToFront 的话提示会被它盖住
        status.bringToFront();
        if (autoHideMs > 0) status.postDelayed(hideStatusTask, autoHideMs);
    }

    private void hideStatus() {
        if (status == null) return;
        status.removeCallbacks(hideStatusTask);
        status.setVisibility(View.GONE);
    }

    @Override
    public void onBackPressed() {
        if (sheetLayer != null && sheetLayer.getVisibility() == View.VISIBLE) {
            hideSheet();
            return;
        }
        // 整页（历史/书签/下载/标签/设置）先关页面
        if (pageVisible()) {
            closePage();
            return;
        }
        if (findBar != null && findBar.getVisibility() == View.VISIBLE) {
            hideFindBar();
            return;
        }
        if (toolbarHidden) {
            setFullscreen(false);
            return;
        }
        // 正常情况下返回键在 dispatchKeyEvent 里就被处理掉了，这里只是兜底
        Log.i(TAG, "onBackPressed fallback");
        BrowserWebView web = activeTab();
        if (web != null) {
            onNativeBack(web, false);
            return;
        }
        super.onBackPressed();
    }

    /**
     * 功能页的横向翻页容器：两页并排在同一条轨道上，
     * 手指横拖时轨道跟手走，抬手按拖动距离决定停在哪一页；纵向和点击都不拦。
     */
    private class SheetPager extends FrameLayout {
        private float downX;
        private float downY;
        private boolean dragging;
        private int lastX;

        SheetPager(android.content.Context c) {
            super(c);
        }

        @Override
        public boolean onInterceptTouchEvent(android.view.MotionEvent ev) {
            if (sheetClosing) return true;
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    downX = ev.getX();
                    lastX = (int) ev.getX();
                    downY = ev.getY();
                    dragging = false;
                    break;
                case android.view.MotionEvent.ACTION_MOVE:
                    float dx = ev.getX() - downX;
                    float dy = ev.getY() - downY;
                    if (!dragging && Math.abs(dx) > px(0.02f)
                            && Math.abs(dx) > Math.abs(dy) * 1.4f) {
                        sheetTrack.animate().cancel();
                        dragging = true;
                        lastX = (int) ev.getX();
                        return true;
                    }
                    break;
                default:
                    break;
            }
            return dragging;
        }

        @Override
        public boolean onTouchEvent(android.view.MotionEvent ev) {
            if (sheetClosing) return true;
            if (sheetTrack == null) return false;
            float w = getWidth();
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    downX = ev.getX();
                    lastX = (int) ev.getX();
                    return true;
                case android.view.MotionEvent.ACTION_MOVE: {
                    int x = (int) ev.getX();
                    float delta = x - lastX;
                    lastX = x;
                    if (w <= 0) return true;
                    float tx = sheetTrack.getTranslationX() + delta;
                    float min = -w * (sheetTrack.getChildCount() - 1);
                    if (tx > 0) tx = tx * 0.35f;
                    if (tx < min) tx = min + (tx - min) * 0.35f;
                    sheetTrack.setTranslationX(tx);
                    return true;
                }
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL: {
                    float dx = ev.getX() - downX;
                    int target = sheetPageIndex;
                    if (w > 0) {
                        if (Math.abs(dx) > w * 0.12f) {
                            target = dx < 0 ? 1 : 0;
                        } else {
                            target = sheetTrack.getTranslationX() < -w / 2f ? 1 : 0;
                        }
                    }
                    dragging = false;
                    goSheetPage(target, true);
                    return true;
                }
                default:
                    return true;
            }
        }
    }
}



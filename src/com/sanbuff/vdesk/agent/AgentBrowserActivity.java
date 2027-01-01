package com.sanbuff.vdesk.agent;
import com.sanbuff.vdesk.VDeskApp;
import com.sanbuff.vdesk.app.AppInfo;
import com.sanbuff.vdesk.app.AppRepository;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.CloudAgentClient;
import com.sanbuff.vdesk.cloud.CloudLinkService;
import com.sanbuff.vdesk.rental.RentalOverlayService;
import com.sanbuff.vdesk.ui.ModelConfigActivity;

import org.json.JSONObject;
import org.json.JSONArray;

import com.sanbuff.sdk.virtual.fingerprint.DeviceProfileStore;

import com.sanbuff.sdk.virtual.capture.AgentCdpClient;

import com.sanbuff.sdk.virtual.capture.NetSpy;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;

import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.text.method.ScrollingMovementMethod;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import com.sanbuff.sdk.ai.agent.AgentLlm;
import com.sanbuff.sdk.ai.agent.AgentRoutes;
import com.sanbuff.sdk.ai.agent.TaskRuntime;
import com.sanbuff.sdk.ai.agent.AgentRuntime;

/**
 * 内置浏览器 + AI 执行面板。
 *
 * 布局（竖屏）：
 *   顶部 16:9 横向浏览器（Windows 桌面伪装）
 *   中间 AI 执行日志（可滚动）
 *   底部 输入框 + 执行 + 浮窗
 *
 * 输入框：像网址就导航；否则按 agent 命令执行（task/crawl/js/probe…，作用于已注册的虚拟目标），
 * 请求与结果都追加到中间日志。
 *
 * 桌面化（自家浏览器）：
 *   · WebSettings UA = Windows Chrome 80（HTTP 头 + navigator.userAgent）
 *   · 页面开始/结束注入 shim：platform=Win32 / maxTouchPoints=0 / screen / dpr
 *   · 主文档 shouldInterceptRequest 改写 viewport meta → width=1080（桌面 CSS 宽度）
 *   · 长按地址栏自检，写 files/browser_probe.txt
 */
public class AgentBrowserActivity extends Activity implements AgentChatCore.Host {
    private static final String TAG = "AgentBrowser";
    private static final String WIN_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
            + "Chrome/80.0.3987.99 Safari/537.36";

    private static final String SHIM =
            "(function(){try{"
            + "function def(o,k,v){try{Object.defineProperty(o,k,{get:function(){return v;},"
            + "configurable:true});}catch(e){}}"
            + "def(navigator,'platform','Win32');"
            + "def(navigator,'maxTouchPoints',0);"
            + "def(navigator,'hardwareConcurrency',8);"
            + "def(screen,'width',1920);def(screen,'height',1080);"
            + "def(screen,'availWidth',1920);def(screen,'availHeight',1040);"
            + "def(window,'devicePixelRatio',1);"
            + "}catch(e){}})();";

    /* 请求罩：包装 fetch/XHR，把页面自己发出的请求（含 POST body）记到 window.__vd_req。
     * NetSpy（shouldInterceptRequest）拿不到 body，这一层补上；只留最近 200 条、body 截 600 字。 */
    private static final String REQSPY =
            "(function(){try{"
            + "if(window.__vd_req_installed)return;window.__vd_req_installed=1;"
            + "window.__vd_req=window.__vd_req||[];"
            + "function push(o){try{window.__vd_req.push(o);if(window.__vd_req.length>200)window.__vd_req.shift();}catch(e){}}"
            + "function bodyStr(b){if(b==null)return'';if(typeof b==='string')return b.slice(0,600);"
            + "try{return JSON.stringify(b).slice(0,600);}catch(e){return'[obj]';}}"
            + "function hdrStr(h){try{if(!h)return'';var o=[];"
            + "function add(k,v){k=(''+k).toLowerCase();"
            + "if(k==='cookie'){o.push('cookie:***');return;}"
            + "if(k==='authorization'||k.indexOf('x-')===0||k==='content-type'||k==='referer'||k==='origin'||k==='sign'||k==='token')"
            + "o.push(k+'='+(''+v).slice(0,80));}"
            + "if(typeof h.forEach==='function'){h.forEach(function(v,k){add(k,v);});}"
            + "else{for(var k in h){if(Object.prototype.hasOwnProperty.call(h,k))add(k,h[k]);}}"
            + "return o.join('; ').slice(0,300);}catch(e){return'';}}"
            + "var of=window.fetch;"
            + "if(of){window.fetch=function(input,init){try{"
            + "var u=(typeof input==='string')?input:((input&&input.url)||'');"
            + "var m=(init&&init.method)||(input&&input.method)||'GET';"
            + "var hh=hdrStr(init&&init.headers);"
            + "if(!hh&&typeof input!=='string'&&input&&input.headers)hh=hdrStr(input.headers);"
            + "push({t:Date.now(),m:(''+m).toUpperCase(),u:(''+u).slice(0,300),b:bodyStr(init&&init.body),h:hh});"
            + "}catch(e){}return of.apply(this,arguments);};}"
            + "var X=window.XMLHttpRequest;"
            + "if(X&&X.prototype){var op=X.prototype.open,se=X.prototype.send,sh=X.prototype.setRequestHeader;"
            + "X.prototype.open=function(m,u){this.__vd_m=m;this.__vd_u=u;this.__vd_h={};return op.apply(this,arguments);};"
            + "X.prototype.setRequestHeader=function(k,v){try{this.__vd_h[k]=v;}catch(e){}"
            + "return sh?sh.apply(this,arguments):undefined;};"
            + "X.prototype.send=function(b){try{push({t:Date.now(),m:(''+(this.__vd_m||'GET')).toUpperCase(),"
            + "u:(''+(this.__vd_u||'')).slice(0,300),b:bodyStr(b),h:hdrStr(this.__vd_h)});}catch(e){}"
            + "return se.apply(this,arguments);};}"
            + "}catch(e){}})();";

    private static final int REQ_MODEL_CFG = 1003;
    private static final int REQ_CHAT_FILE = 1004;

    /* 录屏授权后的模型 Key 闸门：缺配置或 Key 校验失败时跳模型配置页。 */
    private boolean mKeyChecking;
    private boolean mKeyGateOpened;

    private WebView mWeb;
    private EditText mInput;
    private AgentChatCore mChatCore;
    private WebView mChatWeb;
    private android.webkit.ValueCallback<android.net.Uri[]> mChatFileCb;
    private SlashMenu mSlashMenu;
    private TextView mLog;
    private TextView mStatus;      /* 单行执行状态（横向滚动） */
    private final StringBuilder mLogText = new StringBuilder();
    private TextView mTarget;
    private ScrollView mLogScroll;
    private LinearLayout mAiOverlay;
    private LinearLayout mAiPanel;
    private WindowManager.LayoutParams mAiOverlayLp;
    private WindowManager mOverlayWm;
    private int mOverlayTargetBottom;
    private FrameLayout mTop;
    private int mTopBrowserH;
    private volatile float mFitScale;      /* 页面适配后的缩放（onPageFinished 记） */
    private volatile boolean mScaleGuard;  /* 正在回正缩放，避免 onScaleChanged 递归 */
    private LinearLayout mHeader;
    private volatile boolean mPausedUi;
    private String mFollowKey;
    private static java.lang.ref.WeakReference<AgentBrowserActivity> sCurrent;
    /* 未配置模型 Key 时暂存的指令，配置完成后自动继续。 */
    private String mPendingCommand;
    /* 云端 Agent 当前任务 id（轮询中；/取消 用）。 */
    /** 执行目标：auto / browser / 虚拟目标 key（pkg#profile）。 */
    private volatile String mMode = "auto";
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat mTime = new SimpleDateFormat("HH:mm:ss", Locale.US);
    private volatile AgentCdpClient mCdp;
    private volatile boolean mCdpApplying;
    private volatile int mCdpFails;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sCurrent = new java.lang.ref.WeakReference<>(this);
        /* 网关惰性启动：AI 页是它的主要使用方。 */
        VDeskApp.ensureAgent();
        /* 执行目标由模型决定（不再让用户从弹窗里选）。 */
        mMode = "auto";

        int pad = dp(12);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable pageBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF161C2C, 0xFF0B0E16});
        root.setBackground(pageBg);

        /* CDP 设备模拟暂不启用，调试端点也先不开（见 PageClient.onPageFinished）。 */
        WebView.setWebContentsDebuggingEnabled(true);

        /* ---- 顶部：16:9 横向浏览器（白底圆角卡片） ---- */
        mTop = new FrameLayout(this);
        GradientDrawable cbg = new GradientDrawable();
        cbg.setColor(0xFF141A28);   /* 与下方日志卡片同色（用户 2026-11-27） */
        cbg.setStroke(dp(1), 0x22FFFFFF);
        cbg.setCornerRadius(dp(16));
        mTop.setBackground(cbg);
        mTop.setClipToOutline(true);
        mTop.setOutlineProvider(new RoundOutline(dp(16)));

        mWeb = new WebView(this);
        sWeb = mWeb;
        WebSettings s = mWeb.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        /* 缩放一律关掉：页面按 viewport=1080 + overview 适配到卡片宽度即可。
         * 开着时，页面里的输入框获得焦点（知乎标签浮层的登录框实测）会让 WebView 自己
         * 放大：visualViewport.scale 0.3185→0.684，可见宽度从 1080 掉到 503 CSS px
         * ⇒ 页面左右被裁、浮层看起来"显示不正常"。 */
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setUserAgentString(WIN_UA);
        mWeb.setBackgroundColor(Color.WHITE);
        mWeb.setWebViewClient(new PageClient(this));

        /* 登录态：主文档改写会绕过 WebView 的网络层 ⇒ 用 CookieHandler 把
         * HttpURLConnection 收到的 Set-Cookie 回写 CookieManager，
         * 并把当前 Cookie 注入请求。第三方 cookie 打开（OAuth/嵌入登录）。 */
        try {
            android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
            cm.setAcceptCookie(true);
            cm.setAcceptThirdPartyCookies(mWeb, true);
            java.net.CookieHandler.setDefault(new WebCookieHandler());
        } catch (Throwable t) {
            Log.w(TAG, "cookie 初始化失败: " + t);
        }
        mTop.addView(mWeb, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int w = getResources().getDisplayMetrics().widthPixels - pad * 2;
        mTopBrowserH = w * 9 / 16;
        /* 上半屏区域：文字点缀 + 浏览器卡片（下半屏是 AI 浮窗）。 */
        LinearLayout topArea = new LinearLayout(this);
        topArea.setOrientation(LinearLayout.VERTICAL);
        topArea.setGravity(Gravity.CENTER_HORIZONTAL);
        topArea.setPadding(0, dp(36), 0, 0);
        int topAreaH = getResources().getDisplayMetrics().heightPixels / 2;

        mHeader = new LinearLayout(this);
        mHeader.setOrientation(LinearLayout.VERTICAL);
        mHeader.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView brand = new TextView(this);
        android.text.SpannableString bs = new android.text.SpannableString(
                "Android Agent | www.sanbuff.com");
        int n1 = "Android Agent".length();
        int n2 = "Android Agent |".length();
        bs.setSpan(new android.text.style.ForegroundColorSpan(0xFFEAF1FF), 0, n1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        bs.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, n1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        bs.setSpan(new android.text.style.ForegroundColorSpan(0xFF5F7190), n1, n2,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        bs.setSpan(new android.text.style.ForegroundColorSpan(0xFF8EBBFF), n2, bs.length(),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        brand.setText(bs);
        brand.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        brand.setLetterSpacing(0.04f);
        mHeader.addView(brand, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView tagline = new TextView(this);
        tagline.setText("稀缺形态.极致轻量.超强能力");
        tagline.setTextColor(0xFFD0D8E4);
        tagline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tagline.setLetterSpacing(0.08f);
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tagLp.topMargin = dp(3);
        mHeader.addView(tagline, tagLp);

        TextView cta = new TextView(this);
        cta.setText("前往 PC 工作台可以解锁更多玩法");
        cta.setTextColor(0xFFD0D8E4);
        cta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        cta.setLetterSpacing(0.03f);
        LinearLayout.LayoutParams ctaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ctaLp.topMargin = dp(2);
        mHeader.addView(cta, ctaLp);

        topArea.addView(mHeader, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams browserLp = new LinearLayout.LayoutParams(w, mTopBrowserH);
        browserLp.topMargin = dp(24);
        topArea.addView(mTop, browserLp);

        root.addView(topArea, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, topAreaH));

        /* ---- 底部：现有聊天页（AgentChatCore 驱动，复用 assets/agent/index.html） ---- */
        mChatCore = new AgentChatCore(this);
        mChatWeb = createChatWebView();
        attachChatOverlay(root, mChatWeb, pad);
        setContentView(root);
        /* 先开 CDP 网络观测，再发起导航（后端线程，别卡 UI） */
        new Thread(() -> {
            if (sCdp == null) sCdp = AgentCdpClient.startCapture();
        }, "cdp-net").start();

        handleDebugExtras(getIntent());

        String devUrl = null;
        try { devUrl = getIntent() == null ? null : getIntent().getStringExtra("url"); } catch (Throwable ignored) { }
        mWeb.loadUrl(devUrl != null && !devUrl.isEmpty() ? devUrl : homeUrl());
        log("浏览器已启动（Windows 桌面伪装）");

    }

    private WebView createChatWebView() {
        WebView w = new WebView(this);
        w.setBackgroundColor(0xFF0E1117);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setTextZoom(100);
        w.setFocusable(true);
        w.setFocusableInTouchMode(true);
        w.setWebViewClient(new ChatPageClient(this));
        w.setWebChromeClient(new ChatChooserClient(this));
        w.addJavascriptInterface(new AgentChatCore.Bridge(mChatCore), "VDeskAgent");
        w.setOnTouchListener(new ChatTouchFocus(this));
        return w;
    }

    /** 底部聊天页放进下半屏系统 overlay（与旧工作台同一窗口参数；目标应用在上半屏）。 */
    private void attachChatOverlay(LinearLayout root, WebView chatWeb, int pad) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setOnTouchListener(new OutsideTouch(this));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF0E1117);
        bg.setCornerRadius(dp(16));
        panel.setBackground(bg);
        panel.setClipToOutline(true);
        panel.setOutlineProvider(new RoundOutline(dp(16)));
        panel.addView(chatWeb, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "没有悬浮窗权限：AI 聊天退回 Activity 内");
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            plp.topMargin = dp(12);
            root.addView(panel, plp);
            chatWeb.loadUrl(AgentChatCore.HOME);
            try { new Thread(mChatCore::pruneOldFiles, "agent-chat-prune").start(); } catch (Throwable ignored) { }
            return;
        }
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        int sb = 0;
        try {
            int sid = getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (sid > 0) sb = getResources().getDimensionPixelSize(sid);
        } catch (Throwable ignored) {
        }
        int targetBottom = sb + getResources().getDisplayMetrics().heightPixels * 50 / 100;
        mOverlayTargetBottom = targetBottom;
        int h = dm.heightPixels - targetBottom;
        if (h <= 0) h = dm.heightPixels * 50 / 100;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM | Gravity.START;
        lp.x = 0;
        lp.y = 0;
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN;
        try {
            mOverlayWm = (WindowManager) getApplicationContext()
                    .getSystemService(WINDOW_SERVICE);
            if (mOverlayWm == null) {
                throw new IllegalStateException("WindowManager 为空");
            }
            mAiPanel = panel;
            mAiOverlayLp = lp;
            showAiOverlay();
            if (mAiOverlay == null) {
                throw new IllegalStateException("addView 未成功");
            }
        } catch (Throwable t) {
            mAiPanel = null;
            mAiOverlayLp = null;
            Log.e(TAG, "AI 浮窗添加失败: " + t);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            plp.topMargin = dp(12);
            root.addView(panel, plp);
        }
        chatWeb.loadUrl(AgentChatCore.HOME);
        try { new Thread(mChatCore::pruneOldFiles, "agent-chat-prune").start(); } catch (Throwable ignored) { }
    }

    @Override
    public android.content.Context ctx() {
        return this;
    }

    @Override
    public void ui(Runnable r) {
        runOnUiThread(r);
    }

    @Override
    public void evalJs(String js) {
        if (mChatWeb != null) {
            try { mChatWeb.evaluateJavascript(js, null); } catch (Throwable ignored) { }
        }
    }

    @Override
    public void openComponent(Class<?> cls) {
        try { startActivity(new Intent(this, cls)); } catch (Throwable ignored) { }
    }

    @Override
    public boolean floating() {
        return false;
    }

    @Override
    public com.sanbuff.Sdk.TaskBackend browserBackend() {
        return mWeb == null ? null : new BrowserTaskBackend(mWeb);
    }

    void onChatRendererGone() {
        Log.w(TAG, "chat WebView renderer gone, recreating page");
        if (mChatCore != null) {
            try { new Thread(mChatCore::cancelRunningAsync, "agent-chat-render-gone").start(); } catch (Throwable ignored) { }
        }
        WebView old = mChatWeb;
        if (old == null) return;
        mChatWeb = null;
        try { old.removeJavascriptInterface("VDeskAgent"); } catch (Throwable ignored) { }
        android.view.ViewParent parent = old.getParent();
        int idx = -1;
        try { if (parent != null) idx = ((android.view.ViewGroup) parent).indexOfChild(old); } catch (Throwable ignored) { }
        try { if (parent != null) ((android.view.ViewGroup) parent).removeView(old); } catch (Throwable ignored) { }
        try { old.destroy(); } catch (Throwable ignored) { }
        WebView w = createChatWebView();
        mChatWeb = w;
        if (parent instanceof android.view.ViewGroup) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            if (idx >= 0) ((android.view.ViewGroup) parent).addView(w, idx, lp);
            else ((android.view.ViewGroup) parent).addView(w, lp);
        }
        w.loadUrl(AgentChatCore.HOME);
        try {
            android.widget.Toast.makeText(this, "页面已恢复",
                    android.widget.Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) { }
    }

    private boolean handleChatFileChooser(android.webkit.ValueCallback<android.net.Uri[]> callback,
                                          android.webkit.WebChromeClient.FileChooserParams params) {
        if (mChatFileCb != null) {
            try { mChatFileCb.onReceiveValue(null); } catch (Throwable ignored) { }
            mChatFileCb = null;
        }
        mChatFileCb = callback;
        try {
            Intent intent = params == null ? null : params.createIntent();
            if (intent == null) {
                intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
            }
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(Intent.createChooser(intent, "选择文件"), REQ_CHAT_FILE);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "chat file chooser: " + t);
            mChatFileCb = null;
            try { callback.onReceiveValue(null); } catch (Throwable ignored) { }
            return false;
        }
    }

    /** 只有输入时才让 overlay 窗口可聚焦；否则把焦点还给目标 Activity。 */
    void enableOverlayInputFocus() {
        if (mAiOverlay == null || mOverlayWm == null || mAiOverlayLp == null) return;
        if ((mAiOverlayLp.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0) return;
        mAiOverlayLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        try {
            mOverlayWm.updateViewLayout(mAiOverlay, mAiOverlayLp);
        } catch (Throwable ignored) {
        }
        mMain.postDelayed(() -> {
            if (mChatWeb == null) return;
            mChatWeb.requestFocus();
            try {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager)
                                getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(mChatWeb, 0);
            } catch (Throwable ignored) {
            }
        }, 60);
    }

    void disableOverlayInputFocus() {
        if (mChatWeb != null) {
            try {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager)
                                getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.hideSoftInputFromWindow(mChatWeb.getWindowToken(), 0);
            } catch (Throwable ignored) {
            }
            mChatWeb.clearFocus();
            try {
                mChatWeb.evaluateJavascript(
                        "(function(){var a=document.activeElement;if(a&&a.blur)a.blur();})()", null);
            } catch (Throwable ignored) { }
        }
        if (mAiOverlay == null || mOverlayWm == null || mAiOverlayLp == null) return;
        if ((mAiOverlayLp.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0) return;
        mAiOverlayLp.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        try {
            mOverlayWm.updateViewLayout(mAiOverlay, mAiOverlayLp);
        } catch (Throwable ignored) {
        }
    }

    /** 从目标应用切回浏览器：把 AI 助手 Activity 提到前台并恢复浏览器显示。 */
    void switchToBrowser() {
        mMain.post(() -> {
            disableOverlayInputFocus();
            mFollowKey = null;
            setDisplayLabel(null, null);
            try {
                Intent back = new Intent(this, AgentBrowserActivity.class);
                back.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(back);
            } catch (Throwable ignored) {
            }
        });
    }

    private static final class InputFocusTouch implements View.OnTouchListener {
        private final AgentBrowserActivity mA;
        InputFocusTouch(AgentBrowserActivity a) { mA = a; }
        @Override public boolean onTouch(View v, android.view.MotionEvent e) {
            if (e.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                mA.enableOverlayInputFocus();
            }
            return false;
        }
    }

    private static final class OutsideTouch implements View.OnTouchListener {
        private final AgentBrowserActivity mA;
        OutsideTouch(AgentBrowserActivity a) { mA = a; }
        @Override public boolean onTouch(View v, android.view.MotionEvent e) {
            if (e.getAction() == android.view.MotionEvent.ACTION_OUTSIDE) {
                mA.disableOverlayInputFocus();
            }
            return false;
        }
    }

    /** 按 overlay 窗口的实际底边校正高度，使其顶部与目标窗口底边对齐（不同 ROM 导航栏/可用区不同）。 */
    private void alignAiOverlay() {
        if (mAiOverlay == null || mOverlayWm == null || mAiOverlayLp == null) return;
        int[] loc = new int[2];
        mAiOverlay.getLocationOnScreen(loc);
        int overlap = mOverlayTargetBottom - loc[1];
        if (overlap > 2) {
            int nh = mAiOverlayLp.height - overlap;
            if (nh > 100) {
                mAiOverlayLp.height = nh;
                try {
                    mOverlayWm.updateViewLayout(mAiOverlay, mAiOverlayLp);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void showAiOverlay() {
        if (mAiPanel == null || mOverlayWm == null || mAiOverlay != null) return;
        try {
            mOverlayWm.addView(mAiPanel, mAiOverlayLp);
            mAiOverlay = mAiPanel;
            mAiOverlay.post(this::alignAiOverlay);
        } catch (Throwable t) {
            Log.e(TAG, "AI 浮窗显示失败: " + t);
        }
    }

    private void hideAiOverlay() {
        disableOverlayInputFocus();
        if (mAiOverlay == null || mOverlayWm == null) return;
        try {
            mOverlayWm.removeView(mAiOverlay);
        } catch (Throwable ignored) {
        }
        mAiOverlay = null;
    }

    /** 默认主页：官网「手机助手」单页（按当前云端地址推导域名）。 */
    private String homeUrl() {
        String base = AuthStore.sourceBase(this);
        if (!base.isEmpty()) {
            try {
                android.net.Uri u = android.net.Uri.parse(base);
                String scheme = u.getScheme();
                String host = u.getAuthority();
                if (scheme != null && host != null && !host.isEmpty()) {
                    return scheme + "://" + host + "/assistant.html";
                }
            } catch (Throwable ignored) {
            }
        }
        return "https://api.sanbuff.com/assistant.html";
    }

    /** 调试入口（免手输）：exec / embed / say（仅 debuggable）。onCreate 与 onNewIntent 都调。 */
    private void handleDebugExtras(Intent it) {
        /* 调试入口（免手输）：exec / say（仅 debuggable）。 */
        try {
            boolean dbg = (getApplicationInfo().flags
                    & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            final String dbgExec = dbg && it != null
                    ? it.getStringExtra("exec") : null;
            final String dbgSay = dbg && it != null
                    ? it.getStringExtra("say") : null;
            if (dbgSay != null && !dbgSay.isEmpty()) {
                log("debug say: " + dbgSay);
                mWeb.postDelayed(() -> { if (mChatCore != null) mChatCore.handleSend(dbgSay, "", ""); }, 1500);
            }
            /* 编辑器/外部入口带入的指令（非调试）：预填并自动提交一次 */
            final String prompt = it != null ? it.getStringExtra("prompt") : null;
            if (prompt != null && !prompt.isEmpty()) {
                it.removeExtra("prompt");
                log("已载入指令，正在交给 AI…");
                mWeb.postDelayed(() -> { if (mChatCore != null) mChatCore.handleSend(prompt, "", ""); }, 1500);
            }
            if (dbgExec != null && !dbgExec.isEmpty()) {
                log("debug exec: " + dbgExec);
                new Thread(() -> {
                    String r;
                    try {
                        String deny = VdeskAgentSecurity.check(dbgExec);
                        r = deny != null ? deny : AgentRuntime.exec(dbgExec);
                    } catch (Throwable t) { r = "ERR " + t; }
                    final String rr = r;
                    mMain.post(() -> log("debug result: " + rr));
                }, "dbg-exec").start();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleDebugExtras(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        showAiOverlay();
    }

    @Override
    protected void onStop() {
        hideAiOverlay();
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        mPausedUi = false;
        updateBrowserUi();
        refreshTargetLabelAsync();
        /* AI 控制台在前台：不需要后台保活。 */
        CloudLinkService.setConsoleVisible(this, true);
        RentalOverlayService.sync(this);
    }

    @Override
    protected void onPause() {
        super.onPause();
        mPausedUi = true;
        updateBrowserUi();
        /* 离开 AI 控制台：VIP 需要保活（此刻仍在可见态，允许启动 FGS）。 */
        CloudLinkService.setConsoleVisible(this, false);
    }

    @Override
    protected void onDestroy() {
        hideAiOverlay();
        if (mChatCore != null) mChatCore.onDestroy();
        if (mChatFileCb != null) {
            try { mChatFileCb.onReceiveValue(null); } catch (Throwable ignored) { }
            mChatFileCb = null;
        }
        if (mChatWeb != null) {
            try { mChatWeb.removeJavascriptInterface("VDeskAgent"); } catch (Throwable ignored) { }
            try { mChatWeb.destroy(); } catch (Throwable ignored) { }
            mChatWeb = null;
        }
        mAiPanel = null;
        mAiOverlayLp = null;
        mOverlayWm = null;
        if (sWeb == mWeb) sWeb = null;
        if (sCurrent != null && sCurrent.get() == this) sCurrent = null;
        if (mCdp != null) mCdp.close();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MODEL_CFG) {
            mKeyGateOpened = false;
            resumePendingCommand();     /* 配置完成后继续刚才的指令 */
            return;
        }
        if (requestCode == REQ_CHAT_FILE) {
            android.webkit.ValueCallback<android.net.Uri[]> cb = mChatFileCb;
            mChatFileCb = null;
            if (cb == null) return;
            android.net.Uri[] results = null;
            try {
                if (resultCode == RESULT_OK && data != null) {
                    android.content.ClipData clip = data.getClipData();
                    if (clip != null && clip.getItemCount() > 0) {
                        int n = clip.getItemCount();
                        java.util.ArrayList<android.net.Uri> list = new java.util.ArrayList<>();
                        for (int i = 0; i < n; i++) {
                            android.net.Uri u = clip.getItemAt(i).getUri();
                            if (u != null) list.add(u);
                        }
                        if (!list.isEmpty()) results = list.toArray(new android.net.Uri[0]);
                    } else if (data.getData() != null) {
                        results = new android.net.Uri[]{data.getData()};
                    }
                }
            } catch (Throwable ignored) { }
            try { cb.onReceiveValue(results); } catch (Throwable ignored) { }
            return;
        }
    }

    /** 录屏授权后检查模型配置：缺字段或 Key 验证失败 → 打开模型配置页。
     *  allowOpen=false 时只复核、不再自动跳转（避免用户从配置页返回后死循环）。 */
    void checkModelKey(boolean allowOpen) {
        if (mKeyChecking) return;
        if (LlmConfig.cloudAgent(this)) {
            log("云端模型已启用（跳过本地 Key 校验）");
            return;
        }
        JSONObject cfg = LlmConfig.read(this);
        String base = LlmConfig.base(cfg);
        String model = LlmConfig.model(cfg);
        String key = LlmConfig.key(cfg);
        if (base.isEmpty() || model.isEmpty() || key.isEmpty()) {
            log("模型配置不完整（baseUrl/model/apiKey）→ 打开模型配置");
            if (allowOpen) openModelConfig();
            return;
        }
        mKeyChecking = true;
        log("正在验证模型 Key…");
        new Thread(() -> {
            final String r = LlmConfig.validate(base, key, model);
            mMain.post(() -> {
                mKeyChecking = false;
                if ("ok".equals(r)) {
                    log("模型 Key 验证通过");
                } else {
                    log("模型 Key 不可用：" + r + (allowOpen ? " → 打开模型配置" : "（留在当前页，可手动进设置配置）"));
                    if (allowOpen) openModelConfig();
                }
            });
        }, "llm-key-gate").start();
    }

    private void openModelConfig() {
        if (mKeyGateOpened) return;
        mKeyGateOpened = true;
        log("跳转模型配置页");
        startActivityForResult(new Intent(this, ModelConfigActivity.class), REQ_MODEL_CFG);
    }

    /** 从模型配置页返回：配置完整则继续暂存指令，否则保留。 */
    private void resumePendingCommand() {
        if (mPendingCommand == null) return;
        JSONObject cfg = LlmConfig.read(this);
        if (!LlmConfig.cloudAgent(this) && !LlmConfig.complete(cfg)) {
            log("模型 Key 仍未配置，指令已暂存");
            return;
        }
        String cmd = mPendingCommand;
        mPendingCommand = null;
        log("模型配置完成，继续执行暂存指令");
        if (mChatCore != null) mChatCore.handleSend(cmd, "", "");
    }

    /** 离开 AI 页时隐藏顶部浏览器与文字点缀（目标 app 启动时 Activity 会 pause）。 */
    private void updateBrowserUi() {
        boolean hide = mPausedUi;
        if (mHeader != null) mHeader.setVisibility(hide ? View.GONE : View.VISIBLE);
        if (mTop != null) mTop.setVisibility(hide ? View.GONE : View.VISIBLE);
        if (mWeb != null && !hide) mWeb.setVisibility(View.VISIBLE);
    }

    static AppInfo findApp(String q) {
        if (q == null || q.isEmpty()) return null;
        try {
            String ql = q.toLowerCase();
            String profile = DeviceProfileStore.activeId();
            java.util.List<AppInfo> apps = AppRepository.get().getApps();
            for (int i = 0; i < apps.size(); i++) {
                AppInfo a = apps.get(i);
                if (a.label != null && a.label.toLowerCase().contains(ql)) return a;
                if (a.packageName != null && a.packageName.toLowerCase().contains(ql)) return a;
                String alias = a.aliasFor(profile);
                if (alias != null && alias.toLowerCase().contains(ql)) return a;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static AppInfo findAppByPackage(String pkg) {
        if (pkg == null) return null;
        try {
            java.util.List<AppInfo> apps = AppRepository.get().getApps();
            for (int i = 0; i < apps.size(); i++) {
                if (pkg.equals(apps.get(i).packageName)) return apps.get(i);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 页面就绪后套桌面设备模拟（device metrics + 关触摸）；成功一次后常驻。 */
    void ensureCdp() {
        if (mCdp != null || mCdpApplying || mCdpFails >= 5) return;
        mCdpApplying = true;
        int w = mWeb != null ? mWeb.getWidth() : 0;
        int h = mWeb != null ? mWeb.getHeight() : 0;
        if (w <= 0 || h <= 0) {
            w = 1080;
            h = 607;
        }
        new Thread(new CdpWorker(this, w, h)).start();
    }

    void onCdpResult(AgentCdpClient c) {
        mCdpApplying = false;
        if (c != null) {
            mCdp = c;
            log("CDP 桌面模拟已应用（device metrics / touch off）");
        } else {
            mCdpFails++;
            log("CDP 桌面模拟失败（第 " + mCdpFails + " 次）");
        }
    }

    @Override
    public void onBackPressed() {
        if (mWeb != null && mWeb.canGoBack()) mWeb.goBack();
        else super.onBackPressed();
    }

    /** 输入框提交：网址 → 浏览器导航；其它 → 当作 agent 命令（作用于已注册的虚拟目标）。 */
    void submit() {
        String text = mInput != null ? mInput.getText().toString().trim() : "";
        if (text.isEmpty()) return;
        com.sanbuff.sdk.ai.agent.WorkbenchBus.emit("chat", text);
        mInput.setText("");
        if (text.startsWith("/")) {
            if (mSlashMenu != null) mSlashMenu.dismiss();
            if ("/取消".equals(text) || "取消".equals(text)) {
                int n = AgentHostBridge.cancelRunning();
                log("已取消 " + n + " 个指令");
            } else if ("/进度".equals(text) || "进度".equals(text)) {
                log("进度: " + AgentHostBridge.lastProgressText());
            } else if ("/浏览器".equals(text) || "/browser".equals(text)
                    || "/切回浏览器".equals(text)) {
                switchToBrowser();
                log("已切回浏览器");
            } else if ("/帮助".equals(text)) {
                log("斜杠命令: /浏览器 切回浏览器；/取消 中止任务；/进度 查看进度；/帮助 本条说明");
            } else {
                log("未知斜杠命令: " + text);
            }
            return;
        }

        /* 人工输入一律交给模型：不做 URL/站点名/命令前缀的规则直判。
         * 模型自己决定调 goto/vopen/cap/… 等命令（工具调用）。
         * 模型 Key 在首次真正提交时才检查，避免一进页面就被打断。 */
        JSONObject cfg = LlmConfig.read(this);
        if (LlmConfig.cloudAgent(this)) {
            if (AuthStore.token(this).isEmpty()) {
                log("云端模型需要登录账号（请先登录）");
                return;
            }
            log("> " + text + "（云端模型）");
            new Thread(new AgentWorker(this, text)).start();
            return;
        }
        if (!LlmConfig.complete(cfg)) {
            mPendingCommand = text;
            log("未配置模型 Key：完成配置后自动继续执行");
            openModelConfig();
            return;
        }
        log("> " + text);
        new Thread(new AgentWorker(this, text)).start();
    }

    String targetLabel() {
        return "目标: LLM 决定";
    }

    /** 目标应用启动/切换时由宿主或 agent 线程调用，实时更新目标标签。 */
    static void notifyTargetOpened(String pkg, String label, String profile) {
        AgentBrowserActivity a = sCurrent != null ? sCurrent.get() : null;
        if (a == null) return;
        final String key = (pkg == null ? "" : pkg) + "#" + (profile == null ? "" : profile);
        final String lbl = (label == null || label.trim().isEmpty()) ? pkg : label;
        a.runOnUiThread(() -> {
            a.mFollowKey = key;
            a.setDisplayLabel(lbl, profile);
        });
    }

    /** 宿主命令 showbrowser 入口：从目标应用切回浏览器页面。 */
    static void requestShowBrowser() {
        AgentBrowserActivity a = sCurrent != null ? sCurrent.get() : null;
        if (a != null) a.switchToBrowser();
    }

    void setDisplayLabel(String label, String profile) {
        if (mTarget == null) return;
        mTarget.setText((label == null || label.isEmpty())
                ? "目标: 浏览器 ▾"
                : "目标: " + label + (profile != null && !profile.isEmpty() ? " · " + profile : "") + " ▾");
    }

    private void applyTargetLabelFromKey(String key) {
        if (key == null || key.isEmpty()) return;
        String pkg = key, profile = "";
        int h = key.indexOf('#');
        if (h > 0) {
            pkg = key.substring(0, h);
            profile = key.substring(h + 1);
        }
        AppInfo app = findAppByPackage(pkg);
        String label = app != null && app.label != null ? app.label : pkg;
        setDisplayLabel(label, profile);
    }

    private void refreshTargetLabelAsync() {
        new Thread(() -> {
            String fg = null;
            try { fg = AgentRuntime.foregroundTarget(); } catch (Throwable ignored) { }
            final String key = fg;
            mMain.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (key != null && !key.isEmpty()) {
                    mFollowKey = key;
                    applyTargetLabelFromKey(key);
                } else if (mFollowKey != null) {
                    mFollowKey = null;
                    setDisplayLabel(null, null);
                }
            });
        }, "target-label").start();
    }

    /** 目标选择：自动 / 浏览器 / 已注册的虚拟目标。 */
    void showTargetPicker() {
        final java.util.ArrayList<String> labels = new java.util.ArrayList<String>();
        final java.util.ArrayList<String> values = new java.util.ArrayList<String>();
        labels.add("自动（规则优先 + LLM 兜底）");
        values.add("auto");
        labels.add("内置浏览器");
        values.add("browser");
        try {
            org.json.JSONArray arr = new org.json.JSONArray(AgentRuntime.targetsJson());
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "");
                if (id.isEmpty()) continue;
                String label = o.optString("label", "");
                labels.add((label.isEmpty() ? "" : label + " · ") + id);
                values.add(id);
            }
        } catch (Throwable ignored) {
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("执行目标")
                .setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
                    mMode = values.get(which);
                    getSharedPreferences("vdesk", MODE_PRIVATE).edit()
                            .putString("agent_target_mode", mMode).apply();
                    if (mTarget != null) mTarget.setText(targetLabel());
                    log("目标: " + labels.get(which));
                })
                .show();
    }

    /* ---------------- 路由 ---------------- */

    private static final String ROUTE_SYS =
            "你是命令路由器。根据指令、内置浏览器状态、虚拟目标列表和路由规则，"
            + "判断指令应在哪个目标执行。只输出 JSON：{\"target\":\"<id>\",\"why\":\"...\"}。"
            + "target 必须是 browser 或虚拟目标列表里的 id；无法判断时选最近使用的目标。";

    static final class Route {
        String target;
        String cmd;
        String why;
        String error;
    }

    /** 后台线程调用（可能走 LLM 路由）。 */
    Route routeOnWorker(String input) {
        Route r = new Route();
        String cmd = input == null ? "" : input.trim();
        if (cmd.isEmpty()) {
            r.error = "ERR empty command";
            return r;
        }

        /* 1. 显式 @target */
        if (cmd.startsWith("@")) {
            int sp = cmd.indexOf(' ');
            String tok = sp > 0 ? cmd.substring(1, sp).trim() : cmd.substring(1).trim();
            String rest = sp > 0 ? cmd.substring(sp + 1).trim() : "";
            if (!tok.isEmpty() && !rest.isEmpty()) {
                String t = ("browser".equalsIgnoreCase(tok) || "浏览器".equals(tok))
                        ? "browser" : AgentRuntime.resolveTarget(tok);
                if (t != null) {
                    r.target = t;
                    r.cmd = rest;
                    r.why = "显式 @";
                    return r;
                }
                r.error = "ERR 未知目标: " + tok;
                return r;
            }
        }

        /* 3. 强规则：有虚拟应用在前台 → 给它（浏览器专属命令除外）。 */
        if (!browserExclusive(cmd)) {
            String fg = AgentRuntime.foregroundTarget();
            if (fg != null && !fg.isEmpty()) {
                r.target = fg;
                r.cmd = cmd;
                r.why = "前台虚拟应用";
                return r;
            }
        }

        /* 3. 路由规则 */
        String rule = AgentRoutes.match(cmd);
        if (rule != null) {
            String t = "browser".equals(rule) ? "browser" : AgentRuntime.resolveTarget(rule);
            if (t != null) {
                r.target = t;
                r.cmd = cmd;
                r.why = "规则";
                return r;
            }
        }

        /* 3. 手动模式 */
        if ("browser".equals(mMode)) {
            r.target = "browser";
            r.cmd = cmd;
            r.why = "手动";
            return r;
        }
        if (mMode != null && !"auto".equals(mMode)) {
            String t = AgentRuntime.resolveTarget(mMode);
            if (t != null) {
                r.target = t;
                r.cmd = cmd;
                r.why = "手动";
                return r;
            }
        }

        /* 4. 规则直判 */
        if (isUrl(cmd) || VdeskKb.resolveSite(cmd) != null) {
            r.target = "browser";
            r.cmd = cmd;
            r.why = isUrl(cmd) ? "网址" : "站点别名";
            return r;
        }
        String head = cmd.split(" ")[0];
        if (head.equals("goto") || head.equals("navigate") || head.equals("clicktext")
                || head.equals("probe") || head.equals("page")
                || head.equals("type") || head.equals("click") || head.equals("waitfor")
                || head.equals("text") || head.equals("task") || head.equals("taskresume")
                || head.equals("tasklist") || head.equals("taskcancel")
                || head.equals("taskget") || head.equals("taskdel") || head.equals("taskevents")
                || head.equals("step") || head.equals("fp") || head.equals("waitidle")
                || head.equals("vprobe") || head.equals("vfp") || head.equals("vshot")
                || head.equals("vshotpx")
                || head.equals("plan") || head.equals("plansave")
                || head.equals("templates") || head.equals("templateget")
                || head.equals("templatedel") || head.equals("quickmenu")) {
            r.target = "browser";
            r.cmd = cmd;
            r.why = "浏览器命令";
            return r;
        }
        boolean virtualOnly = head.equals("skills") || head.equals("skill")
                || head.startsWith("skillrun") || head.startsWith("skillget")
                || head.startsWith("skillmeta") || head.startsWith("skilldel")
                || head.startsWith("skillsave") || head.equals("crawl") || head.equals("loop");
        String last = AgentRuntime.lastKey();
        if (virtualOnly) {
            if (last == null) {
                r.error = "ERR 无已注册虚拟目标";
                return r;
            }
            r.target = last;
            r.cmd = cmd;
            r.why = "虚拟专属命令";
            return r;
        }
        if (last == null) {
            r.target = "browser";
            r.cmd = cmd;
            r.why = "无虚拟目标";
            return r;
        }

        /* 5. 模糊指令：LLM 路由 */
        String t = llmRoute(cmd, last);
        if (t != null) {
            r.target = t;
            r.cmd = cmd;
            r.why = "LLM";
            return r;
        }
        r.target = last;
        r.cmd = cmd;
        r.why = "兜底(最近目标)";
        return r;
    }

    /** 只能在内置浏览器执行的命令（前台虚拟应用规则不适用）。 */
    private static boolean browserExclusive(String cmd) {
        if (isUrl(cmd) || VdeskKb.resolveSite(cmd) != null) return true;
        String head = cmd.split(" ")[0];
        return head.equals("goto") || head.equals("navigate") || head.equals("clicktext")
                || head.equals("type") || head.equals("click") || head.equals("waitfor")
                || head.equals("text") || head.equals("task") || head.equals("taskresume")
                || head.equals("tasklist") || head.equals("taskcancel")
                || head.equals("taskget") || head.equals("taskdel") || head.equals("taskevents")
                || head.equals("step") || head.equals("fp") || head.equals("waitidle")
                || head.equals("vprobe") || head.equals("vfp") || head.equals("vshot")
                || head.equals("vshotpx")
                || head.equals("plan") || head.equals("plansave")
                || head.equals("quickmenu");
    }

    private String llmRoute(String cmd, String last) {
        try {
            String bs = BrowserAgent.evalJs(mWeb, "[location.href,document.title]", 3000);
            String user = "指令: " + cmd
                    + "\n内置浏览器: " + AgentLlm.trim(bs, 300)
                    + "\n虚拟目标: " + AgentRuntime.targetsJson()
                    + "\n最近使用: " + last
                    + "\n路由规则: " + AgentRoutes.list()
                    + "\n指令明确要求网页/网址/浏览器时选 browser；否则留在当前目标。"
                    + "\n请输出 JSON。";
            String content = AgentLlm.complete(ROUTE_SYS, user);
            org.json.JSONObject o = AgentLlm.parseJsonObject(content);
            if (o == null) return null;
            String t = o.optString("target", "");
            if ("browser".equals(t)) return t;
            return AgentRuntime.resolveTarget(t);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isUrl(String t) {
        if (t.startsWith("http://") || t.startsWith("https://")) return true;
        return !t.contains(" ") && t.contains(".");
    }

    /** 单行执行状态（横向滚动）：显示"正在执行什么"。 */
    void status(String line) {
        final String t = line == null ? "" : line.replace('\n', ' ').trim();
        if (t.isEmpty()) return;
        mMain.post(() -> {
            if (mStatus != null) mStatus.setText(t);
        });
    }

    /** 结果/中间结果（模型输出，支持 markdown 表格）。 */
    void logMd(String md) {
        if (md == null || md.isEmpty()) return;
        String rendered = MdText.render(md);
        mLogText.append(rendered).append('\n');
        final String all = mLogText.toString();
        mMain.post(() -> {
            if (mLog == null) return;
            mLog.setText(all);
            if (mLogScroll != null) mLogScroll.post(() -> mLogScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    void log(String line) {
        com.sanbuff.sdk.ai.agent.WorkbenchBus.emit("log", line);
        if (mLog == null) return;
        String s = "[" + mTime.format(new Date()) + "] " + line;
        /* logcat 镜像：长任务后界面日志太长，a11y 读不出来（工具侧复盘只能看这里）。 */
        Log.i(TAG, s);
        mLogText.append(s).append('\n');
        mLog.append(s + "\n");
        mLogScroll.post(new ScrollBottom(this));
    }

    void probe() {
        mWeb.evaluateJavascript(
                "(function(){try{return [navigator.userAgent,navigator.platform,"
                + "navigator.maxTouchPoints,screen.width,screen.height,devicePixelRatio,"
                + "document.documentElement.clientWidth,innerWidth,"
                + "matchMedia('(hover: hover)').matches,"
                + "matchMedia('(pointer: fine)').matches,"
                + "document.cookie];}"
                + "catch(e){return ['ERR '+e];}})()",
                new ProbeCb(this));
    }

    void writeProbe(String s) {
        log("自检: " + s);
        try {
            java.io.FileOutputStream f = new java.io.FileOutputStream(
                    new java.io.File(getFilesDir(), "browser_probe.txt"));
            f.write(s.getBytes("UTF-8"));
            f.close();
        } catch (Throwable t) {
            Log.e(TAG, "writeProbe 失败: " + t);
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /* ---------------- 静态嵌套类（d8 约束） ---------------- */

    private static final class ChatTouchFocus implements View.OnTouchListener {
        private final AgentBrowserActivity mA;

        ChatTouchFocus(AgentBrowserActivity a) { mA = a; }

        @Override public boolean onTouch(View v, android.view.MotionEvent e) {
            if (e.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                mA.enableOverlayInputFocus();
            }
            return false;
        }
    }

    private static final class ChatPageClient extends WebViewClient {
        private final AgentBrowserActivity mA;

        ChatPageClient(AgentBrowserActivity a) { mA = a; }

        @Override
        public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
            Log.w(TAG, "chat render process gone, didCrash=" + (detail != null && detail.didCrash()));
            mA.onChatRendererGone();
            return true;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                try { mA.startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))); }
                catch (Throwable ignored) { }
                return true;
            }
            return url != null && !url.startsWith(AgentChatCore.HOME);
        }
    }

    private static final class ChatChooserClient extends android.webkit.WebChromeClient {
        private final AgentBrowserActivity mA;

        ChatChooserClient(AgentBrowserActivity a) { mA = a; }

        @Override
        public boolean onShowFileChooser(WebView view,
                                         android.webkit.ValueCallback<android.net.Uri[]> callback,
                                         FileChooserParams params) {
            return mA.handleChatFileChooser(callback, params);
        }
    }

    /** 把 HttpURLConnection 的 Cookie 与 WebView 的 CookieManager 对齐（登录态关键）。 */
    private static final class WebCookieHandler extends java.net.CookieHandler {
        @Override
        public void put(java.net.URI uri,
                        java.util.Map<String, java.util.List<String>> headers) {
            if (uri == null || headers == null) return;
            try {
                android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
                for (java.util.Map.Entry<String, java.util.List<String>> e : headers.entrySet()) {
                    String k = e.getKey();
                    if (k == null || !"Set-Cookie".equalsIgnoreCase(k)) continue;
                    java.util.List<String> vals = e.getValue();
                    if (vals == null) continue;
                    for (int i = 0; i < vals.size(); i++) {
                        try {
                            cm.setCookie(uri.toString(), vals.get(i));
                        } catch (Throwable ignored) {
                        }
                    }
                }
                cm.flush();
            } catch (Throwable ignored) {
            }
        }

        @Override
        public java.util.Map<String, java.util.List<String>> get(
                java.net.URI uri, java.util.Map<String, java.util.List<String>> requestHeaders) {
            java.util.Map<String, java.util.List<String>> out =
                    new java.util.HashMap<String, java.util.List<String>>();
            try {
                String c = android.webkit.CookieManager.getInstance().getCookie(uri.toString());
                if (c != null && !c.isEmpty()) {
                    out.put("Cookie", java.util.Collections.singletonList(c));
                }
            } catch (Throwable ignored) {
            }
            return out;
        }
    }

    private static final class RoundOutline extends android.view.ViewOutlineProvider {
        private final int mR;

        RoundOutline(int r) {
            mR = r;
        }

        @Override
        public void getOutline(View v, android.graphics.Outline o) {
            o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), mR);
        }
    }

    private static volatile AgentCdpClient sCdp;
    /** 供 dev 通道读取页面状态用（netreq 等）。 */
    static volatile WebView sWeb;

    private static final class PageClient extends WebViewClient {
        private final AgentBrowserActivity mA;

        PageClient(AgentBrowserActivity a) {
            mA = a;
        }

        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
            view.evaluateJavascript(SHIM, null);
            view.evaluateJavascript(REQSPY, null);
            /* 网络观测要在导航前就开（onPageFinished 太晚，事件已过） */
            if (sCdp == null) {
                new Thread(() -> {
                    if (sCdp == null) sCdp = AgentCdpClient.startCapture();
                }, "cdp-net").start();
            }
        }

        /* 兜底：即使 setSupportZoom(false) 没挡住"输入框聚焦自动放大"（不同 WebView 版本
         * 行为不一致），也把缩放拉回页面适配比例。 */
        @Override
        public void onScaleChanged(WebView view, float oldScale, float newScale) {
            float fit = mA.mFitScale;
            if (fit <= 0f || mA.mScaleGuard || newScale <= 0f) return;
            if (Math.abs(newScale - fit) / fit < 0.05f) return;
            mA.mScaleGuard = true;
            try {
                android.webkit.WebSettings st = view.getSettings();
                boolean zoomWas = st.supportZoom();
                st.setSupportZoom(true);          /* zoomBy 在关缩放时可能被忽略 */
                view.zoomBy(fit / newScale);
                st.setSupportZoom(zoomWas);
                Log.i(TAG, "scale guard: " + newScale + " → " + fit);
            } catch (Throwable t) {
                Log.w(TAG, "回正缩放失败: " + t);
            }
            view.postDelayed(new ClearScaleGuard(mA), 300);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            view.evaluateJavascript(SHIM, null);
            view.evaluateJavascript(REQSPY, null);
            /* CDP 网络观测：只建一次；必须离开 UI 线程——同步等 CDP 回包会阻塞
             * Chromium 的 IO/UI 线程，读超时（实测 "Try again"）。 */
            if (sCdp == null) {
                new Thread(() -> {
                    if (sCdp == null) sCdp = AgentCdpClient.startCapture();
                }, "cdp-net").start();
            }
            view.postDelayed(new CaptureFitScale(mA, view), 300);
            /* CDP 设备模拟已停用：deviceScaleFactor=1 只改了 CSS 布局视口，
             * WebView 仍按 density 3 渲染 ⇒ 桌面页被放大 3 倍裁切（知乎实测）。
             * 暂时只保留 viewport 改写 + overview 自适应缩放。 */
            // mA.ensureCdp();
        }

        /** 主文档 viewport 改写：带 width=device-width 的页面也按 1080 CSS 宽渲染。 */
        @Override
        public android.webkit.WebResourceResponse shouldInterceptRequest(
                WebView view, android.webkit.WebResourceRequest req) {
            NetSpy.add(req);
            try {
                if (req == null || !req.isForMainFrame()) return null;
                String method = req.getMethod();
                if (method != null && !"GET".equalsIgnoreCase(method)) return null;
                android.net.Uri u = req.getUrl();
                if (u == null) return null;
                String scheme = u.getScheme();
                if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return null;
                /* 默认主页是随包静态页：直接用 assets 返回，不走网络拦截（否则每次都要
                 * 同步重下一遍，云端慢/不可达时会把首屏卡到 connectTimeout）。 */
                if (mA.homeUrl().equals(u.toString())) {
                    java.io.InputStream ai = null;
                    try {
                        ai = mA.getAssets().open("assistant.html");
                        java.io.ByteArrayOutputStream ab = new java.io.ByteArrayOutputStream();
                        byte[] hb = new byte[8192];
                        int hn;
                        while ((hn = ai.read(hb)) > 0) ab.write(hb, 0, hn);
                        String html = new String(ab.toByteArray(), "UTF-8");
                        return new android.webkit.WebResourceResponse("text/html", "UTF-8",
                                new java.io.ByteArrayInputStream(
                                        forceViewport(html, view).getBytes("UTF-8")));
                    } catch (Throwable ignored) {
                    } finally {
                        if (ai != null) try { ai.close(); } catch (Throwable ignored) { }
                    }
                }

                java.net.HttpURLConnection c =
                        (java.net.HttpURLConnection) new java.net.URL(u.toString()).openConnection();
                c.setConnectTimeout(12000);
                c.setReadTimeout(20000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("Accept-Encoding", "identity");
                if (req.getRequestHeaders() != null) {
                    for (java.util.Map.Entry<String, String> e : req.getRequestHeaders().entrySet()) {
                        String k = e.getKey();
                        if (k == null) continue;
                        if ("Host".equalsIgnoreCase(k) || "Connection".equalsIgnoreCase(k)
                                || "Accept-Encoding".equalsIgnoreCase(k)
                                || "Content-Length".equalsIgnoreCase(k)) continue;
                        try {
                            c.setRequestProperty(k, e.getValue());
                        } catch (Throwable ignored) {
                        }
                    }
                }
                /* Cookie 由全局 CookieHandler 负责注入/回写（见 WebCookieHandler）。 */

                int code = c.getResponseCode();
                String ctype = c.getContentType();
                if (ctype == null || !ctype.toLowerCase().contains("text/html")) {
                    c.disconnect();
                    return null;
                }
                java.io.InputStream in = c.getInputStream();
                String cenc = c.getContentEncoding();
                if (cenc != null && cenc.toLowerCase().contains("gzip")) {
                    in = new java.util.zip.GZIPInputStream(in);
                }
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n, total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > 8 * 1024 * 1024) break;
                    bo.write(buf, 0, n);
                }
                in.close();
                c.disconnect();

                String charset = "UTF-8";
                int ci = ctype.toLowerCase().indexOf("charset=");
                if (ci >= 0) {
                    charset = ctype.substring(ci + 8).trim();
                    int sc = charset.indexOf(';');
                    if (sc > 0) charset = charset.substring(0, sc);
                }
                String body = new String(bo.toByteArray(), charset);
                String rewritten = forceViewport(body, view);
                if (!rewritten.equals(body)) {
                    return new android.webkit.WebResourceResponse("text/html", charset,
                            new java.io.ByteArrayInputStream(rewritten.getBytes(charset)));
                }
                return null;
            } catch (Throwable t) {
                android.util.Log.w("AgentBrowser", "intercept 失败: " + t);
                return null;
            }
        }
    }

    private static final java.util.regex.Pattern VP_TAG = java.util.regex.Pattern.compile(
            "<meta[^>]*name\\s*=\\s*[\"']?viewport[\"']?[^>]*>",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /* 注入的 viewport meta。比例锁死：页面按 1080 CSS 宽排版，再整体缩放到卡片宽度
     * （scale = 视图宽dp / 1080）。initial/maximum 都写死这个值 —— WebView 在页面内输入框
     * 获得焦点时会自作主张放大（实测 0.9556→2.09 的 getScale），只有 maximum-scale 能在
     * 源头夹住它；setSupportZoom(false) 挡不住这个内部行为。 */
    static String viewportTag(WebView v) {
        int wpx = v != null ? v.getWidth() : 0;
        float dens = (v != null && v.getResources() != null)
                ? v.getResources().getDisplayMetrics().density : 3f;
        float sc = (wpx > 0 && dens > 0f) ? (wpx / dens) / 1080f : 0f;
        if (sc > 0.05f && sc < 2f) {
            String sv = String.format(java.util.Locale.US, "%.4f", sc);
            return "<meta name=\"viewport\" content=\"width=1080, initial-scale=" + sv
                    + ", maximum-scale=" + sv + ", user-scalable=no\">";
        }
        return "<meta name=\"viewport\" content=\"width=1080, user-scalable=no\">";
    }

    static String forceViewport(String html, WebView v) {
        if (html == null) return "";
        String tag = viewportTag(v);
        java.util.regex.Matcher m = VP_TAG.matcher(html);
        if (m.find()) return m.replaceFirst(tag);
        int h = html.toLowerCase().indexOf("<head");
        if (h >= 0) {
            int gt = html.indexOf('>', h);
            if (gt > 0) return html.substring(0, gt + 1) + tag + html.substring(gt + 1);
        }
        return html;
    }

    private static final class RunClick implements View.OnClickListener {
        private final AgentBrowserActivity mA;

        RunClick(AgentBrowserActivity a) {
            mA = a;
        }

        @Override
        public void onClick(View v) {
            mA.submit();
        }
    }

    private static final class SlashSend implements SlashMenu.Send {
        private final AgentBrowserActivity a;

        SlashSend(AgentBrowserActivity a) {
            this.a = a;
        }

        @Override
        public void onCommand(String cmd) {
            a.submit();
        }
    }

    private static final class ProbeClick implements View.OnLongClickListener {
        private final AgentBrowserActivity mA;

        ProbeClick(AgentBrowserActivity a) {
            mA = a;
        }

        @Override
        public boolean onLongClick(View v) {
            mA.probe();
            return true;
        }
    }

    @SuppressWarnings("rawtypes")
    private static final class ProbeCb implements android.webkit.ValueCallback {
        private final AgentBrowserActivity mA;

        ProbeCb(AgentBrowserActivity a) {
            mA = a;
        }

        @Override
        public void onReceiveValue(Object value) {
            mA.writeProbe(value instanceof String ? (String) value : String.valueOf(value));
        }
    }

    private static final class AgentWorker implements Runnable {
        private final AgentBrowserActivity mA;
        private final String mCmd;

        AgentWorker(AgentBrowserActivity a, String cmd) {
            mA = a;
            mCmd = cmd;
        }

        @Override
        public void run() {
            String c0 = mCmd == null ? "" : mCmd.trim();
            if (c0.isEmpty()) return;

            /* 人工输入 = 目标描述：交给模型跑 task 循环，由模型决定调什么命令。
             * 目标选择只做"发给谁"：显式选择器指定 → 用之；否则看当前前台虚拟目标。 */
            String mode = mA.mMode;
            boolean autoMode = mode == null || "auto".equals(mode);
            String targetKey = null;
            boolean wantBrowser = false;
            if (!autoMode) {
                if (!"browser".equals(mode)) targetKey = AgentRuntime.resolveTarget(mode);
                else wantBrowser = true;
            } else {
                targetKey = AgentRuntime.foregroundTarget();
                if (targetKey != null && (mA.mFollowKey != null || mA.mPausedUi)) {
                    String routed = mA.llmRoute(c0, targetKey);
                    if ("browser".equals(routed)) {
                        targetKey = null;
                        wantBrowser = true;
                    } else if (routed != null && AgentRuntime.resolveTarget(routed) != null) {
                        targetKey = routed;
                    }
                }
            }

            String cmd;
            if (targetKey != null) {
                final String tk = targetKey;
                mA.mMain.post(new LogLine(mA, "→ 目标: " + targetKey + "（模型执行）"));
                mA.mMain.post(() -> {
                    mA.mFollowKey = tk;
                    mA.applyTargetLabelFromKey(tk);
                });
                cmd = "task --target " + targetKey + " " + c0;
            } else {
                if (wantBrowser) {
                    mA.mMain.post(() -> mA.switchToBrowser());
                    mA.mMain.post(new LogLine(mA, "→ 目标: browser（已切回浏览器）"));
                } else {
                    /* 任务无虚拟目标（浏览器/查询/宿主 skill）：显示保持不变。 */
                    mA.mMain.post(new LogLine(mA, "→ 目标: browser（模型执行；显示保持不变）"));
                }
                cmd = "task " + c0;
            }

            TaskRuntime.setProgress((type, text) -> {
                mA.status("▶ " + type + " " + text);
                /* 模型的中间摘要 + 观测输出进结果区（commit 是动作结果，噪声大，不显示） */
                if ("summary".equals(type) || "abort".equals(type)) {
                    mA.logMd("• " + text);
                }
                /* vopen 后后端已切到虚拟目标：让用户看到"目标变了" */
                if ("handoff".equals(type)) mA.log("⇄ " + text);
            });
            String out;
            try {
                out = BrowserAgent.execOne(mA.mWeb, cmd);
                if (out == null) out = "ERR null";
            } catch (Throwable t) {
                out = "ERR " + t;
            } finally {
                TaskRuntime.setProgress(null);
            }

            final String s = out;
            mA.mMain.post(() -> {
                mA.status("■ 完成");
                if (s != null && s.trim().startsWith("{")) {
                    try {
                        org.json.JSONObject o = new org.json.JSONObject(s);
                        if (o.has("view")) {
                            mA.log(o.optString("render", ""));
                            return;
                        }
                        StringBuilder md = new StringBuilder();
                        md.append("**结果** ").append(o.optString("status", ""));
                        String sum = o.optString("summary", "");
                        if (!sum.isEmpty()) md.append("：").append(sum).append('\n');
                        org.json.JSONArray ts = o.optJSONArray("tasks");
                        if (ts != null && ts.length() > 0) {
                            md.append("\n| # | 动作 | 结果 |\n|---|------|------|\n");
                            for (int i = 0; i < ts.length() && i < 20; i++) {
                                org.json.JSONObject t = ts.optJSONObject(i);
                                if (t == null) continue;
                                md.append("| ").append(i + 1).append(" | ")
                                  .append(t.optString("action", "").replace("|", "\\|"))
                                  .append(" | ").append(t.optString("status", t.optString("result", "")))
                                  .append(" |\n");
                            }
                        }
                        mA.logMd(md.toString());
                    } catch (Throwable ignored) {
                        mA.logMd("```\n" + s + "\n```");
                    }
                } else {
                    mA.logMd(s == null ? "" : s);
                }
            });
        }
    }

    private static final class LogLine implements Runnable {
        private final AgentBrowserActivity mA;
        private final String mMsg;

        LogLine(AgentBrowserActivity a, String msg) {
            mA = a;
            mMsg = msg;
        }

        @Override
        public void run() {
            mA.log(mMsg);
        }
    }

    private static final class TargetClick implements View.OnClickListener {
        private final AgentBrowserActivity mA;

        TargetClick(AgentBrowserActivity a) {
            mA = a;
        }

        @Override
        public void onClick(View v) {
            mA.showTargetPicker();
        }
    }

    private static final class LogResult implements Runnable {
        private final AgentBrowserActivity mA;
        private final String mMsg;

        LogResult(AgentBrowserActivity a, String msg) {
            mA = a;
            mMsg = msg;
        }

        @Override
        public void run() {
            mA.log("< " + (mMsg.length() > 2000 ? mMsg.substring(0, 2000) + "…" : mMsg));
        }
    }

    private static final class CdpWorker implements Runnable {
        private final AgentBrowserActivity mA;
        private final int mW;
        private final int mH;

        CdpWorker(AgentBrowserActivity a, int w, int h) {
            mA = a;
            mW = w;
            mH = h;
        }

        @Override
        public void run() {
            AgentCdpClient c = AgentCdpClient.apply(WIN_UA, "Win32", mW, mH, 1920, 1080);
            mA.mMain.post(new CdpResult(mA, c));
        }
    }

    private static final class CdpResult implements Runnable {
        private final AgentBrowserActivity mA;
        private final AgentCdpClient mC;

        CdpResult(AgentBrowserActivity a, AgentCdpClient c) {
            mA = a;
            mC = c;
        }

        @Override
        public void run() {
            mA.onCdpResult(mC);
        }
    }

    private static final class ScrollBottom implements Runnable {
        private final AgentBrowserActivity mA;

        ScrollBottom(AgentBrowserActivity a) {
            mA = a;
        }

        @Override
        public void run() {
            mA.mLogScroll.fullScroll(View.FOCUS_DOWN);
        }
    }

    private static final class CaptureFitScale implements Runnable {
        private final AgentBrowserActivity mA;
        private final WebView mWv;

        CaptureFitScale(AgentBrowserActivity a, WebView wv) {
            mA = a;
            mWv = wv;
        }

        @Override
        public void run() {
            try {
                float s = mWv.getScale();
                if (s > 0f) mA.mFitScale = s;
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class ClearScaleGuard implements Runnable {
        private final AgentBrowserActivity mA;

        ClearScaleGuard(AgentBrowserActivity a) {
            mA = a;
        }

        @Override
        public void run() {
            mA.mScaleGuard = false;
        }
    }
}

package com.vdesk;
import org.json.JSONObject;

import com.sanbuff.virtual.fingerprint.DeviceProfileStore;

import com.sanbuff.virtual.capture.AgentCdpClient;

import com.sanbuff.virtual.capture.NetSpy;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.media.projection.MediaProjectionManager;

import com.sanbuff.virtual.display.PrivateDisplay;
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
import android.graphics.SurfaceTexture;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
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
import com.sanbuff.ai.agent.AgentKb;
import com.sanbuff.ai.agent.AgentLlm;
import com.sanbuff.ai.agent.AgentRoutes;
import com.sanbuff.ai.agent.TaskRuntime;
import com.sanbuff.ai.agent.AgentRuntime;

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
public class AgentBrowserActivity extends Activity {
    private static final String TAG = "AgentBrowser";
    private static final String HOME = "https://example.com";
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

    private static final int REQ_PROJ = 1002;
    private static final int REQ_MODEL_CFG = 1003;
    private static final int MENU_OVERLAY = 1;
    private static final int MENU_PC = 2;
    private static final int MENU_DEBUG = 3;
    private static final int MENU_RENTAL = 4;

    /* 录屏授权后的模型 Key 闸门：缺配置或 Key 校验失败时跳模型配置页。 */
    private boolean mKeyChecking;
    private boolean mKeyGateOpened;

    private WebView mWeb;
    private EditText mInput;
    private SlashMenu mSlashMenu;
    private TextView mLog;
    private TextView mStatus;      /* 单行执行状态（横向滚动） */
    private final StringBuilder mLogText = new StringBuilder();
    private TextView mTarget;
    private ScrollView mLogScroll;
    private FrameLayout mTop;
    private TextureView mEmbed;
    private Surface mEmbedSurface;
    private int mTopBrowserH;
    private volatile float mFitScale;      /* 页面适配后的缩放（onPageFinished 记） */
    private volatile boolean mScaleGuard;  /* 正在回正缩放，避免 onScaleChanged 递归 */
    private volatile boolean mEmbedShown;
    private boolean mConsentAsked;
    private String mPendingSay;
    /* 未配置模型 Key 时暂存的指令，配置完成后自动继续。 */
    private String mPendingCommand;
    private java.util.concurrent.CountDownLatch mEmbedLatch;
    private String mPendingEmbedProfile;
    private boolean mNoEmbed;   /* 调试：不切虚拟屏（抓包调试用），vopen 走普通启动 */   /* vopen 前的切屏请求：显示就绪后 countDown */
    private int mEmbedDw, mEmbedDh, mEmbedDpi;
    private String mEmbedProfile;
    private SurfaceTexture mOffSt;      /* 离屏 Surface：先建 VirtualDisplay，等目标起来再换到可见 Texture */
    private Surface mOffSurface;
    private AppInfo mPendingApp;
    private String mPendingProfile;
    /** 执行目标：auto / browser / 虚拟目标 key（pkg#profile）。 */
    private volatile String mMode = "auto";
    /** 当前嵌入显示的目标 key（pkg#profile）；null = 浏览器画面。
     *  目标在虚拟显示屏上没有窗口焦点（focus=0），路由不能只看前台，要以这里为准。 */
    private volatile String mDisplayKey;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat mTime = new SimpleDateFormat("HH:mm:ss", Locale.US);
    private volatile AgentCdpClient mCdp;
    private volatile boolean mCdpApplying;
    private volatile int mCdpFails;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        /* 网关惰性启动：AI 页是它的主要使用方。 */
        VDeskApp.ensureAgent();
        mMode = getSharedPreferences("vdesk", MODE_PRIVATE)
                .getString("agent_target_mode", "auto");

        int pad = dp(8);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0E1217);
        root.setPadding(pad, pad, pad, pad);

        /* CDP 设备模拟暂不启用，调试端点也先不开（见 PageClient.onPageFinished）。 */
        WebView.setWebContentsDebuggingEnabled(true);

        /* ---- 顶部：16:9 横向浏览器（白底圆角卡片） ---- */
        mTop = new FrameLayout(this);
        GradientDrawable cbg = new GradientDrawable();
        cbg.setColor(0xFF151B23);   /* 与下方日志卡片同色（用户 2026-11-27） */
        cbg.setCornerRadius(dp(10));
        mTop.setBackground(cbg);
        mTop.setClipToOutline(true);
        mTop.setOutlineProvider(new RoundOutline(dp(10)));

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

        /* 虚拟目标嵌入视图：TextureView（会缩放），默认隐藏，需要时在顶部区域居中显示。 */
        mEmbed = new TextureView(this);
        mEmbed.setVisibility(View.GONE);
        mTop.addView(mEmbed, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));
        mEmbed.setSurfaceTextureListener(new EmbedTextureListener(this));

        int w = getResources().getDisplayMetrics().widthPixels - pad * 2;
        mTopBrowserH = w * 9 / 16;
        root.addView(mTop, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mTopBrowserH));

        /* ---- 中间：AI 执行日志卡片 ---- */
        LinearLayout logCard = new LinearLayout(this);
        logCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable lbg = new GradientDrawable();
        lbg.setColor(0xFF151B23);
        lbg.setCornerRadius(dp(10));
        logCard.setBackground(lbg);
        logCard.setPadding(dp(10), dp(8), dp(10), dp(8));

        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView head = new TextView(this);
        head.setText("AI 执行");
        head.setTextColor(0xFF6FA8FF);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        head.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        headRow.addView(head, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mTarget = new TextView(this);
        mTarget.setText(targetLabel());
        mTarget.setTextColor(0xFF9FB4CC);
        mTarget.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        mTarget.setPadding(dp(8), dp(2), dp(4), dp(2));
        mTarget.setOnClickListener(new TargetClick(this));
        headRow.addView(mTarget);

        logCard.addView(headRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mStatus = new TextView(this);
        mStatus.setTextColor(0xFF8FB6E0);
        mStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        mStatus.setTypeface(android.graphics.Typeface.MONOSPACE);
        mStatus.setSingleLine(true);
        mStatus.setEllipsize(android.text.TextUtils.TruncateAt.MARQUEE);
        mStatus.setMarqueeRepeatLimit(-1);
        mStatus.setHorizontallyScrolling(true);
        mStatus.setSelected(true);          /* marquee 需要 selected */
        mStatus.setPadding(0, dp(2), 0, dp(2));
        logCard.addView(mStatus, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mLogScroll = new ScrollView(this);
        mLog = new TextView(this);
        mLog.setTextColor(0xFFC9D4E0);
        mLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        mLog.setTypeface(android.graphics.Typeface.MONOSPACE);
        mLog.setPadding(0, dp(4), 0, 0);
        mLog.setMovementMethod(new ScrollingMovementMethod());
        mLogScroll.addView(mLog, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        logCard.addView(mLogScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        logLp.topMargin = dp(8);
        root.addView(logCard, logLp);

        /* ---- 底部：输入 + 执行 + 浮窗（圆角卡片） ---- */
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bbg = new GradientDrawable();
        bbg.setColor(0xFF1A212A);
        bbg.setCornerRadius(dp(10));
        bar.setBackground(bbg);
        bar.setPadding(dp(8), dp(4), dp(8), dp(4));

        mInput = new EditText(this);
        mInput.setSingleLine(true);
        mInput.setHint("网址 或 AI 指令");
        mInput.setHintTextColor(0xFF8A94A6);
        mInput.setTextColor(0xFFE6EDF5);
        mInput.setBackground(null);
        mInput.setInputType(InputType.TYPE_CLASS_TEXT);
        mInput.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
        mInput.setPadding(dp(6), dp(6), dp(6), dp(6));
        mInput.setOnLongClickListener(new ProbeClick(this));
        mSlashMenu = new SlashMenu(this, mInput, new SlashSend(this));
        mInput.addTextChangedListener(new SlashMenu.Watcher(mSlashMenu));
        bar.addView(mInput, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        /* 执行 = 提交图标；三点 = 模式与浮窗子菜单。 */
        android.widget.ImageButton run = new android.widget.ImageButton(this);
        run.setImageResource(R.drawable.ic_send);
        run.setBackground(null);
        run.setContentDescription("执行");
        run.setPadding(dp(10), dp(10), dp(10), dp(10));
        run.setOnClickListener(new RunClick(this));
        bar.addView(run, new LinearLayout.LayoutParams(dp(44), dp(44)));

        android.widget.ImageButton menu = new android.widget.ImageButton(this);
        menu.setImageResource(R.drawable.ic_more_vert);
        menu.setBackground(null);
        menu.setContentDescription("菜单");
        menu.setPadding(dp(10), dp(10), dp(10), dp(10));
        menu.setOnClickListener(new MenuClick(this));
        bar.addView(menu, new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.topMargin = dp(8);
        root.addView(bar, barLp);

        setContentView(root);
        /* 先开 CDP 网络观测，再发起导航（后端线程，别卡 UI） */
        new Thread(() -> {
            if (sCdp == null) sCdp = AgentCdpClient.startCapture();
        }, "cdp-net").start();

        EmbedLauncher.bindActivity(this);
        handleDebugExtras(getIntent());

        String devUrl = null;
        try { devUrl = getIntent() == null ? null : getIntent().getStringExtra("url"); } catch (Throwable ignored) { }
        mWeb.loadUrl(devUrl != null && !devUrl.isEmpty() ? devUrl : HOME);
        log("浏览器已启动（Windows 桌面伪装）");

        /* 进入 AI 助手页自动请求一次录屏授权（虚拟显示用；已授权时系统直接回结果）。
         * 抓包调试（noembed）不需要虚拟屏 ⇒ 不弹。 */
        if (!mNoEmbed) {
            mMain.postDelayed(new ConsentTask(this), 500);
        }
    }

    /** 调试入口（免手输）：exec / embed / say（仅 debuggable）。onCreate 与 onNewIntent 都调。 */
    private void handleDebugExtras(Intent it) {
        /* 调试入口（免手输）：
         *   --es exec "vopen <包名> [设备]"   直接走 AgentHub 执行并在日志里回结果，随后尝试切嵌入显示；
         *   --es embed <包名> [--es embed_profile pN]  直接切嵌入式显示。 */
        try {
            boolean dbg = (getApplicationInfo().flags
                    & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            final String dbgExec = dbg && it != null
                    ? it.getStringExtra("exec") : null;
            final String dbgEmbed = dbg && it != null
                    ? it.getStringExtra("embed") : null;
            final String dbgProf = dbg && it != null
                    ? it.getStringExtra("embed_profile") : null;
            final String dbgSay = dbg && it != null
                    ? it.getStringExtra("say") : null;
            if (dbg && it != null) {
                mNoEmbed = it.getBooleanExtra("noembed", false);
                if (mNoEmbed) log("调试：noembed=1（抓包调试，不切虚拟屏）");
            }
            if (dbgEmbed != null && !dbgEmbed.isEmpty()) {
                AppInfo app = findAppByPackage(dbgEmbed);
                log("debug embed: " + dbgEmbed + " app=" + (app != null));
                if (app != null) showEmbedded(app, dbgProf == null || dbgProf.isEmpty()
                        ? DeviceProfileStore.activeId() : dbgProf);
            }
            if (dbgSay != null && !dbgSay.isEmpty()) {
                /* 调试：把文本当作用户输入提交，走完整模型链路（等价手输 + 点提交）。
                 * 没有录屏授权时先挂起 —— 授权对话框会盖住页面，抢跑会打断嵌入。 */
                log("debug say: " + dbgSay);
                if (ProjectionHolder.hasProjection() || mNoEmbed) {
                    /* noembed（抓包调试）不需要录屏授权：直接提交。 */
                    mWeb.postDelayed(() -> { mInput.setText(dbgSay); submit(); }, 1500);
                } else {
                    mPendingSay = dbgSay;
                    mWeb.postDelayed(this::ensureProjection, 800);
                }
            }
            if (dbgExec != null && !dbgExec.isEmpty()) {
                log("debug exec: " + dbgExec);
                new Thread(() -> {
                    String r;
                    try { r = AgentRuntime.exec(dbgExec); }
                    catch (Throwable t) { r = "ERR " + t; }
                    final String rr = r;
                    mMain.post(() -> log("debug result: " + rr));
                    if (dbgExec.startsWith("vopen ")) {
                        String rest = dbgExec.substring(6).trim();
                        int sp = rest.indexOf(' ');
                        String pkg = sp > 0 ? rest.substring(0, sp) : rest;
                        String prof = sp > 0 ? rest.substring(sp + 1).trim() : "";
                        if (prof.isEmpty()) prof = DeviceProfileStore.activeId();
                        final String fp = prof;
                        AppInfo app = findAppByPackage(pkg);
                        if (app != null) {
                            mMain.post(() -> mWeb.postDelayed(
                                    new ShowEmbeddedTask(this, app, fp), 1500));
                        }
                    }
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
    protected void onResume() {
        super.onResume();
        /* AI 控制台在前台：不需要后台保活。 */
        CloudLinkService.setConsoleVisible(this, true);
        RentalOverlayService.sync(this);
    }

    @Override
    protected void onPause() {
        super.onPause();
        EmbedLauncher.setActiveDisplay(-1);   /* 不在前台就不再往虚拟显示上拉新目标 */
        /* 离开 AI 控制台：VIP 需要保活（此刻仍在可见态，允许启动 FGS）。 */
        CloudLinkService.setConsoleVisible(this, false);
    }

    @Override
    protected void onDestroy() {
        if (sWeb == mWeb) sWeb = null;
        EmbedLauncher.setActiveDisplay(-1);
        EmbedLauncher.bindActivity(null);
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
        if (requestCode != REQ_PROJ) return;
        if (resultCode != RESULT_OK || data == null) {
            mConsentAsked = false;   /* 被取消/拒绝：允许下次再请求（原先会永久卡住） */
            log("未授权录屏：虚拟应用无法嵌入显示");
            return;
        }
        try {
            MediaProjectionManager mpm = (MediaProjectionManager)
                    getSystemService(MEDIA_PROJECTION_SERVICE);
            ProjectionHolder.setProjection(mpm.getMediaProjection(resultCode, data));
            log("录屏授权完成（之后复用，不再弹窗）");
        } catch (Throwable t) {
            log("getMediaProjection 失败: " + t);
            return;
        }
        if (mPendingApp != null) {
            log("继续显示 " + mPendingApp.label);
            showEmbedded(mPendingApp, mPendingProfile);
        }
        if (mPendingSay != null) {
            final String s = mPendingSay;
            mPendingSay = null;
            log("授权完成，提交: " + s);
            mWeb.postDelayed(() -> { mInput.setText(s); submit(); }, 800);
        }
    }

    /** 进入 AI 页时申请一次录屏授权（已有授权跳过）。 */
    /** 授权就绪后调用：有投影就进入虚拟显示模式，否则请求授权。 */
    void ensureEmbedReady() {
        /* 有私有屏就不该提前要录屏授权；私有屏/兜底投影都留到 vopen 前再决定。 */
        if (WorkbenchMode.isPc() || ProjectionHolder.hasProjection()) return;
        log("等待 vopen 时再建虚拟屏（优先私有屏，免授权）");
    }

    /** vopen 前的切屏请求：enterEmbedMode 挂好显示后由 attachEmbedSurface countDown。 */
    void beginEmbedRequest(java.util.concurrent.CountDownLatch latch, String profile) {
        mEmbedLatch = latch;
        mPendingEmbedProfile = profile;
    }

    /** 切到“虚拟显示模式”：上方 embed 面板可见并挂好 VirtualDisplay。
     *  先做这一步，vopen 会把目标**直接启动到这个 display**（不再真机全屏后二次嵌入）。 */
    void enterEmbedMode() { enterEmbedMode(null); }

    /** profile 非空 = 按该设备档案的窗口尺寸/dpi 建（或 resize）虚拟显示；空 = 当前生效设备。 */
    void enterEmbedMode(String profile) {
        if (WorkbenchMode.isPc()) {
            log("PC 工作台运行中，暂不进入手机虚拟屏");
            return;
        }
        String prof = (profile == null || profile.isEmpty())
                ? DeviceProfileStore.activeId() : profile;
        int dw, dh, pdpi;
        int[] pm = AgentRuntime.profileMetrics(prof);
        if (pm[0] > 0 && pm[1] > 0 && pm[2] > 0) {
            dw = pm[0]; dh = pm[1]; pdpi = pm[2];
        } else {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            getWindowManager().getDefaultDisplay().getRealMetrics(dm);
            dw = dm.widthPixels; dh = dm.heightPixels; pdpi = dm.densityDpi;
        }
        if (!ProjectionHolder.hasProjection() && !tryPrivateDisplay(dw, dh, pdpi)) {
            mConsentAsked = false;
            log("进入虚拟显示模式：请求录屏授权…");
            ensureProjection();
            return;
        }
        mEmbedDw = dw; mEmbedDh = dh; mEmbedDpi = pdpi;
        mEmbedProfile = prof;
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int topH = (int) (screenH * 0.55f);
        int vw = (int) (screenW * 0.5f);
        int vh = (int) (vw * (float) dh / (float) dw);
        if (vh > topH) { vh = topH; vw = (int) (vh * (float) dw / (float) dh); }
        if (mTop != null && mTop.getLayoutParams() != null) {
            mTop.getLayoutParams().height = topH;
            mTop.setLayoutParams(mTop.getLayoutParams());
        }
        FrameLayout.LayoutParams ep = (FrameLayout.LayoutParams) mEmbed.getLayoutParams();
        ep.width = vw; ep.height = vh; ep.gravity = Gravity.CENTER;
        mEmbed.setLayoutParams(ep);
        /* 关键：**先不显示面板**。用离屏 Surface 把 VirtualDisplay 建好（拿到 displayId 给
         * vopen 用），等目标真正启动后再显示面板并切到可见 Surface —— 否则会先闪一下当前屏。 */
        ensureOffscreenSurface(dw, dh);
        if (mOffSurface != null && mOffSurface.isValid()) {
            String r = ProjectionHolder.attach(mOffSurface, dw, dh, pdpi);
            int id = ProjectionHolder.displayId();
            if (id > 0) {
                EmbedLauncher.setActiveDisplay(id);
                if (mEmbedLatch != null) { mEmbedLatch.countDown(); mEmbedLatch = null; }
                log("虚拟显示就绪 display " + id + "（目标启动后再显示）");
            } else {
                log("虚拟显示: " + r);
            }
        } else {
            log("离屏 Surface 创建失败");
        }
    }

    /** 先试 SDK 私有屏（同 UID 目标可挂载，不需要 MediaProjection）；失败由调用方走投影。 */
    private boolean tryPrivateDisplay(int dw, int dh, int dpi) {
        try {
            ensureOffscreenSurface(dw, dh);
            if (mOffSurface == null || !mOffSurface.isValid()) {
                throw new IllegalStateException("离屏 Surface 无效");
            }
            DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            PrivateDisplay pd = PrivateDisplay.create(dm, "vdesk-embed-private",
                    dw, dh, dpi, mOffSurface);
            ProjectionHolder.setExternalDisplay(pd.raw());
            log("私有虚拟屏 display=" + pd.displayId() + "（免投影授权）");
            return true;
        } catch (Throwable t) {
            log("私有虚拟屏失败，回退 MediaProjection: " + t);
            return false;
        }
    }

    private void ensureOffscreenSurface(int dw, int dh) {
        try {
            if (mOffSt == null) mOffSt = new SurfaceTexture(0);
            mOffSt.setDefaultBufferSize(dw, dh);
            if (mOffSurface == null) mOffSurface = new Surface(mOffSt);
        } catch (Throwable t) {
            log("离屏 Surface: " + t);
        }
    }

    /** 目标已启动：显示面板并把 VirtualDisplay 换到可见 Texture（此时画面已是目标，不再闪当前屏）。 */
    void revealEmbedPane() { revealEmbedPane(null, null, null); }

    void revealEmbedPane(String pkg, String label, String profile) {
        if (mEmbed == null) return;
        String prof = profile != null && !profile.isEmpty() ? profile : mEmbedProfile;
        if (pkg != null && !pkg.isEmpty()) mDisplayKey = pkg + "#" + (prof == null ? "" : prof);
        setDisplayLabel(label != null && !label.isEmpty() ? label : "虚拟应用", prof);
        mEmbed.setVisibility(View.VISIBLE);
        mEmbed.postDelayed(this::attachEmbedSurface, 120);
    }

    /** 顶部“目标”标签跟着实际显示切换（null = 浏览器）。 */
    boolean isEmbedShown() { return mEmbedShown; }
    boolean noEmbed() { return mNoEmbed; }

    /** 当前嵌入显示的目标 key（pkg#profile）；没在显示虚拟屏时返回 null。 */
    String displayTargetKey() { return mEmbedShown ? mDisplayKey : null; }

    void setDisplayLabel(String label, String profile) {
        if (mTarget == null) return;
        mTarget.setText((label == null || label.isEmpty())
                ? "目标: 浏览器 ▾"
                : "目标: " + label + (profile != null && !profile.isEmpty() ? " · " + profile : "") + " ▾");
    }

    /** 切换显示到某个虚拟目标（不闪屏）：切虚拟显示模式 → 目标启动到该 display → 露出面板。 */
    void showEmbedTarget(AppInfo app, String profile) {
        if (app == null) return;
        if (!ProjectionHolder.hasProjection()) {
            mConsentAsked = false;
            log("显示 " + app.label + " 需要录屏授权，正在请求…");
            ensureProjection();
            return;
        }
        enterEmbedMode(profile);
        int disp = ProjectionHolder.displayId();
        if (disp <= 0) { log("虚拟显示不可用"); return; }
        EmbedLauncher.setActiveDisplay(disp);
        String stub = EmbedLauncher.launch(this, app, profile, disp);
        log("切换显示 " + app.label + "（" + profile + "，display " + disp + "）");
        revealEmbedPane(app.packageName, app.label, profile);
    }

    /** 退出嵌入：恢复浏览器视图，并停止向隐藏的 Surface 投帧。 */
    void exitEmbedMode() {
        mPendingApp = null;
        mEmbedShown = false;
        mDisplayKey = null;
        EmbedLauncher.setActiveDisplay(-1);
        try { ProjectionHolder.detachSurface(); } catch (Throwable ignored) { }
        if (mEmbed != null) mEmbed.setVisibility(View.GONE);
        if (mWeb != null) mWeb.setVisibility(View.VISIBLE);
        if (mTop != null && mTop.getLayoutParams() != null) {
            mTop.getLayoutParams().height = mTopBrowserH;
            mTop.setLayoutParams(mTop.getLayoutParams());
        }
        setDisplayLabel(null, null);
        log("已返回浏览器");
    }

    /** 把当前 Texture 接到 VirtualDisplay，并把 displayId 交给 EmbedLauncher（vopen 用）。 */
    void attachEmbedSurface() {
        if (!ProjectionHolder.hasProjection() || mEmbed == null) return;
        SurfaceTexture st = mEmbed.getSurfaceTexture();
        if (st == null) return;             /* 等 SurfaceTextureListener 回调再试 */
        if (mEmbedDw > 0 && mEmbedDh > 0) st.setDefaultBufferSize(mEmbedDw, mEmbedDh);
        if (mEmbedSurface == null) mEmbedSurface = new Surface(st);
        String r = ProjectionHolder.attach(mEmbedSurface, mEmbedDw, mEmbedDh, mEmbedDpi);
        int id = ProjectionHolder.displayId();
        if (id > 0) {
            EmbedLauncher.setActiveDisplay(id);
            if (mEmbedLatch != null) { mEmbedLatch.countDown(); mEmbedLatch = null; }
            /* 可见 Texture 已切到该显示：这时才把网页藏掉、露出虚拟屏 */
            mWeb.setVisibility(View.GONE);
                mEmbedShown = true;
            log("已显示虚拟屏 display " + id);
        } else {
            log("虚拟显示: " + r);
        }
    }

    /** 录屏授权后检查模型配置：缺字段或 Key 验证失败 → 打开模型配置页。
     *  allowOpen=false 时只复核、不再自动跳转（避免用户从配置页返回后死循环）。 */
    void checkModelKey(boolean allowOpen) {
        if (mKeyChecking) return;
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
        if (!LlmConfig.complete(cfg)) {
            log("模型 Key 仍未配置，指令已暂存");
            return;
        }
        String cmd = mPendingCommand;
        mPendingCommand = null;
        log("模型配置完成，继续执行暂存指令");
        if (mInput != null) mInput.setText(cmd);
        submit();
    }

    void ensureProjection() {
        if (WorkbenchMode.isPc()) {
            log("PC 工作台运行中：手机虚拟屏链路已释放");
            return;
        }
        try {
            Intent svc = new Intent(this, ProjectionService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } catch (Throwable ignored) {
        }
        if (ProjectionHolder.hasProjection() || mConsentAsked) return;
        mConsentAsked = true;
        MediaProjectionManager mpm = (MediaProjectionManager)
                getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            log("没有 MediaProjectionManager");
            return;
        }
        try {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ);
        } catch (Throwable t) {
            log("请求录屏授权失败: " + t);
        }
    }

    /** 顶部切回内置浏览器。 */
    void showBrowser() {
        mEmbedShown = false;
        mDisplayKey = null;
        setDisplayLabel(null, null);
        if (mEmbed != null) mEmbed.setVisibility(View.GONE);
        ProjectionHolder.detachSurface();
        if (mEmbedSurface != null) {
            mEmbedSurface.release();
            mEmbedSurface = null;
        }
        if (mTop != null && mTop.getLayoutParams() != null) {
            mTop.getLayoutParams().height = mTopBrowserH;
            mTop.setLayoutParams(mTop.getLayoutParams());
        }
        if (mWeb != null) mWeb.setVisibility(View.VISIBLE);
    }

    /** 顶部居中显示某个虚拟应用（必要时先申请授权）。 */
    void showEmbedded(AppInfo app, String profile) {
        if (app == null) return;
        mPendingApp = app;
        mPendingProfile = profile;
        if (!ProjectionHolder.hasProjection()) {
            mConsentAsked = false;   /* 上次没拿到授权：重新请求 */
            log("需要录屏授权才能显示 " + app.label + "，正在请求…");
            ensureProjection();
            return;
        }
        /* 显示尺寸按目标真正的配置：pN 用档案窗口尺寸/dpi；p0 用真机显示。
         * 否则窗口被档案强制、显示却是 SurfaceView 尺寸 ⇒ 窗口被裁切（Momo 明显）。 */
        int dw, dh, pdpi;
        int[] pm = AgentRuntime.profileMetrics(profile);
        if (pm[0] > 0 && pm[1] > 0 && pm[2] > 0) {
            dw = pm[0];
            dh = pm[1];
            pdpi = pm[2];
        } else {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            getWindowManager().getDefaultDisplay().getRealMetrics(dm);
            dw = dm.widthPixels;
            dh = dm.heightPixels;
            pdpi = dm.densityDpi;
        }
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int topH = (int) (screenH * 0.55f);
        /* 显示内容保持目标完整分辨率，视图按屏幕宽度的一半缩放展示。 */
        int vw = (int) (screenW * 0.5f);
        int vh = (int) (vw * (float) dh / (float) dw);
        if (vh > topH) {
            vh = topH;
            vw = (int) (vh * (float) dw / (float) dh);
        }
        mEmbedDw = dw;
        mEmbedDh = dh;
        mEmbedDpi = pdpi;
        if (mTop.getLayoutParams() != null) {
            mTop.getLayoutParams().height = topH;
            mTop.setLayoutParams(mTop.getLayoutParams());
        }
        FrameLayout.LayoutParams ep = (FrameLayout.LayoutParams) mEmbed.getLayoutParams();
        ep.width = vw;
        ep.height = vh;
        ep.gravity = Gravity.CENTER;
        mEmbed.setLayoutParams(ep);
        mWeb.setVisibility(View.GONE);
        mEmbed.setVisibility(View.VISIBLE);
        mEmbedShown = true;
        mDisplayKey = app.packageName + "#" + (profile == null ? "" : profile);
        mEmbed.post(new StartEmbedTask(this, app, profile, dw, dh, pdpi));
        /* vopen 会把目标按普通 StubActivity 起在**真机显示屏**上并盖住本页；
         * 切到嵌入式显示后把本页重新提到前台，否则用户看到的是全屏目标而非嵌画面。 */
        try {
            Intent back = new Intent(this, AgentBrowserActivity.class);
            back.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(back);
        } catch (Throwable ignored) {
        }
    }

    /** 主线程：把 Surface 接到虚拟显示并在其上拉起目标。 */
    void startEmbedNow(AppInfo app, String profile, int dw, int dh, int dpi) {
        if (!ProjectionHolder.hasProjection()) {
            log("没有录屏授权");
            return;
        }
        SurfaceTexture st = mEmbed != null ? mEmbed.getSurfaceTexture() : null;
        if (st == null) {
            log("Texture 未就绪");
            return;
        }
        if (dw > 0 && dh > 0) st.setDefaultBufferSize(dw, dh);
        if (mEmbedSurface == null) mEmbedSurface = new Surface(st);
        if (dw <= 0 || dh <= 0 || dpi <= 0) {
            log("显示尺寸无效: " + dw + "x" + dh + "@" + dpi);
            return;
        }
        String r = ProjectionHolder.attach(mEmbedSurface, dw, dh, dpi);
        if (!"ok".equals(r)) {
            log("虚拟显示: " + r);
            return;
        }
        int displayId = ProjectionHolder.displayId();
        EmbedLauncher.setActiveDisplay(displayId);
        String stub = EmbedLauncher.launch(this, app, profile, displayId);
        /* 目标页在真机任务的栈顶，会盖住本页：等它起来后把本页拉回前台。 */
        mMain.postDelayed(new BringFrontTask(this), 400);
        log("已显示 " + app.label + "（display " + displayId + "，" + dw + "x" + dh
                + "@" + dpi + "，" + stub + "）");
    }

    /** Texture 重新可用：只换 Surface，不改显示尺寸。 */
    void reattachSurface() {
        if (!ProjectionHolder.hasProjection()) return;
        SurfaceTexture st = mEmbed != null ? mEmbed.getSurfaceTexture() : null;
        if (st == null) return;
        if (mEmbedDw > 0 && mEmbedDh > 0) st.setDefaultBufferSize(mEmbedDw, mEmbedDh);
        if (mEmbedSurface == null) mEmbedSurface = new Surface(st);
        ProjectionHolder.setSurface(mEmbedSurface);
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
        com.sanbuff.ai.agent.WorkbenchBus.emit("chat", text);
        mInput.setText("");
        if (text.startsWith("/")) {
            if (mSlashMenu != null) mSlashMenu.dismiss();
            if ("/取消".equals(text) || "取消".equals(text)) {
                int n = com.sanbuff.ai.platform.AgentHostBridge.cancelRunning();
                log("已取消 " + n + " 个指令");
            } else if ("/进度".equals(text) || "进度".equals(text)) {
                log("进度: " + com.sanbuff.ai.platform.AgentHostBridge.lastProgressText());
            } else if ("/帮助".equals(text)) {
                log("斜杠命令: /取消 中止任务；/进度 查看进度；/帮助 本条说明");
            } else {
                log("未知斜杠命令: " + text);
            }
            return;
        }

        /* 人工输入一律交给模型：不做 URL/站点名/命令前缀的规则直判。
         * 模型自己决定调 goto/vopen/cap/… 等命令（工具调用）。
         * 模型 Key 在首次真正提交时才检查，避免一进页面就被打断。 */
        JSONObject cfg = LlmConfig.read(this);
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
        String m = mMode == null ? "auto" : mMode;
        if ("auto".equals(m)) return "目标: 自动 ▾";
        if ("browser".equals(m)) return "目标: 浏览器 ▾";
        return "目标: " + m + " ▾";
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
        if (isUrl(cmd) || AgentKb.resolveSite(cmd) != null) {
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
                || head.equals("templatedel")) {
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

    /** 路由到浏览器时，是否真的要把顶部切回 WebView。
     *  规则：只有“页面交互命令”才切；控制/查询类命令在嵌入中保持画面。
     *  带 `--target <虚拟目标>` 的一律不切。 */
    private boolean shouldShowBrowser(String cmd) {
        if (cmdTargetsVirtual(cmd)) return false;
        String head = cmd == null ? "" : cmd.trim().split("\\s+")[0];
        boolean pageCmd = head.equals("goto") || head.equals("navigate")
                || head.equals("clicktext") || head.equals("click") || head.equals("type")
                || head.equals("js") || head.equals("probe") || head.equals("page")
                || head.equals("waitfor") || head.equals("text") || head.equals("scroll")
                || head.equals("scrollinto") || head.equals("back") || head.equals("fp")
                || head.equals("waitidle");
        if (pageCmd) return true;
        /* task/plan/step 没有 --target 时默认是浏览器任务：嵌入中就保持画面 */
        return !mEmbedShown;
    }

    /** 命令是否通过 `--target <虚拟目标>` 指定了虚拟后端。 */
    private boolean cmdTargetsVirtual(String cmd) {
        if (cmd == null) return false;
        int tp = cmd.indexOf("--target ");
        if (tp < 0) return false;
        String rest = cmd.substring(tp + 9).trim();
        if (rest.isEmpty()) return false;
        String tok = rest.split("\\s+")[0];
        if (tok.isEmpty() || "browser".equalsIgnoreCase(tok)) return false;
        return AgentRuntime.resolveTarget(tok) != null;
    }

    /** 只能在内置浏览器执行的命令（前台虚拟应用规则不适用）。 */
    private static boolean browserExclusive(String cmd) {
        if (isUrl(cmd) || AgentKb.resolveSite(cmd) != null) return true;
        String head = cmd.split(" ")[0];
        return head.equals("goto") || head.equals("navigate") || head.equals("clicktext")
                || head.equals("type") || head.equals("click") || head.equals("waitfor")
                || head.equals("text") || head.equals("task") || head.equals("taskresume")
                || head.equals("tasklist") || head.equals("taskcancel")
                || head.equals("taskget") || head.equals("taskdel") || head.equals("taskevents")
                || head.equals("step") || head.equals("fp") || head.equals("waitidle")
                || head.equals("vprobe") || head.equals("vfp") || head.equals("vshot")
                || head.equals("vshotpx")
                || head.equals("plan") || head.equals("plansave");
    }

    private String llmRoute(String cmd, String last) {
        try {
            String bs = BrowserAgent.evalJs(mWeb, "[location.href,document.title]", 3000);
            String user = "指令: " + cmd
                    + "\n内置浏览器: " + AgentLlm.trim(bs, 300)
                    + "\n虚拟目标: " + AgentRuntime.targetsJson()
                    + "\n最近使用: " + last
                    + "\n当前虚拟显示: " + (mDisplayKey == null ? "(无)" : mDisplayKey)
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
        com.sanbuff.ai.agent.WorkbenchBus.emit("log", line);
        if (mLog == null) return;
        String s = "[" + mTime.format(new Date()) + "] " + line;
        /* logcat 镜像：长任务后界面日志太长，a11y 读不出来（工具侧复盘只能看这里）。 */
        Log.i(TAG, s);
        mLogText.append(s).append('\n');
        mLog.append(s + "\n");
        mLogScroll.post(new ScrollBottom(this));
    }

    /** 三点按钮子菜单：浮窗、工作台模式、远程调试、出租。 */
    void showMenu(View anchor) {
        android.widget.PopupMenu pm =
                new android.widget.PopupMenu(this, anchor);
        android.view.Menu m = pm.getMenu();
        m.add(0, MENU_OVERLAY, 0,
                AgentOverlayService.RUNNING ? "关闭浮窗" : "开启浮窗");
        boolean pc = WorkbenchMode.isPc() || PcWorkbenchService.isRunning();
        m.add(0, MENU_PC, 1, pc ? "退出 PC 工作台" : "PC 工作台模式");
        m.add(0, MENU_DEBUG, 2, DebugSessionStore.active(this)
                ? "远程调试授权（进行中）…" : "远程调试授权…");
        m.add(0, MENU_RENTAL, 3, RentalStore.active(this)
                ? "停止出租" : "出租虚拟设备…");
        pm.setOnMenuItemClickListener(new MenuPick(this));
        pm.show();
    }

    void onMenuPick(int id) {
        if (id == MENU_OVERLAY) {
            toggleOverlay();
        } else if (id == MENU_PC) {
            togglePcMode();
        } else if (id == MENU_DEBUG) {
            showDebugDialog();
        } else if (id == MENU_RENTAL) {
            if (RentalStore.active(this)) {
                RentalOverlayService.cancelRental(this);
                log("已停止出租");
            } else {
                startActivity(new Intent(this, RentalActivity.class));
                finish();   /* 工作台退出到主页面，设置完出租后直接回主页面 */
            }
        }
    }

    private void togglePcMode() {
        if (WorkbenchMode.isPc() || PcWorkbenchService.isRunning()) {
            WorkbenchMode.enterPhone(this);
            RentalOverlayService.sync(this);
            log("已退出 PC 工作台");
            Toast.makeText(this, "已回到手机虚拟屏", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ensureOverlayPermission()) return;
        /* 守护模式互斥：先停调试/出租与 AI 浮窗，工作台页面退出到主页面。 */
        RentalOverlayService.stopOtherModes(this, RentalOverlayService.MODE_PC);
        startActivity(new Intent(this, PcWorkbenchActivity.class));
        finish();
    }


    /** 远程调试授权：超管下发口令，设备向云端换取会话；全局同一时刻只有一个调试会话。 */
    private void showDebugDialog() {
        if (!ensureOverlayPermission()) return;
        final boolean on = DebugSessionStore.active(this);
        final long leftMin = (DebugSessionStore.remainingSec(this) + 59) / 60;
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        et.setHint("调试口令（4-16 位）");
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this)
                .setTitle(on ? "调试授权中 · 剩余约 " + leftMin + " 分钟"
                        : "开启远程调试授权")
                .setMessage(on
                        ? "会话进行中。重新输入口令会向云端确认当前会话。"
                        : "输入管理员通过微信发给你的调试口令。口令会校验目标设备并由云端分配会话；"
                          + "云端不可用时不会开启。")
                .setView(et)
                .setPositiveButton(on ? "重新验证" : "开启", (d, w) -> {
                    final String pass = et.getText().toString();
                    new Thread(() -> {
                        final String err = DebugSessionStore.start(this, pass);
                        runOnUiThread(() -> {
                            if (err != null) {
                                Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                                return;
                            }
                            RentalOverlayService.stopOtherModes(this,
                                    RentalOverlayService.MODE_DEBUG);
                            RentalOverlayService.sync(this);   /* 透明浮窗 */
                            com.sanbuff.ai.diagnostic.RemoteDiag.forceReconnect();
                            log("远程调试授权已开启");
                            goHome();
                        });
                    }, "debug-start").start();
                })
                .setNegativeButton("取消", null);
        if (on) {
            b.setNeutralButton("撤销", (d, w) -> {
                DebugSessionStore.revoke(this);
                com.sanbuff.ai.diagnostic.RemoteDiag.forceReconnect();
                RentalOverlayService.sync(this);
                log("已撤销调试授权");
            });
        }
        b.show();
    }

    private boolean ensureOverlayPermission() {
        if (Settings.canDrawOverlays(this)) return true;
        Toast.makeText(this, "请授予「悬浮窗」权限后再使用", Toast.LENGTH_LONG).show();
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + getPackageName())));
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 回到宿主主页面（清掉工作台）；守护浮窗等由 MainActivity.onResume 拉起。 */
    private void goHome() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
    }

    void toggleOverlay() {
        if (RentalOverlayService.activeMask(this) != 0) {
            Toast.makeText(this, RentalOverlayService.activeLabel(this)
                    + "运行中，请先在顶部提示栏点停止", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent svc = new Intent(this, AgentOverlayService.class);
        if (AgentOverlayService.RUNNING) {
            stopService(svc);
            log("浮窗已关闭");
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请授予「悬浮窗」权限", Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName())));
            } catch (Throwable ignored) {
            }
            return;
        }
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
        else startService(svc);
        log("浮窗已开启");
        /* 浮窗与工作台互斥：开启浮窗后退出工作台回主页面。 */
        goHome();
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

    private static final class ConsentTask implements Runnable {
        private final AgentBrowserActivity mA;

        ConsentTask(AgentBrowserActivity a) {
            mA = a;
        }

        @Override
        public void run() {
            mA.ensureEmbedReady();
        }
    }

    /** 把本页重新提到前台（嵌入 Activity 启动后调用，避免被目标页盖住）。 */
    private static final class BringFrontTask implements Runnable {
        private final AgentBrowserActivity mA;
        BringFrontTask(AgentBrowserActivity a) { mA = a; }
        @Override public void run() {
            try {
                Intent back = new Intent(mA, AgentBrowserActivity.class);
                back.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                mA.startActivity(back);
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class ShowBrowserTask implements Runnable {
        private final AgentBrowserActivity mA;

        ShowBrowserTask(AgentBrowserActivity a) {
            mA = a;
        }

        @Override
        public void run() {
            mA.showBrowser();
        }
    }

    private static final class ShowEmbeddedTask implements Runnable {
        private final AgentBrowserActivity mA;
        private final AppInfo mApp;
        private final String mProfile;

        ShowEmbeddedTask(AgentBrowserActivity a, AppInfo app, String profile) {
            mA = a;
            mApp = app;
            mProfile = profile;
        }

        @Override
        public void run() {
            mA.showEmbedded(mApp, mProfile);
        }
    }

    private static final class StartEmbedTask implements Runnable {
        private final AgentBrowserActivity mA;
        private final AppInfo mApp;
        private final String mProfile;
        private final int mDw, mDh, mDpi;
        private final int mTries;

        StartEmbedTask(AgentBrowserActivity a, AppInfo app, String profile,
                       int dw, int dh, int dpi) {
            this(a, app, profile, dw, dh, dpi, 10);
        }

        StartEmbedTask(AgentBrowserActivity a, AppInfo app, String profile,
                       int dw, int dh, int dpi, int tries) {
            mA = a;
            mApp = app;
            mProfile = profile;
            mDw = dw;
            mDh = dh;
            mDpi = dpi;
            mTries = tries;
        }

        @Override
        public void run() {
            SurfaceTexture st = mA.mEmbed != null ? mA.mEmbed.getSurfaceTexture() : null;
            if (st == null) {
                if (mTries > 0) {
                    mA.mEmbed.postDelayed(new StartEmbedTask(
                            mA, mApp, mProfile, mDw, mDh, mDpi, mTries - 1), 150);
                } else {
                    mA.log("Surface 未就绪，放弃显示");
                }
                return;
            }
            mA.startEmbedNow(mApp, mProfile, mDw, mDh, mDpi);
        }
    }

    /** 路由到某个虚拟目标时，把顶部切换成该目标（boot 内按 key 找 AppInfo）。 */
    private static final class ShowTargetTask implements Runnable {
        private final AgentBrowserActivity mA;
        private final String mKey;
        private final java.util.concurrent.CountDownLatch mDone;

        ShowTargetTask(AgentBrowserActivity a, String key,
                       java.util.concurrent.CountDownLatch done) {
            mA = a;
            mKey = key;
            mDone = done;
        }

        @Override
        public void run() {
            try {
                String pkg = mKey;
                String profile = "";
                int h = mKey.indexOf('#');
                if (h > 0) {
                    pkg = mKey.substring(0, h);
                    profile = mKey.substring(h + 1);
                }
                AppInfo app = findAppByPackage(pkg);
                if (app == null) {
                    mA.log("找不到目标应用信息: " + mKey);
                    return;
                }
                mA.showEmbedTarget(app, profile);
            } catch (Throwable t) {
                mA.log("显示目标失败: " + t);
            } finally {
                mDone.countDown();
            }
        }
    }

    private static final class EmbedTextureListener implements TextureView.SurfaceTextureListener {
        private final AgentBrowserActivity mA;

        EmbedTextureListener(AgentBrowserActivity a) {
            mA = a;
        }

        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
            if (mA.mEmbedSurface != null) {
                mA.mEmbedSurface.release();
                mA.mEmbedSurface = null;
            }
            if (mA.mEmbedShown) {
                if (mA.mPendingApp != null) {
                    mA.mEmbed.post(new StartEmbedTask(mA, mA.mPendingApp, mA.mPendingProfile,
                            mA.mEmbedDw, mA.mEmbedDh, mA.mEmbedDpi));
                } else {
                    mA.mEmbed.post(mA::attachEmbedSurface);
                }
            }
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
            ProjectionHolder.detachSurface();
            if (mA.mEmbedSurface != null) {
                mA.mEmbedSurface.release();
                mA.mEmbedSurface = null;
            }
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture st) {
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

    private static final class MenuClick implements View.OnClickListener {
        private final AgentBrowserActivity mA;

        MenuClick(AgentBrowserActivity a) {
            mA = a;
        }

        @Override
        public void onClick(View v) {
            mA.showMenu(v);
        }
    }

    private static final class MenuPick
            implements android.widget.PopupMenu.OnMenuItemClickListener {
        private final AgentBrowserActivity mA;

        MenuPick(AgentBrowserActivity a) {
            mA = a;
        }

        @Override
        public boolean onMenuItemClick(android.view.MenuItem item) {
            mA.onMenuPick(item.getItemId());
            return true;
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

    /** 后台跑 agent 命令（binder/网络不能占主线程），结果回主线程写日志。 */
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
             * 目标选择只做"发给谁"：
             *   · 显式选择器指定 → 用之；
             *   · auto：优先"当前显示中的目标"（虚拟屏里的目标没有窗口焦点，前台判定会落空），
             *     再看谁真在前台；都没有 → 浏览器。
             * 嵌着虚拟屏时，先让模型判一次该打到浏览器还是当前目标（如"在浏览器打开…"），
             * 判回浏览器就退出嵌入画面 —— 这一步是模型决策，不做关键字规则。 */
            String mode = mA.mMode;
            boolean autoMode = mode == null || "auto".equals(mode);
            String targetKey = null;
            boolean leavingEmbed = false;
            if (!autoMode) {
                if (!"browser".equals(mode)) targetKey = AgentRuntime.resolveTarget(mode);
                else if (mA.isEmbedShown()) leavingEmbed = true;
            } else {
                String shown = mA.displayTargetKey();
                if (shown != null) targetKey = AgentRuntime.resolveTarget(shown);
                if (targetKey == null) targetKey = AgentRuntime.foregroundTarget();
                if (targetKey != null && mA.isEmbedShown()) {
                    String routed = mA.llmRoute(c0, targetKey);
                    if ("browser".equals(routed)) {
                        targetKey = null;
                        leavingEmbed = true;
                    } else if (routed != null && AgentRuntime.resolveTarget(routed) != null) {
                        targetKey = routed;
                    }
                }
            }

            String cmd;
            if (targetKey != null) {
                mA.mMain.post(new LogLine(mA, "→ 目标: " + targetKey + "（模型执行）"));
                java.util.concurrent.CountDownLatch latch =
                        new java.util.concurrent.CountDownLatch(1);
                mA.mMain.post(new ShowTargetTask(mA, targetKey, latch));
                try { latch.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (Throwable ignored) { }
                cmd = "task --target " + targetKey + " " + c0;
            } else {
                if (leavingEmbed) {
                    mA.mMain.post(() -> { if (mA.isEmbedShown()) mA.exitEmbedMode(); });
                    mA.mMain.post(new LogLine(mA, "→ 目标: browser（模型路由；已切回浏览器）"));
                } else {
                    /* 任务无虚拟目标（浏览器/查询/宿主 skill）：**显示保持不变**（用户定的策略）。 */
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

            /* 任务里用 vopen 打开的虚拟应用不会自己切 UI。两个来源：
             * ① 任务结果里直接有成功的 vopen → 立刻按包名切嵌入式显示（不依赖目标注册时序）；
             * ② 兜底：等目标注册后按前台目标切（最多 ~8s）。 */
            try {
                boolean embedded = mA.isEmbedShown();   /* vopen 路径已经嵌入过就不再切 */
                if (!embedded && out != null && out.trim().startsWith("{")) {
                    org.json.JSONObject o = new org.json.JSONObject(out);
                    org.json.JSONArray ts = o.optJSONArray("tasks");
                    for (int i = 0; ts != null && i < ts.length(); i++) {
                        org.json.JSONObject t = ts.optJSONObject(i);
                        if (t == null) continue;
                        String a = t.optString("action", "").trim();
                        String st = t.optString("status", "");
                        String res = t.optString("result", "");
                        if (!a.startsWith("vopen ")
                                || st.startsWith("fail") && !res.startsWith("OK")) continue;
                        String rest = a.substring(6).trim();
                        int sp = rest.indexOf(' ');
                        String pkg = sp > 0 ? rest.substring(0, sp) : rest;
                        String prof = sp > 0 ? rest.substring(sp + 1).trim() : "";
                        if (prof.isEmpty()) prof = DeviceProfileStore.activeId();
                        AppInfo app = findAppByPackage(pkg);
                        if (app != null) {
                            mA.mMain.post(new LogLine(mA, "→ 切换虚拟显示: " + pkg + "（" + prof + "）"));
                            mA.mMain.post(new ShowTargetTask(mA, pkg + "#" + prof,
                                    new java.util.concurrent.CountDownLatch(1)));
                            embedded = true;
                        }
                        break;
                    }
                }
                if (!embedded) {
                    for (int i = 0; i < 16; i++) {
                        String fg = AgentRuntime.foregroundTarget();
                        if (fg != null && !fg.isEmpty()) {
                            mA.mMain.post(new ShowTargetTask(mA, fg,
                                    new java.util.concurrent.CountDownLatch(1)));
                            break;
                        }
                        Thread.sleep(500);
                    }
                }
            } catch (Throwable ignored) {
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

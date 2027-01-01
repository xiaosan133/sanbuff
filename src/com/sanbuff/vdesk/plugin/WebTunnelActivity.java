package com.sanbuff.vdesk.plugin;

import com.sanbuff.vdesk.cloud.PcPairStore;

import com.sanbuff.sdk.plugin.api.WebTunnelPlugin;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 通用 WebView + DataChannel 隧道插件宿主页：UI 配置来自插件 plugin.json 的 ui 块：
 * base_url / assets / start / entry_path / shim / bridge / msg_cb。
 * 只允许访问 base_url 源；入口 HTML 经隧道取并注入 shim；本地 assets 直接命中；
 * 其余 GET 经插件 httpGetSync 同步代理；JS bridge send 走插件 sendText。
 */
public class WebTunnelActivity extends Activity implements WebTunnelPlugin.Sink {
    private static final String TAG = "WebTunnel";

    private String mPluginId = "";
    private WebTunnelPlugin mPlugin;
    private String mBaseUrl = "";
    private String mOrigin = "";
    private String mAssetsDir = "";
    private String mStartPage = "index.html";
    private String mEntryPath = "/";
    private String mShimSrc = "";
    private String mThemeCss = "";
    private boolean mForceDark = false;
    private int mBgColor = 0xFF12141C;
    private String mBridgeName = "";
    private String mMsgCb = "";
    private WebView mWeb;
    private FrameLayout mRoot;
    private TextView mOverlay;
    private volatile String mPageUrl = "";
    private boolean mEntryLoaded = false;
    private boolean mTunnelStopped = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String pluginId = getIntent() == null ? null : getIntent().getStringExtra("plugin_id");
        if (pluginId == null || pluginId.isEmpty()) {
            fail("缺少 plugin_id");
            return;
        }
        mPluginId = pluginId;
        InProcPluginLoader.Loaded loaded = InProcPluginLoader.get(this, pluginId);
        if (loaded == null) {
            fail("插件未安装或加载失败: " + InProcPluginLoader.lastError(pluginId));
            return;
        }
        if (!(loaded.instance instanceof WebTunnelPlugin)) {
            fail("插件类未实现 Web 隧道接口: " + loaded.className);
            return;
        }
        mPlugin = (WebTunnelPlugin) loaded.instance;
        try {
            parseUiConfig(loaded.manifest);
        } catch (Throwable t) {
            fail("ui 配置错误: " + t.getMessage());
            return;
        }
        boolean dbg = (getApplicationInfo().flags
                & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        if (dbg) {
            try { WebView.setWebContentsDebuggingEnabled(true); } catch (Throwable ignored) { }
        }
        WebView w = new WebView(this);
        mWeb = w;
        FrameLayout root = new FrameLayout(this);
        mRoot = root;
        root.addView(w, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        TextView ov = new TextView(this);
        ov.setText("正在等待连接…\n请从 PC 端发起连接");
        ov.setTextColor(0xFF939AB0);
        ov.setTextSize(14);
        ov.setGravity(android.view.Gravity.CENTER);
        ov.setBackgroundColor(mBgColor);
        ov.setVisibility(View.GONE);
        mOverlay = ov;
        root.addView(ov, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        WebSettings st = w.getSettings();
        st.setJavaScriptEnabled(true);
        st.setDomStorageEnabled(true);
        st.setDatabaseEnabled(true);
        st.setAllowFileAccess(false);
        st.setAllowContentAccess(false);
        st.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        w.setBackgroundColor(mBgColor);
        try {
            getWindow().setStatusBarColor(mBgColor);
            getWindow().setNavigationBarColor(mBgColor);
            getWindow().getDecorView().setSystemUiVisibility(0);
        } catch (Throwable ignored) { }
        w.addJavascriptInterface(new Bridge(this), mBridgeName);
        w.setWebViewClient(new Client(this));
        mPlugin.setSink(this);
        if (mPlugin.isDcOpen()) {
            loadEntry();
        } else {
            Log.i(TAG, "waiting tunnel plugin=" + mPluginId);
            showWaiting();
            try {
                mPlugin.start(this, PcPairStore.deviceId(this), PcPairStore.secret(this));
            } catch (Throwable t) {
                Log.w(TAG, "start tunnel: " + t);
            }
        }
    }

    private void loadEntry() {
        if (mEntryLoaded) return;
        WebView w = mWeb;
        if (w == null) return;
        mEntryLoaded = true;
        Log.i(TAG, "loading " + mBaseUrl + mStartPage + " plugin=" + mPluginId
                + " tunnel=" + (mPlugin != null && mPlugin.isDcOpen()));
        w.loadUrl(mBaseUrl + mStartPage);
    }

    private void showWaiting() {
        TextView ov = mOverlay;
        if (ov == null) return;
        ov.setVisibility(View.VISIBLE);
    }

    private void hideOverlay() {
        TextView ov = mOverlay;
        if (ov != null) ov.setVisibility(View.GONE);
    }

    private void fail(String msg) {
        Log.e(TAG, msg);
        try {
            android.widget.Toast.makeText(this, "插件页面不可用：" + msg,
                    android.widget.Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) { }
        finish();
    }

    private void parseUiConfig(JSONObject manifest) throws Exception {
        JSONObject ui = manifest == null ? null : manifest.optJSONObject("ui");
        if (ui == null) throw new Exception("plugin.json 缺少 ui 配置");
        String base = ui.optString("base_url", "").trim();
        if (base.isEmpty()) throw new Exception("缺少 ui.base_url");
        if (!base.startsWith("https://") && !base.startsWith("http://")) {
            throw new Exception("ui.base_url 必须是 http(s) 地址: " + base);
        }
        if (!base.endsWith("/")) base += "/";
        mBaseUrl = base;
        mOrigin = base.substring(0, base.length() - 1);

        mAssetsDir = ui.optString("assets", "").trim();
        if (!mAssetsDir.isEmpty() && (mAssetsDir.startsWith("/")
                || mAssetsDir.contains("..") || mAssetsDir.contains("\\"))) {
            throw new Exception("ui.assets 非法: " + mAssetsDir);
        }
        String start = ui.optString("start", "index.html").trim();
        if (start.startsWith("/")) start = start.substring(1);
        if (start.isEmpty() || start.contains("..") || start.contains("\\")) {
            throw new Exception("ui.start 非法");
        }
        mStartPage = start;
        String ep = ui.optString("entry_path", "/").trim();
        if (ep.isEmpty()) ep = "/";
        if (!ep.startsWith("/")) ep = "/" + ep;
        mEntryPath = ep;
        mShimSrc = ui.optString("shim", "").trim();
        mForceDark = ui.optBoolean("force_dark", false);
        mThemeCss = ui.optString("theme_css", "").trim();
        if (mThemeCss.contains("..") || mThemeCss.contains("\\")
                || mThemeCss.contains("\"") || mThemeCss.contains("\n")) {
            throw new Exception("ui.theme_css 非法");
        }
        String bg = ui.optString("bg_color", "#12141C").trim();
        try {
            mBgColor = android.graphics.Color.parseColor(bg);
        } catch (Throwable t) {
            throw new Exception("ui.bg_color 非法: " + bg);
        }
        mBridgeName = ui.optString("bridge", "").trim();
        mMsgCb = ui.optString("msg_cb", "").trim();
        if (!validJsIdent(mBridgeName)) throw new Exception("ui.bridge 非法");
        if (!validJsIdent(mMsgCb)) throw new Exception("ui.msg_cb 非法");
    }

    private static boolean validJsIdent(String s) {
        if (s == null || s.isEmpty()) return false;
        char c0 = s.charAt(0);
        if (!(Character.isLetter(c0) || c0 == '_' || c0 == '$')) return false;
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '_' || c == '$')) return false;
        }
        return true;
    }

    @Override
    protected void onStop() {
        super.onStop();
        /* 后台/被覆盖都不断隧道，只在 onDestroy 停 */
        Log.i(TAG, "onStop keep tunnel plugin=" + mPluginId);
    }

    @Override
    protected void onDestroy() {
        WebTunnelPlugin p = mPlugin;
        if (p != null) {
            if (!mTunnelStopped) {
                mTunnelStopped = true;
                try { p.stop(); } catch (Throwable ignored) { }
            }
            p.setSink(null);
        }
        if (mWeb != null) {
            try { mWeb.destroy(); } catch (Throwable ignored) { }
        }
        super.onDestroy();
    }

    public static final class Bridge {
        private final WebTunnelActivity mA;

        Bridge(WebTunnelActivity a) {
            mA = a;
        }

        @JavascriptInterface
        public void send(String text) {
            WebTunnelActivity a = mA;
            WebTunnelPlugin p = a.mPlugin;
            if (p == null) return;
            String u = a.mPageUrl;
            if (u == null || !u.startsWith(a.mBaseUrl)) {
                Log.w(TAG, "bridge send blocked from " + u);
                return;
            }
            p.sendText(text);
        }
    }

    @Override
    public void onDcOpen() {
        runOnUiThread(() -> {
            Log.i(TAG, "dc open plugin=" + mPluginId);
            loadEntry();
        });
    }

    @Override
    public void onDcText(String text) {
        final WebView w = mWeb;
        if (w == null) return;
        final String cb = mMsgCb;
        final String js = "window." + cb + " && window." + cb
                + "(" + JSONObject.quote(text) + ")";
        runOnUiThread(() -> {
            try { w.evaluateJavascript(js, null); } catch (Throwable ignored) { }
        });
    }

    @Override
    public void onDcClosed() {
        Log.i(TAG, "dc closed plugin=" + mPluginId);
        runOnUiThread(() -> {
            if (!isFinishing()) {
                finish();
            }
        });
    }

    private static final class Client extends WebViewClient {
        private final WebTunnelActivity mA;
        Client(WebTunnelActivity a) { mA = a; }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
            String url = req.getUrl() == null ? "" : req.getUrl().toString();
            if (url.startsWith(mA.mBaseUrl)) return false;
            Log.w(TAG, "block external nav: " + url);
            return true;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            if (url != null && url.startsWith(mA.mBaseUrl)) return false;
            Log.w(TAG, "block external nav: " + url);
            return true;
        }

        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            mA.mPageUrl = url == null ? "" : url;
        }

        @Override
        public void onPageCommitVisible(WebView view, String url) {
            if (url != null && url.startsWith(mA.mBaseUrl)) {
                mA.hideOverlay();
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            mA.mPageUrl = url == null ? "" : url;
            if (url != null && url.startsWith(mA.mBaseUrl)) {
                mA.hideOverlay();
            }
            Log.i(TAG, "page finished " + url);
            view.postDelayed(() -> {
                try {
                    view.evaluateJavascript(
                            "(function(){return (document.title||'')+' | '+"
                            + "((document.body&&document.body.innerText)||'').slice(0,160);})()",
                            value -> Log.i(TAG, "dom[" + mA.mPluginId + "]: " + value));
                } catch (Throwable ignored) { }
            }, 2500);
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
            String url = req.getUrl() == null ? "" : req.getUrl().toString();
            if (!url.startsWith(mA.mBaseUrl)) {
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    Log.w(TAG, "block external req: " + url);
                    return new WebResourceResponse("text/plain", "utf-8", 403, "Forbidden",
                            new HashMap<String, String>(), new ByteArrayInputStream(new byte[0]));
                }
                return null;
            }
            String path = Uri.parse(url).getPath();
            if (path == null || path.isEmpty() || "/".equals(path)) path = "/" + mA.mStartPage;
            String rel = path.startsWith("/") ? path.substring(1) : path;
            String method = req.getMethod() == null ? "GET" : req.getMethod();
            // 入口 HTML 必须走隧道取 PC 端注入过 bootstrap 的版本，再插入 shim
            if (rel.equals(mA.mStartPage) || "/".equals(path)) {
                Map<String, String> ih = new HashMap<String, String>();
                ih.put("accept", "text/html");
                WebTunnelPlugin p = mA.mPlugin;
                if (p == null) return null;
                WebTunnelPlugin.HttpResult r = p.httpGetSync(mA.mEntryPath, ih, 15000);
                if (r.error == null && r.body != null) {
                    try {
                        String html = new String(r.body, "utf-8");
                        String inj = "<style>html,body{background-color:"
                                + String.format("#%06X", 0xFFFFFF & mA.mBgColor)
                                + ";}</style>";
                        if (mA.mForceDark) {
                            /* DSH ui-theme 从 <html data-ds-theme-source> 读初始偏好；并用 observer 保持 body 暗色属性 */
                            inj += "<script>(function(){try{document.documentElement.dataset.dsThemeSource='dark';"
                                    + "var e=function(){try{if(document.body&&!document.body.hasAttribute('data-ds-dark-theme'))"
                                    + "document.body.setAttribute('data-ds-dark-theme','');}catch(x){}};"
                                    + "e();document.addEventListener('DOMContentLoaded',e);"
                                    + "new MutationObserver(e).observe(document.documentElement,{subtree:true,childList:true,attributes:true,attributeFilter:['data-ds-dark-theme']});"
                                    + "}catch(x){}})();</script>";
                        }
                        if (!mA.mShimSrc.isEmpty()) {
                            inj += "<script src=\"" + mA.mShimSrc + "\"></script>";
                        }
                        int at = html.indexOf("<head>");
                        if (at >= 0) {
                            at += "<head>".length();
                            html = html.substring(0, at) + inj + html.substring(at);
                        } else {
                            html = inj + html;
                        }
                        if (!mA.mThemeCss.isEmpty()) {
                            String link = "<link rel=\"stylesheet\" href=\""
                                    + mA.mThemeCss + "\">";
                            int he = html.indexOf("</head>");
                            if (he >= 0) {
                                html = html.substring(0, he) + link + html.substring(he);
                            } else {
                                html = html + link;
                            }
                        }
                        Map<String, String> rh = new HashMap<String, String>();
                        rh.put("Cache-Control", "no-store");
                        Log.i(TAG, "entry via tunnel plugin=" + mA.mPluginId
                                + " len=" + html.length());
                        return new WebResourceResponse("text/html", "utf-8", 200, "OK",
                                rh, new ByteArrayInputStream(html.getBytes("utf-8")));
                    } catch (Throwable t) {
                        Log.w(TAG, "entry inject: " + t);
                        return errorPage(500, "入口页面处理失败：" + t.getMessage());
                    }
                } else {
                    Log.w(TAG, "entry proxy fail: " + r.error);
                    return errorPage(503, "隧道尚未连接：" + (r.error == null ? "" : r.error));
                }
            }
            // 1) 本地 assets 命中（js/css/fonts）
            WebResourceResponse local = mA.serveAsset(rel);
            if (local != null) return local;
            // 2) 走 DataChannel 隧道代理（插件模块、API 等）
            if (!"GET".equalsIgnoreCase(method)) return null;
            Map<String, String> hdrs = new HashMap<String, String>();
            if (req.getRequestHeaders() != null) {
                for (Map.Entry<String, String> e : req.getRequestHeaders().entrySet()) {
                    String k = e.getKey();
                    if (k != null && k.equalsIgnoreCase("accept")) hdrs.put("accept", e.getValue());
                }
            }
            WebTunnelPlugin p = mA.mPlugin;
            if (p == null) return null;
            WebTunnelPlugin.HttpResult r = p.httpGetSync(
                    path + (req.getUrl().getEncodedQuery() != null
                            ? "?" + req.getUrl().getEncodedQuery() : ""),
                    hdrs, 15000);
            if (r.error != null || r.body == null) {
                Log.w(TAG, "proxy fail " + path + " " + r.error);
                return new WebResourceResponse("text/plain", "utf-8", 502, "Bad Gateway",
                        new HashMap<String, String>(), new ByteArrayInputStream(new byte[0]));
            }
            Map<String, String> rh = new HashMap<String, String>();
            String ct = r.contentType != null ? r.contentType : mimeOf(path);
            rh.put("Cache-Control", "no-store");
            rh.put("Access-Control-Allow-Origin", mA.mOrigin);
            Log.i(TAG, "proxy " + path + " -> " + r.status + " " + r.body.length);
            return new WebResourceResponse(ct, "utf-8", r.status,
                    r.status == 200 ? "OK" : "ERR", rh, new ByteArrayInputStream(r.body));
        }
    }

    private static WebResourceResponse errorPage(int status, String message) {
        String msg = message == null ? "" : message;
        msg = msg.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        String html = "<!doctype html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<style>html,body{margin:0;height:100%;background:#151517;color:#E9EBF3;"
                + "font-family:-apple-system,Roboto,sans-serif;display:flex;align-items:center;"
                + "justify-content:center;padding:24px;box-sizing:border-box}"
                + "div{text-align:center;line-height:1.7;font-size:13px;color:#939AB0}"
                + "b{display:block;color:#E9EBF3;font-size:16px;margin-bottom:8px}</style></head>"
                + "<body><div><b>页面暂不可用</b>"
                + "请先从 PC 端发起连接后重试<br>" + msg + "</div></body></html>";
        Map<String, String> h = new HashMap<String, String>();
        h.put("Cache-Control", "no-store");
        try {
            return new WebResourceResponse("text/html", "utf-8", status,
                    status == 200 ? "OK" : "ERR", h,
                    new ByteArrayInputStream(html.getBytes("utf-8")));
        } catch (Throwable t) {
            return null;
        }
    }

    /** 插件自带静态资源从 files/plugins/<plugin>/<ui.assets>/ 读取（随插件包分发，不占宿主 assets）。 */
    WebResourceResponse serveAsset(String rel) {
        if (mAssetsDir.isEmpty() || rel == null || rel.isEmpty()) return null;
        if (rel.startsWith("/") || rel.contains("..") || rel.contains("\\")) return null;
        try {
            File pluginDir = new File(new File(getFilesDir(), "plugins"), mPluginId);
            File dir = new File(pluginDir, mAssetsDir);
            File f = new File(dir, rel);
            String base = dir.getCanonicalPath();
            String path = f.getCanonicalPath();
            if (!path.startsWith(base + File.separator) || !f.isFile()) return null;
            InputStream in = new FileInputStream(f);
            WebResourceResponse r = new WebResourceResponse(mimeOf(rel), "utf-8", in);
            Map<String, String> h = new HashMap<String, String>();
            h.put("Access-Control-Allow-Origin", mOrigin);
            r.setResponseHeaders(h);
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String mimeOf(String path) {
        String l = path.toLowerCase();
        if (l.endsWith(".html")) return "text/html";
        if (l.endsWith(".js") || l.endsWith(".mjs")) return "text/javascript";
        if (l.endsWith(".css")) return "text/css";
        if (l.endsWith(".json")) return "application/json";
        if (l.endsWith(".svg")) return "image/svg+xml";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".woff2")) return "font/woff2";
        if (l.endsWith(".woff")) return "font/woff";
        if (l.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }
}

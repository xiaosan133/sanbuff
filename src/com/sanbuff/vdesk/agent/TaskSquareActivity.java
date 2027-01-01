package com.sanbuff.vdesk.agent;

import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.PairClient;
import com.sanbuff.vdesk.cloud.PcPairStore;
import com.sanbuff.vdesk.ui.LoginActivity;

import android.app.Activity;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

/**
 * 任务广场：独立全屏 WebView。
 *
 * 页面是网页版控制台（/device/），登录态用 App 当前 token 注入
 * localStorage['vdesk_token']，与 App 账号共享。
 */
public class TaskSquareActivity extends Activity {
    private WebView mWeb;
    private String mToken = "";
    private String mHost = "";
    private volatile boolean mInjected;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (AuthStore.uid(this).isEmpty() || AuthStore.token(this).isEmpty()) {
            android.widget.Toast.makeText(this, "请先登录", android.widget.Toast.LENGTH_SHORT).show();
            startActivity(new android.content.Intent(this, LoginActivity.class));
            finish();
            return;
        }
        mToken = AuthStore.token(this);
        String base = AuthStore.sourceBase(this);
        String url = "https://api.sanbuff.com/device/";
        if (!base.isEmpty()) {
            int i = base.indexOf("/agent");
            if (i > 0) url = base.substring(0, i) + "/device/";
        }
        try {
            mHost = Uri.parse(base.isEmpty() ? url : base).getHost();
        } catch (Throwable ignored) {
        }
        if (mHost == null) mHost = "";

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0F1113"));

        mWeb = new WebView(this);
        WebSettings s = mWeb.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        /* 标记 App 内打开：页面在拿到注入 token 前不要跳登录页。 */
        s.setUserAgentString(s.getUserAgentString() + " vdesk-task-square");
        mWeb.setBackgroundColor(Color.parseColor("#0F1113"));
        mWeb.setWebViewClient(new PageClient(this));

        root.addView(mWeb, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        mWeb.loadUrl(url);
        /* 已登录设备首次打开任务广场：若尚未自动注册，后台补注册后刷新页面注入本机设备。 */
        new Thread(() -> {
            final android.content.Context app = getApplicationContext();
            if (PcPairStore.bound(app) && AuthStore.uid(app).equals(PcPairStore.uid(app))) {
                return;
            }
            if (PairClient.ensureRegistered(app, false)) {
                runOnUiThread(() -> {
                    if (isFinishing() || mWeb == null) return;
                    mInjected = false;
                    mWeb.reload();
                });
            }
        }, "task-square-device").start();
    }

    /** 首次加载自家域名时写入 token / 内置标记，随后刷新让页面读到登录态。 */
    boolean injectToken(WebView view, String url) {
        if (mInjected || mHost.isEmpty() || url == null) {
            return false;
        }
        String host;
        try {
            host = Uri.parse(url).getHost();
        } catch (Throwable t) {
            return false;
        }
        if (host == null || !mHost.equalsIgnoreCase(host)) return false;
        mInjected = true;
        String js = "(function(){try{";
        if (mToken.isEmpty()) {
            /* App 未登录：清掉网页可能残留的旧 token，由页面显示登录提示。 */
            js += "localStorage.removeItem('vdesk_token');";
        } else {
            String tok = mToken.replace("\\", "\\\\").replace("'", "\\'");
            js += "localStorage.setItem('vdesk_token','" + tok + "');";
        }
        js += "localStorage.setItem('vdesk_in_app','1');";
        /* 本机设备绑定可能属于别的账号：直接下发设备 id+secret，
         * 任务广场用设备密钥鉴权（/device/* 支持 X-Device-Secret）。 */
        String devId = PcPairStore.deviceId(this);
        String secret = PcPairStore.secret(this);
        if (!secret.isEmpty()) {
            try {
                org.json.JSONObject d = new org.json.JSONObject();
                d.put("id", devId);
                d.put("name", PcPairStore.displayName(this));
                d.put("secret", secret);
                String dj = d.toString()
                        .replace("\\", "\\\\").replace("'", "\\'");
                js += "localStorage.setItem('vdesk_local_device','"
                        + dj + "');";
            } catch (Throwable ignored) {
            }
        } else {
            js += "localStorage.removeItem('vdesk_local_device');";
        }
        js += "localStorage.removeItem('vdesk_device_token');"
                + "}catch(e){}})();";
        view.evaluateJavascript(js, null);
        view.postDelayed(new ReloadView(view), 120);
        return true;
    }

    @Override
    public void onBackPressed() {
        if (mWeb != null && mWeb.canGoBack()) mWeb.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (mWeb != null) {
            try {
                mWeb.stopLoading();
                mWeb.destroy();
            } catch (Throwable ignored) {
            }
            mWeb = null;
        }
        super.onDestroy();
    }

    private static final class PageClient extends WebViewClient {
        private final TaskSquareActivity mA;

        PageClient(TaskSquareActivity a) {
            mA = a;
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            if (mA.injectToken(view, url)) return;
            super.onPageFinished(view, url);
        }
    }

    private static final class ReloadView implements Runnable {
        private final WebView mWebView;

        ReloadView(WebView v) {
            mWebView = v;
        }

        @Override
        public void run() {
            try {
                mWebView.reload();
            } catch (Throwable ignored) {
            }
        }
    }
}

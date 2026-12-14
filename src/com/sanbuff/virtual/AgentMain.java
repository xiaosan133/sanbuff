package com.sanbuff.virtual;

import android.os.Handler;
import android.os.Looper;

 
public final class AgentMain {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public static void post(long req) {
        MAIN.post(new Task(req));
    }

     
    public static void postDelayed(long req, long delayMs) {
        MAIN.postDelayed(new Task(req), delayMs);
    }

     
    public static void init() {
    }

    private static final class Task implements Runnable {
        private final long mReq;

        Task(long req) {
            mReq = req;
        }

        @Override
        public void run() {
            nativeRun(mReq);
        }
    }

     
    public static void evalJs(Object target, long req, String code) {
        android.webkit.WebView w = (android.webkit.WebView) target;
        w.evaluateJavascript(code, new JsCb(req));
    }

     
    public static void captureWindow(long req, Object windowObj, String path) {
        android.view.Window win = (android.view.Window) windowObj;
        android.view.View v = win.getDecorView();
        if (v == null) { nativeShotResult(req, -1, "ERR 没有 decor"); return; }
        int w = v.getWidth(), h = v.getHeight();
        if (w <= 0 || h <= 0) { nativeShotResult(req, -1, "ERR 窗口尺寸为 0"); return; }
        android.graphics.Bitmap bmp;
        try {
            bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            nativeShotResult(req, -1, "ERR bitmap: " + t);
            return;
        }
        android.os.Handler hd = new android.os.Handler(android.os.Looper.getMainLooper());
        try {
            android.view.PixelCopy.request(win, bmp, new PxShot(req, path, bmp, w, h), hd);
        } catch (Throwable t) {
            nativeShotResult(req, -1, "ERR pixelcopy request: " + t);
        }
    }

    private static android.app.Activity activityOf(android.content.Context c) {
        while (c instanceof android.content.ContextWrapper) {
            if (c instanceof android.app.Activity) return (android.app.Activity) c;
            c = ((android.content.ContextWrapper) c).getBaseContext();
        }
        return null;
    }

    private static final class PxShot implements android.view.PixelCopy.OnPixelCopyFinishedListener {
        private final long mReq;
        private final String mPath;
        private final android.graphics.Bitmap mBmp;
        private final int mW, mH;

        PxShot(long req, String path, android.graphics.Bitmap bmp, int w, int h) {
            mReq = req; mPath = path; mBmp = bmp; mW = w; mH = h;
        }

        @Override
        public void onPixelCopyFinished(int result) {
            if (result != android.view.PixelCopy.SUCCESS) {
                nativeShotResult(mReq, -1, "ERR pixelcopy:" + result);
                return;
            }
            boolean ok;
            try {
                java.io.FileOutputStream f = new java.io.FileOutputStream(mPath);
                ok = mBmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, f);
                f.close();
            } catch (Throwable t) {
                ok = false;
            }
            nativeShotResult(mReq, ok ? 0 : -1, ok ? "ok:" + mW + "x" + mH : "ERR PNG 写入失败");
        }
    }

     
    @SuppressWarnings("rawtypes")
    private static final class JsCb implements android.webkit.ValueCallback {
        private final long mReq;

        JsCb(long req) {
            mReq = req;
        }

        @Override
        public void onReceiveValue(Object value) {
            nativeJsResult(mReq, value instanceof String ? (String) value : null);
        }
    }

     
    public static void installWebClient(Object target, Object original, String platform) {
        android.webkit.WebView w = (android.webkit.WebView) target;
        android.webkit.WebViewClient orig = (android.webkit.WebViewClient) original;
        w.setWebViewClient(new WebClientWrap(orig, platform));
    }

    private static final class WebClientWrap extends android.webkit.WebViewClient {
        private final android.webkit.WebViewClient mOrig;
        private final String mJs;

        WebClientWrap(android.webkit.WebViewClient orig, String platform) {
            mOrig = orig;
            String p = (platform == null || platform.isEmpty()) ? "Linux" : platform;
            mJs = "(function(){try{Object.defineProperty(navigator,'platform',"
                    + "{get:function(){return " + org.json.JSONObject.quote(p) + ";},"
                    + "configurable:true});}catch(e){}})();";
        }

        @Override
        public void onPageStarted(android.webkit.WebView v, String url, android.graphics.Bitmap icon) {
            if (mOrig != null) mOrig.onPageStarted(v, url, icon);
            v.evaluateJavascript(mJs, null);
        }

        @Override
        public void onPageFinished(android.webkit.WebView v, String url) {
            if (mOrig != null) mOrig.onPageFinished(v, url);
            v.evaluateJavascript(mJs, null);
        }

        @Override
        public boolean shouldOverrideUrlLoading(android.webkit.WebView v, android.webkit.WebResourceRequest r) {
            return mOrig != null && mOrig.shouldOverrideUrlLoading(v, r);
        }

        @Override
        public boolean shouldOverrideUrlLoading(android.webkit.WebView v, String url) {
            return mOrig != null && mOrig.shouldOverrideUrlLoading(v, url);
        }

        @Override
        public android.webkit.WebResourceResponse shouldInterceptRequest(
                android.webkit.WebView v, android.webkit.WebResourceRequest r) {
            return mOrig != null ? mOrig.shouldInterceptRequest(v, r) : null;
        }

        @Override
        public void onLoadResource(android.webkit.WebView v, String url) {
            if (mOrig != null) mOrig.onLoadResource(v, url);
        }

        @Override
        public void onReceivedError(android.webkit.WebView v, int code, String desc, String url) {
            if (mOrig != null) mOrig.onReceivedError(v, code, desc, url);
        }

        @Override
        public void onReceivedError(android.webkit.WebView v, android.webkit.WebResourceRequest r,
                                    android.webkit.WebResourceError e) {
            if (mOrig != null) mOrig.onReceivedError(v, r, e);
        }

        @Override
        public void onReceivedHttpError(android.webkit.WebView v, android.webkit.WebResourceRequest r,
                                        android.webkit.WebResourceResponse resp) {
            if (mOrig != null) mOrig.onReceivedHttpError(v, r, resp);
        }

        @Override
        public void onReceivedSslError(android.webkit.WebView v, android.webkit.SslErrorHandler h,
                                       android.net.http.SslError e) {
            if (mOrig != null) mOrig.onReceivedSslError(v, h, e);
        }

        @Override
        public void doUpdateVisitedHistory(android.webkit.WebView v, String url, boolean reload) {
            if (mOrig != null) mOrig.doUpdateVisitedHistory(v, url, reload);
        }

        @Override
        public void onFormResubmission(android.webkit.WebView v, android.os.Message dontResend,
                                       android.os.Message resend) {
            if (mOrig != null) mOrig.onFormResubmission(v, dontResend, resend);
        }
    }

    private static native void nativeRun(long req);

    private static native void nativeJsResult(long req, String value);
    private static native void nativeShotResult(long req, int status, String text);

    private AgentMain() {
    }
}

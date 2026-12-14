package com.sanbuff.ai.platform;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 主进程里的 Chromium/WebView JS 宿主。
 *
 * 目标进程只回 raw dump / raw js 结果，这里交给 JS skill 处理并只把摘要往上传，
 * 后续 LLM 决策只吃摘要（省 token）。WebView 必须在主线程创建与调用；
 * 外部（后台线程）通过 {@link #run} 阻塞等结果。
 *
 * JS 侧全局：window.AGENT = { dump: <上次 dump 的 JSON 对象|null>, targetJs: <上次 js 命令原文|null> }
 * 命令：`skill <expr>`，expr 的返回值即结果。
 */
public final class AgentJsHost {
    private static final String TAG = "AgentJs";
    private static final long TIMEOUT_MS = 5000;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ArrayDeque<Job> QUEUE = new ArrayDeque<Job>();

    private static WebView sWv;
    private static boolean sReady;
    private static volatile String sDump;
    private static volatile String sTargetJs;

    public static void setDump(String json) { sDump = json; }
    public static void setTargetJs(String s) { sTargetJs = s; }

    /** 后台线程调用：等 JS 结果（超时返回 "ERR js timeout"）。 */
    public static String run(String code, long timeoutMs) {
        Job job = new Job(code, timeoutMs > 0 ? timeoutMs : TIMEOUT_MS);
        MAIN.post(new Submit(job));
        try {
            if (!job.latch.await(job.timeoutMs + 2000, TimeUnit.MILLISECONDS))
                return "ERR js timeout";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "ERR interrupted";
        }
        return job.result == null ? "ERR null" : job.result;
    }

    /* ---------------- 以下都在主线程 ---------------- */

    private static void submit(Job job) {
        Context ctx = com.sanbuff.virtual.VApp.getAppContext();
        if (ctx == null) {
            job.finish("ERR no context");
            return;
        }
        if (sWv == null) {
            try {
                sWv = new WebView(ctx.getApplicationContext());
                WebSettings s = sWv.getSettings();
                s.setJavaScriptEnabled(true);
                s.setAllowFileAccess(false);
                s.setAllowContentAccess(false);
                sWv.setWebViewClient(new Client());
                sWv.loadDataWithBaseURL(null,
                        "<html><head><meta charset=\"utf-8\"></head><body>agent</body></html>",
                        "text/html", "UTF-8", null);
                Log.e(TAG, "webview created");
            } catch (Throwable t) {
                sWv = null;
                job.finish("ERR webview: " + t);
                return;
            }
        }
        if (!sReady) {
            QUEUE.add(job);
            return;
        }
        eval(job);
    }

    private static void eval(Job job) {
        if (sWv == null) {
            job.finish("ERR no webview");
            return;
        }
        sWv.evaluateJavascript(prelude(), null);
        sWv.evaluateJavascript(job.code, new Cb(job));
    }

    private static String prelude() {
        StringBuilder sb = new StringBuilder("window.AGENT={dump:");
        String d = sDump;
        /* dump 以对象注入（skill 直接 d.nodes），targetJs 保持原始字符串。 */
        sb.append(d == null ? "null" : "JSON.parse(" + org.json.JSONObject.quote(d) + ")");
        String t = sTargetJs;
        sb.append(",targetJs:").append(t == null ? "null" : org.json.JSONObject.quote(t));
        sb.append("};");
        return sb.toString();
    }

    /* ---------------- 静态嵌套类（d8 约束） ---------------- */

    private static final class Job {
        final String code;
        final long timeoutMs;
        final CountDownLatch latch = new CountDownLatch(1);
        volatile String result;

        Job(String code, long timeoutMs) {
            this.code = code;
            this.timeoutMs = timeoutMs;
        }

        void finish(String r) {
            if (latch.getCount() > 0) {
                result = r;
                latch.countDown();
            }
        }
    }

    private static final class Submit implements Runnable {
        private final Job mJob;

        Submit(Job job) {
            mJob = job;
        }

        @Override
        public void run() {
            submit(mJob);
        }
    }

    /* 裸 ValueCallback：d8 8.2.2 对 ValueCallback<String> 的内部崩溃（见 AgentMain）。 */
    @SuppressWarnings("rawtypes")
    private static final class Cb implements android.webkit.ValueCallback {
        private final Job mJob;

        Cb(Job job) {
            mJob = job;
        }

        @Override
        public void onReceiveValue(Object value) {
            mJob.finish(value instanceof String ? (String) value : String.valueOf(value));
        }
    }

    private static final class Client extends WebViewClient {
        @Override
        public void onPageFinished(WebView view, String url) {
            sReady = true;
            while (!QUEUE.isEmpty()) eval(QUEUE.poll());
        }
    }

    private AgentJsHost() {
    }
}

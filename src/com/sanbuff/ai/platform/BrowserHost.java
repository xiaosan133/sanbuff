package com.sanbuff.ai.platform;

import android.webkit.WebView;

import com.sanbuff.ai.agent.TaskBackend;

/** 平台层需要的浏览器能力端口；由宿主实现并注入（platform 不直接依赖宿主类）。 */
public interface BrowserHost {
    /** 当前 AI 浏览器页的 WebView；未打开返回 null。 */
    WebView activeWebView();

    /** 在页面里求值，返回结果串（失败以 ERR 开头）。 */
    String evalJs(WebView wv, String code, long timeoutMs);

    /** 截图到 out；成功返回 "ok"。 */
    String screenshot(WebView wv, java.io.File out);

    /** 该 WebView 对应的任务后端。 */
    TaskBackend newTaskBackend(WebView wv);
}

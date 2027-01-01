package com.sanbuff.vdesk.agent;

import android.webkit.WebView;


/** com.sanbuff.Sdk.BrowserHost 的宿主实现（BrowserAgent / BrowserTaskBackend 是 UI 侧能力）。 */
public final class VdeskBrowserHost implements com.sanbuff.Sdk.BrowserHost {
    @Override
    public WebView activeWebView() {
        return BrowserAgent.activeWebView();
    }

    @Override
    public String evalJs(WebView wv, String code, long timeoutMs) {
        return BrowserAgent.evalJs(wv, code, timeoutMs);
    }

    @Override
    public String screenshot(WebView wv, java.io.File out) {
        return BrowserAgent.screenshot(wv, out);
    }

    @Override
    public com.sanbuff.Sdk.TaskBackend newTaskBackend(WebView wv) {
        return new BrowserTaskBackend(wv);
    }
}

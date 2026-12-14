package com.vdesk;

import android.webkit.WebView;

import com.sanbuff.ai.agent.TaskBackend;
import com.sanbuff.ai.platform.BrowserHost;

/** BrowserHost 的宿主实现（BrowserAgent / BrowserTaskBackend 是 UI 侧能力）。 */
public final class VdeskBrowserHost implements BrowserHost {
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
    public TaskBackend newTaskBackend(WebView wv) {
        return new BrowserTaskBackend(wv);
    }
}

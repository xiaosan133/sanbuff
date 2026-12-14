package com.vdesk;

import android.webkit.WebView;

import org.json.JSONObject;

import com.sanbuff.ai.agent.TaskBackend;
import com.sanbuff.ai.agent.TaskRuntime;
import com.sanbuff.ai.agent.VirtualTaskBackend;
import com.sanbuff.ai.agent.AgentRuntime;

/** 浏览器后端：命令走 BrowserAgent，指纹走页面脚本。 */
public final class BrowserTaskBackend implements TaskBackend {
    private final WebView mWv;

    public BrowserTaskBackend(WebView wv) {
        mWv = wv;
    }

    @Override public String id() {
        return "browser";
    }

    @Override public String probe() {
        return BrowserAgent.evalJs(mWv, BrowserAgent.PROBE, 8000);
    }

    @Override public String exec(String cmd) {
        return BrowserAgent.execOne(mWv, cmd);
    }

    @Override public JSONObject fp() {
        return BrowserAgent.fpWeb(mWv);
    }

    @Override public JSONObject settle(long quietMs, long maxMs) {
        return BrowserAgent.settleWeb(mWv, quietMs, maxMs);
    }

    @Override public boolean interactive(String head) {
        return TaskRuntime.BROWSER_INTERACTIVE.contains(head);
    }

    @Override public boolean containsText(String text) {
        String r = BrowserAgent.evalJs(mWv, "!!(document.body&&document.body.innerText.indexOf("
                + JSONObject.quote(text) + ")>=0)", 6000);
        return r != null && "true".equals(r.replace("\"", "").trim());
    }

    @Override public boolean selectorExists(String css) {
        String r = BrowserAgent.evalJs(mWv, "document.querySelector(" + JSONObject.quote(css)
                + ")!=null", 6000);
        return r != null && "true".equals(r.replace("\"", "").trim());
    }

    @Override public String platform() {
        return "browser";
    }

    @Override public TaskBackend handoffAfter(String action, String result) {
        if (action == null || result == null) return null;
        if (!action.startsWith("vopen ") || !result.startsWith("OK")) return null;
        String rest = action.substring(6).trim();
        int sp = rest.indexOf(' ');
        String pkg = sp > 0 ? rest.substring(0, sp) : rest;
        String prof = sp > 0 ? rest.substring(sp + 1).trim() : "";
        if (prof.isEmpty()) prof = "p0";
        String key = AgentRuntime.keyOf(pkg, prof);
        if (AgentRuntime.resolveTarget(key) == null && AgentRuntime.resolveTarget(pkg) == null) return null;
        return new VirtualTaskBackend(key);
    }

    @Override public String hint() {
        return "后端=browser。动作：goto <url> / clicktext <文本> / click <x> <y> / type <css选择器> <文本>"
                + " / scroll / scrollinto / back / js <代码> / vopen <包名> [设备id]（打开虚拟应用，"
                + "用户说打开某应用时用它，应用名优先于同名站点，明确说网页/网站才用 goto）；"
                + "观察：text <css> / probe / fp / skill <名>；"
                + "浏览器抓包（页面自身请求）：netlog [n] [api|media|doc]（自动分类：A=接口/M=媒体/D=文档）、"
                + "netreq [n]（fetch/XHR 含 POST body）、"
                + "netjson [n]（统一 JSONL）、fetchurl/posturl（重放取正文）；"
                + "目标侧 TLS 抓包用 cap …（自动转发到虚拟目标），已入库的用 capq/capget 查"
                + "（找媒体：capq --ctype video，或 --url video/mp4）。"
                + "底层能力细节可查：apidoc [关键字]。应用管理：vopen <包名> [设备id]（默认 p0）。";
    }
}

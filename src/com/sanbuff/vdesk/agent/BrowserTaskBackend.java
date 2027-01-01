package com.sanbuff.vdesk.agent;

import android.webkit.WebView;

import org.json.JSONObject;

import com.sanbuff.sdk.ai.agent.TaskRuntime;
import com.sanbuff.sdk.ai.agent.VirtualTaskBackend;
import com.sanbuff.sdk.ai.agent.AgentRuntime;

/** 浏览器后端：命令走 BrowserAgent，指纹走页面脚本。 */
public final class BrowserTaskBackend implements com.sanbuff.Sdk.TaskBackend {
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
        String deny = VdeskAgentSecurity.check(cmd);
        if (deny != null) return deny;
        return BrowserAgent.execOne(mWv, cmd);
    }

    @Override public JSONObject fp() {
        return BrowserAgent.fpWeb(mWv);
    }

    @Override public JSONObject settle(long quietMs, long maxMs) {
        return BrowserAgent.settleWeb(mWv, quietMs, maxMs);
    }

    @Override public boolean interactive(String head) {
        return TaskRuntime.isInteractiveCommand(head);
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

    @Override public com.sanbuff.Sdk.TaskBackend handoffAfter(String action, String result) {
        if (action == null || result == null) return null;
        if (!action.startsWith("vopen ") || !result.startsWith("OK")) return null;
        String rest = action.substring(6).trim();
        String[] toks = rest.split("\\s+");
        String pkg = toks[0];
        String prof = "p0";
        for (int k = 1; k < toks.length; k++) {
            String t = toks[k];
            if (t.isEmpty() || "capture".equalsIgnoreCase(t) || "--capture".equalsIgnoreCase(t)) continue;
            prof = t;
        }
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
                + "插件能力（抓包等）使用 mcp__plugin__* 工具及插件自报文档，参数以工具清单/插件文档为准；"
                + "底层能力细节可查：apidoc [关键字]。应用管理：vopen <包名> [设备id]（默认 p0）。";
    }
}

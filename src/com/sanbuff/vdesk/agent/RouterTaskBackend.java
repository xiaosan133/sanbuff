package com.sanbuff.vdesk.agent;

import com.sanbuff.sdk.ai.agent.AgentRuntime;
import com.sanbuff.sdk.ai.agent.AgentSkillStore;
import com.sanbuff.sdk.ai.agent.ResolvedSkill;
import com.sanbuff.sdk.ai.agent.VirtualTaskBackend;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 统一路由后端：模型按动作类型选择能力，宿主/插件/虚拟目标由这里分发。
 * 屏幕动作 → 当前虚拟目标；mcp__plugin__/ptool/host 命令 → 主进程；
 * vopen 成功后自动把后续屏幕动作切到新目标；target <id> 可手动切换。
 */
public final class RouterTaskBackend implements com.sanbuff.Sdk.TaskBackend {
    private static final java.util.HashSet<String> SCREEN = new java.util.HashSet<String>();

    static {
        String[] a = {"dump", "click", "type", "swipe", "back", "lua", "shot", "shotpx",
                "fpdump", "dumps", "dumpget", "dumpsclear", "cap"};
        for (String s : a) SCREEN.add(s);
    }

    private final HostTaskBackend mHost = new HostTaskBackend();
    private String mTarget = "";
    private VirtualTaskBackend mVirt;

    public interface ShowShotHandler {
        String showShot(String target, String args);
    }

    public interface ShotPathResolver {
        String resolveShotPath(String target, String rawArg);
    }

    private ShowShotHandler mShowShot;
    private ShotPathResolver mShotPath;
    private com.sanbuff.Sdk.TaskBackend mBrowser;
    private static final java.util.HashSet<String> BROWSER_ONLY = new java.util.HashSet<String>();

    static {
        String[] b = {"goto", "navigate", "clicktext", "scroll", "scrollinto", "waitfor",
                "text", "waitidle", "netlog", "netreq", "netjson", "fetchurl", "posturl"};
        for (String s : b) BROWSER_ONLY.add(s);
    }

    public void setBrowserBackend(com.sanbuff.Sdk.TaskBackend b) {
        mBrowser = b;
    }

    public void setShowShotHandler(ShowShotHandler h) {
        mShowShot = h;
    }

    public void setShotPathResolver(ShotPathResolver r) {
        mShotPath = r;
    }

    public String target() {
        return mTarget;
    }

    public RouterTaskBackend(String initialTarget) {
        setTarget(initialTarget);
    }

    private void setTarget(String key) {
        mTarget = key == null ? "" : key.trim();
        mVirt = mTarget.isEmpty() ? null : new VirtualTaskBackend(mTarget);
    }

    @Override
    public String id() {
        return "router";
    }

    @Override
    public String platform() {
        return "router";
    }

    @Override
    public String probe() {
        JSONObject o = new JSONObject();
        try {
            o.put("backend", "router");
            o.put("target", mTarget);
            JSONArray keys = new JSONArray();
            try {
                String[] ks = com.sanbuff.sdk.ai.platform.AgentTargets.keys();
                for (String k : ks) {
                    if (k != null && !k.isEmpty()) keys.put(k);
                }
            } catch (Throwable ignored) {
            }
            o.put("availableTargets", keys);
            if (mVirt != null) {
                JSONObject vp = null;
                try {
                    vp = new JSONObject(mVirt.probe());
                } catch (Throwable ignored) {
                }
                if (vp != null) {
                    if (vp.has("activity")) o.put("activity", vp.opt("activity"));
                    if (vp.has("snapshot")) o.put("snapshot", vp.opt("snapshot"));
                    if (vp.has("nodes")) o.put("nodes", vp.opt("nodes"));
                }
                o.put("screen", true);
            } else {
                o.put("screen", false);
                o.put("note", "当前没有虚拟目标在运行；可使用 pluginTools 插件工具 / host 技能 / 宿主命令，"
                        + "或 vopen <包名> 打开虚拟目标后继续屏幕操作");
            }
            try {
                JSONObject hp = new JSONObject(mHost.probe());
                o.put("pluginTools", hp.optJSONArray("pluginTools"));
            } catch (Throwable ignored) {
            }
            if (mBrowser != null) {
                try {
                    JSONObject bp = new JSONObject(mBrowser.probe());
                    for (java.util.Iterator<String> bi = bp.keys(); bi.hasNext(); ) {
                        String k = bi.next();
                        if (!o.has(k)) o.put(k, bp.get(k));
                    }
                    o.put("browser", true);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    @Override
    public String hint() {
        return "后端=router（统一路由：由你选择动作，系统按动作类型分发）。\n"
                + "1) 虚拟目标屏幕动作（有 target 时）：dump / probe / click <节点号> / "
                + "type <节点号> <文本> / swipe / back / lua <代码> / shot <png> / skill <virtual技能>；"
                + "节点号来自页面状态 nodes 的 i 字段。\n"
                + "2) 插件工具：直接写 `mcp__plugin__<工具名> <JSON参数>`（清单见 pluginTools）；"
                + "需要把当前目标界面截屏展示到聊天页时用 `showshot`；"
                + "关闭当前应用用 `suicide`，成功后目标已退出，不要再次 vopen，直接结束任务；"
                + "也可 mcpcall mcp__plugin__<工具> <json> / ptool <工具> <json>。\n"
                + "3) 宿主技能/命令：`skill <名> <参数>`、tools / apidoc / routes / obs / http / mem* 等；"
                + "知识库：kb（索引）/ kbsearch <关键词> [sites|roles|playbooks]（混合检索）/ "
                + "site <名> / role <名> / playbook <名>（取正文）。\n"
                + "4) 目标切换：`target <目标id|包名>` 切换当前虚拟目标；`target list` 查看可用目标；"
                + "`vopen <包名> [设备id]` 打开虚拟应用并自动切到该目标。\n"
                + (mBrowser == null ? ""
                : "5) 内置浏览器：`goto <url>`（用户说打开某网站/百度等时用完整网址）、"
                + "clicktext <文本>、click <x> <y>、type <css> <文本>、scroll <px|down|up>、"
                + "back、js <代码>、text <css>、probe / fp、netlog / netreq / netjson / fetchurl；"
                + "`showbrowser` 切回内置浏览器。\n")
                + "当前目标: " + (mTarget.isEmpty() ? "（无）" : mTarget);
    }

    @Override
    public String exec(String cmd) {
        String c = cmd == null ? "" : cmd.trim();
        if (c.isEmpty()) return "ERR empty";
        String deny = VdeskAgentSecurity.check(c);
        if (deny != null) return deny;
        String head = c.split("\\s+")[0];
        if ("target".equals(head)) return switchTarget(c.length() > 6 ? c.substring(6).trim() : "");
        if ("vopen".equals(head)) return runVopen(c);
        if ("suicide".equals(head) || "exit".equals(head)) {
            if (mVirt == null) return "ERR 当前没有虚拟目标";
            String r = mVirt.exec(c);
            setTarget("");
            return r;
        }
        if ("showshot".equals(head)) {
            if (mShowShot == null) return "ERR showshot 不可用";
            return mShowShot.showShot(mTarget, c.length() > 8 ? c.substring(8).trim() : "");
        }
        if ("showbrowser".equals(head)) {
            if (mBrowser == null) return "ERR 当前没有内置浏览器后端";
            return mHost.exec(c);
        }
        if ("browser".equals(head)) {
            if (mBrowser == null) return "ERR 当前没有内置浏览器后端";
            String rest = c.length() > 7 ? c.substring(7).trim() : "";
            if (rest.isEmpty()) return "ERR 用法: browser <cmd>";
            return mBrowser.exec(rest);
        }
        if (BROWSER_ONLY.contains(head)) {
            if (mBrowser == null) return "ERR 当前没有内置浏览器后端（工作台模式下可用）";
            return mBrowser.exec(c);
        }
        if ("js".equals(head)) {
            if (mBrowser != null) return mBrowser.exec(c);
            if (mVirt != null) return mVirt.exec(c);
            return mHost.exec(c);
        }
        if ("skill".equals(head)) return runSkill(c.length() > 6 ? c.substring(6).trim() : "");
        if (head.startsWith("mcp__") || "ptool".equals(head)) return mHost.exec(c);
        if ("probe".equals(head) || "page".equals(head)) {
            if (mVirt != null) {
                try {
                    return mVirt.probe();
                } catch (Throwable t) {
                    return "ERR probe: " + t;
                }
            }
            if (mBrowser != null) return mBrowser.probe();
            return probe();
        }
        if (SCREEN.contains(head)) {
            if (mVirt == null) {
                if (mBrowser != null && ("click".equals(head) || "type".equals(head)
                        || "back".equals(head))) {
                    return mBrowser.exec(c);
                }
                return "ERR 当前没有虚拟目标：可先 vopen <包名> 或用 target <id> 选择，"
                        + "或改用插件工具 mcp__plugin__*";
            }
            if (("shot".equals(head) || "shotpx".equals(head)) && mShotPath != null) {
                String rest = c.length() > head.length() ? c.substring(head.length()).trim() : "";
                String abs = mShotPath.resolveShotPath(mTarget, rest);
                if (abs != null && !abs.isEmpty()) return mVirt.exec(head + " " + abs);
            }
            return mVirt.exec(c);
        }
        return mHost.exec(c);
    }

    private String switchTarget(String rest) {
        if (rest.isEmpty() || "list".equals(rest)) {
            JSONArray arr = new JSONArray();
            try {
                String[] ks = com.sanbuff.sdk.ai.platform.AgentTargets.keys();
                for (String k : ks) arr.put(k);
            } catch (Throwable ignored) {
            }
            JSONObject o = new JSONObject();
            try {
                o.put("current", mTarget);
                o.put("targets", arr);
            } catch (Throwable ignored) {
            }
            return o.toString();
        }
        String key = null;
        try {
            key = com.sanbuff.sdk.ai.platform.AgentTargets.resolveTarget(rest);
        } catch (Throwable ignored) {
        }
        if (key == null || key.isEmpty()) {
            try {
                key = AgentRuntime.resolveTarget(rest);
            } catch (Throwable ignored) {
            }
        }
        if (key == null || key.isEmpty()) return "ERR 未找到目标: " + rest;
        setTarget(key);
        return "target=" + key;
    }

    private String runVopen(String c) {
        String out = mHost.exec(c);
        if (out != null && out.startsWith("OK")) {
            String rest = c.length() > 6 ? c.substring(6).trim() : "";
            String[] toks = rest.split("\\s+");
            String pkg = toks.length > 0 ? toks[0] : "";
            String prof = "p0";
            for (int k = 1; k < toks.length; k++) {
                String t = toks[k];
                if (t.isEmpty() || "capture".equalsIgnoreCase(t) || "--capture".equalsIgnoreCase(t)) continue;
                prof = t;
            }
            String key = AgentRuntime.keyOf(pkg, prof);
            String resolved = null;
            try {
                resolved = com.sanbuff.sdk.ai.platform.AgentTargets.resolveTarget(key);
            } catch (Throwable ignored) {
            }
            if (resolved == null || resolved.isEmpty()) resolved = key;
            setTarget(resolved);
            return out + "（已切换目标: " + resolved + "）";
        }
        return out;
    }

    private String runSkill(String rest) {
        if (rest.isEmpty()) return "ERR 用法: skill <名> [@版本] [参数]";
        int sp = rest.indexOf(' ');
        String id = sp > 0 ? rest.substring(0, sp) : rest;
        String arg = sp > 0 ? rest.substring(sp + 1).trim() : "";
        int version = 0;
        int at = id.lastIndexOf('@');
        if (at > 0) {
            try {
                version = Integer.parseInt(id.substring(at + 1));
            } catch (Throwable ignored) {
            }
            if (version > 0) id = id.substring(0, at);
        }
        ResolvedSkill sk = AgentSkillStore.resolve(id, version);
        if (sk == null) return mHost.runSkill(rest);
        String pf = sk.platform();
        boolean virtualLike = "virtual".equals(pf) || ("any".equals(pf) && "lua".equals(sk.lang()));
        if (virtualLike) {
            if (mVirt == null) return "ERR 当前没有虚拟目标，无法执行 virtual 技能: " + id;
            return mVirt.runSkill(id, version, arg);
        }
        if ("host".equals(pf) || "any".equals(pf)) return mHost.runSkill(rest);
        if ("browser".equals(pf)) return "ERR 技能平台不符(router 不支持 browser): " + id;
        return mHost.runSkill(rest);
    }

    @Override
    public JSONObject fp() {
        if (mVirt != null) {
            try {
                JSONObject v = mVirt.fp();
                if (v != null) return v;
            } catch (Throwable ignored) {
            }
        }
        if (mBrowser != null) {
            try {
                JSONObject b = mBrowser.fp();
                if (b != null) return b;
            } catch (Throwable ignored) {
            }
        }
        try {
            JSONObject o = new JSONObject();
            o.put("url", "host");
            o.put("title", "host");
            o.put("n", 0);
            o.put("h", "host");
            return o;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public JSONObject settle(long quietMs, long maxMs) {
        if (mVirt != null) {
            try {
                JSONObject v = mVirt.settle(quietMs, maxMs);
                if (v != null) return v;
            } catch (Throwable ignored) {
            }
        }
        if (mBrowser != null) {
            try {
                JSONObject b = mBrowser.settle(quietMs, maxMs);
                if (b != null) return b;
            } catch (Throwable ignored) {
            }
        }
        return fp();
    }

    @Override
    public boolean interactive(String head) {
        return true;
    }

    @Override
    public boolean containsText(String text) {
        if (mVirt != null) {
            try {
                return mVirt.containsText(text);
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    @Override
    public boolean selectorExists(String css) {
        return false;
    }

    @Override
    public boolean stateless() {
        return mVirt == null;
    }

    @Override
    public boolean statelessFor(String action) {
        String c = action == null ? "" : action.trim();
        if (c.isEmpty()) return true;
        String head = c.split("\\s+")[0];
        if ("vopen".equals(head) || "target".equals(head)) return true;
        if ("showshot".equals(head)) return true;
        if (head.startsWith("mcp__") || "ptool".equals(head)
                || "mcpcall".equals(head) || "mcp".equals(head) || "mcpjob".equals(head)) return true;
        if ("skill".equals(head)) {
            String rest = c.length() > 6 ? c.substring(6).trim() : "";
            int sp = rest.indexOf(' ');
            String id = sp > 0 ? rest.substring(0, sp) : rest;
            int version = 0;
            int at = id.lastIndexOf('@');
            if (at > 0) {
                try {
                    version = Integer.parseInt(id.substring(at + 1));
                } catch (Throwable ignored) {
                }
                if (version > 0) id = id.substring(0, at);
            }
            ResolvedSkill sk = AgentSkillStore.resolve(id, version);
            if (sk != null) {
                String pf = sk.platform();
                if ("host".equals(pf) || ("any".equals(pf) && !"lua".equals(sk.lang()))) return true;
                if ("virtual".equals(pf) || "any".equals(pf)) return mVirt == null;
            }
            return true;
        }
        if (SCREEN.contains(head) || "probe".equals(head) || "page".equals(head)) return mVirt == null;
        return true;
    }

    @Override
    public com.sanbuff.Sdk.TaskBackend handoffAfter(String action, String result) {
        return null;
    }
}

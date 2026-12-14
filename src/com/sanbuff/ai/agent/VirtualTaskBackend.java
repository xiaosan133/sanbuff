package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;


/** 虚拟目标后端：采集在目标进程（dump），判定在主进程（本类与 TaskRuntime）。 */
public final class VirtualTaskBackend implements TaskBackend {
    private static final java.util.HashSet<String> INTERACTIVE = new java.util.HashSet<String>();

    static {
        String[] a = {"click", "type", "swipe", "back", "skill", "vopen", "suicide", "lua"};
        for (String s : a) INTERACTIVE.add(s);
    }

    private final String mTarget;

    public VirtualTaskBackend(String target) {
        mTarget = target;
    }

    @Override public String id() {
        return "virtual:" + mTarget;
    }

    private String dump() {
        return AgentRuntime.execOn(mTarget, "dump");
    }

    /** 宿主（主进程）命令：即使当前后端是 virtual，也必须由 AgentHub 执行
     *  （抓包库/目标列表/obs/http 等在主进程；发给目标执行器会“不认识”）。 */
    private static final java.util.HashSet<String> HOST = new java.util.HashSet<String>();

    static {
        String[] a = {"capq", "capget", "targets", "obs", "http", "apidoc", "vopen",
                "dbstat", "vacuum", "prune", "suicide", "shell"};
        for (String x : a) HOST.add(x);
    }

    /** 直通执行：只用目标进程本来就有的命令，不做方言翻译（选什么命令由 LLM 决定）。 */
    @Override public String exec(String cmd) {
        if (cmd == null) return "ERR empty";
        String c = cmd.trim();
        {   /* 宿主命令先路由回 AgentHub（capq/capget/targets/obs/http/apidoc/vopen…） */
            String h = c.split(" ")[0];
            if (HOST.contains(h)) return AgentRuntime.exec(c);
        }
        String head = c.split(" ")[0];
        if ("probe".equals(head) || "page".equals(head) || "dump".equals(head)) return dump();
        if ("fp".equals(head)) {
            JSONObject f = fp();
            return f == null ? "ERR fp null" : f.toString();
        }
        if ("skill".equals(head)) {
            String rest = c.length() > 6 ? c.substring(6).trim() : "";
            int sp = rest.indexOf(' ');
            String id = sp > 0 ? rest.substring(0, sp) : rest;
            String arg = sp > 0 ? rest.substring(sp + 1) : "";
            int version = 0;
            int at = id.lastIndexOf('@');
            if (at > 0) {
                try { version = Integer.parseInt(id.substring(at + 1)); } catch (Throwable ignored) { }
                id = id.substring(0, at);
            }
            return runSkill(id, version, arg);
        }
        if ("shot".equals(head) || "shotpx".equals(head)) return AgentRuntime.execOn(mTarget, c);   /* 观察：进程内截屏写 PNG */
        if ("lua".equals(head)) return AgentRuntime.execOn(mTarget, c);   /* 内联 Lua（目标进程） */
        if ("cap".equals(head)) return AgentRuntime.execOn(mTarget, c);   /* 抓包模块：cap scan 扫 SSL_* 导出 */
        if ("suicide".equals(head) || "exit".equals(head)) return AgentRuntime.execOn(mTarget, c);  /* 目标自杀（先回收池槽） */
        if ("dumps".equals(head) || "dumpget".equals(head) || "dumpsclear".equals(head))
            return AgentRuntime.execOn(mTarget, c);                       /* dump 缓存（目标进程内） */
        if ("capq".equals(head) || "capget".equals(head))
            return AgentRuntime.exec(c);                                  /* 抓包库查询（主进程 SQLite） */
        if ("vopen".equals(head)) return AgentRuntime.exec(c);            /* 打开虚拟应用（宿主本地命令） */
        if (INTERACTIVE.contains(head)) {
            String r = AgentRuntime.execOn(mTarget, c);
            if (r != null && r.startsWith("ERR") && (r.contains("节点") || r.contains("快照")))
                return r + "（节点号可能过期：先 dump 重新取 i 再操作）";
            return r;
        }
        return "ERR 虚拟目标不支持该命令: " + head
                + "。可用：dump / click <节点号> / type <节点号> <文本> / swipe … / back / shot / "
                + "lua <代码> / cap … / capq [过滤] / capget <id> [off] [len] / "
                + "dumps / dumpget <i> [off] [len] / skill <名>；"
                + "先 dump 拿节点树，能力细节见 apidoc。";
    }

    /** 解析并执行一个技能（本地层 / 缓存 / 旁路拉取）。 */
    public String runSkill(String id, int version, String arg) {
        ResolvedSkill sk = AgentSkillStore.resolve(id, version);
        if (sk == null) return "ERR 技能不可用（本地无且拉取失败）: " + id;
        String pf = sk.platform();
        if (!"virtual".equals(pf) && !"any".equals(pf))
            return "ERR 技能平台不符: " + id + "（platform=" + pf + "）";
        String code = sk.code;
        if (code == null || code.isEmpty()) return "ERR no skill code: " + id;
        if ("lua".equals(sk.lang())) {
            String path = AgentSkillStore.writeTemp(sk.name, code, "lua");
            if (path == null) return "ERR 无法写入 lua 脚本: " + sk.name;
            return AgentRuntime.execOn(mTarget, "luaskill " + path
                    + (arg.isEmpty() ? "" : " " + arg));
        }
        StringBuilder out = new StringBuilder();
        String[] lines = code.split("\\r?\\n");
        int lineNo = 0;
        for (String line : lines) {
            lineNo++;
            String ln = line.trim();
            if (ln.isEmpty() || ln.startsWith("#")) continue;
            ln = ln.replace("$ARG", arg);
            String[] parts = arg.isEmpty() ? new String[0] : arg.split("\\s+");
            for (int i = 0; i < parts.length; i++) ln = ln.replace("$" + (i + 1), parts[i]);
            String lh = ln.split(" ")[0];
            if (!INTERACTIVE.contains(lh))
                return "ERR 技能第 " + lineNo + " 行不是原生命令: " + lh;
            String r = AgentRuntime.execOn(mTarget, ln);
            out.append(lineNo).append(" ").append(r == null ? "ERR" : r).append('\n');
            if (r == null || r.startsWith("ERR")) return out.toString();
        }
        return out.length() == 0 ? "ERR 技能为空" : out.toString().trim();
    }

    /** 给模型看的 UI 摘要：activity + 前 40 个可见节点（含 index/class/text/bounds/可点击/可输入）。 */
    @Override public String probe() {
        String d = dump();
        if (d == null || d.startsWith("ERR")) return d;
        try {
            JSONObject o = new JSONObject(d);
            JSONArray nodes = o.optJSONArray("nodes");
            JSONArray out = new JSONArray();
            for (int i = 0; nodes != null && i < nodes.length() && out.length() < 40; i++) {
                JSONObject nd = nodes.optJSONObject(i);
                if (nd == null || nd.optInt("v", 0) != 0) continue;
                JSONObject n = new JSONObject();
                n.put("i", nd.optInt("i", -1));
                n.put("c", nd.optString("c", ""));
                String t = nd.optString("t", "");
                if (t.isEmpty()) t = nd.optString("d", "");
                if (t.length() > 40) t = t.substring(0, 40);
                n.put("t", t);
                n.put("b", nd.optJSONArray("b"));
                if (nd.optInt("k", 0) != 0) n.put("clickable", true);
                if (nd.optInt("e", 0) != 0) n.put("editable", true);
                out.put(n);
            }
            JSONObject brief = new JSONObject();
            brief.put("backend", id());
            brief.put("activity", o.optString("activity", ""));
            brief.put("snapshot", o.optInt("snapshot", 0));
            brief.put("nodes", out);
            return brief.toString();
        } catch (Throwable t) {
            return d;
        }
    }

    /** dump → UI 指纹：可见节点的 class|text|坐标桶 排序后哈希。 */
    @Override public JSONObject fp() {
        String d = dump();
        if (d == null || d.startsWith("ERR")) return null;
        try {
            JSONObject o = new JSONObject(d);
            JSONArray nodes = o.optJSONArray("nodes");
            java.util.ArrayList<String> parts = new java.util.ArrayList<String>();
            int n = 0;
            for (int i = 0; nodes != null && i < nodes.length() && parts.size() < 80; i++) {
                JSONObject nd = nodes.optJSONObject(i);
                if (nd == null) continue;
                if (nd.optInt("v", 0) != 0) continue;
                JSONArray b = nd.optJSONArray("b");
                int x = b == null ? 0 : b.optInt(0);
                int y = b == null ? 0 : b.optInt(1);
                int w = b == null ? 0 : b.optInt(2);
                int h = b == null ? 0 : b.optInt(3);
                if (w <= 0 || h <= 0) continue;
                String cls = nd.optString("c", "");
                String t = nd.optString("t", "");
                if (t.isEmpty()) t = nd.optString("d", "");
                parts.add(cls + "|" + (t.length() > 40 ? t.substring(0, 40) : t)
                        + "|" + (x / 40) + "|" + (y / 40));
                n++;
            }
            java.util.Collections.sort(parts);
            long hash = 0x811c9dc5L;
            String joined = parts.toString();
            for (int i = 0; i < joined.length(); i++) {
                hash ^= joined.charAt(i);
                hash = (hash * 0x01000193L) & 0xFFFFFFFFL;
            }
            JSONObject out = new JSONObject();
            out.put("url", "virtual://" + mTarget);
            out.put("title", o.optString("activity", ""));
            out.put("n", n);
            out.put("h", Long.toHexString(hash));
            out.put("snapshot", o.optInt("snapshot", 0));
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override public JSONObject settle(long quietMs, long maxMs) {
        long end = System.currentTimeMillis() + maxMs;
        JSONObject last = null;
        long lastChange = System.currentTimeMillis();
        while (System.currentTimeMillis() < end) {
            JSONObject cur = fp();
            if (cur != null) {
                if (last == null || !cur.optString("h").equals(last.optString("h"))
                        || cur.optInt("snapshot") != last.optInt("snapshot")) {
                    last = cur;
                    lastChange = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - lastChange >= quietMs) {
                    return cur;
                }
            }
            try { Thread.sleep(120); } catch (InterruptedException e) { break; }
        }
        return last != null ? last : fp();
    }

    @Override public boolean interactive(String head) {
        return INTERACTIVE.contains(head);
    }

    @Override public boolean containsText(String text) {
        String d = dump();
        if (d == null || text == null || text.isEmpty()) return false;
        return d.contains(text);
    }

    @Override public boolean selectorExists(String css) {
        return false;          /* 虚拟目标是 UI 树，没有 CSS 选择器 */
    }

    @Override public String hint() {
        return "后端=virtual。优先用技能（platform=virtual，见技能索引）："
                + "skill v_click <节点号> / skill v_fill <节点号> <文本> / "
                + "skill v_swipe <x1> <y1> <x2> <y2> [ms] / skill v_tap <x> <y> / skill v_back。"
                + "原生命令 click/type/swipe/back 仍可用；观察用 dump（或 probe）拿节点树，"
                + "节点号来自 probe 的 i 字段。底层能力细节可查：apidoc [关键字]。\n"
                + "应用管理：vopen <包名> [设备id] 打开虚拟应用（不指定设备默认 p0）；"
                + "suicide 让当前目标自行退出（先回收池槽）。";
    }

    @Override public String platform() {
        return "virtual";
    }

    @Override public TaskBackend handoffAfter(String action, String result) {
        return null;
    }
}

package com.sanbuff.ai.agent;


import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URL;
import java.util.HashSet;

/**
 * 爬虫编排：
 *   1) probe 当前页面；按站点查已保存的 scraper（files/agent_skills/<site>.js）；
 *   2) 没有就让 LLM 写一段 JS（跑在目标 WebView 里），试跑失败把错误回喂修复；
 *   3) 成功后落盘复用；
 *   4) 逐页执行 scraper → 去重 → 点 next → waitidle，直到无 next / URL 不变 / 页数上限；
 *   5) 全量落盘 files/agent_crawl_<ts>.json，返回摘要 + 前若干条。
 */
public final class AgentCrawler {
    private static final String TAG = "AgentCrawl";
    private static final int MAX_ITEMS_RETURN = 10;
    private static final int AUTHOR_ATTEMPTS = 3;

    private static final String AUTHOR_SYS =
            "你是网页爬虫工程师。只输出一段 JS 代码（IIFE），在当前页面执行后返回"
            + "{items:[{...}, ...], next:\"下一页按钮的 CSS 选择器\" 或 null}。"
            + "items 里的对象字段按任务需要提取；next 只给选择器字符串，不要输出解释或 Markdown。";

    public static String runCrawl(String goal, int maxPages) {
        String probe = AgentRuntime.exec(AgentRuntime.kernel().actionCommand("page", ""));
        if (probe == null || !probe.startsWith("{")) return "ERR probe failed: " + probe;

        String site = siteKey(probe);
        String name = AgentSkillStore.findForSite(site);
        String js = name == null ? null : AgentSkillStore.readCode(name);
        if (js == null || js.isEmpty()) {
            js = authorSkill(goal, probe);
            if (js == null) return "ERR 自动编写 scraper 失败";
            name = site;
            AgentSkillStore.saveCode(name, js, site, goal);
            AgentLog.e(TAG, "scraper 已生成并注册: " + name);
        } else {
            AgentLog.e(TAG, "复用已注册 scraper: " + name);
        }

        JSONArray items = new JSONArray();
        HashSet<String> seen = new HashSet<String>();
        int pages = 0;
        String stop = "";

        for (int p = 0; p < maxPages; p++) {
            String r = AgentRuntime.exec(AgentRuntime.kernel().actionCommand("js", js));
            if (r == null || !r.startsWith("{")) {
                stop = "scraper 结果异常: " + trim(r, 200);
                break;
            }
            JSONObject o;
            try {
                o = new JSONObject(r);
            } catch (Throwable t) {
                stop = "scraper 非 JSON";
                break;
            }
            JSONArray its = o.optJSONArray("items");
            if (its != null) {
                for (int i = 0; i < its.length(); i++) {
                    String k = its.opt(i).toString();
                    if (seen.add(k)) items.put(its.opt(i));
                }
            }
            pages++;

            String next = o.optString("next", "");
            if (next == null || next.isEmpty() || "null".equals(next)) {
                stop = "没有下一页";
                break;
            }
            String before = currentUrl();
            String click = "(function(){var e=document.querySelector("
                    + JSONObject.quote(next)
                    + ");if(!e)return false;e.click();return true;})()";
            String cr = AgentRuntime.exec(AgentRuntime.kernel().actionCommand("js", click));
            if (!"true".equals(cr)) {
                stop = "next 选择器没命中: " + next;
                break;
            }
            /* 点击是异步导航：直接 waitidle 会在导航开始前就判"已稳定" ⇒ 轮询等 URL 变。 */
            String after = waitUrlChange(before, 6000);
            if (after == null || after.equals(before)) {
                stop = "点击后 URL 未变化";
                break;
            }
            AgentRuntime.exec(AgentRuntime.kernel().actionCommand("idle", "4000 300"));
        }

        if (items.length() > 0) {
            AgentSkillStore.markOk(name, items.optJSONObject(0));
        } else {
            AgentSkillStore.markBroken(name);
            if (stop.isEmpty()) stop = "items 为空，标记 broken";
        }

        String file = "agent_crawl_" + (System.currentTimeMillis() / 1000) + ".json";
        String saved = writeFile(file, items.toString());
        if (saved != null && !saved.startsWith("ERR")) file = saved;

        try {
            JSONObject out = new JSONObject();
            out.put("skill", name);
            out.put("pages", pages);
            out.put("count", items.length());
            out.put("file", file);
            out.put("stop", stop);
            out.put("items", head(items, MAX_ITEMS_RETURN));
            return out.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    /* ---------------- scraper 编写/修复 ---------------- */

    private static String authorSkill(String goal, String probe) {
        String sys = AUTHOR_SYS;
        String idx = AgentSkillStore.indexText();
        String user = (idx.isEmpty() ? "" : "已有技能（避免重复，参考字段风格）:\n" + idx + "\n")
                + "抓取目标: " + goal + "\n\n页面探测:\n" + trim(probe, 12000);
        for (int attempt = 0; attempt < AUTHOR_ATTEMPTS; attempt++) {
            String code = AgentLlm.complete(sys, user);
            if (code == null) return null;
            code = extractCode(code);
            if (code.isEmpty()) return null;

            String r = AgentRuntime.exec(AgentRuntime.kernel().actionCommand("js", code));
            boolean ok = false;
            if (r != null && r.startsWith("{")) {
                try {
                    JSONArray its = new JSONObject(r).optJSONArray("items");
                    ok = its != null && its.length() > 0;
                } catch (Throwable ignored) {
                }
            }
            if (ok) return code;
            user = user + "\n\n上次代码运行结果（需修复，返回 items 非空）: " + trim(r, 400);
        }
        return null;
    }

    /** 去掉 ``` 围栏/前后废话，取第一段以 ( 开头的代码。 */
    private static String extractCode(String s) {
        if (s == null) return "";
        int a = s.indexOf("```");
        if (a >= 0) {
            int b = s.indexOf('\n', a + 3);
            int e = s.indexOf("```", b + 1);
            if (b > 0 && e > b) return s.substring(b + 1, e).trim();
        }
        int p = s.indexOf("(function");
        if (p < 0) p = s.indexOf("(()");
        if (p > 0) return s.substring(p).trim();
        return s.trim();
    }

    /* ---------------- 站点/skill 存储 ---------------- */

    private static String siteKey(String probeJson) {
        try {
            String u = new JSONObject(probeJson).optString("url", "");
            String host = new URL(u).getHost();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < host.length(); i++) {
                char c = host.charAt(i);
                sb.append((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9') || c == '.' || c == '-' ? c : '_');
            }
            return sb.length() == 0 ? "unknown" : sb.toString();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    public static String listSkills() {
        return AgentSkillStore.listJson();
    }

    public static String runSkill(String name) {
        if (!AgentSkillStore.validName(name)) return "ERR bad skill name";
        String js = AgentSkillStore.readCode(name);
        if (js == null) return "ERR no skill: " + name;
        return AgentRuntime.exec(AgentRuntime.kernel().actionCommand("js", js));
    }

    public static String saveSkillCmd(String name, String js) {
        return AgentSkillStore.saveCode(name, js, null, null);
    }

    /* ---------------- 工具 ---------------- */

    private static String currentUrl() {
        String u = AgentRuntime.exec("js location.href");
        return u == null ? null : u.replace("\"", "");
    }

    private static String waitUrlChange(String before, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            String u = currentUrl();
            if (u != null && before != null && !u.equals(before)) return u;
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return currentUrl();
    }

    private static String writeFile(String name, String text) {
        try {
            return AgentRuntime.requireTransport().artifact(name, text);
        } catch (Throwable t) {
            AgentLog.e(TAG, "write " + name + " 失败: " + t);
            return null;
        }
    }

    private static JSONArray head(JSONArray a, int n) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < a.length() && i < n; i++) out.put(a.opt(i));
        return out;
    }

    private static String trim(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    private AgentCrawler() {
    }
}

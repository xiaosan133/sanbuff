package com.sanbuff.vdesk.agent;

import com.sanbuff.sdk.ai.agent.*;

import org.json.JSONObject;

/** vdesk 业务层的 Java 命令路由（由 SDK AgentRuntime 注入的 com.sanbuff.Sdk.CommandRouter）。
 *
 *  - native-first 未处理（deferred）的命令在这里分发；
 *  - 未知命令在 native 拒绝前也会先问这里（宿主可自行新增/屏蔽命令）；
 *  - 返回 null 表示未处理，交回 SDK 的通用 target 兜底/未知命令错误。
 *  SDK 不感知任何业务命令名、用法文案与错误文案。 */
public final class VdeskCommandRouter implements com.sanbuff.Sdk.CommandRouter {
    private static final String TAG = "VdeskCmdRouter";

    /** 通用页面探测：给 LLM 写 scraper 用的页面观察（选择器候选 + 正文摘要）。 */
    private static final String PROBE_JS =
            "(function(){"
            + "var links=[];var as=document.querySelectorAll('a[href]');"
            + "for(var i=0;i<as.length&&links.length<80;i++){var a=as[i];"
            + "var h=a.getAttribute('href')||'';if(!h||h.charAt(0)=='#')continue;"
            + "var t=(a.innerText||a.textContent||'').trim().slice(0,80);"
            + "if(t)links.push({t:t,h:h});}"
            + "var hs=[];var hh=document.querySelectorAll('h1,h2,h3,h4');"
            + "for(var i=0;i<hh.length&&hs.length<20;i++){"
            + "var t=(hh[i].innerText||'').trim().slice(0,100);if(t)hs.push(t);}"
            + "var btns=[];var bs=document.querySelectorAll('button,[role=button],input[type=submit]');"
            + "for(var i=0;i<bs.length&&btns.length<25;i++){var b=bs[i];"
            + "var t=(b.innerText||b.value||'').trim().slice(0,60);if(t)btns.push(t);}"
            + "var body=document.body?document.body.innerText:'';"
            + "body=body.replace(/\\s+/g,' ').slice(0,2000);"
            + "return {url:location.href,title:document.title,headings:hs,links:links,buttons:btns,text:body,"
            + "scroll:[window.scrollY,document.body?document.body.scrollHeight:0,window.innerHeight]};"
            + "})()";

    private static AgentTransport requireTransport() { return AgentRuntime.requireTransport(); }
    private static TaskStore requireTaskStore() { return AgentRuntime.requireTaskStore(); }
    private static MemoryStore requireMemoryStore() { return AgentRuntime.requireMemoryStore(); }
    private static SkillStore requireSkillStore() { return AgentRuntime.requireSkillStore(); }
    private static com.sanbuff.sdk.ai.platform.NativeAgentKernel kernel() { return AgentRuntime.kernel(); }
    private static String currentUser() { return AgentRuntime.currentUser(); }
    private static String setUser(String id) { return AgentRuntime.setUser(id); }
    private static String hostSkill(String code) { return AgentRuntime.hostSkill(code); }
    private static void setHostJs(String js) { AgentRuntime.setHostJs(js); }
    private static void setHostDump(String json) { AgentRuntime.setHostDump(json); }
    private static String targetsJson() { return AgentRuntime.targetsJson(); }

    /** 本地快捷菜单库命令（LLM 可维护；按当前屏幕指纹自动绑定）。 */
    private static String quickMenuCmd(String c) {
        String rest = c.length() > 9 ? c.substring(9).trim() : "";
        if (rest.isEmpty() || "list".equals(rest)) return QuickMenuStore.listJson();
        int sp = rest.indexOf(' ');
        String sub = sp > 0 ? rest.substring(0, sp) : rest;
        String arg = sp > 0 ? rest.substring(sp + 1).trim() : "";
        if ("get".equals(sub)) {
            if (arg.isEmpty()) return "ERR 用法: quickmenu get <名>";
            return QuickMenuStore.getJson(arg);
        }
        if ("del".equals(sub) || "delete".equals(sub)) {
            if (arg.isEmpty()) return "ERR 用法: quickmenu del <名>";
            return QuickMenuStore.deleteJson(arg);
        }
        if ("fp".equals(sub)) {
            org.json.JSONObject fp = QuickMenuStore.currentScreenFingerprint(arg);
            return fp == null ? "ERR 屏幕指纹采集失败（需要前台虚拟目标）" : fp.toString();
        }
        if ("save".equals(sub)) {
            if (arg.isEmpty()) return "ERR 用法: quickmenu save <json>";
            return QuickMenuStore.saveJson(arg);
        }
        if ("bind".equals(sub)) {
            if (arg.isEmpty()) return "ERR 用法: quickmenu bind <技能名> [args]";
            int s2 = arg.indexOf(' ');
            String name = s2 > 0 ? arg.substring(0, s2).trim() : arg;
            String args = s2 > 0 ? arg.substring(s2 + 1).trim() : "";
            return QuickMenuStore.bind(name, args);
        }
        return "ERR 用法: quickmenu [list|get <名>|del <名>|fp [目标]|save <json>|bind <技能> [args]]";
    }

    @Override
    public String exec(String cmd) {
        String c = cmd.trim();

        /* caps/session/shell/logcat/prop/dumpsys 已由 native 分发处理。 */
        /* 调试技能：诊断报告（Java 崩溃 / 主线程卡死 / native crashcap 产物）。 */
        if (c.equals("diag") || c.startsWith("diag ")) {
            return requireTransport().host(c);
        }
        /* 调试技能：进程 CPU/内存快照、Java 堆转储。 */
        if (c.equals("perf") || c.startsWith("perf ")
                || c.equals("hprof")) {
            return requireTransport().host(c);
        }
        if (c.equals("view") || c.startsWith("view ")) {
            String json = c.length() > 5 ? c.substring(5).trim() : "";
            if (json.isEmpty()) return "ERR 用法: view <json>";
            return AgentView.normalize(json);
        }
        if (c.equals("image") || c.startsWith("image ")) {
            return requireTransport().host(c);
        }
        if (c.equals("observe") || c.startsWith("observe ")) {
            String rest = c.length() > 7 ? c.substring(7).trim() : "virtual";
            String[] toks = rest.split("\\s+");
            String pf = toks.length > 0 && !toks[0].isEmpty() ? toks[0] : "virtual";
            String ocmd = "observe " + pf;
            for (int i = 1; i < toks.length; i++) if ("shot".equals(toks[i])) ocmd += " shot";
            return requireTransport().host(ocmd);
        }
        if (c.equals("instrlog") || c.startsWith("instrlog ")) {
            int n = 20;
            boolean wantView = false;
            String arg = c.length() > 9 ? c.substring(9).trim() : "";
            if (arg.contains("--view")) {
                wantView = true;
                arg = arg.replace("--view", "").trim();
            }
            if (!arg.isEmpty()) {
                try { n = Integer.parseInt(arg); } catch (Throwable ignored) { }
            }
            if (n <= 0) n = 20;
            try {
                TaskRows r = requireTaskStore().query("instructions", null, null, null,
                        null, null, "ts DESC", String.valueOf(Math.min(n, 100)));
                org.json.JSONArray arr = new org.json.JSONArray();
                try {
                    while (r.moveToNext()) {
                        org.json.JSONObject o = new org.json.JSONObject();
                        for (int i = 0; i < r.getColumnCount(); i++) {
                            o.put(r.getColumnName(i), r.isNull(i) ? "" : r.getString(i));
                        }
                        arr.put(o);
                    }
                } finally {
                    r.close();
                }
                String json = arr.toString();
                if (wantView) {
                    return AgentView.normalize(AgentView.tableFromObjects("指令记录",
                            new String[]{"id", "uid", "type", "status", "ms", "ts"}, json).toString());
                }
                return json;
            } catch (Throwable t) {
                return "ERR instrlog: " + t;
            }
        }
        if (c.equals("metrics")) {
            try {
                org.json.JSONObject out = new org.json.JSONObject();
                out.put("session", new org.json.JSONObject(AgentMetrics.json()));
                out.put("persisted", new org.json.JSONObject(
                        AgentMetrics.persisted(requireTaskStore())));
                return out.toString();
            } catch (Throwable t) {
                return "ERR metrics: " + t;
            }
        }
        if (c.equals("trace") || c.startsWith("trace ")) {
            String id = c.length() > 5 ? c.substring(5).trim() : "";
            if (id.isEmpty()) return "ERR 用法: trace <instruction-id>";
            try {
                TaskRows r = requireTaskStore().query("instructions", null, "id=?",
                        new String[]{id}, null, null, null, "1");
                org.json.JSONObject row = null;
                try {
                    if (r.moveToNext()) {
                        row = new org.json.JSONObject();
                        for (int i = 0; i < r.getColumnCount(); i++) {
                            row.put(r.getColumnName(i), r.isNull(i) ? "" : r.getString(i));
                        }
                    }
                } finally {
                    r.close();
                }
                if (row == null) return "ERR no such instruction: " + id;
                org.json.JSONObject out = new org.json.JSONObject();
                out.put("instruction", row);
                out.put("audit", new org.json.JSONArray(InstructionAudit.find(id, 10)));
                return out.toString();
            } catch (Throwable t) {
                return "ERR trace: " + t;
            }
        }
        if (c.equals("capsr")) {
            try { return requireTransport().caps(); }
            catch (Throwable t) { return "ERR caps: " + t; }
        }
        if (c.equals("tools")) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray(AgentCatalog.toolsJson());
                McpManager mcp = AgentRuntime.mcpManager();
                if (mcp != null) {
                    org.json.JSONArray extra = new org.json.JSONArray(mcp.toolsJson());
                    for (int i = 0; i < extra.length(); i++) arr.put(extra.opt(i));
                }
                return arr.toString();
            } catch (Throwable t) {
                return "ERR tools: " + t;
            }
        }
        if (c.equals("progress") || c.startsWith("progress ")) {
            String id = c.length() > 8 ? c.substring(8).trim() : "";
            try { return requireTransport().progress(id); }
            catch (Throwable t) { return "ERR progress: " + t; }
        }
        if (c.equals("cancel")) {
            try { return requireTransport().host("cancel"); }
            catch (Throwable t) { return "ERR cancel: " + t; }
        }
        if (c.equals("mcp")) {
            McpManager mcp = AgentRuntime.mcpManager();
            if (mcp == null) return "ERR agent 网关未启动";
            try { return mcp.serversJson(); } catch (Throwable t) { return "ERR mcp: " + t; }
        }
        if (c.equals("mcpcall") || c.startsWith("mcpcall ")) {
            String rest = c.length() > 8 ? c.substring(8).trim() : "";
            boolean async = false;
            if (rest.startsWith("--async ")) {
                async = true;
                rest = rest.substring(8).trim();
            }
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: mcpcall [--async] mcp__<server>__<tool> <args-json>";
            McpManager mcp = AgentRuntime.mcpManager();
            if (mcp == null) return "ERR mcp 未配置";
            String qn = rest.substring(0, sp).trim();
            String args = rest.substring(sp + 1).trim();
            try {
                if (async) {
                    String job = McpJobs.start(qn, args);
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("job", job);
                    o.put("pending", true);
                    return o.toString();
                }
                return mcp.call(qn, args);
            } catch (Throwable t) {
                return "ERR mcp: " + t;
            }
        }
        if (c.equals("mcpjob") || c.startsWith("mcpjob ")) {
            String rest = c.length() > 7 ? c.substring(7).trim() : "";
            if (rest.startsWith("cancel ")) {
                String id = rest.substring(7).trim();
                if (id.isEmpty()) return "ERR 用法: mcpjob cancel <jobId>";
                return McpJobs.cancel(id) ? "ok" : "ERR no such job: " + id;
            }
            return rest.isEmpty() ? McpJobs.list() : McpJobs.poll(rest);
        }
        if (c.equals("memprune") || c.startsWith("memprune ")) {
            int days = 30;
            if (c.length() > 8) {
                try { days = Integer.parseInt(c.substring(8).trim()); } catch (Throwable ignored) { }
            }
            if (days < 1) days = 1;
            try {
                MemoryStore ms = requireMemoryStore();
                long msAge = (long) days * 24 * 3600 * 1000;
                int r = ms.prune(currentUser(), "recall", msAge);
                int a = ms.prune(currentUser(), "archival", msAge);
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("recall", r);
                o.put("archival", a);
                return o.toString();
            } catch (Throwable t) {
                return "ERR memory: " + t;
            }
        }
        if (c.equals("meminfo")) {
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                MemoryStore ms = requireMemoryStore();
                o.put("semantic", ms.semanticEnabled());
                o.put("core", new org.json.JSONObject(ms.coreGet(currentUser())).length());
                o.put("recall", ms.count(currentUser(), "recall"));
                o.put("archival", ms.count(currentUser(), "archival"));
                return o.toString();
            } catch (Throwable t) {
                return "ERR memory: " + t;
            }
        }
        if (c.equals("memcompact") || c.startsWith("memcompact ")) {
            int keep = MemoryCompactor.KEEP;
            if (c.length() > 10) {
                try { keep = Integer.parseInt(c.substring(10).trim()); } catch (Throwable ignored) { }
            }
            return MemoryCompactor.compact(currentUser(), true, keep);
        }
        if (c.equals("mem")) {
            try { return requireMemoryStore().coreGet(currentUser()); }
            catch (Throwable t) { return "ERR memory: " + t; }
        }
        if (c.equals("memset") || c.startsWith("memset ")) {
            String rest = c.length() > 6 ? c.substring(6).trim() : "";
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: memset <名> <内容>";
            try {
                return requireMemoryStore().corePut(currentUser(),
                        rest.substring(0, sp).trim(), rest.substring(sp + 1));
            } catch (Throwable t) { return "ERR memory: " + t; }
        }
        if (c.equals("memdel") || c.startsWith("memdel ")) {
            String name = c.length() > 6 ? c.substring(6).trim() : "";
            if (name.isEmpty()) return "ERR 用法: memdel <名>";
            try {
                return requireMemoryStore().coreDelete(currentUser(), name) > 0 ? "ok" : "ERR no block";
            } catch (Throwable t) { return "ERR memory: " + t; }
        }
        if (c.equals("memsave") || c.startsWith("memsave ")) {
            String json = c.length() > 7 ? c.substring(7).trim() : "";
            if (json.isEmpty()) return "ERR 用法: memsave <json>";
            try {
                org.json.JSONObject o = new org.json.JSONObject(json);
                String key = o.optString("key", "");
                if (key.isEmpty()) return "ERR memsave 需要 key";
                return requireMemoryStore().put(currentUser(),
                        o.optString("layer", "archival"),
                        o.optString("kind", "fact"),
                        o.optString("scope", ""),
                        key,
                        o.optString("content", ""),
                        o.optString("meta", ""));
            } catch (Throwable t) { return "ERR memory: " + t; }
        }
        if (c.equals("memsearch") || c.startsWith("memsearch ")) {
            String rest = c.length() > 9 ? c.substring(9).trim() : "";
            boolean wantView = false;
            if (rest.contains("--view")) {
                wantView = true;
                rest = rest.replace("--view", "").trim();
            }
            int limit = 10;
            int sp = rest.lastIndexOf(' ');
            if (sp > 0) {
                try { limit = Integer.parseInt(rest.substring(sp + 1)); rest = rest.substring(0, sp).trim(); }
                catch (Throwable ignored) { }
            }
            String layer = "";
            int colon = rest.indexOf("::");
            if (colon > 0) { layer = rest.substring(0, colon).trim(); rest = rest.substring(colon + 2).trim(); }
            MemoryCloud mc = AgentRuntime.memoryCloud();
            if (mc != null) {
                if (!mc.available()) return "ERR 云端记忆未连接";
                if (rest.isEmpty()) return "ERR 用法: memsearch <关键词>";
                try {
                    org.json.JSONArray arr = mc.search(layer, rest, limit);
                    if (!wantView) return arr.toString();
                    java.util.ArrayList<String> items = new java.util.ArrayList<String>();
                    for (int i = 0; i < arr.length(); i++) {
                        org.json.JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        items.add("[" + o.optString("layer", "") + "/"
                                + o.optString("kind", "") + "] "
                                + o.optString("content", ""));
                    }
                    return AgentView.normalize(
                            AgentView.listView("记忆检索", items).toString());
                } catch (Throwable t) {
                    return "ERR memory: " + t;
                }
            }
            try {
                String res = requireMemoryStore().searchHybrid(currentUser(), layer, rest, limit);
                if (!wantView) return res;
                java.util.ArrayList<String> items = new java.util.ArrayList<String>();
                org.json.JSONArray arr = new org.json.JSONArray(res);
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    items.add("[" + o.optString("layer", "") + "/" + o.optString("kind", "") + "] "
                            + o.optString("content", ""));
                }
                return AgentView.normalize(AgentView.listView("记忆检索", items).toString());
            } catch (Throwable t) { return "ERR memory: " + t; }
        }
        if (c.equals("memget") || c.startsWith("memget ")) {
            String rest = c.length() > 6 ? c.substring(6).trim() : "";
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: memget <layer> <key>";
            try {
                String r = requireMemoryStore().get(currentUser(),
                        rest.substring(0, sp).trim(), rest.substring(sp + 1).trim());
                return r == null ? "ERR no memory" : r;
            } catch (Throwable t) { return "ERR memory: " + t; }
        }
        if (c.equals("memforget") || c.startsWith("memforget ")) {
            String rest = c.length() > 9 ? c.substring(9).trim() : "";
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: memforget <layer> <key>";
            try {
                return requireMemoryStore().forget(currentUser(),
                        rest.substring(0, sp).trim(), rest.substring(sp + 1).trim()) > 0
                        ? "ok" : "ERR no memory";
            } catch (Throwable t) { return "ERR memory: " + t; }
        }
        if (c.equals("audit") || c.startsWith("audit ")) {
            int n = 20;
            if (c.length() > 6) {
                try { n = Integer.parseInt(c.substring(6).trim()); } catch (Throwable ignored) { }
            }
            return InstructionAudit.json(n);
        }
        if (c.equals("instrplan") || c.startsWith("instrplan ")) {
            String goal = c.length() > 10 ? c.substring(10).trim() : "";
            if (goal.isEmpty()) return "ERR 用法: instrplan <目标>";
            return AgentPlanner.plan(currentUser(), goal);
        }
        if (c.equals("agentrun") || c.startsWith("agentrun ")) {
            String rest = c.length() > 8 ? c.substring(8).trim() : "";
            int max = 5;
            String platform = "virtual";
            String[] toks = rest.split("\\s+");
            StringBuilder g = new StringBuilder();
            for (int i = 0; i < toks.length; i++) {
                String t = toks[i];
                if ("--max".equals(t) && i + 1 < toks.length) {
                    try { max = Integer.parseInt(toks[++i]); } catch (Throwable ignored) { }
                    continue;
                }
                if ("--platform".equals(t) && i + 1 < toks.length) {
                    platform = toks[++i];
                    continue;
                }
                if (g.length() > 0) g.append(' ');
                g.append(t);
            }
            String goal = g.toString().trim();
            if (goal.isEmpty()) return "ERR 用法: agentrun [--max N] [--platform virtual|browser] <目标>";
            return AgentLoop.run(currentUser(), goal, platform, max);
        }
        if (c.equals("instrtask") || c.startsWith("instrtask ")) {
            String goal = c.length() > 10 ? c.substring(10).trim() : "";
            if (goal.isEmpty()) return "ERR 用法: instrtask <目标>";
            return AgentPlanner.planAndRun(currentUser(), goal);
        }
        if (c.equals("instr") || c.startsWith("instr ")) {
            String json = c.length() > 6 ? c.substring(6).trim() : "";
            if (json.isEmpty()) return "ERR 用法: instr <json>";
            return requireTransport().instr(json);
        }
        if (c.equals("artifact") || c.startsWith("artifact ")) {
            String rest = c.length() > 8 ? c.substring(8).trim() : "";
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: artifact <文件名> <内容>";
            return requireTransport().artifact(rest.substring(0, sp).trim(),
                    rest.substring(sp + 1));
        }
        if (c.equals("user")) return "user=" + currentUser();
        if (c.startsWith("user ")) {
            String id = c.substring(5).trim();
            if (setUser(id) == null) return "ERR 非法用户 id（字母/数字/_.-，≤64）";
            return "user=" + id;
        }

        if (c.equals("skill") || c.startsWith("skill ")) {
            String code = c.length() > 6 ? c.substring(6).trim() : "";
            if (code.isEmpty()) return "ERR 用法: skill <js表达式>";
            return hostSkill(code);
        }

        if (c.equals("probe") || c.equals("page")) {
            String out = AgentTargets.targetExec(
                    AgentRuntime.kernel().actionCommand("js", PROBE_JS));
            if (out != null) setHostJs(out);
            return out;
        }

        if (c.equals("sysprompt")) return AgentLlm.systemPrompt();

        if (c.equals("routes")) return AgentRoutes.list();
        if (c.equals("targets")) return targetsJson();

        if (c.startsWith("routeset ")) return AgentRoutes.set(c.substring(9).trim());

        if (c.startsWith("routeadd ")) {
            String rest = c.substring(9).trim();
            int sep = rest.indexOf("=>");
            if (sep <= 0) return "ERR 用法: routeadd <指令包含词> => <目标id>";
            return AgentRoutes.add(rest.substring(0, sep).trim(), rest.substring(sep + 2).trim());
        }

        if (c.startsWith("routedel ")) {
            try {
                return AgentRoutes.del(Integer.parseInt(c.substring(9).trim()));
            } catch (Throwable t) {
                return "ERR 用法: routedel <index>";
            }
        }

        /* 知识库：站点导航 / 角色定义 / 经验笔记（数据，不是技能） */
        if (c.equals("kb")) return VdeskKb.indexText();
        if (c.equals("kbsearch") || c.startsWith("kbsearch ")) {
            String rest = c.length() > 8 ? c.substring(8).trim() : "";
            String q = rest, kind = "";
            int sp = rest.lastIndexOf(' ');
            if (sp > 0) {
                String tail = rest.substring(sp + 1).trim();
                if ("sites".equals(tail) || "roles".equals(tail) || "playbooks".equals(tail)) {
                    q = rest.substring(0, sp).trim();
                    kind = tail;
                }
            }
            if (q.isEmpty()) return "ERR 用法: kbsearch <关键词> [sites|roles|playbooks]";
            return VdeskKb.search(q, kind, 5);
        }
        if (c.equals("sites")) return VdeskKb.list("sites");
        if (c.equals("roles")) return VdeskKb.list("roles");
        if (c.equals("playbooks")) return VdeskKb.list("playbooks");
        if (c.startsWith("site ")) return VdeskKb.get("sites", c.substring(5).trim());
        if (c.startsWith("role ")) return VdeskKb.get("roles", c.substring(5).trim());
        if (c.startsWith("playbook ")) return VdeskKb.get("playbooks", c.substring(9).trim());
        if (c.startsWith("sitesave ")) {
            String rest = c.substring(9).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: sitesave <名> <json>";
            return VdeskKb.save("sites", rest.substring(0, sp).trim(), rest.substring(sp + 1).trim());
        }
        if (c.startsWith("rolesave ")) {
            String rest = c.substring(9).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: rolesave <名> <json>";
            return VdeskKb.save("roles", rest.substring(0, sp).trim(), rest.substring(sp + 1).trim());
        }
        if (c.startsWith("playbooksave ")) {
            String rest = c.substring(13).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: playbooksave <名> <json>";
            return VdeskKb.save("playbooks", rest.substring(0, sp).trim(), rest.substring(sp + 1).trim());
        }
        if (c.startsWith("sitedel ")) return VdeskKb.del("sites", c.substring(8).trim());
        if (c.startsWith("roledel ")) return VdeskKb.del("roles", c.substring(8).trim());
        if (c.startsWith("playbookdel ")) return VdeskKb.del("playbooks", c.substring(12).trim());

        /* 设备/宿主操作：全部经网关交给主进程。 */
        if (c.equals("vopen") || c.startsWith("vopen ")) {
            String rest = c.length() > 6 ? c.substring(6).trim() : "";
            if (rest.isEmpty()) return "ERR 用法: vopen <包名> [设备id，缺省 p0]";
            return requireTransport().host("vopen " + rest);
        }
        if (c.equals("showbrowser") || c.startsWith("showbrowser ")) {
            return requireTransport().host("showbrowser");
        }
        if (c.equals("http") || c.startsWith("http ")) {
            String rest = c.length() > 4 ? c.substring(4).trim() : "status";
            return requireTransport().host("http " + rest);
        }
        if (c.equals("browser") || c.startsWith("browser ")) {
            return requireTransport().host(c);
        }

        /* 任务库 / 观测：主进程 SQLite，经网关代执行。 */
        if (c.equals("dbstat")) return requireTransport().host("dbstat");
        if (c.equals("vacuum")) return requireTransport().host("vacuum");
        if (c.equals("prune")) return requireTransport().host("prune");
        if (c.equals("obs")) return requireTransport().host("obs");
        if (c.startsWith("obs get")) {
            return requireTransport().host("obs get " + c.substring(7).trim());
        }
        if (c.equals("apidoc") || c.startsWith("apidoc ")) {
            String kw = c.length() > 7 ? c.substring(7).trim() : "";
            return VdeskAgentBootstrap.apiDoc(kw);
        }
        if (c.equals("skillsearch") || c.startsWith("skillsearch ")) {
            String rest = c.length() > 11 ? c.substring(11).trim() : "";
            int limit = 10;
            int sp = rest.lastIndexOf(' ');
            if (sp > 0) {
                try { limit = Integer.parseInt(rest.substring(sp + 1)); rest = rest.substring(0, sp).trim(); }
                catch (Throwable ignored) { }
            }
            return AgentSkillStore.search(rest, limit);
        }
        if (c.equals("skillref") || c.startsWith("skillref ")) {
            String ref = c.length() > 8 ? c.substring(8).trim() : "";
            if (ref.isEmpty()) return "ERR 用法: skillref <引用>";
            return AgentSkillStore.resolveRef(ref);
        }
        if (c.equals("instrbuild") || c.startsWith("instrbuild ")) {
            String json = c.length() > 10 ? c.substring(10).trim() : "";
            if (json.isEmpty()) return "ERR 用法: instrbuild <tasks-json>";
            return AgentSkillStore.buildInstr(json);
        }
        if (c.equals("quickmenu") || c.startsWith("quickmenu ")) {
            return quickMenuCmd(c);
        }
        if (c.equals("skills")) return AgentSkillStore.listJson();
        if (c.startsWith("skills ")) return AgentSkillStore.listJson(c.substring(7).trim());

        if (c.equals("skillget") || c.startsWith("skillget ")) {
            String name = c.length() > 9 ? c.substring(9).trim() : "";
            return AgentSkillStore.get(name);
        }

        if (c.equals("skillmeta") || c.startsWith("skillmeta ")) {
            String rest = c.length() > 10 ? c.substring(10).trim() : "";
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: skillmeta <name> <json>";
            return AgentSkillStore.updateMeta(rest.substring(0, sp).trim(),
                    rest.substring(sp + 1).trim());
        }

        if (c.equals("skilldel") || c.startsWith("skilldel ")) {
            String name = c.length() > 9 ? c.substring(9).trim() : "";
            return AgentSkillStore.delete(name);
        }

        if (c.equals("skillrun") || c.startsWith("skillrun ")) {
            String name = c.length() > 9 ? c.substring(9).trim() : "";
            return AgentCrawler.runSkill(name);
        }

        if (c.equals("skillsave") || c.startsWith("skillsave ")) {
            String rest = c.length() > 10 ? c.substring(10).trim() : "";
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: skillsave <name> <js>";
            return AgentCrawler.saveSkillCmd(rest.substring(0, sp).trim(),
                    rest.substring(sp + 1).trim());
        }

        if (c.equals("crawl") || c.startsWith("crawl ")) {
            String rest = c.length() > 6 ? c.substring(6).trim() : "";
            int maxPages = 3;
            int sp = rest.indexOf(' ');
            if (sp > 0 && isDigits(rest.substring(0, sp))) {
                maxPages = Math.min(Integer.parseInt(rest.substring(0, sp)), 10);
                rest = rest.substring(sp + 1).trim();
            }
            if (rest.isEmpty()) return "ERR 用法: crawl [maxPages] <目标>";
            return AgentCrawler.runCrawl(rest, maxPages);
        }

        if (c.equals("task") || c.startsWith("task ")) {
            String goal = c.length() > 5 ? c.substring(5).trim() : "";
            if (goal.isEmpty()) return "ERR 用法: task <目标>";
            return AgentLlm.runTask(goal, 8);
        }

        if (c.equals("loop") || c.startsWith("loop ")) {
            String rest = c.length() > 5 ? c.substring(5).trim() : "";
            int max = 6;
            int sp = rest.indexOf(' ');
            if (sp > 0 && isDigits(rest.substring(0, sp))) {
                max = Math.min(Integer.parseInt(rest.substring(0, sp)), 20);
                rest = rest.substring(sp + 1).trim();
            }
            if (rest.isEmpty()) return "ERR 用法: loop [maxSteps] <js表达式>";
            return runLoop(rest, max);
        }

        return null;
    }


    private static boolean isDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    /** 每轮：dump → JS 策略 → 执行 actions → waitidle，直到 done / 无动作 / 上限。 */
    private static String runLoop(String code, int maxSteps) {
        org.json.JSONArray allActions = new org.json.JSONArray();
        org.json.JSONArray allResults = new org.json.JSONArray();
        String summary = "";
        boolean done = false;
        int steps = 0;

        for (int step = 0; step < maxSteps; step++) {
            steps = step + 1;
            String d = AgentTargets.targetExec(
                    AgentRuntime.kernel().actionCommand("state", ""));
            if (d == null || !d.startsWith("{")) return "ERR dump failed: " + d;
            setHostDump(d);

            String r = hostSkill(code);
            if (r == null) return "ERR skill returned null";

            org.json.JSONObject o = null;
            try {
                if (r.startsWith("{")) o = new org.json.JSONObject(r);
            } catch (Throwable ignored) {
            }
            if (o == null) {
                done = true;
                summary = r;
                break;
            }
            summary = o.optString("summary", summary);
            if (o.optBoolean("done", false)) {
                done = true;
                break;
            }
            org.json.JSONArray acts = o.optJSONArray("actions");
            if (acts == null || acts.length() == 0) break;

            for (int i = 0; i < acts.length(); i++) {
                String a = acts.optString(i, null);
                if (a == null || a.isEmpty()) continue;
                String rr = AgentTargets.targetExec(a);
                allActions.put(a);
                allResults.put(rr == null ? "ERR null" : rr);
            }
            /* 动作后等 UI 稳定，再进下一轮 dump。 */
            AgentTargets.targetExec(
                    AgentRuntime.kernel().actionCommand("idle", "1500 200"));
        }

        try {
            org.json.JSONObject out = new org.json.JSONObject();
            out.put("done", done);
            out.put("steps", steps);
            out.put("summary", summary);
            out.put("actions", allActions);
            out.put("results", allResults);
            return out.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

}

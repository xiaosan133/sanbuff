package com.sanbuff.ai.agent;

/**
 * 主进程 agent 上层框架入口（平台中立）。
 *
 * 与设备的一切交互都经 {@link AgentTransport}（当前是主进程网关的 HTTP keep-alive）；
 * 目标执行器/绑定/分发都在主进程 native，agent 不接触 binder。云端只需换传输实现。
 */
public final class AgentRuntime {
    private static final String TAG = "AgentHub";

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

    private static final ThreadLocal<int[]> DEPTH = new ThreadLocal<int[]>();
    private static volatile AgentTransport sTransport;
    private static volatile AgentKernel sKernel;
    private static volatile AgentHost sHost;
    private static volatile AgentEnv sEnv;
    private static volatile SkillStore sSkillStore;
    private static volatile SkillFetcher sFetcher;
    private static volatile AgentCloud sCloud;
    private static volatile VectorCloud sVectorCloud;
    private static volatile MemoryCloud sMemoryCloud;
    private static volatile TaskStore sTaskStore;
    private static volatile MemoryStore sMemoryStore;
    private static volatile McpManager sMcp;
    private static volatile String sInstrSecret;
    private static volatile String sUserId = "default";
    private static final ThreadLocal<String> THREAD_USER = new ThreadLocal<String>();

    /* ---------------- 传输与宿主端口 ---------------- */

    /** 由宿主启动时注入（当前是本地网关；云端换成远端实现）。 */
    public static void installTransport(AgentTransport transport) {
        sTransport = transport;
    }

    public static AgentTransport requireTransport() {
        AgentTransport t = sTransport;
        if (t == null) throw new IllegalStateException("AgentTransport 未安装");
        return t;
    }

    /** Android 宿主安装 native 内核；未安装时核心类走平台中立的 Java 实现。 */
    public static void installKernel(AgentKernel k) {
        sKernel = k;
    }

    static AgentKernel kernel() {
        AgentKernel k = sKernel;
        if (k == null) throw new IllegalStateException("AgentKernel 未安装");
        return k;
    }

    /** 可选宿主能力：未安装时返回 null（仅用于标签这类非关键信息）。 */
    public static void installEnv(AgentEnv env) {
        sEnv = env;
    }

    public static AgentEnv env() {
        return sEnv;
    }

    public static AgentEnv requireEnv() {
        AgentEnv e = sEnv;
        if (e == null) throw new IllegalStateException("AgentEnv 未安装");
        return e;
    }

    public static void installSkillStore(SkillStore store) {
        sSkillStore = store;
    }

    public static SkillStore requireSkillStore() {
        SkillStore s = sSkillStore;
        if (s == null) throw new IllegalStateException("SkillStore 未安装");
        return s;
    }

    public static void installFetcher(SkillFetcher f) {
        sFetcher = f;
    }

    public static SkillFetcher fetcher() {
        return sFetcher;
    }

    /** 云端能力（提示词 / 技能授权）；未安装 = 离线模式（assets + 本地技能）。 */
    public static void installCloud(AgentCloud c) {
        sCloud = c;
        AgentCloudPolicy.invalidate();
        AgentKb.resetSync();   /* 换 token/账号后重新拉 KB */
    }

    public static AgentCloud cloud() {
        return sCloud;
    }

    /** VIP：把向量检索委托给云端（未安装 = 端侧原路径）。 */
    public static void installVectorCloud(VectorCloud v) {
        sVectorCloud = v;
    }

    public static VectorCloud vectorCloud() {
        return sVectorCloud;
    }

    /** VIP：把记忆检索委托给云端（未安装 = 端侧 MemoryStore）。 */
    public static void installMemoryCloud(MemoryCloud m) {
        sMemoryCloud = m;
    }

    public static MemoryCloud memoryCloud() {
        return sMemoryCloud;
    }

    public static void installTaskStore(TaskStore store) {
        sTaskStore = store;
    }

    public static TaskStore requireTaskStore() {
        TaskStore s = sTaskStore;
        if (s == null) throw new IllegalStateException("TaskStore 未安装");
        return s;
    }

    public static void installMemoryStore(MemoryStore store) {
        sMemoryStore = store;
    }

    public static MemoryStore memory() {
        return sMemoryStore;
    }

    public static MemoryStore requireMemoryStore() {
        MemoryStore s = sMemoryStore;
        if (s == null) throw new IllegalStateException("MemoryStore 未安装");
        return s;
    }

    public static void installMcp(McpManager mcp) {
        sMcp = mcp;
    }

    public static McpManager mcpManager() {
        return sMcp;
    }

    public static void installInstrSecret(String secret) {
        sInstrSecret = secret;
    }

    public static String instructionSecret() {
        return sInstrSecret;
    }

    /** 当前会话的用户 id（多用户隔离用；线程内可覆盖）。 */
    public static String currentUser() {
        String u = THREAD_USER.get();
        return u != null && !u.isEmpty() ? u : sUserId;
    }

    public static String pushUser(String uid) {
        String prev = THREAD_USER.get();
        THREAD_USER.set(uid);
        return prev;
    }

    public static void popUser(String prev) {
        THREAD_USER.set(prev);
    }

    /** 切换用户；非法 id 返回 null。 */
    public static String setUser(String id) {
        if (id == null || id.isEmpty() || id.length() > 64) return null;
        for (int i = 0; i < id.length(); i++) {
            char ch = id.charAt(i);
            if (!(Character.isLetterOrDigit(ch) || ch == '_' || ch == '-' || ch == '.')) return null;
        }
        if (!id.equals(sUserId)) AgentCloudPolicy.invalidate(id);
        sUserId = id;
        return id;
    }

    public static AgentHost host() {
        return sHost;
    }

    public static void installHost(AgentHost host) {
        sHost = host;
    }

    /** 必须存在宿主能力；未安装时直接失败，不走默认值。 */
    public static AgentHost requireHost() {
        AgentHost h = sHost;
        if (h == null) throw new IllegalStateException("AgentHost 未安装");
        return h;
    }

    /* ---------------- 目标与尺寸 ---------------- */

    public static String keyOf(String pkg, String profile) {
        return AgentTargets.keyOf(pkg, profile);
    }

    public static boolean hasExecutor() {
        return AgentTargets.hasExecutor();
    }

    public static String lastKey() {
        return AgentTargets.lastKey();
    }

    public static String resolveTarget(String token) {
        return AgentTargets.resolveTarget(token);
    }

    public static String targetsJson() {
        return AgentTargets.targetsJson();
    }

    /** 当前传输的会话命名空间（云端按设备隔离缓存；单机为空串）。 */
    public static String scope() {
        try {
            AgentTransport transport = sTransport;
            return transport == null ? "" : transport.scope();
        } catch (Throwable t) {
            return "";
        }
    }

    public static String foregroundTarget() {
        return AgentTargets.foregroundTarget();
    }

    /** 档案窗口尺寸 [w,h,dpi]；p0/未知返回全 0（调用方回退真机显示）。 */
    public static int[] profileMetrics(String profile) {
        try {
            int[] a = requireTransport().profileMetrics(profile);
            if (a != null && a.length == 3) return a;
        } catch (Throwable ignored) {
        }
        return new int[]{0, 0, 0};
    }

    /* ---------------- 宿主 JS（主进程 WebView，经网关） ---------------- */

    /** 在主进程 JS 宿主里跑表达式（skill / loop / LLM 摘要）。 */
    public static String hostSkill(String code) {
        return requireTransport().host("skill " + (code == null ? "" : code));
    }

    public static void setHostJs(String js) {
        try {
            requireTransport().host("state js " + (js == null ? "null" : js));
        } catch (Throwable ignored) {
        }
    }

    public static void setHostDump(String dumpJson) {
        try {
            requireTransport().host("state dump " + (dumpJson == null ? "null" : dumpJson));
        } catch (Throwable ignored) {
        }
    }

    /* ---------------- 命令入口 ---------------- */

    /** 指定目标执行（会设置线程内目标，供 task/crawl 内部命令沿用）。 */
    public static String execOn(String key, String cmd) {
        if (cmd == null) return "ERR empty command";
        String prev = AgentTargets.pushTarget(key);
        try {
            return exec(cmd);
        } finally {
            AgentTargets.popTarget(prev);
        }
    }

    /** 下发命令；dump 返回 JSON，其它返回结果字符串。必须从后台线程调用。 */
    public static String exec(String cmd) {
        if (cmd == null || cmd.trim().isEmpty()) return "ERR empty command";

        int[] d = DEPTH.get();
        if (d == null) {
            d = new int[1];
            DEPTH.set(d);
        }
        int depth = d[0]++;
        boolean top = !AgentTargets.threadScoped();
        long t0 = System.currentTimeMillis();
        String target = "";
        String out;
        try {
            if (top) {
                String fg = foregroundTarget();
                if (fg != null && !fg.isEmpty()) {
                    AgentTargets.pushTarget(fg);
                    AgentLog.e(TAG, "route: foreground=" + fg);
                }
            }
            target = AgentTargets.targetKey();
            out = dispatch(cmd, target);
        } catch (Throwable t) {
            out = "ERR " + t;
        } finally {
            if (top) AgentTargets.popTarget(null);
            d[0]--;
        }
        long ms = System.currentTimeMillis() - t0;
        AgentSession.record(target, cmd, out, ms, depth);
        recordRecall(target, cmd, out, ms, depth);
        return out;
    }

    /** native-first：低层命令由 libvhost 处理，只有 agent/业务命令回到 Java。 */
    private static String dispatch(String cmd, String target) {
        AgentKernel k = kernel();
        int src = AgentAuth.current();
        boolean vip = AgentAuth.vipActive();
        boolean dev = AgentAuth.developerActive();
        boolean dbg = AgentAuth.debugActive();
        String scope = scope();
        AgentDispatch d = AgentDispatch.parse(
                k.dispatch(cmd, target, src, vip, dev, dbg, false, scope));
        if (d == null) {
            AgentLog.w(TAG, "dispatch parse failed cmd=" + cmd);
            return "ERR 分发内核异常";
        }
        if ("need_token".equals(d.status)) {
            boolean ok = src == AgentAuth.CLOUD
                    && AgentAuth.verifyToken(cmd, AgentAuth.token());
            if (!ok) {
                AgentAuth.recordDecision(cmd, d.level, false, "cloud-privileged");
                return AgentAuth.denyMessageFor(cmd, "cloud-privileged", d.dev);
            }
            d = AgentDispatch.parse(
                    k.dispatch(cmd, target, src, vip, dev, dbg, true, scope));
            if (d == null) {
                AgentLog.w(TAG, "dispatch retry parse failed cmd=" + cmd);
                return "ERR 分发内核异常";
            }
        }
        if ("handled".equals(d.status) || "denied".equals(d.status)) {
            if (d.level == AgentCapability.HIGH_RISK) {
                AgentAuth.recordDecision(cmd, d.level, "handled".equals(d.status), d.why);
            }
            if ("denied".equals(d.status)) {
                return AgentAuth.denyMessageFor(cmd, d.why, d.dev);
            }
            int role = k.commandRole(cmd);
            if (role == 1) setHostDump(d.out.startsWith("{") ? d.out : null);
            else if (role == 2) setHostJs(d.out);
            return d.out;
        }
        if ("deferred".equals(d.status)) return execInner(cmd);
        AgentLog.w(TAG, "dispatch status=" + d.status + " cmd=" + cmd);
        return "ERR 分发状态异常";
    }

    private static String execInner(String cmd) {
        String deny = AgentAuth.check(cmd);
        if (deny != null) return deny;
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
                McpManager mcp = sMcp;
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
            McpManager mcp = sMcp;
            if (mcp == null) return "ERR mcp 未配置（files/mcp_servers.json）";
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
            McpManager mcp = sMcp;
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
            MemoryCloud mc = sMemoryCloud;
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

        /* 知识库：站点导航 / 角色定义（数据，不是技能） */
        if (c.equals("kb")) return AgentKb.indexText();
        if (c.equals("kbsearch") || c.startsWith("kbsearch ")) {
            String q = c.length() > 8 ? c.substring(8).trim() : "";
            if (q.isEmpty()) return "ERR 用法: kbsearch <关键词>";
            return AgentKb.search(q, "", 5);
        }
        if (c.equals("sites")) return AgentKb.list("sites");
        if (c.equals("roles")) return AgentKb.list("roles");
        if (c.startsWith("site ")) return AgentKb.get("sites", c.substring(5).trim());
        if (c.startsWith("role ")) return AgentKb.get("roles", c.substring(5).trim());
        if (c.startsWith("sitesave ")) {
            String rest = c.substring(9).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: sitesave <名> <json>";
            return AgentKb.save("sites", rest.substring(0, sp).trim(), rest.substring(sp + 1).trim());
        }
        if (c.startsWith("rolesave ")) {
            String rest = c.substring(9).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return "ERR 用法: rolesave <名> <json>";
            return AgentKb.save("roles", rest.substring(0, sp).trim(), rest.substring(sp + 1).trim());
        }
        if (c.startsWith("sitedel ")) return AgentKb.del("sites", c.substring(8).trim());
        if (c.startsWith("roledel ")) return AgentKb.del("roles", c.substring(8).trim());

        /* 设备/宿主操作：全部经网关交给主进程。 */
        if (c.equals("vopen") || c.startsWith("vopen ")) {
            String rest = c.length() > 6 ? c.substring(6).trim() : "";
            if (rest.isEmpty()) return "ERR 用法: vopen <包名> [设备id，缺省 p0]";
            return requireTransport().host("vopen " + rest);
        }
        if (c.equals("http") || c.startsWith("http ")) {
            String rest = c.length() > 4 ? c.substring(4).trim() : "status";
            return requireTransport().host("http " + rest);
        }
        if (c.equals("dex") || c.startsWith("dex ")) {
            /* DEX 分析：SVIP 开发者身份 + 云端 Agent 双门控；实际解析在独立安装的插件 APK。 */
            if (AgentAuth.current() != AgentAuth.CLOUD
                    || !(AgentAuth.developerActive() || AgentAuth.debugActive())) {
                return "ERR 需要 SVIP 开发者 + 云端 Agent（本地/PC 不允许）";
            }
            return requireTransport().host(c);
        }
        if (c.equals("capq") || c.startsWith("capq ")) {
            return requireTransport().host("capq" + (c.length() > 4 ? " " + c.substring(4).trim() : ""));
        }
        if (c.equals("capget") || c.startsWith("capget ")) {
            return requireTransport().host("capget" + (c.length() > 6 ? " " + c.substring(6).trim() : ""));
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
            return AgentSkillStore.apiDoc(kw);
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

        String out = AgentTargets.targetExec(c);
        if (out != null) {
            int role = kernel().commandRole(c);
            if (role == 1) setHostDump(out.startsWith("{") ? out : null);
            else if (role == 2) setHostJs(out);
        }
        return out;
    }

    private static final java.util.concurrent.atomic.AtomicLong RECALL_SEQ =
            new java.util.concurrent.atomic.AtomicLong();

    /** 工作记忆：把顶层/嵌套步骤写 recall 层（跳过受控/记忆管理类命令）。 */
    private static void recordRecall(String target, String cmd, String out, long ms, int depth) {
        MemoryStore m = sMemoryStore;
        if (m == null || cmd == null) return;
        String c = cmd.trim();
        if (c.isEmpty()) return;
        int sp = c.indexOf(' ');
        String head = sp > 0 ? c.substring(0, sp) : c;
        if (kernel().memorySkipped(head)) return;
        try {
            org.json.JSONObject meta = new org.json.JSONObject();
            meta.put("ok", out != null && !out.startsWith("ERR"));
            meta.put("ms", ms);
            meta.put("depth", depth);
            meta.put("target", target == null ? "" : target);
            String content = AgentContext.trim(c, 240) + " -> "
                    + AgentContext.trim(out == null ? "" : out, 200);
            long seq = RECALL_SEQ.incrementAndGet();
            m.put(currentUser(), "recall", "step", target == null ? "" : target,
                    "st-" + System.currentTimeMillis() + "-" + seq,
                    content, meta.toString());
            if (seq % 25 == 0) {
                MemoryCompactor.compact(currentUser(), false, MemoryCompactor.KEEP);
            }
        } catch (Throwable ignored) {
        }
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

    private AgentRuntime() {
    }
}

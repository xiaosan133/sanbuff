package com.sanbuff.ai.platform;

import android.content.Context;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.webkit.WebView;

import com.sanbuff.ai.agent.AgentContext;
import com.sanbuff.ai.agent.AgentHost;
import com.sanbuff.ai.agent.AgentMetrics;
import com.sanbuff.ai.agent.AgentRuntime;
import com.sanbuff.ai.agent.AgentSkillStore;
import com.sanbuff.ai.agent.MemoryStore;
import com.sanbuff.ai.agent.TaskBackend;
import com.sanbuff.ai.agent.InstrCrypto;
import com.sanbuff.ai.agent.InstructionAudit;
import com.sanbuff.ai.agent.ResolvedSkill;
import com.sanbuff.ai.agent.TaskRuntime;
import com.sanbuff.ai.agent.TaskStore;
import com.sanbuff.ai.agent.TaskValues;
import com.sanbuff.ai.agent.VirtualTaskBackend;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 网关 → 主进程 Java 的宿主桥。
 *
 * GET  /targets    已注册目标（含 label）
 * GET  /foreground 前台目标
 * GET  /profile    档案窗口尺寸
 * POST /host       宿主命令（vopen/http/capq/skill/state/db…）
 */
public final class AgentHostBridge {
    /** UI 直接调用：取消所有 running 指令。 */
    public static int cancelRunning() {
        return InstrControl.cancelAll();
    }

    public static String lastProgressText() {
        return InstrControl.lastProgressJson();
    }

    private final Context mCtx;
    private final AgentHost mHost;
    private final BrowserHost mBrowser;

    public AgentHostBridge(Context ctx, AgentHost host, BrowserHost browser) {
        mCtx = ctx.getApplicationContext();
        if (host == null || browser == null) throw new IllegalArgumentException("AgentHost/BrowserHost 未注入");
        mHost = host;
        mBrowser = browser;
    }

    /** native 网关回调入口（方法名/签名固定）。 */
    public String handle(String method, String path, String body) {
        if ("GET".equals(method)) {
            String ge = verifyGet(path);
            if (ge != null) return "ERR " + ge;
            String clean = stripParams(path, "ts", "sig");
            if ("/targets".equals(clean)) return AgentTargets.targetsJson();
            if ("/foreground".equals(clean)) {
                String fg = AgentTargets.foregroundTarget();
                return fg == null ? "" : fg;
            }
            if ("/caps".equals(clean)) return capsJson();
            if (clean.startsWith("/instr/progress")) {
                return InstrControl.progressJson(queryParam(clean, "id"));
            }
            if (clean.startsWith("/profile")) {
                String p = "";
                int i = clean.indexOf("p=");
                if (i >= 0) p = clean.substring(i + 2);
                int[] a = NativeTransport.nativeProfileMetrics(p);
                if (a == null || a.length < 3) a = new int[]{0, 0, 0};
                return "[" + a[0] + "," + a[1] + "," + a[2] + "]";
            }
            return "ERR not found";
        }
        if ("POST".equals(method) && path != null && path.startsWith("/host")) {
            String b = body == null ? "" : body;
            String e = sigError(path, b);
            if (e != null) return "ERR " + e;
            try {
                org.json.JSONObject o = new org.json.JSONObject(b);
                String caller = o.optString("caller", "local");
                String cap = o.optString("cap", "");
                String cmd = o.optString("cmd", "");
                String target = o.optString("target", "");
                int source = parseCaller(caller);
                com.sanbuff.ai.agent.AgentAuth.set(source, cap);
                try {
                    String nativeOut = nativeHost(cmd, target, source, cap);
                    if (nativeOut != null) return nativeOut;
                    return hostCommand(cmd);
                } finally {
                    com.sanbuff.ai.agent.AgentAuth.clear();
                }
            } catch (Throwable t) {
                return "ERR host json: " + t;
            }
        }
        if ("POST".equals(method) && path != null && path.startsWith("/artifact")) {
            String b = body == null ? "" : body;
            String e = sigError(path, b);
            if (e != null) return "ERR " + e;
            return writeArtifact(b);
        }
        if ("POST".equals(method) && path != null && path.startsWith("/instr")) {
            return executeInstruction(path, body == null ? "" : body);
        }
        return "ERR not found";
    }

    /** 端侧产物：写到 files/out（FileHttpServer 可对外提供）。 */
    private String writeArtifact(String body) {
        try {
            org.json.JSONObject o = new org.json.JSONObject(body);
            String name = o.optString("name", "");
            String data = o.optString("data", "");
            if (name.isEmpty() || name.contains("/") || name.contains("\\")
                    || name.contains("..") || name.length() > 200) {
                return "ERR 非法产物名";
            }
            java.io.File d = new java.io.File(mCtx.getFilesDir(), "out");
            if (!d.exists()) d.mkdirs();
            java.io.File f = new java.io.File(d, name);
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            out.write(data.getBytes("UTF-8"));
            out.close();
            return f.getAbsolutePath();
        } catch (Throwable t) {
            return "ERR artifact: " + t;
        }
    }

    /* ---------------- 指令执行（script / tasks，一条指令一条回包） ---------------- */

    /* ---------------- 指令：签名 → 幂等 → 超时 → 审计 ---------------- */

    private static final long DEDUP_TTL_MS = 300000;
    private static final int DEDUP_CAP = 128;

    private static final class Cached {
        final String result;
        final String body;
        final long ts;

        Cached(String result, String body, long ts) {
            this.result = result;
            this.body = body;
            this.ts = ts;
        }
    }

    private static final java.util.LinkedHashMap<String, Cached> DEDUP =
            new java.util.LinkedHashMap<String, Cached>();

    private static final class Holder {
        volatile String result;
    }

    private static final class InstrJob implements Runnable {
        final AgentHostBridge bridge;
        final JSONObject in;
        final String id;
        final String uid;
        final String ctrlKey;
        final Holder h;

        InstrJob(AgentHostBridge bridge, JSONObject in, String id, String uid,
                 String ctrlKey, Holder h) {
            this.bridge = bridge;
            this.in = in;
            this.id = id;
            this.uid = uid;
            this.ctrlKey = ctrlKey;
            this.h = h;
        }

        @Override
        public void run() {
            String prev = AgentRuntime.pushUser(uid);
            try {
                h.result = bridge.dispatch(in, id, ctrlKey);
            } catch (Throwable t) {
                h.result = errJson(id, String.valueOf(t));
            } finally {
                AgentRuntime.popUser(prev);
            }
        }
    }

    private String executeInstruction(String path, String body) {
        String se = sigError(path, body);
        if (se != null) return errJson("", se);

        JSONObject in;
        try {
            in = new JSONObject(body);
        } catch (Throwable t) {
            return errJson("", "instr json: " + t);
        }
        String id = in.optString("id", "");
        String uid = in.optString("uid", "default");
        String type = in.optString("type", "");

        if (!id.isEmpty()) {
            String hit = dedupGet(id, body);
            if ("__DUP_MISMATCH__".equals(hit)) {
                String e = errJson(id, "duplicate id with different body");
                InstructionAudit.record(id, uid, type, e, 0, "id_conflict");
                return e;
            }
            if (hit != null) {
                InstructionAudit.record(id, uid, type, hit, 0, "dedup");
                AgentMetrics.dedup();
                return hit;
            }
        }

        String ctrlKey = InstrControl.begin(id);
        int timeout = in.optInt("timeoutMs", 60000);
        if (timeout <= 0) timeout = 60000;
        if (timeout > 300000) timeout = 300000;

        long t0 = System.currentTimeMillis();
        Holder h = new Holder();
        Thread th = new Thread(new InstrJob(this, in, id, uid, ctrlKey, h), "instr-job");
        th.setDaemon(true);
        th.start();
        try {
            th.join(timeout);
        } catch (InterruptedException ignored) {
        }

        String result;
        String note = null;
        if (th.isAlive()) {
            result = errJson(id, "timeout");
            note = "timeout";
        } else {
            result = h.result == null ? errJson(id, "no result") : h.result;
        }
        if (!id.isEmpty()) dedupPut(id, body, result);
        InstructionAudit.record(id, uid, type, result, System.currentTimeMillis() - t0, note);
        boolean ok = result != null && result.contains("\"ok\":true");
        boolean isTimeout = "timeout".equals(note);
        boolean isCancelled = result != null && result.contains("\"cancelled\":true");
        long ms = System.currentTimeMillis() - t0;
        AgentMetrics.record(ok, isTimeout, ms);
        String ctrlStatus = result != null && result.contains("\"cancelled\":true")
                ? "cancelled" : (isTimeout ? "timeout" : (ok ? "done" : "error"));
        InstrControl.finish(ctrlKey, ctrlStatus);
        try {
            TaskStore store = AgentRuntime.requireTaskStore();
            TaskValues v = new TaskValues();
            v.put("id", id.isEmpty() ? "anon-" + System.currentTimeMillis() : id);
            v.put("uid", uid);
            v.put("type", type);
            v.put("target", "");
            v.put("status", isCancelled ? "cancelled" : (isTimeout ? "timeout" : (ok ? "ok" : "err")));
            v.put("ts", System.currentTimeMillis() / 1000);
            v.put("ms", ms);
            v.put("error", isCancelled ? "用户取消" : (isTimeout ? "timeout" : extractError(result)));
            v.put("request", AgentContext.trim(body, 2000));
            v.put("result", AgentContext.trim(result, 2000));
            store.insertOrReplace("instructions", v);
        } catch (Throwable ignored) {
        }
        try {
            MemoryStore mem = AgentRuntime.memory();
            if (mem != null) {
                JSONObject meta = new JSONObject();
                meta.put("ok", result != null && result.contains("\"ok\":true"));
                meta.put("type", type);
                meta.put("source", "instr");
                String content = type + " " + id + " -> " + AgentContext.trim(result, 200);
                mem.put(uid, "recall", "instruction", "",
                        "in-" + System.currentTimeMillis() + "-" + id,
                        content, meta.toString());
            }
        } catch (Throwable ignored) {
        }
        return result;
    }

    /** 已解析指令的实际分发（在 worker 线程里跑）。 */
    private String dispatch(JSONObject in, String id, String ctrlKey) throws Exception {
        JSONObject out = new JSONObject();
        out.put("id", id);
        String type = in.optString("type", "");
        if ("script".equals(type)) return runScript(in, out, ctrlKey);
        if ("tasks".equals(type)) return runTasks(in, out, ctrlKey);
        out.put("ok", false);
        out.put("code", "BAD_REQUEST");
        out.put("error", "未知指令类型: " + type);
        return out.toString();
    }

    private static String errJson(String id, String err) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id == null ? "" : id);
            o.put("ok", false);
            o.put("code", codeOf(err));
            o.put("error", err == null ? "error" : err);
            return o.toString();
        } catch (Throwable t) {
            return "ERR " + err;
        }
    }

    private static String extractError(String result) {
        if (result == null) return "null";
        try {
            JSONObject o = new JSONObject(result);
            String e = o.optString("error", "");
            if (!e.isEmpty()) return AgentContext.trim(e, 300);
            return "";
        } catch (Throwable t) {
            return result.startsWith("ERR") ? AgentContext.trim(result, 300) : "";
        }
    }

    private static String codeOf(String err) {
        if (err == null) return "UNKNOWN";
        if (err.contains("签名")) return "AUTH";
        if (err.contains("timeout")) return "TIMEOUT";
        if (err.contains("skill_unresolved")) return "SKILL_UNRESOLVED";
        if (err.contains("没有可用目标")) return "NO_TARGET";
        if (err.contains("未知指令类型")) return "BAD_REQUEST";
        if (err.contains("json")) return "BAD_JSON";
        return "ERROR";
    }

    private static synchronized String dedupGet(String id, String body) {
        Cached c = DEDUP.get(id);
        if (c == null) return null;
        if (System.currentTimeMillis() - c.ts > DEDUP_TTL_MS) {
            DEDUP.remove(id);
            return null;
        }
        if (!c.body.equals(body)) return "__DUP_MISMATCH__";
        return c.result;
    }

    private static synchronized void dedupPut(String id, String body, String result) {
        long now = System.currentTimeMillis();
        DEDUP.put(id, new Cached(result, body, now));
        while (DEDUP.size() > DEDUP_CAP) {
            String oldest = DEDUP.keySet().iterator().next();
            DEDUP.remove(oldest);
        }
    }

    private static String verifyGet(String path) {
        String secret = AgentRuntime.instructionSecret();
        if (secret == null || secret.isEmpty()) return "指令签名未配置";
        String ts = queryParam(path, "ts");
        String sig = queryParam(path, "sig");
        if (ts == null || sig == null) return "指令签名不合法";
        long now = System.currentTimeMillis() / 1000;
        long t;
        try { t = Long.parseLong(ts); } catch (Throwable e) { return "指令签名不合法"; }
        if (Math.abs(now - t) > 120) return "签名过期";
        String base = stripParams(path, "ts", "sig");
        if (!InstrCrypto.verifyGet(secret, base, ts, sig)) return "指令签名不合法";
        return null;
    }

    private static String stripParams(String path, String... keys) {
        int q = path.indexOf('?');
        if (q < 0) return path;
        String base = path.substring(0, q);
        String[] kv = path.substring(q + 1).split("&");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < kv.length; i++) {
            int eq = kv[i].indexOf('=');
            String k = eq > 0 ? kv[i].substring(0, eq) : kv[i];
            boolean drop = false;
            for (int j = 0; j < keys.length; j++) if (k.equals(keys[j])) drop = true;
            if (drop || k.isEmpty()) continue;
            if (sb.length() > 0) sb.append('&');
            sb.append(kv[i]);
        }
        return sb.length() == 0 ? base : base + "?" + sb;
    }

    private static String sigError(String path, String body) {
        String secret = AgentRuntime.instructionSecret();
        if (secret == null || secret.isEmpty()) return "指令签名未配置";
        if (!InstrCrypto.verify(secret, body, queryParam(path, "sig"))) return "指令签名不合法";
        return null;
    }

    private static String queryParam(String path, String key) {
        if (path == null) return null;
        int q = path.indexOf('?');
        if (q < 0) return null;
        String[] kv = path.substring(q + 1).split("&");
        for (int i = 0; i < kv.length; i++) {
            int eq = kv[i].indexOf('=');
            if (eq > 0 && kv[i].substring(0, eq).equals(key)) {
                return kv[i].substring(eq + 1);
            }
        }
        return null;
    }

    private String runScript(JSONObject in, JSONObject out, String ctrlKey) throws Exception {
        String platform = in.optString("platform", "virtual");
        if ("browser".equals(platform)) return runBrowserScript(in, out);
        if (!"virtual".equals(platform)) {
            out.put("ok", false);
            out.put("error", "未知 platform: " + platform);
            return out.toString();
        }
        String target = resolveTargetKey(in.optString("target", ""));
        if (target.isEmpty()) {
            out.put("ok", false);
            out.put("error", "没有可用目标");
            return out.toString();
        }
        String code = in.optString("code", "");
        if (code.isEmpty()) {
            out.put("ok", false);
            out.put("error", "empty code");
            return out.toString();
        }
        String lang = in.optString("lang", "js").toLowerCase();
        if (!"lua".equals(lang)) lang = "js";

        /* uses：先按 本地→缓存→旁路 全部解析，缺一即失败 */
        JSONArray uses = in.optJSONArray("uses");
        StringBuilder prelude = new StringBuilder();
        if (uses != null && uses.length() > 0) {
            if ("lua".equals(lang)) {
                prelude.append("local __vd_sk={}\nlocal __vd_depth=0\nlocal __vd_calls=0\n");
            } else {
                prelude.append("window.__vd_sk=window.__vd_sk||{};(function(){var sk=window.__vd_sk;"
                        + "var d=0,c=0;\n");
            }
            for (int i = 0; i < uses.length(); i++) {
                Object uv = uses.opt(i);
                String id = "";
                int ver = 0;
                if (uv instanceof JSONObject) {
                    JSONObject uo = (JSONObject) uv;
                    id = uo.optString("id", "");
                    ver = uo.optInt("version", 0);
                } else if (uv != null) {
                    id = String.valueOf(uv);
                }
                ResolvedSkill sk = AgentSkillStore.resolve(id, ver);
                if (sk == null) {
                    out.put("ok", false);
                    out.put("error", "skill_unresolved: " + id);
                    return out.toString();
                }
                String pf = sk.platform();
                if (!"virtual".equals(pf) && !"any".equals(pf)) {
                    out.put("ok", false);
                    out.put("error", "技能平台不符: " + id + "（platform=" + pf + "）");
                    return out.toString();
                }
                if (!lang.equals(sk.lang())) {
                    out.put("ok", false);
                    out.put("error", "uses 语言与脚本不一致: " + id + " 是 " + sk.lang());
                    return out.toString();
                }
                if ("lua".equals(lang)) {
                    prelude.append("__vd_sk[").append(luaQuote(id)).append("]=function(a)\n")
                           .append("local args={}\n")
                           .append("if a~=nil and a~='' then for w in tostring(a):gmatch('[^%s]+') do args[#args+1]=w end end\n")
                           .append(sk.code).append("\nend\n");
                } else {
                    prelude.append("sk[").append(jsQuote(id)).append("]=function(a){try{return (")
                           .append(sk.code).append(");}catch(e){return 'ERR '+e;}};\n");
                }
            }
            if ("lua".equals(lang)) {
                prelude.append("function skill(id,a)\n")
                       .append("if __vd_depth>=8 then return 'ERR skill depth' end\n")
                       .append("__vd_calls=__vd_calls+1\n")
                       .append("if __vd_calls>50 then return 'ERR skill calls' end\n")
                       .append("local f=__vd_sk[id]; if not f then return 'ERR no skill: '..tostring(id) end\n")
                       .append("__vd_depth=__vd_depth+1\n")
                       .append("local ok,r=pcall(f,a)\n")
                       .append("__vd_depth=__vd_depth-1\n")
                       .append("if not ok then return 'ERR '..tostring(r) end\n")
                       .append("return r\nend\n");
            } else {
                prelude.append("window.skill=function(id,a){if(d>=8)return 'ERR skill depth';"
                        + "if(++c>50)return 'ERR skill calls';var f=sk[id];"
                        + "if(!f)return 'ERR no skill: '+id;d++;try{return f(a);}"
                        + "catch(e){return 'ERR '+e;}finally{d--;}};})();\n");
            }
        }

        String full = prelude + code;
        if (full.length() > 30000) {
            out.put("ok", false);
            out.put("error", "script too large（含 uses 预置 > 30KB）");
            return out.toString();
        }

        InstrControl.update(ctrlKey, 1, 1, "script", full.substring(0, Math.min(60, full.length())));
        if (InstrControl.isCancelled(ctrlKey)) return cancelled(out, ctrlKey);
        /* 指令通道来自云端：Lua 侧 SVIP 双门控按 cloud 来源放行。 */
        String r = NativeTransport.nativeExecAs(target,
                ("lua".equals(lang) ? "lua " : "js ") + full, 3);
        if (InstrControl.isCancelled(ctrlKey)) return cancelled(out, ctrlKey);
        out.put("ok", r != null && !r.startsWith("ERR"));
        out.put("result", r == null ? "" : r);
        return out.toString();
    }

    private static String cancelled(JSONObject out, String ctrlKey) throws Exception {
        out.put("ok", false);
        out.put("cancelled", true);
        out.put("code", "CANCELLED");
        out.put("error", "用户取消");
        out.put("progress", new JSONObject(InstrControl.progressJson(ctrlKey)));
        return out.toString();
    }

    private static String luaQuote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '"') sb.append('\\');
            sb.append(c);
        }
        return sb.append('"').toString();
    }

    private static String jsQuote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '"') sb.append('\\');
            sb.append(c);
        }
        return sb.append('"').toString();
    }

    private String runTasks(JSONObject in, JSONObject out, String ctrlKey) throws Exception {
        String platform = in.optString("platform", "virtual");
        if ("browser".equals(platform)) return runBrowserTasks(in, out, ctrlKey);
        if (!"virtual".equals(platform)) {
            out.put("ok", false);
            out.put("error", "未知 platform: " + platform);
            return out.toString();
        }
        String target = resolveTargetKey(in.optString("target", ""));
        if (target.isEmpty()) {
            out.put("ok", false);
            out.put("error", "没有可用目标");
            return out.toString();
        }
        JSONArray tasks = in.optJSONArray("tasks");
        if (tasks == null || tasks.length() == 0) {
            out.put("ok", false);
            out.put("error", "empty tasks");
            return out.toString();
        }
        VirtualTaskBackend be = new VirtualTaskBackend(target);
        JSONArray steps = new JSONArray();
        boolean allOk = true;
        int done = 0;
        for (int i = 0; i < tasks.length(); i++) {
            JSONObject t = tasks.optJSONObject(i);
            if (t == null) continue;
            if (InstrControl.isCancelled(ctrlKey)) return cancelled(out, ctrlKey);
            InstrControl.update(ctrlKey, i + 1, tasks.length(), "task",
                    i < tasks.length() ? tasks.optJSONObject(i) == null
                            ? "" : tasks.optJSONObject(i).optString("action", "") : "");
            JSONObject step = new JSONObject();
            step.put("n", i + 1);
            JSONArray results = new JSONArray();
            boolean ok = true;

            JSONObject before = be.fp();
            JSONArray skills = t.optJSONArray("skills");
            for (int j = 0; skills != null && j < skills.length() && ok; j++) {
                Object sv = skills.opt(j);
                String sid = null;
                int ver = 0;
                String args = "";
                if (sv instanceof JSONObject) {
                    JSONObject so = (JSONObject) sv;
                    sid = so.optString("id", so.optString("name", ""));
                    ver = so.optInt("version", 0);
                    args = so.optString("args", "");
                } else if (sv != null) {
                    sid = String.valueOf(sv);
                    int at = sid.lastIndexOf('@');
                    if (at > 0) {
                        try { ver = Integer.parseInt(sid.substring(at + 1)); } catch (Throwable ignored) { }
                        sid = sid.substring(0, at);
                    }
                }
                if (sid == null || sid.isEmpty()) {
                    results.put("ERR empty skill id");
                    ok = false;
                    break;
                }
                if (InstrControl.isCancelled(ctrlKey)) return cancelled(out, ctrlKey);
                String r = be.runSkill(sid, ver, args);
                results.put(r == null ? "ERR null" : r);
                if (r == null || r.startsWith("ERR")) ok = false;
            }

            String action = t.optString("action", "");
            if (ok && !action.isEmpty()) {
                if (InstrControl.isCancelled(ctrlKey)) return cancelled(out, ctrlKey);
                String r = be.exec(action);
                results.put(r == null ? "ERR null" : r);
                if (r == null || r.startsWith("ERR")) ok = false;
            }

            String verify = t.optString("verify", "");
            if (ok && !verify.isEmpty()) {
                JSONObject after = be.fp();
                if (!verifyOk(be, verify, before, after)) {
                    results.put("ERR verify: " + verify);
                    ok = false;
                }
            }

            step.put("ok", ok);
            step.put("results", results);
            steps.put(step);
            done++;
            if (!ok) {
                allOk = false;
                break;
            }
        }
        out.put("ok", allOk);
        out.put("summary", done + "/" + tasks.length());
        out.put("steps", steps);
        return out.toString();
    }

    private String runBrowserScript(JSONObject in, JSONObject out) throws Exception {
        WebView wv = mBrowser.activeWebView();
        if (wv == null) {
            out.put("ok", false);
            out.put("error", "浏览器未打开（先进入 AI 浏览器页）");
            return out.toString();
        }
        String code = in.optString("code", "");
        if (code.isEmpty()) {
            out.put("ok", false);
            out.put("error", "empty code");
            return out.toString();
        }
        JSONArray uses = in.optJSONArray("uses");
        StringBuilder pre = new StringBuilder();
        if (uses != null && uses.length() > 0) {
            pre.append("window.__vd_sk=window.__vd_sk||{};window.AGENT_BASE=window.AGENT_BASE||{};")
               .append("(function(){var sk=window.__vd_sk;var d=0,c=0;");
            boolean baseInjected = false;
            for (int i = 0; i < uses.length(); i++) {
                Object uv = uses.opt(i);
                String id = "";
                int ver = 0;
                if (uv instanceof JSONObject) {
                    JSONObject uo = (JSONObject) uv;
                    id = uo.optString("id", "");
                    ver = uo.optInt("version", 0);
                } else if (uv != null) {
                    id = String.valueOf(uv);
                }
                ResolvedSkill sk = AgentSkillStore.resolve(id, ver);
                if (sk == null) {
                    out.put("ok", false);
                    out.put("error", "skill_unresolved: " + id);
                    return out.toString();
                }
                String pf = sk.platform();
                if (!"browser".equals(pf) && !"any".equals(pf)) {
                    out.put("ok", false);
                    out.put("error", "技能平台不符: " + id + "（platform=" + pf + "）");
                    return out.toString();
                }
                if ("base".equals(sk.meta.optString("kind", "use"))) {
                    if (!baseInjected) {
                        String[] bases = AgentSkillStore.namesOfKind("base");
                        for (int b = 0; b < bases.length; b++) {
                            String bc = AgentSkillStore.readCode(bases[b]);
                            if (bc != null && !bc.isEmpty()) {
                                pre.append("try{").append(bc).append("}catch(e){}\n");
                            }
                        }
                        baseInjected = true;
                    }
                    pre.append("sk[").append(jsQuote(id)).append("]=function(a){try{")
                       .append("var f=window.AGENT_BASE[").append(jsQuote(sk.name)).append("];")
                       .append("return f?f(a):'ERR no base ").append(sk.name).append("';")
                       .append("}catch(e){return 'ERR '+e;}};\n");
                } else {
                    pre.append("sk[").append(jsQuote(id)).append("]=function(a){try{return (")
                       .append(sk.code).append(");}catch(e){return 'ERR '+e;}};\n");
                }
            }
            pre.append("window.skill=function(id,a){if(d>=8)return 'ERR skill depth';")
               .append("if(++c>50)return 'ERR skill calls';var f=sk[id];")
               .append("if(!f)return 'ERR no skill: '+id;d++;try{return f(a);}")
               .append("catch(e){return 'ERR '+e;}finally{d--;}};})();\n");
        }
        String full = pre + code;
        if (full.length() > 100000) {
            out.put("ok", false);
            out.put("error", "script too large（含 uses 预置 > 100KB）");
            return out.toString();
        }
        String r = mBrowser.evalJs(wv, full, 8000);
        out.put("ok", r != null && !r.startsWith("ERR"));
        out.put("result", r == null ? "" : r);
        return out.toString();
    }

    private String runBrowserTasks(JSONObject in, JSONObject out, String ctrlKey) throws Exception {
        WebView wv = mBrowser.activeWebView();
        if (wv == null) {
            out.put("ok", false);
            out.put("error", "浏览器未打开（先进入 AI 浏览器页）");
            return out.toString();
        }
        JSONArray tasks = in.optJSONArray("tasks");
        if (tasks == null || tasks.length() == 0) {
            out.put("ok", false);
            out.put("error", "empty tasks");
            return out.toString();
        }
        TaskBackend be = mBrowser.newTaskBackend(wv);
        JSONArray steps = new JSONArray();
        boolean allOk = true;
        int done = 0;
        for (int i = 0; i < tasks.length(); i++) {
            JSONObject t = tasks.optJSONObject(i);
            if (t == null) continue;
            if (InstrControl.isCancelled(ctrlKey)) return cancelled(out, ctrlKey);
            InstrControl.update(ctrlKey, i + 1, tasks.length(), "task",
                    i < tasks.length() ? tasks.optJSONObject(i) == null
                            ? "" : tasks.optJSONObject(i).optString("action", "") : "");
            JSONObject step = new JSONObject();
            step.put("n", i + 1);
            JSONArray results = new JSONArray();
            boolean ok = true;
            JSONObject before = be.fp();

            JSONArray skills = t.optJSONArray("skills");
            for (int j = 0; skills != null && j < skills.length() && ok; j++) {
                Object sv = skills.opt(j);
                String sid = null;
                int ver = 0;
                String args = "";
                if (sv instanceof JSONObject) {
                    JSONObject so = (JSONObject) sv;
                    sid = so.optString("id", so.optString("name", ""));
                    ver = so.optInt("version", 0);
                    args = so.optString("args", "");
                } else if (sv != null) {
                    sid = String.valueOf(sv);
                }
                if (sid == null || sid.isEmpty()) {
                    results.put("ERR empty skill id");
                    ok = false;
                    break;
                }
                String cmd = "skill " + sid + (ver > 0 ? "@" + ver : "")
                        + (args.isEmpty() ? "" : " " + args);
                String r = be.exec(cmd);
                results.put(r == null ? "ERR null" : r);
                if (r == null || r.startsWith("ERR")) ok = false;
            }

            String action = t.optString("action", "");
            if (ok && !action.isEmpty()) {
                if (InstrControl.isCancelled(ctrlKey)) return cancelled(out, ctrlKey);
                String r = be.exec(action);
                results.put(r == null ? "ERR null" : r);
                if (r == null || r.startsWith("ERR")) ok = false;
            }

            String verify = t.optString("verify", "");
            if (ok && !verify.isEmpty()) {
                JSONObject after = be.fp();
                if (!verifyOk(be, verify, before, after)) {
                    results.put("ERR verify: " + verify);
                    ok = false;
                }
            }

            step.put("ok", ok);
            step.put("results", results);
            steps.put(step);
            done++;
            if (!ok) {
                allOk = false;
                break;
            }
        }
        out.put("ok", allOk);
        out.put("summary", done + "/" + tasks.length());
        out.put("steps", steps);
        return out.toString();
    }

    private static boolean verifyOk(TaskBackend be, String verify,
                                    JSONObject before, JSONObject after) {
        String v = verify.trim();
        if ("changed".equals(v))
            return before != null && after != null && !TaskRuntime.sameState(before, after);
        if ("same".equals(v))
            return TaskRuntime.sameState(before, after);
        if (v.startsWith("contains:")) return be.containsText(v.substring(9));
        if (v.startsWith("url:"))
            return after != null && after.optString("url", "").contains(v.substring(4));
        return false;
    }

    /* ---------------- 统一观测（Grounding） ---------------- */

    /* ---------------- 图片回传（端侧 → agent 内联 base64） ---------------- */

    private String captureImage(String platform, int maxpx) {
        java.io.File tmp = null;
        try {
            Bitmap src = null;
            if ("browser".equals(platform)) {
                WebView wv = mBrowser.activeWebView();
                if (wv == null) return "ERR 浏览器未打开";
                java.io.File d = new java.io.File(mCtx.getFilesDir(), "shots");
                if (!d.exists()) d.mkdirs();
                tmp = new java.io.File(d, "img_" + System.currentTimeMillis() + ".png");
                String r = mBrowser.screenshot(wv, tmp);
                if (!"ok".equals(r)) return "ERR image: " + r;
                src = BitmapFactory.decodeFile(tmp.getAbsolutePath());
            } else {
                String target = resolveTargetKey("");
                if (target.isEmpty()) return "ERR 没有可用目标";
                java.io.File d = new java.io.File(mCtx.getFilesDir(), "shots");
                if (!d.exists()) d.mkdirs();
                tmp = new java.io.File(d, "img_" + System.currentTimeMillis() + ".png");
                String r = NativeTransport.nativeExec(target, "shot " + tmp.getAbsolutePath());
                if (r != null && r.startsWith("ERR")) return "ERR image: " + r;
                src = BitmapFactory.decodeFile(tmp.getAbsolutePath());
            }
            if (src == null) return "ERR image decode";
            int w = src.getWidth(), h = src.getHeight();
            if (w <= 0 || h <= 0) {
                src.recycle();
                return "ERR image size 0";
            }
            int max = Math.max(w, h);
            Bitmap scaled = src;
            if (max > maxpx) {
                float s = (float) maxpx / max;
                int nw = Math.max(1, Math.round(w * s));
                int nh = Math.max(1, Math.round(h * s));
                scaled = Bitmap.createScaledBitmap(src, nw, nh, true);
                if (scaled != src) src.recycle();
            }
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 75, bo);
            int nw2 = scaled.getWidth(), nh2 = scaled.getHeight();
            scaled.recycle();
            byte[] jpg = bo.toByteArray();
            if (jpg.length > 1500 * 1024) return "ERR image too large: " + jpg.length;
            String b64 = android.util.Base64.encodeToString(jpg, android.util.Base64.NO_WRAP);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("platform", platform);
            out.put("mime", "image/jpeg");
            out.put("width", nw2);
            out.put("height", nh2);
            out.put("bytes", jpg.length);
            out.put("data", b64);
            return out.toString();
        } catch (Throwable t) {
            return "ERR image: " + t;
        } finally {
            if (tmp != null && tmp.exists()) tmp.delete();
        }
    }

    private String observe(String platform, boolean wantShot) {
        try {
            JSONObject out = new JSONObject();
            out.put("platform", platform == null ? "virtual" : platform);
            out.put("ts", System.currentTimeMillis());
            if ("browser".equals(platform)) {
                WebView wv = mBrowser.activeWebView();
                if (wv == null) return "ERR 浏览器未打开";
                TaskBackend be = mBrowser.newTaskBackend(wv);
                String probe = be.probe();
                if (probe == null || !probe.startsWith("{")) return "ERR observe: " + probe;
                JSONObject p = new JSONObject(probe);
                out.put("title", p.optString("title", ""));
                out.put("url", p.optString("url", ""));
                JSONArray screen = new JSONArray();
                screen.put(p.optInt("innerW", 0));
                screen.put(p.optInt("innerH", 0));
                screen.put(0);
                out.put("screen", screen);
                JSONArray els = new JSONArray();
                JSONArray bs = p.optJSONArray("buttons");
                for (int i = 0; bs != null && i < bs.length() && els.length() < 60; i++) {
                    JSONObject b = bs.optJSONObject(i);
                    if (b == null) continue;
                    els.put(browserElement("btn" + i, "button", b.optString("t", ""),
                            null, b.optJSONArray("r")));
                }
                JSONArray ls = p.optJSONArray("links");
                for (int i = 0; ls != null && i < ls.length() && els.length() < 60; i++) {
                    JSONObject l = ls.optJSONObject(i);
                    if (l == null) continue;
                    els.put(browserElement("link" + i, "link", l.optString("t", ""),
                            l.optString("h", ""), l.optJSONArray("r")));
                }
                out.put("elements", els);
                out.put("count", els.length());
                if (wantShot) {
                    java.io.File d = new java.io.File(mCtx.getFilesDir(), "shots");
                    if (!d.exists()) d.mkdirs();
                    java.io.File f = new java.io.File(d, "obs_" + System.currentTimeMillis() + ".png");
                    String sr = mBrowser.screenshot(wv, f);
                    if ("ok".equals(sr) && f.exists() && f.length() > 0) {
                        JSONObject shot = new JSONObject();
                        shot.put("path", f.getAbsolutePath());
                        shot.put("bytes", f.length());
                        out.put("screenshot", shot);
                    } else {
                        out.put("screenshot_error", sr);
                    }
                }
                return out.toString();
            }
            String target = resolveTargetKey("");
            if (target.isEmpty()) return "ERR 没有可用目标";
            String dump = NativeTransport.nativeExec(target, "dump");
            if (dump == null || !dump.startsWith("{")) return "ERR observe: " + dump;
            JSONObject d = new JSONObject(dump);
            out.put("target", target);
            out.put("activity", d.optString("activity", ""));
            out.put("snapshot", d.optInt("snapshot", 0));
            JSONArray els = new JSONArray();
            JSONArray nodes = d.optJSONArray("nodes");
            for (int i = 0; nodes != null && i < nodes.length() && els.length() < 60; i++) {
                JSONObject n = nodes.optJSONObject(i);
                if (n == null || n.optInt("v", 0) != 0) continue;
                JSONObject e = new JSONObject();
                e.put("ref", "n" + n.optInt("i", i));
                e.put("role", simpleClass(n.optString("c", "")));
                String t = n.optString("t", n.optString("d", ""));
                e.put("text", AgentContext.trim(t, 60));
                e.put("bounds", n.optJSONArray("b"));
                e.put("clickable", n.optInt("k", 0) != 0);
                e.put("editable", n.optInt("e", 0) != 0);
                els.put(e);
            }
            out.put("elements", els);
            out.put("count", els.length());
            String profile = "";
            int h = target.indexOf('#');
            if (h > 0) profile = target.substring(h + 1);
            int[] m = NativeTransport.nativeProfileMetrics(profile);
            if (m != null && m.length >= 3) {
                JSONArray screen = new JSONArray();
                screen.put(m[0]);
                screen.put(m[1]);
                screen.put(m[2]);
                out.put("screen", screen);
            }
            if (wantShot) {
                java.io.File sd = new java.io.File(mCtx.getFilesDir(), "shots");
                if (!sd.exists()) sd.mkdirs();
                java.io.File f = new java.io.File(sd, "obs_" + System.currentTimeMillis() + ".png");
                String sr = NativeTransport.nativeExec(target, "shot " + f.getAbsolutePath());
                if (sr != null && sr.startsWith("ERR")) {
                    out.put("screenshot_error", sr);
                } else if (f.exists() && f.length() > 0) {
                    JSONObject shot = new JSONObject();
                    shot.put("path", f.getAbsolutePath());
                    shot.put("bytes", f.length());
                    out.put("screenshot", shot);
                } else {
                    out.put("screenshot_error", "未生成文件");
                }
            }
            return out.toString();
        } catch (Throwable t) {
            return "ERR observe: " + t;
        }
    }

    private static JSONObject browserElement(String ref, String role, String text,
                                             String href, JSONArray center) {
        JSONObject e = new JSONObject();
        try {
            e.put("ref", ref);
            e.put("role", role);
            e.put("text", AgentContext.trim(text, 60));
            if (href != null && !href.isEmpty()) e.put("href", href);
            if (center != null) {
                JSONArray b = new JSONArray();
                b.put(center.optInt(0));
                b.put(center.optInt(1));
                b.put(0);
                b.put(0);
                e.put("bounds", b);
                e.put("center", center);
            }
        } catch (Throwable ignored) {
        }
        return e;
    }

    private static String simpleClass(String c) {
        int i = c.lastIndexOf('.');
        return i >= 0 ? c.substring(i + 1) : c;
    }

    /** 能力清单（远端/目标维度）。 */
    private String capsJson() {
        try {
            JSONObject out = new JSONObject();
            out.put("version", 1);
            out.put("agent", "vdesk");
            JSONArray virtualCmds = new JSONArray();
            String[] v = {"ping", "dump", "focus", "ready", "click", "type", "swipe", "back",
                    "js", "batch", "waitidle", "lua", "luaskill", "shot", "shotpx", "cap",
                    "dumps", "dumpget", "dumpsclear", "webspoof", "suicide"};
            for (int i = 0; i < v.length; i++) virtualCmds.put(v[i]);
            JSONArray browserCmds = new JSONArray();
            String[] b = {"goto", "clicktext", "click", "type", "scroll", "scrollinto", "back",
                    "waitfor", "text", "probe", "fp", "waitidle", "js", "skill", "task", "step",
                    "netlog", "netreq", "netjson", "fetchurl", "posturl"};
            for (int i = 0; i < b.length; i++) browserCmds.put(b[i]);
            out.put("virtual", virtualCmds);
            out.put("browser", browserCmds);
            out.put("browser_open", mBrowser.activeWebView() != null);
            JSONObject feat = new JSONObject();
            feat.put("instructions", true);
            feat.put("skills", true);
            feat.put("memory", true);
            feat.put("artifact", true);
            feat.put("observe", true);
            out.put("features", feat);
            return out.toString();
        } catch (Throwable t) {
            return "ERR caps: " + t;
        }
    }

    private static String resolveTargetKey(String token) {
        if (token != null && !token.isEmpty()) {
            String k = AgentTargets.resolveTarget(token);
            return k != null ? k : token;
        }
        String fg = AgentTargets.foregroundTarget();
        if (fg != null && !fg.isEmpty()) return fg;
        String last = AgentTargets.lastKey();
        return last == null ? "" : last;
    }

    /** 进程 CPU/内存快照（本 uid 全部进程；utime/stime 单位 = 10ms tick）。 */
    private String runPerf() {
        int uid = android.os.Process.myUid();
        java.util.ArrayList<String> lines = new java.util.ArrayList<>();
        java.util.ArrayList<Long> pids = new java.util.ArrayList<>();
        java.io.File[] ps = new java.io.File("/proc").listFiles();
        if (ps != null) {
            for (java.io.File d : ps) {
                if (!isDigits(d.getName())) continue;
                String base = "/proc/" + d.getName();
                String st = readSmall(base + "/status", 4096);
                if (st == null || !uidLineMatches(st, uid)) continue;
                long ut = 0, stt = 0;
                String stat = readSmall(base + "/stat", 2048);
                if (stat != null) {
                    int rp = stat.lastIndexOf(')');
                    if (rp > 0) {
                        String[] t = stat.substring(rp + 1).trim().split("\\s+");
                        /* t[0]=state(3) … utime(14)=t[11], stime(15)=t[12] */
                        try { if (t.length > 12) { ut = Long.parseLong(t[11]); stt = Long.parseLong(t[12]); } }
                        catch (Throwable ignored) { }
                    }
                }
                String cmd = readSmall(base + "/cmdline", 256);
                if (cmd != null) cmd = cmd.replace('\0', ' ').trim();
                String statm = readSmall(base + "/statm", 128);
                long rssKb = 0;
                if (statm != null) {
                    String[] t = statm.trim().split("\\s+");
                    try { if (t.length > 1) rssKb = Long.parseLong(t[1]) * 4; } catch (Throwable ignored) { }
                }
                String threads = fieldOf(st, "Threads:");
                long pid = 0;
                try { pid = Long.parseLong(d.getName()); } catch (Throwable ignored) { }
                pids.add(pid);
                lines.add("pid=" + d.getName() + " cpu_ticks=" + (ut + stt)
                        + " rss=" + rssKb + "KB threads=" + (threads == null ? "?" : threads)
                        + " cmd=" + (cmd == null ? "?" : cmd));
            }
        }
        for (int i = 0; i < pids.size(); i++) {
            for (int j = i + 1; j < pids.size(); j++) {
                if (pids.get(j) > pids.get(i)) {
                    long tp = pids.get(i); pids.set(i, pids.get(j)); pids.set(j, tp);
                    String ts = lines.get(i); lines.set(i, lines.get(j)); lines.set(j, ts);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        Runtime rt = Runtime.getRuntime();
        sb.append("jvm used=").append((rt.totalMemory() - rt.freeMemory()) / 1024)
          .append("KB native_heap=").append(android.os.Debug.getNativeHeapAllocatedSize() / 1024)
          .append("KB\n");
        for (String l : lines) sb.append(l).append('\n');
        return sb.toString();
    }

    /** Java 堆转储（debuggable 才成功；会短暂停顿应用，按需调用）。 */
    private String runHprof() {
        try {
            java.io.File dir = new java.io.File(mCtx.getFilesDir(), "out");
            if (!dir.exists()) dir.mkdirs();
            String ts = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss",
                    java.util.Locale.US).format(new java.util.Date());
            java.io.File f = new java.io.File(dir, "hprof_" + ts + ".hprof");
            android.os.Debug.dumpHprofData(f.getAbsolutePath());
            return f.getAbsolutePath() + " " + f.length();
        } catch (Throwable t) {
            return "ERR hprof: " + t;
        }
    }

    /** 诊断报告技能：diag list / diag cat <文件名>（files/out 下 jcrash_/anr_/crash_ 报告）。 */
    private String runDiag(String args) {
        java.io.File dir = new java.io.File(mCtx.getFilesDir(), "out");
        String a = args == null ? "list" : args.trim();
        if (a.isEmpty() || "list".equals(a)) {
            java.io.File[] fs = dir.listFiles();
            if (fs == null) return "(no reports)";
            java.util.ArrayList<java.io.File> hit = new java.util.ArrayList<>();
            for (java.io.File f : fs) {
                String n = f.getName();
                if (f.isFile() && (n.startsWith("jcrash_") || n.startsWith("anr_")
                        || n.startsWith("crash_"))) hit.add(f);
            }
            /* 手动按 mtime 倒序（d8 对泛型 Comparator 实现会崩）。 */
            for (int i = 0; i < hit.size(); i++) {
                for (int j = i + 1; j < hit.size(); j++) {
                    if (hit.get(j).lastModified() > hit.get(i).lastModified()) {
                        java.io.File tmp = hit.get(i); hit.set(i, hit.get(j)); hit.set(j, tmp);
                    }
                }
            }
            StringBuilder sb = new StringBuilder();
            int n = 0;
            for (java.io.File f : hit) {
                if (n++ >= 50) break;
                sb.append(f.getName()).append(' ').append(f.length()).append("B ")
                  .append(android.text.format.DateFormat.format("MM-dd HH:mm:ss", f.lastModified()))
                  .append('\n');
            }
            return sb.length() == 0 ? "(no reports)" : sb.toString();
        }
        if ("state".equals(a)) return processState();
        if ("bundle".equals(a)) return makeBundle(dir);
        if (a.equals("engine") || a.startsWith("engine ")) return runEngine(a.substring(6).trim());
        if (a.startsWith("get ")) return getChunk(dir, a.substring(4).trim());
        if (a.startsWith("cat ")) {
            String name = a.substring(4).trim();
            if (name.isEmpty() || name.contains("/") || name.contains("\\") || name.contains(".."))
                return "ERR 非法文件名";
            if (!(name.startsWith("jcrash_") || name.startsWith("anr_") || name.startsWith("crash_")))
                return "ERR 只允许诊断报告（jcrash_/anr_/crash_）";
            java.io.File f = new java.io.File(dir, name);
            if (!f.isFile()) return "ERR 没有 " + name;
            try {
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                byte[] b = new byte[(int) Math.min(f.length(), 256 * 1024)];
                int r = in.read(b);
                in.close();
                return r <= 0 ? "" : new String(b, 0, r, "UTF-8");
            } catch (Throwable t) {
                return "ERR " + t;
            }
        }
        return "ERR 用法: diag list | diag state | diag bundle | diag get <文件> <off> <len> | diag cat <文件名>";
    }

    /** 引擎 so 版本目录：list / use <ver> / put <ver> <off> <base64>。 */
    private String runEngine(String args) {
        java.io.File sdk = new java.io.File(mCtx.getFilesDir(), "sdk");
        String a = args == null ? "" : args.trim();
        if (a.isEmpty() || "list".equals(a)) {
            StringBuilder sb = new StringBuilder("sdk=" + sdk.getAbsolutePath() + "\n");
            try {
                String cur = "";
                java.io.File ptr = new java.io.File(sdk, "current.json");
                if (ptr.isFile()) {
                    byte[] b = readFile(ptr, 2048);
                    if (b != null) cur = new String(b, "UTF-8").trim();
                }
                sb.append("current=").append(cur.isEmpty() ? "(none)" : cur).append('\n');
                java.io.File[] all = sdk.listFiles();
                int boots = 0, fails = 0;
                if (all != null) for (java.io.File f : all) {
                    String n = f.getName();
                    if (f.isFile() && n.startsWith("boot_ok.")) boots++;
                }
                java.io.File fd = new java.io.File(sdk, "fail");
                java.io.File[] ff = fd.listFiles();
                if (ff != null) fails = ff.length;
                sb.append("boot_ok=").append(boots).append(" load_fail=").append(fails).append('\n');
                java.io.File[] fs = sdk.listFiles();
                if (fs != null) {
                    for (java.io.File f : fs) {
                        if (!f.isDirectory()) continue;
                        java.io.File so = new java.io.File(f, "libengine.so");
                        sb.append(f.getName()).append(' ').append(so.length()).append("B ")
                          .append(so.isFile() ? "ok" : "missing").append('\n');
                    }
                }
            } catch (Throwable t) {
                return "ERR engine list: " + t;
            }
            return sb.toString();
        }
        if (a.startsWith("use ")) {
            String rest = a.substring(4).trim();
            int sp = rest.indexOf(' ');
            String ver = sp > 0 ? rest.substring(0, sp) : rest;
            String wantSha = sp > 0 ? rest.substring(sp + 1).trim() : "";
            if (!validVer(ver)) return "ERR 非法版本名";
            java.io.File so = new java.io.File(new java.io.File(sdk, ver), "libengine.so");
            if (!so.isFile() || so.length() < 100 * 1024)
                return "ERR 版本 " + ver + " 的 libengine.so 缺失/过小";
            try {
                so.setReadable(true, false);
                so.setWritable(false, false);
                so.setExecutable(false, false);
                String got = com.sanbuff.virtual.EngineSoLoader.sha256(so);
                if (!wantSha.isEmpty() && !wantSha.equalsIgnoreCase(got))
                    return "ERR sha256 不匹配（want=" + wantSha + " got=" + got + "）";
                java.io.File apkver = new java.io.File(sdk, "apkver.txt");
                String av = "";
                byte[] ab = readFile(apkver, 128);
                if (ab != null) av = new String(ab, "UTF-8").trim();
                org.json.JSONObject ptrObj = new org.json.JSONObject();
                ptrObj.put("version", ver);
                ptrObj.put("sha256", got);
                ptrObj.put("apkVer", av);
                ptrObj.put("since", System.currentTimeMillis() / 1000);
                java.io.File ptr = new java.io.File(sdk, "current.json");
                java.io.File tmp = new java.io.File(sdk, "current.json.tmp");
                java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
                out.write(ptrObj.toString().getBytes("UTF-8"));
                out.close();
                if (!tmp.renameTo(ptr)) { ptr.delete(); tmp.renameTo(ptr); }
                return "ok current=" + ver + " sha256=" + got
                        + "（对**新起**的目标进程生效；失败会自动回滚）";
            } catch (Throwable t) {
                return "ERR engine use: " + t;
            }
        }
        if (a.startsWith("reload")) {
            return reloadChildProcesses();
        }
        if (a.equals("clean")) {
            int n = 0;
            java.io.File[] all = sdk.listFiles();
            if (all != null) for (java.io.File f : all) {
                String nm = f.getName();
                if (f.isFile() && (nm.startsWith("boot_ok.") || nm.startsWith("guard_fail.")
                        || nm.startsWith("rollback_"))) { f.delete(); n++; }
            }
            java.io.File fd = new java.io.File(sdk, "fail");
            java.io.File[] ff = fd.listFiles();
            if (ff != null) for (java.io.File f : ff) { f.delete(); n++; }
            return "clean: removed " + n + " 条标记/失败记录（版本目录保留）";
        }
        if (a.startsWith("put ")) {
            String rest = a.substring(4).trim();
            int sp1 = rest.indexOf(' ');
            int sp2 = sp1 > 0 ? rest.indexOf(' ', sp1 + 1) : -1;
            if (sp2 <= 0) return "ERR 用法: diag engine put <ver> <off> <base64>";
            String ver = rest.substring(0, sp1).trim();
            if (!validVer(ver)) return "ERR 非法版本名";
            long off;
            try { off = Long.parseLong(rest.substring(sp1 + 1, sp2).trim()); }
            catch (Throwable t) { return "ERR offset"; }
            if (off < 0 || off > 64L * 1024 * 1024) return "ERR offset 越界";
            String b64 = rest.substring(sp2 + 1).trim();
            if (b64.length() > 96 * 1024) return "ERR 分片过大（base64 ≤ 96KB）";
            byte[] data;
            try { data = java.util.Base64.getDecoder().decode(b64); }
            catch (Throwable t) { return "ERR base64: " + t; }
            try {
                java.io.File d = new java.io.File(sdk, ver);
                if (!d.exists()) d.mkdirs();
                java.io.RandomAccessFile raf =
                        new java.io.RandomAccessFile(new java.io.File(d, "libengine.so"), "rw");
                raf.seek(off);
                raf.write(data);
                long size = raf.length();
                raf.close();
                return "ok " + ver + " wrote=" + data.length + " size=" + size;
            } catch (Throwable t) {
                return "ERR engine put: " + t;
            }
        }
        return "ERR 用法: diag engine list | use <ver> | put <ver> <off> <base64>";
    }

    /** 回收本 uid 的子进程（池/stub），让新版本在下一次拉起时生效。 */
    private String reloadChildProcesses() {
        int uid = android.os.Process.myUid();
        int me = android.os.Process.myPid();
        int n = 0;
        java.io.File[] ps = new java.io.File("/proc").listFiles();
        if (ps == null) return "ERR 读 /proc 失败";
        for (java.io.File d : ps) {
            if (!isDigits(d.getName())) continue;
            int pid;
            try { pid = Integer.parseInt(d.getName()); } catch (Throwable t) { continue; }
            if (pid == me) continue;
            String base = "/proc/" + pid;
            /* 池/stub 进程的 cmdline 可能被伪装成目标包名（不再带 ':'）⇒ 不按名字筛，
             * 只排除自己（主进程），其余同 uid 进程一律回收。 */
            String st = readSmall(base + "/status", 4096);
            if (st == null || !uidLineMatches(st, uid)) continue;
            try {
                android.os.Process.sendSignal(pid, 9);
                n++;
            } catch (Throwable ignored) { }
        }
        return "reload: killed " + n + " 个子进程；重新 vopen 后加载当前版本";
    }

    private static boolean validVer(String ver) {
        if (ver == null || ver.isEmpty() || ver.length() > 64) return false;
        for (int i = 0; i < ver.length(); i++) {
            char c = ver.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.')) return false;
        }
        return !ver.contains("..");
    }

    /** 打一个诊断包：状态 + 目标 + 最近日志 + 最近报告，返回 "路径 大小"。 */
    private String makeBundle(java.io.File dir) {
        try {
            if (!dir.exists()) dir.mkdirs();
            String ts = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss",
                    java.util.Locale.US).format(new java.util.Date());
            java.io.File zip = new java.io.File(dir, "diag_" + ts + ".zip");
            java.util.zip.ZipOutputStream zos =
                    new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(zip));
            putText(zos, "state.txt", processState());
            try {
                putText(zos, "targets.json", AgentTargets.targetsJson());
            } catch (Throwable ignored) { }
            putText(zos, "logcat.txt", trim(runLogcat("1000"), 512 * 1024));
            /* 最近报告：按 mtime 倒序取 10 个，总量 ≤ 2MB。 */
            java.io.File[] fs = dir.listFiles();
            java.util.ArrayList<java.io.File> hit = new java.util.ArrayList<>();
            if (fs != null) {
                for (java.io.File f : fs) {
                    String n = f.getName();
                    if (f.isFile() && (n.startsWith("jcrash_") || n.startsWith("anr_")
                            || n.startsWith("crash_"))) hit.add(f);
                }
            }
            for (int i = 0; i < hit.size(); i++) {
                for (int j = i + 1; j < hit.size(); j++) {
                    if (hit.get(j).lastModified() > hit.get(i).lastModified()) {
                        java.io.File t = hit.get(i); hit.set(i, hit.get(j)); hit.set(j, t);
                    }
                }
            }
            long budget = 2 * 1024 * 1024;
            int n = 0;
            for (java.io.File f : hit) {
                if (n++ >= 10 || f.length() > budget) break;
                budget -= f.length();
                putBytes(zos, f.getName(), readFile(f, 512 * 1024));
            }
            zos.close();
            return zip.getAbsolutePath() + " " + zip.length();
        } catch (Throwable t) {
            return "ERR bundle: " + t;
        }
    }

    private static void putText(java.util.zip.ZipOutputStream zos, String name, String text)
            throws java.io.IOException {
        putBytes(zos, name, text == null ? new byte[0] : text.getBytes("UTF-8"));
    }

    private static void putBytes(java.util.zip.ZipOutputStream zos, String name, byte[] data)
            throws java.io.IOException {
        if (data == null) return;
        java.util.zip.ZipEntry e = new java.util.zip.ZipEntry(name);
        zos.putNextEntry(e);
        zos.write(data);
        zos.closeEntry();
    }

    /** 分片读取（base64 文本，供远程通道整块拉回二进制产物）。 */
    private String getChunk(java.io.File dir, String args) {
        String[] t = args.split("\\s+");
        if (t.length < 1 || t[0].isEmpty()) return "ERR 用法: diag get <文件> <off> <len>";
        String name = t[0];
        if (name.contains("/") || name.contains("\\") || name.contains(".."))
            return "ERR 非法文件名";
        if (!(name.startsWith("jcrash_") || name.startsWith("anr_") || name.startsWith("crash_")
                || name.startsWith("diag_") || name.startsWith("hprof_")))
            return "ERR 只允许诊断产物";
        long off = 0, len = 32768;
        try { if (t.length > 1) off = Long.parseLong(t[1]); } catch (Throwable ignored) { }
        try { if (t.length > 2) len = Long.parseLong(t[2]); } catch (Throwable ignored) { }
        if (off < 0) off = 0;
        if (len <= 0 || len > 49152) len = 49152;
        java.io.File f = new java.io.File(dir, name);
        if (!f.isFile()) return "ERR 没有 " + name;
        java.io.RandomAccessFile raf = null;
        try {
            raf = new java.io.RandomAccessFile(f, "r");
            long size = raf.length();
            if (off >= size) return "";
            raf.seek(off);
            int n = (int) Math.min(len, size - off);
            byte[] b = new byte[n];
            int r = raf.read(b);
            if (r <= 0) return "";
            return java.util.Base64.getEncoder().encodeToString(
                    r == n ? b : java.util.Arrays.copyOf(b, r));
        } catch (Throwable t2) {
            return "ERR " + t2;
        } finally {
            if (raf != null) try { raf.close(); } catch (Throwable ignored) { }
        }
    }

    private static String trim(String s, int cap) {
        if (s == null) return "";
        return s.length() <= cap ? s : s.substring(0, cap);
    }

    private static byte[] readFile(java.io.File f, int cap) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            byte[] b = new byte[(int) Math.min(f.length(), cap)];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            return n == b.length ? b : java.util.Arrays.copyOf(b, n);
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    /** 进程快照：本 uid 下所有进程（主/池/目标伪装名）+ 目标注册表 + 运行时内存。 */
    private String processState() {
        StringBuilder sb = new StringBuilder(4096);
        int uid = android.os.Process.myUid();
        java.io.File[] ps = new java.io.File("/proc").listFiles();
        java.util.ArrayList<String> lines = new java.util.ArrayList<>();
        java.util.ArrayList<Long> pids = new java.util.ArrayList<>();
        if (ps != null) {
            for (java.io.File d : ps) {
                String n = d.getName();
                if (!isDigits(n)) continue;
                String base = "/proc/" + n;
                String st = readSmall(base + "/status", 4096);
                if (st == null || !uidLineMatches(st, uid)) continue;
                String cmd = readSmall(base + "/cmdline", 256);
                if (cmd != null) cmd = cmd.replace('\0', ' ').trim();
                String threads = fieldOf(st, "Threads:");
                String statm = readSmall(base + "/statm", 128);
                long rssKb = 0;
                if (statm != null) {
                    String[] t = statm.trim().split("\\s+");
                    if (t.length > 1) {
                        try { rssKb = Long.parseLong(t[1]) * 4; } catch (Throwable ignored) { }
                    }
                }
                long pid = 0;
                try { pid = Long.parseLong(n); } catch (Throwable ignored) { }
                pids.add(pid);
                lines.add("pid=" + n + " threads=" + (threads == null ? "?" : threads)
                        + " rss=" + rssKb + "KB cmd=" + (cmd == null ? "?" : cmd));
            }
        }
        /* 手动按 pid 倒序（d8 对泛型 Comparator 实现会崩）。 */
        for (int i = 0; i < pids.size(); i++) {
            for (int j = i + 1; j < pids.size(); j++) {
                if (pids.get(j) > pids.get(i)) {
                    long tp = pids.get(i); pids.set(i, pids.get(j)); pids.set(j, tp);
                    String ts = lines.get(i); lines.set(i, lines.get(j)); lines.set(j, ts);
                }
            }
        }
        sb.append("uid=").append(uid).append(" procs=").append(lines.size()).append('\n');
        for (String l : lines) sb.append(l).append('\n');
        try {
            sb.append("targets=").append(AgentTargets.targetsJson()).append('\n');
            String[] keys = AgentTargets.keys();
            for (String k : keys) {
                String r = NativeTransport.nativeExec(k, "counters");
                sb.append("target ").append(k).append(": ")
                  .append(r == null ? "null" : r).append('\n');
            }
        } catch (Throwable ignored) { }
        Runtime rt = Runtime.getRuntime();
        sb.append("jvm used=").append((rt.totalMemory() - rt.freeMemory()) / 1024)
          .append("KB total=").append(rt.totalMemory() / 1024).append("KB\n");
        return sb.toString();
    }

    private static boolean isDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++)
            if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        return true;
    }

    private static boolean uidLineMatches(String status, int uid) {
        String u = fieldOf(status, "Uid:");
        if (u == null) return false;
        String first = u.trim().split("\\s+")[0];
        try { return Integer.parseInt(first) == uid; } catch (Throwable t) { return false; }
    }

    private static String fieldOf(String text, String key) {
        int i = text.indexOf(key);
        if (i < 0) return null;
        int e = text.indexOf('\n', i);
        return e < 0 ? text.substring(i + key.length()).trim()
                     : text.substring(i + key.length(), e).trim();
    }

    private static String readSmall(String path, int cap) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(path);
            byte[] b = new byte[cap];
            int n = in.read(b);
            return n <= 0 ? "" : new String(b, 0, n, "UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    /** 宿主诊断技能：logcat [行数] [过滤子串] —— 读最近日志（主进程没装自定义 seccomp）。 */
    private String runLogcat(String args) {
        int lines = 200;
        String filter = "";
        String a = args == null ? "" : args.trim();
        if (!a.isEmpty()) {
            int sp = a.indexOf(' ');
            String first = sp > 0 ? a.substring(0, sp) : a;
            boolean numeric = true;
            for (int i = 0; i < first.length(); i++)
                if (first.charAt(i) < '0' || first.charAt(i) > '9') { numeric = false; break; }
            if (numeric && !first.isEmpty()) {
                try { lines = Integer.parseInt(first); } catch (Throwable ignored) { }
                filter = sp > 0 ? a.substring(sp + 1).trim() : "";
            } else {
                filter = a;
            }
        }
        if (lines < 1) lines = 1;
        if (lines > 2000) lines = 2000;
        /* 有过滤子串时多取一些（先按系统总量取，再过滤），否则 -t N 常常一条都命中不了。 */
        int fetch = filter.isEmpty() ? lines : Math.max(lines * 10, 500);
        if (fetch > 20000) fetch = 20000;
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/logcat", "-d", "-v", "time",
                    "-t", String.valueOf(fetch)).redirectErrorStream(true).start();
            /* 必须先读输出再 waitFor：输出超过管道缓冲（~64KB）时 logcat 会写阻塞、
             * 永远不退出 ⇒ 先等退出会误报超时（-t 500 就会踩到）。 */
            java.io.InputStream is = p.getInputStream();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > 256 * 1024) break;
            }
            is.close();
            if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                try { p.destroy(); } catch (Throwable ignored) { }
            }
            String text = bo.toString("UTF-8");
            if (filter.isEmpty()) return text;
            StringBuilder sb = new StringBuilder();
            for (String line : text.split("\n")) {
                if (line.contains(filter)) sb.append(line).append('\n');
                if (sb.length() > 256 * 1024) break;
            }
            return sb.toString();
        } catch (Throwable t) {
            if (p != null) try { p.destroy(); } catch (Throwable ignored) { }
            return "ERR logcat: " + t;
        }
    }

    private static int parseCaller(String s) {
        if ("debug".equals(s)) return com.sanbuff.ai.agent.AgentAuth.DEBUG;
        if ("cloud".equals(s)) return com.sanbuff.ai.agent.AgentAuth.CLOUD;
        if ("pc".equals(s)) return com.sanbuff.ai.agent.AgentAuth.PC;
        return com.sanbuff.ai.agent.AgentAuth.LOCAL;
    }

    /** /host：先交给 native 分发；deferred 才回落到 Java（Android 绑定命令）。 */
    private static String nativeHost(String cmd, String target, int source, String cap) {
        try {
            String js = NativeTransport.nativeDispatch(cmd, target, source,
                    com.sanbuff.ai.agent.AgentAuth.vipActive(),
                    com.sanbuff.ai.agent.AgentAuth.developerActive(),
                    com.sanbuff.ai.agent.AgentAuth.debugActive(), false, "");
            org.json.JSONObject o = new org.json.JSONObject(js);
            String st = o.optString("status", "");
            if ("need_token".equals(st)) {
                boolean tokenOk = source == com.sanbuff.ai.agent.AgentAuth.CLOUD
                        && com.sanbuff.ai.agent.AgentAuth.verifyToken(cmd, cap);
                if (!tokenOk) {
                    com.sanbuff.ai.agent.AgentAuth.recordDecision(cmd,
                            o.optInt("level", 2), false, "cloud-privileged");
                    return com.sanbuff.ai.agent.AgentAuth.denyMessageFor(
                            cmd, "cloud-privileged", o.optBoolean("dev", false));
                }
                js = NativeTransport.nativeDispatch(cmd, target, source,
                        com.sanbuff.ai.agent.AgentAuth.vipActive(),
                        com.sanbuff.ai.agent.AgentAuth.developerActive(),
                        com.sanbuff.ai.agent.AgentAuth.debugActive(), true, "");
                o = new org.json.JSONObject(js);
                st = o.optString("status", "");
            }
            if ("deferred".equals(st)) return null;
            int level = o.optInt("level", 2);
            boolean dev = o.optBoolean("dev", false);
            if ("handled".equals(st) || "denied".equals(st)) {
                if (level == 2) {
                    com.sanbuff.ai.agent.AgentAuth.recordDecision(cmd, level,
                            "handled".equals(st), o.optString("why", ""));
                }
                if ("denied".equals(st)) {
                    return com.sanbuff.ai.agent.AgentAuth.denyMessageFor(
                            cmd, o.optString("why", ""), dev);
                }
                return o.optString("out", "");
            }
            return "ERR 分发状态异常";
        } catch (Throwable t) {
            return "ERR 分发内核异常";
        }
    }

    private String hostCommand(String cmd) {
        String deny = com.sanbuff.ai.agent.AgentAuth.check(cmd);
        if (deny != null) return deny;
        String c = cmd.trim();
        if (c.equals("skill") || c.startsWith("skill ")) {
            String code = c.length() > 6 ? c.substring(6).trim() : "";
            if (code.isEmpty()) return "ERR 用法: skill <js表达式>";
            return AgentJsHost.run(code, 5000);
        }
        if (c.startsWith("state dump ")) {
            String v = c.substring(11).trim();
            AgentJsHost.setDump("null".equals(v) ? null : v);
            return "ok";
        }
        if (c.equals("state dump")) {
            AgentJsHost.setDump(null);
            return "ok";
        }
        if (c.startsWith("state js ")) {
            String v = c.substring(9).trim();
            AgentJsHost.setTargetJs("null".equals(v) ? null : v);
            return "ok";
        }
        if (c.equals("state js")) {
            AgentJsHost.setTargetJs(null);
            return "ok";
        }
        if (c.equals("vopen") || c.startsWith("vopen ")) {
            String rest = c.length() > 6 ? c.substring(6).trim() : "";
            if (rest.isEmpty()) return "ERR 用法: vopen <包名> [设备id，缺省 p0]";
            int sp = rest.indexOf(' ');
            String pkg = sp > 0 ? rest.substring(0, sp) : rest;
            String profile = sp > 0 ? rest.substring(sp + 1).trim() : "";
            return mHost.openVirtualApp(pkg, profile);
        }
        if (c.equals("http") || c.startsWith("http ")) {
            return mHost.http(c.length() > 4 ? c.substring(4).trim() : "status");
        }
        if (c.equals("capq") || c.startsWith("capq ")) {
            return mHost.captureQuery(c.length() > 4 ? c.substring(4).trim() : "");
        }
        if (c.equals("capget") || c.startsWith("capget ")) {
            return mHost.captureBody(c.length() > 6 ? c.substring(6).trim() : "");
        }
        if (c.equals("cancel")) {
            int n = InstrControl.cancelAll();
            try {
                JSONObject o = new JSONObject();
                o.put("cancelled", n);
                return o.toString();
            } catch (Throwable t) {
                return "ERR " + t;
            }
        }
        if (c.equals("progress") || c.startsWith("progress ")) {
            return InstrControl.progressJson(c.length() > 8 ? c.substring(8).trim() : "");
        }
        if (c.equals("diag") || c.startsWith("diag ")) {
            return runDiag(c.length() > 4 ? c.substring(4).trim() : "list");
        }
        if (c.equals("perf") || c.startsWith("perf ")) {
            return runPerf();
        }
        if (c.equals("hprof")) return runHprof();
        if (c.equals("dex") || c.startsWith("dex ")) {
            String rest = c.length() > 3 ? c.substring(3).trim() : "";
            return com.vdesk.DexCommands.handle(mCtx, rest);
        }
        if (c.equals("image") || c.startsWith("image ")) {
            String rest = c.length() > 5 ? c.substring(5).trim() : "";
            String[] toks = rest.split("\\s+");
            String pf = toks.length > 0 && !toks[0].isEmpty() ? toks[0] : "virtual";
            int maxpx = 1024;
            if (toks.length > 1) {
                try { maxpx = Integer.parseInt(toks[1]); } catch (Throwable ignored) { }
            }
            if (maxpx < 256) maxpx = 256;
            if (maxpx > 2048) maxpx = 2048;
            return captureImage(pf, maxpx);
        }
        if (c.equals("observe") || c.startsWith("observe ")) {
            String rest = c.length() > 7 ? c.substring(7).trim() : "virtual";
            String[] toks = rest.split("\\s+");
            String pf = toks.length > 0 && !toks[0].isEmpty() ? toks[0] : "virtual";
            boolean wantShot = false;
            for (int i = 1; i < toks.length; i++) if ("shot".equals(toks[i])) wantShot = true;
            return observe(pf, wantShot);
        }
        if (c.equals("dbstat")) return TaskRuntime.dbStat();
        if (c.equals("vacuum")) {
            TaskStore db = AgentRuntime.requireTaskStore();
            if (db.exec("VACUUM", null) < 0) return "ERR vacuum";
            return TaskRuntime.dbStat();
        }
        if (c.equals("prune")) {
            TaskRuntime.pruneOldRuns(AgentRuntime.requireTaskStore(), 20);
            return TaskRuntime.dbStat();
        }
        if (c.equals("obs")) return TaskRuntime.obsList();
        if (c.startsWith("obs get")) return TaskRuntime.obsGet(c.substring(7).trim());

        int sp = c.indexOf(' ');
        String head = sp > 0 ? c.substring(0, sp) : c;
        return "ERR 未知宿主命令: " + head;
    }
}

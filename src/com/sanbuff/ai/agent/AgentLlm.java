package com.sanbuff.ai.agent;


import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * LLM 决策层：每次只把 **JS 压缩后的界面摘要** 交给模型（不传 raw dump），
 * 模型返回 {done, summary, actions[]}，动作交给执行器，形成闭环。
 *
 * 配置：files/llm_config.json = {"baseUrl":".../v1","apiKey":"...","model":"..."}
 * 命令：`task <目标>`（由 AgentHub 路由进来）。
 */
public final class AgentLlm {
    private static final String TAG = "AgentLlm";
    private static final String CONFIG = "llm_config.json";
    private static final String TRACE_FILE = "llm_trace.log";
    private static final int MAX_STATE_ITEMS = 40;
    private static final int MAX_ITEMS_TEXT = 80;

    /* 把 raw dump 压成「活动名 + 可交互/有文本节点 + 页面文本」，控制 prompt 体积。 */
    private static final String STATE_JS =
            "(function(){"
            + "var d=window.AGENT.dump; if(!d) return {err:'no dump'};"
            + "var out={a:d.activity,n:d.nodes.length,items:[]};"
            + "for(var i=0;i<d.nodes.length && out.items.length<" + MAX_STATE_ITEMS + ";i++){"
            + "var x=d.nodes[i];"
            + "if(x.k||x.e||x.t){"
            + "var o={i:x.i}; if(x.k)o.k=1; if(x.e)o.e=1;"
            + "var t=x.t||x.d||''; if(t) o.t=t.length>" + MAX_ITEMS_TEXT
            + "?t.slice(0," + MAX_ITEMS_TEXT + "):t;"
            + "o.b=x.b; out.items.push(o);"
            + "}}"
            + "if(window.AGENT.targetJs) out.page=String(window.AGENT.targetJs).slice(0,12000);"
            + "return out;"
            + "})()";

    /** 跑任务闭环；返回 {done,steps,summary,actions,results} 或 ERR ...。 */
    public static String runTask(String task, int maxSteps) {
        JSONObject cfg = loadConfig();
        if (cfg == null) return "ERR 缺少 files/" + CONFIG;
        String base = cfg.optString("baseUrl", "");
        String model = cfg.optString("model", "");
        String key = cfg.optString("apiKey", "");
        if (base.isEmpty()) return "ERR llm_config 缺 baseUrl";
        if (model.isEmpty()) return "ERR llm_config 缺 model";

        JSONArray allActions = new JSONArray();
        JSONArray allResults = new JSONArray();
        StringBuilder history = new StringBuilder();
        String summary = "";
        boolean done = false;
        int steps = 0;
        String prevDump = null;

        for (int step = 0; step < maxSteps; step++) {
            steps = step + 1;

            String d = AgentRuntime.exec(AgentRuntime.kernel().actionCommand("state", ""));
            boolean haveTarget = d != null && d.startsWith("{");
            boolean isWeb = false;
            String state;
            if (!haveTarget) {
                /* PC 模式/任务开始时可能还没有目标：不终止，让模型先 vopen。 */
                state = "{\"note\":\"暂无目标界面。需要打开/操作应用时先输出动作 vopen <包名>；不要输出自然语言动作。\"}";
                AgentRuntime.setHostJs(null);
                prevDump = null;
            } else {
                /* 页面是 WebView 时，顺带取一次 page probe（url/title/链接/正文），
                 * 否则模型只能看到 WebView 一个节点。非 WebView 页面清掉旧的 targetJs。 */
                isWeb = d.contains("\"c\":\"android.webkit.WebView\"");
                if (isWeb) {
                    AgentRuntime.exec(AgentRuntime.kernel().actionCommand("page", ""));
                } else {
                    AgentRuntime.setHostJs(null);
                }
                state = AgentRuntime.hostSkill(STATE_JS);
                if (state == null) state = "{\"note\":\"state unavailable\"}";
            }

            /* 增量压缩：非 WebView 且界面变化小/没变时，只发 delta，省 token。 */
            if (haveTarget && !isWeb && prevDump != null) {
                String delta = ObservationDelta.diff(prevDump, d, 30);
                if (delta != null) {
                    try {
                        JSONObject dj = new JSONObject(delta);
                        int an = dj.optJSONArray("added") == null ? 0 : dj.optJSONArray("added").length();
                        int gn = dj.optJSONArray("gone") == null ? 0 : dj.optJSONArray("gone").length();
                        if (dj.optBoolean("same", false)) {
                            state = delta;
                        } else if (an + gn <= 8) {
                            state = delta + "\n（上一轮完整摘要省略）";
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (haveTarget) prevDump = d;

            trace("STEP", "#" + steps + " task=" + task);
            String user = "任务: " + task + "\n\n界面摘要:\n" + state
                    + "\n\n已执行动作:\n" + (history.length() == 0 ? "(无)" : history.toString())
                    + "\n\n请输出 JSON。";

            String content;
            try {
                content = chat(base, key, model, systemPrompt(), user);
            } catch (Throwable t) {
                return "ERR llm: " + t;
            }

            JSONObject o = parseJsonObject(content);
            if (o == null) return "ERR llm 非 JSON: " + trim(content, 300);

            summary = o.optString("summary", summary);
            if (o.optBoolean("done", false)) {
                done = true;
                break;
            }
            JSONArray acts = o.optJSONArray("actions");
            if (acts == null || acts.length() == 0) break;

            for (int i = 0; i < acts.length(); i++) {
                String a = acts.optString(i, null);
                if (a == null || a.isEmpty()) continue;
                String rr = AgentRuntime.exec(a);
                allActions.put(a);
                allResults.put(rr == null ? "ERR null" : rr);
                history.append(allActions.length()).append(". ").append(a)
                       .append(" -> ").append(trim(rr == null ? "ERR null" : rr, 120)).append('\n');
                try {
                    JSONObject ev = new JSONObject();
                    ev.put("step", allActions.length());
                    ev.put("action", a);
                    ev.put("result", trim(rr == null ? "ERR null" : rr, 200));
                    WorkbenchBus.emit("step", ev);
                } catch (Throwable ignored) {
                }
            }
            AgentRuntime.exec(AgentRuntime.kernel().actionCommand("idle", "1500 200"));
        }

        try {
            JSONObject out = new JSONObject();
            out.put("done", done);
            out.put("steps", steps);
            out.put("summary", summary);
            out.put("actions", allActions);
            out.put("results", allResults);
            try {
                MemoryStore mm = AgentRuntime.memory();
                if (mm != null) {
                    JSONObject ep = new JSONObject();
                    ep.put("goal", task);
                    ep.put("done", done);
                    ep.put("summary", summary);
                    ep.put("steps", steps);
                    mm.put(AgentRuntime.currentUser(), "archival", "episode", "",
                            "ep-" + System.currentTimeMillis(), ep.toString(),
                            "{\"source\":\"task\"}");
                }
            } catch (Throwable ignored) {
            }
            return out.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    /** 基础提示 + 从注册表现场生成的技能索引（代码里不硬编码技能信息）。 */
    public static String systemPrompt() {
        String idx = AgentSkillStore.indexText();
        String kb = AgentKb.indexText();
        if (idx.isEmpty() && kb.isEmpty()) return AgentPrompt.actions();
        StringBuilder sb = new StringBuilder(AgentPrompt.actions());
        if (!idx.isEmpty()) sb.append("\n\n已有技能:\n").append(idx);
        String mem = AgentContext.memoryText(AgentRuntime.currentUser(), "", 2500);
        if (!mem.isEmpty()) sb.append("\n\n记忆（可能过时）:\n").append(mem);
        sb.append("\n技能引用一律用 id（base:<名> / <uid>:<名>）；不确定先 skillsearch <关键词>，"
                + "组装 task 数组用 instrbuild。\n");
        if (!kb.isEmpty()) {
            sb.append("\n\n知识库（站点/角色，详情用 site <名> / role <名> 取）:\n").append(kb);
        }
        return sb.toString();
    }

    /** 供爬虫层：只问一次（写/修 scraper），不跑动作循环。失败返回 null。 */
    public static String complete(String system, String user) {
        JSONObject cfg = loadConfig();
        if (cfg == null) {
            AgentLog.e(TAG, "缺少 files/" + CONFIG);
            return null;
        }
        String base = cfg.optString("baseUrl", "");
        String model = cfg.optString("model", "");
        if (base.isEmpty() || model.isEmpty()) return null;
        try {
            return chat(base, cfg.optString("apiKey", ""), model, system, user);
        } catch (Throwable t) {
            AgentLog.e(TAG, "complete 失败: " + t);
            return null;
        }
    }

    /* ---------------- LLM HTTP ---------------- */

    /** 开发期完整对话观察：files/llm_trace 存在时把 system/user/assistant 打到 logcat。
     *  不落盘；每段按 1500 字切块，避免 logcat 单行截断。 */
    private static boolean traceOn() {
        try {
            AgentEnv env = AgentRuntime.env();
            return env != null && new File(env.dataDir(), "llm_trace").exists();
        } catch (Throwable t) {
            return false;
        }
    }

    private static void trace(String label, String text) {
        if (!traceOn()) return;
        String s = text == null ? "(null)" : text;
        AgentLog.i("AgentLlmTrace", "==== " + label + " (" + s.length() + " chars) ====");
        final int chunk = 1500;
        for (int i = 0; i < s.length(); i += chunk)
            AgentLog.i("AgentLlmTrace", s.substring(i, Math.min(s.length(), i + chunk)));
        traceFile(label, s);
    }

    /** 追加到 files/llm_trace.log；不截断、不轮转（开发开关，由调用方自行清理）。 */
    private static synchronized void traceFile(String label, String text) {
        try {
            AgentEnv env = AgentRuntime.env();
            if (env == null) return;
            File f = new File(env.dataDir(), TRACE_FILE);
            String ts = new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS",
                    java.util.Locale.US).format(new java.util.Date());
            String block = "\n[" + ts + "] ==== " + label + " (" + text.length() + " chars) ====\n"
                    + text + "\n";
            FileOutputStream out = new FileOutputStream(f, true);
            out.write(block.getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {
        }
    }

    private static String chat(String base, String key, String model,
                               String system, String user) throws Exception {
        String url = base;
        if (!url.endsWith("/chat/completions")) {
            url = url.endsWith("/") ? url + "chat/completions" : url + "/chat/completions";
        }
        trace("SYSTEM", system);
        trace("USER", user);
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(8000);
        c.setReadTimeout(30000);          /* 90s 太长：卡住时短任务也会被误当死机 */
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        if (key != null && !key.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + key);

        JSONArray msgs = new JSONArray();
        msgs.put(new JSONObject().put("role", "system").put("content", system));
        msgs.put(new JSONObject().put("role", "user").put("content", user));
        JSONObject body = new JSONObject().put("model", model)
                .put("messages", msgs).put("temperature", 0);

        byte[] out = body.toString().getBytes("UTF-8");
        OutputStream os = c.getOutputStream();
        os.write(out);
        os.close();

        long t0 = System.currentTimeMillis();
        AgentLog.i("AgentLlm", "llm begin model=" + model + " sysLen=" + system.length()
                + " userLen=" + user.length());
        int code = c.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
        String text = readAll(is);
        c.disconnect();
        if (code < 200 || code >= 300) {
            trace("HTTP_ERROR", "code=" + code + " " + text);
            throw new RuntimeException("HTTP " + code + ": " + trim(text, 200));
        }
        AgentLog.i("AgentLlm", "llm end code=" + code + " ms=" + (System.currentTimeMillis() - t0));
        JSONObject r = new JSONObject(text);
        String content = r.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content");
        trace("ASSISTANT", content);
        trace("USAGE", String.valueOf(r.opt("usage")));
        return content;
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        BufferedReader r = new BufferedReader(new InputStreamReader(is, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line).append('\n');
        r.close();
        return sb.toString();
    }

    /** 容忍 ```json 围栏和前后废话，取第一个完整 JSON 对象。 */
    public static JSONObject parseJsonObject(String s) {
        if (s == null) return null;
        int a = s.indexOf('{');
        int b = s.lastIndexOf('}');
        if (a < 0 || b <= a) return null;
        try {
            return new JSONObject(s.substring(a, b + 1));
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONObject loadConfig() {
        AgentEnv env = AgentRuntime.env();
        if (env == null) return null;
        File f = new File(env.dataDir(), CONFIG);
        if (!f.exists()) return null;
        try {
            FileInputStream in = new FileInputStream(f);
            String text = readAll(in);
            return new JSONObject(text);
        } catch (Throwable t) {
            AgentLog.e(TAG, "读 " + CONFIG + " 失败: " + t);
            return null;
        }
    }

    public static String trim(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    private AgentLlm() {
    }
}

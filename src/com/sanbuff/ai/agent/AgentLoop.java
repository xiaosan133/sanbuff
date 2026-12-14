package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 多步执行闭环：观察 → 规划 → 下发 → 校验 → 失败回喂/重规划。
 * 只做单任务（单目标、串行）；MCP/其它模型异步调用不在本类。
 */
public final class AgentLoop {
    private static volatile String sSys;

    private static String sys() {
        String s = sSys;
        if (s == null) {
            s = AgentRuntime.kernel().prompt("loop");
            if (s == null) s = "";
            sSys = s;
        }
        return s;
    }

    public static String run(String uid, String goal, String platform, int maxSteps) {
        if (uid == null || uid.isEmpty()) uid = "default";
        if (goal == null || goal.trim().isEmpty()) return "ERR 用法: agentrun <目标>";
        String pf = platform == null || platform.isEmpty() ? "virtual" : platform;
        int max = maxSteps <= 0 ? 5 : Math.min(maxSteps, 12);

        JSONArray results = new JSONArray();
        StringBuilder history = new StringBuilder();
        String lastErr = "";
        int steps = 0;
        boolean done = false;
        String summary = "";

        for (int step = 1; step <= max; step++) {
            steps = step;

            String doneJobs = McpJobs.drainCompleted();
            if (doneJobs != null && !"[]".equals(doneJobs)) {
                history.append("工具结果: ").append(AgentContext.trim(doneJobs, 1200)).append('\n');
            }
            String pendingJobs = McpJobs.pendingJson();
            if (pendingJobs != null && !"[]".equals(pendingJobs)) {
                /* 等待期间不调 LLM：只轮询任务，拿到结果（或全部结束）再继续。 */
                long end = System.currentTimeMillis() + 30000;
                while (System.currentTimeMillis() < end) {
                    try { Thread.sleep(250); } catch (InterruptedException e) { break; }
                    String d = McpJobs.drainCompleted();
                    if (d != null && !"[]".equals(d)) {
                        history.append("工具结果: ").append(AgentContext.trim(d, 1200)).append('\n');
                        break;
                    }
                    if ("[]".equals(McpJobs.pendingJson())) break;
                }
                pendingJobs = McpJobs.pendingJson();
                if (pendingJobs != null && !"[]".equals(pendingJobs)) {
                    history.append("工具任务仍在运行: ")
                           .append(AgentContext.trim(pendingJobs, 300)).append('\n');
                }
            }

            String obs;
            try {
                obs = AgentRuntime.requireTransport().host("observe " + pf);
            } catch (Throwable t) {
                obs = "ERR observe: " + t;
            }
            if (obs == null || obs.startsWith("ERR")) {
                return finish(uid, goal, false, steps, "观察失败: " + obs, results);
            }

            StringBuilder ub = new StringBuilder();
            ub.append("目标: ").append(goal).append('\n')
              .append("平台: ").append(pf).append('\n')
              .append("观察:\n").append(AgentContext.trim(obs, 4000)).append('\n')
              .append("可用技能:\n").append(AgentContext.trim(
                      AgentSkillStore.search(goal, 15), 2000)).append('\n');
            String mem = AgentContext.memoryText(uid, goal, 2000);
            if (!mem.isEmpty()) ub.append("记忆（可能过时）:\n").append(mem).append('\n');
            if (history.length() > 0) {
                ub.append("已执行:\n").append(AgentContext.trim(history.toString(), 1500)).append('\n');
            }
            if (pendingJobs != null && !"[]".equals(pendingJobs)) {
                ub.append("运行中的工具任务: ").append(AgentContext.trim(pendingJobs, 400)).append('\n');
            }
            if (!lastErr.isEmpty()) {
                ub.append("上一步错误: ").append(lastErr).append('\n');
            }
            ub.append("输出 JSON。");

            String content;
            try {
                content = AgentLlm.complete(sys(), ub.toString());
            } catch (Throwable t) {
                return finish(uid, goal, false, steps, "LLM 调用失败: " + t, results);
            }
            if (content == null) {
                return finish(uid, goal, false, steps, "缺少或无法使用 LLM 配置", results);
            }
            JSONObject o = parseJson(content);
            if (o == null) return finish(uid, goal, false, steps, "LLM 非 JSON: "
                    + AgentContext.trim(content, 300), results);

            summary = o.optString("summary", summary);
            if (o.optBoolean("done", false)) {
                String pend = McpJobs.pendingJson();
                if (pend != null && !"[]".equals(pend)) {
                    history.append(step).append(". 等待工具结果 ").append(AgentContext.trim(pend, 200)).append('\n');
                    lastErr = "工具结果未就绪，继续等待";
                    continue;
                }
                done = true;
                break;
            }
            if (o.has("tool")) {
                String tool = o.optString("tool", "");
                JSONObject args = o.optJSONObject("args");
                McpManager mcp = AgentRuntime.mcpManager();
                if (mcp == null || !tool.startsWith("mcp__")) {
                    history.append(step).append(". tool ").append(tool).append(" -> ERR 无该工具\n");
                    lastErr = "无该工具: " + tool;
                } else {
                    String job = McpJobs.start(tool, args == null ? "{}" : args.toString());
                    history.append(step).append(". tool start ").append(tool)
                           .append(" job=").append(job).append('\n');
                    lastErr = "";
                }
                continue;
            }
            JSONArray tasks = o.optJSONArray("tasks");
            if (tasks == null || tasks.length() == 0) {
                lastErr = "没有 tasks 且未 done";
                history.append(step).append(". (no tasks)\n");
                continue;
            }

            JSONObject plan = new JSONObject();
            try {
                plan.put("type", "tasks");
                plan.put("uid", uid);
                plan.put("platform", pf);
                plan.put("tasks", tasks);
            } catch (Throwable t) {
                lastErr = "构造指令失败: " + t;
                continue;
            }
            String instr = InstructionAssembler.build(uid, plan.toString());
            if (instr.startsWith("ERR")) {
                lastErr = instr;
                history.append(step).append(". plan -> ").append(AgentContext.trim(instr, 200)).append('\n');
                continue;
            }

            String res;
            try {
                res = AgentRuntime.requireTransport().instr(instr);
            } catch (Throwable t) {
                res = "ERR " + t;
            }
            results.put(res == null ? "ERR null" : res);
            if (res != null && res.contains("\"cancelled\":true")) {
                summary = "用户取消";
                done = false;
                break;
            }
            boolean ok = res != null && res.contains("\"ok\":true");
            history.append(step).append(". ")
                   .append(AgentContext.trim(tasks.toString(), 200)).append(" -> ")
                   .append(AgentContext.trim(res == null ? "ERR null" : res, 200)).append('\n');
            if (!ok) {
                lastErr = extractError(res);
            } else {
                lastErr = "";
            }
        }

        return finish(uid, goal, done, steps, summary.isEmpty()
                ? (done ? "done" : "达到步数上限") : summary, results);
    }

    private static String finish(String uid, String goal, boolean done, int steps,
                                 String summary, JSONArray results) {
        try {
            MemoryStore m = AgentRuntime.memory();
            if (m != null) {
                JSONObject ep = new JSONObject();
                ep.put("goal", goal);
                ep.put("done", done);
                ep.put("steps", steps);
                ep.put("summary", summary == null ? "" : summary);
                m.put(uid, "archival", "episode", "",
                        "ep-" + System.currentTimeMillis(), ep.toString(),
                        "{\"source\":\"agentrun\"}");
            }
        } catch (Throwable ignored) {
        }
        try {
            JSONObject out = new JSONObject();
            out.put("done", done);
            out.put("steps", steps);
            out.put("summary", summary == null ? "" : summary);
            out.put("results", results);
            return out.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    private static String extractError(String res) {
        if (res == null) return "ERR null";
        try {
            JSONObject o = new JSONObject(res);
            String e = o.optString("error", "");
            if (!e.isEmpty()) return e;
        } catch (Throwable ignored) {
        }
        return AgentContext.trim(res, 300);
    }

    private static JSONObject parseJson(String s) {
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

    private AgentLoop() {
    }
}

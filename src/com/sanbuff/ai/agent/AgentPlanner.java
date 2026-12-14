package com.sanbuff.ai.agent;

import org.json.JSONObject;

/**
 * 规划器：LLM 意图 → 技能检索 → tasks → InstructionAssembler 规范化 → /instr 下发。
 * 技能引用必须能解析，否则整体失败（必要时向模型回喂一次修复）。
 */
public final class AgentPlanner {
    private static final String SYS =
            "你是端侧任务规划器。只能从给定技能列表里选，skills 里的 id 必须原样使用。\n"
            + "输出一个 JSON 对象（不要额外文字）："
            + "{\"tasks\":[{\"skills\":[{\"id\":\"<技能id>\",\"args\":\"<参数，可空>\"}],"
            + "\"action\":\"<动作>\",\"verify\":\"changed|same|contains:文本|url:子串\"}]}。\n"
            + "同一 task 的 skills 先执行，再执行 action；每个 task 最多一个交互 action。";

    public static String plan(String uid, String goal) {
        if (goal == null || goal.trim().isEmpty()) return "ERR 用法: instrplan <目标>";
        String skills = AgentSkillStore.search(goal, 20);
        StringBuilder ub = new StringBuilder();
        ub.append("目标: ").append(goal).append('\n')
          .append("可用技能（JSON，含 id/version/goal/aliases）:\n").append(skills).append('\n')
          .append("动作语法: click <节点号> / type <节点号> <文本> / swipe x1 y1 x2 y2 [ms] / ")
          .append("back / js <代码> / lua <代码>；观察用 dump。");
        String mem = AgentContext.memoryText(uid, goal, 3000);
        if (!mem.isEmpty()) ub.append("\n\n记忆（可能过时）:\n").append(mem);
        String user = ub.toString();

        String out = callPlan(user);
        if (out == null) return "ERR 缺少或无法使用 LLM 配置（files/llm_config.json）";
        String assembled = InstructionAssembler.build(uid, out);
        if (!assembled.startsWith("ERR")) return assembled;

        /* 引用解析失败：把错误回喂一次，让模型改用真实 id */
        if (assembled.contains("skill_unresolved")) {
            String fix = callPlan(user + "\n上次输出有问题: " + assembled
                    + "\n请只使用给定技能列表里的 id 重新输出。");
            if (fix != null) {
                String again = InstructionAssembler.build(uid, fix);
                if (!again.startsWith("ERR")) return again;
                return again;
            }
        }
        return assembled;
    }

    /** 规划并立即下发，返回 {plan,result}。 */
    public static String planAndRun(String uid, String goal) {
        String instr = plan(uid, goal);
        if (instr == null || instr.startsWith("ERR")) return instr;
        String result;
        try {
            result = AgentRuntime.requireTransport().instr(instr);
        } catch (Throwable t) {
            result = "ERR " + t;
        }
        try {
            JSONObject out = new JSONObject();
            out.put("plan", new JSONObject(instr));
            out.put("result", result);
            writeEpisode(uid, goal, instr, result);
            return out.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    private static void writeEpisode(String uid, String goal, String instr, String result) {
        try {
            MemoryStore m = AgentRuntime.memory();
            if (m == null) return;
            JSONObject ep = new JSONObject();
            ep.put("goal", goal == null ? "" : goal);
            ep.put("ok", result != null && result.contains("\"ok\":true"));
            ep.put("result", AgentContext.trim(result, 1200));
            String scope = "";
            try {
                JSONObject plan = new JSONObject(instr);
                scope = plan.optString("target", plan.optString("platform", ""));
            } catch (Throwable ignored) {
            }
            m.put(uid, "archival", "episode", scope,
                    "ep-" + System.currentTimeMillis(), ep.toString(),
                    "{\"source\":\"instrtask\"}");
        } catch (Throwable ignored) {
        }
    }

    private static String callPlan(String user) {
        String content = AgentLlm.complete(SYS, user);
        if (content == null) return null;
        return extractJson(content);
    }

    private static String extractJson(String s) {
        if (s == null) return null;
        int a = s.indexOf('{');
        int b = s.lastIndexOf('}');
        if (a < 0 || b <= a) return null;
        return s.substring(a, b + 1);
    }

    private AgentPlanner() {
    }
}

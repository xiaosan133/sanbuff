package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 上下文组装辅助：按预算把核心记忆、相关经历注入提示词。
 * （观测压缩由上层页面/UI 摘要负责，这里只管记忆段。）
 */
public final class AgentContext {
    /** 记忆段：core 常驻块 + 与目标相关的 archival + 最近经历；总长受限。 */
    public static String memoryText(String uid, String goal, int maxChars) {
        MemoryStore m = AgentRuntime.memory();
        if (m == null) return "";
        StringBuilder sb = new StringBuilder();
        try {
            JSONObject core = new JSONObject(m.coreGet(uid));
            JSONArray names = core.names();
            if (names != null && names.length() > 0) {
                sb.append("核心记忆:\n");
                for (int i = 0; i < names.length(); i++) {
                    String n = names.optString(i);
                    sb.append("- ").append(n).append(": ")
                      .append(trim(core.optString(n, ""), 200)).append('\n');
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            if (goal != null && !goal.trim().isEmpty()) {
                JSONArray hits = new JSONArray(m.searchHybrid(uid, "archival", goal.trim(), 5));
                if (hits.length() > 0) {
                    sb.append("相关经历:\n");
                    for (int i = 0; i < hits.length(); i++) {
                        JSONObject o = hits.optJSONObject(i);
                        if (o == null) continue;
                        sb.append("- [").append(o.optString("scope", "")).append("] ")
                          .append(trim(o.optString("content", ""), 300)).append('\n');
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            JSONArray steps = new JSONArray(m.recent(uid, "recall", 5));
            if (steps.length() > 0) {
                sb.append("最近步骤:\n");
                for (int i = 0; i < steps.length(); i++) {
                    JSONObject o = steps.optJSONObject(i);
                    if (o == null) continue;
                    sb.append("- ").append(trim(o.optString("content", ""), 200)).append('\n');
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            JSONArray rec = new JSONArray(m.recent(uid, "archival", 3));
            if (rec.length() > 0) {
                sb.append("最近经历:\n");
                for (int i = 0; i < rec.length(); i++) {
                    JSONObject o = rec.optJSONObject(i);
                    if (o == null) continue;
                    sb.append("- ").append(trim(o.optString("content", ""), 300)).append('\n');
                }
            }
        } catch (Throwable ignored) {
        }
        return trim(sb.toString(), maxChars);
    }

    public static String trim(String s, int max) {
        if (s == null) return "";
        if (max <= 0 || s.length() <= max) return s;
        return s.substring(0, max) + "…";
    }

    private AgentContext() {
    }
}

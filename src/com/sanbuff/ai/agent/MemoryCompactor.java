package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 工作记忆滚动摘要：recall 层超过阈值时，把较旧的 step 压成一条 summary 并删除。
 * 先做确定性摘要（不调 LLM），保留最近 keep 条 step。
 */
public final class MemoryCompactor {
    public static final int THRESHOLD = 60;
    public static final int KEEP = 10;
    private static final long RETENTION_MS = 7L * 24 * 3600 * 1000;
    private static final long ARCHIVAL_RETENTION_MS = 90L * 24 * 3600 * 1000;

    public static String compact(String uid, boolean force, int keep) {
        MemoryStore m = AgentRuntime.memory();
        if (m == null) return "ERR memory not installed";
        if (uid == null || uid.isEmpty()) uid = "default";
        int k = keep <= 0 ? KEEP : Math.min(keep, 50);
        int total = m.count(uid, "recall");
        if (!force && total <= THRESHOLD) return "ok(noop)";

        int removed = 0;
        int failed = 0;
        java.util.LinkedHashMap<String, Integer> heads =
                new java.util.LinkedHashMap<String, Integer>();
        java.util.HashSet<String> targets = new java.util.HashSet<String>();
        long from = 0, to = 0;
        String sumKey = "sum-" + System.currentTimeMillis();

        try {
            JSONArray arr = new JSONArray(m.recent(uid, "recall", 400));
            int stepSeen = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String kind = o.optString("kind", "");
                if (!"step".equals(kind)) continue;
                stepSeen++;
                if (stepSeen <= k) continue;          /* 最近 k 条保留 */
                String content = o.optString("content", "");
                int arrow = content.indexOf(" -> ");
                String head = arrow > 0 ? content.substring(0, arrow) : content;
                int sp = head.indexOf(' ');
                if (sp > 0) head = head.substring(0, sp);
                Integer c = heads.get(head);
                heads.put(head, Integer.valueOf(c == null ? 1 : c.intValue() + 1));
                try {
                    JSONObject meta = new JSONObject(o.optString("meta", "{}"));
                    if (!meta.optBoolean("ok", true)) failed++;
                    String tg = meta.optString("target", "");
                    if (!tg.isEmpty()) targets.add(tg);
                } catch (Throwable ignored) {
                }
                long ts = o.optLong("ts", 0);
                if (from == 0 || ts < from) from = ts;
                if (ts > to) to = ts;
                m.forget(uid, "recall", o.optString("key", ""));
                removed++;
            }
            if (removed > 0) {
                StringBuilder sb = new StringBuilder();
                sb.append("步骤摘要: ").append(removed).append(" 步");
                if (failed > 0) sb.append("，失败 ").append(failed);
                sb.append("；常用: ");
                int n = 0;
                for (java.util.Map.Entry<String, Integer> e : heads.entrySet()) {
                    if (n++ >= 6) break;
                    if (n > 1) sb.append(", ");
                    sb.append(e.getKey()).append('(').append(e.getValue()).append(')');
                }
                if (!targets.isEmpty()) sb.append("；目标: ").append(targets);
                JSONObject meta = new JSONObject();
                meta.put("steps", removed);
                meta.put("failed", failed);
                meta.put("from", from);
                meta.put("to", to);
                m.put(uid, "recall", "summary", "", sumKey, sb.toString(), meta.toString());
            }
            m.prune(uid, "recall", RETENTION_MS);
            m.prune(uid, "archival", ARCHIVAL_RETENTION_MS);
        } catch (Throwable t) {
            return "ERR compact: " + t;
        }
        try {
            JSONObject out = new JSONObject();
            out.put("compacted", removed);
            out.put("kept", k);
            if (removed > 0) out.put("summary", sumKey);
            return out.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    private MemoryCompactor() {
    }
}

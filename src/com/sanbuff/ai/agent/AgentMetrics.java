package com.sanbuff.ai.agent;

/** 指令执行指标（进程内累计）。 */
public final class AgentMetrics {
    private static long sTotal, sOk, sErr, sTimeout, sDedup, sTotalMs, sMaxMs;

    public static synchronized void record(boolean ok, boolean timeout, long ms) {
        sTotal++;
        if (timeout) sTimeout++;
        else if (ok) sOk++;
        else sErr++;
        if (ms > 0) {
            sTotalMs += ms;
            if (ms > sMaxMs) sMaxMs = ms;
        }
    }

    public static synchronized void dedup() {
        sDedup++;
    }

    public static synchronized String json() {
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("instructions", sTotal);
            o.put("ok", sOk);
            o.put("err", sErr);
            o.put("timeout", sTimeout);
            o.put("dedup", sDedup);
            o.put("avg_ms", sTotal == 0 ? 0 : (sTotalMs / sTotal));
            o.put("max_ms", sMaxMs);
            return o.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    /** 落库统计（跨重启）。 */
    public static String persisted(TaskStore store) {
        try {
            TaskRows r = store.rawQuery("SELECT COUNT(*),"
                    + " SUM(CASE WHEN status='ok' THEN 1 ELSE 0 END),"
                    + " SUM(CASE WHEN status='err' THEN 1 ELSE 0 END),"
                    + " SUM(CASE WHEN status='timeout' THEN 1 ELSE 0 END),"
                    + " AVG(ms), MAX(ms) FROM instructions", null);
            try {
                if (r.moveToNext()) {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("instructions", r.getLong(0));
                    o.put("ok", r.getLong(1));
                    o.put("err", r.getLong(2));
                    o.put("timeout", r.getLong(3));
                    o.put("avg_ms", (long) r.getLong(4));
                    o.put("max_ms", r.getLong(5));
                    return o.toString();
                }
            } finally {
                r.close();
            }
        } catch (Throwable t) {
            return "ERR " + t;
        }
        return "{}";
    }

    private AgentMetrics() {
    }
}

package com.sanbuff.ai.agent;

/** native 分发结果。 */
final class AgentDispatch {
    final String status;
    final String out;
    final String route;
    final String why;
    final int level;
    final boolean dev;

    private AgentDispatch(String status, String out, String route, String why,
                          int level, boolean dev) {
        this.status = status;
        this.out = out;
        this.route = route;
        this.why = why;
        this.level = level;
        this.dev = dev;
    }

    /** 解析失败返回 null。 */
    static AgentDispatch parse(String json) {
        if (json == null) return null;
        try {
            org.json.JSONObject o = new org.json.JSONObject(json);
            return new AgentDispatch(
                    o.optString("status", ""),
                    o.optString("out", ""),
                    o.optString("route", ""),
                    o.optString("why", ""),
                    o.optInt("level", AgentCapability.HIGH_RISK),
                    o.optBoolean("dev", false));
        } catch (Throwable t) {
            return null;
        }
    }
}

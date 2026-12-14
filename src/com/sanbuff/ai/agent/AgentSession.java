package com.sanbuff.ai.agent;

/**
 * 会话与步骤记录（数据由 native 内核持有）：只存元信息，按传输 scope 分域。
 */
public final class AgentSession {

    public static void record(String target, String cmd, String result, long ms, int depth) {
        if (cmd == null) return;
        String c = cmd.trim();
        if (c.isEmpty()) return;
        int sp = c.indexOf(' ');
        String head = sp > 0 ? c.substring(0, sp) : c;
        boolean ok = result != null && !result.startsWith("ERR");
        int bytes = result == null ? 0 : result.length();
        AgentRuntime.kernel().sessionRecord(AgentRuntime.scope(), target, head,
                ok, bytes, ms < 0 ? 0 : ms, depth);
    }

    public static String json(int recent) {
        int n = recent <= 0 ? 10 : Math.min(recent, 50);
        return AgentRuntime.kernel().sessionJson(AgentRuntime.scope(), n);
    }

    public static void clear() {
        AgentRuntime.kernel().sessionClear(AgentRuntime.scope());
    }

    private AgentSession() {
    }
}

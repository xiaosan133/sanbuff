package com.sanbuff.ai.agent;

/**
 * 命令能力分级（数据由 native 内核持有）。
 *
 * OBSERVE / ACT = L0 普通能力；HIGH_RISK = L1 特权能力（业务级 VIP / 开发级 SVIP）。
 * 具体名单与开发级判定不在开源 Java 层。
 */
public final class AgentCapability {
    public static final int OBSERVE = 0;
    public static final int ACT = 1;
    public static final int HIGH_RISK = 2;

    public static int levelOf(String cmd) {
        return AgentRuntime.kernel().capabilityLevel(cmd);
    }

    public static boolean isDeveloperOnly(String cmd) {
        return AgentRuntime.kernel().isDeveloperOnly(cmd);
    }

    public static String headOf(String cmd) {
        if (cmd == null) return "";
        String c = cmd.trim();
        int i = 0;
        while (i < c.length()) {
            char ch = c.charAt(i);
            if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') break;
            i++;
        }
        return c.substring(0, i);
    }

    public static String levelName(int level) {
        return level == OBSERVE ? "observe" : (level == ACT ? "act" : "high");
    }

    private AgentCapability() {
    }
}

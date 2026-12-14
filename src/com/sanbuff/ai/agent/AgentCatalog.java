package com.sanbuff.ai.agent;

/**
 * 命令能力清单：数据由 native 内核持有（jni 不随开源发布），本类只做端口封装。
 */
public final class AgentCatalog {

    public static String json(String prefix) {
        return AgentRuntime.kernel().catalogJson(prefix);
    }

    public static String toolsJson() {
        return AgentRuntime.kernel().catalogToolsJson();
    }

    public static String groupOf(String head) {
        return AgentRuntime.kernel().catalogGroup(head);
    }

    private AgentCatalog() {
    }
}

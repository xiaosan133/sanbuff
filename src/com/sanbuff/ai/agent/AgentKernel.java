package com.sanbuff.ai.agent;

/**
 * 无 Android 依赖的内核端口：目录、能力分级、会话统计、鉴权决策。
 *
 * Android 宿主安装 native 实现（NativeAgentKernel）；云端/单元测试不安装，
 * 自动走本包内的 Java 实现，保持平台中立。
 */
public interface AgentKernel {
    String catalogJson(String prefix);

    String catalogToolsJson();

    String catalogGroup(String head);

    int capabilityLevel(String cmd);

    boolean isDeveloperOnly(String cmd);

    void sessionRecord(String scope, String target, String head, boolean ok,
                       int bytes, long ms, int depth);

    String sessionJson(String scope, int recent);

    void sessionClear(String scope);

    String authCheck(String cmd, int source, boolean vip, boolean developer,
                     boolean debug, boolean tokenOk);

    String prompt(String kind);

    String actionCommand(String key, String arg);

    int commandRole(String cmd);

    boolean memorySkipped(String head);

    /** 分发结果 JSON：status=handled|deferred|denied|need_token。 */
    String dispatch(String cmd, String target, int source, boolean vip,
                    boolean developer, boolean debug, boolean tokenOk,
                    String scope);
}

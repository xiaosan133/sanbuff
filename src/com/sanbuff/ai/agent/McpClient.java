package com.sanbuff.ai.agent;

/** 外部 MCP server 的最小客户端接口。 */
public interface McpClient {
    String name();

    /** 初始化握手 + tools/list；成功返回 true。 */
    boolean start();

    /** 原始 tools 数组 JSON。 */
    String tools();

    /** 调用工具；argsJson 为对象 JSON；返回文本结果或 ERR…。 */
    String call(String tool, String argsJson, long timeoutMs);

    boolean ready();

    /** 取消当前在途请求（发 notifications/cancelled）。 */
    void cancelInFlight();

    void close();
}

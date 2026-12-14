package com.sanbuff.ai.agent;

/**
 * agent 与主进程网关之间的传输（当前实现：本地 HTTP keep-alive）。
 * 只暴露语义操作，不暴露 binder/进程细节。
 */
public interface AgentTransport {
    /** 向目标执行器下发命令；target 为空时由主进程选最近目标。 */
    String exec(String target, String cmd);

    /** 主进程宿主命令（vopen/http/capq/skill…）。 */
    String host(String cmd);

    /** 已注册目标列表 JSON：[{id,pkg,profile,lastUsed,label}]。 */
    String targets();

    /** 前台目标 key；无则空串。 */
    String foreground();

    /** 档案窗口尺寸 [w,h,dpi]。 */
    int[] profileMetrics(String profile);

    /** 把产物写到端侧（返回设备路径或 ERR…）。 */
    String artifact(String name, String content);

    /** 下发一条指令（script / tasks），返回端侧的一条结果 JSON。 */
    String instr(String json);

    /** 端侧能力清单（目标/平台维度）。 */
    String caps();

    /** 指令进度（id 空 = 最近一条）。 */
    String progress(String id);

    /** 会话命名空间：多设备云端按设备隔离缓存；单机实现返回空串。 */
    String scope();
}

package com.sanbuff.ai.agent;


/**
 * agent 框架需要的宿主能力（应用档案、虚拟应用拉起、抓包库、文件服务）。
 * 由宿主实现（如 com.vdesk.VdeskAgentHost），宿主 Application 子类经 VApp.onHostMainProcess 注入。
 */
public interface AgentHost {
    /** 应用别名（profile 维度）；未知返回 null。 */
    String appLabel(String pkg, String profile);

    /** 可用虚拟应用索引文本（给模型看，可空串）。 */
    String appIndex();

    /** 打开虚拟应用（含首屏等待），返回 OK/ERR 结果串。 */
    String openVirtualApp(String pkg, String profile);

    /** 抓包库查询（capq）。 */
    String captureQuery(String args);

    /** 抓包正文（capget）。 */
    String captureBody(String args);

    /** 主进程文件服务（http start/stop/status）。 */
    String http(String args);
}

package com.sanbuff.ai.agent;

/**
 * agent 需要的文件/资源环境（平台中立）。
 * Android 实现由主进程适配层提供；云端换成普通目录。
 */
public interface AgentEnv {
    /** 可写数据目录。 */
    java.io.File dataDir();

    /** 读随包资源；不存在返回 null。 */
    byte[] asset(String path);

    /** 列出随包资源目录；不存在返回空数组。 */
    String[] listAssets(String dir);
}

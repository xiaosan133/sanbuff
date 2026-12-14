package com.sanbuff.ai.agent;

import org.json.JSONArray;

/**
 * 云端向量检索端口（平台中立）。由 VIP 模式安装，设备侧 KB/记忆检索可委托给云端。
 *
 * 未安装 = 保持端侧原有检索路径；安装后不可用/失败由调用方显式报错，不静默降级。
 */
public interface VectorCloud {
    boolean available();

    /** 返回 [{kind,name,score,content}]；失败抛异常（调用方转成显式错误）。 */
    JSONArray search(String query, String kind, int limit) throws Exception;
}

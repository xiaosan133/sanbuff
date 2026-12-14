package com.sanbuff.ai.agent;

import org.json.JSONArray;

/**
 * 云端记忆检索端口（VIP）。返回 [{layer,kind,content,key,score,ts}]；
 * 未安装 = 保持端侧 MemoryStore 原路径。
 */
public interface MemoryCloud {
    boolean available();

    JSONArray search(String layer, String query, int limit) throws Exception;
}

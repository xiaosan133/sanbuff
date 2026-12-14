package com.sanbuff.ai.agent;

/**
 * 记忆端口（平台中立）：
 *   core     —— 常驻小块（偏好/设备/用户习惯），每次进提示词；
 *   recall   —— 会话/步骤日志；
 *   archival —— 经历/事实，按需检索。
 * 全部按 uid 隔离。
 */
public interface MemoryStore {
    /** 核心记忆：JSON 对象 {name:content}。 */
    String coreGet(String uid);

    String corePut(String uid, String name, String content);

    int coreDelete(String uid, String name);

    /** 写入一条记忆；返回 "ok" 或 ERR。 */
    String put(String uid, String layer, String kind, String scope,
               String key, String content, String metaJson);

    /** 按 layer+key 取一条（JSON）；不存在返回 null。 */
    String get(String uid, String layer, String key);

    /** 关键词检索（layer 空 = 全部）；返回 JSON 数组。 */
    String search(String uid, String layer, String query, int limit);

    /** 最近记录（按时间倒序）；返回 JSON 数组。 */
    String recent(String uid, String layer, int limit);

    int forget(String uid, String layer, String key);

    /** 某层条数。 */
    int count(String uid, String layer);

    /** 删除早于 olderThanMs 的记录；返回删除数。 */
    int prune(String uid, String layer, long olderThanMs);

    /** 语义检索（向量）。本地 SQLite 默认退化为词法；云端后端覆盖。 */
    default String searchSemantic(String uid, String layer, String query, int limit) {
        return search(uid, layer, query, limit);
    }

    /** 混合检索：词法 + 语义，RRF 融合。 */
    default String searchHybrid(String uid, String layer, String query, int limit) {
        return HybridSearch.merge(
                search(uid, layer, query, limit),
                searchSemantic(uid, layer, query, limit),
                limit);
    }

    /** 后端是否具备真正的语义检索（供能力上报）。 */
    default boolean semanticEnabled() {
        return false;
    }
}

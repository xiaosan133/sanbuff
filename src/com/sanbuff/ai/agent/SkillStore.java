package com.sanbuff.ai.agent;

import org.json.JSONObject;

/**
 * 技能库端口（平台中立）。
 *
 * owner='device' 为本机唯一一份技能（不分用户，云端下发/本地沉淀共用）；
 * 旧版 owner='base' 仅作只读兜底，新安装不再播种。uid 参数保留用于接口兼容，
 * 内容不再按用户隔离；账号维度只由 AgentCloudPolicy 做授权。
 */
public interface SkillStore {
    /** 本机技能全量（name → 有效 meta，含 owner=device）。 */
    JSONObject all(String uid);

    /** 有效 meta；不存在返回 null。 */
    JSONObject meta(String uid, String name);

    /** 有效代码；不存在返回 null。 */
    String code(String uid, String name);

    /** 写 device 层代码（不存在则建条目）。 */
    String saveCode(String uid, String name, String code, String site, String goal);

    /** 合并元数据补丁到 device 层。 */
    String updateMeta(String uid, String name, String metaJson);

    /** 只删 device 层。 */
    String delete(String uid, String name);

    void markOk(String uid, String name, JSONObject sample);

    void markBroken(String uid, String name);

    /** Lua 技能执行需要文件路径：物化到临时目录并返回路径；失败返回 null。 */
    String materialize(String uid, String name);

    /** 精确层读取：owner='base' 取旧兜底层，其余一律映射到 device。 */
    JSONObject metaExact(String owner, String name);

    String codeExact(String owner, String name);

    /** 端侧远程技能缓存：{meta,code}；不存在返回 null。 */
    JSONObject cacheGet(String uid, String id);

    void cachePut(String uid, String id, JSONObject meta, String code);
}

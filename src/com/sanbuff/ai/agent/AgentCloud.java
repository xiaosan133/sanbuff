package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.AbstractSet;
import java.util.Iterator;
import java.util.Set;

/** 云端能力端口（平台中立）：系统提示词 + 技能授权策略。
 *
 *  实现放平台层（HttpAgentCloud），由宿主安装；未安装/不回包时返回 null，
 *  端上按 fail-closed 处理（提示词/技能授权不可用即拒绝，不静默放行）。 */
public interface AgentCloud {
    /** 服务端声明"不限制"（如 admin）时返回的集合：contains 恒真，可被正常缓存。 */
    Set<String> UNRESTRICTED = new AbstractSet<String>() {
        @Override public boolean contains(Object o) { return true; }
        @Override public int size() { return Integer.MAX_VALUE; }
        @Override public Iterator<String> iterator() {
            throw new UnsupportedOperationException("UNRESTRICTED");
        }
    };

    /** 拉取云端系统提示词全文；失败返回 null。只应在内存缓存，不落盘。 */
    String prompt(String agent);

    /** 完整能力清单（lua_api.md 全文）；null = 云端不可用。 */
    String apiDoc();

    /** 当前用户可用的技能名集合；null = 云端不可用/未知（调用方拒绝），UNRESTRICTED = 全部放行。 */
    Set<String> allowedSkills(String uid);

    /** 某类知识库整包：{version, items:{name:obj}}；null = 云端不可用。 */
    JSONObject kb(String kind);

    /** 单条知识库：{kind,name,version,hash,json}；null = 云端不可用/不存在。 */
    JSONObject kbItem(String kind, String name);

    /** 知识库检索：数组 [{kind,name,score,version}]；null = 云端不可用。 */
    JSONArray kbSearch(String q, String kind, int limit);
}

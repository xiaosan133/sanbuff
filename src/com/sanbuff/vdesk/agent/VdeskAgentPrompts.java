package com.sanbuff.vdesk.agent;

import com.sanbuff.sdk.ai.agent.AgentLog;
import com.sanbuff.sdk.ai.agent.AgentPrompt;

/**
 * vdesk 业务层的提示词注入实现：系统提示词（云端 /prompt 拉取）、内部任务提示词、
 * SDK 工具/能力说明提示全部由这里提供给 SDK。SDK 自身不再包含任何提示词文本。
 */
public final class VdeskAgentPrompts implements com.sanbuff.Sdk.PromptProvider {
    private static final String TAG = "VdeskPrompts";
    private static final String AGENT = "agent_main";
    private static final long TTL_OK_MS = 300_000L;
    private static final long TTL_FAIL_MS = 30_000L;

    private static String sRemote;
    private static long sRemoteAt;
    private static long sRemoteTtl;

    public VdeskAgentPrompts() {}

    private static synchronized String raw() {
        long now = System.currentTimeMillis();
        if (sRemoteAt > 0 && now - sRemoteAt < sRemoteTtl) {
            if (sRemote != null && !sRemote.isEmpty()) return sRemote;
            throw new IllegalStateException("云端系统提示词不可用（上次拉取失败，30s 后重试）");
        }
        try {
            String t = VdeskAgentBootstrap.fetchPrompt(AGENT);
            if (t != null && !t.isEmpty()) {
                sRemote = t;
                sRemoteTtl = TTL_OK_MS;
                AgentLog.i(TAG, "云端提示词已加载（" + t.length() + " chars，内存）");
                return t;
            }
            AgentLog.e(TAG, "★云端提示词为空或云端未配置");
        } catch (Throwable e) {
            AgentLog.e(TAG, "★云端提示词拉取失败: " + e);
        }
        sRemote = null;
        sRemoteTtl = TTL_FAIL_MS;
        sRemoteAt = now;
        throw new IllegalStateException("云端系统提示词不可用（拉取失败）");
    }

    private static String section(String want) {
        String all = raw();
        if (all.indexOf("<!--SECTION:") < 0) return all.trim();
        StringBuilder out = new StringBuilder();
        boolean hit = false;
        int i = 0;
        while (i < all.length()) {
            int b = all.indexOf("<!--SECTION:", i);
            if (b < 0) { out.append(all.substring(i)); break; }
            out.append(all, i, b);
            int nameEnd = all.indexOf("-->", b);
            if (nameEnd < 0) break;
            String name = all.substring(b + 12, nameEnd).trim();
            int end = all.indexOf("<!--/SECTION:" + name + "-->", nameEnd);
            if (end < 0) break;
            if (name.equals(want)) {
                out.append(all, nameEnd + 3, end);
                hit = true;
            }
            i = end + ("<!--/SECTION:" + name + "-->").length();
        }
        if (!hit) {
            AgentLog.e(TAG, "★云端提示词缺少 SECTION: " + want);
            throw new IllegalStateException("云端系统提示词缺少 SECTION: " + want);
        }
        return out.toString().trim();
    }

    @Override
    public String get(String key) {
        if (AgentPrompt.SYSTEM_EXPLORE.equals(key) || AgentPrompt.SYSTEM_ACTIONS.equals(key)) {
            return section(key);
        }
        if (key != null && key.startsWith("role:")) {
            org.json.JSONObject o = VdeskKb.load("roles", key.substring(5));
            return o == null ? "" : o.optString("systemPrompt", "");
        }
        if (key != null && key.startsWith("role_commands:")) {
            org.json.JSONObject o = VdeskKb.load("roles", key.substring(14));
            org.json.JSONArray a = o == null ? null : o.optJSONArray("commands");
            return a == null ? "" : a.toString();
        }
        if (key != null && key.startsWith("site_url:")) {
            String u = VdeskKb.resolveSite(key.substring(9));
            return u == null ? "" : u;
        }
        return "";
    }

}

package com.sanbuff.ai.agent;

/** 系统提示词加载器：**唯一来源是云端**（GET /prompt）。
 *
 *  发布约束（用户 2026-12-10）：APK / GitHub 发布版本**不内置任何系统提示词**。
 *  因此这里没有 assets 兜底、也没有代码内兜底文本：云端未配置/拉取失败时**直接失败**
 *  （抛 IllegalStateException，由调用方把本次任务标成错误），而不是静默降级。
 *  云端文本只留内存（不落盘），进程重启后重新拉；成功缓存 5 分钟，失败 30 秒后重试。 */
public final class AgentPrompt {
    private static final String TAG = "AgentPrompt";
    private static final String AGENT = "agent_main";
    private static final long TTL_OK_MS = 300_000L;
    private static final long TTL_FAIL_MS = 30_000L;

    private static String sRemote;      /* 云端提示词：只留内存 */
    private static long sRemoteAt;
    private static long sRemoteTtl;

    private AgentPrompt() {}

    private static synchronized String raw() {
        long now = System.currentTimeMillis();
        if (sRemoteAt > 0 && now - sRemoteAt < sRemoteTtl) {
            if (sRemote != null && !sRemote.isEmpty()) return sRemote;
            throw new IllegalStateException("云端系统提示词不可用（上次拉取失败，30s 后重试）");
        }
        AgentCloud cloud = AgentRuntime.cloud();
        if (cloud == null) {
            sRemoteAt = now;
            sRemoteTtl = TTL_FAIL_MS;
            sRemote = null;
            AgentLog.e(TAG, "★云端能力未配置：发布版本不内置系统提示词，agent 无法运行");
            throw new IllegalStateException("云端系统提示词未配置（agent_source.json / baseUrl）");
        }
        try {
            String t = cloud.prompt(AGENT);
            if (t != null && !t.isEmpty()) {
                sRemote = t;
                sRemoteTtl = TTL_OK_MS;
                AgentLog.i(TAG, "云端提示词已加载（" + t.length() + " chars，内存）");
                return t;
            }
            AgentLog.e(TAG, "★云端提示词为空");
        } catch (Throwable e) {
            AgentLog.e(TAG, "★云端提示词拉取失败: " + e);
        }
        sRemote = null;                 /* 不保留旧值：失败就是失败，不做回退 */
        sRemoteTtl = TTL_FAIL_MS;
        sRemoteAt = now;
        throw new IllegalStateException("云端系统提示词不可用（拉取失败）");
    }

    /** explore 协议（task 循环）。 */
    public static String explore() {
        return section("explore");
    }

    /** actions 协议（UI 自动化）。 */
    public static String actions() {
        return section("actions");
    }

    /** 取"公共部分 + 指定 SECTION"；另一段删掉，标记行去掉。
     *  云端文本没有 SECTION 标记时按整段返回；声明了 SECTION 但缺少目标段 ⇒ 视为配置错误。 */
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
}

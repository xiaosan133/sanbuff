package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** 云端技能授权策略的进程内缓存（只留内存，按 uid 分条，无有效期）。
 *
 *  命中即用；只有用户身份切换（setUser）才丢掉该 uid 的条目重新拉取。
 *  拉取失败记 30 秒退避、不缓存结果（失败 ≠ 空名单）。
 *  `allowed()` 返回 null 表示"策略未知"（云端未装/拉取失败）；**未知一律拒绝**
 *  （fail closed），技能不可用，其余端侧能力不受影响。
 *  非 null（可能是空集合，或 UNRESTRICTED）表示云端明确给了策略 ⇒ 严格按名单放行。 */
public final class AgentCloudPolicy {
    private static final String TAG = "AgentCloudPolicy";
    private static final long FAIL_BACKOFF_MS = 30_000L;

    private static final Map<String, Set<String>> sCache = new HashMap<String, Set<String>>();
    private static final Map<String, Long> sFailAt = new HashMap<String, Long>();

    private AgentCloudPolicy() {}

    public static synchronized Set<String> allowed(String uid) {
        if (uid == null || uid.isEmpty()) uid = "default";
        if (sCache.containsKey(uid)) return sCache.get(uid);

        AgentCloud cloud = AgentRuntime.cloud();
        if (cloud == null) return null;

        long now = System.currentTimeMillis();
        Long failAt = sFailAt.get(uid);
        if (failAt != null && now - failAt < FAIL_BACKOFF_MS) return null;

        Set<String> set = null;
        try {
            set = cloud.allowedSkills(uid);
        } catch (Throwable t) {
            AgentLog.w(TAG, "拉取技能授权失败（按未知处理）: " + t);
        }
        if (set == null) {
            sFailAt.put(uid, now);
            return null;
        }
        sFailAt.remove(uid);
        sCache.put(uid, set);
        AgentLog.i(TAG, "云端技能授权 uid=" + uid + " "
                + (set == AgentCloud.UNRESTRICTED ? "全部放行" : set.size() + " 条"));
        return set;
    }

    /** 策略未知（null）⇒ 拒绝；有名单则必须命中。 */
    public static boolean isAllowed(String uid, String name) {
        if (name == null) return false;
        Set<String> set = allowed(uid);
        if (set == null) return false;
        if (set.contains(name)) return true;
        /* 兼容 base:name / uid:name 形式 */
        int c = name.indexOf(':');
        return c > 0 && c < name.length() - 1 && set.contains(name.substring(c + 1));
    }

    /** 过滤技能表（name → meta）：未知策略返回空表；有名单时只保留命中的。 */
    public static JSONObject filter(String uid, JSONObject skills) {
        Set<String> set = allowed(uid);
        if (skills == null) return null;
        if (set == null) return new JSONObject();
        JSONObject out = new JSONObject();
        JSONArray names = skills.names();
        for (int i = 0; names != null && i < names.length(); i++) {
            String n = names.optString(i);
            if (!set.contains(n)) continue;
            try {
                out.put(n, skills.opt(n));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 用户身份切换：丢掉该 uid 的缓存，下次使用重新拉取。 */
    public static synchronized void invalidate(String uid) {
        if (uid == null || uid.isEmpty()) uid = "default";
        sCache.remove(uid);
        sFailAt.remove(uid);
    }

    /** 云端配置切换（installCloud）时清空。 */
    public static synchronized void invalidate() {
        sCache.clear();
        sFailAt.clear();
    }
}

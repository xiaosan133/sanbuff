package com.sanbuff.ai.agent;

import org.json.JSONObject;

/**
 * 端侧技能解析：本地层（base/uid）→ 进程内内存缓存 → 旁路向 agent 拉取。
 * 拉取到的技能内容**只留内存、不落盘**（2026-12-11）。
 * id 支持 "base:name" / "<uid>:name" / "name"；minVersion<=0 表示不校验版本。
 */
public final class SkillResolver {
    private static final int MEM_MAX = 128;
    private static final java.util.HashMap<String, ResolvedSkill> sMem =
            new java.util.HashMap<String, ResolvedSkill>();

    private static synchronized ResolvedSkill memGet(String k) {
        return sMem.get(k);
    }

    private static synchronized void memPut(String k, ResolvedSkill v) {
        if (sMem.size() >= MEM_MAX) sMem.clear();
        sMem.put(k, v);
    }

    public static ResolvedSkill resolve(String uid, String id, int minVersion) {
        if (uid == null || uid.isEmpty()) uid = "default";
        if (id == null) return null;
        String key = id.trim();
        if (key.isEmpty()) return null;

        String owner = null;
        String name = key;
        int c = key.indexOf(':');
        if (c > 0 && c < key.length() - 1) {
            owner = key.substring(0, c);
            name = key.substring(c + 1);
        }
        /* 技能权限以云端策略为准（见 /iam/skills）；策略未知按拒绝处理。 */
        if (!AgentCloudPolicy.isAllowed(uid, name)) {
            AgentLog.w("SkillResolver", "云端技能策略不可用或未授权: "
                    + name + " (uid=" + uid + ")");
            return null;
        }
        SkillStore store = AgentRuntime.requireSkillStore();

        JSONObject meta = null;
        String code = null;
        if (owner != null) {
            meta = store.metaExact(owner, name);
            code = store.codeExact(owner, name);
        } else {
            meta = store.meta(uid, name);
            if (meta != null) {
                String actualOwner = meta.optString("owner", uid);
                code = store.codeExact(actualOwner, name);
                if (code == null) code = store.code(uid, name);
            }
        }
        if (meta != null && code != null && versionOk(meta, minVersion)) {
            return new ResolvedSkill(key, name, meta, code);
        }

        /* 进程内内存缓存（不落盘；技能内容不分用户，授权已在上面按 uid 校验） */
        ResolvedSkill mem = memGet(key);
        if (mem != null && versionOk(mem.meta, minVersion)) return mem;

        /* 旁路：向 agent 拉取 */
        SkillFetcher f = AgentRuntime.fetcher();
        if (f == null) return null;
        String json = f.fetch(uid, key);
        if (json == null || json.isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(json);
            JSONObject m = root.optJSONObject("meta");
            String fc = root.optString("code", "");
            if (m == null) m = new JSONObject(root.toString());   /* 兼容扁平返回 */
            if (!versionOk(m, minVersion)) return null;
            if (fc.isEmpty()) fc = m.optString("code", "");
            if (fc.isEmpty()) return null;
            m.remove("code");
            ResolvedSkill out = new ResolvedSkill(key, name, m, fc);
            memPut(key, out);
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean versionOk(JSONObject meta, int minVersion) {
        if (minVersion <= 0) return true;
        return meta != null && meta.optInt("version", 0) >= minVersion;
    }

    private SkillResolver() {
    }
}

package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * agent 侧技能引用解析（确定性，替代模型直接拼 id）。
 * 顺序：精确 id → 名字（uid 作用域）→ 名字忽略大小写 → 别名。
 * 歧义或找不到返回 null。
 */
public final class SkillRefResolver {
    public static final class Ref {
        public final String id;
        public final String name;
        public final String owner;
        public final int version;
        public final JSONObject meta;

        Ref(String id, String name, String owner, int version, JSONObject meta) {
            this.id = id;
            this.name = name;
            this.owner = owner;
            this.version = version;
            this.meta = meta == null ? new JSONObject() : meta;
        }
    }

    public static Ref resolve(String uid, String ref) {
        if (uid == null || uid.isEmpty()) uid = "default";
        if (ref == null) return null;
        String s = ref.trim();
        if (s.isEmpty()) return null;

        SkillStore store = AgentRuntime.requireSkillStore();

        /* 1. 精确 id：base:name / <uid>:name */
        int c = s.indexOf(':');
        if (c > 0 && c < s.length() - 1) {
            String owner = s.substring(0, c);
            String name = s.substring(c + 1);
            JSONObject m = store.metaExact(owner, name);
            if (m == null) return null;
            return new Ref(owner + ":" + name, name, owner, m.optInt("version", 0), m);
        }

        /* 2. 名字（用户层 > base） */
        JSONObject m = store.meta(uid, s);
        if (m != null) {
            String owner = m.optString("owner", uid);
            return new Ref(owner + ":" + s, s, owner, m.optInt("version", 0), m);
        }

        JSONObject all = store.all(uid);
        JSONArray names = all.names();

        /* 3. 名字忽略大小写（唯一） */
        String hit = uniqueName(all, s, false);
        if (hit != null) return of(all, hit, uid);

        /* 4. 别名 / alias 字段（唯一） */
        hit = uniqueName(all, s, true);
        if (hit != null) return of(all, hit, uid);

        return null;
    }

    private static Ref of(JSONObject all, String name, String uid) {
        JSONObject m = all.optJSONObject(name);
        if (m == null) return null;
        String owner = m.optString("owner", uid);
        return new Ref(owner + ":" + name, name, owner, m.optInt("version", 0), m);
    }

    /** 忽略大小写匹配名字，或匹配 meta.aliases（唯一才返回）。 */
    private static String uniqueName(JSONObject all, String want, boolean alias) {
        JSONArray names = all.names();
        String hit = null;
        int n = 0;
        for (int i = 0; names != null && i < names.length(); i++) {
            String name = names.optString(i);
            JSONObject m = all.optJSONObject(name);
            if (m == null) continue;
            boolean ok;
            if (alias) {
                ok = matchesAlias(m, want);
            } else {
                ok = name.equalsIgnoreCase(want);
            }
            if (ok) {
                hit = name;
                n++;
            }
        }
        return n == 1 ? hit : null;
    }

    private static boolean matchesAlias(JSONObject meta, String want) {
        JSONArray a = meta.optJSONArray("aliases");
        for (int i = 0; a != null && i < a.length(); i++) {
            if (want.equalsIgnoreCase(a.optString(i))) return true;
        }
        String one = meta.optString("alias", "");
        return !one.isEmpty() && want.equalsIgnoreCase(one);
    }

    /** 给提示词/工具用：{id,name,owner,version,meta}。 */
    public static String toJson(Ref r) {
        if (r == null) return null;
        try {
            JSONObject o = new JSONObject(r.meta.toString());
            o.put("id", r.id);
            o.put("name", r.name);
            o.put("owner", r.owner);
            o.put("version", r.version);
            return o.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private SkillRefResolver() {
    }
}

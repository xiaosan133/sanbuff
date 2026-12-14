package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 技能库（模型可理解、可维护）。数据在 SkillStore（SQLite/云端 DB），本类只做
 * 命令格式与提示词索引；base 层只读，修改自动写用户层（copy-on-write）。
 */
public final class AgentSkillStore {
    private static final String TAG = "AgentSkills";

    private static SkillStore store() {
        return AgentRuntime.requireSkillStore();
    }

    private static String uid() {
        return AgentRuntime.currentUser();
    }

    public static boolean validName(String name) {
        if (name == null || name.isEmpty() || name.length() > 128) return false;
        return !name.contains("/") && !name.contains("..") && !name.contains("\\");
    }

    /** 有效技能表（含 owner）；策略未知返回空表，有名单只返回命中项。 */
    public static JSONObject load() {
        String uid = uid();
        return AgentCloudPolicy.filter(uid, store().all(uid));
    }

    /** 技能代码扩展名：browser=js，virtual=lua（meta 的 lang 可覆盖）。 */
    public static String langOf(String name) {
        if (!validName(name)) return "js";
        JSONObject m = store().meta(uid(), name);
        String lang = m == null ? "" : m.optString("lang", "");
        if (!lang.isEmpty()) return lang;
        return "virtual".equals(platformOf(name)) ? "lua" : "js";
    }

    /* ---------------- 提示词索引（由数据生成） ---------------- */

    public static String indexText() {
        JSONObject reg = load();
        JSONArray names = reg.names();
        String api = LuaApiIndex.text();
        if (names == null || names.length() == 0) return api;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.length(); i++) {
            String n = names.optString(i);
            JSONObject m = reg.optJSONObject(n);
            if (m == null) continue;
            sb.append("- [").append(m.optString("kind", "use")).append("] ").append(n)
              .append(" | site=").append(m.optString("site", ""))
              .append(" | fields=").append(joinFields(m.optJSONArray("fields")))
              .append(" | status=").append(m.optString("status", "ok"))
              .append(" | goal=").append(m.optString("goal", ""))
              .append('\n');
        }
        sb.append(api);
        return sb.toString();
    }

    /** 完整能力清单：由云端下发（GET /apidoc），失败即报错，不随包。 */
    public static String apiDoc(String keyword) {
        AgentCloud cloud = AgentRuntime.cloud();
        if (cloud == null) return "ERR 云端文档未配置";
        String txt = cloud.apiDoc();
        if (txt == null || txt.isEmpty()) return "ERR 云端文档获取失败";
        if (keyword == null || keyword.trim().isEmpty()) return txt;
        String kw = keyword.trim().toLowerCase();
        StringBuilder sb = new StringBuilder();
        String[] parts = txt.split("(?m)^## ");
        for (String p : parts) {
            if (p.toLowerCase().contains(kw)) sb.append("## ").append(p).append('\n');
        }
        return sb.length() == 0 ? "（没有匹配段落，试试 apidoc）" : sb.toString();
    }

    /* ---------------- 模型维护接口 ---------------- */

    public static String listJson() {
        return load().toString();
    }

    /** 按分类过滤：kind = base / use / tools；空 = 全部。 */
    public static String listJson(String kind) {
        JSONObject reg = load();
        if (kind == null || kind.isEmpty()) return reg.toString();
        JSONObject out = new JSONObject();
        JSONArray names = reg.names();
        for (int i = 0; names != null && i < names.length(); i++) {
            String n = names.optString(i);
            JSONObject m = reg.optJSONObject(n);
            if (m != null && kind.equals(m.optString("kind", "use"))) {
                try { out.put(n, m); } catch (Throwable ignored) { }
            }
        }
        return out.toString();
    }

    /** 技能适用平台：browser / virtual / any。默认 browser。 */
    public static String platformOf(String name) {
        if (!validName(name)) return "browser";
        JSONObject m = store().meta(uid(), name);
        return m == null ? "browser" : m.optString("platform", "browser");
    }

    /** 按平台过滤的技能索引。 */
    public static String indexText(String platform) {
        JSONObject reg = load();
        JSONArray names = reg.names();
        String api = LuaApiIndex.text();
        if (names == null || names.length() == 0) return api;
        boolean wantVirtual = "virtual".equals(platform);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.length(); i++) {
            String n = names.optString(i);
            JSONObject m = reg.optJSONObject(n);
            if (m == null) continue;
            String pf = m.optString("platform", "browser");
            boolean ok = "any".equals(pf) || (wantVirtual ? "virtual".equals(pf) : "browser".equals(pf));
            if (!ok) continue;
            String lang = m.optString("lang", "virtual".equals(pf) ? "lua" : "js");
            sb.append("- [").append(m.optString("kind", "use")).append("/").append(pf)
              .append("/").append(lang).append("] ")
              .append(n).append(" | goal=").append(m.optString("goal", ""))
              .append(" | params=").append(m.optString("params", "")).append('\n');
        }
        sb.append(api);
        return sb.toString();
    }

    /** 技能声明的后置校验（可选）。 */
    public static String verifyOf(String name) {
        if (!validName(name)) return "";
        JSONObject m = store().meta(uid(), name);
        return m == null ? "" : m.optString("verify", "");
    }

    public static String kindOf(String name) {
        if (!validName(name)) return "use";
        JSONObject m = store().meta(uid(), name);
        return m == null ? "use" : m.optString("kind", "use");
    }

    /** 某分类下的全部技能名。 */
    public static String[] namesOfKind(String kind) {
        JSONObject reg = load();
        JSONArray names = reg.names();
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        for (int i = 0; names != null && i < names.length(); i++) {
            String n = names.optString(i);
            JSONObject m = reg.optJSONObject(n);
            if (m != null && kind.equals(m.optString("kind", "use"))) out.add(n);
        }
        return out.toArray(new String[0]);
    }

    public static String get(String name) {
        if (!validName(name)) return "ERR bad skill name";
        if (!AgentCloudPolicy.isAllowed(uid(), name)) return "ERR forbidden: " + name;
        JSONObject m = store().meta(uid(), name);
        if (m == null) return "ERR no such skill: " + name;
        String code = store().code(uid(), name);
        try {
            JSONObject out = new JSONObject(m.toString());
            out.put("code", code == null ? "" : code);
            return out.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    public static String saveCode(String name, String js, String site, String goal) {
        if (!validName(name)) return "ERR bad skill name";
        if (js == null || js.isEmpty()) return "ERR empty js";
        return store().saveCode(uid(), name, js, site, goal);
    }

    public static String updateMeta(String name, String metaJson) {
        if (!validName(name)) return "ERR bad skill name";
        if (metaJson == null || metaJson.isEmpty()) return "ERR empty meta";
        return store().updateMeta(uid(), name, metaJson);
    }

    public static String delete(String name) {
        if (!validName(name)) return "ERR bad skill name";
        return store().delete(uid(), name);
    }

    /* ---------------- crawl 用 ---------------- */

    /** 站点下状态不是 broken 的技能，取 lastOk/updated 最新的一个。 */
    public static String findForSite(String site) {
        if (site == null || site.isEmpty()) return null;
        JSONObject reg = load();
        JSONArray names = reg.names();
        String best = null;
        long bestT = -1;
        for (int i = 0; names != null && i < names.length(); i++) {
            String n = names.optString(i);
            JSONObject m = reg.optJSONObject(n);
            if (m == null) continue;
            if (!site.equals(m.optString("site", ""))) continue;
            if ("broken".equals(m.optString("status", ""))) continue;
            long t = m.optLong("lastOk", m.optLong("updated", 0));
            if (t >= bestT) {
                bestT = t;
                best = n;
            }
        }
        return best;
    }

    public static String readCode(String name) {
        if (!validName(name)) return null;
        if (!AgentCloudPolicy.isAllowed(uid(), name)) return null;
        return store().code(uid(), name);
    }

    public static void markOk(String name, JSONObject sample) {
        if (!validName(name)) return;
        store().markOk(uid(), name, sample);
    }

    public static void markBroken(String name) {
        if (!validName(name)) return;
        store().markBroken(uid(), name);
    }

    /** Lua 技能执行需要文件路径；由存储层物化后返回。 */
    public static String materialize(String name) {
        if (!validName(name)) return null;
        return store().materialize(uid(), name);
    }

    /** 给规划器/LLM 用的技能检索（名字/site/goal/aliases 包含匹配）。 */
    public static String search(String keyword, int limit) {
        String kw = keyword == null ? "" : keyword.trim().toLowerCase();
        int max = limit <= 0 ? 10 : Math.min(limit, 50);
        JSONObject all = load();
        JSONArray names = all.names();
        java.util.ArrayList<String> hits = new java.util.ArrayList<String>();
        java.util.HashMap<String, Integer> score = new java.util.HashMap<String, Integer>();
        for (int i = 0; names != null && i < names.length(); i++) {
            String name = names.optString(i);
            JSONObject m = all.optJSONObject(name);
            if (m == null) continue;
            int sc = 0;
            if (kw.isEmpty()) sc = 1;
            else {
                if (name.toLowerCase().contains(kw)) sc += 3;
                JSONArray al = m.optJSONArray("aliases");
                for (int k = 0; al != null && k < al.length(); k++) {
                    String a = al.optString(k).toLowerCase();
                    if (!a.isEmpty() && a.contains(kw)) { sc += 3; break; }
                    /* 反向：目标句子里包含别名（如“点击一次 +1 按钮”包含“点击”） */
                    if (a.length() >= 2 && kw.contains(a)) { sc += 3; break; }
                }
                if (name.length() >= 3 && kw.contains(name.toLowerCase())) sc += 2;
                if (m.optString("site", "").toLowerCase().contains(kw)) sc += 2;
                if (m.optString("goal", "").toLowerCase().contains(kw)) sc += 1;
            }
            if (sc > 0) {
                hits.add(name);
                score.put(name, Integer.valueOf(sc));
            }
        }
        /* d8 8.2.2 对匿名泛型 Comparator 会崩，手动排序。 */
        for (int i = 0; i < hits.size(); i++) {
            for (int j = i + 1; j < hits.size(); j++) {
                String a = hits.get(i), b = hits.get(j);
                int sa = score.get(a).intValue();
                int sb = score.get(b).intValue();
                boolean swap = sb > sa || (sb == sa && a.compareTo(b) > 0);
                if (swap) {
                    hits.set(i, b);
                    hits.set(j, a);
                }
            }
        }
        JSONArray items = new JSONArray();
        for (int i = 0; i < hits.size() && i < max; i++) {
            String name = hits.get(i);
            JSONObject m = all.optJSONObject(name);
            if (m == null) continue;
            try {
                JSONObject o = new JSONObject(m.toString());
                o.put("id", m.optString("owner", uid()) + ":" + name);
                o.put("name", name);
                items.put(o);
            } catch (Throwable ignored) {
            }
        }
        try {
            JSONObject out = new JSONObject();
            out.put("count", items.length());
            out.put("items", items);
            return out.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    /** 引用 → 规范 id（确定性解析）。 */
    public static String resolveRef(String ref) {
        SkillRefResolver.Ref r = SkillRefResolver.resolve(uid(), ref);
        if (r == null) return "ERR no skill: " + ref;
        String j = SkillRefResolver.toJson(r);
        return j == null ? "ERR " + ref : j;
    }

    /** task 数组 → 下发指令（技能引用换成 {id,version,args}）。 */
    public static String buildInstr(String json) {
        return InstructionAssembler.build(uid(), json);
    }

    /** 端侧解析：本地层 → 缓存 → 旁路拉取。 */
    public static ResolvedSkill resolve(String id, int minVersion) {
        return SkillResolver.resolve(uid(), id, minVersion);
    }

    /** 把已解析的代码物化成临时文件（远程/缓存技能也可执行）。 */
    public static String writeTemp(String name, String code, String lang) {
        if (!validName(name) || code == null) return null;
        try {
            java.io.File d = new java.io.File(
                    new java.io.File(AgentRuntime.requireEnv().dataDir(), "agent_skills_run"),
                    AgentRuntime.currentUser());
            if (!d.exists()) d.mkdirs();
            java.io.File f = new java.io.File(d,
                    name + ("lua".equals(lang) ? ".lua" : ".js"));
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            out.write(code.getBytes("UTF-8"));
            out.close();
            return f.getAbsolutePath();
        } catch (Throwable t) {
            return null;
        }
    }

    /* ---------------- 工具 ---------------- */

    private static String joinFields(JSONArray a) {
        if (a == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < a.length(); i++) {
            if (i > 0) sb.append(',');
            sb.append(a.optString(i));
        }
        return sb.toString();
    }

    private AgentSkillStore() {
    }
}

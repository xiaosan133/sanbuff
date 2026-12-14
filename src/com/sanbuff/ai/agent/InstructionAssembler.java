package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 把规划器（LLM）给出的 task 数组规范化为可下发指令：
 * 技能引用 → {id, version, args}；解析不到的引用整体失败（不做静默丢弃）。
 */
public final class InstructionAssembler {
    /** 通用入口：script / tasks。 */
    public static String build(String uid, String json) {
        JSONObject in;
        try {
            in = new JSONObject(json);
        } catch (Throwable t) {
            return "ERR instr json: " + t;
        }
        String type = in.optString("type", "");
        if ("script".equals(type) || (type.isEmpty() && in.has("code")))
            return buildScript(uid, in);
        if ("tasks".equals(type) || in.has("tasks"))
            return buildTasks(uid, json);
        return "ERR 未知指令类型: " + type;
    }

    /** script：规范化 uses（引用 → {id,version}），其余字段原样带出。 */
    public static String buildScript(String uid, JSONObject in) {
        if (uid == null || uid.isEmpty()) uid = "default";
        String code = in.optString("code", "");
        if (code.isEmpty()) return "ERR empty code";
        JSONArray uses = in.optJSONArray("uses");
        JSONArray outUses = new JSONArray();
        JSONArray unresolved = new JSONArray();
        for (int i = 0; uses != null && i < uses.length(); i++) {
            Object uv = uses.opt(i);
            String ref = "";
            int explicitVer = -1;
            int refVer = -1;
            if (uv instanceof JSONObject) {
                JSONObject uo = (JSONObject) uv;
                ref = uo.optString("id", uo.optString("skill", uo.optString("name", "")));
                if (uo.has("version")) explicitVer = uo.optInt("version", 0);
            } else if (uv != null) {
                ref = String.valueOf(uv);
            }
            int at = ref.lastIndexOf('@');
            if (at > 0) {
                try { refVer = Integer.parseInt(ref.substring(at + 1)); } catch (Throwable ignored) { }
                ref = ref.substring(0, at);
            }
            SkillRefResolver.Ref r = SkillRefResolver.resolve(uid, ref);
            if (r == null) {
                unresolved.put(ref);
                continue;
            }
            try {
                JSONObject ou = new JSONObject();
                ou.put("id", r.id);
                ou.put("version", explicitVer >= 0 ? explicitVer : (refVer >= 0 ? refVer : r.version));
                outUses.put(ou);
            } catch (Throwable ignored) {
            }
        }
        if (unresolved.length() > 0) return "ERR skill_unresolved: " + unresolved;
        try {
            JSONObject res = new JSONObject();
            if (in.has("id")) res.put("id", in.opt("id"));
            res.put("type", "script");
            res.put("uid", uid);
            if (in.has("target")) res.put("target", in.opt("target"));
            if (in.has("platform")) res.put("platform", in.opt("platform"));
            res.put("lang", in.optString("lang", "js"));
            res.put("code", code);
            res.put("uses", outUses);
            return res.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    public static String buildTasks(String uid, String json) {
        if (uid == null || uid.isEmpty()) uid = "default";
        JSONObject in;
        try {
            in = new JSONObject(json);
        } catch (Throwable t) {
            return "ERR tasks json: " + t;
        }
        JSONArray tasks = in.optJSONArray("tasks");
        if (tasks == null || tasks.length() == 0) return "ERR empty tasks";

        JSONArray outTasks = new JSONArray();
        JSONArray unresolved = new JSONArray();

        for (int i = 0; i < tasks.length(); i++) {
            JSONObject t = tasks.optJSONObject(i);
            if (t == null) continue;
            JSONObject out = new JSONObject();
            JSONArray skills = t.optJSONArray("skills");
            JSONArray outSkills = new JSONArray();
            int actionSkills = 0;

            for (int j = 0; skills != null && j < skills.length(); j++) {
                Object sv = skills.opt(j);
                String ref = "";
                String args = "";
                int explicitVer = -1;
                int refVer = -1;

                if (sv instanceof JSONObject) {
                    JSONObject so = (JSONObject) sv;
                    ref = so.optString("id",
                            so.optString("skill", so.optString("name", "")));
                    args = so.optString("args", "");
                    if (so.has("version")) explicitVer = so.optInt("version", 0);
                } else if (sv != null) {
                    ref = String.valueOf(sv);
                }

                int at = ref.lastIndexOf('@');
                if (at > 0) {
                    try { refVer = Integer.parseInt(ref.substring(at + 1)); } catch (Throwable ignored) { }
                    ref = ref.substring(0, at);
                }

                SkillRefResolver.Ref r = SkillRefResolver.resolve(uid, ref);
                if (r == null) {
                    unresolved.put(ref);
                    continue;
                }
                if ("action".equals(r.meta.optString("role", ""))) actionSkills++;
                try {
                    JSONObject os = new JSONObject();
                    os.put("id", r.id);
                    int ver = explicitVer >= 0 ? explicitVer
                            : (refVer >= 0 ? refVer : r.version);
                    os.put("version", ver);
                    if (!args.isEmpty()) os.put("args", args);
                    outSkills.put(os);
                } catch (Throwable ignored) {
                }
            }
            if (actionSkills > 1) {
                return "ERR task#" + (i + 1) + " 同时有多个动作类技能";
            }
            String act = t.optString("action", "");
            if (actionSkills > 0 && !act.isEmpty()) {
                return "ERR task#" + (i + 1) + " 动作重复：action 与动作类技能不能同时存在";
            }
            try {
                out.put("skills", outSkills);
                if (t.has("action")) out.put("action", t.opt("action"));
                if (t.has("verify")) out.put("verify", t.opt("verify"));
            } catch (Throwable ignored) {
            }
            outTasks.put(out);
        }

        if (unresolved.length() > 0) return "ERR skill_unresolved: " + unresolved;

        try {
            JSONObject res = new JSONObject();
            if (in.has("id")) res.put("id", in.opt("id"));
            res.put("type", "tasks");
            res.put("uid", uid);
            if (in.has("target")) res.put("target", in.opt("target"));
            if (in.has("platform")) res.put("platform", in.opt("platform"));
            res.put("tasks", outTasks);
            return res.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    private InstructionAssembler() {
    }
}

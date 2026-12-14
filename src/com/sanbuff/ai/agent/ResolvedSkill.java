package com.sanbuff.ai.agent;

import org.json.JSONObject;

/** 解析完成、可直接执行的技能。 */
public final class ResolvedSkill {
    public final String id;
    public final String name;
    public final JSONObject meta;
    public final String code;

    ResolvedSkill(String id, String name, JSONObject meta, String code) {
        this.id = id;
        this.name = name;
        this.meta = meta == null ? new JSONObject() : meta;
        this.code = code;
    }

    public String platform() {
        return meta.optString("platform", "browser");
    }

    public String lang() {
        String lang = meta.optString("lang", "");
        if (!lang.isEmpty()) return lang;
        return "virtual".equals(platform()) ? "lua" : "js";
    }

    public int version() {
        return meta.optInt("version", 0);
    }
}

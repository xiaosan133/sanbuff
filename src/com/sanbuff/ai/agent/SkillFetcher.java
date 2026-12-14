package com.sanbuff.ai.agent;

/**
 * 旁路技能来源（agent 的 HTTP skill API）。
 * 返回 {meta:{...}, code:"...", version:N} JSON；不可用返回 null。
 */
public interface SkillFetcher {
    String fetch(String uid, String id);
}

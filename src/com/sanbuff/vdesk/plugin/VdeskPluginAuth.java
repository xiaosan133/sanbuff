package com.sanbuff.vdesk.plugin;

/** 插件工具权限：不做功能鉴权（manifests 的 auth 字段忽略，全量放开）；数量限制也已取消。 */
public final class VdeskPluginAuth {
    private VdeskPluginAuth() {}

    public static boolean toolAuthAllowed(String auth) {
        return true;
    }

    public static boolean allowedLuaTool(String toolName) {
        return toolName != null && !toolName.isEmpty();
    }
}

package com.sanbuff.vdesk.agent;

import com.sanbuff.vdesk.cloud.HttpAgentCloud;

import android.content.Context;
import android.util.Log;


import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;

/** vdesk 业务侧的 agent 启动配置：提示词/文档/KB 云端访问。 */
public final class VdeskAgentBootstrap {
    private static final String TAG = "VdeskAgentBoot";
    private static volatile HttpAgentCloud sCloud;

    private VdeskAgentBootstrap() {}

    /** 从 agent_source.json 读取云端地址/令牌（仅业务提示词/文档/KB 使用云端能力）。 */
    public static void installCloud(Context ctx) {
        if (ctx == null) return;
        File f = new File(ctx.getFilesDir(), "agent_source.json");
        if (!f.exists()) return;
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int n = 0;
            while (n < b.length) {
                int r = in.read(b, n, b.length - n);
                if (r <= 0) break;
                n += r;
            }
            in.close();
            JSONObject o = new JSONObject(new String(b, 0, n, "UTF-8"));
            String base = o.optString("baseUrl", "");
            if (base.isEmpty()) {
                Log.w(TAG, "agent_source.json 缺 baseUrl，跳过");
                return;
            }
            String token = o.optString("token", "");
            sCloud = new HttpAgentCloud(base, token);
            VdeskKb.resetSync();
            Log.i(TAG, "cloud base = " + base);
        } catch (Throwable t) {
            Log.e(TAG, "读 agent_source.json 失败: " + t);
        }
    }

    /** 业务侧提示词拉取（由 VdeskAgentPrompts 调用；SDK 不感知提示词来源）。 */
    public static String fetchPrompt(String agent) {
        HttpAgentCloud c = sCloud;
        return c == null ? null : c.prompt(agent);
    }

    public static JSONObject kb(String kind) {
        HttpAgentCloud c = sCloud;
        return c == null ? null : c.kb(kind);
    }

    public static JSONArray kbSearch(String q, String kind, int limit) {
        HttpAgentCloud c = sCloud;
        return c == null ? null : c.kbSearch(q, kind, limit);
    }

    public static String kbSearchRental(String q, String kind, int limit, String grant) {
        HttpAgentCloud c = sCloud;
        return c == null ? null : c.kbSearchRental(q, kind, limit, grant);
    }

    /** 业务侧云端能力文档（apidoc 命令用；SDK 不感知）。 */
    public static String apiDoc(String keyword) {
        HttpAgentCloud cloud = sCloud;
        if (cloud == null) return "ERR 云端文档未配置";
        String txt = cloud.apiDoc();
        if (txt == null || txt.isEmpty()) return "ERR 云端文档获取失败";
        if (keyword == null || keyword.trim().isEmpty()) return txt;
        String kw = keyword.trim().toLowerCase();
        StringBuilder sb = new StringBuilder();
        String[] parts = txt.split("(?m)^## ");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.toLowerCase().contains(kw)) sb.append("## ").append(p).append('\n');
        }
        return sb.length() == 0 ? "（没有匹配段落，试试 apidoc）" : sb.toString();
    }

}

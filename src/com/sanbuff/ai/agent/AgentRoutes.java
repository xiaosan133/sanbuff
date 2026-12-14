package com.sanbuff.ai.agent;


import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * 路由规则（模型可维护）：files/agent_routes.json
 *   {"rules":[{"contains":"知乎","target":"com.zhihu.android#p2","note":"..."}]}
 *
 * 匹配按顺序做 `cmd.contains(contains)`；target 可以是 "browser" 或虚拟目标 id。
 * 命令：routes / routeset <json> / routeadd <contains> => <target> / routedel <index>
 */
public final class AgentRoutes {
    private static final String TAG = "AgentRoutes";
    private static final String FILE = "agent_routes.json";

    private static File f() {
        try {
            return new File(AgentRuntime.requireEnv().dataDir(), FILE);
        } catch (Throwable t) {
            return null;
        }
    }

    public static JSONObject load() {
        File file = f();
        if (file == null || !file.exists()) return new JSONObject();
        try {
            FileInputStream in = new FileInputStream(file);
            byte[] b = new byte[(int) file.length()];
            int n = in.read(b);
            in.close();
            return new JSONObject(new String(b, 0, Math.max(0, n), "UTF-8"));
        } catch (Throwable t) {
            AgentLog.e(TAG, "load 失败: " + t);
            return new JSONObject();
        }
    }

    private static void save(JSONObject o) {
        File file = f();
        if (file == null) return;
        try {
            FileOutputStream out = new FileOutputStream(file);
            out.write(o.toString().getBytes("UTF-8"));
            out.close();
        } catch (Throwable t) {
            AgentLog.e(TAG, "save 失败: " + t);
        }
    }

    public static String list() {
        return load().toString();
    }

    public static String set(String json) {
        try {
            JSONObject o = new JSONObject(json);
            JSONArray rules = o.optJSONArray("rules");
            if (rules == null) return "ERR 需要 {\"rules\":[...]}";
            save(o);
            return "ok";
        } catch (Throwable t) {
            return "ERR json: " + t;
        }
    }

    public static String add(String contains, String target) {
        if (contains == null || contains.isEmpty()) return "ERR contains 为空";
        if (target == null || target.isEmpty()) return "ERR target 为空";
        try {
            JSONObject o = load();
            JSONArray rules = o.optJSONArray("rules");
            if (rules == null) {
                rules = new JSONArray();
                o.put("rules", rules);
            }
            rules.put(new JSONObject().put("contains", contains).put("target", target));
            save(o);
            return "ok";
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    public static String del(int index) {
        try {
            JSONObject o = load();
            JSONArray rules = o.optJSONArray("rules");
            if (rules == null || index < 0 || index >= rules.length()) return "ERR index";
            JSONArray out = new JSONArray();
            for (int i = 0; i < rules.length(); i++) if (i != index) out.put(rules.opt(i));
            o.put("rules", out);
            save(o);
            return "ok";
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    /** 命中的目标（未解析/未校验，调用方用 AgentHub.resolveTarget 或 "browser" 验证）。 */
    public static String match(String cmd) {
        if (cmd == null) return null;
        JSONArray rules = load().optJSONArray("rules");
        for (int i = 0; rules != null && i < rules.length(); i++) {
            JSONObject r = rules.optJSONObject(i);
            if (r == null) continue;
            String contains = r.optString("contains", "");
            String target = r.optString("target", "");
            if (!contains.isEmpty() && !target.isEmpty() && cmd.contains(contains)) return target;
        }
        return null;
    }

    private AgentRoutes() {
    }
}

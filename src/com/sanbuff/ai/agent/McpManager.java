package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 外部 MCP server 聚合：加载配置、懒启动、工具命名空间 mcp__<server>__<tool>。
 * 配置：mcp_servers.json
 *   {"servers":[{"name":"jadx","transport":"http","url":"...","token":"","allow":""},
 *               {"name":"local","transport":"stdio","command":"node","args":["s.js"],"env":{}}]}
 */
public final class McpManager {
    private static final class Server {
        final String name;
        final McpClient client;

        Server(String name, McpClient client) {
            this.name = name;
            this.client = client;
        }
    }

    private final List<Server> mServers = new ArrayList<Server>();
    private volatile boolean mStarted;

    public static McpManager load(File file) {
        if (file == null || !file.exists()) return null;
        McpManager m = new McpManager();
        try {
            byte[] b = new byte[(int) file.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(file);
            int n = in.read(b);
            in.close();
            JSONObject cfg = new JSONObject(new String(b, 0, Math.max(0, n), "UTF-8"));
            JSONArray arr = cfg.optJSONArray("servers");
            for (int i = 0; arr != null && i < arr.length(); i++) {
                JSONObject s = arr.optJSONObject(i);
                if (s == null || !s.optBoolean("enabled", true)) continue;
                String name = s.optString("name", "");
                if (name.isEmpty() || name.contains("__")) continue;
                String transport = s.optString("transport", "http");
                String allow = s.optString("allow", "");
                McpClient c;
                if ("stdio".equals(transport)) {
                    JSONArray a = s.optJSONArray("args");
                    String[] cmd = new String[1 + (a == null ? 0 : a.length())];
                    cmd[0] = s.optString("command", "");
                    if (cmd[0].isEmpty()) continue;
                    for (int j = 0; a != null && j < a.length(); j++) cmd[j + 1] = a.optString(j);
                    java.util.HashMap<String, String> env = new java.util.HashMap<String, String>();
                    JSONObject e = s.optJSONObject("env");
                    if (e != null) {
                        JSONArray ns = e.names();
                        for (int j = 0; ns != null && j < ns.length(); j++) {
                            String k = ns.optString(j);
                            env.put(k, e.optString(k));
                        }
                    }
                    c = new McpStdioClient(name, cmd, env, allow);
                } else {
                    String url = s.optString("url", "");
                    if (url.isEmpty()) continue;
                    c = new McpHttpClient(name, url, s.optString("token", ""), allow);
                }
                m.mServers.add(new Server(name, c));
            }
        } catch (Throwable t) {
            AgentLog.e("Mcp", "读配置失败: " + t);
        }
        return m;
    }

    public synchronized void ensureStarted() {
        if (mStarted) return;
        mStarted = true;
        for (int i = 0; i < mServers.size(); i++) {
            Server s = mServers.get(i);
            try { s.client.start(); } catch (Throwable t) { AgentLog.e("Mcp", s.name + ": " + t); }
        }
    }

    /** 合并后的工具列表（namespaced）。 */
    public String toolsJson() {
        ensureStarted();
        JSONArray out = new JSONArray();
        for (int i = 0; i < mServers.size(); i++) {
            Server s = mServers.get(i);
            try {
                JSONArray tools = new JSONArray(s.client.tools());
                for (int j = 0; j < tools.length(); j++) {
                    JSONObject t = tools.optJSONObject(j);
                    if (t == null) continue;
                    String tool = t.optString("name", "");
                    if (tool.isEmpty()) continue;
                    JSONObject o = new JSONObject();
                    o.put("name", "mcp__" + s.name + "__" + tool);
                    o.put("description", t.optString("description", ""));
                    JSONObject schema = t.optJSONObject("inputSchema");
                    if (schema == null) schema = t.optJSONObject("input_schema");
                    if (schema == null) schema = new JSONObject().put("type", "object");
                    o.put("input_schema", schema);
                    o.put("server", s.name);
                    o.put("mcp_tool", tool);
                    out.put(o);
                }
            } catch (Throwable ignored) {
            }
        }
        return out.toString();
    }

    public String serversJson() {
        ensureStarted();
        JSONArray arr = new JSONArray();
        for (int i = 0; i < mServers.size(); i++) {
            Server s = mServers.get(i);
            try {
                JSONObject o = new JSONObject();
                o.put("name", s.name);
                o.put("ready", s.client.ready());
                o.put("tools", new JSONArray(s.client.tools()).length());
                arr.put(o);
            } catch (Throwable ignored) {
            }
        }
        return arr.toString();
    }

    /** 直接按 server+tool 调用（端侧网关用）。 */
    public String callTool(String server, String tool, String argsJson) {
        ensureStarted();
        for (int i = 0; i < mServers.size(); i++) {
            Server s = mServers.get(i);
            if (s.name.equals(server)) return s.client.call(tool, argsJson, 60000);
        }
        return "ERR no mcp server: " + server;
    }

    /** 取消某 server 的在途请求。 */
    public boolean cancel(String server) {
        for (int i = 0; i < mServers.size(); i++) {
            Server s = mServers.get(i);
            if (s.name.equals(server)) {
                try { s.client.cancelInFlight(); return true; } catch (Throwable t) { return false; }
            }
        }
        return false;
    }

    /** 调用 mcp__<server>__<tool>。 */
    public String call(String namespaced, String argsJson) {
        if (namespaced == null || !namespaced.startsWith("mcp__")) return "ERR bad mcp name";
        String rest = namespaced.substring(5);
        int sep = rest.indexOf("__");
        if (sep <= 0) return "ERR bad mcp name";
        String server = rest.substring(0, sep);
        String tool = rest.substring(sep + 2);
        ensureStarted();
        for (int i = 0; i < mServers.size(); i++) {
            Server s = mServers.get(i);
            if (s.name.equals(server)) return s.client.call(tool, argsJson, 60000);
        }
        return "ERR no mcp server: " + server;
    }

    public void close() {
        for (int i = 0; i < mServers.size(); i++) {
            try { mServers.get(i).client.close(); } catch (Throwable ignored) { }
        }
    }

    private McpManager() {
    }
}

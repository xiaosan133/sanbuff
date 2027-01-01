package com.sanbuff.vdesk.plugin;

import android.content.Context;

import com.sanbuff.sdk.ai.agent.AgentLog;

import org.json.JSONArray;
import org.json.JSONObject;

/** 内置 MCP server "plugin"：host 进程 Lua 插件工具与进程内 DEX 插件工具接入 agent 工具链。 */
public final class PluginMcpClient implements com.sanbuff.Sdk.PluginClient {
    private final Context mCtx;
    private volatile boolean mReady;
    private volatile String mTools = "[]";
    private volatile String mNativeTools = "[]";

    public PluginMcpClient(Context ctx) {
        mCtx = ctx == null ? null : ctx.getApplicationContext();
    }

    @Override
    public String name() {
        return "plugin";
    }

    @Override
    public boolean ready() {
        return mReady;
    }

    @Override
    public String tools() {
        /* 每次取列表都重新查询（插件启用/禁用状态会变，MCP tools/list 需实时反映） */
        JSONArray merged = new JSONArray();
        try {
            JSONArray dexTools = DexPluginTools.llmTools(mCtx);
            for (int i = 0; i < dexTools.length(); i++) {
                JSONObject t = dexTools.optJSONObject(i);
                if (t != null) merged.put(t);
            }
        } catch (Throwable ignored) {
        }
        try {
            JSONObject res = rpc("tools/list", new JSONObject(), false);
            JSONObject result = res.optJSONObject("result");
            JSONArray tools = result == null ? null : result.optJSONArray("tools");
            if (tools != null) {
                mNativeTools = tools.toString();
                for (int i = 0; i < tools.length(); i++) {
                    JSONObject t = tools.optJSONObject(i);
                    if (t == null) continue;
                    String auth = t.optString("auth", "");
                    if (!auth.isEmpty() && !VdeskPluginAuth.toolAuthAllowed(auth)) continue;
                    String nm = t.optString("name", "");
                    boolean dup = false;
                    for (int j = 0; j < merged.length(); j++) {
                        JSONObject ex = merged.optJSONObject(j);
                        if (ex != null && nm.equals(ex.optString("name", ""))) {
                            dup = true;
                            break;
                        }
                    }
                    if (!dup) merged.put(t);
                }
            }
        } catch (Throwable ignored) {
        }
        mTools = merged.toString();
        return mTools;
    }

    @Override
    public synchronized boolean start() {
        if (mReady) return true;
        try {
            com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeReload();
            rpc("initialize", new JSONObject(), false);
            tools();
            mReady = true;
            return true;
        } catch (Throwable t) {
            AgentLog.e("PluginMcp", "start: " + t);
            return false;
        }
    }

    @Override
    public String call(String tool, String argsJson, long timeoutMs) {
        if (!mReady && !start()) return "ERR plugin mcp not ready";
        try {
            String dexOut = DexPluginTools.call(mCtx, tool, argsJson);
            if (dexOut != null) return dexOut;
            if (!VdeskPluginAuth.allowedLuaTool(tool)) {
                return "{\"ok\":false,\"error\":{\"code\":\"auth\",\"message\":\"plugin tool permission denied\"}}";
            }
            JSONObject params = new JSONObject();
            params.put("name", tool);
            params.put("arguments", argsJson == null || argsJson.isEmpty()
                    ? new JSONObject() : new JSONObject(argsJson));
            JSONObject res = rpc("tools/call", params, false);
            if (res.has("error")) return "ERR plugin mcp: " + res.opt("error");
            JSONObject result = res.optJSONObject("result");
            if (result == null) return "ERR plugin mcp empty result";
            String text = "";
            JSONArray content = result.optJSONArray("content");
            if (content != null) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < content.length(); i++) {
                    JSONObject c = content.optJSONObject(i);
                    if (c == null) continue;
                    String s = c.optString("text", "");
                    if (s.isEmpty()) continue;
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(s);
                }
                text = sb.toString();
            }
            if (result.optBoolean("isError", false)) return "ERR plugin mcp: " + text;
            return text;
        } catch (Throwable t) {
            return "ERR plugin mcp call: " + t;
        }
    }

    @Override
    public void cancelInFlight() {
    }

    @Override
    public void close() {
        mReady = false;
    }

    private static JSONObject rpc(String method, JSONObject params, boolean notify) throws Exception {
        JSONObject req = new JSONObject();
        req.put("jsonrpc", "2.0");
        if (!notify) req.put("id", 1);
        req.put("method", method);
        if (params != null) req.put("params", params);
        String out = com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeMcp(req.toString());
        if (out == null || out.isEmpty()) throw new RuntimeException("empty mcp response");
        return new JSONObject(out);
    }
}

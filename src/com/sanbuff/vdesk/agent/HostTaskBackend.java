package com.sanbuff.vdesk.agent;

import com.sanbuff.vdesk.plugin.VdeskPluginAuth;

import com.sanbuff.sdk.ai.agent.AgentRuntime;
import com.sanbuff.sdk.ai.agent.AgentSkillStore;
import com.sanbuff.sdk.ai.agent.McpManager;
import com.sanbuff.sdk.ai.agent.ResolvedSkill;
import com.sanbuff.sdk.ai.platform.AgentJsHost;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 宿主/插件后端：没有虚拟目标时给聊天任务使用的能力（插件工具、host 技能、宿主命令）。
 * 不提供屏幕操作；probe 把可用插件工具清单喂给模型。
 */
public final class HostTaskBackend implements com.sanbuff.Sdk.TaskBackend {
    @Override
    public String id() {
        return "host";
    }

    @Override
    public String platform() {
        return "host";
    }

    @Override
    public String probe() {
        JSONObject o = new JSONObject();
        try {
            o.put("host", true);
            o.put("note", "当前没有虚拟目标在运行；这是宿主/插件后端，不是屏幕操作");
            JSONArray tools = new JSONArray();
            McpManager mcp = AgentRuntime.mcpManager();
            if (mcp != null) {
                String raw = mcp.toolsJson();
                JSONArray all = new JSONArray(raw == null ? "[]" : raw);
                for (int i = 0; i < all.length() && tools.length() < 80; i++) {
                    JSONObject t = all.optJSONObject(i);
                    if (t == null) continue;
                    String name = t.optString("name", "");
                    if (name.isEmpty()) continue;
                    JSONObject x = new JSONObject();
                    x.put("name", name);
                    String desc = t.optString("description", "");
                    if (desc.length() > 160) desc = desc.substring(0, 160) + "…";
                    if (!desc.isEmpty()) x.put("description", desc);
                    JSONObject schema = t.optJSONObject("input_schema");
                    JSONObject props = schema == null ? null : schema.optJSONObject("properties");
                    if (props != null) {
                        StringBuilder sb = new StringBuilder();
                        for (java.util.Iterator<String> it = props.keys(); it.hasNext(); ) {
                            String k = it.next();
                            if (sb.length() > 0) sb.append(',');
                            sb.append(k);
                        }
                        if (sb.length() > 0) x.put("params", sb.toString());
                    }
                    tools.put(x);
                }
            }
            o.put("pluginTools", tools);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    @Override
    public String exec(String cmd) {
        String c = cmd == null ? "" : cmd.trim();
        if (c.isEmpty()) return "ERR empty";
        String head = c.split("\\s+")[0];
        if (head.startsWith("mcp__")) {
            int sp = c.indexOf(' ');
            String qn = sp > 0 ? c.substring(0, sp) : c;
            String args = sp > 0 ? c.substring(sp + 1).trim() : "";
            if (args.isEmpty()) args = "{}";
            return AgentRuntime.exec("mcpcall " + qn + " " + args);
        }
        if ("ptool".equals(head)) {
            String rest = c.length() > 5 ? c.substring(5).trim() : "";
            if (rest.isEmpty()) return "ERR 用法: ptool <工具名> [JSON参数]";
            int sp = rest.indexOf(' ');
            String name = sp > 0 ? rest.substring(0, sp) : rest;
            String args = sp > 0 ? rest.substring(sp + 1).trim() : "";
            if (args.isEmpty()) args = "{}";
            if (!VdeskPluginAuth.allowedLuaTool(name)) {
                return "{\"ok\":false,\"error\":{\"code\":\"auth\",\"message\":\"plugin tool permission denied\"}}";
            }
            try {
                String r = com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeCallTool(name, args);
                return r == null ? "ERR ptool: no response" : r;
            } catch (Throwable t) {
                return "ERR ptool: " + t;
            }
        }
        if ("skill".equals(head)) {
            return runSkill(c.length() > 6 ? c.substring(6).trim() : "");
        }
        if ("probe".equals(head) || "page".equals(head) || "fp".equals(head)) return probe();
        return AgentRuntime.exec(c);
    }

    String runSkill(String rest) {
        if (rest.isEmpty()) return "ERR 用法: skill <名> [@版本] [参数]";
        int sp = rest.indexOf(' ');
        String id = sp > 0 ? rest.substring(0, sp) : rest;
        String arg = sp > 0 ? rest.substring(sp + 1).trim() : "";
        int version = 0;
        int at = id.lastIndexOf('@');
        if (at > 0) {
            try {
                version = Integer.parseInt(id.substring(at + 1));
            } catch (Throwable ignored) {
            }
            if (version > 0) id = id.substring(0, at);
        }
        ResolvedSkill sk = AgentSkillStore.resolve(id, version);
        if (sk == null) return "ERR 技能不可用（本地无且拉取失败）: " + id;
        String pf = sk.platform();
        if (!"host".equals(pf) && !"any".equals(pf)) {
            return "ERR 技能平台不符: " + id + "（platform=" + pf + "）";
        }
        if (!"js".equals(sk.lang())) {
            return "ERR host 后端仅支持 js 技能: " + id;
        }
        String out = AgentJsHost.runHost("", sk.code, arg, 300000);
        return out == null ? "ERR null" : out;
    }

    @Override
    public JSONObject fp() {
        try {
            JSONObject o = new JSONObject();
            o.put("url", "host");
            o.put("title", "host");
            o.put("n", 0);
            o.put("h", "host");
            return o;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public JSONObject settle(long quietMs, long maxMs) {
        return fp();
    }

    @Override
    public boolean interactive(String head) {
        return true;
    }

    @Override
    public boolean containsText(String text) {
        return false;
    }

    @Override
    public boolean selectorExists(String css) {
        return false;
    }

    @Override
    public String hint() {
        return "后端=host（当前没有虚拟目标在运行，不需要 dump/click/vopen 等屏幕操作）。"
                + "动作：插件工具直接写 `mcp__plugin__<工具名> <JSON参数>`（可用工具见页面状态 pluginTools）；"
                + "宿主技能写 `skill <名> <参数>`；"
                + "其它宿主命令可直接写（tools/apidoc/http/memsearch 等）；"
                + "知识库：kb（索引）/ kbsearch <关键词> [sites|roles|playbooks] / "
                + "site <名> / role <名> / playbook <名>。";
    }

    @Override
    public com.sanbuff.Sdk.TaskBackend handoffAfter(String action, String result) {
        return null;
    }

    @Override
    public boolean stateless() {
        return true;
    }
}

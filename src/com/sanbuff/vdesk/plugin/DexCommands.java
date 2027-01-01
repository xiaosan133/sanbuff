package com.sanbuff.vdesk.plugin;

import com.sanbuff.vdesk.DexFileStore;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 已停用：DEX 分析由 DEX 插件通过 plugin.json tools 自报（mcp__plugin__dex.*），宿主不再分发 dex 命令。保留文件作历史参考。 */
public final class DexCommands {

    private DexCommands() {
    }

    public static String handle(Context c, String rest) {
        try {
            android.util.Log.i("DexCmd", "handle: " + rest);
            String s = rest == null ? "" : rest.trim();
            if (s.isEmpty()) return usage();
            if ("status".equals(s)) return DexPluginClient.status(c);

            String[] tok = s.split("\\s+");
            String op = tok[0];
            List<String> pos = new ArrayList<String>();
            int limit = -1, offset = -1, maxLines = -1;
            String sig = "", scope = "all";
            for (int i = 1; i < tok.length; i++) {
                String t = tok[i];
                if ("--limit".equals(t) && i + 1 < tok.length) limit = atoi(tok[++i]);
                else if ("--offset".equals(t) && i + 1 < tok.length) offset = atoi(tok[++i]);
                else if ("--max-lines".equals(t) && i + 1 < tok.length) maxLines = atoi(tok[++i]);
                else if ("--sig".equals(t) && i + 1 < tok.length) sig = tok[++i];
                else if ("--scope".equals(t) && i + 1 < tok.length) scope = tok[++i];
                else pos.add(t);
            }
            if (pos.isEmpty()) return usage();
            String pkg = pos.get(0);
            JSONObject req = new JSONObject();
            req.put("op", op);
            req.put("dexList", DexFileStore.prepare(c, pkg));
            if (limit > 0) req.put("limit", limit);
            if (offset > 0) req.put("offset", offset);
            if (maxLines > 0) req.put("maxLines", maxLines);
            if (!sig.isEmpty()) req.put("sig", sig);
            req.put("scope", scope);

            if ("list".equals(op)) {
                if (pos.size() > 1) req.put("filter", join(pos, 1));
            } else if ("methods".equals(op)) {
                if (pos.size() < 2) return "ERR 用法: dex methods <包名> <类> [过滤词]";
                req.put("class", pos.get(1));
                if (pos.size() > 2) req.put("filter", join(pos, 2));
            } else if ("class".equals(op)) {
                if (pos.size() < 2) return "ERR 用法: dex class <包名> <类>";
                req.put("class", pos.get(1));
            } else if ("method".equals(op) || "insns".equals(op)) {
                if (pos.size() < 3) return "ERR 用法: dex " + op + " <包名> <类> <方法>";
                req.put("class", pos.get(1));
                req.put("name", pos.get(2));
            } else if ("search".equals(op)) {
                if (pos.size() < 2) return "ERR 用法: dex search <包名> <关键词> [--scope class|method|string|all]";
                req.put("query", join(pos, 1));
            } else if ("strings".equals(op)) {
                if (pos.size() > 1) req.put("filter", join(pos, 1));
            } else {
                return "ERR 未知子命令: " + op + "\n" + usage();
            }

            JSONObject resp = DexPluginClient.call(c, req, 30000);
            if (!resp.optBoolean("ok", false)) {
                return "ERR " + resp.optString("error", "插件错误");
            }
            return render(op, resp);
        } catch (Throwable t) {
            return "ERR " + t.getMessage();
        }
    }

    private static String render(String op, JSONObject resp) throws Exception {
        if ("list".equals(op)) {
            JSONArray a = resp.optJSONArray("items");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                sb.append(o.optString("name")).append("  methods=")
                        .append(o.optInt("methods")).append('\n');
            }
            tail(sb, resp);
            return sb.toString();
        }
        if ("methods".equals(op)) {
            JSONArray a = resp.optJSONArray("items");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                sb.append(o.optString("signature")).append("  insns=")
                        .append(o.optInt("instructions")).append('\n');
            }
            tail(sb, resp);
            return sb.toString();
        }
        if ("search".equals(op)) {
            JSONArray a = resp.optJSONArray("items");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                sb.append(o.optString("kind")).append(' ');
                if ("string".equals(o.optString("kind"))) {
                    sb.append(o.optString("text"));
                } else if ("method".equals(o.optString("kind"))) {
                    sb.append(o.optString("class")).append('#')
                            .append(o.optString("signature"));
                } else {
                    sb.append(o.optString("class"));
                }
                sb.append('\n');
            }
            tail(sb, resp);
            return sb.toString();
        }
        if ("strings".equals(op)) {
            JSONArray a = resp.optJSONArray("items");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; a != null && i < a.length(); i++) {
                sb.append(a.optString(i)).append('\n');
            }
            tail(sb, resp);
            return sb.toString();
        }
        String text = resp.optString("text", "");
        if (resp.optBoolean("truncated", false)) {
            text += "\n... [truncated, nextOffset=" + resp.optInt("nextOffset", 0) + "]";
        }
        return text;
    }

    private static void tail(StringBuilder sb, JSONObject resp) {
        if (resp.optBoolean("truncated", false)) {
            sb.append("... [truncated, nextOffset=")
                    .append(resp.optInt("nextOffset", 0)).append("]\n");
        }
    }

    private static String join(List<String> l, int from) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < l.size(); i++) {
            if (i > from) sb.append(' ');
            sb.append(l.get(i));
        }
        return sb.toString();
    }

    private static int atoi(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String usage() {
        return "用法:\n"
                + "dex status\n"
                + "dex list <包名> [过滤词] [--limit N] [--offset N]\n"
                + "dex methods <包名> <类> [过滤词]\n"
                + "dex class <包名> <类> [--max-lines N] [--offset N]\n"
                + "dex method <包名> <类> <方法> [--sig (参数)返回]\n"
                + "dex insns <包名> <类> <方法> [--sig ...]\n"
                + "dex search <包名> <关键词> [--scope class|method|string|all]\n"
                + "dex strings <包名> [过滤词] [--limit N]";
    }
}

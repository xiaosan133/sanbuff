package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 结果展示契约（与 LLM 解耦）：view 描述数据形状，UI 用确定性渲染器输出。
 * 类型：table / list / kv / text / image / file。
 */
public final class AgentView {
    /** 规范化并附带纯文本 render（UI/终端都可用）。 */
    public static String normalize(String json) {
        JSONObject in;
        try {
            in = new JSONObject(json);
        } catch (Throwable t) {
            return "ERR view json: " + t;
        }
        String type = in.optString("type", "text");
        JSONObject v = new JSONObject();
        try {
            v.put("type", type);
            if (in.has("title")) v.put("title", in.optString("title", ""));
            if ("table".equals(type)) {
                JSONArray cols = in.optJSONArray("columns");
                JSONArray rows = in.optJSONArray("rows");
                if (cols == null) return "ERR table 需要 columns";
                v.put("columns", cols);
                v.put("rows", rows == null ? new JSONArray() : rows);
            } else if ("list".equals(type)) {
                v.put("items", in.optJSONArray("items") == null
                        ? new JSONArray() : in.optJSONArray("items"));
            } else if ("kv".equals(type)) {
                JSONArray e = in.optJSONArray("entries");
                if (e == null) e = new JSONArray();
                v.put("entries", e);
            } else if ("image".equals(type)) {
                if (in.has("mime")) v.put("mime", in.optString("mime", "image/jpeg"));
                if (in.has("bytes")) v.put("bytes", in.optInt("bytes", 0));
                if (in.has("width")) v.put("width", in.optInt("width", 0));
                if (in.has("height")) v.put("height", in.optInt("height", 0));
                if (in.has("data")) v.put("data", in.optString("data", ""));
            } else if ("file".equals(type)) {
                v.put("path", in.optString("path", ""));
                if (in.has("bytes")) v.put("bytes", in.optInt("bytes", 0));
            } else {
                v.put("type", "text");
                v.put("text", in.optString("text", ""));
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("view", v);
            out.put("render", renderText(v));
            return out.toString();
        } catch (Throwable t) {
            return "ERR view: " + t;
        }
    }

    public static JSONObject listView(String title, java.util.List<String> items) {
        JSONObject v = new JSONObject();
        try {
            v.put("type", "list");
            v.put("title", title == null ? "" : title);
            JSONArray a = new JSONArray();
            for (int i = 0; items != null && i < items.size() && i < 100; i++) {
                String s = items.get(i);
                if (s == null) s = "";
                a.put(s.length() > 300 ? s.substring(0, 300) + "…" : s);
            }
            v.put("items", a);
        } catch (Throwable ignored) {
        }
        return v;
    }

    public static JSONObject tableFromObjects(String title, String[] columns, String arrJson) {
        JSONObject v = new JSONObject();
        try {
            JSONArray cols = new JSONArray();
            for (int i = 0; i < columns.length; i++) cols.put(columns[i]);
            JSONArray rows = new JSONArray();
            JSONArray src = new JSONArray(arrJson == null ? "[]" : arrJson);
            for (int i = 0; i < src.length() && i < 100; i++) {
                JSONObject o = src.optJSONObject(i);
                if (o == null) continue;
                JSONArray r = new JSONArray();
                for (int c = 0; c < columns.length; c++) r.put(o.optString(columns[c], ""));
                rows.put(r);
            }
            v.put("type", "table");
            v.put("title", title == null ? "" : title);
            v.put("columns", cols);
            v.put("rows", rows);
        } catch (Throwable ignored) {
        }
        return v;
    }

    /** 纯文本渲染（ASCII 表格/列表/KV/占位）。 */
    public static String renderText(JSONObject v) {
        if (v == null) return "";
        String type = v.optString("type", "text");
        String title = v.optString("title", "");
        StringBuilder sb = new StringBuilder();
        if (!title.isEmpty()) sb.append(title).append('\n');
        try {
            if ("table".equals(type)) {
                JSONArray cols = v.optJSONArray("columns");
                JSONArray rows = v.optJSONArray("rows");
                if (cols == null) return sb.toString();
                int n = cols.length();
                int[] w = new int[n];
                for (int i = 0; i < n; i++) w[i] = cols.optString(i, "").length();
                for (int r = 0; rows != null && r < rows.length() && r < 100; r++) {
                    JSONArray row = rows.optJSONArray(r);
                    for (int c = 0; c < n && row != null && c < row.length(); c++) {
                        int len = row.optString(c, "").length();
                        if (len > w[c]) w[c] = len;
                    }
                }
                for (int c = 0; c < n; c++) {
                    sb.append(pad(cols.optString(c, ""), w[c]));
                    if (c < n - 1) sb.append(" | ");
                }
                sb.append('\n');
                for (int c = 0; c < n; c++) {
                    for (int k = 0; k < w[c]; k++) sb.append('-');
                    if (c < n - 1) sb.append("-+-");
                }
                sb.append('\n');
                for (int r = 0; rows != null && r < rows.length() && r < 100; r++) {
                    JSONArray row = rows.optJSONArray(r);
                    for (int c = 0; c < n; c++) {
                        String cell = row != null && c < row.length() ? row.optString(c, "") : "";
                        if (cell.length() > 60) cell = cell.substring(0, 60) + "…";
                        sb.append(pad(cell, w[c]));
                        if (c < n - 1) sb.append(" | ");
                    }
                    sb.append('\n');
                }
            } else if ("list".equals(type)) {
                JSONArray items = v.optJSONArray("items");
                for (int i = 0; items != null && i < items.length() && i < 100; i++) {
                    sb.append("- ").append(items.optString(i, "")).append('\n');
                }
            } else if ("kv".equals(type)) {
                JSONArray e = v.optJSONArray("entries");
                for (int i = 0; e != null && i < e.length() && i < 100; i++) {
                    JSONArray kv = e.optJSONArray(i);
                    if (kv == null) continue;
                    sb.append(kv.optString(0, "")).append(": ").append(kv.optString(1, "")).append('\n');
                }
            } else if ("image".equals(type)) {
                sb.append("[图片 ").append(v.optString("mime", "image/jpeg"))
                  .append(' ').append(v.optInt("width", 0)).append('x')
                  .append(v.optInt("height", 0)).append(' ')
                  .append(v.optInt("bytes", 0)).append("B]");
            } else if ("file".equals(type)) {
                sb.append("[文件] ").append(v.optString("path", ""));
            } else {
                String t = v.optString("text", "");
                if (t.length() > 4000) t = t.substring(0, 4000) + "…";
                sb.append(t);
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static String pad(String s, int w) {
        if (s.length() >= w) return s;
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < w) sb.append(' ');
        return sb.toString();
    }

    private AgentView() {
    }
}

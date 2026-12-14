package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * UI dump 增量：对比前后两棵节点树，输出活动 + 新增/消失节点；
 * 完全没变时返回 {"same":true}，供任务循环省 token。
 */
public final class ObservationDelta {
    public static String diff(String prevJson, String curJson, int maxNodes) {
        JSONObject cur = parse(curJson);
        if (cur == null) return null;
        JSONObject prev = parse(prevJson);
        String activity = cur.optString("activity", "");
        int max = maxNodes <= 0 ? 30 : maxNodes;

        java.util.HashMap<String, JSONObject> pm = index(prev);
        java.util.HashMap<String, JSONObject> cm = index(cur);

        JSONArray added = new JSONArray();
        JSONArray gone = new JSONArray();
        int same = 0;
        for (java.util.Map.Entry<String, JSONObject> e : cm.entrySet()) {
            if (pm.containsKey(e.getKey())) same++;
            else if (added.length() < max) added.put(brief(e.getValue()));
        }
        for (java.util.Map.Entry<String, JSONObject> e : pm.entrySet()) {
            if (!cm.containsKey(e.getKey()) && gone.length() < max) {
                gone.put(brief(e.getValue()));
            }
        }
        try {
            JSONObject out = new JSONObject();
            out.put("activity", activity);
            out.put("snapshot", cur.optInt("snapshot", 0));
            out.put("same", added.length() == 0 && gone.length() == 0);
            out.put("unchanged", same);
            if (added.length() > 0) out.put("added", added);
            if (gone.length() > 0) out.put("gone", gone);
            return out.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONObject parse(String json) {
        if (json == null || !json.startsWith("{")) return null;
        try {
            return new JSONObject(json);
        } catch (Throwable t) {
            return null;
        }
    }

    private static java.util.HashMap<String, JSONObject> index(JSONObject dump) {
        java.util.HashMap<String, JSONObject> m =
                new java.util.HashMap<String, JSONObject>();
        if (dump == null) return m;
        JSONArray nodes = dump.optJSONArray("nodes");
        for (int i = 0; nodes != null && i < nodes.length(); i++) {
            JSONObject n = nodes.optJSONObject(i);
            if (n == null) continue;
            if (n.optInt("v", 0) != 0) continue;
            m.put(key(n), n);
        }
        return m;
    }

    private static String key(JSONObject n) {
        String cls = n.optString("c", "");
        String t = n.optString("t", n.optString("d", ""));
        if (t.length() > 40) t = t.substring(0, 40);
        JSONArray b = n.optJSONArray("b");
        String bs = b == null ? "" : (b.optInt(0) + "," + b.optInt(1) + ","
                + b.optInt(2) + "," + b.optInt(3));
        return cls + "|" + t + "|" + bs;
    }

    private static JSONObject brief(JSONObject n) {
        JSONObject o = new JSONObject();
        try {
            o.put("c", n.optString("c", ""));
            String t = n.optString("t", n.optString("d", ""));
            if (t.length() > 40) t = t.substring(0, 40);
            o.put("t", t);
            o.put("b", n.optJSONArray("b"));
            o.put("k", n.optInt("k", 0));
            o.put("e", n.optInt("e", 0));
        } catch (Throwable ignored) {
        }
        return o;
    }

    private ObservationDelta() {
    }
}

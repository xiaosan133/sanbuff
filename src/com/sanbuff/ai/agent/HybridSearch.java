package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 混合召回合并：词法 + 语义两路结果按 key 去重，用 RRF（rank-based）融合排序。
 * 各后端只需产出 “JSON 数组，元素含 key/content/...” 即可。
 */
public final class HybridSearch {
    private static final int RRF_K = 60;

    public static String merge(String lexicalJson, String semanticJson, int limit) {
        int max = limit <= 0 ? 10 : Math.min(limit, 50);
        java.util.LinkedHashMap<String, Node> m =
                new java.util.LinkedHashMap<String, Node>();
        add(m, lexicalJson);
        add(m, semanticJson);
        java.util.ArrayList<Node> list = new java.util.ArrayList<Node>(m.values());
        /* d8 对匿名泛型 Comparator 不稳，手动排序 */
        for (int i = 0; i < list.size(); i++) {
            for (int j = i + 1; j < list.size(); j++) {
                Node a = list.get(i), b = list.get(j);
                if (b.score > a.score) {
                    list.set(i, b);
                    list.set(j, a);
                }
            }
        }
        JSONArray out = new JSONArray();
        for (int i = 0; i < list.size() && out.length() < max; i++) {
            out.put(list.get(i).obj);
        }
        return out.toString();
    }

    private static void add(java.util.LinkedHashMap<String, Node> m, String json) {
        if (json == null || !json.startsWith("[")) return;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String key = o.optString("key", "");
                if (key.isEmpty()) key = o.optString("content", "");
                if (key.isEmpty()) continue;
                Node n = m.get(key);
                if (n == null) {
                    n = new Node(o);
                    m.put(key, n);
                }
                n.score += 1.0 / (RRF_K + i + 1);
            }
        } catch (Throwable ignored) {
        }
    }

    private static final class Node {
        final JSONObject obj;
        double score;

        Node(JSONObject o) {
            obj = o;
        }
    }

    private HybridSearch() {
    }
}

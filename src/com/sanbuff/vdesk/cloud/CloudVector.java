package com.sanbuff.vdesk.cloud;

import com.sanbuff.vdesk.diagnostic.DiagMqtt;

import org.json.JSONArray;
import org.json.JSONObject;

/** VIP：端侧 KB 检索委托给云端 Qdrant（经 DiagMqtt RPC）。 */
public final class CloudVector {
    private static final int TIMEOUT_MS = 15000;

    public boolean available() {
        return DiagMqtt.isConnected();
    }

    public JSONArray search(String query, String kind, int limit) throws Exception {
        return search(query, kind, limit, "");
    }

    /** grant 非空：租约上下文检索，云端按 grant 记承租方积分（否则记设备所属账号）。 */
    public JSONArray search(String query, String kind, int limit,
                            String grant) throws Exception {
        JSONObject p = new JSONObject();
        p.put("collection", "kb_chunks");
        p.put("query", query == null ? "" : query);
        p.put("kind", kind == null ? "" : kind);
        p.put("topk", limit <= 0 ? 5 : limit);
        if (grant != null && !grant.isEmpty()) p.put("grant", grant);
        JSONObject rep = DiagMqtt.callCloud("vector.search", p, TIMEOUT_MS);
        if (rep == null) throw new Exception("no reply");
        if (!rep.optBoolean("ok", false)) {
            throw new Exception(rep.optString("error", "cloud rpc failed"));
        }
        JSONObject res = rep.optJSONObject("result");
        JSONArray hits = res == null ? null : res.optJSONArray("hits");
        JSONArray out = new JSONArray();
        for (int i = 0; hits != null && i < hits.length(); i++) {
            JSONObject h = hits.optJSONObject(i);
            if (h == null) continue;
            JSONObject pl = h.optJSONObject("payload");
            String id = h.optString("id", "");
            JSONObject it = new JSONObject();
            it.put("kind", pl == null ? "kb_chunks" : pl.optString("kind", "kb_chunks"));
            it.put("name", pl == null ? id : pl.optString("name", id));
            it.put("score", h.optDouble("score", 0));
            it.put("content", pl == null ? "" : pl.optString("text", ""));
            out.put(it);
        }
        return out;
    }
}

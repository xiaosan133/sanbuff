package com.sanbuff.vdesk.cloud;

import com.sanbuff.sdk.ai.agent.MemoryCloud;
import com.sanbuff.vdesk.diagnostic.DiagMqtt;

import org.json.JSONArray;
import org.json.JSONObject;

/** VIP：端侧 memsearch 委托云端 Qdrant 记忆。 */
public final class CloudMemory implements MemoryCloud {
    private static final int TIMEOUT_MS = 15000;

    @Override
    public boolean available() {
        return DiagMqtt.isConnected();
    }

    @Override
    public JSONArray search(String layer, String query, int limit) throws Exception {
        String l = layer == null ? "" : layer.trim();
        String kind = "";
        if ("episodic".equals(l) || "episodes".equals(l)) {
            l = "archival"; kind = "episode";
        } else if ("semantic".equals(l) || "facts".equals(l)) {
            l = "archival"; kind = "fact";
        } else if (!l.isEmpty() && !"core".equals(l) && !"recall".equals(l)
                && !"archival".equals(l)) {
            throw new Exception("unsupported layer: " + layer);
        }
        JSONObject p = new JSONObject();
        p.put("layer", l);
        if (!kind.isEmpty()) p.put("kind", kind);
        p.put("query", query == null ? "" : query);
        p.put("topk", limit <= 0 ? 10 : limit);
        JSONObject rep = DiagMqtt.callCloud("memory.search", p, TIMEOUT_MS);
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
            JSONObject it = new JSONObject();
            String plLayer = pl == null ? "" : pl.optString("layer", "");
            String plKind = pl == null ? "" : pl.optString("kind", "");
            if (plLayer.isEmpty()) {
                plLayer = "fact".equals(plKind) ? "semantic" : "archival";
            }
            it.put("layer", plLayer);
            it.put("kind", plKind);
            it.put("content", pl == null ? "" : pl.optString("text",
                    pl.optString("content", "")));
            it.put("key", pl == null ? h.optString("id")
                    : pl.optString("task_id", h.optString("id")));
            it.put("score", h.optDouble("score", 0));
            it.put("ts", pl == null ? 0 : pl.optLong("ts", 0));
            out.put(it);
        }
        return out;
    }
}

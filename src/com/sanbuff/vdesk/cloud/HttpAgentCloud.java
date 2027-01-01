package com.sanbuff.vdesk.cloud;


import com.sanbuff.sdk.ai.agent.AgentLog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/** 云端能力：系统提示词 + 技能授权（GET /prompt、/iam/skills）。
 *  复用 files/agent_source.json 的 baseUrl/token；只留内存，不落盘。 */
public final class HttpAgentCloud {
    private static final String TAG = "HttpAgentCloud";
    private final String mBase;
    private final String mToken;

    public HttpAgentCloud(String base, String token) {
        mBase = base != null && base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        mToken = token == null ? "" : token;
    }

    private String get(String pathAndQuery) {
        HttpURLConnection c = null;
        try {
            URL u = new URL(mBase + pathAndQuery);
            c = PinnedHttps.open(u);
            c.setRequestMethod("GET");
            c.setConnectTimeout(2000);
            c.setReadTimeout(5000);
            c.setRequestProperty("Connection", "keep-alive");
            if (!mToken.isEmpty()) c.setRequestProperty("X-Agent-Token", mToken);
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                AgentLog.w(TAG, "HTTP " + code + " " + pathAndQuery);
                return null;
            }
            InputStream in = c.getInputStream();
            if (in == null) return null;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return bo.toString("UTF-8");
        } catch (Throwable t) {
            AgentLog.w(TAG, "请求失败 " + pathAndQuery + ": " + t);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    public String prompt(String agent) {
        try {
            String body = get("/prompt?agent=" + URLEncoder.encode(
                    agent == null ? "agent_main" : agent, "UTF-8"));
            if (body == null || body.isEmpty()) return null;
            JSONObject o = new JSONObject(body);
            String text = o.optString("text", "");
            if (text.isEmpty()) return null;
            AgentLog.i(TAG, "prompt v" + o.optInt("version", -1)
                    + " audience=" + o.optString("audience", "?")
                    + " hash=" + o.optString("hash", "").substring(0,
                            Math.min(8, o.optString("hash", "").length())));
            return text;
        } catch (Throwable t) {
            AgentLog.w(TAG, "解析 prompt 失败: " + t);
            return null;
        }
    }

    /** 云端 API 文档（宿主业务命令 apidoc 用）。 */
    public String apiDoc() {
        try {
            String body = get("/apidoc");
            if (body == null || body.isEmpty()) return null;
            JSONObject o = new JSONObject(body);
            String text = o.optString("text", "");
            return text.isEmpty() ? null : text;
        } catch (Throwable t) {
            AgentLog.w(TAG, "解析 /apidoc 失败: " + t);
            return null;
        }
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    public JSONObject kb(String kind) {
        try {
            String body = get("/kb?kind=" + enc(kind));
            if (body == null || body.isEmpty()) return null;
            return new JSONObject(body);
        } catch (Throwable t) {
            AgentLog.w(TAG, "解析 /kb 失败: " + t);
            return null;
        }
    }


    public JSONArray kbSearch(String q, String kind, int limit) {
        try {
            String body = get("/kb/search?q=" + enc(q) + "&kind=" + enc(kind)
                    + "&limit=" + Math.max(1, limit));
            if (body == null || body.isEmpty()) return null;
            JSONObject o = new JSONObject(body);
            JSONArray arr = o.optJSONArray("items");
            return arr == null ? new JSONArray() : arr;
        } catch (Throwable t) {
            AgentLog.w(TAG, "解析 /kb/search 失败: " + t);
            return null;
        }
    }

    /** 租约上下文知识库检索：POST /rental/kb/search（X-Rental-Grant，计费记承租方）。
     *  返回命中 items 的 JSON 字符串；失败返回 "ERR ..." 或 null。 */
    public String kbSearchRental(String q, String kind, int limit, String grant) {
        HttpURLConnection c = null;
        try {
            JSONObject b = new JSONObject();
            b.put("q", q == null ? "" : q);
            if (kind != null && !kind.isEmpty()) b.put("kind", kind);
            b.put("limit", Math.max(1, limit));
            c = PinnedHttps.open(new URL(mBase + "/rental/kb/search"));
            c.setRequestMethod("POST");
            c.setConnectTimeout(2000);
            c.setReadTimeout(8000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("X-Rental-Grant", grant == null ? "" : grant);
            byte[] data = b.toString().getBytes("UTF-8");
            c.setFixedLengthStreamingMode(data.length);
            java.io.OutputStream os = c.getOutputStream();
            try {
                os.write(data);
            } finally {
                os.close();
            }
            int code = c.getResponseCode();
            if (code == 402) return "ERR 积分不足，无法检索知识库";
            if (code == 401 || code == 403) return "ERR 租约鉴权失败（kbsearch）";
            if (code < 200 || code >= 300) {
                AgentLog.w(TAG, "HTTP " + code + " /rental/kb/search");
                return null;
            }
            InputStream in = c.getInputStream();
            if (in == null) return null;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            JSONObject o = new JSONObject(bo.toString("UTF-8"));
            JSONArray arr = o.optJSONArray("items");
            return (arr == null ? new JSONArray() : arr).toString();
        } catch (Throwable t) {
            AgentLog.w(TAG, "租约 /rental/kb/search 失败: " + t);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

}

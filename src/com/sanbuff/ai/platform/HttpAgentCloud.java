package com.sanbuff.ai.platform;

import com.sanbuff.ai.agent.AgentCloud;
import com.sanbuff.ai.agent.AgentLog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.HashSet;
import java.util.Set;

/** 云端能力：系统提示词 + 技能授权（GET /prompt、/iam/skills）。
 *  复用 files/agent_source.json 的 baseUrl/token；只留内存，不落盘。 */
public final class HttpAgentCloud implements AgentCloud {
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

    @Override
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

    @Override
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

    @Override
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

    @Override
    public JSONObject kbItem(String kind, String name) {
        try {
            String body = get("/kb/item?kind=" + enc(kind) + "&name=" + enc(name));
            if (body == null || body.isEmpty()) return null;
            return new JSONObject(body);
        } catch (Throwable t) {
            AgentLog.w(TAG, "解析 /kb/item 失败: " + t);
            return null;
        }
    }

    @Override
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

    @Override
    public Set<String> allowedSkills(String uid) {
        try {
            String body = get("/iam/skills?uid=" + URLEncoder.encode(
                    uid == null ? "default" : uid, "UTF-8"));
            if (body == null || body.isEmpty()) return null;
            JSONObject o = new JSONObject(body);
            if (o.optBoolean("all", false)) {
                /* admin：服务端声明不限制 ⇒ 返回可缓存的放行集合 */
                AgentLog.i(TAG, "allowedSkills role=" + o.optString("role", "?")
                        + " all=true（不限制）");
                return AgentCloud.UNRESTRICTED;
            }
            JSONArray arr = o.optJSONArray("skills");
            if (arr == null) return null;
            Set<String> set = new HashSet<String>();
            for (int i = 0; i < arr.length(); i++) set.add(arr.optString(i));
            AgentLog.i(TAG, "allowedSkills role=" + o.optString("role", "?")
                    + " n=" + set.size());
            return set;
        } catch (Throwable t) {
            AgentLog.w(TAG, "解析 /iam/skills 失败: " + t);
            return null;
        }
    }
}

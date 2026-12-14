package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicInteger;

/** MCP over Streamable HTTP（骨架：JSON 响应 + SSE data 行）。 */
public final class McpHttpClient implements McpClient {
    private final String mName;
    private final String mUrl;
    private final String mToken;
    private final String mAllow;          // 逗号分隔工具白名单；空=全部
    private final AtomicInteger mIds = new AtomicInteger();
    private final AtomicInteger mInflight = new AtomicInteger();
    private volatile String mSessionId;
    private volatile boolean mReady;
    private volatile String mTools = "[]";

    public McpHttpClient(String name, String url, String token, String allow) {
        mName = name;
        mUrl = url;
        mToken = token == null ? "" : token;
        mAllow = allow == null ? "" : allow;
    }

    @Override public String name() { return mName; }
    @Override public boolean ready() { return mReady; }
    @Override public String tools() { return mTools; }

    @Override
    public synchronized boolean start() {
        if (mReady) return true;
        try {
            JSONObject init = new JSONObject();
            init.put("protocolVersion", "2024-11-05");
            init.put("capabilities", new JSONObject());
            JSONObject ci = new JSONObject();
            ci.put("name", "vdesk-agent");
            ci.put("version", "1");
            init.put("clientInfo", ci);
            rpc("initialize", init, false);
            rpc("notifications/initialized", null, true);
            JSONObject res = rpc("tools/list", new JSONObject(), false);
            JSONObject result = res.optJSONObject("result");
            JSONArray tools = result == null ? null : result.optJSONArray("tools");
            mTools = tools == null ? "[]" : tools.toString();
            mReady = true;
            return true;
        } catch (Throwable t) {
            AgentLog.e("Mcp", mName + " start: " + t);
            return false;
        }
    }

    @Override
    public String call(String tool, String argsJson, long timeoutMs) {
        if (!mReady && !start()) return "ERR mcp not ready";
        if (!allowed(tool)) return "ERR mcp tool not allowed: " + tool;
        try {
            JSONObject params = new JSONObject();
            params.put("name", tool);
            params.put("arguments", argsJson == null || argsJson.isEmpty()
                    ? new JSONObject() : new JSONObject(argsJson));
            JSONObject res = rpc("tools/call", params, false);
            if (res.has("error")) return "ERR mcp: " + res.opt("error");
            JSONObject result = res.optJSONObject("result");
            if (result == null) return "ERR mcp empty result";
            boolean isErr = result.optBoolean("isError", false);
            String text = contentText(result);
            if (isErr) return "ERR mcp: " + text;
            return text;
        } catch (Throwable t) {
            return "ERR mcp call: " + t;
        }
    }

    @Override
    public void cancelInFlight() {
        int id = mInflight.get();
        if (id <= 0) return;
        try {
            JSONObject p = new JSONObject();
            p.put("requestId", id);
            p.put("reason", "user cancelled");
            notifyOnly("notifications/cancelled", p);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void close() {
        mReady = false;
    }

    private void notifyOnly(String method, JSONObject params) {
        try {
            JSONObject req = new JSONObject();
            req.put("jsonrpc", "2.0");
            req.put("method", method);
            req.put("params", params);
            HttpURLConnection c = (HttpURLConnection) new URL(mUrl).openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(2000);
            c.setReadTimeout(2000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            if (!mToken.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + mToken);
            if (mSessionId != null) c.setRequestProperty("Mcp-Session-Id", mSessionId);
            byte[] b = req.toString().getBytes("UTF-8");
            c.setFixedLengthStreamingMode(b.length);
            OutputStream o = c.getOutputStream();
            o.write(b);
            o.close();
            c.getResponseCode();
            c.disconnect();
        } catch (Throwable ignored) {
        }
    }

    private boolean allowed(String tool) {
        if (mAllow.isEmpty()) return true;
        String[] a = mAllow.split(",");
        for (int i = 0; i < a.length; i++) if (a[i].trim().equals(tool)) return true;
        return false;
    }

    private static String contentText(JSONObject result) {
        JSONArray content = result.optJSONArray("content");
        if (content == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < content.length(); i++) {
            JSONObject c = content.optJSONObject(i);
            if (c == null) continue;
            String t = c.optString("text", "");
            if (!t.isEmpty()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(t);
            }
        }
        return sb.toString();
    }

    private JSONObject rpc(String method, JSONObject params, boolean notify) throws Exception {
        JSONObject req = new JSONObject();
        req.put("jsonrpc", "2.0");
        int rid = 0;
        if (!notify) {
            rid = mIds.incrementAndGet();
            req.put("id", rid);
            mInflight.set(rid);
        }
        req.put("method", method);
        if (params != null) req.put("params", params);

        HttpURLConnection c = (HttpURLConnection) new URL(mUrl).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(5000);
        c.setReadTimeout(60000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "application/json, text/event-stream");
        if (!mToken.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + mToken);
        if (mSessionId != null) c.setRequestProperty("Mcp-Session-Id", mSessionId);
        byte[] b = req.toString().getBytes("UTF-8");
        c.setFixedLengthStreamingMode(b.length);
        OutputStream out = c.getOutputStream();
        out.write(b);
        out.close();

        String sid = c.getHeaderField("Mcp-Session-Id");
        if (sid != null && !sid.isEmpty()) mSessionId = sid;
        int code = c.getResponseCode();
        String body = read(c, code >= 400 ? c.getErrorStream() : c.getInputStream());
        if (!notify) mInflight.compareAndSet(rid, 0);
        if (notify) return new JSONObject();
        if (code < 200 || code >= 300) throw new RuntimeException("http " + code + ": " + body);
        String json = body;
        String ct = c.getContentType();
        if (ct != null && ct.contains("text/event-stream")) {
            String last = null;
            String[] lines = body.split("\\r?\\n");
            for (int i = 0; i < lines.length; i++) {
                String ln = lines[i].trim();
                if (ln.startsWith("data:")) last = ln.substring(5).trim();
            }
            if (last != null) json = last;
        }
        return new JSONObject(json);
    }

    private static String read(HttpURLConnection c, InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return bo.toString("UTF-8");
    }
}

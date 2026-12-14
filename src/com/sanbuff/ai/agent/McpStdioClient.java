package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** MCP over stdio（云端 sidecar；Android 上通常不可用）。 */
public final class McpStdioClient implements McpClient {
    private final String mName;
    private final String[] mCommand;
    private final Map<String, String> mEnv;
    private final String mAllow;
    private final AtomicInteger mIds = new AtomicInteger();
    private final AtomicInteger mInflight = new AtomicInteger();
    private final ConcurrentHashMap<Integer, Pending> mPending =
            new ConcurrentHashMap<Integer, Pending>();
    private Process mProc;
    private BufferedWriter mOut;
    private volatile boolean mReady;
    private volatile String mTools = "[]";

    public McpStdioClient(String name, String[] command, Map<String, String> env, String allow) {
        mName = name;
        mCommand = command;
        mEnv = env;
        mAllow = allow == null ? "" : allow;
    }

    @Override public String name() { return mName; }
    @Override public boolean ready() { return mReady; }
    @Override public String tools() { return mTools; }

    @Override
    public synchronized boolean start() {
        if (mReady) return true;
        try {
            ProcessBuilder pb = new ProcessBuilder(mCommand);
            if (mEnv != null) pb.environment().putAll(mEnv);
            pb.redirectErrorStream(false);
            mProc = pb.start();
            mOut = new BufferedWriter(new OutputStreamWriter(mProc.getOutputStream(), "UTF-8"));
            Thread t = new Thread(new Reader(this), "mcp-" + mName);
            t.setDaemon(true);
            t.start();

            JSONObject init = new JSONObject();
            init.put("protocolVersion", "2024-11-05");
            init.put("capabilities", new JSONObject());
            JSONObject ci = new JSONObject();
            ci.put("name", "vdesk-agent");
            ci.put("version", "1");
            init.put("clientInfo", ci);
            rpc("initialize", init, false, 10000);
            rpc("notifications/initialized", null, true, 0);
            JSONObject res = rpc("tools/list", new JSONObject(), false, 10000);
            JSONObject result = res.optJSONObject("result");
            JSONArray tools = result == null ? null : result.optJSONArray("tools");
            mTools = tools == null ? "[]" : tools.toString();
            mReady = true;
            return true;
        } catch (Throwable t) {
            AgentLog.e("Mcp", mName + " stdio start: " + t);
            close();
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
            JSONObject res = rpc("tools/call", params, false,
                    timeoutMs <= 0 ? 60000 : timeoutMs);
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
            JSONObject req = new JSONObject();
            req.put("jsonrpc", "2.0");
            req.put("method", "notifications/cancelled");
            JSONObject p = new JSONObject();
            p.put("requestId", id);
            p.put("reason", "user cancelled");
            req.put("params", p);
            synchronized (this) {
                mOut.write(req.toString());
                mOut.write("\n");
                mOut.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public synchronized void close() {
        mReady = false;
        try { if (mOut != null) mOut.close(); } catch (Throwable ignored) { }
        try { if (mProc != null) mProc.destroy(); } catch (Throwable ignored) { }
        mProc = null;
        mOut = null;
    }

    private boolean allowed(String tool) {
        if (mAllow.isEmpty()) return true;
        String[] a = mAllow.split(",");
        for (int i = 0; i < a.length; i++) if (a[i].trim().equals(tool)) return true;
        return false;
    }

    private JSONObject rpc(String method, JSONObject params, boolean notify, long timeoutMs)
            throws Exception {
        JSONObject req = new JSONObject();
        req.put("jsonrpc", "2.0");
        int id = 0;
        Pending p = null;
        if (!notify) {
            id = mIds.incrementAndGet();
            req.put("id", id);
            mInflight.set(id);
        }
        req.put("method", method);
        if (params != null) req.put("params", params);
        if (!notify) {
            p = new Pending();
            mPending.put(Integer.valueOf(id), p);
        }
        synchronized (this) {
            mOut.write(req.toString());
            mOut.write("\n");
            mOut.flush();
        }
        if (notify) return new JSONObject();
        if (!p.latch.await(timeoutMs <= 0 ? 60000 : timeoutMs, TimeUnit.MILLISECONDS)) {
            mPending.remove(Integer.valueOf(id));
            throw new RuntimeException("mcp timeout: " + method);
        }
        mPending.remove(Integer.valueOf(id));
        mInflight.compareAndSet(id, 0);
        return p.result;
    }

    private static final class Pending {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile JSONObject result;
    }

    private static final class Reader implements Runnable {
        private final McpStdioClient client;

        Reader(McpStdioClient client) {
            this.client = client;
        }

        @Override
        public void run() {
            try {
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(client.mProc.getInputStream(), "UTF-8"));
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.trim().isEmpty()) continue;
                    JSONObject o;
                    try {
                        o = new JSONObject(line);
                    } catch (Throwable t) {
                        continue;
                    }
                    if (!o.has("id")) continue;
                    int id = o.optInt("id", -1);
                    Pending p = client.mPending.get(Integer.valueOf(id));
                    if (p != null) {
                        p.result = o;
                        p.latch.countDown();
                    }
                }
            } catch (Throwable t) {
                // 进程结束/管道关闭
            }
        }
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
}

package com.vdesk;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** 设备绑定/心跳：POST /pair/bind、/pair/heartbeat（地址取 agent_source.json 的 baseUrl）。 */
public final class PairClient {
    public static final class Result {
        public String uid = "";
        public String secret = "";
        public String error = "";

        public boolean ok() {
            return error.isEmpty() && !secret.isEmpty();
        }
    }

    private PairClient() {}

    public static Result bind(Context c, String code, String deviceId, String name,
                              org.json.JSONArray apps) {
        try {
            JSONObject body = new JSONObject();
            body.put("code", code);
            body.put("device_id", deviceId);
            body.put("name", name);
            if (apps != null) body.put("apps", apps);
            JSONObject o = post(c, "/pair/bind", body);
            Result r = new Result();
            if (o.has("error")) {
                r.error = o.optString("error");
                return r;
            }
            r.uid = o.optString("uid", "");
            r.secret = o.optString("secret", "");
            if (r.secret.isEmpty()) r.error = "云端未返回 secret";
            return r;
        } catch (Throwable t) {
            Result r = new Result();
            r.error = "绑定失败: " + t;
            return r;
        }
    }

    public static boolean heartbeat(Context c, String deviceId, String secret,
                                    String name, org.json.JSONArray apps) {
        try {
            JSONObject body = new JSONObject();
            body.put("device_id", deviceId);
            body.put("secret", secret);
            if (name != null) body.put("name", name);
            if (apps != null) body.put("apps", apps);
            JSONObject o = post(c, "/pair/heartbeat", body);
            return o.optBoolean("ok", false);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 拉 TURN 临时凭据；失败返回空列表。 */
    public static java.util.List<com.sanbuff.rtc.WebRtcPublisher.Ice> turn(Context c, String token) {
        java.util.List<com.sanbuff.rtc.WebRtcPublisher.Ice> out =
                new java.util.ArrayList<com.sanbuff.rtc.WebRtcPublisher.Ice>();
        try {
            String base = AuthStore.sourceBase(c);
            if (base.isEmpty()) return out;
            if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            HttpURLConnection conn = com.sanbuff.ai.platform.PinnedHttps.open(new URL(base + "/turn"));
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(5000);
            if (token != null && !token.isEmpty()) conn.setRequestProperty("X-Agent-Token", token);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return out;
            JSONObject o = new JSONObject(readAll(conn.getInputStream()));
            org.json.JSONArray urls = o.optJSONArray("urls");
            String user = o.optString("username", "");
            String cred = o.optString("credential", "");
            for (int i = 0; urls != null && i < urls.length(); i++) {
                String u = urls.optString(i, "");
                if (!u.isEmpty()) out.add(new com.sanbuff.rtc.WebRtcPublisher.Ice(u, user, cred));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static JSONObject deviceGet(Context c, String path, String deviceId, String secret)
            throws Exception {
        return deviceReq(c, path, deviceId, secret, null);
    }

    public static JSONObject devicePost(Context c, String path, String deviceId, String secret,
                                        JSONObject body) throws Exception {
        return deviceReq(c, path, deviceId, secret, body);
    }

    private static JSONObject deviceReq(Context c, String path, String deviceId, String secret,
                                        JSONObject body) throws Exception {
        String base = AuthStore.sourceBase(c);
        if (base.isEmpty()) throw new IllegalStateException("未配置云端地址");
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        HttpURLConnection conn = null;
        try {
            conn = com.sanbuff.ai.platform.PinnedHttps.open(new URL(base + path));
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("X-Device-Id", deviceId);
            conn.setRequestProperty("X-Device-Secret", secret);
            if (body != null) {
                byte[] data = body.toString().getBytes("UTF-8");
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(data.length);
                OutputStream out = conn.getOutputStream();
                try {
                    out.write(data);
                } finally {
                    out.close();
                }
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            String text = readAll(in);
            JSONObject o = text.isEmpty() ? new JSONObject() : new JSONObject(text);
            if (code < 200 || code >= 300) {
                throw new IllegalStateException(o.optString("error", "HTTP " + code));
            }
            return o;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static JSONObject post(Context c, String path, JSONObject body) throws Exception {
        String base = AuthStore.sourceBase(c);
        if (base.isEmpty()) throw new IllegalStateException("未配置云端地址");
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        HttpURLConnection conn = null;
        try {
            byte[] data = body.toString().getBytes("UTF-8");
            conn = com.sanbuff.ai.platform.PinnedHttps.open(new URL(base + path));
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(8000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setFixedLengthStreamingMode(data.length);
            OutputStream out = conn.getOutputStream();
            try {
                out.write(data);
            } finally {
                out.close();
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            String text = readAll(in);
            return text.isEmpty() ? new JSONObject() : new JSONObject(text);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        } finally {
            in.close();
        }
    }
}

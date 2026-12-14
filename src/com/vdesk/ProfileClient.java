package com.vdesk;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** 身份资料（GET/POST /profile）；地址与 token 取登录态/agent_source.json。 */
public final class ProfileClient {
    public static final class Result {
        public boolean ok;
        public String error = "";
        public JSONObject data = new JSONObject();
    }

    public static Result load(Context c) {
        return request(c, "GET", "/profile", null);
    }

    public static Result save(Context c, String nickname, String contactType,
                              String contactValue, String bio, String avatar) {
        try {
            JSONObject b = new JSONObject();
            b.put("nickname", nickname == null ? "" : nickname);
            b.put("contact_type", contactType == null ? "" : contactType);
            b.put("contact_value", contactValue == null ? "" : contactValue);
            b.put("bio", bio == null ? "" : bio);
            b.put("avatar", avatar == null ? "" : avatar);
            return request(c, "POST", "/profile", b);
        } catch (Throwable t) {
            return fail("请求构造失败: " + t);
        }
    }

    private static Result request(Context c, String method, String path,
                                  JSONObject body) {
        String base = AuthStore.sourceBase(c);
        String token = AuthStore.token(c);
        if (token.isEmpty()) token = AuthStore.sourceToken(c);
        if (base.isEmpty()) return fail("未配置云端地址（files/agent_source.json）");
        if (token.isEmpty()) return fail("未登录");
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        HttpURLConnection conn = null;
        try {
            conn = com.sanbuff.ai.platform.PinnedHttps.open(new URL(base + path));
            conn.setRequestMethod(method);
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("X-Agent-Token", token);
            if (body != null) {
                byte[] data = body.toString().getBytes("UTF-8");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type",
                        "application/json; charset=utf-8");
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
            Result r = new Result();
            if (code < 200 || code >= 300) {
                String msg = o.optString("error", "");
                r.error = msg.isEmpty() ? "HTTP " + code : msg;
                return r;
            }
            r.ok = true;
            r.data = o;
            return r;
        } catch (Throwable t) {
            return fail("网络请求失败: " + t);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static Result fail(String msg) {
        Result r = new Result();
        r.error = msg;
        return r;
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

    private ProfileClient() {
    }
}

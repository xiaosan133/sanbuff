package com.vdesk;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** 云端登录/注册（POST /auth/login、/auth/register）。地址取 files/agent_source.json 的 baseUrl。 */
public final class AuthClient {
    public static final class Result {
        public String uid = "";
        public String token = "";
        public String role = "";
        public String pairCode = "";
        public String error = "";

        public boolean ok() {
            return error.isEmpty() && !token.isEmpty();
        }
    }

    private AuthClient() {}

    public static Result login(Context c, String uid, String password) {
        try {
            JSONObject body = new JSONObject();
            body.put("uid", uid);
            body.put("password", password);
            return post(c, "/auth/login", body);
        } catch (Throwable t) {
            return fail("请求构造失败: " + t);
        }
    }

    public static Result register(Context c, String uid, String password, String invite) {
        try {
            JSONObject body = new JSONObject();
            body.put("uid", uid);
            body.put("password", password);
            body.put("invite", invite);
            return post(c, "/auth/register", body);
        } catch (Throwable t) {
            return fail("请求构造失败: " + t);
        }
    }

    private static Result post(Context c, String path, JSONObject body) {
        String base = AuthStore.sourceBase(c);
        if (base.isEmpty()) return fail("未配置云端地址（files/agent_source.json）");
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
            JSONObject o = text.isEmpty() ? new JSONObject() : new JSONObject(text);
            if (code < 200 || code >= 300) {
                String msg = o.optString("error", "");
                return fail(msg.isEmpty() ? "HTTP " + code : msg);
            }
            Result r = new Result();
            r.uid = o.optString("uid", "");
            r.token = o.optString("token", "");
            r.role = o.optString("role", "");
            r.pairCode = o.optString("pair_code", "");
            if (r.token.isEmpty()) return fail("云端未返回 token");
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
}

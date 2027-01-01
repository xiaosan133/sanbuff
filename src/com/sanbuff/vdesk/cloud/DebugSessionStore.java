package com.sanbuff.vdesk.cloud;

import android.content.Context;
import android.util.Log;

import com.sanbuff.sdk.ai.agent.AgentAuth;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;


/**
 * 远程调试授权会话：用户在手机输入 6 位口令 → 云端校验全局唯一性并返回 sid/expiry。
 * 口令归属账号（可重复使用/更换）；本地只保存云端下发的会话，云端不可达即失败。
 */
public final class DebugSessionStore {
    private static final int SESSION_V = 2;
    private static final String TAG = "DebugSession";
    private static final String DIR = "diag";
    private static final String FILE = "session.json";

    private DebugSessionStore() {
    }

    private static File file(Context c) {
        return new File(new File(c.getFilesDir(), DIR), FILE);
    }

    private static boolean valid(JSONObject o, long now) {
        if (o == null || o.optInt("v", 0) != SESSION_V) return false;
        if (o.optString("sid", "").isEmpty()) return false;
        long exp = o.optLong("expires", 0);
        return exp == 0 || exp > now;
    }

    public static synchronized boolean active(Context c) {
        return valid(read(c), System.currentTimeMillis() / 1000L);
    }

    public static synchronized String sid(Context c) {
        JSONObject o = read(c);
        return valid(o, System.currentTimeMillis() / 1000L)
                ? o.optString("sid", "") : "";
    }

    /** 会话设定的截止时间（epoch 秒）；0 = 不限时（直到连接断开/手动停止）。 */
    public static synchronized long expiresAt(Context c) {
        JSONObject o = read(c);
        if (o == null || o.optInt("v", 0) != SESSION_V) return 0;
        return o.optLong("expires", 0);
    }

    /** 设定了时长且已到点（用于浮窗 tick 自动中断连接）。 */
    public static synchronized boolean expired(Context c) {
        JSONObject o = read(c);
        if (o == null || o.optInt("v", 0) != SESSION_V) return false;
        if (o.optString("sid", "").isEmpty()) return false;
        long exp = o.optLong("expires", 0);
        return exp > 0 && exp <= System.currentTimeMillis() / 1000L;
    }

    public static synchronized long remainingSec(Context c) {
        JSONObject o = read(c);
        if (o == null) return 0;
        long exp = o.optLong("expires", 0);
        if (exp <= 0) return 0;
        long left = exp - System.currentTimeMillis() / 1000L;
        return left > 0 ? left : 0;
    }

    /** 输入 6 位调试口令 → 云端校验占用/认领 → 保存 sid。失败即拒绝，不做本地放行。 */
    public static synchronized String start(Context c, String passcode) {
        return start(c, passcode, 0);
    }

    /** minutes<=0 表示不限时（连接保持即可一直调试）；>0 时到点自动中断连接。 */
    public static synchronized String start(Context c, String passcode, int minutes) {
        String pw = passcode == null ? "" : passcode.trim().toUpperCase(java.util.Locale.ROOT);
        if (!validPasscode(pw)) return "口令需 6 位（字母或数字）";
        String device = PcPairStore.deviceId(c);
        if (device.isEmpty()) return "缺少设备标识（pc_pair.json）";
        String base = AuthStore.sourceBase(c);
        if (base.isEmpty()) return "未配置云端地址（files/agent_source.json）";
        try {
            JSONObject body = new JSONObject();
            body.put("device_id", device);
            body.put("passcode", pw);
            body.put("uid", AuthStore.uid(c));
            body.put("minutes", Math.max(0, minutes));
            JSONObject o = postJson(base, "/debug/start", body);
            String sid = o.optString("sid", "");
            if (sid.isEmpty()) return "云端未返回有效调试会话";
            long expires = o.optLong("expires_at", 0);
            long now = System.currentTimeMillis() / 1000L;
            JSONObject s = new JSONObject();
            s.put("v", SESSION_V);
            s.put("sid", sid);
            s.put("device_id", device);
            s.put("uid", o.optString("uid", ""));
            s.put("issuer", o.optString("issuer", ""));
            s.put("started", now);
            s.put("expires", expires);
            write(c, s);
            /* 子进程在 JNI_OnLoad 读它，会话有效时自动早装 crashcap；不限时写远期时间。 */
            writeCrashMarker(c, expires > 0 ? expires : 4102444800L);
            Log.i(TAG, "debug session started sid=" + sid + " min=" + minutes
                    + " expires=" + expires);
            return null;
        } catch (Throwable t) {
            String m = t.getMessage();
            return "开启失败: " + (m == null ? t.toString() : m);
        }
    }

    private static boolean validPasscode(String s) {
        if (s == null || s.length() != 6) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            boolean ok = (ch >= '0' && ch <= '9') || (ch >= 'A' && ch <= 'Z');
            if (!ok) return false;
        }
        return true;
    }

    /** 本地立即失效，并尽力通知云端释放调试会话（失败到期自动释放）。 */
    public static synchronized void revoke(Context c) {
        final JSONObject o = read(c);
        clearCrashMarker(c);
        try {
            File f = file(c);
            if (f.exists()) f.delete();
            Log.i(TAG, "debug session revoked");
        } catch (Throwable ignored) {
        }
        if (o == null || o.optInt("v", 0) != SESSION_V) return;
        final String base = AuthStore.sourceBase(c);
        final String device = o.optString("device_id", "");
        final String sid = o.optString("sid", "");
        if (base.isEmpty() || device.isEmpty() || sid.isEmpty()) return;
        new Thread(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("device_id", device);
                body.put("sid", sid);
                postJson(base, "/debug/stop", body);
            } catch (Throwable t) {
                Log.w(TAG, "云端释放调试会话失败（到期自动释放）: " + t);
            }
        }, "debug-stop").start();
    }

    private static File crashMarker(Context c) {
        return new File(new File(c.getFilesDir(), DIR), "crashcap.until");
    }

    private static void writeCrashMarker(Context c, long expires) {
        try {
            File f = crashMarker(c);
            File dir = f.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            FileOutputStream out = new FileOutputStream(f);
            try {
                out.write(Long.toString(expires).getBytes("UTF-8"));
            } finally {
                out.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void clearCrashMarker(Context c) {
        try {
            File f = crashMarker(c);
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {
        }
    }

    private static JSONObject postJson(String base, String path, JSONObject body)
            throws Exception {
        String b = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        byte[] data = body.toString().getBytes("UTF-8");
        HttpURLConnection conn = PinnedHttps.open(new URL(b + path));
        try {
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(8000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setFixedLengthStreamingMode(data.length);
            OutputStream out = conn.getOutputStream();
            try { out.write(data); } finally { out.close(); }
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            String text = readAll(in);
            JSONObject o = text.isEmpty() ? new JSONObject() : new JSONObject(text);
            if (code < 200 || code >= 300) {
                String msg = o.optString("error", "");
                throw new IllegalStateException(msg.isEmpty() ? ("HTTP " + code) : msg);
            }
            return o;
        } finally {
            conn.disconnect();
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

    private static String readText(File f) {
        try {
            if (!f.isFile()) return "";
            byte[] b = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            in.close();
            return new String(b, 0, n, "UTF-8").trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static JSONObject read(Context c) {
        try {
            File f = file(c);
            if (!f.exists()) return null;
            byte[] b = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            in.close();
            return new JSONObject(new String(b, 0, n, "UTF-8"));
        } catch (Throwable t) {
            return null;
        }
    }

    private static void write(Context c, JSONObject o) throws Exception {
        File dir = new File(c.getFilesDir(), DIR);
        if (!dir.exists()) dir.mkdirs();
        FileOutputStream out = new FileOutputStream(file(c));
        try {
            out.write(o.toString().getBytes("UTF-8"));
        } finally {
            out.close();
        }
    }

    /** 安装到 AgentAuth：调试会话状态查询。 */
    public static final class Access {
        private final Context mCtx;

        public Access(Context c) {
            mCtx = c.getApplicationContext();
        }

        public boolean active() {
            return DebugSessionStore.active(mCtx);
        }

        public String sid() {
            return DebugSessionStore.sid(mCtx);
        }
    }

    /** 安装到 AgentAuth：审计 JSONL（files/diag/audit.log）。 */
    public static final class Audit {
        private final Context mCtx;

        public Audit(Context c) {
            mCtx = c.getApplicationContext();
        }

        public void audit(String json) {
            try {
                File dir = new File(mCtx.getFilesDir(), DIR);
                if (!dir.exists()) dir.mkdirs();
                FileOutputStream out = new FileOutputStream(new File(dir, "audit.log"), true);
                try {
                    out.write(json.getBytes("UTF-8"));
                    out.write('\n');
                } finally {
                    out.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }
}

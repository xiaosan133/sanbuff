package com.sanbuff.vdesk.cloud;

import com.sanbuff.vdesk.VDeskApp;

import android.content.Context;
import android.util.Log;

import com.sanbuff.vdesk.diagnostic.DiagMqtt;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** 云端 Agent（agent2）客户端：设备通道凭据签发 + 任务创建/轮询/取消（账号 token 鉴权）。 */
public final class CloudAgentClient {
    private static final String TAG = "CloudAgent";

    public static final class Res {
        public boolean ok;
        public String error = "";
        public JSONObject data;

        static Res fail(String msg) {
            Res r = new Res();
            r.error = msg == null || msg.isEmpty() ? "未知错误" : msg;
            return r;
        }

        static Res good(JSONObject d) {
            Res r = new Res();
            r.ok = true;
            r.data = d == null ? new JSONObject() : d;
            return r;
        }
    }

    private CloudAgentClient() {
    }

    public static File mqttFile(Context c) {
        return new File(new File(c.getFilesDir(), "diag"), "mqtt.json");
    }

    public static String localDeviceId(Context c) {
        return DiagMqtt.deviceId(c);
    }

    /** mqtt.json 已按当前账号/设备配置（不保证已连接）。 */
    public static boolean channelConfigured(Context c) {
        try {
            File f = mqttFile(c);
            if (!f.isFile() || f.length() == 0) return false;
            JSONObject o = new JSONObject(readFile(f));
            if (!o.optBoolean("enabled", false)) return false;
            String tenant = AuthStore.uid(c);
            return !tenant.isEmpty() && tenant.equals(o.optString("tenant", ""))
                    && localDeviceId(c).equals(o.optString("device", ""));
        } catch (Throwable t) {
            return false;
        }
    }

    /** 向云端申请/刷新本设备 MQTT 凭据 → 写 mqtt.json → 重连云端通道并等待在线。后台线程调用。 */
    public static Res enable(Context c) {
        String token = AuthStore.token(c);
        if (token.isEmpty()) return Res.fail("未登录账号");
        try {
            JSONObject body = new JSONObject();
            body.put("device_id", localDeviceId(c));
            Res r = request(c, token, "POST", "/cloudagent/device", body);
            if (!r.ok) return r;
            JSONObject o = r.data;
            String url = o.optString("url", "").trim();
            String tenant = o.optString("tenant", "").trim();
            String device = o.optString("device", "").trim();
            String username = o.optString("username", "").trim();
            String password = o.optString("password", "");
            if (url.isEmpty() || tenant.isEmpty() || device.isEmpty()
                    || username.isEmpty() || password.isEmpty()) {
                return Res.fail("云端返回的通道凭据不完整");
            }
            writeMqttConfig(c, url, tenant, device, username, password,
                    o.optJSONArray("delegate"));
            DiagMqtt.reload(c);
            VDeskApp.applyCloudDelegates();
            CloudLinkService.refresh(c);
            long deadline = System.currentTimeMillis() + 8000;
            while (System.currentTimeMillis() < deadline && !DiagMqtt.isConnected()) {
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    break;
                }
            }
            if (!DiagMqtt.isConnected()) return Res.fail("云端通道连接超时（请检查网络后重试）");
            return Res.good(o);
        } catch (Throwable t) {
            Log.w(TAG, "enable: " + t);
            return Res.fail("开启云端 Agent 失败: " + t);
        }
    }

    /** 确保云端通道在线：已配置且在线直接返回，否则重新签发并连接。后台线程调用。 */
    public static Res ensureChannel(Context c) {
        if (channelConfigured(c) && DiagMqtt.isConnected()) return Res.good(new JSONObject());
        return enable(c);
    }

    /** 云端文本补全（标题/摘要）。后台线程调用。 */
    public static Res completeText(Context c, String system, String user, int maxTokens) {
        String token = AuthStore.token(c);
        if (token.isEmpty()) return Res.fail("未登录账号");
        try {
            JSONObject body = new JSONObject();
            body.put("system", system == null ? "" : system);
            body.put("user", user == null ? "" : user);
            body.put("max_tokens", Math.max(1, maxTokens));
            return request(c, token, "POST", "/cloudagent/text", body);
        } catch (Throwable t) {
            return Res.fail("云端文本请求失败: " + t);
        }
    }

    private static void writeMqttConfig(Context c, String url, String tenant,
                                        String device, String username, String password,
                                        JSONArray delegate) throws Exception {
        JSONObject o = new JSONObject();
        o.put("enabled", true);
        o.put("url", url);
        o.put("tenant", tenant);
        o.put("device", device);
        o.put("username", username);
        o.put("password", password);
        o.put("delegate", delegate == null ? new JSONArray() : delegate);
        File f = mqttFile(c);
        File dir = f.getParentFile();
        if (dir != null && !dir.exists()) dir.mkdirs();
        File tmp = new File(f.getAbsolutePath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(o.toString().getBytes("UTF-8"));
        } finally {
            out.close();
        }
        if (!tmp.renameTo(f)) {
            if (f.exists() && !f.delete()) throw new IOException("写 mqtt.json 失败");
            if (!tmp.renameTo(f)) throw new IOException("写 mqtt.json 失败");
        }
    }

    private static Res request(Context c, String token, String method, String path,
                               JSONObject body) {
        String base = AuthStore.sourceBase(c);
        if (base.isEmpty()) return Res.fail("未配置云端地址（files/agent_source.json）");
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        HttpURLConnection conn = null;
        try {
            conn = PinnedHttps.open(new URL(base + path));
            conn.setRequestMethod(method);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("X-Agent-Token", token);
            if (body != null) {
                byte[] data = body.toString().getBytes("UTF-8");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(data.length);
                OutputStream os = conn.getOutputStream();
                try {
                    os.write(data);
                } finally {
                    os.close();
                }
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            String text = readAll(in);
            JSONObject o = null;
            try {
                o = text.isEmpty() ? new JSONObject() : new JSONObject(text);
            } catch (Throwable ignored) {
            }
            if (code < 200 || code >= 300) {
                String msg = "";
                if (o != null) msg = o.optString("error", o.optString("detail", ""));
                if (msg.isEmpty()) msg = "HTTP " + code;
                return Res.fail(msg);
            }
            return Res.good(o == null ? new JSONObject() : o);
        } catch (Throwable t) {
            return Res.fail("网络请求失败: " + t);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readFile(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            return readAll(in);
        } finally {
            in.close();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line).append('\n');
        r.close();
        return sb.toString();
    }
}

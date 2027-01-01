package com.sanbuff.vdesk.cloud;

import com.sanbuff.vdesk.WorkbenchMode;
import com.sanbuff.vdesk.agent.AgentOverlayService;
import com.sanbuff.vdesk.app.AppInventory;
import com.sanbuff.vdesk.diagnostic.RemoteDiag;
import com.sanbuff.vdesk.plugin.InProcPluginLoader;
import com.sanbuff.vdesk.rental.RentalStore;
import com.sanbuff.vdesk.rtc.PcWorkbenchService;
import com.sanbuff.vdesk.rtc.WebRtcPublisher;

import com.sanbuff.sdk.plugin.api.WebTunnelPlugin;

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

    /** 已登录设备注册到当前账号（账号 token 鉴权，不需要 PC 口令）。 */
    public static Result register(Context c, String token, String deviceId, String name,
                                  org.json.JSONArray apps) {
        try {
            JSONObject body = new JSONObject();
            body.put("device_id", deviceId);
            body.put("name", name);
            if (apps != null) body.put("apps", apps);
            putNetInfo(c, body);
            JSONObject o = post(c, "/device/register", body, token);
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
            r.error = "设备注册失败: " + t;
            return r;
        }
    }

    /** 确保本机已用当前账号 token 注册；已绑定且账号一致时直接返回 true。 */
    public static boolean ensureRegistered(Context c, boolean force) {
        try {
            String token = AuthStore.token(c);
            String uid = AuthStore.uid(c);
            if (token.isEmpty() || uid.isEmpty()) return false;
            JSONObject cur = PcPairStore.read(c);
            if (!force && cur != null) {
                String sec = cur.optString("secret", "");
                if (!sec.isEmpty() && uid.equals(cur.optString("uid", ""))) return true;
            }
            final boolean sameUid = cur != null && uid.equals(cur.optString("uid", ""));
            final String oldCode = cur == null ? "" : cur.optString("code", "");
            String devId = PcPairStore.deviceId(c);
            String name = PcPairStore.displayName(c);
            Result r = register(c, token, devId, name, AppInventory.installed(c));
            if (!r.ok()) {
                if (cur != null && !cur.optString("secret", "").isEmpty()
                        && !uid.equals(cur.optString("uid", ""))) {
                    PcPairStore.save(c, uid, "", "", name);
                }
                return false;
            }
            PcPairStore.save(c, r.uid.isEmpty() ? uid : r.uid, r.secret,
                    sameUid ? oldCode : "", name);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean heartbeat(Context c, String deviceId, String secret,
                                    String name, org.json.JSONArray apps) {
        return heartbeat(c, deviceId, secret, name, apps, "");
    }

    public static boolean heartbeat(Context c, String deviceId, String secret,
                                    String name, org.json.JSONArray apps,
                                    String source) {
        JSONObject o = heartbeatRaw(c, deviceId, secret, name, apps, source, 0);
        return o != null && o.optBoolean("ok", false);
    }

    /** 心跳原始回包（waitSec>0 时长轮询等调试 ticket）；extras 按需字段合并进心跳体。 */
    public static JSONObject heartbeatRaw(Context c, String deviceId, String secret,
                                          String name, org.json.JSONArray apps,
                                          String source, int waitSec,
                                          JSONObject extras) {
        try {
            JSONObject body = new JSONObject();
            body.put("device_id", deviceId);
            body.put("secret", secret);
            if (name != null) body.put("name", name);
            if (apps != null) body.put("apps", apps);
            if (source != null && !source.isEmpty()) body.put("source", source);
            if (waitSec > 0) body.put("wait", waitSec);
            if (extras != null) {
                java.util.Iterator<String> it = extras.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if ("device_id".equals(k) || "secret".equals(k)) continue;
                    body.put(k, extras.get(k));
                }
            }
            putNetInfo(c, body);
            int rt = waitSec > 0 ? (waitSec + 8) * 1000 : 8000;
            return postTimeout(c, "/pair/heartbeat", body, "", rt);
        } catch (Throwable t) {
            return null;
        }
    }

    public static JSONObject heartbeatRaw(Context c, String deviceId, String secret,
                                          String name, org.json.JSONArray apps,
                                          String source, int waitSec) {
        return heartbeatRaw(c, deviceId, secret, name, apps, source, waitSec, null);
    }

    private static String dshLoadReason() {
        String err = InProcPluginLoader.lastError("dsh");
        if (err.isEmpty()) return "DSH 插件不可用";
        if (err.contains("plugin.json") || err.contains("未安装")) return "DSH 插件未安装";
        return "DSH 插件加载失败";
    }

    private static void dshReject(Context c, String deviceId, String secret, String reason) {
        try {
            JSONObject body = new JSONObject();
            body.put("device_id", deviceId);
            body.put("secret", secret);
            body.put("reason", reason);
            post(c, "/pair/dsh-reject", body);
        } catch (Throwable ignored) {
        }
    }

    private static void debugReject(Context c, String deviceId, String secret,
                                    String ticket, String reason) {
        try {
            JSONObject body = new JSONObject();
            body.put("device_id", deviceId);
            body.put("secret", secret);
            body.put("ticket", ticket);
            body.put("reason", reason);
            post(c, "/pair/debug-reject", body);
        } catch (Throwable ignored) {
        }
    }

    /** 连调试通道前的本地状态检查；返回空串=可连，否则为拒绝原因。 */
    private static String debugBlockReason(Context c) {
        if (WorkbenchMode.isPc() || PcWorkbenchService.isRunning()) return "PC 工作台运行中";
        if (RentalStore.active(c)) return "出租模式运行中";
        if (DebugSessionStore.active(c)) return "口令远程调试进行中";
        if (AgentOverlayService.RUNNING) return "AI 浮窗运行中";
        if (com.sanbuff.sdk.ai.agent.TaskRuntime.busy()) return "任务执行中";
        try {
            android.os.PowerManager pm = (android.os.PowerManager)
                    c.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) return "屏幕已熄灭";
            android.app.KeyguardManager km = (android.app.KeyguardManager)
                    c.getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null && km.isKeyguardLocked()) return "屏幕已锁定";
        } catch (Throwable ignored) {
        }
        if (com.sanbuff.vdesk.diagnostic.RemoteDiag.onDemandActive()) return "调试连接已建立";
        return "";
    }

    private static String gatewayToken(Context c) {
        try {
            java.io.File f = new java.io.File(c.getFilesDir(), "agent_gateway.port");
            if (!f.isFile()) return "";
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int n = 0;
            while (n < b.length) {
                int r = in.read(b, n, b.length - n);
                if (r <= 0) break;
                n += r;
            }
            in.close();
            String[] lines = new String(b, 0, n, "UTF-8").split("\\r?\\n");
            for (String ln : lines) {
                if (ln.startsWith("token=")) return ln.substring(6).trim();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static void putNetInfo(Context c, JSONObject body) {
        try {
            String ip = FileHttpServer.localIp();
            if (ip != null && !ip.isEmpty() && !"127.0.0.1".equals(ip)) {
                body.put("lan_ip", ip);
            }
            int port = FileHttpServer.runningPort();
            if (port > 0) body.put("http_port", port);
            String tok = gatewayToken(c);
            if (!tok.isEmpty()) body.put("http_token", tok);
        } catch (Throwable ignored) {
        }
    }

    private static volatile boolean sPresenceStarted = false;

    /** 已登录设备（不要求开启 PC 工作台）保持账号在线：交给统一心跳服务，回包里的调试/dsh 唤醒在此处理。 */
    public static void startPresence(final Context c) {
        if (sPresenceStarted) return;
        sPresenceStarted = true;
        final Context app = c.getApplicationContext();
        HeartbeatService.get(app).setListener((source, resp) -> {
            if ("account".equals(source)) handlePresenceResponse(app, resp);
        });
    }

    private static void handlePresenceResponse(Context app, JSONObject resp) {
        try {
            String id = PcPairStore.deviceId(app);
            String sec = PcPairStore.secret(app);
            if (resp.optBoolean("dsh_wake", false)) {
                String blk = debugBlockReason(app);
                android.util.Log.i("Presence", "dsh_wake blocked=[" + blk + "]");
                if (!blk.isEmpty()) {
                    dshReject(app, id, sec, blk);
                } else {
                    WebTunnelPlugin p = InProcPluginLoader.getAs(app, "dsh",
                            WebTunnelPlugin.class);
                    if (p != null) {
                        p.start(app, id, sec);
                    } else {
                        dshReject(app, id, sec, dshLoadReason());
                    }
                }
            }
            String ticket = resp.optString("debug_ticket", "");
            if (!ticket.isEmpty()) {
                String blocked = debugBlockReason(app);
                if (!blocked.isEmpty()) {
                    debugReject(app, id, sec, ticket, blocked);
                } else {
                    com.sanbuff.vdesk.diagnostic.RemoteDiag.connectOnce(app, ticket);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 拉 TURN 临时凭据；失败返回空列表。 */
    public static java.util.List<WebRtcPublisher.Ice> turn(Context c, String token) {
        java.util.List<WebRtcPublisher.Ice> out =
                new java.util.ArrayList<WebRtcPublisher.Ice>();
        try {
            String base = AuthStore.sourceBase(c);
            if (base.isEmpty()) return out;
            if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            HttpURLConnection conn = PinnedHttps.open(new URL(base + "/turn"));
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
                if (!u.isEmpty()) out.add(new WebRtcPublisher.Ice(u, user, cred));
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
            conn = PinnedHttps.open(new URL(base + path));
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("X-Device-Id", deviceId);
            conn.setRequestProperty("X-Device-Secret", secret);
            String acctToken = AuthStore.token(c);
            if (acctToken.isEmpty()) acctToken = AuthStore.sourceToken(c);
            if (!acctToken.isEmpty()) conn.setRequestProperty("X-Agent-Token", acctToken);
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
        return post(c, path, body, "");
    }

    private static JSONObject post(Context c, String path, JSONObject body,
                                   String token) throws Exception {
        return postTimeout(c, path, body, token, 8000);
    }

    private static JSONObject postTimeout(Context c, String path, JSONObject body,
                                          String token, int readTimeoutMs) throws Exception {
        String base = AuthStore.sourceBase(c);
        if (base.isEmpty()) throw new IllegalStateException("未配置云端地址");
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        HttpURLConnection conn = null;
        try {
            byte[] data = body.toString().getBytes("UTF-8");
            conn = PinnedHttps.open(new URL(base + path));
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(readTimeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (token != null && !token.isEmpty()) {
                conn.setRequestProperty("X-Agent-Token", token);
            }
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

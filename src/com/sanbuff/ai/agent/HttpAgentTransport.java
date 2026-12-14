package com.sanbuff.ai.agent;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 纯 Java 的 HTTP 传输：只跟主进程网关通信（127.0.0.1 + token + keep-alive）。
 * 云端复用同一协议，只需换成远端地址。
 */
public final class HttpAgentTransport implements AgentTransport {
    private final String mBase;
    private final String mToken;

    public HttpAgentTransport(String base, String token) {
        mBase = base;
        mToken = token;
    }

    /** 从主进程写出的 port 文件读取（port=… / token=…）。 */
    public static HttpAgentTransport fromPortFile(String path) {
        String port = null, token = null;
        try {
            FileInputStream in = new FileInputStream(path);
            byte[] b = new byte[(int) Math.max(1, new java.io.File(path).length())];
            int n = 0;
            while (n < b.length) {
                int r = in.read(b, n, b.length - n);
                if (r <= 0) break;
                n += r;
            }
            in.close();
            String s = new String(b, 0, n, "UTF-8");
            String[] lines = s.split("\\r?\\n");
            for (int i = 0; i < lines.length; i++) {
                int eq = lines[i].indexOf('=');
                if (eq <= 0) continue;
                String k = lines[i].substring(0, eq).trim();
                String v = lines[i].substring(eq + 1).trim();
                if ("port".equals(k)) port = v;
                else if ("token".equals(k)) token = v;
            }
        } catch (Throwable t) {
            throw new IllegalStateException("读网关端口文件失败: " + path + " (" + t + ")");
        }
        if (port == null || port.isEmpty() || token == null || token.isEmpty())
            throw new IllegalStateException("网关端口文件不完整: " + path);
        return new HttpAgentTransport("http://127.0.0.1:" + port, token);
    }

    @Override
    public String exec(String target, String cmd) {
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("target", target == null ? "" : target);
            o.put("cmd", cmd == null ? "" : cmd);
            /* 调用来源随命令带到目标进程（Lua 侧 SVIP 双门控：身份 + 云端 agent）。 */
            o.put("caller", AgentAuth.callerName(AgentAuth.current()));
            return post("/exec", o.toString());
        } catch (Throwable t) {
            return "ERR transport: " + t;
        }
    }

    @Override
    public String host(String cmd) {
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("cmd", cmd == null ? "" : cmd);
            o.put("caller", AgentAuth.callerName(AgentAuth.current()));
            String cap = AgentAuth.token();
            if (!cap.isEmpty()) o.put("cap", cap);
            String body = o.toString();
            return post(signedPath("/host", body), body);
        } catch (Throwable t) {
            return "ERR transport: " + t;
        }
    }

    @Override
    public String targets() {
        try {
            return getSigned("/targets");
        } catch (Throwable t) {
            return "ERR transport: " + t;
        }
    }

    @Override
    public String foreground() {
        try {
            String r = getSigned("/foreground");
            return r == null ? "" : r.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    public int[] profileMetrics(String profile) {
        try {
            String p = profile == null ? "" : profile;
            String r = getSigned("/profile?p=" + java.net.URLEncoder.encode(p, "UTF-8"));
            org.json.JSONArray a = new org.json.JSONArray(r);
            if (a.length() >= 3) return new int[]{a.optInt(0), a.optInt(1), a.optInt(2)};
        } catch (Throwable ignored) {
        }
        return new int[]{0, 0, 0};
    }

    @Override
    public String scope() {
        return "";
    }

    @Override
    public String progress(String id) {
        try {
            String p = id == null ? "" : id;
            return getSigned("/instr/progress?id=" + java.net.URLEncoder.encode(p, "UTF-8"));
        } catch (Throwable t) {
            return "ERR transport: " + t;
        }
    }

    @Override
    public String caps() {
        try {
            return getSigned("/caps");
        } catch (Throwable t) {
            return "ERR transport: " + t;
        }
    }

    @Override
    public String artifact(String name, String content) {
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("name", name == null ? "" : name);
            o.put("data", content == null ? "" : content);
            String body = o.toString();
            return post(signedPath("/artifact", body), body);
        } catch (Throwable t) {
            return "ERR transport: " + t;
        }
    }

    private String getSigned(String path) throws IOException {
        String secret = AgentRuntime.instructionSecret();
        if (secret == null || secret.isEmpty()) return request("GET", path, null);
        String ts = String.valueOf(System.currentTimeMillis() / 1000);
        String sig = InstrCrypto.signGet(secret, path, ts);
        String sep = path.indexOf('?') >= 0 ? "&" : "?";
        return request("GET", path + sep + "ts=" + ts + "&sig=" + sig, null);
    }

    private static String signedPath(String path, String body) {
        String sig = InstrCrypto.sign(AgentRuntime.instructionSecret(), body);
        return sig == null ? path : path + "?sig=" + sig;
    }

    @Override
    public String instr(String json) {
        try {
            String body = json == null ? "{}" : json;
            return post(signedPath("/instr", body), body);
        } catch (Throwable t) {
            return "ERR transport: " + t;
        }
    }

    private String post(String path, String body) throws IOException {
        return request("POST", path, body);
    }

    private String request(String method, String path, String body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(mBase + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(3000);
        c.setReadTimeout(60000);
        c.setRequestProperty("X-Agent-Token", mToken);
        c.setRequestProperty("Connection", "keep-alive");
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] b = body.getBytes("UTF-8");
            c.setFixedLengthStreamingMode(b.length);
            OutputStream out = c.getOutputStream();
            out.write(b);
            out.close();
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String text = in == null ? "" : readAll(in);
        if (code < 200 || code >= 300) {
            return "ERR http " + code + ": " + text;
        }
        return text;
    }

    private static String readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        } finally {
            in.close();
        }
    }
}

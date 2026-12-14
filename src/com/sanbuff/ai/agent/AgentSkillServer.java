package com.sanbuff.ai.agent;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.security.SecureRandom;

/**
 * agent 侧技能 API（纯 Java，可迁云端）。
 *
 *   GET /skills/{id}?uid=<uid>   → {meta,code,version}
 *   GET /skills?q=<kw>&uid=<uid>&limit=N → 检索结果（规划器/工具用）
 *
 * 本地默认 127.0.0.1 随机端口 + token；云端换绑定地址与 TLS。
 */
public final class AgentSkillServer {
    public static final class Info {
        public final int port;
        public final String token;

        Info(int port, String token) {
            this.port = port;
            this.token = token;
        }

        public String baseUrl() {
            return "http://127.0.0.1:" + port;
        }
    }

    private static ServerSocket sSock;
    private static volatile boolean sRun;
    private static String sToken;

    public static synchronized Info start() {
        if (sRun && sSock != null) return new Info(sSock.getLocalPort(), sToken);
        try {
            ServerSocket ss = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            sSock = ss;
            sToken = randomToken();
            sRun = true;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptLoop();
                }
            }, "agent-skill-api");
            t.setDaemon(true);
            t.start();
            AgentLog.i("AgentSkills", "skill API 127.0.0.1:" + ss.getLocalPort());
            return new Info(ss.getLocalPort(), sToken);
        } catch (Throwable t) {
            AgentLog.e("AgentSkills", "skill API 启动失败: " + t);
            return null;
        }
    }

    public static synchronized void stop() {
        sRun = false;
        if (sSock != null) {
            try { sSock.close(); } catch (Throwable ignored) { }
            sSock = null;
        }
    }

    private static void acceptLoop() {
        while (sRun) {
            try {
                final Socket c = sSock.accept();
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        handle(c);
                    }
                }, "agent-skill-conn");
                t.setDaemon(true);
                t.start();
            } catch (Throwable t) {
                if (sRun) AgentLog.e("AgentSkills", "accept: " + t);
            }
        }
    }

    private static void handle(Socket c) {
        try {
            c.setSoTimeout(10000);
            InputStream in = c.getInputStream();
            String head = readHead(in);
            if (head == null) { c.close(); return; }

            String first = head.substring(0, head.indexOf("\r\n"));
            String[] parts = first.split(" ");
            if (parts.length < 2) { c.close(); return; }
            String method = parts[0];
            String path = parts[1];

            String token = header(head, "X-Agent-Token");
            if (sToken != null && !sToken.equals(token)) {
                writeResp(c.getOutputStream(), 401, "ERR unauthorized");
                c.close();
                return;
            }
            if (!"GET".equals(method)) {
                writeResp(c.getOutputStream(), 405, "ERR method");
                c.close();
                return;
            }

            String q = null;
            int qi = path.indexOf('?');
            if (qi >= 0) {
                q = path.substring(qi + 1);
                path = path.substring(0, qi);
            }
            String uid = query(q, "uid");
            if (uid == null || uid.isEmpty()) uid = "default";

            if (path.startsWith("/skills/")) {
                String id = URLDecoder.decode(path.substring(8), "UTF-8");
                SkillRefResolver.Ref r = SkillRefResolver.resolve(uid, id);
                if (r == null) {
                    writeResp(c.getOutputStream(), 404, "ERR no skill: " + id);
                    c.close();
                    return;
                }
                if (!AgentCloudPolicy.isAllowed(uid, r.name)) {
                    writeResp(c.getOutputStream(), 403, "ERR forbidden: " + r.name);
                    c.close();
                    return;
                }
                JSONObject meta = new JSONObject(r.meta.toString());
                meta.put("id", r.id);
                meta.put("name", r.name);
                meta.put("owner", r.owner);
                meta.put("version", r.version);
                String code = AgentRuntime.requireSkillStore().codeExact(r.owner, r.name);
                JSONObject out = new JSONObject();
                out.put("meta", meta);
                out.put("code", code == null ? "" : code);
                out.put("version", r.version);
                writeResp(c.getOutputStream(), 200, out.toString());
                c.close();
                return;
            }

            if (path.equals("/skills")) {
                String kw = query(q, "q");
                int limit = 10;
                String ls = query(q, "limit");
                if (ls != null) {
                    try { limit = Integer.parseInt(ls); } catch (Throwable ignored) { }
                }
                writeResp(c.getOutputStream(), 200, AgentSkillStore.search(kw, limit));
                c.close();
                return;
            }

            writeResp(c.getOutputStream(), 404, "ERR not found");
            c.close();
        } catch (Throwable t) {
            try { c.close(); } catch (Throwable ignored) { }
        }
    }

    private static String readHead(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int prev = -1, cur;
        while ((cur = in.read()) >= 0) {
            bo.write(cur);
            if (bo.size() > 16384) return null;
            if (prev == '\r' && cur == '\n') {
                /* 已读到至少一个空行 */
                String s = bo.toString("UTF-8");
                if (s.endsWith("\r\n\r\n")) return s;
            }
            prev = cur;
        }
        return null;
    }

    private static String header(String head, String name) {
        String[] lines = head.split("\r\n");
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c <= 0) continue;
            if (lines[i].substring(0, c).trim().equalsIgnoreCase(name)) {
                return lines[i].substring(c + 1).trim();
            }
        }
        return null;
    }

    private static String query(String q, String key) {
        if (q == null) return null;
        String[] kv = q.split("&");
        for (int i = 0; i < kv.length; i++) {
            int eq = kv[i].indexOf('=');
            if (eq <= 0) continue;
            if (kv[i].substring(0, eq).equals(key)) {
                try {
                    return URLDecoder.decode(kv[i].substring(eq + 1), "UTF-8");
                } catch (Throwable t) {
                    return kv[i].substring(eq + 1);
                }
            }
        }
        return null;
    }

    private static void writeResp(OutputStream out, int code, String body) throws Exception {
        String text = body == null ? "" : body;
        byte[] b = text.getBytes("UTF-8");
        String status = code == 200 ? "200 OK" : code == 401 ? "401 Unauthorized"
                : code == 404 ? "404 Not Found" : "405 Method Not Allowed";
        String sig = InstrCrypto.sign(AgentRuntime.instructionSecret(), text);
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 ").append(status).append("\r\n")
           .append("Content-Type: application/json; charset=utf-8\r\n")
           .append("Content-Length: ").append(b.length).append("\r\n")
           .append("Connection: close\r\n");
        if (sig != null) hdr.append("X-Agent-Sig: ").append(sig).append("\r\n");
        hdr.append("\r\n");
        out.write(hdr.toString().getBytes("UTF-8"));
        out.write(b);
        out.flush();
    }

    private static String randomToken() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length; i++) {
            sb.append(String.format("%02x", b[i] & 0xff));
        }
        return sb.toString();
    }

    private AgentSkillServer() {
    }
}

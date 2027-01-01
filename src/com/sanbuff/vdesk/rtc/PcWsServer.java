package com.sanbuff.vdesk.rtc;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * PC 观看的局域网服务：
 *   GET  /              → 内嵌页面（WebCodecs）
 *   GET  /health        → 200 ok
 *   WS   /ws?t=<token>  → 二进制 [keyFlag, Annex-B frame]；文本 JSON 控制
 *
 * 只做最小编码：无 TLS、单帧不分片；配对 token 由服务端随机生成。
 */
public final class PcWsServer {
    private static final String TAG = "PcWs";
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    public interface PageSource {
        String page();
    }

    public interface CmdHandler {
        String onText(String text);
    }

    public interface ConnectListener {
        void onClientConnected();
    }

    private static final class Session {
        final Socket sock;
        final OutputStream out;
        final Object writeLock = new Object();
        volatile boolean alive = true;

        Session(Socket s, OutputStream o) {
            sock = s;
            out = o;
        }
    }

    private final List<Session> mSessions = new ArrayList<Session>();
    private ServerSocket mSock;
    private Thread mAccept;
    private volatile boolean mRun;
    private int mPort;
    private String mToken = "";

    public int port() {
        return mPort;
    }

    public String token() {
        return mToken;
    }

    public String start(int wantPort, String token, PageSource page, CmdHandler cmd,
                        ConnectListener onConnect) {
        try {
            mSock = new ServerSocket(wantPort == 0 ? 0 : wantPort);
            mPort = mSock.getLocalPort();
            mToken = token == null ? "" : token;
            mRun = true;
            final PageSource p = page;
            final CmdHandler c = cmd;
            final ConnectListener cc = onConnect;
            mAccept = new Thread(() -> acceptLoop(p, c, cc), "pc-ws-accept");
            mAccept.setDaemon(true);
            mAccept.start();
            Log.i(TAG, "listening 0.0.0.0:" + mPort);
            return "ok";
        } catch (Throwable t) {
            mSock = null;
            return "监听失败: " + t;
        }
    }

    public void stop() {
        mRun = false;
        if (mSock != null) {
            try { mSock.close(); } catch (Throwable ignored) { }
            mSock = null;
        }
        List<Session> copy;
        synchronized (mSessions) {
            copy = new ArrayList<Session>(mSessions);
            mSessions.clear();
        }
        for (Session s : copy) closeQuietly(s);
    }

    public void broadcastFrame(byte[] nal, boolean keyFrame) {
        if (nal == null || nal.length == 0) return;
        byte[] msg = new byte[nal.length + 1];
        msg[0] = (byte) (keyFrame ? 1 : 0);
        System.arraycopy(nal, 0, msg, 1, nal.length);
        broadcast(0x2, msg);
    }

    public void broadcastText(String text) {
        if (text != null) broadcast(0x1, text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private void broadcast(int opcode, byte[] payload) {
        List<Session> copy;
        synchronized (mSessions) {
            copy = new ArrayList<Session>(mSessions);
        }
        for (Session s : copy) {
            if (!send(s, opcode, payload)) {
                closeQuietly(s);
            }
        }
    }

    private void acceptLoop(PageSource page, CmdHandler cmd, ConnectListener onConnect) {
        while (mRun) {
            try {
                Socket s = mSock.accept();
                Thread t = new Thread(() -> handle(s, page, cmd, onConnect), "pc-ws-conn");
                t.setDaemon(true);
                t.start();
            } catch (Throwable t) {
                break;
            }
        }
    }

    private void handle(Socket s, PageSource page, CmdHandler cmd, ConnectListener onConnect) {
        try {
            s.setSoTimeout(0);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            String line = readLine(in);
            if (line == null) { s.close(); return; }
            String[] parts = line.split(" ");
            if (parts.length < 2) { s.close(); return; }
            String method = parts[0];
            String target = parts[1];
            String path = target;
            String query = "";
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                query = target.substring(q + 1);
            }
            java.util.HashMap<String, String> hdr = new java.util.HashMap<String, String>();
            String h;
            while ((h = readLine(in)) != null && !h.isEmpty()) {
                int c = h.indexOf(':');
                if (c > 0) hdr.put(h.substring(0, c).trim().toLowerCase(),
                        h.substring(c + 1).trim());
            }
            if (!"GET".equalsIgnoreCase(method)) {
                respond(out, 405, "text/plain", "method");
                s.close();
                return;
            }
            String upgrade = hdr.get("upgrade");
            if (upgrade != null && "websocket".equalsIgnoreCase(upgrade)) {
                String tok = queryParam(query, "t");
                if (!mToken.isEmpty() && !mToken.equals(tok)) {
                    respond(out, 403, "text/plain", "forbidden");
                    s.close();
                    return;
                }
                String key = hdr.get("sec-websocket-key");
                if (key == null) { s.close(); return; }
                String accept = sha1b64(key + WS_GUID);
                out.write(("HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n")
                        .getBytes("UTF-8"));
                out.flush();
                Session sess = new Session(s, out);
                synchronized (mSessions) { mSessions.add(sess); }
                Log.i(TAG, "ws client connected, n=" + mSessions.size());
                if (onConnect != null) onConnect.onClientConnected();
                wsLoop(sess, in, cmd);
                return;
            }
            if ("/health".equals(path)) {
                respond(out, 200, "application/json", "{\"ok\":true}");
            } else {
                respond(out, 200, "text/html; charset=utf-8", page == null ? "no page" : page.page());
            }
            s.close();
        } catch (Throwable t) {
            if (mRun) Log.w(TAG, "conn: " + t);
            try { s.close(); } catch (Throwable ignored) { }
        }
    }

    private void wsLoop(Session sess, InputStream in, CmdHandler cmd) {
        try {
            while (mRun && sess.alive) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                if (b1 < 0) break;
                int opcode = b0 & 0x0f;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7f;
                if (len == 126) {
                    len = ((long) (in.read() & 0xff) << 8) | (in.read() & 0xff);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xff);
                }
                if (len < 0 || len > 1_048_576) break;
                byte[] mask = new byte[4];
                if (masked) readFully(in, mask);
                byte[] data = new byte[(int) len];
                readFully(in, data);
                if (masked) {
                    for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
                }
                if (opcode == 0x8) break;
                if (opcode == 0x9) {
                    send(sess, 0xA, data);
                    continue;
                }
                if (opcode == 0x1 && cmd != null) {
                    String text = new String(data, "UTF-8");
                    String reply = cmd.onText(text);
                    if (reply != null) {
                        org.json.JSONObject o = new org.json.JSONObject();
                        o.put("type", "result");
                        o.put("text", reply);
                        send(sess, 0x1, o.toString().getBytes("UTF-8"));
                    }
                }
            }
        } catch (Throwable t) {
            if (mRun) Log.w(TAG, "ws: " + t);
        } finally {
            closeQuietly(sess);
        }
    }

    private static boolean send(Session s, int opcode, byte[] payload) {
        try {
            synchronized (s.writeLock) {
                s.out.write(frame(opcode, payload));
                s.out.flush();
            }
            return true;
        } catch (Throwable t) {
            s.alive = false;
            return false;
        }
    }

    private static byte[] frame(int opcode, byte[] payload) {
        int n = payload == null ? 0 : payload.length;
        ByteArrayOutputStream bo = new ByteArrayOutputStream(n + 10);
        bo.write(0x80 | opcode);
        if (n < 126) {
            bo.write(n);
        } else if (n <= 0xFFFF) {
            bo.write(126);
            bo.write((n >> 8) & 0xff);
            bo.write(n & 0xff);
        } else {
            bo.write(127);
            for (int i = 7; i >= 0; i--) bo.write((int) (((long) n >> (8 * i)) & 0xff));
        }
        if (n > 0) bo.write(payload, 0, n);
        return bo.toByteArray();
    }

    private void closeQuietly(Session s) {
        s.alive = false;
        synchronized (mSessions) { mSessions.remove(s); }
        try { s.sock.close(); } catch (Throwable ignored) { }
    }

    private static void respond(OutputStream out, int code, String type, String body) {
        try {
            byte[] b = body.getBytes("UTF-8");
            String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : code == 403 ? "Forbidden" : "Error")
                    + "\r\nContent-Type: " + type + "\r\nContent-Length: " + b.length
                    + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes("UTF-8"));
            out.write(b);
            out.flush();
        } catch (Throwable ignored) {
        }
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') bo.write(c);
            if (bo.size() > 8192) break;
        }
        if (c < 0 && bo.size() == 0) return null;
        return bo.toString("UTF-8");
    }

    private static void readFully(InputStream in, byte[] b) throws Exception {
        int off = 0;
        while (off < b.length) {
            int n = in.read(b, off, b.length - off);
            if (n <= 0) throw new java.io.EOFException();
            off += n;
        }
    }

    private static String queryParam(String query, String key) {
        if (query == null) return "";
        for (String kv : query.split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            if (kv.substring(0, eq).equals(key)) {
                try { return URLDecoder.decode(kv.substring(eq + 1), "UTF-8"); }
                catch (Throwable t) { return kv.substring(eq + 1); }
            }
        }
        return "";
    }

    private static String sha1b64(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            return android.util.Base64.encodeToString(d, android.util.Base64.NO_WRAP);
        } catch (Throwable t) {
            return "";
        }
    }
}

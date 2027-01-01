package com.sanbuff.vdesk.diagnostic;

import com.sanbuff.vdesk.agent.VdeskAgentSecurity;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.DebugSessionStore;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import com.sanbuff.vdesk.VDeskApp;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.concurrent.LinkedBlockingQueue;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 远程诊断通道（WebSocket 客户端，仅主进程；中继调试用）。
 *
 * 配置见 {@link DiagConfig}（files/diag/ws.json，多端点轮转 + last_good 兜底）。
 * 身份见 {@link DiagIdentity}（hello 帧带 device_id/版本/环境）。
 *
 * 协议（JSON 文本帧，客户端主动连出）：
 *   连接后 → {"type":"hello","proc":"main","pid":N,"device":"dev-…", ...}
 *   服务端下行 → {"id":<任意>,"cmd":"<命令>"}
 *   客户端上行 → {"type":"reply","id":<same>,"ok":true,"out":"..."}
 * 命令统一交给 AgentRuntime（引擎 skills：targets/dump/lua/vopen/mcpcall/logcat/diag/perf…），
 * 单线程顺序执行。
 *
 * 可靠性：
 *   · 心跳：服务端无数据心跳时客户端发 ping；3 个周期没有收到任何帧 → 重连。
 *   · 在途回包：发送失败先入本地队列（有界），重连后先补发（服务端按 id 去重）。
 *   · 配置变更：ws.json mtime 变化 → 主动断开重连，重新读配置。
 *   · 断线重连：指数退避 + 抖动，多端点轮转。
 *
 * d8 约束：只用静态嵌套类。
 */
public final class RemoteDiag {
    private static final String TAG = "VDeskDiag";
    private static volatile boolean sStarted;

    /** 断线期间没发出去的回包（重连后补发，服务端按 id 去重）。 */
    private static volatile WsConn sCurrent;

    private static final ArrayDeque<String> PENDING = new ArrayDeque<>();
    private static final int PENDING_MAX = 64;

    public static synchronized void start(Context app) {
        if (sStarted) return;
        sStarted = true;
        DiagIdentity.deviceId(app.getApplicationContext());
        DiagNetwork.start(app.getApplicationContext());
        EngineGuard.start(app.getApplicationContext());
        Supervisor sup = new Supervisor(app.getApplicationContext());
        Thread t = new Thread(sup, "vdesk-diag");
        t.setDaemon(true);
        t.start();
    }

    /** 网络切换/配置变化时由别的模块踢一脚：关掉当前连接即可触发重连。 */
    public static void forceReconnect() {
        WsConn c = sCurrent;
        if (c != null) c.close();
    }

    private static volatile boolean sOnDemand;

    public static boolean onDemandActive() {
        return sOnDemand;
    }

    /** 账号态按需调试：收到心跳带回的一次性 ticket 后临时连 diag，空闲 5s 或超 120s 自动断开。 */
    public static void connectOnce(Context ctx, String ticket) {
        if (ctx == null || ticket == null || ticket.isEmpty()) return;
        if (sOnDemand) return;
        sOnDemand = true;
        final Context app = ctx.getApplicationContext();
        WsConn ws = null;
        Worker worker = null;
        try {
            String url = "";
            DiagConfig cfg = DiagConfig.load(app);
            if (cfg != null) url = cfg.nextUrl();
            if (url == null || url.isEmpty()) {
                String base = com.sanbuff.vdesk.cloud.AuthStore.sourceBase(app);
                java.net.URI u = new java.net.URI(base);
                String scheme = "https".equalsIgnoreCase(u.getScheme()) ? "wss" : "ws";
                url = scheme + "://" + u.getHost()
                        + (u.getPort() > 0 ? ":" + u.getPort() : "") + "/rtc/diag";
            }
            url += (url.contains("?") ? "&" : "?") + "ticket="
                    + java.net.URLEncoder.encode(ticket, "UTF-8");
            ws = WsConn.connect(url, "", 8000, 10);
            if (ws == null) {
                Log.w(TAG, "on-demand diag connect failed");
                return;
            }
            JSONObject hello = DiagIdentity.hello(app);
            if (!ws.sendText(hello.toString())) return;
            sCurrent = ws;
            worker = new Worker(ws, app);
            final Worker w = worker;
            final WsConn conn = ws;
            Thread wt = new Thread(worker, "vdesk-diag-cmd");
            wt.setDaemon(true);
            wt.start();
            final long t0 = SystemClock.uptimeMillis();
            Thread dog = new Thread(() -> {
                while (true) {
                    sleepMs(500);
                    if (conn.mSock == null) return;
                    long now = SystemClock.uptimeMillis();
                    if (!w.busy() && now - w.lastActiveMs() > 5000) {
                        conn.close();
                        return;
                    }
                    if (now - t0 > 120000) {
                        conn.close();
                        return;
                    }
                    try {
                        android.os.PowerManager pm = (android.os.PowerManager)
                                app.getSystemService(Context.POWER_SERVICE);
                        android.app.KeyguardManager km = (android.app.KeyguardManager)
                                app.getSystemService(Context.KEYGUARD_SERVICE);
                        if ((pm != null && !pm.isInteractive())
                                || (km != null && km.isKeyguardLocked())) {
                            conn.close();
                            return;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, "vdesk-diag-idle");
            dog.setDaemon(true);
            dog.start();
            WsConn.Reader reader = new WsConn.Reader(ws, DiagConfig.once(url, 10));
            reader.loop(worker);
            Log.i(TAG, "on-demand diag closed");
        } catch (Throwable t) {
            Log.w(TAG, "connectOnce: " + t);
        } finally {
            if (worker != null) worker.stop();
            DiagLogStream.stopAll();
            if (ws != null) ws.close();
            if (sCurrent == ws) sCurrent = null;
            sOnDemand = false;
        }
    }

    static synchronized void stashReply(String msg) {
        if (msg == null) return;
        if (PENDING.size() >= PENDING_MAX) PENDING.pollFirst();
        PENDING.addLast(msg);
        Log.w(TAG, "reply stashed (pending=" + PENDING.size() + ")");
    }

    static synchronized int flushReplies(WsConn ws) {
        int n = 0;
        while (!PENDING.isEmpty()) {
            String m = PENDING.peekFirst();
            if (!ws.sendText(m)) break;
            PENDING.pollFirst();
            n++;
        }
        return n;
    }

    /** 第一个已注册的虚拟目标 key（"pkg#profile"）；没有返回空串。 */
    static String firstTargetKey() {
        try {
            String js = com.sanbuff.sdk.ai.platform.NativeTransport.nativeListTargets();
            org.json.JSONArray a = new org.json.JSONArray(js == null ? "[]" : js);
            return a.length() > 0 ? a.getString(0) : "";
        } catch (Throwable t) {
            return "";
        }
    }

    static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    /** 配置 → 连接 → 断线重连。 */
    private static final class Supervisor implements Runnable {
        private final Context mCtx;
        private final SecureRandom mRnd = new SecureRandom();

        Supervisor(Context c) { mCtx = c; }

        @Override public void run() {
            long backoff = 0;
            while (true) {
                /* 只有调试会话有效时才保持连接；中止/到点/熄屏后主动断开。 */
                if (!com.sanbuff.vdesk.cloud.DebugSessionStore.active(mCtx)) {
                    backoff = 0;
                    sleepMs(500);
                    continue;
                }
                DiagConfig cfg = DiagConfig.load(mCtx);
                if (cfg == null) {
                    sleepMs(10000);
                    continue;
                }
                if (backoff <= 0) backoff = cfg.reconnectMinMs;
                String url = cfg.nextUrl();
                WsConn ws = WsConn.connect(url, cfg.token, 8000, cfg.heartbeatSec);
                if (ws == null) {
                    backoff = grow(backoff, cfg);
                    sleepMs(jitter(backoff));
                    continue;
                }
                try {
                    Log.i(TAG, "connected " + url);
                    cfg.markGood(mCtx, url);
                    JSONObject hello = DiagIdentity.hello(mCtx);
                    if (!ws.sendText(hello.toString())) continue;
                    int flushed = flushReplies(ws);
                    if (flushed > 0) Log.i(TAG, "flushed pending replies=" + flushed);

                    sCurrent = ws;
                    Worker worker = new Worker(ws, mCtx);
                    Thread wt = new Thread(worker, "vdesk-diag-cmd");
                    wt.setDaemon(true);
                    wt.start();

                    WsConn.Reader reader = new WsConn.Reader(ws, cfg);
                    reader.loop(worker);
                    worker.stop();
                    DiagLogStream.stopAll();
                    backoff = 0;      /* 连上过就重置退避（下次按 min 起步） */
                } catch (Throwable t) {
                    Log.w(TAG, "连接结束: " + t);
                } finally {
                    ws.close();
                    sCurrent = null;
                }
                backoff = grow(backoff, cfg);
                sleepMs(jitter(backoff));
            }
        }

        private long grow(long backoff, DiagConfig cfg) {
            long min = cfg.reconnectMinMs, max = cfg.reconnectMaxMs;
            if (backoff <= 0) return min;
            long v = backoff * 2;
            return v > max ? max : v;
        }

        /** ±25% 抖动，避免所有设备同时重连。 */
        private long jitter(long ms) {
            long d = (long) (ms * 0.25);
            if (d <= 0) return ms;
            return ms - d + (long) (mRnd.nextDouble() * (2 * d));
        }
    }

    /** 顺序执行命令并把结果回发；发送失败则入队等重连补发。 */
    static final class Worker implements Runnable {
        private final WsConn mWs;
        private final Context mCtx;
        private final LinkedBlockingQueue<String> mQ = new LinkedBlockingQueue<>();
        private volatile boolean mStop;
        private volatile long mLastActive = System.currentTimeMillis();
        private volatile boolean mBusy;

        Worker(WsConn ws, Context ctx) { mWs = ws; mCtx = ctx; }

        void submit(String msg) { mQ.offer(msg); }
        void stop() { mStop = true; mQ.offer(""); }
        long lastActiveMs() { return mLastActive; }
        boolean busy() { return mBusy; }

        @Override public void run() {
            while (!mStop) {
                String msg;
                try { msg = mQ.take(); } catch (InterruptedException e) { return; }
                if (msg.isEmpty()) continue;
                mBusy = true;
                mLastActive = System.currentTimeMillis();
                long t0 = System.currentTimeMillis();
                String id = "";
                String cmd = "";
                boolean ok = false;
                String out;
                try {
                    JSONObject in = new JSONObject(msg);
                    id = in.optString("id", "");
                    cmd = in.optString("cmd", "");
                    String type = in.optString("type", "");
                    if ("subscribe".equals(type)
                            && ("logcat-stream".equals(cmd) || "logcat".equals(cmd))) {
                        int interval = in.optInt("intervalMs", 1000);
                        if (interval < 200) interval = 200;
                        if (interval > 10000) interval = 10000;
                        out = DiagLogStream.start(mWs, (id.isEmpty() ? in.optString("sub", "") : id),
                                in.optString("filter", ""), interval);
                        ok = !out.startsWith("ERR");
                        cmd = "subscribe " + id;
                    } else if ("unsubscribe".equals(type)) {
                        DiagLogStream.stop((id.isEmpty() ? in.optString("sub", "") : id));
                        out = "stopped";
                        ok = true;
                        cmd = "unsubscribe " + id;
                    } else if (cmd.isEmpty()) {
                        out = "ERR empty cmd";
                    } else {
                        VDeskApp.ensureAgent();
                        /* 网关线程没有 thread-local 目标 ⇒ 未指定 target 时退回第一个已注册目标；
                         * 指定了 target（key/包名/应用名）则必须解析成功，否则显式失败不执行。 */
                        String target = in.optString("target", "").trim();
                        String key;
                        String targetErr = null;
                        if (target.isEmpty()) {
                            key = firstTargetKey();
                        } else {
                            key = com.sanbuff.sdk.ai.agent.AgentRuntime.resolveTarget(target);
                            if (key == null) targetErr = "ERR target 不存在: " + target;
                        }
                        if (targetErr != null) {
                            out = targetErr;
                        } else {
                            String cap = in.optString("cap", "");
                            com.sanbuff.sdk.ai.agent.AgentAuth.set(cap.isEmpty()
                                            ? com.sanbuff.sdk.ai.agent.AgentAuth.DEBUG
                                            : com.sanbuff.sdk.ai.agent.AgentAuth.CLOUD,
                                    cap);
                            try {
                                String deny = com.sanbuff.vdesk.agent.VdeskAgentSecurity.check(cmd);
                                if (deny != null) out = deny;
                                else out = key == null || key.isEmpty()
                                        ? com.sanbuff.sdk.ai.agent.AgentRuntime.exec(cmd)
                                        : com.sanbuff.sdk.ai.agent.AgentRuntime.execOn(key, cmd);
                            } finally {
                                com.sanbuff.sdk.ai.agent.AgentAuth.clear();
                            }
                        }
                        if (out == null) out = "ERR null";
                        ok = !out.startsWith("ERR");
                    }
                } catch (Throwable t) {
                    out = "ERR " + t;
                }
                JSONObject rep = new JSONObject();
                try {
                    rep.put("type", "reply");
                    rep.put("id", id);
                    rep.put("ok", ok);
                    rep.put("out", out);
                    rep.put("ms", System.currentTimeMillis() - t0);
                } catch (Throwable ignored) { }
                Log.i(TAG, "cmd=" + trim(cmd, 160) + " ok=" + ok);
                if (!mWs.sendText(rep.toString())) stashReply(rep.toString());
                mBusy = false;
                mLastActive = System.currentTimeMillis();
            }
        }

        private static String trim(String s, int n) {
            if (s == null) return "";
            return s.length() <= n ? s : s.substring(0, n) + "…";
        }
    }

    /** 最小 RFC6455 客户端：text/ping/pong/close + 分片重组。 */
    static final class WsConn {
        private static final SecureRandom RND = new SecureRandom();
        private Socket mSock;
        private InputStream mIn;
        private OutputStream mOut;
        private final Object mWLock = new Object();

        static WsConn connect(String url, String token, int timeoutMs, int heartbeatSec) {
            try {
                URI u = new URI(url);
                String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
                if (!"ws".equals(scheme) && !"wss".equals(scheme)) {
                    Log.w(TAG, "url 只支持 ws/wss");
                    return null;
                }
                String host = u.getHost();
                int port = u.getPort() > 0 ? u.getPort() : ("wss".equals(scheme) ? 443 : 80);
                String path = u.getRawPath();
                if (path == null || path.isEmpty()) path = "/";
                if (u.getRawQuery() != null) path += "?" + u.getRawQuery();

                Socket s;
                if ("wss".equals(scheme)) {
                    SSLSocket ss = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
                    ss.connect(new InetSocketAddress(host, port), timeoutMs);
                    ss.startHandshake();
                    s = ss;
                } else {
                    s = new Socket();
                    s.connect(new InetSocketAddress(host, port), timeoutMs);
                }
                int hbMs = Math.max(5, heartbeatSec) * 1000;
                s.setSoTimeout(hbMs);

                byte[] nonce = new byte[16];
                RND.nextBytes(nonce);
                String key = java.util.Base64.getEncoder().encodeToString(nonce);
                StringBuilder req = new StringBuilder();
                req.append("GET ").append(path).append(" HTTP/1.1\r\n");
                req.append("Host: ").append(host);
                if ((port != 80 && "ws".equals(scheme)) || (port != 443 && "wss".equals(scheme)))
                    req.append(':').append(port);
                req.append("\r\n");
                req.append("Upgrade: websocket\r\n");
                req.append("Connection: Upgrade\r\n");
                req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
                req.append("Sec-WebSocket-Version: 13\r\n");
                if (token != null && !token.isEmpty())
                    req.append("Authorization: Bearer ").append(token).append("\r\n");
                req.append("\r\n");
                OutputStream os = s.getOutputStream();
                os.write(req.toString().getBytes("UTF-8"));
                os.flush();

                InputStream in = new BufferedInputStream(s.getInputStream());
                String head = readHttpHead(in);
                if (head == null || !head.startsWith("HTTP/1.1 101")) {
                    Log.w(TAG, "握手失败: " + firstLine(head));
                    try { s.close(); } catch (Throwable ignored) { }
                    return null;
                }
                WsConn c = new WsConn();
                c.mSock = s; c.mIn = in; c.mOut = os;
                return c;
            } catch (Throwable t) {
                Log.w(TAG, "connect: " + t);
                return null;
            }
        }

        private static String readHttpHead(InputStream in) throws Exception {
            /* 必须按 CRLFCRLF 判结束（HTTP 行尾是 \r\n；只找 \n\n 会读到 WebSocket 的
             * 首个数据帧里，然后卡住/超时）。 */
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            int c;
            while ((c = in.read()) >= 0) {
                bo.write(c);
                int n = bo.size();
                if (n > 16384) return null;
                if (n >= 4) {
                    byte[] a = bo.toByteArray();
                    if (a[n - 4] == '\r' && a[n - 3] == '\n'
                            && a[n - 2] == '\r' && a[n - 1] == '\n') break;
                }
                if (n >= 2) {
                    byte[] a = bo.toByteArray();
                    if (a[n - 2] == '\n' && a[n - 1] == '\n') break;
                }
            }
            return bo.toString("UTF-8");
        }

        private static String firstLine(String s) {
            if (s == null) return "(null)";
            int i = s.indexOf('\n');
            return i > 0 ? s.substring(0, i).trim() : s;
        }

        boolean sendText(String text) {
            try {
                byte[] p = text.getBytes("UTF-8");
                byte[] frame = buildFrame(0x1, p, 0, p.length);
                synchronized (mWLock) { mOut.write(frame); mOut.flush(); }
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "send: " + t);
                close();
                return false;
            }
        }

        boolean sendBinary(byte[] data) {
            try {
                byte[] frame = buildFrame(0x2, data == null ? new byte[0] : data,
                        0, data == null ? 0 : data.length);
                synchronized (mWLock) { mOut.write(frame); mOut.flush(); }
                return true;
            } catch (Throwable t) {
                close();
                return false;
            }
        }

        boolean sendPing() {
            try {
                byte[] frame = buildFrame(0x9, new byte[0], 0, 0);
                synchronized (mWLock) { mOut.write(frame); mOut.flush(); }
                return true;
            } catch (Throwable t) {
                close();
                return false;
            }
        }

        private void sendPong(byte[] payload) {
            try {
                byte[] frame = buildFrame(0xA, payload, 0, payload.length);
                synchronized (mWLock) { mOut.write(frame); mOut.flush(); }
            } catch (Throwable t) {
                close();
            }
        }

        private static byte[] buildFrame(int opcode, byte[] data, int off, int len) {
            boolean masked = true;   /* 客户端必须 mask */
            int hdr = 2 + (masked ? 4 : 0);
            if (len > 65535) hdr += 8;
            else if (len > 125) hdr += 2;
            byte[] f = new byte[hdr + len];
            f[0] = (byte) (0x80 | opcode);
            int p = 2;
            if (len <= 125) {
                f[1] = (byte) (len | (masked ? 0x80 : 0));
            } else if (len <= 65535) {
                f[1] = (byte) (126 | (masked ? 0x80 : 0));
                f[2] = (byte) ((len >> 8) & 0xFF);
                f[3] = (byte) (len & 0xFF);
                p = 4;
            } else {
                f[1] = (byte) (127 | (masked ? 0x80 : 0));
                for (int i = 0; i < 8; i++) f[2 + i] = (byte) ((long) len >> (56 - 8 * i));
                p = 10;
            }
            if (masked) {
                byte[] mk = new byte[4];
                RND.nextBytes(mk);
                System.arraycopy(mk, 0, f, p, 4);
                p += 4;
                for (int i = 0; i < len; i++) f[p + i] = (byte) (data[off + i] ^ mk[i & 3]);
            } else {
                System.arraycopy(data, off, f, p, len);
            }
            return f;
        }

        void close() {
            synchronized (mWLock) {
                if (mSock != null) {
                    try { mSock.close(); } catch (Throwable ignored) { }
                    mSock = null;
                }
            }
        }

        /** 读循环：文本帧 → Worker；ping → pong；心跳超时 → 重连；配置变更 → 重连。 */
        static final class Reader {
            private final WsConn mC;
            private final DiagConfig mCfg;

            Reader(WsConn c, DiagConfig cfg) { mC = c; mCfg = cfg; }

            void loop(Worker w) {
                ByteArrayOutputStream frag = null;
                int hbMs = Math.max(5, mCfg.heartbeatSec) * 1000;
                long lastRecv = SystemClock.uptimeMillis();
                while (true) {
                    int b0, b1;
                    try {
                        b0 = mC.mIn.read();
                        if (b0 < 0) return;
                        b1 = mC.mIn.read();
                        if (b1 < 0) return;
                    } catch (SocketTimeoutException te) {
                        long now = SystemClock.uptimeMillis();
                        if (mCfg.changed()) { Log.i(TAG, "配置已变 → 重连"); return; }
                        if (now - lastRecv > 3L * hbMs) { Log.w(TAG, "心跳超时 → 重连"); return; }
                        if (!mC.sendPing()) return;
                        continue;
                    } catch (Throwable t) {
                        return;
                    }
                    lastRecv = SystemClock.uptimeMillis();
                    int opcode = b0 & 0x0F;
                    boolean fin = (b0 & 0x80) != 0;
                    boolean masked = (b1 & 0x80) != 0;
                    long len = b1 & 0x7F;
                    try {
                        if (len == 126) {
                            len = ((mC.mIn.read() & 0xFF) << 8) | (mC.mIn.read() & 0xFF);
                        } else if (len == 127) {
                            len = 0;
                            for (int i = 0; i < 8; i++) len = (len << 8) | (mC.mIn.read() & 0xFF);
                        }
                        if (len < 0 || len > (8L << 20)) return;
                        byte[] mk = null;
                        if (masked) {
                            mk = new byte[4];
                            readFully(mC.mIn, mk, 4);
                        }
                        byte[] payload = new byte[(int) len];
                        readFully(mC.mIn, payload, (int) len);
                        if (masked && mk != null) {
                            for (int i = 0; i < payload.length; i++) payload[i] ^= mk[i & 3];
                        }
                        if (opcode == 0x8) return;                       /* close */
                        if (opcode == 0x9) { mC.sendPong(payload); continue; }
                        if (opcode == 0xA) continue;                      /* pong */
                        if (opcode == 0x1 || opcode == 0x0 || opcode == 0x2) {
                            if (opcode == 0x1 || opcode == 0x2) frag = new ByteArrayOutputStream();
                            if (frag != null) frag.write(payload);
                            if (fin) {
                                byte[] full = frag != null ? frag.toByteArray() : payload;
                                frag = null;
                                w.submit(new String(full, "UTF-8"));
                            }
                        }
                    } catch (Throwable t) {
                        return;
                    }
                }
            }

            private static void readFully(InputStream in, byte[] b, int n) throws Exception {
                int off = 0;
                while (off < n) {
                    int r = in.read(b, off, n - off);
                    if (r < 0) throw new java.io.EOFException();
                    off += r;
                }
            }
        }
    }

    private RemoteDiag() {
    }
}

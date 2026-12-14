package com.sanbuff.virtual.capture;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.SecureRandom;
import java.util.Locale;

 
public final class AgentCdpClient {
    private static final String TAG = "AgentCdp";
    private static final SecureRandom RND = new SecureRandom();

    private final LocalSocket mSock = new LocalSocket();
    private OutputStream mOut;
    private InputStream mIn;
    private volatile boolean mAlive;
    private int mId = 1;
    volatile String mPendingBodyId;
    private static int mDbg;

     
    public static AgentCdpClient apply(String ua, String platform, int w, int h,
                                int screenW, int screenH) {
        AgentCdpClient c = new AgentCdpClient();
        try {
            if (!c.connect()) {
                c.close();
                return null;
            }
            c.sendCmd("Emulation.setDeviceMetricsOverride", new JSONObject()
                    .put("width", w).put("height", h)
                    .put("deviceScaleFactor", 1)
                    .put("mobile", false)
                    .put("screenWidth", screenW).put("screenHeight", screenH));
            c.sendCmd("Emulation.setTouchEmulationEnabled", new JSONObject()
                    .put("enabled", false).put("maxTouchPoints", 0));
            c.sendCmd("Network.setUserAgentOverride", new JSONObject()
                    .put("userAgent", ua)
                    .put("platform", platform)
                    .put("acceptLanguage", "zh-CN,zh;q=0.9,en;q=0.8"));
            c.sendCmd("Page.reload", new JSONObject().put("ignoreCache", true));
            Log.w(TAG, "desktop emulation applied");
            return c;
        } catch (Throwable t) {
            Log.w(TAG, "apply 失败: " + t);
            c.close();
            return null;
        }
    }

     
    public static AgentCdpClient startCapture() {
        AgentCdpClient c = new AgentCdpClient();
        try {
            if (!c.connect()) { c.close(); return null; }
            try { c.sendCmd("Network.enable", new JSONObject()); }
            catch (Throwable t) { Log.w(TAG, "Network.enable 失败: " + t); }
            return c;
        } catch (Throwable t) {
            Log.w(TAG, "startCapture 失败: " + t);
            c.close();
            return null;
        }
    }

    public void close() {
        mAlive = false;
         
        try {
            mSock.shutdownInput();
        } catch (Throwable ignored) {
        }
        try {
            mSock.close();
        } catch (Throwable ignored) {
        }
    }

     

    private boolean connect() throws Exception {
        String name = "webview_devtools_remote_" + android.os.Process.myPid();
        String path = httpTargetPath(name);
        if (path == null) {
            Log.w(TAG, "没有 page target");
            return false;
        }
        mSock.connect(new LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT));
         
        Thread wd = watchdog(mSock, 10000, "ws handshake");
        mOut = mSock.getOutputStream();
        mIn = mSock.getInputStream();

        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: localhost\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + wsKey() + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        mOut.write(req.getBytes("UTF-8"));
        mOut.flush();

        String status = readLine();
        if (status == null || !status.contains("101")) {
            Log.w(TAG, "WS 握手失败: " + status);
            return false;
        }
        String line;
        while ((line = readLine()) != null && !line.isEmpty()) {
             
        }
        mAlive = true;
        wd.interrupt();
        Thread t = new Thread(new Reader(this), "agent-cdp-reader");
        t.setDaemon(true);
        t.start();
        Log.w(TAG, "WS connected: " + path);
        return true;
    }

     
    private static Thread watchdog(final LocalSocket s, final long ms, final String what) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                return;
            }
            Log.w(TAG, what + " timeout, closing socket");
            try {
                s.shutdownInput();
            } catch (Throwable ignored) {
            }
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }, "cdp-watchdog");
        t.setDaemon(true);
        t.start();
        return t;
    }

     
    private static String httpTargetPath(String name) {
        LocalSocket s = new LocalSocket();
        Thread wd = null;
        try {
            s.connect(new LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT));
            wd = watchdog(s, 8000, "json/list");
            Log.i(TAG, "devtools socket connected: " + name);
            OutputStream o = s.getOutputStream();
            o.write(("GET /json/list HTTP/1.1\r\nHost: localhost:9222\r\nAccept: */*\r\nConnection: keep-alive\r\n\r\n")
                    .getBytes("UTF-8"));
            o.flush();
            Log.i(TAG, "devtools GET sent");
            InputStream in = s.getInputStream();
            byte[] head = readHead(in);
            Log.i(TAG, "devtools head len=" + (head == null ? -1 : head.length));
            if (head == null) return null;
            String hs = new String(head, "UTF-8");
            int clen = -1;
            for (String ln : hs.split("\r\n")) {
                if (ln.toLowerCase(Locale.US).startsWith("content-length:")) {
                    try {
                        clen = Integer.parseInt(ln.substring(15).trim());
                    } catch (Throwable ignored) {
                    }
                }
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            if (clen >= 0) {
                byte[] b = new byte[clen];
                int off = 0;
                while (off < clen) {
                    int n = in.read(b, off, clen - off);
                    if (n <= 0) break;
                    off += n;
                }
                bo.write(b, 0, off);
            } else {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            }
            String body = new String(bo.toByteArray(), "UTF-8");
            JSONArray arr = new JSONArray(body.substring(body.indexOf('[')));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject t = arr.optJSONObject(i);
                if (t == null) continue;
                if (!"page".equals(t.optString("type", ""))) continue;
                String ws = t.optString("webSocketDebuggerUrl", "");
                int idx = ws.indexOf("/devtools/");
                if (idx >= 0) return ws.substring(idx);
                String id = t.optString("id", "");
                if (!id.isEmpty()) return "/devtools/page/" + id;
            }
        } catch (Throwable t) {
            Log.w(TAG, "json/list 失败: " + t);
        } finally {
            if (wd != null) wd.interrupt();
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static byte[] readHead(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int b = in.read();
            if (b < 0) break;
            bo.write(b);
            state = (b == '\r' && (state == 0 || state == 2)) ? state + 1
                    : (b == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
            if (state == 4) break;
        }
        return bo.size() == 0 ? null : bo.toByteArray();
    }

    private String readLine() throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        while (true) {
            int b = mIn.read();
            if (b < 0) return bo.size() == 0 ? null : new String(bo.toByteArray(), "UTF-8");
            if (b == '\n') {
                byte[] a = bo.toByteArray();
                int n = a.length;
                if (n > 0 && a[n - 1] == '\r') n--;
                return new String(a, 0, n, "UTF-8");
            }
            bo.write(b);
        }
    }

    private static String wsKey() {
        byte[] b = new byte[16];
        RND.nextBytes(b);
        return android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP);
    }

     

    private void sendCmd(String method, JSONObject params) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", mId++);
        o.put("method", method);
        o.put("params", params);
        sendFrame(1, o.toString().getBytes("UTF-8"));
    }

    private synchronized void sendFrame(int opcode, byte[] payload) throws Exception {
        if (!mAlive || mOut == null) throw new IllegalStateException("socket closed");
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(0x80 | opcode);
        int len = payload.length;
        if (len < 126) {
            b.write(0x80 | len);
        } else if (len < 65536) {
            b.write(0x80 | 126);
            b.write((len >> 8) & 0xff);
            b.write(len & 0xff);
        } else {
            b.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) b.write((int) (((long) len) >> (8 * i)) & 0xff);
        }
        byte[] mask = new byte[4];
        RND.nextBytes(mask);
        b.write(mask);
        for (int i = 0; i < len; i++) b.write(payload[i] ^ mask[i & 3]);
        mOut.write(b.toByteArray());
        mOut.flush();
    }

     

    private static final class Reader implements Runnable {
        private final AgentCdpClient mC;

        Reader(AgentCdpClient c) {
            mC = c;
        }

        @Override
        public void run() {
            try {
                while (mC.mAlive) {
                    int b0 = mC.mIn.read();
                    if (b0 < 0) break;
                    int b1 = mC.mIn.read();
                    if (b1 < 0) break;
                    int opcode = b0 & 0x0f;
                    boolean masked = (b1 & 0x80) != 0;
                    long len = b1 & 0x7f;
                    if (len == 126) {
                        len = ((long) mC.mIn.read() << 8) | mC.mIn.read();
                    } else if (len == 127) {
                        len = 0;
                        for (int i = 0; i < 8; i++) len = (len << 8) | mC.mIn.read();
                    }
                    byte[] mask = null;
                    if (masked) {
                        mask = new byte[4];
                        readFully(mC.mIn, mask);
                    }
                    byte[] payload = new byte[(int) len];
                    readFully(mC.mIn, payload);
                    if (masked) {
                        for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                    }
                    if (opcode == 9) {
                        mC.sendFrame(10, payload);
                    } else if (opcode == 8) {
                        break;
                    } else if (opcode == 1 && payload.length > 0) {
                        dispatch(new String(payload, "UTF-8"));
                    }
                }
            } catch (Throwable t) {
                 
            }
            mC.mAlive = false;
        }

         
        private void dispatch(String text) {
            try {
                JSONObject o = new JSONObject(text);
                 
                if (o.has("id") && o.has("result")) {
                    JSONObject r = o.getJSONObject("result");
                    if (r.has("body")) {
                        String id = mC.mPendingBodyId;
                        if (id != null) {
                            String body = r.optString("body", "");
                            boolean b64 = r.optBoolean("base64Encoded", false);
                            boolean trunc = false;
                            if (b64) {
                                try {
                                    byte[] raw = android.util.Base64.decode(body, android.util.Base64.DEFAULT);
                                    int n = Math.min(raw.length, 384);
                                    body = new String(raw, 0, n, "UTF-8");
                                    trunc = raw.length > n;
                                } catch (Throwable t) { body = ""; }
                            } else if (body.length() > 384) {
                                body = body.substring(0, 384);
                                trunc = true;
                            }
                            NetCdp.onBody(id, body, trunc);
                            mC.mPendingBodyId = null;
                        }
                    }
                    return;
                }
                String method = o.optString("method", "");
                if (!method.startsWith("Network.")) return;
                if (mDbg < 6) { mDbg++; Log.i(TAG, "event " + method); }
                JSONObject p = o.optJSONObject("params");
                if (p == null) return;
                String rid = p.optString("requestId", "");
                if (method.equals("Network.requestWillBeSent")) {
                    JSONObject req = p.optJSONObject("request");
                    if (req != null)
                        NetCdp.onRequest(rid, req.optString("method", ""), req.optString("url", ""));
                } else if (method.equals("Network.responseReceived")) {
                    JSONObject resp = p.optJSONObject("response");
                    if (resp != null)
                        NetCdp.onResponse(rid, resp.optInt("status", 0), resp.optString("mimeType", ""));
                } else if (method.equals("Network.loadingFinished")) {
                    long len = p.optLong("encodedDataLength", -1);
                    NetCdp.onFinished(rid, len);
                    if (len >= 0 && len <= 262144 && mC.mPendingBodyId == null) {
                        mC.mPendingBodyId = rid;
                        try {
                            mC.sendCmd("Network.getResponseBody", new JSONObject().put("requestId", rid));
                        } catch (Throwable ignored) { mC.mPendingBodyId = null; }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        private static void readFully(InputStream in, byte[] b) throws Exception {
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) throw new java.io.EOFException();
                off += n;
            }
        }
    }
}

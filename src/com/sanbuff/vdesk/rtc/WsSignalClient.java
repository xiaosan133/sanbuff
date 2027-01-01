package com.sanbuff.vdesk.rtc;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 极简 WebSocket 客户端（文本帧），只用于信令：ws:// 或 wss://host:port/path。
 * 不处理分片/压缩；收到非文本帧忽略，ping 回 pong。
 */
public final class WsSignalClient {
    private static final String TAG = "WsSignal";

    public interface Listener {
        void onOpen();

        void onText(String text);

        void onClosed(String why);
    }

    private Socket mSock;
    private OutputStream mOut;
    private Thread mRead;
    private volatile boolean mRun;
    private Listener mListener;

    public boolean connect(String url, Listener listener) {
        mListener = listener;
        try {
            boolean tls = url.startsWith("wss://");
            String rest = url.substring(tls ? 6 : 5);
            int slash = rest.indexOf('/');
            String path = slash >= 0 ? rest.substring(slash) : "/";
            String hostPort = slash >= 0 ? rest.substring(0, slash) : rest;
            String host = hostPort;
            int port = tls ? 443 : 80;
            int colon = hostPort.lastIndexOf(':');
            if (colon > 0) {
                host = hostPort.substring(0, colon);
                port = Integer.parseInt(hostPort.substring(colon + 1));
            }
            Socket s;
            if (tls) {
                /* 显式 IPv4 + 连接/握手超时：避免 DNS 返回 IPv6 且不可达时线程无限阻塞。 */
                InetAddress addr = null;
                for (InetAddress a : InetAddress.getAllByName(host)) {
                    if (a instanceof Inet4Address) { addr = a; break; }
                }
                if (addr == null) addr = InetAddress.getByName(host);
                SSLSocket ss = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
                ss.connect(new InetSocketAddress(addr, port), 5000);
                ss.setSoTimeout(8000);
                try {
                    SSLParameters p = ss.getSSLParameters();
                    p.setServerNames(Collections.singletonList(new SNIHostName(host)));
                    ss.setSSLParameters(p);
                } catch (Throwable ignored) {
                }
                ss.startHandshake();
                s = ss;
            } else {
                s = new Socket();
                s.connect(new InetSocketAddress(host, port), 5000);
            }
            s.setSoTimeout(0);
            mSock = s;
            mOut = s.getOutputStream();

            byte[] rnd = new byte[16];
            new SecureRandom().nextBytes(rnd);
            String key = Base64.getEncoder().encodeToString(rnd);
            String req = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
                    + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            mOut.write(req.getBytes("UTF-8"));
            mOut.flush();

            InputStream in = new BufferedInputStream(s.getInputStream());
            String status = readLine(in);
            if (status == null || !status.contains("101")) {
                Log.w(TAG, "握手失败: " + status);
                close();
                return false;
            }
            String h;
            while ((h = readLine(in)) != null && !h.isEmpty()) { }
            mRun = true;
            mRead = new Thread(() -> readLoop(in), "ws-signal");
            mRead.setDaemon(true);
            mRead.start();
            if (mListener != null) mListener.onOpen();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "connect 失败: " + t);
            close();
            return false;
        }
    }

    public void send(String text) {
        if (!mRun || mOut == null) return;
        try {
            byte[] data = text.getBytes("UTF-8");
            byte[] mask = new byte[4];
            new SecureRandom().nextBytes(mask);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            bo.write(0x81);
            if (data.length < 126) {
                bo.write(0x80 | data.length);
            } else if (data.length <= 0xFFFF) {
                bo.write(0x80 | 126);
                bo.write((data.length >> 8) & 0xff);
                bo.write(data.length & 0xff);
            } else {
                bo.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) bo.write((int) (((long) data.length >> (8 * i)) & 0xff));
            }
            bo.write(mask);
            for (int i = 0; i < data.length; i++) bo.write(data[i] ^ mask[i & 3]);
            synchronized (this) {
                mOut.write(bo.toByteArray());
                mOut.flush();
            }
        } catch (Throwable t) {
            Log.w(TAG, "send 失败: " + t);
            close();
        }
    }

    public void close() {
        mRun = false;
        try { if (mSock != null) mSock.close(); } catch (Throwable ignored) { }
        mSock = null;
        mOut = null;
    }

    private void readLoop(InputStream in) {
        try {
            while (mRun) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                if (b1 < 0) break;
                int op = b0 & 0x0f;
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
                if (masked) for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
                if (op == 0x8) break;
                if (op == 0x9) {
                    sendPong(data);
                    continue;
                }
                if (op == 0x1 && mListener != null) {
                    mListener.onText(new String(data, "UTF-8"));
                }
            }
        } catch (Throwable t) {
            if (mRun) Log.w(TAG, "read: " + t);
        } finally {
            mRun = false;
            if (mListener != null) mListener.onClosed("closed");
        }
    }

    private void sendPong(byte[] payload) {
        try {
            if (mOut == null) return;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            bo.write(0x8A);
            bo.write(0x80 | (payload.length & 0x7f));
            bo.write(new byte[4]);
            bo.write(payload);
            synchronized (this) {
                mOut.write(bo.toByteArray());
                mOut.flush();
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
}

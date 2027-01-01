package com.sanbuff.vdesk.rtc;

import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.PairClient;
import com.sanbuff.vdesk.cloud.PcPairStore;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import com.sanbuff.sdk.plugin.api.RpcTunnel;
import com.sanbuff.sdk.plugin.api.RpcTunnelConfig;
import com.sanbuff.sdk.plugin.api.RpcTunnelListener;

import org.json.JSONObject;
import org.webrtc.DataChannel;

import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 通用 DataChannel RPC 隧道（信令 + Peer + RtcFrameCodec/RPC 状态机）。
 * 手机端为请求发起方；PC 对端按 RTC-PROTOCOL.md v1 应答。
 */
public final class RpcTunnelImpl implements RpcTunnel, RtcPeerListener, WsSignalClient.Listener {
    private static final String TAG = "RpcTunnel";

    private final Context mCtx;
    private final RpcTunnelConfig mCfg;
    private final RpcTunnelListener mListener;
    private final String mDeviceId;
    private final String mSecret;
    private final Object mSendLock = new Object();
    private final ConcurrentHashMap<String, Integer> mStreamByCaller =
            new ConcurrentHashMap<String, Integer>();
    private final ConcurrentHashMap<Integer, String> mCallerByStream =
            new ConcurrentHashMap<Integer, String>();
    private final AtomicInteger mNextStream = new AtomicInteger(1);

    private RtcPeerImpl mPeer;
    private WsSignalClient mWs;
    private volatile boolean mRunning;
    private volatile boolean mClosed;

    public RpcTunnelImpl(Context ctx, RpcTunnelConfig cfg, RpcTunnelListener l) {
        mCtx = ctx.getApplicationContext();
        mCfg = cfg == null ? new RpcTunnelConfig() : cfg;
        mListener = l;
        mDeviceId = PcPairStore.deviceId(mCtx);
        mSecret = PcPairStore.secret(mCtx);
        HandlerThread ht = new HandlerThread("rpc-tunnel");
        ht.start();
        new Handler(ht.getLooper()).post(() -> run());
    }

    private String signalingUrl() {
        String base = AuthStore.sourceBase(mCtx);
        if (base == null || base.isEmpty()) throw new IllegalStateException("sourceBase not configured");
        String origin;
        if (base.startsWith("https://")) origin = "wss://" + base.substring(8);
        else if (base.startsWith("http://")) origin = "ws://" + base.substring(7);
        else origin = "wss://" + base;
        int cut = origin.indexOf("/agent");
        if (cut > 0) origin = origin.substring(0, cut);
        while (origin.endsWith("/")) origin = origin.substring(0, origin.length() - 1);
        String path = mCfg.signalingPath == null || mCfg.signalingPath.isEmpty()
                ? "/rtc/tunnel" : mCfg.signalingPath;
        if (!path.startsWith("/")) path = "/" + path;
        try {
            String ch = mCfg.channel == null || mCfg.channel.isEmpty() ? "main" : mCfg.channel;
            return origin + path + "?room=" + URLEncoder.encode(mDeviceId, "UTF-8")
                    + "&channel=" + URLEncoder.encode(ch, "UTF-8");
        } catch (Throwable t) {
            return origin + path + "?room=" + mDeviceId + "&channel=main";
        }
    }

    private void run() {
        RtcPeerImpl peer = null;
        WsSignalClient ws = null;
        try {
            RtcEngine.initOnce(mCtx);
            List<RtcIceServer> ice =
                    RtcEngine.toPluginIce(PairClient.turn(mCtx, AuthStore.token(mCtx)));
            if (mClosed) return;
            RtcPeerConfig cfg = new RtcPeerConfig();
            cfg.iceServers = ice;
            cfg.enableVideo = false;
            cfg.dataChannels = new String[]{mCfg.dcLabel};
            peer = RtcEngine.createPeer(mCtx, cfg, this);
            synchronized (this) {
                if (mClosed) {
                    try { peer.close(); } catch (Throwable ignored) { }
                    return;
                }
                mPeer = peer;
                mRunning = true;
            }
            String url = signalingUrl();
            Log.i(TAG, "connect signaling " + url + " ice=" + cfg.iceServers.size());
            ws = new WsSignalClient();
            synchronized (this) {
                if (mClosed) return;
                mWs = ws;
            }
            if (mClosed) {
                try { ws.close(); } catch (Throwable ignored) { }
                return;
            }
            if (!ws.connect(url, this)) {
                Log.w(TAG, "signaling connect failed");
                shutdown("signaling connect failed");
                return;
            }
            if (mClosed) {
                try { ws.close(); } catch (Throwable ignored) { }
                return;
            }
            while (mRunning && !mClosed) {
                try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
            }
        } catch (Throwable t) {
            Log.w(TAG, "run: " + t);
            if (peer != null) {
                try { peer.close(); } catch (Throwable ignored) { }
            }
            if (ws != null) {
                try { ws.close(); } catch (Throwable ignored) { }
            }
            shutdown(String.valueOf(t));
        }
    }

    private int allocStream(String id) {
        int st = mNextStream.getAndIncrement();
        if (st <= 0) st = mNextStream.getAndIncrement();
        mStreamByCaller.put(id, st);
        mCallerByStream.put(st, id);
        return st;
    }

    private void releaseStream(String id) {
        Integer st = mStreamByCaller.remove(id);
        if (st != null) mCallerByStream.remove(st);
    }

    private Integer streamOf(String id) {
        return id == null ? null : mStreamByCaller.get(id);
    }

    private boolean sendFrame(int type, int stream, byte[] payload) {
        synchronized (mSendLock) {
            RtcPeerImpl p = mPeer;
            if (p == null || mClosed) return false;
            byte[] frame = RtcFrameCodec.encode(type, stream, payload);
            return p.send(mCfg.dcLabel, frame, true);
        }
    }

    private void notifyError(String id, int code, String msg) {
        if (mListener != null) {
            try { mListener.onError(id, code, msg); } catch (Throwable ignored) { }
        }
    }

    @Override
    public boolean isOpen() {
        RtcPeerImpl p = mPeer;
        return p != null && !mClosed && p.isOpen(mCfg.dcLabel);
    }

    @Override
    public void request(String id, String method, String path,
                        Map<String, String> headers, byte[] body) {
        if (!isOpen()) {
            notifyError(id, 503, "tunnel offline");
            return;
        }
        try {
            int st = allocStream(id);
            JSONObject o = new JSONObject();
            o.put("method", method == null ? "GET" : method);
            o.put("path", path == null ? "/" : path);
            JSONObject h = new JSONObject();
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) h.put(e.getKey(), e.getValue());
            }
            o.put("headers", h);
            if (!sendFrame(RtcFrameCodec.T_REQ, st, RtcFrameCodec.utf8(o.toString()))) {
                releaseStream(id);
                notifyError(id, 503, "send failed");
                return;
            }
            if (body != null && body.length > 0) {
                int max = Math.max(1024, mCfg.maxFrame - RtcFrameCodec.HEADER_SIZE);
                for (int off = 0; off < body.length; off += max) {
                    int n = Math.min(max, body.length - off);
                    byte[] chunk = new byte[n];
                    System.arraycopy(body, off, chunk, 0, n);
                    sendFrame(RtcFrameCodec.T_REQ_BODY, st, chunk);
                }
            }
            sendFrame(RtcFrameCodec.T_REQ_END, st, null);
        } catch (Throwable t) {
            releaseStream(id);
            notifyError(id, 0, String.valueOf(t));
        }
    }

    @Override
    public void abort(String id) {
        Integer st = streamOf(id);
        if (st == null) return;
        sendFrame(RtcFrameCodec.T_ABORT, st, null);
        releaseStream(id);
    }

    @Override
    public void wsOpen(String id, String path, Map<String, String> headers) {
        if (!isOpen()) {
            notifyError(id, 503, "tunnel offline");
            return;
        }
        try {
            int st = allocStream(id);
            JSONObject o = new JSONObject();
            o.put("path", path == null ? "/" : path);
            JSONObject h = new JSONObject();
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) h.put(e.getKey(), e.getValue());
            }
            o.put("headers", h);
            if (!sendFrame(RtcFrameCodec.T_WS_OPEN, st, RtcFrameCodec.utf8(o.toString()))) {
                releaseStream(id);
                notifyError(id, 503, "send failed");
            }
        } catch (Throwable t) {
            releaseStream(id);
            notifyError(id, 0, String.valueOf(t));
        }
    }

    @Override
    public void wsSendText(String id, String text) {
        Integer st = streamOf(id);
        if (st != null) sendFrame(RtcFrameCodec.T_WS_TEXT, st, RtcFrameCodec.utf8(text));
    }

    @Override
    public void wsSendBin(String id, byte[] data) {
        Integer st = streamOf(id);
        if (st != null) sendFrame(RtcFrameCodec.T_WS_BIN, st, data == null ? new byte[0] : data);
    }

    @Override
    public void wsClose(String id, String reason) {
        Integer st = streamOf(id);
        if (st == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("code", 1000);
            o.put("reason", reason == null ? "" : reason);
            sendFrame(RtcFrameCodec.T_WS_CLOSE, st, RtcFrameCodec.utf8(o.toString()));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void sendControl(String json) {
        sendFrame(RtcFrameCodec.T_CTL, 0, RtcFrameCodec.utf8(json));
    }

    @Override
    public void close() {
        shutdown("closed by caller");
    }

    private void shutdown(String why) {
        RtcPeerImpl peer;
        WsSignalClient ws;
        synchronized (this) {
            if (mClosed) return;
            mClosed = true;
            mRunning = false;
            peer = mPeer;
            ws = mWs;
            mPeer = null;
            mWs = null;
        }
        if (ws != null) {
            try { ws.close(); } catch (Throwable ignored) { }
        }
        if (peer != null) {
            try { peer.close(); } catch (Throwable ignored) { }
        }
        mStreamByCaller.clear();
        mCallerByStream.clear();
        Log.i(TAG, "closed: " + why);
        if (mListener != null) {
            try { mListener.onClosed(why); } catch (Throwable ignored) { }
        }
    }

    /* ---------- 信令回调 ---------- */

    @Override
    public void onOpen() {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "hello");
            o.put("v", 1);
            o.put("role", "phone");
            o.put("device_id", mDeviceId);
            o.put("channel", mCfg.channel == null || mCfg.channel.isEmpty() ? "main" : mCfg.channel);
            o.put("secret", mSecret);
            sendSignal(o.toString());
            Log.i(TAG, "signaling open, hello sent");
        } catch (Throwable ignored) {
        }
        RtcPeerImpl p = mPeer;
        if (p != null) p.startOffer();
    }

    @Override
    public void onText(String text) {
        try {
            JSONObject m = new JSONObject(text);
            String t = m.optString("type", "");
            if ("answer".equals(t)) {
                RtcPeerImpl p = mPeer;
                if (p != null) p.setRemoteAnswer(m.optString("sdp", ""));
                Log.i(TAG, "answer set");
            } else if ("ice".equals(t)) {
                RtcPeerImpl p = mPeer;
                if (p != null) {
                    p.addRemoteIce(m.optString("mid", ""), m.optInt("idx", 0),
                            m.optString("candidate", ""));
                }
            } else if ("error".equals(t)) {
                Log.w(TAG, "signaling error: " + m.optString("reason", ""));
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onClosed(String why) {
        shutdown("signaling closed: " + why);
    }

    private void sendSignal(String text) {
        WsSignalClient ws = mWs;
        if (ws != null) {
            try { ws.send(text); } catch (Throwable ignored) { }
        }
    }

    /* ---------- RtcPeer 回调 ---------- */

    @Override
    public void onLocalOffer(String sdp) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "offer");
            o.put("sdp", sdp);
            sendSignal(o.toString());
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onLocalIce(String mid, int index, String candidate) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "ice");
            o.put("mid", mid == null ? "" : mid);
            o.put("idx", index);
            o.put("candidate", candidate);
            sendSignal(o.toString());
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onIceState(String state) {
        Log.i(TAG, "ice state " + state);
    }

    @Override
    public void onDcOpen(String label) {
        if (!mCfg.dcLabel.equals(label)) return;
        try {
            JSONObject o = new JSONObject();
            o.put("v", 1);
            o.put("proto", "vdesk-rtc");
            o.put("maxFrame", mCfg.maxFrame);
            sendFrame(RtcFrameCodec.T_HELLO, 0, RtcFrameCodec.utf8(o.toString()));
        } catch (Throwable ignored) {
        }
        Log.i(TAG, "data channel open label=" + label);
        if (mListener != null) {
            try { mListener.onOpen(); } catch (Throwable ignored) { }
        }
    }

    @Override
    public void onDcMessage(String label, byte[] data, boolean binary) {
        if (!mCfg.dcLabel.equals(label)) return;
        if (!binary) {
            Log.w(TAG, "ignore non-binary frame len=" + (data == null ? 0 : data.length));
            return;
        }
        RtcFrameCodec.Frame f = RtcFrameCodec.decode(data);
        if (f == null) {
            Log.w(TAG, "bad frame len=" + (data == null ? 0 : data.length));
            return;
        }
        dispatchFrame(f);
    }

    @Override
    public void onDcClosed(String label) {
        if (!mCfg.dcLabel.equals(label)) return;
        shutdown("data channel closed");
    }

    @Override
    public void onError(String message) {
        Log.w(TAG, "peer error: " + message);
    }

    private void dispatchFrame(RtcFrameCodec.Frame f) {
        try {
            String id = mCallerByStream.get(f.stream);
            switch (f.type) {
                case RtcFrameCodec.T_HELLO:
                case RtcFrameCodec.T_PONG:
                    break;
                case RtcFrameCodec.T_PING:
                    sendFrame(RtcFrameCodec.T_PONG, f.stream, null);
                    break;
                case RtcFrameCodec.T_RES_HEAD: {
                    if (id == null) break;
                    JSONObject o = new JSONObject(new String(f.payload, "UTF-8"));
                    Map<String, String> hs = new HashMap<String, String>();
                    JSONObject jh = o.optJSONObject("headers");
                    if (jh != null) {
                        Iterator<String> it = jh.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            hs.put(k, jh.optString(k, ""));
                        }
                    }
                    if (mListener != null) mListener.onResponseHead(id, o.optInt("status", 200), hs);
                    break;
                }
                case RtcFrameCodec.T_RES_BODY:
                    if (id != null && mListener != null) mListener.onResponseBody(id, f.payload);
                    break;
                case RtcFrameCodec.T_RES_END:
                    if (id != null) {
                        releaseStream(id);
                        if (mListener != null) mListener.onResponseEnd(id);
                    }
                    break;
                case RtcFrameCodec.T_ERROR: {
                    JSONObject o = new JSONObject(new String(f.payload, "UTF-8"));
                    int code = o.optInt("code", 0);
                    String msg = o.optString("message", "");
                    if (id != null) releaseStream(id);
                    if (mListener != null) mListener.onError(id == null ? "" : id, code, msg);
                    break;
                }
                case RtcFrameCodec.T_WS_OPEN_OK:
                    if (id != null && mListener != null) mListener.onWsOpenOk(id);
                    break;
                case RtcFrameCodec.T_WS_TEXT:
                    if (id != null && mListener != null) {
                        mListener.onWsData(id, new String(f.payload, "UTF-8"), null);
                    }
                    break;
                case RtcFrameCodec.T_WS_BIN:
                    if (id != null && mListener != null) mListener.onWsData(id, null, f.payload);
                    break;
                case RtcFrameCodec.T_WS_CLOSE: {
                    JSONObject o = new JSONObject(new String(f.payload, "UTF-8"));
                    int code = o.optInt("code", 1000);
                    String reason = o.optString("reason", "");
                    if (id != null) releaseStream(id);
                    if (mListener != null) mListener.onWsClose(id == null ? "" : id, code, reason);
                    break;
                }
                case RtcFrameCodec.T_CTL:
                    if (mListener != null) mListener.onControl(new String(f.payload, "UTF-8"));
                    break;
                case RtcFrameCodec.T_ABORT:
                    if (id != null) releaseStream(id);
                    break;
                default:
                    Log.w(TAG, "unknown frame type=" + f.type + " stream=" + f.stream);
                    break;
            }
        } catch (Throwable t) {
            Log.w(TAG, "dispatchFrame: " + t);
        }
    }
}

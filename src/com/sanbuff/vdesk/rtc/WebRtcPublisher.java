package com.sanbuff.vdesk.rtc;

import com.sanbuff.vdesk.media.ProjectionCapturer;

import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjection;
import android.util.Log;


import org.webrtc.CapturerObserver;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.MediaStreamTrack;
import org.webrtc.RTCStats;
import org.webrtc.RTCStatsCollectorCallback;
import org.webrtc.RTCStatsReport;
import org.webrtc.RtpCapabilities;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpTransceiver;
import org.webrtc.ScreenCapturerAndroid;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 手机作为 WebRTC 发布端：ScreenCapturerAndroid（MediaProjection）+ 硬件编码，
 * 通过注入的 Signaling 交换 offer/answer/ICE。编解码/传输全由 libwebrtc 负责，
 * 浏览器端用原生 RTCPeerConnection 接收。
 */
public final class WebRtcPublisher {
    private static final String TAG = "WebRtcPublisher";
    private static boolean sInited;

    /** DataChannel 收到的控制消息（task/agent/targets/wb.sync…）。 */
    public interface CtlHandler {
        void onCtl(String text);
    }

    public interface Signaling {
        void onOffer(String sdp);

        void onIce(String sdpMid, int sdpMLineIndex, String candidate);

        void onState(String state);

        void onError(String msg);
    }

    public static final class Ice {
        public final String url;
        public final String user;
        public final String pass;

        public Ice(String url, String user, String pass) {
            this.url = url;
            this.user = user;
            this.pass = pass;
        }
    }

    private PeerConnectionFactory mFactory;
    private EglBase mEgl;
    private PeerConnection mPc;
    private RtcPeerImpl mPeer;
    private VideoCapturer mCapturer;
    private VideoSource mSource;
    private VideoTrack mTrack;
    private SurfaceTextureHelper mSurface;
    private Signaling mSig;
    private CtlHandler mCtl;
    private DataChannel mDc;
    private boolean mClosed;

    public static synchronized void initOnce(Context ctx) {
        RtcEngine.initOnce(ctx);
    }

    /** 必须在有 mediaProjection 前台服务时调用；projectionData 是授权返回的 Intent。 */
    public boolean start(Context ctx, Intent projectionData, int width, int height, int fps,
                         List<Ice> ice, Signaling sig) {
        return start(ctx, null, projectionData, width, height, fps, ice, sig);
    }

    /** 复用已有 MediaProjection 的采集入口（projection 非空时不再消费授权 Intent）。 */
    public boolean start(Context ctx, MediaProjection projection, Intent projectionData,
                         int width, int height, int fps,
                         List<Ice> ice, Signaling sig) {
        if (projection == null && projectionData == null) {
            if (sig != null) sig.onError("缺少 MediaProjection 授权");
            return false;
        }
        mSig = sig;
        try {
            initOnce(ctx);
            List<RtcIceServer> pice = new ArrayList<RtcIceServer>();
            if (ice != null) {
                for (Ice i : ice) {
                    if (i == null || i.url == null || i.url.isEmpty()) continue;
                    pice.add(new RtcIceServer(i.url, i.user, i.pass));
                }
            }
            RtcPeerConfig pcfg = new RtcPeerConfig();
            pcfg.iceServers = pice;
            pcfg.enableVideo = true;
            pcfg.dataChannels = new String[0];
            mPeer = RtcEngine.createPeer(ctx, pcfg, new PeerListener(this));
            mEgl = mPeer.egl();
            mFactory = mPeer.factory();
            mPc = mPeer.peerConnection();

            mSurface = SurfaceTextureHelper.create("rtc-capture", mEgl.getEglBaseContext());
            mSource = mFactory.createVideoSource(true);
            if (projection != null) {
                mCapturer = new ProjectionCapturer(projection, new ProjCallback(this));
            } else {
                mCapturer = new ScreenCapturerAndroid(projectionData, new ProjCallback(this));
            }
            mCapturer.initialize(mSurface, ctx, mSource.getCapturerObserver());
            mCapturer.startCapture(width, height, fps);
            mTrack = mFactory.createVideoTrack("screen0", mSource);
            mTrack.setEnabled(true);
            RtpTransceiver tr = mPc.addTransceiver(mTrack,
                    new RtpTransceiver.RtpTransceiverInit(
                            RtpTransceiver.RtpTransceiverDirection.SEND_ONLY,
                            Collections.singletonList("screen")));
            preferH264(tr);

            /* 控制通道：转码轨之后再建 DataChannel，保持与旧 SDP m-line 顺序一致 */
            mPeer.createDataChannel("ctl", true);
            Log.i(TAG, "capture " + width + "x" + height + "@" + fps + "，创建 offer");
            mPeer.startOffer();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "启动失败", t);
            if (sig != null) sig.onError("WebRTC 启动失败: " + t);
            stop();
            return false;
        }
    }

    /** 让浏览器优先协商 H.264（走 MediaCodec 硬件编码，替代 VP8 软编）。 */
    private void preferH264(RtpTransceiver tr) {
        try {
            RtpCapabilities caps = mFactory.getRtpSenderCapabilities(
                    MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO);
            if (caps == null || caps.codecs == null || tr == null) return;
            List<RtpCapabilities.CodecCapability> h264 = new ArrayList<RtpCapabilities.CodecCapability>();
            List<RtpCapabilities.CodecCapability> rest = new ArrayList<RtpCapabilities.CodecCapability>();
            for (RtpCapabilities.CodecCapability c : caps.codecs) {
                if (c != null && "H264".equalsIgnoreCase(c.name)) h264.add(c);
                else rest.add(c);
            }
            if (h264.isEmpty()) {
                Log.w(TAG, "编码器没有 H264 能力，保持默认顺序");
                return;
            }
            h264.addAll(rest);
            tr.setCodecPreferences(h264);
            Log.i(TAG, "codec preferences: H264 优先（" + h264.size() + " 项）");
        } catch (Throwable t) {
            Log.w(TAG, "设置 codec preferences 失败: " + t);
        }
    }

    /** 外部触发一次补帧（目标切换/任务开始等画面已变但采集停住时用）。 */
    public void kick() {
        kickFrames();
    }

    /** 连接建立时补几帧（一次性）：静态屏不产新帧，否则浏览器会一直黑屏。 */
    private void kickFrames() {
        if (mSurface == null) return;
        Thread t = new Thread(new KickLoop(this), "rtc-kick");
        t.setDaemon(true);
        t.start();
    }

    private static final class KickLoop implements Runnable {
        private final WebRtcPublisher mP;

        KickLoop(WebRtcPublisher p) {
            mP = p;
        }

        @Override
        public void run() {
            for (int i = 0; i < 5 && mP.mSurface != null; i++) {
                try { mP.mSurface.forceFrame(); } catch (Throwable ignored) { }
                try { Thread.sleep(200); } catch (InterruptedException e) { return; }
            }
        }
    }

    /** 连接建立后打一次统计，确认编码器实现。 */
    private void statsOnce() {
        try {
            if (mPc != null) mPc.getStats(new StatsOnce());
        } catch (Throwable ignored) {
        }
    }

    private static final class StatsOnce implements RTCStatsCollectorCallback {
        @Override
        public void onStatsDelivered(RTCStatsReport report) {
            try {
                for (RTCStats s : report.getStatsMap().values()) {
                    String type = s.getType();
                    if (type == null) continue;
                    if (type.contains("outbound-rtp") || type.contains("media-source")
                            || type.contains("candidate")) {
                        Log.i(TAG, type + ": " + s.getMembers());
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    public void setCtlHandler(CtlHandler h) {
        mCtl = h;
    }

    /** 优先走 DataChannel；未打开返回 false，由调用方回退信令。 */
    public boolean sendCtl(String text) {
        RtcPeerImpl p = mPeer;
        if (p == null) return false;
        try {
            return p.send("ctl", text.getBytes("UTF-8"), false);
        } catch (Throwable t) {
            return false;
        }
    }

    public void onAnswer(String sdp) {
        RtcPeerImpl p = mPeer;
        if (p != null) p.setRemoteAnswer(sdp);
    }

    public void onRemoteIce(String sdpMid, int sdpMLineIndex, String candidate) {
        RtcPeerImpl p = mPeer;
        if (p != null) p.addRemoteIce(sdpMid, sdpMLineIndex, candidate);
    }

    public void stop() {
        if (mClosed) return;
        mClosed = true;
        try {
            if (mCapturer != null) {
                try { mCapturer.stopCapture(); } catch (Throwable ignored) { }
                mCapturer.dispose();
                mCapturer = null;
            }
        } catch (Throwable ignored) { }
        if (mTrack != null) { mTrack.dispose(); mTrack = null; }
        if (mSource != null) { mSource.dispose(); mSource = null; }
        if (mSurface != null) { mSurface.dispose(); mSurface = null; }
        if (mDc != null) { try { mDc.close(); } catch (Throwable ignored) { } mDc = null; }
        RtcPeerImpl peer = mPeer;
        mPeer = null;
        if (peer != null) { try { peer.close(); } catch (Throwable ignored) { } }
        mPc = null;
        mFactory = null;
        mEgl = null;
    }

    /** RtcPeerListener → 发布端回调（I/O 全走 RtcPeerImpl）。 */
    private static final class PeerListener implements RtcPeerListener {
        private final WebRtcPublisher mP;
        PeerListener(WebRtcPublisher p) { mP = p; }

        @Override
        public void onLocalOffer(String sdp) {
            if (mP.mSig != null) mP.mSig.onOffer(sdp);
        }

        @Override
        public void onLocalIce(String mid, int index, String candidate) {
            if (mP.mSig != null) mP.mSig.onIce(mid, index, candidate);
        }

        @Override
        public void onIceState(String state) {
            Log.i(TAG, "state: " + state);
            if (mP.mSig != null) mP.mSig.onState(state);
            if ("ice:CONNECTED".equals(state)) {
                mP.kickFrames();
                mP.statsOnce();
            }
        }

        @Override
        public void onDcOpen(String label) {
            Log.i(TAG, "dc " + label + " open");
        }

        @Override
        public void onDcMessage(String label, byte[] data, boolean binary) {
            if (!"ctl".equals(label)) return;
            try {
                CtlHandler h = mP.mCtl;
                if (h != null) h.onCtl(new String(data, "UTF-8"));
            } catch (Throwable t) {
                Log.w(TAG, "ctl message: " + t);
            }
        }

        @Override
        public void onDcClosed(String label) {
            Log.i(TAG, "dc " + label + " closed");
        }

        @Override
        public void onError(String message) {
            if (mP.mSig != null) mP.mSig.onError(message);
        }
    }

    /* ---------------- 回调（d8 对匿名类不友好，全部静态嵌套） ---------------- */

    private static final class DcObs implements DataChannel.Observer {
        private final WebRtcPublisher mP;

        DcObs(WebRtcPublisher p) {
            mP = p;
        }

        @Override
        public void onBufferedAmountChange(long prev) { }

        @Override
        public void onStateChange() {
            Log.i(TAG, "ctl channel state: " + (mP.mDc == null ? "null" : mP.mDc.state()));
        }

        @Override
        public void onMessage(DataChannel.Buffer buf) {
            try {
                ByteBuffer b = buf.data;
                byte[] d = new byte[b.remaining()];
                b.get(d);
                CtlHandler h = mP.mCtl;
                if (h != null) h.onCtl(new String(d, "UTF-8"));
            } catch (Throwable t) {
                Log.w(TAG, "ctl message: " + t);
            }
        }
    }

    private static final class ProjCallback extends MediaProjection.Callback {
        private final WebRtcPublisher mP;

        ProjCallback(WebRtcPublisher p) {
            mP = p;
        }

        @Override
        public void onStop() {
            if (mP.mSig != null) mP.mSig.onState("projection-stopped");
        }
    }

    private static final class OfferObserver implements SdpObserver {
        private final WebRtcPublisher mP;

        OfferObserver(WebRtcPublisher p) {
            mP = p;
        }

        @Override
        public void onCreateSuccess(SessionDescription sdp) {
            if (mP.mPc == null) return;
            if (mP.mSig != null) mP.mSig.onOffer(sdp.description);
            mP.mPc.setLocalDescription(new SetDescObserver(mP.mSig), sdp);
        }

        @Override
        public void onSetSuccess() { }

        @Override
        public void onCreateFailure(String s) {
            if (mP.mSig != null) mP.mSig.onError("createOffer: " + s);
        }

        @Override
        public void onSetFailure(String s) { }
    }

    private static final class SetDescObserver implements SdpObserver {
        private final Signaling mSig;

        SetDescObserver(Signaling sig) {
            mSig = sig;
        }

        @Override
        public void onCreateSuccess(SessionDescription sdp) { }

        @Override
        public void onSetSuccess() { }

        @Override
        public void onCreateFailure(String s) { }

        @Override
        public void onSetFailure(String s) {
            if (mSig != null) mSig.onError("setDescription: " + s);
        }
    }

    private static final class PcObserver implements PeerConnection.Observer {
        private final WebRtcPublisher mP;

        PcObserver(WebRtcPublisher p) {
            mP = p;
        }

        private void state(String s) {
            Log.i(TAG, "state: " + s);
            if (mP.mSig != null) mP.mSig.onState(s);
        }

        @Override
        public void onSignalingChange(PeerConnection.SignalingState s) { }

        @Override
        public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
            state("ice:" + s);
            if (s == PeerConnection.IceConnectionState.CONNECTED) {
                mP.kickFrames();
                mP.statsOnce();
            }
        }

        @Override
        public void onIceConnectionReceivingChange(boolean b) { }

        @Override
        public void onIceGatheringChange(PeerConnection.IceGatheringState s) {
            state("gather:" + s);
        }

        @Override
        public void onIceCandidate(IceCandidate c) {
            Log.i(TAG, "cand " + (c.sdp == null ? "" : c.sdp));
            if (mP.mSig != null) {
                mP.mSig.onIce(c.sdpMid, c.sdpMLineIndex, c.sdp);
            }
        }

        @Override
        public void onIceCandidatesRemoved(IceCandidate[] iceCandidates) { }

        @Override
        public void onAddStream(MediaStream stream) { }

        @Override
        public void onRemoveStream(MediaStream stream) { }

        @Override
        public void onDataChannel(org.webrtc.DataChannel ch) { }

        @Override
        public void onRenegotiationNeeded() { }
    }

    /** no-op 网络变化检测器：不向 ConnectivityManager 注册回调，避免华为 TooManyRequestsException。 */
    private static final class NoopNetFactory
            implements org.webrtc.NetworkChangeDetectorFactory {
        @Override
        public org.webrtc.NetworkChangeDetector create(
                org.webrtc.NetworkChangeDetector.Observer observer,
                Context context) {
            NoopNetDetector d = new NoopNetDetector(context);
            try {
                java.util.List<org.webrtc.NetworkChangeDetector.NetworkInformation> nets =
                        d.getActiveNetworkList();
                Log.i(TAG, "noop detector nets=" + nets.size());
                if (observer != null) {
                    final org.webrtc.NetworkChangeDetector.Observer obs = observer;
                    final java.util.List<org.webrtc.NetworkChangeDetector.NetworkInformation> list = nets;
                    new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                        try {
                            obs.onConnectionTypeChanged(
                                    org.webrtc.NetworkChangeDetector.ConnectionType.CONNECTION_WIFI);
                            for (org.webrtc.NetworkChangeDetector.NetworkInformation ni : list) {
                                obs.onNetworkConnect(ni);
                                Log.i(TAG, "noop connect net=" + ni.name + " handle=" + ni.handle
                                        + " ips=" + (ni.ipAddresses == null ? 0 : ni.ipAddresses.length));
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "noop report: " + t);
                        }
                    }, 500);
                }
            } catch (Throwable t) {
                Log.w(TAG, "noop detector report: " + t);
            }
            return d;
        }
    }

    private static final class NoopNetDetector
            implements org.webrtc.NetworkChangeDetector {
        private final Context mCtx;
        NoopNetDetector(Context ctx) { mCtx = ctx; }

        @Override
        public org.webrtc.NetworkChangeDetector.ConnectionType getCurrentConnectionType() {
            try {
                java.util.Enumeration<java.net.NetworkInterface> es =
                        java.net.NetworkInterface.getNetworkInterfaces();
                while (es.hasMoreElements()) {
                    java.net.NetworkInterface ni = es.nextElement();
                    if (ni != null && ni.isUp() && !ni.isLoopback()) {
                        return org.webrtc.NetworkChangeDetector.ConnectionType.CONNECTION_WIFI;
                    }
                }
            } catch (Throwable ignored) { }
            return org.webrtc.NetworkChangeDetector.ConnectionType.CONNECTION_NONE;
        }

        @Override
        public boolean supportNetworkCallback() {
            return true;
        }

        @Override
        public List<org.webrtc.NetworkChangeDetector.NetworkInformation> getActiveNetworkList() {
            List<org.webrtc.NetworkChangeDetector.NetworkInformation> out =
                    new ArrayList<org.webrtc.NetworkChangeDetector.NetworkInformation>();
            try {
                android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                        mCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm == null) return out;
                android.net.Network net = cm.getActiveNetwork();
                if (net == null) return out;
                android.net.LinkProperties lp = cm.getLinkProperties(net);
                if (lp == null) return out;
                String name = lp.getInterfaceName();
                if (name == null) name = "net";
                List<org.webrtc.NetworkChangeDetector.IPAddress> ips =
                        new ArrayList<org.webrtc.NetworkChangeDetector.IPAddress>();
                for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                    java.net.InetAddress a = la.getAddress();
                    if (a instanceof java.net.Inet4Address) {
                        ips.add(new org.webrtc.NetworkChangeDetector.IPAddress(a.getAddress()));
                    }
                }
                if (ips.isEmpty()) {
                    for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                        java.net.InetAddress a = la.getAddress();
                        if (a instanceof java.net.Inet6Address) {
                            ips.add(new org.webrtc.NetworkChangeDetector.IPAddress(a.getAddress()));
                        }
                    }
                }
                if (ips.isEmpty()) return out;
                long handle = net.getNetworkHandle();
                out.add(new org.webrtc.NetworkChangeDetector.NetworkInformation(
                        name,
                        org.webrtc.NetworkChangeDetector.ConnectionType.CONNECTION_WIFI,
                        org.webrtc.NetworkChangeDetector.ConnectionType.CONNECTION_WIFI,
                        handle,
                        ips.toArray(new org.webrtc.NetworkChangeDetector.IPAddress[0])));
            } catch (Throwable t) {
                Log.w(TAG, "NoopNetDetector.getActiveNetworkList: " + t);
            }
            Log.i(TAG, "NoopNetDetector.getActiveNetworkList -> " + out.size());
            return out;
        }

        @Override
        public void destroy() { }
    }
}

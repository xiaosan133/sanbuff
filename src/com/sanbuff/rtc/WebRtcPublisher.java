package com.sanbuff.rtc;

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
    private VideoCapturer mCapturer;
    private VideoSource mSource;
    private VideoTrack mTrack;
    private SurfaceTextureHelper mSurface;
    private Signaling mSig;
    private CtlHandler mCtl;
    private DataChannel mDc;
    private boolean mClosed;

    public static synchronized void initOnce(Context ctx) {
        if (sInited) return;
        sInited = true;
        org.webrtc.ContextUtils.initialize(ctx);
        try {
            org.webrtc.Logging.enableLogToDebugOutput(org.webrtc.Logging.Severity.LS_INFO);
        } catch (Throwable t) {
            Log.w(TAG, "native 日志不可用: " + t);
        }
        PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx)
                        .createInitializationOptions());
        Log.i(TAG, "PeerConnectionFactory 初始化完成");
    }

    /** 必须在有 mediaProjection 前台服务时调用；projectionData 是授权返回的 Intent。 */
    public boolean start(Context ctx, Intent projectionData, int width, int height, int fps,
                         List<Ice> ice, Signaling sig) {
        if (projectionData == null) {
            if (sig != null) sig.onError("缺少 MediaProjection 授权 Intent");
            return false;
        }
        mSig = sig;
        try {
            initOnce(ctx);
            mEgl = EglBase.create();
            DefaultVideoEncoderFactory enc = new DefaultVideoEncoderFactory(
                    mEgl.getEglBaseContext(), true, true);
            DefaultVideoDecoderFactory dec = new DefaultVideoDecoderFactory(
                    mEgl.getEglBaseContext());
            mFactory = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(enc)
                    .setVideoDecoderFactory(dec)
                    .createPeerConnectionFactory();

            List<PeerConnection.IceServer> servers = new ArrayList<PeerConnection.IceServer>();
            if (ice != null) {
                for (Ice i : ice) {
                    if (i == null || i.url == null || i.url.isEmpty()) continue;
                    PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(i.url);
                    if (i.user != null && !i.user.isEmpty()) b.setUsername(i.user);
                    if (i.pass != null && !i.pass.isEmpty()) b.setPassword(i.pass);
                    PeerConnection.IceServer is = b.createIceServer();
                    servers.add(is);
                    Log.i(TAG, "ice server uri=" + is.uri + " urls=" + is.urls
                            + " user=" + (is.username == null ? "null" : is.username)
                            + " passLen=" + (is.password == null ? -1 : is.password.length()));
                }
            }
            PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(servers);
            cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
            cfg.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
            cfg.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE;
            /* TURN 分配要 2 个 RTT，默认 GATHER_ONCE 可能在分配完成前就宣告结束。 */
            cfg.continualGatheringPolicy =
                    PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
            cfg.turnPortPrunePolicy = PeerConnection.PortPrunePolicy.NO_PRUNE;
            mPc = mFactory.createPeerConnection(cfg, new PcObserver(this));
            if (mPc == null) {
                if (sig != null) sig.onError("createPeerConnection 失败");
                return false;
            }

            mSurface = SurfaceTextureHelper.create("rtc-capture", mEgl.getEglBaseContext());
            mSource = mFactory.createVideoSource(true);
            mCapturer = new ScreenCapturerAndroid(projectionData, new ProjCallback(this));
            mCapturer.initialize(mSurface, ctx, mSource.getCapturerObserver());
            mCapturer.startCapture(width, height, fps);
            mTrack = mFactory.createVideoTrack("screen0", mSource);
            mTrack.setEnabled(true);
            RtpTransceiver tr = mPc.addTransceiver(mTrack,
                    new RtpTransceiver.RtpTransceiverInit(
                            RtpTransceiver.RtpTransceiverDirection.SEND_ONLY,
                            Collections.singletonList("screen")));
            preferH264(tr);

            /* 控制通道：指令/工作台事件走 DataChannel，局域网直连时不经过云端。 */
            DataChannel.Init dci = new DataChannel.Init();
            dci.ordered = true;
            mDc = mPc.createDataChannel("ctl", dci);
            mDc.registerObserver(new DcObs(this));

            Log.i(TAG, "capture " + width + "x" + height + "@" + fps + "，创建 offer");
            mPc.createOffer(new OfferObserver(this), new MediaConstraints());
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
        DataChannel dc = mDc;
        if (dc == null) return false;
        try {
            if (dc.state() != DataChannel.State.OPEN) return false;
            byte[] b = text.getBytes("UTF-8");
            return dc.send(new DataChannel.Buffer(ByteBuffer.wrap(b), false));
        } catch (Throwable t) {
            return false;
        }
    }

    public void onAnswer(String sdp) {
        if (mPc == null) return;
        mPc.setRemoteDescription(new SetDescObserver(mSig),
                new SessionDescription(SessionDescription.Type.ANSWER, sdp));
    }

    public void onRemoteIce(String sdpMid, int sdpMLineIndex, String candidate) {
        if (mPc == null) return;
        mPc.addIceCandidate(new IceCandidate(sdpMid, sdpMLineIndex, candidate));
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
        if (mPc != null) { mPc.close(); mPc = null; }
        if (mFactory != null) { mFactory.dispose(); mFactory = null; }
        if (mEgl != null) { mEgl.release(); mEgl = null; }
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
}

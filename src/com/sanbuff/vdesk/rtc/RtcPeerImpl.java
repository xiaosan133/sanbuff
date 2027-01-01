package com.sanbuff.vdesk.rtc;

import android.content.Context;
import android.util.Log;


import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 宿主通用 WebRTC Peer 实现（RtcPeer 接口 + 供 PC 工作台等宿主内部使用的 raw 句柄）。
 * 统一：factory/EglBase/RTCConfiguration/offer-answer-ICE/DataChannel 生命周期。
 */
public final class RtcPeerImpl implements RtcPeer {
    private static final String TAG = "RtcPeer";

    private final RtcPeerListener mListener;
    private final EglBase mEgl;
    private final PeerConnectionFactory mFactory;
    private final PeerConnection mPc;
    private final Map<String, DataChannel> mDcs = new HashMap<String, DataChannel>();
    private final Map<String, DcObs> mDcObs = new HashMap<String, DcObs>();
    private volatile boolean mClosed;

    public RtcPeerImpl(Context ctx, RtcPeerConfig cfg, RtcPeerListener l) {
        mListener = l;
        RtcEngine.initOnce(ctx);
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
        if (cfg != null && cfg.iceServers != null) {
            for (RtcIceServer i : cfg.iceServers) {
                if (i == null || i.url == null || i.url.isEmpty()) continue;
                PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(i.url);
                if (i.username != null && !i.username.isEmpty()) b.setUsername(i.username);
                if (i.password != null && !i.password.isEmpty()) b.setPassword(i.password);
                servers.add(b.createIceServer());
            }
        }
        PeerConnection.RTCConfiguration rcfg = new PeerConnection.RTCConfiguration(servers);
        rcfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        rcfg.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        rcfg.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE;
        rcfg.continualGatheringPolicy =
                PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
        rcfg.turnPortPrunePolicy = PeerConnection.PortPrunePolicy.NO_PRUNE;
        mPc = mFactory.createPeerConnection(rcfg, new PcObs(this));
        if (mPc == null) throw new IllegalStateException("createPeerConnection failed");
        if (cfg != null && cfg.dataChannels != null) {
            for (String label : cfg.dataChannels) {
                if (label != null && !label.isEmpty()) createDataChannel(label, true);
            }
        }
    }

    public PeerConnection peerConnection() { return mPc; }

    public EglBase egl() { return mEgl; }

    public PeerConnectionFactory factory() { return mFactory; }

    @Override
    public synchronized void createDataChannel(String label, boolean ordered) {
        if (mClosed || mPc == null || label == null || mDcs.containsKey(label)) return;
        DataChannel.Init init = new DataChannel.Init();
        init.ordered = ordered;
        DataChannel dc = mPc.createDataChannel(label, init);
        if (dc == null) return;
        dc.registerObserver(new DcObs(this, label));
        mDcs.put(label, dc);
    }

    private synchronized void attachRemoteChannel(DataChannel dc) {
        if (mClosed || dc == null) return;
        String label = dc.label();
        if (label == null) label = "";
        mDcs.put(label, dc);
        dc.registerObserver(new DcObs(this, label));
        if (dc.state() == DataChannel.State.OPEN) notifyDcOpen(label);
    }

    @Override
    public void startOffer() {
        if (mClosed || mPc == null) return;
        mPc.createOffer(new OfferObs(this), new MediaConstraints());
    }

    @Override
    public void setRemoteAnswer(String sdp) {
        if (mClosed || mPc == null || sdp == null || sdp.isEmpty()) return;
        mPc.setRemoteDescription(new NoopSdpObs(this),
                new SessionDescription(SessionDescription.Type.ANSWER, sdp));
    }

    @Override
    public void addRemoteIce(String mid, int index, String candidate) {
        if (mClosed || mPc == null || candidate == null || candidate.isEmpty()) return;
        String c = candidate.startsWith("a=") ? candidate.substring(2) : candidate;
        try {
            mPc.addIceCandidate(new IceCandidate(mid == null ? "" : mid, index, c));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public boolean send(String label, byte[] data, boolean binary) {
        DataChannel dc;
        synchronized (this) {
            dc = mDcs.get(label);
        }
        if (dc == null || dc.state() != DataChannel.State.OPEN) return false;
        try {
            return dc.send(new DataChannel.Buffer(
                    ByteBuffer.wrap(data == null ? new byte[0] : data), binary));
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public synchronized boolean isOpen(String label) {
        DataChannel dc = mDcs.get(label);
        return dc != null && dc.state() == DataChannel.State.OPEN;
    }

    @Override
    public void close() {
        if (mClosed) return;
        mClosed = true;
        List<DataChannel> dcs;
        synchronized (this) {
            dcs = new ArrayList<DataChannel>(mDcs.values());
            mDcs.clear();
        }
        for (DataChannel dc : dcs) {
            try { dc.close(); } catch (Throwable ignored) { }
        }
        try { mPc.dispose(); } catch (Throwable ignored) { }
        try { mFactory.dispose(); } catch (Throwable ignored) { }
        try { mEgl.release(); } catch (Throwable ignored) { }
    }

    private void notifyDcOpen(String label) {
        if (mListener != null) {
            try { mListener.onDcOpen(label); } catch (Throwable ignored) { }
        }
    }

    private static final class OfferObs implements SdpObserver {
        private final RtcPeerImpl mP;
        OfferObs(RtcPeerImpl p) { mP = p; }

        @Override
        public void onCreateSuccess(SessionDescription sdp) {
            if (mP.mClosed || mP.mPc == null) return;
            mP.mPc.setLocalDescription(new LocalDescObs(mP, sdp), sdp);
        }

        @Override
        public void onSetSuccess() { }

        @Override
        public void onCreateFailure(String s) {
            if (mP.mListener != null) {
                try { mP.mListener.onError("createOffer: " + s); } catch (Throwable ignored) { }
            }
        }

        @Override
        public void onSetFailure(String s) { }
    }

    private static final class LocalDescObs implements SdpObserver {
        private final RtcPeerImpl mP;
        private final SessionDescription mSdp;
        LocalDescObs(RtcPeerImpl p, SessionDescription sdp) { mP = p; mSdp = sdp; }

        @Override
        public void onCreateSuccess(SessionDescription s) { }

        @Override
        public void onSetSuccess() {
            if (mP.mListener != null) {
                try { mP.mListener.onLocalOffer(mSdp.description); } catch (Throwable ignored) { }
            }
        }

        @Override
        public void onCreateFailure(String s) { }

        @Override
        public void onSetFailure(String s) {
            if (mP.mListener != null) {
                try { mP.mListener.onError("setLocalDescription: " + s); } catch (Throwable ignored) { }
            }
        }
    }

    private static final class NoopSdpObs implements SdpObserver {
        private final RtcPeerImpl mP;
        NoopSdpObs(RtcPeerImpl p) { mP = p; }

        @Override
        public void onCreateSuccess(SessionDescription s) { }

        @Override
        public void onSetSuccess() { }

        @Override
        public void onCreateFailure(String s) { }

        @Override
        public void onSetFailure(String s) {
            if (mP.mListener != null) {
                try { mP.mListener.onError("setRemoteDescription: " + s); } catch (Throwable ignored) { }
            }
        }
    }

    private static final class PcObs implements PeerConnection.Observer {
        private final RtcPeerImpl mP;
        PcObs(RtcPeerImpl p) { mP = p; }

        private void state(String s) {
            Log.i(TAG, "state " + s);
            if (mP.mListener != null) {
                try { mP.mListener.onIceState(s); } catch (Throwable ignored) { }
            }
        }

        @Override
        public void onSignalingChange(PeerConnection.SignalingState s) {
            state("signaling:" + s);
        }

        @Override
        public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
            state("ice:" + s);
        }

        @Override
        public void onIceConnectionReceivingChange(boolean b) { }

        @Override
        public void onIceGatheringChange(PeerConnection.IceGatheringState s) {
            state("gather:" + s);
        }

        @Override
        public void onIceCandidate(IceCandidate c) {
            if (c == null || mP.mListener == null) return;
            try { mP.mListener.onLocalIce(c.sdpMid, c.sdpMLineIndex, c.sdp); }
            catch (Throwable ignored) { }
        }

        @Override
        public void onIceCandidatesRemoved(IceCandidate[] cs) { }

        @Override
        public void onAddStream(MediaStream s) { }

        @Override
        public void onRemoveStream(MediaStream s) { }

        @Override
        public void onDataChannel(DataChannel dc) {
            mP.attachRemoteChannel(dc);
        }

        @Override
        public void onRenegotiationNeeded() { }
    }

    private static final class DcObs implements DataChannel.Observer {
        private final RtcPeerImpl mP;
        private final String mLabel;
        DcObs(RtcPeerImpl p, String label) { mP = p; mLabel = label; }

        @Override
        public void onBufferedAmountChange(long l) { }

        @Override
        public void onStateChange() {
            DataChannel dc;
            synchronized (mP) {
                dc = mP.mDcs.get(mLabel);
            }
            if (dc == null) return;
            DataChannel.State st = dc.state();
            Log.i(TAG, "dc " + mLabel + " state=" + st);
            if (st == DataChannel.State.OPEN) {
                mP.notifyDcOpen(mLabel);
            } else if (st == DataChannel.State.CLOSED) {
                if (mP.mListener != null) {
                    try { mP.mListener.onDcClosed(mLabel); } catch (Throwable ignored) { }
                }
            }
        }

        @Override
        public void onMessage(DataChannel.Buffer buf) {
            try {
                byte[] b = new byte[buf.data.remaining()];
                buf.data.get(b);
                if (mP.mListener != null) {
                    try { mP.mListener.onDcMessage(mLabel, b, buf.binary); }
                    catch (Throwable ignored) { }
                }
            } catch (Throwable ignored) {
            }
        }
    }
}

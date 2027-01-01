package com.sanbuff.vdesk.rtc;

/** 通用 WebRTC Peer 回调；只使用基础类型，不泄漏 org.webrtc 类型。 */
public interface RtcPeerListener {
    void onLocalOffer(String sdp);

    void onLocalIce(String mid, int index, String candidate);

    void onIceState(String state);

    void onDcOpen(String label);

    void onDcMessage(String label, byte[] data, boolean binary);

    void onDcClosed(String label);

    void onError(String message);
}

package com.sanbuff.vdesk.rtc;

/** 通用 WebRTC Peer 控制接口（宿主实现，插件/上层只依赖本接口）。 */
public interface RtcPeer {
    void createDataChannel(String label, boolean ordered);

    void startOffer();

    void setRemoteAnswer(String sdp);

    void addRemoteIce(String mid, int index, String candidate);

    boolean send(String label, byte[] data, boolean binary);

    boolean isOpen(String label);

    void close();
}

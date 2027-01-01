package com.sanbuff.vdesk.rtc;

import java.util.ArrayList;
import java.util.List;

/** 通用 WebRTC Peer 配置。 */
public final class RtcPeerConfig {
    public List<RtcIceServer> iceServers = new ArrayList<RtcIceServer>();
    public boolean enableVideo = false;
    public String[] dataChannels = new String[0];
}

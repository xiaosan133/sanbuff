package com.sanbuff.vdesk.rtc;

/** 通用 ICE server 配置（host/plugin 边界 DTO，避免插件依赖 org.webrtc）。 */
public final class RtcIceServer {
    public final String url;
    public final String username;
    public final String password;

    public RtcIceServer(String url, String username, String password) {
        this.url = url;
        this.username = username;
        this.password = password;
    }
}

package com.sanbuff.vdesk.rtc;

/** 通用信令 WS 客户端（宿主实现；插件不直接依赖 WsSignalClient）。 */
public interface SignalClient {
    boolean send(String text);

    void close();
}

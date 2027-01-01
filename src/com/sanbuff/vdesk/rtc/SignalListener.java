package com.sanbuff.vdesk.rtc;

public interface SignalListener {
    void onOpen();

    void onText(String text);

    void onClosed(String why);
}

package com.sanbuff.ai.agent;

/** 平台无关日志：默认写 stderr，Android 宿主可安装自己的 sink。 */
public final class AgentLog {
    public interface Sink {
        void e(String tag, String msg);
        void i(String tag, String msg);
        void w(String tag, String msg);
    }

    private static volatile Sink sSink;

    public static void install(Sink sink) {
        sSink = sink;
    }

    public static void e(String tag, String msg) {
        Sink s = sSink;
        if (s != null) s.e(tag, msg);
        else System.err.println(tag + ": " + msg);
    }

    public static void i(String tag, String msg) {
        Sink s = sSink;
        if (s != null) s.i(tag, msg);
    }

    public static void w(String tag, String msg) {
        Sink s = sSink;
        if (s != null) s.w(tag, msg);
        else System.err.println(tag + ": " + msg);
    }

    private AgentLog() {
    }
}

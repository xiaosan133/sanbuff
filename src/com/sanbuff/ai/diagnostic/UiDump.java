package com.sanbuff.ai.diagnostic;

import android.os.Handler;
import android.os.Looper;

/**
 * 调试用：把目标进程内的 View 树（文本/描述）打到 logcat。
 *
 * 触发方式：debug.vdesk.dumpui=&lt;值&gt;（native 监听线程）；任意线程调用 request() 都安全。
 * 约束：d8 不接受非静态内部类 ⇒ 任务必须是 static 嵌套类。
 */
public final class UiDump {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public static void request() {
        MAIN.post(new Task());
    }

    private static final class Task implements Runnable {
        @Override
        public void run() {
            try {
                nativeDump();
            } catch (Throwable ignored) {
            }
        }
    }

    private static native void nativeDump();

    private UiDump() {
    }
}

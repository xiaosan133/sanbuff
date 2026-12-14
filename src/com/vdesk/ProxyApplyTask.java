package com.vdesk;

/** 目标进程主线程任务：把设备档案的代理再应用一次。
 *
 *  目标启动（handleBindApplication）会把 http.* 系统属性清掉、把默认 ProxySelector 重置回
 *  DefaultProxySelector。引擎在投递 BIND_APPLICATION 之后立刻 post 这个任务 ——
 *  它跑在框架处理完 rebind 之后、目标 Activity 起来之前。 */
public class ProxyApplyTask implements Runnable {

    public static volatile String sHost;
    public static volatile int sPort;
    /** 开了 WebView 指纹的应用：同一时机打开 WebView 调试端点（宿主经 devtools socket 注入 JS）。 */
    public static volatile boolean sEnableWebFp;
    /** App Zygote preload：隔离服务进程在 BIND_APPLICATION 之后补跑目标的 doPreload。 */
    public static volatile boolean sRunZygotePreload;

    public static native void nativeZygotePreload();

    @Override
    public void run() {
        if (sRunZygotePreload) {
            try {
                nativeZygotePreload();
            } catch (Throwable ignored) {
            }
        }
        if (sEnableWebFp) {
            try {
                android.webkit.WebView.setWebContentsDebuggingEnabled(true);
            } catch (Throwable ignored) {
            }
        }
        String host = sHost;
        int port = sPort;
        if (host == null || host.isEmpty() || port <= 0) return;
        try {
            java.net.ProxySelector.setDefault(new VdeskProxySelector(host, port));
        } catch (Throwable ignored) {
        }
        try {
            System.setProperty("http.proxyHost", host);
            System.setProperty("http.proxyPort", String.valueOf(port));
            System.setProperty("https.proxyHost", host);
            System.setProperty("https.proxyPort", String.valueOf(port));
        } catch (Throwable ignored) {
        }
    }
}

package com.vdesk;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.Collections;
import java.util.List;

/** 目标进程的默认 ProxySelector（引擎在 apply_target 里 setDefault 成它）。
 *
 *  为什么需要：Java 层客户端（OkHttp / HttpURLConnection）取的是
 *  ProxySelector.getDefault()，不查 ConnectivityManager；而 Android 的默认选择器读
 *  `http.proxyHost` 系统属性 —— 实测这组属性在目标启动过程中会被清掉（引擎早设无效）。
 *  直接换掉默认选择器最稳。 */
public class VdeskProxySelector extends ProxySelector {

    private final Proxy mProxy;

    public VdeskProxySelector(String host, int port) {
        mProxy = new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port));
    }

    @Override
    public List<Proxy> select(URI uri) {
        if (uri == null) {
            return Collections.singletonList(Proxy.NO_PROXY);
        }
        String h = uri.getHost();
        if (h == null || "localhost".equalsIgnoreCase(h) || "127.0.0.1".equals(h) || "::1".equals(h)) {
            return Collections.singletonList(Proxy.NO_PROXY);
        }
        return Collections.singletonList(mProxy);
    }

    @Override
    public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
        /* 代理连不上：保持安静，让调用方自己拿到异常。 */
    }
}

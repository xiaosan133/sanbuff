package com.sanbuff.vdesk.rtc;

import android.content.Context;
import android.util.Log;


import org.webrtc.EglBase;
import org.webrtc.PeerConnectionFactory;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * 宿主通用 WebRTC 底层入口：初始化（含华为 Noop NetworkMonitor）+ Peer 创建。
 * PC 工作台（WebRtcPublisher）与插件 DataChannel 隧道共用。
 */
public final class RtcEngine {
    private static final String TAG = "RtcEngine";
    private static boolean sInited;

    private RtcEngine() {
    }

    public static synchronized void initOnce(Context ctx) {
        if (sInited) return;
        sInited = true;
        org.webrtc.ContextUtils.initialize(ctx);
        try {
            org.webrtc.Logging.enableLogToDebugOutput(
                    org.webrtc.Logging.Severity.LS_INFO);
        } catch (Throwable t) {
            Log.w(TAG, "native 日志不可用: " + t);
        }
        PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx)
                        .createInitializationOptions());
        /* 华为 ROM：NetworkMonitor.registerNetworkCallback 抛 TooManyRequestsException，
         * JNI 侧未清异常直接 abort；换成不注册系统回调的 Noop Detector。 */
        try {
            org.webrtc.NetworkMonitor.getInstance()
                    .setNetworkChangeDetectorFactory(new NoopNetFactory());
            Log.i(TAG, "NetworkMonitor factory -> noop");
        } catch (Throwable t) {
            Log.w(TAG, "setNetworkChangeDetectorFactory 失败: " + t);
        }
        Log.i(TAG, "PeerConnectionFactory 初始化完成");
    }

    public static RtcPeerImpl createPeer(Context ctx, RtcPeerConfig cfg, RtcPeerListener l) {
        return new RtcPeerImpl(ctx, cfg, l);
    }

    public static List<RtcIceServer> toPluginIce(List<WebRtcPublisher.Ice> ice) {
        List<RtcIceServer> out = new ArrayList<RtcIceServer>();
        if (ice == null) return out;
        for (WebRtcPublisher.Ice i : ice) {
            if (i == null || i.url == null || i.url.isEmpty()) continue;
            out.add(new RtcIceServer(i.url, i.user, i.pass));
        }
        return out;
    }

    /* ---------- no-op 网络变化检测器（华为兼容） ---------- */

    private static final class NoopNetFactory
            implements org.webrtc.NetworkChangeDetectorFactory {
        @Override
        public org.webrtc.NetworkChangeDetector create(
                org.webrtc.NetworkChangeDetector.Observer observer,
                Context context) {
            NoopNetDetector d = new NoopNetDetector(context);
            try {
                final java.util.List<org.webrtc.NetworkChangeDetector.NetworkInformation> nets =
                        d.getActiveNetworkList();
                Log.i(TAG, "noop detector nets=" + nets.size());
                if (observer != null) {
                    final org.webrtc.NetworkChangeDetector.Observer obs = observer;
                    new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                        try {
                            obs.onConnectionTypeChanged(
                                    org.webrtc.NetworkChangeDetector.ConnectionType.CONNECTION_WIFI);
                            for (org.webrtc.NetworkChangeDetector.NetworkInformation ni : nets) {
                                obs.onNetworkConnect(ni);
                                Log.i(TAG, "noop connect net=" + ni.name + " handle=" + ni.handle);
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "noop report: " + t);
                        }
                    }, 500);
                }
            } catch (Throwable t) {
                Log.w(TAG, "noop detector report: " + t);
            }
            return d;
        }
    }

    private static final class NoopNetDetector
            implements org.webrtc.NetworkChangeDetector {
        private final Context mCtx;
        NoopNetDetector(Context ctx) { mCtx = ctx; }

        @Override
        public org.webrtc.NetworkChangeDetector.ConnectionType getCurrentConnectionType() {
            try {
                Enumeration<java.net.NetworkInterface> es =
                        java.net.NetworkInterface.getNetworkInterfaces();
                while (es.hasMoreElements()) {
                    java.net.NetworkInterface ni = es.nextElement();
                    if (ni != null && ni.isUp() && !ni.isLoopback()) {
                        return org.webrtc.NetworkChangeDetector.ConnectionType.CONNECTION_WIFI;
                    }
                }
            } catch (Throwable ignored) { }
            return org.webrtc.NetworkChangeDetector.ConnectionType.CONNECTION_NONE;
        }

        @Override
        public boolean supportNetworkCallback() {
            return true;
        }

        @Override
        public List<org.webrtc.NetworkChangeDetector.NetworkInformation> getActiveNetworkList() {
            List<org.webrtc.NetworkChangeDetector.NetworkInformation> out =
                    new ArrayList<org.webrtc.NetworkChangeDetector.NetworkInformation>();
            try {
                android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                        mCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm == null) return out;
                android.net.Network net = cm.getActiveNetwork();
                if (net == null) return out;
                android.net.LinkProperties lp = cm.getLinkProperties(net);
                if (lp == null) return out;
                String name = lp.getInterfaceName();
                if (name == null) name = "net";
                List<org.webrtc.NetworkChangeDetector.IPAddress> ips =
                        new ArrayList<org.webrtc.NetworkChangeDetector.IPAddress>();
                for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                    InetAddress a = la.getAddress();
                    if (a instanceof Inet4Address) {
                        ips.add(new org.webrtc.NetworkChangeDetector.IPAddress(a.getAddress()));
                    }
                }
                if (ips.isEmpty()) {
                    for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                        InetAddress a = la.getAddress();
                        if (a instanceof Inet6Address) {
                            ips.add(new org.webrtc.NetworkChangeDetector.IPAddress(a.getAddress()));
                        }
                    }
                }
                if (ips.isEmpty()) return out;
                long handle = net.getNetworkHandle();
                out.add(new org.webrtc.NetworkChangeDetector.NetworkInformation(
                        name,
                        org.webrtc.NetworkChangeDetector.ConnectionType.CONNECTION_WIFI,
                        org.webrtc.NetworkChangeDetector.ConnectionType.CONNECTION_WIFI,
                        handle,
                        ips.toArray(new org.webrtc.NetworkChangeDetector.IPAddress[0])));
            } catch (Throwable t) {
                Log.w(TAG, "NoopNetDetector.getActiveNetworkList: " + t);
            }
            Log.i(TAG, "NoopNetDetector.getActiveNetworkList -> " + out.size());
            return out;
        }

        @Override
        public void destroy() { }
    }
}

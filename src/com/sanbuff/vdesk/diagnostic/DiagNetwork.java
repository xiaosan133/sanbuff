package com.sanbuff.vdesk.diagnostic;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.SystemClock;
import android.util.Log;

/**
 * 网络切换即时重连：注册默认网络回调，Wi-Fi/蜂窝切换或网络恢复时立刻踢掉当前
 * WebSocket，让 RemoteDiag 马上重连（否则要等心跳 3 个周期才发现）。
 *
 * 2 秒防抖，避免切换过程中连续多次 onAvailable/onLost。
 */
final class DiagNetwork {
    private static final String TAG = "VDeskDiag";
    private static volatile boolean sStarted;
    private static volatile long sLastKick;

    static synchronized void start(Context ctx) {
        if (sStarted) return;
        sStarted = true;
        sLastKick = SystemClock.uptimeMillis();   /* 抑制注册回调引发的那次"重连" */
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
            cm.registerNetworkCallback(req, new Cb());
            Log.i(TAG, "network callback registered");
        } catch (Throwable t) {
            Log.w(TAG, "registerNetworkCallback 失败: " + t);
        }
    }

    static final class Cb extends ConnectivityManager.NetworkCallback {
        @Override public void onAvailable(Network n) { kick("onAvailable"); }
        @Override public void onLost(Network n) { kick("onLost"); }
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
            if (c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                kick("validated");
        }
    }

    private static void kick(String why) {
        long now = SystemClock.uptimeMillis();
        if (now - sLastKick < 2000) return;
        sLastKick = now;
        Log.i(TAG, "网络变化(" + why + ") → 重连");
        RemoteDiag.forceReconnect();
    }

    private DiagNetwork() {
    }
}

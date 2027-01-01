package com.sanbuff.vdesk.plugin;

import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.PcPairStore;
import com.sanbuff.vdesk.rtc.RpcTunnelImpl;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.sanbuff.sdk.plugin.api.HostApi;
import com.sanbuff.sdk.plugin.api.RpcTunnel;
import com.sanbuff.sdk.plugin.api.RpcTunnelConfig;
import com.sanbuff.sdk.plugin.api.RpcTunnelListener;

/** 宿主通用能力门面实现：注入给插件，屏蔽宿主实现类与 WebRTC 细节。 */
public final class HostApiImpl implements HostApi {
    private static final String TAG = "HostApi";
    private final Context mCtx;

    public HostApiImpl(Context c) {
        mCtx = c.getApplicationContext();
    }

    @Override
    public String deviceId() {
        return PcPairStore.deviceId(mCtx);
    }

    @Override
    public String deviceSecret() {
        return PcPairStore.secret(mCtx);
    }

    @Override
    public String accountToken() {
        return AuthStore.token(mCtx);
    }

    @Override
    public String sourceBase() {
        return AuthStore.sourceBase(mCtx);
    }

    @Override
    public void launchUi(String uiId) {
        if (uiId == null || uiId.isEmpty()) {
            Log.w(TAG, "launchUi: empty uiId");
            return;
        }
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Intent it = new Intent(mCtx, WebTunnelActivity.class);
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                it.putExtra("plugin_id", uiId);
                mCtx.startActivity(it);
            } catch (Throwable t) {
                Log.w(TAG, "launchUi " + uiId + ": " + t);
            }
        });
    }

    @Override
    public RpcTunnel openRpcTunnel(RpcTunnelConfig cfg, RpcTunnelListener listener) {
        return new RpcTunnelImpl(mCtx, cfg, listener);
    }
}

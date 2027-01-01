package com.sanbuff.vdesk.media;

import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * 进程级共享 MediaProjection 授权（录屏 / PC 工作台 / 出租复用）。
 *
 * 系统授权 Intent 只能消费一次：首次 getMediaProjection 后把 MediaProjection 存这里，
 * 后续各消费方直接复用同一个对象建各自的 VirtualDisplay；消费方停止时只释放自己的
 * VirtualDisplay，不 stop 投影（投影由这里持有，ProjectionService 保持前台）。
 * 系统回收时回调 onStop 自动清空并停掉 ProjectionService。
 */
public final class ProjectionHolder {
    private static final String TAG = "ProjectionHolder";
    private static MediaProjection sProj;
    private static Intent sConsentData;  /* 原始授权 Intent（保留给 WebRTC 回退路径） */
    private static int sConsentResult;
    private static Context sApp;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 已有可复用授权则直接返回；否则用 resultCode/data 创建一次并缓存。 */
    public static synchronized MediaProjection acquire(Context c, int resultCode, Intent data) {
        if (sProj != null) return sProj;
        if (c != null) sApp = c.getApplicationContext();
        if (c == null || resultCode == 0 || data == null) return null;
        try {
            MediaProjectionManager mpm = (MediaProjectionManager)
                    c.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm == null) return null;
            MediaProjection p = mpm.getMediaProjection(resultCode, data);
            if (p == null) return null;
            sProj = p;
            sConsentResult = resultCode;
            sConsentData = data;
            try {
                p.registerCallback(new Cb(), MAIN);
            } catch (Throwable t) {
                Log.w(TAG, "registerCallback 失败: " + t);
            }
            Log.i(TAG, "projection acquired (shared)");
            return p;
        } catch (Throwable t) {
            Log.w(TAG, "acquire 失败: " + t);
            return null;
        }
    }

    public static synchronized MediaProjection get() {
        return sProj;
    }

    public static synchronized boolean hasProjection() {
        return sProj != null;
    }

    public static synchronized int consentResultCode() {
        return sConsentResult;
    }

    public static synchronized Intent consentData() {
        return sConsentData;
    }

    /** 主动释放共享授权（停止投影并停掉 ProjectionService）。 */
    public static synchronized void stopAll() {
        MediaProjection p = sProj;
        sProj = null;
        sConsentData = null;
        sConsentResult = 0;
        if (p != null) {
            try {
                p.stop();
            } catch (Throwable ignored) {
            }
        }
        Context app = sApp;
        if (app != null) {
            try {
                app.stopService(new Intent(app, ProjectionService.class));
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class Cb extends MediaProjection.Callback {
        @Override
        public void onStop() {
            Log.w(TAG, "MediaProjection stopped by system/user");
            synchronized (ProjectionHolder.class) {
                sProj = null;
                sConsentData = null;
                sConsentResult = 0;
                Context app = sApp;
                if (app != null) {
                    try {
                        app.stopService(new Intent(app, ProjectionService.class));
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private ProjectionHolder() {
    }
}

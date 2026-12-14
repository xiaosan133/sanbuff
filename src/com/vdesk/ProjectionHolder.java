package com.vdesk;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

/**
 * 进程级持有 MediaProjection + VirtualDisplay（常驻复用）。
 *
 * 目标：授权一次，之后切目标 / Activity 重进都不再弹授权。
 * - VirtualDisplay 只创建一次；Activity 的 Surface 变化用 setSurface 切换；尺寸变化用 resize。
 * - 只有进程被杀、用户停止或系统 stop 时才需要重新授权。
 */
final class ProjectionHolder {
    private static final String TAG = "ProjectionHolder";
    private static MediaProjection sProj;
    private static VirtualDisplay sVd;   /* 投影创建，或外部私有屏（sProj=null） */
    private static int sW, sH, sDpi;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    static synchronized void setProjection(MediaProjection p) {
        sProj = p;
        if (p != null) {
            try {
                p.registerCallback(new Cb(), MAIN);
            } catch (Throwable t) {
                Log.w(TAG, "registerCallback 失败: " + t);
            }
        }
    }

    /** 有可用虚拟屏即可（不一定是 MediaProjection：也可能是私有屏）。 */
    static synchronized boolean hasProjection() {
        return sProj != null || sVd != null;
    }

    /** 挂入 SDK 私有屏（无投影）；之后 attach/setSurface 复用同一条链路。 */
    static synchronized void setExternalDisplay(VirtualDisplay vd) {
        if (sVd != null && sVd != vd) {
            try { sVd.release(); } catch (Throwable ignored) { }
        }
        sVd = vd;
    }

    static synchronized int displayId() {
        if (sVd == null || sVd.getDisplay() == null) return -1;
        return sVd.getDisplay().getDisplayId();
    }

    /** 接上（或切换）Surface；显示已存在时不重建、不重新授权。 */
    static synchronized String attach(Surface surface, int w, int h, int dpi) {
        if (sProj == null && sVd == null) return "没有 MediaProjection / 虚拟屏";
        if (surface == null || !surface.isValid()) return "Surface 无效";
        try {
            if (sVd == null) {
                sVd = sProj.createVirtualDisplay("vdesk-embed", w, h, dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                        surface, null, null);
                sW = w;
                sH = h;
                sDpi = dpi;
                Log.e(TAG, "VirtualDisplay created: " + w + "x" + h + "@" + dpi);
            } else {
                if (w != sW || h != sH || dpi != sDpi) {
                    sVd.resize(w, h, dpi);
                    sW = w;
                    sH = h;
                    sDpi = dpi;
                }
                sVd.setSurface(surface);
                Log.e(TAG, "VirtualDisplay reused, surface attached");
            }
        } catch (Throwable t) {
            return "attach 失败: " + t;
        }
        return displayId() >= 0 ? "ok" : "VirtualDisplay 为空";
    }

    /** 只换 Surface，不改显示尺寸（Activity 重新可见时用）。 */
    static synchronized String setSurface(Surface surface) {
        if (sVd == null) return "没有 VirtualDisplay";
        if (surface == null || !surface.isValid()) return "Surface 无效";
        try {
            sVd.setSurface(surface);
        } catch (Throwable t) {
            return "setSurface 失败: " + t;
        }
        return "ok";
    }

    static synchronized void detachSurface() {
        if (sVd == null) return;
        try {
            sVd.setSurface(null);
        } catch (Throwable t) {
            Log.w(TAG, "setSurface(null) 失败: " + t);
        }
    }

    static synchronized void stopAll() {
        if (sVd != null) {
            try {
                sVd.release();
            } catch (Throwable ignored) {
            }
            sVd = null;
        }
        if (sProj != null) {
            try {
                sProj.stop();
            } catch (Throwable ignored) {
            }
            sProj = null;
        }
    }

    private static final class Cb extends MediaProjection.Callback {
        @Override
        public void onStop() {
            Log.w(TAG, "MediaProjection stopped by system/user");
            synchronized (ProjectionHolder.class) {
                if (sVd != null) {
                    try {
                        sVd.release();
                    } catch (Throwable ignored) {
                    }
                    sVd = null;
                }
                sProj = null;
            }
        }
    }

    private ProjectionHolder() {
    }
}

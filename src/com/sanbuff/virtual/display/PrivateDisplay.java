package com.sanbuff.virtual.display;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.view.Surface;

import java.lang.reflect.Method;

 
public final class PrivateDisplay {
    private final VirtualDisplay mVd;

    private PrivateDisplay(VirtualDisplay vd) {
        mVd = vd;
    }

    public static PrivateDisplay create(DisplayManager dm, String name,
                                        int width, int height, int dpi,
                                        Surface surface) throws Exception {
        Method m = DisplayManager.class.getDeclaredMethod("createVirtualDisplay",
                String.class, int.class, int.class, int.class, Surface.class, int.class);
        m.setAccessible(true);
         
        VirtualDisplay vd = (VirtualDisplay) m.invoke(dm, name, width, height, dpi, surface, 0);
        if (vd == null) throw new IllegalStateException("createVirtualDisplay 返回 null");
        if (vd.getDisplay() == null) {
            vd.release();
            throw new IllegalStateException("VirtualDisplay 没有 Display");
        }
        return new PrivateDisplay(vd);
    }

    public int displayId() {
        return mVd.getDisplay() == null ? -1 : mVd.getDisplay().getDisplayId();
    }

    public VirtualDisplay raw() {
        return mVd;
    }

    public void setSurface(Surface s) {
        mVd.setSurface(s);
    }

    public void resize(int w, int h, int dpi) {
        mVd.resize(w, h, dpi);
    }

    public void release() {
        try { mVd.release(); } catch (Throwable ignored) { }
    }
}

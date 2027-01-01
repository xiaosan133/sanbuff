package com.sanbuff.vdesk.media;

import com.sanbuff.vdesk.rtc.PcWorkbenchService;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.view.Surface;

import org.webrtc.CapturerObserver;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.ThreadUtils;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSink;

/**
 * WebRTC 屏幕采集：复用已有的 MediaProjection（不消费授权 Intent）。
 * ScreenCapturerAndroid 内部会对 resultData 再调一次 getMediaProjection，与已有投影冲突；
 * 这里直接持有共享的 MediaProjection 建 AUTO_MIRROR 虚拟屏，停止时不 stop 投影（由持有者管理）。
 */
public final class ProjectionCapturer implements VideoCapturer, VideoSink {
    private static final int DISPLAY_FLAGS = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;
    private static final int DPI = 400;

    private final MediaProjection mProjection;
    private final MediaProjection.Callback mCallback;
    private int mWidth, mHeight;
    private VirtualDisplay mVirtualDisplay;
    private Surface mSurface;
    private SurfaceTextureHelper mSurfaceTextureHelper;
    private CapturerObserver mObserver;
    private boolean mCallbackRegistered;
    private boolean mDisposed;
    private long mFrames;

    public ProjectionCapturer(MediaProjection projection, MediaProjection.Callback callback) {
        mProjection = projection;
        mCallback = callback;
    }

    private void checkNotDisposed() {
        if (mDisposed) throw new RuntimeException("capturer is disposed.");
    }

    @Override
    public synchronized void initialize(SurfaceTextureHelper surfaceTextureHelper,
                                        Context applicationContext,
                                        CapturerObserver capturerObserver) {
        checkNotDisposed();
        if (capturerObserver == null) throw new RuntimeException("capturerObserver not set.");
        if (surfaceTextureHelper == null) throw new RuntimeException("surfaceTextureHelper not set.");
        mObserver = capturerObserver;
        mSurfaceTextureHelper = surfaceTextureHelper;
    }

    @Override
    public synchronized void startCapture(int width, int height, int ignoredFramerate) {
        checkNotDisposed();
        mWidth = width;
        mHeight = height;
        if (!mCallbackRegistered && mCallback != null) {
            mProjection.registerCallback(mCallback, mSurfaceTextureHelper.getHandler());
            mCallbackRegistered = true;
        }
        mObserver.onCapturerStarted(true);
        mSurfaceTextureHelper.startListening(this);
        ThreadUtils.invokeAtFrontUninterruptibly(mSurfaceTextureHelper.getHandler(),
                this::updateVirtualDisplay);
    }

    @Override
    public synchronized void stopCapture() {
        checkNotDisposed();
        ThreadUtils.invokeAtFrontUninterruptibly(mSurfaceTextureHelper.getHandler(), () -> {
            mSurfaceTextureHelper.stopListening();
            mObserver.onCapturerStopped();
            releaseDisplay();
            if (mCallbackRegistered && mCallback != null) {
                try {
                    mProjection.unregisterCallback(mCallback);
                } catch (Throwable ignored) {
                }
                mCallbackRegistered = false;
            }
            /* 不调用 mProjection.stop()：投影由共享它的持有者（PcWorkbenchService / ProjectionHolder）停止。 */
        });
    }

    @Override
    public synchronized void dispose() {
        mDisposed = true;
    }

    @Override
    public synchronized void changeCaptureFormat(int width, int height, int ignoredFramerate) {
        checkNotDisposed();
        mWidth = width;
        mHeight = height;
        if (mVirtualDisplay == null) return;
        ThreadUtils.invokeAtFrontUninterruptibly(mSurfaceTextureHelper.getHandler(),
                this::updateVirtualDisplay);
    }

    private void updateVirtualDisplay() {
        mSurfaceTextureHelper.setTextureSize(mWidth, mHeight);
        if (mVirtualDisplay == null || Build.VERSION.SDK_INT < 31) {
            createVirtualDisplay();
        } else {
            mVirtualDisplay.resize(mWidth, mHeight, DPI);
            Surface ns = new Surface(mSurfaceTextureHelper.getSurfaceTexture());
            mVirtualDisplay.setSurface(ns);
            if (mSurface != null) {
                try {
                    mSurface.release();
                } catch (Throwable ignored) {
                }
            }
            mSurface = ns;
        }
    }

    private void createVirtualDisplay() {
        releaseDisplay();
        mSurface = new Surface(mSurfaceTextureHelper.getSurfaceTexture());
        mVirtualDisplay = mProjection.createVirtualDisplay("vdesk-webrtc", mWidth, mHeight,
                DPI, DISPLAY_FLAGS, mSurface, null, null);
    }

    private void releaseDisplay() {
        if (mVirtualDisplay != null) {
            try {
                mVirtualDisplay.release();
            } catch (Throwable ignored) {
            }
            mVirtualDisplay = null;
        }
        if (mSurface != null) {
            try {
                mSurface.release();
            } catch (Throwable ignored) {
            }
            mSurface = null;
        }
    }

    @Override
    public void onFrame(VideoFrame frame) {
        mFrames++;
        mObserver.onFrameCaptured(frame);
    }

    @Override
    public boolean isScreencast() {
        return true;
    }

    public long getNumCapturedFrames() {
        return mFrames;
    }
}

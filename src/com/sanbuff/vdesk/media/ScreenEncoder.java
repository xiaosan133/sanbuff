package com.sanbuff.vdesk.media;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;

/** MediaProjection 输入 Surface → MediaCodec H.264 → (key?, Annex-B) 帧。
 *
 *  首版固定 Baseline/Main 自适应（编码器决定），输出 Annex-B：关键帧前补 SPS/PPS，
 *  浏览器 WebCodecs 不传 description，直接按 Annex-B 解。 */
public final class ScreenEncoder {
    private static final String TAG = "ScreenEncoder";
    private static final int TIMEOUT_US = 10_000;

    public interface Sink {
        void onCodec(String codec, byte[] sps, byte[] pps);
        void onFrame(byte[] data, boolean keyFrame, long ptsUs);
    }

    private MediaCodec mCodec;
    private Surface mInput;
    private Thread mThread;
    private volatile boolean mRun;
    private byte[] mSps;
    private byte[] mPps;
    private String mCodecName = "avc1.42E01E";
    private int mFrames;

    public Surface inputSurface() {
        return mInput;
    }

    /** 请求下一个输入帧编成 IDR（配合一次合成变化使用）。 */
    public void requestKeyFrame() {
        try {
            android.os.Bundle b = new android.os.Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            mCodec.setParameters(b);
        } catch (Throwable ignored) {
        }
    }

    public String start(int width, int height, int fps, int bitrate, Sink sink) {
        return startByCodec(null, width, height, fps, bitrate, sink);
    }

    /** 指定编码器（录屏需要先按 VideoCapabilities 选最大可用尺寸）。 */
    public String startByCodec(String codecName, int width, int height, int fps,
                               int bitrate, Sink sink) {
        try {
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,
                    width, height);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            mCodec = (codecName != null && !codecName.isEmpty())
                    ? MediaCodec.createByCodecName(codecName)
                    : MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            mCodec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            mInput = mCodec.createInputSurface();
            mCodec.start();
        } catch (Throwable t) {
            Log.e(TAG, "编码器启动失败: " + t, t);
            stop();
            return "编码器启动失败: " + t;
        }
        mRun = true;
        final Sink out = sink;
        mThread = new Thread(() -> drain(out), "screen-encoder");
        mThread.setDaemon(true);
        mThread.start();
        Log.i(TAG, "H.264 " + width + "x" + height + " @" + fps
                + " " + (bitrate / 1000) + "kbps");
        return "ok";
    }

    private void drain(Sink sink) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (mRun) {
            try {
                int idx = mCodec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = mCodec.getOutputFormat();
                    mSps = bytesOf(of.getByteBuffer("csd-0"));
                    mPps = bytesOf(of.getByteBuffer("csd-1"));
                    mCodecName = avcCodecString(mSps);
                    Log.i(TAG, "codec=" + mCodecName + " sps=" + (mSps == null ? 0 : mSps.length)
                            + " pps=" + (mPps == null ? 0 : mPps.length));
                    if (sink != null) sink.onCodec(mCodecName, mSps, mPps);
                    continue;
                }
                if (idx < 0) continue;
                ByteBuffer bb = mCodec.getOutputBuffer(idx);
                if (mFrames < 3) {
                    Log.i(TAG, "frame#" + mFrames + " size=" + info.size
                            + " flags=" + info.flags);
                    mFrames++;
                }
                if (bb != null && info.size > 0) {
                    byte[] data = new byte[info.size];
                    bb.position(info.offset);
                    bb.limit(info.offset + info.size);
                    bb.get(data);
                    boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    if (key && mSps != null && mPps != null) {
                        data = concat(mSps, mPps, data);
                    }
                    if (sink != null) sink.onFrame(data, key, info.presentationTimeUs);
                }
                mCodec.releaseOutputBuffer(idx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            } catch (Throwable t) {
                if (mRun) Log.w(TAG, "drain: " + t);
                break;
            }
        }
    }

    public void stop() {
        mRun = false;
        if (mThread != null) {
            try { mThread.join(800); } catch (Throwable ignored) { }
            mThread = null;
        }
        if (mCodec != null) {
            try { mCodec.stop(); } catch (Throwable ignored) { }
            try { mCodec.release(); } catch (Throwable ignored) { }
            mCodec = null;
        }
        if (mInput != null) {
            try { mInput.release(); } catch (Throwable ignored) { }
            mInput = null;
        }
    }

    private static byte[] bytesOf(ByteBuffer b) {
        if (b == null) return null;
        byte[] d = new byte[b.remaining()];
        b.get(d);
        return d;
    }

    /** SPS: [start code] nal(0x67) profile constraints level → avc1.PPCCLL */
    private static String avcCodecString(byte[] sps) {
        if (sps == null || sps.length < 8) return "avc1.42E01E";
        int i = 0;
        if (sps[0] == 0 && sps[1] == 0 && sps[2] == 1) i = 3;
        else if (sps[0] == 0 && sps[1] == 0 && sps[2] == 0 && sps[3] == 1) i = 4;
        if (i + 3 >= sps.length) return "avc1.42E01E";
        return String.format("avc1.%02X%02X%02X",
                sps[i + 1] & 0xff, sps[i + 2] & 0xff, sps[i + 3] & 0xff);
    }

    private static byte[] concat(byte[] a, byte[] b, byte[] c) {
        if (a == null) return c;
        if (b == null) return concat(a, new byte[0], c);
        byte[] out = new byte[a.length + b.length + c.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        System.arraycopy(c, 0, out, a.length + b.length, c.length);
        return out;
    }
}

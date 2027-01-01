package com.sanbuff.vdesk.media;

import com.sanbuff.vdesk.R;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Range;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.widget.Toast;

import java.io.File;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 本地录屏：复用 MediaProjection + ScreenEncoder，H.264 编码后 MediaMuxer 写 MP4。
 *  入口：桌面内置插件图标 / AI 助手页三点菜单（录屏 / 停止录屏）。 */
public class ScreenRecordService extends Service {
    private static final String TAG = "VDeskRec";
    private static final String CH = "vdesk_record";
    private static final int NID = 0x5245;
    private static final long MAX_RECORD_BYTES = 100L * 1024 * 1024;  /* 100MB 上限，防忘停录屏撑爆存储 */

    public static final String ACTION_START = "com.sanbuff.vdesk.record.START";
    public static final String ACTION_STOP = "com.sanbuff.vdesk.record.STOP";
    public static final String ACTION_STATE_CHANGED = "com.sanbuff.vdesk.record.STATE";
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_DATA = "data";
    public static final String EXTRA_OUTPUT = "output";

    private static volatile boolean sRecording;
    private static volatile String sPath = "";

    static void notifyState(Context c) {
        try {
            Intent i = new Intent(ACTION_STATE_CHANGED);
            i.setPackage(c.getPackageName());
            c.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    public static boolean isRecording() {
        return sRecording;
    }

    public static String lastPath() {
        return sPath;
    }

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private MediaProjection mProj;
    private VirtualDisplay mVd;
    private ScreenEncoder mEncoder;
    private Mp4Sink mSink;
    private int mW, mH;
    private MediaProjection.Callback mProjCb;

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                    CH, "屏幕录制", NotificationManager.IMPORTANCE_LOW));
        }
    }

    private Notification notification(String text) {
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CH)
                : new Notification.Builder(this);
        return b.setContentTitle("正在录屏")
                .setContentText(text == null ? "" : text)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true)
                .build();
    }

    private void enterForeground(String text) {
        Notification n = notification(text);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NID, n);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? "" : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopRecording();
            stopSelf();
            return START_NOT_STICKY;
        }
        enterForeground("初始化中…");
        if (ACTION_START.equals(action)) startRecording(intent);
        return START_NOT_STICKY;
    }

    private void fail(String msg) {
        Log.e(TAG, msg);
        sRecording = false;
        stopRecording();
        notifyState(this);
        stopSelf();
    }

    private void startRecording(Intent intent) {
        if (sRecording) return;
        int rc = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        String outPath = intent.getStringExtra(EXTRA_OUTPUT);
        if (outPath == null || outPath.isEmpty()) {
            outPath = defaultOutputPath(this);
        }
        MediaProjection shared = ProjectionHolder.acquire(this, rc, data);
        if (shared == null) {
            fail("缺少 MediaProjection 授权结果");
            return;
        }
        mProj = shared;
        mProjCb = new ProjCb(this);
        try {
            mProj.registerCallback(mProjCb, mMain);
        } catch (Throwable ignored) {
        }

        Point real = realScreenSize();
        int rw = real.x > 0 ? real.x : 1080;
        int rh = real.y > 0 ? real.y : 1920;
        EncChoice pick = pickEncoder(rw, rh);
        if (pick == null) {
            fail("没有可用的 H.264 编码器（屏幕 " + rw + "x" + rh + "）");
            return;
        }
        int w = pick.w, h = pick.h;
        int br = pick.bitrate;
        int dpi = getResources().getDisplayMetrics().densityDpi;
        Mp4Sink sink = new Mp4Sink(outPath, w, h, this);
        ScreenEncoder enc = new ScreenEncoder();
        String r = enc.startByCodec(pick.name, w, h, 30, br, sink);
        if (!"ok".equals(r)) {
            enc.stop();
            sink.finish();
            fail("录屏启动失败: " + r);
            return;
        }
        try {
            mVd = mProj.createVirtualDisplay("vdesk-rec", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    enc.inputSurface(), null, null);
        } catch (Throwable t) {
            enc.stop();
            sink.finish();
            fail("createVirtualDisplay: " + t);
            return;
        }
        mEncoder = enc;
        mSink = sink;
        mW = w;
        mH = h;
        sPath = outPath;
        sRecording = true;
        notifyState(this);
        enterForeground(mW + "x" + mH + " · " + new File(outPath).getName());
        Log.i(TAG, "record start " + mW + "x" + mH + " path=" + outPath);
    }

    private static final class EncChoice {
        final String name;
        final int w, h, bitrate;

        EncChoice(String name, int w, int h, int bitrate) {
            this.name = name;
            this.w = w;
            this.h = h;
            this.bitrate = bitrate;
        }
    }

    /** 在所有支持 Surface 输入的 AVC 编码器里选屏幕尺寸下能支持的最大分辨率/码率。 */
    private EncChoice pickEncoder(int rw, int rh) {
        EncChoice best = null;
        long bestArea = -1;
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (!info.isEncoder()) continue;
                try {
                    MediaCodecInfo.CodecCapabilities cc =
                            info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
                    if (!hasSurfaceInput(cc)) continue;
                    MediaCodecInfo.VideoCapabilities vc = cc.getVideoCapabilities();
                    int wa = Math.max(1, vc.getWidthAlignment());
                    int ha = Math.max(1, vc.getHeightAlignment());
                    Range<Integer> wr = vc.getSupportedWidths();
                    Range<Integer> hr = vc.getSupportedHeights();
                    int maxW = Math.min(rw, wr.getUpper());
                    int maxH = Math.min(rh, hr.getUpper());
                    double scale = Math.min((double) maxW / rw, (double) maxH / rh);
                    if (scale > 1.0) scale = 1.0;
                    int w = ((int) Math.floor(rw * scale) / wa) * wa;
                    int h = ((int) Math.floor(rh * scale) / ha) * ha;
                    while (w > 0 && h > 0 && !vc.isSizeSupported(w, h)) {
                        w -= wa;
                        h -= ha;
                    }
                    if (w <= 0 || h <= 0) continue;
                    Range<Integer> brr = vc.getBitrateRange();
                    int br = maxBitrate(w, h);
                    if (br < brr.getLower()) br = brr.getLower();
                    if (br > brr.getUpper()) br = brr.getUpper();
                    long area = (long) w * h;
                    Log.i(TAG, "avc-enc " + info.getName()
                            + " hw=" + (Build.VERSION.SDK_INT >= 29 && info.isHardwareAccelerated())
                            + " w=" + wr + " h=" + hr + " br=" + brr
                            + " -> " + w + "x" + h + " @" + br);
                    boolean hw = Build.VERSION.SDK_INT >= 29 && info.isHardwareAccelerated();
                    if (best == null || (hw && bestArea < 0)
                            || area > bestArea) {
                        best = new EncChoice(info.getName(), w, h, br);
                        bestArea = area;
                        if (hw && w == rw && h == rh) break;
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "probe encoder " + info.getName() + ": " + t);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "pickEncoder: " + t);
        }
        if (best != null) {
            Log.i(TAG, "pick encoder " + best.name + " " + best.w + "x" + best.h
                    + " @" + best.bitrate);
        }
        return best;
    }

    private static boolean hasSurfaceInput(MediaCodecInfo.CodecCapabilities cc) {
        if (cc == null || cc.colorFormats == null) return false;
        for (int f : cc.colorFormats) {
            if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) return true;
        }
        return false;
    }

    private static int maxBitrate(int w, int h) {
        /* 按分辨率给足码率，下限 8Mbps、上限 20Mbps。 */
        long px = (long) w * (long) h;
        long b = px * 30L / 4L;        /* 约 0.25 bit/pixel */
        if (b < 4_000_000L) b = 4_000_000L;
        if (b > 8_000_000L) b = 8_000_000L;
        return (int) b;
    }

    private Point realScreenSize() {
        Point p = new Point(0, 0);
        try {
            DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (d != null) d.getRealSize(p);
        } catch (Throwable t) {
            Log.w(TAG, "getRealSize: " + t);
        }
        return p;
    }

    /** 编码线程触发大小上限时投递主线程停止，避免在编码线程里 join 自己。 */
    private void postStopForLimit() {
        mMain.post(new StopTask(this));
    }

    private static final class StopTask implements Runnable {
        private final ScreenRecordService mS;

        StopTask(ScreenRecordService s) {
            mS = s;
        }

        @Override
        public void run() {
            if (!sRecording) return;
            try {
                Toast.makeText(mS.getApplicationContext(),
                        "录屏已达 100MB 上限，已自动停止", Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
            mS.stopRecording();
            mS.stopSelf();
        }
    }

    private synchronized void stopRecording() {
        boolean was = sRecording;
        sRecording = false;
        if (mVd != null) {
            try { mVd.release(); } catch (Throwable ignored) { }
            mVd = null;
        }
        if (mEncoder != null) {
            try { mEncoder.stop(); } catch (Throwable ignored) { }
            mEncoder = null;
        }
        if (mSink != null) {
            try { mSink.finish(); } catch (Throwable ignored) { }
            mSink = null;
        }
        if (mProj != null) {
            try { if (mProjCb != null) mProj.unregisterCallback(mProjCb); } catch (Throwable ignored) { }
            /* 共享授权由 ProjectionHolder 持有（留给下次录屏/PC 工作台复用），这里只释放 VirtualDisplay。 */
            mProj = null;
        }
        mProjCb = null;
        try { stopForeground(true); } catch (Throwable ignored) { }
        if (was) {
            File f = new File(sPath);
            Log.i(TAG, "record stop path=" + sPath + " size=" + (f.isFile() ? f.length() : -1));
            notifyState(this);
        }
    }

    @Override
    public void onDestroy() {
        stopRecording();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    public static File outputDir(Context c) {
        File d = new File(c.getFilesDir(), "out");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    public static String newOutputPath(Context c) {
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        return new File(outputDir(c), "vdesk_rec_" + ts + ".mp4").getAbsolutePath();
    }

    private static String defaultOutputPath(Context c) {
        return newOutputPath(c);
    }

    private static final class ProjCb extends MediaProjection.Callback {
        private final ScreenRecordService mS;

        ProjCb(ScreenRecordService s) {
            mS = s;
        }

        @Override
        public void onStop() {
            Log.w(TAG, "MediaProjection stopped by system");
            mS.stopRecording();
            mS.stopSelf();
        }
    }

    /** H.264 帧 → MP4（MediaMuxer）。ScreenEncoder 在关键帧前拼了 SPS/PPS，写 muxer 前去掉。 */
    private static final class Mp4Sink implements ScreenEncoder.Sink {
        private final String mPath;
        private final int mW, mH;
        private final ScreenRecordService mSvc;
        private MediaMuxer mMux;
        private int mTrack = -1;
        private boolean mStarted;
        private byte[] mSps, mPps;
        private long mLastPts = -1;
        private long mBytes;
        private boolean mLimitHit;

        Mp4Sink(String path, int w, int h, ScreenRecordService svc) {
            mPath = path;
            mW = w;
            mH = h;
            mSvc = svc;
        }

        @Override
        public synchronized void onCodec(String codec, byte[] sps, byte[] pps) {
            mSps = sps;
            mPps = pps;
            try {
                File f = new File(mPath);
                File dir = f.getParentFile();
                if (dir != null && !dir.isDirectory()) dir.mkdirs();
                mMux = new MediaMuxer(mPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                MediaFormat fmt = MediaFormat.createVideoFormat(
                        MediaFormat.MIMETYPE_VIDEO_AVC, mW, mH);
                fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
                if (sps != null) fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
                if (pps != null) fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
                mTrack = mMux.addTrack(fmt);
                mMux.start();
                mStarted = true;
                Log.i(TAG, "muxer started track=" + mTrack + " codec=" + codec);
            } catch (Throwable t) {
                Log.e(TAG, "muxer start: " + t);
                mStarted = false;
            }
        }

        @Override
        public synchronized void onFrame(byte[] data, boolean keyFrame, long ptsUs) {
            if (!mStarted || mMux == null || data == null || data.length == 0) return;
            try {
                byte[] sample = stripConfig(data, keyFrame);
                if (sample == null || sample.length == 0) return;
                if (mBytes + sample.length > MAX_RECORD_BYTES) {
                    if (!mLimitHit) {
                        mLimitHit = true;
                        Log.w(TAG, "达到 100MB 上限，自动停止录屏（已写 " + mBytes + " 字节）");
                        mSvc.postStopForLimit();
                    }
                    return;
                }
                long pts = ptsUs;
                if (pts <= mLastPts) pts = mLastPts + 1;
                mLastPts = pts;
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                bi.set(0, sample.length, pts,
                        keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                mMux.writeSampleData(mTrack, ByteBuffer.wrap(sample), bi);
                mBytes += sample.length;
            } catch (Throwable t) {
                Log.w(TAG, "writeSample: " + t);
            }
        }

        private byte[] stripConfig(byte[] data, boolean keyFrame) {
            if (!keyFrame || mSps == null || mPps == null) return data;
            int off = 0;
            if (data != null && startsWith(data, off, mSps)) off += mSps.length;
            if (data != null && startsWith(data, off, mPps)) off += mPps.length;
            if (off <= 0) return data;
            if (off >= data.length) return null;
            byte[] out = new byte[data.length - off];
            System.arraycopy(data, off, out, 0, out.length);
            return out;
        }

        private static boolean startsWith(byte[] data, int off, byte[] pat) {
            if (pat == null || off < 0 || off + pat.length > data.length) return false;
            for (int i = 0; i < pat.length; i++) {
                if (data[off + i] != pat[i]) return false;
            }
            return true;
        }

        synchronized void finish() {
            if (mMux != null) {
                if (mStarted) {
                    try { mMux.stop(); } catch (Throwable ignored) { }
                }
                try { mMux.release(); } catch (Throwable ignored) { }
                mMux = null;
            }
            mStarted = false;
        }
    }
}

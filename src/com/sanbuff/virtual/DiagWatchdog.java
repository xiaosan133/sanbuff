package com.sanbuff.virtual;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

 
public final class DiagWatchdog {
    private static final String TAG = "VDeskWatchdog";
    private static final long STALL_MS = 10000;
    private static final long MIN_DUMP_GAP_MS = 60000;

    private static volatile boolean sStarted;
     
    private static volatile boolean sPending;
    private static volatile long sPostAt;
    private static volatile long sLastDump;
    private static volatile boolean sDumpedThisStall;

    public static synchronized void start(Context ctx) {
        if (sStarted || ctx == null) return;
        sStarted = true;
        android.content.Context app = ctx.getApplicationContext();
        if (watchdogOff(app)) {
            Log.i(TAG, "files/watchdog_off 存在 → 不启动");
            return;
        }
        Handler h = new Handler(Looper.getMainLooper());
        Log.i(TAG, "watchdog started (stall=" + STALL_MS + "ms) proc=" + DiagCrash.procName());
        Thread t = new Thread(new W(app, h), "vdesk-watchdog");
        t.setDaemon(true);
        t.start();
    }

     
    private static boolean watchdogOff(Context app) {
        try {
            return new File(app.getFilesDir(), "watchdog_off").exists();
        } catch (Throwable t) {
            return false;
        }
    }

     
    static final class Ack implements Runnable {
        private final Handler mH;
        Ack(Handler h) { mH = h; }
        @Override public void run() {
            sPending = false;
            sDumpedThisStall = false;
        }
    }

    static final class W implements Runnable {
        private final Context mApp;
        private final Handler mH;
        W(Context app, Handler h) { mApp = app; mH = h; }

        @Override public void run() {
            Ack ack = new Ack(mH);
            while (true) {
                long now = SystemClock.uptimeMillis();
                if (!sPending) {
                    sPending = true;
                    sPostAt = now;
                    mH.post(ack);
                } else if (!sDumpedThisStall && now - sPostAt >= STALL_MS
                        && now - sLastDump >= MIN_DUMP_GAP_MS) {
                    sDumpedThisStall = true;
                    sLastDump = now;
                    dump(mApp);
                }
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            }
        }
    }

    private static void dump(Context app) {
        File dir = new File(app.getFilesDir(), "out");
        if (!dir.exists()) dir.mkdirs();
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File f = new File(dir, "anr_" + DiagCrash.safe(DiagCrash.procName())
                + "_" + Process.myPid() + "_" + ts + ".txt");
        StringBuilder sb = new StringBuilder(16384);
        sb.append("=== MAIN THREAD STALL pid=").append(Process.myPid())
          .append(" proc=").append(DiagCrash.procName())
          .append(" at=").append(ts).append(" ===\n");
        try {
            Thread main = Looper.getMainLooper().getThread();
            sb.append("main state=").append(main.getState()).append('\n');
            for (StackTraceElement ste : main.getStackTrace()) {
                sb.append("  at ").append(ste).append('\n');
            }
        } catch (Throwable t) {
            sb.append("main stack failed: ").append(t).append('\n');
        }
        sb.append("\n--- all threads ---\n");
        DiagCrash.appendThreads(sb, 512 * 1024);
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(f);
            out.write(sb.toString().getBytes("UTF-8"));
        } catch (Throwable ignored) {
        } finally {
            if (out != null) try { out.close(); } catch (Throwable ignored) { }
        }
        Log.e(TAG, "主线程卡死 → " + f);
        DiagCrash.prune(dir, "anr_", 20);
    }

    private DiagWatchdog() {
    }
}

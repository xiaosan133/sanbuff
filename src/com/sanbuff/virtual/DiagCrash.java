package com.sanbuff.virtual;

import android.content.Context;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;

 
public final class DiagCrash {
    private static volatile boolean sDone;

    public static synchronized void install(Context ctx) {
        if (sDone || ctx == null) return;
        sDone = true;
        final Context app = ctx.getApplicationContext();
        Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new H(app, prev));
        Log.i("VDeskCrash", "uncaught handler installed proc=" + procName());
    }

     
    static final class H implements Thread.UncaughtExceptionHandler {
        private final Context mApp;
        private final Thread.UncaughtExceptionHandler mPrev;

        H(Context app, Thread.UncaughtExceptionHandler prev) {
            mApp = app;
            mPrev = prev;
        }

        @Override public void uncaughtException(Thread t, Throwable e) {
            try {
                write(mApp, t, e);
            } catch (Throwable ignored) {
            }
            if (mPrev != null) {
                mPrev.uncaughtException(t, e);
            } else {
                Process.killProcess(Process.myPid());
                System.exit(10);
            }
        }
    }

    private static void write(Context app, Thread t, Throwable e) {
        File dir = new File(app.getFilesDir(), "out");
        if (!dir.exists()) dir.mkdirs();
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String proc = procName();
        File f = new File(dir, "jcrash_" + safe(proc) + "_" + Process.myPid() + "_" + ts + ".txt");
        StringBuilder sb = new StringBuilder(16384);
        sb.append("=== JAVA CRASH pid=").append(Process.myPid())
          .append(" proc=").append(proc)
          .append(" thread=").append(t == null ? "?" : t.getName())
          .append(" time=").append(ts).append(" ===\n");
        sb.append("exception: ").append(e).append("\n");
        java.io.StringWriter sw = new java.io.StringWriter();
        e.printStackTrace(new java.io.PrintWriter(sw));
        sb.append(sw.toString()).append("\n--- all threads ---\n");
        appendThreads(sb, 512 * 1024);
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(f);
            out.write(sb.toString().getBytes("UTF-8"));
        } catch (Throwable ignored) {
        } finally {
            if (out != null) try { out.close(); } catch (Throwable ignored) { }
        }
        prune(dir, "jcrash_", 20);
    }

     
    static void appendThreads(StringBuilder sb, int cap) {
        try {
            Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
            for (Map.Entry<Thread, StackTraceElement[]> en : all.entrySet()) {
                if (sb.length() > cap) { sb.append("... (truncated)\n"); break; }
                Thread th = en.getKey();
                sb.append("\n[").append(th.getName()).append("] id=").append(th.getId())
                  .append(" state=").append(th.getState()).append('\n');
                for (StackTraceElement ste : en.getValue()) {
                    sb.append("  at ").append(ste).append('\n');
                    if (sb.length() > cap) break;
                }
            }
        } catch (Throwable t) {
            sb.append("(thread dump failed: ").append(t).append(")\n");
        }
    }

    static String procName() {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream("/proc/self/cmdline");
            byte[] b = new byte[256];
            int n = in.read(b);
            if (n <= 0) return "?";
            int e2 = 0;
            while (e2 < n && b[e2] != 0) e2++;
            return new String(b, 0, e2, "UTF-8");
        } catch (Throwable t) {
            return "?";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    static String safe(String s) {
        StringBuilder sb = new StringBuilder(s == null ? "?" : s);
        for (int i = 0; i < sb.length(); i++) {
            char c = sb.charAt(i);
            if (c == ':' || c == '/' || c == '\\' || c == ' ') sb.setCharAt(i, '_');
        }
        return sb.length() > 60 ? sb.substring(0, 60) : sb.toString();
    }

     
    static void prune(File dir, String prefix, int keep) {
        try {
            File[] fs = dir.listFiles();
            if (fs == null) return;
            java.util.ArrayList<File> hit = new java.util.ArrayList<>();
            for (File f : fs) if (f.isFile() && f.getName().startsWith(prefix)) hit.add(f);
            if (hit.size() <= keep) return;
             
            for (int i = 0; i < hit.size(); i++) {
                for (int j = i + 1; j < hit.size(); j++) {
                    if (hit.get(j).lastModified() > hit.get(i).lastModified()) {
                        File tmp = hit.get(i); hit.set(i, hit.get(j)); hit.set(j, tmp);
                    }
                }
            }
            for (int i = keep; i < hit.size(); i++) hit.get(i).delete();
        } catch (Throwable ignored) {
        }
    }

    private DiagCrash() {
    }
}

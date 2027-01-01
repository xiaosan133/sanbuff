package com.sanbuff.vdesk.diagnostic;

import android.content.Context;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * 引擎版本目录的自动回滚（主进程，10s 巡检）。
 *
 * 判据：
 *   切换（current.json 的 since）后的 10 分钟内，如果**有子进程启动过**、
 *   但该版本 30s 后仍没有任何 `boot_ok.<ver>.<pid>` 标记（EngineSoLoader 加载成功才写），
 *   累计 2 次 → 删除 current.json，回滚到 APK 内置引擎；同时写 rollback 记录。
 *
 * 这样新引擎在未知机型上"加载即崩/起不来"时不会把目标永久卡死。
 */
final class EngineGuard {
    private static final String TAG = "EngineGuard";
    private static final long WINDOW_SEC = 600;
    private static final long GRACE_SEC = 30;
    private static final int FAIL_LIMIT = 2;

    private static volatile boolean sStarted;

    static synchronized void start(Context ctx) {
        if (sStarted) return;
        sStarted = true;
        Log.i(TAG, "started（10s 巡检）");
        Thread t = new Thread(new W(ctx.getApplicationContext()), "engine-guard");
        t.setDaemon(true);
        t.start();
    }

    static final class W implements Runnable {
        private final Context mCtx;
        W(Context c) { mCtx = c; }

        @Override public void run() {
            while (true) {
                try { check(mCtx); } catch (Throwable t) { Log.w(TAG, "check: " + t); }
                try { Thread.sleep(10000); } catch (InterruptedException e) { return; }
            }
        }
    }

    private static void check(Context ctx) {
        File sdk = new File(ctx.getFilesDir(), "sdk");
        File ptr = new File(sdk, "current.json");
        if (!ptr.isFile()) { clearFail(sdk); return; }
        JSONObject o = readJson(ptr);
        if (o == null) return;
        String ver = o.optString("version", "").trim();
        long since = o.optLong("since", 0);
        if (ver.isEmpty() || since <= 0) return;
        long now = System.currentTimeMillis() / 1000;
        boolean marker = hasBootMarker(sdk, ver, since);
        boolean child = childStartedAfter(since);
        Log.d(TAG, "check ver=" + ver + " age=" + (now - since) + "s marker=" + marker
                + " child=" + child);
        if (now - since > WINDOW_SEC) { clearFail(sdk); return; }
        if (now - since < GRACE_SEC) return;
        if (marker) { clearFail(sdk); return; }
        if (!child) return;      /* 还没拉起过目标进程，不判 */

        File f = new File(sdk, "guard_fail." + ver);
        int n = readInt(f) + 1;
        writeInt(f, n);
        Log.w(TAG, "版本 " + ver + " 无启动成功标记（fail=" + n + "/" + FAIL_LIMIT + "）");
        if (n >= FAIL_LIMIT) {
            try {
                ptr.delete();
                File rec = new File(sdk, "rollback_" + ver + "_" + now + ".txt");
                FileOutputStream out = new FileOutputStream(rec);
                out.write(("version=" + ver + "\nsince=" + since + "\nnow=" + now
                        + "\nreason=no boot_ok marker\n").getBytes("UTF-8"));
                out.close();
            } catch (Throwable ignored) { }
            clearFail(sdk);
            Log.e(TAG, "已回滚到 APK 内置引擎（删除 current.json）");
        }
    }

    private static boolean hasBootMarker(File sdk, String ver, long since) {
        File[] fs = sdk.listFiles();
        if (fs == null) return false;
        String prefix = "boot_ok." + ver + ".";
        for (File f : fs) {
            if (!f.isFile() || !f.getName().startsWith(prefix)) continue;
            if (f.lastModified() >= since * 1000) return true;
        }
        return false;
    }

    /** 是否有本 uid 的子进程在 since（epoch 秒）之后启动。 */
    private static boolean childStartedAfter(long since) {
        int uid = Process.myUid();
        int me = Process.myPid();
        double uptime = SystemClock.elapsedRealtime() / 1000.0;
        /* since 是 wall-clock epoch，/proc 的 starttime 是 uptime 域 ⇒ 换算后再比。 */
        double nowEpoch = System.currentTimeMillis() / 1000.0;
        double sinceUptime = uptime - (nowEpoch - since);
        if (sinceUptime < 0) sinceUptime = 0;
        File[] ps = new File("/proc").listFiles();
        if (ps == null) return false;
        for (File d : ps) {
            if (!isDigits(d.getName())) continue;
            int pid;
            try { pid = Integer.parseInt(d.getName()); } catch (Throwable t) { continue; }
            if (pid == me) continue;
            String base = "/proc/" + pid;
            /* 池/stub 进程 cmdline 可能被伪装成目标包名（不再带 ':'）⇒ 只按 uid 认。 */
            String status = readSmall(base + "/status", 4096);
            if (status == null || !uidMatches(status, uid)) continue;
            String stat = readSmall(base + "/stat", 2048);
            long ticks = startTicks(stat);
            if (ticks <= 0) continue;
            double startSec = ticks / 100.0;   /* starttime 本身就是"自开机起的秒数" */
            if (startSec >= sinceUptime - 2) return true;
        }
        return false;
    }

    /** /proc/pid/stat 第 22 项 starttime（`(comm)` 之后按空白切）。 */
    private static long startTicks(String stat) {
        if (stat == null) return 0;
        int rp = stat.lastIndexOf(')');
        if (rp < 0) return 0;
        String[] t = stat.substring(rp + 1).trim().split("\\s+");
        try { return t.length > 19 ? Long.parseLong(t[19]) : 0; }
        catch (Throwable e) { return 0; }
    }

    private static boolean uidMatches(String status, int uid) {
        int i = status.indexOf("Uid:");
        if (i < 0) return false;
        int e = status.indexOf('\n', i);
        String u = e < 0 ? status.substring(i + 4) : status.substring(i + 4, e);
        try { return Integer.parseInt(u.trim().split("\\s+")[0]) == uid; }
        catch (Throwable t) { return false; }
    }

    private static JSONObject readJson(File f) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] b = new byte[2048];
            int n = in.read(b);
            return n <= 0 ? null : new JSONObject(new String(b, 0, n, "UTF-8"));
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static String readSmall(String path, int cap) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(path);
            byte[] b = new byte[cap];
            int n = in.read(b);
            return n <= 0 ? "" : new String(b, 0, n, "UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static int readInt(File f) {
        try {
            if (!f.isFile()) return 0;
            FileInputStream in = new FileInputStream(f);
            byte[] b = new byte[32];
            int n = in.read(b);
            in.close();
            return n <= 0 ? 0 : Integer.parseInt(new String(b, 0, n, "UTF-8").trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void writeInt(File f, int v) {
        try { new FileOutputStream(f).write(String.valueOf(v).getBytes("UTF-8")); }
        catch (Throwable ignored) { }
    }

    private static void clearFail(File sdk) {
        try {
            File[] fs = sdk.listFiles();
            if (fs == null) return;
            for (File f : fs) if (f.getName().startsWith("guard_fail.")) f.delete();
        } catch (Throwable ignored) { }
    }

    private static boolean isDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private EngineGuard() {
    }
}

package com.sanbuff.vdesk.cloud;

import com.sanbuff.vdesk.ui.UpdateActivity;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;


import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 宿主 APK 强制更新：启动时查云端版本清单，force/min_supported 命中就拦截主界面，
 * 下载并校验 sha256 后交给系统安装器。安装仍需用户在系统界面确认（普通应用无法静默装）。
 */
public final class AppUpdater {
    private static final String TAG = "AppUpdate";
    static final String DIR = "update";
    static final String STATE = "state.json";
    static final String APK = "vdesk.apk";
    static final String PART = "vdesk.apk.part";

    /** 查询节流下限：清单里的 check_after 更小时也不至于每次 resume 都打一次。 */
    private static final long MIN_CHECK_SEC = 120;

    private static boolean sChecking;

    private AppUpdater() {
    }

    static File dir(Context c) {
        File d = new File(c.getFilesDir(), DIR);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static File stateFile(Context c) {
        return new File(dir(c), STATE);
    }

    public static File apkFile(Context c) {
        return new File(dir(c), APK);
    }

    public static File partFile(Context c) {
        return new File(dir(c), PART);
    }

    public static int currentVersionCode(Context c) {
        try {
            return c.getPackageManager()
                    .getPackageInfo(c.getPackageName(), 0).versionCode;
        } catch (Throwable t) {
            return 0;
        }
    }

    public static String currentVersionName(Context c) {
        try {
            return c.getPackageManager()
                    .getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "";
        }
    }

    /** 云端 agent base；未登录/未配置时回落到正式域名，保证强制更新不依赖登录态。 */
    public static String base(Context c) {
        String b = AuthStore.sourceBase(c);
        if (b.isEmpty()) b = "https://api.sanbuff.com/agent";
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b;
    }

    public static JSONObject readState(Context c) {
        try {
            File f = stateFile(c);
            if (!f.isFile()) return null;
            return new JSONObject(readText(f));
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeState(Context c, JSONObject o) {
        try {
            FileOutputStream out = new FileOutputStream(stateFile(c));
            try {
                out.write(o.toString().getBytes("UTF-8"));
            } finally {
                out.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 当前缓存清单是否要求更新（force 或低于 min_supported），并排除用户已“稍后”的版本。 */
    public static boolean needs(Context c, JSONObject st) {
        if (st == null) return false;
        int cur = currentVersionCode(c);
        int vc = st.optInt("version_code", 0);
        if (vc <= cur) return false;
        boolean force = st.optBoolean("force", false)
                || cur < st.optInt("min_supported", 0);
        if (!force && st.optInt("ignored", 0) == vc) return false;
        return true;
    }

    public static boolean forced(Context c, JSONObject st) {
        if (st == null) return false;
        int cur = currentVersionCode(c);
        return st.optBoolean("force", false)
                || cur < st.optInt("min_supported", 0);
    }

    /** 主界面启动门：命中返回 true 并已拉起 UpdateActivity，调用方应 finish。 */
    public static boolean gate(Activity a) {
        JSONObject st = readState(a);
        if (!needs(a, st)) {
            cleanupIfCurrent(a, st);
            return false;
        }
        startUpdate(a, st);
        a.finish();
        return true;
    }

    /** 已追平清单版本后清掉下载残留（安装成功后进程会被系统杀掉，只能下次启动清）。 */
    static void cleanupIfCurrent(Context c, JSONObject st) {
        if (st == null || st.optInt("version_code", 0) > currentVersionCode(c)) return;
        File apk = apkFile(c);
        File part = partFile(c);
        if (apk.isFile()) apk.delete();
        if (part.isFile()) part.delete();
    }

    /** 前台常驻时每 10 分钟复查一次（服务端 check_after 仍会节流）。 */
    public static void startWatch(final Context context) {
        final Context c = context.getApplicationContext();
        final Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                checkAsync(c);
                h.postDelayed(this, 10 * 60 * 1000L);
            }
        }, 10 * 60 * 1000L);
    }

    static void startUpdate(Context c, JSONObject st) {
        Intent i = new Intent(c, UpdateActivity.class);
        i.putExtra("version_code", st.optInt("version_code", 0));
        i.putExtra("version_name", st.optString("version_name", ""));
        i.putExtra("notes", st.optString("notes", ""));
        i.putExtra("sha256", st.optString("sha256", ""));
        i.putExtra("size", st.optLong("size", 0));
        i.putExtra("force", st.optBoolean("force", false)
                || currentVersionCode(c) < st.optInt("min_supported", 0));
        i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (!(c instanceof Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(i);
    }

    public static void markIgnored(Context c, int versionCode) {
        JSONObject st = readState(c);
        if (st == null) return;
        try {
            st.put("ignored", versionCode);
            writeState(c, st);
        } catch (Throwable ignored) {
        }
    }

    /** 启动/回前台时异步查一次（按 check_after 节流）。 */
    public static void checkAsync(final Context context) {
        final Context c = context.getApplicationContext();
        synchronized (AppUpdater.class) {
            if (sChecking) return;
            sChecking = true;
        }
        new Thread(() -> {
            try {
                JSONObject st = readState(c);
                long now = System.currentTimeMillis() / 1000L;
                long after = st == null ? 0 : st.optLong("check_after", 600);
                if (st != null && now - st.optLong("checked", 0)
                        < Math.max(MIN_CHECK_SEC, after)) {
                    if (needs(c, st)) postShow(c, st);
                    return;
                }
                JSONObject r = fetch(c);
                if (r == null) return;
                r.put("checked", now);
                writeState(c, r);
                if (needs(c, r)) postShow(c, r);
            } catch (Throwable t) {
                Log.w(TAG, "check: " + t);
            } finally {
                synchronized (AppUpdater.class) {
                    sChecking = false;
                }
            }
        }, "app-update-check").start();
    }

    private static void postShow(final Context c, final JSONObject st) {
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                startUpdate(c, st);
            } catch (Throwable t) {
                Log.w(TAG, "start update ui: " + t);
            }
        });
    }

    /** GET /app/version；任何字段缺失/非法都视为无更新，不猜。 */
    static JSONObject fetch(Context c) {
        HttpURLConnection conn = null;
        try {
            String url = base(c) + "/app/version?vercode="
                    + currentVersionCode(c) + "&pkg=" + c.getPackageName();
            conn = PinnedHttps.open(new URL(url));
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            String text = readAll(in);
            if (code < 200 || code >= 300) {
                Log.w(TAG, "version http " + code + " " + text);
                return null;
            }
            JSONObject o = new JSONObject(text);
            int vc = o.optInt("version_code", 0);
            String sha = o.optString("sha256", "").trim();
            long size = o.optLong("size", 0);
            String path = o.optString("url", "");
            if (vc <= 0 || sha.isEmpty() || size <= 0 || path.isEmpty()) {
                Log.w(TAG, "version invalid: code=" + vc + " sha=" + sha
                        + " size=" + size + " url=" + path);
                return null;
            }
            String dl = (path.startsWith("http://") || path.startsWith("https://"))
                    ? path : base(c) + path;
            o.put("download", dl);
            return o;
        } catch (Throwable t) {
            Log.w(TAG, "fetch: " + t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static String readText(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        return readAll(in);
    }

    static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return bo.toString("UTF-8");
        } finally {
            in.close();
        }
    }

    public static String sha256Hex(File f) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
        } finally {
            in.close();
        }
        byte[] d = md.digest();
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte x : d) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }
}

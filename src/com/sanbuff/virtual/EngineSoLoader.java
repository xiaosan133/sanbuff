package com.sanbuff.virtual;

import android.os.Process;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;

 
public final class EngineSoLoader {
    private static final String TAG = "EngineSo";

    public static void load() {
        if (VApp.isHostProcessName()) {
            System.loadLibrary("vhost");
            return;
        }
        if (tryVersioned()) return;
        System.loadLibrary("native");
    }

    private static boolean tryVersioned() {
        try {
            File base = sdkDir();
            if (base == null) return false;
            JSONObject ptr = readPointer(new File(base, "current.json"));
            if (ptr == null) return false;
            String ver = ptr.optString("version", "").trim();
            if (ver.isEmpty() || ver.contains("/") || ver.contains("..")) return false;
             
            String pApkVer = ptr.optString("apkVer", "").trim();
            String apkVer = readSmall(new File(base, "apkver.txt"));
            if (!pApkVer.isEmpty() && !apkVer.isEmpty() && !pApkVer.equals(apkVer)) {
                Log.w(TAG, "APK 版本已变（" + pApkVer + " → " + apkVer + "）→ 忽略版本目录");
                return false;
            }
            File so = new File(new File(base, ver), "libengine.so");
            if (!so.isFile() || so.length() < 100 * 1024) {
                Log.w(TAG, "版本 " + ver + " 的 libengine.so 缺失/过小");
                failMark(base, ver, "缺失/过小");
                return false;
            }
            if (!isElf(so)) {
                Log.w(TAG, "libengine.so 不是 ELF: " + so);
                failMark(base, ver, "非 ELF");
                return false;
            }
            String want = ptr.optString("sha256", "").trim();
            if (!want.isEmpty()) {
                String got = sha256(so);
                if (!want.equalsIgnoreCase(got)) {
                    Log.w(TAG, "sha256 不匹配（want=" + want + " got=" + got + "）");
                    failMark(base, ver, "sha256 不匹配");
                    return false;
                }
            }
             
            so.setReadable(true, false);
            so.setWritable(false, false);
            so.setExecutable(false, false);
            System.load(so.getAbsolutePath());
            Log.i(TAG, "loaded versioned engine: " + so.getAbsolutePath()
                    + " ver=" + ver);
            bootMark(base, ver);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "版本化加载失败，回退 APK 内置: " + t);
            try {
                File base = sdkDir();
                if (base != null) failMark(base, "?", "load: " + t);
            } catch (Throwable ignored) { }
            return false;
        }
    }

    private static File sdkDir() {
        try {
            String pkg = processPackageName();
            if (pkg == null || pkg.isEmpty()) return null;
            int userId = Process.myUid() / 100000;
            return new File("/data/user/" + userId + "/" + pkg + "/files/sdk");
        } catch (Throwable t) {
            return null;
        }
    }

     
    static String processPackageName() {
        FileInputStream in = null;
        try {
            in = new FileInputStream("/proc/self/cmdline");
            byte[] b = new byte[256];
            int n = in.read(b);
            if (n <= 0) return "";
            int e = 0;
            while (e < n && b[e] != 0 && b[e] != ':') e++;
            return new String(b, 0, e, "UTF-8");
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static JSONObject readPointer(File f) {
        FileInputStream in = null;
        try {
            if (!f.isFile()) return null;
            in = new FileInputStream(f);
            byte[] b = new byte[4096];
            int n = in.read(b);
            if (n <= 0) return null;
            return new JSONObject(new String(b, 0, n, "UTF-8"));
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

     
    private static void bootMark(File base, String ver) {
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(
                    new File(base, "boot_ok." + ver + "." + Process.myPid()));
            out.write((System.currentTimeMillis() + "\n").getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) { }
    }

    private static void failMark(File base, String ver, String why) {
        try {
            File d = new File(base, "fail");
            if (!d.exists()) d.mkdirs();
            java.io.FileOutputStream out = new java.io.FileOutputStream(
                    new File(d, "load_" + ver + "_" + Process.myPid() + ".txt"));
            String txt = "ver=" + ver + " pid=" + Process.myPid() + "\n"
                    + "sdk=" + android.os.Build.VERSION.SDK_INT + "\n"
                    + "dev=" + android.os.Build.MODEL + "\nwhy=" + why + "\n";
            out.write(txt.getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) { }
    }

    public static String sha256(File f) {
        FileInputStream in = null;
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            in = new FileInputStream(f);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    static String readSmall(File f) {
        FileInputStream in = null;
        try {
            if (!f.isFile()) return "";
            in = new FileInputStream(f);
            byte[] b = new byte[256];
            int n = in.read(b);
            return n <= 0 ? "" : new String(b, 0, n, "UTF-8").trim();
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static boolean isElf(File f) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] m = new byte[4];
            if (in.read(m) != 4) return false;
            return m[0] == 0x7f && m[1] == 'E' && m[2] == 'L' && m[3] == 'F';
        } catch (Throwable t) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private EngineSoLoader() {
    }
}

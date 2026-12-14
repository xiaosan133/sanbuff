package com.vdesk;

import android.content.Context;
import android.os.Build;

import com.sanbuff.ai.platform.PinnedHttps;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * 云端机型预设：按本机 Build.MODEL/DEVICE 拉取机型目录与 Android 10+ 规格。
 * 结果缓存到 files/device_profiles_cache.json；网络失败时读缓存。
 */
public final class CloudDeviceProfiles {
    private static final String CACHE = "device_profiles_cache.json";
    private static final String PACK = "profiles.json";

    private CloudDeviceProfiles() {
    }

    public static File cacheFile(Context c) {
        return new File(c.getFilesDir(), CACHE);
    }

    /** native 设备档案读取的落盘文件：files/devcfg/profiles.json。 */
    public static File packFile(Context c) {
        return new File(new File(c.getFilesDir(), "devcfg"), PACK);
    }

    /** 首次打开/缓存过期时拉取档案包并落盘；已有新鲜缓存直接返回 true。 */
    public static boolean ensurePack(Context c) {
        try {
            File f = packFile(c);
            if (f.isFile() && System.currentTimeMillis() - f.lastModified()
                    < 7L * 24 * 3600 * 1000 && packMatchesHost(f)) {
                return true;
            }
            return fetchPack(c) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 旧包可能是别的 Android 版本（会与 SDK_INT 打架），版本不符就重拉。 */
    private static boolean packMatchesHost(File f) {
        try {
            byte[] b = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            in.close();
            JSONObject o = new JSONObject(new String(b, 0, n, "UTF-8"));
            org.json.JSONArray arr = o.optJSONArray("profiles");
            JSONObject p = arr == null ? null : arr.optJSONObject(0);
            return p != null && Build.VERSION.RELEASE.equals(
                    p.optString("version_release", ""));
        } catch (Throwable t) {
            return false;
        }
    }

    /** 拉取云端档案包（p1..p8）并写 files/devcfg/profiles.json。 */
    public static JSONObject fetchPack(Context c) {
        HttpURLConnection conn = null;
        try {
            String base = AuthStore.sourceBase(c);
            String token = AuthStore.token(c);
            if (base.isEmpty() || token.isEmpty()) return null;
            if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            try {
                android.view.WindowManager wm = (android.view.WindowManager)
                        c.getSystemService(Context.WINDOW_SERVICE);
                wm.getDefaultDisplay().getRealMetrics(dm);
            } catch (Throwable t) {
                dm = c.getResources().getDisplayMetrics();
            }
            int memMb = 0;
            try {
                android.app.ActivityManager am = (android.app.ActivityManager)
                        c.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    android.app.ActivityManager.MemoryInfo mi =
                            new android.app.ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    memMb = (int) (mi.totalMem >> 20);
                }
            } catch (Throwable ignored) {
            }
            String url = base + "/device-profiles/pack"
                    + "?model=" + enc(Build.MODEL)
                    + "&device=" + enc(Build.DEVICE)
                    + "&brand=" + enc(Build.BRAND)
                    + "&manufacturer=" + enc(Build.MANUFACTURER)
                    + "&sdk=" + Build.VERSION.SDK_INT
                    + "&w=" + dm.widthPixels + "&h=" + dm.heightPixels
                    + "&dpi=" + dm.densityDpi + "&mem=" + memMb
                    + "&count=8";
            conn = PinnedHttps.open(new URL(url));
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("X-Agent-Token", token);
            if (conn.getResponseCode() != 200) return null;
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            in.close();
            byte[] data = bo.toByteArray();
            JSONObject o = new JSONObject(new String(data, "UTF-8"));
            File f = packFile(c);
            File dir = f.getParentFile();
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            File tmp = new File(f.getPath() + ".tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(data);
            } finally {
                out.close();
            }
            if (!tmp.renameTo(f)) {
                f.delete();
                tmp.renameTo(f);
            }
            return o;
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 档案 id 对应的机型名（读本地 pack，失败返回空串）。 */
    public static String label(Context c, String id) {
        try {
            File f = packFile(c);
            if (!f.isFile() || id == null) return "";
            byte[] b = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            in.close();
            JSONObject o = new JSONObject(new String(b, 0, n, "UTF-8"));
            org.json.JSONArray arr = o.optJSONArray("profiles");
            for (int i = 0; arr != null && i < arr.length(); i++) {
                JSONObject p = arr.optJSONObject(i);
                if (p != null && id.equals(p.optString("id", ""))) {
                    return p.optString("model", "");
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** 读本地缓存；没有返回 null。 */
    public static JSONObject cached(Context c) {
        try {
            File f = cacheFile(c);
            if (!f.isFile()) return null;
            byte[] b = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            in.close();
            return new JSONObject(new String(b, 0, n, "UTF-8"));
        } catch (Throwable t) {
            return null;
        }
    }

    /** 阻塞请求（后台线程调用）。成功写缓存；失败返回 null。 */
    public static JSONObject fetch(Context c) {
        HttpURLConnection conn = null;
        try {
            String base = AuthStore.sourceBase(c);
            String token = AuthStore.token(c);
            if (base.isEmpty() || token.isEmpty()) return null;
            if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            String url = base + "/device-profiles"
                    + "?model=" + enc(Build.MODEL)
                    + "&device=" + enc(Build.DEVICE)
                    + "&brand=" + enc(Build.BRAND)
                    + "&manufacturer=" + enc(Build.MANUFACTURER)
                    + "&sdk=" + Build.VERSION.SDK_INT
                    + "&limit=5";
            conn = PinnedHttps.open(new URL(url));
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("X-Agent-Token", token);
            if (conn.getResponseCode() != 200) return null;
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            in.close();
            byte[] data = bo.toByteArray();
            JSONObject o = new JSONObject(new String(data, "UTF-8"));
            File tmp = new File(cacheFile(c).getPath() + ".tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(data);
            } finally {
                out.close();
            }
            if (!tmp.renameTo(cacheFile(c))) {
                cacheFile(c).delete();
                tmp.renameTo(cacheFile(c));
            }
            return o;
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }
}

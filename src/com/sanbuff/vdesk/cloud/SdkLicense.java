package com.sanbuff.vdesk.cloud;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** SDK 授权 key（VDSK1）自取：vdesk 自己也是一个租户。
 *
 *  调 POST /license/self（无需登录态）取 key，落 files/sdk_license.txt。
 *  全部联网调用都在调用方自己的后台线程里做（load 只读本地缓存，不联网）：
 *  启动用缓存 key（load），后台 fetchNow 刷新（新 key 下次启动生效）。
 */
public final class SdkLicense {
    private static final String FILE = "sdk_license.txt";
    private static final String DEFAULT_BASE = "https://api.sanbuff.com/agent";

    private SdkLicense() {
    }

    public static String load(Context c) {
        try {
            File f = new File(c.getFilesDir(), FILE);
            if (!f.isFile()) return "";
            byte[] b = new byte[(int) Math.min(f.length(), 8192)];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try {
                int n = in.read(b);
                return n > 0 ? new String(b, 0, n, "UTF-8").trim() : "";
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return "";
        }
    }

    public static void refreshAsync(Context c) {
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            try { fetchNow(app, 5000); } catch (Throwable ignored) { }
        }, "sdk-license").start();
    }

    /** POST /license/self → key 字符串（失败返回 null）。成功时原子写 files/sdk_license.txt。 */
    public static String fetchNow(Context c, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            String base = AuthStore.sourceBase(c);
            if (base.isEmpty()) base = DEFAULT_BASE;
            while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            conn = PinnedHttps.open(new URL(base + "/license/self"));
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            OutputStream os = conn.getOutputStream();
            os.write("{}".getBytes("UTF-8"));
            os.close();
            if (conn.getResponseCode() != 200) return null;
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            in.close();
            JSONObject o = new JSONObject(new String(bo.toByteArray(), "UTF-8"));
            String key = o.optString("key", "").trim();
            if (key.isEmpty()) return null;
            File f = new File(c.getFilesDir(), FILE);
            File tmp = new File(f.getPath() + ".tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(key.getBytes("UTF-8"));
            } finally {
                out.close();
            }
            if (!tmp.renameTo(f)) {
                f.delete();
                tmp.renameTo(f);
            }
            return key;
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}

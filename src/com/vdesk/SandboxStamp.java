package com.vdesk;

import android.content.Context;
import android.util.Log;

import com.sanbuff.ai.platform.PinnedHttps;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 沙盒启动凭证：宿主每次启动从云端取一个时间戳落盘（files/sandbox.stamp），
 * 目标进程 JNI_OnLoad 读取；缺失或超过 24h ⇒ 跳过建总表（引擎静默降级）。
 * 云端不可达时保留旧文件（最长再宽限 24h），不因断网立即失效。
 */
public final class SandboxStamp {
    private static final String TAG = "SandboxStamp";
    private static final String FILE = "sandbox.stamp";
    private static final String DEFAULT_BASE = "https://www.sanbuff.cn/agent";

    private SandboxStamp() {
    }

    public static File file(Context c) {
        return new File(c.getFilesDir(), FILE);
    }

    public static void refreshAsync(Context ctx) {
        final Context c = ctx.getApplicationContext();
        new Thread(() -> refresh(c), "sandbox-stamp").start();
    }

    private static void refresh(Context c) {
        HttpURLConnection conn = null;
        try {
            String base = AuthStore.sourceBase(c);
            if (base.isEmpty()) base = DEFAULT_BASE;
            while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            conn = PinnedHttps.open(new URL(base + "/health"));
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(6000);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                Log.w(TAG, "health http " + code);
                return;
            }
            JSONObject o = new JSONObject(readAll(conn.getInputStream()));
            long ts = o.optLong("ts", 0);
            if (ts <= 0) {
                Log.w(TAG, "health 无有效 ts");
                return;
            }
            writeAtomic(file(c), Long.toString(ts));
        } catch (Throwable t) {
            Log.w(TAG, "refresh: " + t);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void writeAtomic(File f, String text) throws Exception {
        File tmp = new File(f.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(text.getBytes("UTF-8"));
        } finally {
            out.close();
        }
        if (!tmp.renameTo(f)) {
            f.delete();
            if (!tmp.renameTo(f)) throw new IllegalStateException("rename 失败");
        }
    }

    private static String readAll(InputStream in) throws Exception {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return bo.toString("UTF-8");
        } finally {
            in.close();
        }
    }
}

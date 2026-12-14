package com.vdesk;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** 把 files/out 产物上传到云端（设备认证，默认保留 7 天，按存储预估扣分）。 */
public final class ArtifactPusher {
    private static final String TAG = "ArtifactPusher";
    private static final long MAX = 10L * 1024 * 1024;

    private ArtifactPusher() {}

    public static String push(Context c, String name) {
        if (!PcPairStore.bound(c)) return "ERR 设备未绑定云端（先在设置里绑定口令）";
        File dir = new File(c.getFilesDir(), "out");
        if (!dir.isDirectory()) return "ERR 产物目录不存在（先 artifact 写入）";
        File[] files;
        if (name == null || name.isEmpty() || "all".equals(name)) {
            files = dir.listFiles();
        } else {
            files = new File[]{new File(dir, name)};
        }
        if (files == null || files.length == 0) return "ERR 没有产物文件";
        String did = PcPairStore.deviceId(c);
        String sec = PcPairStore.secret(c);
        StringBuilder sb = new StringBuilder();
        int ok = 0;
        for (File f : files) {
            if (f == null || !f.isFile() || f.getName().startsWith(".")) continue;
            if (f.length() > MAX) {
                sb.append(f.getName()).append(": 超过 10MB，跳过\n");
                continue;
            }
            try {
                byte[] data = read(f);
                String fmt = formatOf(f.getName());
                JSONObject o = directUpload(c, did, sec, f.getName(), fmt, data);
                if (o == null) {
                    JSONObject b = new JSONObject();
                    b.put("name", f.getName());
                    b.put("format", fmt);
                    b.put("file_base64", Base64.encodeToString(data, Base64.NO_WRAP));
                    o = PairClient.devicePost(c, "/artifact/upload", did, sec, b);
                }
                ok++;
                sb.append(f.getName()).append(" → #").append(o.optInt("id"))
                        .append("，扣 ").append(o.optInt("charged")).append(" 分\n");
            } catch (Throwable t) {
                Log.w(TAG, "push " + f.getName() + ": " + t);
                sb.append(f.getName()).append(": ").append(t.getMessage()).append("\n");
            }
        }
        return "已上传 " + ok + " 个\n" + sb;
    }

    /** OSS 预签名直传；未配置对象存储或直传失败时返回 null，调用方退回服务端中转上传。 */
    private static JSONObject directUpload(Context c, String did, String sec,
                                           String name, String fmt, byte[] data) {
        try {
            JSONObject p = new JSONObject();
            p.put("name", name);
            p.put("format", fmt);
            p.put("size", data.length);
            JSONObject r = PairClient.devicePost(c, "/artifact/presign", did, sec, p);
            String url = r.optString("upload_url", "");
            if (url.isEmpty()) return null;
            putBytes(url, data);
            JSONObject cb = new JSONObject();
            cb.put("id", r.optInt("id"));
            JSONObject done = PairClient.devicePost(c, "/artifact/complete", did, sec, cb);
            return done.optBoolean("ok", false) ? done : null;
        } catch (Throwable t) {
            Log.w(TAG, "direct upload: " + t + "，回退服务端上传");
            return null;
        }
    }

    private static void putBytes(String url, byte[] data) throws Exception {
        HttpURLConnection conn =
                com.sanbuff.ai.platform.PinnedHttps.open(new URL(url));
        try {
            conn.setRequestMethod("PUT");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(30000);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(data.length);
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            OutputStream out = conn.getOutputStream();
            try {
                out.write(data);
            } finally {
                out.close();
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IllegalStateException("OSS PUT HTTP " + code);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String formatOf(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")
                || n.endsWith(".webp") || n.endsWith(".gif")) {
            return "image";
        }
        return "file";
    }

    private static byte[] read(File f) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        } finally {
            in.close();
        }
        return bo.toByteArray();
    }
}

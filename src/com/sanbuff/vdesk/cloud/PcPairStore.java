package com.sanbuff.vdesk.cloud;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.SecureRandom;

/** 设备与账号的口令绑定：files/pc_pair.json。
 *
 *  {device_id, secret, uid, code, name}
 *  - device_id：设备随机 ID（首次生成后固定）
 *  - secret：/pair/bind 返回，信令 hello 用它证明设备身份
 *  设备只需输入一次口令，长期使用；改口令即重新 bind 覆盖。 */
public final class PcPairStore {
    private static final String FILE = "pc_pair.json";

    private PcPairStore() {}

    public static JSONObject read(Context c) {
        File f = new File(c.getFilesDir(), FILE);
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            in.close();
            return new JSONObject(new String(b, 0, n, "UTF-8"));
        } catch (Throwable t) {
            return null;
        }
    }

    public static String deviceId(Context c) {
        JSONObject o = read(c);
        if (o != null) {
            String id = o.optString("device_id", "");
            if (!id.isEmpty()) return id;
        }
        String id = newDeviceId();
        writeField(c, "device_id", id);
        return id;
    }

    public static String secret(Context c) {
        JSONObject o = read(c);
        return o == null ? "" : o.optString("secret", "");
    }

    public static String uid(Context c) {
        JSONObject o = read(c);
        return o == null ? "" : o.optString("uid", "");
    }

    public static String code(Context c) {
        JSONObject o = read(c);
        return o == null ? "" : o.optString("code", "");
    }

    public static boolean bound(Context c) {
        return !secret(c).isEmpty();
    }

    public static String deviceName(Context c) {
        JSONObject o = read(c);
        return o == null ? "" : o.optString("device_name", "").trim();
    }

    public static void setDeviceName(Context c, String name) {
        writeField(c, "device_name", name == null ? "" : name.trim());
    }

    /** 展示/上报用：用户设置过就用它，否则用系统设备名。 */
    public static String displayName(Context c) {
        String n = deviceName(c);
        return n.isEmpty() ? android.os.Build.MODEL : n;
    }

    public static boolean autoTasks(Context c) {
        JSONObject o = read(c);
        return o != null && o.optBoolean("auto_tasks", false);
    }

    public static void setAutoTasks(Context c, boolean on) {
        try {
            JSONObject o = read(c);
            if (o == null) o = new JSONObject();
            o.put("auto_tasks", on);
            writeAtomic(c, o.toString());
        } catch (Throwable ignored) {
        }
    }

    public static synchronized void save(Context c, String uid, String secret,
                                         String code, String name) {
        try {
            JSONObject o = read(c);
            if (o == null) o = new JSONObject();
            o.put("device_id", deviceId(c));
            o.put("uid", uid == null ? "" : uid);
            o.put("secret", secret == null ? "" : secret);
            o.put("code", code == null ? "" : code);
            o.put("name", name == null ? "" : name);
            writeAtomic(c, o.toString());
        } catch (Throwable ignored) {
        }
    }

    private static void writeField(Context c, String key, String value) {
        try {
            JSONObject o = read(c);
            if (o == null) o = new JSONObject();
            o.put(key, value);
            writeAtomic(c, o.toString());
        } catch (Throwable ignored) {
        }
    }

    private static void writeAtomic(Context c, String text) throws Exception {
        File f = new File(c.getFilesDir(), FILE);
        File tmp = new File(f.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(text.getBytes("UTF-8"));
        } finally {
            out.close();
        }
        if (!tmp.renameTo(f)) {
            f.delete();
            tmp.renameTo(f);
        }
    }

    private static String newDeviceId() {
        byte[] b = new byte[8];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }
}

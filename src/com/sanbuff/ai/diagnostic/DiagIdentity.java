package com.sanbuff.ai.diagnostic;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Process;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.SecureRandom;

/**
 * 调试通道的设备身份：持久化 device_id + 环境上报（hello 帧用）。
 *
 * device_id 存 files/diag/device_id（首次随机生成），服务端据此做设备注册/会话路由；
 * 与 ANDROID_ID 无关，避免系统重置/隐私问题。
 */
final class DiagIdentity {
    private static volatile String sDeviceId;

    static synchronized String deviceId(Context ctx) {
        if (sDeviceId != null && !sDeviceId.isEmpty()) return sDeviceId;
        File f = new File(new File(ctx.getFilesDir(), "diag"), "device_id");
        try {
            if (f.exists()) {
                FileInputStream in = new FileInputStream(f);
                byte[] b = new byte[64];
                int n = in.read(b);
                in.close();
                if (n > 0) {
                    String s = new String(b, 0, n, "UTF-8").trim();
                    if (!s.isEmpty()) { sDeviceId = s; return s; }
                }
            }
        } catch (Throwable ignored) {
        }
        sDeviceId = genId();
        try {
            File d = f.getParentFile();
            if (d != null && !d.exists()) d.mkdirs();
            FileOutputStream out = new FileOutputStream(f);
            out.write(sDeviceId.getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {
        }
        return sDeviceId;
    }

    private static String genId() {
        byte[] b = new byte[12];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder("dev-");
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    /** hello 帧：身份 + 进程 + 版本环境（不含 token/key）。 */
    static JSONObject hello(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "hello");
            o.put("proc", "main");
            o.put("pid", Process.myPid());
            o.put("device", deviceId(ctx));
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("rel", Build.VERSION.RELEASE);
            o.put("model", Build.MODEL);
            o.put("abi", Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                    ? Build.SUPPORTED_ABIS[0] : "");
            try {
                PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
                o.put("ver", pi.versionName == null ? "" : pi.versionName);
                o.put("vercode", pi.versionCode);
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
        return o;
    }
}

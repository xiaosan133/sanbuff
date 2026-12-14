package com.sanbuff.virtual.fingerprint;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

 
public final class DeviceConfigFile {
    private DeviceConfigFile() {}

    public static File file(Context ctx, String profileId) {
        return new File(new File(ctx.getFilesDir(), "devcfg"), profileId + ".cfg");
    }

    public static synchronized void write(Context ctx, DeviceProfile p) {
        if (ctx == null || p == null || p.id == null || p.id.isEmpty()) return;
        String body = "loc_set=" + (p.locationSet ? 1 : 0) + "\n"
                + "lat=" + (p.locationSet ? p.latitude : 0) + "\n"
                + "lng=" + (p.locationSet ? p.longitude : 0) + "\n"
                + "proxy_enabled=" + (p.proxyEnabled ? 1 : 0) + "\n"
                + "proxy_host=" + (p.proxyHost == null ? "" : p.proxyHost) + "\n"
                + "proxy_port=" + p.proxyPort + "\n";

        File f = file(ctx, p.id);
        File dir = f.getParentFile();
        if (dir != null && !dir.exists()) dir.mkdirs();
        File tmp = new File(f.getPath() + ".tmp");
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            } finally {
                out.close();
            }
            if (!tmp.renameTo(f)) {
                f.delete();
                tmp.renameTo(f);
            }
        } catch (IOException e) {
            android.util.Log.w("VDesk", "写 devcfg 失败 " + f + ": " + e.getMessage());
            tmp.delete();
        }
    }
}

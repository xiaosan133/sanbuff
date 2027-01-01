package com.sanbuff.vdesk.cloud;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.Charset;

/**
 * TLS SPKI pin 存储与签名清单引导。
 *
 * 内置 pin 是初始信任；证书换钥后，连接失败时由 PinBootstrap 通过
 * 免证书 HTTP 通道拉取离线私钥签名的 pins.json，验签后更新本地 pin。
 * 本地只存 pin 清单，不存任何服务端私钥。
 */
public final class TlsPins {
    private static final String TAG = "TlsPins";
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /* 清单签名根（离线私钥对应的 X.509 SPKI，DER 的 Base64）。 */
    private static final String[] ROOTS = {
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEIa8BHZo2Hfmgv8xdrA0QHrp19JnvrBllXyUsJo7RkvnNP5UHDUlbw+mG9y2niYfrsmixsetHa5f5EHRt4Izxiw==",
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEapkms+A6V+E5r2lIyyByhjVnZWjI6A2rUm5mDON2NHt+pXxK5+eHzy+1lN1iUlIvmGHty74sTJIuAAFwE2c+sA==",
    };

    /* 初始 pin：当前 api.sanbuff.com 叶证书 + TLS 备用私钥。 */
    private static final String[] INITIAL_PINS = {
            "eY47hcR+a9rRKMNN9GejKpG8gVP4YjSp3/ZG5CFiZQs=",
            "96fXCW8dfKdNf0YhIxgz1ttzAoU/sidN5oLtCh5F/A0=",
    };

    private static final String[] BOOTSTRAP = {
            "http://api.sanbuff.com/vdesk-pins.json",
            "http://www.sanbuff.com/vdesk-pins.json",
            "http://www.sanbuff.cn/vdesk-pins.json",
    };

    private static final long REFRESH_COOLDOWN_MS = 60_000L;
    private static final Object LOCK = new Object();

    private static File sFile;
    private static int sVersion;
    private static long sExpires;
    private static String[] sPins = INITIAL_PINS;
    private static String[] sDomains = {
            "api.sanbuff.com", "test.sanbuff.com", "www.sanbuff.com",
            "sanbuff.com", "www.sanbuff.cn", "sanbuff.cn"};
    private static long sLastRefresh;

    private TlsPins() {
    }

    public static void init(Context ctx) {
        synchronized (LOCK) {
            if (sFile != null) return;
            sFile = new File(ctx.getFilesDir(), "tls_pins.json");
            loadLocked();
        }
    }

    static boolean isPinnedHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase();
        /* 静态资源 CDN 使用系统信任链（下载后仍由 version 接口下发的 sha256 校验）。 */
        if (h.equals("cdn.sanbuff.com")) return false;
        return h.equals("sanbuff.cn") || h.equals("sanbuff.com")
                || h.endsWith(".sanbuff.cn") || h.endsWith(".sanbuff.com");
    }

    static String[] roots() {
        return ROOTS;
    }

    static String[] bootstrapUrls() {
        return BOOTSTRAP;
    }

    static boolean accept(String pin) {
        synchronized (LOCK) {
            for (String p : sPins) {
                if (p != null && p.equals(pin)) return true;
            }
            return false;
        }
    }

    static int version() {
        synchronized (LOCK) {
            return sVersion;
        }
    }

    static boolean hostAllowed(String host) {
        synchronized (LOCK) {
            if (host == null) return false;
            String h = host.toLowerCase();
            for (String d : sDomains) {
                if (d != null && d.equalsIgnoreCase(h)) return true;
            }
            /* 初始清单未落盘时仍按已知域名放行 */
            return isPinnedHost(h);
        }
    }

    static boolean tryRefreshWindow(long now) {
        synchronized (LOCK) {
            if (now - sLastRefresh < REFRESH_COOLDOWN_MS) return false;
            sLastRefresh = now;
            return true;
        }
    }

    /** 只在版本前进、未过期、pin 合法时更新并落盘。 */
    static boolean update(int version, long expires, String[] domains, String[] pins) {
        long now = System.currentTimeMillis() / 1000L;
        if (version <= 0 || expires <= now || pins == null || pins.length == 0
                || domains == null || domains.length == 0) return false;
        for (String p : pins) {
            if (!validPin(p)) return false;
        }
        synchronized (LOCK) {
            if (version <= sVersion) return false;
            sVersion = version;
            sExpires = expires;
            sPins = pins.clone();
            sDomains = domains.clone();
            saveLocked();
            Log.i(TAG, "pin 清单已更新 v" + version + " pins=" + pins.length);
            return true;
        }
    }

    private static boolean validPin(String p) {
        if (p == null || p.isEmpty()) return false;
        try {
            return Base64.decode(p, Base64.DEFAULT).length == 32;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void loadLocked() {
        try {
            if (sFile == null || !sFile.exists()) return;
            FileInputStream in = new FileInputStream(sFile);
            byte[] b = new byte[(int) sFile.length()];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            in.close();
            JSONObject o = new JSONObject(new String(b, 0, n, UTF8));
            int ver = o.optInt("version", 0);
            JSONArray pa = o.optJSONArray("pins");
            JSONArray da = o.optJSONArray("domains");
            if (ver <= 0 || pa == null || pa.length() == 0) return;
            String[] pins = new String[pa.length()];
            for (int i = 0; i < pins.length; i++) {
                pins[i] = pa.optString(i, "");
                if (!validPin(pins[i])) return;
            }
            String[] domains = new String[da == null ? 0 : da.length()];
            for (int i = 0; i < domains.length; i++) domains[i] = da.optString(i, "");
            sVersion = ver;
            sExpires = o.optLong("expires", 0);
            sPins = pins;
            if (domains.length > 0) sDomains = domains;
        } catch (Throwable t) {
            Log.w(TAG, "读取 pin 缓存失败: " + t);
        }
    }

    private static void saveLocked() {
        try {
            JSONObject o = new JSONObject();
            o.put("version", sVersion);
            o.put("expires", sExpires);
            JSONArray da = new JSONArray();
            for (String d : sDomains) da.put(d);
            o.put("domains", da);
            JSONArray pa = new JSONArray();
            for (String p : sPins) pa.put(p);
            o.put("pins", pa);
            File tmp = new File(sFile.getAbsolutePath() + ".tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(o.toString().getBytes(UTF8));
            out.close();
            if (!tmp.renameTo(sFile)) {
                sFile.delete();
                tmp.renameTo(sFile);
            }
        } catch (Throwable t) {
            Log.w(TAG, "写 pin 缓存失败: " + t);
        }
    }
}

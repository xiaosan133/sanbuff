package com.sanbuff.ai.platform;

import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.HashMap;
import java.util.Map;

/**
 * 证书无关的 pin 引导：走明文 HTTP 拉取，但内容必须由内置离线公钥验签。
 * 只更新 pin 清单（公开信息），不接收任何私钥，也不涉及提示词/指令。
 */
public final class PinBootstrap {
    private static final String TAG = "PinBootstrap";
    private static final int MAX_BYTES = 64 * 1024;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private PinBootstrap() {
    }

    static boolean refresh() {
        long now = System.currentTimeMillis();
        if (!TlsPins.tryRefreshWindow(now)) return false;
        for (String url : TlsPins.bootstrapUrls()) {
            try {
                byte[] body = fetch(url);
                if (body == null) continue;
                if (apply(body)) return true;
            } catch (Throwable t) {
                Log.w(TAG, "引导失败 " + url + ": " + t);
            }
        }
        return false;
    }

    private static byte[] fetch(String url) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(4000);
            c.setReadTimeout(4000);
            c.setUseCaches(false);
            c.setRequestProperty("Cache-Control", "no-store");
            int code = c.getResponseCode();
            if (code != 200) return null;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > MAX_BYTES) return null;
            }
            in.close();
            return bo.toByteArray();
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static boolean apply(byte[] body) throws Exception {
        JSONObject o = new JSONObject(new String(body, UTF8));
        byte[] payload = Base64.decode(o.getString("payload"), Base64.DEFAULT);
        byte[] sig = Base64.decode(o.getString("sig"), Base64.DEFAULT);
        if (!verify(payload, sig)) {
            Log.w(TAG, "pin 清单验签失败");
            return false;
        }
        String[] lines = new String(payload, UTF8).split("\n");
        if (lines.length < 6 || !"vdesk-pins-v1".equals(lines[0])) return false;
        Map<String, String> kv = new HashMap<String, String>();
        for (int i = 1; i < lines.length; i++) {
            int eq = lines[i].indexOf('=');
            if (eq > 0) kv.put(lines[i].substring(0, eq), lines[i].substring(eq + 1));
        }
        int version = parseInt(kv.get("version"), 0);
        long expires = parseLong(kv.get("expires"), 0);
        String domainsRaw = kv.get("domains");
        String pinsRaw = kv.get("pins");
        if (version <= 0 || expires <= System.currentTimeMillis() / 1000L
                || domainsRaw == null || pinsRaw == null) return false;
        String[] domains = domainsRaw.split(",");
        String[] pins = pinsRaw.split(",");
        for (String d : domains) {
            if (!TlsPins.isPinnedHost(d.trim())) {
                Log.w(TAG, "清单包含非 sanbuff 域名: " + d);
                return false;
            }
        }
        if (TlsPins.update(version, expires, domains, pins)) return true;
        /* 版本未前进：清单本身有效，交给调用方用当前 pin 再判一次。 */
        return version <= TlsPins.version();
    }

    private static boolean verify(byte[] payload, byte[] sig) {
        for (String root : TlsPins.roots()) {
            try {
                PublicKey pk = KeyFactory.getInstance("EC").generatePublic(
                        new X509EncodedKeySpec(Base64.decode(root, Base64.DEFAULT)));
                Signature s = Signature.getInstance("SHA256withECDSA");
                s.initVerify(pk);
                s.update(payload);
                if (s.verify(sig)) return true;
            } catch (Throwable t) {
                Log.w(TAG, "验签根失败: " + t);
            }
        }
        return false;
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static long parseLong(String s, long def) {
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }
}

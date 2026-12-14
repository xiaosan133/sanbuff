package com.vdesk;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import com.sanbuff.ai.agent.AgentAuth;
import com.sanbuff.ai.agent.AgentRuntime;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;

/** 校验云端能力令牌：v1|device|high|exp|nonce + RSA/SHA-256 签名。 */
public final class CapabilityVerifier implements AgentAuth.CloudVerifier {
    private static final String TAG = "CapVerify";
    private static final int NONCE_MAX = 256;
    private final Context mCtx;
    private PublicKey mKey;

    public CapabilityVerifier(Context c) {
        mCtx = c.getApplicationContext();
    }

    @Override
    public synchronized boolean verify(String cmd, String token) {
        try {
            PublicKey k = key();
            if (k == null || token == null) return false;
            int dot = token.indexOf('.');
            if (dot <= 0) return false;
            byte[] payload = Base64.decode(token.substring(0, dot),
                    Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            byte[] sig = Base64.decode(token.substring(dot + 1),
                    Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initVerify(k);
            s.update(payload);
            if (!s.verify(sig)) return false;

            String p = new String(payload, "UTF-8");
            String[] a = p.split("\\|");
            if (a.length != 5 || !"v1".equals(a[0]) || !"high".equals(a[2])) return false;
            if (!a[1].equals(deviceId())) return false;
            long now = System.currentTimeMillis() / 1000L;
            long exp;
            try {
                exp = Long.parseLong(a[3]);
            } catch (NumberFormatException e) {
                return false;
            }
            if (exp < now - 60 || exp > now + 600) return false;
            return claimNonce(a[4]);
        } catch (Throwable t) {
            Log.w(TAG, "verify: " + t);
            return false;
        }
    }

    private String deviceId() {
        try {
            File f = new File(new File(mCtx.getFilesDir(), "diag"), "device_id");
            if (!f.isFile()) return "";
            byte[] b = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = in.read(b);
            in.close();
            return new String(b, 0, n, "UTF-8").trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private PublicKey key() {
        if (mKey != null) return mKey;
        try {
            byte[] pem = AgentRuntime.requireEnv().asset("cap_pub.pem");
            if (pem == null) return null;
            String s = new String(pem, "US-ASCII")
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s", "");
            byte[] der = Base64.decode(s, Base64.DEFAULT);
            mKey = KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(der));
            return mKey;
        } catch (Throwable t) {
            Log.w(TAG, "load key: " + t);
            return null;
        }
    }

    /** 防重放：nonce 只用一次；持久化最近 256 个。 */
    private synchronized boolean claimNonce(String nonce) {
        try {
            File dir = new File(mCtx.getFilesDir(), "diag");
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "nonce.json");
            JSONArray arr = new JSONArray();
            if (f.isFile()) {
                byte[] b = new byte[(int) f.length()];
                FileInputStream in = new FileInputStream(f);
                int n = 0, r;
                while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
                in.close();
                try {
                    arr = new JSONArray(new String(b, 0, n, "UTF-8"));
                } catch (Throwable ignored) {
                }
            }
            for (int i = 0; i < arr.length(); i++) {
                if (nonce.equals(arr.optString(i))) return false;
            }
            JSONArray out = new JSONArray();
            out.put(nonce);
            for (int i = 0; i < arr.length() && out.length() < NONCE_MAX; i++) {
                out.put(arr.optString(i));
            }
            FileOutputStream fo = new FileOutputStream(f);
            try {
                fo.write(out.toString().getBytes("UTF-8"));
            } finally {
                fo.close();
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "nonce: " + t);
            return false;
        }
    }
}

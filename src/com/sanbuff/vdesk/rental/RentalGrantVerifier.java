package com.sanbuff.vdesk.rental;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;

/** 验证云端租赁 grant（RSA SHA256，公钥随包）。 */
public final class RentalGrantVerifier {
    private static final String TAG = "RentalGrant";
    private static PublicKey sKey;

    public static synchronized boolean verify(Context ctx, String token,
                                              String device, String grantee,
                                              String profile, String cmd) {
        if (token == null || token.isEmpty()) return false;
        PublicKey k = key(ctx);
        if (k == null) return false;
        int dot = token.indexOf('.');
        if (dot <= 0 || dot >= token.length() - 1) return false;
        try {
            byte[] payload = Base64.decode(token.substring(0, dot),
                    Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            byte[] sig = Base64.decode(token.substring(dot + 1),
                    Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initVerify(k);
            s.update(payload);
            if (!s.verify(sig)) {
                Log.w(TAG, "bad signature");
                return false;
            }
            String[] a = new String(payload, "UTF-8").split("\\|");
            if (a.length != 9 || !"rental_v1".equals(a[0])) return false;
            long exp;
            try {
                exp = Long.parseLong(a[7]);
            } catch (NumberFormatException e) {
                return false;
            }
            long now = System.currentTimeMillis() / 1000L;
            if (exp < now - 60) {
                Log.w(TAG, "grant expired");
                return false;
            }
            if (!a[4].equals(device) || !a[3].equals(grantee)
                    || !a[5].equals(profile)) {
                Log.w(TAG, "grant subject mismatch");
                return false;
            }
            String allowed = a[6];
            /* cmd 为空 = 只验租约本身（rental.run/stop 入口校验用），不查 allowed_cmds */
            if (!allowed.isEmpty() && cmd != null && !cmd.isEmpty()) {
                boolean ok = false;
                for (String x : allowed.split(",")) {
                    if (x.equals(cmd)) { ok = true; break; }
                }
                if (!ok) {
                    Log.w(TAG, "grant cmd denied: " + cmd);
                    return false;
                }
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "verify: " + t);
            return false;
        }
    }

    private static synchronized PublicKey key(Context ctx) {
        if (sKey != null) return sKey;
        try {
            InputStream in = ctx.getAssets().open("cap_grant_pub.pem");
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            String s = new String(bo.toByteArray(), "US-ASCII")
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s", "");
            byte[] der = Base64.decode(s, Base64.DEFAULT);
            sKey = KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(der));
            return sKey;
        } catch (Throwable t) {
            Log.w(TAG, "load key: " + t);
            return null;
        }
    }

    private RentalGrantVerifier() {
    }
}

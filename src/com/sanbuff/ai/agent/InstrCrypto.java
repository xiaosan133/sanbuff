package com.sanbuff.ai.agent;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 指令签名：HMAC-SHA256(secret, body) 的十六进制串。 */
public final class InstrCrypto {
    public static String sign(String secret, String body) {
        if (secret == null || secret.isEmpty()) return null;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes("UTF-8"), "HmacSHA256"));
            byte[] d = mac.doFinal((body == null ? "" : body).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (int i = 0; i < d.length; i++) {
                sb.append(Character.forDigit((d[i] >> 4) & 0xf, 16));
                sb.append(Character.forDigit(d[i] & 0xf, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    public static String signGet(String secret, String path, String ts) {
        return sign(secret, "GET\n" + path + "\n" + ts);
    }

    public static boolean verifyGet(String secret, String path, String ts, String sig) {
        if (secret == null || secret.isEmpty() || ts == null || sig == null) return false;
        String want = signGet(secret, path, ts);
        return want != null && want.equalsIgnoreCase(sig);
    }

    public static boolean verify(String secret, String body, String sig) {
        if (secret == null || secret.isEmpty()) return false;
        if (sig == null || sig.isEmpty()) return false;
        String want = sign(secret, body);
        return want != null && want.equalsIgnoreCase(sig);
    }

    private InstrCrypto() {
    }
}

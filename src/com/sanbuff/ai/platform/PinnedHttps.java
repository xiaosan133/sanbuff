package com.sanbuff.ai.platform;

import android.util.Base64;
import android.util.Log;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * sanbuff HTTPS 客户端：系统信任链校验 + SPKI pin。
 * pin 不匹配时尝试一次签名引导（明文 HTTP），仍不匹配则 fail closed。
 */
public final class PinnedHttps {
    private static final String TAG = "PinnedHttps";
    private static volatile SSLContext sCtx;

    private PinnedHttps() {
    }

    public static HttpURLConnection open(URL url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        if ("https".equalsIgnoreCase(url.getProtocol())
                && TlsPins.isPinnedHost(url.getHost())
                && c instanceof HttpsURLConnection) {
            ((HttpsURLConnection) c).setSSLSocketFactory(context().getSocketFactory());
        }
        return c;
    }

    private static SSLContext context() {
        SSLContext ctx = sCtx;
        if (ctx != null) return ctx;
        synchronized (PinnedHttps.class) {
            if (sCtx != null) return sCtx;
            try {
                TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                        TrustManagerFactory.getDefaultAlgorithm());
                tmf.init((KeyStore) null);
                X509TrustManager system = null;
                for (TrustManager tm : tmf.getTrustManagers()) {
                    if (tm instanceof X509TrustManager) {
                        system = (X509TrustManager) tm;
                        break;
                    }
                }
                if (system == null) throw new IllegalStateException("没有系统 TrustManager");
                SSLContext created = SSLContext.getInstance("TLS");
                created.init(null, new TrustManager[]{new PinningTrustManager(system)}, null);
                sCtx = created;
                return created;
            } catch (Throwable t) {
                throw new IllegalStateException("初始化 TLS pin 失败", t);
            }
        }
    }

    private static final class PinningTrustManager implements X509TrustManager {
        private final X509TrustManager mSystem;

        PinningTrustManager(X509TrustManager system) {
            mSystem = system;
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            mSystem.checkClientTrusted(chain, authType);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            mSystem.checkServerTrusted(chain, authType);
            if (chain == null || chain.length == 0 || chain[0] == null) {
                throw new CertificateException("证书链为空");
            }
            String pin = spkiPin(chain[0]);
            if (TlsPins.accept(pin)) return;
            Log.w(TAG, "pin 不匹配，尝试签名引导");
            if (PinBootstrap.refresh() && TlsPins.accept(pin)) {
                Log.i(TAG, "引导后 pin 匹配");
                return;
            }
            throw new CertificateException("certificate pin mismatch");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return mSystem.getAcceptedIssuers();
        }
    }

    private static String spkiPin(X509Certificate cert) throws CertificateException {
        try {
            byte[] spki = cert.getPublicKey().getEncoded();
            if (spki == null) throw new CertificateException("公钥编码为空");
            byte[] d = MessageDigest.getInstance("SHA-256").digest(spki);
            return Base64.encodeToString(d, Base64.NO_WRAP);
        } catch (CertificateException e) {
            throw e;
        } catch (Throwable t) {
            throw new CertificateException("计算 SPKI pin 失败", t);
        }
    }
}

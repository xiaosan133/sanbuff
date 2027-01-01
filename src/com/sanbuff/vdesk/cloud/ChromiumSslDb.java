package com.sanbuff.vdesk.cloud;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.Log;
import android.webkit.WebView;

import com.sanbuff.sdk.virtual.VApp;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Chromium/WebView 库的 SSL_write/SSL_read 偏移解析与缓存（宿主主进程）。
 *
 * 流程（首次启动）：查本机当前 WebView 包的库名 + 版本号 → 本地缓存文件
 * （files/chromium_ssl.json）→ 云端 GET /chromium → 都没有则调 native 在设备上
 * 扫描 APK 里的 Chromium 库（chromium_ssl_loc.c，与 locate_ssl.py 同一套特征匹配），
 * 结果落本地并尽力回传云端；下次启动直接命中本地文件。
 *
 * 解析结果同时写 files/chromium_ssl.cur（key=value），供虚拟目标进程里的 cap 模块
 * 按已加载 Chromium 模块基址 + RVA 装 SSL_write/SSL_read 钩子（不在宿主主进程抓包）。
 */
public final class ChromiumSslDb {
    private static final String TAG = "VdeskChromium";
    private static final String CACHE_FILE = "chromium_ssl.json";
    private static final String CUR_FILE = "chromium_ssl.cur";
    private static final Object LOCK = new Object();

    private static volatile Entry sEntry;
    private static boolean sWarmStarted;

    private ChromiumSslDb() {}

    public static final class Entry {
        public String lib = "";
        public String version = "";
        public String pkg = "";
        public String apk = "";
        public String entry = "";
        public String sslWrite = "";
        public String sslRead = "";
        public String sslPeek = "";
        public String sslReadImpl = "";
        public String writeAppData = "";
        public String openAppData = "";

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("lib", lib);
            o.put("version", version);
            o.put("pkg", pkg);
            o.put("ssl_write", sslWrite);
            o.put("ssl_read", sslRead);
            o.put("ssl_peek", sslPeek);
            o.put("ssl_read_impl", sslReadImpl);
            o.put("write_app_data", writeAppData);
            o.put("open_app_data", openAppData);
            return o;
        }
    }

    private static String keyOf(String lib, String version) {
        return lib + "|" + version;
    }

    private static String s(JSONObject o, String k1, String k2) {
        String v = o.optString(k1, "").trim();
        if (v.isEmpty() && k2 != null) v = o.optString(k2, "").trim();
        return v;
    }

    private static Entry fromJson(JSONObject o) {
        if (o == null) return null;
        Entry e = new Entry();
        e.lib = s(o, "lib", null);
        e.version = s(o, "version", null);
        e.pkg = s(o, "pkg", null);
        e.sslWrite = s(o, "ssl_write", "SSL_write");
        e.sslRead = s(o, "ssl_read", "SSL_read");
        e.sslPeek = s(o, "ssl_peek", "SSL_peek");
        e.sslReadImpl = s(o, "ssl_read_impl", "ssl_read_impl");
        e.writeAppData = s(o, "write_app_data", "write_app_data");
        e.openAppData = s(o, "open_app_data", "open_app_data");
        return e;
    }

    private static int libScore(String base) {
        String l = base.toLowerCase(Locale.US);
        if (l.contains("monochrome")) return 30;
        if (l.contains("webviewchromium")) return 30;
        if (l.contains("chromium")) return 20;
        if (l.contains("libchrome")) return 10;
        return 0;
    }

    private static String baseName(String path) {
        int i = path.lastIndexOf('/');
        return i >= 0 ? path.substring(i + 1) : path;
    }

    /** 查本机当前 WebView 包 / 版本号 / Chromium 库路径。 */
    private static Entry detect(Context c) {
        PackageInfo pi = null;
        try {
            pi = WebView.getCurrentWebViewPackage();
        } catch (Throwable t) {
            Log.w(TAG, "getCurrentWebViewPackage: " + t);
        }
        if (pi == null) {
            String[] known = { "com.google.android.webview", "com.android.webview",
                    "com.huawei.webview" };
            for (String p : known) {
                try {
                    pi = c.getPackageManager().getPackageInfo(p, 0);
                    if (pi != null) break;
                } catch (Throwable ignored) {
                }
            }
        }
        if (pi == null || pi.applicationInfo == null) {
            Log.w(TAG, "detect: 找不到 WebView 包");
            return null;
        }
        String version = pi.versionName == null ? "" : pi.versionName;
        if (version.isEmpty()) version = String.valueOf(pi.versionCode);
        String abi = "";
        try {
            if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0)
                abi = Build.SUPPORTED_ABIS[0];
        } catch (Throwable ignored) {
        }

        String bestApk = "", bestEntry = "", bestLib = "";
        int bestScore = -1;
        long bestSize = -1;
        ArrayList<String> apks = new ArrayList<String>();
        ApplicationInfo ai = pi.applicationInfo;
        if (ai.sourceDir != null && !ai.sourceDir.isEmpty()) apks.add(ai.sourceDir);
        try {
            if (ai.splitSourceDirs != null) {
                for (String sp : ai.splitSourceDirs)
                    if (sp != null && !sp.isEmpty()) apks.add(sp);
            }
        } catch (Throwable ignored) {
        }
        for (String apk : apks) {
            ZipFile zf = null;
            try {
                zf = new ZipFile(apk);
                Enumeration<? extends ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry ze = en.nextElement();
                    String nm = ze.getName();
                    if (!nm.startsWith("lib/") || !nm.endsWith(".so")) continue;
                    if (!abi.isEmpty() && !nm.startsWith("lib/" + abi + "/")) continue;
                    String base = baseName(nm);
                    int score = libScore(base);
                    long sz = ze.getSize();
                    if (score > bestScore || (score == bestScore && sz > bestSize)) {
                        bestScore = score;
                        bestSize = sz;
                        bestLib = base;
                        bestEntry = nm;
                        bestApk = apk;
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "scan apk " + apk + ": " + t);
            } finally {
                if (zf != null) try { zf.close(); } catch (Throwable ignored) {}
            }
        }
        /* 提取式安装（extractNativeLibs=true）：直接读 nativeLibraryDir 的 .so */
        if (bestLib.isEmpty() && ai.nativeLibraryDir != null) {
            try {
                File[] fs = new File(ai.nativeLibraryDir).listFiles();
                if (fs != null) {
                    for (File f : fs) {
                        if (!f.isFile() || !f.getName().endsWith(".so")) continue;
                        int score = libScore(f.getName());
                        long sz = f.length();
                        if (score > bestScore || (score == bestScore && sz > bestSize)) {
                            bestScore = score;
                            bestSize = sz;
                            bestLib = f.getName();
                            bestEntry = "";
                            bestApk = f.getAbsolutePath();
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "scan nativeLibraryDir: " + t);
            }
        }
        if (bestLib.isEmpty()) {
            Log.w(TAG, "detect: APK 内没有找到 Chromium 库（abi=" + abi + "）");
            return null;
        }
        Entry e = new Entry();
        e.pkg = pi.packageName == null ? "" : pi.packageName;
        e.lib = bestLib;
        e.version = version;
        e.apk = bestApk;
        e.entry = bestEntry;
        Log.i(TAG, "detect: pkg=" + e.pkg + " version=" + e.version + " lib=" + e.lib
                + " entry=" + e.entry + " apk=" + e.apk);
        return e;
    }

    private static JSONObject loadCache(Context c) {
        File f = new File(c.getFilesDir(), CACHE_FILE);
        if (!f.isFile() || f.length() == 0) return null;
        try {
            JSONObject o = new JSONObject(readText(f));
            return o;
        } catch (Throwable t) {
            Log.w(TAG, "loadCache: " + t);
            return null;
        }
    }

    private static Entry cacheGet(Context c, String lib, String version) {
        JSONObject all = loadCache(c);
        if (all == null) return null;
        JSONObject o = all.optJSONObject(keyOf(lib, version));
        if (o == null) return null;
        Entry e = fromJson(o);
        if (e == null || e.sslWrite.isEmpty() || e.sslRead.isEmpty()) return null;
        e.lib = lib;
        e.version = version;
        return e;
    }

    private static void cachePut(Context c, Entry e) {
        synchronized (LOCK) {
            try {
                JSONObject all = loadCache(c);
                if (all == null) all = new JSONObject();
                all.put(keyOf(e.lib, e.version), e.toJson());
                File f = new File(c.getFilesDir(), CACHE_FILE);
                File tmp = new File(f.getPath() + ".tmp");
                writeText(tmp, all.toString());
                if (!tmp.renameTo(f)) {
                    writeText(f, all.toString());
                    tmp.delete();
                }
            } catch (Throwable t) {
                Log.w(TAG, "cachePut: " + t);
            }
        }
    }

    /** 给目标进程 cap 模块读的当前版本偏移（简单 key=value，native 不解析 JSON）。 */
    private static void writeCur(Context c, Entry e) {
        try {
            String body = "lib=" + e.lib + "\n"
                    + "version=" + e.version + "\n"
                    + "ssl_write=" + e.sslWrite + "\n"
                    + "ssl_read=" + e.sslRead + "\n"
                    + "ssl_peek=" + e.sslPeek + "\n"
                    + "ssl_read_impl=" + e.sslReadImpl + "\n"
                    + "write_app_data=" + e.writeAppData + "\n"
                    + "open_app_data=" + e.openAppData + "\n";
            File f = new File(c.getFilesDir(), CUR_FILE);
            File tmp = new File(f.getPath() + ".tmp");
            writeText(tmp, body);
            if (!tmp.renameTo(f)) {
                writeText(f, body);
                tmp.delete();
            }
        } catch (Throwable t) {
            Log.w(TAG, "writeCur: " + t);
        }
    }

    private static String cloudBase(Context c) {
        String b = AuthStore.sourceBase(c);
        if (b.isEmpty()) b = "https://api.sanbuff.com/agent";
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b;
    }

    private static HttpURLConnection openCloud(Context c, String url) throws Exception {
        HttpURLConnection conn = PinnedHttps.open(new URL(url));
        String tok = AuthStore.sourceToken(c);
        if (tok.isEmpty()) tok = AuthStore.token(c);
        if (!tok.isEmpty()) {
            conn.setRequestProperty("X-Agent-Token", tok);
            conn.setRequestProperty("Authorization", "Bearer " + tok);
        }
        return conn;
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return bo.toString("UTF-8");
        } finally {
            in.close();
        }
    }

    private static String readText(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return bo.toString("UTF-8");
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
    }

    private static void writeText(File f, String s) throws Exception {
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(s.getBytes("UTF-8"));
        } finally {
            try { out.close(); } catch (Throwable ignored) {}
        }
    }

    private static Entry cloudGet(Context c, String lib, String version) {
        HttpURLConnection conn = null;
        try {
            String url = cloudBase(c) + "/chromium?lib="
                    + URLEncoder.encode(lib, "UTF-8") + "&version="
                    + URLEncoder.encode(version, "UTF-8");
            conn = openCloud(c, url);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(5000);
            int code = conn.getResponseCode();
            InputStream in = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String text = readAll(in);
            if (code < 200 || code >= 300) {
                Log.i(TAG, "cloudGet " + code + ": " + text);
                return null;
            }
            JSONObject o = new JSONObject(text);
            if (!o.optBoolean("found", false)) {
                Log.i(TAG, "cloudGet: not found " + lib + "@" + version);
                return null;
            }
            Entry e = fromJson(o);
            if (e == null || e.sslWrite.isEmpty() || e.sslRead.isEmpty()) return null;
            e.lib = lib;
            e.version = version;
            Log.i(TAG, "cloudGet hit: " + lib + "@" + version);
            return e;
        } catch (Throwable t) {
            Log.w(TAG, "cloudGet: " + t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void cloudPutAsync(final Context c, final Entry e) {
        if (e == null) return;
        Thread t = new Thread(new PutTask(c, e), "chromium-put");
        t.setDaemon(true);
        t.start();
    }

    /** 本地解析（native chromium_ssl_loc）。 */
    private static Entry locateNative(Context c, Entry d) {
        try {
            String entry = d.entry == null ? "" : d.entry;
            Object r = VApp.nativeExc(VApp.NC_CHROMIUM_LOCATE, d.apk, entry, null);
            if (!(r instanceof String)) {
                Log.w(TAG, "native locate returned null");
                return null;
            }
            String js = (String) r;
            JSONObject o = new JSONObject(js);
            if (o.has("error")) {
                Log.w(TAG, "native locate error: " + o.optString("error"));
                return null;
            }
            Entry e = fromJson(o);
            if (e == null || e.sslWrite.isEmpty() || e.sslRead.isEmpty()
                    || "0x0".equals(e.sslWrite) || "0x0".equals(e.sslRead)) {
                Log.w(TAG, "native locate: empty offsets: " + js);
                return null;
            }
            e.lib = d.lib;
            e.version = d.version;
            e.pkg = d.pkg;
            Log.i(TAG, "native locate ok: " + e.lib + "@" + e.version
                    + " w=" + e.sslWrite + " r=" + e.sslRead);
            return e;
        } catch (Throwable t) {
            Log.w(TAG, "locateNative: " + t);
            return null;
        }
    }

    /** 解析（本地缓存 → 云端 → 本机扫描），返回带偏移的 Entry。 */
    public static Entry warmUp(Context c) {
        synchronized (LOCK) {
            if (sEntry != null) return sEntry;
            Entry d = detect(c);
            if (d == null) return null;
            Entry e = cacheGet(c, d.lib, d.version);
            if (e != null) {
                e.apk = d.apk;
                e.entry = d.entry;
                e.pkg = d.pkg;
                sEntry = e;
                writeCur(c, e);
                Log.i(TAG, "cache hit: " + d.lib + "@" + d.version
                        + " w=" + e.sslWrite + " r=" + e.sslRead);
                return e;
            }
            e = cloudGet(c, d.lib, d.version);
            if (e != null) {
                e.apk = d.apk;
                e.entry = d.entry;
                e.pkg = d.pkg;
                cachePut(c, e);
                sEntry = e;
                writeCur(c, e);
                return e;
            }
            e = locateNative(c, d);
            if (e != null) {
                cachePut(c, e);
                sEntry = e;
                writeCur(c, e);
                cloudPutAsync(c, e);
                return e;
            }
            Log.w(TAG, "resolve failed for " + d.lib + "@" + d.version);
            return null;
        }
    }

    public static void warmUpAsync(final Context c) {
        synchronized (LOCK) {
            if (sWarmStarted) return;
            sWarmStarted = true;
        }
        Thread t = new Thread(new WarmTask(c), "chromium-warm");
        t.setDaemon(true);
        t.start();
    }

    private static final class WarmTask implements Runnable {
        private final Context mCtx;
        WarmTask(Context c) { mCtx = c.getApplicationContext(); }
        @Override public void run() {
            try {
                warmUp(mCtx);
            } catch (Throwable t) {
                Log.w(TAG, "warmUp: " + t);
            }
        }
    }

    private static final class PutTask implements Runnable {
        private final Context mCtx;
        private final Entry mEntry;
        PutTask(Context c, Entry e) {
            mCtx = c.getApplicationContext();
            mEntry = e;
        }
        @Override public void run() {
            try {
                String tok = AuthStore.sourceToken(mCtx);
                if (tok.isEmpty()) tok = AuthStore.token(mCtx);
                if (tok.isEmpty()) {
                    Log.i(TAG, "cloudPut skipped (not logged in)");
                    return;
                }
                JSONObject body = mEntry.toJson();
                byte[] data = body.toString().getBytes("UTF-8");
                HttpURLConnection conn = openCloud(mCtx, cloudBase(mCtx) + "/chromium");
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(2500);
                conn.setReadTimeout(5000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(data.length);
                OutputStream out = conn.getOutputStream();
                try { out.write(data); } finally { out.close(); }
                int code = conn.getResponseCode();
                InputStream in = (code >= 200 && code < 300)
                        ? conn.getInputStream() : conn.getErrorStream();
                String resp = readAll(in);
                conn.disconnect();
                Log.i(TAG, "cloudPut " + code + ": " + resp);
            } catch (Throwable t) {
                Log.w(TAG, "cloudPut: " + t);
            }
        }
    }

}

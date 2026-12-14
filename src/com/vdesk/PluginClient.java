package com.vdesk;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;

/** 插件目录与下载：列表走后端鉴权接口，文件走 OSS 签名 URL；按版本扣积分。 */
public final class PluginClient {

    private PluginClient() {
    }

    /** GET /plugins（需登录）。返回 {points, plugins:[...]}。 */
    public static JSONObject list(Context c) throws Exception {
        return getJson(c, "/plugins");
    }

    /** 完整下载并安装：申请签名 URL → 下载 → 校验大小/SHA256 → 落到 metadata.path。
     *  阻塞（后台线程）；返回给用户看的 ok/ERR 文案。 */
    public static String install(Context c, String id) {
        try {
            JSONObject d = getJson(c,
                    "/plugins/download?id=" + URLEncoder.encode(id, "UTF-8"));
            String url = d.optString("url", "");
            String path = d.optString("path", "");
            long size = d.optLong("size", 0);
            String sha = d.optString("sha256", "");
            if ("server".equals(d.optString("via", ""))) {
                String base = AuthStore.sourceBase(c);
                if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
                url = base + "/plugin-file?id=" + URLEncoder.encode(id, "UTF-8");
            }
            if (url.isEmpty()) return "ERR 下载地址为空";
            File dest = safeFile(c, path);
            if (dest == null) return "ERR 插件路径非法";
            File dir = dest.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return "ERR 建目录失败";
            File tmp = new File(dest.getPath() + ".tmp");
            long got = fetch(c, url, tmp);
            if (got <= 0) { tmp.delete(); return "ERR 下载失败"; }
            if (size > 0 && got != size) {
                tmp.delete();
                return "ERR 下载不完整（" + got + "/" + size + " 字节）";
            }
            if (!sha.isEmpty() && !sha.equalsIgnoreCase(sha256(tmp))) {
                tmp.delete();
                return "ERR 校验失败（SHA256 不匹配）";
            }
            if (!tmp.renameTo(dest)) {
                dest.delete();
                if (!tmp.renameTo(dest)) return "ERR 保存插件失败";
            }
            int charged = d.optInt("charged", 0);
            int balance = d.optInt("balance", 0);
            String money = charged > 0
                    ? "扣 " + charged + " 积分，余额 " + balance
                    : "余额 " + balance;
            if (dest.getName().endsWith(".apk")) {
                /* 安装包插件：下载后自动拉起系统安装器（用户仍需点“安装”）。 */
                Uri apkUri = copyToDownloads(c, dest);
                if (apkUri == null) {
                    return "ok 插件已下载（" + money + "）；文件在 "
                            + dest.getAbsolutePath() + "，请手动安装";
                }
                return launchInstaller(c, apkUri, money);
            }
            return "ok 已下载并安装（" + money + "）";
        } catch (Throwable t) {
            return "ERR " + t.getMessage();
        }
    }

    /** 把下载好的插件 APK 复制到 Downloads，供用户手动安装。 */
    /** 复制到 Downloads，返回安装器可读的 content URI（API<29 返回 null，退回手动安装）。 */
    private static Uri copyToDownloads(Context c, File src) {
        String name = src.getName();
        try {
            if (Build.VERSION.SDK_INT < 29) {
                File dl = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS);
                if (!dl.isDirectory() && !dl.mkdirs()) return null;
                File dst = new File(dl, name);
                InputStream in = new FileInputStream(src);
                FileOutputStream out = new FileOutputStream(dst);
                try {
                    byte[] b = new byte[65536];
                    int n;
                    while ((n = in.read(b)) > 0) out.write(b, 0, n);
                } finally {
                    in.close();
                    out.close();
                }
                return null;   /* file:// 不能交给安装器，交给用户手动装 */
            }
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE,
                    "application/vnd.android.package-archive");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS);
            Uri uri = c.getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return null;
            InputStream in = new FileInputStream(src);
            java.io.OutputStream out = c.getContentResolver().openOutputStream(uri);
            if (out == null) { in.close(); return null; }
            try {
                byte[] b = new byte[65536];
                int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
            } finally {
                in.close();
                out.close();
            }
            return uri;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 自动拉起系统安装器；未开“安装未知应用”时先引导到设置页。 */
    private static String launchInstaller(Context c, Uri uri, String money) {
        try {
            PackageManager pm = c.getPackageManager();
            if (Build.VERSION.SDK_INT >= 26 && !pm.canRequestPackageInstalls()) {
                Intent s = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + c.getPackageName()));
                s.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(s);
                return "ok 插件已下载（" + money
                        + "）；请先允许本应用“安装未知应用”，返回后再点下载";
            }
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return "ok 插件已下载（" + money + "），已打开安装器，请确认安装";
        } catch (Throwable t) {
            return "ok 插件已下载（" + money + "）；打开安装器失败: " + t
                    + "，请到 Downloads 手动安装";
        }
    }

    /** 本地是否已安装：APK 插件看包名，普通组件看文件大小。 */
    public static boolean installed(Context c, JSONObject p) {
        String pkg = p.optString("package", "");
        if (!pkg.isEmpty()) {
            try {
                c.getPackageManager().getPackageInfo(pkg, 0);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
        File f = safeFile(c, p.optString("path", ""));
        long size = p.optLong("size", 0);
        return f != null && f.isFile() && size > 0 && f.length() == size;
    }

    /** 删除本地文件（不退款；同版本再下载不重复扣分）。 */
    public static boolean remove(Context c, JSONObject p) {
        File f = safeFile(c, p.optString("path", ""));
        return f != null && (!f.exists() || f.delete());
    }

    /** 在 filesDir 下安全解析相对路径；拒绝绝对路径与 ..。 */
    private static File safeFile(Context c, String rel) {
        if (rel == null || rel.isEmpty() || rel.startsWith("/")
                || rel.contains("..") || rel.contains("\\")) {
            return null;
        }
        try {
            File base = c.getFilesDir().getCanonicalFile();
            File f = new File(base, rel).getCanonicalFile();
            if (!f.getPath().startsWith(base.getPath() + File.separator)) return null;
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONObject getJson(Context c, String path) throws Exception {
        String base = AuthStore.sourceBase(c);
        String token = AuthStore.token(c);
        if (base.isEmpty() || token.isEmpty()) throw new Exception("未登录或登录已过期");
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        HttpURLConnection conn = null;
        try {
            conn = com.sanbuff.ai.platform.PinnedHttps.open(new URL(base + path));
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("X-Agent-Token", token);
            int code = conn.getResponseCode();
            InputStream in = code == 200 ? conn.getInputStream() : conn.getErrorStream();
            String body = in == null ? "" : readAll(in);
            JSONObject o = new JSONObject(body.isEmpty() ? "{}" : body);
            if (code != 200) {
                throw new Exception(o.optString("error", "HTTP " + code));
            }
            return o;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static long fetch(Context c, String url, File out) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = com.sanbuff.ai.platform.PinnedHttps.open(new URL(url));
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(120000);
            String token = AuthStore.token(c);
            if (!token.isEmpty()) conn.setRequestProperty("X-Agent-Token", token);
            if (conn.getResponseCode() != 200) return -1;
            InputStream in = conn.getInputStream();
            FileOutputStream fo = new FileOutputStream(out);
            long got = 0;
            byte[] buf = new byte[65536];
            int n;
            try {
                while ((n = in.read(buf)) > 0) {
                    fo.write(buf, 0, n);
                    got += n;
                }
            } finally {
                in.close();
                fo.close();
            }
            return got;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return new String(bo.toByteArray(), "UTF-8");
        } finally {
            in.close();
        }
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
        } finally {
            in.close();
        }
        StringBuilder sb = new StringBuilder(64);
        for (byte x : md.digest()) {
            sb.append(Character.forDigit((x >> 4) & 0xf, 16));
            sb.append(Character.forDigit(x & 0xf, 16));
        }
        return sb.toString();
    }
}

package com.sanbuff.vdesk;

import com.sanbuff.vdesk.app.AppInfo;
import com.sanbuff.vdesk.app.AppRepository;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** 宿主侧：把目标 APK 里的 classesN.dex 抽到 cache，并给插件发只读 fd 的 token。 */
public final class DexFileStore {
    public static final String AUTHORITY = "com.sanbuff.vdesk.dexfiles";
    private static final long MAX_DEX_BYTES = 256L * 1024 * 1024;
    private static final int MAX_TOKENS = 256;

    private static final LinkedHashMap<String, File> TOKENS =
            new LinkedHashMap<String, File>(64, 0.75f, true);

    private static final Pattern DEX_ENTRY = Pattern.compile("classes(\\d*)\\.dex");

    private DexFileStore() {
    }

    public static synchronized File lookup(String token) {
        return token == null ? null : TOKENS.get(token);
    }

    public static synchronized String register(File f) {
        while (TOKENS.size() >= MAX_TOKENS) {
            java.util.Iterator<java.util.Map.Entry<String, File>> it =
                    TOKENS.entrySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        TOKENS.put(token, f);
        return "content://" + AUTHORITY + "/dex/" + token;
    }

    /** 抽取 pkg 的所有 classesN.dex，返回 [{index,name,size,hash,uri}]。 */
    public static JSONArray prepare(Context c, String pkg) throws Exception {
        if (pkg == null || pkg.isEmpty()) throw new Exception("缺少包名");
        String apk = null;
        for (AppInfo a : AppRepository.get().getApps()) {
            if (pkg.equals(a.packageName)) {
                apk = a.apkPath;
                break;
            }
        }
        if (apk == null || apk.isEmpty()) throw new Exception("找不到应用: " + pkg);
        File apkF = new File(apk);
        if (!apkF.isFile()) throw new Exception("APK 不存在: " + apk);

        String key = smallHash(apk + ":" + apkF.length() + ":" + apkF.lastModified());
        File dir = new File(new File(c.getFilesDir(), "dex_cache"), key);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("建 dex 缓存目录失败");

        List<ZipEntry> entries = new ArrayList<ZipEntry>();
        ZipFile z = null;
        try {
            z = new ZipFile(apkF);
            java.util.Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (DEX_ENTRY.matcher(e.getName()).matches()) entries.add(e);
            }
            /* 手写插入排序：d8 在这套环境里不接受嵌套的 Comparator<...> 泛型类。 */
            for (int i = 1; i < entries.size(); i++) {
                ZipEntry x = entries.get(i);
                int xi = dexIndex(x.getName());
                int j = i - 1;
                while (j >= 0 && dexIndex(entries.get(j).getName()) > xi) {
                    entries.set(j + 1, entries.get(j));
                    j--;
                }
                entries.set(j + 1, x);
            }
            JSONArray out = new JSONArray();
            for (int i = 0; i < entries.size(); i++) {
                ZipEntry e = entries.get(i);
                if (e.getSize() > MAX_DEX_BYTES) throw new Exception("dex 过大: " + e.getName());
                File dest = new File(dir, e.getName());
                if (!dest.isFile() || dest.length() != e.getSize()) {
                    extract(z, e, dest);
                }
                String hash = hashOf(dest);
                JSONObject o = new JSONObject();
                o.put("index", dexIndex(e.getName()));
                o.put("name", e.getName());
                o.put("size", dest.length());
                o.put("hash", hash);
                o.put("uri", register(dest));
                out.put(o);
            }
            if (out.length() == 0) throw new Exception("APK 里没有 classes*.dex");
            return out;
        } finally {
            if (z != null) try { z.close(); } catch (Throwable ignored) { }
        }
    }

    private static int dexIndex(String name) {
        Matcher m = DEX_ENTRY.matcher(name);
        if (!m.matches()) return Integer.MAX_VALUE;
        String n = m.group(1);
        return n == null || n.isEmpty() ? 1 : Integer.parseInt(n);
    }

    private static void extract(ZipFile z, ZipEntry e, File dest) throws Exception {
        File tmp = new File(dest.getPath() + ".tmp");
        InputStream in = z.getInputStream(e);
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            byte[] b = new byte[65536];
            int n;
            long total = 0;
            while ((n = in.read(b)) > 0) {
                total += n;
                if (total > MAX_DEX_BYTES) throw new Exception("dex 过大: " + e.getName());
                out.write(b, 0, n);
            }
        } finally {
            in.close();
            out.close();
        }
        if (!tmp.renameTo(dest)) {
            dest.delete();
            if (!tmp.renameTo(dest)) throw new Exception("保存 dex 失败: " + e.getName());
        }
    }

    /** dex 内容 SHA-256；sidecar 缓存避免每次重算。 */
    private static String hashOf(File f) throws Exception {
        File side = new File(f.getPath() + ".sha256");
        if (side.isFile() && side.lastModified() >= f.lastModified()) {
            byte[] b = new byte[(int) Math.min(128, side.length())];
            FileInputStream in = new FileInputStream(side);
            try {
                int n = in.read(b);
                if (n > 0) return new String(b, 0, n, "UTF-8").trim();
            } finally {
                in.close();
            }
        }
        String h = sha256(f);
        FileOutputStream out = new FileOutputStream(side);
        try {
            out.write(h.getBytes("UTF-8"));
        } finally {
            out.close();
        }
        return h;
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
        return hex(md.digest());
    }

    private static String smallHash(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return hex(md.digest(s.getBytes("UTF-8")));
    }

    private static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte x : d) {
            sb.append(Character.forDigit((x >> 4) & 0xf, 16));
            sb.append(Character.forDigit(x & 0xf, 16));
        }
        return sb.toString();
    }
}

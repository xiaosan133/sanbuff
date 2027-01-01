package com.sanbuff.vdesk;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;

/**
 * adb 调试/运维接口：替代 release 构建（非 debuggable、run-as 不可用）的文件访问。
 *
 * 只对 adb shell / root（callingUid 2000/0）或本应用开放；路径限制在应用 dataDir 内。
 * 用法（adb shell）：
 *   content read  --uri content://com.sanbuff.vdesk.ops/file/files/sdk_license.txt
 *   content write --uri content://com.sanbuff.vdesk.ops/file/files/llm_config.json < local.json
 *   content call  --uri content://com.sanbuff.vdesk.ops --method ls    --arg files
 *   content call  --uri content://com.sanbuff.vdesk.ops --method stat  --arg files/sdk_license.txt
 *   content call  --uri content://com.sanbuff.vdesk.ops --method md5   --arg files/sdk_license.txt
 *   content call  --uri content://com.sanbuff.vdesk.ops --method rm    --arg files/compat.bin
 *   content call  --uri content://com.sanbuff.vdesk.ops --method mkdir --arg files/x
 *   content call  --uri content://com.sanbuff.vdesk.ops --method info
 */
public final class OpsProvider extends ContentProvider {
    public static final String AUTHORITY = "com.sanbuff.vdesk.ops";

    private static void checkCaller() {
        int uid = Binder.getCallingUid();
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) {
            throw new SecurityException("ops: only adb shell/root");
        }
    }

    private File root() {
        return getContext().getDataDir();
    }

    private File resolve(String rel) throws FileNotFoundException {
        if (rel == null) rel = "";
        while (rel.startsWith("/")) rel = rel.substring(1);
        File r = root();
        try {
            String rc = r.getCanonicalPath();
            File f = rel.isEmpty() ? r : new File(r, rel);
            String c = f.getCanonicalPath();
            if (!c.equals(rc) && !c.startsWith(rc + "/")) {
                throw new SecurityException("ops: 路径越界");
            }
            return f;
        } catch (java.io.IOException e) {
            throw new FileNotFoundException(e.toString());
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return "application/octet-stream";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("ops: insert 不支持");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("ops: delete 不支持（用 call --method rm）");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("ops: update 不支持");
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        checkCaller();
        File f = resolve(relOf(uri));
        if (f.isDirectory()) throw new FileNotFoundException("ops: 是目录 " + f);
        int m;
        if (mode == null || mode.equals("r")) {
            m = ParcelFileDescriptor.MODE_READ_ONLY;
        } else if (mode.startsWith("w")) {
            m = ParcelFileDescriptor.MODE_CREATE
                    | ParcelFileDescriptor.MODE_WRITE_ONLY
                    | ParcelFileDescriptor.MODE_TRUNCATE;
        } else {
            throw new FileNotFoundException("ops: mode 不支持 " + mode);
        }
        return ParcelFileDescriptor.open(f, m);
    }

    /** uri: content://authority/file/<rel...>（无 /file 前缀时整条 path 即相对路径）。 */
    private static String relOf(Uri uri) {
        List<String> segs = uri.getPathSegments();
        if (segs == null || segs.isEmpty()) return "";
        int start = "file".equals(segs.get(0)) ? 1 : 0;
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < segs.size(); i++) {
            if (i > start) sb.append('/');
            sb.append(segs.get(i));
        }
        return sb.toString();
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        checkCaller();
        Bundle out = new Bundle();
        try {
            String rel = arg;
            if (extras != null && extras.getString("path") != null) rel = extras.getString("path");
            switch (method == null ? "" : method) {
                case "ls":
                    out.putString("out", ls(resolve(rel == null ? "" : rel)));
                    break;
                case "stat":
                    out.putString("out", stat(resolve(rel)));
                    break;
                case "md5":
                    out.putString("out", md5(resolve(rel)));
                    break;
                case "rm":
                    out.putString("out", rm(resolve(rel)));
                    break;
                case "mkdir":
                    out.putString("out", mkdir(resolve(rel)));
                    break;
                case "info":
                    out.putString("out", "pkg=" + getContext().getPackageName()
                            + " dataDir=" + root().getAbsolutePath());
                    break;
                default:
                    throw new IllegalArgumentException("未知方法: " + method);
            }
            out.putInt("ok", 1);
        } catch (Throwable t) {
            out.putInt("ok", 0);
            out.putString("out", "ERR: " + t);
        }
        return out;
    }

    private static String ls(File dir) {
        if (!dir.isDirectory()) return "不是目录: " + dir.getAbsolutePath();
        File[] fs = dir.listFiles();
        if (fs == null || fs.length == 0) return "(空)";
        Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
        StringBuilder sb = new StringBuilder();
        for (File f : fs) {
            sb.append(f.isDirectory() ? "d " : "- ");
            sb.append(f.length()).append(' ').append(f.lastModified())
                    .append(' ').append(f.getName()).append('\n');
        }
        return sb.toString();
    }

    private static String stat(File f) {
        return "exists=" + f.exists() + " isdir=" + f.isDirectory()
                + " size=" + f.length() + " mtime=" + f.lastModified()
                + " path=" + f.getAbsolutePath();
    }

    private static String md5(File f) throws Exception {
        if (!f.isFile()) throw new FileNotFoundException("非文件: " + f.getAbsolutePath());
        MessageDigest md = MessageDigest.getInstance("MD5");
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
        } finally {
            in.close();
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static String rm(File f) {
        if (!f.exists()) return "不存在";
        return deleteRec(f) ? "ok" : "失败";
    }

    private static boolean deleteRec(File f) {
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) for (File c : cs) deleteRec(c);
        }
        return f.delete();
    }

    private static String mkdir(File f) {
        return (f.mkdirs() || f.isDirectory()) ? "ok" : "失败";
    }
}

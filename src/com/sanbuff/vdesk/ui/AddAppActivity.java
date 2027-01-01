package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.app.AppConfigFile;
import com.sanbuff.vdesk.app.AppIcons;
import com.sanbuff.vdesk.app.AppInfo;
import com.sanbuff.vdesk.app.AppRepository;
import com.sanbuff.vdesk.app.ManifestFinder;

import android.Manifest;
import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.json.JSONArray;
import org.json.JSONObject;

/** 添加应用：两种方式（手机已安装应用 / 手机存储里的 APK）。 */
public class AddAppActivity extends Activity {

    private static final String TAG = "VDeskAdd";
    private static final int REQ_STORAGE = 201;
    /** 扫 sdcard 时的最大目录深度，避免整卡递归拖慢列表。 */
    private static final int APK_SCAN_DEPTH = 5;

    private static boolean isApkFile(String name) {
        return name != null && name.toLowerCase(Locale.US).endsWith(".apk");
    }

    private static boolean isArchiveFile(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.US);
        return n.endsWith(".xapk") || n.endsWith(".apks");
    }

    private static boolean isImportableFile(String name) {
        return isApkFile(name) || isArchiveFile(name);
    }

    private ListView mList;
    private Button mBtnImport;
    private Button mBtnModePhone;
    private Button mBtnModeData;

    private final Handler mHandler = new Handler(Looper.getMainLooper());

    // 手机模式数据（包可见，供静态嵌套适配器使用）
    List<ApplicationInfo> mInstalled = new ArrayList<>();
    boolean[] mCheckedPhone;
    /** **两个模式各自的勾选数组**：`mChecked` 只是"当前模式那个"的别名。
     *  只有一份数组时切回来会带着另一个模式的长度（数据区 3 个 APK → 切回手机模式 100 个应用
     *  ⇒ `mChecked[3]` 越界，实测崩在 RowAdapter.getView），而且各模式的勾选也会互相覆盖。 */
    boolean[] mCheckedApk;
    /** 当前模式的勾选数组（适配器与 doImport 都按它取下标）。 */
    boolean[] mChecked = new boolean[0];
    /** 已安装应用标签缓存（后台线程一次取好，列表绘制直接用）。 */
    java.util.Map<String, String> mLabels = new java.util.HashMap<>();
    private boolean mLoadingInstalled;

    // 数据区模式数据
    List<File> mApkFiles = new ArrayList<>();
    /** 数据区图标缓存（key=apk 绝对路径）：每个 APK 只解析一次 resources。 */
    final java.util.Map<String, Drawable> mApkIconCache = new java.util.HashMap<>();

    boolean mDataMode;
    private RowAdapter mRowAdapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_add_app);

        mList = findViewById(R.id.list);
        mBtnImport = findViewById(R.id.btnImport);
        mBtnModePhone = findViewById(R.id.btnModePhone);
        mBtnModeData = findViewById(R.id.btnModeData);

        mBtnModePhone.setOnClickListener(v -> setMode(false));
        mBtnModeData.setOnClickListener(v -> setMode(true));

        mBtnImport.setOnClickListener(v -> doImport());

        setMode(false);
    }

    /** 已安装应用列表在后台线程加载：getInstalledApplications、逐包 getLaunchIntentForPackage、
     *  按名称排序都要跨 PM IPC / 读资源，主线程同步会把进入页面卡住。 */
    private void loadInstalledAsync() {
        if (mLoadingInstalled) return;
        mLoadingInstalled = true;
        mBtnImport.setText("加载中…");
        mBtnImport.setEnabled(false);
        final PackageManager pm = getPackageManager();
        final String self = getPackageName();
        new Thread(() -> {
            List<ApplicationInfo> apps = new ArrayList<>();
            java.util.Map<String, String> labels = new java.util.HashMap<>();
            try {
                List<ApplicationInfo> all = pm.getInstalledApplications(0);
                // 只留"用户能启动的应用"：排掉自身、系统应用（含被更新过的系统应用）、以及没有
                // LAUNCHER 入口的包（纯服务/库、框架组件）。光排 FLAG_SYSTEM 不够 —— 华为这类预装
                // vendor 应用 uid≥10000 但仍带这个位，靠"有启动入口"才滤得干净。
                for (ApplicationInfo ai : all) {
                    if (ai.packageName.equals(self)) continue;
                    if ((ai.flags & (ApplicationInfo.FLAG_SYSTEM
                            | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) continue;
                    if (pm.getLaunchIntentForPackage(ai.packageName) == null) continue;
                    String lb = "";
                    try {
                        lb = String.valueOf(pm.getApplicationLabel(ai));
                    } catch (Throwable ignored) {
                    }
                    labels.put(ai.packageName, lb);
                    apps.add(ai);
                }
                Collections.sort(apps, new LabelMapComparator(labels));
            } catch (Throwable ignored) {
            }
            final List<ApplicationInfo> out = apps;
            final java.util.Map<String, String> lbs = labels;
            mHandler.post(() -> {
                mLoadingInstalled = false;
                if (isFinishing()) return;
                mInstalled = out;
                mLabels = lbs;
                mCheckedPhone = new boolean[out.size()];
                if (!mDataMode) {
                    mChecked = mCheckedPhone;
                    if (mRowAdapter != null) mRowAdapter.notifyDataSetChanged();
                    refreshImportButton();
                } else if (mChecked == null) {
                    mChecked = mCheckedPhone;
                }
            });
        }, "installed-apps").start();
    }

    /** 按预取好的应用名排序（d8 对匿名泛型内部类有坑，用静态嵌套类）。 */
    private static class LabelMapComparator implements Comparator {
        private final java.util.Map<String, String> mLabels;

        LabelMapComparator(java.util.Map<String, String> labels) {
            mLabels = labels;
        }

        @Override
        public int compare(Object a, Object b) {
            String la = mLabels.get(((ApplicationInfo) a).packageName);
            String lb = mLabels.get(((ApplicationInfo) b).packageName);
            return (la == null ? "" : la).compareTo(lb == null ? "" : lb);
        }
    }

    private void setMode(boolean data) {
        mDataMode = data;
        mBtnModePhone.setEnabled(data);
        mBtnModeData.setEnabled(!data);
        if (data) {
            if (ensureStoragePermission()) {
                loadApkFiles();
            } else {
                mApkFiles.clear();
                mCheckedApk = new boolean[0];
            }
        } else if (mCheckedPhone == null && !mLoadingInstalled) {
            loadInstalledAsync();
        }
        /* 切模式只换"当前那份"数组（长度必然与列表一致 ⇒ 适配器取下标不会越界）；
         * 手机列表后台加载未完成时数组还是 null，先给空数组占位，加载完再替换。 */
        boolean[] cur = data ? mCheckedApk : mCheckedPhone;
        mChecked = cur != null ? cur : new boolean[0];
        mBtnImport.setText("导入所选 (0)");
        mBtnImport.setEnabled(false);
        mRowAdapter = new RowAdapter(this);
        mList.setAdapter(mRowAdapter);
    }

    /** 读 sdcard 需要运行时权限（targetSdk 29 + requestLegacyExternalStorage）。 */
    private boolean ensureStoragePermission() {
        if (Build.VERSION.SDK_INT < 23) return true;
        if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_STORAGE);
        return false;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_STORAGE) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            if (mDataMode) setMode(true);
        } else {
            Toast.makeText(this, "需要存储权限才能读取手机里的 APK", Toast.LENGTH_LONG).show();
        }
    }

    private int mScanSeq;

    private static final int SCAN_THREADS = 6;
    private static final long SCAN_MAX_WAIT_MS = 30000;

    private static boolean skipScanDir(String dn) {
        return dn.equals("target_cache") || dn.equals("Android") || dn.startsWith(".");
    }

    private void loadApkFiles() {
        final File root = Environment.getExternalStorageDirectory();
        final int seq = ++mScanSeq;
        mApkFiles.clear();
        mCheckedApk = new boolean[0];
        if (mDataMode) {
            mChecked = mCheckedApk;
            if (mRowAdapter != null) mRowAdapter.notifyDataSetChanged();
        }
        mBtnImport.setText("正在扫描…");
        mBtnImport.setEnabled(false);
        /* 整卡扫描放后台并发遍历：Android 12 上 sdcard 走 FUSE，单线程逐个 stat 目录慢
         * （实测整个深度 5 扫描约 16s）；多线程重叠 IO 延迟，扫到一个就立即显示一个。 */
        new Thread(() -> {
            ExecutorService pool = Executors.newFixedThreadPool(SCAN_THREADS);
            AtomicInteger pending = new AtomicInteger(1);
            submitScan(pool, pending, root, 0, seq);
            try {
                if (!pool.awaitTermination(SCAN_MAX_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    pool.shutdownNow();
                }
            } catch (InterruptedException e) {
                pool.shutdownNow();
            }
            mHandler.post(() -> {
                if (isFinishing() || seq != mScanSeq) return;
                if (mDataMode) refreshImportButton();
            });
        }, "apk-scan").start();
    }

    /** 扫到一个就立即追加到 UI 列表，不等整轮扫描结束。 */
    private void onApkFound(final File f, final int seq) {
        mHandler.post(() -> {
            if (isFinishing() || seq != mScanSeq || !mDataMode) return;
            mApkFiles.add(f);
            mCheckedApk = Arrays.copyOf(mCheckedApk, mApkFiles.size());
            mChecked = mCheckedApk;
            if (mRowAdapter != null) mRowAdapter.notifyDataSetChanged();
            refreshImportButton();
        });
    }

    private void submitScan(final ExecutorService pool, final AtomicInteger pending,
                            final File dir, final int depth, final int seq) {
        pool.execute(() -> {
            try {
                collectApks(dir, depth, seq, pool, pending);
            } catch (Throwable ignored) {
            } finally {
                if (pending.decrementAndGet() == 0) pool.shutdown();
            }
        });
    }

    private void collectApks(File dir, int depth, final int seq,
                             ExecutorService pool, AtomicInteger pending) {
        if (dir == null || depth > APK_SCAN_DEPTH) return;
        String dn = dir.getName();
        /* Android/ 下有大量受保护或无关的目录，隐藏目录不扫，避免拖慢列表。 */
        if (skipScanDir(dn)) {
            return;
        }
        /* target_apk 里已有完整目标布局（base.apk + splits + lib），但**不代表**已在桌面
         * 注册：命令行/脚本铺进来的目标不会写 AppRepository。把"未注册"的列出来，导入时
         * 只补登记、不复制（重新拷贝会覆盖现成的 base.apk/splits）。 */
        if (dn.equals("target_apk")) {
            File[] subs = dir.listFiles();
            if (subs != null) {
                for (File sub : subs) {
                    if (!sub.isDirectory()) continue;
                    File base = new File(sub, "base.apk");
                    if (base.isFile() && !AppRepository.get().contains(sub.getName())) {
                        onApkFound(base, seq);
                    }
                }
            }
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            String name = f.getName();
            if (isImportableFile(name)) {
                onApkFound(f, seq);
            } else if (f.isDirectory()) {
                if (depth >= APK_SCAN_DEPTH || skipScanDir(name)) continue;
                pending.incrementAndGet();
                submitScan(pool, pending, f, depth + 1, seq);
            }
        }
    }

    /** 数据区文件 → 目标包名：target_apk/<pkg>/base.apk 用目录名；其余按文件名去扩展名。 */
    private static String apkPkg(File f) {
        File p = f.getParentFile();
        if (p != null && p.getParentFile() != null
                && "target_apk".equals(p.getParentFile().getName())) {
            return p.getName();
        }
        String n = f.getName();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    private static boolean underTargetApk(File f) {
        File p = f.getParentFile();
        return p != null && p.getParentFile() != null
                && "target_apk".equals(p.getParentFile().getName());
    }

    /** 已铺好 target_apk 布局的目标：只登记，不复制/不重建 lib。 */
    private AppInfo registerExistingTarget(File baseApk, String pkg) {
        String label = pkg;
        try {
            PackageManager pm = getPackageManager();
            PackageInfo pi = pm.getPackageArchiveInfo(baseApk.getAbsolutePath(), 0);
            if (pi != null && pi.applicationInfo != null) {
                ApplicationInfo ai = pi.applicationInfo;
                ai.sourceDir = baseApk.getAbsolutePath();
                ai.publicSourceDir = baseApk.getAbsolutePath();
                CharSequence cs = pm.getApplicationLabel(ai);
                if (cs != null && cs.length() > 0) label = cs.toString();
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "label " + pkg + ": " + t);
        }
        AppInfo app = resolveTargetInfo(pkg, label, baseApk);
        File lib = new File(baseApk.getParentFile(), "lib");
        if (lib.isDirectory()) app.nativeDir = lib.getAbsolutePath();
        return app;
    }

    void refreshImportButton() {
        int count = 0;
        for (boolean c : mChecked) {
            if (c) {
                count++;
            }
        }
        mBtnImport.setText("导入所选 (" + count + ")");
        mBtnImport.setEnabled(count > 0);
    }

    private void doImport() {
        final List<File> apkFiles = new ArrayList<>();
        final List<Integer> installed = new ArrayList<>();
        for (int i = 0; i < mChecked.length; i++) {
            if (!mChecked[i]) continue;
            if (mDataMode) apkFiles.add(mApkFiles.get(i));
            else installed.add(i);
        }
        final boolean dataMode = mDataMode;
        final int total = dataMode ? apkFiles.size() : installed.size();
        if (total == 0) return;

        mBtnImport.setEnabled(false);
        final PackageManager pm = getPackageManager();
        new Thread(() -> {
            int done = 0;
            for (int k = 0; k < total; k++) {
                AppInfo app = null;
                if (dataMode) {
                    File src = apkFiles.get(k);
                    if (underTargetApk(src)) {
                        app = registerExistingTarget(src, apkPkg(src));
                    } else if (isArchiveFile(src.getName())) {
                        app = importArchive(src);
                        if (app == null) {
                            android.util.Log.w(TAG, "skip unreadable archive: " + src);
                            continue;
                        }
                    } else {
                        /* sdcard 上的 APK 要按手机模式铺进 target_apk（复制 + 解 lib），
                         * 不能只登记外部路径：引擎只认 target_apk/<pkg>/base.apk。 */
                        PackageInfo pi = pm.getPackageArchiveInfo(src.getAbsolutePath(), 0);
                        if (pi == null || pi.packageName == null) {
                            android.util.Log.w(TAG, "skip unreadable apk: " + src);
                            continue;
                        }
                        app = buildTargetApp(pi.packageName, apkLabel(pi, src), src, null);
                    }
                } else {
                    ApplicationInfo ai = mInstalled.get(installed.get(k));
                    List<File> splits = new ArrayList<>();
                    if (ai.splitSourceDirs != null) {
                        for (String sp : ai.splitSourceDirs) {
                            if (sp == null || sp.isEmpty()) continue;
                            File f = new File(sp);
                            if (f.isFile() && !f.getAbsolutePath().equals(ai.sourceDir)) splits.add(f);
                        }
                    }
                    app = buildTargetApp(ai.packageName,
                            pm.getApplicationLabel(ai).toString(), new File(ai.sourceDir), splits);
                }
                AppRepository.get().upsert(app);
                AppConfigFile.write(this, app);
                done++;
                final int progress = done;
                mHandler.post(() -> mBtnImport.setText("导入中 " + progress + "/" + total));
            }
            final int imported = done;
            mHandler.post(() -> {
                Toast.makeText(this, "已导入 " + imported + " 个应用", Toast.LENGTH_SHORT).show();
                finish();
            });
        }).start();
    }

    /** sdcard 上的 APK：按 archive 里的 applicationInfo 取应用名。 */
    private String apkLabel(PackageInfo pi, File apk) {
        try {
            ApplicationInfo ai = pi.applicationInfo;
            if (ai != null) {
                ai.sourceDir = apk.getAbsolutePath();
                ai.publicSourceDir = apk.getAbsolutePath();
                CharSequence cs = getPackageManager().getApplicationLabel(ai);
                if (cs != null && cs.length() > 0) return cs.toString();
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "label " + apk + ": " + t);
        }
        return pi.packageName;
    }

    /** 从 XAPK 的 manifest.json 读取 split file → split id 映射（APKS 无此文件时返回空）。 */
    private static Map<String, String> readXapkSplitIds(ZipFile zf) {
        Map<String, String> map = new HashMap<>();
        ZipEntry e = zf.getEntry("manifest.json");
        if (e == null) return map;
        try (InputStream in = zf.getInputStream(e)) {
            String s = readAll(in);
            JSONObject o = new JSONObject(s);
            JSONArray arr = o.optJSONArray("split_apks");
            if (arr == null) return map;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                String file = it.optString("file", "");
                String id = it.optString("id", "");
                if (file.isEmpty() || id.isEmpty()) continue;
                map.put(file, id);
                int slash = file.lastIndexOf('/');
                if (slash >= 0 && slash + 1 < file.length()) map.put(file.substring(slash + 1), id);
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "read xapk manifest.json failed: " + t);
        }
        return map;
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream is = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        }
    }

    private static String splitTargetName(String name) {
        String n = name;
        if (!n.startsWith("split_")) n = "split_" + n;
        if (!n.toLowerCase(Locale.US).endsWith(".apk")) n += ".apk";
        return n;
    }

    /** 数据区的 .xapk / .apks：解出所有 APK，识别 base + splits，再按手机模式铺进 target_apk。 */
    private AppInfo importArchive(File archive) {
        File tmpDir = new File(getCacheDir(), "import_" + System.nanoTime());
        if (!tmpDir.mkdirs()) {
            android.util.Log.w(TAG, "mkdir import tmp failed: " + tmpDir);
            return null;
        }
        try (ZipFile zf = new ZipFile(archive)) {
            Map<String, String> splitIds = readXapkSplitIds(zf);
            List<File> extracted = new ArrayList<>();
            Enumeration<? extends ZipEntry> en = zf.entries();
            int idx = 0;
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                if (ze.isDirectory()) continue;
                String entry = ze.getName();
                if (!isApkFile(entry)) continue;
                String baseName = entry.substring(entry.lastIndexOf('/') + 1);
                if (baseName.isEmpty() || baseName.startsWith(".")) continue;
                String id = splitIds.get(entry);
                if (id == null) id = splitIds.get(baseName);
                String outName;
                if (id != null && !id.isEmpty()) {
                    outName = splitTargetName(id);
                } else if (baseName.startsWith("split_") ||
                           baseName.toLowerCase(Locale.US).startsWith("config.")) {
                    outName = splitTargetName(baseName);
                } else {
                    outName = baseName;
                }
                File out = new File(tmpDir, outName);
                if (out.exists()) out = new File(tmpDir, (idx++) + "_" + outName);
                try (InputStream in = zf.getInputStream(ze);
                     FileOutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                }
                extracted.add(out);
            }
            if (extracted.isEmpty()) return null;

            File base = null;
            String pkg = null;
            for (File f : extracted) {
                if (f.getName().startsWith("split_")) continue;
                ManifestFinder.ApkInfo info = ManifestFinder.probe(f.getAbsolutePath());
                if (info != null && info.launcherClass != null && !info.launcherClass.isEmpty()) {
                    base = f;
                    pkg = info.packageName;
                    break;
                }
            }
            if (base == null) {
                for (File f : extracted) {
                    if (f.getName().startsWith("split_")) continue;
                    if ("base.apk".equalsIgnoreCase(f.getName())) { base = f; break; }
                }
            }
            PackageManager pm = getPackageManager();
            if (base == null) {
                File best = null;
                for (File f : extracted) {
                    if (f.getName().startsWith("split_")) continue;
                    if (best == null || f.length() > best.length()) best = f;
                }
                if (best == null) {
                    for (File f : extracted) {
                        if (best == null || f.length() > best.length()) best = f;
                    }
                }
                base = best;
            }
            if (base == null) return null;
            PackageInfo bpi = pm.getPackageArchiveInfo(base.getAbsolutePath(), 0);
            if (pkg == null && bpi != null) pkg = bpi.packageName;
            if (pkg == null || pkg.isEmpty()) return null;
            String label = bpi != null ? apkLabel(bpi, base) : pkg;
            List<File> splits = new ArrayList<>();
            for (File f : extracted) {
                if (f.equals(base)) continue;
                if (f.getName().startsWith("split_")) splits.add(f);
            }
            return buildTargetApp(pkg, label, base, splits);
        } catch (Throwable t) {
            android.util.Log.w(TAG, "import archive failed " + archive + ": " + t);
            return null;
        } finally {
            deleteTree(tmpDir);
        }
    }

    /** 铺目标：复制 base + 全部 split 到 target_apk/<pkg>/，解压 base 与 split 里的 native lib。 */
    private AppInfo buildTargetApp(String pkg, String label, File srcApk, List<File> splitApks) {
        File dir = new File(getFilesDir(), "target_apk/" + pkg);
        File baseApk = new File(dir, "base.apk");
        try {
            dir.mkdirs();
            /* 清旧 base 对应的缓存/派生文件：oat 不能配新 dex，旧 split 也不能混进新版本 */
            deleteTree(new File(dir, "oat"));
            deleteTree(new File(dir, "lib"));
            File[] old = dir.listFiles();
            if (old != null) for (File f : old) {
                String n = f.getName();
                if (f.isFile() && n.startsWith("split_") && isApkFile(n)) f.delete();
            }
            File tmp = new File(dir, "base.apk.tmp");
            copyFile(srcApk, tmp);
            if (!tmp.renameTo(baseApk)) {
                baseApk.delete();
                tmp.renameTo(baseApk);
            }
            /* A15 的 ART 拒绝加载"可写"的 dex —— 连 **属主可写** 也算（实测 0644 报
             * `Writable dex file ... is not allowed`，0444 才通过；A14 只拒 0666）。
             * 导入是显式动作，副本不该被改 ⇒ 直接设只读。 */
            if (!baseApk.setReadOnly())
                android.util.Log.w(TAG, "setReadOnly failed: " + baseApk);
            android.util.Log.i(TAG, "replaced base.apk: " + pkg
                    + " (" + baseApk.length() + "B)");
        } catch (IOException e) {
            android.util.Log.w(TAG, "copy APK failed for " + pkg + ": " + e.getMessage());
        }
        List<File> copiedSplits = new ArrayList<>();
        if (splitApks != null) {
            for (File sp : splitApks) {
                if (sp == null || !sp.isFile()) continue;
                String nm = splitTargetName(sp.getName());
                File dst = new File(dir, nm);
                try {
                    File tmp = new File(dir, nm + ".tmp");
                    copyFile(sp, tmp);
                    if (!tmp.renameTo(dst)) {
                        dst.delete();
                        tmp.renameTo(dst);
                    }
                    dst.setReadOnly();
                    copiedSplits.add(dst);
                    android.util.Log.i(TAG, "copied split: " + pkg + "/" + nm
                            + " (" + dst.length() + "B)");
                } catch (IOException e) {
                    android.util.Log.w(TAG, "copy split failed " + sp + ": " + e.getMessage());
                }
            }
        }
        File libDir = new File(dir, "lib");
        extractNativeLibs(baseApk, libDir);
        for (File sp : copiedSplits) extractNativeLibs(sp, libDir);
        AppInfo app = resolveTargetInfo(pkg, label, baseApk);
        app.nativeDir = libDir.getAbsolutePath();
        return app;
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteTree(c);
        f.delete();
    }

    /** 从本地 APK 解析 launcher/application 类，构造带目标信息的 AppInfo。 */
    private AppInfo resolveTargetInfo(String pkg, String label, File apk) {
        String[] found = null;
        try {
            found = ManifestFinder.findLauncher(apk.getAbsolutePath());
        } catch (Exception e) {
            android.util.Log.w(TAG, "resolve launcher failed for " + pkg + ": " + e.getMessage());
        }
        AppInfo app = new AppInfo(pkg, label);
        app.apkPath = apk.getAbsolutePath();
        if (found != null) {
            app.launcherClass = found[0];
            app.applicationClass = found[1];
            android.util.Log.i(TAG, pkg + " launcher=" + found[0]
                    + " appClass=" + found[1]);
        }
        app.cacheDir = new File(getFilesDir(), "target_cache/" + pkg).getAbsolutePath();
        new File(app.cacheDir).mkdirs();
        return app;
    }

    /** 从 APK 解压 lib/arm64-v8a/*.so 到 libDir。 */
    private int extractNativeLibs(File apk, File libDir) {
        int count = 0;
        libDir.mkdirs();
        try (ZipFile zf = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry ze = entries.nextElement();
                String name = ze.getName();
                if (!name.startsWith("lib/arm64-v8a/") || ze.isDirectory()) {
                    continue;
                }
                String soName = name.substring(name.lastIndexOf('/') + 1);
                File out = new File(libDir, soName);
                if (out.exists()) {
                    continue;
                }
                try (InputStream zin = zf.getInputStream(ze);
                     FileOutputStream zout = new FileOutputStream(out)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = zin.read(buf)) >= 0) {
                        zout.write(buf, 0, n);
                    }
                }
                out.setExecutable(true);
                count++;
            }
        } catch (IOException e) {
            android.util.Log.w(TAG, "extract libs failed: " + e.getMessage());
        }
        return count;
    }

    private void copyFile(File src, File dst) throws IOException {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
    }

    /** 行适配器：手机模式显示已安装应用，数据区模式显示 APK 文件。 */
    private static class RowAdapter extends BaseAdapter {
        private final AddAppActivity mOuter;

        RowAdapter(AddAppActivity outer) {
            mOuter = outer;
        }

        @Override
        public int getCount() {
            /* 按当前模式的勾选数组取长度：切换模式时 setMode 会重建适配器，
             * 增量扫描时 mChecked 与列表同步增长（append 后立即 notify）。 */
            return mOuter.mChecked.length;
        }

        @Override
        public Object getItem(int position) {
            return position;
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(final int position, View convertView, ViewGroup parent) {
            if (convertView == null) {
                convertView = mOuter.getLayoutInflater()
                        .inflate(R.layout.item_install_app, parent, false);
            }
            final CheckBox check = convertView.findViewById(R.id.check);
            ImageView icon = convertView.findViewById(R.id.icon);
            TextView label = convertView.findViewById(R.id.label);
            TextView status = convertView.findViewById(R.id.status);

            String pkg;
            String name;
            if (mOuter.mDataMode) {
                File f = mOuter.mApkFiles.get(position);
                pkg = apkPkg(f);
                /* target_apk 已铺好的条目显示包名（base.apk 重名没有辨识度）；其余仍显示文件名 */
                name = underTargetApk(f) ? f.getParentFile().getName() : f.getName();
                Drawable d = mOuter.mApkIconCache.get(f.getAbsolutePath());
                if (d == null) {
                    if (underTargetApk(f) || isApkFile(f.getName())) {
                        d = AppIcons.fromApk(mOuter.getPackageManager(), f.getAbsolutePath());
                    }
                    if (d == null) d = mOuter.getDrawable(android.R.drawable.sym_def_app_icon);
                    mOuter.mApkIconCache.put(f.getAbsolutePath(), d);
                }
                icon.setImageDrawable(d);
            } else {
                ApplicationInfo ai = mOuter.mInstalled.get(position);
                pkg = ai.packageName;
                name = mOuter.mLabels.get(pkg);
                if (name == null || name.isEmpty()) {
                    name = mOuter.getPackageManager().getApplicationLabel(ai).toString();
                }
                Drawable d = null;
                try {
                    d = mOuter.getPackageManager().getApplicationIcon(pkg);
                } catch (Exception ignored) {
                }
                icon.setImageDrawable(d != null ? d
                        : mOuter.getDrawable(android.R.drawable.sym_def_app_icon));
            }

            boolean imported = AppRepository.get().contains(pkg);
            label.setText(name);
            status.setText(imported ? "已导入" : "");
            /* 复用的 CheckBox 可能仍挂着上一个 position 的监听：先摘掉再 setChecked，
             * 否则会把它按新行状态写回旧 position，勾选多行后一滚动就互相覆盖。 */
            check.setOnCheckedChangeListener(null);
            check.setChecked(mOuter.mChecked[position]);
            /* 已导入的行也允许勾选：再次导入 = 更新 APK（系统应用升级后要能重导） */
            check.setEnabled(true);
            check.setOnCheckedChangeListener((buttonView, isChecked) -> {
                mOuter.mChecked[position] = isChecked;
                mOuter.refreshImportButton();
            });
            /* CheckBox 本身 clickable/focusable=false（避免抢 ListView 的焦点），勾选由整行触发。
             * 已导入的行同样可点：重导会覆盖 base.apk 并重建 lib/oat。 */
            convertView.setOnClickListener(v -> check.toggle());
            return convertView;
        }
    }

}

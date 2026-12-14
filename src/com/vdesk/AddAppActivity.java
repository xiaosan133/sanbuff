package com.vdesk;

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

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** 添加应用：两种方式（手机已安装应用 / 手机存储里的 APK）。 */
public class AddAppActivity extends Activity {

    private static final String TAG = "VDeskAdd";
    private static final int REQ_STORAGE = 201;
    /** 扫 sdcard 时的最大目录深度，避免整卡递归拖慢列表。 */
    private static final int APK_SCAN_DEPTH = 5;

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
    boolean[] mChecked;

    // 数据区模式数据
    List<File> mApkFiles = new ArrayList<>();
    /** 数据区图标缓存（key=apk 绝对路径）：每个 APK 只解析一次 resources。 */
    final java.util.Map<String, Drawable> mApkIconCache = new java.util.HashMap<>();

    boolean mDataMode;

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

        loadInstalled();
        setMode(false);
    }

    private void loadInstalled() {
        PackageManager pm = getPackageManager();
        List<ApplicationInfo> all = pm.getInstalledApplications(0);
        // 只留"用户能启动的应用"：排掉自身、系统应用（含被更新过的系统应用）、以及没有
        // LAUNCHER 入口的包（纯服务/库、框架组件）。光排 FLAG_SYSTEM 不够 —— 华为这类预装
        // vendor 应用 uid≥10000 但仍带这个位，靠"有启动入口"才滤得干净。
        List<ApplicationInfo> apps = new ArrayList<>();
        String self = getPackageName();
        for (ApplicationInfo ai : all) {
            if (ai.packageName.equals(self)) {
                continue;
            }
            if ((ai.flags & (ApplicationInfo.FLAG_SYSTEM
                    | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) {
                continue;
            }
            if (pm.getLaunchIntentForPackage(ai.packageName) == null) {
                continue;
            }
            apps.add(ai);
        }
        Collections.sort(apps, new AppLabelComparator(pm));
        mInstalled = apps;
        mCheckedPhone = new boolean[apps.size()];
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
        } else if (mCheckedPhone == null) {
            loadInstalled();
        }
        /* 切模式只换"当前那份"数组（长度必然与列表一致 ⇒ 适配器取下标不会越界）。 */
        mChecked = data ? mCheckedApk : mCheckedPhone;
        mBtnImport.setText("导入所选 (0)");
        mBtnImport.setEnabled(false);
        mList.setAdapter(new RowAdapter(this, mChecked));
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

    private void loadApkFiles() {
        final File root = Environment.getExternalStorageDirectory();
        mApkFiles.clear();
        mCheckedApk = new boolean[0];
        /* 整卡扫描放后台：sdcard 文件多时不能卡 UI。 */
        new Thread(() -> {
            final List<File> found = new ArrayList<>();
            collectApks(root, found, 0);
            Collections.sort(found, (a, b) ->
                    a.getName().compareToIgnoreCase(b.getName()));
            mHandler.post(() -> {
                if (isFinishing()) return;
                mApkFiles.clear();
                mApkFiles.addAll(found);
                mCheckedApk = new boolean[found.size()];
                if (mDataMode) {
                    mChecked = mCheckedApk;
                    mList.setAdapter(new RowAdapter(this, mChecked));
                    mBtnImport.setText("导入所选 (0)");
                    mBtnImport.setEnabled(false);
                }
            });
        }).start();
    }

    private void collectApks(File dir, List<File> out, int depth) {
        if (dir == null || depth > APK_SCAN_DEPTH) return;
        String dn = dir.getName();
        /* Android/ 下有大量受保护或无关的目录，隐藏目录不扫，避免拖慢列表。 */
        if (dn.equals("target_cache") || dn.equals("Android") || dn.startsWith(".")) {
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
                        out.add(base);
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
            if (f.isDirectory()) {
                collectApks(f, out, depth + 1);
            } else if (f.getName().endsWith(".apk")) {
                out.add(f);
            }
        }
    }

    /** 数据区文件 → 目标包名：target_apk/<pkg>/base.apk 用目录名；其余仍按文件名去 .apk。 */
    private static String apkPkg(File f) {
        File p = f.getParentFile();
        if (p != null && p.getParentFile() != null
                && "target_apk".equals(p.getParentFile().getName())) {
            return p.getName();
        }
        String n = f.getName();
        return n.endsWith(".apk") ? n.substring(0, n.length() - 4) : n;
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
                AppInfo app;
                if (dataMode) {
                    File src = apkFiles.get(k);
                    if (underTargetApk(src)) {
                        app = registerExistingTarget(src, apkPkg(src));
                    } else {
                        /* sdcard 上的 APK 要按手机模式铺进 target_apk（复制 + 解 lib），
                         * 不能只登记外部路径：引擎只认 target_apk/<pkg>/base.apk。 */
                        PackageInfo pi = pm.getPackageArchiveInfo(src.getAbsolutePath(), 0);
                        if (pi == null || pi.packageName == null) {
                            android.util.Log.w(TAG, "skip unreadable apk: " + src);
                            continue;
                        }
                        app = buildTargetApp(pi.packageName, apkLabel(pi, src), src);
                    }
                } else {
                    ApplicationInfo ai = mInstalled.get(installed.get(k));
                    app = buildTargetApp(ai.packageName,
                            pm.getApplicationLabel(ai).toString(), new File(ai.sourceDir));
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

    /** 手机模式：复制 APK 到 target_apk/<pkg>/base.apk，解压 native lib，解析 launcher。
     *  **重导必须覆盖**：以前只在 base.apk 不存在时复制，导致“卸载-重导”后永远是旧版本
     *  （踩过：系统已更新 9.55.0，vdesk 里还跑 10 月的 9.49.1）。APK 变了还要清旧 oat、
     *  重解 lib——否则会拿旧 oat 配新 dex。 */
    private AppInfo buildTargetApp(String pkg, String label, File srcApk) {
        File dir = new File(getFilesDir(), "target_apk/" + pkg);
        File baseApk = new File(dir, "base.apk");
        boolean changed = true;    /* 导入是显式动作：一律用源 APK 覆盖（并重建 oat/lib） */
        try {
            if (changed) {
                dir.mkdirs();
                File tmp = new File(dir, "base.apk.tmp");
                copyFile(srcApk, tmp);
                if (!tmp.renameTo(baseApk)) {
                    baseApk.delete();
                    tmp.renameTo(baseApk);
                }
                deleteTree(new File(dir, "oat"));      /* 旧 oat/vdex 不能配新 dex */
                deleteTree(new File(dir, "lib"));      /* 旧 lib 可能缺新 so */
                /* A15 的 ART 拒绝加载"可写"的 dex —— 连 **属主可写** 也算（实测 0644 报
                 * `Writable dex file ... is not allowed`，0444 才通过；A14 只拒 0666）。
                 * 导入是显式动作，副本不该被改 ⇒ 直接设只读。 */
                if (!baseApk.setReadOnly())
                    android.util.Log.w(TAG, "setReadOnly failed: " + baseApk);
                android.util.Log.i(TAG, "replaced base.apk: " + pkg
                        + " (" + baseApk.length() + "B)");
            }
        } catch (IOException e) {
            android.util.Log.w(TAG, "copy APK failed for " + pkg + ": " + e.getMessage());
        }
        File libDir = new File(dir, "lib");
        extractNativeLibs(baseApk, libDir);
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
        private final boolean[] mChecked;

        RowAdapter(AddAppActivity outer, boolean[] checked) {
            mOuter = outer;
            mChecked = checked;
        }

        @Override
        public int getCount() {
            /* 行数 = **构造时接过来的那份勾选数组**的长度：适配器只认它取下标，
             * 取"当前模式的列表长度"会在切模式的瞬间对不上（原来就是这么崩的）。 */
            return mChecked.length;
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
                    d = AppIcons.fromApk(mOuter.getPackageManager(), f.getAbsolutePath());
                    mOuter.mApkIconCache.put(f.getAbsolutePath(),
                            d != null ? d : mOuter.getDrawable(android.R.drawable.sym_def_app_icon));
                }
                icon.setImageDrawable(d);
            } else {
                ApplicationInfo ai = mOuter.mInstalled.get(position);
                pkg = ai.packageName;
                name = mOuter.getPackageManager().getApplicationLabel(ai).toString();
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
            check.setChecked(mChecked[position]);
            /* 已导入的行也允许勾选：再次导入 = 更新 APK（系统应用升级后要能重导） */
            check.setEnabled(true);
            check.setOnCheckedChangeListener((buttonView, isChecked) -> {
                mChecked[position] = isChecked;
                mOuter.refreshImportButton();
            });
            /* CheckBox 本身 clickable/focusable=false（避免抢 ListView 的焦点），勾选由整行触发。
             * 已导入的行同样可点：重导会覆盖 base.apk 并重建 lib/oat。 */
            convertView.setOnClickListener(v -> check.toggle());
            return convertView;
        }
    }

    /** 按应用名排序已安装应用。 */
    private static class AppLabelComparator implements Comparator {
        private final PackageManager mPm;

        AppLabelComparator(PackageManager pm) {
            mPm = pm;
        }

        @Override
        public int compare(Object a, Object b) {
            return mPm.getApplicationLabel((ApplicationInfo) a).toString()
                    .compareTo(mPm.getApplicationLabel((ApplicationInfo) b).toString());
        }
    }
}

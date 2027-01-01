package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.app.AppInfo;
import com.sanbuff.vdesk.app.AppRepository;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import com.sanbuff.sdk.virtual.fingerprint.DeviceProfile;
import com.sanbuff.sdk.virtual.fingerprint.DeviceProfileStore;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 手动清理：临时文件（tmp）、产物（out）、按应用+设备清理虚拟应用数据。 */
public class CleanCacheActivity extends Activity {
    private TextView mRowTmp;
    private TextView mRowOut;
    private android.widget.LinearLayout mAppList;
    private volatile boolean mBusy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_cleanup);
        mRowTmp = findViewById(R.id.rowCleanTmp);
        mRowOut = findViewById(R.id.rowCleanOut);
        mAppList = findViewById(R.id.cleanAppList);
        mRowTmp.setOnClickListener(v -> confirmCleanDir("临时文件", tmpDir()));
        mRowOut.setOnClickListener(v -> confirmCleanDir("产物", outDir()));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshSizes();
        bindApps();
    }

    private File tmpDir() {
        return new File(getFilesDir(), "tmp");
    }

    private File outDir() {
        return new File(getFilesDir(), "out");
    }

    private File virtualRoot() {
        return new File(getDataDir(), "virtual");
    }

    private void refreshSizes() {
        new Thread(() -> {
            final long tmpSize = dirSize(tmpDir());
            final long outSize = dirSize(outDir());
            runOnUiThread(() -> {
                if (isFinishing()) return;
                mRowTmp.setText("临时文件 · " + fmtSize(tmpSize));
                mRowOut.setText("产物 · " + fmtSize(outSize));
            });
        }, "clean-size").start();
    }

    private void bindApps() {
        mAppList.removeAllViews();
        final List<AppInfo> apps = AppRepository.get().getApps();
        if (apps == null || apps.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("没有已导入的应用");
            empty.setTextColor(getResources().getColor(R.color.vdesk_text_dim));
            empty.setTextSize(14);
            empty.setPadding(dp(16), dp(16), dp(16), dp(16));
            mAppList.addView(empty);
            return;
        }
        for (int i = 0; i < apps.size(); i++) {
            final AppInfo app = apps.get(i);
            if (i > 0) {
                View div = new View(this);
                android.widget.LinearLayout.LayoutParams dlp =
                        new android.widget.LinearLayout.LayoutParams(
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
                dlp.leftMargin = dp(20);
                div.setLayoutParams(dlp);
                div.setBackgroundColor(getResources().getColor(R.color.vdesk_divider));
                mAppList.addView(div);
            }
            TextView row = (TextView) getLayoutInflater()
                    .inflate(R.layout.item_clean_app, mAppList, false);
            String label = app.label == null || app.label.isEmpty() ? app.packageName : app.label;
            row.setText(label + "（" + app.packageName + "）");
            row.setOnClickListener(v -> showDeviceChooser(app));
            mAppList.addView(row);
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void confirmCleanDir(String title, File dir) {
        if (mBusy) return;
        long size = dirSize(dir);
        VDeskDialog.showConfirm(this, "清理" + title,
                "将清空 " + title + " 下的所有内容（" + fmtSize(size)
                        + "），不可恢复。确定继续？",
                "清理", () -> cleanDirAsync(title, dir));
    }

    private void cleanDirAsync(String title, File dir) {
        if (mBusy) return;
        mBusy = true;
        new Thread(() -> {
            long[] r = clearChildren(dir);
            runOnUiThread(() -> {
                mBusy = false;
                if (isFinishing()) return;
                Toast.makeText(this, "已清理" + title + "：" + r[1] + " 项，释放 "
                        + fmtSize(r[0]), Toast.LENGTH_LONG).show();
                refreshSizes();
            });
        }, "clean-dir").start();
    }

    private void showDeviceChooser(final AppInfo app) {
        final List<DeviceProfile> profiles = DeviceProfileStore.get().getProfiles();
        DeviceProfile active = DeviceProfileStore.get().getActive();
        final String activeId = active == null ? "" : active.id;
        final String[] labels = new String[profiles.size() + 1];
        final String[] descs = new String[profiles.size() + 1];
        labels[0] = "所有设备";
        descs[0] = "清理该应用在所有虚拟设备上的数据";
        final List<String> ids = new ArrayList<>();
        ids.add("*");
        for (int i = 0; i < profiles.size(); i++) {
            String id = profiles.get(i).id;
            ids.add(id);
            labels[i + 1] = (id.equals(activeId) ? id + "（当前）" : id);
            descs[i + 1] = "清理该应用在此设备上的虚拟数据";
        }
        String appName = app.label == null || app.label.isEmpty() ? app.packageName : app.label;
        VDeskDialog.showChoice(this, "选择设备", appName, labels, descs, 0, which -> {
            String dev = ids.get(which);
            confirmCleanApp(app, dev, ids, which == 0);
        });
    }

    private void confirmCleanApp(final AppInfo app, final String dev,
                                 final List<String> allIds, boolean all) {
        final List<String> targets = new ArrayList<>();
        if (all) {
            for (String id : allIds) if (!"*".equals(id)) targets.add(id);
        } else {
            targets.add(dev);
        }
        long size = 0;
        for (String id : targets) size += dirSize(appDir(id, app.packageName));
        if (size == 0) {
            Toast.makeText(this, "所选设备下没有该应用的虚拟数据", Toast.LENGTH_SHORT).show();
            return;
        }
        String devText = all ? "所有设备（" + targets.size() + " 个）" : dev;
        String name = app.label == null || app.label.isEmpty() ? app.packageName : app.label;
        VDeskDialog.showConfirm(this, "清理应用数据",
                "将清除 " + name + " 在 " + devText
                        + " 的虚拟应用数据（缓存/文件/登录态等，" + fmtSize(size)
                        + "），不可恢复。确定继续？",
                "清理", () -> cleanAppAsync(app, targets, devText));
    }

    private void cleanAppAsync(final AppInfo app, final List<String> profiles,
                               final String devText) {
        if (mBusy) return;
        mBusy = true;
        new Thread(() -> {
            long bytes = 0;
            long count = 0;
            for (String id : profiles) {
                File d = appDir(id, app.packageName);
                if (!d.isDirectory()) continue;
                long[] r = clearChildren(d);
                bytes += r[0];
                count += r[1];
            }
            final long fb = bytes;
            final long fc = count;
            runOnUiThread(() -> {
                mBusy = false;
                if (isFinishing()) return;
                String name = app.label == null || app.label.isEmpty()
                        ? app.packageName : app.label;
                Toast.makeText(this, "已清理 " + name + "（" + devText + "）："
                        + fc + " 项，释放 " + fmtSize(fb), Toast.LENGTH_LONG).show();
                refreshSizes();
            });
        }, "clean-app").start();
    }

    private File appDir(String profileId, String pkg) {
        return new File(new File(virtualRoot(), profileId), pkg);
    }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        long total = 0;
        File[] fs = f.listFiles();
        if (fs != null) {
            for (File c : fs) total += dirSize(c);
        }
        return total;
    }

    /** 删除目录下所有子项（保留目录本身），返回 {bytes, count}。 */
    private static long[] clearChildren(File dir) {
        long[] out = new long[]{0, 0};
        if (dir == null || !dir.isDirectory()) return out;
        File[] fs = dir.listFiles();
        if (fs == null) return out;
        for (File c : fs) {
            long[] r = deleteTree(c);
            out[0] += r[0];
            out[1] += r[1];
        }
        return out;
    }

    private static long[] deleteTree(File f) {
        long[] out = new long[]{0, 0};
        if (f == null || !f.exists()) return out;
        if (f.isDirectory()) {
            File[] fs = f.listFiles();
            if (fs != null) {
                for (File c : fs) {
                    long[] r = deleteTree(c);
                    out[0] += r[0];
                    out[1] += r[1];
                }
            }
            f.delete();
            out[1]++;
        } else {
            long len = f.length();
            if (f.delete()) {
                out[0] += len;
                out[1]++;
            }
        }
        return out;
    }

    private static String fmtSize(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", n / 1024.0);
        if (n < 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", n / 1024.0 / 1024.0);
        }
        return String.format(Locale.US, "%.2f GB", n / 1024.0 / 1024.0 / 1024.0);
    }
}

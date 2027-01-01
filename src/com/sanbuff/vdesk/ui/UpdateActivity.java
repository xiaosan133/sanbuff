package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.cloud.AppUpdater;
import com.sanbuff.vdesk.cloud.PinnedHttps;
import com.sanbuff.vdesk.cloud.UpdateInstallReceiver;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;


import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** 更新页：强制时不可取消；下载校验后交给系统安装器（最终确认由系统 UI 完成）。 */
public final class UpdateActivity extends Activity {
    private static final String TAG = "AppUpdate";

    private int mVc;
    private String mVn = "";
    private String mNotes = "";
    private String mSha = "";
    private long mSize;
    private boolean mForce;
    private boolean mBusy;
    private boolean mNeedPerm;

    private TextView mStatus;
    private ProgressBar mBar;
    private Button mGo;

    @Override
    protected void onCreate(Bundle raw) {
        super.onCreate(raw);
        Intent it = getIntent();
        mVc = it.getIntExtra("version_code", 0);
        mVn = it.getStringExtra("version_name");
        mNotes = it.getStringExtra("notes");
        mSha = it.getStringExtra("sha256");
        mSize = it.getLongExtra("size", 0);
        mForce = it.getBooleanExtra("force", false);
        if (mVn == null) mVn = "";
        if (mNotes == null) mNotes = "";
        if (mSha == null) mSha = "";
        if (mVc <= AppUpdater.currentVersionCode(this)) {
            finish();
            return;
        }
        buildUi();
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setPadding(dp(20), dp(20), dp(20), dp(20));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(18), dp(20), dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#1B1F27"));
        bg.setCornerRadius(dp(18));
        card.setBackground(bg);
        root.addView(card, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        setContentView(root);
        applyDialogWindow();

        TextView title = new TextView(this);
        title.setText("发现新版本");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setGravity(Gravity.CENTER);
        card.addView(title, lp(-1, -2, 0));

        TextView ver = new TextView(this);
        ver.setText("v" + (mVn.isEmpty() ? String.valueOf(mVc) : mVn)
                + "（" + mVc + "）　当前 v" + AppUpdater.currentVersionName(this)
                + "（" + AppUpdater.currentVersionCode(this) + "）");
        ver.setTextColor(Color.parseColor("#9AA4B2"));
        ver.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        ver.setGravity(Gravity.CENTER);
        card.addView(ver, lp(-1, -2, 6));

        if (!mNotes.isEmpty()) {
            ScrollView sv = new ScrollView(this);
            TextView notes = new TextView(this);
            notes.setText(mNotes);
            notes.setTextColor(Color.parseColor("#D6DCE5"));
            notes.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            notes.setPadding(dp(12), dp(8), dp(12), dp(8));
            sv.addView(notes);
            card.addView(sv, lp(-1, dp(140), 14));
        }

        mBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        mBar.setMax(100);
        mBar.setVisibility(View.GONE);
        card.addView(mBar, lp(-1, dp(6), 10));

        mStatus = new TextView(this);
        mStatus.setTextColor(Color.parseColor("#9AA4B2"));
        mStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mStatus.setGravity(Gravity.CENTER);
        mStatus.setText(mForce
                ? "此版本为强制更新，完成后才能继续使用。"
                : "建议升级到最新版本。");
        card.addView(mStatus, lp(-1, -2, 10));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        if (!mForce) {
            Button later = new Button(this);
            later.setText("稍后");
            later.setOnClickListener(v -> dismissLater());
            LinearLayout.LayoutParams p =
                    new LinearLayout.LayoutParams(0, dp(44), 1f);
            p.rightMargin = dp(8);
            row.addView(later, p);
        }
        mGo = new Button(this);
        mGo.setText("立即更新");
        mGo.setOnClickListener(v -> begin());
        row.addView(mGo, new LinearLayout.LayoutParams(0, dp(44), 1f));
        card.addView(row, lp(-1, -2, 14));
    }

    private void applyDialogWindow() {
        Window w = getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        WindowManager.LayoutParams p = w.getAttributes();
        p.width = dp(340);
        p.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        p.gravity = Gravity.CENTER;
        p.dimAmount = 0.6f;
        w.setAttributes(p);
        setFinishOnTouchOutside(!mForce);
    }

    private LinearLayout.LayoutParams lp(int w, int h, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = dp(top);
        return p;
    }

    private LinearLayout.LayoutParams lp(int w, int h, int top, float weight) {
        LinearLayout.LayoutParams p = lp(w, h, top);
        p.weight = weight;
        return p;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void dismissLater() {
        AppUpdater.markIgnored(this, mVc);
        finish();
    }

    @Override
    public void onBackPressed() {
        if (mForce) return;
        dismissLater();
    }

    private void begin() {
        if (mBusy) return;
        if (!ensureInstallPermission()) return;
        File apk = AppUpdater.apkFile(this);
        if (apk.isFile() && shaMatches(apk)) {
            install(apk);
            return;
        }
        startDownload();
    }

    private boolean shaMatches(File f) {
        if (mSha.isEmpty()) return false;
        try {
            return mSha.equalsIgnoreCase(AppUpdater.sha256Hex(f));
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean ensureInstallPermission() {
        if (Build.VERSION.SDK_INT < 26) return true;
        try {
            if (getPackageManager().canRequestPackageInstalls()) return true;
        } catch (Throwable t) {
            return true;
        }
        mNeedPerm = true;
        mStatus.setText("需要允许安装未知应用：在设置中开启后返回即可继续。");
        try {
            startActivity(new Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())));
        } catch (Throwable t) {
            Log.w(TAG, "unknown sources settings: " + t);
        }
        return false;
    }

    private void startDownload() {
        mBusy = true;
        mGo.setEnabled(false);
        mBar.setVisibility(View.VISIBLE);
        mBar.setProgress(0);
        mStatus.setText("正在下载更新…");
        new Thread(() -> {
            HttpURLConnection conn = null;
            File part = AppUpdater.partFile(this);
            try {
                String url = "";
                JSONObject st = AppUpdater.readState(this);
                if (st != null) url = st.optString("download", "");
                if (url.isEmpty()) url = AppUpdater.base(this) + "/app/download";
                conn = PinnedHttps.open(new URL(url));
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(30000);
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IllegalStateException("下载失败 HTTP " + code);
                }
                long total = conn.getContentLength();
                if (total <= 0) total = mSize;
                if (part.exists()) part.delete();
                InputStream in = conn.getInputStream();
                FileOutputStream out = new FileOutputStream(part);
                try {
                    byte[] b = new byte[65536];
                    long done = 0;
                    long lastUi = 0;
                    int n;
                    while ((n = in.read(b)) > 0) {
                        out.write(b, 0, n);
                        done += n;
                        long now = System.currentTimeMillis();
                        if (now - lastUi > 200) {
                            lastUi = now;
                            final int pct = total > 0
                                    ? (int) Math.min(100, done * 100 / total) : 0;
                            runOnUiThread(() -> mBar.setProgress(pct));
                        }
                    }
                } finally {
                    out.close();
                    in.close();
                }
                if (mSize > 0 && part.length() != mSize) {
                    throw new IllegalStateException("大小不符: " + part.length()
                            + " != " + mSize);
                }
                if (mSha.isEmpty()
                        || !mSha.equalsIgnoreCase(AppUpdater.sha256Hex(part))) {
                    throw new IllegalStateException("sha256 校验失败");
                }
                File apk = AppUpdater.apkFile(this);
                if (apk.exists()) apk.delete();
                if (!part.renameTo(apk)) {
                    throw new IllegalStateException("保存安装包失败");
                }
                runOnUiThread(() -> {
                    mBusy = false;
                    mBar.setProgress(100);
                    install(apk);
                });
            } catch (Throwable t) {
                Log.w(TAG, "download: " + t);
                if (part.exists()) part.delete();
                final String msg = String.valueOf(t.getMessage());
                runOnUiThread(() -> fail("更新失败：" + msg));
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "app-update-download").start();
    }

    private void fail(String msg) {
        mBusy = false;
        mGo.setEnabled(true);
        mBar.setVisibility(View.GONE);
        mStatus.setText(msg);
    }

    private void install(File apk) {
        if (!apk.isFile()) {
            fail("安装包不存在，请重新下载");
            return;
        }
        mBar.setVisibility(View.GONE);
        mGo.setEnabled(true);
        try {
            /* 清单 version_code 必须等于包内 versionCode，否则装完仍是旧版、门禁会循环。 */
            android.content.pm.PackageInfo arch =
                    getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            if (arch == null || !getPackageName().equals(arch.packageName)
                    || arch.versionCode != mVc) {
                fail("更新包校验失败：清单 " + mVc + "，包内 "
                        + (arch == null ? "无法解析" : arch.versionCode));
                return;
            }
            PackageInstaller pi = getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            sp.setAppPackageName(getPackageName());
            int id = pi.createSession(sp);
            PackageInstaller.Session s = pi.openSession(id);
            try {
                InputStream in = new FileInputStream(apk);
                try {
                    OutputStream os = s.openWrite("vdesk.apk", 0, apk.length());
                    try {
                        byte[] b = new byte[65536];
                        int n;
                        while ((n = in.read(b)) > 0) os.write(b, 0, n);
                        s.fsync(os);
                    } finally {
                        os.close();
                    }
                } finally {
                    in.close();
                }
                Intent cb = new Intent(this, UpdateInstallReceiver.class)
                        .setPackage(getPackageName());
                PendingIntent p = PendingIntent.getBroadcast(
                        this, 100, cb, PendingIntent.FLAG_UPDATE_CURRENT);
                s.commit(p.getIntentSender());
            } finally {
                s.close();
            }
            mStatus.setText("请在系统安装界面确认更新。");
        } catch (Throwable t) {
            Log.w(TAG, "install: " + t);
            fail("安装失败：" + t.getMessage());
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mVc > 0 && mVc <= AppUpdater.currentVersionCode(this)) {
            finish();
            return;
        }
        if (mNeedPerm) {
            mNeedPerm = false;
            try {
                if (getPackageManager().canRequestPackageInstalls()) {
                    begin();
                }
            } catch (Throwable ignored) {
            }
        }
    }
}

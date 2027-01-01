package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.MainActivity;
import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.app.ManifestFinder;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** 授权管理：逐项列出需要授权的项，点击后单独授权；已授权的可跳转系统页取消授权。 */
public class PermissionActivity extends Activity {
    private static final int KIND_RUNTIME = 0;
    private static final int KIND_USAGE = 1;
    private static final int KIND_OVERLAY = 2;
    private static final int KIND_INSTALL = 3;
    private static final int KIND_NOTIFY = 4;

    private static final int COLOR_OK = 0xFF4CC38A;
    private static final int COLOR_OFF = 0xFF939AB0;
    private static final int COLOR_WARN = 0xFFF5B955;
    private static final int COLOR_TITLE = 0xFFE9EBF3;

    /** 启动目标应用时传入：目标包名 / APK 路径 / 显示名（用于标记目标需要但未授权的项）。 */
    public static final String EXTRA_TARGET_PKG = "target_pkg";
    public static final String EXTRA_TARGET_APK = "target_apk";
    public static final String EXTRA_TARGET_LABEL = "target_label";

    private static final class Item {
        final String title;
        final String desc;
        final String perm;
        final int kind;

        Item(String title, String desc, String perm, int kind) {
            this.title = title;
            this.desc = desc;
            this.perm = perm;
            this.kind = kind;
        }

        String manifestPerm() {
            switch (kind) {
                case KIND_RUNTIME:
                    return perm;
                case KIND_USAGE:
                    return "android.permission.PACKAGE_USAGE_STATS";
                case KIND_OVERLAY:
                    return "android.permission.SYSTEM_ALERT_WINDOW";
                case KIND_INSTALL:
                    return "android.permission.REQUEST_INSTALL_PACKAGES";
                case KIND_NOTIFY:
                    return Manifest.permission.POST_NOTIFICATIONS;
                default:
                    return "";
            }
        }
    }

    private static final class Row {
        final Item item;
        final TextView title;
        final TextView status;
        final TextView tag;
        final Button authBtn;
        final Button revokeBtn;
        final boolean targetDeclared;

        Row(Item item, TextView title, TextView status, TextView tag,
            Button authBtn, Button revokeBtn, boolean targetDeclared) {
            this.item = item;
            this.title = title;
            this.status = status;
            this.tag = tag;
            this.authBtn = authBtn;
            this.revokeBtn = revokeBtn;
            this.targetDeclared = targetDeclared;
        }
    }

    private final List<Row> mRows = new ArrayList<>();

    private static List<Item> buildItems() {
        List<Item> items = new ArrayList<>();
        items.add(new Item("存储读取", "读取手机存储（导入 APK/插件、文件管理）",
                Manifest.permission.READ_EXTERNAL_STORAGE, KIND_RUNTIME));
        items.add(new Item("存储写入", "写入手机存储（导出产物、文件管理上传/删除）",
                Manifest.permission.WRITE_EXTERNAL_STORAGE, KIND_RUNTIME));
        items.add(new Item("精确位置", "为虚拟应用提供定位能力",
                Manifest.permission.ACCESS_FINE_LOCATION, KIND_RUNTIME));
        items.add(new Item("粗略位置", "网络定位与部分应用的区域判断",
                Manifest.permission.ACCESS_COARSE_LOCATION, KIND_RUNTIME));
        items.add(new Item("相机", "目标应用使用相机",
                Manifest.permission.CAMERA, KIND_RUNTIME));
        items.add(new Item("通讯录", "目标应用读取联系人",
                Manifest.permission.READ_CONTACTS, KIND_RUNTIME));
        items.add(new Item("麦克风", "目标应用录音",
                Manifest.permission.RECORD_AUDIO, KIND_RUNTIME));
        items.add(new Item("日历", "目标应用写入日历",
                Manifest.permission.WRITE_CALENDAR, KIND_RUNTIME));
        items.add(new Item("使用情况访问", "部分应用（如 WhatsApp）运行依赖",
                "", KIND_USAGE));
        items.add(new Item("显示在其他应用上层", "AI 浮窗、远程调试浮窗",
                "", KIND_OVERLAY));
        if (Build.VERSION.SDK_INT >= 26) {
            items.add(new Item("安装未知应用", "应用内安装 APK/插件更新", "", KIND_INSTALL));
        }
        if (Build.VERSION.SDK_INT >= 33) {
            items.add(new Item("通知", "前台服务与任务完成提醒",
                    Manifest.permission.POST_NOTIFICATIONS, KIND_RUNTIME));
        }
        return items;
    }

    /** 目标 APK 声明了但宿主尚未授权的项（返回可读名称；空=无需拦截）。 */
    public static List<String> missingForApp(Context c, String apkPath) {
        List<String> out = new ArrayList<>();
        if (c == null || apkPath == null || apkPath.isEmpty()) return out;
        String[] perms = ManifestFinder.requestedPermissions(apkPath);
        if (perms == null || perms.length == 0) return out;
        HashSet<String> declared = new HashSet<>();
        for (String p : perms) {
            if (p != null && !p.trim().isEmpty()) declared.add(p.trim());
        }
        for (Item it : buildItems()) {
            String mp = it.manifestPerm();
            if (mp == null || mp.isEmpty() || !declared.contains(mp)) continue;
            if (it.kind == KIND_NOTIFY && Build.VERSION.SDK_INT < 33) continue;
            if (!isGranted(c, it)) out.add(it.title);
        }
        return out;
    }

    private static boolean isGranted(Context c, Item it) {
        try {
            switch (it.kind) {
                case KIND_RUNTIME:
                    return c.checkSelfPermission(it.perm)
                            == PackageManager.PERMISSION_GRANTED;
                case KIND_USAGE:
                    return MainActivity.hasUsageAccess(c);
                case KIND_OVERLAY:
                    return Settings.canDrawOverlays(c);
                case KIND_INSTALL:
                    return Build.VERSION.SDK_INT < 26
                            || c.getPackageManager().canRequestPackageInstalls();
                case KIND_NOTIFY:
                    return Build.VERSION.SDK_INT < 33
                            || c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                            == PackageManager.PERMISSION_GRANTED;
                default:
                    return false;
            }
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_permissions);
        LinearLayout list = findViewById(R.id.permList);

        Intent in = getIntent();
        String targetApk = in == null ? "" : in.getStringExtra(EXTRA_TARGET_APK);
        String targetLabel = in == null ? "" : in.getStringExtra(EXTRA_TARGET_LABEL);
        HashSet<String> declared = new HashSet<>();
        if (targetApk != null && !targetApk.isEmpty()) {
            String[] perms = ManifestFinder.requestedPermissions(targetApk);
            for (String p : perms) {
                if (p != null && !p.trim().isEmpty()) declared.add(p.trim());
            }
        }
        TextView hint = findViewById(R.id.permHint);
        if (hint != null && targetApk != null && !targetApk.isEmpty()) {
            hint.setText("启动「" + (targetLabel == null || targetLabel.isEmpty()
                    ? "目标应用" : targetLabel) + "」需要先授权下列带标记的权限");
            hint.setVisibility(View.VISIBLE);
        }

        List<Item> items = buildItems();

        LayoutInflater inf = LayoutInflater.from(this);
        for (int i = 0; i < items.size(); i++) {
            final Item it = items.get(i);
            final int code = 200 + i;
            View v = inf.inflate(R.layout.item_permission, list, false);
            TextView title = v.findViewById(R.id.permTitle);
            TextView desc = v.findViewById(R.id.permDesc);
            TextView status = v.findViewById(R.id.permStatus);
            TextView tag = v.findViewById(R.id.permTag);
            Button auth = v.findViewById(R.id.permAuth);
            Button revoke = v.findViewById(R.id.permRevoke);
            title.setText(it.title);
            desc.setText(it.desc);
            boolean tdecl = !declared.isEmpty() && declared.contains(it.manifestPerm())
                    && !(it.kind == KIND_NOTIFY && Build.VERSION.SDK_INT < 33);
            auth.setOnClickListener(x -> {
                if (!isGranted(this, it)) authorize(it, code);
            });
            revoke.setOnClickListener(x -> revoke(it));
            mRows.add(new Row(it, title, status, tag, auth, revoke, tdecl));
            list.addView(v);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        for (Row r : mRows) {
            boolean ok = isGranted(this, r.item);
            boolean needs = r.targetDeclared && !ok;
            r.status.setText(ok ? "已授权" : (needs ? "未授权 · 目标应用需要" : "未授权"));
            r.status.setTextColor(ok ? COLOR_OK : (needs ? COLOR_WARN : COLOR_OFF));
            r.title.setTextColor(needs ? COLOR_WARN : COLOR_TITLE);
            r.tag.setVisibility(needs ? View.VISIBLE : View.GONE);
            r.authBtn.setVisibility(ok ? View.GONE : View.VISIBLE);
            r.revokeBtn.setVisibility(ok ? View.VISIBLE : View.GONE);
        }
    }

    private void authorize(Item it, int code) {
        switch (it.kind) {
            case KIND_RUNTIME:
                requestPermissions(new String[]{it.perm}, code);
                return;
            case KIND_USAGE:
                openSettings(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
                return;
            case KIND_OVERLAY:
                openSettings(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
                return;
            case KIND_INSTALL:
                if (Build.VERSION.SDK_INT >= 26) {
                    openSettings(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + getPackageName())));
                }
                return;
            default:
        }
    }

    private void revoke(Item it) {
        switch (it.kind) {
            case KIND_RUNTIME:
                Toast.makeText(this, "系统不允许应用自行收回运行时权限，请在系统页面关闭",
                        Toast.LENGTH_SHORT).show();
                openSettings(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
                return;
            case KIND_USAGE:
                openSettings(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
                return;
            case KIND_OVERLAY:
                openSettings(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
                return;
            case KIND_INSTALL:
                openSettings(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
                return;
            case KIND_NOTIFY:
                Intent ni = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                ni.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                openSettings(ni);
                return;
            default:
        }
    }

    private void openSettings(Intent i) {
        try {
            startActivity(i);
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Throwable t2) {
                Toast.makeText(this, "无法打开系统设置", Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refresh();
    }
}

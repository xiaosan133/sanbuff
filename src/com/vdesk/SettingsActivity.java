package com.vdesk;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;
import android.widget.Toast;

/** 设置页（骨架阶段以提示为主）。 */
public class SettingsActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        TextView rowSpace = findViewById(R.id.rowSpace);
        rowSpace.setText("虚拟空间容量：" + AppRepository.get().size() + " 个应用");

        findViewById(R.id.rowClean).setOnClickListener(v ->
                Toast.makeText(this, "缓存已清理（骨架占位）", Toast.LENGTH_SHORT).show());
        findViewById(R.id.rowStorage).setOnClickListener(v ->
                Toast.makeText(this, "数据区：" + getFilesDir(), Toast.LENGTH_LONG).show());
        findViewById(R.id.rowPerm).setOnClickListener(v -> requestMissingPermissions());
        findViewById(R.id.rowAbout).setOnClickListener(v ->
                startActivity(new android.content.Intent(this, AboutActivity.class)));
        findViewById(R.id.rowModel).setOnClickListener(v ->
                startActivity(new android.content.Intent(this, ModelConfigActivity.class)));
        findViewById(R.id.rowPlugins).setOnClickListener(v ->
                startActivity(new Intent(this, PluginActivity.class)));
        findViewById(R.id.rowTaskSquare).setOnClickListener(v -> openTaskSquare());
        findViewById(R.id.rowAccount).setOnClickListener(v -> {
            if (AuthStore.uid(this).isEmpty()) {
                startActivity(new Intent(this, LoginActivity.class));
            } else {
                startActivity(new Intent(this, IdentityActivity.class));
            }
        });
        findViewById(R.id.rowName).setOnClickListener(v -> showNameDialog());
        findViewById(R.id.rowAuto).setOnClickListener(v -> toggleAutoTasks());
    }

    private void openTaskSquare() {
        startActivity(new Intent(this, TaskSquareActivity.class));
    }

    private void toggleAutoTasks() {
        boolean on = !PcPairStore.autoTasks(this);
        PcPairStore.setAutoTasks(this, on);
        if (on) TaskWorker.start(this);
        refreshAutoRow();
        Toast.makeText(this, on ? "已开启：自动领取并执行任务" : "已关闭任务自动执行",
                Toast.LENGTH_SHORT).show();
    }

    private void refreshAutoRow() {
        TextView row = findViewById(R.id.rowAuto);
        row.setText(PcPairStore.autoTasks(this) ? "任务自动执行：已开启" : "任务自动执行：关闭");
    }

    /** 设备名：默认为空，展示/上报时回退系统设备名。 */
    private void showNameDialog() {
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setText(PcPairStore.deviceName(this));
        et.setHint("默认：" + android.os.Build.MODEL);
        new android.app.AlertDialog.Builder(this)
                .setTitle("设备名")
                .setView(et)
                .setPositiveButton("保存", (d, w) -> {
                    PcPairStore.setDeviceName(this, et.getText().toString());
                    refreshNameRow();
                    if (PcPairStore.bound(this)) reportDeviceInfo();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void reportDeviceInfo() {
        final String id = PcPairStore.deviceId(this);
        final String secret = PcPairStore.secret(this);
        if (secret.isEmpty()) return;
        new Thread(() -> PairClient.heartbeat(this, id, secret,
                PcPairStore.displayName(this), AppInventory.installed(this)), "name-report").start();
    }

    private void refreshNameRow() {
        TextView row = findViewById(R.id.rowName);
        String custom = PcPairStore.deviceName(this);
        row.setText(custom.isEmpty()
                ? "设备名：（默认 " + android.os.Build.MODEL + "）"
                : "设备名：" + custom);
    }

    @Override
    protected void onResume() {
        super.onResume();
        TextView row = findViewById(R.id.rowAccount);
        String uid = AuthStore.uid(this);
        row.setText(uid.isEmpty() ? "登录 / 注册" : "身份资料");
        refreshNameRow();
        refreshAutoRow();
    }

    /** 只请求未授予的权限，避免对已授权权限重复弹窗。 */
    private void requestMissingPermissions() {
        String[] missing = MainActivity.missingPermissions(this);
        if (missing.length == 0) {
            Toast.makeText(this, "已全部授权", Toast.LENGTH_SHORT).show();
            return;
        }
        requestPermissions(missing, 1);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 1) {
            int granted = 0;
            for (int r : grantResults) {
                if (r == android.content.pm.PackageManager.PERMISSION_GRANTED) granted++;
            }
            Toast.makeText(this, "授权完成：" + granted + "/" + grantResults.length
                    + "（已授予的权限对所有虚拟应用生效）", Toast.LENGTH_LONG).show();
        }
    }
}

package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.agent.AgentDisplayMode;
import com.sanbuff.vdesk.agent.TaskSquareActivity;
import com.sanbuff.vdesk.agent.TaskWorker;
import com.sanbuff.vdesk.app.AppInventory;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.PairClient;
import com.sanbuff.vdesk.cloud.PcPairStore;
import com.sanbuff.vdesk.plugin.PluginActivity;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;
import android.widget.Toast;

/** 设置页（骨架阶段以提示为主）。 */
public class SettingsActivity extends Activity {
    private boolean mPendingFloatGrant;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        findViewById(R.id.rowClean).setOnClickListener(v ->
                startActivity(new Intent(this, CleanCacheActivity.class)));
        findViewById(R.id.rowPerm).setOnClickListener(v ->
                startActivity(new Intent(this, PermissionActivity.class)));
        findViewById(R.id.rowAbout).setOnClickListener(v ->
                startActivity(new android.content.Intent(this, AboutActivity.class)));
        findViewById(R.id.rowModel).setOnClickListener(v ->
                startActivity(new android.content.Intent(this, ModelConfigActivity.class)));
        findViewById(R.id.rowPlugins).setOnClickListener(v ->
                startActivity(new Intent(this, PluginActivity.class)));
        findViewById(R.id.rowTaskSquare).setOnClickListener(v -> openTaskSquare());
        findViewById(R.id.rowArtifacts).setOnClickListener(v ->
                startActivity(new Intent(this, ArtifactActivity.class)));
        findViewById(R.id.rowAccount).setOnClickListener(v -> {
            if (AuthStore.uid(this).isEmpty()) {
                startActivity(new Intent(this, LoginActivity.class));
            } else {
                startActivity(new Intent(this, IdentityActivity.class));
            }
        });
        findViewById(R.id.rowName).setOnClickListener(v -> showNameDialog());
        findViewById(R.id.rowAuto).setOnClickListener(v -> toggleAutoTasks());
        findViewById(R.id.rowAgentDisplay).setOnClickListener(v -> showAgentDisplayDialog());
    }

    private void refreshAgentDisplayRow() {
        TextView row = findViewById(R.id.rowAgentDisplay);
        String mode = AgentDisplayMode.label(this);
        if (AgentDisplayMode.isFloat(this) && !AgentDisplayMode.canFloat(this)) {
            mode += "（未授权）";
        }
        row.setText("AI助手显示模式：" + mode);
    }

    private void showAgentDisplayDialog() {
        final String[] labels = {"常规", "浮窗", "工作台"};
        final String[] descs = {
                "目标应用缩小显示在上层",
                "需授予「显示在其他应用上层」权限",
                "上半屏显示浏览器/目标，下方显示聊天"
        };
        int checked = AgentDisplayMode.isWorkbench(this) ? 2
                : (AgentDisplayMode.isFloat(this) ? 1 : 0);
        VDeskDialog.showChoice(this, "AI助手显示模式", "选择 AI 助手的展示与交互方式",
                labels, descs, checked, which -> {
                    if (which == 0) {
                        AgentDisplayMode.set(this, AgentDisplayMode.NORMAL);
                        mPendingFloatGrant = false;
                        refreshAgentDisplayRow();
                        Toast.makeText(this, "已切换为常规模式", Toast.LENGTH_SHORT).show();
                    } else if (which == 2) {
                        AgentDisplayMode.set(this, AgentDisplayMode.WORKBENCH);
                        mPendingFloatGrant = false;
                        refreshAgentDisplayRow();
                        Toast.makeText(this, "已切换为工作台模式", Toast.LENGTH_SHORT).show();
                    } else {
                        if (AgentDisplayMode.canFloat(this)) {
                            AgentDisplayMode.set(this, AgentDisplayMode.FLOAT);
                            mPendingFloatGrant = false;
                            refreshAgentDisplayRow();
                            Toast.makeText(this, "已切换为浮窗模式", Toast.LENGTH_SHORT).show();
                        } else {
                            mPendingFloatGrant = true;
                            Toast.makeText(this,
                                    "浮窗模式需手动授权「显示在其他应用上层」",
                                    Toast.LENGTH_LONG).show();
                            try {
                                startActivity(new Intent(
                                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        android.net.Uri.parse("package:" + getPackageName())));
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                });
    }

    private void openTaskSquare() {
        if (AuthStore.uid(this).isEmpty() || AuthStore.token(this).isEmpty()) {
            Toast.makeText(this, "请先登录", Toast.LENGTH_SHORT).show();
            startActivity(new Intent(this, LoginActivity.class));
            return;
        }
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
        VDeskDialog.showEdit(this, "设备名", "留空使用系统默认设备名",
                "默认：" + android.os.Build.MODEL, PcPairStore.deviceName(this), "保存",
                text -> {
                    PcPairStore.setDeviceName(this, text);
                    refreshNameRow();
                    if (PcPairStore.bound(this)) reportDeviceInfo();
                });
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
        if (mPendingFloatGrant) {
            mPendingFloatGrant = false;
            if (AgentDisplayMode.canFloat(this)) {
                AgentDisplayMode.set(this, AgentDisplayMode.FLOAT);
                Toast.makeText(this, "已切换为浮窗模式", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "未授予悬浮窗权限，保持常规模式", Toast.LENGTH_LONG).show();
            }
        }
        refreshAgentDisplayRow();
        refreshNameRow();
        refreshAutoRow();
    }
}

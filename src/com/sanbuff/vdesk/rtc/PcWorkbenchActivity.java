package com.sanbuff.vdesk.rtc;

import com.sanbuff.vdesk.MainActivity;
import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.WorkbenchMode;
import com.sanbuff.vdesk.app.AppInventory;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.PairClient;
import com.sanbuff.vdesk.cloud.PcPairStore;
import com.sanbuff.vdesk.media.ProjectionHolder;
import com.sanbuff.vdesk.media.ProjectionService;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

/**
 * PC 工作台入口：
 *  1. 设备必须先用账号口令绑定（一次输入，长期保存；可在设置里修改）；
 *  2. 再拿一次 MediaProjection 授权，启动 PcWorkbenchService。
 * 口令输入为自定义深色弹窗（样式同远程调试弹窗）。
 */
public class PcWorkbenchActivity extends Activity {
    private static final int REQ_PROJ = 0x5043;
    private Dialog mDlg;
    private EditText mCode;
    private TextView mStatus;
    private Button mOk;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (PcWorkbenchService.isRunning()) {
            Toast.makeText(this, "PC 工作台已在运行", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        showBindDialog();
    }

    @Override
    protected void onDestroy() {
        if (mDlg != null) {
            try {
                mDlg.dismiss();
            } catch (Throwable ignored) {
            }
            mDlg = null;
        }
        super.onDestroy();
    }

    private void goHome() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
    }

    private void showStatus(String text) {
        if (mStatus == null) return;
        if (TextUtils.isEmpty(text)) {
            mStatus.setVisibility(View.GONE);
            mStatus.setText("");
        } else {
            mStatus.setVisibility(View.VISIBLE);
            mStatus.setText(text);
        }
    }

    private void showBindDialog() {
        final String savedCode = PcPairStore.code(this);
        final boolean hasDefault = PcPairStore.bound(this)
                && !savedCode.isEmpty();

        final Dialog dlg = new Dialog(this);
        mDlg = dlg;
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setContentView(R.layout.dialog_pc_workbench);
        dlg.setCanceledOnTouchOutside(true);
        dlg.setOnDismissListener(d -> {
            if (!isFinishing()) finish();
        });

        TextView sub = dlg.findViewById(R.id.pcSub);
        TextView info = dlg.findViewById(R.id.pcInfo);
        mStatus = dlg.findViewById(R.id.pcStatus);
        mCode = dlg.findViewById(R.id.pcCode);
        Button cancel = dlg.findViewById(R.id.pcCancel);
        mOk = dlg.findViewById(R.id.pcOk);

        if (hasDefault) {
            sub.setText("已绑定账号：" + PcPairStore.uid(this));
            info.setText("口令已填入，可直接开启；修改口令会重新绑定账号。");
        } else {
            sub.setText("输入 PC 口令（4-8 位数字）");
            String own = AuthStore.pairCode(this);
            info.setText(own.isEmpty()
                    ? "口令由账号绑定；在已登录的账号里查看。"
                    : "本账号口令：" + own + "（向账号所有者确认后输入）");
        }
        if (!savedCode.isEmpty()) {
            mCode.setText(savedCode);
            mCode.setSelection(mCode.getText().length());
        }
        mOk.setText(hasDefault ? "开启" : "绑定并开启");

        cancel.setOnClickListener(v -> dlg.dismiss());
        mOk.setOnClickListener(v -> doStart());

        Window w = dlg.getWindow();
        if (w != null) w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        dlg.show();
        if (w != null) {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            int targetW = Math.min((int) (360 * dm.density),
                    dm.widthPixels - (int) (40 * dm.density));
            w.setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(0.6f);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        mCode.requestFocus();
    }

    /** 默认口令未改动时直接放行；否则重新 bind 覆盖账号绑定。 */
    private void doStart() {
        final String code = mCode.getText().toString().trim();
        if (!code.matches("\\d{4,8}")) {
            showStatus("口令格式错误（4-8 位数字）");
            mCode.requestFocus();
            return;
        }
        mOk.setEnabled(false);
        if (PcPairStore.bound(this) && code.equals(PcPairStore.code(this))) {
            showStatus("口令已验证，正在请求录屏授权…");
            prepareConsent();
            getWindow().getDecorView().postDelayed(this::requestConsent, 700);
            return;
        }
        showStatus("正在绑定…");
        final String deviceId = PcPairStore.deviceId(this);
        final String name = PcPairStore.displayName(this);
        new Thread(() -> {
            final PairClient.Result r = PairClient.bind(this, code, deviceId, name,
                    AppInventory.installed(this));
            runOnUiThread(() -> {
                if (isFinishing()) return;
                if (!r.ok()) {
                    showStatus(r.error);
                    mOk.setEnabled(true);
                    return;
                }
                PcPairStore.save(this, r.uid, r.secret, code, name);
                showStatus("绑定成功，正在请求录屏授权…");
                prepareConsent();
                getWindow().getDecorView().postDelayed(this::requestConsent, 700);
            });
        }, "pc-bind").start();
    }

    private void prepareConsent() {
        try {
            Intent svc = new Intent(this, ProjectionService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } catch (Throwable t) {
            android.util.Log.w("PcWorkbench", "起 ProjectionService 失败: " + t);
        }
    }

    private void requestConsent() {
        /* 已有共享授权（录屏/出租拿过）直接复用，不再弹系统授权。 */
        MediaProjection shared = ProjectionHolder.get();
        if (shared != null) {
            startWithGrant(shared, ProjectionHolder.consentResultCode(),
                    ProjectionHolder.consentData());
            return;
        }
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            Toast.makeText(this, "系统不支持录屏授权", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        try {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ);
        } catch (Throwable t) {
            Toast.makeText(this, "拉起授权失败: " + t, Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private void startWithGrant(MediaProjection p, int resultCode, Intent data) {
        try {
            prepareConsent();
            PcWorkbenchService.sProjectionData = data;
            WorkbenchMode.enterPc(this);
            /* 先回主页面，浮窗随后由 MainActivity.onResume / 服务延迟 sync 拉起。 */
            goHome();
            PcWorkbenchService.start(getApplicationContext(), p);
            Toast.makeText(this, "PC 工作台启动中", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            android.util.Log.e("PcWorkbench", "启动失败", t);
            Toast.makeText(this, "启动失败: " + t, Toast.LENGTH_LONG).show();
        }
        finish();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PROJ) return;
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "未授权：保持手机虚拟屏模式", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        try {
            MediaProjection p = ProjectionHolder.acquire(this, resultCode, data);
            if (p == null) {
                Toast.makeText(this, "获取录屏授权失败", Toast.LENGTH_LONG).show();
                finish();
                return;
            }
            startWithGrant(p, resultCode, data);
        } catch (Throwable t) {
            android.util.Log.e("PcWorkbench", "启动失败", t);
            Toast.makeText(this, "启动失败: " + t, Toast.LENGTH_LONG).show();
            finish();
        }
    }
}

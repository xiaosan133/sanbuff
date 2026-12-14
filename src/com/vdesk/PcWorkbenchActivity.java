package com.vdesk;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * PC 工作台入口：
 *  1. 设备必须先用账号口令绑定（一次输入，长期保存；可在设置里修改）；
 *  2. 再拿一次 MediaProjection 授权，启动 PcWorkbenchService。
 */
public class PcWorkbenchActivity extends Activity {
    private static final int REQ_PROJ = 0x5043;
    private EditText mCode;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (PcWorkbenchService.isRunning()) {
            Toast.makeText(this, "PC 工作台已在运行", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        showBindForm();
    }

    private void goHome() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
    }

    private void showStatus(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(16);
        setContentView(tv);
    }

    private void showBindForm() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("输入 PC 口令（4-8 位数字）");
        title.setTextSize(16);
        box.addView(title);

        final String savedCode = PcPairStore.code(this);
        final boolean hasDefault = PcPairStore.bound(this)
                && !savedCode.isEmpty();

        TextView hint = new TextView(this);
        if (hasDefault) {
            hint.setText("已绑定账号：" + PcPairStore.uid(this)
                    + "（口令已填入，可直接开启）");
        } else {
            String own = AuthStore.pairCode(this);
            hint.setText(own.isEmpty()
                    ? "口令由账号绑定；在已登录的账号里查看"
                    : "本账号口令：" + own + "（可向账号所有者确认后输入）");
        }
        hint.setTextSize(12);
        hint.setPadding(0, 8, 0, 8);
        box.addView(hint);

        mCode = new EditText(this);
        mCode.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        mCode.setHint("例如 1234");
        if (!savedCode.isEmpty()) mCode.setText(savedCode);
        box.addView(mCode);

        final TextView status = new TextView(this);
        status.setTextSize(13);
        status.setPadding(0, 8, 0, 8);
        box.addView(status);

        Button ok = new Button(this);
        ok.setText(hasDefault ? "开启 PC 工作台" : "绑定并开启 PC 工作台");
        ok.setOnClickListener(v -> doStart(status));
        box.addView(ok);

        setContentView(box);
    }

    /** 默认口令未改动时直接放行；否则重新 bind 覆盖账号绑定。 */
    private void doStart(TextView status) {
        final String code = mCode.getText().toString().trim();
        if (!code.matches("\\d{4,8}")) {
            status.setText("口令格式错误（4-8 位数字）");
            return;
        }
        if (PcPairStore.bound(this) && code.equals(PcPairStore.code(this))) {
            showStatus("口令已验证，正在请求录屏授权…");
            prepareConsent();
            getWindow().getDecorView().postDelayed(this::requestConsent, 700);
            return;
        }
        status.setText("正在绑定…");
        final String deviceId = PcPairStore.deviceId(this);
        final String name = PcPairStore.displayName(this);
        new Thread(() -> {
            final PairClient.Result r = PairClient.bind(this, code, deviceId, name,
                    AppInventory.installed(this));
            runOnUiThread(() -> {
                if (!r.ok()) {
                    status.setText(r.error);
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
            prepareConsent();
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            PcWorkbenchService.sProjectionData = data;
            /* 配了 WebRTC 时，授权 Intent 只能被消费一次，必须留给 ScreenCapturerAndroid。 */
            MediaProjection p = PcWorkbenchService.hasRtcConfig(this)
                    ? null : mpm.getMediaProjection(resultCode, data);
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
}

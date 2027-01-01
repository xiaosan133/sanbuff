package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.cloud.DebugSessionStore;
import com.sanbuff.vdesk.diagnostic.RemoteDiag;
import com.sanbuff.vdesk.rental.RentalOverlayService;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.provider.Settings;
import android.text.InputFilter;
import android.util.DisplayMetrics;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

/** 远程调试口令弹窗：桌面内置插件图标与 AI 助手菜单共用。 */
public final class DebugAuthUi {
    private DebugAuthUi() {
    }

    private static boolean ensureOverlay(Activity a) {
        if (Settings.canDrawOverlays(a)) return true;
        Toast.makeText(a, "请授予「悬浮窗」权限后再使用", Toast.LENGTH_LONG).show();
        try {
            a.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + a.getPackageName())));
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static void show(final Activity act, final Runnable onStarted,
                            final Runnable onRevoked) {
        if (act == null || act.isFinishing()) return;
        if (!ensureOverlay(act)) return;
        final boolean on = DebugSessionStore.active(act);
        final long leftMin = (DebugSessionStore.remainingSec(act) + 59) / 60;
        final long expAt = DebugSessionStore.expiresAt(act);

        final Dialog dlg = new Dialog(act);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setContentView(R.layout.dialog_debug_auth);
        dlg.setCanceledOnTouchOutside(true);

        final TextView title = dlg.findViewById(R.id.dbgTitle);
        final TextView sub = dlg.findViewById(R.id.dbgSub);
        final TextView state = dlg.findViewById(R.id.dbgState);
        final TextView hint = dlg.findViewById(R.id.dbgHint);
        final EditText etPass = dlg.findViewById(R.id.dbgPass);
        final EditText etMin = dlg.findViewById(R.id.dbgMin);
        final Button stop = dlg.findViewById(R.id.dbgStop);
        final Button cancel = dlg.findViewById(R.id.dbgCancel);
        final Button ok = dlg.findViewById(R.id.dbgOk);

        etPass.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        etMin.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4)});

        if (on) {
            title.setText("远程调试授权中");
            sub.setText("会话进行中 · 可重新验证或停止");
            state.setVisibility(TextView.VISIBLE);
            state.setText(expAt <= 0 ? "不限时" : ("剩 " + leftMin + " 分钟"));
            ok.setText("重新验证");
            stop.setVisibility(TextView.VISIBLE);
            hint.setText("重新验证会以新口令/时长开启新会话。\n"
                    + "点停止、设定时长到点或熄屏都会立即中断连接。");
        } else {
            title.setText("开启远程调试授权");
            sub.setText("6 位口令 · 全局唯一 · 连上即可一直调试");
            state.setVisibility(TextView.GONE);
            ok.setText("开启");
            stop.setVisibility(TextView.GONE);
            hint.setText("口令可重复使用，也可换新；被其他用户占用会提示重新输入。\n"
                    + "时长留空：只要连接没断就可以一直调试；填分钟数到点自动中断连接。");
        }

        final int[] presets = {R.id.dbgP0, R.id.dbgP10, R.id.dbgP30, R.id.dbgP60};
        final String[] presetVals = {"", "10", "30", "60"};
        for (int i = 0; i < presets.length; i++) {
            final String val = presetVals[i];
            Button pb = dlg.findViewById(presets[i]);
            pb.setOnClickListener(v -> {
                etMin.setText(val);
                etMin.setSelection(etMin.getText().length());
            });
        }

        ok.setOnClickListener(v -> {
            final String pass = etPass.getText().toString().trim();
            if (pass.length() != 6) {
                Toast.makeText(act, "请输入 6 位调试口令", Toast.LENGTH_SHORT).show();
                etPass.requestFocus();
                return;
            }
            int mins = 0;
            try {
                String mt = etMin.getText().toString().trim();
                if (!mt.isEmpty()) mins = Integer.parseInt(mt);
            } catch (Throwable ignored) {
                Toast.makeText(act, "时长格式不正确", Toast.LENGTH_SHORT).show();
                etMin.requestFocus();
                return;
            }
            final int useMins = Math.max(0, mins);
            ok.setEnabled(false);
            new Thread(() -> {
                final String err = DebugSessionStore.start(
                        act.getApplicationContext(), pass, useMins);
                act.runOnUiThread(() -> {
                    if (act.isFinishing()) return;
                    ok.setEnabled(true);
                    if (err != null) {
                        Toast.makeText(act, err, Toast.LENGTH_LONG).show();
                        return;
                    }
                    RentalOverlayService.stopOtherModes(act,
                            RentalOverlayService.MODE_DEBUG);
                    RentalOverlayService.sync(act);
                    com.sanbuff.vdesk.diagnostic.RemoteDiag.forceReconnect();
                    Toast.makeText(act, useMins > 0
                            ? ("远程调试已开启（" + useMins + " 分钟后自动断开）")
                            : "远程调试已开启（不限时，停止/熄屏即断开）",
                            Toast.LENGTH_SHORT).show();
                    dlg.dismiss();
                    if (onStarted != null) onStarted.run();
                });
            }, "debug-start").start();
        });

        stop.setOnClickListener(v -> {
            DebugSessionStore.revoke(act);
            com.sanbuff.vdesk.diagnostic.RemoteDiag.forceReconnect();
            RentalOverlayService.sync(act);
            Toast.makeText(act, "已停止远程调试", Toast.LENGTH_SHORT).show();
            dlg.dismiss();
            if (onRevoked != null) onRevoked.run();
        });
        cancel.setOnClickListener(v -> dlg.dismiss());

        Window w = dlg.getWindow();
        if (w != null) w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        dlg.show();
        if (w != null) {
            DisplayMetrics dm = act.getResources().getDisplayMetrics();
            int targetW = Math.min((int) (360 * dm.density),
                    dm.widthPixels - (int) (40 * dm.density));
            w.setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(0.6f);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        etPass.requestFocus();
    }
}

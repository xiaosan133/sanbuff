package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.R;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;

/** 设置/清理页统一弹窗样式（深色圆角卡片 + 选项强调态）。 */
public final class VDeskDialog {
    public interface OnChoice {
        void onChoice(int index);
    }

    public interface OnConfirm {
        void onConfirm();
    }

    public interface OnEdit {
        void onEdit(String text);
    }

    private VDeskDialog() {}

    private static Dialog create(Activity a, int layoutRes) {
        Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(layoutRes);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            DisplayMetrics dm = a.getResources().getDisplayMetrics();
            int width = Math.min((int) (dm.widthPixels * 0.88f), dp(a, 420));
            w.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.CENTER);
        }
        return d;
    }

    private static int dp(Activity a, int v) {
        return (int) (v * a.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static void setOptionSelected(View row, boolean on) {
        row.setSelected(on);
        View check = row.findViewById(R.id.dlgOptionCheck);
        if (check != null) check.setVisibility(on ? View.VISIBLE : View.INVISIBLE);
    }

    public static Dialog showChoice(Activity a, String title, String subtitle,
                                    String[] labels, String[] descs,
                                    int checked, OnChoice cb) {
        final Dialog d = create(a, R.layout.dialog_choice);
        TextView tvTitle = d.findViewById(R.id.dlgTitle);
        tvTitle.setText(title == null ? "" : title);
        TextView tvSub = d.findViewById(R.id.dlgSubtitle);
        if (subtitle == null || subtitle.isEmpty()) {
            tvSub.setVisibility(View.GONE);
        } else {
            tvSub.setText(subtitle);
        }
        LinearLayout list = d.findViewById(R.id.dlgOptions);
        LayoutInflater inf = a.getLayoutInflater();
        final ArrayList<View> rows = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            View row = inf.inflate(R.layout.item_dialog_option, list, false);
            TextView ot = row.findViewById(R.id.dlgOptionTitle);
            TextView od = row.findViewById(R.id.dlgOptionDesc);
            ot.setText(labels[i] == null ? "" : labels[i]);
            String desc = descs != null && i < descs.length ? descs[i] : "";
            if (desc == null || desc.isEmpty()) {
                od.setVisibility(View.GONE);
            } else {
                od.setText(desc);
            }
            row.setOnClickListener(v -> {
                for (int k = 0; k < rows.size(); k++) {
                    setOptionSelected(rows.get(k), k == idx);
                }
                d.dismiss();
                if (cb != null) cb.onChoice(idx);
            });
            list.addView(row);
            rows.add(row);
        }
        if (checked >= 0 && checked < rows.size()) setOptionSelected(rows.get(checked), true);
        Button cancel = d.findViewById(R.id.dlgCancel);
        cancel.setOnClickListener(v -> d.dismiss());
        d.show();
        return d;
    }

    public static Dialog showConfirm(Activity a, String title, String message,
                                     String positive, OnConfirm cb) {
        final Dialog d = create(a, R.layout.dialog_confirm);
        TextView tvTitle = d.findViewById(R.id.dlgTitle);
        tvTitle.setText(title == null ? "" : title);
        TextView tvMsg = d.findViewById(R.id.dlgMessage);
        tvMsg.setText(message == null ? "" : message);
        Button ok = d.findViewById(R.id.dlgOk);
        ok.setText(positive == null || positive.isEmpty() ? "确定" : positive);
        ok.setOnClickListener(v -> {
            d.dismiss();
            if (cb != null) cb.onConfirm();
        });
        Button cancel = d.findViewById(R.id.dlgCancel);
        cancel.setOnClickListener(v -> d.dismiss());
        d.show();
        return d;
    }

    public static Dialog showEdit(Activity a, String title, String subtitle,
                                  String hint, String initial,
                                  String positive, OnEdit cb) {
        final Dialog d = create(a, R.layout.dialog_edit);
        TextView tvTitle = d.findViewById(R.id.dlgTitle);
        tvTitle.setText(title == null ? "" : title);
        TextView tvSub = d.findViewById(R.id.dlgSubtitle);
        if (subtitle == null || subtitle.isEmpty()) {
            tvSub.setVisibility(View.GONE);
        } else {
            tvSub.setText(subtitle);
        }
        final EditText et = d.findViewById(R.id.dlgInput);
        if (hint != null) et.setHint(hint);
        if (initial != null) et.setText(initial);
        try { et.setSelection(et.getText().length()); } catch (Throwable ignored) { }
        Button ok = d.findViewById(R.id.dlgOk);
        ok.setText(positive == null || positive.isEmpty() ? "保存" : positive);
        ok.setOnClickListener(v -> {
            String text = et.getText() == null ? "" : et.getText().toString();
            d.dismiss();
            if (cb != null) cb.onEdit(text);
        });
        Button cancel = d.findViewById(R.id.dlgCancel);
        cancel.setOnClickListener(v -> d.dismiss());
        try {
            Window w = d.getWindow();
            if (w != null) {
                w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
            }
        } catch (Throwable ignored) { }
        d.show();
        try {
            et.requestFocus();
        } catch (Throwable ignored) { }
        return d;
    }
}

package com.sanbuff.vdesk.agent;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

/** 输入框输入 "/" 时弹出命令下拉（取消/进度/帮助）。 */
public final class SlashMenu {
    public interface Send {
        void onCommand(String cmd);
    }

    private static final String[][] ITEMS = {
            {"/浏览器", "切回内置浏览器"},
            {"/取消", "中止当前任务"},
            {"/进度", "查看当前进度"},
            {"/帮助", "斜杠命令说明"},
    };

    private final Context mAct;
    private final EditText mInput;
    private final Send mSend;
    private PopupWindow mPw;

    public SlashMenu(Context act, EditText input, Send send) {
        mAct = act;
        mInput = input;
        mSend = send;
    }

    public void onChanged(CharSequence s) {
        if (s != null && "/".equals(s.toString().trim())) show();
        else dismiss();
    }

    public void dismiss() {
        if (mPw != null && mPw.isShowing()) mPw.dismiss();
        mPw = null;
    }

    private int dp(int v) {
        return Math.round(v * mAct.getResources().getDisplayMetrics().density);
    }

    private void show() {
        if (mPw != null && mPw.isShowing()) return;
        LinearLayout box = new LinearLayout(mAct);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(0xFF151B23);
        box.setPadding(dp(4), dp(4), dp(4), dp(4));
        for (int i = 0; i < ITEMS.length; i++) {
            TextView tv = new TextView(mAct);
            tv.setText(ITEMS[i][0] + "   " + ITEMS[i][1]);
            tv.setTextColor(0xFFE6EDF5);
            tv.setTextSize(13);
            tv.setPadding(dp(10), dp(10), dp(10), dp(10));
            tv.setOnClickListener(new ItemClick(this, ITEMS[i][0]));
            box.addView(tv);
        }
        PopupWindow pw = new PopupWindow(box, dp(220), LinearLayout.LayoutParams.WRAP_CONTENT, false);
        pw.setOutsideTouchable(true);
        pw.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        pw.showAtLocation(mInput, Gravity.BOTTOM | Gravity.LEFT, dp(8), dp(140));
        mPw = pw;
    }

    private static final class ItemClick implements View.OnClickListener {
        final SlashMenu menu;
        final String cmd;

        ItemClick(SlashMenu menu, String cmd) {
            this.menu = menu;
            this.cmd = cmd;
        }

        @Override
        public void onClick(View v) {
            menu.dismiss();
            menu.mInput.setText(cmd);
            menu.mInput.setSelection(cmd.length());
            menu.mSend.onCommand(cmd);
        }
    }

    /** 供 Activity 注册的 TextWatcher（d8 友好：静态嵌套类）。 */
    public static final class Watcher implements TextWatcher {
        private final SlashMenu menu;

        public Watcher(SlashMenu menu) {
            this.menu = menu;
        }

        @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) { }
        @Override public void onTextChanged(CharSequence s, int st, int b, int c) { }
        @Override public void afterTextChanged(Editable s) { menu.onChanged(s); }
    }
}

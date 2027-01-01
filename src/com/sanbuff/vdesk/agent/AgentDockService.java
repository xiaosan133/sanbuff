package com.sanbuff.vdesk.agent;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.VDeskApp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.sanbuff.sdk.ai.agent.AgentRuntime;

/** 底部 dock overlay：上方目标窗口占 70%，本窗口占下方 30%，提供反馈日志 + 输入框。 */
public class AgentDockService extends Service {
    private static final String TAG = "AgentDock";
    private static final String CHANNEL = "vdesk_agent_dock";
    private static final int NOTI_ID = 0x4148;
    public static volatile boolean RUNNING = false;

    private WindowManager mWm;
    private LinearLayout mRoot;
    private ScrollView mScroll;
    private TextView mLog;
    private EditText mInput;
    private final Handler mMain = new Handler(Looper.getMainLooper());

    @Override
    public void onCreate() {
        super.onCreate();
        VDeskApp.ensureAgent();
        startForeground(NOTI_ID, buildNotification());
        mWm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (!Settings.canDrawOverlays(this)) {
            Log.e(TAG, "没有 SYSTEM_ALERT_WINDOW，dock 不创建");
            stopSelf();
            return;
        }
        showDock();
        RUNNING = true;
        Log.e(TAG, "dock started");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        RUNNING = false;
        try {
            if (mRoot != null) mWm.removeView(mRoot);
        } catch (Throwable ignored) {
        }
        mRoot = null;
        Log.e(TAG, "dock stopped");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "AI 底部面板", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setContentTitle("AI 底部面板运行中")
                .setContentText("输入指令并查看反馈")
                .setSmallIcon(android.R.drawable.ic_menu_edit)
                .setOngoing(true)
                .build();
    }

    private void showDock() {
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        mWm.getDefaultDisplay().getRealMetrics(dm);
        int h = dm.heightPixels * 33 / 100;

        mRoot = new LinearLayout(this);
        mRoot.setOrientation(LinearLayout.VERTICAL);
        mRoot.setBackgroundColor(0xF2181B22);
        int p = dp(10);
        mRoot.setPadding(p, p, p, p);

        mScroll = new ScrollView(this);
        mLog = new TextView(this);
        mLog.setText("AI 面板已就绪");
        mLog.setTextColor(0xFFE6E6E6);
        mLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mLog.setLineSpacing(0, 1.15f);
        mScroll.addView(mLog, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mRoot.addView(mScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        mInput = new EditText(this);
        mInput.setHint("输入指令…");
        mInput.setHintTextColor(0xFF888888);
        mInput.setTextColor(0xFFFFFFFF);
        mInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        mInput.setSingleLine(true);
        mInput.setInputType(InputType.TYPE_CLASS_TEXT);
        mInput.setBackgroundColor(0x33FFFFFF);
        mInput.setPadding(dp(8), dp(6), dp(8), dp(6));
        row.addView(mInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button send = new Button(this);
        send.setText("发送");
        send.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        send.setOnClickListener(new SendClick(this));
        row.addView(send, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mRoot.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM | Gravity.START;
        lp.x = 0;
        lp.y = 0;
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN;
        mWm.addView(mRoot, lp);
        Log.e(TAG, "dock shown h=" + h);
    }

    private void appendLog(String s) {
        if (mLog == null) return;
        CharSequence cur = mLog.getText();
        String next = (cur == null ? "" : cur.toString()) + "\n" + s;
        if (next.length() > 6000) next = next.substring(next.length() - 6000);
        mLog.setText(next);
        if (mScroll != null) mScroll.post(new ScrollBottom(mScroll));
    }

    void onSend() {
        String text = mInput != null ? mInput.getText().toString().trim() : "";
        if (text.isEmpty()) {
            appendLog("ERR 指令为空");
            return;
        }
        mInput.setText("");
        appendLog("> " + text);
        new Thread(new ExecWorker(this, text), "dock-exec").start();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private static final class SendClick implements View.OnClickListener {
        private final AgentDockService mS;
        SendClick(AgentDockService s) { mS = s; }
        @Override public void onClick(View v) { mS.onSend(); }
    }

    private static final class ScrollBottom implements Runnable {
        private final ScrollView mSv;
        ScrollBottom(ScrollView sv) { mSv = sv; }
        @Override public void run() {
            mSv.fullScroll(View.FOCUS_DOWN);
        }
    }

    private static final class ExecWorker implements Runnable {
        private final AgentDockService mS;
        private final String mCmd;
        ExecWorker(AgentDockService s, String cmd) { mS = s; mCmd = cmd; }
        @Override public void run() {
            String out;
            try {
                String deny = VdeskAgentSecurity.check(mCmd);
                out = deny != null ? deny : AgentRuntime.exec(mCmd);
                if (out == null) out = "ERR null result";
            } catch (Throwable t) {
                out = "ERR " + t;
            }
            final String rr = out;
            mS.mMain.post(new AppendTask(mS, rr));
        }
    }

    private static final class AppendTask implements Runnable {
        private final AgentDockService mS;
        private final String mMsg;
        AppendTask(AgentDockService s, String msg) { mS = s; mMsg = msg; }
        @Override public void run() { mS.appendLog(mMsg); }
    }
}

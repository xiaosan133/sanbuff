package com.vdesk;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.sanbuff.ai.agent.AgentRuntime;

/**
 * AI agent 浮窗（主进程，前台服务托管）。
 *
 * 形态：小气泡（不可聚焦）→ 点开输入面板（可聚焦，EditText + 发送/收起/关闭）。
 * 当前只做 UI + 命令回显；发送内容先写状态行/日志，后续接主进程调度器。
 *
 * 需要 SYSTEM_ALERT_WINDOW（Settings.canDrawOverlays）。
 * d8 约束：只能用静态嵌套类。
 */
public class AgentOverlayService extends Service {
    private static final String TAG = "AgentOverlay";
    private static final String CHANNEL = "vdesk_agent_overlay";
    private static final int NOTI_ID = 0x4147;

    public static volatile boolean RUNNING = false;

    private WindowManager mWm;
    private WindowManager.LayoutParams mBubbleLp;
    private WindowManager.LayoutParams mPanelLp;
    private TextView mBubble;
    private LinearLayout mPanel;
    private EditText mInput;
    private SlashMenu mSlashMenu;
    private final Handler mMain = new Handler(Looper.getMainLooper());

    @Override
    public void onCreate() {
        super.onCreate();
        /* 网关惰性启动：浮窗也是 agent 命令入口。 */
        VDeskApp.ensureAgent();
        startForeground(NOTI_ID, buildNotification());
        mWm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (!Settings.canDrawOverlays(this)) {
            Log.e(TAG, "没有 SYSTEM_ALERT_WINDOW，浮窗不创建");
            stopSelf();
            return;
        }
        showBubble();
        RUNNING = true;
        CloudLinkService.refresh(this);   /* 浮窗自保活，不需要 CloudLinkService */
        Log.e(TAG, "overlay started");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        RUNNING = false;
        CloudLinkService.refresh(this);   /* 浮窗关闭后按模式恢复后台保活 */
        try {
            if (mPanel != null) mWm.removeView(mPanel);
        } catch (Throwable ignored) {
        }
        try {
            if (mBubble != null) mWm.removeView(mBubble);
        } catch (Throwable ignored) {
        }
        mPanel = null;
        mBubble = null;
        Log.e(TAG, "overlay stopped");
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
                    CHANNEL, "AI 浮窗", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setContentTitle("AI 浮窗运行中")
                .setContentText("点气泡输入指令")
                .setSmallIcon(android.R.drawable.ic_menu_edit)
                .setOngoing(true)
                .build();
    }

    private void showBubble() {
        mBubble = new TextView(this);
        mBubble.setText("AI");
        mBubble.setTextColor(Color.WHITE);
        mBubble.setTextSize(13);
        mBubble.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xE6206FDB);
        mBubble.setBackground(bg);
        mBubble.setPadding(0, 0, 0, 0);
        mBubbleLp = new WindowManager.LayoutParams(
                dp(46), dp(46),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        mBubbleLp.gravity = Gravity.TOP | Gravity.START;
        mBubbleLp.x = dp(12);
        mBubbleLp.y = dp(160);
        mBubble.setOnTouchListener(new BubbleTouch(this));
        mWm.addView(mBubble, mBubbleLp);
    }

    private void showPanel() {
        if (mPanel != null) {
            mPanel.setVisibility(View.VISIBLE);
            if (mInput != null) {
                mInput.requestFocus();
                InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(mInput, 0);
            }
            return;
        }

        /* 横向条：拖动手柄 + 输入框 + 发送/收起两个小图标按钮。 */
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(22));
        bg.setColor(0xF2FFFFFF);
        bar.setBackground(bg);
        bar.setPadding(dp(6), dp(4), dp(6), dp(4));

        TextView handle = new TextView(this);
        handle.setText("≡");
        handle.setTextSize(18);
        handle.setTextColor(0xFF999999);
        handle.setPadding(dp(8), dp(4), dp(8), dp(4));
        handle.setOnTouchListener(new PanelDragTouch(this));
        bar.addView(handle);

        mInput = new EditText(this);
        mInput.setHint("输入指令…");
        mInput.setTextSize(12);
        mInput.setSingleLine(true);
        mInput.setInputType(InputType.TYPE_CLASS_TEXT);
        mInput.setBackground(null);
        mSlashMenu = new SlashMenu(this, mInput, new OverlaySlashSend(this));
        mInput.addTextChangedListener(new SlashMenu.Watcher(mSlashMenu));
        bar.addView(mInput, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageButton send = new ImageButton(this);
        send.setImageResource(android.R.drawable.ic_menu_send);
        send.setBackground(null);
        send.setContentDescription("发送");
        send.setPadding(dp(6), dp(6), dp(6), dp(6));
        send.setOnClickListener(new SendClick(this));
        bar.addView(send);

        ImageButton collapse = new ImageButton(this);
        collapse.setImageResource(android.R.drawable.arrow_up_float);
        collapse.setBackground(null);
        collapse.setContentDescription("收起");
        collapse.setPadding(dp(6), dp(6), dp(6), dp(6));
        collapse.setOnClickListener(new HideClick(this));
        bar.addView(collapse);

        mPanelLp = new WindowManager.LayoutParams(
                dp(300), WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        mPanelLp.gravity = Gravity.TOP | Gravity.START;
        mPanelLp.x = Math.max(0, mBubbleLp.x - dp(8));
        mPanelLp.y = mBubbleLp.y + dp(52);
        mPanelLp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE;
        mWm.addView(bar, mPanelLp);
        mPanel = bar;
        mInput.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(mInput, 0);
        Log.e(TAG, "panel shown");
    }

    private void hidePanel() {
        if (mPanel != null) mPanel.setVisibility(View.GONE);
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null && mInput != null) imm.hideSoftInputFromWindow(mInput.getWindowToken(), 0);
    }

    /** 发送：后台线程走 AgentHub（binder transact 不能占主线程），结果回主线程 Toast。 */
    void onSend() {
        String text = mInput != null ? mInput.getText().toString().trim() : "";
        if (text.isEmpty()) {
            android.widget.Toast.makeText(this, "指令为空", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        Log.e(TAG, "command: " + text);
        if (mInput != null) mInput.setText("");
        if (text.startsWith("/")) {
            if (mSlashMenu != null) mSlashMenu.dismiss();
            if ("/取消".equals(text) || "取消".equals(text)) {
                int n = com.sanbuff.ai.platform.AgentHostBridge.cancelRunning();
                android.widget.Toast.makeText(this, "已取消 " + n + " 个指令",
                        android.widget.Toast.LENGTH_SHORT).show();
            } else if ("/进度".equals(text) || "进度".equals(text)) {
                android.widget.Toast.makeText(this,
                        com.sanbuff.ai.platform.AgentHostBridge.lastProgressText(),
                        android.widget.Toast.LENGTH_LONG).show();
            } else if ("/帮助".equals(text)) {
                android.widget.Toast.makeText(this,
                        "/取消 中止任务；/进度 查看进度；/帮助 本条说明",
                        android.widget.Toast.LENGTH_LONG).show();
            } else {
                android.widget.Toast.makeText(this, "未知斜杠命令",
                        android.widget.Toast.LENGTH_SHORT).show();
            }
            return;
        }

        if (!AgentRuntime.hasExecutor()) {
            android.widget.Toast.makeText(this, "没有已注册的虚拟目标（先启动一个应用）",
                    android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        new Thread(new ExecWorker(this, text)).start();
    }

    private static final class OverlaySlashSend implements SlashMenu.Send {
        private final AgentOverlayService s;

        OverlaySlashSend(AgentOverlayService s) {
            this.s = s;
        }

        @Override
        public void onCommand(String cmd) {
            s.onSend();
        }
    }

    /** 命令执行体。d8 约束：静态嵌套类。 */
    private static final class ExecWorker implements Runnable {
        private final AgentOverlayService mS;
        private final String mCmd;

        ExecWorker(AgentOverlayService s, String cmd) {
            mS = s;
            mCmd = cmd;
        }

        @Override
        public void run() {
            String out;
            try {
                out = AgentRuntime.exec(mCmd);
                if (out == null) out = "ERR null result";
            } catch (Throwable t) {
                out = "ERR " + t;
            }
            Log.e(TAG, "result: " + out);
            mS.mMain.post(new ShowResult(mS, out));
        }
    }

    private static final class ShowResult implements Runnable {
        private final AgentOverlayService mS;
        private final String mMsg;

        ShowResult(AgentOverlayService s, String msg) {
            mS = s;
            mMsg = msg;
        }

        @Override
        public void run() {
            String t = mMsg;
            try {
                if (t != null && t.trim().startsWith("{")) {
                    org.json.JSONObject o = new org.json.JSONObject(t);
                    if (o.has("view")) t = o.optString("render", t);
                }
            } catch (Throwable ignored) {
            }
            t = t.length() > 400 ? t.substring(0, 400) + "…" : t;
            android.widget.Toast.makeText(mS, t, android.widget.Toast.LENGTH_LONG).show();
        }
    }

    void onHide() {
        hidePanel();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /* ---------------- 静态嵌套回调 ---------------- */

    static final class BubbleTouch implements View.OnTouchListener {
        private final AgentOverlayService mS;
        private float mDownX, mDownY;
        private int mStartX, mStartY;
        private boolean mDragged;

        BubbleTouch(AgentOverlayService s) {
            mS = s;
        }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            WindowManager.LayoutParams lp = mS.mBubbleLp;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mDownX = e.getRawX();
                    mDownY = e.getRawY();
                    mStartX = lp.x;
                    mStartY = lp.y;
                    mDragged = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    int dx = (int) (e.getRawX() - mDownX);
                    int dy = (int) (e.getRawY() - mDownY);
                    if (Math.abs(dx) > 8 || Math.abs(dy) > 8) mDragged = true;
                    lp.x = mStartX + dx;
                    lp.y = mStartY + dy;
                    mS.mWm.updateViewLayout(mS.mBubble, lp);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (!mDragged) mS.showPanel();
                    return true;
                default:
                    return false;
            }
        }
    }

    /** 拖动面板（按住左侧 ≡ 手柄）。 */
    static final class PanelDragTouch implements View.OnTouchListener {
        private final AgentOverlayService mS;
        private float mDownX, mDownY;
        private int mStartX, mStartY;

        PanelDragTouch(AgentOverlayService s) {
            mS = s;
        }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mDownX = e.getRawX();
                    mDownY = e.getRawY();
                    mStartX = mS.mPanelLp.x;
                    mStartY = mS.mPanelLp.y;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    mS.mPanelLp.x = mStartX + (int) (e.getRawX() - mDownX);
                    mS.mPanelLp.y = mStartY + (int) (e.getRawY() - mDownY);
                    mS.mWm.updateViewLayout(mS.mPanel, mS.mPanelLp);
                    return true;
                }
                default:
                    return true;
            }
        }
    }

    static final class SendClick implements View.OnClickListener {
        private final AgentOverlayService mS;

        SendClick(AgentOverlayService s) {
            mS = s;
        }

        @Override
        public void onClick(View v) {
            mS.onSend();
        }
    }

    static final class HideClick implements View.OnClickListener {
        private final AgentOverlayService mS;

        HideClick(AgentOverlayService s) {
            mS = s;
        }

        @Override
        public void onClick(View v) {
            mS.onHide();
        }
    }

}

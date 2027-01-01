package com.sanbuff.vdesk.agent;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.VDeskApp;
import com.sanbuff.vdesk.cloud.CloudLinkService;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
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
import com.sanbuff.sdk.ai.agent.AgentRuntime;
import com.sanbuff.sdk.ai.agent.AgentSkillStore;
import com.sanbuff.sdk.ai.agent.QuickSkills;
import com.sanbuff.sdk.ai.agent.ResolvedSkill;
import com.sanbuff.sdk.ai.agent.ScreenFingerprint;
import com.sanbuff.sdk.ai.agent.VirtualTaskBackend;
import com.sanbuff.sdk.ai.platform.AgentJsHost;
import com.sanbuff.sdk.ai.platform.AgentTargets;
import org.json.JSONArray;
import org.json.JSONObject;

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
    private BubbleView mBubble;
    private LinearLayout mPanel;
    private LinearLayout mMenuList;
    private TextView mMenuSub;
    private int mMenuSeq;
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
                .setContentText("点气泡打开快捷菜单")
                .setSmallIcon(android.R.drawable.ic_menu_edit)
                .setOngoing(true)
                .build();
    }

    private void showBubble() {
        mBubble = new BubbleView(this);
        mBubbleLp = new WindowManager.LayoutParams(
                dp(54), dp(54),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        mBubbleLp.gravity = Gravity.TOP | Gravity.START;
        mBubbleLp.x = dp(8);
        mBubbleLp.y = dp(156);
        mBubble.setOnTouchListener(new BubbleTouch(this));
        mWm.addView(mBubble, mBubbleLp);
    }

    private void removePanel() {
        if (mPanel != null) {
            try { mWm.removeView(mPanel); } catch (Throwable ignored) { }
        }
        mPanel = null;
        mMenuList = null;
        mMenuSub = null;
        mInput = null;
        mSlashMenu = null;
    }

    /** 圆形浮窗点击：按当前屏幕指纹匹配快捷 skill 菜单。 */
    void showQuickMenu() {
        removePanel();
        final int seq = ++mMenuSeq;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(18));
        bg.setColor(0xF7FFFFFF);
        box.setBackground(bg);
        box.setPadding(dp(12), dp(10), dp(12), dp(8));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("快捷菜单");
        title.setTextSize(14);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(0xFF111827);
        head.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = new TextView(this);
        close.setText("×");
        close.setTextSize(19);
        close.setTextColor(0xFF6B7280);
        close.setPadding(dp(8), 0, dp(2), 0);
        close.setOnClickListener(new HideClick(this));
        head.addView(close);
        box.addView(head);

        mMenuSub = new TextView(this);
        mMenuSub.setText("正在识别当前屏幕…");
        mMenuSub.setTextSize(11);
        mMenuSub.setTextColor(0xFF6B7280);
        mMenuSub.setPadding(0, dp(2), 0, dp(6));
        box.addView(mMenuSub);

        mMenuList = new LinearLayout(this);
        mMenuList.setOrientation(LinearLayout.VERTICAL);
        box.addView(mMenuList);

        TextView inputRow = new TextView(this);
        inputRow.setText("✎ 输入指令…");
        inputRow.setTextSize(12);
        inputRow.setTextColor(0xFF4B5563);
        inputRow.setPadding(dp(4), dp(9), dp(4), dp(6));
        inputRow.setOnClickListener(new InputSwitchClick(this));
        box.addView(inputRow);

        mPanelLp = new WindowManager.LayoutParams(
                dp(280), WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        mPanelLp.gravity = Gravity.TOP | Gravity.START;
        int sw = getResources().getDisplayMetrics().widthPixels;
        mPanelLp.x = Math.max(0, Math.min(mBubbleLp.x, sw - dp(284)));
        mPanelLp.y = mBubbleLp.y + dp(56);
        mWm.addView(box, mPanelLp);
        mPanel = box;
        new Thread(new MenuMatchWorker(this, seq)).start();
    }

    private void addMenuRow(String title, String sub, View.OnClickListener click) {
        if (mMenuList == null) return;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(4), dp(7), dp(4), dp(7));
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(13);
        tv.setTextColor(0xFF111827);
        row.addView(tv);
        if (sub != null && !sub.isEmpty()) {
            TextView sv = new TextView(this);
            sv.setText(sub);
            sv.setTextSize(11);
            sv.setTextColor(0xFF6B7280);
            sv.setMaxLines(2);
            row.addView(sv);
        }
        row.setOnClickListener(click);
        row.setClickable(true);
        mMenuList.addView(row);
    }

    private void showInputPanel() {
        if (mPanel != null && mInput != null) {
            mPanel.setVisibility(View.VISIBLE);
            mInput.requestFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(mInput, 0);
            return;
        }
        removePanel();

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
        mPanelLp.x = Math.max(0, mBubbleLp.x - dp(4));
        mPanelLp.y = mBubbleLp.y + dp(56);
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
                int n = AgentHostBridge.cancelRunning();
                android.widget.Toast.makeText(this, "已取消 " + n + " 个指令",
                        android.widget.Toast.LENGTH_SHORT).show();
            } else if ("/进度".equals(text) || "进度".equals(text)) {
                android.widget.Toast.makeText(this,
                        AgentHostBridge.lastProgressText(),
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
                String deny = VdeskAgentSecurity.check(mCmd);
                out = deny != null ? deny : AgentRuntime.exec(mCmd);
                if (out == null) out = "ERR null result";
            } catch (Throwable t) {
                out = "ERR " + t;
            }
            Log.e(TAG, "result: " + out);
            mS.mMain.post(new ShowResult(mS, out));
        }
    }

    private static final class MenuMatchWorker implements Runnable {
        private final AgentOverlayService mS;
        private final int mSeq;

        MenuMatchWorker(AgentOverlayService s, int seq) {
            mS = s;
            mSeq = seq;
        }

        @Override
        public void run() {
            String target = null;
            String err = null;
            ScreenFingerprint.Result fp = null;
            JSONArray matches = new JSONArray();
            try {
                target = AgentRuntime.foregroundTarget();
                if (target == null || target.isEmpty()) {
                    err = "当前没有前台虚拟目标";
                } else {
                    String out = AgentRuntime.execOn(target, "fpdump");
                    if (out == null || !out.trim().startsWith("{")) {
                        err = "屏幕指纹采集失败";
                    } else {
                        String pkg = target;
                        int h = pkg.indexOf('#');
                        if (h > 0) pkg = pkg.substring(0, h);
                        fp = ScreenFingerprint.compute(out, pkg);
                        if (fp == null) err = "屏幕指纹解析失败";
                        else matches = QuickSkills.match(fp);
                    }
                }
            } catch (Throwable t) {
                err = "匹配失败: " + t;
            }
            mS.mMain.post(new RenderMenu(mS, mSeq, target, fp, matches, err));
        }
    }

    private static final class RenderMenu implements Runnable {
        private final AgentOverlayService mS;
        private final int mSeq;
        private final String mTarget;
        private final ScreenFingerprint.Result mFp;
        private final JSONArray mMatches;
        private final String mErr;

        RenderMenu(AgentOverlayService s, int seq, String target,
                   ScreenFingerprint.Result fp, JSONArray matches, String err) {
            mS = s;
            mSeq = seq;
            mTarget = target;
            mFp = fp;
            mMatches = matches;
            mErr = err;
        }

        @Override
        public void run() {
            if (mSeq != mS.mMenuSeq || mS.mPanel == null || mS.mMenuList == null) return;
            Log.e(TAG, "menu fp=" + (mFp == null ? "?" : mFp.fingerprint)
                    + " matches=" + (mMatches == null ? 0 : mMatches.length())
                    + " err=" + mErr);
            mS.mMenuList.removeAllViews();
            if (mErr != null) {
                mS.mMenuSub.setText("当前页面");
                mS.addMenuRow(mErr, "", null);
                return;
            }
            StringBuilder sub = new StringBuilder();
            if (mFp != null) {
                java.util.LinkedHashSet<String> parts = new java.util.LinkedHashSet<String>();
                if (!mFp.activitySimple.isEmpty()) parts.add(mFp.activitySimple);
                for (int i = 0; i < mFp.anchors.size() && parts.size() < 3; i++) {
                    String a = mFp.anchors.get(i);
                    if (a != null && !a.isEmpty()) parts.add(a);
                }
                for (String p : parts) {
                    if (sub.length() > 0) sub.append(" · ");
                    sub.append(p);
                }
            }
            mS.mMenuSub.setText(sub.length() == 0 ? "当前页面" : sub.toString());
            if (mMatches == null || mMatches.length() == 0) {
                mS.addMenuRow("当前页面未匹配到快捷菜单",
                        "可对 AI 说：把当前页面加入快捷菜单", null);
                return;
            }
            for (int i = 0; i < mMatches.length(); i++) {
                JSONObject it = mMatches.optJSONObject(i);
                if (it == null) continue;
                String name = it.optString("name", "");
                String label = it.optString("label", name);
                String goal = it.optString("goal", "");
                int version = it.optInt("version", 0);
                String args = it.optString("args", "");
                mS.addMenuRow(label, goal,
                        new SkillRowClick(mS, mTarget, name, version, args));
            }
        }
    }

    private static final class SkillRowClick implements View.OnClickListener {
        private final AgentOverlayService mS;
        private final String mTarget, mName, mArgs;
        private final int mVersion;

        SkillRowClick(AgentOverlayService s, String target, String name,
                      int version, String args) {
            mS = s;
            mTarget = target;
            mName = name;
            mVersion = version;
            mArgs = args;
        }

        @Override
        public void onClick(View v) {
            mS.hidePanel();
            android.widget.Toast.makeText(mS, "执行技能: " + mName,
                    android.widget.Toast.LENGTH_SHORT).show();
            new Thread(new SkillExecWorker(mS, mTarget, mName, mVersion, mArgs)).start();
        }
    }

    private static final class SkillExecWorker implements Runnable {
        private final AgentOverlayService mS;
        private final String mTarget, mName, mArgs;
        private final int mVersion;

        SkillExecWorker(AgentOverlayService s, String target, String name,
                        int version, String args) {
            mS = s;
            mTarget = target;
            mName = name;
            mVersion = version;
            mArgs = args;
        }

        @Override
        public void run() {
            String out;
            try {
                ResolvedSkill sk = AgentSkillStore.resolve(mName, mVersion);
                if (sk != null && "host".equals(sk.platform())) {
                    /* 宿主平台技能：在主进程离屏 WebView JS 里执行（window.HOST 提供通用原语）。 */
                    out = AgentJsHost.runHost(mTarget, sk.code,
                            mArgs == null ? "" : mArgs, 300000);
                } else {
                    VirtualTaskBackend vb = new VirtualTaskBackend(mTarget);
                    out = vb.runSkill(mName, mVersion, mArgs == null ? "" : mArgs);
                }
                if (out == null || out.isEmpty()) out = "ok";
            } catch (Throwable t) {
                out = "ERR " + t;
            }
            Log.e(TAG, "skill " + mName + " result: " + out);
            mS.mMain.post(new ShowResult(mS, out));
        }
    }

    private static final class InputSwitchClick implements View.OnClickListener {
        private final AgentOverlayService mS;

        InputSwitchClick(AgentOverlayService s) {
            mS = s;
        }

        @Override
        public void onClick(View v) {
            mS.showInputPanel();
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

    /** 自绘圆形浮窗：渐变主面色 + 顶部柔光 + 细边高光 + 外部柔和阴影。 */
    static final class BubbleView extends View {
        private final Paint mShadow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mHighlight = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mRing = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mText = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mArcRect = new RectF();
        private float mCx, mCy, mR;
        private float mD;
        private float mTextY;
        private LinearGradient mFillShader;
        private RadialGradient mHighlightShader;
        private RadialGradient mShadowShader;

        BubbleView(Context c) {
            super(c);
            mD = c.getResources().getDisplayMetrics().density;
            mText.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            mText.setTextAlign(Paint.Align.CENTER);
            mText.setTextSize(14f * c.getResources().getDisplayMetrics().scaledDensity);
            mRing.setStyle(Paint.Style.STROKE);
            mRing.setStrokeCap(Paint.Cap.ROUND);
            setContentDescription("AI 助手");
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            mCx = w / 2f;
            mCy = h / 2f;
            mR = Math.min(w, h) / 2f - 3.5f * mD;
            mFillShader = new LinearGradient(mCx - mR, mCy - mR, mCx + mR, mCy + mR,
                    new int[]{0xFF9DB2FF, 0xFF6C8CFF, 0xFF8B7CFF, 0xFF6658F5},
                    new float[]{0f, 0.34f, 0.72f, 1f}, Shader.TileMode.CLAMP);
            mHighlightShader = new RadialGradient(mCx - mR * 0.35f, mCy - mR * 0.52f, mR * 1.18f,
                    new int[]{0x66FFFFFF, 0x20FFFFFF, 0x00FFFFFF},
                    new float[]{0f, 0.42f, 1f}, Shader.TileMode.CLAMP);
            mShadowShader = new RadialGradient(mCx, mCy + 0.5f * mD, mR + 3f * mD,
                    new int[]{0x66000000, 0x30000000, 0x00000000},
                    new float[]{0.72f, 0.88f, 1f}, Shader.TileMode.CLAMP);
            Paint.FontMetrics fm = mText.getFontMetrics();
            mTextY = mCy - (fm.ascent + fm.descent) / 2f + 0.5f * mD;
            mArcRect.set(mCx - mR + 1.1f * mD, mCy - mR + 1.1f * mD,
                    mCx + mR - 1.1f * mD, mCy + mR - 1.1f * mD);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (mR <= 0f) return;
            mShadow.setShader(mShadowShader);
            canvas.drawCircle(mCx, mCy + 0.5f * mD, mR + 3f * mD, mShadow);
            mFill.setShader(mFillShader);
            canvas.drawCircle(mCx, mCy, mR, mFill);
            mHighlight.setShader(mHighlightShader);
            canvas.drawCircle(mCx, mCy, mR, mHighlight);

            mRing.setShader(null);
            mRing.setStrokeWidth(1f * mD);
            mRing.setColor(0x4DFFFFFF);
            canvas.drawCircle(mCx, mCy, mR - 0.5f * mD, mRing);
            mRing.setStrokeWidth(1.4f * mD);
            mRing.setColor(0xAAFFFFFF);
            canvas.drawArc(mArcRect, 205f, 88f, false, mRing);

            mText.setColor(0x660A1024);
            canvas.drawText("AI", mCx, mTextY + 1f * mD, mText);
            mText.setColor(Color.WHITE);
            canvas.drawText("AI", mCx, mTextY, mText);
        }
    }

    static final class BubbleTouch implements View.OnTouchListener, Runnable {
        private static final long LONG_PRESS_MS = 5000L;
        private final AgentOverlayService mS;
        private float mDownX, mDownY;
        private int mStartX, mStartY;
        private boolean mDragged;
        private boolean mLongPressed;

        BubbleTouch(AgentOverlayService s) {
            mS = s;
        }

        @Override
        public void run() {
            if (mDragged || mLongPressed) return;
            mLongPressed = true;
            mS.removePanel();
            android.widget.Toast.makeText(mS, "已关闭浮窗", android.widget.Toast.LENGTH_SHORT).show();
            mS.stopSelf();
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
                    mLongPressed = false;
                    mS.mMain.removeCallbacks(this);
                    mS.mMain.postDelayed(this, LONG_PRESS_MS);
                    v.animate().cancel();
                    v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    int dx = (int) (e.getRawX() - mDownX);
                    int dy = (int) (e.getRawY() - mDownY);
                    if (Math.abs(dx) > 8 || Math.abs(dy) > 8) {
                        mDragged = true;
                        mS.mMain.removeCallbacks(this);
                    }
                    lp.x = mStartX + dx;
                    lp.y = mStartY + dy;
                    mS.mWm.updateViewLayout(mS.mBubble, lp);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    mS.mMain.removeCallbacks(this);
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
                    if (!mDragged && !mLongPressed) mS.showQuickMenu();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    mS.mMain.removeCallbacks(this);
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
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

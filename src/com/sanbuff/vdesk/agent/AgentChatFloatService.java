package com.sanbuff.vdesk.agent;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.VDeskApp;
import com.sanbuff.vdesk.ui.FloatFilePickActivity;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * AI 对话悬浮窗：承载与 AgentChatActivity 相同的聊天页（同一份 assets/agent/index.html
 * 与 AgentChatCore），以 TYPE_APPLICATION_OVERLAY 显示在目标应用上层。
 * 窗口保持可聚焦（输入法可用），目标应用窗口不会夺走焦点；可拖动顶部栏移动、右下角缩放。
 * 现有「AI 浮窗」（AgentOverlayService 快捷气泡）是独立模式，不受影响。
 */
public class AgentChatFloatService extends Service implements AgentChatCore.Host {
    private static final String TAG = "AgentChatFloat";
    private static final String CHANNEL = "vdesk_agent_chat_float";
    private static final int NOTI_ID = 0x4149;

    public static volatile boolean RUNNING = false;

    private static volatile ValueCallback<Uri[]> sFileCallback;
    private static volatile Intent sChooserIntent;

    private WindowManager mWm;
    private WindowManager.LayoutParams mLp;
    private FrameLayout mRoot;
    private LinearLayout mContainer;
    private WebView mWeb;
    private TextView mFullBtn;
    private View mResize;
    private boolean mFullscreen = false;
    private int mPrevX, mPrevY, mPrevW, mPrevH;
    private AgentChatCore mCore;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private int mScreenW;
    private int mScreenH;

    @Override
    public Context ctx() {
        return this;
    }

    @Override
    public void ui(Runnable r) {
        mMain.post(r);
    }

    @Override
    public void evalJs(String js) {
        if (mWeb != null) {
            try { mWeb.evaluateJavascript(js, null); } catch (Throwable ignored) { }
        }
    }

    @Override
    public void openComponent(Class<?> cls) {
        try {
            Intent it = new Intent(this, cls);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable ignored) { }
    }

    @Override
    public boolean floating() {
        return true;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        VDeskApp.ensureAgent();
        startForeground(NOTI_ID, buildNotification());
        mWm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (mWm == null || !Settings.canDrawOverlays(this)) {
            Log.e(TAG, "没有 SYSTEM_ALERT_WINDOW，悬浮窗不创建");
            stopSelf();
            return;
        }
        boolean dbg = (getApplicationInfo().flags
                & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        if (dbg) {
            try { WebView.setWebContentsDebuggingEnabled(true); } catch (Throwable ignored) { }
        }
        mCore = new AgentChatCore(this);
        showFloat();
        RUNNING = true;
        try { new Thread(mCore::pruneOldFiles, "agent-chat-prune").start(); } catch (Throwable ignored) { }
        Log.i(TAG, "float chat started");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        RUNNING = false;
        sFileCallback = null;
        sChooserIntent = null;
        if (mCore != null) mCore.onDestroy();
        if (mWeb != null) {
            try {
                mWeb.removeJavascriptInterface("VDeskAgent");
                mWeb.destroy();
            } catch (Throwable ignored) { }
            mWeb = null;
        }
        if (mRoot != null && mWm != null) {
            try { mWm.removeView(mRoot); } catch (Throwable ignored) { }
        }
        mRoot = null;
        mContainer = null;
        Log.i(TAG, "float chat stopped");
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
                    CHANNEL, "AI 对话浮窗", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setContentTitle("AI 对话浮窗运行中")
                .setContentText("悬浮在应用上层；点右上角 × 关闭")
                .setSmallIcon(android.R.drawable.ic_menu_edit)
                .setOngoing(true)
                .build();
    }

    private WebView createChatWebView() {
        WebView w = new WebView(this);
        w.setBackgroundColor(0xFF0E1117);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setTextZoom(100);
        w.setFocusable(true);
        w.setFocusableInTouchMode(true);
        w.setWebViewClient(new FloatChatClient(this));
        w.setWebChromeClient(new FloatFileChooserClient(this));
        w.addJavascriptInterface(new AgentChatCore.Bridge(mCore), "VDeskAgent");
        return w;
    }

    private void showFloat() {
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        try { mWm.getDefaultDisplay().getRealMetrics(dm); } catch (Throwable ignored) { }
        mScreenW = dm.widthPixels > 0 ? dm.widthPixels : getResources().getDisplayMetrics().widthPixels;
        mScreenH = dm.heightPixels > 0 ? dm.heightPixels : getResources().getDisplayMetrics().heightPixels;
        int w = Math.min(dp(320), mScreenW - dp(24));
        int h = Math.min(dp(580), (int) (mScreenH * 0.70));
        int compactX = Math.max(0, mScreenW - w - dp(8));
        int compactY = Math.min(dp(84), Math.max(0, mScreenH - h - dp(8)));
        int fullH = Math.max(dp(320), mScreenH - statusBarHeight());
        mPrevX = compactX;
        mPrevY = compactY;
        mPrevW = w;
        mPrevH = h;
        mFullscreen = true;

        mRoot = new FrameLayout(this);
        mContainer = new LinearLayout(this);
        mContainer.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(0xFF0E1117);
        bg.setStroke(dp(1), 0x336A7385);
        mContainer.setBackground(bg);
        mContainer.setClipToOutline(true);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xFF161B24);
        bar.setPadding(dp(12), 0, dp(4), 0);

        TextView title = new TextView(this);
        title.setText("AI 对话");
        title.setTextSize(12);
        title.setTextColor(0xFFB8C0CC);
        bar.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mFullBtn = new TextView(this);
        mFullBtn.setText("还原");
        mFullBtn.setTextSize(12);
        mFullBtn.setTextColor(0xFFB8C0CC);
        mFullBtn.setPadding(dp(10), dp(4), dp(10), dp(4));
        mFullBtn.setOnClickListener(new FullClick(this));
        bar.addView(mFullBtn);

        TextView close = new TextView(this);
        close.setText("×");
        close.setTextSize(20);
        close.setTextColor(0xFFB8C0CC);
        close.setPadding(dp(10), dp(2), dp(10), dp(4));
        close.setOnClickListener(new CloseClick(this));
        bar.addView(close);
        bar.setOnTouchListener(new DragTouch(this));
        mContainer.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(34)));

        mWeb = createChatWebView();
        mContainer.addView(mWeb, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        mRoot.addView(mContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView resize = new TextView(this);
        resize.setText("◢");
        resize.setTextSize(13);
        resize.setTextColor(0x99B8C0CC);
        resize.setGravity(Gravity.CENTER);
        resize.setOnTouchListener(new ResizeTouch(this));
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(dp(28), dp(28));
        rlp.gravity = Gravity.BOTTOM | Gravity.END;
        mRoot.addView(resize, rlp);
        mResize = resize;
        mResize.setVisibility(View.GONE);

        mLp = new WindowManager.LayoutParams(mScreenW, fullH,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        mLp.gravity = Gravity.TOP | Gravity.START;
        mLp.x = 0;
        mLp.y = 0;
        mLp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN;
        mLp.setTitle("AI 对话浮窗");
        try {
            mWm.addView(mRoot, mLp);
        } catch (Throwable t) {
            Log.e(TAG, "addView 失败: " + t);
            stopSelf();
            return;
        }
        mWeb.loadUrl(AgentChatCore.HOME);
        mMain.postDelayed(() -> {
            try {
                if (mWeb != null) mWeb.requestFocus();
            } catch (Throwable ignored) { }
        }, 200);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private int statusBarHeight() {
        try {
            int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) return getResources().getDimensionPixelSize(id);
        } catch (Throwable ignored) { }
        return 0;
    }

    void toggleFullscreen() {
        if (mLp == null || mRoot == null || mWm == null) return;
        if (!mFullscreen) {
            mPrevX = mLp.x;
            mPrevY = mLp.y;
            mPrevW = mLp.width;
            mPrevH = mLp.height;
            int sb = statusBarHeight();
            mLp.x = 0;
            mLp.y = 0;
            mLp.width = mScreenW;
            mLp.height = Math.max(dp(320), mScreenH - sb);
            mFullscreen = true;
            if (mResize != null) mResize.setVisibility(View.GONE);
            if (mFullBtn != null) mFullBtn.setText("还原");
        } else {
            mLp.x = mPrevX;
            mLp.y = mPrevY;
            mLp.width = mPrevW;
            mLp.height = mPrevH;
            mFullscreen = false;
            if (mResize != null) mResize.setVisibility(View.VISIBLE);
            if (mFullBtn != null) mFullBtn.setText("全屏");
        }
        try { mWm.updateViewLayout(mRoot, mLp); } catch (Throwable ignored) { }
    }

    void onRendererGone() {
        Log.w(TAG, "float WebView renderer gone, recreating page");
        if (mCore != null) {
            try { new Thread(mCore::cancelRunningAsync, "agent-chat-render-gone").start(); } catch (Throwable ignored) { }
        }
        WebView old = mWeb;
        mWeb = null;
        if (old != null) {
            try { old.removeJavascriptInterface("VDeskAgent"); } catch (Throwable ignored) { }
            try { mContainer.removeView(old); } catch (Throwable ignored) { }
            try { old.destroy(); } catch (Throwable ignored) { }
        }
        if (mContainer == null) return;
        WebView w = createChatWebView();
        mWeb = w;
        mContainer.addView(w, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        w.loadUrl(AgentChatCore.HOME);
        try {
            android.widget.Toast.makeText(this, "页面已恢复",
                    android.widget.Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) { }
    }

    boolean handleFileChooser(ValueCallback<Uri[]> callback, WebChromeClient.FileChooserParams params) {
        if (sFileCallback != null) {
            try { sFileCallback.onReceiveValue(null); } catch (Throwable ignored) { }
            sFileCallback = null;
        }
        sFileCallback = callback;
        try {
            Intent intent = params == null ? null : params.createIntent();
            if (intent == null) {
                intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
            }
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            sChooserIntent = intent;
            Intent pick = new Intent(this, FloatFilePickActivity.class);
            pick.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            startActivity(pick);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "file chooser: " + t);
            sFileCallback = null;
            sChooserIntent = null;
            try { callback.onReceiveValue(null); } catch (Throwable ignored) { }
            return false;
        }
    }

    public static Intent takeChooserIntent() {
        Intent it = sChooserIntent;
        sChooserIntent = null;
        return it;
    }

    public static void deliverFileResult(Uri[] results) {
        ValueCallback<Uri[]> cb = sFileCallback;
        sFileCallback = null;
        sChooserIntent = null;
        if (cb != null) {
            try { cb.onReceiveValue(results); } catch (Throwable ignored) { }
        }
    }

    public static void cancelFilePick() {
        ValueCallback<Uri[]> cb = sFileCallback;
        sFileCallback = null;
        sChooserIntent = null;
        if (cb != null) {
            try { cb.onReceiveValue(null); } catch (Throwable ignored) { }
        }
    }

    private static final class FullClick implements View.OnClickListener {
        private final AgentChatFloatService mS;

        FullClick(AgentChatFloatService s) { mS = s; }

        @Override public void onClick(View v) {
            mS.toggleFullscreen();
        }
    }

    private static final class CloseClick implements View.OnClickListener {
        private final AgentChatFloatService mS;

        CloseClick(AgentChatFloatService s) { mS = s; }

        @Override public void onClick(View v) {
            try { mS.stopSelf(); } catch (Throwable ignored) { }
        }
    }

    private static final class DragTouch implements View.OnTouchListener {
        private final AgentChatFloatService mS;
        private float mDownX, mDownY;
        private int mStartX, mStartY;

        DragTouch(AgentChatFloatService s) { mS = s; }

        @Override public boolean onTouch(View v, MotionEvent e) {
            if (mS.mFullscreen) return false;
            if (mS.mLp == null || mS.mRoot == null || mS.mWm == null) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mDownX = e.getRawX();
                    mDownY = e.getRawY();
                    mStartX = mS.mLp.x;
                    mStartY = mS.mLp.y;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    int x = mStartX + (int) (e.getRawX() - mDownX);
                    int y = mStartY + (int) (e.getRawY() - mDownY);
                    int maxX = Math.max(0, mS.mScreenW - mS.mLp.width);
                    int maxY = Math.max(0, mS.mScreenH - mS.mLp.height);
                    mS.mLp.x = Math.max(0, Math.min(maxX, x));
                    mS.mLp.y = Math.max(0, Math.min(maxY, y));
                    try { mS.mWm.updateViewLayout(mS.mRoot, mS.mLp); } catch (Throwable ignored) { }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    return true;
            }
            return false;
        }
    }

    private static final class ResizeTouch implements View.OnTouchListener {
        private final AgentChatFloatService mS;
        private float mDownX, mDownY;
        private int mStartW, mStartH;

        ResizeTouch(AgentChatFloatService s) { mS = s; }

        @Override public boolean onTouch(View v, MotionEvent e) {
            if (mS.mLp == null || mS.mRoot == null || mS.mWm == null) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mDownX = e.getRawX();
                    mDownY = e.getRawY();
                    mStartW = mS.mLp.width;
                    mStartH = mS.mLp.height;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    int minW = mS.dp(260);
                    int minH = mS.dp(320);
                    int w = mStartW + (int) (e.getRawX() - mDownX);
                    int h = mStartH + (int) (e.getRawY() - mDownY);
                    w = Math.max(minW, Math.min(mS.mScreenW - mS.mLp.x, w));
                    h = Math.max(minH, Math.min(mS.mScreenH - mS.mLp.y, h));
                    mS.mLp.width = w;
                    mS.mLp.height = h;
                    try { mS.mWm.updateViewLayout(mS.mRoot, mS.mLp); } catch (Throwable ignored) { }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    return true;
            }
            return false;
        }
    }

    private static final class FloatChatClient extends WebViewClient {
        private final AgentChatFloatService mS;

        FloatChatClient(AgentChatFloatService s) { mS = s; }

        @Override
        public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
            Log.w(TAG, "render process gone, didCrash=" + (detail != null && detail.didCrash()));
            mS.onRendererGone();
            return true;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                try {
                    Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    mS.startActivity(it);
                } catch (Throwable ignored) {
                }
                return true;
            }
            return url != null && !url.startsWith(AgentChatCore.HOME);
        }
    }

    private static final class FloatFileChooserClient extends WebChromeClient {
        private final AgentChatFloatService mS;

        FloatFileChooserClient(AgentChatFloatService s) { mS = s; }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                         FileChooserParams params) {
            return mS.handleFileChooser(callback, params);
        }
    }
}

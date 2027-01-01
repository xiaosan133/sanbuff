package com.sanbuff.vdesk.rental;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.WorkbenchMode;
import com.sanbuff.vdesk.agent.AgentOverlayService;
import com.sanbuff.vdesk.cloud.DebugSessionStore;
import com.sanbuff.vdesk.rtc.PcWorkbenchService;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.sanbuff.vdesk.diagnostic.DiagMqtt;
import com.sanbuff.vdesk.diagnostic.RemoteDiag;

import org.json.JSONObject;

/**
 * 满屏守护浮窗：PC 工作台、远程调试授权、设备出租三种模式共用。
 *
 * 全屏透明窗口吞掉所有触摸，避免手机被误触打断远程操作；顶部横向信息条
 * 显示各模式的提示与停止小图标。出租模式另负责空闲/熄屏心跳上报。
 */
public class RentalOverlayService extends Service {
    private static final String TAG = "ModeOverlay";
    private static final String CHANNEL = "vdesk_guard";
    private static final int NOTI_ID = 0x5245;
    public static volatile boolean RUNNING = false;

    public static final int MODE_PC = 1;
    public static final int MODE_DEBUG = 2;
    public static final int MODE_RENTAL = 4;

    private WindowManager mWm;
    private View mRoot;
    private LinearLayout mBanner;
    private WindowManager.LayoutParams mLp;
    private boolean mAttached;
    private int mModeMask = -1;
    private TextView mPcText;
    private TextView mDebugText;
    private TextView mRentalText;
    private final Handler mH = new Handler(Looper.getMainLooper());
    private long mLastPublish;
    private volatile long mLastLeasePoll;
    private volatile boolean mLeasePolling;
    private volatile boolean mScreenOn = true;
    private BroadcastReceiver mReceiver;

    /** 按当前模式同步浮窗：有任一模式则拉起，全部结束则停止。 */
    public static void sync(Context c) {
        if (c == null) return;
        Intent i = new Intent(c, RentalOverlayService.class);
        try {
            if (hasAnyMode(c)) {
                if (!RUNNING) {
                    if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
                    else c.startService(i);
                }
            } else if (RUNNING) {
                c.stopService(i);
            }
        } catch (Throwable t) {
            Log.w(TAG, "sync: " + t);
        }
    }

    private static boolean hasAnyMode(Context c) {
        return activeMask(c) != 0;
    }

    public static int activeMask(Context c) {
        int m = 0;
        if (WorkbenchMode.isPc()) m |= MODE_PC;
        if (DebugSessionStore.active(c)) m |= MODE_DEBUG;
        if (RentalStore.active(c)) m |= MODE_RENTAL;
        return m;
    }

    public static String activeLabel(Context c) {
        int m = activeMask(c);
        if ((m & MODE_PC) != 0) return "PC 工作台";
        if ((m & MODE_DEBUG) != 0) return "远程调试";
        if ((m & MODE_RENTAL) != 0) return "出租模式";
        return "";
    }

    /** 三种守护模式互斥：进入 keep 前停掉其它模式与 AI 浮窗。 */
    public static void stopOtherModes(Context c, int keep) {
        if (c == null) return;
        if (keep != MODE_PC && (PcWorkbenchService.isRunning() || WorkbenchMode.isPc())) {
            WorkbenchMode.enterPhone(c);
        }
        if (keep != MODE_DEBUG && DebugSessionStore.active(c)) {
            DebugSessionStore.revoke(c);
            RemoteDiag.forceReconnect();
        }
        if (keep != MODE_RENTAL && RentalStore.active(c)) {
            try {
                JSONObject o = new JSONObject();
                o.put("action", "stop");
                o.put("profile", RentalStore.profile(c));
                DiagMqtt.publishRental(o);
            } catch (Throwable ignored) {
            }
            RentalStore.clear(c);
        }
        if (AgentOverlayService.RUNNING) {
            try {
                c.stopService(new Intent(c, AgentOverlayService.class));
            } catch (Throwable ignored) {
            }
        }
    }

    private int currentMask() {
        return activeMask(this);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        startForeground(NOTI_ID, buildNotification());
        if (currentMask() == 0) {
            stopSelf();
            return;
        }
        mWm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (mWm == null || !Settings.canDrawOverlays(this)) {
            Log.e(TAG, "没有悬浮窗权限，无法显示守护浮窗");
            stopSelf();
            return;
        }
        mReceiver = new ScreenReceiver(this);
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_USER_PRESENT);
        try {
            registerReceiver(mReceiver, f);
        } catch (Throwable ignored) {
        }
        showRoot();
        RUNNING = true;
        publishList();
        pollLease();
        mH.post(this::tick);
        Log.i(TAG, "guard overlay started mask=" + mModeMask);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        RUNNING = false;
        mH.removeCallbacksAndMessages(null);
        if (mReceiver != null) {
            try {
                unregisterReceiver(mReceiver);
            } catch (Throwable ignored) {
            }
            mReceiver = null;
        }
        try {
            if (mRoot != null && mAttached) mWm.removeView(mRoot);
        } catch (Throwable ignored) {
        }
        mAttached = false;
        mRoot = null;
        mBanner = null;
        Log.i(TAG, "guard overlay stopped");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void showRoot() {
        /* 满屏透明窗口：吞掉所有触摸（下面的虚拟应用/其它 app 无法操作），
         * 只有顶部横向信息条可见。 */
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.TRANSPARENT);
        root.setOnTouchListener((v, e) -> true);

        mBanner = new LinearLayout(this);
        mBanner.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#E6101216"));
        mBanner.setBackground(bg);
        mBanner.setPadding(0, dp(2), 0, dp(2));

        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.gravity = Gravity.TOP;
        root.addView(mBanner, bp);

        mLp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        mRoot = root;
        addRoot();
        rebuildRows(currentMask());
    }

    private void addRoot() {
        if (mWm == null || mRoot == null || mAttached) return;
        try {
            mWm.addView(mRoot, mLp);
            mAttached = true;
        } catch (Throwable t) {
            Log.e(TAG, "addView: " + t);
        }
    }

    private void rebuildRows(int mask) {
        if (mBanner == null) return;
        mModeMask = mask;
        mBanner.removeAllViews();
        mPcText = null;
        mDebugText = null;
        mRentalText = null;
        if ((mask & MODE_PC) != 0) {
            mPcText = addRow("PC 工作台运行中", new StopClick(this, MODE_PC));
        }
        if ((mask & MODE_DEBUG) != 0) {
            mDebugText = addRow("远程调试授权中", new StopClick(this, MODE_DEBUG));
        }
        if ((mask & MODE_RENTAL) != 0) {
            mRentalText = addRow("出租中", new StopClick(this, MODE_RENTAL));
        }
        updateTexts();
    }

    private TextView addRow(String text, View.OnClickListener stop) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(6), dp(10), dp(6));

        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(12);
        tv.setSingleLine(true);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(tv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageButton stopBtn = new ImageButton(this);
        stopBtn.setImageResource(R.drawable.ic_stop);
        stopBtn.setBackground(null);
        stopBtn.setContentDescription("停止");
        stopBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
        stopBtn.setOnClickListener(stop);
        row.addView(stopBtn, new LinearLayout.LayoutParams(dp(28), dp(28)));

        mBanner.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return tv;
    }

    private void tick() {
        if (DebugSessionStore.expired(this)) {
            DebugSessionStore.revoke(this);
            RemoteDiag.forceReconnect();
            refreshNow();
            if (!hasAnyMode(this)) return;
        }
        if (!hasAnyMode(this)) {
            stopSelf();
            return;
        }
        long now = System.currentTimeMillis();
        if (RentalStore.active(this) && RentalStore.endAt(this) <= now) {
            stopRental();
            if (currentMask() == 0) return;
        }
        int mask = currentMask();
        if (mask != mModeMask) rebuildRows(mask);
        else updateTexts();
        if (RentalStore.active(this)) {
            if (now - mLastPublish > 300000L) publishList();
            /* 每分钟向云端核对实际租约，回填“已出租”起始时间。 */
            if (now - mLastLeasePoll > 60000L) pollLease();
        }
        mH.postDelayed(this::tick, 1000);
    }

    private void updateTexts() {
        if (mPcText != null) {
            mPcText.setText("PC 工作台运行中 · 手机已锁定，PC 端操作");
        }
        if (mDebugText != null) {
            if (DebugSessionStore.expiresAt(this) <= 0) {
                mDebugText.setText("远程调试授权中 · 不限时（点停止结束）");
            } else {
                long left = DebugSessionStore.remainingSec(this);
                mDebugText.setText("远程调试授权中 · 剩 " + fmtClock(left));
            }
        }
        if (mRentalText != null) {
            long now = System.currentTimeMillis();
            long left = Math.max(0, RentalStore.endAt(this) - now);
            boolean renting = RentalStore.renting(this);
            long totalMin = RentalStore.rentedBaseMin(this);
            if (renting) {
                long from = Math.max(RentalStore.leaseStart(this),
                        RentalStore.startAt(this));
                long secs = Math.max(0, now - from) / 1000;
                totalMin += (secs + 59) / 60;   /* 与计费口径一致：不足一分钟按一分钟 */
            }
            mRentalText.setText("出租 " + RentalStore.profile(this)
                    + " · " + (renting ? "租赁中" : "空闲")
                    + " · 已出租 " + totalMin + " 分钟"
                    + " · 剩余 " + fmtClock(left / 1000));
        }
    }

    /** 后台轮询云端租约状态；MQTT 不可用时保持上次结果。 */
    private void pollLease() {
        if (!RentalStore.active(this) || mLeasePolling) return;
        mLeasePolling = true;
        mLastLeasePoll = System.currentTimeMillis();
        Thread t = new Thread(new LeasePoll(this, RentalStore.profile(this)),
                "rental-lease");
        t.setDaemon(true);
        t.start();
    }

    void applyLease(boolean renting, String id, long startMs, long endMs,
                    String grantee, long baseMin) {
        RentalStore.setLease(this, renting, id, startMs, endMs, grantee,
                baseMin);
        refreshNow();
    }

    private void publishList() {
        mLastPublish = System.currentTimeMillis();
        if (!RentalStore.active(this)) return;
        try {
            JSONObject o = new JSONObject();
            o.put("action", "list");
            o.put("profile", RentalStore.profile(this));
            o.put("note", RentalStore.note(this));
            o.put("end_at", RentalStore.endAt(this) / 1000L);
            long mins = (RentalStore.endAt(this) - RentalStore.startAt(this)) / 60000L;
            o.put("duration_min", mins);
            o.put("price_per_min", RentalStore.pricePerMin(this));
            o.put("model", android.os.Build.MODEL);
            o.put("brand", android.os.Build.BRAND);
            o.put("android", android.os.Build.VERSION.RELEASE);
            o.put("sdk", android.os.Build.VERSION.SDK_INT);
            o.put("available", mScreenOn);
            o.put("state", mScreenOn ? "available" : "screen_off");
            DiagMqtt.publishRental(o);
        } catch (Throwable ignored) {
        }
    }

    void stopMode(int mode) {
        if (mode == MODE_RENTAL) {
            stopRental();
        } else if (mode == MODE_DEBUG) {
            DebugSessionStore.revoke(this);
            RemoteDiag.forceReconnect();
            refreshNow();
        } else if (mode == MODE_PC) {
            WorkbenchMode.enterPhone(this);
            refreshNow();
        }
    }

    /** 结束出租：通知云端下架并清本地状态；有其它模式时浮窗继续。 */
    public static void cancelRental(Context c) {
        if (c == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("action", "stop");
            o.put("profile", RentalStore.profile(c));
            DiagMqtt.publishRental(o);
        } catch (Throwable ignored) {
        }
        RentalStore.clear(c);
        sync(c);
    }

    private void stopRental() {
        cancelRental(this);
        refreshNow();
    }

    private void refreshNow() {
        int mask = currentMask();
        if (mask == 0) {
            stopSelf();
            return;
        }
        if (mask != mModeMask) rebuildRows(mask);
        else updateTexts();
    }

    private int dp(int v) {
        float d = getResources().getDisplayMetrics().density;
        return (int) (v * d + 0.5f);
    }

    /** 查询云端该设备当前活跃租约（owner=本设备账号）。 */
    private static final class LeasePoll implements Runnable {
        private final RentalOverlayService mS;
        private final String mProfile;

        LeasePoll(RentalOverlayService s, String profile) {
            mS = s;
            mProfile = profile;
        }

        @Override
        public void run() {
            try {
                JSONObject req = new JSONObject();
                req.put("profile", mProfile);
                req.put("since_ms", RentalStore.startAt(mS));
                JSONObject rep = DiagMqtt.callCloud("rental.status", req, 6000);
                if (!rep.optBoolean("ok", false)) {
                    Log.w(TAG, "lease poll failed: " + rep.optString("error"));
                    return;
                }
                JSONObject res = rep.optJSONObject("result");
                if (res == null) return;
                mS.mH.post(new ApplyLease(mS,
                        res.optBoolean("renting", false),
                        res.optString("lease_id", ""),
                        res.optLong("lease_start_ms", 0),
                        res.optLong("lease_end_ms", 0),
                        res.optString("grantee", ""),
                        res.optLong("rented_base_min", 0)));
            } catch (Throwable t) {
                Log.w(TAG, "lease poll: " + t);
            } finally {
                mS.mLeasePolling = false;
            }
        }
    }

    private static final class ApplyLease implements Runnable {
        private final RentalOverlayService mS;
        private final boolean mRenting;
        private final String mId;
        private final long mStart;
        private final long mEnd;
        private final String mGrantee;
        private final long mBase;

        ApplyLease(RentalOverlayService s, boolean renting, String id,
                   long start, long end, String grantee, long base) {
            mS = s;
            mRenting = renting;
            mId = id;
            mStart = start;
            mEnd = end;
            mGrantee = grantee;
            mBase = base;
        }

        @Override
        public void run() {
            mS.applyLease(mRenting, mId, mStart, mEnd, mGrantee, mBase);
        }
    }

    /** d8 对匿名 BroadcastReceiver 不稳，用静态嵌套类。 */
    private static final class ScreenReceiver extends BroadcastReceiver {
        private final RentalOverlayService mS;

        ScreenReceiver(RentalOverlayService s) {
            mS = s;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            String a = intent == null ? "" : intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                mS.mScreenOn = false;
                /* 熄屏（退出调试页）即中断远程调试连接。 */
                if (DebugSessionStore.active(context)) {
                    DebugSessionStore.revoke(context);
                    RemoteDiag.forceReconnect();
                }
                mS.publishList();
                mS.refreshNow();
            } else if (Intent.ACTION_SCREEN_ON.equals(a)
                    || Intent.ACTION_USER_PRESENT.equals(a)) {
                mS.mScreenOn = true;
                mS.publishList();
            }
        }
    }

    private static final class StopClick implements View.OnClickListener {
        private final RentalOverlayService mS;
        private final int mMode;

        StopClick(RentalOverlayService s, int mode) {
            mS = s;
            mMode = mode;
        }

        @Override
        public void onClick(View v) {
            mS.stopMode(mMode);
        }
    }

    /** 秒数 → HH:MM:SS；不足一小时显示 MM:SS。 */
    private static String fmtClock(long sec) {
        long s = Math.max(0, sec);
        if (s >= 3600) {
            return String.format(java.util.Locale.US, "%02d:%02d:%02d",
                    s / 3600, (s % 3600) / 60, s % 60);
        }
        return String.format(java.util.Locale.US, "%02d:%02d", s / 60, s % 60);
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager)
                getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "守护浮窗", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setContentTitle("守护模式运行中")
                .setContentText("顶部信息条可停止")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setOngoing(true)
                .build();
    }
}

package com.sanbuff.vdesk.rtc;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.VDeskApp;
import com.sanbuff.vdesk.WorkbenchMode;
import com.sanbuff.vdesk.agent.RouterTaskBackend;
import com.sanbuff.vdesk.agent.VdeskAgentSecurity;
import com.sanbuff.vdesk.app.AppInventory;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.FileHttpServer;
import com.sanbuff.vdesk.cloud.HeartbeatService;
import com.sanbuff.vdesk.cloud.PairClient;
import com.sanbuff.vdesk.cloud.PcPairStore;
import com.sanbuff.vdesk.media.ProjectionCapturer;
import com.sanbuff.vdesk.media.ProjectionHolder;
import com.sanbuff.vdesk.media.ScreenEncoder;
import com.sanbuff.vdesk.rental.RentalOverlayService;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.Display;

import com.sanbuff.sdk.ai.agent.AgentAuth;
import com.sanbuff.sdk.ai.agent.AgentRuntime;
import com.sanbuff.sdk.ai.agent.TaskRuntime;
import com.sanbuff.sdk.ai.agent.WorkbenchBus;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;

/**
 * PC 工作台：MediaProjection 镜像 display 0 → H.264 → 局域网 WebSocket。
 *
 * 互斥：start 前 WorkbenchMode.enterPc()（会释放手机嵌入的投影）；
 * 停止即释放投影/编码器/服务器并把模式切回 PHONE。
 */
public class PcWorkbenchService extends Service {
    private static final String TAG = "PcWorkbench";
    private static final String CH = "vdesk_pc";
    private static final int NID = 0x5043;
    private static final int BASE_PORT = 8766;

    private static volatile MediaProjection sProjection;
    static volatile android.content.Intent sProjectionData;
    private static volatile PcWorkbenchService sInstance;

    private MediaProjection mProj;
    private MediaProjection.Callback mProjCb;
    private VirtualDisplay mVd;
    private ScreenEncoder mEncoder;
    private PcWsServer mServer;
    private int mW, mH, mDpi;

    private WebRtcPublisher mRtc;
    private WsSignalClient mSignal;
    private RtcLink mLink;
    private boolean mRtcStarted;
    private final Handler mMain = new Handler(Looper.getMainLooper());

    /** Activity 拿到授权后调用。 */
    public static void start(Context ctx, MediaProjection p) {
        sProjection = p;
        Intent i = new Intent(ctx, PcWorkbenchService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void stop(Context ctx) {
        if (ctx != null) {
            try { ctx.stopService(new Intent(ctx, PcWorkbenchService.class)); } catch (Throwable ignored) { }
        }
        if (sInstance == null) {
            /* 共享授权由 ProjectionHolder 持有，不在这里 stop。 */
            sProjection = null;
        }
    }

    public static boolean isRunning() {
        return sInstance != null;
    }

    /** 控制消息优先走 DataChannel，失败回退信令。 */
    private boolean sendCtl(String text) {
        WebRtcPublisher r = mRtc;
        if (r != null && r.sendCtl(text)) return true;
        WsSignalClient s = mSignal;
        if (s != null) {
            s.send(text);
            return true;
        }
        return false;
    }

    /** 目标切换/任务开始时让视频补几帧（一次性）。 */
    public static void kickVideo() {
        PcWorkbenchService s = sInstance;
        if (s != null && s.mRtc != null) s.mRtc.kick();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        startAsForeground("PC 镜像启动中…");
    }

    private void startAsForeground(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                    CH, "PC 工作台", NotificationManager.IMPORTANCE_LOW));
        }
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        Notification n = b.setContentTitle("PC 工作台 · display 0")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NID, n);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (mEncoder != null) return START_NOT_STICKY;
        mProj = sProjection;
        sProjection = null;
        boolean rtcMode = hasRtcConfig(this);
        if (mProj == null && !rtcMode) {
            Log.e(TAG, "没有 MediaProjection（且未配置 WebRTC），停止");
            stopSelf();
            return START_NOT_STICKY;
        }
        WorkbenchMode.enterPc(this);
        VDeskApp.ensureAgent();
        /* 主页面先回到前台，稍后再挂满屏浮窗（避免浮窗盖在过渡页上）。 */
        mMain.postDelayed(new OverlaySync(this), 500);
        if (mProj != null) {
            try {
                mProjCb = new ProjCallback(this);
                mProj.registerCallback(mProjCb, mMain);
            } catch (Throwable ignored) {
            }
        }
        if (!startCapture()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_NOT_STICKY;
    }

    private boolean startCapture() {
        Point size = new Point();
        try {
            DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
            d.getRealSize(size);
        } catch (Throwable t) {
            Log.w(TAG, "取屏幕尺寸失败: " + t);
        }
        int w = size.x > 0 ? size.x : 1080;
        int h = size.y > 0 ? size.y : 1920;
        /* 宽压到 540（16 对齐取 544），保留比例：视频用于感知状态，省采集/编码/带宽；
         * 硬件编码器对非常规尺寸会报 0xfffffc0e，故不对齐到非 16 倍数。 */
        final int maxW = 544;
        if (w > maxW) {
            h = (int) Math.round(h * (double) maxW / w);
            w = maxW;
        }
        w &= ~15;
        h &= ~15;
        if (w <= 0) w = 544;
        if (h <= 0) h = 960;
        int dpi = getResources().getDisplayMetrics().densityDpi;
        mW = w;
        mH = h;
        mDpi = dpi;
        Log.i(TAG, "capture " + w + "x" + h);

        /* WebRTC 模式：视频由 WebRTC 采集发布（ProjectionCapturer 复用共享投影），
         * 这里不建本地 H.264/WS 视频链路，只保留控制服务器。 */
        if (mProj != null && !hasRtcConfig(this)) {
            mEncoder = new ScreenEncoder();
            String r = mEncoder.start(w, h, 30, 4_000_000, new EncSink(this));
            if (!"ok".equals(r)) {
                Log.e(TAG, r);
                return false;
            }
            try {
                mVd = mProj.createVirtualDisplay("vdesk-pc", w, h, dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        mEncoder.inputSurface(), null, null);
                Log.i(TAG, "vd displayId=" + (mVd.getDisplay() == null ? -1
                        : mVd.getDisplay().getDisplayId()));
            } catch (Throwable t) {
                Log.e(TAG, "createVirtualDisplay 失败: " + t);
                return false;
            }
        } else {
            Log.i(TAG, "WebRTC-only 模式：局域网控制服务器照常起，视频走 WebRTC");
        }

        final String token = randomToken();
        mServer = new PcWsServer();
        String sr = mServer.start(BASE_PORT, token, new Page(this), new Cmd(this), new Kick(this));
        if (!"ok".equals(sr)) {
            Log.e(TAG, sr);
            return false;
        }
        String url = "http://" + FileHttpServer.localIp() + ":" + mServer.port() + "/?t=" + token;
        Log.i(TAG, "PC 观看地址: " + url + "（" + w + "x" + h + "）");
        startAsForeground("浏览器打开 " + url);
        mServer.broadcastText("{\"type\":\"hello\"}");
        /* 信令是网络操作，不能在主线程连。 */
        Thread t = new Thread(new RtcStarter(this, w, h), "rtc-start");
        t.setDaemon(true);
        t.start();
        return true;
    }

    private static final class RtcStarter implements Runnable {
        private final PcWorkbenchService mS;
        private final int mW, mH;

        RtcStarter(PcWorkbenchService s, int w, int h) {
            mS = s;
            mW = w;
            mH = h;
        }

        @Override
        public void run() {
            mS.maybeStartRtc(mW, mH);
        }
    }

    /** agent_source.json 里有 rtcSignal 才起 WebRTC；局域网 WS 不受影响。 */
    private void maybeStartRtc(int w, int h) {
        if (mRtcStarted) return;
        mRtcStarted = true;
        JSONObject cfg = readSourceConfig();
        if (cfg == null) return;
        String url = cfg.optString("rtcSignal", "").trim();
        if (url.isEmpty()) return;
        final String secret = PcPairStore.secret(this);
        final String room = secret.isEmpty()
                ? cfg.optString("rtcRoom", "vdesk")     /* 旧配置兜底，仅调试 */
                : PcPairStore.deviceId(this);
        java.util.List<WebRtcPublisher.Ice> ice = new java.util.ArrayList<WebRtcPublisher.Ice>();
        org.json.JSONArray arr = cfg.optJSONArray("ice");
        for (int i = 0; arr != null && i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String iu = o.optString("url", "");
            if (!iu.isEmpty()) {
                ice.add(new WebRtcPublisher.Ice(iu,
                        o.optString("user", ""), o.optString("pass", "")));
            }
        }
        /* 优先用云端下发的 TURN 临时凭据；失败再回退 agent_source 静态配置。 */
        try {
            String st = AuthStore.sourceToken(this);
            java.util.List<WebRtcPublisher.Ice> dyn = PairClient.turn(this, st);
            if (!dyn.isEmpty()) ice = dyn;
        } catch (Throwable ignored) {
        }
        mRtc = new WebRtcPublisher();
        mSignal = new WsSignalClient();
        RtcLink link = new RtcLink(this, url, room, secret, w, h, ice);
        mLink = link;
        mRtc.setCtlHandler(new CtlToLink(link));
        Log.i(TAG, "WebRTC 信令连接 " + url + " room=" + room
                + " bound=" + !secret.isEmpty());
        if (!secret.isEmpty()) {
            Thread hb = new Thread(new Heartbeat(this), "pc-heartbeat");
            hb.setDaemon(true);
            hb.start();
        }
        if (!mSignal.connect(url, link)) {
            Log.e(TAG, "WebRTC 信令连接失败");
            mSignal = null;
        }
    }

    public static boolean hasRtcConfig(Context c) {
        JSONObject o = readSourceConfig(c);
        return o != null && !o.optString("rtcSignal", "").trim().isEmpty();
    }

    private JSONObject readSourceConfig() {
        return readSourceConfig(this);
    }

    private static JSONObject readSourceConfig(Context c) {
        try {
            java.io.File f = new java.io.File(c.getFilesDir(), "agent_source.json");
            if (!f.exists()) return null;
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            in.close();
            return new JSONObject(new String(b, 0, n, "UTF-8"));
        } catch (Throwable t) {
            return null;
        }
    }

    private void stopRtc() {
        if (mLink != null) {
            WorkbenchBus.removeListener(mLink);
            mLink = null;
        }
        if (mRtc != null) {
            mRtc.stop();
            mRtc = null;
        }
        if (mSignal != null) {
            mSignal.close();
            mSignal = null;
        }
    }

    private String handleCommand(String text) {
        try {
            JSONObject o = new JSONObject(text);
            String type = o.optString("type", "");
            if ("ping".equals(type)) return "pong";
            if ("agent".equals(type)) {
                String cmd = o.optString("text", "").trim();
                if (cmd.isEmpty()) return "ERR empty";
                Log.i(TAG, "agent: " + cmd);
                return execAsPc(cmd);
            }
            return "ERR unknown type: " + type;
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    /** PC 工作台来源：VIP 或调试会话下可使用业务级 L1（开发级仍只走云端）。 */
    private String execAsPc(String cmd) {
        AgentAuth.set(AgentAuth.PC, "");
        try {
            String deny = VdeskAgentSecurity.check(cmd);
            if (deny != null) return deny;
            return AgentRuntime.exec(cmd);
        } finally {
            AgentAuth.clear();
        }
    }

    private String readAsset(String name) {
        try {
            java.io.InputStream in = getAssets().open(name);
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            in.close();
            return bo.toString("UTF-8");
        } catch (Throwable t) {
            Log.e(TAG, "读 " + name + " 失败: " + t);
            return "<h1>vdesk PC</h1><p>页面资源缺失</p>";
        }
    }

    private static String randomToken() {
        byte[] b = new byte[4];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    /** 向统一心跳服务注册 PC 工作台生产者并周期 ping；退出/异常时失活清理。 */
    private static final class Heartbeat implements Runnable {
        private static final long PING_MS = 10000L;

        private final PcWorkbenchService mS;

        Heartbeat(PcWorkbenchService s) {
            mS = s;
        }

        @Override
        public void run() {
            HeartbeatService hb = HeartbeatService.get(mS);
            try {
                hb.register(HeartbeatService.PC_WORKBENCH, 60000L);
                JSONObject extra = new JSONObject();
                extra.put("apps", AppInventory.installed(mS));
                hb.putExtras(HeartbeatService.PC_WORKBENCH, extra);
                while (mS.mSignal != null || WorkbenchMode.isPc()) {
                    hb.ping(HeartbeatService.PC_WORKBENCH);
                    try {
                        Thread.sleep(PING_MS);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (!WorkbenchMode.isPc()) return;
                }
            } catch (Throwable ignored) {
            } finally {
                hb.unregister(HeartbeatService.PC_WORKBENCH);
            }
        }
    }

    private static final class CtlToLink implements WebRtcPublisher.CtlHandler {
        private final RtcLink mLink;

        CtlToLink(RtcLink l) {
            mLink = l;
        }

        @Override
        public void onCtl(String text) {
            mLink.onText(text);
        }
    }

    private static final class Reconnect implements Runnable {
        private final RtcLink mLink;

        Reconnect(RtcLink l) {
            mLink = l;
        }

        @Override
        public void run() {
            mLink.reconnect();
        }
    }

    /* 同一设备串行执行任务：并行会互相覆盖 TaskRuntime 全局进度。 */
    private static final java.util.ArrayDeque<TaskRun> TASK_Q =
            new java.util.ArrayDeque<TaskRun>();
    private static boolean sTaskPump;

    public static void submitTask(PcWorkbenchService s, String id, String goal, String target,
                                  String context) {
        synchronized (TASK_Q) {
            if (TASK_Q.size() >= 3) {
                sendTaskMsg(s, "task.busy", id, "设备任务队列已满");
                return;
            }
            TASK_Q.add(new TaskRun(s, id, goal, target, context));
            if (!sTaskPump) {
                sTaskPump = true;
                Thread t = new Thread(new TaskPump(), "rtc-task");
                t.setDaemon(true);
                t.start();
            } else {
                sendTaskMsg(s, "task.queued", id, "排队中");
            }
        }
    }

    private static void sendTaskMsg(PcWorkbenchService s, String type, String id, String text) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", type);
            o.put("id", id);
            o.put("text", text);
            s.sendCtl(o.toString());
        } catch (Throwable ignored) {
        }
    }

    private static final class TaskPump implements Runnable {
        @Override
        public void run() {
            while (true) {
                TaskRun t;
                synchronized (TASK_Q) {
                    if (TASK_Q.isEmpty()) {
                        sTaskPump = false;
                        return;
                    }
                    t = TASK_Q.poll();
                }
                try {
                    t.run();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 取消当前任务（PC 发 {type:"cancel"}）：中止 TaskRuntime/模型，并清掉排队任务。 */
    public static void cancelTask(PcWorkbenchService s) {
        try { TaskRuntime.cancel(); } catch (Throwable ignored) { }
        try { com.sanbuff.sdk.ai.agent.AgentLlm.abortAll(); } catch (Throwable ignored) { }
        synchronized (TASK_Q) {
            while (!TASK_Q.isEmpty()) {
                TaskRun q = TASK_Q.poll();
                if (q != null) sendTaskMsg(s, "task.result", q.mId, "已取消");
            }
        }
    }

    /** PC 下发的自然语言任务：本地 TaskRuntime 循环（与 App 内聊天/编辑器一致，RouterTaskBackend）。 */
    private static final class TaskRun implements Runnable {
        private final PcWorkbenchService mS;
        private final String mId;
        private final String mGoal;
        private final String mTarget;
        private final String mContext;

        TaskRun(PcWorkbenchService s, String id, String goal, String target, String context) {
            mS = s;
            mId = id;
            mGoal = goal;
            mTarget = target;
            mContext = context == null ? "" : context.trim();
        }

        private void send(String type, String text) {
            try {
                JSONObject o = new JSONObject();
                o.put("type", type);
                o.put("id", mId);
                o.put("text", text);
                mS.sendCtl(o.toString());
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void run() {
            KickLoop kick = new KickLoop();
            kick.start();
            try {
                runTask();
            } finally {
                kick.stop();
            }
        }

        private void runTask() {
            WorkbenchBus.emit("chat", mGoal);
            send("task.ack", mGoal);
            String fullGoal = mGoal;
            if (!mContext.isEmpty()) {
                String ctx = mContext.length() > 4000 ? mContext.substring(0, 4000) + "…" : mContext;
                fullGoal += "\n\n[最近对话]\n" + ctx;
            }
            String targetKey = "";
            if (!mTarget.isEmpty() && !"auto".equals(mTarget)) {
                /* 指定目标时先拉回前台（PC 镜像的是 display 0） */
                String vt = mTarget.replace('#', ' ');
                WorkbenchBus.emit("status", "▶ 打开目标 " + vt);
                AgentAuth.set(AgentAuth.PC, "");
                String vr;
                try { vr = mS.execAsPc("vopen " + vt); } finally { AgentAuth.clear(); }
                WorkbenchBus.emit("status", vr == null ? "" : vr);
                try { Thread.sleep(800); } catch (InterruptedException ignored) { }
                kickVideo();
                targetKey = resolveTarget(mTarget);
                if (targetKey.isEmpty()) targetKey = mTarget;
            } else {
                targetKey = localTarget();
            }
            final RouterTaskBackend be = new RouterTaskBackend(targetKey);
            TaskRuntime.setProgress((t, x) -> {
                if (t == null) return;
                try {
                    JSONObject d = new JSONObject();
                    if ("stream".equals(t)) {
                        d.put("text", x == null ? "" : x);
                        WorkbenchBus.emit("assistant.live", d);
                    } else if ("reasoning".equals(t)) {
                        d.put("text", x == null ? "" : x);
                        WorkbenchBus.emit("reasoning", d);
                    } else if ("llm_wait".equals(t)) {
                        d.put("text", x == null ? "" : x);
                        WorkbenchBus.emit("status", d);
                    } else if ("vopen_opened".equals(t)) {
                        d.put("text", x == null ? "" : x);
                        WorkbenchBus.emit("target", d);
                    } else if ("todo".equals(t) || "plan".equals(t)
                            || "deliverables".equals(t)) {
                        d.put("text", t + ": " + (x == null ? "" : x));
                        WorkbenchBus.emit("status", d);
                    } else {
                        d.put("name", t);
                        d.put("text", x == null ? "" : x);
                        WorkbenchBus.emit("tool.result", d);
                    }
                } catch (Throwable ignored) {
                }
            });
            AgentAuth.set(AgentAuth.PC, "");
            String r;
            try {
                r = TaskRuntime.run(be, fullGoal, null, 20, 300000L, null, null, null, true);
            } catch (Throwable t) {
                r = "ERR " + t;
            } finally {
                TaskRuntime.setProgress(null);
                AgentAuth.clear();
            }
            boolean ok = r != null && !r.startsWith("ERR");
            try {
                JSONObject d = new JSONObject();
                d.put("ok", ok);
                d.put("text", assistantTextOf(r));
                if (!ok) d.put("error", r == null ? "failed" : r);
                WorkbenchBus.emit("done", d);
            } catch (Throwable ignored) {
            }
            send("task.result", r);
        }

        private static String resolveTarget(String key) {
            try {
                String k = AgentRuntime.resolveTarget(key);
                if (k != null && !k.isEmpty()) return k;
            } catch (Throwable ignored) {
            }
            return "";
        }

        private static String localTarget() {
            try {
                String t = AgentRuntime.foregroundTarget();
                if (t != null && !t.isEmpty()) return t;
            } catch (Throwable ignored) {
            }
            try {
                String t = com.sanbuff.sdk.ai.platform.AgentTargets.aliveTarget();
                if (t != null && !t.isEmpty()) return t;
            } catch (Throwable ignored) {
            }
            return "";
        }

        private static String assistantTextOf(String out) {
            if (out == null) return "";
            String str = out.trim();
            if (!str.startsWith("{")) return str;
            try {
                JSONObject o = new JSONObject(str);
                if (o.has("view")) {
                    String r = o.optString("render", "").trim();
                    if (!r.isEmpty()) return r;
                }
                String sum = o.optString("summary", "").trim();
                if (!sum.isEmpty()) return sum;
                String error = o.optString("error", "").trim();
                if (!error.isEmpty()) return error;
                JSONArray actions = o.optJSONArray("actions");
                JSONArray results = o.optJSONArray("results");
                JSONArray statuses = o.optJSONArray("taskStatus");
                if (actions != null && actions.length() > 0) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < actions.length() && i < 20; i++) {
                        sb.append(i + 1).append(". ")
                                .append(actions.optString(i, ""))
                                .append(" → ")
                                .append(results != null ? results.optString(i, "") : "")
                                .append(" [")
                                .append(statuses != null ? statuses.optString(i, "") : "")
                                .append("]\n");
                    }
                    return sb.toString().trim();
                }
                return "";
            } catch (Throwable ignored) {
                return str;
            }
        }
    }

    /** 任务执行期间每秒补一帧：模型 vopen/切换目标后 PC 画面能跟上。 */
    private static final class KickLoop {
        private volatile boolean mRun = true;
        private Thread mThread;

        void start() {
            mThread = new Thread(() -> {
                while (mRun) {
                    PcWorkbenchService.kickVideo();
                    try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                }
            }, "rtc-kick-task");
            mThread.setDaemon(true);
            mThread.start();
        }

        void stop() {
            mRun = false;
            if (mThread != null) mThread.interrupt();
        }
    }

    private static final class AgentCmd implements Runnable {
        private final PcWorkbenchService mS;
        private final String mCmd;

        AgentCmd(PcWorkbenchService s, String cmd) {
            mS = s;
            mCmd = cmd;
        }

        @Override
        public void run() {
            WorkbenchBus.emit("chat", mCmd);
            String r;
            try {
                r = mS.execAsPc(mCmd);
            } catch (Throwable t) {
                r = "ERR " + t;
            }
            WorkbenchBus.emit("log", r);
            try {
                JSONObject o = new JSONObject();
                o.put("type", "result");
                o.put("text", r);
                mS.sendCtl(o.toString());
            } catch (Throwable ignored) {
            }
        }
    }

    /** 信令：手机是 offerer；收到 answer/ICE 后喂给 WebRtcPublisher。 */
    private static final class RtcLink implements WsSignalClient.Listener,
            WebRtcPublisher.Signaling, WorkbenchBus.Listener {
        private final PcWorkbenchService mS;
        private final String mUrl;
        private final String mRoom;
        private final String mSecret;
        private final int mW, mH;
        private final java.util.List<WebRtcPublisher.Ice> mIce;
        private boolean mStarted;
        private boolean mAnswered;
        private volatile boolean mReconnecting;

        RtcLink(PcWorkbenchService s, String url, String room, String secret, int w, int h,
                java.util.List<WebRtcPublisher.Ice> ice) {
            mS = s;
            mUrl = url;
            mRoom = room;
            mSecret = secret;
            mW = w;
            mH = h;
            mIce = ice;
            WorkbenchBus.addListener(this);
        }

        /** 手机工作台事件 → PC。 */
        @Override
        public void onEvent(org.json.JSONObject event) {
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("type", "wb");
                o.put("event", event);
                mS.sendCtl(o.toString());
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onOpen() {
            try {
                JSONObject o = new JSONObject();
                o.put("type", "hello");
                o.put("room", mRoom);
                o.put("role", "phone");
                o.put("device_id", mRoom);
                o.put("secret", mSecret);
                mS.mSignal.send(o.toString());
            } catch (Throwable ignored) {
            }
            startPublisher();
        }

        private void startPublisher() {
            if (mStarted || mS.mRtc == null) return;
            mStarted = true;
            boolean ok = mS.mRtc.start(mS, mS.mProj, PcWorkbenchService.sProjectionData,
                    mW, mH, 30, mIce, this);
            Log.i(TAG, "WebRTC publisher start=" + ok);
        }

        /** 浏览器重新应答时重建 publisher（新 offer/新 DataChannel）。 */
        private void restartPublisher() {
            Log.i(TAG, "浏览器重新应答：重建 WebRTC publisher");
            mAnswered = false;
            mStarted = false;
            if (mS.mRtc != null) mS.mRtc.stop();
            mS.mRtc = new WebRtcPublisher();
            mS.mRtc.setCtlHandler(new CtlToLink(this));
            startPublisher();
        }

        @Override
        public void onText(String text) {
            try {
                JSONObject o = new JSONObject(text);
                String type = o.optString("type", "");
                if ("answer".equals(type)) {
                    if (mAnswered) {
                        /* 浏览器刷新后会对同一个 offer 再答一次：旧 PC 已协商，必须重建。 */
                        restartPublisher();
                    } else {
                        mS.mRtc.onAnswer(o.optString("sdp", ""));
                        mAnswered = true;
                    }
                } else if ("ice".equals(type)) {
                    mS.mRtc.onRemoteIce(o.optString("mid", ""),
                            o.optInt("idx", 0), o.optString("candidate", ""));
                } else if ("wb.sync".equals(type)) {
                    long since = o.optLong("since", -1);
                    org.json.JSONArray arr = WorkbenchBus.snapshot(since);
                    for (int i = 0; i < arr.length(); i++) {
                        org.json.JSONObject w = new org.json.JSONObject();
                        w.put("type", "wb");
                        w.put("event", arr.opt(i));
                        mS.sendCtl(w.toString());
                    }
                } else if ("targets".equals(type)) {
                    try {
                        JSONObject r = new JSONObject();
                        r.put("type", "targets");
                        r.put("list", new org.json.JSONArray(AgentRuntime.targetsJson()));
                        mS.sendCtl(r.toString());
                    } catch (Throwable ignored) {
                    }
                } else if ("task".equals(type)) {
                    String taskId = o.optString("id", "");
                    String goal = o.optString("text", "").trim();
                    String target = o.optString("target", "").trim();
                    String context = o.optString("context", "");
                    if (!goal.isEmpty()) submitTask(mS, taskId, goal, target, context);
                } else if ("cancel".equals(type)) {
                    cancelTask(mS);
                } else if ("agent".equals(type)) {
                    final String cmd = o.optString("text", "").trim();
                    if (!cmd.isEmpty()) {
                        Thread t = new Thread(new AgentCmd(mS, cmd), "rtc-agent");
                        t.setDaemon(true);
                        t.start();
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "信令解析失败: " + t);
            }
        }

        @Override
        public void onClosed(String why) {
            Log.w(TAG, "信令断开: " + why);
            if (mReconnecting || !WorkbenchMode.isPc()) return;
            mReconnecting = true;
            Thread t = new Thread(new Reconnect(this), "rtc-reconnect");
            t.setDaemon(true);
            t.start();
        }

        private void reconnect() {
            try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
            mReconnecting = false;
            if (!WorkbenchMode.isPc()) return;
            WsSignalClient sc = new WsSignalClient();
            mS.mSignal = sc;
            Log.i(TAG, "信令重连 " + mUrl);
            sc.connect(mUrl, this);
        }

        @Override
        public void onOffer(String sdp) {
            try {
                JSONObject o = new JSONObject();
                o.put("type", "offer");
                o.put("room", mRoom);
                o.put("sdp", sdp);
                mS.mSignal.send(o.toString());
                Log.i(TAG, "WebRTC offer 已发送（" + sdp.length() + " chars）");
            } catch (Throwable t) {
                Log.w(TAG, "发送 offer 失败: " + t);
            }
        }

        @Override
        public void onIce(String sdpMid, int idx, String candidate) {
            try {
                JSONObject o = new JSONObject();
                o.put("type", "ice");
                o.put("room", mRoom);
                o.put("mid", sdpMid == null ? "" : sdpMid);
                o.put("idx", idx);
                o.put("candidate", candidate);
                mS.mSignal.send(o.toString());
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onState(String state) {
            Log.i(TAG, "rtc: " + state);
        }

        @Override
        public void onError(String msg) {
            Log.e(TAG, "rtc: " + msg);
        }
    }

    /* d8 对匿名回调会内部崩溃，统一用静态嵌套类。 */
    private static final class OverlaySync implements Runnable {
        private final PcWorkbenchService mS;

        OverlaySync(PcWorkbenchService s) {
            mS = s;
        }

        @Override
        public void run() {
            RentalOverlayService.sync(mS);
        }
    }

    private static final class ProjCallback extends MediaProjection.Callback {
        private final PcWorkbenchService mS;

        ProjCallback(PcWorkbenchService s) {
            mS = s;
        }

        @Override
        public void onStop() {
            mS.stopSelf();
        }
    }

    private static final class EncSink implements ScreenEncoder.Sink {
        private final PcWorkbenchService mS;

        EncSink(PcWorkbenchService s) {
            mS = s;
        }

        @Override
        public void onCodec(String codec, byte[] sps, byte[] pps) {
            PcWsServer srv = mS.mServer;
            if (srv == null) return;
            try {
                JSONObject o = new JSONObject();
                o.put("type", "codec");
                o.put("codec", codec);
                srv.broadcastText(o.toString());
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onFrame(byte[] data, boolean keyFrame, long ptsUs) {
            PcWsServer srv = mS.mServer;
            if (srv != null) srv.broadcastFrame(data, keyFrame);
        }
    }

    private static final class Page implements PcWsServer.PageSource {
        private final PcWorkbenchService mS;

        Page(PcWorkbenchService s) {
            mS = s;
        }

        @Override
        public String page() {
            return mS.readAsset("pc/index.html");
        }
    }

    /** 新观众连上时：请求 IDR，并让虚拟屏轻微 resize 一次以触发合成（静态屏不出帧）。 */
    private static final class Kick implements PcWsServer.ConnectListener {
        private final PcWorkbenchService mS;

        Kick(PcWorkbenchService s) {
            mS = s;
        }

        @Override
        public void onClientConnected() {
            if (mS.mEncoder != null) mS.mEncoder.requestKeyFrame();
            mS.mMain.post(new KickOnce(mS));
        }
    }

    private static final class KickOnce implements Runnable {
        private final PcWorkbenchService mS;

        KickOnce(PcWorkbenchService s) {
            mS = s;
        }

        @Override
        public void run() {
            VirtualDisplay vd = mS.mVd;
            if (vd == null || mS.mW <= 0) return;
            try {
                vd.resize(mS.mW, Math.max(16, mS.mH - 16), mS.mDpi);
            } catch (Throwable ignored) {
            }
            mS.mMain.postDelayed(new KickBack(mS), 120);
        }
    }

    private static final class KickBack implements Runnable {
        private final PcWorkbenchService mS;

        KickBack(PcWorkbenchService s) {
            mS = s;
        }

        @Override
        public void run() {
            VirtualDisplay vd = mS.mVd;
            if (vd == null) return;
            try {
                vd.resize(mS.mW, mS.mH, mS.mDpi);
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class Cmd implements PcWsServer.CmdHandler {
        private final PcWorkbenchService mS;

        Cmd(PcWorkbenchService s) {
            mS = s;
        }

        @Override
        public String onText(String text) {
            return mS.handleCommand(text);
        }
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        stopRtc();
        if (mServer != null) {
            mServer.stop();
            mServer = null;
        }
        if (mEncoder != null) {
            mEncoder.stop();
            mEncoder = null;
        }
        if (mVd != null) {
            try { mVd.release(); } catch (Throwable ignored) { }
            mVd = null;
        }
        if (mProj != null) {
            try { if (mProjCb != null) mProj.unregisterCallback(mProjCb); } catch (Throwable ignored) { }
            /* 共享授权由 ProjectionHolder 持有，不在此 stop。 */
            mProj = null;
        }
        mProjCb = null;
        if (WorkbenchMode.isPc()) WorkbenchMode.enterPhone(this);
        RentalOverlayService.sync(this);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}

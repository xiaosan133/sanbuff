package com.sanbuff.vdesk.rental;

import android.content.Context;

import com.sanbuff.sdk.ai.agent.AgentAuth;
import com.sanbuff.sdk.ai.agent.AgentRuntime;
import com.sanbuff.sdk.ai.agent.TaskRuntime;
import com.sanbuff.vdesk.agent.RouterTaskBackend;
import com.sanbuff.vdesk.diagnostic.DiagMqtt;

import org.json.JSONObject;

import java.util.concurrent.ConcurrentHashMap;

/** 租赁 loop：承租方在 PC 工作台提交 goal → 云端转发到出租方设备（gateway down/cmd rental.run）
 *  → 本进程为租约 profile 跑本地 AgentLoop；模型走租约模型代理（X-Rental-Grant，计费记承租方）；
 *  进度/终态经 MQTT up/rentprog 上报，云端只存不解析。 */
public final class RentalLoop {
    private static final ConcurrentHashMap<String, Boolean> RUNNING = new ConcurrentHashMap<>();
    private static volatile String sCurrentGoal = "";

    private RentalLoop() {
    }

    public static void start(final Context ctx, final String device, final String grantee,
                             final String profile, final String grantToken,
                             final String goalId, final String goal,
                             final int maxSteps, final long deadlineMs) {
        if (goalId == null || goalId.isEmpty()) return;
        if (RUNNING.putIfAbsent(goalId, Boolean.TRUE) != null) return;
        Thread t = new Thread(() -> run(ctx, device, grantee, profile, grantToken,
                goalId, goal, maxSteps, deadlineMs), "rental-loop");
        t.start();
    }

    /** 取消租约 loop：goalId 为空或为当前运行中的 goal 时取消。 */
    public static boolean cancel(String goalId) {
        if (goalId != null && !goalId.isEmpty()
                && !RUNNING.containsKey(goalId)) return false;
        try {
            TaskRuntime.cancel();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void run(Context ctx, String device, String grantee, String profile,
                            String grantToken, String goalId, String goal,
                            int maxSteps, long deadlineMs) {
        sCurrentGoal = goalId;
        RentalContext.set(grantToken);
        AgentAuth.set(AgentAuth.CLOUD, "");
        final int[] seq = {0};
        try {
            String key = resolveKey(profile);
            final RentalBackend backend = new RentalBackend(ctx, device, grantee,
                    profile, grantToken, key);
            publish(goalId, seq, "running", "profile=" + profile
                    + " target=" + (key == null ? "" : key));
            TaskRuntime.setProgress((type, payload) -> {
                if (type == null) return;
                if ("stream".equals(type) || "reasoning".equals(type)) return;
                publish(goalId, seq, type, payload == null ? "" : payload);
            });
            String out = TaskRuntime.run(backend, goal, null,
                    Math.max(1, Math.min(maxSteps, 20)),
                    Math.max(5000L, deadlineMs), null, null, null, true);
            boolean ok = out != null && !out.startsWith("ERR");
            JSONObject ev = new JSONObject();
            ev.put("goal_id", goalId);
            ev.put("event", "done");
            ev.put("ok", ok);
            ev.put("result", clip(out == null ? "" : out, 4000));
            if (!ok) ev.put("error", clip(out == null ? "failed" : out, 500));
            DiagMqtt.publishRentalProg(ev);
        } catch (Throwable t) {
            try {
                JSONObject ev = new JSONObject();
                ev.put("goal_id", goalId);
                ev.put("event", "done");
                ev.put("ok", false);
                ev.put("error", clip(String.valueOf(t), 500));
                DiagMqtt.publishRentalProg(ev);
            } catch (Throwable ignored) {
            }
        } finally {
            try { TaskRuntime.setProgress(null); } catch (Throwable ignored) { }
            try { com.sanbuff.sdk.ai.agent.AgentLlm.clearImages(); } catch (Throwable ignored) { }
            AgentAuth.clear();
            RentalContext.clear();
            RUNNING.remove(goalId);
            if (goalId.equals(sCurrentGoal)) sCurrentGoal = "";
        }
    }

    private static String resolveKey(String profile) {
        try {
            String k = AgentRuntime.resolveTarget(profile);
            if (k != null && !k.isEmpty()) return k;
        } catch (Throwable ignored) {
        }
        try {
            String hit = null;
            int n = 0;
            for (String k : com.sanbuff.sdk.ai.platform.AgentTargets.keys()) {
                if (k != null && k.endsWith("#" + profile)) {
                    hit = k;
                    n++;
                }
            }
            if (n == 1) return hit;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void publish(String goalId, int[] seq, String event, String payload) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("goal_id", goalId);
            ev.put("seq", ++seq[0]);
            ev.put("event", event);
            ev.put("payload", clip(payload, 1500));
            DiagMqtt.publishRentalProg(ev);
        } catch (Throwable ignored) {
        }
    }

    private static String clip(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n);
    }

    /** 租约后端：包装 RouterTaskBackend，把目标锁在租约 profile，并按 grant 的 allowed_cmds 放行。 */
    private static final class RentalBackend implements com.sanbuff.Sdk.TaskBackend {
        private final Context mCtx;
        private final String mDevice, mGrantee, mProfile, mToken;
        private final RouterTaskBackend mRouter;

        RentalBackend(Context ctx, String device, String grantee, String profile,
                      String token, String targetKey) {
            mCtx = ctx.getApplicationContext();
            mDevice = device;
            mGrantee = grantee;
            mProfile = profile;
            mToken = token;
            mRouter = new RouterTaskBackend(targetKey == null ? "" : targetKey);
        }

        @Override public String id() { return "rental"; }
        @Override public String probe() { return mRouter.probe(); }
        @Override public JSONObject fp() { return mRouter.fp(); }
        @Override public JSONObject settle(long quietMs, long maxMs) { return mRouter.settle(quietMs, maxMs); }
        @Override public boolean interactive(String head) { return mRouter.interactive(head); }
        @Override public boolean containsText(String text) { return mRouter.containsText(text); }
        @Override public boolean selectorExists(String css) { return mRouter.selectorExists(css); }
        @Override public String hint() { return mRouter.hint(); }
        @Override public String platform() { return "rental"; }
        @Override public boolean stateless() { return mRouter.stateless(); }
        @Override public boolean statelessFor(String action) { return mRouter.statelessFor(action); }

        @Override
        public com.sanbuff.Sdk.TaskBackend handoffAfter(String action, String result) {
            mRouter.handoffAfter(action, result);
            return null;
        }

        @Override
        public String exec(String cmd) {
            String c = cmd == null ? "" : cmd.trim();
            if (c.isEmpty()) return "ERR empty";
            String head = c.split("\\s+")[0];
            /* 目标锁定租约 profile：不允许 target 切到别的目标 */
            if ("target".equals(head)) {
                return "ERR 租约上下文不允许切换 target（profile=" + mProfile + "）";
            }
            if ("vopen".equals(head)) {
                String rest = c.length() > 6 ? c.substring(6).trim() : "";
                String[] toks = rest.split("\\s+");
                if (toks.length < 2 || toks[1].isEmpty()
                        || "capture".equalsIgnoreCase(toks[1])
                        || "--capture".equalsIgnoreCase(toks[1])) {
                    c = c + " " + mProfile;        /* 未指定 profile：补租约 profile */
                } else if (!mProfile.equals(toks[1])) {
                    return "ERR 租约只允许在 " + mProfile + " 内打开应用";
                }
            }
            if (!grantAllows(head)) return "ERR 租约命令不允许: " + head;
            return mRouter.exec(c);
        }

        private boolean grantAllows(String head) {
            try {
                return RentalGrantVerifier.verify(mCtx, mToken, mDevice,
                        mGrantee, mProfile, head);
            } catch (Throwable t) {
                return false;
            }
        }
    }
}

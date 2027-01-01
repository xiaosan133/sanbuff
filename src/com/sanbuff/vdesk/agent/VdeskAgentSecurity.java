package com.sanbuff.vdesk.agent;

import com.sanbuff.vdesk.VDeskApp;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.CapabilityVerifier;
import com.sanbuff.vdesk.cloud.DebugSessionStore;

import android.content.Context;

import com.sanbuff.sdk.ai.agent.AgentAuth;
import com.sanbuff.sdk.ai.agent.AgentCapability;
import com.sanbuff.sdk.ai.agent.AgentLog;
import com.sanbuff.sdk.ai.agent.AgentRuntime;

import org.json.JSONObject;

/**
 * vdesk 业务层的权限拦截：所有命令在进入 SDK 前由业务层判定，SDK 不做权限判断。
 * VIP/SVIP/调试/云端令牌判定、拒绝文案、审计记录都在这里。
 */
public final class VdeskAgentSecurity {
    private static final String TAG = "VdeskAgentSecurity";

    private static volatile VdeskAgentSecurity sInstance;

    private final Context mCtx;
    private final CapabilityVerifier mVerifier;
    private final DebugSessionStore.Audit mAudit;

    private VdeskAgentSecurity(Context c) {
        mCtx = c.getApplicationContext();
        mVerifier = new CapabilityVerifier(mCtx);
        mAudit = new DebugSessionStore.Audit(mCtx);
    }

    public static void install(Context c) {
        sInstance = new VdeskAgentSecurity(c);
    }

    /** 业务入口拦截：返回 null=放行，否则返回拒绝消息。 */
    public static String check(String cmd) {
        VdeskAgentSecurity s = sInstance;
        if (s == null) return "ERR 权限策略未注入";
        return s.checkCommand(cmd);
    }

    public static boolean isDebugActive() {
        VdeskAgentSecurity s = sInstance;
        return s != null && DebugSessionStore.active(s.mCtx);
    }

    public static boolean isVipActive() {
        VdeskAgentSecurity s = sInstance;
        return s != null && VDeskApp.isVipAccount(s.mCtx);
    }

    public static boolean isDeveloperActive() {
        /* svip_developer 角色已取消：开发授权只认调试会话 */
        return isDebugActive();
    }

    private String checkCommand(String cmd) {
        if (cmd == null || cmd.trim().isEmpty()) return null;
        com.sanbuff.sdk.ai.platform.NativeAgentKernel k = AgentRuntime.kernel();
        int level;
        try { level = k.capabilityLevel(cmd); }
        catch (Throwable t) { level = AgentCapability.HIGH_RISK; }
        if (level != AgentCapability.HIGH_RISK) return null;
        boolean dev;
        try { dev = k.isDeveloperOnly(cmd); } catch (Throwable t) { dev = false; }
        int c = AgentAuth.current();
        boolean vip = VDeskApp.isVipAccount(mCtx)
                || com.sanbuff.vdesk.rental.RentalContext.active();
        boolean devAcct = isDeveloperActive();
        boolean dbg = DebugSessionStore.active(mCtx);
        boolean tokenOk = false;
        if (c == AgentAuth.CLOUD && (dev ? !devAcct : !vip)) {
            String t = AgentAuth.token();
            if (!t.isEmpty()) {
                try { tokenOk = mVerifier.verify(cmd, t); } catch (Throwable ignored) { }
            }
        }
        String js;
        try { js = k.authCheck(cmd, c, vip, devAcct, dbg, tokenOk); }
        catch (Throwable t) { js = null; }
        if (js == null) {
            AgentLog.w(TAG, "native kernel null cmd=" + cmd);
            return "ERR 鉴权内核异常";
        }
        try {
            JSONObject o = new JSONObject(js);
            boolean allow = o.optBoolean("allow", false);
            String why = o.optString("why", "");
            int lvl = o.optInt("level", level);
            recordDecision(cmd, lvl, allow, why);
            if (allow) return null;
            return denyMessage(why, dev);
        } catch (Throwable t) {
            AgentLog.w(TAG, "native kernel json: " + t + " cmd=" + cmd);
            return "ERR 鉴权内核异常";
        }
    }

    private String denyMessage(String why, boolean dev) {
        if ("local-privileged".equals(why)) {
            return dev ? "ERR 权限不足：该能力仅限云端 Agent + SVIP 开发者"
                    : "ERR 权限不足：该能力需要 VIP 或调试授权";
        }
        if ("dev-cloud-only".equals(why)) {
            return "ERR 权限不足：开发级能力仅限云端 Agent（需要 SVIP 开发者）";
        }
        if ("cloud-dev-privileged".equals(why)) {
            return "ERR 权限不足：该能力需要 SVIP 开发者 + 云端 Agent";
        }
        if ("cloud-privileged".equals(why)) {
            return "ERR 权限不足：需要 VIP 或有效的云端能力令牌";
        }
        if ("debug-session-required".equals(why)) {
            return "ERR 权限不足：调试授权会话未开启或已过期";
        }
        if ("unknown-command".equals(why)) {
            return "ERR 未知命令";
        }
        if ("kernel-disabled".equals(why)) {
            return "ERR 旧云端已停用（kernel disabled）";
        }
        return "ERR 权限不足：该能力需要 VIP、调试授权或云端签名";
    }

    private void recordDecision(String cmd, int level, boolean allow, String why) {
        String decision = allow ? "allow" : "deny";
        try {
            JSONObject o = new JSONObject();
            o.put("ts", System.currentTimeMillis() / 1000L);
            o.put("caller", AgentAuth.callerName(AgentAuth.current()));
            o.put("level", AgentCapability.levelName(level));
            o.put("decision", decision);
            o.put("why", why);
            o.put("cmd", cmd != null && cmd.length() > 200 ? cmd.substring(0, 200) : cmd);
            mAudit.audit(o.toString());
        } catch (Throwable t) {
            AgentLog.w(TAG, decision + " " + why + " cmd=" + cmd);
        }
    }
}

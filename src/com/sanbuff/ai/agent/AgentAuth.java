package com.sanbuff.ai.agent;

/**
 * 命令来源与能力门禁（端云共用）。
 *
 * 调用方用 {@link #runAs} 包住执行线程；未标记时按 LOCAL 处理（只能 observe/act）。
 * 业务级高危（VIP）：DEBUG 会话有效，或 PC/CLOUD + VIP（含 SVIP/admin），
 *   或 CLOUD 携带可验证的云端能力令牌。
 * 开发级高危（SVIP 开发者）：只走 CLOUD + SVIP 开发者（admin）或云端能力令牌；
 *   PC/DEBUG 口不开放内部协议。
 * 端侧 LOCAL 不开放高危能力。
 */
public final class AgentAuth {
    public static final int LOCAL = 0;
    public static final int PC = 1;
    public static final int DEBUG = 2;
    public static final int CLOUD = 3;

    /** 调试会话状态（由设备侧 DebugSessionStore 安装）。 */
    public interface DebugAccess {
        boolean active();
        String sid();
    }

    /** 云端能力令牌校验（由设备侧按内置公钥实现）。 */
    public interface CloudVerifier {
        boolean verify(String cmd, String token);
    }

    /** VIP 账号判定（由设备侧用登录态实现；SVIP/admin 也为 true）。 */
    public interface VipAccess {
        boolean active();
    }

    /** SVIP 开发者账号判定；SVIP 两类都包含 VIP 全部权益。 */
    public interface DeveloperAccess {
        boolean active();
    }

    /** 审计落盘（设备写 JSONL，云端可写日志/DB）。 */
    public interface AuditSink {
        void audit(String json);
    }

    private static final ThreadLocal<Integer> CALLER = new ThreadLocal<Integer>();
    private static final ThreadLocal<String> TOKEN = new ThreadLocal<String>();
    private static volatile DebugAccess sDebug;
    private static volatile CloudVerifier sCloud;
    private static volatile VipAccess sVip;
    private static volatile DeveloperAccess sDev;
    private static volatile AuditSink sAudit;
    private static final ThreadLocal<Boolean> IN_CHECK = new ThreadLocal<Boolean>();

    public static void installDebugAccess(DebugAccess d) {
        sDebug = d;
    }

    public static void installCloudVerifier(CloudVerifier v) {
        sCloud = v;
    }

    public static void installVipAccess(VipAccess v) {
        sVip = v;
    }

    public static void installDeveloperAccess(DeveloperAccess d) {
        sDev = d;
    }

    public static void installAudit(AuditSink s) {
        sAudit = s;
    }

    public static int current() {
        Integer c = CALLER.get();
        return c == null ? LOCAL : c;
    }

    public static String token() {
        String t = TOKEN.get();
        return t == null ? "" : t;
    }

    public static void set(int c, String capToken) {
        CALLER.set(c);
        TOKEN.set(capToken == null ? "" : capToken);
    }

    public static void clear() {
        CALLER.remove();
        TOKEN.remove();
    }

    /** 在指定来源下执行；自动继承/恢复外层来源，支持嵌套。 */
    public static String runAs(int c, String capToken, Runnable body) {
        Integer oldC = CALLER.get();
        String oldT = TOKEN.get();
        CALLER.set(c);
        TOKEN.set(capToken == null ? "" : capToken);
        try {
            body.run();
            return null;
        } finally {
            if (oldC == null) CALLER.remove();
            else CALLER.set(oldC);
            if (oldT == null) TOKEN.remove();
            else TOKEN.set(oldT);
        }
    }

    public static boolean debugActive() {
        DebugAccess d = sDebug;
        return d != null && d.active();
    }

    public static boolean vipActive() {
        VipAccess v = sVip;
        return v != null && v.active();
    }

    public static boolean developerActive() {
        DeveloperAccess d = sDev;
        return d != null && d.active();
    }

    /**
     * @return null=放行；否则返回拒绝原因（调用方直接回 "ERR ..."）。
     */
    public static String check(String cmd) {
        return checkKernel(AgentRuntime.kernel(), cmd);
    }

    public static boolean verifyToken(String cmd, String token) {
        CloudVerifier v = sCloud;
        return v != null && token != null && !token.isEmpty() && v.verify(cmd, token);
    }

    public static void recordDecision(String cmd, int level, boolean allow, String why) {
        note(cmd, level, allow ? "allow" : "deny", why);
    }

    public static String denyMessageFor(String cmd, String why, boolean dev) {
        return denyMessage(why, dev);
    }

    /** native 内核路径：目录/分级/策略在 libvhost，Java 只负责身份标志、令牌校验与审计。 */
    private static String checkKernel(AgentKernel k, String cmd) {
        int level = k.capabilityLevel(cmd);
        if (level != AgentCapability.HIGH_RISK) return null;
        boolean dev = k.isDeveloperOnly(cmd);
        int c = current();
        boolean vip = vipActive();
        boolean devAcct = developerActive();
        boolean dbg = debugActive();
        boolean tokenOk = false;
        if (c == CLOUD && (dev ? !devAcct : !vip)) {
            CloudVerifier v = sCloud;
            String t = token();
            if (v != null && !t.isEmpty()) tokenOk = v.verify(cmd, t);
        }
        String js = k.authCheck(cmd, c, vip, devAcct, dbg, tokenOk);
        if (js == null) {
            AgentLog.w("AgentAuth", "native kernel null cmd=" + cmd);
            return "ERR 鉴权内核异常";
        }
        try {
            org.json.JSONObject o = new org.json.JSONObject(js);
            boolean allow = o.optBoolean("allow", false);
            String why = o.optString("why", "");
            int lvl = o.optInt("level", level);
            note(cmd, lvl, allow ? "allow" : "deny", why);
            if (allow) return null;
            return denyMessage(why, dev);
        } catch (Throwable t) {
            AgentLog.w("AgentAuth", "native kernel json: " + t + " cmd=" + cmd);
            return "ERR 鉴权内核异常";
        }
    }

    private static String denyMessage(String why, boolean dev) {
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

    public static String callerName(int c) {
        return c == DEBUG ? "debug" : (c == CLOUD ? "cloud"
                : (c == PC ? "pc" : "local"));
    }

    private static void note(String cmd, int level, String decision, String why) {
        AuditSink s = sAudit;
        if (s == null) {
            AgentLog.w("AgentAuth", decision + " " + why + " cmd=" + cmd);
            return;
        }
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("ts", System.currentTimeMillis() / 1000L);
            o.put("caller", callerName(current()));
            o.put("level", AgentCapability.levelName(level));
            o.put("decision", decision);
            o.put("why", why);
            o.put("cmd", cmd.length() > 200 ? cmd.substring(0, 200) : cmd);
            s.audit(o.toString());
        } catch (Throwable ignored) {
        }
    }

    private AgentAuth() {
    }
}

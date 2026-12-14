package com.vdesk;

import android.content.Context;

import com.sanbuff.ai.agent.AgentRuntime;
import com.sanbuff.ai.platform.AgentGateway;
import com.sanbuff.ai.platform.VdeskAgentEnv;
import com.sanbuff.virtual.capture.CaptureRecorder;
import com.sanbuff.virtual.fingerprint.WebFpInjector;

/** 宿主 Application：主进程装配 agent/抓包/指纹。SDK 只通过 VApp 的钩子回调，不感知宿主类。 */
public final class VDeskApp extends com.sanbuff.virtual.VApp {

    private static Context sApp;
    private static VdeskAgentHost sHost;
    private static boolean sAgentStarted;

    @Override
    protected void onHostMainProcess(Context ctx) {
        Context app = ctx.getApplicationContext();
        sApp = app;
        AuthStore.ensureSource(app);
        com.sanbuff.ai.platform.TlsPins.init(app);
        migrateDomainCn(app);
        /* 首次启动缓存云端机型档案包（周期 7 天）；失败继续用本地缓存。 */
        new Thread(() -> CloudDeviceProfiles.ensurePack(app), "device-pack").start();
        /* APK 强制更新：启动查一次 + 前台每 10 分钟复查（服务端 check_after 再节流）。 */
        AppUpdater.checkAsync(app);
        AppUpdater.startWatch(app);
        /* 沙盒启动凭证：从云端取时间戳落盘，目标进程 init 读（缺失/过期 >24h 跳过总表）。 */
        SandboxStamp.refreshAsync(app);
        WorkbenchMode.restore(app);
        sHost = new VdeskAgentHost(app);
        AgentRuntime.installHost(sHost);
        AgentRuntime.installEnv(new VdeskAgentEnv(app));
        AgentRuntime.installKernel(new com.sanbuff.ai.platform.NativeAgentKernel());
        com.sanbuff.ai.agent.AgentAuth.installDebugAccess(new DebugSessionStore.Access(app));
        com.sanbuff.ai.agent.AgentAuth.installAudit(new DebugSessionStore.Audit(app));
        com.sanbuff.ai.agent.AgentAuth.installCloudVerifier(new CapabilityVerifier(app));
        com.sanbuff.ai.agent.AgentAuth.installVipAccess(new VipAccess(app));
        com.sanbuff.ai.agent.AgentAuth.installDeveloperAccess(new DeveloperAccess(app));
        CaptureRecorder.start(app);
        WebFpInjector.start(app);
        /* 引擎版本目录门控用：记录当前 APK versionCode（APK 升级后旧覆盖自动失效）。 */
        try {
            java.io.File sdk = new java.io.File(app.getFilesDir(), "sdk");
            if (!sdk.exists()) sdk.mkdirs();
            int vc = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionCode;
            java.io.FileOutputStream out =
                    new java.io.FileOutputStream(new java.io.File(sdk, "apkver.txt"));
            out.write(String.valueOf(vc).getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) { }
        /* 远程诊断通道：files/diag/ws.json 存在才连（见 diagnostic/RemoteDiag）。 */
        com.sanbuff.ai.diagnostic.RemoteDiag.start(app);
        /* VIP 云端通道（MQTT，与上面的 WSS 并存）：files/diag/mqtt.json 存在且 enabled 才启动。 */
        com.sanbuff.ai.diagnostic.DiagMqtt.start(app);
        /* 后台保活按模式启停：PC 控制台；VIP 脱离 AI 控制台。浮窗/AI 控制台不重复起。 */
        WorkbenchMode.addListener((from, to) -> CloudLinkService.refresh(app));
        CloudLinkService.refresh(app);
        /* 显式声明 delegate:["vector"] 时，KB 检索委托云端 Qdrant；未声明保持本地路径。 */
        if (com.sanbuff.ai.diagnostic.DiagMqtt.delegates("vector")) {
            AgentRuntime.installVectorCloud(new CloudVector());
        }
        if (com.sanbuff.ai.diagnostic.DiagMqtt.delegates("memory")) {
            AgentRuntime.installMemoryCloud(new CloudMemory());
        }
        TaskWorker.start(app);
    }

    /** VIP 账号判定：登录态 + 角色（svip_operator/svip_developer 继承 VIP）。 */
    public static boolean isVipAccount(Context c) {
        if (c == null || AuthStore.uid(c).isEmpty()) return false;
        String role = AuthStore.role(c);
        return "vip".equals(role) || "svip_operator".equals(role)
                || "svip_developer".equals(role) || "admin".equals(role);
    }

    private static final class VipAccess
            implements com.sanbuff.ai.agent.AgentAuth.VipAccess {
        private final Context mCtx;

        VipAccess(Context c) {
            mCtx = c.getApplicationContext();
        }

        @Override
        public boolean active() {
            return isVipAccount(mCtx);
        }
    }

    /** SVIP 开发者：底层调试能力；SVIP 两类都包含 VIP 全部权益。 */
    private static final class DeveloperAccess
            implements com.sanbuff.ai.agent.AgentAuth.DeveloperAccess {
        private final Context mCtx;

        DeveloperAccess(Context c) {
            mCtx = c.getApplicationContext();
        }

        @Override
        public boolean active() {
            if (AuthStore.uid(mCtx).isEmpty()) return false;
            String role = AuthStore.role(mCtx);
            return "svip_developer".equals(role) || "admin".equals(role);
        }
    }

    /** 临时域名迁移：sanbuff.com 备案期间切到 sanbuff.cn（只执行一次）。 */
    private static void migrateDomainCn(Context c) {
        java.io.File marker = new java.io.File(c.getFilesDir(), ".domain_cn_migrated");
        if (marker.exists()) return;
        rewriteDomain(new java.io.File(c.getFilesDir(), "agent_source.json"));
        rewriteDomain(new java.io.File(new java.io.File(c.getFilesDir(), "diag"),
                "mqtt.json"));
        try {
            marker.createNewFile();
        } catch (Throwable ignored) {
        }
    }

    private static void rewriteDomain(java.io.File f) {
        try {
            if (!f.isFile()) return;
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            in.close();
            String s = new String(b, 0, n, "UTF-8");
            if (!s.contains("www.sanbuff.com")) return;
            s = s.replace("www.sanbuff.com", "www.sanbuff.cn");
            java.io.File tmp = new java.io.File(f.getPath() + ".tmp");
            java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
            try {
                out.write(s.getBytes("UTF-8"));
            } finally {
                out.close();
            }
            if (!tmp.renameTo(f)) {
                f.delete();
                tmp.renameTo(f);
            }
        } catch (Throwable ignored) {
        }
    }

    /** agent 网关惰性启动：HTTP 传输 + skills 服务 + 签名初始化约 80ms，冷启动不付这笔。
     *  AI 页 / 浮窗 / 指令通道首次使用时调。幂等；主进程外调用无效果。 */
    public static synchronized void ensureAgent() {
        if (sAgentStarted || sApp == null) return;
        sAgentStarted = true;
        AgentGateway.start(sApp, sHost, new VdeskBrowserHost(), new VdeskAppDirectory());
    }
}

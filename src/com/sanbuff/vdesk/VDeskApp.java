package com.sanbuff.vdesk;

import com.sanbuff.vdesk.agent.AgentHostBridge;
import com.sanbuff.vdesk.agent.TaskWorker;
import com.sanbuff.vdesk.agent.VdeskAgentBootstrap;
import com.sanbuff.vdesk.agent.VdeskAgentHost;
import com.sanbuff.vdesk.agent.VdeskAgentPrompts;
import com.sanbuff.vdesk.agent.VdeskAgentSecurity;
import com.sanbuff.vdesk.agent.VdeskAppDirectory;
import com.sanbuff.vdesk.agent.VdeskBrowserHost;
import com.sanbuff.vdesk.agent.VdeskCommandRouter;
import com.sanbuff.vdesk.agent.VdeskKb;
import com.sanbuff.vdesk.agent.VdeskModelClient;
import com.sanbuff.vdesk.cloud.AppUpdater;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.ChromiumSslDb;
import com.sanbuff.vdesk.cloud.CloudDeviceProfiles;
import com.sanbuff.vdesk.cloud.CloudLinkService;
import com.sanbuff.vdesk.cloud.CloudMemory;
import com.sanbuff.vdesk.cloud.CloudVector;
import com.sanbuff.vdesk.cloud.PairClient;
import com.sanbuff.vdesk.cloud.SdkLicense;
import com.sanbuff.vdesk.cloud.TlsPins;
import com.sanbuff.vdesk.diagnostic.DiagMqtt;
import com.sanbuff.vdesk.diagnostic.RemoteDiag;
import com.sanbuff.vdesk.plugin.PluginMcpClient;

import android.content.Context;

import com.sanbuff.sdk.ai.agent.AgentRuntime;
import com.sanbuff.sdk.ai.platform.AgentGateway;
import com.sanbuff.sdk.ai.platform.VdeskAgentEnv;
import com.sanbuff.sdk.virtual.fingerprint.WebFpInjector;

/** 宿主 Application：主进程装配 agent/抓包/指纹。SDK 只通过 VApp 的钩子回调，不感知宿主类。 */
public final class VDeskApp extends com.sanbuff.sdk.virtual.VApp {

    private static Context sApp;
    private static VdeskAgentHost sHost;
    private static boolean sAgentStarted;
    private static volatile boolean sSandboxReady;
    private static volatile boolean sLicensePending;
    private static volatile CloudVector sCloudVector;
    private static boolean sSettingsRouteRegistered;

    @Override
    protected void onHostMainProcess(Context ctx) {
        Context app = ctx.getApplicationContext();
        sApp = app;
        VdeskKb.init(app);
        AuthStore.ensureSource(app);
        TlsPins.init(app);
        migrateDomainApi(app);
        /* 已登录设备自动注册到账号（token 鉴权，不依赖 PC 口令）；未登录时直接返回。 */
        PairClient.startPresence(app);
        /* 首次启动缓存云端机型档案包（周期 7 天）；失败继续用本地缓存。 */
        new Thread(() -> CloudDeviceProfiles.ensurePack(app), "device-pack").start();
        /* APK 强制更新：启动查一次 + 前台每 10 分钟复查（服务端 check_after 再节流）。 */
        AppUpdater.checkAsync(app);
        AppUpdater.startWatch(app);
        WorkbenchMode.restore(app);
        VdeskAgentSecurity.install(app);
        /* 沙盒初始化需要 VDSK1 key（initSandbox 强制非空）；vdesk 启动不依赖沙盒，
         * key 未就绪（首次未登录/离线）时跳过，等登录成功/后台刷新拿到 key 再调 ensureSandbox。 */
        ensureSandbox(app);
        /* 以下初始化不影响首帧：放后台线程，避免阻塞冷启动（授权刷新、诊断通道、
         * 工作台保活、任务线程、版本记录等）。 */
        final Context appCtx = app;
        new Thread(() -> runDeferredInit(appCtx), "deferred-init").start();
    }

    /** 沙盒 + agent 初始化（需要 VDSK1 key；幂等；**不联网**，只用本地缓存的 key）。
     *  返回是否已就绪；key 缺失返回 false（调用方在后台 fetchNow 之后重试）。 */
    public static synchronized boolean ensureSandbox(Context app) {
        if (sSandboxReady) return true;
        String key = SdkLicense.load(app);
        if (key == null || key.trim().isEmpty()) return false;
        com.sanbuff.Sdk.SandboxConfig sandboxCfg = new com.sanbuff.Sdk.SandboxConfig();
        sandboxCfg.sdkKey = key.trim();
        com.sanbuff.Sdk.initSandbox(app, sandboxCfg);
        sHost = new VdeskAgentHost(app);
        VdeskBrowserHost browser = new VdeskBrowserHost();
        com.sanbuff.Sdk.AgentConfig agentCfg = new com.sanbuff.Sdk.AgentConfig();
        agentCfg.promptProvider = new VdeskAgentPrompts();
        agentCfg.modelClient = new VdeskModelClient(app);
        agentCfg.host = sHost;
        agentCfg.commandRouter = new VdeskCommandRouter();
        agentCfg.appDirectory = new VdeskAppDirectory();
        agentCfg.pluginClient = new PluginMcpClient(app);
        agentCfg.gatewayHandler = new AgentHostBridge(app, sHost, browser);
        com.sanbuff.Sdk.initAgent(app, agentCfg);
        sSandboxReady = true;
        try { com.sanbuff.Sdk.reloadPlugins(); } catch (Throwable ignored) { }
        return true;
    }

    public static boolean isSandboxReady() { return sSandboxReady; }

    /** 登录成功后调用（LoginActivity）：后台拿 key 并初始化沙盒。 */
    public static void onLoggedIn() {
        final Context app = sApp;
        if (app == null) return;
        new Thread(() -> {
            try { SdkLicense.fetchNow(app, 5000); } catch (Throwable ignored) { }
            try { ensureSandbox(app); } catch (Throwable ignored) { }
        }, "license-login").start();
    }

    /** 首帧不依赖的初始化：全部从 onCreate 主线程挪到这里（按原顺序执行）。 */
    private static void runDeferredInit(final Context app) {
        /* 授权 key 刷新（已有文件且过 12h 也会更新）；拿到后若沙盒还没初始化则补初始化。 */
        try { SdkLicense.fetchNow(app, 5000); } catch (Throwable ignored) { }
        if (!sSandboxReady) {
            try { ensureSandbox(app); } catch (Throwable ignored) { }
        }
        /* 宿主统一 HTTP 网关常驻（固定冷门端口；agent 路由 + 宿主注册路由如文件服务）。
         * 无 key 时 ensureAgent 内部会后台拉 key 后再起网关。 */
        try { ensureAgent(); } catch (Throwable ignored) { }
        try {
            if (!sSettingsRouteRegistered) {
                sSettingsRouteRegistered = true;
                AgentGateway.registerHandlerRoute("*", "/settings",
                        new com.sanbuff.vdesk.agent.VdeskSettingsHttp(app));
                AgentGateway.setRouteTitle("/settings", "设置");
            }
        } catch (Throwable ignored) { }
        try { ChromiumSslDb.warmUpAsync(app); } catch (Throwable ignored) { }
        try { WebFpInjector.start(app); } catch (Throwable ignored) { }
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
        try { com.sanbuff.vdesk.diagnostic.RemoteDiag.start(app); } catch (Throwable ignored) { }
        /* VIP 云端通道（MQTT，与上面的 WSS 并存）：files/diag/mqtt.json 存在且 enabled 才启动。 */
        try { com.sanbuff.vdesk.diagnostic.DiagMqtt.start(app); } catch (Throwable ignored) { }
        /* 后台保活按模式启停：PC 控制台；VIP 脱离 AI 控制台。浮窗/AI 控制台不重复起。 */
        try {
            WorkbenchMode.addListener((from, to) -> CloudLinkService.refresh(app));
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .post(() -> {
                        try { CloudLinkService.refresh(app); } catch (Throwable ignored) { }
                    });
        } catch (Throwable ignored) { }
        /* 显式声明 delegate:["vector"] 时，KB 检索委托云端 Qdrant；未声明保持本地路径。 */
        try { applyCloudDelegates(); } catch (Throwable ignored) { }
        try { TaskWorker.start(app); } catch (Throwable ignored) { }
    }

    public static CloudVector cloudVector() { return sCloudVector; }

    /** 按 mqtt.json 的 delegate 安装/卸载云端委托（运行期开关切换云端通道后调用）。 */
    public static void applyCloudDelegates() {
        boolean vector = com.sanbuff.vdesk.diagnostic.DiagMqtt.delegates("vector");
        boolean memory = com.sanbuff.vdesk.diagnostic.DiagMqtt.delegates("memory");
        sCloudVector = vector ? new CloudVector() : null;
        AgentRuntime.installMemoryCloud(memory ? new CloudMemory() : null);
    }

    /** VIP 账号判定：登录态 + 角色（svip_operator 继承 VIP；svip_developer 角色已取消）。 */
    public static boolean isVipAccount(Context c) {
        if (c == null || AuthStore.uid(c).isEmpty()) return false;
        String role = AuthStore.role(c);
        return "vip".equals(role) || "svip_operator".equals(role)
                || "admin".equals(role);
    }

    /** 域名迁移（只执行一次）：后端地址从旧 www.sanbuff.* 切到 api.sanbuff.com。 */
    private static void migrateDomainApi(Context c) {
        java.io.File marker = new java.io.File(c.getFilesDir(), ".domain_api_migrated");
        if (marker.exists()) return;
        boolean changed = rewriteApiHost(new java.io.File(c.getFilesDir(), "agent_source.json"));
        java.io.File mq = new java.io.File(new java.io.File(c.getFilesDir(), "diag"),
                "mqtt.json");
        boolean mqChanged = rewriteApiHost(mq);
        if (changed || mqChanged) {
            /* 旧 MQTT 连接是旧集群的凭据，删除后让 ensureChannel 重新签发 api 凭据 */
            if (changed && mq.exists()) mq.delete();
        }
        try {
            marker.createNewFile();
        } catch (Throwable ignored) {
        }
    }

    private static boolean rewriteApiHost(java.io.File f) {
        try {
            if (!f.isFile()) return false;
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            in.close();
            String s = new String(b, 0, n, "UTF-8");
            if (!s.contains("www.sanbuff.cn") && !s.contains("www.sanbuff.com")) return false;
            s = s.replace("www.sanbuff.cn", "api.sanbuff.com")
                    .replace("www.sanbuff.com", "api.sanbuff.com");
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
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 启动宿主统一 HTTP 网关（常驻：runDeferredInit 启动时调用；AI 页/浮窗/指令通道等处
     *  也会调，幂等）。需要沙盒就绪；无 key 时后台拿 key→初始化沙盒→再起网关。 */
    public static synchronized void ensureAgent() {
        if (sAgentStarted || sApp == null) return;
        if (!sSandboxReady) {
            /* 沙盒还没起（无 key）：后台拿 key → 初始化沙盒 → 再回来起网关，不阻塞调用方 */
            if (sLicensePending) return;
            sLicensePending = true;
            final Context app = sApp;
            new Thread(() -> {
                try {
                    SdkLicense.fetchNow(app, 5000);
                    ensureSandbox(app);
                } catch (Throwable ignored) {
                } finally {
                    sLicensePending = false;
                }
                ensureAgent();
            }, "license-agent").start();
            return;
        }
        sAgentStarted = true;
        int port = com.sanbuff.Sdk.ensureGateway(sApp);
        if (port > 0) VdeskAgentBootstrap.installCloud(sApp);
    }
}

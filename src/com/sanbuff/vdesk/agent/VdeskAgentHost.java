package com.sanbuff.vdesk.agent;

import com.sanbuff.vdesk.WorkbenchMode;
import com.sanbuff.vdesk.app.AppConfigFile;
import com.sanbuff.vdesk.app.AppInfo;
import com.sanbuff.vdesk.app.AppRepository;
import com.sanbuff.vdesk.cloud.ArtifactPusher;
import com.sanbuff.vdesk.cloud.FileHttpServer;

import com.sanbuff.sdk.virtual.fingerprint.DeviceProfileStore;


import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

import com.sanbuff.sdk.ai.agent.AgentRuntime;
import com.sanbuff.sdk.ai.platform.AgentController;
import com.sanbuff.sdk.ai.platform.AgentTargets;

/**
 * agent 框架的宿主实现：应用档案/拉起、抓包库、文件服务、WebView 求值。
 * 由 VApp 在主进程 onCreate 时注册。
 */
public final class VdeskAgentHost implements com.sanbuff.Sdk.Host {
    private final Context mCtx;

    public VdeskAgentHost(Context ctx) {
        mCtx = ctx.getApplicationContext();
    }

    @Override
    public String appLabel(String pkg, String profile) {
        try {
            java.util.List<AppInfo> apps = AppRepository.get().getApps();
            for (int i = 0; i < apps.size(); i++) {
                AppInfo a = apps.get(i);
                if (pkg.equals(a.packageName)) {
                    return (profile == null || profile.isEmpty())
                            ? a.label : a.aliasFor(profile);
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @Override
    public String appIndex() {
        try {
            StringBuilder sb = new StringBuilder();
            String prof = DeviceProfileStore.activeId();
            int n = 0;
            for (AppInfo a : AppRepository.get().getApps()) {
                if (n++ >= 20) break;
                sb.append(sb.length() > 0 ? "、" : "").append(a.aliasFor(prof))
                  .append("=").append(a.packageName);
            }
            return sb.length() == 0 ? ""
                    : "\n\n可用虚拟应用（打开用 vopen <包名> [设备id]）:\n" + sb;
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    public String openVirtualApp(String pkg, String profile) {
        if (profile == null || profile.isEmpty()) profile = "p0";   /* 未指定设备 → 默认 p0 */
        AppInfo app = null;
        try {
            for (AppInfo a : AppRepository.get().getApps()) {
                if (pkg.equals(a.packageName) || pkg.equalsIgnoreCase(a.label)) { app = a; break; }
            }
        } catch (Throwable ignored) {
        }
        if (app == null) return "ERR 未找到应用: " + pkg;
        if (app.apkPath == null || app.launcherClass == null)
            return "ERR 该应用缺少目标信息，请重新导入";
        /* 每 app 分配一个 act 池进程（同包名复用）：直接起 :stub1 会在 :stub1 已承载其它目标时
         * 被系统把旧 task 顶到前台（看到的是上一个 app）。池进程靠 StubActivity.onCreate 的
         * nativeAgentCapture 读 AGENT_BUNDLE，不依赖 :stub1 的 extras 路径。 */
        String stubActivity = "com.sanbuff.sdk.stub.StubActivity";
        int idx = 0;
        try {
            idx = com.sanbuff.sdk.virtual.VApp.nativeAllocateActIdx(app.packageName, profile);
        } catch (Throwable t) {
            android.util.Log.w("VDesk", "act 槽分配失败: " + t);
        }
        if (idx > 0) stubActivity = "com.sanbuff.sdk.stub.StubActivityAct" + idx;
        try {
            AppConfigFile.write(mCtx, app, profile);
        } catch (Throwable ignored) {
        }
        Intent i = new Intent();
        i.setComponent(new ComponentName("com.sanbuff.vdesk", stubActivity));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        i.putExtra("TARGET_CLASS", app.launcherClass);
        i.putExtra("TARGET_LABEL", app.aliasFor(profile));
        i.putExtra("TARGET_APK", app.apkPath);
        i.putExtra("TARGET_PACKAGE", app.packageName);
        i.putExtra("TARGET_APP_CLASS", app.applicationClass);
        i.putExtra("TARGET_NATIVE_DIR", app.nativeDir);
        i.putExtra("TARGET_PROFILE", profile);
        /* 手机 AI 工作台：目标缩小显示（半屏 dock=2，窗口/密度按 50%）；
         * 浮窗模式、PC 工作台：全屏 0（PC 工作台镜像 display 0，缩小窗在 PC 端就是半屏小窗）。 */
        i.putExtra("TARGET_FLOAT_MODE",
                (AgentDisplayMode.isFloat(mCtx) || WorkbenchMode.isPc()) ? 0 : 2);
        i.putExtra(AgentController.EXTRA_BUNDLE, AgentController.makeBundle());
        try {
            android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
            opts.setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY);
            mCtx.startActivity(i, opts.toBundle());
            AgentBrowserActivity.notifyTargetOpened(app.packageName, app.label, profile);
            String rd2 = AgentTargets.waitReady(AgentTargets.keyOf(app.packageName, profile),
                    app.launcherClass, 15000);
            return "OK 已启动 " + app.packageName + "（设备 " + profile + "，首屏 " + rd2 + "）";
        } catch (Throwable t) {
            return "ERR startActivity: " + t;
        }
    }

    @Override
    public String showBrowser() {
        AgentBrowserActivity.requestShowBrowser();
        return "OK 已切回浏览器";
    }

    @Override
    public String http(String args) {
        String rest = args == null ? "status" : args.trim();
        if (rest.startsWith("start")) {
            /* 端口统一走宿主网关 AgentGateway.PORT；旧参数忽略（兼容旧调用）。 */
            return FileHttpServer.start(mCtx, 0);
        }
        if (rest.startsWith("stop")) return FileHttpServer.stop();
        if (rest.startsWith("push")) {
            String name = rest.length() > 4 ? rest.substring(4).trim() : "";
            return ArtifactPusher.push(mCtx, name);
        }
        return FileHttpServer.status();
    }
}

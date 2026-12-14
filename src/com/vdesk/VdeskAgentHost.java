package com.vdesk;

import com.sanbuff.virtual.fingerprint.DeviceProfileStore;

import com.sanbuff.virtual.capture.CaptureRecorder;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

import com.sanbuff.ai.agent.AgentHost;
import com.sanbuff.ai.agent.AgentRuntime;
import com.sanbuff.ai.platform.AgentController;
import com.sanbuff.ai.platform.AgentTargets;

/**
 * agent 框架的宿主实现：应用档案/拉起、抓包库、文件服务、WebView 求值。
 * 由 VApp 在主进程 onCreate 时注册。
 */
public final class VdeskAgentHost implements AgentHost {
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
        int disp = EmbedLauncher.activeDisplay();
        if (disp <= 0) disp = EmbedLauncher.requestEmbed(profile, 1800);   /* 打开时才切屏，按目标档案尺寸 */
        if (disp > 0) {
            /* AI 页已切到虚拟显示模式：直接把目标启动到该 display，避免先在真机屏全屏。 */
            EmbedLauncher.launch(mCtx, app, profile, disp);
            EmbedLauncher.revealEmbed(app.packageName, app.label, profile);   /* 目标已启动：这时才显示面板 */
            String rd = AgentTargets.waitReady(AgentTargets.keyOf(app.packageName, profile),
                    app.launcherClass, 15000);
            return "OK 已启动 " + app.packageName + "（设备 " + profile + "，display " + disp
                    + "，首屏 " + rd + "）";
        }
        Intent i = new Intent();
        i.setComponent(new ComponentName("com.vdesk", "com.sanbuff.stub.StubActivity"));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        i.putExtra("TARGET_CLASS", app.launcherClass);
        i.putExtra("TARGET_APK", app.apkPath);
        i.putExtra("TARGET_PACKAGE", app.packageName);
        i.putExtra("TARGET_APP_CLASS", app.applicationClass);
        i.putExtra("TARGET_NATIVE_DIR", app.nativeDir);
        i.putExtra("TARGET_PROFILE", profile);
        i.putExtra(AgentController.EXTRA_BUNDLE, AgentController.makeBundle());
        try {
            mCtx.startActivity(i);
            String rd2 = AgentTargets.waitReady(AgentTargets.keyOf(app.packageName, profile),
                    app.launcherClass, 15000);
            return "OK 已启动 " + app.packageName + "（设备 " + profile + "，首屏 " + rd2 + "）";
        } catch (Throwable t) {
            return "ERR startActivity: " + t;
        }
    }

    @Override
    public String captureQuery(String args) {
        return CaptureRecorder.query(args == null ? "" : args);
    }

    @Override
    public String captureBody(String args) {
        return CaptureRecorder.body(args == null ? "" : args);
    }

    @Override
    public String http(String args) {
        String rest = args == null ? "status" : args.trim();
        if (rest.startsWith("start")) {
            int port = 8080;
            String ps = rest.length() > 5 ? rest.substring(5).trim() : "";
            if (!ps.isEmpty()) {
                try { port = Integer.parseInt(ps); } catch (Throwable ignored) { }
            }
            return FileHttpServer.start(mCtx, port);
        }
        if (rest.startsWith("stop")) return FileHttpServer.stop();
        if (rest.startsWith("push")) {
            String name = rest.length() > 4 ? rest.substring(4).trim() : "";
            return ArtifactPusher.push(mCtx, name);
        }
        return FileHttpServer.status();
    }
}

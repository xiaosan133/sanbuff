package com.vdesk;

import android.content.Context;
import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Intent;
import android.util.Log;
import com.sanbuff.ai.platform.AgentController;

/** 把目标应用启动到指定 display（走 act 池，每应用独立进程）。 */
final class EmbedLauncher {
    private static final String TAG = "EmbedLauncher";

    /** AI 页准备好的虚拟显示 id（<=0 = 当前不嵌入，vopen 走普通启动）。 */
    private static volatile int sActiveDisp = -1;
    private static volatile java.lang.ref.WeakReference<AgentBrowserActivity> sAct;
    static void setActiveDisplay(int id) { sActiveDisp = id; }
    static int activeDisplay() { return sActiveDisp; }

    /** 目标已启动：让 AI 页显示虚拟屏面板（此时显示内容已是目标）。 */
    static void revealEmbed(String pkg, String label, String profile) {
        AgentBrowserActivity a = sAct != null ? sAct.get() : null;
        if (a != null) a.runOnUiThread(() -> a.revealEmbedPane(pkg, label, profile));
    }

    static void bindActivity(AgentBrowserActivity a) { sAct = new java.lang.ref.WeakReference<>(a); }

    /** vopen 前调用：让 AI 页切到虚拟显示模式并等 displayId 就绪（异步 UI，最多等 timeoutMs）。
     *  返回 >0 = displayId；-1 = 不可用（无 AI 页 / 未授权 / 超时）⇒ 调用方回退普通启动。 */
    static int requestEmbed(String profile, long timeoutMs) {
        AgentBrowserActivity a = sAct != null ? sAct.get() : null;
        if (a == null || a.noEmbed()) return -1;   /* 抓包调试：不切虚拟屏 */
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final String prof = (profile == null || profile.isEmpty()) ? null : profile;
        a.beginEmbedRequest(latch, prof);
        a.runOnUiThread(() -> a.enterEmbedMode(prof));
        try { latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (Throwable ignored) { }
        int id = ProjectionHolder.displayId();
        return id > 0 ? id : -1;
    }

    /** 返回实际使用的 stub 组件名（便于日志/排查）。 */
    static String launch(Context a, AppInfo app, String profile, int displayId) {
        int idx = 0;
        try {
            idx = com.sanbuff.virtual.VApp.nativeAllocateActIdx(app.packageName, profile);
        } catch (Throwable t) {
            Log.w(TAG, "act 槽分配失败: " + t);
        }
        String stub = idx > 0 ? "com.sanbuff.stub.StubActivityAct" + idx
                : "com.sanbuff.stub.StubActivity";

        Intent i = new Intent();
        i.setComponent(new ComponentName("com.vdesk", stub));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        i.putExtra("TARGET_CLASS", app.launcherClass);
        i.putExtra("TARGET_LABEL", app.aliasFor(profile));
        i.putExtra("TARGET_APK", app.apkPath);
        i.putExtra("TARGET_PACKAGE", app.packageName);
        i.putExtra("TARGET_APP_CLASS", app.applicationClass);
        i.putExtra("TARGET_NATIVE_DIR", app.nativeDir);
        i.putExtra("TARGET_PROFILE", profile);
        i.putExtra("TARGET_DISPLAY", displayId);
        /* 带控制器 binder：池进程 StubActivity.onCreate 会交给引擎注册执行器。 */
        i.putExtra(AgentController.EXTRA_BUNDLE, AgentController.makeBundle());
        try {
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setLaunchDisplayId(displayId);
            a.startActivity(i, o.toBundle());
        } catch (Throwable t) {
            Log.e(TAG, "startActivity 失败: " + t);
            return stub + "（启动失败: " + t + "）";
        }
        Log.e(TAG, "launch " + app.packageName + " on display " + displayId
                + " via " + stub + " slot=" + idx);
        return stub;
    }

    private EmbedLauncher() {
    }
}

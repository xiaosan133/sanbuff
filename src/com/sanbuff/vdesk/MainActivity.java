package com.sanbuff.vdesk;

import com.sanbuff.vdesk.agent.AgentBrowserActivity;
import com.sanbuff.vdesk.agent.AgentChatActivity;
import com.sanbuff.vdesk.agent.AgentChatFloatService;
import com.sanbuff.vdesk.agent.AgentDisplayMode;
import com.sanbuff.vdesk.agent.AgentOverlayService;
import com.sanbuff.vdesk.agent.LlmConfig;
import com.sanbuff.vdesk.app.AppConfigFile;
import com.sanbuff.vdesk.app.AppConfigReceiver;
import com.sanbuff.vdesk.app.AppIcons;
import com.sanbuff.vdesk.app.AppInfo;
import com.sanbuff.vdesk.app.AppRepository;
import com.sanbuff.vdesk.app.PmBase;
import com.sanbuff.vdesk.cloud.AppUpdater;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.media.ProjectionHolder;
import com.sanbuff.vdesk.media.ProjectionService;
import com.sanbuff.vdesk.media.ScreenRecordService;
import com.sanbuff.vdesk.plugin.PluginClient;
import com.sanbuff.vdesk.plugin.PluginConfigActivity;
import com.sanbuff.vdesk.plugin.PluginDesktop;
import com.sanbuff.vdesk.plugin.WebTunnelActivity;
import com.sanbuff.vdesk.rental.RentalOverlayService;
import com.sanbuff.vdesk.rtc.PcWorkbenchActivity;
import com.sanbuff.vdesk.rtc.PcWorkbenchService;
import com.sanbuff.vdesk.ui.AddAppActivity;
import com.sanbuff.vdesk.ui.AliasEditActivity;
import com.sanbuff.vdesk.ui.DebugAuthUi;
import com.sanbuff.vdesk.ui.DeviceProfileActivity;
import com.sanbuff.vdesk.ui.LoginActivity;
import com.sanbuff.vdesk.ui.ModelConfigActivity;
import com.sanbuff.vdesk.ui.PermissionActivity;
import com.sanbuff.vdesk.ui.SettingsActivity;

import com.sanbuff.sdk.virtual.fingerprint.DeviceProfileStore;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.content.pm.PackageManager;


import android.graphics.drawable.Drawable;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import com.sanbuff.sdk.ai.platform.AgentController;

/** 虚拟桌面主界面：垂直滚动的图标网格 + 底部 Dock。 */
public class MainActivity extends Activity {

    /** 危险权限：授予 com.sanbuff.vdesk（host）后所有虚拟化子程序共享（同一 uid/进程）。 */
    public static final String[] PERMISSIONS = {
            android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.ACCESS_COARSE_LOCATION,
            android.Manifest.permission.CAMERA,
            android.Manifest.permission.READ_CONTACTS,
            android.Manifest.permission.READ_EXTERNAL_STORAGE,
            android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
            android.Manifest.permission.RECORD_AUDIO,
            android.Manifest.permission.WRITE_CALENDAR,
    };
    private static final int REQ_LAUNCH_PERM = 100;
    private static final int REQ_RECORD = 107;
    private static final int REQ_MODEL_CFG = 108;
    private static final int ACT_AI_OVERLAY = 1;
    private static final int ACT_PC_WORKBENCH = 2;

    /** 点击应用时的授权引导（危险权限 + 使用情况访问）开关。
     *  暂时禁用（2026-12-04）：点图标不再弹系统权限/引导弹窗，直接启动。
     *  恢复时改成 true，两处调用点（launchApp / onResume 续跑）一起生效。 */
    private static final boolean LAUNCH_PERM_GATE = false;

    /** 未授予的权限列表（避免对已授权权限重复弹窗）。 */
    public static String[] missingPermissions(android.app.Activity a) {
        java.util.List<String> m = new java.util.ArrayList<>();
        for (String p : PERMISSIONS) {
            if (a.checkSelfPermission(p) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                m.add(p);
            }
        }
        return m.toArray(new String[0]);
    }

    /** 是否已获得「使用情况访问」（GET_USAGE_STATS app-op）。
     *  这不是普通运行时权限、无法用 requestPermissions 申请，只能引导去系统设置页开启。
     *  WhatsApp 等应用会有后台线程调用 UsageStats，未授权时系统抛 SecurityException 打死线程
     *  （实测 → WaSharedHandlerThread looper is null → 进程 FATAL），所以并入首次使用授权引导。 */
    public static boolean hasUsageAccess(android.content.Context c) {
        try {
            android.app.AppOpsManager aom = (android.app.AppOpsManager)
                    c.getSystemService(android.content.Context.APP_OPS_SERVICE);
            if (aom == null) return false;
            int mode = aom.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(), c.getPackageName());
            return mode == android.app.AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) {
            return false;
        }
    }

    private GridView mGrid;
    private View mEmptyHint;
    private TextView mDeviceBadge;
    private AppInfo mPendingLaunch;
    private BroadcastReceiver mRecordRx;
    private boolean mKeyChecking;
    private int mPendingKeyAction;
    /** 应用图标缓存（键 = 包名）。 */
    private final LruCache<String, Drawable> mIconCache = new LruCache<>(64);
    /** 图标加载线程池：主线程只查缓存/占位，解析 APK 与资源加载都在后台
     *  （冷启动实测图标+APK 解析占首帧前 ~1.1s，全在主线程）。 */
    private final java.util.concurrent.ExecutorService mIconPool =
            java.util.concurrent.Executors.newFixedThreadPool(2);
    /** 正在加载的包名（防滚动时对同一格重复排队）。 */
    private final java.util.Set<String> mIconLoading =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    /** 首帧画完前先只显示占位图，避免图标解码线程 pool 抢首帧 CPU。 */
    private volatile boolean mAllowIconLoad;
    private ViewTreeObserver.OnDrawListener mFirstDrawListener;

    @Override
    protected void onDestroy() {
        if (mRecordRx != null) {
            try {
                unregisterReceiver(mRecordRx);
            } catch (Throwable ignored) {
            }
            mRecordRx = null;
        }
        super.onDestroy();
        mIconPool.shutdownNow();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        AppUpdater.checkAsync(this);

        handleDebugRelay(getIntent());

        mGrid = findViewById(R.id.grid);
        mEmptyHint = findViewById(R.id.emptyHint);
        mDeviceBadge = findViewById(R.id.deviceBadge);

        mDeviceBadge.setOnClickListener(v ->
                startActivity(new Intent(this, DeviceProfileActivity.class)));

        findViewById(R.id.btnEmptyAdd).setOnClickListener(v -> openAddApp());
        findViewById(R.id.btnAdd).setOnClickListener(v -> openAddApp());
        findViewById(R.id.btnProfile).setOnClickListener(v ->
                startActivity(new Intent(this, DeviceProfileActivity.class)));
        findViewById(R.id.btnSettings).setOnClickListener(v ->
                startActivity(new Intent(this, SettingsActivity.class)));
        findViewById(R.id.btnAgent).setOnClickListener(v -> toggleAgentOverlay());

        /* 录屏启停时刷新桌面内置插件图标（录屏 ↔ 停止录屏）。 */
        mRecordRx = new RecordStateRx(this);
        try {
            registerReceiver(mRecordRx,
                    new IntentFilter(ScreenRecordService.ACTION_STATE_CHANGED));
        } catch (Throwable ignored) {
        }
        /* 首帧绘制完成后再启动图标解码线程池/对账，避免抢首帧 CPU。 */
        mFirstDrawListener = new FirstDrawOnce(this);
        try {
            mGrid.getViewTreeObserver().addOnDrawListener(mFirstDrawListener);
        } catch (Throwable ignored) {
        }
        mGrid.postDelayed(() -> {
            if (!mAllowIconLoad) onFirstDraw();
        }, 800);
    }

    /** 首帧绘制完成：放开图标异步加载，并把启动对账放到首帧后。 */
    void onFirstDraw() {
        if (mAllowIconLoad) return;
        mAllowIconLoad = true;
        try {
            if (mFirstDrawListener != null && mGrid != null) {
                mGrid.getViewTreeObserver().removeOnDrawListener(mFirstDrawListener);
            }
        } catch (Throwable ignored) {
        }
        try {
            /* 首帧后异步填充桌面图标列表，并补上 badge / overlay 状态。 */
            if (mGrid != null) {
                mGrid.post(() -> {
                    /* 强制更新门 / PM 模板都不影响首帧，放到首帧后处理。 */
                    try { if (AppUpdater.gate(this)) return; } catch (Throwable ignored) { }
                    try { PmBase.ensure(getApplicationContext()); } catch (Throwable ignored) { }
                    try { buildGrid(); } catch (Throwable ignored) { }
                    try {
                        mDeviceBadge.setText("设备 " + DeviceProfileStore.get().getActive().id);
                    } catch (Throwable ignored) { }
                    try { RentalOverlayService.sync(getApplicationContext()); } catch (Throwable ignored) { }
                });
            }
        } catch (Throwable ignored) {
        }
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            try { AppConfigReceiver.reconcile(getApplicationContext()); } catch (Throwable ignored) { }
        }, 150);
    }

    /** 首帧 OnDrawListener（d8 约束：静态嵌套类）。 */
    private static final class FirstDrawOnce implements ViewTreeObserver.OnDrawListener {
        private final MainActivity mA;
        private boolean done;
        FirstDrawOnce(MainActivity a) { mA = a; }
        @Override public void onDraw() {
            if (done) return;
            done = true;
            mA.onFirstDraw();
        }
    }

    /** 调试转发（走 app 自己的 uid 启动非 exported 的浏览器页）：
     *  --es browser_exec "vopen <包名> [设备]" / --es browser_embed <包名> [--es browser_profile pN] */
    private void handleDebugRelay(Intent it) {
        try {
            boolean dbg = (getApplicationInfo().flags
                    & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            String be = dbg && it != null ? it.getStringExtra("browser_exec") : null;
            String bm = dbg && it != null ? it.getStringExtra("browser_embed") : null;
            String bs = dbg && it != null ? it.getStringExtra("browser_say") : null;
            String mt = dbg && it != null ? it.getStringExtra("mediatool_test") : null;
            String lp = dbg && it != null ? it.getStringExtra("plugin_test") : null;
            final String pi = dbg && it != null ? it.getStringExtra("plugin_install") : null;
            final String pr = dbg && it != null ? it.getStringExtra("plugin_remove") : null;
            if (pi != null && !pi.isEmpty()) {
                new Thread(() -> {
                    String r = PluginClient.install(getApplicationContext(), pi);
                    android.util.Log.i("PluginClient", "install " + pi + " -> " + r);
                }, "plugin-install").start();
            }
            if (pr != null && !pr.isEmpty()) {
                new Thread(() -> {
                    String r = "not found";
                    try {
                        org.json.JSONObject o = PluginClient.list(getApplicationContext());
                        org.json.JSONArray a = o.optJSONArray("plugins");
                        for (int i = 0; a != null && i < a.length(); i++) {
                            org.json.JSONObject p = a.optJSONObject(i);
                            if (p != null && pr.equals(p.optString("id"))) {
                                r = "remove=" + PluginClient.remove(getApplicationContext(), p);
                                break;
                            }
                        }
                    } catch (Throwable t) {
                        r = "ERR " + t;
                    }
                    android.util.Log.i("PluginClient", "remove " + pr + " -> " + r);
                }, "plugin-remove").start();
            }
            if (lp != null && !lp.isEmpty()) {
                try {
                    String r;
                    if (lp.equals("reload")) r = com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeReload();
                    else if (lp.equals("list")) r = com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeListTools(true);
                    else if (lp.startsWith("call|")) {
                        String[] p = lp.split("\\|", 3);
                        r = com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeCallTool(p[1], p.length > 2 ? p[2] : "{}");
                    } else if (lp.startsWith("schema|")) {
                        String[] p = lp.split("\\|", 3);
                        r = com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeUiSchema(p[1], p.length > 2 ? p[2] : "{}");
                    } else if (lp.startsWith("save|")) {
                        String[] p = lp.split("\\|", 5);
                        r = p.length >= 5 ? com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeSaveSettings(p[1], p[2], p[3], p[4])
                                : "ERR save format";
                    } else if (lp.startsWith("mcp|")) {
                        r = com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeMcp(lp.substring(4));
                    } else r = "ERR bad plugin_test";
                    android.util.Log.i("LuaPluginHost", "test " + lp + " -> " + r);
                } catch (Throwable t) {
                    android.util.Log.e("LuaPluginHost", "test err: " + t, t);
                }
            }
            android.util.Log.i("VDesk", "debug relay: dbg=" + dbg + " exec=" + be + " embed=" + bm);
            if (mt != null && !mt.isEmpty()) {
                final String spec = mt;
                new Thread(() -> {
                    String[] p = spec.split("\\|");
                    String r;
                    try {
                        org.json.JSONObject a = new org.json.JSONObject();
                        String tool;
                        if (p.length >= 3 && "lua".equals(p[0])) {
                            tool = "media.lua";
                            a.put("script", p.length > 4 ? p[4] : "");
                            a.put("input", p[1]);
                            a.put("outdir", p[2]);
                            if (p.length > 3 && !p[3].isEmpty()) a.put("logpath", p[3]);
                        } else if (p.length >= 3 && "thumb".equals(p[0])) {
                            tool = "media.thumb";
                            a.put("input", p[1]);
                            a.put("output", p[2]);
                            if (p.length > 3 && !p[3].isEmpty()) a.put("logpath", p[3]);
                        } else if (p.length >= 3) {
                            tool = "media.transcode";
                            a.put("input", p[1]);
                            a.put("output", p[2]);
                            if (p.length > 3 && !p[3].isEmpty()) a.put("logpath", p[3]);
                        } else {
                            tool = "";
                        }
                        r = tool.isEmpty() ? "ERR spec"
                                : com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeCallTool(tool, a.toString());
                    } catch (Throwable t) {
                        r = "ERR " + t;
                    }
                    android.util.Log.i("VdeskMediaTool", "test result=" + r);
                }, "mediatool-test").start();
            }
            if ((be == null || be.isEmpty()) && (bm == null || bm.isEmpty())
                    && (bs == null || bs.isEmpty())) return;
            Intent bi = new Intent(this, AgentBrowserActivity.class);
            if (be != null && !be.isEmpty()) bi.putExtra("exec", be);
            if (bm != null && !bm.isEmpty()) bi.putExtra("embed", bm);
            if (bs != null && !bs.isEmpty()) bi.putExtra("say", bs);
            String bp = it.getStringExtra("browser_profile");
            bi.putExtra("embed_profile", bp == null ? "" : bp);
            startActivity(bi);
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        android.util.Log.i("VDesk", "onNewIntent: " + intent);
        handleDebugRelay(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        AppUpdater.checkAsync(this);
        /* 首帧先画简单空容器：设备 badge / 图标列表 / overlay 同步都放到首帧后，避免首次加载阻塞首帧。 */
        if (mAllowIconLoad) {
            mDeviceBadge.setText("设备 " + DeviceProfileStore.get().getActive().id);
            buildGrid();
            RentalOverlayService.sync(this);
        }
        /* 从「使用情况访问」设置页返回：已授权且运行时权限齐全 → 继续刚才待启动的应用。 */
        if (mPendingLaunch != null && (!LAUNCH_PERM_GATE ||
                (missingPermissions(this).length == 0 && hasUsageAccess(this)))) {
            AppInfo app = mPendingLaunch;
            mPendingLaunch = null;
            launchApp(app);
        }
    }

    /** 直接进入导入页；二级菜单（手机导入 / 应用市场）已去掉。 */
    void openAddApp() {
        startActivity(new Intent(this, AddAppActivity.class));
    }

    /** AI 助手：按设置里的显示模式进入常规工作台或浮窗对话；未登录先跳登录页。 */
    void toggleAgentOverlay() {
        if (RentalOverlayService.activeMask(this) != 0) {
            Toast.makeText(this, RentalOverlayService.activeLabel(this)
                    + "运行中，请在顶部提示栏点停止", Toast.LENGTH_SHORT).show();
            return;
        }
        if (AuthStore.token(this).isEmpty()) {
            startActivity(new Intent(this, LoginActivity.class));
            return;
        }
        if (AgentDisplayMode.isWorkbench(this)) {
            if (AgentChatFloatService.RUNNING) {
                stopService(new Intent(this, AgentChatFloatService.class));
            }
            if (AgentOverlayService.RUNNING) {
                stopService(new Intent(this, AgentOverlayService.class));
            }
            startActivity(new Intent(this, AgentBrowserActivity.class));
            return;
        }
        if (AgentDisplayMode.isFloat(this)) {
            if (AgentChatFloatService.RUNNING) {
                stopService(new Intent(this, AgentChatFloatService.class));
                Toast.makeText(this, "AI 对话浮窗已关闭", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!AgentDisplayMode.canFloat(this)) {
                Toast.makeText(this, "浮窗模式需手动授权「显示在其他应用上层」",
                        Toast.LENGTH_LONG).show();
                try {
                    startActivity(new Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:" + getPackageName())));
                } catch (Throwable ignored) {
                }
                return;
            }
            if (AgentOverlayService.RUNNING) {
                stopService(new Intent(this, AgentOverlayService.class));
            }
            try {
                Intent svc = new Intent(this, AgentChatFloatService.class);
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                else startService(svc);
                Toast.makeText(this, "AI 对话浮窗已开启", Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
                Toast.makeText(this, "开启失败: " + t, Toast.LENGTH_LONG).show();
            }
            return;
        }
        /* 常规模式（聊天页）：与浮窗模式互斥，进入前先关闭运行中的浮窗。 */
        if (AgentChatFloatService.RUNNING) {
            stopService(new Intent(this, AgentChatFloatService.class));
        }
        if (AgentOverlayService.RUNNING) {
            stopService(new Intent(this, AgentOverlayService.class));
        }
        /* 原 AI 助手工作台（AgentBrowserActivity）已废弃入口，保留类文件便于回退。 */
        startActivity(new Intent(this, AgentChatActivity.class));
    }

    /** 浮窗开关：需要 SYSTEM_ALERT_WINDOW（没授权就跳系统设置页）。 */
    void toggleOverlayInternal() {
        if (AgentOverlayService.RUNNING) {
            stopService(new Intent(this, AgentOverlayService.class));
            Toast.makeText(this, "浮窗已关闭", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!android.provider.Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请授予「悬浮窗」权限", Toast.LENGTH_LONG).show();
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Throwable ignored) {
            }
            return;
        }
        Intent svc = new Intent(this, AgentOverlayService.class);
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
        else startService(svc);
    }

    /** 点击图标：写入目标信息并启动 stub 进程运行虚拟应用。 */
    void launchApp(AppInfo app) {
        if (app.apkPath == null || app.launcherClass == null) {
            Toast.makeText(this, "该应用无目标信息，请重新导入", Toast.LENGTH_SHORT).show();
            return;
        }
        /* pathMode=系统路径 但应用已从本机卸载：业务策略在这里（目标进程只会拒绝启动）。
         * 不静默改用户选择：提示后由用户决定是否改用虚拟路径。 */
        if (app.pathMode == AppInfo.PATH_SYSTEM
                && !AppConfigFile.installed(this, app.packageName)) {
            app.sysMissing = true;
            AppRepository.get().persist();
            new AlertDialog.Builder(this)
                    .setTitle("应用已卸载")
                    .setMessage("「" + app.aliasFor(
                            com.sanbuff.sdk.virtual.fingerprint.DeviceProfileStore.activeId())
                            + "」已从本机卸载，系统路径不可用。\n\n是否改用虚拟路径启动？")
                    .setPositiveButton("用虚拟路径", (d, w) -> {
                        app.pathMode = AppInfo.PATH_VIRTUAL_FAKE;
                        app.sysMissing = false;
                        AppRepository.get().persist();
                        AppConfigFile.write(this, app);
                        launchApp(app);
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        if (app.pathMode == AppInfo.PATH_SYSTEM && app.sysMissing) {
            app.sysMissing = false;     /* 已安装：顺手清掉过期标记 */
            AppRepository.get().persist();
        }
        /* 目标应用声明了、但宿主尚未授权的项：先跳授权管理页，授权后再点图标启动。 */
        java.util.List<String> needPerms = PermissionActivity.missingForApp(this, app.apkPath);
        if (!needPerms.isEmpty()) {
            StringBuilder sb = new StringBuilder("「")
                    .append(app.aliasFor(com.sanbuff.sdk.virtual.fingerprint
                            .DeviceProfileStore.activeId()))
                    .append("」需要先授权：");
            for (int i = 0; i < needPerms.size(); i++) {
                if (i > 0) sb.append("、");
                sb.append(needPerms.get(i));
            }
            Toast.makeText(this, sb.toString(), Toast.LENGTH_LONG).show();
            Intent pi = new Intent(this, PermissionActivity.class);
            pi.putExtra(PermissionActivity.EXTRA_TARGET_PKG, app.packageName);
            pi.putExtra(PermissionActivity.EXTRA_TARGET_APK, app.apkPath);
            pi.putExtra(PermissionActivity.EXTRA_TARGET_LABEL, app.aliasFor(
                    com.sanbuff.sdk.virtual.fingerprint.DeviceProfileStore.activeId()));
            startActivity(pi);
            return;
        }
        if (LAUNCH_PERM_GATE) {
            /* 启动前补授权：部分授权可能仅本次有效/被撤销。缺则先请求，结果回调后再启动。 */
            String[] missing = missingPermissions(this);
            if (missing.length > 0) {
                mPendingLaunch = app;
                requestPermissions(missing, REQ_LAUNCH_PERM);
                return;
            }
            /* 「使用情况访问」是 app-op，不能走 requestPermissions，只能引导去系统设置开。 */
            if (!hasUsageAccess(this)) {
                mPendingLaunch = app;
                new AlertDialog.Builder(this)
                        .setTitle("需要「使用情况访问」")
                        .setMessage("部分应用（如 WhatsApp）登录/运行依赖「使用情况访问」。"
                                + "请在设置中为本应用开启后返回，会自动继续启动。")
                        .setPositiveButton("去设置", (d, w) -> {
                            try {
                                startActivity(new Intent(
                                        android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS));
                            } catch (Throwable ignored) {
                            }
                        })
                        .setNegativeButton("取消", (d, w) -> mPendingLaunch = null)
                        .show();
                return;
            }
        }
        doLaunch(app);
    }

    private void doLaunch(AppInfo app) {
        /* 多 app 并存：从闲置 actstub 池分配一个进程作为该 app 的虚拟主进程
         * （每 app 一进程，可同时运行多个；act 池只按包名单实例复用）。
         * 分配失败回退 :stub1。 */
        /* 生效档案 id：池分配与启动 Intent 都要带 —— 档案 id 跟目标信息走同一套通道
         * （act 池走 provider 槽，:stub1 走 Intent extras）。 */
        String profile = com.sanbuff.sdk.virtual.fingerprint.DeviceProfileStore.activeId();
        /* 槽分配走普通 JNI（nativeAllocateActIdx → pool_core_allocate，池状态在 shm）。返回 0 = 没槽 → :stub1。 */
        /* agent 会话同样走 act 池：池进程的 StubActivity.onCreate 会调 nativeAgentCapture
         * 读 AGENT_BUNDLE（不再强制 :stub1 单目标）。 */
        boolean agentMode = AgentOverlayService.RUNNING;
        int idx = 0;
        try {
            idx = com.sanbuff.sdk.virtual.VApp.nativeAllocateActIdx(app.packageName, profile);
        } catch (Throwable t) {
            android.util.Log.w("VDesk", "act 槽分配失败: " + t);
        }
        String stubActivity = (idx > 0)
                ? "com.sanbuff.sdk.stub.StubActivityAct" + idx
                : "com.sanbuff.sdk.stub.StubActivity";
        /* 目标信息就靠这几个 extras 传进去（不再写 files/target.info）：
         * 池进程走 provider 槽，拿不到槽时（回退到 :stub1）由引擎从首个
         * EXECUTE_TRANSACTION 的 Intent 里读 —— 见 hbind_exec.c。 */
        Intent intent = new Intent();
        intent.setComponent(new ComponentName("com.sanbuff.vdesk", stubActivity));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra("TARGET_CLASS", app.launcherClass);
        /* 首屏（StubActivity 的过渡页）要显示目标应用名 —— 给成**桌面显示的那个名字**
         * （含别名），不然改过别名的应用在首屏会突然变回原名。 */
        intent.putExtra("TARGET_LABEL", app.aliasFor(profile));
        intent.putExtra("TARGET_APK", app.apkPath);
        intent.putExtra("TARGET_PACKAGE", app.packageName);
        intent.putExtra("TARGET_APP_CLASS", app.applicationClass);
        intent.putExtra("TARGET_NATIVE_DIR", app.nativeDir);
        intent.putExtra("TARGET_PROFILE", profile);
        if (agentMode) {
            /* 引擎在目标进程注册执行器，浮窗随后就能下发命令。 */
            intent.putExtra(AgentController.EXTRA_BUNDLE, AgentController.makeBundle());
        }
        /* 引擎配置必须先落盘：重定向引擎在目标进程的 JNI_OnLoad 里就要选定（池进程靠
         * shm 槽拿包名后读 files/appcfg/<pkg>.cfg）。这里顺带刷新 sys 路径（安装目录哈希
         * 会随系统更新变化）。失败只会让引擎用默认值，不阻塞启动。 */
        AppConfigFile.write(this, app);
        /* 显式指定默认屏：该 app 的槽进程若还在跑，它的 task 可能停在 AI 页嵌入用的
         * 虚拟屏上（MediaProjection display）。不带 display 时 ATM 会沿用 task 所在屏
         * ⇒ 从桌面点图标"没反应"（目标在不可见的虚拟屏上 resume）。带 0 会把 task
         * 搬回真实屏。 */
        android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
        opts.setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY);
        startActivity(intent, opts.toBundle());
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LAUNCH_PERM && mPendingLaunch != null) {
            AppInfo app = mPendingLaunch;
            mPendingLaunch = null;
            launchApp(app);   /* 再走一遍前置校验（可能还缺「使用情况访问」） */
        }
    }

    /** 长按图标弹出菜单：应用设置 / 卸载。 */
    void showAppMenu(View anchor, AppInfo app) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, "应用设置");
        menu.getMenu().add(0, 2, 0, "卸载");
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                Intent i = new Intent(this, AliasEditActivity.class);
                i.putExtra("packageName", app.packageName);
                i.putExtra("label", app.label);
                startActivity(i);
            } else {
                removeApp(app);
            }
            return true;
        });
        menu.show();
    }

    /** 卸载：确认后从桌面移除（持久化）。 */
    void removeApp(AppInfo app) {
        new AlertDialog.Builder(this)
                .setTitle("卸载应用")
                .setMessage("从虚拟桌面移除「" + app.label + "」？")
                .setPositiveButton("移除", (dialog, which) -> {
                    AppRepository.get().remove(app.packageName);
                    buildGrid();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 网格内容：空则显示引导块，否则铺图标（GridView 自己垂直滚动）。 */
    private void buildGrid() {
        List<AppInfo> apps = AppRepository.get().getApps();
        List<PluginDesktop.Item> plugins = PluginDesktop.list(this);
        ArrayList<Object> entries = new ArrayList<>();
        entries.addAll(apps);
        entries.addAll(plugins);
        boolean empty = entries.isEmpty();
        mEmptyHint.setVisibility(empty ? View.VISIBLE : View.GONE);
        mGrid.setVisibility(empty ? View.GONE : View.VISIBLE);
        if (empty) mAllowIconLoad = true;
        if (!empty) {
            mGrid.setAdapter(new AppGridAdapter(this, entries));
        }
    }

    /** 桌面插件入口统一校验登录态（插件可能涉及通道费/积分结算）。 */
    boolean requirePluginLogin() {
        if (!AuthStore.uid(this).isEmpty() && !AuthStore.token(this).isEmpty()) return true;
        Toast.makeText(this, "使用插件需要先登录", Toast.LENGTH_SHORT).show();
        startActivity(new Intent(this, LoginActivity.class));
        return false;
    }

    /** 点击桌面插件图标：进入插件个性化设置页。 */
    void openPluginConfig(PluginDesktop.Item p) {
        Intent i = new Intent(this, PluginConfigActivity.class);
        i.putExtra("plugin", p.id);
        i.putExtra("name", p.name);
        startActivity(i);
    }

    /** 按插件 manifest 的 activity 字段选择容器；未指定默认走 PluginConfigActivity。 */
    void openPluginEntry(PluginDesktop.Item p) {
        String act = p.activity == null ? "" : p.activity.trim();
        if (act.isEmpty()
                || "webview".equalsIgnoreCase(act)
                || "plugin_config".equalsIgnoreCase(act)
                || "PluginConfigActivity".equalsIgnoreCase(act)
                || "com.sanbuff.vdesk.plugin.PluginConfigActivity".equals(act)) {
            openPluginConfig(p);
            return;
        }
        if ("web_tunnel".equalsIgnoreCase(act)
                || "WebTunnelActivity".equalsIgnoreCase(act)
                || "com.sanbuff.vdesk.plugin.WebTunnelActivity".equals(act)) {
            Intent i = new Intent(this, WebTunnelActivity.class);
            i.putExtra("plugin_id", p.id);
            startActivity(i);
            return;
        }
        android.util.Log.w("VDesk", "unknown plugin activity: " + act + " for " + p.id);
        openPluginConfig(p);
    }

    /** 桌面内置插件「远程调试」：直接弹口令输入框。 */
    void openRemoteDebug() {
        DebugAuthUi.show(this, null, null);
    }

    /** 桌面内置插件「录屏」：录制中点击停止保存，否则请求录屏授权并启动。 */
    void openScreenRecord() {
        if (ScreenRecordService.isRecording()) {
            try {
                startService(new Intent(this, ScreenRecordService.class)
                        .setAction(ScreenRecordService.ACTION_STOP));
            } catch (Throwable t) {
                android.util.Log.e("VDeskRec", "停止录屏失败: " + t);
            }
            String p = ScreenRecordService.lastPath();
            Toast.makeText(this, p == null || p.isEmpty()
                    ? "录屏已停止" : ("录屏已保存：" + p), Toast.LENGTH_LONG).show();
            return;
        }
        if (ProjectionHolder.hasProjection()) {
            Intent rec = new Intent(this, ScreenRecordService.class)
                    .setAction(ScreenRecordService.ACTION_START)
                    .putExtra(ScreenRecordService.EXTRA_OUTPUT,
                            ScreenRecordService.newOutputPath(this));
            try {
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(rec);
                else startService(rec);
                Toast.makeText(this, "已开始录屏（复用授权）", Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
                Toast.makeText(this, "启动录屏失败: " + t, Toast.LENGTH_LONG).show();
            }
            return;
        }
        android.media.projection.MediaProjectionManager mpm =
                (android.media.projection.MediaProjectionManager)
                        getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            Toast.makeText(this, "系统不支持录屏授权", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            Intent ps = new Intent(this, ProjectionService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(ps);
            else startService(ps);
        } catch (Throwable t) {
            android.util.Log.w("VDeskRec", "起 ProjectionService 失败: " + t);
        }
        try {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_RECORD);
        } catch (Throwable t) {
            android.util.Log.e("VDeskRec", "拉起录屏授权失败: " + t);
            Toast.makeText(this, "拉起录屏授权失败: " + t, Toast.LENGTH_LONG).show();
        }
    }

    /** 桌面内置插件「AI 对话浮窗」：开启/关闭悬浮窗版对话页。 */
    void openAiChatFloat() {
        if (AgentChatFloatService.RUNNING) {
            stopService(new Intent(this, AgentChatFloatService.class));
            Toast.makeText(this, "AI 对话浮窗已关闭", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!android.provider.Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请授予「悬浮窗」权限", Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName())));
            } catch (Throwable ignored) {
            }
            return;
        }
        Intent svc = new Intent(this, AgentChatFloatService.class);
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
            Toast.makeText(this, "AI 对话浮窗已开启", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "开启失败: " + t, Toast.LENGTH_LONG).show();
        }
    }

    /** 桌面内置插件「AI 浮窗」：开启前校验登录（外层）+ LLM Key；运行中点击关闭。 */
    void openAiOverlay() {
        if (AgentOverlayService.RUNNING) {
            stopService(new Intent(this, AgentOverlayService.class));
            Toast.makeText(this, "AI 浮窗已关闭", Toast.LENGTH_SHORT).show();
            return;
        }
        if (RentalOverlayService.activeMask(this) != 0) {
            Toast.makeText(this, RentalOverlayService.activeLabel(this)
                    + "运行中，请先在顶部提示栏点停止", Toast.LENGTH_SHORT).show();
            return;
        }
        requireLlmKeyThen(ACT_AI_OVERLAY, true);
    }

    /** 桌面内置插件「PC 工作台」：开启前校验登录（外层）+ LLM Key；运行中点击退出。 */
    void openPcWorkbench() {
        if (WorkbenchMode.isPc() || PcWorkbenchService.isRunning()) {
            WorkbenchMode.enterPhone(this);
            RentalOverlayService.sync(this);
            Toast.makeText(this, "已退出 PC 工作台", Toast.LENGTH_SHORT).show();
            return;
        }
        requireLlmKeyThen(ACT_PC_WORKBENCH, true);
    }

    /** 校验 LLM Key：云端 Agent 已开启时跳过；失败跳模型配置页。 */
    void requireLlmKeyThen(final int action, final boolean allowOpen) {
        if (mKeyChecking) return;
        if (LlmConfig.cloudAgent(this)) {
            runKeyAction(action);
            return;
        }
        org.json.JSONObject cfg = LlmConfig.read(this);
        final String base = LlmConfig.base(cfg);
        final String model = LlmConfig.model(cfg);
        final String key = LlmConfig.key(cfg);
        if (base.isEmpty() || model.isEmpty() || key.isEmpty()) {
            Toast.makeText(this, "请先配置模型 Key（或开启云端 Agent）",
                    Toast.LENGTH_LONG).show();
            if (allowOpen) openModelConfigFor(action);
            return;
        }
        mKeyChecking = true;
        Toast.makeText(this, "正在校验模型 Key…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final String r = LlmConfig.validate(base, key, model);
            runOnUiThread(() -> {
                mKeyChecking = false;
                if (isFinishing()) return;
                if ("ok".equals(r)) {
                    runKeyAction(action);
                } else {
                    Toast.makeText(this, "模型 Key 不可用：" + r, Toast.LENGTH_LONG).show();
                    if (allowOpen) openModelConfigFor(action);
                }
            });
        }, "llm-key-gate").start();
    }

    private void openModelConfigFor(int action) {
        mPendingKeyAction = action;
        startActivityForResult(new Intent(this, ModelConfigActivity.class), REQ_MODEL_CFG);
    }

    private void runKeyAction(int action) {
        if (action == ACT_AI_OVERLAY) startAiOverlayNow();
        else if (action == ACT_PC_WORKBENCH) startPcWorkbenchNow();
    }

    private void startAiOverlayNow() {
        if (AgentOverlayService.RUNNING) return;
        if (RentalOverlayService.activeMask(this) != 0) {
            Toast.makeText(this, RentalOverlayService.activeLabel(this)
                    + "运行中，请先在顶部提示栏点停止", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!android.provider.Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请授予「悬浮窗」权限", Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName())));
            } catch (Throwable ignored) {
            }
            return;
        }
        Intent svc = new Intent(this, AgentOverlayService.class);
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
        else startService(svc);
        Toast.makeText(this, "AI 浮窗已开启", Toast.LENGTH_SHORT).show();
    }

    private void startPcWorkbenchNow() {
        if (!android.provider.Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请授予「悬浮窗」权限", Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName())));
            } catch (Throwable ignored) {
            }
            return;
        }
        RentalOverlayService.stopOtherModes(this, RentalOverlayService.MODE_PC);
        startActivity(new Intent(this, PcWorkbenchActivity.class));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MODEL_CFG) {
            final int act = mPendingKeyAction;
            mPendingKeyAction = 0;
            if (act != 0) requireLlmKeyThen(act, false);
            return;
        }
        if (requestCode != REQ_RECORD) return;
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "未授权录屏", Toast.LENGTH_SHORT).show();
            return;
        }
        String path = ScreenRecordService.newOutputPath(this);
        Intent svc = new Intent(this, ScreenRecordService.class)
                .setAction(ScreenRecordService.ACTION_START)
                .putExtra(ScreenRecordService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(ScreenRecordService.EXTRA_DATA, data)
                .putExtra(ScreenRecordService.EXTRA_OUTPUT, path);
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
            Toast.makeText(this, "已开始录屏", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            android.util.Log.e("VDeskRec", "启动录屏失败: " + t);
            Toast.makeText(this, "启动录屏失败: " + t, Toast.LENGTH_LONG).show();
        }
    }

    /** 录屏状态变化广播（d8 约束：静态嵌套类）。 */
    private static final class RecordStateRx extends BroadcastReceiver {
        private final MainActivity mA;

        RecordStateRx(MainActivity a) {
            mA = a;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            mA.buildGrid();
        }
    }

    /** 网格适配器。图标按包名缓存：原来每格 getApplicationIcon 都过一次 PackageManager。 */
    private static class AppGridAdapter extends BaseAdapter {
        private final MainActivity mActivity;
        private final List<Object> mEntries;

        AppGridAdapter(MainActivity activity, List<Object> entries) {
            mActivity = activity;
            mEntries = entries;
        }

        @Override
        public int getCount() {
            return mEntries.size();
        }

        @Override
        public Object getItem(int position) {
            return mEntries.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            final View itemView = convertView != null ? convertView
                    : mActivity.getLayoutInflater().inflate(R.layout.item_app, parent, false);
            Object obj = getItem(position);
            TextView label = itemView.findViewById(R.id.appLabel);
            ImageView icon = itemView.findViewById(R.id.appIcon);
            TextView badge = itemView.findViewById(R.id.pluginBadge);
            if (obj instanceof PluginDesktop.Item) {
                final PluginDesktop.Item p = (PluginDesktop.Item) obj;
                label.setText(p.name);
                badge.setVisibility(View.VISIBLE);
                mActivity.bindPluginIcon(icon, p);
                itemView.setOnClickListener(v -> {
                    if (!mActivity.requirePluginLogin()) return;
                    if (PluginDesktop.BUILTIN_REMOTE_DEBUG.equals(p.id)) {
                        mActivity.openRemoteDebug();
                    } else if (PluginDesktop.BUILTIN_SCREEN_RECORD.equals(p.id)) {
                        mActivity.openScreenRecord();
                    } else if (PluginDesktop.BUILTIN_AI_OVERLAY.equals(p.id)) {
                        mActivity.openAiOverlay();
                    } else if (PluginDesktop.BUILTIN_PC_WORKBENCH.equals(p.id)) {
                        mActivity.openPcWorkbench();
                    } else {
                        mActivity.openPluginEntry(p);
                    }
                });
                itemView.setOnLongClickListener(null);
            } else {
                AppInfo app = (AppInfo) obj;
                String shown = app.aliasFor(DeviceProfileStore.get().getActive().id);
                label.setText(shown);
                badge.setVisibility(View.GONE);
                mActivity.bindIcon(icon, app);
                itemView.setOnClickListener(v -> mActivity.launchApp(app));
                itemView.setOnLongClickListener(v -> {
                    mActivity.showAppMenu(itemView, app);
                    return true;
                });
            }
            return itemView;
        }

    }

    /** 主线程只做缓存命中/占位；APK 解析与资源加载丢后台，回来后按 tag 校验再贴图。 */
    private void bindIcon(ImageView iv, AppInfo app) {
        final String pkg = app.packageName;
        iv.setTag(pkg);
        Drawable cached = mIconCache.get(pkg);
        if (cached != null) {
            iv.setImageDrawable(cached);
            return;
        }
        iv.setImageDrawable(getDrawable(android.R.drawable.sym_def_app_icon));
        if (!mAllowIconLoad) return;
        boolean submit;
        synchronized (mIconLoading) {
            submit = mIconLoading.add(pkg);
        }
        if (submit) mIconPool.execute(new IconLoadTask(this, app, iv, pkg));
    }

    /** 后台线程：真实安装包走 getApplicationIcon，虚拟目标从 target APK 资源取。 */
    private Drawable loadIconNow(AppInfo app) {
        try {
            return getPackageManager().getApplicationIcon(app.packageName);
        } catch (PackageManager.NameNotFoundException e) {
            Drawable d = AppIcons.fromApk(getPackageManager(), app.apkPath);
            if (d == null) {
                android.util.Log.w("VDeskIcon", app.packageName + " icon missing");
                d = getDrawable(android.R.drawable.sym_def_app_icon);
            }
            return d;
        } catch (Throwable t) {
            return getDrawable(android.R.drawable.sym_def_app_icon);
        }
    }

    /** 插件图标：从 manifest 同目录的 icon 文件加载，按路径+mtime 缓存。 */
    private void bindPluginIcon(ImageView iv, PluginDesktop.Item p) {
        if (p.iconRes != 0) {
            iv.setTag("builtin:" + p.id);
            iv.setImageDrawable(getDrawable(p.iconRes));
            return;
        }
        final String key = "plugin:" + p.id + ":"
                + new java.io.File(p.iconPath).lastModified();
        iv.setTag(key);
        Drawable cached = mIconCache.get(key);
        if (cached != null) {
            iv.setImageDrawable(cached);
            return;
        }
        iv.setImageDrawable(getDrawable(android.R.drawable.sym_def_app_icon));
        if (!mAllowIconLoad) return;
        boolean submit;
        synchronized (mIconLoading) {
            submit = mIconLoading.add(key);
        }
        if (submit) mIconPool.execute(new PluginIconLoadTask(this, p, iv, key));
    }

    private Drawable loadPluginIconNow(PluginDesktop.Item p) {
        try {
            android.graphics.Bitmap bm =
                    android.graphics.BitmapFactory.decodeFile(p.iconPath);
            if (bm != null) {
                return new android.graphics.drawable.BitmapDrawable(getResources(), bm);
            }
        } catch (Throwable ignored) {
        }
        return getDrawable(android.R.drawable.sym_def_app_icon);
    }

    /** 插件图标后台加载任务（d8 约束：静态嵌套类）。 */
    private static final class PluginIconLoadTask implements Runnable {
        private final MainActivity mA;
        private final PluginDesktop.Item mP;
        private final ImageView mIv;
        private final String mKey;
        PluginIconLoadTask(MainActivity a, PluginDesktop.Item p, ImageView iv, String key) {
            mA = a; mP = p; mIv = iv; mKey = key;
        }
        @Override public void run() {
            Drawable d = null;
            try { d = mA.loadPluginIconNow(mP); } catch (Throwable ignored) { }
            if (d != null) mA.mIconCache.put(mKey, d);
            mA.mIconLoading.remove(mKey);
            mA.runOnUiThread(new IconApplyTask(mKey, d, mIv));
        }
    }

    /** 后台加载任务（d8 约束：静态嵌套类）。 */
    private static final class IconLoadTask implements Runnable {
        private final MainActivity mA;
        private final AppInfo mApp;
        private final ImageView mIv;
        private final String mPkg;
        IconLoadTask(MainActivity a, AppInfo app, ImageView iv, String pkg) {
            mA = a; mApp = app; mIv = iv; mPkg = pkg;
        }
        @Override public void run() {
            Drawable d = null;
            try { d = mA.loadIconNow(mApp); } catch (Throwable ignored) { }
            if (d != null) mA.mIconCache.put(mPkg, d);
            mA.mIconLoading.remove(mPkg);
            mA.runOnUiThread(new IconApplyTask(mPkg, d, mIv));
        }
    }

    /** 回主线程贴图：视图已复用给别的包名就丢弃这次结果。 */
    private static final class IconApplyTask implements Runnable {
        private final String mPkg;
        private final Drawable mD;
        private final ImageView mIv;
        IconApplyTask(String pkg, Drawable d, ImageView iv) {
            mPkg = pkg; mD = d; mIv = iv;
        }
        @Override public void run() {
            if (mD == null || mIv == null) return;
            if (mPkg.equals(mIv.getTag())) mIv.setImageDrawable(mD);
        }
    }
}

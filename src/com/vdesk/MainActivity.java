package com.vdesk;

import com.sanbuff.virtual.fingerprint.DeviceProfileStore;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.content.pm.PackageManager;


import android.graphics.drawable.Drawable;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import com.sanbuff.ai.platform.AgentController;

/** 虚拟桌面主界面：垂直滚动的图标网格 + 底部 Dock。 */
public class MainActivity extends Activity {

    /** 危险权限：授予 com.vdesk（host）后所有虚拟化子程序共享（同一 uid/进程）。 */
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
    /** 应用图标缓存（键 = 包名）。 */
    private final LruCache<String, Drawable> mIconCache = new LruCache<>(64);
    /** 图标加载线程池：主线程只查缓存/占位，解析 APK 与资源加载都在后台
     *  （冷启动实测图标+APK 解析占首帧前 ~1.1s，全在主线程）。 */
    private final java.util.concurrent.ExecutorService mIconPool =
            java.util.concurrent.Executors.newFixedThreadPool(2);
    /** 正在加载的包名（防滚动时对同一格重复排队）。 */
    private final java.util.Set<String> mIconLoading =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mIconPool.shutdownNow();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        /* 强制更新门：缓存清单要求升级时，先跳更新页并结束本界面。 */
        if (AppUpdater.gate(this)) return;
        setContentView(R.layout.activity_main);
        AppUpdater.checkAsync(this);

        /* 主进程首次启动时生成 PM 基础模板（供所有目标应用共用；子进程只读）。
         * 参考 jni/common/mkarchive.c 与 PmBase 的说明。已生成且不过期时只做一次 stat。 */
        PmBase.ensure(this);

        /* 主进程可能被 force-stop 过（收不到包事件广播）：启动时对一次账，
         * 维护 pathMode=PATH_SYSTEM 应用的"已卸载"标记。 */
        try { AppConfigReceiver.reconcile(this); } catch (Throwable ignored) { }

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
            android.util.Log.i("VDesk", "debug relay: dbg=" + dbg + " exec=" + be + " embed=" + bm);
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
        mDeviceBadge.setText("设备 " + DeviceProfileStore.get().getActive().id);
        buildGrid();
        RentalOverlayService.sync(this);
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

    /** AI 助手：未登录先跳登录页；已登录进入内置浏览器。守护模式期间不可用。 */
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
        /* AI 浮窗与 AI 工作台互斥：进工作台即关掉浮窗。 */
        if (AgentOverlayService.RUNNING) {
            stopService(new Intent(this, AgentOverlayService.class));
        }
        startActivity(new Intent(this, AgentBrowserActivity.class));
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
                            com.sanbuff.virtual.fingerprint.DeviceProfileStore.activeId())
                            + "」已从本机卸载，系统路径不可用。\n\n是否改用虚拟路径启动？")
                    .setPositiveButton("用虚拟路径", (d, w) -> {
                        app.pathMode = AppInfo.PATH_VIRTUAL_REAL;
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
        String profile = com.sanbuff.virtual.fingerprint.DeviceProfileStore.activeId();
        /* 槽分配走普通 JNI（nativeAllocateActIdx → pool_core_allocate，池状态在 shm）。返回 0 = 没槽 → :stub1。 */
        /* agent 会话强制走 :stub1：AGENT_BUNDLE 只随启动 Intent 的 extras 送进去，
         * 池进程那条（provider 槽）拿不到 binder。代价是单目标，见计划。 */
        boolean agentMode = AgentOverlayService.RUNNING;
        int idx = 0;
        if (!agentMode) {
            try {
                idx = com.sanbuff.virtual.VApp.nativeAllocateActIdx(app.packageName, profile);
            } catch (Throwable t) {
                android.util.Log.w("VDesk", "act 槽分配失败: " + t);
            }
        }
        String stubActivity = (idx > 0)
                ? "com.sanbuff.stub.StubActivityAct" + idx
                : "com.sanbuff.stub.StubActivity";
        /* 目标信息就靠这几个 extras 传进去（不再写 files/target.info）：
         * 池进程走 provider 槽，拿不到槽时（回退到 :stub1）由引擎从首个
         * EXECUTE_TRANSACTION 的 Intent 里读 —— 见 hbind_exec.c。 */
        Intent intent = new Intent();
        intent.setComponent(new ComponentName("com.vdesk", stubActivity));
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
        boolean empty = apps.isEmpty();
        mEmptyHint.setVisibility(empty ? View.VISIBLE : View.GONE);
        mGrid.setVisibility(empty ? View.GONE : View.VISIBLE);
        if (!empty) {
            mGrid.setAdapter(new AppGridAdapter(this, apps));
        }
    }

    /** 网格适配器。图标按包名缓存：原来每格 getApplicationIcon 都过一次 PackageManager。 */
    private static class AppGridAdapter extends BaseAdapter {
        private final MainActivity mActivity;
        private final List<AppInfo> mApps;

        AppGridAdapter(MainActivity activity, List<AppInfo> apps) {
            mActivity = activity;
            mApps = apps;
        }

        @Override
        public int getCount() {
            return mApps.size();
        }

        @Override
        public Object getItem(int position) {
            return mApps.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            final View itemView = convertView != null ? convertView
                    : mActivity.getLayoutInflater().inflate(R.layout.item_app, parent, false);
            AppInfo app = (AppInfo) getItem(position);
            String shown = app.aliasFor(DeviceProfileStore.get().getActive().id);
            ((TextView) itemView.findViewById(R.id.appLabel)).setText(shown);
            mActivity.bindIcon((ImageView) itemView.findViewById(R.id.appIcon), app);
            itemView.setOnClickListener(v -> mActivity.launchApp(app));
            itemView.setOnLongClickListener(v -> {
                mActivity.showAppMenu(itemView, app);
                return true;
            });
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

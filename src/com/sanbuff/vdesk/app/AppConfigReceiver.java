package com.sanbuff.vdesk.app;

import com.sanbuff.vdesk.MainActivity;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 包事件 → 维护 pathMode=PATH_SYSTEM 的应用的"系统路径可用性"（业务策略在主进程）。
 *
 *  sys 路径本身是派生数据，不写进 cfg（目标进程启动时向真 PM 现查）；这里只决定
 *  "应用已卸载"要不要提给用户（AppInfo.sysMissing，启动前提示改用虚拟路径）。
 *  主进程被 force-stop 时收不到广播 ⇒ MainActivity 启动时再 reconcile 一次兜底。 */
public final class AppConfigReceiver extends BroadcastReceiver {
    private static final String TAG = "VDesk";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (ctx == null || intent == null || intent.getData() == null) return;
        String action = intent.getAction();
        String pkg = intent.getData().getSchemeSpecificPart();
        if (action == null || pkg == null || pkg.isEmpty()) return;
        /* 更新/覆盖安装会先发 REMOVED(REPLACING=true) —— 不算卸载。 */
        boolean replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false);
        if (Intent.ACTION_PACKAGE_REMOVED.equals(action) && replacing) return;

        boolean installed = !Intent.ACTION_PACKAGE_REMOVED.equals(action)
                && AppConfigFile.installed(ctx, pkg);

        AppRepository repo = AppRepository.get();
        boolean changed = false;
        for (AppInfo a : repo.getApps()) {
            if (!pkg.equals(a.packageName)) continue;
            if (a.pathMode != AppInfo.PATH_SYSTEM) continue;
            if (a.sysMissing != !installed) {
                a.sysMissing = !installed;
                changed = true;
            }
        }
        if (changed) repo.persist();
        Log.i(TAG, "AppConfigReceiver: " + action + " " + pkg
                + " installed=" + installed + " changed=" + changed);
    }

    /** 启动时对账：主进程可能被 force-stop 过、广播没收到。 */
    public static void reconcile(Context ctx) {
        if (ctx == null) return;
        AppRepository repo = AppRepository.get();
        boolean changed = false;
        for (AppInfo a : repo.getApps()) {
            boolean installed = AppConfigFile.installed(ctx, a.packageName);
            boolean missing = (a.pathMode == AppInfo.PATH_SYSTEM) && !installed;
            if (a.sysMissing != missing) {
                a.sysMissing = missing;
                changed = true;
            }
        }
        if (changed) repo.persist();
    }
}

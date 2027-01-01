package com.sanbuff.vdesk.app;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.drawable.Drawable;

/** 虚拟应用图标：没在系统真实安装的包，从 target APK 的 resources 里取 application icon。
 *  `pm.getApplicationIcon(pkg)` 只认真实安装记录，虚拟目标会走 NameNotFound → 统一默认图标。 */
public final class AppIcons {
    private AppIcons() {}

    /** 返回 null 表示该 APK 没有可用 icon（调用方回落默认图标）。 */
    public static Drawable fromApk(PackageManager pm, String apkPath) {
        if (pm == null || apkPath == null || apkPath.isEmpty()) return null;

        String pkg = null;
        int iconRes = 0;
        /* 先用轻量 manifest 解析：getPackageArchiveInfo 在进程内整包解析（实测 Discord
         * ~260ms/个），启动时逐个跑会拖慢首帧。probe 拿不到再回退 framework 解析。 */
        boolean fallback = true;
        ManifestFinder.ApkInfo info = ManifestFinder.probe(apkPath);
        if (info != null) {
            pkg = info.packageName;
            iconRes = info.iconRes;
        }
        if (pkg == null || iconRes == 0) {
            try {
                PackageInfo pi = pm.getPackageArchiveInfo(apkPath, 0);
                if (pi != null && pi.applicationInfo != null) {
                    if (pkg == null) pkg = pi.applicationInfo.packageName;
                    if (iconRes == 0) iconRes = pi.applicationInfo.icon;
                }
            } catch (Throwable ignored) {
            }
        }
        if (pkg == null || iconRes == 0) return null;

        try {
            /* packageName 只为 Resources 键；真正挂载的是 sourceDir/publicSourceDir，
             * getResourcesForApplication(ApplicationInfo) 支持未安装 APK。 */
            ApplicationInfo ai = new ApplicationInfo();
            ai.packageName = pkg;
            ai.sourceDir = apkPath;
            ai.publicSourceDir = apkPath;
            ai.icon = iconRes;
            Resources res = pm.getResourcesForApplication(ai);
            Drawable d = res.getDrawable(iconRes, null);
            if (fallback) {
                android.util.Log.i("VDeskIcon", pkg + " icon via manifest ("
                        + "0x" + Integer.toHexString(iconRes) + ")");
            }
            return d;
        } catch (Throwable t) {
            android.util.Log.w("VDeskIcon", "load " + pkg + " failed: " + t);
            return null;
        }
    }
}

package com.vdesk;

import com.sanbuff.virtual.fingerprint.DeviceProfileStore;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** 每应用引擎配置：`files/appcfg/<pkg>.cfg`。
 *
 *  这是引擎侧的**事实源**：重定向引擎必须在 JNI_OnLoad 里选定，那时 Java/Context/Intent
 *  extras 都还没有，只有这个小文件能早读（池进程靠 shm 槽拿到包名后按包名读它）。
 *  AppInfo.pathMode/redirectMode 是 UI 侧的展示与持久化，保存时同步写这里。 */
public final class AppConfigFile {
    private AppConfigFile() {}

    /** 本机已安装应用的 ApplicationInfo；未安装/取不到返回 null。 */
    public static ApplicationInfo installedInfo(Context ctx, String pkg) {
        try {
            return ctx.getPackageManager().getApplicationInfo(pkg, 0);
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    public static boolean installed(Context ctx, String pkg) {
        return installedInfo(ctx, pkg) != null;
    }

    public static File file(Context ctx, String pkg) {
        return new File(new File(ctx.getFilesDir(), "appcfg"), pkg + ".cfg");
    }

    /** 按 AppInfo 现状写 cfg（临时文件 + rename，避免引擎读到半截）。
     *  **sys_apk/sys_ndir 是派生数据，不再写**（安装目录 hash 随重装变化）：引擎在目标进程
     *  启动时向真 PM 现查。cfg 只保留用户意图（path_mode 等）；"卸载后怎么办"由主进程按
     *  包事件维护（AppInfo.sysMissing）并在启动前提示。 */
    public static synchronized void write(Context ctx, AppInfo app) {
        write(ctx, app, DeviceProfileStore.activeId());
    }

    /** profileId = 启动时生效的设备档案（宿主 CDP 注入器据此取对应设备的脚本）。 */
    public static synchronized void write(Context ctx, AppInfo app, String profileId) {
        if (ctx == null || app == null || app.packageName == null || app.packageName.isEmpty()) {
            return;
        }
        String body = "path_mode=" + app.pathMode + "\n"
                + "redirect=" + app.redirectMode + "\n"
                + "web_fp=" + (app.webFpEnabled ? 1 : 0) + "\n"
                + "use_loc=" + (app.useLocation ? 1 : 0) + "\n"
                + "use_proxy=" + (app.useProxy ? 1 : 0) + "\n"
                + "noverify=" + (app.noVerifyEnabled ? 1 : 0) + "\n"
                + "profile=" + (profileId == null ? "" : profileId) + "\n"
                /* 派生数据不落盘（引擎启动时现查）。保留键名只为格式兼容。 */
                + "sys_apk=\n"
                + "sys_ndir=\n";

        File f = file(ctx, app.packageName);
        File dir = f.getParentFile();
        if (dir != null && !dir.exists()) dir.mkdirs();
        File tmp = new File(f.getPath() + ".tmp");
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            } finally {
                out.close();
            }
            if (!tmp.renameTo(f)) {
                f.delete();
                tmp.renameTo(f);
            }
        } catch (IOException e) {
            android.util.Log.w("VDesk", "写 appcfg 失败 " + f + ": " + e.getMessage());
            tmp.delete();
        }
    }
}

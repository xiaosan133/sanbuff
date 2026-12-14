package com.vdesk;

import java.util.HashMap;
import java.util.Map;

/** 虚拟桌面上的一个应用条目。别名按虚拟设备（id）分别存储。 */
public class AppInfo {
    public final String packageName;
    public final String label;   // 应用原名
    private final Map<String, String> mAliases = new HashMap<>();

    // 目标可启动信息（与 minimal-apk TargetInfo 对齐）
    public String apkPath;           // 目标 APK：target_apk/<pkg>/base.apk
    public String launcherClass;     // MAIN/LAUNCHER Activity
    public String applicationClass;  // Application 类
    public String cacheDir;          // target_cache/<pkg>
    public String nativeDir;         // 解压 native lib 目录

    /* 应用设置（每应用一份，跨设备档案共用；与 files/appcfg/<pkg>.cfg 对应） */
    public static final int PATH_SYSTEM = 0;        // 设备已安装 APK 的真路径
    public static final int PATH_VIRTUAL_REAL = 1;  // vdesk 副本 target_apk 真路径
    public static final int PATH_VIRTUAL_FAKE = 2;  // PM 合成的 /data/app/<pkg>-1
    public static final int REDIRECT_PLT = 0;       // legacy seccomp profile + PLT 表
    public static final int REDIRECT_SECCOMP = 1;   // sc2（seccomp bpf）

    public int pathMode = PATH_VIRTUAL_REAL;
    public int redirectMode = REDIRECT_SECCOMP;

    /** pathMode=PATH_SYSTEM 时记录"本机已卸载"（主进程按包事件维护；启动前会提示改用虚拟路径）。
     *  sys 路径本身是派生数据，不在这里存 —— 由目标进程启动时向真 PM 现查。 */
    public boolean sysMissing;

    /** WebView 指纹：开启后才拦截 WebView renderer 的 bindService 并注入 JS 指纹脚本。 */
    public boolean webFpEnabled;

    /** 启动优化：跳过 ART 类校验（等价 -Xverify:none）。默认关；加固/畸形 dex 有运行期风险。 */
    public boolean noVerifyEnabled;

    /** 是否使用**设备档案**里的定位/代理（设备编辑页配置；每应用默认关）。 */
    public boolean useLocation;
    public boolean useProxy;

    public AppInfo(String packageName, String label) {
        this.packageName = packageName;
        this.label = label;
    }

    /** 指定虚拟设备（id）下的别名；未设置时返回原名。 */
    public String aliasFor(String profileId) {
        String a = mAliases.get(profileId);
        return (a != null && !a.trim().isEmpty()) ? a : label;
    }

    /** 设置指定设备（id）的别名；空值表示恢复原名。 */
    public void setAlias(String profileId, String alias) {
        if (alias == null || alias.trim().isEmpty()) {
            mAliases.remove(profileId);
        } else {
            mAliases.put(profileId, alias.trim());
        }
    }

    public Map<String, String> getAliases() {
        return mAliases;
    }
}

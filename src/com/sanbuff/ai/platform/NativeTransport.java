package com.sanbuff.ai.platform;

import android.os.IBinder;

/**
 * 主进程 → 目标进程执行器的 native 传输层。
 *
 * 执行器表、命令→事务码路由、transact 与回包（含共享内存 dump）都在
 * jni/agent/agent_hub.c；这里只做 JNI 声明。
 */
public final class NativeTransport {
    public static native void nativeSetExecutor(String key, IBinder b);

    public static native String nativeExec(String key, String cmd);

    /** source: 0=local 1=pc 2=debug 3=cloud（Lua 侧 SVIP 双门控用）。 */
    public static native String nativeExecAs(String key, String cmd, int source);

    /** 目标进程 pid（注册时 Binder.getCallingPid 记录）。 */
    public static native void nativeSetTargetPid(String key, int pid);

    /** 主进程读 /proc/<pid>/maps（真实视图；filter 为空返回全部）。 */
    public static native String nativeRealMaps(String key, String filter);

    public static native String nativeListTargets();

    public static native int[] nativeProfileMetrics(String profile);

    /* ---- agent 无 Android 依赖内核（目录/分级/会话/鉴权） ---- */
    public static native String nativeCatalogJson(String prefix);

    public static native String nativeCatalogToolsJson();

    public static native String nativeCatalogGroup(String head);

    public static native int nativeCapabilityLevel(String cmd);

    public static native boolean nativeIsDeveloperOnly(String cmd);

    public static native void nativeSessionRecord(String scope, String target,
                                                  String head, boolean ok,
                                                  int bytes, long ms, int depth);

    public static native String nativeSessionJson(String scope, int recent);

    public static native void nativeSessionClear(String scope);

    public static native String nativeAuthCheck(String cmd, int source,
                                                boolean vip, boolean developer,
                                                boolean debug, boolean tokenOk);

    public static native String nativeAgentPrompt(String kind);

    public static native String nativeActionCommand(String key, String arg);

    public static native int nativeCommandRole(String cmd);

    public static native boolean nativeMemorySkipped(String head);

    /** native-first 分发：返回 {status,out,route,why,level,dev} JSON。 */
    public static native String nativeDispatch(String cmd, String target,
                                               int source, boolean vip,
                                               boolean developer, boolean debug,
                                               boolean tokenOk, String scope);

    private NativeTransport() {
    }
}

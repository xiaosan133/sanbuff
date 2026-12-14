package com.sanbuff.ai.platform;

import android.os.IBinder;
import android.util.Log;

/**
 * 主进程侧的目标执行器表。
 *
 * key = "<pkg>#<profile>"（同一应用多设备可区分）；native 侧另有一张执行器表负责
 * 真正的 transact（见 NativeTransport）。
 */
public final class AgentTargets {
    private static final String TAG = "AgentHub";

    static final class Target {
        final String key, pkg, profile;
        IBinder exec;
        long lastUsed;
        int pid;

        Target(String key, String pkg, String profile) {
            this.key = key;
            this.pkg = pkg;
            this.profile = profile;
        }
    }

    private static final Object LOCK = new Object();
    private static final java.util.LinkedHashMap<String, Target> TARGETS =
            new java.util.LinkedHashMap<String, Target>();
    private static String sLastKey;
    /** execOn() 期间的目标 key；task/crawl 内部命令沿用它。 */
    private static final ThreadLocal<String> THREAD_KEY = new ThreadLocal<String>();

    public static boolean hasExecutor() {
        synchronized (LOCK) {
            return sLastKey != null && TARGETS.containsKey(sLastKey);
        }
    }

    public static String keyOf(String pkg, String profile) {
        if (pkg == null) pkg = "";
        if (profile == null || profile.isEmpty()) return pkg;
        return pkg + "#" + profile;
    }

    public static String lastKey() {
        synchronized (LOCK) {
            return sLastKey;
        }
    }

    public static String targetKey() {
        String k = THREAD_KEY.get();
        if (k != null && !k.isEmpty()) return k;
        return lastKey() == null ? "" : lastKey();
    }

    /** 当前线程是否已绑定目标（execOn / 顶层 exec 期间）。 */
    public static boolean threadScoped() {
        return THREAD_KEY.get() != null;
    }

    /** execOn() 用：设置/恢复线程内目标。 */
    public static String pushTarget(String key) {
        String prev = THREAD_KEY.get();
        THREAD_KEY.set(key == null ? "" : key);
        return prev;
    }

    public static void popTarget(String prev) {
        THREAD_KEY.set(prev);
    }

    /** 按 key / 包名 / 应用名解析目标；找不到或产生歧义返回 null。 */
    public static String resolveTarget(String token) {
        if (token == null || token.isEmpty()) return null;
        synchronized (LOCK) {
            if (TARGETS.containsKey(token)) return token;
            String only = null;
            int n = 0;
            for (Target t : TARGETS.values()) {
                if (token.equals(t.pkg)) {
                    only = t.key;
                    n++;
                }
            }
            if (n == 1) return only;
            n = 0;
            only = null;
            for (Target t : TARGETS.values()) {
                String label = labelOf(t.pkg, t.profile);
                if (label != null && label.equals(token)) {
                    only = t.key;
                    n++;
                }
            }
            return n == 1 ? only : null;
        }
    }

    /** 目标列表（给路由器/界面用）：[{id,pkg,profile,lastUsed,label}]。 */
    public static String targetsJson() {
        org.json.JSONArray arr = new org.json.JSONArray();
        synchronized (LOCK) {
            for (Target t : TARGETS.values()) {
                try {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("id", t.key);
                    o.put("pkg", t.pkg);
                    o.put("profile", t.profile == null ? "" : t.profile);
                    o.put("lastUsed", t.lastUsed);
                    String label = labelOf(t.pkg, t.profile);
                    if (label != null && !label.isEmpty()) o.put("label", label);
                    arr.put(o);
                } catch (Throwable ignored) {
                }
            }
        }
        return arr.toString();
    }

    private static AppDirectory sApps;

    /** 宿主注入应用档案查询；未注入时 label 统一为空（不猜）。 */
    static void installAppDirectory(AppDirectory apps) {
        sApps = apps;
    }

    static String labelOf(String pkg, String profile) {
        AppDirectory d = sApps;
        return d == null ? null : d.labelOf(pkg, profile);
    }

    /** 等目标首屏就绪（主进程内部用；agent 侧不再直接调用）。 */
    public static String waitReady(String key, String launcher, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        String last = "";
        while (System.currentTimeMillis() < end) {
            String r = NativeTransport.nativeExec(key, "ready");
            if (r != null && !r.startsWith("ERR")) {
                last = r;
                int a = r.indexOf("act:");
                int b = r.indexOf('|', a);
                String cls = a >= 0 ? r.substring(a + 4, b > 0 ? b : r.length()).trim() : "";
                int si = r.indexOf("slot=");
                int slot = si >= 0 ? atoiSafe(r.substring(si + 5), 0) : 0;
                boolean ready = slot > 0
                        || (!cls.isEmpty() && !cls.startsWith("com.sanbuff.stub."));
                if (ready) return "ready:" + (cls.isEmpty() ? ("slot=" + slot) : cls);
            }
            try { Thread.sleep(500); } catch (InterruptedException ignored) { }
        }
        return last.isEmpty() ? "timeout" : "loading(" + last + ")";
    }

    private static int atoiSafe(String s, int def) {
        try {
            int end = 0;
            while (end < s.length() && (Character.isDigit(s.charAt(end))
                    || (end == 0 && s.charAt(end) == '-'))) end++;
            return end == 0 ? def : Integer.parseInt(s.substring(0, end));
        } catch (Throwable t) {
            return def;
        }
    }

    public static String targetExec(String cmd) {
        String k = targetKey();
        String out = NativeTransport.nativeExec(k, cmd);
        if (out != null && "ERR transact".equals(out) && k != null && !k.isEmpty()) {
            synchronized (LOCK) {
                TARGETS.remove(k);
                if (k.equals(sLastKey)) sLastKey = null;
            }
        }
        return out;
    }

    /** 当前已注册的目标 key。 */
    public static String[] keys() {
        synchronized (LOCK) {
            return TARGETS.keySet().toArray(new String[0]);
        }
    }

    /** 强规则：有虚拟应用在前台 → 顶层命令默认发给它。 */
    public static String foregroundTarget() {
        String[] keys;
        synchronized (LOCK) {
            keys = TARGETS.keySet().toArray(new String[0]);
        }
        for (int i = 0; i < keys.length; i++) {
            String r = NativeTransport.nativeExec(keys[i], "focus");
            if ("1".equals(r)) return keys[i];
            if (r != null && r.startsWith("ERR transact")) {
                synchronized (LOCK) {
                    TARGETS.remove(keys[i]);
                    if (keys[i].equals(sLastKey)) sLastKey = null;
                }
            }
        }
        return null;
    }

    public static void onRegister(IBinder exec, String pkg, String profile, int pid) {
        String key = keyOf(pkg, profile);
        synchronized (LOCK) {
            Target t = TARGETS.get(key);
            if (t == null) {
                t = new Target(key, pkg, profile);
                TARGETS.put(key, t);
            }
            t.exec = exec;
            t.pid = pid;
            t.lastUsed = System.currentTimeMillis() / 1000;
            sLastKey = key;
        }
        NativeTransport.nativeSetExecutor(key, exec);
        NativeTransport.nativeSetTargetPid(key, pid);
        Log.e(TAG, "REGISTER key=" + key + " exec=" + exec + " pid=" + pid);
    }

    private AgentTargets() {
    }
}

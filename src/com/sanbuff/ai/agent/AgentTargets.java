package com.sanbuff.ai.agent;

/**
 * agent 侧的目标视图（只缓存主进程网关返回的目标，不持有 binder/执行器）。
 *
 * key = "<pkg>#<profile>"；执行一律交给 AgentTransport（主进程再分发）。
 * 缓存按传输的 scope 分域：云端多设备时各设备一份，互不覆盖。
 */
public final class AgentTargets {
    private static final long TTL_MS = 1000;

    static final class Target {
        final String key, pkg, profile, label;
        final long lastUsed;

        Target(String key, String pkg, String profile, String label, long lastUsed) {
            this.key = key;
            this.pkg = pkg;
            this.profile = profile;
            this.label = label;
            this.lastUsed = lastUsed;
        }
    }

    private static final class ScopeState {
        final java.util.LinkedHashMap<String, Target> cache =
                new java.util.LinkedHashMap<String, Target>();
        long refreshedAt;
        String lastKey;
    }

    private static final Object MAP_LOCK = new Object();
    private static final java.util.HashMap<String, ScopeState> SCOPES =
            new java.util.HashMap<String, ScopeState>();
    /** execOn() 期间的目标 key；task/crawl 内部命令沿用它。 */
    private static final ThreadLocal<String> THREAD_KEY = new ThreadLocal<String>();

    private static ScopeState scope() {
        String id = AgentRuntime.scope();
        synchronized (MAP_LOCK) {
            ScopeState s = SCOPES.get(id);
            if (s == null) {
                s = new ScopeState();
                SCOPES.put(id, s);
            }
            return s;
        }
    }

    public static boolean threadScoped() {
        return THREAD_KEY.get() != null;
    }

    public static String pushTarget(String key) {
        String prev = THREAD_KEY.get();
        THREAD_KEY.set(key == null ? "" : key);
        return prev;
    }

    public static void popTarget(String prev) {
        THREAD_KEY.set(prev);
    }

    public static String keyOf(String pkg, String profile) {
        if (pkg == null) pkg = "";
        if (profile == null || profile.isEmpty()) return pkg;
        return pkg + "#" + profile;
    }

    public static String targetKey() {
        String k = THREAD_KEY.get();
        if (k != null && !k.isEmpty()) return k;
        return lastKey();
    }

    public static String lastKey() {
        ScopeState s = scope();
        synchronized (s) {
            if (s.lastKey != null && s.cache.containsKey(s.lastKey)) return s.lastKey;
            ensureFresh(s, false);
            long best = -1;
            String key = "";
            for (Target t : s.cache.values()) {
                if (t.lastUsed >= best) {
                    best = t.lastUsed;
                    key = t.key;
                }
            }
            return key;
        }
    }

    public static boolean hasExecutor() {
        ScopeState s = scope();
        synchronized (s) {
            ensureFresh(s, false);
            return !s.cache.isEmpty();
        }
    }

    /** 按 key / 包名 / 应用名解析目标；找不到或歧义返回 null。 */
    public static String resolveTarget(String token) {
        if (token == null || token.isEmpty()) return null;
        ScopeState s = scope();
        synchronized (s) {
            String r = resolveLocked(s, token);
            if (r != null) return r;
            ensureFresh(s, true);          /* 可能是刚注册的，强制刷新一次 */
            return resolveLocked(s, token);
        }
    }

    private static String resolveLocked(ScopeState s, String token) {
        ensureFresh(s, false);
        if (s.cache.containsKey(token)) return token;
        String only = null;
        int n = 0;
        for (Target t : s.cache.values()) {
            if (token.equals(t.pkg)) { only = t.key; n++; }
        }
        if (n == 1) return only;
        n = 0;
        only = null;
        for (Target t : s.cache.values()) {
            if (t.label != null && t.label.equals(token)) { only = t.key; n++; }
        }
        return n == 1 ? only : null;
    }

    public static String targetsJson() {
        ScopeState s = scope();
        synchronized (s) {
            ensureFresh(s, false);
            org.json.JSONArray arr = new org.json.JSONArray();
            for (Target t : s.cache.values()) {
                try {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("id", t.key);
                    o.put("pkg", t.pkg);
                    o.put("profile", t.profile == null ? "" : t.profile);
                    o.put("lastUsed", t.lastUsed);
                    if (t.label != null && !t.label.isEmpty()) o.put("label", t.label);
                    arr.put(o);
                } catch (Throwable ignored) {
                }
            }
            return arr.toString();
        }
    }

    public static String[] keys() {
        ScopeState s = scope();
        synchronized (s) {
            ensureFresh(s, false);
            return s.cache.keySet().toArray(new String[0]);
        }
    }

    /** 强规则：有虚拟应用在前台 → 顶层命令默认发给它。 */
    public static String foregroundTarget() {
        String fg = AgentRuntime.requireTransport().foreground();
        if (fg != null && !fg.isEmpty()) {
            ScopeState s = scope();
            synchronized (s) {
                s.lastKey = fg;
            }
            return fg;
        }
        return null;
    }

    /** 把命令发给当前线程目标；transact 失败时清掉该目标的缓存。 */
    public static String targetExec(String cmd) {
        String k = targetKey();
        String out = AgentRuntime.requireTransport().exec(k, cmd);
        if (out != null && "ERR transact".equals(out) && k != null && !k.isEmpty()) {
            ScopeState s = scope();
            synchronized (s) {
                s.cache.remove(k);
                if (k.equals(s.lastKey)) s.lastKey = null;
            }
        }
        return out;
    }

    private static void ensureFresh(ScopeState s, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && s.refreshedAt != 0 && now - s.refreshedAt < TTL_MS) return;
        refresh(s);
    }

    private static void refresh(ScopeState s) {
        String json;
        try {
            json = AgentRuntime.requireTransport().targets();
        } catch (Throwable t) {
            return;
        }
        s.refreshedAt = System.currentTimeMillis();
        if (json == null || !json.startsWith("[")) return;
        try {
            org.json.JSONArray arr = new org.json.JSONArray(json);
            s.cache.clear();
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String key = o.optString("id", "");
                if (key.isEmpty()) continue;
                s.cache.put(key, new Target(key,
                        o.optString("pkg", ""),
                        o.optString("profile", ""),
                        o.optString("label", ""),
                        o.optLong("lastUsed", 0)));
            }
        } catch (Throwable ignored) {
        }
    }

    private AgentTargets() {
    }
}

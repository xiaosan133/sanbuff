package com.sanbuff.vdesk.plugin;

import android.content.Context;
import android.util.Log;

import com.sanbuff.sdk.plugin.api.HostApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;

import dalvik.system.DexClassLoader;

/**
 * 通用主进程内 DEX 插件加载器：按 id 读取 files/plugins/&lt;id&gt;/plugin.json
 * （dex / dex_class / version），DexClassLoader 加载并实例化。
 * - 实例若有 setHost(HostApi) 则注入 HostApiImpl；
 * - 上层按能力取用（WebTunnelPlugin / JSON handle 等），不再各自复制加载逻辑。
 */
public final class InProcPluginLoader {
    private static final String TAG = "InProcPlugin";

    public static final class Loaded {
        public final String id;
        public final String version;
        public final String dexName;
        public final String className;
        public final ClassLoader classLoader;
        public final Object instance;
        public final JSONObject manifest;

        Loaded(String id, String version, String dexName, String className,
               ClassLoader cl, Object instance, JSONObject manifest) {
            this.id = id;
            this.version = version;
            this.dexName = dexName;
            this.className = className;
            this.classLoader = cl;
            this.instance = instance;
            this.manifest = manifest;
        }
    }

    private static final ConcurrentHashMap<String, Loaded> CACHE =
            new ConcurrentHashMap<String, Loaded>();
    private static final ConcurrentHashMap<String, String> ERRORS =
            new ConcurrentHashMap<String, String>();

    private InProcPluginLoader() {
    }

    public static boolean installed(Context c, String id) {
        if (c == null || id == null || !safeId(id)) return false;
        try {
            File dir = new File(c.getApplicationContext().getFilesDir(),
                    "plugins/" + id);
            return new File(dir, "plugin.json").isFile();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 已加载实例（不触发加载）；未加载/失败返回 null。 */
    public static Loaded peek(String id) {
        return id == null ? null : CACHE.get(id);
    }

    /** plugin.json 是否声明了进程内 DEX（dex/dex_class）。 */
    public static boolean hasDex(Context c, String id) {
        if (c == null || id == null || !safeId(id)) return false;
        try {
            Context app = c.getApplicationContext();
            File manifest = new File(new File(app.getFilesDir(), "plugins/" + id), "plugin.json");
            if (!manifest.isFile()) return false;
            JSONObject m = new JSONObject(readText(manifest));
            return !m.optString("dex", "").trim().isEmpty()
                    && !m.optString("dex_class", "").trim().isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 加载并按宿主接口取用；实现不匹配时记错误并返回 null。 */
    public static <T> T getAs(Context c, String id, Class<T> type) {
        Loaded l = get(c, id);
        if (l == null) return null;
        if (!type.isInstance(l.instance)) {
            fail(id, "插件类未实现 " + type.getSimpleName() + ": " + l.className);
            return null;
        }
        return type.cast(l.instance);
    }

    public static String lastError(String id) {
        String e = id == null ? null : ERRORS.get(id);
        return e == null ? "" : e;
    }

    /** 上层适配校验失败时记录错误（如插件类未实现预期接口）。 */
    public static void fail(String id, String msg) {
        if (id == null) return;
        ERRORS.put(id, msg == null ? "load failed" : msg);
        Log.e(TAG, "fail " + id + ": " + msg);
    }

    /** 加载或返回已缓存示例；失败返回 null 并记 lastError（下次调用可重试）。 */
    public static Loaded get(Context c, String id) {
        if (id == null || !safeId(id)) {
            if (id != null) fail(id, "插件 id 非法: " + id);
            return null;
        }
        Loaded l = CACHE.get(id);
        if (l != null) return l;
        synchronized (InProcPluginLoader.class) {
            l = CACHE.get(id);
            if (l != null) return l;
            try {
                if (c == null) throw new Exception("context 为空");
                Context app = c.getApplicationContext();
                File dir = new File(app.getFilesDir(), "plugins/" + id);
                File manifest = new File(dir, "plugin.json");
                if (!manifest.isFile()) {
                    throw new Exception("未安装插件（缺少 " + manifest.getAbsolutePath() + "）");
                }
                JSONObject m = new JSONObject(readText(manifest));
                String dexName = m.optString("dex", "").trim();
                String clsName = m.optString("dex_class", "").trim();
                if (dexName.isEmpty()) throw new Exception("plugin.json 缺少 dex");
                if (clsName.isEmpty()) throw new Exception("plugin.json 缺少 dex_class");
                if (dexName.startsWith("/") || dexName.contains("..")
                        || dexName.contains("\\")) {
                    throw new Exception("dex 路径非法: " + dexName);
                }
                File dex = new File(dir, dexName);
                if (!dex.isFile() || dex.length() == 0) {
                    throw new Exception("缺少 dex 文件: " + dex.getAbsolutePath());
                }
                /* Android 14+（targetSdk 34+）要求动态加载的 dex 文件只读 */
                if (dex.canWrite()) {
                    dex.setReadable(true, false);
                    dex.setReadOnly();
                }
                File opt = new File(app.getCodeCacheDir(), "plugin_" + id);
                if (!opt.isDirectory() && !opt.mkdirs()) {
                    throw new Exception("建 dex 优化目录失败: " + opt);
                }
                StringBuilder dexPath = new StringBuilder(dex.getAbsolutePath());
                JSONArray resArr = m.optJSONArray("dex_resources");
                if (resArr != null) {
                    for (int ri = 0; ri < resArr.length(); ri++) {
                        String rn = resArr.optString(ri, "").trim();
                        if (rn.isEmpty()) continue;
                        if (rn.startsWith("/") || rn.contains("..") || rn.contains("\\")) {
                            throw new Exception("dex_resources 路径非法: " + rn);
                        }
                        File rf = new File(dir, rn);
                        if (!rf.isFile() || rf.length() == 0) {
                            throw new Exception("缺少 dex_resources 文件: " + rf.getAbsolutePath());
                        }
                        if (rf.canWrite()) {
                            rf.setReadable(true, false);
                            rf.setReadOnly();
                        }
                        dexPath.append(File.pathSeparator).append(rf.getAbsolutePath());
                    }
                }
                DexClassLoader cl = new DexClassLoader(dexPath.toString(),
                        opt.getAbsolutePath(), null, app.getClassLoader());
                Class<?> k = Class.forName(clsName, true, cl);
                Object inst = instantiate(k, app);
                injectHost(k, inst, app);
                String ver = m.optString("version", "?");
                l = new Loaded(id, ver, dexName, clsName, cl, inst, m);
                CACHE.put(id, l);
                ERRORS.remove(id);
                Log.i(TAG, "loaded id=" + id + " class=" + clsName + " v=" + ver
                        + " dex=" + dex.getName() + " len=" + dex.length());
                return l;
            } catch (Throwable t) {
                String err = String.valueOf(t);
                ERRORS.put(id, err);
                Log.e(TAG, "load failed id=" + id + ": " + err);
                return null;
            }
        }
    }

    private static Object instantiate(Class<?> k, Context app) throws Exception {
        try {
            Constructor<?> ctor = k.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            return ctor.newInstance(app);
        } catch (NoSuchMethodException ignored) {
        }
        Constructor<?> ctor = k.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    private static void injectHost(Class<?> k, Object inst, Context app) throws Exception {
        Method setHost;
        try {
            setHost = k.getMethod("setHost", HostApi.class);
        } catch (NoSuchMethodException e) {
            return;
        }
        if (setHost != null) {
            setHost.setAccessible(true);
            setHost.invoke(inst, new HostApiImpl(app));
        }
    }

    /** 供插件页显示主进程内加载状态（不触发加载）。 */
    public static String summary(String id) {
        Loaded l = peek(id);
        if (l != null) return "已加载 v" + l.version;
        String e = lastError(id);
        if (!e.isEmpty()) return "加载失败";
        return "未加载";
    }

    private static boolean safeId(String id) {
        if (id.isEmpty() || id.length() > 64) return false;
        for (int i = 0; i < id.length(); i++) {
            char ch = id.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-' || ch == '.';
            if (!ok) return false;
        }
        return true;
    }

    private static String readText(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] b = new byte[(int) Math.min(f.length(), 256 * 1024)];
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            return new String(b, 0, off, "UTF-8");
        } finally {
            in.close();
        }
    }
}

package com.sanbuff.vdesk.diagnostic;

import com.sanbuff.vdesk.MainActivity;

import android.os.Handler;
import android.os.Looper;

/**
 * 调试用：把目标进程内的 View 树（文本/描述）打到 logcat。
 *
 * 有些目标给 decorView 装了自定义 AccessibilityDelegate，uiautomator/无障碍拿到空树；
 * View 层级本身正常，所以由引擎在进程内直接遍历。触发方式是属性
 * debug.vdesk.dumpui=&lt;秒&gt;（native 监听线程），任意线程调用 request() 都安全。
 *
 * 约束：d8 不接受非静态内部类 ⇒ 任务必须是 static 嵌套类。
 */
public final class UiDump {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public static void request() {
        MAIN.post(new Task());
    }

    private static final class Task implements Runnable {
        @Override
        public void run() {
            try {
                nativeDump();
            } catch (Throwable ignored) {
            }
        }
    }

    private static native void nativeDump();

    /**
     * 调试用：把 RecyclerView adapter 持有的结果列表全量打到 logcat（tag UiDump）。
     * 由 nativeDump 在抓到 RecyclerView 后调用（主线程）。反射放在 Java 侧做：
     * R8 会改 getAdapter 的返回类型签名，所以按方法名找无参方法；列表元素直接 toString()
     * （ListItemBean.toString 已包含标题/详情）。
     */
    /* 与 dumpAdapter 同样的列表定位，但每项走 dumpRow（字段级、不碰 getDataMsg），
     * 避免 toString 在个别 bean 上卡死。用于全量看风险项。 */
    public static void dumpAdapterRows(Object rv) {
        try {
            Object ad = invokeNoArg(rv, "getAdapter");
            if (ad == null) { android.util.Log.i("UiDump", "VRES: adapter=null"); return; }
            int idx = 0;
            for (Class<?> c = ad.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                java.lang.reflect.Field[] fs;
                try { fs = c.getDeclaredFields(); } catch (Throwable t) { continue; }
                for (java.lang.reflect.Field f : fs) {
                    try { f.setAccessible(true); } catch (Throwable ignored) { }
                    Object v;
                    try { v = f.get(ad); } catch (Throwable t) { continue; }
                    if (!(v instanceof java.util.List)) continue;
                    java.util.List<?> list = (java.util.List<?>) v;
                    if (list.isEmpty()) continue;
                    Object first = list.get(0);
                    if (first == null || !first.getClass().getName().startsWith("com.zhenxi.")) continue;
                    android.util.Log.i("UiDump", "==== VRES adapter rows n=" + list.size() + " ====");
                    for (Object o : list) dumpRow(o, idx++);
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("UiDump", "VRES adapter rows fail: " + t);
        }
    }

    /* 只对风险项取 getDataMsg（详情文本）。个别 bean 的 getDataMsg 可能阻塞，
     * 放独立线程 + join 超时，绝不卡主线程。 */
    private static void dumpRiskyOne(Object o) {
        if (o == null) return;
        Object rk = getField(o, "risk");
        String rs = String.valueOf(rk);
        if (rs == null || rs.endsWith("NoRisk")) return;
        final Object bean = o;
        final Object[] out = new Object[1];
        Thread th = new Thread(new Runnable() {
            public void run() {
                try {
                    java.lang.reflect.Method m = null;
                    for (Class<?> cc = bean.getClass(); cc != null && cc != Object.class; cc = cc.getSuperclass()) {
                        try { m = cc.getDeclaredMethod("getDataMsg"); break; } catch (Throwable ignored) {}
                    }
                    if (m == null) { out[0] = "<no getDataMsg>"; return; }
                    m.setAccessible(true);
                    out[0] = String.valueOf(m.invoke(bean));
                } catch (Throwable t) { out[0] = "<err " + t + ">"; }
            }
        });
        th.setDaemon(true);
        th.start();
        try { th.join(1500); } catch (InterruptedException ignored) {}
        String s = (out[0] == null) ? "<timeout>" : String.valueOf(out[0]);
        android.util.Log.i("UiDump", "==== VRES risky [" + rs + "] "
                + getField(o, "title") + " len=" + s.length() + " ====");
        logChunk(s.length() > 4000 ? s.substring(0, 4000) : s);
    }

    public static void dumpRiskyDetails(Object rv) {
        try {
            Object ad = invokeNoArg(rv, "getAdapter");
            if (ad == null) return;
            for (Class<?> c = ad.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                java.lang.reflect.Field[] fs;
                try { fs = c.getDeclaredFields(); } catch (Throwable t) { continue; }
                for (java.lang.reflect.Field f : fs) {
                    try { f.setAccessible(true); } catch (Throwable ignored) { }
                    Object v;
                    try { v = f.get(ad); } catch (Throwable t) { continue; }
                    if (!(v instanceof java.util.List)) continue;
                    java.util.List<?> list = (java.util.List<?>) v;
                    if (list.isEmpty() || !list.get(0).getClass().getName().startsWith("com.zhenxi.")) continue;
                    for (Object o : list) {
                        Object rk = getField(o, "risk");
                        Object tt = getField(o, "title");
                        String rs = String.valueOf(rk);
                        if (rs == null || rs.endsWith("NoRisk")) continue;
                        final Object bean = o;
                        final Object[] out = new Object[1];
                        Thread th = new Thread(new Runnable() {
                            public void run() {
                                try {
                                    java.lang.reflect.Method m = null;
                                    for (Class<?> cc = bean.getClass(); cc != null && cc != Object.class; cc = cc.getSuperclass()) {
                                        try { m = cc.getDeclaredMethod("getDataMsg"); break; } catch (Throwable ignored) {}
                                    }
                                    if (m == null) { out[0] = "<no getDataMsg>"; return; }
                                    m.setAccessible(true);
                                    out[0] = String.valueOf(m.invoke(bean));
                                } catch (Throwable t) { out[0] = "<err " + t + ">"; }
                            }
                        });
                        th.setDaemon(true);
                        th.start();
                        try { th.join(1500); } catch (InterruptedException ignored) {}
                        String s = (out[0] == null) ? "<timeout>" : String.valueOf(out[0]);
                        android.util.Log.i("UiDump", "==== VRES risky [" + rs + "] " + tt
                                + " len=" + s.length() + " ====");
                        logChunk(s.length() > 4000 ? s.substring(0, 4000) : s);
                    }
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("UiDump", "VRES risky fail: " + t);
        }
    }

    public static void dumpAdapter(Object rv) {
        try {
            Object ad = invokeNoArg(rv, "getAdapter");
            if (ad == null) { android.util.Log.i("UiDump", "VRES: adapter=null"); return; }
            android.util.Log.i("UiDump", "VRES: adapter class=" + ad.getClass().getName());
            int total = 0, nf_log = 0;
            for (Class<?> c = ad.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                java.lang.reflect.Field[] fs;
                try { fs = c.getDeclaredFields(); } catch (Throwable t) { continue; }
                for (java.lang.reflect.Field f : fs) {
                    try { f.setAccessible(true); } catch (Throwable ignored) { }
                    Object v;
                    try { v = f.get(ad); } catch (Throwable t) {
                        if (nf_log++ < 30) android.util.Log.i("UiDump", "VRES field " + f.getName() + " err=" + t);
                        continue;
                    }
                    if (nf_log++ < 30) android.util.Log.i("UiDump", "VRES field " + f.getName()
                            + " type=" + (v == null ? "null" : v.getClass().getName())
                            + (v instanceof java.util.List ? " n=" + ((java.util.List<?>) v).size() : ""));
                    if (!(v instanceof java.util.List)) continue;
                    java.util.List<?> list = (java.util.List<?>) v;
                    if (list.isEmpty()) continue;
                    Object first = list.get(0);
                    if (first == null || !first.getClass().getName().startsWith("com.zhenxi.")) continue;
                    android.util.Log.i("UiDump", "==== VRES list " + first.getClass().getName()
                            + " n=" + list.size() + " ====");
                    for (Object o : list) {
                        String s;
                        try { s = String.valueOf(o); } catch (Throwable t) { s = "<toString failed>"; }
                        logChunk(s);
                        if (++total > 4096) return;
                    }
                }
            }
            android.util.Log.i("UiDump", "==== VRES 结束（" + total + " 条）====");
        } catch (Throwable t) {
            android.util.Log.w("UiDump", "VRES fail: " + t);
        }
    }

    /**
     * 调试：反射调用 Hunter 的 YouAreLoser.zd3.e(Context)（机型/ROM 环境检查），
     * 打印返回的 ListItemBean（risk/title/data）。配合 zd3_trace 的 f/g 钩子可看判定链。
     */
    /** shtest dexprobe 用：在本进程里测假 APK 的可见性与 DexFile 行为（任意进程可调）。 */
    public static void probeDex() {
        try {
            java.io.File f = new java.io.File("/data/app/com.zhenxi.hunter-1/base.apk");
            String head = "VRES DexProbe exists=" + f.exists() + " canRead=" + f.canRead()
                    + " len=" + f.length() + " path=" + f.getAbsolutePath();
            Class<?> df = Class.forName("dalvik.system.DexFile");
            java.lang.reflect.Method dm = df.getDeclaredMethod("isDexOptNeeded", String.class);
            dm.setAccessible(true);
            Object r = dm.invoke(null, f.getAbsolutePath());
            android.util.Log.i("UiDump", head + " isDexOptNeeded=" + r);
        } catch (Throwable t) {
            android.util.Log.w("UiDump", "VRES DexProbe fail: " + t);
        }
    }

    public static void runEnvCheck(Object activity) {
        try {
            Class<?> z = activity.getClass().getClassLoader().loadClass("YouAreLoser.zd3");
            java.lang.reflect.Method m = z.getDeclaredMethod("e", android.content.Context.class);
            m.setAccessible(true);
            /* 探针：主进程里直接调 DexFile.isDexOptNeeded(假 base.apk)，看路径层是否生效。 */
            try {
                java.io.File f = new java.io.File("/data/app/com.zhenxi.hunter-1/base.apk");
                android.util.Log.i("UiDump", "VRES DexProbe exists=" + f.exists()
                        + " canRead=" + f.canRead() + " len=" + f.length());
                Class<?> df = Class.forName("dalvik.system.DexFile");
                java.lang.reflect.Method dm = df.getDeclaredMethod("isDexOptNeeded", String.class);
                dm.setAccessible(true);
                Object r = dm.invoke(null, f.getAbsolutePath());
                android.util.Log.i("UiDump", "VRES DexProbe isDexOptNeeded=" + r);
            } catch (Throwable t) {
                android.util.Log.w("UiDump", "VRES DexProbe fail: " + t);
            }
            /* 探针：PM 返回的签名（与目标 pin 的 SHA-256 对比）。 */
            try {
                android.content.Context ctx = (android.content.Context) activity;
                android.content.pm.PackageInfo pi = ctx.getPackageManager()
                        .getPackageInfo("com.zhenxi.hunter", android.content.pm.PackageManager.GET_SIGNATURES);
                if (pi.signatures == null) {
                    android.util.Log.i("UiDump", "VRES SigProbe signatures=null");
                } else {
                    java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                    StringBuilder q = new StringBuilder("VRES SigProbe n=" + pi.signatures.length);
                    for (android.content.pm.Signature sg : pi.signatures) {
                        byte[] h = md.digest(sg.toByteArray());
                        StringBuilder hx = new StringBuilder();
                        for (byte b : h) hx.append(String.format("%02x", b));
                        q.append(" | ").append(hx);
                    }
                    android.util.Log.i("UiDump", q.toString());
                }
            } catch (Throwable t) {
                android.util.Log.w("UiDump", "VRES SigProbe fail: " + t);
            }
            /* 探针：GET_SIGNING_CERTIFICATES / SigningInfo（API28+ 检查常用这条）。 */
            try {
                android.content.Context ctx = (android.content.Context) activity;
                android.content.pm.PackageInfo p2 = ctx.getPackageManager().getPackageInfo(
                        "com.zhenxi.hunter",
                        android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES);
                android.content.pm.SigningInfo si = p2.signingInfo;
                android.util.Log.i("UiDump", "VRES SignProbe vc=" + p2.versionCode
                        + " lvc=" + p2.getLongVersionCode() + " vn=" + p2.versionName
                        + " src=" + (p2.applicationInfo != null ? p2.applicationInfo.sourceDir : "ai=null"));
                if (si == null) {
                    android.util.Log.i("UiDump", "VRES SignProbe signingInfo=null");
                } else {
                    java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                    StringBuilder q = new StringBuilder("VRES SignProbe multi=" + si.hasMultipleSigners());
                    for (android.content.pm.Signature sg : si.getApkContentsSigners()) {
                        byte[] h = md.digest(sg.toByteArray());
                        StringBuilder hx = new StringBuilder();
                        for (byte b : h) hx.append(String.format("%02x", b));
                        q.append(" apk=").append(hx);
                    }
                    android.content.pm.Signature[] hist = si.getSigningCertificateHistory();
                    q.append(" hist=").append(hist == null ? "null" : String.valueOf(hist.length));
                    if (hist != null) {
                        for (android.content.pm.Signature sg : hist) {
                            byte[] h = md.digest(sg.toByteArray());
                            StringBuilder hx = new StringBuilder();
                            for (byte b : h) hx.append(String.format("%02x", b));
                            q.append("|").append(hx);
                        }
                    }
                    android.util.Log.i("UiDump", q.toString());
                }
            } catch (Throwable t) {
                android.util.Log.w("UiDump", "VRES SignProbe fail: " + t);
            }
            /* 探针：SELinux 上下文 / APK 属主 / 进程 uid（"check base selinux context" 用）。 */
            try {
                android.content.Context ctx = (android.content.Context) activity;
                android.content.pm.PackageInfo pi0 = ctx.getPackageManager()
                        .getPackageInfo("com.zhenxi.hunter", 0);
                String apk = "/data/app/com.zhenxi.hunter-1/base.apk";
                android.system.StructStat st = android.system.Os.stat(apk);
                String ctxs = "";
                try {
                    java.io.FileInputStream in = new java.io.FileInputStream("/proc/self/attr/current");
                    byte[] bb = new byte[256];
                    int n = in.read(bb);
                    in.close();
                    if (n > 0) ctxs = new String(bb, 0, n, "UTF-8");
                } catch (Throwable ignored) {}
                String xat = "";
                String[] xpaths = { apk, "/proc/self/exe", "/proc/self/cwd", "/proc/self",
                                    "/data/app/com.zhenxi.hunter-1",
                                    "/data/app/com.zhenxi.hunter-1/lib/arm64",
                                    "/data/data/com.zhenxi.hunter",
                                    ctx.getApplicationInfo().dataDir };
                StringBuilder xb2 = new StringBuilder();
                for (String xp : xpaths) {
                    String one;
                    try {
                        byte[] xb = android.system.Os.getxattr(xp, "security.selinux");
                        one = xb == null ? "null" : new String(xb, "UTF-8").trim();
                    } catch (Throwable t) { one = "<" + t.getClass().getSimpleName() + ">"; }
                    xb2.append(" | ").append(xp).append("=").append(one);
                }
                xat = xb2.toString();
                android.util.Log.i("UiDump", "VRES SelProbe myUid=" + android.os.Process.myUid()
                        + " appUid=" + (pi0.applicationInfo != null ? pi0.applicationInfo.uid : -1)
                        + " apkUid=" + st.st_uid + " apkGid=" + st.st_gid
                        + " mode=" + Integer.toOctalString(st.st_mode)
                        + " targetSdk=" + (pi0.applicationInfo != null ? pi0.applicationInfo.targetSdkVersion : -1));
                android.util.Log.i("UiDump", "VRES SelProbe ctx=[" + ctxs.trim() + "] apkxattr=[" + xat.trim() + "]");
            } catch (Throwable t) {
                android.util.Log.w("UiDump", "VRES SelProbe fail: " + t);
            }
            /* getZhenxiInfo2/4 probe: 直接调用 APK 签名/完整性检查，看当前时刻结论。 */
            try {
                Class<?> ne2 = activity.getClass().getClassLoader().loadClass("com.zhenxi.hunter.NativeEngine");
                for (String nm2 : new String[]{"getZhenxiInfo2", "getZhenxiInfo4"}) {
                    java.lang.reflect.Method mm = ne2.getDeclaredMethod(nm2, android.content.Context.class);
                    mm.setAccessible(true);
                    Object b2 = mm.invoke(null, (android.content.Context) activity);
                    if (b2 == null) { android.util.Log.i("UiDump", "VRES " + nm2 + " probe: null"); continue; }
                    StringBuilder q2 = new StringBuilder("VRES " + nm2 + " probe: ");
                    try {
                        q2.append("risk=").append(b2.getClass().getField("risk").get(b2));
                        q2.append(" title=[").append(b2.getClass().getField("title").get(b2)).append(']');
                        Object dm2 = b2.getClass().getMethod("getDataMsg").invoke(b2);
                        q2.append(" data=").append(dm2);
                    } catch (Throwable ignored) { }
                    android.util.Log.i("UiDump", q2.toString());
                }
            } catch (Throwable t) {
                android.util.Log.w("UiDump", "VRES info2/4 probe fail: " + t);
            }
            /* t63.a 探针：自己生成带 challenge 的 Keystore 链，逐张打印 subject/issuer、
             * verify 结果，并直接调 YouAreLoser.t63.a(list) 看异常原因。 */
            try {
                ClassLoader cl1 = activity.getClass().getClassLoader();
                android.security.keystore.KeyGenParameterSpec.Builder b =
                        new android.security.keystore.KeyGenParameterSpec.Builder(
                                "vdesk_t63probe", android.security.keystore.KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(new java.security.spec.ECGenParameterSpec("secp256r1"))
                        .setDigests(android.security.keystore.KeyProperties.DIGEST_SHA256)
                        .setAttestationChallenge(new byte[32]);
                java.security.KeyPairGenerator kpg = java.security.KeyPairGenerator.getInstance(
                        "EC", "AndroidKeyStore");
                kpg.initialize(b.build());
                try { kpg.generateKeyPair(); } catch (Throwable t) {
                    android.util.Log.w("UiDump", "VRES T63Probe gen fail: " + t);
                }
                java.security.KeyStore ks = java.security.KeyStore.getInstance("AndroidKeyStore");
                ks.load(null);
                java.security.cert.Certificate[] chain = ks.getCertificateChain("vdesk_t63probe");
                if (chain == null) {
                    android.util.Log.i("UiDump", "VRES T63Probe chain=null");
                } else {
                    java.util.List<java.security.cert.X509Certificate> list = new java.util.ArrayList<>();
                    for (java.security.cert.Certificate cc : chain) {
                        java.security.cert.X509Certificate x = (java.security.cert.X509Certificate) cc;
                        list.add(x);
                        android.util.Log.i("UiDump", "VRES T63Probe cert subj=[" + x.getSubjectX500Principal()
                                + "] iss=[" + x.getIssuerX500Principal() + "]");
                    }
                    for (int i = 0; i + 1 < list.size(); i++) {
                        try { list.get(i).verify(list.get(i + 1).getPublicKey()); }
                        catch (Throwable t) {
                            android.util.Log.i("UiDump", "VRES T63Probe verify[" + i + "] FAIL " + t);
                        }
                    }
                    try {
                        Class<?> t63 = cl1.loadClass("YouAreLoser.t63");
                        java.lang.reflect.Method am = t63.getDeclaredMethod("a", java.util.List.class);
                        am.setAccessible(true);
                        Object r = am.invoke(null, list);
                        android.util.Log.i("UiDump", "VRES T63Probe t63.a=" + r);
                    } catch (java.lang.reflect.InvocationTargetException ie) {
                        Throwable c0 = ie.getCause();
                        android.util.Log.i("UiDump", "VRES T63Probe t63.a threw "
                                + (c0 == null ? ie : (c0.getClass().getName() + ": " + c0.getMessage())));
                    } catch (Throwable t) {
                        android.util.Log.i("UiDump", "VRES T63Probe t63 invoke fail " + t);
                    }
                }
                ks.deleteEntry("vdesk_t63probe");
            } catch (Throwable t) {
                android.util.Log.w("UiDump", "VRES T63Probe fail: " + t);
            }
            /* 链验证细节：new YouAreLoser.lg(ctx, pm).c() → ng.c(yu) 的 g/h 列表。 */
            try {
                ClassLoader cl0 = activity.getClass().getClassLoader();
                Class<?> lgc = cl0.loadClass("YouAreLoser.lg");
                java.lang.reflect.Constructor<?> ctor = lgc.getDeclaredConstructor(
                        android.content.Context.class, android.content.pm.PackageManager.class);
                ctor.setAccessible(true);
                android.content.Context actx = (android.content.Context) activity;
                Object lgv = ctor.newInstance(actx, actx.getPackageManager());
                java.lang.reflect.Method cm = lgc.getDeclaredMethod("c");
                cm.setAccessible(true);
                Object ng = cm.invoke(lgv);
                if (ng == null) {
                    android.util.Log.i("UiDump", "VRES ChainProbe ng=null");
                } else {
                    Object yu = getField(ng, "c");
                    android.util.Log.i("UiDump", "VRES ChainProbe ng.b=" + getField(ng, "b")
                            + " yu=" + yu);
                    if (yu != null) {
                        android.util.Log.i("UiDump", "VRES ChainProbe yu a=" + getField(yu, "a")
                                + " b=" + getField(yu, "b") + " f=" + getField(yu, "f")
                                + " c=[" + getField(yu, "c") + "] d=[" + getField(yu, "d")
                                + "] e=[" + getField(yu, "e") + "]");
                        Object gl = getField(yu, "g");
                        if (gl instanceof java.util.List) {
                            for (Object o : (java.util.List<?>) gl) {
                                String ts;
                                try { ts = String.valueOf(o); } catch (Throwable t) { ts = "<ts err>"; }
                                android.util.Log.i("UiDump", "VRES ChainProbe yu.g item=" + ts);
                                dumpRow(o, 0);
                            }
                        }
                        Object hl = getField(yu, "h");
                        if (hl instanceof java.util.List) {
                            for (Object o : (java.util.List<?>) hl)
                                android.util.Log.i("UiDump", "VRES ChainProbe yu.h msg=" + o);
                        }
                    }
                }
            } catch (Throwable t) {
                android.util.Log.w("UiDump", "VRES ChainProbe fail: " + t);
            }
            /* 直接跑 attestation 检查 cg.g(Context)：验证 AttHook 是否命中 getExtensionValue。 */
            try {
                Class<?> cgc = activity.getClass().getClassLoader().loadClass("YouAreLoser.cg");
                java.lang.reflect.Method cg = cgc.getDeclaredMethod("g", android.content.Context.class);
                cg.setAccessible(true);
                Object gb = cg.invoke(null, (android.content.Context) activity);
                String rk = "?", tt = "?", ds = "";
                if (gb != null) {
                    try { rk = String.valueOf(gb.getClass().getField("risk").get(gb)); } catch (Throwable ignored) {}
                    try { tt = String.valueOf(gb.getClass().getField("title").get(gb)); } catch (Throwable ignored) {}
                    try { ds = String.valueOf(gb.getClass().getMethod("getDataMsg").invoke(gb)); } catch (Throwable ignored) {}
                }
                android.util.Log.i("UiDump", "VRES CgProbe risk=" + rk + " title=[" + tt + "] data="
                        + (ds.length() > 600 ? ds.substring(0, 600) : ds));
            } catch (Throwable t) {
                android.util.Log.w("UiDump", "VRES CgProbe fail: " + t);
            }
            /* 枚举 NativeEngine.getZhenxiInfoN(Context)，定位各检测项由哪个原生接口产生。 */
            try {
                Class<?> ne1 = activity.getClass().getClassLoader().loadClass("com.zhenxi.hunter.NativeEngine");
                for (int gi = 0; gi <= 12; gi++) {
                    java.lang.reflect.Method gm;
                    try {
                        gm = ne1.getDeclaredMethod("getZhenxiInfo" + gi, android.content.Context.class);
                    } catch (NoSuchMethodException e0) { continue; }
                    gm.setAccessible(true);
                    Object gb;
                    try { gb = gm.invoke(null, (android.content.Context) activity); }
                    catch (Throwable t) { android.util.Log.w("UiDump", "VRES GI" + gi + " err " + t); continue; }
                    if (gb == null) { android.util.Log.i("UiDump", "VRES GI" + gi + " = null"); continue; }
                    String rk = "?", tt = "?", ds = "";
                    try { rk = String.valueOf(gb.getClass().getField("risk").get(gb)); } catch (Throwable ignored) {}
                    try { tt = String.valueOf(gb.getClass().getField("title").get(gb)); } catch (Throwable ignored) {}
                    try { ds = String.valueOf(gb.getClass().getMethod("getDataMsg").invoke(gb)); } catch (Throwable ignored) {}
                    android.util.Log.i("UiDump", "VRES GI" + gi + " risk=" + rk + " title=[" + tt
                            + "] data=" + (ds.length() > 300 ? ds.substring(0, 300) : ds));
                }
            } catch (Throwable t) {
                android.util.Log.w("UiDump", "VRES GI probe fail: " + t);
            }
            /* 独立探针：NativeEngine.popen 的真实输出（zd3.e 无关）。 */
            try {
                Class<?> ne0 = activity.getClass().getClassLoader().loadClass("com.zhenxi.hunter.NativeEngine");
                java.lang.reflect.Method pp0 = ne0.getDeclaredMethod("popen", String.class);
                pp0.setAccessible(true);
                for (String pc : new String[]{"cat /proc/self/attr/current", "ls -Z /proc/self/exe", "ls -Z /proc/self/cwd", "ls -Zd /data/data/com.zhenxi.hunter"}) {
                    Object out = pp0.invoke(null, pc);
                    String os = out == null ? "null" : String.valueOf(out);
                    android.util.Log.i("UiDump", "VRES popen2(\"" + pc + "\") len=" + os.length()
                            + " head=[" + (os.length() > 80 ? os.substring(0, 80) : os).trim() + "]");
                }
            } catch (Throwable t) {
                android.util.Log.w("UiDump", "VRES popen2 probe fail: " + t);
            }
            Object bean = m.invoke(null, (android.content.Context) activity);
            if (bean == null) { android.util.Log.i("UiDump", "VRES env: e()=null"); return; }
            StringBuilder sb = new StringBuilder("VRES env: ");
            sb.append(bean.getClass().getName());
            try {
                java.lang.reflect.Field rf = bean.getClass().getField("risk");
                sb.append(" risk=").append(rf.get(bean));
                java.lang.reflect.Field df = bean.getClass().getField("isDeadly");
                sb.append(" isDeadly=").append(df.getBoolean(bean));
                java.lang.reflect.Field tf = bean.getClass().getField("title");
                sb.append(" title=[").append(tf.get(bean)).append(']');
            } catch (Throwable ignored) { }
            try {
                java.lang.reflect.Method dm = bean.getClass().getMethod("getDataMsg");
                sb.append(" data=").append(dm.invoke(bean));
            } catch (Throwable ignored) { }
            android.util.Log.i("UiDump", sb.toString());
            /* 探针：直接调 NativeEngine.getZhenxiInfoLL("getprop")，看 native 返回多少行。 */
            try {
                Class<?> ne = activity.getClass().getClassLoader().loadClass("com.zhenxi.hunter.NativeEngine");
                try {
                    java.lang.reflect.Method ib = ne.getDeclaredMethod("initHunterBase",
                            android.content.Context.class);
                    ib.setAccessible(true);
                    ib.invoke(null, (android.content.Context) activity);
                    android.util.Log.i("UiDump", "VRES initHunterBase ok");
                } catch (Throwable t) {
                    android.util.Log.w("UiDump", "VRES initHunterBase fail: " + t);
                }
                java.lang.reflect.Method ll = ne.getDeclaredMethod("getZhenxiInfoLL", String.class);
                ll.setAccessible(true);
                try {
                    java.lang.reflect.Method pp = ne.getDeclaredMethod("popen", String.class);
                    pp.setAccessible(true);
                    for (String pc : new String[]{"cat /proc/self/attr/current", "ls -Z /proc/self/exe", "ls -Z /proc/self/cwd", "ls -Zd /data/data/com.zhenxi.hunter"}) {
                        Object out = pp.invoke(null, pc);
                        String os = out == null ? "null" : String.valueOf(out);
                        android.util.Log.i("UiDump", "VRES popen(\"" + pc + "\") len=" + os.length()
                                + " head=" + (os.length() > 60 ? os.substring(0, 60) : os));
                    }
                } catch (Throwable t) {
                    android.util.Log.w("UiDump", "VRES popen probe fail: " + t);
                }
                for (String cmd : new String[]{"echo hi", "getprop", "service list"}) {
                    Object rr = ll.invoke(null, cmd);
                    if (rr instanceof java.util.List) {
                        java.util.List<?> l2 = (java.util.List<?>) rr;
                        StringBuilder q = new StringBuilder("VRES LL(\"" + cmd + "\") n=" + l2.size());
                        for (int i = 0; i < l2.size() && i < 2; i++) q.append(" | ").append(l2.get(i));
                        android.util.Log.i("UiDump", q.toString());
                    } else {
                        android.util.Log.i("UiDump", "VRES LL(\"" + cmd + "\") -> " + rr);
                    }
                }
                Object r = ll.invoke(null, "getprop");
                if (r instanceof java.util.List) {
                    java.util.List<?> l = (java.util.List<?>) r;
                    StringBuilder pb = new StringBuilder("VRES LL(getprop) n=" + l.size());
                    for (int i = 0; i < l.size() && i < 3; i++) pb.append(" | ").append(l.get(i));
                    if (l.size() > 0) {
                        int hit = 0;
                        for (Object o : l)
                            if (o != null && (String.valueOf(o).contains("hw_")
                                    || String.valueOf(o).contains("huawei")
                                    || String.valueOf(o).contains("honor"))) hit++;
                        pb.append(" ; brandHits=").append(hit);
                    }
                    android.util.Log.i("UiDump", pb.toString());
                } else {
                    android.util.Log.i("UiDump", "VRES LL(getprop) -> " + r);
                }
            } catch (Throwable t) {
                android.util.Log.w("UiDump", "VRES LL probe fail: " + t);
            }
        } catch (Throwable t) {
            android.util.Log.w("UiDump", "VRES env fail: " + t);
        }
        /* Momo（mahoshojo）探针：直接读 App.get(1..27) 与 Java 侧 uid，定位哪一项判据是 -1/不一致。 */
        try {
            /* vdesk 进程里的 Application 就是目标的 App（handleBindApplication 换过）⇒ 它的
             * classloader 才含目标 dex；activity 本身可能还是引擎的 StubActivity（宿主 loader）。 */
            android.util.Log.i("UiDump", "MOMO probe activity=" + activity.getClass().getName()
                    + " loader0=" + activity.getClass().getClassLoader());
            ClassLoader cl = activity.getClass().getClassLoader();
            try {
                Object appObj = ((android.app.Activity) activity).getApplication();
                if (appObj != null) cl = appObj.getClass().getClassLoader();
            } catch (Throwable ignored) { }
            Class<?> appc = cl.loadClass("io.github.vvb2060.mahoshojo.App");
            java.lang.reflect.Method get = appc.getDeclaredMethod("get", int.class);
            get.setAccessible(true);
            /* 逐个打（不聚合）：个别 index 可能拖死/崩进程，聚合会丢整行。 */
            int[] idxs = {1, 2, 4, 5, 7, 8, 9, 10, 11, 13, 14, 15, 17, 18, 19, 23, 24, 25, 26, 27};
            for (int i : idxs) {
                String v;
                try { v = String.valueOf(get.invoke(null, Integer.valueOf(i))); }
                catch (Throwable t) { v = "ERR:" + t.getClass().getSimpleName(); }
                android.util.Log.i("UiDump", "MOMO get " + i + " = " + v);
            }
            long ju = -1;
            try { ju = android.system.Os.getuid(); } catch (Throwable ignored) { }
            android.util.Log.i("UiDump", "MOMO uid: Os.getuid=" + ju
                    + " Process.myUid=" + android.os.Process.myUid());
        } catch (Throwable t) {
            android.util.Log.w("UiDump", "MOMO probe fail: " + t);
        }
    }

    /**
     * 结果汇聚点直读：Hunter 的 MainActivity.W 是 YouAreLoser.dt2（Object[] a + int d），
     * 所有 ListItemBean 最终都存这里；adapter 里的列表只是过滤后的副本。
     * 递归两层扫字段，找元素类名以 com.zhenxi. 开头的 Object[]/List 并 toString。
     */
    public static void dumpResults(Object root) {
        g_scan_n = 0;
        g_item_n = 0;
        try {
            /* 优先按已知汇聚点：MainActivity.W = YouAreLoser.dt2{Object[] a; int d} */
            Object w = getField(root, "W");
            if (w != null) {
                Object[] a = (Object[]) getField(w, "a");
                Object dv = getField(w, "d");
                int d = (dv instanceof Integer) ? (Integer) dv : (a == null ? 0 : a.length);
                android.util.Log.i("UiDump", "VRES W.dt2 a=" + (a == null ? "null" : a.length) + " d=" + d);
                if (a != null) {
                    for (int i = 0; i < d && i < a.length; i++) {
                        dumpRow(a[i], i);
                        dumpRiskyOne(a[i]);
                    }
                }
            } else {
                android.util.Log.i("UiDump", "VRES: 没找到 MainActivity.W");
            }
            scanObj(root, 0);
            android.util.Log.i("UiDump", "==== VRES 结束 ====");
        }
        catch (Throwable t) { android.util.Log.w("UiDump", "VRES fail: " + t); }
    }

    /** 逐字段展开一行结果模型（co1/fo1/…）：String 字段原样、String 列表用 | 连接。 */
    private static void dumpRow(Object o, int idx) {
        if (o == null || g_item_n++ > 4096) return;
        StringBuilder sb = new StringBuilder();
        Class<?> c0 = o.getClass();
        sb.append(c0.getName());
        for (Class<?> c = c0; c != null && c != Object.class; c = c.getSuperclass()) {
            java.lang.reflect.Field[] fs;
            try { fs = c.getDeclaredFields(); } catch (Throwable t) { continue; }
            for (java.lang.reflect.Field f : fs) {
                try { f.setAccessible(true); } catch (Throwable ignored) { }
                Object v;
                try { v = f.get(o); } catch (Throwable t) { continue; }
                if (v == null) continue;
                if (v instanceof String) {
                    sb.append(' ').append(f.getName()).append("=[").append(v).append(']');
                } else if (v instanceof Enum) {
                    sb.append(' ').append(f.getName()).append('=').append(v);
                } else if (v instanceof Integer || v instanceof Boolean || v instanceof Long) {
                    sb.append(' ').append(f.getName()).append('=').append(v);
                } else if (v instanceof java.util.List) {
                    java.util.List<?> l = (java.util.List<?>) v;
                    if (l.isEmpty() || !(l.get(0) instanceof String)) continue;
                    sb.append(' ').append(f.getName()).append("=[");
                    for (int i = 0; i < l.size(); i++) {
                        if (i > 0) sb.append(" | ");
                        sb.append(l.get(i));
                    }
                    sb.append(']');
                }
                if (sb.length() > 12000) sb.append(" …(截断)");
            }
        }
        String s = sb.toString();
        final int CH = 3000;
        for (int i = 0; i < s.length(); i += CH)
            android.util.Log.i("UiDump", "VRES row[" + idx + "]="
                    + s.substring(i, Math.min(s.length(), i + CH)));
    }

    private static Object getField(Object o, String name) {
        if (o == null) return null;
        for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private static int g_scan_n = 0, g_item_n = 0;

    private static void scanObj(Object o, int depth) {
        if (o == null || depth > 2 || g_scan_n++ > 300) return;
        Class<?> c0 = o.getClass();
        String cn0 = c0.getName();
        if (g_scan_n < 30) android.util.Log.i("UiDump", "VRES scan d" + depth + " " + cn0);
        if (!cn0.startsWith("com.zhenxi.") && !cn0.startsWith("YouAreLoser.")) return;
        for (Class<?> c = c0; c != null && c != Object.class; c = c.getSuperclass()) {
            java.lang.reflect.Field[] fs;
            try { fs = c.getDeclaredFields(); } catch (Throwable t) { continue; }
            for (java.lang.reflect.Field f : fs) {
                try { f.setAccessible(true); } catch (Throwable ignored) { }
                Object v;
                try { v = f.get(o); } catch (Throwable t) { continue; }
                if (v == null) continue;
                if (v instanceof Object[]) {
                    Object[] a = (Object[]) v;
                    if (g_item_n < 30 && a.length > 0)
                        android.util.Log.i("UiDump", "VRES array? " + f.getName() + " n=" + a.length
                                + " first=" + (a[0] == null ? "null" : a[0].getClass().getName()));
                    if (a.length > 0 && a[0] != null
                            && a[0].getClass().getName().startsWith("com.zhenxi.")) {
                        android.util.Log.i("UiDump", "==== VRES array " + f.getName() + " n=" + a.length + " ====");
                        for (Object it : a) dumpItem(it);
                        continue;
                    }
                }
                if (v instanceof java.util.List) {
                    java.util.List<?> l = (java.util.List<?>) v;
                    if (!l.isEmpty() && l.get(0) != null
                            && l.get(0).getClass().getName().startsWith("com.zhenxi.")) {
                        android.util.Log.i("UiDump", "==== VRES list " + f.getName() + " n=" + l.size() + " ====");
                        for (Object it : l) dumpItem(it);
                        continue;
                    }
                }
                if (depth < 2) scanObj(v, depth + 1);
            }
        }
    }

    private static void dumpItem(Object o) {
        if (o == null || g_item_n > 4096) return;
        String s;
        try { s = String.valueOf(o); } catch (Throwable t) { s = "<toString failed>"; }
        final int CH = 3000;
        int idx = g_item_n++;
        for (int i = 0; i < s.length(); i += CH)
            android.util.Log.i("UiDump", "VRES item[" + idx + "]="
                    + s.substring(i, Math.min(s.length(), i + CH)));
    }

    private static Object invokeNoArg(Object o, String name) {
        try {
            for (java.lang.reflect.Method m : o.getClass().getMethods()) {
                if (m.getName().equals(name) && m.getParameterTypes().length == 0) {
                    m.setAccessible(true);
                    return m.invoke(o);
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("UiDump", "VRES invoke " + name + " fail: " + t);
        }
        return null;
    }

    private static void logChunk(String s) {
        final int CH = 3000;
        if (s == null) s = "";
        if (s.isEmpty()) { android.util.Log.i("UiDump", "VRES item=（空）"); return; }
        for (int i = 0, part = 0; i < s.length(); i += CH, part++)
            android.util.Log.i("UiDump", "VRES item[" + part + "]="
                    + s.substring(i, Math.min(s.length(), i + CH)));
    }


    /**
     * 调试用：把本进程**全部 Java 线程**的栈打到 logcat（tag VThreads）。
     * 触发：setprop debug.vdesk.dumpthreads &lt;任意变化值&gt;（native 监听线程）。
     * 用途：目标"检测项卡住不结束"时看谁在等锁/等 binder，不用 root、不用 debuggerd。
     */
    private static String readAttr(String name) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream("/proc/self/attr/" + name);
            byte[] b = new byte[256]; int n = in.read(b); in.close();
            return n > 0 ? new String(b, 0, n, "UTF-8").trim() : "";
        } catch (Throwable t) { return "<" + t.getClass().getSimpleName() + ">"; }
    }

    private static String readCtx() {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream("/proc/self/attr/current");
            byte[] b = new byte[256]; int n = in.read(b); in.close();
            return n > 0 ? new String(b, 0, n, "UTF-8").trim() : "";
        } catch (Throwable t) { return "<" + t + ">"; }
    }

    public static void dumpThreads() {
        try {
            android.util.Log.i("VThreads", "uid probe pid=" + android.os.Process.myPid()
                    + " Process.myUid=" + android.os.Process.myUid()
                    + " Os.getuid=" + android.system.Os.getuid()
                    + " context=" + readCtx() + " prev=" + readAttr("prev"));
            try {
                Object app = Class.forName("android.app.ActivityThread")
                        .getMethod("currentApplication").invoke(null);
                if (app != null) {
                    Class<?> ne = app.getClass().getClassLoader()
                            .loadClass("com.zhenxi.hunter.NativeEngine");
                    java.lang.reflect.Method pp = ne.getDeclaredMethod("popen", String.class);
                    pp.setAccessible(true);
                    for (String cmd : new String[]{"id", "ls -Z  /proc/self/exe",
                            "cat /proc/self/attr/prev"}) {
                        Object o = pp.invoke(null, cmd);
                        String ov = o == null ? "null" : String.valueOf(o);
                        android.util.Log.i("VThreads", "popen probe [" + cmd + "] len=" + ov.length()
                                + " val=[" + ov.replace("\n", "|") + "]");
                    }
                }
            } catch (Throwable t) {
                android.util.Log.w("VThreads", "popen probe fail: " + t);
            }
            java.util.Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
            for (java.util.Map.Entry<Thread, StackTraceElement[]> e : all.entrySet()) {
                Thread t = e.getKey();
                android.util.Log.i("VThreads", "\"" + t.getName() + "\" state=" + t.getState()
                        + " id=" + t.getId() + " daemon=" + t.isDaemon());
                StackTraceElement[] st = e.getValue();
                if (st == null) continue;
                for (int i = 0; i < st.length; i++) {
                    String s = st[i].toString();
                    if (s.startsWith("java.lang.Thread.") || s.startsWith("android.os.")) continue;
                    android.util.Log.i("VThreads", "    at " + s);
                }
            }
            android.util.Log.i("VThreads", "==== dump end（线程数 " + all.size() + "）====");
        } catch (Throwable t) {
            android.util.Log.w("VThreads", "dumpThreads failed: " + t);
        }
    }

    private UiDump() {
    }
}

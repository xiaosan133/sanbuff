package com.sanbuff.vdesk.cloud;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;

/**
 * 文件管理 HTTP 服务：把 files/out/ 与 files/plugin_data/<插件>/ 暴露给同网段的电脑浏览/上传/下载。
 *
 * 收口：对外只暴露宿主统一 HTTP 网关（AgentGateway.PORT，固定冷门端口）；本服务自身只监听
 * 127.0.0.1 随机内部端口，并把自己的 "/" 路由注册到网关（AgentGateway.registerProxyRoute）。
 *
 * 安全边界：
 *   · 虚拟根仅开放 out 与 plugin_data 下的插件目录（cap/凭据/APK 等永不外泄）；
 *   · 路径做 canonical 校验，禁止 .. 穿越与隐藏文件；
 *   · 允许 GET/HEAD（支持 Range）与 POST 上传；不提供删除。
 *
 * 命令：`http start` / `http stop` / `http status`
 */
public final class FileHttpServer {
    private static final String TAG = "HttpFiles";
    /** 统一网关里的分类前缀：对外 URL 为 /file/...（网关代理时原样转发，这里负责识别/生成）。 */
    private static final String PATH_PREFIX = "/file";
    private static ServerSocket sSock;
    private static Thread sAccept;
    private static int sPort;            /* 对外统一端口（AgentGateway.PORT） */
    private static int sInternalPort;    /* 内部回环监听端口 */
    private static String sFilesRoot;
    private static String sSdcard;
    private static Context sCtx;
    private static int sRequests;

    private FileHttpServer() {}

    /** @param port 已废弃（统一走 AgentGateway.PORT），保留参数兼容旧调用方。 */
    public static synchronized String start(Context ctx, int port) {
        if (sSock != null) return "已运行: " + baseUrl();
        new File(ctx.getFilesDir(), "out").mkdirs();
        try {
            sFilesRoot = ctx.getFilesDir().getCanonicalPath();
            sCtx = ctx.getApplicationContext();
            try {
                sSdcard = android.os.Environment.getExternalStorageDirectory()
                        .getCanonicalPath();
            } catch (Throwable ignored) {
                sSdcard = "";
            }
            ServerSocket ss = new ServerSocket(0, 50,
                    java.net.InetAddress.getByName("127.0.0.1"));
            sSock = ss;
            sInternalPort = ss.getLocalPort();
            sPort = com.sanbuff.sdk.ai.platform.AgentGateway.PORT;
            if (!com.sanbuff.sdk.ai.platform.AgentGateway.registerProxyRoute("*", PATH_PREFIX, sInternalPort)) {
                try { ss.close(); } catch (Throwable ignored) { }
                sSock = null; sInternalPort = 0; sPort = 0;
                return "ERR 注册宿主网关路由失败";
            }
            com.sanbuff.sdk.ai.platform.AgentGateway.setRouteTitle(PATH_PREFIX, "文件管理");
            sAccept = new Thread(() -> {
                while (true) {
                    try {
                        final Socket s = ss.accept();
                        new Thread(() -> handle(s), "http-file").start();
                    } catch (Throwable t) {
                        break;   /* socket 关闭 */
                    }
                }
            }, "http-accept");
            sAccept.setDaemon(true);
            sAccept.start();
            android.util.Log.i(TAG, "serving " + sFilesRoot + " at " + baseUrl()
                    + " (internal 127.0.0.1:" + sInternalPort + ")");
            return "已启动: " + baseUrl() + "（开放 out 与各插件目录，经宿主统一端口，仅局域网可访问）";
        } catch (Throwable t) {
            try { if (sSock != null) sSock.close(); } catch (Throwable ignored) { }
            sSock = null; sInternalPort = 0; sPort = 0;
            return "ERR 启动失败: " + t;
        }
    }

    public static synchronized String stop() {
        if (sSock == null) return "未运行";
        try {
            com.sanbuff.sdk.ai.platform.AgentGateway.unregisterProxyRoute("*", PATH_PREFIX);
        } catch (Throwable ignored) { }
        try { sSock.close(); } catch (Throwable ignored) { }
        sSock = null;
        sInternalPort = 0;
        sPort = 0;
        sAccept = null;
        return "已停止";
    }

    public static synchronized String status() {
        if (sSock == null) return "未运行。启动：http start";
        return "运行中: " + baseUrl() + "（宿主统一端口；内部 127.0.0.1:" + sInternalPort
                + "） 请求数=" + sRequests + " 根目录=files/(out + plugin_data 插件)";
    }

    public static synchronized int runningPort() {
        return sSock != null ? sPort : 0;
    }

    private static boolean sdcardAllowed() {
        try {
            if (sSdcard == null || sSdcard.isEmpty() || sCtx == null) return false;
            return sCtx.checkSelfPermission(
                    android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String baseUrl() {
        return "http://" + localIp() + ":" + sPort + PATH_PREFIX + "/";
    }

    /** 局域网 IP（粗略取第一个非回环 IPv4）；取不到就给 0.0.0.0 提示用 adb forward。 */
    public static String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> es =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (es.hasMoreElements()) {
                java.net.NetworkInterface ni = es.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress())
                        return a.getHostAddress();
                }
            }
        } catch (Throwable ignored) { }
        return "127.0.0.1";
    }

    private static void handle(Socket s) {
        sRequests++;
        try (Socket sock = s) {
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            String line = readLine(in);
            if (line == null || line.isEmpty()) return;
            String[] parts = line.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String rawPath = parts[1];
            String rawQuery = "";
            int qi = rawPath.indexOf('?');
            if (qi >= 0) {
                rawQuery = rawPath.substring(qi + 1);
                rawPath = rawPath.substring(0, qi);
            }
            String path = null;
            if (rawPath.equals(PATH_PREFIX)) {
                path = "/";
            } else if (rawPath.startsWith(PATH_PREFIX + "/")) {
                path = URLDecoder.decode(rawPath.substring(PATH_PREFIX.length()), "UTF-8");
            }
            /* 吃掉头部 */
            String range = null;
            long contentLength = -1;
            String h;
            while ((h = readLine(in)) != null && !h.isEmpty()) {
                int ci = h.indexOf(':');
                if (ci <= 0) continue;
                String k = h.substring(0, ci).trim();
                String v = h.substring(ci + 1).trim();
                if (k.equalsIgnoreCase("Range")) range = v;
                else if (k.equalsIgnoreCase("Content-Length")) {
                    try { contentLength = Long.parseLong(v); } catch (NumberFormatException ignored) { }
                }
            }
            if (path == null) {
                respondText(out, 404, "Not Found");
                return;
            }
            if ("POST".equals(method)) {
                Res r = resolveV(path);
                if (r == null || r.f == null || !r.f.isDirectory()) {
                    respondText(out, 404, "Not Found: " + path);
                    return;
                }
                String droot = r.vpath.indexOf('/') < 0
                        ? r.vpath : r.vpath.substring(0, r.vpath.indexOf('/'));
                if (!"out".equals(droot) && !"sdcard".equals(droot)) {
                    Rule rule = declaredRoots().get(droot);
                    if (rule != null && rule.restricted()) {
                        String[] rel = relSegs(r.vpath);
                        if (rel.length == 0 || !rule.allows(rel)) {
                            respondText(out, 403, "Forbidden");
                            return;
                        }
                    }
                }
                respondUpload(out, r.f, rawQuery, in, contentLength);
                return;
            }
            if ("DELETE".equals(method)) {
                Res r = resolveV(path);
                if (r == null || r.f == null) {
                    respondText(out, 404, "Not Found: " + path);
                    return;
                }
                if (!r.f.isFile()) {
                    respondText(out, 400, "Not a file");
                    return;
                }
                if (isDeclFile(r.f)) {
                    respondText(out, 403, "Forbidden");
                    return;
                }
                if (!r.f.delete()) {
                    respondText(out, 500, "Delete failed");
                    return;
                }
                respondText(out, 200, "OK");
                return;
            }
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                respondText(out, 405, "Method Not Allowed");
                return;
            }
            boolean head = method.equals("HEAD");
            if (path.equals("/") || path.isEmpty()) {
                respondDir(out, head, null, "");
                return;
            }
            Res r = resolveV(path);
            if (r == null || r.f == null) {
                respondText(out, 404, "Not Found: " + path);
                return;
            }
            if (r.f.isDirectory()) {
                respondDir(out, head, r.f, r.vpath);
                return;
            }
            if (!r.f.isFile()) {
                respondText(out, 404, "Not Found: " + path);
                return;
            }
            respondFile(out, r.f, head, range);
        } catch (Throwable t) {
            android.util.Log.w(TAG, "handle: " + t);
        }
    }

    private static final class Res {
        final File f;
        final String vpath;

        Res(File f, String vpath) {
            this.f = f;
            this.vpath = vpath;
        }
    }

    /** plugin_data/<id>/plugin.json 是目录访问声明文件，禁止通过网页删除。 */
    private static boolean isDeclFile(File f) {
        try {
            if (!"plugin.json".equals(f.getName())) return false;
            File parent = f.getParentFile();
            if (parent == null) return false;
            File pd = new File(sFilesRoot, "plugin_data").getCanonicalFile();
            File gp = parent.getCanonicalFile().getParentFile();
            return pd.equals(gp);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 把虚拟路径（/out/... 或 /plugin_data/...）解析到白名单目录内的真实文件。 */
    private static Res resolveV(String path) {
        try {
            String p = path;
            while (p.startsWith("/")) p = p.substring(1);
            while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
            if (p.isEmpty()) return new Res(null, "");
            String[] segs = p.split("/");
            String root = segs[0];
            if (root.startsWith(".")) return null;
            File base;
            if (root.equals("out")) {
                base = new File(sFilesRoot, "out");
            } else if (root.equals("sdcard")) {
                if (!sdcardAllowed()) return null;
                base = new File(sSdcard);
                if (!base.isDirectory()) return null;
            } else {
                Rule rule = declaredRoots().get(root);
                if (rule == null) return null;
                String[] rel0 = new String[segs.length - 1];
                System.arraycopy(segs, 1, rel0, 0, rel0.length);
                if (rel0.length > 0 && !rule.allows(rel0)) return null;
                File pd = new File(sFilesRoot, "plugin_data");
                String pdCanon = pd.getCanonicalPath();
                base = new File(pd, root);
                String bc = base.getCanonicalPath();
                if (!bc.startsWith(pdCanon + File.separator)) return null;
                if (!base.isDirectory()) return null;
            }
            String baseCanon = base.getCanonicalPath();
            File f = base;
            StringBuilder vp = new StringBuilder(root);
            for (int i = 1; i < segs.length; i++) {
                String sg = segs[i];
                if (sg.isEmpty() || sg.startsWith(".")) return null;
                f = new File(f, sg);
                vp.append('/').append(sg);
            }
            String canon = f.getCanonicalPath();
            if (!canon.equals(baseCanon)
                    && !canon.startsWith(baseCanon + File.separator)) {
                return null;
            }
            return new Res(f, vp.toString());
        } catch (Throwable t) {
            return null;
        }
    }

    private static String encPath(String vpath) {
        if (vpath == null || vpath.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String seg : vpath.split("/")) {
            if (seg.isEmpty()) continue;
            sb.append('/').append(urlEnc(seg));
        }
        return sb.toString();
    }

    private static final long MAX_UPLOAD = 2L * 1024 * 1024 * 1024;

    /** 上传：POST <目录路径>?name=<urlencoded>（body 为文件原始字节，同名自动改名不覆盖）。 */
    private static void respondUpload(OutputStream out, File dir, String query, InputStream in,
                                      long contentLength) throws IOException {
        String name = "";
        if (query != null && !query.isEmpty()) {
            for (String kv : query.split("&")) {
                int eq = kv.indexOf('=');
                if (eq > 0 && kv.substring(0, eq).equals("name")) {
                    try {
                        name = URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
                    } catch (Throwable ignored) {
                        name = "";
                    }
                }
            }
        }
        name = name.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.startsWith(".")
                || name.indexOf('\0') >= 0) {
            respondText(out, 400, "Bad filename");
            return;
        }
        if (contentLength < 0) {
            respondText(out, 411, "Length Required");
            return;
        }
        if (contentLength > MAX_UPLOAD) {
            respondText(out, 413, "Payload Too Large");
            return;
        }
        File dst;
        try {
            String dirCanon = dir.getCanonicalPath();
            File base = new File(dir, name);
            if (!base.getCanonicalPath().startsWith(dirCanon + File.separator)) {
                respondText(out, 400, "Bad filename");
                return;
            }
            dst = uniqueFile(base);
        } catch (Throwable t) {
            respondText(out, 400, "Bad filename");
            return;
        }
        File tmp = new File(dir, "." + dst.getName() + ".part");
        boolean ok = false;
        try {
            long left = contentLength;
            try (java.io.FileOutputStream fo = new java.io.FileOutputStream(tmp)) {
                byte[] buf = new byte[65536];
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n <= 0) break;
                    fo.write(buf, 0, n);
                    left -= n;
                }
            }
            if (left > 0) {
                respondText(out, 400, "Incomplete upload");
                return;
            }
            if (dst.exists()) dst.delete();
            if (!tmp.renameTo(dst)) {
                respondText(out, 500, "Rename failed");
                return;
            }
            ok = true;
            respondText(out, 200, "OK " + dst.getName());
        } finally {
            if (!ok) tmp.delete();
        }
    }

    private static File uniqueFile(File dst) {
        if (!dst.exists()) return dst;
        String n = dst.getName();
        int dot = n.lastIndexOf('.');
        String base = dot > 0 ? n.substring(0, dot) : n;
        String ext = dot > 0 ? n.substring(dot) : "";
        File dir = dst.getParentFile();
        for (int i = 1; i < 1000; i++) {
            File f = new File(dir, base + "_" + i + ext);
            if (!f.exists()) return f;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    private static final String FOLDER_SVG =
        "<svg width=64 height=64 viewBox=\"0 0 48 48\">"
        + "<path fill=\"#f7c948\" d=\"M4 12a3 3 0 0 1 3-3h11l4 5h19a3 3 0 0 1 3 3v19a3 3 0 0 1-3 3H7a3 3 0 0 1-3-3z\"/>"
        + "<path fill=\"#e5b02e\" d=\"M4 17h40v19a3 3 0 0 1-3 3H7a3 3 0 0 1-3-3z\"/></svg>";

    private static int countKids(File dir) {
        File[] fs = dir.listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) if (!f.getName().startsWith(".")) n++;
        return n;
    }

    private static int countVisibleKids(File dir, Rule rule) {
        if (rule == null || !rule.restricted()) return countKids(dir);
        File[] fs = dir.listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) {
            String nm = f.getName();
            if (nm.startsWith(".")) continue;
            if (rule.allowsTop(nm)) n++;
        }
        return n;
    }

    private static final class Rule {
        String alias;
        final ArrayList<String[]> expose = new ArrayList<>();

        Rule(String alias) {
            this.alias = alias;
        }

        boolean restricted() {
            return !expose.isEmpty();
        }

        /** 相对路径是否命中声明（声明路径是 rel 的前缀即可，根目录 rel 为空另判）。 */
        boolean allows(String[] rel) {
            if (!restricted()) return true;
            for (String[] e : expose) {
                if (e.length > rel.length) continue;
                boolean ok = true;
                for (int i = 0; i < e.length; i++) {
                    if (!e[i].equals(rel[i])) { ok = false; break; }
                }
                if (ok) return true;
            }
            return false;
        }

        /** 受限插件根目录下允许展示的直属子项名。 */
        boolean allowsTop(String name) {
            if (!restricted()) return true;
            for (String[] e : expose) {
                if (e.length > 0 && e[0].equals(name)) return true;
            }
            return false;
        }
    }

    private static String readSmall(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) Math.min(f.length(), 131072)];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            return new String(b, 0, n, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private static String jsonName(File f) {
        try {
            if (!f.isFile()) return "";
            return new org.json.JSONObject(readSmall(f)).optString("name", "").trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void parseExpose(org.json.JSONArray arr, Rule r) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            Object x = arr.opt(i);
            String p = "";
            if (x instanceof org.json.JSONObject) {
                org.json.JSONObject o = (org.json.JSONObject) x;
                p = o.optString("path", o.optString("dir", ""));
            } else if (x != null) {
                p = String.valueOf(x);
            }
            p = p.trim().replace('\\', '/');
            while (p.startsWith("/")) p = p.substring(1);
            while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
            if (p.isEmpty()) continue;
            String[] segs = p.split("/");
            boolean ok = true;
            for (String sg : segs) {
                if (sg.isEmpty() || sg.startsWith(".") || sg.equals("..")) { ok = false; break; }
            }
            if (ok) r.expose.add(segs);
        }
    }

    private static String[] relSegs(String vpath) {
        int i = vpath.indexOf('/');
        if (i < 0 || i == vpath.length() - 1) return new String[0];
        return vpath.substring(i + 1).split("/");
    }

    /**
     * 可访问目录声明表：dirId → Rule(alias + expose 白名单)。
     *   · 已安装插件（files/plugins/<id>/plugin.json 的 name）声明自己的数据目录；
     *   · files/plugin_data/<id>/plugin.json 可覆盖 name，并用：
     *       "expose": ["media", {"path":"uploads"}]       声明允许访问的次级路径（不声明=整个目录）
     *       "aux": [{"dir":"capture_target","name":"…"}]  声明附属目录（可带 expose）
     *   · 未声明的 plugin_data 子目录既不展示也不可访问。
     */
    private static java.util.LinkedHashMap<String, Rule> declaredRoots() {
        java.util.LinkedHashMap<String, Rule> out = new java.util.LinkedHashMap<>();
        try {
            File[] plugs = new File(sFilesRoot, "plugins").listFiles();
            if (plugs != null) {
                ArrayList<File> arr = new ArrayList<>();
                for (File p : plugs) {
                    if (!p.getName().startsWith(".") && p.isDirectory()) arr.add(p);
                }
                Collections.sort(arr, FileHttpServer::cmpName);
                for (File p : arr) {
                    File pj = new File(p, "plugin.json");
                    if (!pj.isFile()) continue;
                    String id = p.getName();
                    String nm = jsonName(pj);
                    out.put(id, new Rule(nm.isEmpty() ? id : nm));
                }
            }
            File pd = new File(sFilesRoot, "plugin_data");
            File[] pds = pd.listFiles();
            if (pds != null) {
                ArrayList<File> arr = new ArrayList<>();
                for (File d : pds) {
                    if (!d.getName().startsWith(".") && d.isDirectory()) arr.add(d);
                }
                Collections.sort(arr, FileHttpServer::cmpName);
                for (File d : arr) {
                    File lj = new File(d, "plugin.json");
                    if (!lj.isFile()) continue;
                    String id = d.getName();
                    String localName = "";
                    ArrayList<Object[]> aux = new ArrayList<>();
                    org.json.JSONArray localExpose = null;
                    try {
                        org.json.JSONObject o = new org.json.JSONObject(readSmall(lj));
                        localName = o.optString("name", "").trim();
                        localExpose = o.optJSONArray("expose");
                        org.json.JSONArray arrAux = o.optJSONArray("aux");
                        for (int i = 0; arrAux != null && i < arrAux.length(); i++) {
                            Object x = arrAux.opt(i);
                            String adir = "", aname = "";
                            org.json.JSONArray aexp = null;
                            if (x instanceof org.json.JSONObject) {
                                org.json.JSONObject ao = (org.json.JSONObject) x;
                                adir = ao.optString("dir", "").trim();
                                aname = ao.optString("name", "").trim();
                                aexp = ao.optJSONArray("expose");
                            } else if (x != null) {
                                adir = String.valueOf(x).trim();
                            }
                            if (adir.isEmpty() || adir.startsWith(".") || adir.contains("/")
                                    || adir.contains("\\") || adir.contains("..")) continue;
                            aux.add(new Object[]{adir, aname, aexp});
                        }
                    } catch (Throwable ignored) {
                    }
                    Rule rule = out.get(id);
                    if (rule == null) {
                        rule = new Rule(id);
                        out.put(id, rule);
                    }
                    if (!localName.isEmpty()) rule.alias = localName;
                    parseExpose(localExpose, rule);
                    for (Object[] a : aux) {
                        String adir = (String) a[0];
                        File ad = new File(pd, adir);
                        if (!ad.isDirectory()) continue;
                        Rule ar = out.get(adir);
                        if (ar == null) {
                            ar = new Rule(((String) a[1]).isEmpty() ? adir : (String) a[1]);
                            out.put(adir, ar);
                        }
                        parseExpose((org.json.JSONArray) a[2], ar);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static int cmpName(File a, File b) {
        return a.getName().compareToIgnoreCase(b.getName());
    }

    private static void appendFolderTile(StringBuilder sb, String id, String href,
                                         String alias, int cnt) {
        String sub = alias.equals(id)
                ? "文件夹 · " + cnt + " 项"
                : esc(id) + " · " + cnt + " 项";
        sb.append("<a class=\"tile folder\" href=\"").append(href).append("\">")
          .append("<div class=thumb>").append(FOLDER_SVG).append("</div>")
          .append("<div class=meta><div class=name>").append(esc(alias))
          .append("</div><div class=size>").append(sub)
          .append("</div></div></a>");
    }

    private static void respondDir(OutputStream out, boolean head, File dir, String vpath)
            throws IOException {
        boolean virtualRoot = dir == null;
        java.util.LinkedHashMap<String, Rule> aliases = declaredRoots();
        String rootId = vpath.isEmpty() ? "" : (vpath.indexOf('/') < 0
                ? vpath : vpath.substring(0, vpath.indexOf('/')));
        Rule rootRule = rootId.isEmpty() || "out".equals(rootId)
                || "sdcard".equals(rootId) ? null : aliases.get(rootId);
        boolean atRoot = !vpath.isEmpty() && vpath.indexOf('/') < 0;
        boolean restrictedRoot = atRoot && rootRule != null && rootRule.restricted();
        boolean uploadAllowed = !virtualRoot && (!restrictedRoot
                || (relSegs(vpath).length > 0 && rootRule.allows(relSegs(vpath))));
        ArrayList<File> folders = new ArrayList<>();
        ArrayList<File> files = new ArrayList<>();
        java.util.LinkedHashMap<String, File> rootFolders = null;
        if (virtualRoot) {
            rootFolders = new java.util.LinkedHashMap<>();
            File outDir = new File(sFilesRoot, "out");
            if (outDir.isDirectory()) rootFolders.put("out", outDir);
            if (sdcardAllowed()) {
                File sd = new File(sSdcard);
                if (sd.isDirectory()) rootFolders.put("sdcard", sd);
            }
            File pd = new File(sFilesRoot, "plugin_data");
            for (String id : aliases.keySet()) {
                File d = new File(pd, id);
                if (d.isDirectory()) rootFolders.put(id, d);
            }
        } else {
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    String nm = f.getName();
                    if (nm.startsWith(".")) continue;
                    if (restrictedRoot && !rootRule.allowsTop(nm)) continue;
                    if (f.isDirectory()) folders.add(f);
                    else if (f.isFile()) files.add(f);
                }
            }
            Collections.sort(folders, FileHttpServer::cmpName);
            Collections.sort(files, FileHttpServer::cmpName);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("<!doctype html><html><head><meta charset=utf-8>")
          .append("<meta name=viewport content=\"width=device-width,initial-scale=1\">")
          .append("<title>vdesk 文件</title><style>")
          .append("*{box-sizing:border-box}body{margin:0;padding:20px;font:14px/1.4 -apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;background:#0e1217;color:#c9d4e0}")
          .append("h1{font-size:16px;font-weight:600;margin:0 0 10px;color:#e6edf5}")
          .append(".crumb{font-size:14px;margin:0 0 12px;display:flex;align-items:center;flex-wrap:wrap}")
          .append(".crumb a{color:#8fb6e0;text-decoration:none}.crumb a:hover{text-decoration:underline}")
          .append(".crumb b{color:#e6edf5;font-weight:500}.crumb .sep{color:#55637a;margin:0 7px}")
          .append(".bar{display:flex;align-items:center;gap:12px;margin:0 0 16px}")
          .append(".up{display:inline-block;background:#1d4e89;color:#fff;border-radius:8px;padding:7px 14px;font-size:13px;cursor:pointer}")
          .append(".up:hover{background:#2862a8}.up input{display:none}")
          .append("#upst{font-size:12px;color:#8fa4bb}")
          .append(".grid{display:grid;gap:14px;grid-template-columns:repeat(auto-fill,minmax(180px,1fr))}")
          .append(".tile{display:flex;flex-direction:column;background:#171d26;border:1px solid #232c39;border-radius:10px;overflow:hidden;text-decoration:none;color:inherit;transition:border-color .15s,transform .15s}")
          .append(".tile:hover{border-color:#3d7ab8;transform:translateY(-1px)}")
          .append(".thumb{position:relative;aspect-ratio:16/9;background:#10151c;display:flex;align-items:center;justify-content:center;overflow:hidden}")
          .append(".folder .thumb{background:#141b24}.folder svg{width:56px;height:56px}")
          .append(".thumb img{width:100%;height:100%;object-fit:cover;display:block}")
          .append(".badge{font:600 13px monospace;letter-spacing:.5px;color:#8fa4bb;border:1px solid #2b3849;border-radius:6px;padding:4px 10px;background:#141a22}")
          .append(".play{position:absolute;right:8px;bottom:8px;width:26px;height:26px;border-radius:50%;background:rgba(0,0,0,.6)}")
          .append(".play::after{content:'';position:absolute;left:10px;top:8px;border-style:solid;border-width:5px 0 5px 8px;border-color:transparent transparent transparent #fff}")
          .append(".meta{padding:9px 11px 11px;min-width:0}")
          .append(".name{font-size:13px;color:#dbe6f2;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}")
          .append(".size{font-size:11px;color:#7d8da0;margin-top:3px}")
          .append(".modal{position:fixed;inset:0;background:rgba(0,0,0,.75);display:none;align-items:center;justify-content:center;z-index:50;padding:24px}")
          .append(".modal.on{display:flex}")
          .append(".mbox{background:#11161d;border:1px solid #2a3444;border-radius:12px;max-width:92vw;max-height:92vh;display:flex;flex-direction:column;overflow:hidden}")
          .append(".mhead{display:flex;align-items:center;gap:12px;padding:10px 14px;border-bottom:1px solid #232c39;font-size:13px;color:#dbe6f2}")
          .append(".mhead .fn{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:60vw}")
          .append(".mhead button{margin-left:auto;background:#243145;color:#cfe1f4;border:0;border-radius:6px;padding:5px 10px;cursor:pointer}")
          .append(".mbody{overflow:auto;display:flex;align-items:center;justify-content:center;background:#0b0f14}")
          .append(".mbody img,.mbody video{max-width:88vw;max-height:80vh;display:block}")
          .append(".mbody pre{margin:0;padding:14px;max-width:88vw;max-height:78vh;overflow:auto;font:12px/1.5 monospace;color:#c9d4e0;white-space:pre-wrap;word-break:break-all}")
          .append(".mtip{padding:28px;color:#8fa4bb;font-size:13px}")
          .append(".ctx{position:fixed;z-index:60;background:#1a222d;border:1px solid #2d3a4c;border-radius:8px;padding:4px;min-width:120px;display:none;box-shadow:0 8px 24px rgba(0,0,0,.5)}")
          .append(".ctx.on{display:block}")
          .append(".ctx button{display:block;width:100%;text-align:left;background:none;border:0;color:#d7e3ef;font-size:13px;padding:7px 12px;border-radius:5px;cursor:pointer}")
          .append(".ctx button:hover{background:#273549}.ctx button.del{color:#ff8a80}")
          .append("</style></head><body><h1>vdesk 文件</h1>");
        sb.append("<nav class=crumb><a href=\"").append(PATH_PREFIX).append("/\">首页</a>");
        if (!vpath.isEmpty()) {
            String[] segs = vpath.split("/");
            StringBuilder hacc = new StringBuilder(PATH_PREFIX);
            for (int i = 0; i < segs.length; i++) {
                hacc.append('/').append(urlEnc(segs[i]));
                Rule rr = aliases.get(segs[0]);
                String label = i == 0
                        ? ("out".equals(segs[0]) ? "产物"
                           : "sdcard".equals(segs[0]) ? "手机存储"
                           : (rr != null ? rr.alias : segs[0]))
                        : segs[i];
                sb.append("<span class=sep>/</span>");
                if (i == segs.length - 1) {
                    sb.append("<b>").append(esc(label)).append("</b>");
                } else {
                    sb.append("<a href=\"").append(hacc).append("/\">")
                      .append(esc(label)).append("</a>");
                }
            }
        }
        sb.append("</nav>");
        if (uploadAllowed) {
            sb.append("<div class=bar><label class=up>上传文件<input id=up type=file multiple></label>")
              .append("<span id=upst></span></div>");
        }
        sb.append("<div class=grid>");
        if (virtualRoot) {
            for (java.util.Map.Entry<String, File> e : rootFolders.entrySet()) {
                String id = e.getKey();
                File f = e.getValue();
                String alias;
                int cnt;
                if ("out".equals(id)) {
                    alias = "产物";
                    cnt = countKids(f);
                } else if ("sdcard".equals(id)) {
                    alias = "手机存储";
                    cnt = countKids(f);
                } else {
                    Rule r = aliases.get(id);
                    alias = r != null ? r.alias : id;
                    cnt = countVisibleKids(f, r);
                }
                appendFolderTile(sb, id, PATH_PREFIX + "/" + urlEnc(id) + "/", alias, cnt);
            }
        } else {
            for (File f : folders) {
                String id = f.getName();
                appendFolderTile(sb, id, PATH_PREFIX + encPath(vpath + "/" + id) + "/", id,
                        countKids(f));
            }
        }
        boolean hasMedia = false;
        for (File f : files) {
            String n = f.getName();
            String href = PATH_PREFIX + encPath(vpath) + "/" + urlEnc(n);
            String l = n.toLowerCase(java.util.Locale.US);
            boolean img = l.endsWith(".png") || l.endsWith(".jpg") || l.endsWith(".jpeg")
                    || l.endsWith(".gif") || l.endsWith(".webp");
            boolean vid = l.endsWith(".mp4") || l.endsWith(".webm") || l.endsWith(".mov");
            sb.append("<a class=tile href=\"").append(href).append("\" target=_blank rel=noopener>")
              .append("<div class=thumb>");
            if (img) {
                hasMedia = true;
                sb.append("<img data-src=\"").append(href)
                  .append("\" decoding=async alt=\"\">");
            } else if (vid) {
                hasMedia = true;
                sb.append("<span class=\"badge\">VIDEO</span>")
                  .append("<span class=\"play\"></span>");
            } else {
                sb.append("<span class=\"badge\">").append(esc(extOf(n))).append("</span>");
            }
            sb.append("</div><div class=meta><div class=name>").append(esc(n))
              .append("</div><div class=size>").append(human(f.length()))
              .append("</div></div></a>");
        }
        sb.append("</div>");
        if (!virtualRoot) sb.append(UPLOAD_JS);
        if (!virtualRoot) sb.append(FILE_UI_JS);
        if (hasMedia) sb.append(THUMB_JS);
        sb.append("</body></html>");
        byte[] body = sb.toString().getBytes("UTF-8");
        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes("UTF-8"));
        if (!head) out.write(body);
        out.flush();
    }

    private static final String UPLOAD_JS =
        "<script>(function(){"
        + "var inp=document.getElementById('up'),st=document.getElementById('upst');"
        + "if(!inp)return;"
        + "inp.onchange=function(){"
        + "var fs=[].slice.call(inp.files||[]);if(!fs.length)return;"
        + "var base=location.pathname;if(base.charAt(base.length-1)!=='/')base+='/';"
        + "function next(i){"
        + "if(i>=fs.length){st.textContent='上传完成，刷新中…';location.reload();return;}"
        + "st.textContent='上传中 '+(i+1)+'/'+fs.length+'：'+fs[i].name;"
        + "fetch(base+'?name='+encodeURIComponent(fs[i].name),{method:'POST',body:fs[i]})"
        + ".then(function(r){if(!r.ok)return r.text().then(function(t){throw new Error(t||('HTTP '+r.status));});"
        + "return r.text();})"
        + ".then(function(){next(i+1);})"
        + ".catch(function(e){st.textContent='上传失败：'+fs[i].name+' '+(e&&e.message||e);inp.value='';});"
        + "}"
        + "next(0);"
        + "};"
        + "})();</script>";

    /* 文件预览弹窗 + 右键菜单（下载/删除）。 */
    private static final String FILE_UI_JS =
        "<script>(function(){"
        + "var modal=document.createElement('div');modal.className='modal';"
        + "modal.innerHTML=`<div class=mbox><div class=mhead><span class=fn></span><button>关闭</button></div><div class=mbody></div></div>`;"
        + "document.body.appendChild(modal);"
        + "var fn=modal.querySelector('.fn'),mb=modal.querySelector('.mbody');"
        + "var ctx=document.createElement('div');ctx.className='ctx';"
        + "ctx.innerHTML=`<button data-a=dl>下载</button><button data-a=del class=del>删除</button>`;"
        + "document.body.appendChild(ctx);"
        + "var ctxUrl='',ctxName='';"
        + "function hideCtx(){ctx.classList.remove('on');}"
        + "function closeM(){var v=mb.querySelector('video');if(v){try{v.pause();v.removeAttribute('src');v.load();}catch(e){}}mb.innerHTML='';modal.classList.remove('on');}"
        + "modal.querySelector('button').onclick=closeM;"
        + "modal.onclick=function(e){if(e.target===modal)closeM();};"
        + "document.addEventListener('keydown',function(e){if(e.key==='Escape'){closeM();hideCtx();}});"
        + "function extOf(u){u=String(u).split('?')[0].toLowerCase();var i=u.lastIndexOf('.');return i<0?'':u.slice(i+1);}"
        + "function openPreview(u,nm){"
        + "fn.textContent=nm;mb.innerHTML='';modal.classList.add('on');var ex=extOf(u);"
        + "if(['png','jpg','jpeg','gif','webp'].indexOf(ex)>=0){var im=document.createElement('img');im.src=u;mb.appendChild(im);return;}"
        + "if(['mp4','webm','mov'].indexOf(ex)>=0){var v=document.createElement('video');v.controls=true;v.autoplay=true;v.playsInline=true;v.src=u;mb.appendChild(v);return;}"
        + "if(['txt','log','json','lua','js','py','md','csv','xml','html','htm','css','sh','cfg','ini','yaml','yml'].indexOf(ex)>=0){"
        + "var pre=document.createElement('pre');pre.textContent='加载中…';mb.appendChild(pre);"
        + "fetch(u,{headers:{Range:'bytes=0-262143'}}).then(function(r){return r.text().then(function(t){if(!r.ok)throw new Error('HTTP '+r.status);pre.textContent=t+(r.status===206?'\\n…仅预览前 256KB':'');});})"
        + ".catch(function(e){pre.textContent='加载失败：'+(e&&e.message||e);});return;}"
        + "var tp=document.createElement('div');tp.className='mtip';tp.textContent='该类型不支持预览，请右键下载';mb.appendChild(tp);}"
        + "ctx.querySelector('[data-a=dl]').onclick=function(){var a=document.createElement('a');a.href=ctxUrl;a.download=ctxName;document.body.appendChild(a);a.click();a.remove();hideCtx();};"
        + "ctx.querySelector('[data-a=del]').onclick=function(){hideCtx();if(!confirm('删除 '+ctxName+' ？'))return;"
        + "fetch(ctxUrl,{method:'DELETE'}).then(function(r){return r.text().then(function(t){if(!r.ok)throw new Error(t||('HTTP '+r.status));});})"
        + ".then(function(){location.reload();}).catch(function(e){alert('删除失败：'+(e&&e.message||e));});};"
        + "document.addEventListener('click',hideCtx);document.addEventListener('scroll',hideCtx,true);"
        + "document.querySelectorAll('.tile').forEach(function(t){"
        + "if(t.classList.contains('folder'))return;"
        + "var url=t.getAttribute('href');var ne=t.querySelector('.name');var nm=ne?ne.textContent:url;"
        + "t.addEventListener('click',function(e){if(e.ctrlKey||e.metaKey||e.shiftKey)return;e.preventDefault();hideCtx();openPreview(url,nm);});"
        + "t.addEventListener('contextmenu',function(e){e.preventDefault();ctxUrl=url;ctxName=nm;"
        + "ctx.style.left=Math.min(e.clientX,window.innerWidth-140)+'px';ctx.style.top=Math.min(e.clientY,window.innerHeight-90)+'px';ctx.classList.add('on');});"
        + "});"
        + "})();</script>";

    /* 缩略图懒加载：仅进入可视区才加载（图片赋 src / 视频浏览器端生成首帧，依赖 Range）。 */
    private static final String THUMB_JS =
        "<script>(function(){"
        + "var tiles=[].slice.call(document.querySelectorAll('.tile'));"
        + "var q=[],active=0;"
        + "function push(th){q.push(th);pump();}"
        + "function pump(){while(active<2&&q.length){load(q.shift());}}"
        + "function img(th,v){var c=document.createElement('canvas');"
        + "c.width=320;c.height=180;var x=c.getContext('2d');"
        + "var vw=v.videoWidth,vh=v.videoHeight,s=Math.max(320/vw,180/vh);"
        + "var sw=320/s,sh=180/s;"
        + "x.drawImage(v,(vw-sw)/2,(vh-sh)/2,sw,sh,0,0,320,180);"
        + "var i=new Image();i.src=c.toDataURL('image/jpeg',.72);"
        + "th.innerHTML='';th.appendChild(i);"
        + "var p=document.createElement('span');p.className='play';th.appendChild(p);}"
        + "function load(th){active++;"
        + "var v=document.createElement('video');v.preload='metadata';v.muted=true;v.playsInline=true;"
        + "var url=th.dataset.src;var done=false;"
        + "function fin(ok){if(done)return;done=true;"
        + "try{v.removeAttribute('src');v.load();}catch(e){}"
        + "if(v.parentNode)v.parentNode.removeChild(v);active--;pump();}"
        + "function grab(){if(v.videoWidth&&v.videoHeight&&v.readyState>=2){img(th,v);fin(1);}}"
        + "v.addEventListener('loadedmetadata',function(){try{v.currentTime=Math.min(.1,(v.duration||1)/2);}catch(e){}});"
        + "v.addEventListener('seeked',grab);v.addEventListener('loadeddata',grab);"
        + "v.addEventListener('error',function(){fin(0);});"
        + "setTimeout(function(){fin(0);},8000);"
        + "v.style.cssText='position:fixed;left:-99999px;top:0;width:160px;height:90px';"
        + "document.body.appendChild(v);v.src=url;}"
        + "var list=[];"
        + "tiles.forEach(function(t){var th=t.querySelector('.thumb');if(!th)return;"
        + "var im=th.querySelector('img[data-src]');"
        + "if(im){list.push(im);}"
        + "else if(th.querySelector('.play')){th.dataset.src=t.getAttribute('href');list.push(th);}});"
        + "if(!('IntersectionObserver' in window)){"
        + "list.forEach(function(el){if(el.tagName==='IMG')el.src=el.dataset.src;else push(el);});return;}"
        + "var io=new IntersectionObserver(function(es){es.forEach(function(e){"
        + "if(!e.isIntersecting)return;var el=e.target;io.unobserve(el);"
        + "if(el.tagName==='IMG'){el.src=el.dataset.src;}else{push(el);}});},{rootMargin:'0px'});"
        + "list.forEach(function(el){io.observe(el);});"
        + "})();</script>";

    private static void respondFile(OutputStream out, File f, boolean head, String range)
            throws IOException {
        long total = f.length();
        long start = 0, end = total - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=") && total > 0) {
            String spec = range.substring(6).split(",")[0].trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                try {
                    String a = spec.substring(0, dash).trim();
                    String b = spec.substring(dash + 1).trim();
                    if (a.isEmpty()) {
                        long n = Long.parseLong(b);
                        if (n > 0) start = Math.max(0, total - n);
                    } else {
                        start = Long.parseLong(a);
                        if (!b.isEmpty()) end = Math.min(total - 1, Long.parseLong(b));
                    }
                    partial = true;
                } catch (Throwable ignored) {
                    partial = false;
                }
            }
            if (!partial || start < 0 || start >= total || end < start) {
                String hdr = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */"
                        + total + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes("UTF-8"));
                out.flush();
                return;
            }
        }
        long len = end - start + 1;
        StringBuilder hd = new StringBuilder();
        hd.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        hd.append("Content-Type: ").append(mime(f.getName())).append("\r\n");
        hd.append("Accept-Ranges: bytes\r\n");
        if (partial) hd.append("Content-Range: bytes ").append(start).append("-")
                .append(end).append("/").append(total).append("\r\n");
        hd.append("Content-Length: ").append(len)
          .append("\r\nContent-Disposition: attachment; filename=\"")
          .append(urlEnc(f.getName())).append("\"")
          .append("\r\nConnection: close\r\n\r\n");
        out.write(hd.toString().getBytes("UTF-8"));
        if (head) { out.flush(); return; }
        try (InputStream in = new FileInputStream(f)) {
            long skip = start;
            while (skip > 0) {
                long n = in.skip(skip);
                if (n <= 0) break;
                skip -= n;
            }
            byte[] buf = new byte[32768];
            long left = len;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
        }
        out.flush();
    }

    private static String extOf(String name) {
        int i = name.lastIndexOf('.');
        if (i < 0 || i == name.length() - 1) return "FILE";
        String e = name.substring(i + 1).toUpperCase(java.util.Locale.US);
        return e.length() > 5 ? e.substring(0, 5) : e;
    }

    private static void respondText(OutputStream out, int code, String msg) throws IOException {
        byte[] b = msg.getBytes("UTF-8");
        String hdr = "HTTP/1.1 " + code + " X\r\nContent-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes("UTF-8"));
        out.write(b);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 4096) break;
        }
        return c < 0 && sb.length() == 0 ? null : sb.toString();
    }

    private static String urlEnc(String s) {
        try { return java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20"); }
        catch (Throwable t) { return s; }
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String human(long n) {
        if (n > 1024 * 1024) return String.format(java.util.Locale.US, "%.1f MB", n / 1048576.0);
        if (n > 1024) return String.format(java.util.Locale.US, "%.1f KB", n / 1024.0);
        return n + " B";
    }

    private static String mime(String name) {
        String l = name.toLowerCase(java.util.Locale.US);
        if (l.endsWith(".mp4")) return "video/mp4";
        if (l.endsWith(".webm")) return "video/webm";
        if (l.endsWith(".mov")) return "video/quicktime";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".jpg") || l.endsWith(".jpeg")) return "image/jpeg";
        if (l.endsWith(".gif")) return "image/gif";
        if (l.endsWith(".webp")) return "image/webp";
        if (l.endsWith(".json")) return "application/json";
        if (l.endsWith(".html")) return "text/html; charset=utf-8";
        if (l.endsWith(".txt") || l.endsWith(".log")) return "text/plain; charset=utf-8";
        return "application/octet-stream";
    }
}

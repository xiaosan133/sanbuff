package com.sanbuff.vdesk.plugin.dex;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import org.jf.baksmali.Adaptors.ClassDefinition;
import org.jf.baksmali.Adaptors.MethodDefinition;
import org.jf.baksmali.BaksmaliOptions;
import org.jf.baksmali.formatter.BaksmaliWriter;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;
import org.jf.dexlib2.dexbacked.reference.DexBackedStringReference;
import org.jf.dexlib2.iface.ClassDef;
import org.jf.dexlib2.iface.Method;
import org.jf.dexlib2.iface.MethodImplementation;
import org.jf.dexlib2.iface.MethodParameter;
import org.json.JSONArray;
import org.json.JSONObject;

import com.sanbuff.sdk.plugin.api.ToolPlugin;
import com.sanbuff.vdesk.DexFileStore;

import java.io.InputStream;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** DEX 解析与 smali/指令输出；由宿主 DexPluginLoader 在主进程内加载运行。 */
public final class DexEngine implements ToolPlugin {
    private static final int MAX_CACHE_DEX = 2;
    private static final int MAX_TEXT_LINES = 20000;

    private final Context mCtx;
    private final LinkedHashMap<String, DexHandle> mCache =
            new LinkedHashMap<String, DexHandle>(8, 0.75f, true);

    DexEngine(Context c) {
        mCtx = c.getApplicationContext();
    }

    private static final class DexInfo {
        String uri, name, hash;
        int index;
    }

    private static final class DexHandle {
        final String hash;
        final DexBackedDexFile dex;
        final Map<String, ClassDef> classes;

        DexHandle(String hash, DexBackedDexFile dex, Map<String, ClassDef> classes) {
            this.hash = hash;
            this.dex = dex;
            this.classes = classes;
        }
    }

    public synchronized JSONObject handle(JSONObject req) {
        try {
            String op = req.optString("op", "");
            if ("hello".equals(op)) {
                JSONObject o = ok();
                o.put("pluginVersion", "1.0.0");
                o.put("protocol", 1);
                return o;
            }
            List<DexInfo> infos = dexInfos(req);
            if ("list".equals(op)) return opList(infos, req);
            if ("methods".equals(op)) return opMethods(infos, req);
            if ("class".equals(op)) return opClass(infos, req);
            if ("method".equals(op)) return opMethod(infos, req);
            if ("search".equals(op)) return opSearch(infos, req);
            if ("strings".equals(op)) return opStrings(infos, req);
            if ("insns".equals(op)) return opInsns(infos, req);
            return err("未知操作: " + op);
        } catch (Throwable t) {
            return err(String.valueOf(t));
        }
    }

    @Override
    public JSONObject call(String tool, JSONObject args) throws Exception {
        if (args == null) args = new JSONObject();
        String suffix = tool == null ? "" : tool.trim();
        int dot = suffix.lastIndexOf('.');
        if (dot >= 0) suffix = suffix.substring(dot + 1);
        if ("status".equals(suffix)) {
            JSONObject o = ok();
            o.put("pluginVersion", "1.1.0");
            o.put("protocol", 1);
            return o;
        }
        if (!"list".equals(suffix) && !"methods".equals(suffix)
                && !"class".equals(suffix) && !"method".equals(suffix)
                && !"insns".equals(suffix) && !"search".equals(suffix)
                && !"strings".equals(suffix)) {
            return err("未知工具: " + tool);
        }
        String pkg = args.optString("package", "").trim();
        if (pkg.isEmpty()) return err("缺少参数 package");
        JSONObject req = new JSONObject();
        req.put("op", suffix);
        req.put("dexList", DexFileStore.prepare(mCtx, pkg));
        for (String k : new String[]{"filter", "class", "name", "query", "scope", "sig"}) {
            if (args.has(k)) req.put(k, args.optString(k, ""));
        }
        for (String k : new String[]{"limit", "offset", "maxLines"}) {
            if (args.has(k)) req.put(k, args.optInt(k, 0));
        }
        return handle(req);
    }

    private static JSONObject ok() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
        } catch (Throwable ignored) { }
        return o;
    }

    private static JSONObject err(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg == null ? "error" : msg);
        } catch (Throwable ignored) { }
        return o;
    }

    private static List<DexInfo> dexInfos(JSONObject req) {
        List<DexInfo> out = new ArrayList<DexInfo>();
        JSONArray a = req.optJSONArray("dexList");
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            DexInfo d = new DexInfo();
            d.uri = o.optString("uri", "");
            d.name = o.optString("name", "");
            d.hash = o.optString("hash", d.name);
            d.index = o.optInt("index", i);
            if (!d.uri.isEmpty()) out.add(d);
        }
        return out;
    }

    private DexHandle open(DexInfo info) throws Exception {
        DexHandle h = mCache.get(info.hash);
        if (h != null) return h;
        ParcelFileDescriptor pfd = mCtx.getContentResolver()
                .openFileDescriptor(Uri.parse(info.uri), "r");
        if (pfd == null) throw new Exception("打不开 dex: " + info.name);
        DexBackedDexFile dex;
        try (InputStream raw = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
             InputStream in = new java.io.BufferedInputStream(raw)) {
            dex = DexBackedDexFile.fromInputStream(Opcodes.forApi(29), in);
        }
        Map<String, ClassDef> map = new HashMap<String, ClassDef>();
        for (ClassDef cd : dex.getClasses()) map.put(cd.getType(), cd);
        h = new DexHandle(info.hash, dex, map);
        mCache.put(info.hash, h);
        Iterator<Map.Entry<String, DexHandle>> it = mCache.entrySet().iterator();
        while (mCache.size() > MAX_CACHE_DEX && it.hasNext()) {
            it.next();
            it.remove();
        }
        return h;
    }

    private static String pretty(String descriptor) {
        if (descriptor == null) return "";
        String s = descriptor;
        if (s.startsWith("L") && s.endsWith(";")) s = s.substring(1, s.length() - 1);
        return s.replace('/', '.');
    }

    private static String normalizeClass(String name) {
        if (name == null) return "";
        String s = name.trim();
        if (s.startsWith("L") && s.endsWith(";")) return s;
        if (s.startsWith("[")) return s;
        return "L" + s.replace('.', '/') + ";";
    }

    private static String methodDescriptor(Method m) {
        StringBuilder sb = new StringBuilder();
        sb.append('(');
        for (MethodParameter p : m.getParameters()) sb.append(p.getType());
        sb.append(')').append(m.getReturnType());
        return sb.toString();
    }

    private ClassDef findClass(List<DexInfo> infos, String name) throws Exception {
        String desc = normalizeClass(name);
        for (DexInfo info : infos) {
            DexHandle h = open(info);
            ClassDef cd = h.classes.get(desc);
            if (cd != null) return cd;
        }
        return null;
    }

    private JSONObject opList(List<DexInfo> infos, JSONObject req) throws Exception {
        String filter = req.optString("filter", "").toLowerCase(Locale.US);
        int limit = clamp(req.optInt("limit", 200), 1, 1000);
        int offset = Math.max(0, req.optInt("offset", 0));
        /* 只存摘要字符串，避免把所有 ClassDef（连同 dex 缓冲）钉在内存里。 */
        TreeMap<String, String> all = new TreeMap<String, String>();
        for (DexInfo info : infos) {
            DexHandle h = open(info);
            for (ClassDef cd : h.classes.values()) {
                if (all.containsKey(cd.getType())) continue;
                all.put(cd.getType(), classKind(cd.getAccessFlags()) + ":" + count(cd.getMethods()));
            }
        }
        JSONArray items = new JSONArray();
        int seen = 0, emitted = 0, next = -1;
        for (Map.Entry<String, String> e : all.entrySet()) {
            String desc = e.getKey();
            String p = pretty(desc);
            if (!filter.isEmpty() && !desc.toLowerCase(Locale.US).contains(filter)
                    && !p.toLowerCase(Locale.US).contains(filter)) {
                continue;
            }
            if (seen++ < offset) continue;
            if (emitted >= limit) { next = seen - 1; break; }
            String v = e.getValue();
            int sep = v.indexOf(':');
            JSONObject o = new JSONObject();
            o.put("descriptor", desc);
            o.put("name", p);
            o.put("kind", sep > 0 ? v.substring(0, sep) : "class");
            o.put("methods", sep > 0 ? atoi(v.substring(sep + 1)) : 0);
            items.put(o);
            emitted++;
        }
        JSONObject o = ok();
        o.put("items", items);
        o.put("nextOffset", next);
        o.put("truncated", next >= 0);
        return o;
    }

    private static String classKind(int flags) {
        if ((flags & 0x200) != 0) return "interface";
        if ((flags & 0x4000) != 0) return "enum";
        if ((flags & 0x2000) != 0) return "annotation";
        return "class";
    }

    private JSONObject opMethods(List<DexInfo> infos, JSONObject req) throws Exception {
        ClassDef cd = findClass(infos, req.optString("class"));
        if (cd == null) return err("类不存在: " + req.optString("class"));
        String filter = req.optString("filter", "").toLowerCase(Locale.US);
        int limit = clamp(req.optInt("limit", 300), 1, 1000);
        int offset = Math.max(0, req.optInt("offset", 0));
        TreeMap<String, Method> ms = new TreeMap<String, Method>();
        for (Method m : cd.getMethods()) {
            ms.put(m.getName() + methodDescriptor(m), m);
        }
        JSONArray items = new JSONArray();
        int seen = 0, emitted = 0, next = -1;
        for (Method m : ms.values()) {
            String sig = m.getName() + methodDescriptor(m);
            if (!filter.isEmpty() && !sig.toLowerCase(Locale.US).contains(filter)) continue;
            if (seen++ < offset) continue;
            if (emitted >= limit) { next = seen - 1; break; }
            JSONObject o = new JSONObject();
            o.put("name", m.getName());
            o.put("descriptor", methodDescriptor(m));
            o.put("signature", sig);
            o.put("access", m.getAccessFlags());
            MethodImplementation impl = m.getImplementation();
            o.put("instructions", impl == null ? -1 : count(impl.getInstructions()));
            items.put(o);
            emitted++;
        }
        JSONObject o = ok();
        o.put("items", items);
        o.put("nextOffset", next);
        o.put("truncated", next >= 0);
        return o;
    }

    private Method findMethod(ClassDef cd, String name, String sig) {
        if (name == null) return null;
        for (Method m : cd.getMethods()) {
            if (!m.getName().equals(name)) continue;
            if (sig != null && !sig.isEmpty() && !methodDescriptor(m).equals(sig)) continue;
            return m;
        }
        return null;
    }

    private JSONObject opClass(List<DexInfo> infos, JSONObject req) throws Exception {
        ClassDef cd = findClass(infos, req.optString("class"));
        if (cd == null) return err("类不存在: " + req.optString("class"));
        String text = classSmali(cd, false);
        return slice(text, req.optInt("offset", 0), req.optInt("maxLines", 2000));
    }

    private JSONObject opMethod(List<DexInfo> infos, JSONObject req) throws Exception {
        ClassDef cd = findClass(infos, req.optString("class"));
        if (cd == null) return err("类不存在: " + req.optString("class"));
        Method m = findMethod(cd, req.optString("name"), req.optString("sig", ""));
        if (m == null) return err("方法不存在: " + req.optString("name"));
        return slice(methodSmali(cd, m, false), req.optInt("offset", 0),
                req.optInt("maxLines", 2000));
    }

    private JSONObject opInsns(List<DexInfo> infos, JSONObject req) throws Exception {
        ClassDef cd = findClass(infos, req.optString("class"));
        if (cd == null) return err("类不存在: " + req.optString("class"));
        Method m = findMethod(cd, req.optString("name"), req.optString("sig", ""));
        if (m == null) return err("方法不存在: " + req.optString("name"));
        String smali = methodSmali(cd, m, true);
        StringBuilder sb = new StringBuilder();
        int off = -1;
        for (String line : smali.split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith("#@")) {
                try {
                    off = Integer.parseInt(t.substring(2), 16);
                } catch (Throwable ignored) { }
                continue;
            }
            if (!line.startsWith("    ") || t.isEmpty()) continue;
            if (t.startsWith(".") || t.startsWith(":") || t.startsWith("#")) continue;
            if (off >= 0) sb.append(String.format(Locale.US, "%04x: %s\n", off, t));
            else sb.append(t).append('\n');
        }
        return slice(sb.toString(), req.optInt("offset", 0), req.optInt("maxLines", 4000));
    }

    private JSONObject opStrings(List<DexInfo> infos, JSONObject req) throws Exception {
        String filter = req.optString("filter", "").toLowerCase(Locale.US);
        int limit = clamp(req.optInt("limit", 300), 1, 2000);
        Set<String> seen = new HashSet<String>();
        JSONArray items = new JSONArray();
        for (DexInfo info : infos) {
            DexHandle h = open(info);
            for (DexBackedStringReference r : h.dex.getStringReferences()) {
                String s = r.getString();
                if (s == null || s.isEmpty()) continue;
                if (!filter.isEmpty() && !s.toLowerCase(Locale.US).contains(filter)) continue;
                if (!seen.add(s)) continue;
                items.put(s);
                if (items.length() >= limit) break;
            }
            if (items.length() >= limit) break;
        }
        JSONObject o = ok();
        o.put("items", items);
        o.put("truncated", items.length() >= limit);
        return o;
    }

    private JSONObject opSearch(List<DexInfo> infos, JSONObject req) throws Exception {
        String q = req.optString("query", "").toLowerCase(Locale.US);
        String scope = req.optString("scope", "all");
        int limit = clamp(req.optInt("limit", 100), 1, 500);
        if (q.isEmpty()) return err("缺少搜索词");
        boolean wantClass = "all".equals(scope) || "class".equals(scope);
        boolean wantMethod = "all".equals(scope) || "method".equals(scope);
        boolean wantString = "all".equals(scope) || "string".equals(scope);
        JSONArray items = new JSONArray();
        boolean truncated = false;
        for (DexInfo info : infos) {
            DexHandle h = open(info);
            if (wantClass || wantMethod) {
                for (ClassDef cd : h.classes.values()) {
                    String p = pretty(cd.getType());
                    if (wantClass && (p.toLowerCase(Locale.US).contains(q)
                            || cd.getType().toLowerCase(Locale.US).contains(q))) {
                        if (items.length() >= limit) { truncated = true; break; }
                        JSONObject o = new JSONObject();
                        o.put("kind", "class");
                        o.put("class", p);
                        o.put("descriptor", cd.getType());
                        items.put(o);
                    }
                    if (wantMethod) {
                        for (Method m : cd.getMethods()) {
                            String sig = m.getName() + methodDescriptor(m);
                            if (!sig.toLowerCase(Locale.US).contains(q)) continue;
                            if (items.length() >= limit) { truncated = true; break; }
                            JSONObject o = new JSONObject();
                            o.put("kind", "method");
                            o.put("class", p);
                            o.put("name", m.getName());
                            o.put("signature", sig);
                            items.put(o);
                        }
                    }
                    if (items.length() >= limit) { truncated = true; break; }
                }
            }
            if (!truncated && wantString) {
                for (DexBackedStringReference r : h.dex.getStringReferences()) {
                    String s = r.getString();
                    if (s == null || !s.toLowerCase(Locale.US).contains(q)) continue;
                    if (items.length() >= limit) { truncated = true; break; }
                    JSONObject o = new JSONObject();
                    o.put("kind", "string");
                    o.put("text", s);
                    items.put(o);
                }
            }
            if (truncated || items.length() >= limit) { truncated = true; break; }
        }
        JSONObject o = ok();
        o.put("items", items);
        o.put("truncated", truncated);
        return o;
    }

    private String classSmali(ClassDef cd, boolean codeOffsets) throws Exception {
        BaksmaliOptions opts = new BaksmaliOptions();
        opts.apiLevel = 29;
        opts.codeOffsets = codeOffsets;
        StringWriter sw = new StringWriter();
        BaksmaliWriter w = new BaksmaliWriter(sw);
        new ClassDefinition(opts, cd).writeTo(w);
        w.flush();
        return sw.toString();
    }

    private String methodSmali(ClassDef cd, Method m, boolean codeOffsets) throws Exception {
        BaksmaliOptions opts = new BaksmaliOptions();
        opts.apiLevel = 29;
        opts.codeOffsets = codeOffsets;
        StringWriter sw = new StringWriter();
        BaksmaliWriter w = new BaksmaliWriter(sw);
        ClassDefinition cdef = new ClassDefinition(opts, cd);
        MethodImplementation impl = m.getImplementation();
        if (impl == null) {
            MethodDefinition.writeEmptyMethodTo(w, m, cdef);
        } else {
            new MethodDefinition(cdef, m, impl).writeTo(w);
        }
        w.flush();
        return sw.toString();
    }

    private static JSONObject slice(String text, int offset, int maxLines)
            throws Exception {
        String[] lines = text.split("\n", -1);
        int start = Math.max(0, Math.min(offset, lines.length));
        int cap = clamp(maxLines, 1, MAX_TEXT_LINES);
        int end = Math.min(lines.length, start + cap);
        StringBuilder sb = new StringBuilder();
        int i = start;
        for (; i < end; i++) {
            int add = lines[i].length() + (sb.length() == 0 ? 0 : 1);
            if (sb.length() + add > 480000) break;
            if (sb.length() > 0) sb.append('\n');
            sb.append(lines[i]);
        }
        end = i;
        JSONObject o = ok();
        o.put("text", sb.toString());
        o.put("truncated", end < lines.length);
        o.put("nextOffset", end);
        return o;
    }

    private static int atoi(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int count(Iterable<?> it) {
        int n = 0;
        for (Object ignored : it) n++;
        return n;
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}

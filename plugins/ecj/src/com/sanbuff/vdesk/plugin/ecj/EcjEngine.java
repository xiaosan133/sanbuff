package com.sanbuff.vdesk.plugin.ecj;

import android.content.Context;

import com.sanbuff.sdk.plugin.api.ToolPlugin;

import org.eclipse.jdt.internal.compiler.batch.Main;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 手机端 ECJ Java 编译器 DEX 插件：只提供能力（编译 Java 源码为 .class），
 * 后续 dex 组装、打包等流程由大模型/上层控制。
 */
public final class EcjEngine implements ToolPlugin {
    private static final String PLUGIN_ID = "ecj";
    private static final int MAX_DIAG = 16000;

    private final Context mCtx;

    public EcjEngine(Context c) {
        mCtx = c.getApplicationContext();
    }

    @Override
    public JSONObject call(String tool, JSONObject args) throws Exception {
        if ("ecj.info".equals(tool)) return info();
        if ("ecj.compile".equals(tool)) return compile(args == null ? new JSONObject() : args);
        return err("未知工具: " + tool);
    }

    private File pluginDir() {
        return new File(mCtx.getFilesDir(), "plugins/" + PLUGIN_ID);
    }

    private File defaultBootJar() {
        File dir = pluginDir();
        File f = new File(dir, "android-boot.jar");
        if (f.isFile()) return f;
        return new File(dir, "android.jar");
    }

    private JSONObject info() throws Exception {
        JSONObject o = new JSONObject();
        File boot = defaultBootJar();
        o.put("ok", true);
        o.put("compiler", "ecj-3.26.0");
        o.put("plugin_dir", pluginDir().getAbsolutePath());
        o.put("default_bootclasspath", boot.getAbsolutePath());
        o.put("bootclasspath_exists", boot.isFile());
        return o;
    }

    private File resolvePath(String p) {
        if (p == null) return null;
        String s = p.trim();
        if (s.isEmpty()) return null;
        File f = new File(s);
        if (!f.isAbsolute()) f = new File(mCtx.getFilesDir(), s);
        return f;
    }

    private static void collectSources(File f, List<File> out) throws Exception {
        if (f == null || !f.exists()) return;
        if (f.isFile()) {
            if (f.getName().endsWith(".java")) out.add(f.getCanonicalFile());
            return;
        }
        File[] kids = f.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k == null || k.getName().startsWith(".")) continue;
            collectSources(k, out);
        }
    }

    private List<String> pathList(JSONObject args, String key) throws Exception {
        List<String> out = new ArrayList<String>();
        Object v = args.opt(key);
        if (v == null || v == JSONObject.NULL) return out;
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            for (int i = 0; i < a.length(); i++) {
                String s = a.optString(i, "").trim();
                if (!s.isEmpty()) out.add(s);
            }
        } else if (v instanceof String) {
            String s = ((String) v).trim();
            if (!s.isEmpty()) {
                for (String p : s.split(File.pathSeparator)) {
                    if (!p.trim().isEmpty()) out.add(p.trim());
                }
            }
        }
        return out;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        if (s.length() <= max) return s;
        return s.substring(0, max) + "\n... [truncated]";
    }

    private synchronized JSONObject compile(JSONObject args) throws Exception {
        JSONObject res = new JSONObject();
        File outDir = resolvePath(args.optString("out_dir", ""));
        if (outDir == null) return err("缺少 out_dir");
        List<String> srcArgs = pathList(args, "sources");
        if (srcArgs.isEmpty()) return err("缺少 sources（.java 文件或目录数组）");

        List<File> sourceFiles = new ArrayList<File>();
        for (String s : srcArgs) {
            File f = resolvePath(s);
            if (f == null || !f.exists()) return err("源码不存在: " + s);
            collectSources(f, sourceFiles);
        }
        Collections.sort(sourceFiles, (a, b) -> a.getPath().compareTo(b.getPath()));
        if (sourceFiles.isEmpty()) return err("未找到 .java 源文件");
        if (!outDir.exists() && !outDir.mkdirs()) return err("无法创建输出目录: " + outDir);

        List<String> bootList = pathList(args, "bootclasspath");
        StringBuilder boot = new StringBuilder();
        if (bootList.isEmpty()) {
            File b = defaultBootJar();
            if (!b.isFile()) return err("缺少默认 bootclasspath: " + b.getAbsolutePath());
            boot.append(b.getAbsolutePath());
        } else {
            for (String s : bootList) {
                File f = resolvePath(s);
                if (f == null || !f.exists()) return err("bootclasspath 不存在: " + s);
                if (boot.length() > 0) boot.append(File.pathSeparator);
                boot.append(f.getAbsolutePath());
            }
        }

        List<String> cpList = pathList(args, "classpath");
        StringBuilder cp = new StringBuilder();
        for (String s : cpList) {
            File f = resolvePath(s);
            if (f == null || !f.exists()) return err("classpath 不存在: " + s);
            if (cp.length() > 0) cp.append(File.pathSeparator);
            cp.append(f.getAbsolutePath());
        }

        String encoding = args.optString("encoding", "UTF-8").trim();
        if (encoding.isEmpty()) encoding = "UTF-8";

        List<String> argv = new ArrayList<String>();
        argv.add("-1.8");
        argv.add("-proc:none");
        argv.add("-encoding");
        argv.add(encoding);
        argv.add("-bootclasspath");
        argv.add(boot.toString());
        if (cp.length() > 0) {
            argv.add("-classpath");
            argv.add(cp.toString());
        }
        argv.add("-d");
        argv.add(outDir.getAbsolutePath());
        JSONArray opts = args.optJSONArray("options");
        for (int i = 0; opts != null && i < opts.length(); i++) {
            String s = opts.optString(i, "");
            if (!s.isEmpty()) argv.add(s);
        }
        for (File f : sourceFiles) argv.add(f.getAbsolutePath());

        StringWriter outW = new StringWriter();
        StringWriter errW = new StringWriter();
        PrintWriter pwOut = new PrintWriter(outW);
        PrintWriter pwErr = new PrintWriter(errW);
        boolean ok;
        Main main = new Main(pwOut, pwErr, false);
        try {
            ok = main.compile(argv.toArray(new String[0]));
        } finally {
            pwOut.flush();
            pwErr.flush();
        }
        String diag = outW.toString();
        String errText = errW.toString();
        if (!errText.isEmpty()) {
            if (!diag.isEmpty()) diag += "\n";
            diag += errText;
        }

        List<String> classFiles = new ArrayList<String>();
        collectClasses(outDir, outDir, classFiles);
        Collections.sort(classFiles);

        res.put("ok", ok && main.globalErrorsCount == 0);
        res.put("out_dir", outDir.getAbsolutePath());
        res.put("source_count", sourceFiles.size());
        res.put("class_files", new JSONArray(classFiles));
        res.put("errors", main.globalErrorsCount);
        res.put("warnings", main.globalWarningsCount);
        res.put("diagnostics", truncate(diag, MAX_DIAG));
        if (!res.optBoolean("ok", false) && !diag.isEmpty()) {
            res.put("error", "编译失败（详见 diagnostics）");
        }
        return res;
    }

    private static void collectClasses(File root, File dir, List<String> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) collectClasses(root, k, out);
            else if (k.getName().endsWith(".class")) {
                String rp = root.toURI().relativize(k.toURI()).getPath();
                out.add(rp);
            }
        }
    }

    private static JSONObject err(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg == null ? "error" : msg);
        } catch (Throwable ignored) { }
        return o;
    }
}

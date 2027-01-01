package com.sanbuff.vdesk.plugin;

import android.content.Context;
import android.util.Log;

import com.sanbuff.sdk.plugin.api.ToolPlugin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;

/**
 * 进程内 DEX 插件的工具能力扫描/调用：读取 files/plugins/&lt;id&gt;/plugin.json
 * 的 tools 声明，经 InProcPluginLoader 加载插件并调用 ToolPlugin.call。
 */
public final class DexPluginTools {
    private static final String TAG = "DexPluginTools";

    private DexPluginTools() {
    }

    public static final class ToolRef {
        public final String pluginId;
        public final JSONObject tool;

        ToolRef(String pluginId, JSONObject tool) {
            this.pluginId = pluginId;
            this.tool = tool;
        }
    }

    private static File pluginsDir(Context c) {
        return new File(c.getApplicationContext().getFilesDir(), "plugins");
    }

    private static String readText(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return bo.toString("UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private static boolean exposeLlm(JSONObject tool) {
        JSONObject t = tool;
        Object ex = t.opt("expose");
        if (ex == null) return false;
        if (ex instanceof JSONArray) {
            JSONArray a = (JSONArray) ex;
            for (int i = 0; i < a.length(); i++) {
                if ("llm".equals(a.optString(i))) return true;
            }
            return false;
        }
        String s = String.valueOf(ex);
        for (String p : s.split("[,;\\s]+")) {
            if ("llm".equals(p.trim())) return true;
        }
        return false;
    }

    private static boolean hasDexDecl(JSONObject m) {
        return !m.optString("dex", "").trim().isEmpty()
                && !m.optString("dex_class", "").trim().isEmpty();
    }

    /** 扫描所有已安装 DEX 插件，返回 expose 含 llm 的工具引用。 */
    public static ToolRef findTool(Context c, String name) {
        if (c == null || name == null || name.isEmpty()) return null;
        File dir = pluginsDir(c);
        File[] files = dir.listFiles();
        if (files == null) return null;
        for (File d : files) {
            if (d == null || !d.isDirectory()) continue;
            File manifest = new File(d, "plugin.json");
            if (!manifest.isFile()) continue;
            try {
                JSONObject m = new JSONObject(readText(manifest));
                if (!hasDexDecl(m)) continue;
                JSONArray tools = m.optJSONArray("tools");
                for (int i = 0; tools != null && i < tools.length(); i++) {
                    JSONObject t = tools.optJSONObject(i);
                    if (t == null) continue;
                    if (!name.equals(t.optString("name", ""))) continue;
                    if (!exposeLlm(t)) continue;
                    String auth = t.optString("auth", "").trim();
                    if (!auth.isEmpty() && !VdeskPluginAuth.toolAuthAllowed(auth)) continue;
                    return new ToolRef(d.getName(), t);
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** 返回 DEX 插件 expose 含 llm 的工具清单（形状同原生插件 tools/list 数组）。 */
    public static JSONArray llmTools(Context c) {
        JSONArray out = new JSONArray();
        if (c == null) return out;
        File[] files = pluginsDir(c).listFiles();
        if (files == null) return out;
        for (File d : files) {
            if (d == null || !d.isDirectory()) continue;
            File manifest = new File(d, "plugin.json");
            if (!manifest.isFile()) continue;
            try {
                JSONObject m = new JSONObject(readText(manifest));
                if (!hasDexDecl(m)) continue;
                JSONArray tools = m.optJSONArray("tools");
                for (int i = 0; tools != null && i < tools.length(); i++) {
                    JSONObject t = tools.optJSONObject(i);
                    if (t == null) continue;
                    String name = t.optString("name", "").trim();
                    if (name.isEmpty() || !exposeLlm(t)) continue;
                    String auth = t.optString("auth", "").trim();
                    if (!auth.isEmpty() && !VdeskPluginAuth.toolAuthAllowed(auth)) continue;
                    JSONObject o = new JSONObject();
                    o.put("name", name);
                    o.put("description", t.optString("description", ""));
                    JSONObject schema = t.optJSONObject("input_schema");
                    o.put("input_schema", schema == null ? new JSONObject() : schema);
                    out.put(o);
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 返回 DEX 插件 manifest docs（供云端工具清单拼提示词）。 */
    public static JSONArray docs(Context c) {
        JSONArray out = new JSONArray();
        if (c == null) return out;
        File[] files = pluginsDir(c).listFiles();
        if (files == null) return out;
        for (File d : files) {
            if (d == null || !d.isDirectory()) continue;
            File manifest = new File(d, "plugin.json");
            if (!manifest.isFile()) continue;
            try {
                JSONObject m = new JSONObject(readText(manifest));
                if (!hasDexDecl(m)) continue;
                String doc = m.optString("docs", "").trim();
                if (doc.isEmpty()) continue;
                JSONObject o = new JSONObject();
                o.put("plugin", d.getName());
                o.put("name", m.optString("name", d.getName()));
                o.put("text", doc);
                out.put(o);
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 调用 DEX 插件工具；未知工具返回 null，否则返回结果 JSON 字符串。 */
    public static String call(Context c, String tool, String argsJson) {
        ToolRef ref = findTool(c, tool);
        if (ref == null) return null;
        InProcPluginLoader.Loaded l = InProcPluginLoader.get(c, ref.pluginId);
        if (l == null) {
            return err("插件加载失败: " + InProcPluginLoader.lastError(ref.pluginId));
        }
        if (!(l.instance instanceof ToolPlugin)) {
            return err("插件类未实现 ToolPlugin: " + l.className);
        }
        try {
            JSONObject args = argsJson == null || argsJson.trim().isEmpty()
                    ? new JSONObject() : new JSONObject(argsJson);
            JSONObject r = ((ToolPlugin) l.instance).call(tool, args);
            return r == null ? err("插件返回空结果") : r.toString();
        } catch (Throwable t) {
            Log.w(TAG, "call " + tool + ": " + t);
            return err(String.valueOf(t));
        }
    }

    private static String err(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg == null ? "error" : msg);
        } catch (Throwable ignored) { }
        return o.toString();
    }
}

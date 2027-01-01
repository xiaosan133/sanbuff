package com.sanbuff.vdesk.plugin;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.media.ScreenRecordService;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** 虚拟桌面插件入口扫描：plugins/<id>/plugin.json 或 plugins/<id>.json 带 icon 的插件显示到桌面。 */
public final class PluginDesktop {

    /** 内置插件：远程调试（只显示图标，点击弹口令输入框）。 */
    public static final String BUILTIN_REMOTE_DEBUG = "remote_debug";
    /** 内置插件：录屏 / 停止录屏（图标与名称随录制状态切换）。 */
    public static final String BUILTIN_SCREEN_RECORD = "screen_record";
    /** 内置插件：AI 浮窗开关（需登录 + LLM Key，云端 Agent 开启时跳过 Key 校验）。 */
    public static final String BUILTIN_AI_OVERLAY = "ai_overlay";
    /** 内置插件：PC 工作台开关（需登录 + LLM Key，云端 Agent 开启时跳过 Key 校验）。 */
    public static final String BUILTIN_PC_WORKBENCH = "pc_workbench";

    public static final class Item {
        public String id;
        public String name;
        public String version;
        public String iconPath;
        public String docs;
        /** manifest 声明的容器 activity（空 = 默认 PluginConfigActivity WebView 容器）。 */
        public String activity;
        public int iconRes;
    }

    private PluginDesktop() {}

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

    private static void addIfIcon(List<Item> out, Context ctx, String id, File manifest) {
        try {
            String txt = readText(manifest);
            if (txt.isEmpty()) return;
            JSONObject o = new JSONObject(txt);
            String icon = o.optString("icon", "").trim();
            if (icon.isEmpty() || icon.contains("..") || icon.startsWith("/")) return;
            File dir = manifest.getParentFile();
            File iconFile = dir == null ? null : new File(dir, icon);
            if (iconFile == null || !iconFile.isFile()) return;
            String name = o.optString("name", id).trim();
            if (name.isEmpty()) name = id;
            Item it = new Item();
            it.id = id;
            it.name = name;
            it.version = o.optString("version", "");
            it.iconPath = iconFile.getAbsolutePath();
            it.docs = o.optString("docs", "");
            it.activity = o.optString("activity", "").trim();
            for (int i = 0; i < out.size(); i++) {
                if (id.equals(out.get(i).id)) return;
            }
            out.add(it);
        } catch (Throwable ignored) {
        }
    }

    private static void addBuiltinItem(List<Item> out, Item it) {
        for (int i = 0; i < out.size(); i++) {
            if (it.id.equals(out.get(i).id)) return;
        }
        out.add(it);
    }

    private static void addBuiltin(List<Item> out) {
        Item it = new Item();
        it.id = BUILTIN_REMOTE_DEBUG;
        it.name = "远程调试";
        it.version = "";
        it.docs = "";
        it.iconRes = com.sanbuff.vdesk.R.drawable.ic_remote_debug;
        addBuiltinItem(out, it);

        boolean rec = ScreenRecordService.isRecording();
        Item sr = new Item();
        sr.id = BUILTIN_SCREEN_RECORD;
        sr.name = rec ? "停止录屏" : "录屏";
        sr.version = "";
        sr.docs = "";
        sr.iconRes = rec ? com.sanbuff.vdesk.R.drawable.ic_screen_record_stop
                : com.sanbuff.vdesk.R.drawable.ic_screen_record;
        addBuiltinItem(out, sr);

        Item ov = new Item();
        ov.id = BUILTIN_AI_OVERLAY;
        ov.name = "AI 浮窗";
        ov.version = "";
        ov.docs = "";
        ov.iconRes = com.sanbuff.vdesk.R.drawable.ic_ai_overlay;
        addBuiltinItem(out, ov);

        Item pc = new Item();
        pc.id = BUILTIN_PC_WORKBENCH;
        pc.name = "PC 工作台";
        pc.version = "";
        pc.docs = "";
        pc.iconRes = com.sanbuff.vdesk.R.drawable.ic_pc_workbench;
        addBuiltinItem(out, pc);
    }

    public static List<Item> list(Context ctx) {
        List<Item> out = new ArrayList<>();
        if (ctx == null) return out;
        File dir = new File(ctx.getFilesDir(), "plugins");
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) {
                    String dn = f.getName();
                    File m = new File(f, "plugin.json");
                    if (m.isFile()) addIfIcon(out, ctx, dn, m);
                } else if (f.isFile() && f.getName().endsWith(".json")) {
                    String nm = f.getName();
                    String id = nm.substring(0, nm.length() - 5);
                    addIfIcon(out, ctx, id, f);
                }
            }
        }
        Collections.sort(out, (a, b) ->
                String.valueOf(a.name).compareToIgnoreCase(String.valueOf(b.name)));
        addBuiltin(out);
        return out;
    }
}

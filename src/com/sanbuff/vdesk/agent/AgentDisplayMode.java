package com.sanbuff.vdesk.agent;

import android.content.Context;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/** AI 助手显示模式：常规 / 浮窗（需悬浮窗授权）/ 工作台（上方浏览器或目标，下方聊天）。 */
public final class AgentDisplayMode {
    public static final String NORMAL = "normal";
    public static final String FLOAT = "float";
    public static final String WORKBENCH = "workbench";
    private static final String FILE = "agent_display_mode.json";

    private AgentDisplayMode() {}

    public static String get(Context c) {
        try {
            File f = new File(c.getFilesDir(), FILE);
            if (!f.isFile() || f.length() == 0) return WORKBENCH;
            FileInputStream in = new FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            in.close();
            JSONObject o = new JSONObject(new String(b, 0, n, "UTF-8"));
            String m = o.optString("mode", "");
            if (WORKBENCH.equals(m)) return WORKBENCH;
            if (FLOAT.equals(m)) return FLOAT;
            return NORMAL;
        } catch (Throwable t) {
            return WORKBENCH;
        }
    }

    public static boolean isFloat(Context c) {
        return FLOAT.equals(get(c));
    }

    public static boolean isWorkbench(Context c) {
        return WORKBENCH.equals(get(c));
    }

    public static void set(Context c, String mode) {
        try {
            JSONObject o = new JSONObject();
            String m = WORKBENCH.equals(mode) ? WORKBENCH
                    : (FLOAT.equals(mode) ? FLOAT : NORMAL);
            o.put("mode", m);
            File dir = c.getFilesDir();
            File tmp = new File(dir, FILE + ".tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(o.toString().getBytes("UTF-8"));
            out.close();
            File f = new File(dir, FILE);
            if (!tmp.renameTo(f)) {
                if (f.exists() && !f.delete()) return;
                tmp.renameTo(f);
            }
        } catch (Throwable ignored) { }
    }

    public static boolean canFloat(Context c) {
        try {
            return Settings.canDrawOverlays(c);
        } catch (Throwable t) {
            return false;
        }
    }

    public static String label(Context c) {
        String m = get(c);
        if (WORKBENCH.equals(m)) return "工作台";
        if (FLOAT.equals(m)) return "浮窗";
        return "常规";
    }
}

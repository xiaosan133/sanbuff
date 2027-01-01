package com.sanbuff.vdesk.plugin;

import android.content.Context;

import org.json.JSONObject;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * 宿主 → 进程内 DEX 分析插件（InProcPluginLoader id=dex）。
 * 旧 :dex 进程 DexBridgeService + Messenger 桥已停用（保留文件备回退）。
 */
public final class DexPluginClient {
    private static final String ID = "dex";

    private DexPluginClient() {
    }

    public static boolean installed(Context c) {
        return InProcPluginLoader.installed(c, ID);
    }

    public static String status(Context c) {
        try {
            if (!installed(c)) {
                return "DEX 分析插件：未下载（设置→插件页下载）";
            }
            InProcPluginLoader.Loaded l = InProcPluginLoader.get(c, ID);
            if (l == null) {
                return "DEX 分析插件：加载失败 " + InProcPluginLoader.lastError(ID);
            }
            return "DEX 分析插件：已加载 v" + l.version + "（主进程内加载）";
        } catch (Throwable t) {
            return "DEX 分析插件：加载失败 " + t;
        }
    }

    /** 同步调用；解析在主进程内完成。 */
    public static JSONObject call(Context c, JSONObject req, long timeoutMs) throws Exception {
        InProcPluginLoader.Loaded l = InProcPluginLoader.get(c, ID);
        if (l == null) {
            throw new Exception("DEX 分析插件加载失败: "
                    + InProcPluginLoader.lastError(ID));
        }
        try {
            Method m = l.instance.getClass().getMethod("handle", JSONObject.class);
            m.setAccessible(true);
            Object r = m.invoke(l.instance, req);
            if (r instanceof JSONObject) return (JSONObject) r;
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", "插件返回类型异常");
            return o;
        } catch (InvocationTargetException e) {
            Throwable t = e.getCause() != null ? e.getCause() : e;
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", String.valueOf(t));
            return o;
        }
    }
}

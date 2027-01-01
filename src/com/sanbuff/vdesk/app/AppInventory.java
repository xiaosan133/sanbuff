package com.sanbuff.vdesk.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

/** 设备上报给云端的已安装虚拟应用清单（包名 + 展示名）。 */
public final class AppInventory {
    private static final int MAX = 300;

    private AppInventory() {}

    public static JSONArray installed(Context c) {
        JSONArray out = new JSONArray();
        try {
            for (AppInfo a : AppRepository.get().getApps()) {
                if (a == null || a.packageName == null || a.packageName.isEmpty()) continue;
                JSONObject o = new JSONObject();
                o.put("package", a.packageName);
                o.put("label", a.label == null ? "" : a.label);
                out.put(o);
                if (out.length() >= MAX) break;
            }
        } catch (Throwable ignored) {
        }
        return out;
    }
}

package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** 工作台事件总线：手机 UI/agent 的“显示内容”以结构化事件发给 PC 工作台。
 *
 *  事件：{seq, ts, kind, data}
 *  kind = chat | log | step | task | artifact | target
 *  环形缓冲最近 MAX 条，PC 连上后按 since 补发。
 */
public final class WorkbenchBus {
    private static final int MAX = 200;

    public interface Listener {
        void onEvent(JSONObject event);
    }

    private static final ArrayDeque<JSONObject> BUF = new ArrayDeque<JSONObject>();
    private static final List<Listener> LISTENERS = new ArrayList<Listener>();
    private static long sSeq;

    private WorkbenchBus() {}

    public static synchronized JSONObject emit(String kind, JSONObject data) {
        JSONObject e = new JSONObject();
        try {
            e.put("seq", ++sSeq);
            e.put("ts", System.currentTimeMillis() / 1000L);
            e.put("kind", kind == null ? "log" : kind);
            e.put("data", data == null ? new JSONObject() : data);
        } catch (Throwable ignored) {
        }
        BUF.addLast(e);
        while (BUF.size() > MAX) BUF.removeFirst();
        List<Listener> copy = new ArrayList<Listener>(LISTENERS);
        for (Listener l : copy) {
            try {
                l.onEvent(e);
            } catch (Throwable ignored) {
            }
        }
        return e;
    }

    public static JSONObject emit(String kind, String text) {
        JSONObject d = new JSONObject();
        try {
            d.put("text", text == null ? "" : text);
        } catch (Throwable ignored) {
        }
        return emit(kind, d);
    }

    public static synchronized void addListener(Listener l) {
        if (l != null && !LISTENERS.contains(l)) LISTENERS.add(l);
    }

    public static synchronized void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    /** since<0 表示全部；否则只返回 seq > since。 */
    public static synchronized JSONArray snapshot(long since) {
        JSONArray out = new JSONArray();
        for (JSONObject e : BUF) {
            if (since >= 0 && e.optLong("seq", 0) <= since) continue;
            out.put(e);
        }
        return out;
    }
}

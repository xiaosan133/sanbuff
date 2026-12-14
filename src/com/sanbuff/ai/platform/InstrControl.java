package com.sanbuff.ai.platform;

import org.json.JSONObject;

import java.util.LinkedHashMap;

/** 指令进度 + 取消（单任务串行；取消由端侧输入触发）。 */
public final class InstrControl {
    private static final String TAG = "InstrCtrl";
    private static final class Rec {
        String status = "running";
        String phase = "";
        String last = "";
        int step, total;
        long t0 = System.currentTimeMillis();
        long ms;
        boolean cancel;
    }

    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, Rec> RUNNING =
            new LinkedHashMap<String, Rec>();
    private static String sLastKey = "";

    public static String begin(String id) {
        synchronized (LOCK) {
            String key = id == null || id.isEmpty()
                    ? "anon-" + System.currentTimeMillis() : id;
            RUNNING.put(key, new Rec());
            sLastKey = key;
            android.util.Log.i(TAG, "begin " + key + " pid=" + android.os.Process.myPid());
            while (RUNNING.size() > 64) {
                String first = RUNNING.keySet().iterator().next();
                RUNNING.remove(first);
            }
            return key;
        }
    }

    public static void update(String key, int step, int total, String phase, String last) {
        synchronized (LOCK) {
            Rec r = RUNNING.get(key);
            if (r == null) return;
            r.step = step;
            r.total = total;
            r.phase = phase == null ? "" : phase;
            r.last = last == null ? "" : last;
        }
    }

    public static void finish(String key, String status) {
        synchronized (LOCK) {
            Rec r = RUNNING.get(key);
            if (r == null) return;
            r.status = status == null ? "done" : status;
            r.ms = System.currentTimeMillis() - r.t0;
        }
    }

    public static boolean isCancelled(String key) {
        synchronized (LOCK) {
            Rec r = RUNNING.get(key);
            return r != null && r.cancel;
        }
    }

    /** 取消所有 running 指令；返回数量。 */
    public static int cancelAll() {
        synchronized (LOCK) {
            android.util.Log.i(TAG, "cancelAll size=" + RUNNING.size() + " pid="
                    + android.os.Process.myPid());
            int n = 0;
            for (Rec r : RUNNING.values()) {
                if ("running".equals(r.status) && !r.cancel) {
                    r.cancel = true;
                    n++;
                }
            }
            return n;
        }
    }

    public static String progressJson(String idOrEmpty) {
        synchronized (LOCK) {
            String key = idOrEmpty == null || idOrEmpty.isEmpty() ? sLastKey : idOrEmpty;
            Rec r = key == null ? null : RUNNING.get(key);
            if (r == null) return "{}";
            try {
                JSONObject o = new JSONObject();
                o.put("id", key);
                o.put("status", r.status);
                o.put("phase", r.phase);
                o.put("step", r.step);
                o.put("total", r.total);
                o.put("last", r.last);
                o.put("ms", r.ms > 0 ? r.ms : System.currentTimeMillis() - r.t0);
                o.put("cancelled", r.cancel);
                return o.toString();
            } catch (Throwable t) {
                return "ERR " + t;
            }
        }
    }

    public static String lastProgressJson() {
        return progressJson("");
    }

    private InstrControl() {
    }
}

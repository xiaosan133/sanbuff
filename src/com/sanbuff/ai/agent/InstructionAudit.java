package com.sanbuff.ai.agent;

import org.json.JSONObject;

/** 指令审计环形缓冲（最近 CAP 条）。 */
public final class InstructionAudit {
    public static final int CAP = 128;

    private static final java.util.ArrayDeque<JSONObject> Q =
            new java.util.ArrayDeque<JSONObject>();
    private static long sTotal;

    public static void record(String id, String uid, String type, String result, long ms,
                              String note) {
        boolean ok = result != null && result.contains("\"ok\":true");
        try {
            JSONObject o = new JSONObject();
            o.put("ts", System.currentTimeMillis());
            o.put("id", id == null ? "" : id);
            o.put("uid", uid == null ? "" : uid);
            o.put("type", type == null ? "" : type);
            o.put("ok", ok);
            o.put("ms", ms);
            if (note != null && !note.isEmpty()) o.put("note", note);
            if (result != null && !ok) {
                String e = extractError(result);
                if (e != null) o.put("error", e.length() > 200 ? e.substring(0, 200) : e);
            }
            synchronized (Q) {
                sTotal++;
                Q.addLast(o);
                while (Q.size() > CAP) Q.removeFirst();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String extractError(String result) {
        try {
            JSONObject o = new JSONObject(result);
            return o.optString("error", null);
        } catch (Throwable t) {
            return result.startsWith("ERR") ? result : null;
        }
    }

    /** 按 instruction id 查审计条目（最近优先）。 */
    public static String find(String id, int n) {
        int max = n <= 0 ? 10 : Math.min(n, CAP);
        org.json.JSONArray arr = new org.json.JSONArray();
        synchronized (Q) {
            java.util.Iterator<JSONObject> it = Q.descendingIterator();
            while (it.hasNext() && arr.length() < max) {
                JSONObject o = it.next();
                if (id != null && id.equals(o.optString("id", ""))) arr.put(o);
            }
        }
        return arr.toString();
    }

    public static String json(int n) {
        int max = n <= 0 ? 20 : Math.min(n, CAP);
        synchronized (Q) {
            try {
                JSONObject out = new JSONObject();
                out.put("total", sTotal);
                org.json.JSONArray arr = new org.json.JSONArray();
                java.util.Iterator<JSONObject> it = Q.descendingIterator();
                int c = 0;
                while (it.hasNext() && c < max) {
                    arr.put(it.next());
                    c++;
                }
                out.put("items", arr);
                return out.toString();
            } catch (Throwable t) {
                return "ERR " + t;
            }
        }
    }

    private InstructionAudit() {
    }
}

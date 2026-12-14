package com.sanbuff.ai.agent;

/** 行值容器（ContentValues 的可移植替代）。 */
public final class TaskValues {
    private final java.util.LinkedHashMap<String, Object> m =
            new java.util.LinkedHashMap<String, Object>();

    public TaskValues put(String k, String v) {
        m.put(k, v);
        return this;
    }

    public TaskValues put(String k, long v) {
        m.put(k, Long.valueOf(v));
        return this;
    }

    public TaskValues put(String k, int v) {
        m.put(k, Integer.valueOf(v));
        return this;
    }

    public TaskValues put(String k, double v) {
        m.put(k, Double.valueOf(v));
        return this;
    }

    public TaskValues putNull(String k) {
        m.put(k, null);
        return this;
    }

    public boolean containsKey(String k) {
        return m.containsKey(k);
    }

    public Object get(String k) {
        return m.get(k);
    }

    public int size() {
        return m.size();
    }

    public String[] keys() {
        return m.keySet().toArray(new String[0]);
    }

    public Object[] values() {
        Object[] out = new Object[m.size()];
        int i = 0;
        for (Object v : m.values()) out[i++] = v;
        return out;
    }
}

package com.sanbuff.virtual.capture;

import java.util.ArrayList;
import java.util.LinkedHashMap;

 
public final class NetCdp {
    private static final int MAX = 300;

    static final class E {
        String url = "";
        String method = "";
        String mime = "";
        int status;
        long len = -1;
        String body;           
        boolean bodyTruncated;
    }

    private static final LinkedHashMap<String, E> BY_ID = new LinkedHashMap<>();
    private static final ArrayList<String> ORDER = new ArrayList<>();

    private NetCdp() {}

    public static synchronized void onRequest(String id, String method, String url) {
        E e = BY_ID.get(id);
        if (e == null) {
            e = new E();
            BY_ID.put(id, e);
            ORDER.add(id);
            while (ORDER.size() > MAX) BY_ID.remove(ORDER.remove(0));
        }
        if (method != null) e.method = method;
        if (url != null) e.url = url;
    }

    public static synchronized void onResponse(String id, int status, String mime) {
        E e = BY_ID.get(id);
        if (e == null) return;
        e.status = status;
        if (mime != null) e.mime = mime;
    }

    public static synchronized void onFinished(String id, long len) {
        E e = BY_ID.get(id);
        if (e != null) e.len = len;
    }

    public static synchronized void onBody(String id, String body, boolean truncated) {
        E e = BY_ID.get(id);
        if (e == null) return;
        e.body = body;
        e.bodyTruncated = truncated;
    }

    static synchronized int count() { return ORDER.size(); }

    public static synchronized String dump(int n) {
        if (n <= 0 || n > ORDER.size()) n = ORDER.size();
        StringBuilder sb = new StringBuilder("#netcdp ").append(ORDER.size())
                .append(" (last ").append(n).append(")\n");
        int start = ORDER.size() - n;
        for (int i = start; i < ORDER.size(); i++) {
            E e = BY_ID.get(ORDER.get(i));
            if (e == null) continue;
            String u = e.url.length() > 240 ? e.url.substring(0, 240) + "…" : e.url;
            sb.append(e.status > 0 ? e.status : "---").append(' ')
              .append(e.method).append(' ').append(u);
            if (e.mime != null && !e.mime.isEmpty()) sb.append("  [").append(e.mime).append(']');
            if (e.len >= 0) sb.append("  ").append(e.len).append('B');
            if (e.body != null && !e.body.isEmpty()) {
                String b = e.body.replace('\n', ' ').replace('\r', ' ');
                if (b.length() > 80) b = b.substring(0, 80) + "…";
                sb.append("\n    body: ").append(b);
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    public static synchronized void clear() {
        BY_ID.clear();
        ORDER.clear();
    }
}

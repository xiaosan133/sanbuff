package com.sanbuff.virtual.capture;

 
public final class NetSpy {
    private static final int MAX = 400;
    private static final String[] RING = new String[MAX];
    private static int sHead;
    private static int sCount;

    private NetSpy() {}

    public static synchronized void add(android.webkit.WebResourceRequest req) {
        if (req == null) return;
        String u;
        try {
            u = req.getUrl() == null ? "?" : req.getUrl().toString();
        } catch (Throwable t) {
            u = "?";
        }
        if (u.length() > 300) u = u.substring(0, 300) + "…";
        String m = req.getMethod();
        String line = System.currentTimeMillis() + "|" + kind(u, m, req.isForMainFrame())
                + "|" + (m == null ? "?" : m) + "|" + u;
        RING[sHead] = line;
        sHead = (sHead + 1) % MAX;
        if (sCount < MAX) sCount++;
    }

     
    private static String kind(String u, String m, boolean main) {
        String l = u.toLowerCase();
        if (l.contains(".mp4") || l.contains(".m3u8") || l.contains(".m4s") || l.contains(".ts?")
                || l.contains(".mp3") || l.contains(".m4a") || l.contains(".aac")
                || l.contains(".jpg") || l.contains(".jpeg") || l.contains(".png")
                || l.contains(".webp") || l.contains(".heic") || l.contains("/video/")
                || l.contains("/audio/")) return "M";
        if ("POST".equalsIgnoreCase(m) || "PUT".equalsIgnoreCase(m) || "PATCH".equalsIgnoreCase(m)
                || l.contains("/api/") || l.contains("/v1/") || l.contains("/v2/")
                || l.contains(".json") || l.contains("graphql") || l.contains("/graphql")) return "A";
        if (main || l.endsWith(".html") || l.contains("text/html")) return "D";
        return "-";
    }

    public static synchronized String dump(int n, String kindFilter) {
        if (n <= 0 || n > sCount) n = sCount;
        StringBuilder sb = new StringBuilder("#netlog ").append(sCount).append(" (last ")
                .append(n).append(kindFilter == null ? "" : " kind=" + kindFilter).append(")\n");
        for (String s : last(n)) {
            if (s == null) continue;
            if (kindFilter != null && !kindFilter.isEmpty()) {
                String k = kindFilter.trim().toLowerCase();
                if (k.startsWith("api")) k = "A";
                else if (k.startsWith("media") || k.startsWith("m")) k = "M";
                else if (k.startsWith("doc")) k = "D";
                String[] p = s.split("\\|", 4);
                if (p.length < 2 || !k.equalsIgnoreCase(p[1])) continue;
            }
            sb.append(s).append('\n');
        }
        return sb.toString();
    }

     
    public static synchronized String dump(int n) {
        if (n <= 0 || n > sCount) n = sCount;
        StringBuilder sb = new StringBuilder("#netlog ").append(sCount).append(" (last ")
                .append(n).append(")\n");
        for (String s : last(n)) sb.append(s).append('\n');
        return sb.toString();
    }

    private static String[] last(int n) {
        String[] out = new String[n];
        int start = (sHead - n + MAX) % MAX;
        for (int i = 0; i < n; i++) out[i] = RING[(start + i) % MAX];
        return out;
    }

     
    public static synchronized String json(int n) {
        if (n <= 0 || n > sCount) n = sCount;
        StringBuilder sb = new StringBuilder();
        for (String s : last(n)) {
            if (s == null) continue;
            String[] p = s.split("\\|", 4);
            if (p.length < 4) continue;
            sb.append("{\"t\":").append(p[0])
              .append(",\"src\":\"browser\",\"k\":\"").append(p[1])
              .append("\",\"m\":\"").append(p[2].replace("\"", ""))
              .append("\",\"url\":\"").append(esc(p[3])).append("\"}\n");
        }
        return sb.toString();
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    public static synchronized void clear() {
        for (int i = 0; i < MAX; i++) RING[i] = null;
        sHead = sCount = 0;
    }
}

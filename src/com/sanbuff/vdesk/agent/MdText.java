package com.sanbuff.vdesk.agent;

/** 极简 markdown 渲染：只把表格渲染成对齐的等宽文本，其余原样。
 *  用于执行结果/中间结果的展示（TextView 等宽字体）。 */
final class MdText {
    private MdText() {}

    static String render(String src) {
        if (src == null || src.isEmpty()) return "";
        String[] lines = src.split("\n", -1);
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < lines.length) {
            String ln = lines[i];
            if (ln.indexOf('|') >= 0 && i + 1 < lines.length && isSep(lines[i + 1])) {
                int j = i;
                java.util.ArrayList<String[]> rows = new java.util.ArrayList<>();
                rows.add(split(ln));
                j += 2;                                  /* 跳过分隔行 */
                while (j < lines.length && lines[j].indexOf('|') >= 0) {
                    rows.add(split(lines[j]));
                    j++;
                }
                out.append(table(rows)).append('\n');
                i = j;
            } else {
                out.append(ln).append('\n');
                i++;
            }
        }
        return out.toString();
    }

    private static boolean isSep(String s) {
        String t = s.trim();
        if (t.isEmpty()) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c != '-' && c != ':' && c != '|' && c != ' ') return false;
        }
        return t.indexOf('-') >= 0;
    }

    private static String[] split(String ln) {
        String t = ln.trim();
        if (t.startsWith("|")) t = t.substring(1);
        if (t.endsWith("|")) t = t.substring(0, t.length() - 1);
        String[] cells = t.split("\\|", -1);
        for (int i = 0; i < cells.length; i++) cells[i] = cells[i].trim();
        return cells;
    }

    private static String table(java.util.ArrayList<String[]> rows) {
        int cols = 0;
        for (String[] r : rows) cols = Math.max(cols, r.length);
        int[] w = new int[cols];
        for (String[] r : rows)
            for (int i = 0; i < r.length; i++) w[i] = Math.max(w[i], width(r[i]));
        StringBuilder sb = new StringBuilder();
        for (int ri = 0; ri < rows.size(); ri++) {
            String[] r = rows.get(ri);
            sb.append('|');
            for (int i = 0; i < cols; i++) {
                String cell = i < r.length ? r[i] : "";
                sb.append(' ').append(pad(cell, w[i])).append(" |");
            }
            sb.append('\n');
            if (ri == 0) {                                   /* 表头下划线 */
                sb.append('|');
                for (int i = 0; i < cols; i++) sb.append(' ').append(repeat('-', w[i])).append(" |");
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private static int width(String s) { return s == null ? 0 : s.length(); }

    private static String pad(String s, int w) {
        if (s == null) s = "";
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < w) sb.append(' ');
        return sb.toString();
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }
}

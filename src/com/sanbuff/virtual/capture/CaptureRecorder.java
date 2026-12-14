package com.sanbuff.virtual.capture;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import com.sanbuff.ai.agent.AgentRuntime;

 
public final class CaptureRecorder {
    private static final String TAG = "CapRec";
    private static final int POLL_MS = 400;
    private static final long MAX_CHUNK = 256 * 1024;    
    private static final int HDR = 24;
    private static final int MAX_STORE = 32768;
    private static final int MAGIC = 0x57;
    private static final int DIR_MARK = 0x7E;
    private static final int DIR_H2HDR = 0x7F;           
    private static final int RECORD_START = 8;           
    private static final int KEEP_ROWS = 3000;
    private static final long KEEP_BYTES = 32L << 20;
    private static final int SEM_ROWS = 2000;
    private static final long SEM_BYTES = 64L << 20;

    private static final int WAIT_MS = 500;              

    private static boolean sStarted;
    private static Context sCtx;
    private static long sBootAnchor;

     
    private static native long nativeWaitNotify(String path, long lastSeen, int timeoutMs);

    private CaptureRecorder() {}

    public static synchronized void start(Context c) {
        if (sStarted || c == null) return;
        Context app = c.getApplicationContext();
        if (app == null) return;
        sCtx = app;
        sBootAnchor = System.currentTimeMillis() - android.os.SystemClock.uptimeMillis();
        sStarted = true;
        Thread t = new Thread(new Worker(), "cap-recorder");
        t.setDaemon(true);
        t.start();
        Log.i(TAG, "recorder started bootAnchor=" + sBootAnchor);
    }

    private static final class Worker implements Runnable {
        @Override public void run() {
            HashMap<String, StreamState> st = new HashMap<String, StreamState>();
            CaptureDecoder dec = new CaptureDecoder();
            String notify = new File(sCtx.getFilesDir(), "cap/notify").getAbsolutePath();
            long seen = 0;
            long nextPrune = 0;
            while (true) {
                try {
                    ingest(st, dec);
                } catch (Throwable t) {
                    Log.w(TAG, "ingest: " + t);
                }
                long now = android.os.SystemClock.uptimeMillis();
                if (now >= nextPrune) {
                    try { prune(); } catch (Throwable t) { Log.w(TAG, "prune: " + t); }
                    nextPrune = now + 10000;
                }
                 
                try {
                    long r = nativeWaitNotify(notify, seen, WAIT_MS);
                    if (r < 0) Thread.sleep(POLL_MS);
                    else seen = r;
                } catch (Throwable t) {
                    try { Thread.sleep(POLL_MS); } catch (Throwable e) { return; }
                }
            }
        }
    }

    private static final class StreamState {
        long ino;
        long off;
        long used;           
        int  gen;            
        String target;
        StreamState(long ino, long off, String target) {
            this.ino = ino;
            this.off = off;
            this.target = target;
        }
    }

    private static final class Rec {
        long off;
        long ts;
        long conn;
        int orig;
        int dir;
        byte[] body;
    }

     
    private static final class Ev {
        final long off;
        final long ts;
        final long conn;
        final String target;
        final byte[] framed;
        Ev(long off, long ts, long conn, String target, byte[] framed) {
            this.off = off;
            this.ts = ts;
            this.conn = conn;
            this.target = target;
            this.framed = framed;
        }
    }

     
    private static long decKey(int pid, long conn) {
        return conn ^ ((long) pid * 0x9E3779B97F4A7C15L);
    }

     
    private static void insertEvents(SQLiteDatabase db, Ev ev, int pid, String src) {
        byte[] f = ev.framed;
        int p = 0, ord = 0;
        while (p + 4 <= f.length) {
            int ml = le32(f, p);
            p += 4;
            if (ml <= 0 || p + ml > f.length) break;
            String meta;
            try {
                meta = new String(f, p, ml, "UTF-8");
            } catch (Throwable t) {
                break;
            }
            p += ml;
            if (p + 4 > f.length) break;
            int bl = le32(f, p);
            p += 4;
            if (bl < 0 || p + bl > f.length) break;
            byte[] body = null;
            if (bl > 0) {
                body = new byte[bl];
                System.arraycopy(f, p, body, 0, bl);
            }
            p += bl;
            try {
                org.json.JSONObject o = new org.json.JSONObject(meta);
                ContentValues cv = new ContentValues(18);
                cv.put("boot", sBootAnchor);
                cv.put("target", ev.target);
                cv.put("pid", pid);
                cv.put("ts", sBootAnchor + ev.ts);
                cv.put("proto", o.optString("p", ""));
                cv.put("method", o.optString("m", ""));
                cv.put("path", o.optString("path", ""));
                cv.put("status", o.optInt("s", 0));
                cv.put("ctype", o.optString("ct", ""));
                cv.put("enc", o.optString("e", ""));
                cv.put("conn", Long.toHexString(ev.conn));
                cv.put("sid", o.optInt("sid", 0));
                cv.put("req_len", o.optInt("rq", 0));
                cv.put("resp_len", o.optInt("rs", 0));
                if (body != null) cv.put("body", body);
                cv.put("src", src);
                cv.put("off", ev.off);
                cv.put("ord", ord++);
                db.insertWithOnConflict("capture_sem", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
            } catch (Throwable t) {
                
            }
        }
    }

    private static void ingest(HashMap<String, StreamState> st, CaptureDecoder dec) {
        CaptureDb h = CaptureDb.get();
        if (h == null) return;
        File dir = new File(sCtx.getFilesDir(), "cap");
        File[] fs = dir.listFiles();
        if (fs == null) return;
        java.util.HashSet<String> alive = new java.util.HashSet<String>();
        for (int i = 0; i < fs.length; i++) {
            File f = fs[i];
            String nm = f.getName();
            if (!nm.startsWith("stream.")) continue;
            int pid;
            try { pid = Integer.parseInt(nm.substring(7)); } catch (Throwable t) { continue; }
            alive.add(nm);
            StreamState s = st.get(nm);
            if (s == null) {
                s = new StreamState(0, RECORD_START, "");
                st.put(nm, s);
            }
            try {
                readStream(h, f, pid, s, dec);
            } catch (Throwable t) {
                 
                if (!(t instanceof java.io.FileNotFoundException))
                    Log.w(TAG, "read " + nm + ": " + t);
            }
        }
         
        java.util.Iterator<String> it = st.keySet().iterator();
        while (it.hasNext()) if (!alive.contains(it.next())) it.remove();
    }

    private static void readStream(CaptureDb h, File f, int pid, StreamState s,
                                   CaptureDecoder dec) throws Throwable {
        java.io.FileInputStream fin = new java.io.FileInputStream(f);
        try {
             
            long ino, len;
            try {
                android.system.StructStat ss = Os.fstat(fin.getFD());
                ino = ss.st_ino;
                len = ss.st_size;
            } catch (Throwable t) {
                return;
            }
            if (s.ino != ino) {
                s.ino = ino;
                s.off = RECORD_START;
                s.used = 0;
                s.gen++;
                s.target = "";
            }
            java.nio.channels.FileChannel ch = fin.getChannel();
             
            if (len >= 8) {
                java.nio.ByteBuffer hb = java.nio.ByteBuffer.allocate(8);
                int hn = ch.read(hb, 0);
                if (hn == 8) {
                    hb.order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    long used = hb.getLong(0);
                    if (used < s.used) {
                        s.off = RECORD_START;
                        s.gen++;
                        s.target = "";
                    }
                    s.used = used;
                }
            }
            if (s.off >= len) return;
            ch.position(s.off);
            int want = (int) Math.min(MAX_CHUNK, len - s.off);
            byte[] buf = new byte[want];
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf);
            int got = ch.read(bb);
            if (got <= 0) return;

            ArrayList<Rec> recs = new ArrayList<Rec>();
            ArrayList<Ev> evs = new ArrayList<Ev>();
            String src = srcTag(f.getName(), s.ino, s.gen);
            int p = 0;
            while (got - p >= HDR) {
                int orig = le32(buf, p);
                int stored = le16(buf, p + 4);
                int dir = buf[p + 6] & 0xFF;
                int magic = buf[p + 7] & 0xFF;
                if (magic != MAGIC) break;                     
                if (stored > MAX_STORE) break;                 
                if (got - p < HDR + stored) break;             
                long conn = le64(buf, p + 8);
                long ts = le64(buf, p + 16);
                byte[] body = new byte[stored];
                System.arraycopy(buf, p + HDR, body, 0, stored);
                long roff = s.off + p;
                if (dir == DIR_MARK) {
                    s.target = normTarget(new String(body, "UTF-8"));
                } else if (dir == DIR_H2HDR) {
                    byte[] ev = dec.ok() ? dec.feed(decKey(pid, conn), DIR_H2HDR, body, ts) : null;
                    if (ev != null) evs.add(new Ev(roff, ts, conn, s.target, ev));
                } else {
                    Rec r = new Rec();
                    r.off = roff;
                    r.ts = ts;
                    r.conn = conn;
                    r.orig = orig;
                    r.dir = (dir != 0) ? 1 : 0;
                    r.body = body;
                    recs.add(r);
                    byte[] ev = dec.ok() ? dec.feed(decKey(pid, conn), r.dir, body, ts) : null;
                    if (ev != null) evs.add(new Ev(roff, ts, conn, s.target, ev));
                }
                p += HDR + stored;
            }
            if (recs.isEmpty() && evs.isEmpty()) return;

            SQLiteDatabase db = h.getWritableDatabase();
            db.beginTransaction();
            try {
                for (int i = 0; i < recs.size(); i++) {
                    Rec r = recs.get(i);
                    ContentValues cv = new ContentValues(10);
                    cv.put("boot", sBootAnchor);
                    cv.put("target", s.target);
                    cv.put("pid", pid);
                    cv.put("ts", sBootAnchor + r.ts);
                    cv.put("kind", r.dir == 0 ? "W" : "R");
                    cv.put("conn", Long.toHexString(r.conn));
                    cv.put("orig_len", r.orig);
                    cv.put("body", r.body);
                    cv.put("src", src);
                    cv.put("off", r.off);
                    db.insertWithOnConflict("capture", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
                }
                for (int i = 0; i < evs.size(); i++) insertEvents(db, evs.get(i), pid, src);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            s.off += p;
        } finally {
            try { fin.close(); } catch (Throwable ignored) { }
        }
    }

     
    private static String srcTag(String name, long ino, int gen) {
        return name + "#" + Long.toHexString(ino) + "." + gen;
    }

     
    private static String normTarget(String tag) {
        if (tag == null) return "";
        int bar = tag.indexOf('|');
        if (bar < 0) return tag.trim();
        String pkg = tag.substring(0, bar).trim();
        String prof = tag.substring(bar + 1).trim();
        return prof.isEmpty() ? pkg : pkg + "#" + prof;
    }

    private static int le16(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static int le32(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8)
                | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }

    private static long le64(byte[] b, int o) {
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (long) (b[o + i] & 0xFF);
        return v;
    }

     
    private static void prune() {
        CaptureDb h = CaptureDb.get();
        if (h == null) return;
        SQLiteDatabase db = h.getWritableDatabase();
        pruneTable(db, "capture", KEEP_ROWS, KEEP_BYTES);
        pruneTable(db, "capture_sem", SEM_ROWS, SEM_BYTES);
    }

    private static void pruneTable(SQLiteDatabase db, String table, long keepRows, long keepBytes) {
        long n = countOf(db, table, 0), bytes = countOf(db, table, 1);
        int guard = 0;
        while ((n > keepRows || bytes > keepBytes) && guard++ < 8) {
            int del = (int) Math.max(200, n / 4);
            db.execSQL("DELETE FROM " + table + " WHERE id IN"
                    + " (SELECT id FROM " + table + " ORDER BY id ASC LIMIT " + del + ")");
            n = countOf(db, table, 0);
            bytes = countOf(db, table, 1);
        }
        if (guard > 0) Log.i(TAG, "prune " + table + " -> rows=" + n + " bytes=" + bytes);
    }

     

    public static String query(String args) {
        CaptureDb h = CaptureDb.get();
        if (h == null) return "ERR 主进程没有 capture.db";
        SQLiteDatabase db = h.getWritableDatabase();
        String a = args == null ? "" : args.trim();
        if (a.equals("clear")) {
            db.execSQL("DELETE FROM capture");
            db.execSQL("DELETE FROM capture_sem");
            return "capture 已清空";
        }
        if (a.equals("stats")) return stats(db);
        if (a.equals("raw") || a.startsWith("raw ")) {
            return rawQuery(db, a.length() > 3 ? a.substring(3).trim() : "");
        }
        return semQuery(db, a);
    }

     
    private static String semQuery(SQLiteDatabase db, String a) {
        ArrayList<String> where = new ArrayList<String>();
        ArrayList<String> argv = new ArrayList<String>();
        int limit = 40;
        String[] toks = a.isEmpty() ? new String[0] : a.split("\\s+");
        for (int i = 0; i < toks.length; i++) {
            String k = toks[i];
            String v = (i + 1 < toks.length) ? toks[i + 1] : "";
            if ("--limit".equals(k)) {
                try { limit = Integer.parseInt(v); } catch (Throwable ignored) { }
                i++;
            } else if ("--url".equals(k)) {
                where.add("(path LIKE ? OR instr(CAST(body AS TEXT), ?) > 0)");
                argv.add("%" + v + "%");
                argv.add(v);
                i++;
            } else if ("--ctype".equals(k)) {
                 
                where.add("ctype LIKE ?");
                argv.add(v.indexOf('/') >= 0 ? v + "%" : v + "/%");
                i++;
            } else if ("--method".equals(k)) {
                where.add("method = ?");
                argv.add(v.toUpperCase());
                i++;
            } else if ("--status".equals(k)) {
                if (v.length() == 3 && v.endsWith("xx")) {
                    try {
                        int base = Integer.parseInt(v.substring(0, 1)) * 100;
                        where.add("status >= ? AND status < ?");
                        argv.add(Integer.toString(base));
                        argv.add(Integer.toString(base + 100));
                    } catch (Throwable ignored) { }
                } else {
                    where.add("status = ?");
                    argv.add(v);
                }
                i++;
            } else if ("--target".equals(k)) {
                where.add("target LIKE ?");
                argv.add(v.replace('*', '%'));
                i++;
            } else if ("--pid".equals(k)) {
                where.add("pid = ?");
                argv.add(v);
                i++;
            } else if ("--since".equals(k)) {
                long ts = sinceMs(v);
                if (ts > 0) { where.add("ts >= ?"); argv.add(Long.toString(ts)); }
                i++;
            }
        }
        if (limit <= 0) limit = 40;
        if (limit > 200) limit = 200;

        StringBuilder sql = new StringBuilder();
        sql.append("SELECT * FROM (SELECT id, ts, target, pid, proto, method, path, status,"
                + " ctype, enc, conn, sid, req_len, resp_len, substr(body,1,160) AS d"
                + " FROM capture_sem");
        if (!where.isEmpty()) {
            sql.append(" WHERE ");
            for (int i = 0; i < where.size(); i++) {
                if (i > 0) sql.append(" AND ");
                sql.append(where.get(i));
            }
        }
        sql.append(" ORDER BY id DESC LIMIT ?) ORDER BY id ASC");
        String[] sel = new String[argv.size() + 1];
        for (int i = 0; i < argv.size(); i++) sel[i] = argv.get(i);
        sel[argv.size()] = Integer.toString(limit);

        StringBuilder out = new StringBuilder();
        int rows = 0;
        Cursor c;
        try {
            c = db.rawQuery(sql.toString(), sel);
        } catch (Throwable t) {
            return "ERR capq: " + t;
        }
        try {
            while (c.moveToNext()) {
                rows++;
                try {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("id", c.getLong(0));
                    o.put("ts", c.getLong(1));
                    o.put("tgt", c.getString(2));
                    o.put("pid", c.getInt(3));
                    o.put("p", c.getString(4));
                    o.put("m", c.getString(5));
                    o.put("path", c.getString(6));
                    o.put("s", c.getInt(7));
                    o.put("ct", c.getString(8));
                    o.put("e", c.getString(9));
                    o.put("c", c.getString(10));
                    o.put("sid", c.getInt(11));
                    o.put("rq", c.getInt(12));
                    o.put("rs", c.getInt(13));
                    o.put("d", preview(c.getBlob(14)));
                    out.append(o.toString()).append('\n');
                } catch (Throwable t) {
                    out.append("ERR row: ").append(t).append('\n');
                }
            }
        } finally {
            c.close();
        }
        if (rows == 0) {
            return "#capq 0 条（先 cap start 并操作目标；解码入库有少量延迟。原始记录用 capq raw）\n"
                    + stats(db);
        }
        out.append("#capq ").append(rows).append(" 条（语义：capget <id> [off] [len]；原始：capq raw）\n");
        return out.toString();
    }

     
    private static String rawQuery(SQLiteDatabase db, String a) {
        ArrayList<String> where = new ArrayList<String>();
        ArrayList<String> argv = new ArrayList<String>();
        int limit = 40;
        String[] toks = a.isEmpty() ? new String[0] : a.split("\\s+");
        for (int i = 0; i < toks.length; i++) {
            String k = toks[i];
            String v = (i + 1 < toks.length) ? toks[i + 1] : "";
            if ("--limit".equals(k)) {
                try { limit = Integer.parseInt(v); } catch (Throwable ignored) { }
                i++;
            } else if ("--url".equals(k)) {
                where.add("instr(CAST(body AS TEXT), ?) > 0");
                argv.add(v);
                i++;
            } else if ("--kind".equals(k)) {
                where.add("kind = ?");
                argv.add(v.toUpperCase());
                i++;
            } else if ("--target".equals(k)) {
                where.add("target LIKE ?");
                argv.add(v.replace('*', '%'));
                i++;
            } else if ("--pid".equals(k)) {
                where.add("pid = ?");
                argv.add(v);
                i++;
            } else if ("--since".equals(k)) {
                long ts = sinceMs(v);
                if (ts > 0) { where.add("ts >= ?"); argv.add(Long.toString(ts)); }
                i++;
            } else if ("--stats".equals(k)) {
                return stats(db);
            }
        }
        if (limit <= 0) limit = 40;
        if (limit > 200) limit = 200;

        StringBuilder sql = new StringBuilder();
        sql.append("SELECT * FROM (SELECT id, ts, target, pid, kind, conn, orig_len,"
                + " substr(body,1,160) AS d FROM capture");
        if (!where.isEmpty()) {
            sql.append(" WHERE ");
            for (int i = 0; i < where.size(); i++) {
                if (i > 0) sql.append(" AND ");
                sql.append(where.get(i));
            }
        }
        sql.append(" ORDER BY id DESC LIMIT ?) ORDER BY id ASC");
        String[] sel = new String[argv.size() + 1];
        for (int i = 0; i < argv.size(); i++) sel[i] = argv.get(i);
        sel[argv.size()] = Integer.toString(limit);

        StringBuilder out = new StringBuilder();
        int rows = 0;
        Cursor c;
        try {
            c = db.rawQuery(sql.toString(), sel);
        } catch (Throwable t) {
            return "ERR capq: " + t;
        }
        try {
            while (c.moveToNext()) {
                rows++;
                try {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("id", c.getLong(0));
                    o.put("ts", c.getLong(1));
                    o.put("tgt", c.getString(2));
                    o.put("pid", c.getInt(3));
                    o.put("k", c.getString(4));
                    o.put("len", c.getLong(6));
                    o.put("c", c.getString(5));
                    o.put("d", preview(c.getBlob(7)));
                    out.append(o.toString()).append('\n');
                } catch (Throwable t) {
                    out.append("ERR row: ").append(t).append('\n');
                }
            }
        } finally {
            c.close();
        }
        if (rows == 0) {
            return "#capq 0 条（先 cap status/cap start，操作目标产生流量；再用 capq 查）\n"
                    + stats(db);
        }
        out.append("#capq ").append(rows).append(" 条（取正文：capget <id> [off] [len]）\n");
        return out.toString();
    }

    public static String stats(SQLiteDatabase db) {
        StringBuilder sb = new StringBuilder();
        sb.append("#capture rows=").append(countOf(db, "capture", 0));
        sb.append(" bytes=").append(countOf(db, "capture", 1)).append('\n');
        sb.append("#capture_sem rows=").append(countOf(db, "capture_sem", 0));
        sb.append(" bytes=").append(countOf(db, "capture_sem", 1))
          .append("（语义请求/响应对）\n");
        return sb.toString();
    }

    private static long countOf(SQLiteDatabase db, String table, int which) {
        Cursor c = db.rawQuery("SELECT COUNT(*), IFNULL(SUM(length(body)),0) FROM " + table, null);
        try {
            if (c.moveToFirst()) return c.getLong(which);
        } finally {
            c.close();
        }
        return 0;
    }

    private static String fmt(long ms) {
        if (ms <= 0) return "-";
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US);
        return f.format(new java.util.Date(ms));
    }

     
    private static long sinceMs(String v) {
        try {
            long now = System.currentTimeMillis();
            if (v.endsWith("s")) return now - Long.parseLong(v.substring(0, v.length() - 1)) * 1000L;
            if (v.endsWith("m")) return now - Long.parseLong(v.substring(0, v.length() - 1)) * 60000L;
            if (v.endsWith("h")) return now - Long.parseLong(v.substring(0, v.length() - 1)) * 3600000L;
            return Long.parseLong(v);
        } catch (Throwable t) {
            return 0;
        }
    }

     
    public static String body(String args) {
        CaptureDb h = CaptureDb.get();
        if (h == null) return "ERR 主进程没有 capture.db";
        String[] t = args == null ? new String[0] : args.trim().split("\\s+");
        if (t.length == 0 || t[0].isEmpty()) return "ERR 用法: capget <id> [off] [len]";
        long id;
        int off = 0, len = 16000;
        try {
            id = Long.parseLong(t[0]);
            if (t.length > 1) off = Integer.parseInt(t[1]);
            if (t.length > 2) len = Integer.parseInt(t[2]);
        } catch (Throwable e) {
            return "ERR 用法: capget <id> [off] [len]";
        }
        if (off < 0) off = 0;
        if (len <= 0 || len > 16000) len = 16000;
        SQLiteDatabase db = h.getWritableDatabase();
         
        Cursor c = db.rawQuery("SELECT length(body), body, ts, target, method, path, status"
                + " FROM capture_sem WHERE id = ?", new String[]{Long.toString(id)});
        try {
            if (c.moveToFirst()) {
                return slice(c, off, len, "m=" + c.getString(4) + " path=" + c.getString(5)
                        + " s=" + c.getInt(6));
            }
        } finally {
            c.close();
        }
        c = db.rawQuery("SELECT length(body), body, ts, target, kind FROM capture WHERE id = ?",
                new String[]{Long.toString(id)});
        try {
            if (!c.moveToFirst()) return "ERR 没有 id=" + id + "（用 capq 看现有 id；原始表用 capq raw）";
            return slice(c, off, len, "k=" + c.getString(4));
        } finally {
            c.close();
        }
    }

     
    private static String slice(Cursor c, int off, int len, String extra) {
        long total = c.getLong(0);
        byte[] b = c.getBlob(1);
        if (b == null) b = new byte[0];
        if (off >= b.length) return "len=" + total + " ERR offset 超出";
        int end = Math.min(b.length, off + len);
        String text;
        try {
            text = new String(b, off, end - off, "UTF-8");
        } catch (Throwable enc) {
            text = "";
        }
        return "len=" + total + " [" + off + "," + end + ") ts=" + c.getLong(2)
                + " tgt=" + c.getString(3) + " " + extra + "\n" + text;
    }

     
    private static String preview(byte[] b) {
        if (b == null) return "";
        String s;
        try {
            s = new String(b, 0, Math.min(b.length, 160), "UTF-8");
        } catch (Throwable t) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\n' || ch == '\r' || ch == '\t') sb.append(' ');
            else if (ch < 0x20 || ch == 0x7F) sb.append('.');
            else sb.append(ch);
        }
        return sb.toString();
    }
}

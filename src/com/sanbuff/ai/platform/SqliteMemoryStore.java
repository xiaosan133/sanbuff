package com.sanbuff.ai.platform;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import com.sanbuff.ai.agent.MemoryStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.MessageDigest;

/** MemoryStore 的 SQLite 实现（core/recall/archival 同表，layer 区分）。 */
public final class SqliteMemoryStore implements MemoryStore {
    private static final String DB = "agent_memory.db";

    private final Helper mHelper;

    public SqliteMemoryStore(Context ctx) {
        mHelper = new Helper(ctx.getApplicationContext());
    }

    private static final class Helper extends SQLiteOpenHelper {
        Helper(Context c) {
            super(c, DB, null, 2);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE memory("
                    + "uid TEXT NOT NULL, layer TEXT NOT NULL, kind TEXT, scope TEXT,"
                    + "key TEXT NOT NULL, content TEXT, meta TEXT, hash TEXT, ts INTEGER,"
                    + "PRIMARY KEY(uid,layer,key))");
            db.execSQL("CREATE INDEX idx_mem_uid_layer ON memory(uid,layer,ts)");
            db.execSQL("CREATE TABLE IF NOT EXISTS memory_token("
                    + "uid TEXT NOT NULL, layer TEXT NOT NULL, key TEXT NOT NULL,"
                    + "token TEXT NOT NULL)");
            db.execSQL("CREATE INDEX idx_tok ON memory_token(uid,layer,token)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
            if (oldV < 2) {
                db.execSQL("CREATE TABLE IF NOT EXISTS memory_token("
                        + "uid TEXT NOT NULL, layer TEXT NOT NULL, key TEXT NOT NULL,"
                        + "token TEXT NOT NULL)");
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_tok ON memory_token(uid,layer,token)");
            }
        }
    }

    private SQLiteDatabase db() {
        return mHelper.getWritableDatabase();
    }

    @Override
    public synchronized String coreGet(String uid) {
        JSONObject out = new JSONObject();
        Cursor c = db().query("memory", new String[]{"key", "content"},
                "uid=? AND layer='core'", new String[]{uid}, null, null, "ts DESC");
        try {
            while (c.moveToNext()) {
                try {
                    out.put(c.getString(0), c.getString(1));
                } catch (Throwable ignored) {
                }
            }
        } finally {
            c.close();
        }
        return out.toString();
    }

    @Override
    public synchronized String corePut(String uid, String name, String content) {
        return put(uid, "core", "block", "", name, content, null);
    }

    @Override
    public synchronized int coreDelete(String uid, String name) {
        return forget(uid, "core", name);
    }

    @Override
    public synchronized String put(String uid, String layer, String kind, String scope,
                                   String key, String content, String metaJson) {
        try {
            ContentValues v = new ContentValues();
            v.put("uid", uid);
            v.put("layer", layer);
            v.put("kind", kind == null ? "" : kind);
            v.put("scope", scope == null ? "" : scope);
            v.put("key", key);
            v.put("content", content);
            v.put("meta", metaJson == null ? "" : metaJson);
            v.put("hash", sha256(content));
            v.put("ts", System.currentTimeMillis());
            long rc = db().insertWithOnConflict("memory", null, v, SQLiteDatabase.CONFLICT_REPLACE);
            if (rc < 0) return "ERR db";
            reindex(uid, layer, key, content);
            return "ok";
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    @Override
    public synchronized String get(String uid, String layer, String key) {
        Cursor c = db().query("memory", null,
                "uid=? AND layer=? AND key=?", new String[]{uid, layer, key},
                null, null, null);
        try {
            if (c.moveToNext()) return row(c);
        } finally {
            c.close();
        }
        return null;
    }

    @Override
    public synchronized String search(String uid, String layer, String query, int limit) {
        int max = limit <= 0 ? 10 : Math.min(limit, 50);
        String q = query == null ? "" : query.trim();
        StringBuilder where = new StringBuilder("uid=?");
        java.util.ArrayList<String> args = new java.util.ArrayList<String>();
        args.add(uid);
        if (layer != null && !layer.isEmpty()) {
            where.append(" AND layer=?");
            args.add(layer);
        }
        if (!q.isEmpty()) {
            where.append(" AND (content LIKE ? OR key LIKE ? OR scope LIKE ?)");
            String like = "%" + q + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }
        Cursor c = db().query("memory", null, where.toString(),
                args.toArray(new String[0]), null, null, "ts DESC", String.valueOf(max));
        String like = rows(c);
        if (q.isEmpty()) return like;
        try {
            int n = new org.json.JSONArray(like).length();
            if (n >= max) return like;
            String tok = tokenSearch(uid, layer, q, max);
            if (tok == null) return like;
            return com.sanbuff.ai.agent.HybridSearch.merge(like, tok, max);
        } catch (Throwable t) {
            return like;
        }
    }

    /** token（英文词/中文 bigram）召回，按命中 token 数排序。 */
    private String tokenSearch(String uid, String layer, String q, int limit) {
        java.util.ArrayList<String> toks = tokens(q);
        if (toks.isEmpty()) return null;
        StringBuilder ph = new StringBuilder();
        for (int i = 0; i < toks.size(); i++) {
            if (i > 0) ph.append(',');
            ph.append('?');
        }
        java.util.ArrayList<String> args = new java.util.ArrayList<String>();
        args.add(uid);
        args.add(uid);
        StringBuilder where = new StringBuilder("m.uid=? AND t.uid=? AND m.layer=t.layer");
        if (layer != null && !layer.isEmpty()) {
            where.append(" AND t.layer=?");
            args.add(layer);
        }
        args.addAll(toks);
        String sql = "SELECT m.*, COUNT(DISTINCT t.token) AS hits"
                + " FROM memory m JOIN memory_token t"
                + " ON m.uid=t.uid AND m.layer=t.layer AND m.key=t.key"
                + " WHERE " + where + " AND t.token IN (" + ph + ")"
                + " GROUP BY m.uid,m.layer,m.key ORDER BY hits DESC, m.ts DESC LIMIT "
                + Math.max(1, limit);
        Cursor c;
        try {
            c = db().rawQuery(sql, args.toArray(new String[0]));
        } catch (Throwable t) {
            android.util.Log.e("MemTok", "tokenSearch: " + t);
            return null;
        }
        return rows(c);
    }

    private void reindex(String uid, String layer, String key, String content) {
        try {
            db().delete("memory_token", "uid=? AND layer=? AND key=?",
                    new String[]{uid, layer, key});
            java.util.ArrayList<String> toks = tokens(content);
            for (int i = 0; i < toks.size(); i++) {
                ContentValues v = new ContentValues();
                v.put("uid", uid);
                v.put("layer", layer);
                v.put("key", key);
                v.put("token", toks.get(i));
                db().insert("memory_token", null, v);
            }
        } catch (Throwable t) {
            android.util.Log.e("MemTok", "reindex: " + t);
        }
    }

    /** 英文/数字按词；中文按相邻 bigram。 */
    private static java.util.ArrayList<String> tokens(String s) {
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        if (s == null) return out;
        StringBuilder word = new StringBuilder();
        char prevCjk = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = Character.toLowerCase(s.charAt(i));
            boolean cjk = isCjk(ch);
            if (cjk) {
                if (word.length() > 1) out.add(word.toString());
                word.setLength(0);
                if (prevCjk != 0) out.add("" + prevCjk + ch);
                prevCjk = ch;
            } else {
                prevCjk = 0;
                if (Character.isLetterOrDigit(ch)) {
                    word.append(ch);
                } else if (word.length() > 1) {
                    out.add(word.toString());
                    word.setLength(0);
                } else {
                    word.setLength(0);
                }
            }
        }
        if (word.length() > 1) out.add(word.toString());
        return out;
    }

    private static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF);
    }

    @Override
    public synchronized String recent(String uid, String layer, int limit) {
        int max = limit <= 0 ? 10 : Math.min(limit, 50);
        Cursor c;
        if (layer == null || layer.isEmpty()) {
            c = db().query("memory", null, "uid=?", new String[]{uid},
                    null, null, "ts DESC", String.valueOf(max));
        } else {
            c = db().query("memory", null, "uid=? AND layer=?", new String[]{uid, layer},
                    null, null, "ts DESC", String.valueOf(max));
        }
        return rows(c);
    }

    @Override
    public synchronized int forget(String uid, String layer, String key) {
        int n = db().delete("memory", "uid=? AND layer=? AND key=?", new String[]{uid, layer, key});
        db().delete("memory_token", "uid=? AND layer=? AND key=?", new String[]{uid, layer, key});
        return n;
    }

    @Override
    public synchronized int count(String uid, String layer) {
        Cursor c = db().rawQuery(
                "SELECT COUNT(*) FROM memory WHERE uid=? AND layer=?",
                new String[]{uid, layer});
        try {
            if (c.moveToNext()) return c.getInt(0);
        } finally {
            c.close();
        }
        return 0;
    }

    @Override
    public synchronized int prune(String uid, String layer, long olderThanMs) {
        long cutoff = System.currentTimeMillis() - olderThanMs;
        int n = db().delete("memory", "uid=? AND layer=? AND ts<?",
                new String[]{uid, layer, String.valueOf(cutoff)});
        if (n > 0) {
            db().execSQL("DELETE FROM memory_token WHERE uid=? AND layer=? AND key NOT IN"
                    + " (SELECT key FROM memory WHERE uid=? AND layer=?)",
                    new Object[]{uid, layer, uid, layer});
        }
        return n;
    }

    private static String rows(Cursor c) {
        JSONArray arr = new JSONArray();
        try {
            while (c.moveToNext()) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("key", c.getString(c.getColumnIndexOrThrow("key")));
                    o.put("layer", c.getString(c.getColumnIndexOrThrow("layer")));
                    o.put("kind", c.getString(c.getColumnIndexOrThrow("kind")));
                    o.put("scope", c.getString(c.getColumnIndexOrThrow("scope")));
                    o.put("content", c.getString(c.getColumnIndexOrThrow("content")));
                    o.put("meta", c.getString(c.getColumnIndexOrThrow("meta")));
                    o.put("ts", c.getLong(c.getColumnIndexOrThrow("ts")));
                    arr.put(o);
                } catch (Throwable ignored) {
                }
            }
        } finally {
            c.close();
        }
        return arr.toString();
    }

    private static String row(Cursor c) {
        try {
            JSONObject o = new JSONObject();
            o.put("key", c.getString(c.getColumnIndexOrThrow("key")));
            o.put("layer", c.getString(c.getColumnIndexOrThrow("layer")));
            o.put("kind", c.getString(c.getColumnIndexOrThrow("kind")));
            o.put("scope", c.getString(c.getColumnIndexOrThrow("scope")));
            o.put("content", c.getString(c.getColumnIndexOrThrow("content")));
            o.put("meta", c.getString(c.getColumnIndexOrThrow("meta")));
            o.put("ts", c.getLong(c.getColumnIndexOrThrow("ts")));
            return o.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest((s == null ? "" : s).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < d.length; i++) sb.append(String.format("%02x", d[i] & 0xff));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }
}

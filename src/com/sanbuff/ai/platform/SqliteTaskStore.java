package com.sanbuff.ai.platform;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import com.sanbuff.ai.agent.TaskRows;
import com.sanbuff.ai.agent.TaskStore;
import com.sanbuff.ai.agent.TaskValues;

/** 任务库的 Android SQLite 实现（表结构见 TaskDb）。 */
public final class SqliteTaskStore implements TaskStore {
    private final Context mCtx;

    public SqliteTaskStore(Context ctx) {
        mCtx = ctx.getApplicationContext();
    }

    private SQLiteDatabase db() {
        TaskDb d = TaskDb.get();
        return d == null ? null : d.getWritableDatabase();
    }

    @Override
    public TaskRows query(String table, String[] columns, String where, String[] args,
                          String groupBy, String having, String orderBy, String limit) {
        SQLiteDatabase d = db();
        if (d == null) return new EmptyRows();
        try {
            return new CursorRows(d.query(table, columns, where, args, groupBy, having, orderBy, limit));
        } catch (Throwable t) {
            return new EmptyRows();
        }
    }

    @Override
    public TaskRows rawQuery(String sql, String[] args) {
        SQLiteDatabase d = db();
        if (d == null) return new EmptyRows();
        try {
            return new CursorRows(d.rawQuery(sql, args));
        } catch (Throwable t) {
            return new EmptyRows();
        }
    }

    @Override
    public boolean insertOrReplace(String table, TaskValues values) {
        SQLiteDatabase d = db();
        if (d == null) return false;
        return d.insertWithOnConflict(table, null, toCv(values),
                SQLiteDatabase.CONFLICT_REPLACE) >= 0;
    }

    @Override
    public long insert(String table, TaskValues values) {
        SQLiteDatabase d = db();
        if (d == null) return -1;
        return d.insert(table, null, toCv(values));
    }

    @Override
    public int update(String table, TaskValues values, String where, String[] args) {
        SQLiteDatabase d = db();
        if (d == null) return 0;
        return d.update(table, toCv(values), where, args);
    }

    @Override
    public int delete(String table, String where, String[] args) {
        SQLiteDatabase d = db();
        if (d == null) return 0;
        return d.delete(table, where, args);
    }

    @Override
    public int exec(String sql, Object[] args) {
        SQLiteDatabase d = db();
        if (d == null) return -1;
        try {
            if (args == null || args.length == 0) d.execSQL(sql);
            else d.execSQL(sql, args);
            return 1;
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    public long sizeBytes() {
        try {
            java.io.File f = mCtx.getDatabasePath(TaskDb.NAME);
            long n = f.length();
            java.io.File wal = new java.io.File(f.getPath() + "-wal");
            if (wal.exists()) n += wal.length();
            return n;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static ContentValues toCv(TaskValues v) {
        ContentValues cv = new ContentValues();
        if (v == null) return cv;
        String[] ks = v.keys();
        for (int i = 0; i < ks.length; i++) {
            Object val = v.get(ks[i]);
            if (val == null) cv.putNull(ks[i]);
            else if (val instanceof Long) cv.put(ks[i], (Long) val);
            else if (val instanceof Integer) cv.put(ks[i], (Integer) val);
            else if (val instanceof Double) cv.put(ks[i], (Double) val);
            else cv.put(ks[i], String.valueOf(val));
        }
        return cv;
    }

    private static final class EmptyRows implements TaskRows {
        @Override public boolean moveToNext() { return false; }
        @Override public boolean moveToFirst() { return false; }
        @Override public int getColumnCount() { return 0; }
        @Override public int getColumnIndexOrThrow(String name) { return -1; }
        @Override public String getColumnName(int i) { return ""; }
        @Override public int getCount() { return 0; }
        @Override public String getString(int i) { return null; }
        @Override public long getLong(int i) { return 0; }
        @Override public int getInt(int i) { return 0; }
        @Override public boolean isNull(int i) { return true; }
        @Override public int getColumnIndex(String name) { return -1; }
        @Override public void close() { }
    }

    private static final class CursorRows implements TaskRows {
        private final Cursor c;

        CursorRows(Cursor c) {
            this.c = c;
        }

        @Override public boolean moveToNext() { return c != null && c.moveToNext(); }
        @Override public boolean moveToFirst() { return c != null && c.moveToFirst(); }
        @Override public int getColumnCount() { return c == null ? 0 : c.getColumnCount(); }
        @Override public int getColumnIndexOrThrow(String name) { return c == null ? -1 : c.getColumnIndexOrThrow(name); }
        @Override public String getColumnName(int i) { return c == null ? "" : c.getColumnName(i); }
        @Override public int getCount() { return c == null ? 0 : c.getCount(); }
        @Override public String getString(int i) { return c == null ? null : c.getString(i); }
        @Override public long getLong(int i) { return c == null ? 0 : c.getLong(i); }
        @Override public int getInt(int i) { return c == null ? 0 : c.getInt(i); }
        @Override public boolean isNull(int i) { return c == null || c.isNull(i); }
        @Override public int getColumnIndex(String name) { return c == null ? -1 : c.getColumnIndex(name); }
        @Override public void close() { if (c != null) c.close(); }
    }
}

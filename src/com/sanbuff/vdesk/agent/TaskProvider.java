package com.sanbuff.vdesk.agent;

import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.UriMatcher;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import com.sanbuff.sdk.ai.platform.TaskDb;

/**
 * 任务库的 provider（authority = com.sanbuff.vdesk.tasks，exported=false）。
 * 主进程 TaskRuntime 直接用 TaskDb；target/池进程经这里读计划与校验配置
 * （虚拟目标侧“校验委托给主进程”就走 ContentResolver）。
 *
 *   content://com.sanbuff.vdesk.tasks/runs              全部 run
 *   content://com.sanbuff.vdesk.tasks/runs/<id>         单个 run
 *   content://com.sanbuff.vdesk.tasks/runs/<id>/tasks   该 run 的 task（单步任务）
 *   content://com.sanbuff.vdesk.tasks/runs/<id>/events  事件流
 *   content://com.sanbuff.vdesk.tasks/plans             计划
 *   content://com.sanbuff.vdesk.tasks/plans/<name>
 */
public class TaskProvider extends ContentProvider {
    static final String AUTHORITY = "com.sanbuff.vdesk.tasks";
    static final Uri BASE = Uri.parse("content://" + AUTHORITY);

    private static final int RUNS = 1;
    private static final int RUN_ID = 2;
    private static final int RUN_TASKS = 3;
    private static final int RUN_EVENTS = 4;
    private static final int PLANS = 5;
    private static final int PLAN_NAME = 6;

    private static final UriMatcher MATCHER = new UriMatcher(UriMatcher.NO_MATCH);

    static {
        MATCHER.addURI(AUTHORITY, "runs", RUNS);
        MATCHER.addURI(AUTHORITY, "runs/*", RUN_ID);
        MATCHER.addURI(AUTHORITY, "runs/*/tasks", RUN_TASKS);
        MATCHER.addURI(AUTHORITY, "runs/*/events", RUN_EVENTS);
        MATCHER.addURI(AUTHORITY, "plans", PLANS);
        MATCHER.addURI(AUTHORITY, "plans/*", PLAN_NAME);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    private SQLiteDatabase db() {
        TaskDb d = TaskDb.get();
        return d == null ? null : d.getWritableDatabase();
    }

    /** runs/<id>/tasks 里的 <id>（path segment 1）。 */
    private static String seg(Uri uri, int i) {
        java.util.List<String> p = uri.getPathSegments();
        return i < p.size() ? p.get(i) : "";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        SQLiteDatabase db = db();
        if (db == null) return null;
        switch (MATCHER.match(uri)) {
            case RUNS:
                return db.query("runs", projection, selection, selectionArgs, null, null,
                        sortOrder == null ? "updated DESC" : sortOrder);
            case RUN_ID:
                return db.query("runs", projection, "id=?", new String[]{uri.getLastPathSegment()},
                        null, null, null);
            case RUN_TASKS:
                return db.query("tasks", projection, "run_id=?", new String[]{seg(uri, 1)},
                        null, null, sortOrder == null ? "idx ASC" : sortOrder);
            case RUN_EVENTS:
                return db.query("events", projection, "run_id=?", new String[]{seg(uri, 1)},
                        null, null, sortOrder == null ? "ts ASC" : sortOrder);
            case PLANS:
                return db.query("plans", projection, selection, selectionArgs, null, null,
                        sortOrder == null ? "updated DESC" : sortOrder);
            case PLAN_NAME:
                return db.query("plans", projection, "name=?",
                        new String[]{uri.getLastPathSegment()}, null, null, null);
            default:
                return null;
        }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        SQLiteDatabase db = db();
        if (db == null) return null;
        switch (MATCHER.match(uri)) {
            case RUNS: {
                long r = db.insertWithOnConflict("runs", null, values,
                        SQLiteDatabase.CONFLICT_REPLACE);
                return r < 0 ? null
                        : ContentUris.withAppendedId(BASE.buildUpon().appendPath("runs").build(), r);
            }
            case RUN_TASKS:
                if (!values.containsKey("run_id")) values.put("run_id", seg(uri, 1));
                return db.insert("tasks", null, values) < 0 ? null : uri;
            case RUN_EVENTS:
                if (!values.containsKey("run_id")) values.put("run_id", seg(uri, 1));
                return db.insert("events", null, values) < 0 ? null : uri;
            case PLANS:
                db.insertWithOnConflict("plans", null, values, SQLiteDatabase.CONFLICT_REPLACE);
                return uri;
            default:
                return null;
        }
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        SQLiteDatabase db = db();
        if (db == null) return 0;
        switch (MATCHER.match(uri)) {
            case RUN_ID:
                return db.update("runs", values, "id=?", new String[]{uri.getLastPathSegment()});
            case PLANS:
                return db.update("plans", values, selection, selectionArgs);
            case PLAN_NAME:
                return db.update("plans", values, "name=?", new String[]{uri.getLastPathSegment()});
            default:
                return 0;
        }
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        SQLiteDatabase db = db();
        if (db == null) return 0;
        switch (MATCHER.match(uri)) {
            case RUN_ID: {
                String id = uri.getLastPathSegment();
                db.delete("tasks", "run_id=?", new String[]{id});
                db.delete("events", "run_id=?", new String[]{id});
                return db.delete("runs", "id=?", new String[]{id});
            }
            case PLAN_NAME:
                return db.delete("plans", "name=?", new String[]{uri.getLastPathSegment()});
            default:
                return 0;
        }
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }
}

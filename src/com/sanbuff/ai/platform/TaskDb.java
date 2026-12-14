package com.sanbuff.ai.platform;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

/**
 * 任务库（SQLite）。**术语**（2026-11-25 定）：
 *   run   —— 一次目标执行（explore 或 plan 模式）
 *   task  —— 单步任务：**有且只有一个交互动作**（点击/输入/滚动/跳转…），另可带多个 skill（观察/dump）
 *   plan  —— 一个或多个 task 的有序序列（参数化模板）
 *
 * 表：runs / tasks / events / plans。不变量：每执行一个 task 提交一次。
 * v4 起表名与术语对齐（旧的 tasks/steps 结构在升级时重建；开发期数据不做迁移）。
 */
public final class TaskDb extends SQLiteOpenHelper {
    public static final String NAME = "tasks.db";
    public static final int VER = 10;

    private static TaskDb sInst;

    public static synchronized TaskDb get() {
        if (sInst == null) {
            Context ctx = com.sanbuff.virtual.VApp.getAppContext();
            if (ctx == null) return null;
            sInst = new TaskDb(ctx.getApplicationContext());
        }
        return sInst;
    }

    private TaskDb(Context c) {
        super(c, NAME, null, VER);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        createAll(db);
    }

    private static void createAll(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE runs("
                + "id TEXT PRIMARY KEY, goal TEXT, role TEXT, mode TEXT, plan TEXT, args TEXT,"
                + "status TEXT, budget_ms INTEGER, max_tasks INTEGER, tasks_done INTEGER DEFAULT 0,"
                + "backend TEXT,"
                + "summary TEXT, error TEXT, created INTEGER, updated INTEGER)");
        db.execSQL("CREATE TABLE tasks("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, run_id TEXT, idx INTEGER,"
                + "action TEXT, skills_json TEXT, skills_after_json TEXT,"
                + "skills_result_json TEXT, skills_after_result_json TEXT,"
                + "status TEXT, attempts INTEGER,"
                + "fp_before TEXT, fp_after TEXT, verify_json TEXT, result TEXT,"
                + "started INTEGER, ended INTEGER)");
        db.execSQL("CREATE INDEX idx_tasks_run ON tasks(run_id, idx)");
        db.execSQL("CREATE TABLE events("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, run_id TEXT, task_idx INTEGER,"
                + "ts INTEGER, type TEXT, payload TEXT)");
        db.execSQL("CREATE INDEX idx_events_run ON events(run_id, ts)");
        db.execSQL("CREATE TABLE plans("
                + "name TEXT PRIMARY KEY, site TEXT, kind TEXT, params TEXT, goal TEXT,"
                + "tasks_json TEXT, version INTEGER DEFAULT 1, status TEXT, updated INTEGER,"
                + "runs INTEGER DEFAULT 0, ok INTEGER DEFAULT 0, last_status TEXT, last_at INTEGER,"
                + "backend TEXT)");
        db.execSQL("CREATE TABLE instructions("
                + "id TEXT PRIMARY KEY, uid TEXT, type TEXT, target TEXT, status TEXT,"
                + "ts INTEGER, ms INTEGER, error TEXT, request TEXT, result TEXT)");
        db.execSQL("CREATE INDEX idx_instr_ts ON instructions(ts)");
        db.execSQL("CREATE TABLE mcp_results("
                + "id TEXT PRIMARY KEY, server TEXT, tool TEXT, args TEXT, status TEXT,"
                + "summary TEXT, result TEXT, ts INTEGER, ms INTEGER)");
        /* 可复用的单步任务模板（task = 一个交互动作 + 若干 skill + verify） */
        db.execSQL("CREATE TABLE task_templates("
                + "name TEXT PRIMARY KEY, site TEXT, goal TEXT, action TEXT, skills_json TEXT,"
                + "skills_after_json TEXT, verify TEXT, params TEXT, source_run TEXT,"
                + "version INTEGER DEFAULT 1, status TEXT, updated INTEGER, backend TEXT)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        if (oldV < 10 && oldV >= 4) {
            try {
                db.execSQL("CREATE TABLE IF NOT EXISTS mcp_results("
                        + "id TEXT PRIMARY KEY, server TEXT, tool TEXT, args TEXT, status TEXT,"
                        + "summary TEXT, result TEXT, ts INTEGER, ms INTEGER)");
            } catch (Throwable ignored) { }
        }
        if (oldV < 9 && oldV >= 8) {
            try { db.execSQL("ALTER TABLE instructions ADD COLUMN request TEXT"); } catch (Throwable ignored) { }
            try { db.execSQL("ALTER TABLE instructions ADD COLUMN result TEXT"); } catch (Throwable ignored) { }
        }
        if (oldV < 8 && oldV >= 4) {
            try {
                db.execSQL("CREATE TABLE IF NOT EXISTS instructions("
                        + "id TEXT PRIMARY KEY, uid TEXT, type TEXT, target TEXT, status TEXT,"
                        + "ts INTEGER, ms INTEGER, error TEXT, request TEXT, result TEXT)");
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_instr_ts ON instructions(ts)");
            } catch (Throwable ignored) { }
        }
        if (oldV < 7 && oldV >= 4) {
            String[] b = {
                    "ALTER TABLE runs ADD COLUMN backend TEXT",
                    "ALTER TABLE plans ADD COLUMN backend TEXT",
                    "ALTER TABLE task_templates ADD COLUMN backend TEXT"};
            for (String q : b) {
                try { db.execSQL(q); } catch (Throwable ignored) { }
            }
        }
        if (oldV < 6 && oldV >= 4) {
            String[] a = {
                    "ALTER TABLE tasks ADD COLUMN skills_after_json TEXT",
                    "ALTER TABLE tasks ADD COLUMN skills_after_result_json TEXT",
                    "ALTER TABLE task_templates ADD COLUMN skills_after_json TEXT",
                    "ALTER TABLE plans ADD COLUMN runs INTEGER DEFAULT 0",
                    "ALTER TABLE plans ADD COLUMN ok INTEGER DEFAULT 0",
                    "ALTER TABLE plans ADD COLUMN last_status TEXT",
                    "ALTER TABLE plans ADD COLUMN last_at INTEGER"};
            for (String q : a) {
                try { db.execSQL(q); } catch (Throwable ignored) { }
            }
        }
        if (oldV < 5 && oldV >= 4) {
            try {
                db.execSQL("CREATE TABLE IF NOT EXISTS task_templates("
                        + "name TEXT PRIMARY KEY, site TEXT, goal TEXT, action TEXT, skills_json TEXT,"
                        + "verify TEXT, params TEXT, source_run TEXT,"
                        + "version INTEGER DEFAULT 1, status TEXT, updated INTEGER, backend TEXT)");
            } catch (Throwable ignored) { }
        }
        if (oldV < 4) {
            /* 术语/结构变了：重建（开发期不迁移历史数据） */
            db.execSQL("DROP TABLE IF EXISTS steps");
            db.execSQL("DROP TABLE IF EXISTS tasks");
            db.execSQL("DROP TABLE IF EXISTS events");
            db.execSQL("DROP TABLE IF EXISTS plans");
            createAll(db);
        }
    }
}

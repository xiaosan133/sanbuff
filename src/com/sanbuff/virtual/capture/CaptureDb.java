package com.sanbuff.virtual.capture;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

 
public final class CaptureDb extends SQLiteOpenHelper {
    static final String NAME = "capture.db";
    static final int VER = 2;    

    private static CaptureDb sInst;

    public static synchronized CaptureDb get() {
        if (sInst == null) {
            Context ctx = com.sanbuff.virtual.VApp.getAppContext();
            if (ctx == null) return null;
            sInst = new CaptureDb(ctx.getApplicationContext());
        }
        return sInst;
    }

    private CaptureDb(Context c) {
        super(c, NAME, null, VER);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        createAll(db);
    }

    public static void createAll(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS capture("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "boot INTEGER NOT NULL,"
                + "target TEXT NOT NULL,"
                + "pid INTEGER NOT NULL,"
                + "ts INTEGER NOT NULL,"
                + "kind TEXT NOT NULL,"
                + "conn TEXT,"
                + "orig_len INTEGER,"
                + "body BLOB,"
                + "src TEXT NOT NULL,"
                + "off INTEGER NOT NULL)");
         
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS cap_src ON capture(boot, src, off)");
        db.execSQL("CREATE INDEX IF NOT EXISTS cap_ts ON capture(ts)");
        db.execSQL("CREATE INDEX IF NOT EXISTS cap_tgt ON capture(target, ts)");
        db.execSQL("CREATE INDEX IF NOT EXISTS cap_kind ON capture(kind, ts)");

         
        db.execSQL("CREATE TABLE IF NOT EXISTS capture_sem("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "boot INTEGER NOT NULL,"
                + "target TEXT NOT NULL,"
                + "pid INTEGER NOT NULL,"
                + "ts INTEGER NOT NULL,"
                + "proto TEXT NOT NULL,"
                + "method TEXT,"
                + "path TEXT,"
                + "status INTEGER,"
                + "ctype TEXT,"
                + "enc TEXT,"
                + "conn TEXT,"
                + "sid INTEGER,"
                + "req_len INTEGER,"
                + "resp_len INTEGER,"
                + "body BLOB,"
                + "src TEXT NOT NULL,"
                + "off INTEGER NOT NULL,"
                + "ord INTEGER NOT NULL)");
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS sem_src ON capture_sem(boot, src, off, ord)");
        db.execSQL("CREATE INDEX IF NOT EXISTS sem_ts ON capture_sem(ts)");
        db.execSQL("CREATE INDEX IF NOT EXISTS sem_tgt ON capture_sem(target, ts)");
        db.execSQL("CREATE INDEX IF NOT EXISTS sem_sid ON capture_sem(sid)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        createAll(db);
    }
}

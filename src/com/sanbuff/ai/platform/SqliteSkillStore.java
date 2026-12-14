package com.sanbuff.ai.platform;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import com.sanbuff.ai.agent.SkillStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;

/**
 * SQLite 版技能库。
 *
 *   owner='device' 本机唯一一份可写技能（不按用户拆分，云端下发/本地沉淀共用）
 *   owner='base'   旧版随包层，2026-12-11 起停用（技能不随包，v4 迁移时清除）
 */
public final class SqliteSkillStore implements SkillStore {
    private static final String DB = "agent_skills.db";
    private static final String BASE = "base";
    private static final String DEVICE = "device";
    private static final String DEFAULT_UID = "default";
    private static final String LEGACY_DIR = "agent_skills";
    private static final String MIGRATED = "skills_migrated_v1";

    private final Context mCtx;
    private final Helper mHelper;

    public SqliteSkillStore(Context ctx) {
        mCtx = ctx.getApplicationContext();
        mHelper = new Helper(mCtx);
        /* seedBase() 已停用：技能不随包，由云端下发（见 AGENT-CLOUD-ARCH §3.2.1）。 */
        migrateLegacy();
    }

    private static final class Helper extends SQLiteOpenHelper {
        Helper(Context c) {
            super(c, DB, null, 4);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE skills("
                    + "name TEXT NOT NULL, owner TEXT NOT NULL, meta TEXT, code TEXT,"
                    + "updated INTEGER, PRIMARY KEY(name,owner))");
            db.execSQL("CREATE TABLE skill_cache("
                    + "uid TEXT NOT NULL, id TEXT NOT NULL, version INTEGER,"
                    + "meta TEXT, code TEXT, fetched INTEGER, PRIMARY KEY(uid,id))");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
            if (oldV < 2) {
                db.execSQL("CREATE TABLE IF NOT EXISTS skill_cache("
                        + "uid TEXT NOT NULL, id TEXT NOT NULL, version INTEGER,"
                        + "meta TEXT, code TEXT, fetched INTEGER, PRIMARY KEY(uid,id))");
            }
            if (oldV < 3) {
                /* 技能内容不再落盘：清掉旧版本缓存的代码。 */
                db.execSQL("DELETE FROM skill_cache");
            }
            if (oldV < 4) {
                /* 去用户维度：所有非 base 技能合并为 device 一份（冲突后者覆盖）。 */
                db.execSQL("UPDATE OR REPLACE skills SET owner='device'"
                        + " WHERE owner<>'base'");
                /* 技能不随包：清除旧版 assets 播种的 base 层。 */
                db.execSQL("DELETE FROM skills WHERE owner='base'");
                db.execSQL("DELETE FROM skill_cache");
            }
        }
    }

    private SQLiteDatabase db() {
        return mHelper.getWritableDatabase();
    }

    /* ---------------- 读 ---------------- */

    @Override
    public synchronized JSONObject all(String uid) {
        JSONObject out = new JSONObject();
        Cursor c = db().rawQuery(
                "SELECT name,owner,meta FROM skills WHERE owner IN (?,?)"
                + " ORDER BY name, CASE owner WHEN 'device' THEN 0 ELSE 1 END",
                new String[]{DEVICE, BASE});
        try {
            while (c.moveToNext()) {
                String name = c.getString(0);
                String owner = c.getString(1);
                if (out.has(name) && BASE.equals(owner)) continue;   /* 用户层优先 */
                JSONObject m = parse(c.getString(2));
                if (m == null) continue;
                try {
                    m.put("owner", owner);
                    out.put(name, m);
                } catch (Throwable ignored) {
                }
            }
        } finally {
            c.close();
        }
        return out;
    }

    @Override
    public synchronized JSONObject meta(String uid, String name) {
        JSONObject m = metaRow(DEVICE, name);
        if (m != null) {
            try { m.put("owner", DEVICE); } catch (Throwable ignored) { }
            return m;
        }
        m = metaRow(BASE, name);
        if (m != null) {
            try { m.put("owner", BASE); } catch (Throwable ignored) { }
        }
        return m;
    }

    @Override
    public synchronized String code(String uid, String name) {
        String s = codeRow(DEVICE, name);
        return s != null ? s : codeRow(BASE, name);
    }

    /* ---------------- 写（本机唯一 device 层，不分用户） ---------------- */

    @Override
    public synchronized String saveCode(String uid, String name, String code, String site, String goal) {
        if (!okUid(uid)) return "ERR 用户 id 非法";
        JSONObject m = metaRow(DEVICE, name);
        if (m == null) {
            JSONObject b = metaRow(BASE, name);
            m = b == null ? new JSONObject() : parse(b.toString());
            if (m == null) m = new JSONObject();
        }
        try {
            if (site != null && !site.isEmpty()) m.put("site", site);
            if (goal != null && !goal.isEmpty()) m.put("goal", goal);
            if (!m.has("status")) m.put("status", "ok");
            if (!m.has("kind")) m.put("kind", "use");
            m.put("version", m.optInt("version", 0) + 1);
            m.put("updated", System.currentTimeMillis() / 1000);
        } catch (Throwable ignored) {
        }
        return upsert(DEVICE, name, m, code);
    }

    @Override
    public synchronized String updateMeta(String uid, String name, String metaJson) {
        if (!okUid(uid)) return "ERR 用户 id 非法";
        JSONObject patch = parse(metaJson);
        if (patch == null) return "ERR meta json";
        JSONObject m = metaRow(DEVICE, name);
        String code = codeRow(DEVICE, name);
        if (m == null) {
            JSONObject b = metaRow(BASE, name);
            m = b == null ? new JSONObject() : parse(b.toString());
            if (m == null) m = new JSONObject();
            if (code == null) code = codeRow(BASE, name);
        }
        try {
            JSONArray ks = patch.names();
            for (int i = 0; ks != null && i < ks.length(); i++) {
                String k = ks.optString(i);
                m.put(k, patch.opt(k));
            }
            if (!m.has("status")) m.put("status", "ok");
            m.put("updated", System.currentTimeMillis() / 1000);
        } catch (Throwable t) {
            return "ERR merge: " + t;
        }
        return upsert(DEVICE, name, m, code);
    }

    @Override
    public synchronized String delete(String uid, String name) {
        if (!okUid(uid)) return "ERR 用户 id 非法";
        int n = db().delete("skills", "name=? AND owner=?", new String[]{name, DEVICE});
        if (n > 0) return "ok";
        if (metaRow(BASE, name) != null) return "ERR base 技能只读，无法删除";
        return "ERR no such skill: " + name;
    }

    @Override
    public synchronized void markOk(String uid, String name, JSONObject sample) {
        if (!okUid(uid)) return;
        JSONObject m = userMetaOrCopy(uid, name);
        if (m == null) return;
        try {
            m.put("status", "ok");
            m.put("lastOk", System.currentTimeMillis() / 1000);
            if (sample != null) m.put("sample", sample);
        } catch (Throwable ignored) {
        }
        upsert(DEVICE, name, m, code(uid, name));
    }

    @Override
    public synchronized void markBroken(String uid, String name) {
        if (!okUid(uid)) return;
        JSONObject m = userMetaOrCopy(uid, name);
        if (m == null) return;
        try {
            m.put("status", "broken");
            m.put("updated", System.currentTimeMillis() / 1000);
        } catch (Throwable ignored) {
        }
        upsert(DEVICE, name, m, code(uid, name));
    }

    @Override
    public synchronized String materialize(String uid, String name) {
        String code = code(uid, name);
        if (code == null) return null;
        JSONObject m = meta(uid, name);
        String lang = m == null ? "" : m.optString("lang", "");
        if (lang.isEmpty()) {
            String pf = m == null ? "browser" : m.optString("platform", "browser");
            lang = "virtual".equals(pf) ? "lua" : "js";
        }
        try {
            File d = new File(new File(mCtx.getFilesDir(), "agent_skills_run"), DEVICE);
            if (!d.exists()) d.mkdirs();
            File f = new File(d, name + ("lua".equals(lang) ? ".lua" : ".js"));
            FileOutputStream out = new FileOutputStream(f);
            out.write(code.getBytes("UTF-8"));
            out.close();
            return f.getAbsolutePath();
        } catch (Throwable t) {
            return null;
        }
    }

    /* ---------------- 基础资源播种 / 旧数据迁移 ---------------- */

    private synchronized void seedBase() {
        try {
            String txt = assetText("skills/registry.json");
            if (txt == null) return;
            JSONObject bundled = new JSONObject(txt);
            JSONArray names = bundled.names();
            for (int i = 0; names != null && i < names.length(); i++) {
                String name = names.optString(i);
                if (name.isEmpty()) continue;
                JSONObject meta = bundled.optJSONObject(name);
                if (meta == null) continue;
                JSONObject old = metaRow(BASE, name);
                if (old != null && old.optInt("version", 1) >= meta.optInt("version", 1)) continue;
                String kind = meta.optString("kind", "use");
                String pf = meta.optString("platform", "browser");
                String lang = meta.optString("lang", "virtual".equals(pf) ? "lua" : "js");
                String ext = "lua".equals(lang) ? ".lua" : ".js";
                String code = assetText("skills/" + kind + "/" + name + ext);
                if (code == null) code = assetText("skills/" + name + ext);
                if (code == null) continue;
                meta.put("kind", kind);
                meta.put("bundled", 1);
                upsert(BASE, name, meta, code);
            }
        } catch (Throwable t) {
            android.util.Log.e("AgentSkills", "seedBase 失败: " + t);
        }
    }

    /** 旧版文件技能库一次性导入（只导非 base 的条目，避免与随包技能重复）。 */
    private synchronized void migrateLegacy() {
        File marker = new File(mCtx.getFilesDir(), MIGRATED);
        if (marker.exists()) return;
        File dir = new File(mCtx.getFilesDir(), LEGACY_DIR);
        if (!dir.exists()) {
            try { marker.createNewFile(); } catch (Throwable ignored) { }
            return;
        }
        try {
            File reg = new File(dir, "registry.json");
            if (reg.exists()) {
                String txt = readFile(reg);
                JSONObject obj = parse(txt);
                JSONArray names = obj == null ? null : obj.names();
                for (int i = 0; names != null && i < names.length(); i++) {
                    String name = names.optString(i);
                    if (name.isEmpty()) continue;
                    if (metaRow(DEVICE, name) != null) continue;
                    JSONObject meta = obj.optJSONObject(name);
                    if (meta == null) continue;
                    File cf = new File(dir, name + ".js");
                    if (!cf.exists()) cf = new File(dir, name + ".lua");
                    if (!cf.exists()) continue;
                    upsert(DEVICE, name, meta, readFile(cf));
                }
            }
            marker.createNewFile();
            android.util.Log.i("AgentSkills", "旧技能库已迁入 DB");
        } catch (Throwable t) {
            android.util.Log.e("AgentSkills", "迁移旧技能库失败: " + t);
        }
    }

    /* ---------------- 精确层 / 缓存 ---------------- */

    @Override
    public synchronized JSONObject metaExact(String owner, String name) {
        String o = BASE.equals(owner) ? BASE : DEVICE;
        JSONObject m = metaRow(o, name);
        if (m != null) {
            try { m.put("owner", o); } catch (Throwable ignored) { }
        }
        return m;
    }

    @Override
    public synchronized String codeExact(String owner, String name) {
        return codeRow(BASE.equals(owner) ? BASE : DEVICE, name);
    }

    @Override
    public synchronized JSONObject cacheGet(String uid, String id) {
        Cursor c = db().rawQuery(
                "SELECT meta,code,version FROM skill_cache WHERE uid=? AND id=?",
                new String[]{uid, id});
        try {
            if (c.moveToNext()) {
                JSONObject m = parse(c.getString(0));
                if (m == null) m = new JSONObject();
                try {
                    m.put("code", c.isNull(1) ? "" : c.getString(1));
                    m.put("version", c.getInt(2));
                    m.put("cached", 1);
                } catch (Throwable ignored) {
                }
                return m;
            }
        } finally {
            c.close();
        }
        return null;
    }

    @Override
    public synchronized void cachePut(String uid, String id, JSONObject meta, String code) {
        try {
            android.content.ContentValues v = new android.content.ContentValues();
            v.put("uid", uid);
            v.put("id", id);
            v.put("version", meta == null ? 0 : meta.optInt("version", 0));
            v.put("meta", meta == null ? "{}" : meta.toString());
            v.put("code", code);
            v.put("fetched", System.currentTimeMillis() / 1000);
            db().insertWithOnConflict("skill_cache", null, v, SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Throwable t) {
            android.util.Log.e("AgentSkills", "cachePut 失败: " + t);
        }
    }

    /* ---------------- 工具 ---------------- */

    private JSONObject userMetaOrCopy(String uid, String name) {
        JSONObject m = metaRow(DEVICE, name);
        if (m != null) return m;
        JSONObject b = metaRow(BASE, name);
        return b == null ? null : parse(b.toString());
    }

    private String upsert(String owner, String name, JSONObject meta, String code) {
        try {
            android.content.ContentValues v = new android.content.ContentValues();
            v.put("name", name);
            v.put("owner", owner);
            v.put("meta", meta == null ? "{}" : meta.toString());
            v.put("code", code);
            v.put("updated", System.currentTimeMillis() / 1000);
            long rc = db().insertWithOnConflict("skills", null, v,
                    SQLiteDatabase.CONFLICT_REPLACE);
            return rc < 0 ? "ERR db insert" : "ok";
        } catch (Throwable t) {
            return "ERR db: " + t;
        }
    }

    private JSONObject metaRow(String owner, String name) {
        Cursor c = db().rawQuery(
                "SELECT meta FROM skills WHERE name=? AND owner=?", new String[]{name, owner});
        try {
            if (c.moveToNext()) return parse(c.getString(0));
        } finally {
            c.close();
        }
        return null;
    }

    private String codeRow(String owner, String name) {
        Cursor c = db().rawQuery(
                "SELECT code FROM skills WHERE name=? AND owner=?", new String[]{name, owner});
        try {
            if (c.moveToNext()) return c.isNull(0) ? null : c.getString(0);
        } finally {
            c.close();
        }
        return null;
    }

    private String assetText(String path) {
        java.io.InputStream in = null;
        try {
            in = mCtx.getAssets().open(path);
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static String readFile(File f) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int n = 0;
            while (n < b.length) {
                int r = in.read(b, n, b.length - n);
                if (r <= 0) break;
                n += r;
            }
            in.close();
            return new String(b, 0, n, "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONObject parse(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            return new JSONObject(s);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean okUid(String uid) {
        return uid != null && !uid.isEmpty() && !BASE.equals(uid) && uid.length() <= 64;
    }

    private static String safe(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            sb.append((Character.isLetterOrDigit(ch) || ch == '_' || ch == '-' || ch == '.')
                    ? ch : '_');
        }
        return sb.toString();
    }
}

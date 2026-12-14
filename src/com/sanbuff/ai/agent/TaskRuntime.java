package com.sanbuff.ai.agent;


import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 任务运行时（浏览器后端）。术语：
 *   run  —— 一次目标执行（mode=explore|plan）
 *   task —— 单步任务：**一个交互动作** + 若干 skill（观察/dump）
 *   plan —— 一个或多个 task 的有序序列（参数化模板）
 *
 * 两种模式的失败语义不同：
 *   · explore：长周期探索，允许大量无效/失败动作（只记录，不中止）；
 *     结束时用 LLM 从执行记录里**蒸馏**出必要的 task 序列，落成 plan；
 *   · plan：严格模式，单个 task 重试耗尽 ⇒ run failed；PreCheck 不过 ⇒ aborted(out-of-order)。
 *
 * 每个 task 的执行链：Trace → Guard(取消/预算/角色白名单) → [Retry: PreCheck → skills → action → Verify] → Commit。
 */
public final class TaskRuntime {
    private static final String TAG = "TaskRt";
    public static final int ATTEMPTS = 3;
    /** 自测/自愈的固定轮数（写死，不给用户调）。 */
    public static final int TEST_ROUNDS = 2;
    public static final int HEAL_ROUNDS = 2;

    private static volatile boolean gCancel = false;
    private static final java.util.concurrent.atomic.AtomicBoolean gRunning =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 交互动作（一个 task 只能有一个）：会产生副作用/改变站点状态。 */
    public static final java.util.HashSet<String> BROWSER_INTERACTIVE =
            new java.util.HashSet<String>();

    static {
        String[] a = {"click", "clicktext", "type", "scroll", "scrollinto", "goto", "navigate",
                "back", "press", "swipe", "js",
                "vopen", "suicide"};   /* 宿主命令也是“有副作用的动作” */
        for (String s : a) BROWSER_INTERACTIVE.add(s);
    }

    /** 观察类命令（无副作用）：模型误放进 action 时直接执行并记 ok，不再报“非交互动作”。 */
    public static final java.util.HashSet<String> OBSERVE = new java.util.HashSet<String>();

    static {
        String[] a = {"dump", "probe", "fp", "text", "page", "targets", "obs",
                "netlog", "netreq", "netjson", "cap", "capq", "capget",
                "vprobe", "vfp", "vshot", "vshotpx", "skills", "skillget",
                "skillmeta", "routes", "tasklist", "taskget", "taskevents"};
        for (String x : a) OBSERVE.add(x);
    }

    private TaskRuntime() {
    }

    public static void cancel() {
        gCancel = true;
    }

    public static boolean busy() {
        return gRunning.get();
    }

    private static TaskStore db() {
        return AgentRuntime.requireTaskStore();
    }

    /* ==================== runs ==================== */

    public static String newRunId() {
        return new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(new Date());
    }

    public static boolean createRun(String id, String goal, String role, int maxTasks, long budgetMs,
                             String mode, String plan, String args) {
        return createRun(id, goal, role, maxTasks, budgetMs, mode, plan, args, "");
    }

    public static boolean createRun(String id, String goal, String role, int maxTasks, long budgetMs,
                             String mode, String plan, String args, String backend) {
        TaskStore db = db();
        if (db == null) return false;
        TaskValues v = new TaskValues();
        long now = System.currentTimeMillis() / 1000;
        v.put("id", id);
        v.put("goal", goal == null ? "" : goal);
        v.put("role", role == null ? "" : role);
        v.put("mode", mode == null ? "explore" : mode);
        v.put("plan", plan == null ? "" : plan);
        v.put("args", args == null ? "" : args);
        v.put("backend", backend == null ? "" : backend);
        v.put("status", "running");
        v.put("budget_ms", budgetMs);
        v.put("max_tasks", maxTasks);
        v.put("tasks_done", 0);
        v.put("summary", "");
        v.put("created", now);
        v.put("updated", now);
        boolean ok = db.insertOrReplace("runs", v);
        if (ok) pruneOldRuns(db, 20);   /* 只留最近 20 个 run，避免库无限膨胀 */
        return ok;
    }

    /** 保留最近 max 个 run，其余（含 tasks/events）删除。 */
    public static void pruneOldRuns(TaskStore db, int max) {
        TaskRows c = db.query("runs", new String[]{"id"}, null, null, null, null, "created DESC");
        java.util.ArrayList<String> old = new java.util.ArrayList<>();
        try {
            int i = 0;
            while (c.moveToNext()) { if (i++ >= max) old.add(c.getString(0)); }
        } finally { c.close(); }
        for (String id : old) {
            db.delete("tasks", "run_id=?", new String[]{id});
            db.delete("events", "run_id=?", new String[]{id});
            db.delete("runs", "id=?", new String[]{id});
        }
        if (!old.isEmpty()) AgentLog.i("TaskRuntime", "pruneOldRuns: 删除 " + old.size() + " 个旧 run");
    }

    /** 库用量：runs/tasks/events 行数 + 文件大小。 */
    public static String dbStat() {
        TaskStore db = db();
        if (db == null) return "ERR no db";
        long runs = 0, tasks = 0, events = 0;
        TaskRows c = db.rawQuery(
                "SELECT (SELECT COUNT(*) FROM runs),(SELECT COUNT(*) FROM tasks),(SELECT COUNT(*) FROM events)", null);
        try {
            if (c.moveToNext()) { runs = c.getLong(0); tasks = c.getLong(1); events = c.getLong(2); }
        } finally { c.close(); }
        long bytes = db.sizeBytes();
        return "#db runs=" + runs + " tasks=" + tasks + " events=" + events
                + " size=" + (bytes / 1024) + "KB";
    }

    public static JSONObject loadRun(String id) {
        TaskStore db = db();
        if (db == null || id == null) return null;
        TaskRows c = db.query("runs", null, "id=?", new String[]{id}, null, null, null);
        try {
            if (!c.moveToFirst()) return null;
            JSONObject o = new JSONObject();
            for (int i = 0; i < c.getColumnCount(); i++) {
                String n = c.getColumnName(i);
                if (c.isNull(i)) continue;
                o.put(n, c.getString(i));
            }
            return o;
        } catch (Throwable t) {
            return null;
        } finally {
            c.close();
        }
    }

    public static void updateRun(String id, String status, String summary, String error) {
        TaskStore db = db();
        if (db == null) return;
        TaskValues v = new TaskValues();
        if (status != null) v.put("status", status);
        if (summary != null) v.put("summary", summary);
        if (error != null) v.put("error", error);
        v.put("updated", System.currentTimeMillis() / 1000);
        db.update("runs", v, "id=?", new String[]{id});
    }

    public static void bumpTasksDone(String id, int done) {
        TaskStore db = db();
        if (db == null) return;
        TaskValues v = new TaskValues();
        v.put("tasks_done", done);
        v.put("updated", System.currentTimeMillis() / 1000);
        db.update("runs", v, "id=?", new String[]{id});
    }

    public static String lastUnfinished() {
        TaskStore db = db();
        if (db == null) return null;
        TaskRows c = db.query("runs", new String[]{"id"},
                "status IN ('running','timeout','cancelled','paused')", null, null, null,
                "created DESC LIMIT 1");
        try {
            return c.moveToFirst() ? c.getString(0) : null;
        } finally {
            c.close();
        }
    }

    public static String list(int limit) {
        TaskStore db = db();
        JSONArray out = new JSONArray();
        if (db == null) return out.toString();
        TaskRows c = db.query("runs", null, null, null, null, null,
                "created DESC LIMIT " + Math.max(1, limit));
        try {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("id", c.getString(c.getColumnIndexOrThrow("id")));
                o.put("status", c.getString(c.getColumnIndexOrThrow("status")));
                o.put("mode", c.getString(c.getColumnIndexOrThrow("mode")));
                o.put("goal", AgentLlm.trim(c.getString(c.getColumnIndexOrThrow("goal")), 80));
                o.put("tasks", c.getInt(c.getColumnIndexOrThrow("tasks_done")));
                o.put("summary", AgentLlm.trim(c.getString(c.getColumnIndexOrThrow("summary")), 80));
                o.put("updatedAt", c.getLong(c.getColumnIndexOrThrow("updated")));
                out.put(o);
            }
        } catch (Throwable ignored) {
        } finally {
            c.close();
        }
        return out.toString();
    }

    public static String get(String id) {
        JSONObject r = loadRun(id);
        if (r == null) return "ERR no run: " + id;
        TaskStore db = db();
        if (db != null) {
            TaskRows c = db.query("tasks", new String[]{"idx", "action", "skills_json",
                            "skills_after_json", "skills_result_json", "skills_after_result_json",
                            "status", "attempts", "result"},
                    "run_id=?", new String[]{id}, null, null, "idx ASC");
            JSONArray tasks = new JSONArray();
            try {
                while (c.moveToNext()) {
                    JSONObject t = new JSONObject();
                    t.put("idx", c.getInt(0));
                    t.put("action", c.getString(1));
                    t.put("skills", c.getString(2));
                    t.put("skills_after", c.getString(3));
                    t.put("skills_result", c.getString(4));
                    t.put("skills_after_result", c.getString(5));
                    t.put("status", c.getString(6));
                    t.put("attempts", c.getInt(7));
                    t.put("result", AgentLlm.trim(c.getString(8), 200));
                    tasks.put(t);
                }
            } catch (Throwable ignored) {
            } finally {
                c.close();
            }
            try {
                r.put("tasks", tasks);
            } catch (Throwable ignored) {
            }
        }
        return r.toString();
    }

    public static String eventsOf(String id, int limit) {
        TaskStore db = db();
        JSONArray out = new JSONArray();
        if (db == null) return out.toString();
        TaskRows c = db.query("events", new String[]{"task_idx", "ts", "type", "payload"},
                "run_id=?", new String[]{id}, null, null, "ts ASC LIMIT " + Math.max(1, limit));
        try {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("task", c.getInt(0));
                o.put("ts", c.getLong(1));
                o.put("type", c.getString(2));
                o.put("payload", c.getString(3));
                out.put(o);
            }
        } catch (Throwable ignored) {
        } finally {
            c.close();
        }
        return out.toString();
    }

    public static String del(String id) {
        TaskStore db = db();
        if (db == null) return "ERR no db";
        db.delete("tasks", "run_id=?", new String[]{id});
        db.delete("events", "run_id=?", new String[]{id});
        int n = db.delete("runs", "id=?", new String[]{id});
        return n > 0 ? "ok" : "ERR no run: " + id;
    }

    /* ==================== task 行 ==================== */

    private static long taskBegin(String runId, int idx, String action, String skillsJson,
                                  String skillsAfterJson) {
        TaskStore db = db();
        if (db == null) return -1;
        TaskValues v = new TaskValues();
        v.put("run_id", runId);
        v.put("idx", idx);
        v.put("action", action);
        v.put("skills_json", skillsJson == null ? "[]" : skillsJson);
        v.put("skills_after_json", skillsAfterJson == null ? "[]" : skillsAfterJson);
        v.put("status", "running");
        v.put("attempts", 0);
        v.put("started", System.currentTimeMillis() / 1000);
        return db.insert("tasks", v);
    }

    /** 观测结果入库上限 256KB，避免单条把 DB 撑爆（全文仍可用 obs 分页读到该上限）。 */
    private static String capText(String s) {
        if (s == null) return "";
        return s.length() <= 256 * 1024 ? s : s.substring(0, 256 * 1024) + "…";
    }

    private static String capJson(String s) {
        if (s == null) return "[]";
        return capText(s);
    }

    private static void taskEnd(long rowId, String status, int attempts, String result,
                                String skillsResult, String skillsAfterResult,
                                JSONObject fpBefore, JSONObject fpAfter,
                                String verifySpec) {
        TaskStore db = db();
        if (db == null || rowId < 0) return;
        TaskValues v = new TaskValues();
        v.put("status", status);
        v.put("attempts", attempts);
        v.put("result", capText(result));
        v.put("skills_result_json", capJson(skillsResult));
        v.put("skills_after_result_json", capJson(skillsAfterResult));
        v.put("verify_json", verifySpec == null ? "" : verifySpec);
        v.put("fp_before", fpBefore == null ? "" : fpBefore.toString());
        v.put("fp_after", fpAfter == null ? "" : fpAfter.toString());
        v.put("ended", System.currentTimeMillis() / 1000);
        db.update("tasks", v, "id=?", new String[]{String.valueOf(rowId)});
    }

    private static int nextIdx(String runId) {
        TaskStore db = db();
        if (db == null) return 1;
        TaskRows c = db.rawQuery("SELECT IFNULL(MAX(idx),0)+1 FROM tasks WHERE run_id=?",
                new String[]{runId});
        try {
            return c.moveToFirst() ? c.getInt(0) : 1;
        } finally {
            c.close();
        }
    }

    /** 执行进度回调（UI 用）：type/payload 与 events 表一致。 */
    public interface Progress { void onEvent(String type, String text); }
    private static volatile Progress gProgress;
    public static void setProgress(Progress p) { gProgress = p; }

    /* ---- 观察结果分页读取（历史里是截断的；需要全文时模型用 obs 取） ---- */

    /** obs list：最近一次 run 的 task 列表 + 观测/动作结果长度。 */
    public static String obsList() {
        TaskStore db = db();
        if (db == null) return "ERR no db";
        TaskRows r = db.query("runs", new String[]{"id", "goal", "status"},
                null, null, null, null, "updated DESC");
        String runId = null, goal = "", status = "";
        try { if (r.moveToNext()) { runId = r.getString(0); goal = r.getString(1); status = r.getString(2); } }
        finally { r.close(); }
        if (runId == null) return "ERR 还没有任务记录";
        StringBuilder sb = new StringBuilder("#run ").append(runId).append(" [").append(status)
                .append("] goal=").append(goal).append('\n');
        TaskRows c = db.query("tasks", new String[]{"idx", "action", "status", "skills_result_json", "result"},
                "run_id=?", new String[]{runId}, null, null, "idx ASC");
        try {
            while (c.moveToNext()) {
                String sk = c.getString(3), rs = c.getString(4);
                sb.append(c.getInt(0)).append(". ").append(trim(c.getString(1), 80))
                  .append(" [").append(c.getString(2)).append("] obs=").append(sk == null ? 0 : sk.length())
                  .append("B res=").append(rs == null ? 0 : rs.length()).append("B\n");
            }
        } finally { c.close(); }
        sb.append("查看全文：obs get <idx> [obs|res] [offset] [len]");
        return sb.toString();
    }

    /** obs get <idx> [obs|res] [offset] [len]：读取某条 task 的完整观测/结果切片。 */
    public static String obsGet(String args) {
        TaskStore db = db();
        if (db == null) return "ERR no db";
        String[] t = args == null ? new String[0] : args.trim().split("\\s+");
        if (t.length < 1 || !t[0].matches("\\d+")) return "ERR 用法: obs get <idx> [obs|res] [offset] [len]";
        int idx = Integer.parseInt(t[0]);
        String kind = t.length > 1 ? t[1] : "obs";
        int off = t.length > 2 ? safeInt(t[2], 0) : 0;
        int len = t.length > 3 ? safeInt(t[3], 4000) : 4000;
        if (len <= 0 || len > 16000) len = 16000;
        TaskRows r = db.query("runs", new String[]{"id"}, null, null, null, null, "updated DESC");
        String runId = null;
        try { if (r.moveToNext()) runId = r.getString(0); } finally { r.close(); }
        if (runId == null) return "ERR 还没有任务记录";
        TaskRows c = db.query("tasks", new String[]{"skills_result_json", "result"},
                "run_id=? AND idx=?", new String[]{runId, String.valueOf(idx)}, null, null, null);
        String body = null;
        try { if (c.moveToNext()) body = "res".equals(kind) ? c.getString(1) : c.getString(0); }
        finally { c.close(); }
        if (body == null) return "ERR 没有 idx=" + idx + " 的记录";
        if (off >= body.length()) return "ERR offset 超出（总长 " + body.length() + "）";
        int end = Math.min(body.length(), off + len);
        return "len=" + body.length() + " [" + off + "," + end + ")\n" + body.substring(off, end);
    }

    private static int safeInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return def; }
    }

    private static String trim(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    private static void event(String runId, int idx, String type, String payload) {
        Progress pg = gProgress;
        if (pg != null) {
            try { pg.onEvent(type, payload == null ? "" : payload); } catch (Throwable ignored) { }
        }
        TaskStore db = db();
        if (db == null) return;
        TaskValues v = new TaskValues();
        v.put("run_id", runId);
        v.put("task_idx", idx);
        v.put("ts", System.currentTimeMillis() / 1000);
        v.put("type", type);
        v.put("payload", payload == null ? "" : AgentLlm.trim(payload, 500));
        db.insert("events", v);
    }

    /** 执行历史（喂给模型）：idx. [skills] action -> result(status)。 */
    public static String historyOf(String runId) {
        TaskStore db = db();
        if (db == null) return "";
        TaskRows c = db.query("tasks", new String[]{"idx", "action", "skills_json", "result", "status",
                        "skills_result_json", "skills_after_result_json"},
                "run_id=?", new String[]{runId}, null, null, "idx ASC");
        StringBuilder sb = new StringBuilder();
        try {
            while (c.moveToNext()) {
                String sk = c.getString(2);
                sb.append(c.getInt(0)).append(". ");
                if (sk != null && !sk.equals("[]")) sb.append("skills=").append(sk).append(' ');
                /* 观察结果必须回喂给模型（否则它永远"看不到" netlog/netreq/dump 的输出） */
                String sres = c.getString(5);
                if (sres != null && sres.length() > 2 && !sres.equals("[]"))
                    sb.append("观测=").append(AgentLlm.trim(sres, 600)).append(' ');
                sb.append(c.getString(1)).append(" -> ")
                        .append(AgentLlm.trim(c.getString(3), 400))
                        .append(" [").append(c.getString(4)).append("]\n");
            }
        } finally {
            c.close();
        }
        return sb.toString();
    }

    /* ==================== 页面指纹 ==================== */

    public static boolean sameState(JSONObject a, JSONObject b) {
        if (a == null || b == null) return false;
        if (a.optString("h").equals(b.optString("h"))) return true;
        if (!a.optString("url").equals(b.optString("url"))) return false;
        int na = a.optInt("n"), nb = b.optInt("n");
        int tol = Math.max(2, na / 5);
        return Math.abs(na - nb) <= tol;
    }

    /* ==================== 校验 ==================== */

    /** 重试前：用**上一个成功 task** 的 fp_after 复核页面，偏离即乱序。 */
    private static String preCheck(TaskBackend be, String runId, int idx) {
        TaskStore db = db();
        if (db == null) return "ok";
        TaskRows c = db.query("tasks", new String[]{"fp_after"},
                "run_id=? AND idx<? AND status='ok'", new String[]{runId, String.valueOf(idx)},
                null, null, "idx DESC LIMIT 1");
        String fpAfter = null;
        try {
            if (c.moveToFirst()) fpAfter = c.getString(0);
        } finally {
            c.close();
        }
        if (fpAfter == null || fpAfter.isEmpty()) return "ok";
        JSONObject prev;
        try {
            prev = new JSONObject(fpAfter);
        } catch (Throwable t) {
            return "ok";
        }
        JSONObject cur = be.fp();
        if (cur == null) return "fp null";
        if (sameState(prev, cur)) return "ok";
        return "页面已偏离上一 task 状态（prev h=" + prev.optString("h") + " n=" + prev.optInt("n")
                + " / cur h=" + cur.optString("h") + " n=" + cur.optInt("n") + "）";
    }

    private static boolean verifyStep(TaskBackend be, String result, String spec, JSONObject fpBefore) {
        if (spec == null || spec.isEmpty()) return verifyResult(result);
        String s = spec.trim();
        if (s.startsWith("changed")) {
            long end = System.currentTimeMillis() + 2500;
            while (System.currentTimeMillis() < end) {
                JSONObject a = be.fp();
                if (fpBefore != null && a != null
                        && !fpBefore.optString("h").equals(a.optString("h"))) return true;
                try { Thread.sleep(150); } catch (InterruptedException e) { break; }
            }
            return false;
        }
        if (s.startsWith("url:")) {
            long end = System.currentTimeMillis() + 2500;
            while (System.currentTimeMillis() < end) {
                JSONObject a = be.fp();
                if (a != null && a.optString("url").contains(s.substring(4))) return true;
                try { Thread.sleep(150); } catch (InterruptedException e) { break; }
            }
            return false;
        }
        JSONObject after = be.fp();
        if (s.startsWith("same")) return sameState(fpBefore, after);
        if (s.startsWith("contains:")) return be.containsText(s.substring(9));
        if (s.startsWith("selector:")) return be.selectorExists(s.substring(9));
        if (s.startsWith("equals:")) return after != null
                && after.optString("h").equals(s.substring(7).trim());
        return false;
    }

    private static boolean verifyResult(String r) {
        if (r == null || r.isEmpty()) return false;
        String v = r;
        if (v.length() >= 2 && v.charAt(0) == '"' && v.charAt(v.length() - 1) == '"')
            v = v.substring(1, v.length() - 1);
        if (v.startsWith("ERR")) return false;
        if ("false".equals(v) || "null".equals(v)) return false;
        if (v.startsWith("timeout:")) return false;
        return true;
    }

    /* ==================== 单 task 执行 ==================== */

    public static final class TaskResult {
        String status;      /* ok / failed / aborted */
        String result;
        int attempts;
        String error;
        String skillsAfterResult;
    }

    private static boolean allowedAction(JSONArray allowed, String cmd) {
        String head = cmd.trim().split(" ")[0];
        for (int i = 0; i < allowed.length(); i++)
            if (head.equals(allowed.optString(i))) return true;
        return false;
    }

    /** 一个 task：skills（观察，可多个）→ 唯一 action → verify。 */
    public static TaskResult runTaskUnit(TaskBackend be, String runId, String rawAction, JSONArray skills,
                                  JSONArray skillsAfter, String verifySpec, JSONArray allowed) {
        TaskResult out = new TaskResult();
        out.result = "";
        String action = rawAction == null ? "" : rawAction.trim();
        String head = action.isEmpty() ? "" : action.split(" ")[0];
        if (skills == null) skills = new JSONArray();
        if (skillsAfter == null) skillsAfter = new JSONArray();
        if (verifySpec == null) verifySpec = "";
        if (verifySpec.isEmpty() && action.startsWith("skill ")) {
            String nm = action.substring(6).trim();
            int sp = nm.indexOf(' ');
            if (sp > 0) nm = nm.substring(0, sp);
            verifySpec = AgentSkillStore.verifyOf(nm);
        }

        int idx = nextIdx(runId);
        long row = taskBegin(runId, idx, action, skills.toString(), skillsAfter.toString());
        event(runId, idx, "task", "skills=" + skills + " action=" + action
                + (verifySpec.isEmpty() ? "" : " |verify=" + verifySpec));
        if (!be.interactive(head)) {
            if (OBSERVE.contains(head)) {
                /* 观察类命令误放进 action：按观察执行，不判失败（模型意图明确，少浪费一轮）。 */
                String r = "";
                try { r = be.exec(action); } catch (Throwable t) { r = "ERR " + t; }
                out.status = r != null && !r.startsWith("ERR") ? "ok" : "failed";
                out.result = r == null ? "ERR null" : r;
                if ("failed".equals(out.status)) out.error = out.result;
                taskEnd(row, out.status, 0, out.result, "[]", "[]", null, null, verifySpec);
                event(runId, idx, "observe", "action 里是观察命令，已直接执行：" + head);
                return out;
            }
            out.status = "failed";
            out.error = "非交互动作（观察类命令请放进 skills）：" + head;
            out.result = "ERR " + out.error;
            taskEnd(row, out.status, 0, out.result, "[]", "[]", null, null, verifySpec);
            event(runId, idx, "guard", out.error);
            return out;
        }

        if (allowed != null && !allowedAction(allowed, action)) {
            out.status = "failed";
            out.result = "ERR 角色不允许该动作";
            out.error = out.result;
            taskEnd(row, out.status, 0, out.result, "[]", "[]", null, null, verifySpec);
            event(runId, idx, "guard", out.result);
            return out;
        }

        JSONObject fpBefore = be.fp();
        JSONObject fpAfter = null;
        JSONArray skillsRes = new JSONArray();
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            out.attempts = attempt;
            if (attempt > 1) {
                String pc = preCheck(be, runId, idx);
                if (!"ok".equals(pc)) {
                    out.status = "aborted";
                    out.error = "out-of-order: " + pc;
                    event(runId, idx, "abort", out.error);
                    break;
                }
                event(runId, idx, "retry", "attempt=" + attempt);
            }

            /* 1) 观察 skills（顺序执行，任一失败算本 task 失败） */
            skillsRes = new JSONArray();
            boolean skillsOk = true;
            for (int i = 0; i < skills.length(); i++) {
                String sk = skills.optString(i, "");
                if (sk.isEmpty()) continue;
                String sr = be.exec(sk);
                if (sr == null) sr = "ERR null";
                skillsRes.put(sr);
                if (!verifyResult(sr)) {
                    skillsOk = false;
                    break;
                }
            }
            if (skillsRes.length() > 0)
                event(runId, idx, "observe", AgentLlm.trim(skillsRes.toString(), 800));
            if (!skillsOk) {
                out.status = "failed";
                out.result = AgentLlm.trim("ERR skills failed: " + skillsRes, 400);
                event(runId, idx, "skills", "attempt=" + attempt + " " + skillsRes);
                taskEnd(row, out.status, attempt, out.result, skillsRes.toString(), "[]",
                        fpBefore, null, verifySpec);
                continue;
            }

            /* 2) 唯一交互动作 */
            String r = be.exec(action);
            out.result = r == null ? "ERR null" : r;
            fpAfter = be.settle(350, 3500);

            /* 3) action 之后的观察（skills_after） */
            JSONArray afterRes = new JSONArray();
            for (int i = 0; i < skillsAfter.length(); i++) {
                String sk = skillsAfter.optString(i, "");
                if (sk.isEmpty()) continue;
                String sr = be.exec(sk);
                afterRes.put(sr == null ? "ERR null" : sr);
            }
            out.skillsAfterResult = afterRes.toString();

            /* 4) 后置校验 */
            if (verifyStep(be, out.result, verifySpec, fpBefore)) {
                out.status = "ok";
                break;
            }
            out.status = "failed";
            event(runId, idx, "verify", "attempt=" + attempt + " spec=" + verifySpec
                    + " result=" + out.result
                    + " fp_before=" + (fpBefore == null ? "?" : fpBefore.optString("h"))
                    + " fp_after=" + (fpAfter == null ? "?" : fpAfter.optString("h")));
        }

        taskEnd(row, out.status, out.attempts, out.result, skillsRes.toString(),
                out.skillsAfterResult, fpBefore, fpAfter, verifySpec);
        if ("ok".equals(out.status)) event(runId, idx, "commit", out.result);
        return out;
    }

    /** 手工执行一个 task（调试/回归）：挂在固定 run "manual" 下。
     *  用法：action [|skills=["text .x","page_info"]] [|verify=changed] */
    public static String runSingleTask(TaskBackend be, String raw) {
        String runId = "manual";
        if (loadRun(runId) == null)
            createRun(runId, "(manual tasks)", "", 999, 0, "explore", "", "", be.id());
        String verify = "";
        JSONArray skills = new JSONArray();
        JSONArray skillsAfter = new JSONArray();
        String a = raw == null ? "" : raw.trim();
        int ap = a.indexOf("|after=");
        if (ap > 0) {
            String aj = a.substring(ap + 7).trim();
            a = a.substring(0, ap).trim();
            try {
                skillsAfter = new JSONArray(aj);
            } catch (Throwable ignored) {
            }
        }
        int vp = a.indexOf("|verify=");
        if (vp > 0) {
            verify = a.substring(vp + 8).trim();
            a = a.substring(0, vp).trim();
        }
        int sp = a.indexOf("|skills=");
        if (sp > 0) {
            String sj = a.substring(sp + 8).trim();
            a = a.substring(0, sp).trim();
            try {
                skills = new JSONArray(sj);
            } catch (Throwable ignored) {
            }
        }
        TaskResult tr = runTaskUnit(be, runId, a, skills, skillsAfter, verify, null);
        try {
            JSONObject o = new JSONObject();
            o.put("status", tr.status);
            o.put("attempts", tr.attempts);
            o.put("result", tr.result == null ? "" : tr.result);
            if (tr.error != null && !tr.error.isEmpty()) o.put("error", tr.error);
            return o.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    /* ==================== 角色 ==================== */

    public static String systemForRole(String role) {
        if (role == null || role.isEmpty()) return AgentPrompt.explore();
        JSONObject o = AgentKb.load("roles", role);
        if (o == null) return AgentPrompt.explore();
        String p = o.optString("systemPrompt", "");
        return p.isEmpty() ? AgentPrompt.explore() : p + "\n\n" + AgentPrompt.explore();
    }

    /** 可用虚拟应用（名字/别名=包名），让模型能把“打开抖音”映射到 vopen <包名>。 */
    public static String appIndex() {
        try {
            return AgentRuntime.requireHost().appIndex();
        } catch (Throwable t) {
            return "";
        }
    }

    public static JSONArray allowedCommands(String role) {
        if (role == null || role.isEmpty()) return null;
        JSONObject o = AgentKb.load("roles", role);
        return o == null ? null : o.optJSONArray("commands");
    }

    /* ==================== explore（宽松） ==================== */

    public static String run(TaskBackend be, String goal, String role, int maxTasks, long budgetMs,
                      String resumeId, String planName, String saveName, boolean allowAuto) {
        if (!gRunning.compareAndSet(false, true))
            return "ERR 已有任务在跑（先 taskcancel 或等它结束）";
        try {
            if (planName != null && !planName.isEmpty())
                return planRunHealing(be, planName, goal == null ? "" : goal, HEAL_ROUNDS);
            if ((resumeId == null || resumeId.isEmpty()) && allowAuto) {
                String autoRaw = autoPlan(be, goal);
                if (autoRaw != null) {
                    int sep = autoRaw.indexOf('\u0001');
                    String auto = sep >= 0 ? autoRaw.substring(0, sep) : autoRaw;
                    String autoArgs = sep >= 0 ? autoRaw.substring(sep + 1) : "";
                    event(auto, 0, "auto", "自动复用计划 args=" + autoArgs);
                    String r = planRunHealing(be, auto, autoArgs, HEAL_ROUNDS);
                    try {
                        JSONObject o = new JSONObject(r);
                        o.put("auto_plan", auto);
                        return o.toString();
                    } catch (Throwable ignored) {
                    }
                    return r;
                }
            }
            String out = runExplore(be, goal, role, maxTasks, budgetMs, resumeId);
            if (saveName != null && !saveName.isEmpty()) {
                try {
                    JSONObject o = new JSONObject(out);
                    if ("done".equals(o.optString("status"))) {
                        String r = planSaveGeneralized(be, saveName, o.optString("run", ""));
                        o.put("plan", r.startsWith("{") ? saveName : r);
                        out = o.toString();
                    }
                } catch (Throwable ignored) {
                }
            }
            return out;
        } finally {
            gRunning.set(false);
        }
    }

    private static String runExplore(TaskBackend be, String goal, String role, int maxTasks,
                                     long budgetMs, String resumeId) {
        String runId;
        if (resumeId != null && !resumeId.isEmpty()) {
            if (loadRun(resumeId) == null) return "ERR no run: " + resumeId;
            runId = resumeId;
        } else {
            runId = newRunId();
            if (!createRun(runId, goal, role, maxTasks, budgetMs, "explore", "", "", be.id()))
                return "ERR 建 run 失败";
        }
        gCancel = false;
        JSONObject run = loadRun(runId);
        if (run == null) return "ERR 读 run 失败";
        if (goal == null || goal.isEmpty()) goal = run.optString("goal", "");
        if (role == null) role = run.optString("role", "");

        String sys = systemForRole(role);
        JSONArray allowed = allowedCommands(role);
        long deadline = System.currentTimeMillis() + Math.max(10000L, budgetMs);
        int done = run.optInt("tasks_done", 0);
        String summary = run.optString("summary", "");
        String status = "running";
        String error = "";

        while (done < maxTasks) {
            if (gCancel) { status = "cancelled"; break; }
            if (System.currentTimeMillis() > deadline) { status = "timeout"; break; }

            String state = be.probe();
            if (state == null) { status = "error"; error = "probe null"; break; }

            String hist = historyOf(runId);
            String skillIdx = AgentSkillStore.indexText(be.platform());
            String user = "任务: " + goal + "\n\n后端: " + be.hint() + appIndex()
                    + (skillIdx.isEmpty() ? "" : "\n\n可用技能（platform=" + be.platform()
                    + "，用 `skill <名> <参数>` 调用）:\n" + skillIdx)
                    + "\n\n页面状态:\n" + state
                    + "\n\n已执行:\n" + (hist.isEmpty() ? "(无)" : hist)
                    + "\n\n请输出 JSON。";
            event(runId, 0, "llm_wait", "等待模型响应…");
            String content = AgentLlm.complete(sys, user);
            JSONObject o = content == null ? null : AgentLlm.parseJsonObject(content);
            if (o == null) {
                String c2 = AgentLlm.complete(sys, user
                        + "\n\n上一次输出不是合法 JSON（内容：" + AgentLlm.trim(content, 200)
                        + "）。请只输出一个 JSON 对象。");
                o = c2 == null ? null : AgentLlm.parseJsonObject(c2);
            }
            if (o == null) { status = "error"; error = "llm 非 JSON"; break; }
            event(runId, 0, "llm", content);

            summary = o.optString("summary", summary);
            if (summary != null && !summary.isEmpty()) event(runId, 0, "summary", summary);
            if (o.optBoolean("abort", false)) {
                /* 模型评估不可完成：中止探索并记录理由，不做沉淀 */
                status = "aborted";
                error = "任务不可完成：" + (summary == null || summary.isEmpty() ? "(无理由)" : summary);
                event(runId, 0, "abort", error);
                break;
            }
            if (o.optBoolean("done", false)) { status = "done"; break; }

            JSONArray tasks = o.optJSONArray("tasks");
            if (tasks == null || tasks.length() == 0) { status = "done"; break; }

            for (int i = 0; i < tasks.length(); i++) {
                if (done >= maxTasks) break;
                JSONObject t = tasks.optJSONObject(i);
                if (t == null) continue;
                String act = t.optString("action", "");
                TaskResult tr = runTaskUnit(be, runId, act, t.optJSONArray("skills"),
                        t.optJSONArray("skills_after"), t.optString("verify", ""), allowed);
                /* vopen 成功后把后续任务切到该虚拟目标（同一条指令可以接着操作 app）。 */
                TaskBackend nb = be.handoffAfter(act, tr == null ? null : tr.result);
                if (nb != null) {
                    event(runId, nextIdx(runId), "handoff", "后端切换 → " + nb.platform() + " " + nb.id());
                    be = nb;
                }
                done++;
            }
            bumpTasksDone(runId, done);
            updateRun(runId, null, summary, null);
            be.settle(350, 3000);
        }

        if ("running".equals(status)) status = "paused";   /* 达到 task 上限，可 taskresume */
        updateRun(runId, status, summary, error);
        String out = resultJson(runId, status, summary, error);
        try {
            String hint = planMatchFor(be);
            if (hint != null) {
                JSONObject o = new JSONObject(out);
                o.put("plan_hint", hint);
                event(runId, 0, "hint", "可复用计划: " + hint);
                out = o.toString();
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static String resultJson(String runId, String status, String summary, String error) {
        try {
            JSONObject out = new JSONObject();
            out.put("run", runId);
            out.put("status", status);
            out.put("summary", summary == null ? "" : summary);
            if (error != null && !error.isEmpty()) out.put("error", error);
            JSONObject r = loadRun(runId);
            if (r != null) {
                out.put("mode", r.optString("mode", "explore"));
                String pn = r.optString("plan", "");
                if (!pn.isEmpty()) out.put("plan", pn);
                String pa = r.optString("args", "");
                if (!pa.isEmpty()) out.put("args", pa);
            }
            TaskStore db = db();
            if (db != null) {
                TaskRows c = db.query("tasks", new String[]{"action", "result", "status"},
                        "run_id=?", new String[]{runId}, null, null, "idx ASC");
                JSONArray actions = new JSONArray();
                JSONArray results = new JSONArray();
                JSONArray statuses = new JSONArray();
                int n = 0;
                try {
                    while (c.moveToNext()) {
                        actions.put(c.getString(0));
                        results.put(c.getString(1));
                        statuses.put(c.getString(2));
                        n++;
                    }
                } finally {
                    c.close();
                }
                out.put("tasks", n);
                out.put("actions", actions);
                out.put("results", results);
                out.put("taskStatus", statuses);
            }
            return out.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    /* ==================== plans（tasks 数组） ==================== */

    private static boolean gPlanSeeded = false;

    private static synchronized void seedPlans() {
        if (gPlanSeeded) return;
        AgentEnv env = AgentRuntime.env();
        if (env == null) return;
        gPlanSeeded = true;
        try {
            String[] fs = env.listAssets("plans");
            if (fs == null) return;
            for (String f : fs) {
                if (!f.endsWith(".json")) continue;
                String name = f.substring(0, f.length() - 5);
                if (planGet(name) != null) continue;
                byte[] b = env.asset("plans/" + f);
                if (b == null) continue;
                planPut(new JSONObject(new String(b, "UTF-8")));
            }
        } catch (Throwable ignored) {
        }
    }

    public static boolean planPut(JSONObject o) {
        TaskStore db = db();
        if (db == null || o == null) return false;
        TaskValues v = new TaskValues();
        v.put("name", o.optString("name"));
        v.put("site", o.optString("site", ""));
        v.put("kind", o.optString("kind", "use"));
        v.put("params", o.optString("params", "[]"));
        v.put("goal", o.optString("goal", ""));
        String tasksJson = o.optString("tasks_json", "");
        if (tasksJson.isEmpty() && o.optJSONArray("tasks") != null) {
            JSONObject b = new JSONObject();
            try {
                b.put("tasks", o.optJSONArray("tasks"));
                tasksJson = b.toString();
            } catch (Throwable ignored) {
            }
        }
        if (tasksJson.isEmpty() && o.optString("steps_json", "").length() > 0) {
            /* 兼容旧格式：steps[{do,verify}] → tasks[{skills:[],action,verify}] */
            try {
                JSONObject b = new JSONObject();
                JSONArray ts = new JSONArray();
                JSONArray old = new JSONObject(o.optString("steps_json"))
                        .optJSONArray("steps");
                for (int i = 0; old != null && i < old.length(); i++) {
                    JSONObject st = old.optJSONObject(i);
                    if (st == null) continue;
                    JSONObject t = new JSONObject();
                    t.put("skills", new JSONArray());
                    t.put("action", st.optString("do", ""));
                    String ver = st.optString("verify", "");
                    if (!ver.isEmpty()) t.put("verify", ver);
                    ts.put(t);
                }
                b.put("tasks", ts);
                tasksJson = b.toString();
            } catch (Throwable ignored) {
            }
        }
        v.put("tasks_json", tasksJson.isEmpty() ? "{\"tasks\":[]}" : tasksJson);
        v.put("version", o.optInt("version", 1));
        v.put("status", o.optString("status", "ok"));
        v.put("backend", o.optString("backend", ""));
        v.put("updated", System.currentTimeMillis() / 1000);
        return db.insertOrReplace("plans", v);
    }

    public static JSONObject planGet(String name) {
        seedPlans();
        TaskStore db = db();
        if (db == null || name == null || name.isEmpty()) return null;
        TaskRows c = db.query("plans", null, "name=?", new String[]{name}, null, null, null);
        try {
            if (!c.moveToFirst()) return null;
            JSONObject o = new JSONObject();
            for (int i = 0; i < c.getColumnCount(); i++) {
                String n = c.getColumnName(i);
                if (c.isNull(i)) continue;
                o.put(n, c.getString(i));
            }
            return o;
        } catch (Throwable t) {
            return null;
        } finally {
            c.close();
        }
    }

    public static String planList() {
        seedPlans();
        TaskStore db = db();
        JSONArray out = new JSONArray();
        if (db == null) return out.toString();
        TaskRows c = db.query("plans", new String[]{"name", "site", "status", "version",
                "tasks_json", "goal", "runs", "ok", "last_status"}, null, null, null, null,
                "updated DESC");
        try {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("name", c.getString(0));
                o.put("site", c.getString(1));
                o.put("status", c.getString(2));
                o.put("version", c.getInt(3));
                try {
                    JSONObject tj = new JSONObject(c.getString(4));
                    o.put("tasks", tj.optJSONArray("tasks") == null
                            ? 0 : tj.optJSONArray("tasks").length());
                } catch (Throwable ignored) {
                }
                o.put("goal", AgentLlm.trim(c.getString(5), 60));
                o.put("runs", c.getInt(6));
                o.put("ok", c.getInt(7));
                o.put("last_status", c.getString(8));
                out.put(o);
            }
        } catch (Throwable ignored) {
        } finally {
            c.close();
        }
        return out.toString();
    }

    /** 计划执行统计（用于排序与选择）。 */
    private static void planStat(String name, boolean ok) {
        TaskStore db = db();
        if (db == null) return;
        try {
            db.exec("UPDATE plans SET runs=IFNULL(runs,0)+1, ok=IFNULL(ok,0)+?,"
                            + " last_status=?, last_at=? WHERE name=?",
                    new Object[]{ok ? 1 : 0, ok ? "ok" : "broken",
                            System.currentTimeMillis() / 1000, name});
        } catch (Throwable ignored) {
        }
    }

    public static String planDel(String name) {
        TaskStore db = db();
        if (db == null) return "ERR no db";
        return db.delete("plans", "name=?", new String[]{name}) > 0 ? "ok" : "ERR no plan: " + name;
    }

    public static String planExport(String name) {
        JSONObject p = planGet(name);
        if (p == null) return "ERR no plan: " + name;
        try {
            String r = AgentRuntime.requireTransport().artifact(name + ".json", p.toString());
            if (r == null || r.startsWith("ERR")) return r == null ? "ERR null" : r;
            return "ok:" + r;
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    /* ------ task 模板 ------ */

    public static boolean templatePut(JSONObject o) {
        TaskStore db = db();
        if (db == null || o == null) return false;
        TaskValues v = new TaskValues();
        v.put("name", o.optString("name"));
        v.put("site", o.optString("site", ""));
        v.put("goal", o.optString("goal", ""));
        v.put("action", o.optString("action", ""));
        v.put("skills_json", o.optString("skills_json", "[]"));
        v.put("skills_after_json", o.optString("skills_after_json", "[]"));
        v.put("verify", o.optString("verify", ""));
        v.put("params", o.optString("params", "[]"));
        v.put("source_run", o.optString("source_run", ""));
        v.put("version", o.optInt("version", 1));
        v.put("status", o.optString("status", "ok"));
        v.put("backend", o.optString("backend", ""));
        v.put("updated", System.currentTimeMillis() / 1000);
        return db.insertOrReplace("task_templates", v);
    }

    public static JSONObject templateGet(String name) {
        TaskStore db = db();
        if (db == null || name == null || name.isEmpty()) return null;
        TaskRows c = db.query("task_templates", null, "name=?", new String[]{name}, null, null, null);
        try {
            if (!c.moveToFirst()) return null;
            JSONObject o = new JSONObject();
            for (int i = 0; i < c.getColumnCount(); i++) {
                String n = c.getColumnName(i);
                if (c.isNull(i)) continue;
                o.put(n, c.getString(i));
            }
            return o;
        } catch (Throwable t) {
            return null;
        } finally {
            c.close();
        }
    }

    public static String templateList() {
        TaskStore db = db();
        JSONArray out = new JSONArray();
        if (db == null) return out.toString();
        TaskRows c = db.query("task_templates", new String[]{"name", "site", "goal", "action",
                "params", "status"}, null, null, null, null, "updated DESC LIMIT 50");
        try {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("name", c.getString(0));
                o.put("site", c.getString(1));
                o.put("goal", AgentLlm.trim(c.getString(2), 60));
                o.put("action", AgentLlm.trim(c.getString(3), 80));
                o.put("params", c.getString(4));
                o.put("status", c.getString(5));
                out.put(o);
            }
        } catch (Throwable ignored) {
        } finally {
            c.close();
        }
        return out.toString();
    }

    public static String templateDel(String name) {
        TaskStore db = db();
        if (db == null) return "ERR no db";
        return db.delete("task_templates", "name=?", new String[]{name}) > 0
                ? "ok" : "ERR no template: " + name;
    }

    private static final String DISTILL_SYS =
            "你是探索沉淀器，负责把一次探索整理成可复用的资产。给你【目标】和【已执行任务】"
            + "（每条含：序号/状态/可选 verify/skills/action/结果；可能包含失败、测试、无效动作）。\n"
            + "只输出一个 JSON 对象：\n"
            + "{\n"
            + "  \"goal\": \"一句通用的计划用途\",\n"
            + "  \"site\": \"站点 host（如 www.zhihu.com）\",\n"
            + "  \"params\": [\"q\"],\n"
            + "  \"skills\": [{\"name\":\"全局唯一\",\"code\":\"页面 JS 表达式\","
            + "\"goal\":\"用途\",\"verify\":\"可选校验\"}],\n"
            + "  \"tasks\": [{\"name\":\"全局唯一\",\"goal\":\"这一步做什么\",\"skills\":[\"动作前的观察命令\"],"
            + "\"action\":\"完整命令串\",\"skills_after\":[\"动作后的观察命令\"],"
            + "\"verify\":\"可选校验\",\"params\":[\"q\"]}],\n"
            + "  \"plan\": {\"tasks\":[\"<task name>\"], \"params\":[\"q\"]}\n"
            + "}\n"
            + "要求：1) tasks 只保留达成目标必需且真正成功过的步骤，按执行顺序，去掉失败/测试/重复的；"
            + "2) 每个 tasks 项只能有**一个交互动作** action（click/clicktext/type/scroll/scrollinto/goto/back/js），"
            + "动作前的观察命令放 skills、动作后的观察放 skills_after；"
            + "3) 把与本次目标绑定的具体值（搜索词/输入文本/URL 参数）泛化成 $参数名，并在对应 params 声明；"
            + "4) verify 只能是 changed | same | contains:<文本> | selector:<css> | url:<子串>（照抄已成功的校验），没有就省略；"
            + "5) plan.tasks 依次引用上面 tasks 的 name；"
            + "6) skills 只在确实需要新能力时给，否则空数组；browser 的 code 是页面 JS 表达式，"
            + "virtual 的 code 是目标原生命令脚本（逐行 click <i>/type <i> 文本/swipe/back，可用 $1/$ARG 占位），"
            + "并在 skill 里写 platform（browser/virtual）。";

    /** 从 run 的执行记录沉淀：skills + task 模板 + plan。
     *  **内容全部由 LLM 按提示词生成**；这里只做形状校验与落库，不做程序化推导。 */
    public static String planSaveGeneralized(TaskBackend be, String name, String runId) {
        if (name == null || name.isEmpty() || name.contains(" "))
            return "ERR 用法: plan save <名字> [runid]";
        TaskStore db = db();
        if (db == null) return "ERR no db";
        boolean explicit = runId != null && !runId.isEmpty();
        if (!explicit) {
            TaskRows c0 = db.query("runs", new String[]{"id"}, "status='done' AND id<>'manual'",
                    null, null, null, "created DESC LIMIT 1");
            try {
                if (c0.moveToFirst()) runId = c0.getString(0);
            } finally {
                c0.close();
            }
        }
        JSONObject run = runId == null ? null : loadRun(runId);
        if (run == null) return "ERR 没有可装配的 run";

        StringBuilder sb = new StringBuilder();
        TaskRows c = db.query("tasks", new String[]{"idx", "action", "skills_json", "verify_json",
                        "status", "result"},
                "run_id=?", new String[]{runId}, null, null, "idx ASC");
        try {
            while (c.moveToNext()) {
                sb.append('#').append(c.getInt(0)).append(" [").append(c.getString(4)).append("] ");
                String sk = c.getString(2);
                if (sk != null && !sk.equals("[]")) sb.append("skills=").append(sk).append(' ');
                sb.append(c.getString(1));
                String vj = c.getString(3);
                if (vj != null && !vj.isEmpty()) sb.append(" | verify=").append(vj);
                sb.append(" | result=").append(AgentLlm.trim(c.getString(5), 100)).append('\n');
            }
        } finally {
            c.close();
        }
        if (sb.length() == 0) return "ERR 该 run 没有执行记录可装配";

        String goal = run.optString("goal", "");
        String content = AgentLlm.complete(DISTILL_SYS,
                "目标: " + goal + "\n\n已执行任务:\n" + sb + "\n请输出 JSON。");
        JSONObject gen = content == null ? null : AgentLlm.parseJsonObject(content);
        if (gen == null)
            return "ERR 蒸馏失败：LLM 未返回合法 JSON（" + AgentLlm.trim(content, 120) + "）";
        AgentLog.i(TAG, "distill(llm): tasks=" + (gen.optJSONArray("tasks") == null ? 0 : gen.optJSONArray("tasks").length())
                + " skills=" + (gen.optJSONArray("skills") == null ? 0 : gen.optJSONArray("skills").length()));

        String site = gen.optString("site", "");
        String saved = persistAssets(gen, name, runId, site, be == null ? "" : be.id());
        if (saved == null) return "ERR 蒸馏失败：LLM 没给出可用的 task 模板";
        JSONObject out;
        try {
            out = new JSONObject(saved);
        } catch (Throwable t) {
            return saved;
        }
        /* 沉淀后自测：跑一遍计划，失败就修，直到通过或轮数上限 */
        JSONObject test = planSelfTest(be, name, TEST_ROUNDS);
        try {
            out.put("self_test", test);
        } catch (Throwable ignored) {
        }
        return out.toString();
    }

    /** 落库（skills + task 模板 + plan）。内容全部来自 LLM，这里只校验形状。
     *  返回摘要 JSON；没有任何可用模板时返回 null。 */
    private static String persistAssets(JSONObject gen, String planName, String runId, String site,
                                        String backendId) {
        if (gen == null) return null;
        /* 1) skills（落 AgentSkillStore，kind=use） */
        JSONArray skillDefs = gen.optJSONArray("skills");
        int nSkill = 0;
        for (int i = 0; skillDefs != null && i < skillDefs.length(); i++) {
            JSONObject sd = skillDefs.optJSONObject(i);
            if (sd == null) continue;
            String sn = sd.optString("name", "").trim();
            String code = sd.optString("code", "");
            if (sn.isEmpty() || !AgentSkillStore.validName(sn) || code.isEmpty()) continue;
            if (!"ok".equals(AgentSkillStore.saveCode(sn, code, site, sd.optString("goal", "")))) continue;
            try {
                JSONObject meta = new JSONObject();
                meta.put("kind", "use");
                meta.put("site", site);
                String pf = sd.optString("platform", "");
                if (pf.isEmpty()) {
                    String bid = backendId == null ? "" : backendId;
                    pf = bid.startsWith("virtual:") ? "virtual" : "browser";
                }
                meta.put("platform", pf);
                String v = sd.optString("verify", "");
                if (!v.isEmpty()) meta.put("verify", v);
                AgentSkillStore.updateMeta(sn, meta.toString());
            } catch (Throwable ignored) {
            }
            nSkill++;
        }
        /* 2) task 模板（原样落库，只校验 name/action 必填） */
        JSONArray tplDefs = gen.optJSONArray("tasks");
        JSONArray savedTpl = new JSONArray();
        java.util.HashSet<String> names = new java.util.HashSet<String>();
        for (int i = 0; tplDefs != null && i < tplDefs.length(); i++) {
            JSONObject td = tplDefs.optJSONObject(i);
            if (td == null) continue;
            String tn = td.optString("name", "").trim();
            String action = td.optString("action", "").trim();
            if (tn.isEmpty() || action.isEmpty() || !names.add(tn)) continue;
            if (!BROWSER_INTERACTIVE.contains(action.split(" ")[0])) continue;   /* 只收交互动作 */
            JSONObject t = new JSONObject();
            try {
                t.put("name", tn);
                t.put("site", site);
                t.put("goal", td.optString("goal", ""));
                t.put("action", action);
                JSONArray sk = td.optJSONArray("skills");
                t.put("skills_json", sk == null ? "[]" : sk.toString());
                JSONArray sa = td.optJSONArray("skills_after");
                t.put("skills_after_json", sa == null ? "[]" : sa.toString());
                t.put("verify", td.optString("verify", ""));
                JSONArray ps = td.optJSONArray("params");
                t.put("params", ps == null ? "[]" : ps.toString());
                t.put("source_run", runId);
                t.put("version", 1);
                t.put("status", "ok");
                t.put("backend", backendId == null ? "" : backendId);
            } catch (Throwable ignored) {
                continue;
            }
            if (templatePut(t)) savedTpl.put(t);
        }
        if (savedTpl.length() == 0) return null;
        /* 3) plan（tasks 引用模板名；LLM 没给就用模板保存顺序） */
        JSONArray planTasks = new JSONArray();
        JSONArray want = gen.optJSONObject("plan") == null
                ? null : gen.optJSONObject("plan").optJSONArray("tasks");
        for (int i = 0; want != null && i < want.length(); i++) {
            Object raw = want.opt(i);
            String ref = raw instanceof String ? (String) raw
                    : (raw instanceof JSONObject ? ((JSONObject) raw).optString("task", "") : "");
            if (ref != null && names.contains(ref)) planTasks.put(ref);
        }
        if (planTasks.length() == 0)
            for (int i = 0; i < savedTpl.length(); i++)
                planTasks.put(savedTpl.optJSONObject(i).optString("name"));
        JSONArray planParams = gen.optJSONObject("plan") == null
                ? null : gen.optJSONObject("plan").optJSONArray("params");
        if (planParams == null) planParams = gen.optJSONArray("params");
        try {
            JSONObject body = new JSONObject();
            body.put("tasks", planTasks);
            JSONObject plan = new JSONObject();
            plan.put("name", planName);
            plan.put("site", site);
            plan.put("kind", "use");
            plan.put("goal", gen.optString("goal", ""));
            plan.put("params", planParams == null ? "[]" : planParams.toString());
            plan.put("tasks_json", body.toString());
            plan.put("source_run", runId);
            plan.put("version", 1);
            plan.put("status", "ok");
            plan.put("backend", backendId == null ? "" : backendId);
            planPut(plan);
            JSONObject out = new JSONObject(plan.toString());
            out.put("templates", savedTpl);
            out.put("skills_saved", nSkill);
            return out.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    /* ------ 自纠错：pl​an 自测 + 失败修复 ------ */

    private static final String REPAIR_SYS =
            "你是计划修复器。给你目标、当前计划的 task 模板与顺序、以及最近一次执行失败的现场"
            + "（第几步、action、返回、错误）。请输出**修正后的同一 JSON 结构**："
            + "{\"goal\":\"...\",\"site\":\"...\",\"params\":[],"
            + "\"skills\":[],\"tasks\":[{\"name\":\"...\",\"goal\":\"...\",\"skills\":[],"
            + "\"action\":\"...\",\"verify\":\"...\",\"params\":[]}],"
            + "\"plan\":{\"tasks\":[\"<name>\"],\"params\":[]}}。"
            + "要求：只修必要的地方（补前置步骤、换更稳的 action、补 verify、去掉不可靠步骤）；"
            + "action 必须是单交互命令串，命令头只能是 click/clicktext/type/scroll/scrollinto/goto/back/js，"
            + "观察类命令（text/probe/fp/page_info/skill…）只能放 skills；"
            + "verify 只用 changed|same|contains:|selector:|url:；只输出 JSON。";

    /** 用失败现场让 LLM 产出修正后的资产 JSON。 */
    private static JSONObject repairPlan(TaskBackend be, String name, JSONObject lastRes) {
        String runId = lastRes == null ? "" : lastRes.optString("run", "");
        JSONObject plan = planGet(name);
        StringBuilder sb = new StringBuilder();
        sb.append("目标: ").append(plan == null ? "" : plan.optString("goal", "")).append('\n');
        sb.append("站点: ").append(plan == null ? "" : plan.optString("site", "")).append('\n');
        sb.append("计划: ").append(plan == null ? "" : plan.optString("tasks_json", "")).append('\n');
        /* 模板内容 */
        sb.append("相关模板:\n");
        JSONArray refs = null;
        try {
            refs = new JSONObject(plan == null ? "{}" : plan.optString("tasks_json", "{}"))
                    .optJSONArray("tasks");
        } catch (Throwable ignored) {
        }
        for (int i = 0; refs != null && i < refs.length(); i++) {
            Object raw = refs.opt(i);
            String ref = raw instanceof String ? (String) raw
                    : (raw instanceof JSONObject ? ((JSONObject) raw).optString("task", "") : "");
            JSONObject t = ref == null || ref.isEmpty() ? null : templateGet(ref);
            if (t != null) sb.append("- ").append(t.toString()).append('\n');
        }
        /* 失败现场 */
        sb.append("失败现场:\n");
        TaskStore db = db();
        if (db != null && !runId.isEmpty()) {
            TaskRows c = db.query("tasks", new String[]{"idx", "action", "skills_json", "status",
                            "attempts", "result"}, "run_id=?", new String[]{runId},
                    null, null, "idx ASC");
            try {
                while (c.moveToNext()) {
                    sb.append('#').append(c.getInt(0)).append(" [").append(c.getString(3))
                            .append(" attempts=").append(c.getInt(4)).append("] ")
                            .append(c.getString(1)).append(" -> ")
                            .append(AgentLlm.trim(c.getString(5), 120)).append('\n');
                }
            } finally {
                c.close();
            }
        }
        sb.append("错误: ").append(lastRes == null ? "" : lastRes.optString("error", "")).append('\n');
        String content = AgentLlm.complete(REPAIR_SYS, sb + "\n请输出 JSON。");
        JSONObject gen = content == null ? null : AgentLlm.parseJsonObject(content);
        AgentLog.i(TAG, "repair " + name + ": " + (gen == null ? "null" : "ok"));
        return gen;
    }

    /** 自测：跑计划 → 失败则修 → 再跑，最多 rounds 轮；结果写 plans.status。 */
    public static JSONObject planSelfTest(TaskBackend be, String name, int rounds) {
        JSONObject out = new JSONObject();
        JSONArray hist = new JSONArray();
        try {
            for (int r = 1; r <= Math.max(1, rounds); r++) {
                String res = planRunInternal(be, name, "");
                JSONObject o = new JSONObject(res);
                hist.put(new JSONObject().put("round", r).put("status", o.optString("status")));
                if ("done".equals(o.optString("status"))) {
                    out.put("ok", true);
                    out.put("rounds", r);
                    out.put("history", hist);
                    return out;
                }
                if (r == rounds) break;
                JSONObject gen = repairPlan(be, name, o);
                if (gen == null) break;
                if (persistAssets(gen, name, o.optString("run", ""), gen.optString("site", ""),
                        be == null ? "" : be.id()) == null)
                    break;
            }
            out.put("ok", false);
            out.put("rounds", hist.length());
            out.put("history", hist);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.toString());
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 执行计划；失败则自动修复并重试（self-heal），最多 rounds 轮。 */
    public static String planRunHealing(TaskBackend be, String name, String args, int rounds) {
        JSONObject last = null;
        for (int r = 1; r <= Math.max(1, rounds); r++) {
            String res = planRunInternal(be, name, args);
            JSONObject o;
            try {
                o = new JSONObject(res);
            } catch (Throwable t) {
                return res;
            }
            if ("done".equals(o.optString("status"))) {
                try { o.put("heal_rounds", r - 1); } catch (Throwable ignored) { }
                return o.toString();
            }
            last = o;
            if (r == rounds) break;
            JSONObject gen = repairPlan(be, name, o);
            if (gen == null) break;
            if (persistAssets(gen, name, o.optString("run", ""), gen.optString("site", ""),
                    be == null ? "" : be.id()) == null)
                break;
            event(o.optString("run", ""), 0, "heal", "第 " + r + " 轮失败，修正后重试");
        }
        if (last != null) {
            try { last.put("heal_rounds", rounds); } catch (Throwable ignored) { }
            return last.toString();
        }
        return "ERR plan 执行失败";
    }

    /** 字面装配（蒸馏失败时的退路）：把成功 task 原样搬进计划。 */
    public static String planSaveLiteral(String name, String runId) {
        return planSaveLiteral(name, runId, "");
    }

    public static String planSaveLiteral(String name, String runId, String backendId) {
        if (name == null || name.isEmpty() || name.contains(" "))
            return "ERR 用法: plan save <名字> [runid]";
        TaskStore db = db();
        if (db == null) return "ERR no db";
        if (runId == null || runId.isEmpty()) {
            TaskRows c0 = db.query("runs", new String[]{"id"}, "status='done' AND id<>'manual'",
                    null, null, null, "created DESC LIMIT 1");
            try {
                if (c0.moveToFirst()) runId = c0.getString(0);
            } finally {
                c0.close();
            }
        }
        JSONObject run = runId == null ? null : loadRun(runId);
        if (run == null) return "ERR 没有可装配的成功 run";
        JSONArray tasks = new JSONArray();
        TaskRows c = db.query("tasks", new String[]{"action", "skills_json", "verify_json"},
                "run_id=? AND status='ok'", new String[]{runId}, null, null, "idx ASC");
        try {
            while (c.moveToNext()) {
                JSONObject t = new JSONObject();
                t.put("action", c.getString(0));
                String sk = c.getString(1);
                if (sk != null && !sk.equals("[]")) t.put("skills", new JSONArray(sk));
                String v = c.getString(2);
                if (v != null && !v.isEmpty()) t.put("verify", v);
                tasks.put(t);
            }
        } catch (Throwable ignored) {
        } finally {
            c.close();
        }
        if (tasks.length() == 0) return "ERR 该 run 没有成功的 task 可装配";
        try {
            JSONObject body = new JSONObject();
            body.put("tasks", tasks);
            JSONObject plan = new JSONObject();
            plan.put("name", name);
            plan.put("site", "");
            plan.put("kind", "use");
            plan.put("goal", run.optString("goal", ""));
            plan.put("params", "[]");
            plan.put("tasks_json", body.toString());
            plan.put("source_run", runId);
            plan.put("version", 1);
            plan.put("status", "ok");
            plan.put("backend", backendId == null ? "" : backendId);
            planPut(plan);
            return plan.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    private static final String PICK_SYS =
            "你是计划选择器。给定任务目标和候选计划，判断是否有计划能完成该目标："
            + "能就输出 {\"plan\":\"<计划名>\",\"args\":{\"参数名\":\"从目标里提取的值\"}}；"
            + "不能则输出 {\"plan\":null}。args 必须覆盖该计划声明的**全部**参数，缺任何一个就算不能。"
            + "只输出 JSON，不要解释。";

    public static String autoPlan(TaskBackend be, String goal) {
        TaskStore db = db();
        if (db == null || goal == null || goal.trim().isEmpty()) return null;
        java.util.LinkedHashSet<String> hosts = new java.util.LinkedHashSet<String>();
        JSONObject f = be.fp();
        if (f != null) {
            try {
                String h = new java.net.URI(f.optString("url", "")).getHost();
                if (h != null && !h.isEmpty()) hosts.add(h);
            } catch (Throwable ignored) {
            }
        }
        for (String tk : goal.split("[\\s,，。.;；:：!！?？]+")) {
            if (tk == null || tk.isEmpty()) continue;
            String u = AgentKb.resolveSite(tk);
            if (u == null) continue;
            try {
                String h = new java.net.URI(u).getHost();
                if (h != null && !h.isEmpty()) hosts.add(h);
            } catch (Throwable ignored) {
            }
        }
        if (hosts.isEmpty()) return null;
        StringBuilder in = new StringBuilder();
        for (String h : hosts) {
            if (in.length() > 0) in.append(',');
            in.append('\'').append(h.replace("'", "")).append('\'');
        }
        TaskRows c = db.query("plans", new String[]{"name", "goal", "params", "runs", "ok"},
                "status='ok' AND site IN (" + in + ") AND (IFNULL(backend,'')='' OR backend=?)",
                new String[]{be.id()}, null, null, "updated DESC LIMIT 8");
        StringBuilder cand = new StringBuilder();
        JSONObject paramsOf = new JSONObject();
        try {
            while (c.moveToNext()) {
                String nm = c.getString(0);
                int runs = c.getInt(3), ok = c.getInt(4);
                cand.append("- ").append(nm).append(" | goal=").append(c.getString(1))
                        .append(" | params=").append(c.getString(2))
                        .append(" | 成功=").append(ok).append('/').append(runs).append('\n');
                paramsOf.put(nm, c.getString(2) == null ? "[]" : c.getString(2));
            }
        } catch (Throwable ignored) {
        } finally {
            c.close();
        }
        if (cand.length() == 0) return null;

        String content = AgentLlm.complete(PICK_SYS,
                "任务目标: " + goal + "\n\n候选计划:\n" + cand + "\n请输出 JSON。");
        JSONObject o = content == null ? null : AgentLlm.parseJsonObject(content);
        if (o == null || o.isNull("plan")) return null;
        String name = o.optString("plan", "");
        if (name.isEmpty()) return null;
        JSONArray ps;
        try {
            ps = new JSONArray(paramsOf.optString(name, "[]"));
        } catch (Throwable t) {
            ps = new JSONArray();
        }
        JSONObject args = o.optJSONObject("args");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ps.length(); i++) {
            String k = ps.optString(i);
            String v = args == null ? "" : args.optString(k, "");
            if (v == null || v.isEmpty()) return null;
            if (sb.length() > 0) sb.append(' ');
            sb.append(k).append('=').append(v.indexOf(' ') >= 0 ? "\"" + v + "\"" : v);
        }
        AgentLog.i(TAG, "autoPlan pick=" + name + " args=" + sb + " goal=" + goal);
        return name + "\u0001" + sb;
    }

    public static String planMatchFor(TaskBackend be) {
        JSONObject f = be.fp();
        if (f == null) return null;
        String host;
        try {
            host = new java.net.URI(f.optString("url", "")).getHost();
        } catch (Throwable t) {
            return null;
        }
        if (host == null || host.isEmpty()) return null;
        TaskStore db = db();
        if (db == null) return null;
        TaskRows c = db.query("plans", new String[]{"name"}, "site=? AND status='ok'",
                new String[]{host}, null, null, "updated DESC LIMIT 2");
        try {
            if (c.moveToFirst()) {
                String n1 = c.getString(0);
                if (c.moveToNext()) return n1 + "," + c.getString(0);
                return n1;
            }
        } finally {
            c.close();
        }
        return null;
    }

    /* ------ 执行计划（严格模式） ------ */

    public static String planRun(TaskBackend be, String name, String args) {
        if (!gRunning.compareAndSet(false, true))
            return "ERR 已有任务在跑（先 taskcancel 或等它结束）";
        try {
            return planRunHealing(be, name, args, HEAL_ROUNDS);
        } finally {
            gRunning.set(false);
        }
    }

    private static String planRunInternal(TaskBackend be, String name, String args) {
        JSONObject plan = planGet(name);
        if (plan == null) return "ERR no plan: " + name;
        JSONArray tasks;
        try {
            tasks = new JSONObject(plan.optString("tasks_json", "{}")).optJSONArray("tasks");
        } catch (Throwable t) {
            return "ERR plan 格式错: " + t;
        }
        if (tasks == null || tasks.length() == 0) return "ERR plan 没有 task";

        JSONObject kv = new JSONObject();
        java.util.ArrayList<String> posList = new java.util.ArrayList<String>();
        try {
            String a = args == null ? "" : args.trim();
            int i = 0;
            while (i < a.length()) {
                while (i < a.length() && a.charAt(i) == ' ') i++;
                if (i >= a.length()) break;
                StringBuilder tok = new StringBuilder();
                boolean inQuote = false;
                while (i < a.length()) {
                    char ch = a.charAt(i);
                    if (ch == '"') { inQuote = !inQuote; tok.append(ch); i++; continue; }
                    if (ch == ' ' && !inQuote) break;
                    tok.append(ch);
                    i++;
                }
                String tk = tok.toString();
                int eq = tk.indexOf('=');
                if (eq > 0) {
                    String v = tk.substring(eq + 1);
                    if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\""))
                        v = v.substring(1, v.length() - 1);
                    kv.put(tk.substring(0, eq), v);
                } else if (!tk.isEmpty()) {
                    posList.add(tk.replace("\"", ""));
                }
            }
        } catch (Throwable ignored) {
        }
        String[] pos = posList.toArray(new String[0]);

        String runId = newRunId();
        createRun(runId, "plan:" + name, "", tasks.length(), 300000L, "plan", name,
                args == null ? "" : args, be.id());
        String status = "done";
        String error = "";
        for (int i = 0; i < tasks.length(); i++) {
            Object raw = tasks.opt(i);
            String action = "", verify = "";
            JSONArray skills = new JSONArray();
            JSONArray skillsAfter = new JSONArray();
            if (raw instanceof String) {
                /* 模板引用："task": "<模板名>" */
                JSONObject tpl = templateGet((String) raw);
                if (tpl == null) {
                    status = "failed";
                    error = "task " + (i + 1) + " 引用不存在的模板: " + raw;
                    break;
                }
                action = subst(tpl.optString("action", ""), kv, pos);
                verify = subst(tpl.optString("verify", ""), kv, pos);
                skills = substSkills(tpl.optString("skills_json", "[]"), kv, pos);
                skillsAfter = substSkills(tpl.optString("skills_after_json", "[]"), kv, pos);
            } else if (raw instanceof JSONObject) {
                JSONObject t = (JSONObject) raw;
                String ref = t.optString("task", "");
                if (!ref.isEmpty()) {
                    JSONObject tpl = templateGet(ref);
                    if (tpl == null) {
                        status = "failed";
                        error = "task " + (i + 1) + " 引用不存在的模板: " + ref;
                        break;
                    }
                    action = subst(tpl.optString("action", ""), kv, pos);
                    verify = subst(tpl.optString("verify", ""), kv, pos);
                    skills = substSkills(tpl.optString("skills_json", "[]"), kv, pos);
                    skillsAfter = substSkills(tpl.optString("skills_after_json", "[]"), kv, pos);
                } else {
                    action = subst(t.optString("action", ""), kv, pos);
                    verify = subst(t.optString("verify", ""), kv, pos);
                    JSONArray rawSkills = t.optJSONArray("skills");
                    for (int k = 0; rawSkills != null && k < rawSkills.length(); k++)
                        skills.put(subst(rawSkills.optString(k, ""), kv, pos));
                    JSONArray rawAfter = t.optJSONArray("skills_after");
                    for (int k = 0; rawAfter != null && k < rawAfter.length(); k++)
                        skillsAfter.put(subst(rawAfter.optString(k, ""), kv, pos));
                }
            } else {
                continue;
            }
            TaskResult tr = runTaskUnit(be, runId, action, skills, skillsAfter, verify, null);
            if ("ok".equals(tr.status)) continue;
            status = "aborted".equals(tr.status) ? "aborted" : "failed";
            error = "task " + (i + 1) + " " + tr.status + ": " + action
                    + (tr.error != null ? " | " + tr.error : "");
            break;
        }
        updateRun(runId, status, "plan:" + name, error);
        planStat(name, "done".equals(status));
        try {
            TaskValues pv = new TaskValues();
            pv.put("status", "done".equals(status) ? "ok" : "broken");
            pv.put("updated", System.currentTimeMillis() / 1000);
            TaskStore d = db();
            if (d != null) d.update("plans", pv, "name=?", new String[]{name});
        } catch (Throwable ignored) {
        }
        return resultJson(runId, status, "plan:" + name, error);
    }

    private static JSONArray substSkills(String json, JSONObject kv, String[] pos) {
        JSONArray out = new JSONArray();
        try {
            JSONArray a = new JSONArray(json == null || json.isEmpty() ? "[]" : json);
            for (int i = 0; i < a.length(); i++) out.put(subst(a.optString(i, ""), kv, pos));
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static String subst(String s, JSONObject kv, String[] pos) {
        if (s == null || s.isEmpty()) return "";
        String out = s;
        for (int i = 0; i < pos.length; i++) out = out.replace("$" + (i + 1), pos[i]);
        try {
            JSONArray names = kv.names();
            for (int i = 0; names != null && i < names.length(); i++) {
                String k = names.optString(i);
                out = out.replace("$" + k, kv.optString(k));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }
}

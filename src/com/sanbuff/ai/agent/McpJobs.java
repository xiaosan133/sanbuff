package com.sanbuff.ai.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;

/**
 * MCP 工具异步任务：agent 侧线程执行，LLM 不等待；AgentLoop 轮询消费结果。
 */
public final class McpJobs {
    private static final class Job {
        final String id;
        final String tool;
        final String args;
        final long t0 = System.currentTimeMillis();
        volatile String status = "running";
        volatile String result = "";
        volatile long ms;
        volatile boolean consumed;
        volatile boolean cancel;

        Job(String id, String tool, String args) {
            this.id = id;
            this.tool = tool;
            this.args = args;
        }
    }

    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, Job> JOBS =
            new LinkedHashMap<String, Job>();
    private static long sSeq;
    private static int sStarts;

    public static String start(String tool, String args) {
        String id;
        Job j;
        synchronized (LOCK) {
            id = "job-" + System.currentTimeMillis() + "-" + (++sSeq);
            j = new Job(id, tool, args);
            JOBS.put(id, j);
            while (JOBS.size() > 64) {
                String first = JOBS.keySet().iterator().next();
                JOBS.remove(first);
            }
        }
        persist(j);
        Thread t = new Thread(new Run(j), "mcp-job-" + id);
        t.setDaemon(true);
        t.start();
        if ((++sStarts % 25) == 0) gc();
        return id;
    }

    private static final class Run implements Runnable {
        private final Job job;

        Run(Job job) {
            this.job = job;
        }

        @Override
        public void run() {
            long t0 = System.currentTimeMillis();
            String r;
            try {
                McpManager mcp = AgentRuntime.mcpManager();
                if (mcp == null) r = "ERR mcp 未配置";
                else r = mcp.call(job.tool, job.args);
            } catch (Throwable t) {
                r = "ERR " + t;
            }
            job.ms = System.currentTimeMillis() - t0;
            if (job.cancel) {
                job.status = "cancelled";
                job.result = "用户取消";
            } else {
                job.result = r == null ? "" : r;
                job.status = (r == null || r.startsWith("ERR")) ? "error" : "done";
            }
            persist(job);
        }
    }

    /** 消费已完成的工具结果（只返回一次）。 */
    public static String drainCompleted() {
        JSONArray arr = new JSONArray();
        synchronized (LOCK) {
            for (java.util.Map.Entry<String, Job> e : JOBS.entrySet()) {
                Job j = e.getValue();
                if ("running".equals(j.status) || j.consumed) continue;
                j.consumed = true;
                try {
                    JSONObject o = new JSONObject();
                    o.put("job", e.getKey());
                    o.put("tool", j.tool);
                    o.put("status", j.status);
                    o.put("result", j.result);
                    o.put("ms", j.ms);
                    arr.put(o);
                } catch (Throwable ignored) {
                }
            }
        }
        return arr.toString();
    }

    /** 取消任务：本地标记 + 通知 server（notifications/cancelled）。 */
    public static boolean cancel(String id) {
        Job j;
        synchronized (LOCK) {
            j = id == null || id.isEmpty() ? null : JOBS.get(id);
            if (j == null) return false;
            j.cancel = true;
            j.status = "cancelled";
            j.result = "用户取消";
            j.ms = System.currentTimeMillis() - j.t0;
        }
        persist(j);
        try {
            String tool = j.tool;
            if (tool != null && tool.startsWith("mcp__")) {
                String rest = tool.substring(5);
                int sep = rest.indexOf("__");
                if (sep > 0) {
                    McpManager mcp = AgentRuntime.mcpManager();
                    if (mcp != null) mcp.cancel(rest.substring(0, sep));
                }
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    /** 持久化到 TaskStore（mcp_results 表复用为 job 表）。 */
    private static void persist(Job j) {
        try {
            TaskStore store = AgentRuntime.requireTaskStore();
            TaskValues v = new TaskValues();
            v.put("id", j.id);
            String server = "";
            String tool = j.tool == null ? "" : j.tool;
            if (tool.startsWith("mcp__")) {
                String rest = tool.substring(5);
                int sep = rest.indexOf("__");
                if (sep > 0) {
                    server = rest.substring(0, sep);
                    tool = rest.substring(sep + 2);
                }
            }
            v.put("server", server);
            v.put("tool", tool);
            v.put("args", j.args == null ? "" : j.args);
            v.put("status", j.status);
            v.put("summary", j.result == null ? "" : (j.result.length() > 300
                    ? j.result.substring(0, 300) : j.result));
            v.put("result", j.result == null ? "" : j.result);
            v.put("ts", j.t0 / 1000);
            v.put("ms", j.ms);
            store.insertOrReplace("mcp_results", v);
        } catch (Throwable ignored) {
        }
    }

    /** 清理 7 天前的历史任务。 */
    private static void gc() {
        try {
            TaskStore store = AgentRuntime.requireTaskStore();
            long cutoff = (System.currentTimeMillis() / 1000) - 7L * 24 * 3600;
            store.exec("DELETE FROM mcp_results WHERE ts<?", new Object[]{Long.valueOf(cutoff)});
        } catch (Throwable ignored) {
        }
    }

    public static String pendingJson() {
        JSONArray arr = new JSONArray();
        synchronized (LOCK) {
            for (java.util.Map.Entry<String, Job> e : JOBS.entrySet()) {
                Job j = e.getValue();
                if (!"running".equals(j.status)) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("job", e.getKey());
                    o.put("tool", j.tool);
                    o.put("ms", System.currentTimeMillis() - j.t0);
                    arr.put(o);
                } catch (Throwable ignored) {
                }
            }
        }
        return arr.toString();
    }

    public static String poll(String id) {
        synchronized (LOCK) {
            Job j = id == null || id.isEmpty() ? null : JOBS.get(id);
            if (j != null) return jobJson(j).toString();
        }
        /* 内存没有：查持久化记录（重启后可见） */
        try {
            TaskStore store = AgentRuntime.requireTaskStore();
            com.sanbuff.ai.agent.TaskRows r = store.query("mcp_results", null, "id=?",
                    new String[]{id}, null, null, null, "1");
            try {
                if (r.moveToNext()) {
                    JSONObject o = new JSONObject();
                    for (int i = 0; i < r.getColumnCount(); i++) {
                        o.put(r.getColumnName(i), r.isNull(i) ? "" : r.getString(i));
                    }
                    return o.toString();
                }
            } finally {
                r.close();
            }
        } catch (Throwable ignored) {
        }
        return "{}";
    }

    public static String list() {
        JSONArray arr = new JSONArray();
        synchronized (LOCK) {
            java.util.ArrayList<Job> all = new java.util.ArrayList<Job>(JOBS.values());
            for (int i = all.size() - 1; i >= 0 && arr.length() < 20; i--) {
                arr.put(jobJson(all.get(i)));
            }
        }
        return arr.toString();
    }

    private static JSONObject jobJson(Job j) {
        JSONObject o = new JSONObject();
        try {
            o.put("job", j.id);
            o.put("tool", j.tool);
            o.put("args", j.args);
            o.put("status", j.status);
            o.put("ms", j.ms);
            if (!"running".equals(j.status)) o.put("result", j.result);
        } catch (Throwable ignored) {
        }
        return o;
    }

    private McpJobs() {
    }
}

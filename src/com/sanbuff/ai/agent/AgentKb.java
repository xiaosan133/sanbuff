package com.sanbuff.ai.agent;


import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.HashSet;
import java.util.Set;

/**
 * 知识库：**数据**（角色定义 / 网址导航 / 站点笔记），与可执行的 skills 分开存。
 *
 *   files/agent_kb/sites/<name>.json   —— url / aliases / keywords / requiresLogin / skills / notes
 *   files/agent_kb/roles/<name>.json   —— title / systemPrompt / commands / skills / sites
 *
 * 刻意**不做总 registry**：每次按目录扫，避免索引漂移；提示词只注入一行摘要，
 * 正文用 `site <名>` / `role <名>` 按需取。
 * 随包默认在 assets/kb/<kind>/<name>.json，首次运行只补缺 + bundled 版本升级。
 */
public final class AgentKb {
    private static final String TAG = "AgentKb";
    private static final String DIR = "agent_kb";
    private static final String[] KINDS = {"sites", "roles", "playbooks"};
    private static final int MAX_FILE = 64 * 1024;

    private static boolean gSeeded = false;
    private static final Set<String> sSynced = new HashSet<String>();
    private static final java.util.Map<String, Long> sFailAt =
            new java.util.HashMap<String, Long>();
    private static final long FAIL_BACKOFF_MS = 30_000L;
    private static final String REMOTE_META = ".remote.json";

    private AgentKb() {
    }

    /** 云端账号/凭证切换后强制下次使用重新同步。 */
    public static synchronized void resetSync() {
        sSynced.clear();
        sFailAt.clear();
    }

    /* ---------------- 路径 / 读写 ---------------- */

    public static boolean validName(String n) {
        if (n == null || n.isEmpty() || n.length() > 64) return false;
        return !n.contains("/") && !n.contains("\\") && !n.contains("..");
    }

    private static File kindDir(String kind) {
        try {
            File d = new File(new File(AgentRuntime.requireEnv().dataDir(), DIR), kind);
            if (!d.exists()) d.mkdirs();
            return d;
        } catch (Throwable t) {
            return null;
        }
    }

    private static File fileOf(String kind, String name) {
        if (!validName(name)) return null;
        File d = kindDir(kind);
        return d == null ? null : new File(d, name + ".json");
    }

    public static JSONObject load(String kind, String name) {
        if (!sync(kind)) return null;
        File f = fileOf(kind, name);
        if (f == null || !f.exists()) return null;
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] b = new byte[(int) Math.min(f.length(), MAX_FILE)];
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            in.close();
            return new JSONObject(new String(b, 0, off, "UTF-8"));
        } catch (Throwable t) {
            AgentLog.e(TAG, "load " + kind + "/" + name + " 失败: " + t);
            return null;
        }
    }

    /** 读取全部条目（目录扫描，没有索引文件可漂移）；云端不可用时返回空表。 */
    public static JSONObject loadAll(String kind) {
        JSONObject out = new JSONObject();
        if (!sync(kind)) return out;
        File d = kindDir(kind);
        if (d == null) return out;
        File[] fs = d.listFiles();
        if (fs == null) return out;
        for (File f : fs) {
            String fn = f.getName();
            if (!fn.endsWith(".json")) continue;
            String name = fn.substring(0, fn.length() - 5);
            JSONObject o = load(kind, name);
            if (o == null) continue;
            try {
                out.put(name, o);
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    public static String list(String kind) {
        if (!sync(kind)) return "ERR 云端 KB 不可用";
        return loadAll(kind).toString();
    }

    public static String get(String kind, String name) {
        if (!validName(name)) return "ERR bad name";
        if (!sync(kind)) return "ERR 云端 KB 不可用";
        JSONObject o = load(kind, name);
        if (o == null) return "ERR no " + kind + ": " + name;
        return o.toString();
    }

    /** 原子写（tmp + rename），带大小上限。 */
    public static String save(String kind, String name, String json) {
        if (!validName(name)) return "ERR bad name";
        if (json == null || json.isEmpty()) return "ERR empty json";
        if (json.length() > MAX_FILE) return "ERR too large";
        JSONObject o;
        try {
            o = new JSONObject(json);
        } catch (Throwable t) {
            return "ERR json: " + t;
        }
        File f = fileOf(kind, name);
        if (f == null) return "ERR no context";
        try {
            if (!o.has("version")) o.put("version", 1);
            o.put("updated", System.currentTimeMillis() / 1000);
            File tmp = new File(f.getParentFile(), name + ".json.tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(o.toString().getBytes("UTF-8"));
            out.close();
            if (!tmp.renameTo(f)) {
                tmp.delete();
                return "ERR rename";
            }
        } catch (Throwable t) {
            return "ERR write: " + t;
        }
        return "ok";
    }

    public static String del(String kind, String name) {
        File f = fileOf(kind, name);
        if (f == null || !f.exists()) return "ERR no " + kind + ": " + name;
        return f.delete() ? "ok" : "ERR delete";
    }

    /* ---------------- 站点解析（网址导航） ---------------- */

    /** 名称/别名/关键词 → URL；不是站点返回 null。 */
    public static String resolveSite(String text) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return null;
        JSONObject all = loadAll("sites");
        JSONArray names = all.names();
        for (int i = 0; names != null && i < names.length(); i++) {
            String n = names.optString(i);
            JSONObject o = all.optJSONObject(n);
            if (o == null) continue;
            if (equalsIgnoreCase(t, n) || equalsIgnoreCase(t, o.optString("url"))) return o.optString("url");
            JSONArray al = o.optJSONArray("aliases");
            for (int k = 0; al != null && k < al.length(); k++) {
                if (equalsIgnoreCase(t, al.optString(k))) return o.optString("url");
            }
            JSONArray kw = o.optJSONArray("keywords");
            for (int k = 0; kw != null && k < kw.length(); k++) {
                if (equalsIgnoreCase(t, kw.optString(k))) return o.optString("url");
            }
        }
        return null;
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        return a != null && b != null && !b.isEmpty() && a.equalsIgnoreCase(b);
    }

    /* ---------------- 提示词索引 ---------------- */

    /** 一行一条（名字 + 别名/一句话），正文按需取。 */
    public static String indexText() {
        StringBuilder sb = new StringBuilder();
        boolean okSites = sync("sites");
        boolean okRoles = sync("roles");
        if (!okSites && !okRoles) {
            AgentLog.e(TAG, "★云端 KB 不可用：不注入本地索引");
            return "";
        }
        JSONObject sites = okSites ? loadAll("sites") : new JSONObject();
        JSONArray sn = sites.names();
        if (sn != null && sn.length() > 0) {
            for (int i = 0; i < sn.length(); i++) {
                String n = sn.optString(i);
                JSONObject o = sites.optJSONObject(n);
                if (o == null) continue;
                sb.append("- site ").append(n)
                  .append(" | alias=").append(join(o.optJSONArray("aliases")))
                  .append(" | ").append(o.optString("url"))
                  .append('\n');
            }
        }
        JSONObject roles = okRoles ? loadAll("roles") : new JSONObject();
        JSONArray rn = roles.names();
        if (rn != null && rn.length() > 0) {
            for (int i = 0; i < rn.length(); i++) {
                String n = rn.optString(i);
                JSONObject o = roles.optJSONObject(n);
                if (o == null) continue;
                sb.append("- role ").append(n)
                  .append(" | ").append(o.optString("title", ""))
                  .append('\n');
            }
        }
        return sb.toString();
    }

    private static String join(JSONArray a) {
        if (a == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < a.length(); i++) {
            if (sb.length() > 0) sb.append(',');
            sb.append(a.optString(i));
        }
        return sb.toString();
    }

    /* ---------------- 云端同步 / 检索 ---------------- */

    /** 云端 KB 是唯一来源：每进程每 kind 成功拉取一次；失败 30s 退避且不回退本地缓存。 */
    private static synchronized boolean sync(String kind) {
        if (sSynced.contains(kind)) return true;
        AgentCloud cloud = AgentRuntime.cloud();
        if (cloud == null) return false;
        long now = System.currentTimeMillis();
        Long failAt = sFailAt.get(kind);
        if (failAt != null && now - failAt < FAIL_BACKOFF_MS) return false;
        try {
            JSONObject bundle = cloud.kb(kind);
            if (bundle == null) throw new java.io.IOException("云端 KB 为空");
            File dir = kindDir(kind);
            if (dir == null) throw new java.io.IOException("KB 目录不可用");
            File metaFile = new File(dir, REMOTE_META);
            JSONObject old = readJson(metaFile);
            int ver = bundle.optInt("version", 0);
            int cached = old == null ? -1 : old.optInt("version", -1);
            JSONObject items = bundle.optJSONObject("items");
            if (items == null) items = new JSONObject();
            if (cached == ver && remoteFilesPresent(dir, old)) {
                sSynced.add(kind);
                sFailAt.remove(kind);
                return true;
            }

            Set<String> written = new HashSet<String>();
            JSONArray names = items.names();
            for (int i = 0; names != null && i < names.length(); i++) {
                String n = names.optString(i);
                if (!validName(n)) continue;
                JSONObject o = items.optJSONObject(n);
                if (o == null) continue;
                writeJsonAtomic(new File(dir, n + ".json"), o.toString());
                written.add(n);
            }
            JSONArray oldNames = old == null ? null : old.optJSONArray("names");
            for (int i = 0; oldNames != null && i < oldNames.length(); i++) {
                String n = oldNames.optString(i);
                if (written.contains(n) || !validName(n)) continue;
                File f = new File(dir, n + ".json");
                if (f.exists()) f.delete();
            }
            purgeBundled(dir, written);
            JSONObject nm = new JSONObject();
            nm.put("version", ver);
            JSONArray arr = new JSONArray();
            for (String n : written) arr.put(n);
            nm.put("names", arr);
            writeJsonAtomic(metaFile, nm.toString());
            sSynced.add(kind);
            sFailAt.remove(kind);
            AgentLog.i(TAG, "KB " + kind + " 同步 v" + ver + "（" + written.size() + " 条）");
            return true;
        } catch (Throwable t) {
            AgentLog.w(TAG, "KB " + kind + " 同步失败（不回退本地缓存）: " + t);
            sFailAt.put(kind, now);
            return false;
        }
    }

    /** 清掉旧版本随包 seed 的条目（bundled=1 且不在本次云端包里）。 */
    private static void purgeBundled(File dir, Set<String> keep) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            String fn = f.getName();
            if (!fn.endsWith(".json") || REMOTE_META.equals(fn)) continue;
            String name = fn.substring(0, fn.length() - 5);
            if (keep.contains(name)) continue;
            JSONObject m = readJson(f);
            if (m != null && m.optInt("bundled", 0) == 1) f.delete();
        }
    }

    private static boolean remoteFilesPresent(File dir, JSONObject meta) {
        if (meta == null) return false;
        JSONArray names = meta.optJSONArray("names");
        for (int i = 0; names != null && i < names.length(); i++) {
            String n = names.optString(i);
            if (!validName(n)) continue;
            if (!new File(dir, n + ".json").exists()) return false;
        }
        return true;
    }

    private static JSONObject readJson(File f) {
        if (f == null || !f.exists()) return null;
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] b = new byte[(int) Math.min(f.length(), MAX_FILE)];
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            in.close();
            return new JSONObject(new String(b, 0, off, "UTF-8"));
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeJsonAtomic(File f, String text) throws Exception {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        out.write(text.getBytes("UTF-8"));
        out.close();
        if (!tmp.renameTo(f)) {
            tmp.delete();
            throw new java.io.IOException("rename " + f.getName());
        }
    }

    /** VIP 委托云端向量库；未安装端口时保持原路径（HTTP 云端 → 本地子串）。 */
    public static String search(String q, String kind, int limit) {
        String kw = q == null ? "" : q.trim();
        int lim = Math.max(1, Math.min(limit, 50));
        VectorCloud vc = AgentRuntime.vectorCloud();
        if (vc != null) {
            if (!vc.available()) return "ERR 云端向量检索未连接";
            try {
                JSONArray arr = vc.search(kw, kind, lim);
                if (arr == null) return "ERR 云端向量检索无结果";
                return arr.toString();
            } catch (Throwable t) {
                return "ERR 云端向量检索失败: " + t.getMessage();
            }
        }
        AgentCloud cloud = AgentRuntime.cloud();
        if (cloud == null) return "ERR 云端 KB 未配置";
        JSONArray arr = cloud.kbSearch(kw, kind, lim);
        if (arr == null) return "ERR 云端 KB 检索失败";
        return arr.toString();
    }

    /* ---------------- 随包默认 ----------------
     * 2026-12-11 起停用：KB 只认云端同步，不再 seed 随包 assets。
     * 代码保留以便回退；重新启用需同时恢复 load/loadAll 里的调用。 */

    @SuppressWarnings("unused")
    private static synchronized void seedBundled() {
        if (gSeeded) return;
        AgentEnv env = AgentRuntime.env();
        if (env == null) return;
        gSeeded = true;
        for (String kind : KINDS) {
            try {
                seedKind(env, kind);
            } catch (Throwable t) {
                AgentLog.e(TAG, "seed " + kind + " 失败: " + t);
            }
        }
    }

    private static void seedKind(AgentEnv env, String kind) throws Exception {
        String[] files = env.listAssets("kb/" + kind);
        if (files == null) return;
        int added = 0;
        for (String f : files) {
            if (!f.endsWith(".json")) continue;
            String name = f.substring(0, f.length() - 5);
            if (!validName(name)) continue;
            String txt = readAsset(env, "kb/" + kind + "/" + f);
            if (txt == null || txt.isEmpty()) continue;
            JSONObject meta = new JSONObject(txt);
            JSONObject local = load(kind, name);
            if (local != null) {
                /* 与 skills 同规则：随包原样（bundled=1）且版本不高于新包 ⇒ 升级覆盖 */
                if (local.optInt("bundled", 0) != 1) continue;
                if (local.optInt("version", 1) > meta.optInt("version", 1)) continue;
            }
            File file = fileOf(kind, name);
            if (file == null) continue;
            try {
                meta.put("bundled", 1);
            } catch (Throwable ignored) {
            }
            File tmp = new File(file.getParentFile(), name + ".json.tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(meta.toString().getBytes("UTF-8"));
            out.close();
            if (tmp.renameTo(file)) added++;
            else tmp.delete();
        }
        if (added > 0) AgentLog.i(TAG, "seed " + kind + ": " + added + " 条");
    }

    private static String readAsset(AgentEnv env, String path) {
        byte[] b = env.asset(path);
        if (b == null) return null;
        try {
            return new String(b, "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }
}

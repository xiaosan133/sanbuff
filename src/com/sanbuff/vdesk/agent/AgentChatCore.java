package com.sanbuff.vdesk.agent;

import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.CloudAgentClient;
import com.sanbuff.vdesk.ui.ModelConfigActivity;

import android.content.Context;
import android.util.Log;
import android.webkit.JavascriptInterface;

import com.sanbuff.sdk.ai.agent.AgentRuntime;
import com.sanbuff.sdk.ai.chat.ChatSessionStore;
import com.sanbuff.sdk.ai.agent.TaskRuntime;
import com.sanbuff.sdk.ai.agent.VirtualTaskBackend;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Agent 对话页共用核心：本地/云端任务、压缩、标题、附件与持久化。
 * AgentChatActivity 与 AgentChatFloatService 各自提供 WebView 宿主并复用本类。
 */
public final class AgentChatCore {
    public static final String HOME = "file:///android_asset/agent/index.html";
    private static final String TAG = "AgentChat";

    public interface Host {
        Context ctx();
        void ui(Runnable r);
        void evalJs(String js);
        void openComponent(Class<?> cls);
        /** 是否悬浮窗模式（目标状态感知：vopen 后自动展示截屏）。 */
        boolean floating();
        /** 可选：宿主提供的内置浏览器后端（工作台模式）。 */
        default com.sanbuff.Sdk.TaskBackend browserBackend() {
            return null;
        }
    }

    private final Host mHost;
    private ChatSessionStore mSessionStore;
    private final AtomicBoolean mBusy = new AtomicBoolean(false);
    private final AtomicBoolean mCompacting = new AtomicBoolean(false);
    private volatile boolean mCanceled = false;
    private volatile boolean mCompactCancel = false;
    private volatile String mPreferredTarget = "";

    public AgentChatCore(Host host) {
        mHost = host;
        mSessionStore = new ChatSessionStore(host.ctx());
    }

    private Context ctx() { return mHost.ctx(); }

    public void setPreferredTarget(String id) {
        mPreferredTarget = id == null ? "" : id.trim();
    }

    public String loadSessions() {
        return mSessionStore == null ? "" : mSessionStore.loadAll();
    }

    public void saveSessions(String json) {
        if (mSessionStore != null) mSessionStore.saveAll(json);
    }

    public String exportSessions(String json) {
        return mSessionStore == null ? "ERR no store" : mSessionStore.exportToOut(json);
    }

    public void cancelAsync() {
        mCanceled = true;
        new Thread(this::doCancel, "agent-chat-cancel").start();
    }

    public void cancelRunningAsync() {
        mCanceled = true;
        new Thread(this::doCancel, "agent-chat-render-gone").start();
    }

    public void onDestroy() {
        mCanceled = true;
    }

    public void pruneOldFiles() {
        long cutoff = System.currentTimeMillis() - 7L * 24L * 3600L * 1000L;
        pruneDir(new java.io.File(ctx().getFilesDir(), "tmp"), "attach_", cutoff, 100);
        pruneDir(new java.io.File(ctx().getFilesDir(), "tmp"), "shot_", cutoff, 100);
        pruneDir(new java.io.File(ctx().getFilesDir(), "out"), "img_", cutoff, 100);
        String pub = attachmentPublicDir();
        if (!pub.isEmpty()) pruneDir(new java.io.File(pub), "attach_", cutoff, 100);
    }

    private java.io.File tmpDir() {
        java.io.File d = new java.io.File(ctx().getFilesDir(), "tmp");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** 聊天内 shot 路径统一落到 files/tmp（保留 basename，缺省生成 shot_<ts>.png）。 */
    public String resolveShotArgToTmp(String raw) {
        try {
            java.io.File dir = tmpDir();
            String a = raw == null ? "" : raw.trim();
            String first = a.isEmpty() ? "" : a.split("\\s+")[0];
            String base = "";
            if (!first.isEmpty()) {
                int slash = Math.max(first.lastIndexOf('/'), first.lastIndexOf('\\'));
                base = slash >= 0 ? first.substring(slash + 1) : first;
                base = base.replaceAll("[^A-Za-z0-9._-]", "_");
                if (base.length() > 60) base = base.substring(0, 60);
            }
            if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
                base = "shot_" + System.currentTimeMillis() + ".png";
            }
            if (!base.toLowerCase().endsWith(".png")) base = base + ".png";
            return new java.io.File(dir, base).getAbsolutePath();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 截取当前目标界面到 files/tmp，并在聊天页展示。 */
    public String captureAndShowShot(String targetKey, boolean auto) {
        try {
            String t = targetKey == null ? "" : targetKey.trim();
            if (t.isEmpty()) t = localTarget();
            if (t.isEmpty()) return "ERR 当前没有虚拟目标";
            java.io.File dir = tmpDir();
            String name = "shot_" + System.currentTimeMillis() + ".png";
            java.io.File f = new java.io.File(dir, name);
            String r = AgentRuntime.execOn(t, "shot " + f.getAbsolutePath());
            if (r == null) r = "ERR null";
            if (r.startsWith("ERR")) return r;
            for (int i = 0; i < 15 && (!f.isFile() || f.length() == 0); i++) {
                try { Thread.sleep(100); } catch (InterruptedException e) { break; }
            }
            if (!f.isFile() || f.length() == 0) return "ERR 截屏文件未生成";
            JSONObject d = new JSONObject();
            d.put("name", name);
            d.put("path", f.getAbsolutePath());
            d.put("url", "file://" + f.getAbsolutePath());
            int[] sz = imageSize(f);
            if (sz != null) {
                d.put("width", sz[0]);
                d.put("height", sz[1]);
            }
            d.put("auto", auto);
            d.put("target", t);
            emit("screenshot/presented", d);
            return "OK 已显示截屏: files/tmp/" + name;
        } catch (Throwable th) {
            return "ERR shot: " + th;
        }
    }

    private static boolean isImageName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase();
        return n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")
                || n.endsWith(".webp") || n.endsWith(".gif");
    }

    private static int[] imageSize(java.io.File f) {
        try {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            if (o.outWidth > 0 && o.outHeight > 0) return new int[]{o.outWidth, o.outHeight};
        } catch (Throwable ignored) { }
        return null;
    }

    private java.io.File findDeliverable(String name) {
        if (name == null || name.isEmpty()) return null;
        try {
            java.io.File t = new java.io.File(tmpDir(), name);
            if (t.isFile()) return t;
            java.io.File o = new java.io.File(new java.io.File(ctx().getFilesDir(), "out"), name);
            if (o.isFile()) return o;
        } catch (Throwable ignored) { }
        return null;
    }

    private JSONObject enrichDeliverables(JSONObject payload) {
        try {
            JSONArray arr = payload.optJSONArray("deliverables");
            for (int i = 0; arr != null && i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                String name = it.optString("name", "");
                if (name.isEmpty()) continue;
                if (it.optString("path", "").isEmpty()) {
                    java.io.File f = findDeliverable(name);
                    if (f != null) {
                        it.put("path", f.getAbsolutePath());
                        if (isImageName(name)) {
                            it.put("type", "image");
                            it.put("url", "file://" + f.getAbsolutePath());
                            int[] sz = imageSize(f);
                            if (sz != null) {
                                it.put("width", sz[0]);
                                it.put("height", sz[1]);
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) { }
        return payload;
    }

    private void maybeShowImageFromText(String text) {
        if (text == null || text.isEmpty()) return;
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("([A-Za-z0-9._-]+\\.(?:png|jpg|jpeg|webp|gif))")
                    .matcher(text);
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            while (m.find()) {
                String name = m.group(1);
                if (!seen.add(name)) continue;
                java.io.File f = findDeliverable(name);
                if (f == null || f.length() == 0) continue;
                JSONObject d = new JSONObject();
                d.put("name", name);
                d.put("path", f.getAbsolutePath());
                d.put("url", "file://" + f.getAbsolutePath());
                int[] sz = imageSize(f);
                if (sz != null) {
                    d.put("width", sz[0]);
                    d.put("height", sz[1]);
                }
                d.put("auto", false);
                emit("screenshot/presented", d);
                break;
            }
        } catch (Throwable ignored) { }
    }

    private String targetAfterVopen(String cmd) {
        try {
            String rest = cmd != null && cmd.length() > 6 ? cmd.substring(6).trim() : "";
            String[] toks = rest.split("\\s+");
            String pkg = toks.length > 0 ? toks[0] : "";
            if (!pkg.isEmpty()) {
                String prof = "p0";
                for (int k = 1; k < toks.length; k++) {
                    String tk = toks[k];
                    if (tk.isEmpty() || "capture".equalsIgnoreCase(tk)
                            || "--capture".equalsIgnoreCase(tk)) continue;
                    prof = tk;
                }
                String key = AgentRuntime.keyOf(pkg, prof);
                try {
                    String resolved = com.sanbuff.sdk.ai.platform.AgentTargets.resolveTarget(key);
                    if (resolved != null && !resolved.isEmpty()) return resolved;
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        return localTarget();
    }

    private static void pruneDir(java.io.File dir, String prefix, long cutoff, int maxKeep) {
        try {
            java.io.File[] fs = dir.listFiles();
            if (fs == null) return;
            java.util.ArrayList<java.io.File> keep = new java.util.ArrayList<>();
            for (java.io.File f : fs) {
                if (f == null || !f.isFile()) continue;
                if (!f.getName().startsWith(prefix)) continue;
                if (f.lastModified() < cutoff) f.delete();
                else keep.add(f);
            }
            if (keep.size() <= maxKeep) return;
            java.util.Collections.sort(keep,
                    (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (int i = 0; i < keep.size() - maxKeep; i++) keep.get(i).delete();
        } catch (Throwable ignored) { }
    }

    public void logError(String message, String stack) {
        String m = message == null ? "" : message;
        String st = stack == null ? "" : stack;
        Log.e(TAG, "js error: " + m + (st.isEmpty() ? "" : "\n" + st));
    }

    public void openModelConfig() {
        mHost.ui(() -> mHost.openComponent(ModelConfigActivity.class));
    }

    public void openBrowser() {
        mHost.ui(() -> mHost.openComponent(AgentBrowserActivity.class));
    }

    public void emit(final String type, final JSONObject data) {
        JSONObject ev = new JSONObject();
        try {
            ev.put("type", type);
            if (data != null) ev.put("data", data);
        } catch (Throwable ignored) { }
        final String js = "window.VDeskChat&&window.VDeskChat.onEvent("
                + JSONObject.quote(ev.toString()) + ")";
        mHost.ui(() -> mHost.evalJs(js));
    }

    private void emitAssistantText(String text) {
        emitAssistantText(text, null, null);
    }

    private void emitAssistantText(String text, JSONObject usage) {
        emitAssistantText(text, usage, null);
    }

    private void emitAssistantText(String text, JSONObject usage, String reasoning) {
        JSONObject d = new JSONObject();
        try {
            JSONObject msg = new JSONObject();
            msg.put("id", "a" + System.nanoTime());
            msg.put("role", "assistant");
            JSONArray content = new JSONArray();
            if (reasoning != null && !reasoning.isEmpty()) {
                JSONObject rb = new JSONObject();
                rb.put("type", "reasoning");
                rb.put("text", reasoning);
                content.put(rb);
            }
            JSONObject blk = new JSONObject();
            blk.put("type", "text");
            blk.put("text", text == null ? "" : text);
            content.put(blk);
            msg.put("content", content);
            d.put("message", msg);
            d.put("usage", usage == null ? new JSONObject() : usage);
        } catch (Throwable ignored) { }
        emit("assistant/message", d);
    }

    private void emitAssistantChunk(String text) {
        JSONObject d = new JSONObject();
        try { d.put("text", text == null ? "" : text); } catch (Throwable ignored) { }
        emit("assistant/live-chunk", d);
    }

    private void emitCommandRun(String command, String args) {
        JSONObject d = new JSONObject();
        try {
            d.put("command", command == null ? "" : command);
            d.put("args", args == null ? "" : args);
        } catch (Throwable ignored) { }
        emit("command/run", d);
    }

    private void emitCommandDone(String command, String output, boolean ok) {
        JSONObject d = new JSONObject();
        try {
            d.put("command", command == null ? "" : command);
            d.put("output", output == null ? "" : output);
            d.put("ok", ok);
        } catch (Throwable ignored) { }
        emit("command/done", d);
    }

    private void emitToolCall(String callId, String name, String arguments, int step) {
        JSONObject d = new JSONObject();
        try {
            d.put("callId", callId);
            d.put("name", name == null ? "" : name);
            d.put("arguments", arguments == null ? "" : arguments);
            d.put("step", step);
        } catch (Throwable ignored) { }
        emit("tool/call", d);
    }

    private void emitToolResult(String callId, int step, String kind, String text) {
        JSONObject d = new JSONObject();
        try {
            JSONObject msg = new JSONObject();
            msg.put("id", "r" + System.nanoTime());
            msg.put("role", "tool");
            JSONObject src = new JSONObject();
            src.put("callId", callId);
            msg.put("source", src);
            JSONArray content = new JSONArray();
            JSONObject blk = new JSONObject();
            blk.put("type", "text");
            blk.put("text", text == null ? "" : text);
            content.put(blk);
            msg.put("content", content);
            d.put("message", msg);
            JSONObject outcome = new JSONObject();
            outcome.put("kind", "error".equals(kind) ? "error" : "ok");
            d.put("outcome", outcome);
            d.put("callId", callId);
            d.put("step", step);
        } catch (Throwable ignored) { }
        emit("tool/result", d);
    }

    private void emitStatus(String text) {
        JSONObject o = new JSONObject();
        try { o.put("text", text == null ? "" : text); } catch (Throwable ignored) { }
        emit("status", o);
    }

    private void emitError(String text, boolean needModelConfig) {
        JSONObject o = new JSONObject();
        try {
            o.put("text", text == null ? "" : text);
            o.put("needModelConfig", needModelConfig);
        } catch (Throwable ignored) { }
        emit("error", o);
    }

    private void emitDone(boolean ok) {
        JSONObject o = new JSONObject();
        try { o.put("ok", ok); } catch (Throwable ignored) { }
        emit("done", o);
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        s = s.trim();
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    public void handleSend(final String raw, final String context, final String attachmentsJson) {
        final String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) return;
        if (!mBusy.compareAndSet(false, true)) {
            emitError("正在执行中，请先等待或点击停止", false);
            return;
        }
        mCanceled = false;
        new Thread(() -> {
            boolean ok = false;
            try {
                final String note = attachmentsNote(attachmentsJson);
                if (!note.isEmpty()) {
                    Log.i(TAG, "send attachments: " + clip(note.replace('\n', ' '), 400));
                }
                if ("/取消".equals(text) || "/cancel".equals(text) || "/stop".equals(text)) {
                    doCancel();
                    emitAssistantText("已取消");
                    ok = true;
                    return;
                }
                StringBuilder gb = new StringBuilder(text);
                if (!note.isEmpty()) gb.append("\n\n").append(note);
                String cb = contextBlock(context);
                if (!cb.isEmpty()) gb.append("\n\n").append(cb);
                String goal = gb.toString();
                java.util.List<String> imgs = attachmentImages(attachmentsJson);
                ok = runLocal(text, goal, imgs);
            } catch (Throwable t) {
                Log.w(TAG, "send: " + t);
                emitError("执行异常：" + t, false);
            } finally {
                mBusy.set(false);
                emitDone(ok);
            }
        }, "agent-chat").start();
    }

    private void doCancel() {
        mCanceled = true;
        try { TaskRuntime.cancel(); } catch (Throwable ignored) { }
        try { AgentHostBridge.cancelRunning(); } catch (Throwable ignored) { }
    }

    private static final String[] DIRECT_CMDS = {
            "help", "caps", "skills", "routes", "targets", "vopen", "showbrowser",
            "apidoc", "dumps", "dumpget", "dumpsclear", "shell", "session",
            "sessionclear", "quickmenu"
    };

    private boolean isDirectCommand(String text) {
        if (text == null) return false;
        String t = text.startsWith("/") ? text.substring(1) : text;
        int sp = t.indexOf(' ');
        String head = sp > 0 ? t.substring(0, sp) : t;
        for (String c : DIRECT_CMDS) if (c.equals(head)) return true;
        return false;
    }

    /** 本地模式选目标：优先真正在前台聚焦的虚拟目标，否则回退到仍存活的后台目标。 */
    public String localTarget() {
        if (mPreferredTarget != null && !mPreferredTarget.isEmpty()) {
            try {
                String[] keys = com.sanbuff.sdk.ai.platform.AgentTargets.keys();
                for (String k : keys) {
                    if (mPreferredTarget.equals(k)) return mPreferredTarget;
                }
            } catch (Throwable ignored) { }
            mPreferredTarget = "";
        }
        String t = null;
        try { t = AgentRuntime.foregroundTarget(); } catch (Throwable ignored) { }
        if (t == null || t.isEmpty()) {
            try { t = com.sanbuff.sdk.ai.platform.AgentTargets.aliveTarget(); } catch (Throwable ignored) { }
        }
        return t == null ? "" : t;
    }

    private static java.util.List<String> attachmentImages(String json) {
        java.util.ArrayList<String> list = new java.util.ArrayList<String>();
        if (json == null) return list;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length() && list.size() < 4; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (!"image".equals(o.optString("type", ""))) continue;
                String url = o.optString("dataUrl", "");
                if (url.startsWith("data:image/")) list.add(url);
            }
        } catch (Throwable ignored) { }
        return list;
    }

    private boolean runLocal(String text, String goal, java.util.List<String> images) {
        if ("/help".equals(text) || "help".equals(text) || "/帮助".equals(text)) {
            emitAssistantText("可用命令：\n"
                    + "/取消 停止当前任务 / /help 帮助 / /compact 压缩历史会话\n"
                    + "本地 Agent：先在 App 中打开虚拟目标后用自然语言下指令（如“在设置里打开 WLAN”）；\n"
                    + "云端 Agent：在模型配置/设置里开启云端 Agent 后可对话执行。");
            return true;
        }
        if (isDirectCommand(text)) {
            String cmd = text.startsWith("/") ? text.substring(1) : text;
            String cname = cmd;
            String cargs = "";
            int sp = cmd.indexOf(' ');
            if (sp > 0) {
                cname = cmd.substring(0, sp);
                cargs = cmd.substring(sp + 1).trim();
            }
            emitCommandRun(cname, cargs);
            emitStatus("▶ " + cmd);
            String deny = VdeskAgentSecurity.check(cmd);
            String r = deny != null ? deny : AgentRuntime.exec(cmd);
            String out = r == null ? "" : r;
            emitCommandDone(cname, out, !out.startsWith("ERR"));
            emitStatus("■ 完成");
            if (mHost.floating() && "vopen".equals(cname) && out.startsWith("OK")) {
                captureAndShowShot(targetAfterVopen(cmd), true);
            }
            return true;
        }
        JSONObject cfg = LlmConfig.read(ctx());
        if (!LlmConfig.usable(ctx())) {
            emitError(LlmConfig.cloudAgent(ctx())
                    ? "未登录账号：云端模型需要先登录"
                    : "未配置模型 Key：请先配置模型，或登录后开启云端 Agent", true);
            return false;
        }
        if (LlmConfig.cloudAgent(ctx())) emitStatus("☁ 云端模型（本地执行循环）");
        String target = localTarget();
        final RouterTaskBackend router = new RouterTaskBackend(target);
        try {
            com.sanbuff.Sdk.TaskBackend bb = mHost.browserBackend();
            if (bb != null) router.setBrowserBackend(bb);
        } catch (Throwable ignored) { }
        router.setShowShotHandler((t, arg) -> captureAndShowShot(t, false));
        router.setShotPathResolver((t, arg) -> resolveShotArgToTmp(arg));
        final com.sanbuff.Sdk.TaskBackend backend = router;
        if (target.isEmpty()) emitStatus("▶ 宿主/插件模式（无虚拟目标）");
        else emitStatus("▶ 目标: " + target);
        final int[] stepNo = {0};
        final long[] callSeq = {0};
        final String[] finalReasoning = {""};
        TaskRuntime.setProgress((type, payload) -> {
            if (mCanceled) return;
            if ("stream".equals(type)) {
                emitAssistantChunk(payload == null ? "" : payload);
                return;
            }
            if ("reasoning".equals(type)) {
                finalReasoning[0] = payload == null ? "" : payload;
                return;
            }
            if ("vopen_opened".equals(type)) {
                if (mHost.floating()) {
                    try { captureAndShowShot(router.target(), true); } catch (Throwable ignored) { }
                }
                return;
            }
            if ("todo".equals(type)) {
                if (payload != null && !payload.isEmpty()) {
                    try {
                        emit("todo/write", new JSONObject(payload));
                    } catch (Throwable ignored) { }
                }
                return;
            }
            if ("plan".equals(type)) {
                try {
                    JSONObject d = new JSONObject();
                    d.put("mode", "计划复用");
                    d.put("plan", payload == null ? "" : payload);
                    emit("plan/mode", d);
                } catch (Throwable ignored) { }
                return;
            }
            if ("deliverables".equals(type)) {
                if (payload != null && !payload.isEmpty()) {
                    try {
                        JSONObject dv = new JSONObject(payload);
                        emit("deliverables/presented", enrichDeliverables(dv));
                    } catch (Throwable ignored) { }
                }
                return;
            }
            if ("llm_wait".equals(type)) emitAssistantChunk("");
            stepNo[0]++;
            String cid = "l" + (++callSeq[0]);
            String name = type == null ? "" : type;
            emitToolCall(cid, name, "", stepNo[0]);
            String body = clip(payload == null ? "" : payload, 4000);
            emitToolResult(cid, stepNo[0], "abort".equals(name) ? "error" : "ok", body);
            if ("summary".equals(type) || "abort".equals(type)) {
                emitStatus("▶ " + clip(payload == null ? "" : payload, 160));
            }
        });
        long[] u0 = com.sanbuff.sdk.ai.agent.AgentLlm.usageSnapshot();
        com.sanbuff.sdk.ai.agent.AgentLlm.setImages(images);
        try {
            String out = TaskRuntime.run(backend, goal, null,
                    10, 180000L, null, null, null, true);
            if (mCanceled) {
                emitStatus("■ 已取消");
                return false;
            }
            emitStatus("■ 完成");
            String at = assistantTextOfLocal(out);
            String reasoning = finalReasoning[0];
            if (!at.isEmpty() || (reasoning != null && !reasoning.isEmpty())) {
                JSONObject usage = new JSONObject();
                try {
                    long[] u1 = com.sanbuff.sdk.ai.agent.AgentLlm.usageSnapshot();
                    long pt = Math.max(0, u1[0] - u0[0]);
                    long ct = Math.max(0, u1[1] - u0[1]);
                    if (pt > 0) usage.put("inputTokens", pt);
                    if (ct > 0) usage.put("outputTokens", ct);
                } catch (Throwable ignored) { }
                emitAssistantText(at, usage, reasoning);
            }
            return true;
        } catch (Throwable t) {
            emitError("本地任务失败：" + t, false);
            return false;
        } finally {
            TaskRuntime.setProgress(null);
            com.sanbuff.sdk.ai.agent.AgentLlm.clearImages();
        }
    }

    private void emitCompactionMeta(String type, int uptoSeq, String sessionId) {
        JSONObject d = new JSONObject();
        try {
            d.put("uptoSeq", uptoSeq);
            d.put("sessionId", sessionId == null ? "" : sessionId);
        } catch (Throwable ignored) { }
        emit(type, d);
    }

    public void runCompaction(final String historyText, final String metaJson) {
        if (historyText == null || historyText.trim().isEmpty()) return;
        if (!mCompacting.compareAndSet(false, true)) return;
        int uptoSeq = 0;
        String sessionId = "";
        try {
            JSONObject meta = new JSONObject(metaJson == null || metaJson.isEmpty() ? "{}" : metaJson);
            uptoSeq = meta.optInt("uptoSeq", 0);
            sessionId = meta.optString("sessionId", "");
        } catch (Throwable ignored) { }
        final int up = uptoSeq;
        final String sid = sessionId;
        mCompactCancel = false;
        new Thread(() -> {
            try {
                emitCompactionMeta("compaction/start", up, sid);
                String sys = "你是对话摘要助手。请把给定的多轮对话压缩成简洁的中文要点摘要，"
                        + "保留关键事实、结论、用户偏好和未完成事项；只输出摘要正文。";
                String summary;
                if (LlmConfig.cloudAgent(ctx())) {
                    CloudAgentClient.Res r = CloudAgentClient.completeText(
                            ctx(), sys, historyText, 800);
                    summary = r.ok ? r.data.optString("text", "") : "";
                    if (!r.ok) Log.w(TAG, "compact cloud: " + r.error);
                } else {
                    summary = com.sanbuff.sdk.ai.agent.AgentLlm.complete(sys, historyText);
                }
                summary = summary == null ? "" : summary.trim();
                JSONObject d = new JSONObject();
                d.put("uptoSeq", up);
                d.put("sessionId", sid);
                if (mCompactCancel) d.put("error", "已取消");
                else if (summary.isEmpty()) d.put("error", "摘要生成失败");
                else d.put("summary", clip(summary, 2000));
                emit("compaction/summary", d);
            } catch (Throwable t) {
                if (!mCompactCancel) Log.w(TAG, "compact: " + t);
                try {
                    JSONObject d = new JSONObject();
                    d.put("uptoSeq", up);
                    d.put("sessionId", sid);
                    d.put("error", mCompactCancel ? "已取消" : String.valueOf(t));
                    emit("compaction/summary", d);
                } catch (Throwable ignored) { }
            } finally {
                emitCompactionMeta("compaction/end", up, sid);
                mCompacting.set(false);
            }
        }, "agent-chat-compact").start();
    }

    public void cancelCompaction() {
        mCompactCancel = true;
        try { com.sanbuff.sdk.ai.agent.AgentLlm.abortAll(); } catch (Throwable ignored) { }
    }

    public void genTitle(final String text, final String metaJson) {
        if (text == null || text.trim().isEmpty()) return;
        String sid = "";
        try {
            sid = new JSONObject(metaJson == null || metaJson.isEmpty() ? "{}" : metaJson)
                    .optString("sessionId", "");
        } catch (Throwable ignored) { }
        final String sessionId = sid;
        new Thread(() -> {
            try {
                String sys = "你是对话标题生成助手。请根据对话内容生成一个简洁的中文标题，"
                        + "不超过 12 个汉字，不要引号、不要结尾标点，只输出标题本身。";
                String t;
                if (LlmConfig.cloudAgent(ctx())) {
                    CloudAgentClient.Res r = CloudAgentClient.completeText(ctx(), sys, text, 128);
                    if (!r.ok) {
                        Log.w(TAG, "genTitle cloud: " + r.error);
                        return;
                    }
                    t = r.data.optString("text", "");
                } else {
                    t = com.sanbuff.sdk.ai.agent.AgentLlm.complete(sys, text);
                }
                if (t == null) return;
                t = t.trim();
                t = t.replaceAll("^[\\s\"'“”‘’《》【】]+|[\\s\"'“”‘’《》【】。.!！?？]+$", "");
                if (t.length() > 24) t = t.substring(0, 24);
                if (t.isEmpty()) return;
                JSONObject d = new JSONObject();
                d.put("title", t);
                d.put("sessionId", sessionId);
                d.put("auto", true);
                emit("session/title", d);
            } catch (Throwable t) {
                Log.w(TAG, "genTitle: " + t);
            }
        }, "agent-chat-title").start();
    }

    private static String contextBlock(String ctx) {
        if (ctx == null) return "";
        String c = ctx.trim();
        if (c.isEmpty()) return "";
        if (c.length() > 4000) c = c.substring(0, 4000) + "…";
        return "[最近对话]\n" + c;
    }

    private String attachmentsNote(String json) {
        if (json == null) return "";
        json = json.trim();
        if (json.isEmpty()) return "";
        try {
            JSONArray arr = new JSONArray(json);
            if (arr.length() == 0) return "";
            StringBuilder sb = new StringBuilder("[用户附件]");
            java.io.File outDir = new java.io.File(ctx().getFilesDir(), "tmp");
            int n = 0;
            for (int i = 0; i < arr.length() && n < 20; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String type = o.optString("type", "");
                String name = o.optString("name", "");
                if (name.isEmpty()) name = "file";
                long size = o.optLong("size", 0);
                sb.append("\n- ").append("image".equals(type) ? "图片" : "文件").append(": ").append(name);
                if (size > 0) sb.append(" (").append(fileSizeText(size)).append(")");
                String dataUrl = o.optString("dataUrl", "");
                String saved = "";
                String prePath = o.optString("path", "");
                if (!prePath.isEmpty() && new java.io.File(prePath).isFile()) saved = prePath;
                else if (!dataUrl.isEmpty()) saved = saveAttachmentDataUrl(outDir, dataUrl, name, i);
                if (!saved.isEmpty()) sb.append("\n  已保存到设备文件: ").append(saved);
                String text = o.optString("text", "");
                if (!text.isEmpty()) {
                    if (text.length() > 2000) text = text.substring(0, 2000) + "…";
                    sb.append("\n  文本内容:\n").append(text);
                }
                n++;
            }
            return n > 0 ? sb.toString() : "";
        } catch (Throwable t) {
            return "";
        }
    }

    public String saveImageData(String dataUrl, String name) {
        try {
            if (dataUrl == null) return "ERR empty";
            int comma = dataUrl.indexOf(',');
            if (comma <= 0) return "ERR not data url";
            String head = dataUrl.substring(0, comma);
            if (!head.contains(";base64")) return "ERR not base64";
            byte[] bytes = android.util.Base64.decode(dataUrl.substring(comma + 1),
                    android.util.Base64.DEFAULT);
            if (bytes == null || bytes.length == 0) return "ERR decode";
            java.io.File out = new java.io.File(ctx().getFilesDir(), "out");
            if (!out.exists()) out.mkdirs();
            String base = name == null || name.isEmpty() ? "image" : name;
            base = base.replaceAll("[^A-Za-z0-9._-]", "_");
            if (base.length() > 60) base = base.substring(0, 60);
            if (base.lastIndexOf('.') <= 0) {
                String mime = head.length() > 5 ? head.substring(5) : "";
                int semi = mime.indexOf(';');
                if (semi > 0) mime = mime.substring(0, semi);
                String ext = "png";
                if ("image/jpeg".equalsIgnoreCase(mime)) ext = "jpg";
                else if ("image/gif".equalsIgnoreCase(mime)) ext = "gif";
                else if ("image/webp".equalsIgnoreCase(mime)) ext = "webp";
                else if ("image/svg+xml".equalsIgnoreCase(mime)) ext = "svg";
                base = base + "." + ext;
            }
            java.io.File f = new java.io.File(out, "img_" + System.currentTimeMillis() + "_" + base);
            java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
            fo.write(bytes);
            fo.close();
            return f.getAbsolutePath();
        } catch (Throwable t) {
            return "ERR save: " + t;
        }
    }

    private String attachmentPublicDir() {
        java.io.File base = null;
        try {
            base = ctx().getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS);
        } catch (Throwable ignored) { }
        if (base == null) return "";
        java.io.File dir = new java.io.File(base, "vdesk_attach");
        if (!dir.exists()) dir.mkdirs();
        return dir.getAbsolutePath();
    }

    public String saveAttachmentPublic(String dataUrl, String name) {
        try {
            if (dataUrl == null || dataUrl.isEmpty()) return "";
            int comma = dataUrl.indexOf(',');
            if (comma <= 0) return "ERR not data url";
            String head = dataUrl.substring(0, comma);
            if (!head.contains(";base64")) return "ERR not base64";
            byte[] bytes = android.util.Base64.decode(dataUrl.substring(comma + 1),
                    android.util.Base64.DEFAULT);
            if (bytes == null || bytes.length == 0) return "ERR decode";
            String dirPath = attachmentPublicDir();
            if (dirPath.isEmpty()) return "ERR no external dir";
            String base = name == null || name.isEmpty() ? "file" : name;
            base = base.replaceAll("[^A-Za-z0-9._-]", "_");
            if (base.length() > 60) base = base.substring(0, 60);
            java.io.File f = new java.io.File(dirPath,
                    "attach_" + System.currentTimeMillis() + "_" + base);
            java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
            fo.write(bytes);
            fo.close();
            return f.getAbsolutePath();
        } catch (Throwable t) {
            return "ERR save: " + t;
        }
    }

    public String exportFileToDownloads(String path, String name) {
        try {
            if (path == null || path.isEmpty()) return "ERR empty path";
            java.io.File src = new java.io.File(path);
            if (!src.isFile()) return "ERR file not found";
            String outName = name == null || name.isEmpty() ? src.getName() : name;
            outName = outName.replaceAll("[^A-Za-z0-9._-]", "_");
            if (outName.length() > 80) outName = outName.substring(0, 80);
            if (android.os.Build.VERSION.SDK_INT < 29) return "ERR unsupported sdk";
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, outName);
            cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/VDesk");
            String ext = android.webkit.MimeTypeMap.getFileExtensionFromUrl(src.getName());
            String mime = android.webkit.MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(ext == null ? "" : ext.toLowerCase());
            if (mime != null) cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime);
            android.net.Uri uri = ctx().getContentResolver().insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) return "ERR media store";
            java.io.OutputStream os = ctx().getContentResolver().openOutputStream(uri);
            if (os == null) return "ERR open output";
            java.io.FileInputStream in = new java.io.FileInputStream(src);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            } finally {
                in.close();
                os.close();
            }
            return "/storage/emulated/0/Download/VDesk/" + outName;
        } catch (Throwable t) {
            return "ERR export: " + t;
        }
    }

    private String saveAttachmentDataUrl(java.io.File outDir, String dataUrl, String name, int idx) {
        try {
            int comma = dataUrl.indexOf(',');
            if (comma <= 0) return "";
            String head = dataUrl.substring(0, comma);
            if (!head.contains(";base64")) return "";
            if (dataUrl.length() - comma > 5 * 1024 * 1024) return "";
            byte[] bytes = android.util.Base64.decode(dataUrl.substring(comma + 1),
                    android.util.Base64.DEFAULT);
            if (bytes == null || bytes.length == 0) return "";
            if (outDir != null && !outDir.exists()) outDir.mkdirs();
            String ext = "";
            int dot = name.lastIndexOf('.');
            if (dot > 0 && dot < name.length() - 1) {
                ext = name.substring(dot + 1).replaceAll("[^A-Za-z0-9]", "");
                if (ext.length() > 8) ext = ext.substring(0, 8);
            }
            if (ext.isEmpty()) {
                String mime = head.length() > 5 ? head.substring(5) : "";
                int semi = mime.indexOf(';');
                if (semi > 0) mime = mime.substring(0, semi);
                if ("image/png".equalsIgnoreCase(mime)) ext = "png";
                else if ("image/jpeg".equalsIgnoreCase(mime)) ext = "jpg";
                else if ("image/gif".equalsIgnoreCase(mime)) ext = "gif";
                else if ("image/webp".equalsIgnoreCase(mime)) ext = "webp";
                else if ("application/pdf".equalsIgnoreCase(mime)) ext = "pdf";
                else ext = "bin";
            }
            String fn = "attach_" + System.currentTimeMillis() + "_" + idx + "." + ext;
            java.io.File f = new java.io.File(outDir, fn);
            java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
            fo.write(bytes);
            fo.close();
            return f.getAbsolutePath();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String fileSizeText(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024L * 1024L) {
            return String.format(java.util.Locale.US, n < 10240 ? "%.1f KB" : "%.0f KB", n / 1024.0);
        }
        return String.format(java.util.Locale.US, "%.1f MB", n / 1024.0 / 1024.0);
    }

    private static String assistantTextOfLocal(String out) {
        if (out == null) return "";
        String str = out.trim();
        if (!str.startsWith("{")) return str;
        try {
            JSONObject o = new JSONObject(str);
            if (o.has("view")) {
                String r = o.optString("render", "").trim();
                if (!r.isEmpty()) return r;
            }
            String sum = o.optString("summary", "").trim();
            if (!sum.isEmpty()) return sum;
            String error = o.optString("error", "").trim();
            if (!error.isEmpty()) return error;
            JSONArray actions = o.optJSONArray("actions");
            JSONArray results = o.optJSONArray("results");
            JSONArray statuses = o.optJSONArray("taskStatus");
            if (actions != null && actions.length() > 0) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < actions.length() && i < 20; i++) {
                    sb.append(i + 1).append(". ")
                            .append(clip(actions.optString(i, ""), 120))
                            .append(" → ")
                            .append(clip(results != null ? results.optString(i, "") : "", 160))
                            .append(" [")
                            .append(statuses != null ? statuses.optString(i, "") : "")
                            .append("]\n");
                }
                return sb.toString().trim();
            }
            return "";
        } catch (Throwable ignored) {
            return str;
        }
    }

    public String targetsJson() {
        try {
            org.json.JSONArray arr = new org.json.JSONArray(
                    com.sanbuff.sdk.ai.platform.AgentTargets.targetsJson());
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("current", localTarget());
            o.put("preferred", mPreferredTarget == null ? "" : mPreferredTarget);
            o.put("targets", arr);
            return o.toString();
        } catch (Throwable t) {
            return "{}";
        }
    }

    public String metaJson() {
        JSONObject o = new JSONObject();
        try {
            JSONObject cfg = LlmConfig.read(ctx());
            o.put("cloudAgent", LlmConfig.cloudAgent(ctx()));
            o.put("modelReady", LlmConfig.complete(cfg));
            o.put("loggedIn", !AuthStore.token(ctx()).isEmpty());
            o.put("target", localTarget());
            o.put("busy", mBusy.get());
        } catch (Throwable ignored) { }
        return o.toString();
    }

    public static final class Bridge {
        private final AgentChatCore mC;

        public Bridge(AgentChatCore c) { mC = c; }

        @JavascriptInterface
        public void send(final String text) {
            mC.handleSend(text, "", "");
        }

        @JavascriptInterface
        public void sendWithAttachments(final String text, final String attachmentsJson) {
            mC.handleSend(text, "", attachmentsJson);
        }

        @JavascriptInterface
        public void sendMessage(final String text, final String context, final String attachmentsJson) {
            mC.handleSend(text, context, attachmentsJson);
        }

        @JavascriptInterface
        public void compactHistory(final String historyText, final String metaJson) {
            mC.runCompaction(historyText, metaJson);
        }

        @JavascriptInterface
        public void cancelCompaction() {
            mC.cancelCompaction();
        }

        @JavascriptInterface
        public void genTitle(final String text, final String metaJson) {
            mC.genTitle(text, metaJson);
        }

        @JavascriptInterface
        public String targets() {
            return mC.targetsJson();
        }

        @JavascriptInterface
        public void setPreferredTarget(String id) {
            mC.setPreferredTarget(id);
        }

        @JavascriptInterface
        public void logError(String message, String stack) {
            mC.logError(message, stack);
        }

        @JavascriptInterface
        public void cancel() {
            mC.cancelAsync();
        }

        @JavascriptInterface
        public String loadSessions() {
            return mC.loadSessions();
        }

        @JavascriptInterface
        public void saveSessions(String json) {
            mC.saveSessions(json);
        }

        @JavascriptInterface
        public String exportSessions(String json) {
            return mC.exportSessions(json);
        }

        @JavascriptInterface
        public String saveImage(String dataUrl, String name) {
            return mC.saveImageData(dataUrl, name);
        }

        @JavascriptInterface
        public String saveAttachment(String dataUrl, String name) {
            return mC.saveAttachmentPublic(dataUrl, name);
        }

        @JavascriptInterface
        public String exportFile(String path, String name) {
            return mC.exportFileToDownloads(path, name);
        }

        @JavascriptInterface
        public String meta() {
            return mC.metaJson();
        }

        @JavascriptInterface
        public void openModelConfig() {
            mC.openModelConfig();
        }

        @JavascriptInterface
        public void openBrowser() {
            mC.openBrowser();
        }
    }
}

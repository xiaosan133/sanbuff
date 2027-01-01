package com.sanbuff.vdesk.diagnostic;

import com.sanbuff.vdesk.VDeskApp;
import com.sanbuff.vdesk.agent.BrowserAgent;
import com.sanbuff.vdesk.agent.VdeskAgentSecurity;
import com.sanbuff.vdesk.plugin.DexPluginTools;
import com.sanbuff.vdesk.rental.RentalGrantVerifier;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import com.sanbuff.sdk.ai.agent.AgentAuth;
import com.sanbuff.sdk.ai.agent.AgentRuntime;

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.Charset;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * VIP 云端 agent 通道（MQTT）。与 {@link RemoteDiag} 并存，不替代端侧能力。
 *
 * 配置：files/diag/mqtt.json
 *   {"enabled":true,"url":"tcp://host:11883","tenant":"t0",
 *    "device":"dev-...","username":"","password":""}
 *
 * 命令仍交给同一个 AgentRuntime；typed op 只做翻译。文件不存在/enabled=false 时完全不启动。
 */
public final class DiagMqtt {
    private static final String TAG = "VDeskMqtt";
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String PREFIX = "vd";
    private static final int REPLY_CACHE = 256;

    private static volatile DiagMqtt sInstance;

    private final Context mCtx;
    private final String mUrl;
    private final String mTenant;
    private final String mDevice;
    private final String mUser;
    private final String mPass;
    private final boolean mDelegateVector;
    private final boolean mDelegateMemory;
    private final ExecutorService mExec = Executors.newSingleThreadExecutor();
    private final ConcurrentHashMap<String, RpcWaiter> mRpc =
            new ConcurrentHashMap<String, RpcWaiter>();
    private final HashMap<String, String> mReplyCache = new HashMap<String, String>();
    private final ArrayDeque<String> mReplyOrder = new ArrayDeque<String>();

    private volatile boolean mRunning = true;
    private volatile boolean mConnected;
    private volatile MqttClient mClient;
    private final Object mPubLock = new Object();
    private Thread mThread;

    private DiagMqtt(Context c, JSONObject cfg) {
        mCtx = c.getApplicationContext();
        mUrl = cfg.optString("url", "").trim();
        mTenant = cfg.optString("tenant", "").trim();
        String dev = cfg.optString("device", "").trim();
        mDevice = dev.isEmpty() ? DiagIdentity.deviceId(c) : dev;
        mUser = cfg.optString("username", "");
        mPass = cfg.optString("password", "");
        boolean dv = cfg.optBoolean("delegate_vector", false);
        boolean dm = false;
        JSONArray arr = cfg.optJSONArray("delegate");
        for (int i = 0; arr != null && i < arr.length(); i++) {
            String v = arr.optString(i);
            if ("vector".equals(v)) dv = true;
            if ("memory".equals(v)) dm = true;
        }
        mDelegateVector = dv;
        mDelegateMemory = dm;
    }

    /** 配置是否存在且可用（用于决定是否启动保活前台服务）。 */
    public static boolean shouldStart(Context ctx) {
        return usable(readConfig(ctx));
    }

    private static boolean usable(JSONObject cfg) {
        return cfg != null && cfg.optBoolean("enabled", false)
                && !cfg.optString("url", "").isEmpty()
                && !cfg.optString("tenant", "").isEmpty();
    }

    /** 主进程启动时调用；配置缺失或未启用则静默返回，不影响任何端侧能力。 */
    public static synchronized void start(Context ctx) {
        if (sInstance != null) return;
        JSONObject cfg = readConfig(ctx);
        if (!usable(cfg)) {
            if (cfg != null && cfg.optBoolean("enabled", false))
                Log.w(TAG, "mqtt.json 缺少 url/tenant，跳过");
            return;
        }
        DiagMqtt d = new DiagMqtt(ctx, cfg);
        sInstance = d;
        d.mThread = new Thread(new Runner(d), "vdesk-mqtt");
        d.mThread.setDaemon(true);
        d.mThread.start();
        Log.i(TAG, "start tenant=" + d.mTenant + " device=" + d.mDevice);
    }

    public static boolean isConnected() {
        DiagMqtt d = sInstance;
        return d != null && d.mConnected;
    }

    /** VIP 配置里显式声明的委托能力，如 "vector"。 */
    public static boolean delegates(String what) {
        DiagMqtt d = sInstance;
        if (d == null) return false;
        if ("vector".equals(what)) return d.mDelegateVector;
        if ("memory".equals(what)) return d.mDelegateMemory;
        return false;
    }

    public static synchronized void stop() {
        DiagMqtt d = sInstance;
        sInstance = null;
        if (d != null) d.shutdown();
    }

    /** 端侧设备标识（与 MQTT hello/主题一致；云端凭据按它绑定）。 */
    public static String deviceId(Context ctx) {
        return DiagIdentity.deviceId(ctx);
    }

    /** 配置变更（新写 mqtt.json）后重连：停旧实例，按新配置重新启动。 */
    public static synchronized void reload(Context ctx) {
        DiagMqtt old = sInstance;
        sInstance = null;
        if (old != null) old.shutdown();
        start(ctx);
    }

    private static JSONObject readConfig(Context ctx) {
        try {
            File f = new File(new File(ctx.getFilesDir(), "diag"), "mqtt.json");
            if (!f.isFile()) return null;
            byte[] b = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            in.close();
            return new JSONObject(new String(b, 0, n, UTF8));
        } catch (Throwable t) {
            Log.w(TAG, "read mqtt.json: " + t);
            return null;
        }
    }

    private void shutdown() {
        mRunning = false;
        mConnected = false;
        try {
            MqttClient c = mClient;
            if (c != null && c.isConnected()) c.disconnect();
        } catch (Throwable ignored) {
        }
        mExec.shutdownNow();
    }

    /* ---------------- 连接循环 ---------------- */

    private void connectLoop() {
        long backoff = 1000;
        while (mRunning) {
            MqttClient c = null;
            try {
                String clientId = "vdesk-" + mDevice;
                c = new MqttClient(mUrl, clientId, new MemoryPersistence());
                c.setCallback(new Callbacks(this));
                MqttConnectOptions o = new MqttConnectOptions();
                if (!mUser.isEmpty()) o.setUserName(mUser);
                if (!mPass.isEmpty()) o.setPassword(mPass.toCharArray());
                o.setCleanSession(true);   /* 离线不缓存命令；重连后由云端重试或超时 */
                o.setAutomaticReconnect(false);
                o.setKeepAliveInterval(30);
                o.setConnectionTimeout(10);
                o.setWill(topic("up/status"),
                        "{\"online\":false}".getBytes(UTF8), 1, true);
                c.connect(o);
                c.subscribe(topic("down/cmd"), 1);
                c.subscribe(topic("down/rpc"), 1);
                mClient = c;
                mConnected = true;
                backoff = 1000;
                publishRaw(topic("up/hello"), helloJson().toString(), 1, false);
                publishRaw(topic("up/status"),
                        "{\"online\":true,\"ts\":" + (System.currentTimeMillis() / 1000) + "}",
                        1, true);
                Log.i(TAG, "connected " + mUrl);
                long lastBeat = System.currentTimeMillis();
                while (mRunning && c.isConnected()) {
                    sleepMs(1000);
                    /* 心跳：刷新云端 presence 与能力 manifest 的 TTL（MQTT keepalive 不算上行消息）。 */
                    long now = System.currentTimeMillis();
                    if (now - lastBeat >= 30000) {
                        lastBeat = now;
                        publishRaw(topic("up/status"),
                                "{\"online\":true,\"ts\":" + (now / 1000) + "}",
                                1, true);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "connect: " + t.getMessage());
            } finally {
                mConnected = false;
                mClient = null;
                if (c != null) {
                    try {
                        if (c.isConnected()) c.disconnect();
                        c.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (!mRunning) break;
            sleepMs(backoff);
            backoff = Math.min(backoff * 2, 30000);
        }
    }

    private JSONObject helloJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "hello");
            o.put("proc", "main");
            o.put("pid", Process.myPid());
            o.put("device", mDevice);
            o.put("tenant", mTenant);
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("model", Build.MODEL);
            o.put("abi", Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                    ? Build.SUPPORTED_ABIS[0] : "");
            o.put("ops_version", "v2");
            o.put("ops", opsManifest());
            try {
                PackageInfo pi = mCtx.getPackageManager()
                        .getPackageInfo(mCtx.getPackageName(), 0);
                o.put("ver", pi.versionName == null ? "" : pi.versionName);
                o.put("vercode", pi.versionCode);
            } catch (Throwable ignored) {
            }
            try {
                String t = com.sanbuff.sdk.ai.platform.NativeTransport.nativeListTargets();
                o.put("targets", new JSONArray(t == null ? "[]" : t));
            } catch (Throwable ignored) {
                o.put("targets", new JSONArray());
            }
        } catch (Throwable ignored) {
        }
        return o;
    }

    private String topic(String tail) {
        return PREFIX + "/" + mTenant + "/" + mDevice + "/" + tail;
    }

    /** 端侧声明的工具清单：云端只按此校验/转发，不在云端另维护一套能力集。 */
    private JSONArray opsManifest() {
        JSONArray a = new JSONArray();
        addOp(a, "dump");
        addOp(a, "probe");
        addOp(a, "kbsearch", "query", "kind?");
        addOp(a, "memsearch", "query", "layer?");
        addOp(a, "click", "node");
        addOp(a, "type", "node", "text");
        addOp(a, "swipe", "x1", "y1", "x2", "y2", "ms?");
        addOp(a, "back");
        addOp(a, "vopen", "package", "profile?");
        addOp(a, "suicide");
        addOp(a, "js", "code");
        addOp(a, "lua", "code");
        addOp(a, "luaskill", "path", "args?");
        addOp(a, "realmaps", "filter?");
        addOp(a, "artifact", "name", "data");
        try {
            JSONObject qo = new JSONObject();
            qo.put("op", "quickmenu");
            qo.put("description", "本地快捷菜单数据库（按屏幕指纹匹配当前页，不请求云端）。cmd: list | get <名> | del <名> | fp [目标] | save <json> | bind <技能名> [args]。用户要求“把当前页面/操作加入快捷菜单”时使用：quickmenu save {\"name\":\"<技能名>\",\"label\":\"显示名\",\"platform\":\"virtual\",\"lang\":\"lua\",\"code\":\"<Lua/JS技能脚本>\",\"args\":\"...\"} 一次完成技能脚本写入 + 条目保存，并自动绑定当前前景虚拟目标屏幕指纹；只更新已有技能条目时省略 code（或 quickmenu bind <技能名> [args]）");
            JSONObject qs = new JSONObject();
            qs.put("type", "object");
            JSONObject qp = new JSONObject();
            JSONObject qc = new JSONObject();
            qc.put("type", "string");
            qc.put("description", "quickmenu 子命令串，如 list / fp / bind <技能名> / save {\"name\":\"...\",\"label\":\"...\",\"platform\":\"virtual\",\"lang\":\"lua\",\"code\":\"<脚本>\"}");
            qp.put("cmd", qc);
            qs.put("properties", qp);
            qs.put("required", new JSONArray().put("cmd"));
            qo.put("input_schema", qs);
            a.put(qo);
        } catch (Throwable ignored) {
        }
        try {
            JSONObject bo = new JSONObject();
            bo.put("op", "browser");
            bo.put("description", "操作端侧内置浏览器（需先进入 AI 助手页/浏览器页）：cmd 支持 goto <url> / clicktext <文本> / click <x> <y> / type <css选择器> <文本> / scroll <像素|down|up> / scrollinto <文本> / back / waitfor <文本> / text <css选择器> / js <代码> / fetchurl <url> [maxBytes] / probe / waitidle；可多次调用逐步检索网页并用 mcp__plugin__material.import_url 下载素材");
            JSONObject bs = new JSONObject();
            bs.put("type", "object");
            JSONObject bp = new JSONObject();
            JSONObject bc = new JSONObject();
            bc.put("type", "string");
            bc.put("description", "BrowserAgent 命令串，如 goto https://... / clicktext 登录");
            bp.put("cmd", bc);
            bs.put("properties", bp);
            bs.put("required", new JSONArray().put("cmd"));
            bo.put("input_schema", bs);
            a.put(bo);
        } catch (Throwable ignored) {
        }
        /* 已启用且 expose 含 llm 的 Lua 插件工具：连说明/schema 一起上报，供云端凭此拼 LLM 提示词 */
        try {
            String raw = com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeListTools(true);
            if (raw != null && !raw.isEmpty()) {
                JSONObject root = new JSONObject(raw);
                JSONArray tools = root.optJSONArray("tools");
                for (int i = 0; tools != null && i < tools.length(); i++) {
                    JSONObject t = tools.optJSONObject(i);
                    if (t == null) continue;
                    String name = t.optString("name", "");
                    if (name.isEmpty()) continue;
                    JSONObject o = new JSONObject();
                    o.put("op", "mcp__plugin__" + name);
                    o.put("description", t.optString("description", ""));
                    JSONObject schema = t.optJSONObject("input_schema");
                    if (schema != null) o.put("input_schema", schema);
                    JSONArray ar = new JSONArray();
                    JSONObject props = schema == null ? null : schema.optJSONObject("properties");
                    if (props != null) {
                        JSONArray ns = props.names();
                        for (int j = 0; ns != null && j < ns.length(); j++) ar.put(ns.optString(j));
                    }
                    o.put("args", ar);
                    a.put(o);
                }
                /* 插件自带文档（manifest docs）：作为只读信息条目上报，供云端拼入提示词 */
                JSONArray docs = root.optJSONArray("docs");
                for (int i = 0; docs != null && i < docs.length(); i++) {
                    JSONObject dd = docs.optJSONObject(i);
                    if (dd == null) continue;
                    String plugin = dd.optString("plugin", "");
                    String text = dd.optString("text", "");
                    if (plugin.isEmpty() || text.isEmpty()) continue;
                    JSONObject o = new JSONObject();
                    o.put("op", "mcp__plugin__docs." + plugin);
                    o.put("doc", true);
                    o.put("description", "插件文档[" + plugin + "]（只读参考，不是可调用工具）：" + text);
                    o.put("args", new JSONArray());
                    a.put(o);
                }
            }
        } catch (Throwable ignored) {
        }
        /* 进程内 DEX 插件工具（expose 含 llm）同样上报 */
        try {
            JSONArray dexTools = com.sanbuff.vdesk.plugin.DexPluginTools.llmTools(mCtx);
            for (int i = 0; dexTools != null && i < dexTools.length(); i++) {
                JSONObject t = dexTools.optJSONObject(i);
                if (t == null) continue;
                String name = t.optString("name", "");
                if (name.isEmpty()) continue;
                JSONObject o = new JSONObject();
                o.put("op", "mcp__plugin__" + name);
                o.put("description", t.optString("description", ""));
                JSONObject schema = t.optJSONObject("input_schema");
                if (schema != null) o.put("input_schema", schema);
                JSONArray ar = new JSONArray();
                JSONObject props = schema == null ? null : schema.optJSONObject("properties");
                if (props != null) {
                    JSONArray ns = props.names();
                    for (int j = 0; ns != null && j < ns.length(); j++) ar.put(ns.optString(j));
                }
                o.put("args", ar);
                a.put(o);
            }
            JSONArray dexDocs = com.sanbuff.vdesk.plugin.DexPluginTools.docs(mCtx);
            for (int i = 0; dexDocs != null && i < dexDocs.length(); i++) {
                JSONObject dd = dexDocs.optJSONObject(i);
                if (dd == null) continue;
                String plugin = dd.optString("plugin", "");
                String text = dd.optString("text", "");
                if (plugin.isEmpty() || text.isEmpty()) continue;
                JSONObject o = new JSONObject();
                o.put("op", "mcp__plugin__docs." + plugin);
                o.put("doc", true);
                o.put("description", "插件文档[" + plugin + "]（只读参考，不是可调用工具）：" + text);
                o.put("args", new JSONArray());
                a.put(o);
            }
        } catch (Throwable ignored) {
        }
        return a;
    }

    private static void addOp(JSONArray a, String op, String... args) {
        try {
            JSONObject o = new JSONObject();
            o.put("op", op);
            JSONArray ar = new JSONArray();
            for (String s : args) ar.put(s);
            o.put("args", ar);
            a.put(o);
        } catch (Throwable ignored) {
        }
    }

    private void publishRaw(String topic, String payload, int qos, boolean retain) {
        try {
            MqttClient c = mClient;
            if (c == null || !c.isConnected()) return;
            MqttMessage m = new MqttMessage(payload.getBytes(UTF8));
            m.setQos(qos);
            m.setRetained(retain);
            synchronized (mPubLock) {
                c.publish(topic, m);
            }
        } catch (Throwable t) {
            Log.w(TAG, "publish " + topic + ": " + t.getMessage());
        }
    }

    /* ---------------- 命令执行 ---------------- */

    private void onMessage(String topic, byte[] payload) {
        try {
            JSONObject o = new JSONObject(new String(payload, UTF8));
            if (topic.endsWith("/down/rpc")) {
                RpcWaiter w = mRpc.remove(o.optString("id", ""));
                if (w != null) {
                    w.reply = o;
                    w.latch.countDown();
                }
                return;
            }
            if (topic.endsWith("/down/cmd")) {
                mExec.execute(new CmdTask(this, o));
            }
        } catch (Throwable t) {
            Log.w(TAG, "onMessage: " + t);
        }
    }

    private void handleCommand(JSONObject in) {
        String id = in.optString("id", "");
        if (id.isEmpty()) return;
        String cached = cachedReply(id);
        if (cached != null) {
            publishRaw(topic("up/reply"), cached, 1, false);
            return;
        }
        long t0 = System.currentTimeMillis();
        String out;
        try {
            JSONObject args = in.optJSONObject("args");
            if (args == null) args = new JSONObject();
            String commandText = in.optString("cmd", "").trim();
            String target = in.optString("target", "").trim();
            /* 租用命令（grantee ≠ 设备属主）：只能操作授权 profile，不允许 p0。 */
            String grantee = in.optString("grantee", "").trim();
            String grantedProfile = in.optString("grant_profile", "").trim();
            String grantToken = in.optString("grant_token", "").trim();
            if (!grantee.isEmpty() && !grantee.equals(mTenant)) {
                if (target.isEmpty() || !target.equals(grantedProfile)
                        || !target.matches("p[1-9][0-9]*")) {
                    throw new IllegalArgumentException(
                            "rental target denied: " + target);
                }
                String cmdName = in.optString("cmd", "").trim();
                if ("vopen".equals(cmdName)) {
                    String p = args.optString("profile", "").trim();
                    if (!p.isEmpty() && !p.equals(grantedProfile)) {
                        throw new IllegalArgumentException(
                                "rental profile denied: " + p);
                    }
                }
                /* rental.run/stop 只验租约本身，具体命令由 loop 内按 allowed_cmds 逐条校验 */
                String grantCmd = ("rental.run".equals(cmdName)
                        || "rental.stop".equals(cmdName)) ? "" : cmdName;
                if (!com.sanbuff.vdesk.rental.RentalGrantVerifier.verify(
                        mCtx, grantToken, mDevice, grantee, target, grantCmd)) {
                    throw new IllegalArgumentException("rental grant invalid");
                }
            }
            if ("rental.run".equals(commandText)) {
                /* 租约 loop：云端只转发 goal，设备端本地跑 AgentLoop（RentalLoop） */
                String goalId = args.optString("goal_id", "").trim();
                String goalText = args.optString("goal", "").trim();
                if (goalId.isEmpty() || goalText.isEmpty())
                    throw new IllegalArgumentException("goal required");
                if (grantee.isEmpty() || grantedProfile.isEmpty()
                        || grantToken.isEmpty())
                    throw new IllegalArgumentException("rental grant required");
                com.sanbuff.vdesk.rental.RentalLoop.start(mCtx, mDevice, grantee,
                        grantedProfile, grantToken, goalId, goalText,
                        args.optInt("max_steps", 12),
                        args.optLong("deadline_ms", 300000));
                out = "OK started " + goalId;
            } else if ("rental.stop".equals(commandText)) {
                String goalId = args.optString("goal_id", "").trim();
                out = com.sanbuff.vdesk.rental.RentalLoop.cancel(goalId)
                        ? "OK stopping " + goalId : "OK no such goal";
            } else {
            if (commandText.isEmpty()) {
                throw new IllegalArgumentException("cmd required");
            }
            commandText = buildCommand(commandText, args, target);
            String key = null;
            if (!target.isEmpty()) {
                key = AgentRuntime.resolveTarget(target);
                /* 租用模式：target 可能只是 profile 名（如 p1），按 key 后缀匹配。 */
                if (key == null && target.matches("p\\d+")) {
                    String hit = null;
                    int n = 0;
                    for (String k : com.sanbuff.sdk.ai.agent.AgentTargets.keys()) {
                        if (k != null && k.endsWith("#" + target)) {
                            hit = k;
                            n++;
                        }
                    }
                    if (n == 1) key = hit;
                }
                /* 首次 vopen 前该 profile 还没起来，允许用 vopen 创建它。 */
                if (key == null && !commandText.startsWith("vopen ")) {
                    throw new IllegalArgumentException("target 不存在: " + target);
                }
            }
            com.sanbuff.vdesk.VDeskApp.ensureAgent();
            String lease = in.optString("lease", "");
            AgentAuth.set(AgentAuth.CLOUD, lease);
            try {
                String deny = com.sanbuff.vdesk.agent.VdeskAgentSecurity.check(commandText);
                if (deny != null) out = deny;
                else out = key == null || key.isEmpty()
                        ? AgentRuntime.exec(commandText)
                        : AgentRuntime.execOn(key, commandText);
            } finally {
                AgentAuth.clear();
            }
            if (out == null) out = "ERR null";
            }
        } catch (Throwable t) {
            out = "ERR " + t;
        }
        boolean ok = !out.startsWith("ERR");
        JSONObject rep = new JSONObject();
        try {
            rep.put("id", id);
            rep.put("status", ok ? "applied" : "failed");
            JSONObject result = new JSONObject();
            result.put("out", out);
            rep.put("result", result);
            rep.put("timing_ms", System.currentTimeMillis() - t0);
            if (!ok) rep.put("error_code", "exec");
        } catch (Throwable ignored) {
        }
        String json = rep.toString();
        cacheReply(id, json);
        publishRaw(topic("up/reply"), json, 1, false);
    }

    /** 统一命令：cmd 名就是端侧命令名，参数保持结构化，在这里拼成内部命令串。 */
    private static String buildCommand(String cmd, JSONObject a,
                                       String targetHint) throws Exception {
        if (cmd != null && cmd.startsWith("mcp__plugin__")) {
            /* 插件工具：走端侧 MCP 调用路径（args 原样 JSON） */
            return "mcpcall " + cmd + " " + a.toString();
        }
        if ("dump".equals(cmd)) return "dump";
        if ("probe".equals(cmd)) return "probe";
        if ("kbsearch".equals(cmd)) return "kbsearch " + a.getString("query");
        if ("memsearch".equals(cmd)) {
            String q = a.getString("query");
            String layer = a.optString("layer", "").trim();
            return layer.isEmpty() ? "memsearch " + q : "memsearch " + layer + "::" + q;
        }
        if ("click".equals(cmd)) return "click " + a.getInt("node");
        if ("type".equals(cmd)) return "type " + a.getInt("node") + " " + a.getString("text");
        if ("swipe".equals(cmd)) {
            StringBuilder sb = new StringBuilder("swipe ");
            sb.append(a.getInt("x1")).append(' ').append(a.getInt("y1")).append(' ')
                    .append(a.getInt("x2")).append(' ').append(a.getInt("y2"));
            if (a.has("ms")) sb.append(' ').append(a.getInt("ms"));
            return sb.toString();
        }
        if ("back".equals(cmd)) return "back";
        if ("vopen".equals(cmd)) {
            String pkg = a.getString("package");
            String profile = a.optString("profile", "").trim();
            if (profile.isEmpty() && targetHint != null) {
                String th = targetHint.trim();
                int h = th.indexOf('#');
                if (h >= 0) profile = th.substring(h + 1).trim();
                else if (th.matches("p\\d+")) profile = th;
            }
            return profile.isEmpty() ? "vopen " + pkg : "vopen " + pkg + " " + profile;
        }
        if ("suicide".equals(cmd)) return "suicide";
        if ("js".equals(cmd)) return "js " + a.getString("code");
        if ("lua".equals(cmd)) return "lua " + a.getString("code");
        if ("realmaps".equals(cmd)) {
            String f = a.optString("filter", "").trim();
            return f.isEmpty() ? "realmaps" : "realmaps " + f;
        }
        if ("luaskill".equals(cmd)) {
            String path = a.getString("path");
            String extra = a.optString("args", "").trim();
            return extra.isEmpty() ? "luaskill " + path : "luaskill " + path + " " + extra;
        }
        if ("artifact".equals(cmd)) {
            return "artifact " + a.getString("name") + " " + a.optString("data", "");
        }
        if ("browser".equals(cmd)) {
            String bc = a.optString("cmd", "").trim();
            if (bc.isEmpty()) throw new IllegalArgumentException("browser 缺少参数 cmd");
            return "browser " + bc;
        }
        if ("quickmenu".equals(cmd)) {
            String qc = a.optString("cmd", "").trim();
            if (qc.isEmpty()) throw new IllegalArgumentException("quickmenu 缺少参数 cmd");
            return "quickmenu " + qc;
        }
        throw new IllegalArgumentException("unsupported cmd: " + cmd);
    }

    private synchronized String cachedReply(String id) {
        return mReplyCache.get(id);
    }

    private synchronized void cacheReply(String id, String json) {
        if (mReplyCache.put(id, json) == null) mReplyOrder.addLast(id);
        while (mReplyOrder.size() > REPLY_CACHE) {
            String old = mReplyOrder.pollFirst();
            if (old != null) mReplyCache.remove(old);
        }
    }

    /* ---------------- 设备 → 云端 RPC（供后续能力委托） ---------------- */

    /** 插件启用状态/列表变化后重发 hello，让云端刷新能力清单（含插件工具说明）。 */
    public static void republishHello() {
        DiagMqtt d = sInstance;
        if (d == null || !d.mConnected) return;
        d.publishRaw(d.topic("up/hello"), d.helloJson().toString(), 1, false);
    }

    /** 租赁 loop 进度/终态上报（up/rentprog）：{goal_id, seq, event, payload|ok/result/error}。 */
    public static boolean publishRentalProg(JSONObject payload) {
        DiagMqtt d = sInstance;
        if (d == null || payload == null) return false;
        try {
            d.publishRaw(d.topic("up/rentprog"), payload.toString(), 1, false);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 上报出租状态（up/rental）；MQTT 未连接时静默丢弃，恢复后由浮窗周期重发。 */
    public static void publishRental(JSONObject payload) {
        DiagMqtt d = sInstance;
        if (d == null || !d.mConnected || payload == null) return;
        d.publishRaw(d.topic("up/rental"), payload.toString(), 1, false);
    }

    /** 调用云端能力（如 vector.search）。阻塞调用方，需在后台线程使用。 */
    public static JSONObject callCloud(String method, JSONObject params, long timeoutMs) {
        DiagMqtt d = sInstance;
        if (d == null) return rpcError("mqtt not started");
        return d.rpc(method, params, timeoutMs);
    }

    private JSONObject rpc(String method, JSONObject params, long timeoutMs) {
        if (!mConnected) return rpcError("mqtt not connected");
        String id = "rpc_" + UUID.randomUUID().toString().replace("-", "");
        RpcWaiter w = new RpcWaiter();
        mRpc.put(id, w);
        JSONObject req = new JSONObject();
        try {
            req.put("id", id);
            req.put("method", method);
            req.put("params", params == null ? new JSONObject() : params);
        } catch (Throwable t) {
            mRpc.remove(id);
            return rpcError(String.valueOf(t));
        }
        publishRaw(topic("up/rpc"), req.toString(), 1, false);
        try {
            if (!w.latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                return rpcError("timeout");
            }
            JSONObject rep = w.reply;
            return rep == null ? rpcError("no reply") : rep;
        } catch (InterruptedException e) {
            return rpcError("interrupted");
        } finally {
            mRpc.remove(id);
        }
    }

    private static JSONObject rpcError(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg);
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static final class RpcWaiter {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile JSONObject reply;
    }

    private static final class Runner implements Runnable {
        private final DiagMqtt m;
        Runner(DiagMqtt m) { this.m = m; }
        @Override public void run() { m.connectLoop(); }
    }

    private static final class CmdTask implements Runnable {
        private final DiagMqtt m;
        private final JSONObject in;
        CmdTask(DiagMqtt m, JSONObject in) { this.m = m; this.in = in; }
        @Override public void run() { m.handleCommand(in); }
    }

    private static final class Callbacks implements MqttCallback {
        private final DiagMqtt m;
        Callbacks(DiagMqtt m) { this.m = m; }
        @Override public void connectionLost(Throwable cause) {
            Log.w(TAG, "connectionLost: " + cause);
        }
        @Override public void messageArrived(String topic, MqttMessage message) {
            m.onMessage(topic, message.getPayload());
        }
        @Override public void deliveryComplete(IMqttDeliveryToken token) {
        }
    }

    private static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}

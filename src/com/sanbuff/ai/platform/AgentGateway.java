package com.sanbuff.ai.platform;

import android.content.Context;
import android.util.Log;

import com.sanbuff.ai.agent.AgentHost;
import com.sanbuff.ai.agent.AgentLog;
import com.sanbuff.ai.agent.AgentRuntime;
import com.sanbuff.ai.agent.AgentSkillServer;
import com.sanbuff.ai.agent.HttpAgentTransport;
import com.sanbuff.ai.agent.McpManager;

/**
 * 主进程 agent 网关：native HTTP server（127.0.0.1 随机端口 + token），
 * agent 层只通过它跟设备交互。
 */
public final class AgentGateway {
    private static final String TAG = "AgentGw";
    private static final String PORT_FILE = "agent_gateway.port";

    private static final class AndroidSink implements AgentLog.Sink {
        @Override
        public void e(String tag, String msg) {
            Log.e(tag, msg);
        }

        @Override
        public void i(String tag, String msg) {
            Log.i(tag, msg);
        }

        @Override
        public void w(String tag, String msg) {
            Log.w(tag, msg);
        }
    }

    /** 启动网关并把 HTTP 传输装进 agent 层。宿主能力由调用方注入。返回端口；失败返回 0。 */
    public static synchronized int start(Context ctx, AgentHost host,
                                         BrowserHost browser, AppDirectory apps) {
        if (nativeRunning() == 1) return 0;
        if (host == null || browser == null || apps == null)
            throw new IllegalArgumentException("AgentHost/BrowserHost/AppDirectory 未注入");
        AgentLog.install(new AndroidSink());

        java.io.File pf = new java.io.File(ctx.getFilesDir(), PORT_FILE);
        if (pf.exists() && !pf.delete()) Log.w(TAG, "旧端口文件删不掉: " + pf);

        AgentRuntime.installSkillStore(new SqliteSkillStore(ctx));
        AgentRuntime.installTaskStore(new SqliteTaskStore(ctx));
        AgentRuntime.installMemoryStore(new SqliteMemoryStore(ctx));

        try {
            AgentRuntime.installMcp(McpManager.load(
                    new java.io.File(ctx.getFilesDir(), "mcp_servers.json")));
        } catch (Throwable t) {
            Log.e(TAG, "加载 mcp_servers.json 失败: " + t);
        }
        AgentTargets.installAppDirectory(apps);
        AgentHostBridge bridge = new AgentHostBridge(ctx, host, browser);
        int port = nativeStart(pf.getAbsolutePath(), bridge);
        if (port <= 0) {
            Log.e(TAG, "网关启动失败");
            return 0;
        }
        AgentRuntime.installTransport(
                HttpAgentTransport.fromPortFile(pf.getAbsolutePath()));
        installSkillFetcher(ctx);
        installInstrSecret(ctx);
        Log.i(TAG, "agent gateway 已就绪 port=" + port);
        return port;
    }

    /** 旁路来源：外部 files/agent_source.json 优先；否则用本进程 agent skill API。 */
    private static void installSkillFetcher(Context ctx) {
        AgentSkillServer.Info api = AgentSkillServer.start();
        if (api != null) {
            try {
                java.io.File pf = new java.io.File(ctx.getFilesDir(), "agent_api.port");
                java.io.FileOutputStream out = new java.io.FileOutputStream(pf);
                out.write(("port=" + api.port + "\ntoken=" + api.token + "\n").getBytes("UTF-8"));
                out.close();
            } catch (Throwable t) {
                Log.w(TAG, "写 agent_api.port 失败: " + t);
            }
        }
        java.io.File f = new java.io.File(ctx.getFilesDir(), "agent_source.json");
        if (!f.exists()) {
            if (api != null) {
                AgentRuntime.installFetcher(new HttpSkillFetcher(api.baseUrl(), api.token));
                Log.i(TAG, "skill fetcher = 本进程 " + api.baseUrl());
            }
            return;
        }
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
            org.json.JSONObject o = new org.json.JSONObject(new String(b, 0, n, "UTF-8"));
            String base = o.optString("baseUrl", "");
            if (base.isEmpty()) {
                Log.w(TAG, "agent_source.json 缺 baseUrl，跳过");
                return;
            }
            String token = o.optString("token", "");
            AgentRuntime.installFetcher(new HttpSkillFetcher(base, token));
            /* 同一个云端 base：系统提示词 + 技能授权（/prompt、/iam/skills）。 */
            AgentRuntime.installCloud(new HttpAgentCloud(base, token));
            Log.i(TAG, "skill fetcher = " + base + "；cloud(prompt/iam) 已接入");
        } catch (Throwable t) {
            Log.e(TAG, "读 agent_source.json 失败: " + t);
        }
    }

    /** 登录/换 token 后重新装载 skill fetcher 与云端能力（主进程调用）。 */
    public static synchronized void refreshCloud(Context ctx) {
        installSkillFetcher(ctx);
        Log.i(TAG, "cloud 配置已刷新");
    }

    /** 指令签名密钥：agent_source.json 的 secret 优先，否则 files/instr_secret，缺省生成。 */
    private static void installInstrSecret(Context ctx) {
        String secret = "";
        try {
            java.io.File src = new java.io.File(ctx.getFilesDir(), "agent_source.json");
            if (src.exists()) {
                java.io.FileInputStream in = new java.io.FileInputStream(src);
                byte[] b = new byte[(int) src.length()];
                int n = 0, r;
                while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
                in.close();
                org.json.JSONObject o = new org.json.JSONObject(new String(b, 0, n, "UTF-8"));
                secret = o.optString("secret", "");
            }
        } catch (Throwable ignored) {
        }
        if (secret.isEmpty()) {
            java.io.File f = new java.io.File(ctx.getFilesDir(), "instr_secret");
            try {
                if (f.exists()) {
                    java.io.FileInputStream in = new java.io.FileInputStream(f);
                    byte[] b = new byte[(int) f.length()];
                    int n = in.read(b);
                    in.close();
                    secret = new String(b, 0, Math.max(0, n), "UTF-8").trim();
                }
            } catch (Throwable ignored) {
            }
            if (secret.isEmpty()) {
                byte[] rnd = new byte[16];
                new java.security.SecureRandom().nextBytes(rnd);
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < rnd.length; i++)
                    sb.append(String.format("%02x", rnd[i] & 0xff));
                secret = sb.toString();
                try {
                    java.io.FileOutputStream out =
                            new java.io.FileOutputStream(new java.io.File(ctx.getFilesDir(), "instr_secret"));
                    out.write(secret.getBytes("UTF-8"));
                    out.close();
                } catch (Throwable t) {
                    Log.w(TAG, "写 instr_secret 失败: " + t);
                }
            }
        }
        AgentRuntime.installInstrSecret(secret);
        Log.i(TAG, "instruction signing enabled");
    }

    public static synchronized void stop() {
        nativeStop();
    }

    private static native int nativeStart(String portFile, Object bridge);

    private static native void nativeStop();

    private static native int nativeRunning();

    private AgentGateway() {
    }
}

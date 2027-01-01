package com.sanbuff.vdesk.agent;

import com.sanbuff.vdesk.VDeskApp;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import com.sanbuff.sdk.ai.agent.AgentRuntime;
import com.sanbuff.sdk.ai.platform.AgentController;

/**
 * agent 调试通道（exported）：
 *   1) 带控制器 binder 启动虚拟目标（目标进程注册执行器）；
 *   2) 向已注册执行器下发命令，结果写 files/agent_cmd.json。
 *
 * adb：
 *   am broadcast -n com.sanbuff.vdesk/.AgentChannelReceiver -a com.sanbuff.vdesk.AGENT_CHAN_TEST \
 *     --es TARGET_PACKAGE <pkg> --es TARGET_APK <apk> \
 *     --es TARGET_APP_CLASS <appClass> --es TARGET_NATIVE_DIR <ndir> \
 *     --es TARGET_PROFILE p2
 *   am broadcast -n com.sanbuff.vdesk/.AgentChannelReceiver -a com.sanbuff.vdesk.AGENT_CHAN_TEST --es cmd dump
 *   adb exec-out run-as com.sanbuff.vdesk cat files/agent_cmd.json
 */
public class AgentChannelReceiver extends BroadcastReceiver {
    public static final String ACTION = "com.sanbuff.vdesk.AGENT_CHAN_TEST";

    @Override
    public void onReceive(Context ctx, Intent in) {
        /* 指令通道也需要网关（transports/stores 在 AgentGateway.start 里装）。 */
        VDeskApp.ensureAgent();
        String cmd = in.getStringExtra("cmd");
        if (cmd == null) {
            String file = in.getStringExtra("cmdfile");
            if (file != null) {
                cmd = readText(ctx, file);
                if (cmd == null) {
                    Log.e("AgentHub", "读不到 cmdfile=" + file);
                    return;
                }
            }
        }
        if (cmd != null) {
            /* 执行器可能在目标还没注册好时被调用（返回 ERR no executor），先当探针用。 */
            new Thread(new CmdWorker(ctx.getApplicationContext(), goAsync(), cmd)).start();
            return;
        }

        String pkg = in.getStringExtra("TARGET_PACKAGE");
        if (pkg == null || pkg.isEmpty()) {
            Log.e("AgentHub", "缺少 TARGET_PACKAGE");
            return;
        }
        String stub = in.getStringExtra("STUB_ACTIVITY");
        if (stub == null || stub.isEmpty()) stub = "com.sanbuff.sdk.stub.StubActivity";

        Intent i = new Intent();
        i.setComponent(new ComponentName("com.sanbuff.vdesk", stub));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        i.putExtra("TARGET_PACKAGE", pkg);
        i.putExtra("TARGET_APK", in.getStringExtra("TARGET_APK"));
        i.putExtra("TARGET_APP_CLASS", in.getStringExtra("TARGET_APP_CLASS"));
        i.putExtra("TARGET_NATIVE_DIR", in.getStringExtra("TARGET_NATIVE_DIR"));
        i.putExtra("TARGET_PROFILE", in.getStringExtra("TARGET_PROFILE"));
        int floatMode = in.getIntExtra("TARGET_FLOAT_MODE", 0);
        if (floatMode != 0) i.putExtra("TARGET_FLOAT_MODE", floatMode);
        /* Intent 没有 IBinder 重载 ⇒ 用 Bundle.putBinder 兜一层（引擎侧对应读 Bundle）。 */
        i.putExtra(AgentController.EXTRA_BUNDLE, AgentController.makeBundle());
        try {
            ctx.startActivity(i);
            Log.e("AgentHub", "已带 controller binder 启动 " + pkg + "（" + stub + "）");
        } catch (Throwable t) {
            Log.e("AgentHub", "启动失败: " + t);
        }
    }

    /** 命令脚本从 files/<name> 读（adb 传复杂 JS 时避免 shell 引号问题）。 */
    static String readText(Context c, String name) {
        if (name == null || name.contains("/") || name.contains("..")) return null;
        try {
            java.io.File f = new java.io.File(c.getFilesDir(), name);
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            in.close();
            return new String(b, 0, off, "UTF-8").trim();
        } catch (Throwable t) {
            Log.e("AgentHub", "readText " + name + " 失败: " + t);
            return null;
        }
    }

    static void writeFile(Context c, String name, String text) {
        try {
            FileOutputStream f = new FileOutputStream(new File(c.getFilesDir(), name));
            f.write(text.getBytes("UTF-8"));
            f.close();
        } catch (Throwable t) {
            Log.e("AgentHub", "写 " + name + " 失败: " + t);
        }
    }

    /** 命令执行体（goAsync 的工作线程）。d8 约束：静态嵌套类。 */
    private static final class CmdWorker implements Runnable {
        private final Context mCtx;
        private final PendingResult mPr;
        private final String mCmd;

        CmdWorker(Context ctx, PendingResult pr, String cmd) {
            mCtx = ctx;
            mPr = pr;
            mCmd = cmd;
        }

        @Override
        public void run() {
            String out;
            try {
                /* 后台线程没有 thread-local 目标：显式对已注册目标执行（否则会按 browser 路由）。 */
                String key = "";
                try {
                    String js = com.sanbuff.sdk.ai.platform.NativeTransport.nativeListTargets();
                    org.json.JSONArray a = new org.json.JSONArray(js == null ? "[]" : js);
                    if (a.length() > 0) key = a.getString(0);
                } catch (Throwable ignored) { }
                String deny = VdeskAgentSecurity.check(mCmd);
                out = deny != null ? deny
                        : (key.isEmpty() ? AgentRuntime.exec(mCmd) : AgentRuntime.execOn(key, mCmd));
                if (out == null) out = "ERR no result";
            } catch (Throwable t) {
                out = "ERR " + t;
            }
            writeFile(mCtx, "agent_cmd.json", out);
            Log.e("AgentHub", "cmd=" + mCmd + " -> "
                    + (out.length() > 200 ? out.substring(0, 200) + "..." : out));
            if (mPr != null) mPr.finish();
        }
    }
}

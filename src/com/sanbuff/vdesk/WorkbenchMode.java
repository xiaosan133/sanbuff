package com.sanbuff.vdesk;

import com.sanbuff.vdesk.media.ProjectionHolder;
import com.sanbuff.vdesk.rtc.PcWorkbenchActivity;
import com.sanbuff.vdesk.rtc.PcWorkbenchService;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/** 工作台模式：手机虚拟屏 / PC 镜像（display 0），两者互斥。
 *
 *  只负责"状态 + 互斥收尾"，具体链路由各自入口管理：
 *   - 进 PC：先停手机嵌入（ProjectionHolder），PC 服务由 PcWorkbenchActivity 拉起；
 *   - 回手机：PcWorkbenchService.stop()，嵌入等 AI 页重新进入时按需重建。
 *  PC 依赖 MediaProjection token（不能持久化），进程重启后一律回到 PHONE。
 *  注：本项目 d8 对 enum 会内部崩溃，模式用 int 常量表示。 */
public final class WorkbenchMode {
    private static final String TAG = "WorkbenchMode";
    private static final String FILE = "workbench_mode.json";

    public static final int PHONE = 0;
    public static final int PC = 1;

    public interface Listener {
        void onModeChanged(int from, int to);
    }

    private static final List<Listener> sListeners = new ArrayList<Listener>();
    private static int sMode = PHONE;

    private WorkbenchMode() {}

    public static synchronized int get() {
        return sMode;
    }

    public static synchronized boolean isPc() {
        return sMode == PC;
    }

    public static synchronized void addListener(Listener l) {
        if (l != null && !sListeners.contains(l)) sListeners.add(l);
    }

    public static synchronized void removeListener(Listener l) {
        sListeners.remove(l);
    }

    /** 进入手机模式：停 PC 服务（共享投影保留供录屏/下次复用）。 */
    public static void enterPhone(Context ctx) {
        PcWorkbenchService.stop(ctx);
        setMode(ctx, PHONE);
    }

    /** 进入 PC 模式（复用共享投影）。 */
    public static void enterPc(Context ctx) {
        setMode(ctx, PC);
    }

    private static synchronized void setMode(Context ctx, int to) {
        int from = sMode;
        if (from == to) return;
        sMode = to;
        persist(ctx, to);
        Log.i(TAG, "工作台模式 " + (from == PC ? "PC" : "PHONE")
                + " -> " + (to == PC ? "PC" : "PHONE"));
        for (Listener l : new ArrayList<Listener>(sListeners)) {
            try {
                l.onModeChanged(from, to);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 读上次模式：PC 需要重新授权，因此恢复时一律回到 PHONE。 */
    public static synchronized void restore(Context ctx) {
        File f = new File(ctx.getFilesDir(), FILE);
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            in.close();
            JSONObject o = new JSONObject(new String(b, 0, n, "UTF-8"));
            if ("pc".equals(o.optString("mode", ""))) {
                Log.i(TAG, "上次是 PC 模式，需重新授权；当前回到 PHONE");
            }
        } catch (Throwable ignored) {
        }
        sMode = PHONE;
    }

    private static void persist(Context ctx, int mode) {
        try {
            JSONObject o = new JSONObject();
            o.put("mode", mode == PC ? "pc" : "phone");
            o.put("at", System.currentTimeMillis() / 1000L);
            File f = new File(ctx.getFilesDir(), FILE);
            File tmp = new File(f.getPath() + ".tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(o.toString().getBytes("UTF-8"));
            } finally {
                out.close();
            }
            if (!tmp.renameTo(f)) {
                f.delete();
                tmp.renameTo(f);
            }
        } catch (Throwable t) {
            Log.w(TAG, "写模式失败: " + t);
        }
    }
}

package com.sanbuff.vdesk.diagnostic;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 远程诊断通道配置（中继调试用）。
 *
 * 主配置：files/diag/ws.json
 *   {
 *     "urls": ["wss://relay/a", "wss://relay/b"],   // 也兼容 "url": "wss://..."
 *     "token": "...",                                // Authorization: Bearer
 *     "heartbeat": 20,                               // 秒，缺省 20
 *     "reconnectMinMs": 1000,                         // 缺省 1000
 *     "reconnectMaxMs": 30000                         // 缺省 30000
 *   }
 * 上次成功的入口会缓存到 files/diag/last_good.json；主配置缺失/损坏时用它兜底。
 *
 * 所有字段都可运行期改：文件 mtime 变化 → 连接层主动重连（见 RemoteDiag）。
 */
final class DiagConfig {
    private static final String TAG = "VDeskDiag";
    private static final String DIR = "diag";
    private static final String FILE = "ws.json";
    private static final String GOOD = "last_good.json";

    final List<String> urls;
    final String token;
    final int heartbeatSec;
    final int reconnectMinMs;
    final int reconnectMaxMs;
    final long mtime;

    private final File mFile;
    private int mNext;

    private DiagConfig(List<String> urls, String token, int hb, int minMs, int maxMs,
                       long mtime, File file) {
        this.urls = urls;
        this.token = token == null ? "" : token;
        this.heartbeatSec = hb;
        this.reconnectMinMs = minMs;
        this.reconnectMaxMs = maxMs;
        this.mtime = mtime;
        this.mFile = file;
    }

    static File mainFile(Context ctx) {
        return new File(new File(ctx.getFilesDir(), DIR), FILE);
    }

    private static File goodFile(Context ctx) {
        return new File(new File(ctx.getFilesDir(), DIR), GOOD);
    }

    /** 读配置：主配置优先，缺失/非法时回退 last_good；都没有返回 null（= 不启用）。 */
    static DiagConfig load(Context ctx) {
        File f = mainFile(ctx);
        DiagConfig c = parse(f, f.exists() ? f.lastModified() : 0);
        if (c != null) return c;
        File g = goodFile(ctx);
        return parse(g, 0);     /* 兜底配置不参与 mtime 变更检测 */
    }

    private static DiagConfig parse(File f, long mtime) {
        if (f == null || !f.exists()) return null;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] b = new byte[(int) Math.min(f.length(), 32768)];
            int n = in.read(b);
            if (n <= 0) return null;
            JSONObject o = new JSONObject(new String(b, 0, n, "UTF-8"));
            List<String> urls = new ArrayList<>();
            JSONArray arr = o.optJSONArray("urls");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String u = arr.optString(i, "").trim();
                    if (!u.isEmpty()) urls.add(u);
                }
            }
            String one = o.optString("url", "").trim();
            if (!one.isEmpty()) urls.add(one);
            if (urls.isEmpty()) return null;
            int hb = o.optInt("heartbeat", 20);
            if (hb < 5) hb = 5;
            if (hb > 300) hb = 300;
            int minMs = o.optInt("reconnectMinMs", 1000);
            int maxMs = o.optInt("reconnectMaxMs", 30000);
            if (minMs < 200) minMs = 200;
            if (maxMs < minMs) maxMs = minMs;
            return new DiagConfig(urls, o.optString("token", ""), hb, minMs, maxMs, mtime, f);
        } catch (Throwable t) {
            Log.w(TAG, "解析配置失败 " + f.getName() + ": " + t);
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    /** 按需临时连接用的配置（不读/不写文件，固定单 URL）。 */
    static DiagConfig once(String url, int heartbeatSec) {
        List<String> urls = new ArrayList<>();
        urls.add(url);
        int hb = Math.max(5, Math.min(heartbeatSec, 300));
        return new DiagConfig(urls, "", hb, 1000, 5000, 0, null);
    }

    /** 轮转端点（一次连接尝试用一个）。 */
    String nextUrl() {
        String u = urls.get(mNext % urls.size());
        mNext++;
        return u;
    }

    /** 记住本次成功入口，给下次冷启动/主配置丢失兜底。 */
    void markGood(Context ctx, String okUrl) {
        try {
            File g = goodFile(ctx);
            File d = g.getParentFile();
            if (d != null && !d.exists()) d.mkdirs();
            JSONObject o = new JSONObject();
            o.put("url", okUrl);
            o.put("token", token);
            o.put("heartbeat", heartbeatSec);
            File tmp = new File(g.getAbsolutePath() + ".tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(o.toString().getBytes("UTF-8"));
            out.close();
            if (!tmp.renameTo(g)) { g.delete(); tmp.renameTo(g); }
        } catch (Throwable ignored) {
        }
    }

    /** 主配置自载入后是否被改过（改了 → 断开重连，重新读配置）。 */
    boolean changed() {
        if (mtime <= 0 || mFile == null) return false;
        long now = mFile.exists() ? mFile.lastModified() : 0;
        return now != mtime;
    }
}

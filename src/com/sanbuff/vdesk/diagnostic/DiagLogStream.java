package com.sanbuff.vdesk.diagnostic;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * 流式 logcat（订阅式）：主进程起 `logcat -v time` 常驻进程，按 intervalMs 批量推
 * {"type":"log","sub":<id>,"lines":[...]}。
 *
 * 订阅：{"type":"subscribe","id":"s1","cmd":"logcat-stream","filter":"VDesk","intervalMs":1000}
 * 取消：{"type":"unsubscribe","id":"s1"}（或连接断开时全部停掉）
 *
 * filter 为子串过滤（空 = 全量）；单行截断 500 字符；每条消息最多 100 行。
 */
final class DiagLogStream {
    private static final String TAG = "VDeskDiag";
    private static final HashMap<String, S> STREAMS = new HashMap<>();

    static synchronized String start(RemoteDiag.WsConn ws, String id, String filter, int intervalMs) {
        if (id == null || id.isEmpty()) return "ERR need id";
        if (STREAMS.containsKey(id)) return "already:" + id;
        S s = new S(ws, id, filter == null ? "" : filter, intervalMs);
        STREAMS.put(id, s);
        s.start();
        return "streaming:" + id;
    }

    static synchronized void stop(String id) {
        S s = STREAMS.remove(id);
        if (s != null) s.close();
    }

    static synchronized void stopAll() {
        for (S s : STREAMS.values()) s.close();
        STREAMS.clear();
    }

    static final class S implements Runnable {
        private final RemoteDiag.WsConn mWs;
        private final String mId;
        private final String mFilter;
        private final int mIntervalMs;
        private volatile boolean mStop;
        private Process mP;

        S(RemoteDiag.WsConn ws, String id, String filter, int intervalMs) {
            mWs = ws; mId = id; mFilter = filter; mIntervalMs = intervalMs;
        }

        void start() {
            Thread t = new Thread(this, "diag-log-" + mId);
            t.setDaemon(true);
            t.start();
        }

        void close() {
            mStop = true;
            Process p = mP;
            if (p != null) try { p.destroy(); } catch (Throwable ignored) { }
        }

        @Override public void run() {
            try {
                mP = new ProcessBuilder("/system/bin/logcat", "-v", "time")
                        .redirectErrorStream(true).start();
                BufferedReader r = new BufferedReader(
                        new InputStreamReader(mP.getInputStream(), "UTF-8"));
                ArrayList<String> batch = new ArrayList<>();
                long last = System.currentTimeMillis();
                String line;
                while (!mStop && (line = r.readLine()) != null) {
                    if (line.length() > 500) line = line.substring(0, 500);
                    if (mFilter.isEmpty() || line.contains(mFilter)) batch.add(line);
                    long now = System.currentTimeMillis();
                    if (now - last >= mIntervalMs || batch.size() >= 100) {
                        flush(batch);
                        last = now;
                    }
                }
                flush(batch);
            } catch (Throwable t) {
                Log.w(TAG, "logstream " + mId + " 结束: " + t);
            } finally {
                Process p = mP;
                if (p != null) try { p.destroy(); } catch (Throwable ignored) { }
            }
        }

        private void flush(ArrayList<String> batch) {
            if (batch.isEmpty()) return;
            JSONArray arr = new JSONArray();
            for (String s : batch) arr.put(s);
            batch.clear();
            JSONObject o = new JSONObject();
            try {
                o.put("type", "log");
                o.put("sub", mId);
                o.put("lines", arr);
            } catch (Throwable ignored) { }
            if (!mWs.sendText(o.toString())) mStop = true;
        }
    }

    private DiagLogStream() {
    }
}

package com.sanbuff.vdesk.cloud;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 统一设备心跳服务：进程内所有心跳（presence / PC 工作台 / 后续插件）都向本服务
 * 注册并周期 ping，由本服务唯一一条线程按当前模式对外发心跳（account 20s 长轮询 /
 * PC 工作台 pair 30s），并合并各生产者按需提交的 extra 信息（普通心跳不带 extra）。
 * 服务同时监控各生产者的 ping 超时：超过 TTL 未 ping 自动判定失活并清理其 extra。
 */
public final class HeartbeatService {
    private static final String TAG = "Heartbeat";
    public static final String PC_WORKBENCH = "pc_workbench";

    public interface Listener {
        void onResponse(String source, JSONObject resp);
    }

    private static final class Producer {
        long ttlMs;
        long lastPing;
        boolean active;
        JSONObject extras;
        int gen;
    }

    private static HeartbeatService sInst;
    private final Context mApp;
    private final Object mLock = new Object();
    private final Map<String, Producer> mProducers = new HashMap<String, Producer>();
    private volatile Listener mListener;
    private Thread mThread;

    private HeartbeatService(Context c) {
        mApp = c.getApplicationContext();
    }

    public static HeartbeatService get(Context c) {
        synchronized (HeartbeatService.class) {
            if (sInst == null) sInst = new HeartbeatService(c);
        }
        sInst.ensureThread();
        return sInst;
    }

    public void setListener(Listener l) {
        mListener = l;
    }

    private synchronized void ensureThread() {
        if (mThread != null && mThread.isAlive()) return;
        mThread = new Thread(this::loop, "device-heartbeat");
        mThread.setDaemon(true);
        mThread.start();
    }

    private Producer producerLocked(String id) {
        Producer p = mProducers.get(id);
        if (p == null) {
            p = new Producer();
            mProducers.put(id, p);
        }
        return p;
    }

    /** 注册/激活一个内部生产者；ttlMs 为未 ping 判定失活的时限。 */
    public void register(String id, long ttlMs) {
        synchronized (mLock) {
            Producer p = producerLocked(id);
            p.ttlMs = Math.max(1000L, ttlMs);
            p.lastPing = System.currentTimeMillis();
            p.active = true;
        }
        kick();
    }

    /** 内部心跳：周期调用表示生产者仍存活。 */
    public void ping(String id) {
        synchronized (mLock) {
            Producer p = producerLocked(id);
            p.lastPing = System.currentTimeMillis();
            p.active = true;
        }
    }

    /** 提交待上报的 extra（按键合并；下一次成功心跳后清除，失败重试）。 */
    public void putExtras(String id, JSONObject extras) {
        if (extras == null) return;
        synchronized (mLock) {
            Producer p = producerLocked(id);
            if (p.extras == null) p.extras = new JSONObject();
            Iterator<String> it = extras.keys();
            while (it.hasNext()) {
                String k = it.next();
                try {
                    p.extras.put(k, extras.get(k));
                } catch (Throwable ignored) {
                }
            }
            p.gen++;
        }
        kick();
    }

    public void setExtra(String id, String key, Object value) {
        try {
            putExtras(id, new JSONObject().put(key, value));
        } catch (Throwable ignored) {
        }
    }

    public void clearExtras(String id) {
        synchronized (mLock) {
            Producer p = mProducers.get(id);
            if (p != null) {
                p.extras = null;
                p.gen++;
            }
        }
    }

    /** 注销生产者并立即清理其 extra；服务会自动切回默认心跳模式。 */
    public void unregister(String id) {
        synchronized (mLock) {
            Producer p = mProducers.get(id);
            if (p != null) {
                p.active = false;
                p.extras = null;
                p.gen++;
            }
        }
        kick();
    }

    public boolean isActive(String id) {
        synchronized (mLock) {
            Producer p = mProducers.get(id);
            return p != null && p.active
                    && System.currentTimeMillis() - p.lastPing <= p.ttlMs;
        }
    }

    private void kick() {
        synchronized (mLock) {
            mLock.notifyAll();
        }
    }

    private void monitor() {
        long now = System.currentTimeMillis();
        synchronized (mLock) {
            for (Map.Entry<String, Producer> e : mProducers.entrySet()) {
                Producer p = e.getValue();
                if (p.active && now - p.lastPing > p.ttlMs) {
                    p.active = false;
                    p.extras = null;
                    p.gen++;
                    Log.w(TAG, "内部心跳 " + e.getKey() + " 超过 " + p.ttlMs
                            + "ms 未 ping，已失活并清理 extra");
                }
            }
        }
    }

    private JSONObject snapshotExtras(Map<String, Integer> gens) {
        JSONObject merged = null;
        synchronized (mLock) {
            for (Map.Entry<String, Producer> e : mProducers.entrySet()) {
                Producer p = e.getValue();
                if (!p.active || p.extras == null || p.extras.length() == 0) continue;
                if (merged == null) merged = new JSONObject();
                Iterator<String> it = p.extras.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    try {
                        merged.put(k, p.extras.get(k));
                    } catch (Throwable ignored) {
                    }
                }
                gens.put(e.getKey(), p.gen);
            }
        }
        return merged;
    }

    /** 仅清除发送快照后未被改写的 extra，避免并发新写入被误清。 */
    private void ackExtras(Map<String, Integer> gens) {
        synchronized (mLock) {
            for (Map.Entry<String, Integer> e : gens.entrySet()) {
                Producer p = mProducers.get(e.getKey());
                if (p != null && p.gen == e.getValue()) p.extras = null;
            }
        }
    }

    private long waitCap(long desired) {
        long now = System.currentTimeMillis();
        long cap = desired;
        synchronized (mLock) {
            for (Producer p : mProducers.values()) {
                if (!p.active) continue;
                long rem = p.ttlMs - (now - p.lastPing);
                if (rem <= 0) return 0;
                if (rem < cap) cap = rem;
            }
        }
        return cap;
    }

    private void waitLocked(long ms) {
        if (ms <= 0) return;
        synchronized (mLock) {
            try {
                mLock.wait(ms);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private void loop() {
        while (true) {
            long sleepMs = 60000L;
            try {
                monitor();
                if (isActive(PC_WORKBENCH) && !PcPairStore.secret(mApp).isEmpty()) {
                    sleepMs = beatPair();
                } else if (!AuthStore.token(mApp).isEmpty()) {
                    sleepMs = beatAccount();
                } else {
                    sleepMs = 55000L;
                }
            } catch (Throwable t) {
                Log.w(TAG, "心跳循环异常: " + t);
                sleepMs = 5000L;
            }
            waitLocked(waitCap(sleepMs));
        }
    }

    private long beatPair() {
        Map<String, Integer> gens = new HashMap<String, Integer>();
        JSONObject extras = snapshotExtras(gens);
        JSONObject resp = PairClient.heartbeatRaw(mApp,
                PcPairStore.deviceId(mApp), PcPairStore.secret(mApp),
                PcPairStore.displayName(mApp), null, "pair", 0, extras);
        if (resp != null && resp.optBoolean("ok", false)) ackExtras(gens);
        return 30000L;
    }

    private long beatAccount() {
        if (FileHttpServer.runningPort() == 0) {
            String sr = FileHttpServer.start(mApp, 0);
            if (sr != null && sr.startsWith("ERR")) {
                Log.w(TAG, "FileHttpServer: " + sr);
            }
        }
        if (!PairClient.ensureRegistered(mApp, false)) return 55000L;
        String id = PcPairStore.deviceId(mApp);
        String sec = PcPairStore.secret(mApp);
        if (sec.isEmpty()) return 55000L;
        Map<String, Integer> gens = new HashMap<String, Integer>();
        JSONObject extras = snapshotExtras(gens);
        long t0 = System.currentTimeMillis();
        JSONObject resp = PairClient.heartbeatRaw(mApp, id, sec,
                PcPairStore.displayName(mApp), null, "account", 20, extras);
        long cost = System.currentTimeMillis() - t0;
        boolean hadTicket = false;
        if (resp != null) {
            if (resp.optBoolean("ok", false)) ackExtras(gens);
            hadTicket = resp.optBoolean("dsh_wake", false)
                    || !resp.optString("debug_ticket", "").isEmpty();
            Listener l = mListener;
            if (l != null) {
                try {
                    l.onResponse("account", resp);
                } catch (Throwable ignored) {
                }
            }
        }
        if (cost < 5000) return hadTicket ? 5000L : 55000L;
        return 0L;
    }
}

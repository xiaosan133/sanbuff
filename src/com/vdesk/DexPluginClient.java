package com.vdesk;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.util.Log;

import org.json.JSONObject;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** 宿主 → DEX 插件（独立安装 APK）的绑定与 Messenger(JSON) 调用。 */
public final class DexPluginClient {
    public static final String PKG = "com.vdesk.plugin.dex";
    public static final String ACTION = "com.vdesk.plugin.dex.BIND";
    public static final String SERVICE = "com.vdesk.plugin.dex.DexService";

    private static final String TAG = "DexClient";
    private static final Object LOCK = new Object();
    private static final Object CALL_LOCK = new Object();
    private static final BlockingQueue<String> RESP = new LinkedBlockingQueue<String>();

    private static Messenger sTo;
    private static HandlerThread sReplyThread;
    private static Handler sReplyHandler;
    private static String sVersion = "";

    private DexPluginClient() {
    }

    private static final class ReplyHandler extends Handler {
        ReplyHandler(Looper looper) {
            super(looper);
        }

        @Override
        public void handleMessage(Message msg) {
            Bundle b = msg.getData();
            String s = b == null ? null : b.getString("resp");
            if (s != null) RESP.offer(s);
        }
    }

    private static final class Death implements IBinder.DeathRecipient {
        @Override
        public void binderDied() {
            synchronized (LOCK) {
                sTo = null;
            }
        }
    }

    private static final class Conn implements ServiceConnection {
        private final CountDownLatch mLatch;

        Conn(CountDownLatch latch) {
            mLatch = latch;
        }

        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            Log.i(TAG, "onServiceConnected " + name);
            synchronized (LOCK) {
                sTo = new Messenger(service);
                try {
                    service.linkToDeath(new Death(), 0);
                } catch (Throwable ignored) {
                }
            }
            mLatch.countDown();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            synchronized (LOCK) {
                sTo = null;
            }
        }

        @Override
        public void onBindingDied(ComponentName name) {
            synchronized (LOCK) {
                sTo = null;
            }
        }

        @Override
        public void onNullBinding(ComponentName name) {
            synchronized (LOCK) {
                sTo = null;
            }
        }
    }

    public static boolean installed(Context c) {
        try {
            c.getPackageManager().getPackageInfo(PKG, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static String status(Context c) {
        PackageManager pm = c.getPackageManager();
        try {
            PackageInfo pi = pm.getPackageInfo(PKG, 0);
            int chk = pm.checkSignatures(c.getPackageName(), PKG);
            return "DEX 插件：已安装 v" + (pi.versionName == null ? "?" : pi.versionName)
                    + "（签名" + (chk == PackageManager.SIGNATURE_MATCH ? "一致" : "不一致") + "）";
        } catch (Throwable t) {
            return "DEX 插件：未安装（需手动安装 " + PKG + "）";
        }
    }

    /** 同步调用；返回插件回包 JSON。阻塞，调用方应在后台线程。 */
    public static JSONObject call(Context c, JSONObject req, long timeoutMs) throws Exception {
        synchronized (CALL_LOCK) {
            String err = ensure(c);
            if (err != null) throw new Exception(err);
            return sendWait(req, timeoutMs);
        }
    }

    private static JSONObject sendWait(JSONObject req, long timeoutMs) throws Exception {
        RESP.clear();
        Message m = Message.obtain(null, 0);
        Bundle b = new Bundle();
        b.putString("req", req.toString());
        m.setData(b);
        m.replyTo = new Messenger(replyHandler());
        Messenger to = sTo;
        if (to == null) throw new Exception("DEX 插件未绑定");
        Log.i(TAG, "send op=" + req.optString("op") + " bytes=" + b.getString("req").length());
        to.send(m);
        String s = RESP.poll(timeoutMs, TimeUnit.MILLISECONDS);
        Log.i(TAG, "resp=" + (s == null ? "null" : "ok len=" + s.length()));
        if (s == null) throw new Exception("DEX 插件响应超时");
        return new JSONObject(s);
    }

    private static Handler replyHandler() {
        synchronized (LOCK) {
            if (sReplyThread == null) {
                sReplyThread = new HandlerThread("dex-plugin-reply");
                sReplyThread.start();
                sReplyHandler = new ReplyHandler(sReplyThread.getLooper());
            }
            return sReplyHandler;
        }
    }

    private static String ensure(Context c) {
        synchronized (LOCK) {
            if (sTo != null) return null;
        }
        Context app = c.getApplicationContext();
        PackageManager pm = app.getPackageManager();
        PackageInfo pi;
        try {
            pi = pm.getPackageInfo(PKG, 0);
        } catch (Throwable t) {
            return "未安装 DEX 插件（请手动安装 " + PKG + "）";
        }
        sVersion = pi.versionName == null ? "?" : pi.versionName;
        try {
            if (pm.checkSignatures(app.getPackageName(), PKG)
                    != PackageManager.SIGNATURE_MATCH) {
                return "DEX 插件签名不一致（需与宿主同签名）";
            }
        } catch (Throwable t) {
            return "DEX 插件签名校验失败";
        }
        replyHandler();
        CountDownLatch latch = new CountDownLatch(1);
        Intent i = new Intent(ACTION);
        i.setComponent(new ComponentName(PKG, SERVICE));
        Log.i(TAG, "bindService " + PKG);
        if (!app.bindService(i, new Conn(latch), Context.BIND_AUTO_CREATE)) {
            Log.i(TAG, "bindService returned false");
            return "绑定 DEX 插件失败";
        }
        boolean ok;
        try {
            ok = latch.await(8, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            ok = false;
        }
        synchronized (LOCK) {
            Log.i(TAG, "latch=" + ok + " sTo=" + (sTo != null));
            if (!ok || sTo == null) return "DEX 插件未响应";
        }
        try {
            JSONObject hello = new JSONObject();
            hello.put("op", "hello");
            JSONObject ho = sendWait(hello, 5000);
            if (!ho.optBoolean("ok", false)) {
                synchronized (LOCK) {
                    sTo = null;
                }
                return "DEX 插件握手失败: " + ho.optString("error");
            }
            return null;
        } catch (Throwable t) {
            synchronized (LOCK) {
                sTo = null;
            }
            return "DEX 插件握手失败: " + t;
        }
    }
}

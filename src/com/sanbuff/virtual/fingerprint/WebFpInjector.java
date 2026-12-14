package com.sanbuff.virtual.fingerprint;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Base64;
import android.util.Log;

import com.sanbuff.virtual.VApp;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

 
public final class WebFpInjector {
    private static final String TAG = "WebFp";
    private static final SecureRandom RND = new SecureRandom();

    private static volatile boolean sStarted;
    private static final HashMap<String, String> sScripts = new HashMap<>();    
    private static final HashMap<String, PageConn> sPages = new HashMap<>();    

    private WebFpInjector() {}

    public static synchronized void start(final Context ctx) {
        if (sStarted) return;
        sStarted = true;
        Thread t = new Thread(new LoopTask(ctx), "webfp-injector");
        t.setDaemon(true);
        t.start();
        Log.i(TAG, "injector started");
    }

     
    private static final class LoopTask implements Runnable {
        private final Context mCtx;
        LoopTask(Context ctx) { mCtx = ctx; }
        @Override public void run() { loop(mCtx); }
    }

    private static void loop(Context ctx) {
        while (true) {
            try {
                HashMap<String, String> enabled = readEnabled(ctx);        
                if (!enabled.isEmpty()) {
                    for (int pid : findPids(enabled.keySet())) {
                        String pkg = cmdline(pid);
                        String prof = enabled.get(pkg);
                        if (prof == null) continue;
                        String js = scriptFor(prof);
                        if (js == null || js.isEmpty()) continue;
                        List<String> pages = listPages(pid);
                        for (String path : pages) attach(pid, path, js);
                    }
                }
                prune();
                Thread.sleep(2500);
            } catch (Throwable t) {
                try { Thread.sleep(3000); } catch (InterruptedException ignored) {}
            }
        }
    }

     
    private static HashMap<String, String> readEnabled(Context ctx) {
        HashMap<String, String> out = new HashMap<>();
        File dir = new File(ctx.getFilesDir(), "appcfg");
        File[] fs = dir.listFiles();
        if (fs == null) return out;
        for (File f : fs) {
            String nm = f.getName();
            if (!nm.endsWith(".cfg")) continue;
            try {
                String body = readText(f);
                int wf = 0;
                String prof = "";
                for (String ln : body.split("\n")) {
                    if (ln.startsWith("web_fp=")) wf = ln.charAt(7) == '1' ? 1 : 0;
                    else if (ln.startsWith("profile=")) prof = ln.substring(8).trim();
                }
                if (wf == 1) out.put(nm.substring(0, nm.length() - 4), prof);
            } catch (Throwable ignored) {}
        }
        return out;
    }

    private static String readText(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return new String(bo.toByteArray(), "UTF-8");
        } finally {
            in.close();
        }
    }

     
    private static Set<Integer> findPids(Set<String> pkgs) {
        Set<Integer> out = new HashSet<>();
        File dir = new File("/proc");
        File[] fs = dir.listFiles();
        if (fs == null) return out;
        int myUid = android.os.Process.myUid();
        for (File f : fs) {
            String nm = f.getName();
            if (nm.isEmpty() || !Character.isDigit(nm.charAt(0))) continue;
            int pid;
            try { pid = Integer.parseInt(nm); } catch (Throwable t) { continue; }
            if (pid == android.os.Process.myPid()) continue;
            String cmd = cmdline(pid);
            if (cmd == null || !pkgs.contains(cmd)) continue;
            if (uidOf(pid) == myUid) out.add(pid);
        }
        return out;
    }

    private static String cmdline(int pid) {
        try {
            FileInputStream in = new FileInputStream("/proc/" + pid + "/cmdline");
            byte[] b = new byte[256];
            int n = in.read(b);
            in.close();
            if (n <= 0) return null;
            int e = 0;
            while (e < n && b[e] != 0) e++;
            return new String(b, 0, e, "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    private static int uidOf(int pid) {
        try {
            FileInputStream in = new FileInputStream("/proc/" + pid + "/status");
            byte[] b = new byte[2048];
            int n = in.read(b);
            in.close();
            if (n <= 0) return -1;
            for (String ln : new String(b, 0, n, "UTF-8").split("\n")) {
                if (ln.startsWith("Uid:")) {
                    String[] p = ln.substring(4).trim().split("\\s+");
                    return p.length > 0 ? Integer.parseInt(p[0]) : -1;
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static String scriptFor(String profile) {
        if (profile == null || profile.isEmpty()) return null;
        synchronized (sScripts) {
            if (sScripts.containsKey(profile)) return sScripts.get(profile);
            String js = null;
            try {
                Object o = VApp.nativeExc(VApp.NC_PROFILE_WEBJS, profile, null, null);
                if (o instanceof String) js = (String) o;
            } catch (Throwable t) {
                Log.w(TAG, "取脚本失败 " + profile + ": " + t);
            }
            sScripts.put(profile, js);
            Log.i(TAG, "profile " + profile + " 脚本 " + (js == null ? "null" : js.length() + "B"));
            return js;
        }
    }

     
    private static List<String> listPages(int pid) {
        List<String> out = new ArrayList<>();
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(sockName(pid), LocalSocketAddress.Namespace.ABSTRACT));
            s.setSoTimeout(4000);
            OutputStream o = s.getOutputStream();
            o.write(("GET /json/list HTTP/1.1\r\nHost: localhost:9222\r\nAccept: */*\r\n"
                    + "Connection: keep-alive\r\n\r\n").getBytes("UTF-8"));
            o.flush();
            InputStream in = s.getInputStream();
            String head = readHead(in);
            if (head == null) return out;
            int clen = -1;
            for (String ln : head.split("\r\n")) {
                if (ln.toLowerCase().startsWith("content-length:")) {
                    try { clen = Integer.parseInt(ln.substring(15).trim()); } catch (Throwable ignored) {}
                }
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            if (clen >= 0) {
                byte[] b = new byte[clen];
                int off = 0;
                while (off < clen) {
                    int n = in.read(b, off, clen - off);
                    if (n <= 0) break;
                    off += n;
                }
                bo.write(b, 0, off);
            }
            String body = new String(bo.toByteArray(), "UTF-8");
            int lb = body.indexOf('[');
            if (lb < 0) return out;
            JSONArray arr = new JSONArray(body.substring(lb));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject t = arr.optJSONObject(i);
                if (t == null) continue;
                String ty = t.optString("type", "");
                if (!"page".equals(ty) && !"webview".equals(ty)) continue;
                String ws = t.optString("webSocketDebuggerUrl", "");
                int idx = ws.indexOf("/devtools/");
                if (idx >= 0) out.add(ws.substring(idx));
                else {
                    String id = t.optString("id", "");
                    if (!id.isEmpty()) out.add("/devtools/page/" + id);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
        return out;
    }

    private static void attach(int pid, String path, String js) {
        String key = pid + ":" + path;
        synchronized (sPages) {
            PageConn c = sPages.get(key);
            if (c != null && c.alive()) {
                c.reapply();           
                return;
            }
            PageConn nc = new PageConn(pid, path, js);
            if (nc.connectAndInject()) {
                sPages.put(key, nc);
                Log.i(TAG, "注入 pid=" + pid + " page=" + path);
            } else {
                nc.close();
            }
        }
    }

    private static void prune() {
        synchronized (sPages) {
            java.util.Iterator<java.util.Map.Entry<String, PageConn>> it = sPages.entrySet().iterator();
            while (it.hasNext()) {
                if (!it.next().getValue().alive()) it.remove();
            }
        }
    }

    private static String sockName(int pid) {
        return "webview_devtools_remote_" + pid;
    }

    private static String readHead(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int b = in.read();
            if (b < 0) break;
            bo.write(b);
            state = (b == '\r' && (state == 0 || state == 2)) ? state + 1
                    : (b == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
            if (state == 4) break;
        }
        return bo.size() == 0 ? null : new String(bo.toByteArray(), "UTF-8");
    }

     
    private static final class PageConn {
        private final int mPid;
        private final String mPath;
        private final String mJs;
        private final LocalSocket mSock = new LocalSocket();
        private OutputStream mOut;
        private int mId = 1;

        PageConn(int pid, String path, String js) {
            mPid = pid;
            mPath = path;
            mJs = js;
        }

        boolean connectAndInject() {
            try {
                mSock.connect(new LocalSocketAddress(sockName(mPid),
                        LocalSocketAddress.Namespace.ABSTRACT));
                mSock.setSoTimeout(5000);
                mOut = mSock.getOutputStream();
                InputStream in = mSock.getInputStream();
                String req = "GET " + mPath + " HTTP/1.1\r\n"
                        + "Host: localhost\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Key: " + wsKey() + "\r\n"
                        + "Sec-WebSocket-Version: 13\r\n\r\n";
                mOut.write(req.getBytes("UTF-8"));
                mOut.flush();
                String status = readLine(in);
                if (status == null || !status.contains("101")) return false;
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {   }
                sendCmd("Page.enable", new JSONObject());
                sendCmd("Page.addScriptToEvaluateOnNewDocument",
                        new JSONObject().put("source", mJs));
                sendCmd("Runtime.evaluate", new JSONObject().put("expression", mJs));
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        private void sendCmd(String method, JSONObject params) throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", mId++);
            o.put("method", method);
            o.put("params", params);
            sendFrame(1, o.toString().getBytes("UTF-8"));
        }

        private synchronized void sendFrame(int opcode, byte[] payload) throws Exception {
            if (mOut == null) throw new IllegalStateException("socket closed");
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(0x80 | opcode);
            int len = payload.length;
            if (len < 126) {
                b.write(0x80 | len);
            } else if (len < 65536) {
                b.write(0x80 | 126);
                b.write((len >> 8) & 0xff);
                b.write(len & 0xff);
            } else {
                b.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) b.write((int) (((long) len) >> (8 * i)) & 0xff);
            }
            byte[] mask = new byte[4];
            RND.nextBytes(mask);
            b.write(mask);
            for (int i = 0; i < len; i++) b.write(payload[i] ^ mask[i & 3]);
            mOut.write(b.toByteArray());
            mOut.flush();
        }

         
        void reapply() {
            try {
                sendCmd("Runtime.evaluate", new JSONObject().put("expression", mJs));
            } catch (Throwable ignored) {
            }
        }

        boolean alive() {
            return mSock.isConnected();
        }

        void close() {
            try { mSock.close(); } catch (Throwable ignored) {}
        }
    }

    private static String wsKey() {
        byte[] b = new byte[16];
        RND.nextBytes(b);
        return Base64.encodeToString(b, Base64.NO_WRAP);
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        while (true) {
            int b = in.read();
            if (b < 0) return bo.size() == 0 ? null : new String(bo.toByteArray(), "UTF-8");
            if (b == '\n') {
                byte[] a = bo.toByteArray();
                int n = a.length;
                if (n > 0 && a[n - 1] == '\r') n--;
                return new String(a, 0, n, "UTF-8");
            }
            bo.write(b);
        }
    }
}

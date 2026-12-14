package com.vdesk;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;

/**
 * 产物 HTTP 服务：把 files/out/ 暴露给同网段的电脑浏览/下载（只读）。
 *
 * 安全边界：
 *   · 只暴露 files/out/（抓包缓存 files/cap/ 永不外泄）；
 *   · 路径做 canonical 校验，禁止 .. 穿越；
 *   · 只允许 GET/HEAD；不提供上传/删除。
 *
 * 命令：`http start [端口]` / `http stop` / `http status`
 */
final class FileHttpServer {
    private static final String TAG = "HttpFiles";
    private static ServerSocket sSock;
    private static Thread sAccept;
    private static int sPort;
    private static String sRoot;
    private static int sRequests;

    private FileHttpServer() {}

    static synchronized String start(Context ctx, int port) {
        if (sSock != null) return "已运行: " + baseUrl();
        File root = new File(ctx.getFilesDir(), "out");
        if (!root.exists()) root.mkdirs();
        try {
            sRoot = root.getCanonicalPath();
            ServerSocket ss = new ServerSocket(port);
            sSock = ss;
            sPort = port;
            sAccept = new Thread(() -> {
                while (true) {
                    try {
                        final Socket s = ss.accept();
                        new Thread(() -> handle(s), "http-file").start();
                    } catch (Throwable t) {
                        break;   /* socket 关闭 */
                    }
                }
            }, "http-accept");
            sAccept.setDaemon(true);
            sAccept.start();
            android.util.Log.i(TAG, "serving " + sRoot + " at " + baseUrl());
            return "已启动: " + baseUrl() + "（根目录 " + sRoot + "，仅局域网可访问）";
        } catch (Throwable t) {
            sSock = null;
            return "ERR 启动失败: " + t;
        }
    }

    static synchronized String stop() {
        if (sSock == null) return "未运行";
        try { sSock.close(); } catch (Throwable ignored) { }
        sSock = null;
        sAccept = null;
        return "已停止";
    }

    static synchronized String status() {
        if (sSock == null) return "未运行。启动：http start [端口，默认 8080]";
        return "运行中: " + baseUrl() + " 请求数=" + sRequests + " 根目录=" + sRoot;
    }

    private static String baseUrl() {
        return "http://" + localIp() + ":" + sPort + "/";
    }

    /** 局域网 IP（粗略取第一个非回环 IPv4）；取不到就给 0.0.0.0 提示用 adb forward。 */
    static String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> es =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (es.hasMoreElements()) {
                java.net.NetworkInterface ni = es.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress())
                        return a.getHostAddress();
                }
            }
        } catch (Throwable ignored) { }
        return "127.0.0.1";
    }

    private static void handle(Socket s) {
        sRequests++;
        try (Socket sock = s) {
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            String line = readLine(in);
            if (line == null || line.isEmpty()) return;
            String[] parts = line.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String path = URLDecoder.decode(parts[1], "UTF-8");
            /* 吃掉头部 */
            String h;
            while ((h = readLine(in)) != null && !h.isEmpty()) { }
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                respondText(out, 405, "Method Not Allowed");
                return;
            }
            if (path.equals("/") || path.isEmpty()) {
                respondListing(out, method.equals("HEAD"));
                return;
            }
            File f = resolve(path);
            if (f == null || !f.isFile()) {
                respondText(out, 404, "Not Found: " + path);
                return;
            }
            respondFile(out, f, method.equals("HEAD"));
        } catch (Throwable t) {
            android.util.Log.w(TAG, "handle: " + t);
        }
    }

    private static File resolve(String path) {
        try {
            String rel = path.startsWith("/") ? path.substring(1) : path;
            if (rel.contains("..")) return null;
            File f = new File(sRoot, rel);
            if (!f.getCanonicalPath().startsWith(sRoot)) return null;
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void respondListing(OutputStream out, boolean head) throws IOException {
        File[] fs = new File(sRoot).listFiles();
        ArrayList<String> names = new ArrayList<>();
        if (fs != null) for (File f : fs) if (!f.getName().startsWith(".")) names.add(f.getName());
        Collections.sort(names);
        StringBuilder sb = new StringBuilder();
        sb.append("<!doctype html><meta charset=utf-8><title>vdesk 产物</title>");
        sb.append("<style>body{font:14px monospace;background:#0e1217;color:#c9d4e0;padding:16px}")
          .append("a{color:#8fb6e0;text-decoration:none}a:hover{text-decoration:underline}")
          .append("td{padding:2px 12px 2px 0}</style>");
        sb.append("<h3>vdesk 产物 (files/out)</h3><table>");
        for (String n : names) {
            File f = new File(sRoot, n);
            sb.append("<tr><td><a href=\"/").append(urlEnc(n)).append("\">").append(esc(n))
              .append("</a></td><td>").append(human(f.length())).append("</td></tr>");
        }
        sb.append("</table>");
        byte[] body = sb.toString().getBytes("UTF-8");
        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes("UTF-8"));
        if (!head) out.write(body);
        out.flush();
    }

    private static void respondFile(OutputStream out, File f, boolean head) throws IOException {
        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: " + mime(f.getName())
                + "\r\nContent-Length: " + f.length()
                + "\r\nContent-Disposition: attachment; filename=\"" + urlEnc(f.getName()) + "\""
                + "\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes("UTF-8"));
        if (head) { out.flush(); return; }
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        out.flush();
    }

    private static void respondText(OutputStream out, int code, String msg) throws IOException {
        byte[] b = msg.getBytes("UTF-8");
        String hdr = "HTTP/1.1 " + code + " X\r\nContent-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes("UTF-8"));
        out.write(b);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 4096) break;
        }
        return c < 0 && sb.length() == 0 ? null : sb.toString();
    }

    private static String urlEnc(String s) {
        try { return java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20"); }
        catch (Throwable t) { return s; }
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String human(long n) {
        if (n > 1024 * 1024) return String.format(java.util.Locale.US, "%.1f MB", n / 1048576.0);
        if (n > 1024) return String.format(java.util.Locale.US, "%.1f KB", n / 1024.0);
        return n + " B";
    }

    private static String mime(String name) {
        String l = name.toLowerCase();
        if (l.endsWith(".mp4")) return "video/mp4";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".jpg") || l.endsWith(".jpeg")) return "image/jpeg";
        if (l.endsWith(".json")) return "application/json";
        if (l.endsWith(".html")) return "text/html; charset=utf-8";
        if (l.endsWith(".txt") || l.endsWith(".log")) return "text/plain; charset=utf-8";
        return "application/octet-stream";
    }
}

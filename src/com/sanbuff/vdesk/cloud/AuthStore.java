package com.sanbuff.vdesk.cloud;

import com.sanbuff.vdesk.agent.VdeskAgentBootstrap;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/** 账户本地存储：登录态（files/agent_auth.json）+ 云端 token 回写。
 *
 *  agent 层只认 files/agent_source.json 的 token；登录成功后把 token 写回那里，
 *  主进程重启或 VdeskAgentBootstrap.installCloud() 后即按新身份请求 /prompt、/iam/skills。 */
public final class AuthStore {
    private static final String AUTH_FILE = "agent_auth.json";
    private static final String SOURCE_FILE = "agent_source.json";

    private AuthStore() {}

    public static JSONObject read(Context c) {
        try {
            JSONObject o = new JSONObject(readFile(new File(c.getFilesDir(), AUTH_FILE)));
            return o;
        } catch (Throwable t) {
            return null;
        }
    }

    public static String uid(Context c) {
        JSONObject o = read(c);
        return o == null ? "" : o.optString("uid", "");
    }

    public static String role(Context c) {
        JSONObject o = read(c);
        return o == null ? "" : o.optString("role", "");
    }

    public static String token(Context c) {
        JSONObject o = read(c);
        return o == null ? "" : o.optString("token", "");
    }

    public static String pairCode(Context c) {
        JSONObject o = read(c);
        return o == null ? "" : o.optString("pair_code", "");
    }

    public static void savePairCode(Context c, String code) {
        try {
            JSONObject o = read(c);
            if (o == null) o = new JSONObject();
            o.put("pair_code", code == null ? "" : code);
            writeFile(new File(c.getFilesDir(), AUTH_FILE), o.toString());
        } catch (Throwable ignored) {
        }
    }

    public static void save(Context c, String uid, String token, String role) {
        try {
            JSONObject o = new JSONObject();
            o.put("uid", uid == null ? "" : uid);
            o.put("token", token == null ? "" : token);
            o.put("role", role == null ? "" : role);
            o.put("at", System.currentTimeMillis() / 1000L);
            writeFile(new File(c.getFilesDir(), AUTH_FILE), o.toString());
        } catch (Throwable ignored) {
        }
    }

    /** files/agent_source.json 的 token；没配置返回 ""。 */
    public static String sourceToken(Context c) {
        try {
            JSONObject o = new JSONObject(readFile(new File(c.getFilesDir(), SOURCE_FILE)));
            return o.optString("token", "").trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static final String DEFAULT_BASE = "https://api.sanbuff.com/agent";
    private static final String DEFAULT_RTC = "wss://api.sanbuff.com/rtc/ws";

    /** 首次启动确保有云端配置（缺文件才写默认，已有配置不动）。 */
    public static synchronized void ensureSource(Context c) {
        File f = new File(c.getFilesDir(), SOURCE_FILE);
        if (f.isFile() && f.length() > 0) return;
        try {
            JSONObject o = new JSONObject();
            o.put("baseUrl", DEFAULT_BASE);
            o.put("token", "");
            o.put("rtcSignal", DEFAULT_RTC);
            writeFile(f, o.toString());
        } catch (Throwable ignored) {
        }
    }

    /** files/agent_source.json 的 baseUrl；没配置返回 ""。 */
    public static String sourceBase(Context c) {
        try {
            JSONObject o = new JSONObject(readFile(new File(c.getFilesDir(), SOURCE_FILE)));
            return o.optString("baseUrl", "").trim();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 把账户 token 写回 agent_source.json（保留其它字段）。无配置文件返回 false。 */
    public static boolean writeSourceToken(Context c, String token) {
        File f = new File(c.getFilesDir(), SOURCE_FILE);
        try {
            JSONObject o;
            if (f.isFile() && f.length() > 0) {
                o = new JSONObject(readFile(f));
            } else {
                o = new JSONObject();
                o.put("baseUrl", DEFAULT_BASE);
                o.put("rtcSignal", DEFAULT_RTC);
            }
            o.put("token", token == null ? "" : token);
            writeFile(f, o.toString());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String readFile(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] b = new byte[(int) f.length()];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            return new String(b, 0, n, "UTF-8");
        } finally {
            in.close();
        }
    }

    private static void writeFile(File f, String text) throws Exception {
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(text.getBytes("UTF-8"));
        } finally {
            out.close();
        }
    }
}

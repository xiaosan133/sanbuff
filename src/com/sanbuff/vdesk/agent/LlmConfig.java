package com.sanbuff.vdesk.agent;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** LLM 配置读写与可用性校验（文件格式与 AgentLlm 一致：files/llm_config.json）。 */
public final class LlmConfig {
    public static final String FILE = "llm_config.json";

    public static File file(Context c) {
        return new File(c.getFilesDir(), FILE);
    }

    public static JSONObject read(Context c) {
        File f = file(c);
        if (!f.exists()) return null;
        try {
            FileInputStream in = new FileInputStream(f);
            String text = readAll(in);
            in.close();
            return new JSONObject(text);
        } catch (Throwable t) {
            return null;
        }
    }

    public static String base(JSONObject o) {
        return o == null ? "" : o.optString("baseUrl", "").trim();
    }

    public static String model(JSONObject o) {
        return o == null ? "" : o.optString("model", "").trim();
    }

    public static String key(JSONObject o) {
        return o == null ? "" : o.optString("apiKey", "").trim();
    }

    public static boolean complete(JSONObject o) {
        return !base(o).isEmpty() && !model(o).isEmpty() && !key(o).isEmpty();
    }

    /** 模型是否可用：云端模型模式看登录态（模型请求走云端代理），本地模式看本地配置完整。 */
    public static boolean usable(Context c) {
        if (cloudAgent(c)) return !com.sanbuff.vdesk.cloud.AuthStore.token(c).isEmpty();
        return complete(read(c));
    }

    /** 是否启用云端 Agent（默认本地）。 */
    public static boolean cloudAgent(Context c) {
        JSONObject o = read(c);
        return o != null && o.optBoolean("cloudAgent", false);
    }

    public static void setCloudAgent(Context c, boolean on) {
        try {
            JSONObject o = read(c);
            if (o == null) o = new JSONObject();
            o.put("cloudAgent", on);
            FileOutputStream out = new FileOutputStream(file(c));
            out.write(o.toString().getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {
        }
    }

    public static String save(Context c, String baseUrl, String apiKey, String model) {
        try {
            /* 保留 cloudAgent 等额外字段，避免保存模型时把云端开关冲掉。 */
            JSONObject o = read(c);
            if (o == null) o = new JSONObject();
            o.put("baseUrl", baseUrl == null ? "" : baseUrl.trim());
            o.put("apiKey", apiKey == null ? "" : apiKey.trim());
            o.put("model", model == null ? "" : model.trim());
            FileOutputStream out = new FileOutputStream(file(c));
            out.write(o.toString().getBytes("UTF-8"));
            out.close();
            return "ok";
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    /** 同步校验（调用方放后台线程）：向 baseUrl 发一条最小 chat 请求。 */
    public static String validate(String baseUrl, String apiKey, String model) {
        String base = baseUrl == null ? "" : baseUrl.trim();
        String key = apiKey == null ? "" : apiKey.trim();
        String m = model == null ? "" : model.trim();
        if (base.isEmpty() || key.isEmpty() || m.isEmpty()) return "配置不完整";
        String url = base;
        if (!url.endsWith("/chat/completions")) {
            url = url.endsWith("/") ? url + "chat/completions" : url + "/chat/completions";
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(8000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Authorization", "Bearer " + key);
            JSONArray msgs = new JSONArray()
                    .put(new JSONObject().put("role", "user").put("content", "ping"));
            JSONObject body = new JSONObject()
                    .put("model", m).put("messages", msgs).put("max_tokens", 1).put("temperature", 0);
            OutputStream os = c.getOutputStream();
            os.write(body.toString().getBytes("UTF-8"));
            os.close();
            int code = c.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
            String text = readAll(is);
            if (code >= 200 && code < 300) return "ok";
            if (text.length() > 160) text = text.substring(0, 160) + "…";
            return "HTTP " + code + " " + text;
        } catch (Throwable t) {
            return "连接失败：" + t;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        BufferedReader r = new BufferedReader(new InputStreamReader(is, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line).append('\n');
        r.close();
        return sb.toString();
    }

    private LlmConfig() {
    }
}

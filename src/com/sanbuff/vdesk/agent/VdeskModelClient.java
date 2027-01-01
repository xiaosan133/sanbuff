package com.sanbuff.vdesk.agent;

import android.content.Context;
import android.util.Log;

import com.sanbuff.sdk.ai.agent.AgentLog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;

/** vdesk 的模型适配器：读取宿主 LlmConfig，按 OpenAI 兼容 HTTP/SSE 与模型通信。
 *  本地/云端模型切换由宿主配置决定，SDK 只通过 Sdk.ModelClient 收发数据。 */
public final class VdeskModelClient implements com.sanbuff.Sdk.ModelClient {
    private static final String TAG = "VdeskModel";
    private final Context mCtx;
    private final java.util.List<HttpURLConnection> mActive =
            new java.util.concurrent.CopyOnWriteArrayList<HttpURLConnection>();
    private volatile boolean mAbort;

    public VdeskModelClient(Context ctx) {
        mCtx = ctx.getApplicationContext();
    }

    @Override
    public com.sanbuff.Sdk.ModelResult complete(com.sanbuff.Sdk.ModelRequest req,
                                                com.sanbuff.Sdk.ModelStreamListener listener) {
        JSONObject cfg = LlmConfig.read(mCtx);
        String base, model, key;
        String rentalGrant = com.sanbuff.vdesk.rental.RentalContext.grant();
        if (!rentalGrant.isEmpty()) {
            /* 租赁 loop（出租方设备）：模型走租约代理，计费记承租方。 */
            base = com.sanbuff.vdesk.cloud.AuthStore.sourceBase(mCtx);
            if (base.isEmpty()) base = "https://api.sanbuff.com/agent";
            while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            base = base + "/rental/chat/completions";
            model = "cloud";
            key = rentalGrant;
        } else if (LlmConfig.cloudAgent(mCtx)) {
            /* 云端模型代理：走 /cloudagent/chat/completions（Authorization Bearer = 用户 token）。 */
            base = com.sanbuff.vdesk.cloud.AuthStore.sourceBase(mCtx);
            if (base.isEmpty()) base = "https://api.sanbuff.com/agent";
            while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            base = base + "/cloudagent/chat/completions";
            model = LlmConfig.model(cfg);
            if (model.isEmpty()) model = "cloud";
            key = com.sanbuff.vdesk.cloud.AuthStore.token(mCtx);
            if (key == null || key.isEmpty()) {
                AgentLog.e(TAG, "云端模型需要登录账号");
                return null;
            }
        } else {
            base = LlmConfig.base(cfg);
            model = LlmConfig.model(cfg);
            key = LlmConfig.key(cfg);
            if (base.isEmpty() || model.isEmpty()) {
                AgentLog.e(TAG, "LLM 配置不完整");
                return null;
            }
        }
        SdkRequestAdapter rq = new SdkRequestAdapter(req);
        mAbort = false;
        if (listener != null) {
            try {
                return chatStream(base, key, model, rq, listener);
            } catch (Throwable t) {
                if (mAbort) return null;
                Log.w(TAG, "stream 失败，降级非流式: " + t);
                try { listener.onSummary(""); } catch (Throwable ignored) { }
            }
        }
        try {
            return chat(base, key, model, rq);
        } catch (Throwable t) {
            if (!mAbort) Log.e(TAG, "模型调用失败: " + t);
            return null;
        }
    }

    @Override
    public void abortAll() {
        mAbort = true;
        for (HttpURLConnection c : mActive) {
            try { c.disconnect(); } catch (Throwable ignored) { }
        }
        mActive.clear();
    }

    /* 小适配器：ModelRequest 与旧字段兼容 */
    private static final class SdkRequestAdapter {
        final String system;
        final String user;
        final List<String> images;
        SdkRequestAdapter(com.sanbuff.Sdk.ModelRequest r) {
            system = r == null ? "" : r.system;
            user = r == null ? "" : r.user;
            images = r == null ? null : r.images;
        }
    }

    private static JSONArray buildMessages(SdkRequestAdapter req) throws Exception {
        JSONArray msgs = new JSONArray();
        msgs.put(new JSONObject().put("role", "system").put("content", req.system));
        JSONObject um = new JSONObject();
        um.put("role", "user");
        List<String> imgs = req.images;
        if (imgs != null && !imgs.isEmpty()) {
            JSONArray content = new JSONArray();
            JSONObject t = new JSONObject().put("type", "text").put("text", req.user == null ? "" : req.user);
            content.put(t);
            for (int i = 0; i < imgs.size() && i < 4; i++) {
                JSONObject img = new JSONObject().put("type", "image_url");
                img.put("image_url", new JSONObject().put("url", imgs.get(i)));
                content.put(img);
            }
            um.put("content", content);
        } else {
            um.put("content", req.user);
        }
        msgs.put(um);
        return msgs;
    }

    private static com.sanbuff.Sdk.ModelResult result(String content, String reasoning,
                                                      JSONObject usage) {
        com.sanbuff.Sdk.ModelResult r = new com.sanbuff.Sdk.ModelResult();
        r.content = content;
        r.reasoning = reasoning == null ? "" : reasoning;
        if (usage != null) {
            r.promptTokens = usage.optLong("prompt_tokens", 0);
            r.completionTokens = usage.optLong("completion_tokens", 0);
        }
        return r;
    }

    private com.sanbuff.Sdk.ModelResult chatStream(String base, String key, String model,
                                                   SdkRequestAdapter req,
                                                   com.sanbuff.Sdk.ModelStreamListener listener) throws Exception {
        String url = base.endsWith("/chat/completions") ? base
                : (base.endsWith("/") ? base + "chat/completions" : base + "/chat/completions");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(8000);
        c.setReadTimeout(60000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "text/event-stream");
        if (key != null && !key.isEmpty()) {
            if (com.sanbuff.vdesk.rental.RentalContext.active())
                c.setRequestProperty("X-Rental-Grant", key);
            else
                c.setRequestProperty("Authorization", "Bearer " + key);
        }
        mActive.add(c);
        try {
            JSONObject opts = new JSONObject().put("include_usage", true);
            JSONObject body = new JSONObject().put("model", model)
                    .put("messages", buildMessages(req)).put("temperature", 0)
                    .put("stream", true).put("stream_options", opts);
            OutputStream os = c.getOutputStream();
            os.write(body.toString().getBytes("UTF-8"));
            os.close();
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                String et = readAll(c.getErrorStream());
                throw new RuntimeException("HTTP " + code + ": " + trim(et, 200));
            }
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            StringBuilder rsn = new StringBuilder();
            JSONObject usage = null;
            String lastSent = null;
            long lastAt = 0;
            try { listener.onSummary(""); } catch (Throwable ignored) { }
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.isEmpty()) continue;
                if ("[DONE]".equals(data)) break;
                JSONObject chunk;
                try { chunk = new JSONObject(data); } catch (Throwable t) { continue; }
                JSONObject u = chunk.optJSONObject("usage");
                if (u != null) usage = u;
                JSONArray choices = chunk.optJSONArray("choices");
                if (choices == null || choices.length() == 0) continue;
                JSONObject ch = choices.optJSONObject(0);
                JSONObject delta = ch == null ? null : ch.optJSONObject("delta");
                if (delta != null) {
                    String rd = delta.optString("reasoning_content", "");
                    if (rd != null && !rd.isEmpty()) rsn.append(rd);
                }
                String d = delta == null ? "" : delta.optString("content", "");
                if (d == null || d.isEmpty()) continue;
                sb.append(d);
                String sm = partialSummary(sb.toString());
                if (!sm.equals(lastSent)) {
                    long now = System.currentTimeMillis();
                    if (now - lastAt >= 120) {
                        lastSent = sm;
                        lastAt = now;
                        try { listener.onSummary(sm); } catch (Throwable ignored) { }
                    }
                }
            }
            r.close();
            String content = sb.toString();
            if (content.isEmpty()) throw new RuntimeException("empty stream content");
            try { listener.onSummary(partialSummary(content)); } catch (Throwable ignored) { }
            return result(content, rsn.toString(), usage);
        } finally {
            mActive.remove(c);
            try { c.disconnect(); } catch (Throwable ignored) { }
        }
    }

    private com.sanbuff.Sdk.ModelResult chat(String base, String key, String model,
                                             SdkRequestAdapter req) throws Exception {
        String url = base.endsWith("/chat/completions") ? base
                : (base.endsWith("/") ? base + "chat/completions" : base + "/chat/completions");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(8000);
        c.setReadTimeout(30000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        if (key != null && !key.isEmpty()) {
            if (com.sanbuff.vdesk.rental.RentalContext.active())
                c.setRequestProperty("X-Rental-Grant", key);
            else
                c.setRequestProperty("Authorization", "Bearer " + key);
        }
        mActive.add(c);
        try {
            JSONObject body = new JSONObject().put("model", model)
                    .put("messages", buildMessages(req)).put("temperature", 0);
            OutputStream os = c.getOutputStream();
            os.write(body.toString().getBytes("UTF-8"));
            os.close();
            int code = c.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
            String text = readAll(is);
            if (code < 200 || code >= 300) throw new RuntimeException("HTTP " + code + ": " + trim(text, 200));
            JSONObject r = new JSONObject(text);
            JSONObject msg = r.getJSONArray("choices").getJSONObject(0).getJSONObject("message");
            String content = msg.getString("content");
            String rc = msg.optString("reasoning_content", "");
            return result(content, rc, r.optJSONObject("usage"));
        } finally {
            mActive.remove(c);
            try { c.disconnect(); } catch (Throwable ignored) { }
        }
    }

    private static String partialSummary(String content) {
        if (content == null) return "";
        int i = content.indexOf("\"summary\"");
        if (i < 0) return "";
        int j = i + 9;
        while (j < content.length() && Character.isWhitespace(content.charAt(j))) j++;
        if (j >= content.length() || content.charAt(j) != ':') return "";
        j++;
        while (j < content.length() && Character.isWhitespace(content.charAt(j))) j++;
        if (j >= content.length() || content.charAt(j) != '"') return "";
        j++;
        StringBuilder sb = new StringBuilder();
        while (j < content.length()) {
            char c = content.charAt(j);
            if (c == '\\') {
                if (j + 1 >= content.length()) break;
                char n = content.charAt(j + 1);
                switch (n) {
                    case 'n': sb.append('\n'); j += 2; break;
                    case 't': sb.append('\t'); j += 2; break;
                    case 'r': sb.append('\r'); j += 2; break;
                    case '"': sb.append('"'); j += 2; break;
                    case '\\': sb.append('\\'); j += 2; break;
                    case '/': sb.append('/'); j += 2; break;
                    case 'u':
                        if (j + 5 < content.length()) {
                            try {
                                sb.append((char) Integer.parseInt(content.substring(j + 2, j + 6), 16));
                                j += 6;
                            } catch (Throwable t) {
                                return sb.toString();
                            }
                        } else return sb.toString();
                        break;
                    default: sb.append(n); j += 2; break;
                }
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
                j++;
            }
        }
        return sb.toString();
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

    private static String trim(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }
}

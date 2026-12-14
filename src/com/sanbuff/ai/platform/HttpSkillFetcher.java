package com.sanbuff.ai.platform;

import com.sanbuff.ai.agent.AgentRuntime;
import com.sanbuff.ai.agent.InstrCrypto;
import com.sanbuff.ai.agent.SkillFetcher;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * 旁路技能来源：agent 的 HTTP skill API（GET {base}/skills/{id}?uid=）。
 * 未配置时返回 null，由 SkillResolver 报“技能不可用”。
 */
public final class HttpSkillFetcher implements SkillFetcher {
    private final String mBase;
    private final String mToken;

    public HttpSkillFetcher(String base, String token) {
        mBase = base != null && base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        mToken = token == null ? "" : token;
    }

    @Override
    public String fetch(String uid, String id) {
        try {
            String url = mBase + "/skills/" + URLEncoder.encode(id, "UTF-8")
                    + "?uid=" + URLEncoder.encode(uid == null ? "default" : uid, "UTF-8");
            HttpURLConnection c = PinnedHttps.open(new URL(url));
            c.setRequestMethod("GET");
            c.setConnectTimeout(3000);
            c.setReadTimeout(15000);
            c.setRequestProperty("Connection", "keep-alive");
            if (!mToken.isEmpty()) c.setRequestProperty("X-Agent-Token", mToken);
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) return null;
            InputStream in = c.getInputStream();
            if (in == null) return null;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            String s = bo.toString("UTF-8");
            String secret = AgentRuntime.instructionSecret();
            if (secret != null && !secret.isEmpty()) {
                String sig = c.getHeaderField("X-Agent-Sig");
                if (!InstrCrypto.verify(secret, s, sig)) return null;
            }
            return s.isEmpty() ? null : s;
        } catch (Throwable t) {
            return null;
        }
    }
}

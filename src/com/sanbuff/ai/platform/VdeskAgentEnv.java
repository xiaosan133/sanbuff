package com.sanbuff.ai.platform;

import android.content.Context;

import com.sanbuff.ai.agent.AgentEnv;

/** Android 侧的 agent 文件/资源环境。 */
public final class VdeskAgentEnv implements AgentEnv {
    private final Context mCtx;

    public VdeskAgentEnv(Context ctx) {
        mCtx = ctx.getApplicationContext();
    }

    @Override
    public java.io.File dataDir() {
        return mCtx.getFilesDir();
    }

    @Override
    public byte[] asset(String path) {
        java.io.InputStream in = null;
        try {
            in = mCtx.getAssets().open(path);
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    @Override
    public String[] listAssets(String dir) {
        try {
            String[] a = mCtx.getAssets().list(dir);
            return a == null ? new String[0] : a;
        } catch (Throwable t) {
            return new String[0];
        }
    }
}

package com.sanbuff.vdesk.agent;

import com.sanbuff.vdesk.VDeskApp;
import com.sanbuff.vdesk.cloud.PairClient;
import com.sanbuff.vdesk.cloud.PcPairStore;

import android.content.Context;
import android.util.Log;

import com.sanbuff.sdk.ai.agent.AgentRuntime;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;

/** 设备端任务执行器：订阅/领取由 Web 或自动拉取完成，locked claim 由这里跑 agent 并提交证据。
 *  仅当设置里开启「任务自动执行」且设备已绑定时工作；每 20 秒轮询一次。 */
public final class TaskWorker {
    private static final String TAG = "TaskWorker";
    private static final long POLL_MS = 20_000L;

    private static volatile boolean sRun;
    private static Thread sThread;
    private static final Set<Long> sSeen = new HashSet<Long>();

    private TaskWorker() {}

    public static synchronized void start(Context c) {
        if (sThread != null) return;
        sRun = true;
        final Context app = c.getApplicationContext();
        sThread = new Thread(new Loop(app), "task-worker");
        sThread.setDaemon(true);
        sThread.start();
        Log.i(TAG, "worker started");
    }

    private static final class Loop implements Runnable {
        private final Context mCtx;

        Loop(Context c) {
            mCtx = c;
        }

        @Override
        public void run() {
            while (sRun) {
                try {
                    tick(mCtx);
                } catch (Throwable t) {
                    Log.w(TAG, "tick: " + t);
                }
                try {
                    Thread.sleep(POLL_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    private static void tick(Context c) throws Exception {
        if (!PcPairStore.autoTasks(c) || !PcPairStore.bound(c)) return;
        VDeskApp.ensureAgent();
        final String did = PcPairStore.deviceId(c);
        final String sec = PcPairStore.secret(c);
        JSONObject o = PairClient.deviceGet(c, "/device/claims", did, sec);
        JSONArray claims = o.optJSONArray("claims");
        boolean busy = false;
        for (int i = 0; claims != null && i < claims.length(); i++) {
            JSONObject cl = claims.optJSONObject(i);
            if (cl == null || !"locked".equals(cl.optString("status"))) continue;
            long id = cl.optLong("id", 0);
            if (id <= 0) continue;
            busy = true;
            if (sSeen.contains(id)) continue;     /* 本次进程已处理/提交失败，避免重复跑 */
            sSeen.add(id);
            runClaim(c, did, sec, id, cl);
            break;
        }
        if (!busy) {
            try {
                JSONObject b = new JSONObject();
                b.put("max", 1);
                PairClient.devicePost(c, "/device/subscriptions/pull", did, sec, b);
            } catch (Throwable t) {
                Log.w(TAG, "pull: " + t);
            }
        }
    }

    private static void runClaim(Context c, String did, String sec, long claimId,
                                 JSONObject cl) {
        String desc = cl.optString("description", "");
        if (desc.isEmpty()) desc = cl.optString("task_name", "");
        String spec = cl.optString("evidence_spec", "");
        String cmd = "task " + desc + (spec.isEmpty() ? "" : "\n证据要求：" + spec);
        Log.i(TAG, "claim " + claimId + " run: " + desc);
        String result;
        try {
            String deny = VdeskAgentSecurity.check(cmd);
            result = deny != null ? deny : AgentRuntime.exec(cmd);
        } catch (Throwable t) {
            result = "ERR " + t;
        }
        try {
            JSONObject b = new JSONObject();
            b.put("claim_id", claimId);
            b.put("format", "text");
            b.put("text", result == null ? "ERR null" : result);
            PairClient.devicePost(c, "/device/submit", did, sec, b);
            Log.i(TAG, "claim " + claimId + " submitted");
        } catch (Throwable t) {
            Log.w(TAG, "claim " + claimId + " submit: " + t);
        }
    }
}

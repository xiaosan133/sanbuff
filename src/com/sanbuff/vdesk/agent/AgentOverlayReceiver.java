package com.sanbuff.vdesk.agent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * 浮窗开关（adb/自动化测试用；正式入口是主界面的 AI 按钮）。
 *   am broadcast -n com.sanbuff.vdesk/.AgentOverlayReceiver -a com.sanbuff.vdesk.AGENT_OVERLAY
 *   am broadcast ... --ez stop true     # 关闭
 */
public class AgentOverlayReceiver extends BroadcastReceiver {
    public static final String ACTION = "com.sanbuff.vdesk.AGENT_OVERLAY";

    @Override
    public void onReceive(Context ctx, Intent in) {
        boolean stop = in.getBooleanExtra("stop", false);
        boolean dock = in.getBooleanExtra("dock", false);
        Intent i = new Intent(ctx, dock ? AgentDockService.class : AgentOverlayService.class);
        if (stop) {
            ctx.stopService(i);
        } else if (Build.VERSION.SDK_INT >= 26) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
        Log.e("AgentOverlay", "receiver " + (stop ? "stop" : "start"));
    }
}

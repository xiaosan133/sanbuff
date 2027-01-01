package com.sanbuff.vdesk.cloud;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.util.Log;

/** 系统安装器回调：需要用户操作时把系统界面拉起来，其余只记录状态。 */
public final class UpdateInstallReceiver extends BroadcastReceiver {
    private static final String TAG = "AppUpdate";

    @Override
    public void onReceive(Context c, Intent i) {
        int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent act = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (act != null) {
                act.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    c.startActivity(act);
                } catch (Throwable t) {
                    Log.w(TAG, "launch installer: " + t);
                }
            }
        } else if (status == PackageInstaller.STATUS_FAILURE) {
            Log.w(TAG, "install failed: " + i.getStringExtra(
                    PackageInstaller.EXTRA_STATUS_MESSAGE));
        } else {
            Log.i(TAG, "install status=" + status);
        }
    }
}

package com.sanbuff.stub;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import com.sanbuff.virtual.VApp;

/** WebView 渲染进程（:wvrN）宿主服务。
 *
 *  引擎把 Chromium 的 SandboxedProcessService bind 改投到这里，并带上 TARGET_PACKAGE /
 *  TARGET_PROFILE / TARGET_WV_SERVICE。**onBind 全部下沉 native**（VApp.nativeExc
 *  NC_RENDERER_BIND）：装渲染器环境 → ActivityThread.handleCreateService 建 provider 的
 *  ChildProcessService（hidden 成员走总表解析，不受 hidden API 限制）→ Service.onBind
 *  拿 IChildProcessService binder 返回给 browser。Java 侧只剩转发。 */
public class WebViewRendererStub extends Service {
    private static final String TAG = "WVRendererStub";

    @Override
    public void onCreate() {
        super.onCreate();
        Log.e(TAG, "onCreate pid=" + android.os.Process.myPid()
                + " uid=" + android.os.Process.myUid());
    }

    @Override
    public IBinder onBind(Intent intent) {
        Log.e(TAG, "onBind comp=" + (intent != null ? intent.getComponent() : null));
        try {
            Object b = VApp.nativeExc(VApp.NC_RENDERER_BIND, this, intent, null);
            Log.e(TAG, "onBind → native binder=" + b);
            return b instanceof IBinder ? (IBinder) b : null;
        } catch (Throwable t) {
            Log.e(TAG, "onBind native 失败: " + Log.getStackTraceString(t));
            return null;
        }
    }
}

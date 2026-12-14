package com.sanbuff.virtual;

import android.app.Application;

 
public class VApp extends Application {
    static {
         
        EngineSoLoader.load();
    }

     
    static boolean isHostProcessName() {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream("/proc/self/cmdline");
            byte[] b = new byte[128];
            int n = in.read(b);
            if (n <= 0) return false;
            int e = 0;
            while (e < n && b[e] != 0) e++;
            String s = new String(b, 0, e, "UTF-8");
            return s.indexOf(':') < 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static android.content.Context sAppContext;

    public static android.content.Context getAppContext() { return sAppContext; }

     

    @Override
    public final void onCreate() {
        super.onCreate();
        sAppContext = this;       

         
        boolean main = nativePrepareDirs(getFilesDir().getAbsolutePath());
         
        try {
            DiagCrash.install(getApplicationContext());
            DiagWatchdog.start(getApplicationContext());
        } catch (Throwable t) {
            android.util.Log.w("VApp", "diag install 失败: " + t);
        }
        if (main) onHostMainProcess(getApplicationContext());

        nativeExc(NC_APP_INIT, this, null, null);
    }

     
    protected void onHostMainProcess(android.content.Context app) {
    }

     
    public static native void nativeAgentCapture(android.content.Intent intent);

     
    public static native boolean nativePrepareDirs(String filesDir);

     
    public static native void nativeStubReentry();

     
    public static native void nativeStubDisplay(int displayId);

     
    public static native int nativeAllocateActIdx(String pkg, String profile);

     
    public int seed(Object o) {
        return 0;
    }

     

     
    public Object fromPtr(long raw) {
        return null;
    }

     
    public int allocateActIdx(String pkg, String profile) {
        return 0;
    }

     

     
    public static final int NC_APP_INIT      = 1;   
     
    public static final int NC_STUB_ACTIVITY_RESULT = 13;  
    public static final int NC_STUB_LIFECYCLE       = 14;  
     
    public static final int NC_RENDERER_INIT        = 15;
     
    public static final int NC_RENDERER_BIND        = 16;
     
    public static final int NC_PROP                = 21;   
    public static final int NC_PROFILE_SUMMARY      = 17;
     
    public static final int NC_PROFILE_WEBJS        = 18;
     
    public static final int NC_PROFILE_WEBSUMMARY   = 19;
     
    public static final int NC_STUB_PERMISSION_RESULT = 20;
     
    public static final int NC_STUB_SVC_ARGS          = 22;
     
     

     
    public static native Object nativeExc(int code, Object a, Object b, Object c);

     

     
}

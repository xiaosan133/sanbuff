package com.sanbuff.ai.platform;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * 主进程 → 目标进程的控制器 binder：随启动 Intent 下发，目标执行器通过
 * CODE_REGISTER 把 IExecutor 交回来。
 *
 * 常量值与 descriptor 是跨进程协议（目标侧 native 按字面量使用），不要改。
 */
public final class AgentController {
    public static final String EXTRA_BUNDLE     = "AGENT_BUNDLE";
    public static final String EXTRA_CONTROLLER = "AGENT_CONTROLLER";
    public static final String HUB_DESCRIPTOR   = "com.vdesk.agent.IHub";
    public static final int    CODE_REGISTER    = 10;

    public static Bundle makeBundle() {
        Bundle b = new Bundle();
        b.putBinder(EXTRA_CONTROLLER, new HubBinder());
        return b;
    }

    /** 目标进程 → 主进程的注册通道。 */
    static final class HubBinder extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                reply.writeString(HUB_DESCRIPTOR);
                return true;
            }
            if (code == CODE_REGISTER) {
                data.setDataPosition(0);          /* 本地 transact 时位置可能停在末尾 */
                data.enforceInterface(HUB_DESCRIPTOR);
                String pkg = data.readString();
                String profile = data.readString();
                IBinder exec = data.readStrongBinder();
                int pid = Binder.getCallingPid();   /* 目标进程 pid（真实 maps 用） */
                AgentTargets.onRegister(exec, pkg, profile, pid);
                reply.writeNoException();
                reply.writeInt(0x52);
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    private AgentController() {
    }
}

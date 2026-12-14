package com.sanbuff.ai.platform;

import com.sanbuff.ai.agent.AgentKernel;

/** AgentKernel 的 Android/native 实现（libvhost 中的 agent_host_logic.c）。 */
public final class NativeAgentKernel implements AgentKernel {
    @Override
    public String catalogJson(String prefix) {
        return NativeTransport.nativeCatalogJson(prefix);
    }

    @Override
    public String catalogToolsJson() {
        return NativeTransport.nativeCatalogToolsJson();
    }

    @Override
    public String catalogGroup(String head) {
        return NativeTransport.nativeCatalogGroup(head);
    }

    @Override
    public int capabilityLevel(String cmd) {
        return NativeTransport.nativeCapabilityLevel(cmd);
    }

    @Override
    public boolean isDeveloperOnly(String cmd) {
        return NativeTransport.nativeIsDeveloperOnly(cmd);
    }

    @Override
    public void sessionRecord(String scope, String target, String head,
                              boolean ok, int bytes, long ms, int depth) {
        NativeTransport.nativeSessionRecord(scope, target, head, ok, bytes, ms, depth);
    }

    @Override
    public String sessionJson(String scope, int recent) {
        return NativeTransport.nativeSessionJson(scope, recent);
    }

    @Override
    public void sessionClear(String scope) {
        NativeTransport.nativeSessionClear(scope);
    }

    @Override
    public String authCheck(String cmd, int source, boolean vip,
                            boolean developer, boolean debug, boolean tokenOk) {
        return NativeTransport.nativeAuthCheck(cmd, source, vip, developer, debug, tokenOk);
    }

    @Override
    public String prompt(String kind) {
        return NativeTransport.nativeAgentPrompt(kind);
    }

    @Override
    public String actionCommand(String key, String arg) {
        return NativeTransport.nativeActionCommand(key, arg);
    }

    @Override
    public int commandRole(String cmd) {
        return NativeTransport.nativeCommandRole(cmd);
    }

    @Override
    public boolean memorySkipped(String head) {
        return NativeTransport.nativeMemorySkipped(head);
    }

    @Override
    public String dispatch(String cmd, String target, int source, boolean vip,
                           boolean developer, boolean debug, boolean tokenOk,
                           String scope) {
        return NativeTransport.nativeDispatch(cmd, target, source, vip,
                developer, debug, tokenOk, scope);
    }
}

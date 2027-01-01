package com.sanbuff.vdesk.agent;

import com.sanbuff.vdesk.VDeskApp;

import android.content.Intent;

import com.sanbuff.sdk.ai.chat.AgentChatActivityBase;

/**
 * 独立 Agent 对话页：Activity 通用壳在 SDK AgentChatActivityBase，
 * 业务核心在 AgentChatCore，与悬浮窗/工作台版本共用。
 */
public class AgentChatActivity extends AgentChatActivityBase implements AgentChatCore.Host {
    private AgentChatCore mCore;

    @Override
    public void openComponent(Class<?> cls) {
        try { startActivity(new Intent(this, cls)); } catch (Throwable ignored) { }
    }

    @Override
    public boolean floating() {
        return false;
    }

    @Override
    protected Object createChatBridge() {
        return new AgentChatCore.Bridge(mCore);
    }

    @Override
    protected void onChatCreate() {
        VDeskApp.ensureAgent();
        mCore = new AgentChatCore(this);
        try { new Thread(mCore::pruneOldFiles, "agent-chat-prune").start(); } catch (Throwable ignored) { }
    }

    @Override
    protected void onChatRendererGone() {
        if (mCore != null) {
            try { new Thread(mCore::cancelRunningAsync, "agent-chat-render-gone").start(); } catch (Throwable ignored) { }
        }
    }

    @Override
    protected void onChatDestroy() {
        if (mCore != null) mCore.onDestroy();
    }
}

package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.agent.AgentChatFloatService;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/** 悬浮窗 WebView 无法用 startActivityForResult，借这个透明 Activity 选文件并回传结果。 */
public class FloatFilePickActivity extends Activity {
    private static final int REQ_PICK = 1;
    private boolean mDelivered;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent chooser = AgentChatFloatService.takeChooserIntent();
        if (chooser == null) {
            mDelivered = true;
            AgentChatFloatService.deliverFileResult(null);
            finish();
            return;
        }
        try {
            startActivityForResult(Intent.createChooser(chooser, "选择文件"), REQ_PICK);
        } catch (Throwable t) {
            mDelivered = true;
            AgentChatFloatService.deliverFileResult(null);
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK) return;
        Uri[] results = null;
        try {
            if (resultCode == RESULT_OK && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null && clip.getItemCount() > 0) {
                    int n = clip.getItemCount();
                    java.util.ArrayList<Uri> list = new java.util.ArrayList<Uri>();
                    for (int i = 0; i < n; i++) {
                        Uri u = clip.getItemAt(i).getUri();
                        if (u != null) list.add(u);
                    }
                    if (!list.isEmpty()) results = list.toArray(new Uri[0]);
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
        } catch (Throwable ignored) { }
        mDelivered = true;
        AgentChatFloatService.deliverFileResult(results);
        finish();
    }

    @Override
    protected void onDestroy() {
        if (!mDelivered) {
            mDelivered = true;
            AgentChatFloatService.deliverFileResult(null);
        }
        super.onDestroy();
    }
}

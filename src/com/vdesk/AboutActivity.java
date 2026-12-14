package com.vdesk;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/** 关于：品牌与主张 + 官方链接（纯展示）。 */
public class AboutActivity extends Activity {
    private static final String SITE_URL = "https://www.sanbuff.cn";
    private static final String GITHUB_URL = "https://github.com/xiaosan133/sanbuff";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_about);
        findViewById(R.id.linkOfficial).setOnClickListener(v -> open(SITE_URL));
        findViewById(R.id.linkGithub).setOnClickListener(v -> open(GITHUB_URL));
    }

    private void open(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable ignored) {
        }
    }
}

package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.R;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/** 关于：品牌与主张 + 官方链接（纯展示）。 */
public class AboutActivity extends Activity {
    private static final String SITE_URL = "https://www.sanbuff.com";
    private static final String GITHUB_URL = "https://github.com/xiaosan133/sanbuff";
    private static final String LICENSES_ASSET = "licenses/THIRD-PARTY-NOTICES.txt";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_about);
        findViewById(R.id.linkOfficial).setOnClickListener(v -> open(SITE_URL));
        findViewById(R.id.linkGithub).setOnClickListener(v -> open(GITHUB_URL));
        findViewById(R.id.linkLicenses).setOnClickListener(v -> showLicenses());
    }

    private void open(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable ignored) {
        }
    }

    private void showLicenses() {
        String text;
        try (InputStream in = getAssets().open(LICENSES_ASSET)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            text = out.toString("UTF-8");
        } catch (Throwable e) {
            text = "开源许可文件读取失败";
        }
        new AlertDialog.Builder(this)
                .setTitle("开源许可")
                .setMessage(text)
                .setPositiveButton("关闭", null)
                .show();
    }
}

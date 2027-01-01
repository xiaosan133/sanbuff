package com.sanbuff.vdesk.ui;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/** 地图选点：WebView 加载 assets/location_picker.html（高德 JS，失败自动切 OSM），
 *  点“确定”把经纬度回传给设备修改页。 */
public class LocationPickerActivity extends Activity {

    private WebView mWeb;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mWeb = new WebView(this);
        setContentView(mWeb);

        WebSettings s = mWeb.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);

        /* 直接拿 Activity 当 JS 桥：d8 在这套无 Gradle 构建里不接受非静态内部类
         * （见 vdesk 构建约束），静态内部类还得再持有 Activity 引用，不如直接用自身。 */
        mWeb.addJavascriptInterface(this, "VDeskPicker");
        mWeb.setWebViewClient(new WebViewClient());

        double lat = getIntent().getDoubleExtra("lat", 39.908692);
        double lng = getIntent().getDoubleExtra("lng", 116.397477);
        mWeb.loadUrl("file:///android_asset/location_picker.html?lat=" + lat + "&lng=" + lng);
    }

    /** 页面点“确定”时回调（JS 线程）。 */
    @JavascriptInterface
    public void pick(final String lat, final String lng) {
        runOnUiThread(() -> {
            Intent d = new Intent();
            d.putExtra("lat", lat);
            d.putExtra("lng", lng);
            setResult(RESULT_OK, d);
            finish();
        });
    }

    @Override
    public void onBackPressed() {
        setResult(RESULT_CANCELED);
        finish();
    }

    @Override
    protected void onDestroy() {
        if (mWeb != null) {
            mWeb.removeJavascriptInterface("VDeskPicker");
            mWeb.destroy();
            mWeb = null;
        }
        super.onDestroy();
    }
}

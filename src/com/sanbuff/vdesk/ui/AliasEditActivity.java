package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.app.AppConfigFile;
import com.sanbuff.vdesk.app.AppInfo;
import com.sanbuff.vdesk.app.AppRepository;
import com.sanbuff.vdesk.diagnostic.DiagMqtt;
import com.sanbuff.vdesk.plugin.PluginForms;

import com.sanbuff.sdk.virtual.fingerprint.DeviceProfileStore;

import com.sanbuff.sdk.virtual.fingerprint.DeviceProfile;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.RadioButton;
import android.widget.TextView;

/** 应用设置：别名 + 加载路径 + 路径重定向。
 *
 *  别名按设备档案存（与原逻辑一致）；两组单选是**每应用一份**（跨档案共用），保存时同步
 *  写 `files/appcfg/<pkg>.cfg` —— 引擎在 JNI_OnLoad/apply_target 早读它（见 AppConfigFile）。 */
public class AliasEditActivity extends Activity {

    private String mPkg;
    private EditText mAlias;
    private RadioButton mRbSystem, mRbVirtualReal, mRbVirtualFake;
    private RadioButton mRbPlt, mRbSeccomp;
    private android.widget.Switch mSwWebFp;
    private android.widget.Switch mSwNoVerify;
    private java.util.ArrayList<PluginForms.FormState> mPluginForms =
            new java.util.ArrayList<PluginForms.FormState>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_alias_edit);

        mPkg = getIntent().getStringExtra("packageName");
        String label = getIntent().getStringExtra("label");

        final AppInfo app = findApp();
        final DeviceProfile active = DeviceProfileStore.get().getActive();

        ((TextView) findViewById(R.id.appName)).setText("应用设置 - " + label);
        ((TextView) findViewById(R.id.hint))
                .setText("别名应用到当前设备「" + active.id + "」；加载路径与重定向为全局（所有设备共用）");

        mAlias = findViewById(R.id.alias);
        mAlias.setHint("原名：" + label);
        mRbSystem = findViewById(R.id.rbSystemPath);
        mRbVirtualReal = findViewById(R.id.rbVirtualReal);
        mRbVirtualFake = findViewById(R.id.rbVirtualFake);
        mRbPlt = findViewById(R.id.rbPltHook);
        mRbSeccomp = findViewById(R.id.rbSeccomp);
        mSwWebFp = findViewById(R.id.swWebFp);
        mSwNoVerify = findViewById(R.id.swNoVerify);


        boolean installed = AppConfigFile.installed(this, mPkg);
        mRbSystem.setEnabled(installed);
        mRbSystem.setAlpha(installed ? 1f : 0.4f);
        ((TextView) findViewById(R.id.pathNote)).setText(installed
                ? "系统路径 = 本机已安装的 APK 真路径"
                : "本机未安装该应用，系统路径不可用");

        if (app != null) {
            String current = app.aliasFor(active.id);
            if (!current.equals(label)) {
                mAlias.setText(current);
            }
            int pathMode = app.pathMode;
            if (pathMode == AppInfo.PATH_SYSTEM && !installed) {
                /* 装过又卸载：保持旧设置只会在启动时 abort，这里直接修正并落盘。 */
                pathMode = AppInfo.PATH_VIRTUAL_FAKE;
                app.pathMode = pathMode;
                app.sysMissing = false;
                AppRepository.get().persist();
                AppConfigFile.write(this, app);
            }
            mRbSystem.setChecked(pathMode == AppInfo.PATH_SYSTEM);
            mRbVirtualReal.setChecked(pathMode == AppInfo.PATH_VIRTUAL_REAL);
            mRbVirtualFake.setChecked(pathMode == AppInfo.PATH_VIRTUAL_FAKE);
            mSwWebFp.setChecked(app.webFpEnabled);
            mSwNoVerify.setChecked(app.noVerifyEnabled);
            mRbPlt.setChecked(app.redirectMode == AppInfo.REDIRECT_PLT);
            mRbSeccomp.setChecked(app.redirectMode != AppInfo.REDIRECT_PLT);
        } else {
            mRbVirtualFake.setChecked(true);
            mRbSeccomp.setChecked(true);
            mSwWebFp.setChecked(false);
            mSwNoVerify.setChecked(true);
        }

        /* 括号里的说明弱化：字号小一档 + 弱色，避免跟主文案一样醒目。 */
        {
            int[] ids = {R.id.rbSystemPath, R.id.rbVirtualReal, R.id.rbVirtualFake,
                    R.id.rbPltHook, R.id.rbSeccomp};
            for (int id : ids) {
                android.view.View v = findViewById(id);
                if (v instanceof TextView) dimParenthetical((TextView) v);
            }
        }

        android.widget.LinearLayout pf = findViewById(R.id.pluginForms);
        String ctxJson = "{\"package\":\"" + mPkg + "\",\"scope\":\"" + mPkg + "\"}";
        mPluginForms = PluginForms.render(this, pf, "app_settings", ctxJson, mPkg);

        Button save = findViewById(R.id.btnSave);
        save.setOnClickListener(v -> {
            if (app != null) {
                app.setAlias(active.id, mAlias.getText().toString());
                app.pathMode = mRbSystem.isChecked() ? AppInfo.PATH_SYSTEM
                        : (mRbVirtualFake.isChecked() ? AppInfo.PATH_VIRTUAL_FAKE
                        : AppInfo.PATH_VIRTUAL_REAL);
                app.redirectMode = mRbPlt.isChecked() ? AppInfo.REDIRECT_PLT
                        : AppInfo.REDIRECT_SECCOMP;
                app.webFpEnabled = mSwWebFp.isChecked();
                app.noVerifyEnabled = mSwNoVerify.isChecked();
                if (app.pathMode != AppInfo.PATH_SYSTEM) app.sysMissing = false;
                AppRepository.get().persist();
                AppConfigFile.write(this, app);
            }
            for (PluginForms.FormState st : mPluginForms) {
                String vals = st.collect().toString();
                String r = com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeSaveSettings(st.plugin, st.placement, st.scope, vals);
                android.util.Log.i("PluginForms", "save " + st.plugin + " " + vals + " -> " + r);
                if (r != null && r.contains("\"ok\":false")) {
                    String msg = "插件保存失败: " + st.plugin;
                    try {
                        org.json.JSONObject eo = new org.json.JSONObject(r).optJSONObject("error");
                        if (eo != null && !eo.optString("message", "").isEmpty())
                            msg = eo.optString("message");
                    } catch (Throwable ignored) { }
                    android.widget.Toast.makeText(this, msg,
                            android.widget.Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            com.sanbuff.vdesk.diagnostic.DiagMqtt.republishHello();
            finish();
        });
    }

    /** 把文本里 “（…）” 这一段降一级：小字号 + 弱色。 */
    private void dimParenthetical(TextView tv) {
        CharSequence cs = tv.getText();
        if (cs == null) return;
        String s = cs.toString();
        int i = s.indexOf('（');
        if (i < 0) return;
        android.text.SpannableString sp = new android.text.SpannableString(s);
        sp.setSpan(new android.text.style.RelativeSizeSpan(0.82f), i, s.length(),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sp.setSpan(new android.text.style.ForegroundColorSpan(
                        getResources().getColor(R.color.vdesk_text_dim)), i, s.length(),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        tv.setText(sp);
    }

    private AppInfo findApp() {
        for (AppInfo a : AppRepository.get().getApps()) {
            if (a.packageName.equals(mPkg)) {
                return a;
            }
        }
        return null;
    }
}

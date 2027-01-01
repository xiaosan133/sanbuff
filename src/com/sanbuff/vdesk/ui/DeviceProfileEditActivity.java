package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.cloud.CloudDeviceProfiles;
import com.sanbuff.vdesk.diagnostic.DiagMqtt;
import com.sanbuff.vdesk.plugin.PluginForms;


import com.sanbuff.sdk.virtual.fingerprint.DeviceProfileStore;

import com.sanbuff.sdk.virtual.fingerprint.DeviceProfile;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.sanbuff.sdk.virtual.VApp;

/** 虚拟设备修改页：自洽参数只读摘要 + 代理（默认不启用）。 */
public class DeviceProfileEditActivity extends Activity {

    private String mId;
    private DeviceProfile mProfile;
    private int mIndex = -1;
    private java.util.ArrayList<PluginForms.FormState> mPluginForms = new java.util.ArrayList<PluginForms.FormState>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_device_profile_edit);

        mId = getIntent().getStringExtra("id");
        java.util.List<DeviceProfile> list = DeviceProfileStore.get().getProfiles();
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id != null && list.get(i).id.equals(mId)) {
                mProfile = list.get(i);
                mIndex = i;
                break;
            }
        }
        if (mProfile == null) {
            Toast.makeText(this, "设备不存在: " + mId, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        ((TextView) findViewById(R.id.title))
                .setText("设备设置 - " + mLabel(mId));

        /* 摘要来自 native：云端档案包与注入同源（UI 不抄表）。p0 = 系统原生。 */
        String summary = null;
        try {
            Object o = VApp.nativeExc(VApp.NC_PROFILE_SUMMARY, mId, null, null);
            if (o instanceof String) summary = (String) o;
        } catch (Throwable t) {
            android.util.Log.w("VDesk", "读档案摘要失败: " + t);
        }
        ((TextView) findViewById(R.id.summary))
                .setText(summary != null ? summary : "（该设备没有可展示的自洽参数）");

        /* WebView 指纹关键项（与注入脚本同源，只读）。 */
        String web = null;
        try {
            Object o = VApp.nativeExc(VApp.NC_PROFILE_WEBSUMMARY, mId, null, null);
            if (o instanceof String) web = (String) o;
        } catch (Throwable t) {
            android.util.Log.w("VDesk", "读 WebView 指纹摘要失败: " + t);
        }
        ((TextView) findViewById(R.id.webSummary))
                .setText(web != null ? web : "（无）");

        android.widget.LinearLayout pf = findViewById(R.id.pluginForms);
        String ctxJson = "{\"profile\":\"" + mId + "\",\"scope\":\"" + mId + "\"}";
        mPluginForms = PluginForms.render(this, pf, "device_edit", ctxJson, mId);

        findViewById(R.id.btnSave).setOnClickListener(v -> save());
    }

    private void save() {
        if (mIndex >= 0) DeviceProfileStore.get().update(mIndex, mProfile);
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
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                return;
            }
        }
        com.sanbuff.vdesk.diagnostic.DiagMqtt.republishHello();
        finish();
    }

    private String mLabel(String id) {
        String cloud = CloudDeviceProfiles.label(this, id);
        return cloud.isEmpty() ? DeviceProfileActivity.labelOf(id) : cloud;
    }

    private static double parseDouble(String s, double def) {
        if (s == null || s.trim().isEmpty()) return def;
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}

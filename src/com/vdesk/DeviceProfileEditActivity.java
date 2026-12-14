package com.vdesk;

import com.sanbuff.virtual.fingerprint.DeviceConfigFile;

import com.sanbuff.virtual.fingerprint.DeviceProfileStore;

import com.sanbuff.virtual.fingerprint.DeviceProfile;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.sanbuff.virtual.VApp;

/** 虚拟设备修改页：自洽参数只读摘要 + 代理（默认不启用）。 */
public class DeviceProfileEditActivity extends Activity {

    private String mId;
    private DeviceProfile mProfile;
    private int mIndex = -1;
    private EditText mProxyHost, mProxyPort;
    private Switch mSwProxy;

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

        mProxyHost = findViewById(R.id.proxyHost);
        mProxyPort = findViewById(R.id.proxyPort);
        mSwProxy = findViewById(R.id.swProxy);

        boolean vip = VDeskApp.isVipAccount(this);
        mSwProxy.setEnabled(vip);
        mSwProxy.setAlpha(vip ? 1f : 0.4f);
        mProxyHost.setEnabled(vip);
        mProxyHost.setAlpha(vip ? 1f : 0.4f);
        mProxyPort.setEnabled(vip);
        mProxyPort.setAlpha(vip ? 1f : 0.4f);
        TextView proxyNote = findViewById(R.id.proxyNote);
        if (proxyNote != null && !vip) {
            proxyNote.setText("代理为 VIP 及以上权益；当前账号仅可查看，不能启用。");
        }

        mSwProxy.setChecked(vip && mProfile.proxyEnabled);
        mProxyHost.setText(mProfile.proxyHost);
        mProxyPort.setText(mProfile.proxyPort > 0 ? String.valueOf(mProfile.proxyPort) : "");

        findViewById(R.id.btnSave).setOnClickListener(v -> save());
    }

    private void save() {
        boolean proxyOn = VDeskApp.isVipAccount(this) && mSwProxy.isChecked();
        String host = mProxyHost.getText().toString().trim();
        int port = (int) parseDouble(mProxyPort.getText().toString().trim(), 0);
        if (proxyOn) {
            if (host.isEmpty() || port <= 0 || port > 65535) {
                Toast.makeText(this, "启用代理时需填写 IP/主机和有效端口", Toast.LENGTH_SHORT).show();
                return;
            }
        }

        mProfile.proxyEnabled = proxyOn;
        mProfile.proxyHost = host;
        mProfile.proxyPort = port;

        if (mIndex >= 0) DeviceProfileStore.get().update(mIndex, mProfile);
        DeviceConfigFile.write(this, mProfile);   /* 引擎侧在 apply_target 读它 */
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

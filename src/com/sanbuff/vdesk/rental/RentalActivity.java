package com.sanbuff.vdesk.rental;

import com.sanbuff.vdesk.MainActivity;
import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.media.ProjectionHolder;
import com.sanbuff.vdesk.media.ProjectionService;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.Toast;

import com.sanbuff.sdk.virtual.fingerprint.DeviceProfile;
import com.sanbuff.sdk.virtual.fingerprint.DeviceProfileStore;
import com.sanbuff.vdesk.diagnostic.DiagMqtt;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 出租设置：选择虚拟设备、预计空闲时长、出租说明；确认后进入浮窗并锁定本应用。 */
public class RentalActivity extends Activity {
    private static final int REQ_OVERLAY = 41;
    private static final int REQ_PROJ = 0x5245;
    private final List<String> mProfiles = new ArrayList<>();
    private String mPendingProfile;
    private int mPendingMinutes;
    private int mPendingPrice;
    private String mPendingNote;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_rental);

        for (DeviceProfile p : DeviceProfileStore.get().getProfiles()) {
            if (p == null || p.id == null || p.id.isEmpty()) continue;
            mProfiles.add(p.id);
        }
        if (mProfiles.isEmpty()) {
            for (int i = 0; i <= 9; i++) mProfiles.add("p" + i);
        }

        Spinner sp = findViewById(R.id.rentalProfile);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, mProfiles);
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(ad);
        String want = getIntent() == null ? "" : getIntent().getStringExtra("profile");
        if (want != null && mProfiles.contains(want)) {
            sp.setSelection(mProfiles.indexOf(want));
        }

        EditText minutes = findViewById(R.id.rentalMinutes);
        minutes.setText("120");
        EditText price = findViewById(R.id.rentalPrice);
        price.setText("1");
        EditText note = findViewById(R.id.rentalNote);
        Button confirm = findViewById(R.id.rentalConfirm);
        confirm.setOnClickListener(v -> {
            String profile = String.valueOf(sp.getSelectedItem());
            int m;
            try {
                m = Integer.parseInt(minutes.getText().toString().trim());
            } catch (Throwable t) {
                m = 0;
            }
            if (m < 1 || m > 1440) {
                Toast.makeText(this, "时长需为 1-1440 分钟", Toast.LENGTH_SHORT).show();
                return;
            }
            int p;
            try {
                p = Integer.parseInt(price.getText().toString().trim());
            } catch (Throwable t) {
                p = 0;
            }
            if (p < 1 || p > 10000) {
                Toast.makeText(this, "报价需为 1-10000 积分/分钟",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请授予「悬浮窗」权限后再出租", Toast.LENGTH_LONG).show();
                try {
                    startActivityForResult(new Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName())), REQ_OVERLAY);
                } catch (Throwable ignored) {
                }
                return;
            }
            requestProjectionConsent(profile, m, p, note.getText().toString().trim());
        });
    }

    /** 出租虚拟设备需要录屏授权：先拿授权再开始出租。 */
    private void requestProjectionConsent(String profile, int minutes, int price, String note) {
        mPendingProfile = profile;
        mPendingMinutes = minutes;
        mPendingPrice = price;
        mPendingNote = note;
        if (ProjectionHolder.hasProjection()) {
            startRental(profile, minutes, price, note);
            return;
        }
        try {
            Intent svc = new Intent(this, ProjectionService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } catch (Throwable ignored) {
        }
        MediaProjectionManager mpm = (MediaProjectionManager)
                getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            Toast.makeText(this, "系统不支持录屏授权", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ);
        } catch (Throwable t) {
            Toast.makeText(this, "拉起录屏授权失败: " + t, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PROJ) return;
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "未授权录屏：无法开始出租", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            android.media.projection.MediaProjection p =
                    ProjectionHolder.acquire(this, resultCode, data);
            if (p == null) {
                Toast.makeText(this, "获取录屏授权失败", Toast.LENGTH_LONG).show();
                return;
            }
        } catch (Throwable t) {
            Toast.makeText(this, "获取录屏授权失败: " + t, Toast.LENGTH_LONG).show();
            return;
        }
        if (mPendingProfile != null) {
            startRental(mPendingProfile, mPendingMinutes, mPendingPrice, mPendingNote);
        }
    }

    private void startRental(String profile, int minutes, int price, String note) {
        /* 三种守护模式互斥：出租前停掉 PC 工作台、远程调试与 AI 浮窗。 */
        RentalOverlayService.stopOtherModes(this, RentalOverlayService.MODE_RENTAL);
        RentalStore.begin(this, profile, minutes, price, note);
        try {
            JSONObject o = new JSONObject();
            o.put("action", "list");
            o.put("profile", profile);
            o.put("duration_min", minutes);
            o.put("price_per_min", price);
            o.put("note", note);
            o.put("model", android.os.Build.MODEL);
            o.put("brand", android.os.Build.BRAND);
            o.put("android", android.os.Build.VERSION.RELEASE);
            o.put("sdk", android.os.Build.VERSION.SDK_INT);
            DiagMqtt.publishRental(o);
        } catch (Throwable ignored) {
        }
        /* 先回主页面，浮窗由 MainActivity.onResume 拉起。 */
        Intent home = new Intent(this, MainActivity.class);
        home.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(home);
        finish();
        Toast.makeText(this, "已进入出租模式，顶部信息条可停止", Toast.LENGTH_LONG).show();
    }
}

package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.CloudDeviceProfiles;
import com.sanbuff.vdesk.rental.RentalActivity;
import com.sanbuff.vdesk.rental.RentalOverlayService;
import com.sanbuff.vdesk.rental.RentalStore;

import com.sanbuff.sdk.virtual.fingerprint.DeviceProfileStore;

import org.json.JSONArray;
import org.json.JSONObject;

import com.sanbuff.sdk.virtual.fingerprint.DeviceProfile;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/** 虚拟设备列表：点击切换生效设备（多开数据区隔离）。 */
public class DeviceProfileActivity extends Activity {

    private ListView mList;
    private List<DeviceProfile> mProfiles;
    private TextView mCloudPreset;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_device_profile);

        mList = findViewById(R.id.list);
        mCloudPreset = findViewById(R.id.tvCloudPreset);
        mCloudPreset.setOnClickListener(v -> refreshCloud());
        Button btnNew = findViewById(R.id.btnNew);
        btnNew.setOnClickListener(v -> {
            DeviceProfile p = new DeviceProfile();
            DeviceProfileStore.get().add(p);
            Toast.makeText(this, "已新增设备 " + p.id, Toast.LENGTH_SHORT).show();
            refresh();
        });

        refresh();
        refreshCloud();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    void refresh() {
        mProfiles = DeviceProfileStore.get().getProfiles();
        mList.setAdapter(new ProfileAdapter(this, mProfiles));
    }

    /** 优先显示云端档案包里的机型，退回内置标签。 */
    String labelOfId(String id) {
        String cloud = CloudDeviceProfiles.label(this, id);
        return cloud.isEmpty() ? labelOf(id) : cloud;
    }

    void refreshCloud() {
        if (AuthStore.uid(this).isEmpty()) {
            mCloudPreset.setText("云端机型预设：登录后可用");
            return;
        }
        JSONObject cached = CloudDeviceProfiles.cached(this);
        if (cached != null) showCloud(cached);
        else mCloudPreset.setText("云端机型预设：加载中…");
        new Thread(new CloudLoad(this), "cloud-device").start();
    }

    void showCloud(JSONObject o) {
        JSONObject matched = o.optJSONObject("matched");
        JSONArray arr = o.optJSONArray("profiles");
        if (arr != null && arr.length() > 0) {
            JSONObject p = arr.optJSONObject(0);
            String name = p == null ? "" : p.optString("model_name", "");
            if (name.isEmpty() && matched != null) {
                name = matched.optString("marketing", "");
            }
            String soc = p == null ? "" : p.optString("soc", "");
            String screen = p == null ? "" : p.optString("screen_sizes", "");
            String sdk = p == null ? "" : p.optString("sdk_versions", "");
            StringBuilder sb = new StringBuilder("云端机型预设：");
            sb.append(name.isEmpty() ? "未知机型" : name);
            if (!soc.isEmpty()) sb.append(" · ").append(soc);
            if (!screen.isEmpty()) sb.append(" · ").append(screen);
            if (!sdk.isEmpty()) sb.append(" · SDK ").append(sdk);
            sb.append("（点按刷新）");
            mCloudPreset.setText(sb.toString());
        } else if (matched != null) {
            String brand = matched.optString("brand", "");
            String mk = matched.optString("marketing", "");
            mCloudPreset.setText("云端机型预设：" + brand + " " + mk
                    + "（已收录，暂无 Android 10+ 规格，点按刷新）");
        } else {
            mCloudPreset.setText("云端机型预设：未找到该机型（点按刷新）");
        }
    }

    private static final class CloudLoad implements Runnable {
        private final DeviceProfileActivity mA;

        CloudLoad(DeviceProfileActivity a) {
            mA = a;
        }

        @Override
        public void run() {
            CloudDeviceProfiles.ensurePack(mA);
            final JSONObject o = CloudDeviceProfiles.fetch(mA);
            mA.runOnUiThread(() -> {
                if (mA.isFinishing()) return;
                /* 档案包可能刚下载/刷新，重绑列表以更新机型名。 */
                mA.refresh();
                if (o != null) mA.showCloud(o);
            });
        }
    }

    /** 档案 id → 机型名（与引擎 jni/env/fingerprint_context.cpp 的 kProfiles 对应）。 */
    public static String labelOf(String id) {
        if (id == null) return "虚拟设备";
        switch (id) {
            case "p0": return "系统原生（不伪造）";
            case "p1": return "华为 nova 4e";
            case "p2": return "华为 P30 Lite";
            case "p3": return "荣耀 8X";
            case "p4": return "华为 nova 3i";
            case "p5": return "华为 P Smart 2019";
            case "p6": return "荣耀 10 Lite";
            case "p7": return "荣耀 Play 3";
            case "p8": return "华为 畅享 9 Plus";
            case "p9": return "Windows 桌面";
            default:   return "虚拟设备 " + id;
        }
    }

    private static class ProfileAdapter extends BaseAdapter {
        private final DeviceProfileActivity mOuter;
        private final List<DeviceProfile> mProfiles;

        ProfileAdapter(DeviceProfileActivity outer, List<DeviceProfile> profiles) {
            mOuter = outer;
            mProfiles = profiles;
        }

        @Override
        public int getCount() {
            return mProfiles.size();
        }

        @Override
        public Object getItem(int position) {
            return mProfiles.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(final int position, View convertView, ViewGroup parent) {
            if (convertView == null) {
                convertView = mOuter.getLayoutInflater().inflate(
                        R.layout.item_device_profile, parent, false);
            }
            final DeviceProfile p = mProfiles.get(position);
            ((TextView) convertView.findViewById(R.id.name))
                    .setText(mOuter.labelOfId(p.id));

            TextView activeMark = convertView.findViewById(R.id.activeMark);
            boolean isActive = DeviceProfileStore.get().getActive() == p;
            activeMark.setVisibility(isActive ? View.VISIBLE : View.GONE);

            ((TextView) convertView.findViewById(R.id.summary))
                    .setText("数据区：/virtual/" + p.id);
            ((TextView) convertView.findViewById(R.id.applied))
                    .setText("点击切换；右侧可编辑或出租");

            Button rent = convertView.findViewById(R.id.rent);
            rent.setVisibility(View.VISIBLE);
            final boolean renting = RentalStore.active(mOuter);
            final boolean mine = renting && p.id.equals(RentalStore.profile(mOuter));
            rent.setText(mine ? "停止出租" : "出租");
            rent.setOnClickListener(v -> {
                if (RentalStore.active(mOuter)) {
                    if (mine) {
                        RentalOverlayService.cancelRental(mOuter);
                        Toast.makeText(mOuter, "已停止出租", Toast.LENGTH_SHORT).show();
                        mOuter.refresh();
                    } else {
                        Toast.makeText(mOuter, "出租进行中，请先停止当前出租",
                                Toast.LENGTH_SHORT).show();
                    }
                    return;
                }
                if (AuthStore.uid(mOuter).isEmpty()
                        || AuthStore.token(mOuter).isEmpty()) {
                    Toast.makeText(mOuter, "出租需要先登录", Toast.LENGTH_SHORT).show();
                    mOuter.startActivity(new android.content.Intent(
                            mOuter, LoginActivity.class));
                    return;
                }
                android.content.Intent i = new android.content.Intent(
                        mOuter, RentalActivity.class);
                i.putExtra("profile", p.id);
                mOuter.startActivity(i);
            });

            convertView.findViewById(R.id.edit).setOnClickListener(v -> {
                android.content.Intent i = new android.content.Intent(
                        mOuter, DeviceProfileEditActivity.class);
                i.putExtra("id", p.id);
                mOuter.startActivity(i);
            });

            convertView.setOnClickListener(v -> {
                DeviceProfileStore.get().setActive(p);
                Toast.makeText(mOuter, "已切换到设备 " + p.id, Toast.LENGTH_SHORT).show();
                mOuter.refresh();
            });
            return convertView;
        }
    }
}

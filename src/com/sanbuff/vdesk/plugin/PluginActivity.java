package com.sanbuff.vdesk.plugin;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.ui.LoginActivity;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/** 插件页：frida/unicorn 等可选组件，登录后按版本扣积分下载。 */
public class PluginActivity extends Activity {

    private ListView mList;
    private TextView mBalance;
    private JSONArray mPlugins = new JSONArray();
    private int mPoints;
    private boolean mBusy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_plugins);
        mList = findViewById(R.id.list);
        mBalance = findViewById(R.id.tvBalance);
        findViewById(R.id.btnLocal).setOnClickListener(v ->
                startActivity(new Intent(this, LuaPluginActivity.class)));
        mBalance.setOnClickListener(v -> {
            if (AuthStore.uid(this).isEmpty()) {
                startActivity(new Intent(this, LoginActivity.class));
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        if (AuthStore.uid(this).isEmpty()) {
            mPlugins = new JSONArray();
            mPoints = 0;
            mBalance.setText("未登录：下载插件前请先登录（点此登录）");
            bind();
            return;
        }
        mBalance.setText("积分：加载中…");
        new Thread(() -> {
            try {
                final JSONObject o = PluginClient.list(this);
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    mPoints = o.optInt("points", 0);
                    mPlugins = o.optJSONArray("plugins");
                    if (mPlugins == null) mPlugins = new JSONArray();
                    mBalance.setText("积分：" + mPoints);
                    bind();
                });
            } catch (final Throwable t) {
                runOnUiThread(() -> {
                    if (!isFinishing()) mBalance.setText("加载失败：" + t.getMessage());
                });
            }
        }, "plugin-list").start();
    }

    private void bind() {
        mList.setAdapter(new PluginAdapter(this));
    }

    private void act(final JSONObject p) {
        if (AuthStore.uid(this).isEmpty()) {
            Toast.makeText(this, "下载插件需要先登录", Toast.LENGTH_SHORT).show();
            startActivity(new Intent(this, LoginActivity.class));
            return;
        }
        if (PluginClient.installed(this, p)) {
            new AlertDialog.Builder(this)
                    .setTitle("删除插件")
                    .setMessage("只删除本地文件，已扣积分不退还；再次下载会重新扣积分。")
                    .setPositiveButton("删除", (d, w) -> {
                        PluginClient.remove(this, p);
                        Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show();
                        bind();
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        final int cost = p.optInt("points", 0);
        if (cost > 0) {
            new AlertDialog.Builder(this)
                    .setTitle("下载 " + p.optString("name", p.optString("id")))
                    .setMessage("将扣 " + cost + " 积分（当前余额 " + mPoints + "）")
                    .setPositiveButton("下载", (d, w) -> startDownload(p))
                    .setNegativeButton("取消", null)
                    .show();
        } else {
            startDownload(p);
        }
    }

    private void startDownload(final JSONObject p) {
        if (mBusy) {
            Toast.makeText(this, "正在下载，请稍候…", Toast.LENGTH_SHORT).show();
            return;
        }
        mBusy = true;
        final String id = p.optString("id");
        long size = p.optLong("size", 0);
        Toast.makeText(this, "开始下载 " + id + "（"
                + String.format(Locale.US, "%.1f", size / 1048576.0) + " MB）…",
                Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final String r = PluginClient.install(this, id);
            runOnUiThread(() -> {
                mBusy = false;
                Toast.makeText(this, r, Toast.LENGTH_LONG).show();
                refresh();
            });
        }, "plugin-dl").start();
    }

    private static class PluginAdapter extends BaseAdapter {
        private final PluginActivity mA;

        PluginAdapter(PluginActivity a) {
            mA = a;
        }

        @Override
        public int getCount() {
            return mA.mPlugins.length();
        }

        @Override
        public Object getItem(int position) {
            return mA.mPlugins.optJSONObject(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) {
                convertView = mA.getLayoutInflater().inflate(
                        R.layout.item_plugin, parent, false);
            }
            final JSONObject p = mA.mPlugins.optJSONObject(position);
            if (p == null) return convertView;
            ((TextView) convertView.findViewById(R.id.name))
                    .setText(p.optString("name", p.optString("id")));
            long size = p.optLong("size", 0);
            ((TextView) convertView.findViewById(R.id.meta))
                    .setText(String.format(Locale.US, "v%s · %.1f MB · %d 积分",
                            p.optString("version", "?"), size / 1048576.0,
                            p.optInt("points", 0)));
            boolean installed = PluginClient.installed(mA, p);
            String status = installed
                    ? "已安装 v" + p.optString("version", "?")
                    : "未安装";
            if (installed) {
                String id = p.optString("id", "");
                if (InProcPluginLoader.hasDex(mA, id)) {
                    status += " · " + InProcPluginLoader.summary(id);
                }
            }
            ((TextView) convertView.findViewById(R.id.status)).setText(status);
            Button action = convertView.findViewById(R.id.action);
            action.setText(installed ? "删除" : "下载");
            action.setOnClickListener(v -> mA.act(p));
            return convertView;
        }
    }
}

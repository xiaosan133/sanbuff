package com.sanbuff.vdesk.plugin;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.diagnostic.DiagMqtt;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 本地插件管理：已安装插件列表 + 数据区 zip 自动搜索/勾选导入，支持删除。 */
public class LuaPluginActivity extends Activity {
    private static final long MAX_ZIP = 256L * 1024 * 1024;
    private static final int ZIP_SCAN_DEPTH = 5;
    private static final int REQ_STORAGE = 202;
    private static final int SCAN_THREADS = 6;
    private static final long SCAN_MAX_WAIT_MS = 30000;

    private ListView mList;
    private TextView mEmpty;
    private TextView mNote;
    private Button mBtnImport;
    private Button mBtnModeInstalled;
    private Button mBtnModeImport;
    private final ArrayList<JSONObject> mItems = new ArrayList<JSONObject>();

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private boolean mImportMode;
    private List<File> mZipFiles = new ArrayList<File>();
    private boolean[] mCheckedZips = new boolean[0];
    private ZipAdapter mZipAdapter;
    private int mScanSeq;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_lua_plugins);
        mList = findViewById(R.id.list);
        mEmpty = findViewById(R.id.tvEmpty);
        mNote = findViewById(R.id.tvNote);
        mBtnImport = findViewById(R.id.btnImport);
        mBtnModeInstalled = findViewById(R.id.btnModeInstalled);
        mBtnModeImport = findViewById(R.id.btnModeImport);
        mBtnModeInstalled.setOnClickListener(v -> setMode(false));
        mBtnModeImport.setOnClickListener(v -> setMode(true));
        mBtnImport.setOnClickListener(v -> doImportSelected());
        setMode(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mImportMode) scanImportZips();
        else refreshInstalled();
    }

    private boolean ensureStoragePermission() {
        if (Build.VERSION.SDK_INT < 23) return true;
        if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_STORAGE);
        return false;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_STORAGE) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            if (mImportMode) scanImportZips();
        } else {
            Toast.makeText(this, "需要存储权限才能搜索手机里的 zip 插件包", Toast.LENGTH_LONG).show();
        }
    }

    private File pluginDir() {
        File d = new File(getFilesDir(), "plugins");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    private void setMode(boolean importMode) {
        mImportMode = importMode;
        mBtnModeInstalled.setEnabled(importMode);
        mBtnModeImport.setEnabled(!importMode);
        mBtnImport.setVisibility(importMode ? View.VISIBLE : View.GONE);
        mNote.setText(importMode
                ? "自动搜索手机存储中的 .zip 插件包（内含 plugin.json：Lua 插件含 main.lua，SO 插件含 .so，DEX 插件含 .dex），勾选后导入到 files/plugins/"
                : "本地插件目录 files/plugins/：Lua 插件（main.lua）、SO 插件（.so）与 DEX 插件（.dex）；导入或删除后重启目标应用生效");
        if (importMode) {
            scanImportZips();
        } else {
            refreshInstalled();
        }
    }

    /* ==================== 已安装插件 ==================== */

    private void refreshInstalled() {
        mItems.clear();
        File dir = pluginDir();
        File[] files = dir.listFiles();
        if (files != null) {
            ArrayList<File> entries = new ArrayList<File>();
            for (File f : files) {
                if (f.isDirectory()) {
                    if (new File(f, "plugin.json").isFile()) entries.add(f);
                } else if (f.isFile() && f.getName().endsWith(".lua")) {
                    entries.add(f);
                }
            }
            Collections.sort(entries, (a, b) -> a.getName().compareTo(b.getName()));
            for (File f : entries) {
                try {
                    JSONObject o = f.isDirectory() ? readDirPlugin(f) : readFlatPlugin(f);
                    if (o != null) mItems.add(o);
                } catch (Throwable ignored) {
                }
            }
        }
        if (!mImportMode) {
            mEmpty.setText("暂无本地插件");
            mEmpty.setVisibility(mItems.isEmpty() ? View.VISIBLE : View.GONE);
            mList.setAdapter(new InstalledAdapter(this));
        }
    }

    private static String readText(File f) {
        try {
            byte[] b = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            in.close();
            return new String(b, 0, off, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private static String joinCaps(JSONObject m) {
        JSONArray caps = m.optJSONArray("capabilities");
        StringBuilder sb = new StringBuilder();
        if (caps != null) {
            for (int i = 0; i < caps.length(); i++) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(caps.optString(i));
            }
        }
        return sb.toString();
    }

    private static void collectSos(File dir, int depth, ArrayList<String> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isFile()) {
                if (f.getName().endsWith(".so")) out.add(f.getName());
            } else if (f.isDirectory() && depth > 0
                    && !f.getName().startsWith(".")) {
                collectSos(f, depth - 1, out);
            }
        }
    }

    private static String joinNames(ArrayList<String> names) {
        StringBuilder sb = new StringBuilder();
        for (String n : names) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(n);
        }
        return sb.toString();
    }

    /** 目录插件：plugins/<id>/plugin.json + main.lua 或原生 .so。 */
    private static JSONObject readDirPlugin(File dir) {
        String id = dir.getName();
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("name", id);
            o.put("kind", "dir");
            JSONObject m = null;
            boolean manifestOk = false;
            try {
                m = new JSONObject(readText(new File(dir, "plugin.json")));
                manifestOk = true;
            } catch (Throwable ignored) {
            }
            if (m != null) {
                o.put("name", m.optString("name", id));
                o.put("version", m.optString("version", ""));
                o.put("caps", joinCaps(m));
                JSONArray tools = m.optJSONArray("tools");
                o.put("tools", tools == null ? 0 : tools.length());
            }
            boolean hasLua = new File(dir, "main.lua").isFile();
            ArrayList<String> sos = new ArrayList<String>();
            collectSos(dir, 1, sos);
            Collections.sort(sos);
            String dexName = "";
            if (m != null) {
                String dn = m.optString("dex", "").trim();
                if (!dn.isEmpty() && !dn.contains("/") && !dn.contains("..")
                        && new File(dir, dn).isFile()) {
                    dexName = dn;
                }
            }
            String status;
            if (!manifestOk) {
                status = "plugin.json 解析失败（不会加载）";
            } else if (hasLua && !sos.isEmpty()) {
                status = "Lua + SO 插件 · " + joinNames(sos);
            } else if (hasLua) {
                status = "Lua 插件 · main.lua";
            } else if (!sos.isEmpty()) {
                status = "SO 插件 · " + joinNames(sos);
            } else if (!dexName.isEmpty()) {
                status = "DEX 插件 · " + dexName;
            } else {
                status = "缺少 main.lua / .so / .dex（不会加载）";
            }
            o.put("status", status);
        } catch (Throwable ignored) {
        }
        return o;
    }

    /** 兼容旧扁平插件：plugins/<id>.lua + <id>.json。 */
    private static JSONObject readFlatPlugin(File lua) {
        String id = lua.getName().substring(0, lua.getName().length() - 4);
        File json = new File(lua.getParentFile(), id + ".json");
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("name", id);
            o.put("kind", "flat");
            o.put("hasJson", json.isFile());
            boolean manifestOk = false;
            if (json.isFile()) {
                try {
                    JSONObject m = new JSONObject(readText(json));
                    manifestOk = true;
                    o.put("name", m.optString("name", id));
                    o.put("version", m.optString("version", ""));
                    o.put("caps", joinCaps(m));
                    JSONArray tools = m.optJSONArray("tools");
                    o.put("tools", tools == null ? 0 : tools.length());
                } catch (Throwable ignored) {
                }
            }
            o.put("status", !json.isFile()
                    ? "缺少同名 .json（不会加载）"
                    : (manifestOk ? "Lua 插件 · 已配对（.lua + .json）"
                            : "同名 .json 解析失败（不会加载）"));
        } catch (Throwable ignored) {
        }
        return o;
    }

    private void remove(JSONObject o) {
        final String id = o.optString("id", "");
        if (id.isEmpty()) return;
        boolean isDir = "dir".equals(o.optString("kind"));
        new AlertDialog.Builder(this)
                .setTitle("删除插件 " + id)
                .setMessage(isDir ? "删除 files/plugins/" + id + "/ 目录及其全部文件。"
                        : "删除 files/plugins/ 下的 .lua 与 .json 文件。")
                .setPositiveButton("删除", (d, w) -> {
                    File dir = pluginDir();
                    PluginClient.deleteRec(new File(dir, id));
                    new File(dir, id + ".lua").delete();
                    new File(dir, id + ".json").delete();
                    reloadPlugins();
                    Toast.makeText(this, "已删除 " + id, Toast.LENGTH_SHORT).show();
                    refreshInstalled();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static void reloadPlugins() {
        com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeReload();
        com.sanbuff.vdesk.diagnostic.DiagMqtt.republishHello();
    }

    /* ==================== 数据区 zip 导入 ==================== */

    private static boolean isZipName(String name) {
        return name != null && name.toLowerCase(Locale.US).endsWith(".zip");
    }

    private static boolean safePluginId(String id) {
        if (id == null || id.isEmpty() || id.contains("/") || id.contains("\\")
                || id.contains("..") || id.startsWith(".")) return false;
        return id.length() <= 120;
    }

    private static boolean skipScanDir(String dn) {
        return dn.equals("target_cache") || dn.equals("Android") || dn.startsWith(".");
    }

    private void submitScan(final ExecutorService pool, final AtomicInteger pending,
                            final File dir, final int depth, final int seq) {
        pool.execute(() -> {
            try {
                collectZipsParallel(dir, depth, seq, pool, pending);
            } catch (Throwable ignored) {
            } finally {
                if (pending.decrementAndGet() == 0) pool.shutdown();
            }
        });
    }

    private void collectZipsParallel(File dir, int depth, final int seq,
                                     ExecutorService pool, AtomicInteger pending) {
        if (dir == null || depth > ZIP_SCAN_DEPTH) return;
        String dn = dir.getName();
        if (skipScanDir(dn)) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isFile()) {
                if (isZipName(f.getName())) onZipFound(f, seq);
            } else if (f.isDirectory()) {
                if (depth >= ZIP_SCAN_DEPTH || skipScanDir(f.getName())) continue;
                pending.incrementAndGet();
                submitScan(pool, pending, f, depth + 1, seq);
            }
        }
    }

    /** 扫到一个就立即追加到 UI 列表，不等整轮扫描结束。 */
    private void onZipFound(final File f, final int seq) {
        mHandler.post(() -> {
            if (isFinishing() || seq != mScanSeq || !mImportMode) return;
            mZipFiles.add(f);
            mCheckedZips = Arrays.copyOf(mCheckedZips, mZipFiles.size());
            if (mZipAdapter != null) mZipAdapter.notifyDataSetChanged();
            mEmpty.setVisibility(View.GONE);
            refreshImportButton();
        });
    }

    private static String fmtSize(long n) {
        if (n >= 1024L * 1024 * 1024) return String.format(Locale.US, "%.2f GB", n / 1073741824.0);
        if (n >= 1024L * 1024) return String.format(Locale.US, "%.2f MB", n / 1048576.0);
        if (n >= 1024L) return String.format(Locale.US, "%.1f KB", n / 1024.0);
        return n + " B";
    }

    private void scanImportZips() {
        final int seq = ++mScanSeq;
        final boolean storageOk = ensureStoragePermission();
        final File root = Environment.getExternalStorageDirectory();
        mZipFiles = new ArrayList<File>();
        mCheckedZips = new boolean[0];
        mEmpty.setText("正在扫描…");
        mEmpty.setVisibility(View.VISIBLE);
        mZipAdapter = new ZipAdapter(this);
        mList.setAdapter(mZipAdapter);
        mBtnImport.setText("正在扫描…");
        mBtnImport.setEnabled(false);
        new Thread(() -> {
            if (storageOk) {
                ExecutorService pool = Executors.newFixedThreadPool(SCAN_THREADS);
                AtomicInteger pending = new AtomicInteger(1);
                submitScan(pool, pending, root, 0, seq);
                try {
                    if (!pool.awaitTermination(SCAN_MAX_WAIT_MS, TimeUnit.MILLISECONDS)) {
                        pool.shutdownNow();
                    }
                } catch (InterruptedException e) {
                    pool.shutdownNow();
                }
            }
            mHandler.post(() -> {
                if (isFinishing() || seq != mScanSeq || !mImportMode) return;
                if (mZipFiles.isEmpty()) {
                    mEmpty.setText(storageOk
                            ? "未找到 .zip 插件包（请拷贝到手机存储）"
                            : "未授权存储权限，无法搜索手机里的 .zip 插件包");
                    mEmpty.setVisibility(View.VISIBLE);
                }
                refreshImportButton();
            });
        }, "plugin-zip-scan").start();
    }

    void refreshImportButton() {
        int count = 0;
        for (boolean c : mCheckedZips) {
            if (c) count++;
        }
        mBtnImport.setText("导入所选 (" + count + ")");
        mBtnImport.setEnabled(count > 0 && mImportMode);
    }

    private static final class ImportResult {
        int ok;
        int skipped;
        final ArrayList<String> errors = new ArrayList<String>();
    }

    private void doImportSelected() {
        final List<File> sel = new ArrayList<File>();
        for (int i = 0; i < mZipFiles.size() && i < mCheckedZips.length; i++) {
            if (mCheckedZips[i]) sel.add(mZipFiles.get(i));
        }
        if (sel.isEmpty()) return;
        final int total = sel.size();
        final File dstDir = pluginDir();
        mBtnImport.setEnabled(false);
        mBtnImport.setText("导入中 0/" + total);
        new Thread(() -> {
            final ImportResult r = new ImportResult();
            int done = 0;
            for (File f : sel) {
                String name = f.getName();
                String id = name.substring(0, name.length() - 4);
                if (!safePluginId(id)) {
                    r.skipped++;
                    r.errors.add(name + ": 文件名非法");
                } else if (f.length() <= 0 || f.length() > MAX_ZIP) {
                    r.skipped++;
                    r.errors.add(name + ": 文件为空或过大");
                } else {
                    String err = PluginClient.extractZip(f, new File(dstDir, id));
                    if (err != null) {
                        r.skipped++;
                        r.errors.add(name + ": " + err);
                    } else {
                        r.ok++;
                    }
                }
                done++;
                final int p = done;
                mHandler.post(() -> {
                    if (!isFinishing()) mBtnImport.setText("导入中 " + p + "/" + total);
                });
            }
            if (r.ok > 0) reloadPlugins();
            mHandler.post(() -> {
                if (isFinishing()) return;
                Toast.makeText(this, "已导入 " + r.ok + " 个插件包"
                                + (r.skipped > 0 ? "，失败 " + r.skipped + " 个" : ""),
                        Toast.LENGTH_SHORT).show();
                setMode(false);
                if (!r.errors.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (String e : r.errors) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(e);
                    }
                    new AlertDialog.Builder(this)
                            .setTitle("部分插件包导入失败")
                            .setMessage(sb.toString())
                            .setPositiveButton("确定", null)
                            .show();
                }
            });
        }, "plugin-zip-import").start();
    }

    private static final class InstalledAdapter extends BaseAdapter {
        private final LuaPluginActivity mA;

        InstalledAdapter(LuaPluginActivity a) {
            mA = a;
        }

        @Override
        public int getCount() {
            return mA.mItems.size();
        }

        @Override
        public Object getItem(int position) {
            return mA.mItems.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) {
                convertView = mA.getLayoutInflater().inflate(
                        R.layout.item_lua_plugin, parent, false);
            }
            final JSONObject o = mA.mItems.get(position);
            ((TextView) convertView.findViewById(R.id.name))
                    .setText(o.optString("name", o.optString("id")) + "  (" + o.optString("id") + ")");
            String ver = o.optString("version", "");
            StringBuilder meta = new StringBuilder();
            if (!ver.isEmpty()) meta.append("v").append(ver).append(" · ");
            meta.append("工具 ").append(o.optInt("tools", 0));
            String caps = o.optString("caps", "");
            if (!caps.isEmpty()) meta.append(" · 能力: ").append(caps);
            ((TextView) convertView.findViewById(R.id.meta)).setText(meta.toString());
            ((TextView) convertView.findViewById(R.id.status))
                    .setText(o.optString("status", ""));
            Button action = convertView.findViewById(R.id.action);
            action.setOnClickListener(v -> mA.remove(o));
            return convertView;
        }
    }

    private static final class ZipAdapter extends BaseAdapter {
        private final LuaPluginActivity mA;

        ZipAdapter(LuaPluginActivity a) {
            mA = a;
        }

        @Override
        public int getCount() {
            return mA.mZipFiles.size();
        }

        @Override
        public Object getItem(int position) {
            return mA.mZipFiles.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) {
                convertView = mA.getLayoutInflater().inflate(
                        R.layout.item_import_zip, parent, false);
            }
            final File f = mA.mZipFiles.get(position);
            CheckBox check = convertView.findViewById(R.id.check);
            TextView label = convertView.findViewById(R.id.label);
            TextView status = convertView.findViewById(R.id.status);
            label.setText(f.getName());
            String id = f.getName().substring(0, f.getName().length() - 4);
            StringBuilder sb = new StringBuilder();
            String dirPath = f.getParent();
            try {
                String rootPath = Environment.getExternalStorageDirectory().getAbsolutePath();
                if (dirPath != null && dirPath.startsWith(rootPath)) {
                    dirPath = dirPath.substring(rootPath.length());
                    while (dirPath.startsWith("/")) dirPath = dirPath.substring(1);
                    if (dirPath.isEmpty()) dirPath = "/";
                }
            } catch (Throwable ignored) {
            }
            if (dirPath != null && !dirPath.isEmpty()) sb.append(dirPath).append(" · ");
            sb.append(fmtSize(f.length()));
            if (new File(mA.pluginDir(), id).isDirectory()) sb.append(" · 已安装（导入将覆盖）");
            status.setText(sb.toString());
            final int pos = position;
            check.setOnCheckedChangeListener(null);
            check.setChecked(pos < mA.mCheckedZips.length && mA.mCheckedZips[pos]);
            check.setEnabled(true);
            check.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (pos < mA.mCheckedZips.length) {
                    mA.mCheckedZips[pos] = isChecked;
                    mA.refreshImportButton();
                }
            });
            convertView.setOnClickListener(v -> check.toggle());
            return convertView;
        }
    }
}

package com.sanbuff.vdesk.plugin;

import com.sanbuff.vdesk.R;
import com.sanbuff.vdesk.agent.AgentBrowserActivity;
import com.sanbuff.vdesk.agent.LlmConfig;
import com.sanbuff.vdesk.agent.RouterTaskBackend;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.CloudDeviceProfiles;
import com.sanbuff.vdesk.diagnostic.DiagMqtt;
import com.sanbuff.vdesk.ui.DeviceProfileActivity;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.sanbuff.sdk.virtual.fingerprint.DeviceProfile;
import com.sanbuff.sdk.virtual.fingerprint.DeviceProfileStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * 插件个性化设置页：只支持插件自带 Web 设置页（manifest ui 或 ui/index.html）。
 * 原生声明式表单只用于 device_edit / app_settings 指定位置，不在这里渲染。
 */
public class PluginConfigActivity extends Activity {
    private static final int REQ_PICK_FILE = 42;
    private static final String TAG = "PluginUI";

    private String mPlugin = "";
    private String mName = "";
    private String mVersion = "";
    private String mDocs = "";
    private String mProfile = "";
    private WebView mWeb;
    private PluginBridge mBridge;
    private String mPickCb;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_plugin_config);

        mPlugin = safeId(getIntent().getStringExtra("plugin"));
        mName = getIntent().getStringExtra("name");
        if (mName == null || mName.isEmpty()) mName = mPlugin;
        for (PluginDesktop.Item it : PluginDesktop.list(this)) {
            if (mPlugin.equals(it.id)) {
                if (it.name != null && !it.name.isEmpty()) mName = it.name;
                mVersion = it.version == null ? "" : it.version;
                mDocs = it.docs == null ? "" : it.docs;
                break;
            }
        }
        mProfile = DeviceProfileStore.get().getActive().id;

        File ui = findUiEntry(this, mPlugin);
        if (ui != null) {
            showWebUi(ui);
            return;
        }
        showNoUi();
    }

    private static String safeId(String s) {
        if (s == null) return "";
        if (s.contains("/") || s.contains("\\") || s.contains("..")) return "";
        return s.trim();
    }

    private static String readText(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return bo.toString("UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    /** 定位插件自带的 Web 设置页入口（manifest ui 优先，否则 ui/index.html）。 */
    static File findUiEntry(Context c, String plugin) {
        if (plugin == null || plugin.isEmpty()) return null;
        File dir = new File(new File(c.getFilesDir(), "plugins"), plugin);
        if (!dir.isDirectory()) return null;
        File manifest = new File(dir, "plugin.json");
        if (!manifest.isFile()) return null;
        String rel = "ui/index.html";
        try {
            JSONObject o = new JSONObject(readText(manifest));
            String u = o.optString("ui", "").trim();
            if (!u.isEmpty()) rel = u;
        } catch (Throwable ignored) {
        }
        if (rel.startsWith("/") || rel.contains("..") || rel.contains("\\")) return null;
        File entry = new File(dir, rel);
        try {
            String canonDir = dir.getCanonicalPath() + File.separator;
            if (!entry.getCanonicalPath().startsWith(canonDir)) return null;
        } catch (Throwable t) {
            return null;
        }
        return entry.isFile() ? entry : null;
    }

    private void showNoUi() {
        TextView title = findViewById(R.id.title);
        title.setText("插件设置 - " + mName);
        TextView hint = findViewById(R.id.hint);
        String head = "插件 ID：" + mPlugin + (mVersion.isEmpty() ? "" : "  ·  版本 " + mVersion);
        hint.setText(mDocs.isEmpty() ? head : head + "\n\n" + mDocs);

        LinearLayout pf = findViewById(R.id.pluginForms);
        TextView none = new TextView(this);
        none.setText("该插件未提供个性化设置页（ui/index.html）");
        none.setTextColor(getResources().getColor(R.color.vdesk_text_dim));
        none.setPadding(0, 24, 0, 0);
        pf.addView(none);
        findViewById(R.id.btnSave).setVisibility(View.GONE);
    }

    private void showWebUi(File entry) {
        WebView web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#10131C"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setSupportZoom(false);
        web.setWebViewClient(new LocalUiClient());
        web.setWebChromeClient(new UiChrome());
        mBridge = new PluginBridge(this, web, mPlugin, mName, mVersion, mDocs, mProfile);
        web.addJavascriptInterface(mBridge, "VDeskPlugin");
        mWeb = web;
        setContentView(web);
        web.loadUrl("file://" + entry.getAbsolutePath());
    }

    void startPickFile(String cbId, String mime) {
        if (mWeb == null) return;
        if (mPickCb != null) {
            deliver(mWeb, cbId, "{\"ok\":false,\"error\":\"另一个文件选择正在进行\"}");
            return;
        }
        mPickCb = cbId;
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(mime == null || mime.isEmpty() ? "*/*" : mime);
            startActivityForResult(Intent.createChooser(i, "选择文件"), REQ_PICK_FILE);
        } catch (Throwable t) {
            mPickCb = null;
            deliver(mWeb, cbId, errorJson("无法打开文件选择器: " + t));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_FILE) return;
        final String cb = mPickCb;
        mPickCb = null;
        if (cb == null) return;
        final Uri uri = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
        final WebView web = mWeb;
        if (uri == null) {
            deliver(web, cb, "{\"ok\":false,\"cancelled\":true}");
            return;
        }
        new Thread(() -> {
            String out = copyPickedFile(this, mPlugin, uri);
            deliver(web, cb, out);
        }, "plugin-ui-file").start();
    }

    private static String errorJson(String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", msg == null ? "" : msg);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false}";
        }
    }

    private static String copyPickedFile(Context ctx, String plugin, Uri uri) {
        InputStream in = null;
        FileOutputStream out = null;
        try {
            String display = "file";
            try (Cursor c = ctx.getContentResolver().query(
                    uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0) {
                        String n = c.getString(idx);
                        if (n != null && !n.isEmpty()) display = n;
                    }
                }
            } catch (Throwable ignored) {
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < display.length() && sb.length() < 80; i++) {
                char ch = display.charAt(i);
                if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                        || (ch >= '0' && ch <= '9') || ch == '.' || ch == '_' || ch == '-') {
                    sb.append(ch);
                } else {
                    sb.append('_');
                }
            }
            String name = sb.length() == 0 ? "file" : sb.toString();
            File dir = new File(new File(ctx.getFilesDir(), "plugin_data"),
                    plugin + "/uploads");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return errorJson("创建上传目录失败");
            }
            File dst = new File(dir, System.currentTimeMillis() + "_" + name);
            in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return errorJson("无法读取文件");
            out = new FileOutputStream(dst);
            byte[] buf = new byte[65536];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            out.close();
            out = null;
            in.close();
            in = null;
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("path", dst.getAbsolutePath());
            o.put("name", name);
            o.put("size", total);
            return o.toString();
        } catch (Throwable t) {
            return errorJson("复制文件失败: " + t);
        } finally {
            try { if (out != null) out.close(); } catch (Throwable ignored) { }
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
        }
    }

    static void deliver(WebView web, String cbId, String result) {
        if (web == null) return;
        final String js = "window.__vdeskPluginCallback&&window.__vdeskPluginCallback("
                + JSONObject.quote(cbId == null ? "" : cbId) + ","
                + JSONObject.quote(result == null ? "" : result) + ");";
        evalJs(web, js);
    }

    static void evalJs(WebView web, final String js) {
        if (web == null) return;
        web.post(() -> {
            try { web.evaluateJavascript(js, null); } catch (Throwable ignored) { }
        });
    }

    @Override
    public void onBackPressed() {
        if (mWeb != null && mWeb.canGoBack()) {
            mWeb.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (mWeb != null) {
            try {
                mWeb.removeJavascriptInterface("VDeskPlugin");
                mWeb.stopLoading();
                mWeb.destroy();
            } catch (Throwable ignored) {
            }
            mWeb = null;
        }
        mBridge = null;
        super.onDestroy();
    }

    /** 本地插件页 WebViewClient：file:// 留在页内，外部链接交给系统浏览器。 */
    private static final class LocalUiClient extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            if (url == null || url.startsWith("file://")) return false;
            try {
                view.getContext().startActivity(
                        new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Throwable ignored) {
            }
            return true;
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            android.util.Log.i(TAG, "plugin ui loaded: " + url);
        }
    }

    private static final class UiChrome extends WebChromeClient {
        @Override
        public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
            android.util.Log.i(TAG, "console: " + m.message()
                    + " @" + m.sourceId() + ":" + m.lineNumber());
            return true;
        }
    }

    /** 插件设置页 JS bridge（window.VDeskPlugin）。 */
    public static final class PluginBridge {
        private final Activity mAct;
        private final WebView mWeb;
        private final String mId, mName, mVersion, mDocs, mProfile;
        private volatile String mChatTaskId = "";
        private volatile boolean mChatRunning = false;

        PluginBridge(Activity act, WebView web, String id, String name,
                     String version, String docs, String profile) {
            mAct = act;
            mWeb = web;
            mId = id;
            mName = name;
            mVersion = version;
            mDocs = docs;
            mProfile = profile;
        }

        @JavascriptInterface
        public String getInfo() {
            try {
                JSONObject o = new JSONObject();
                o.put("id", mId);
                o.put("name", mName);
                o.put("version", mVersion);
                o.put("docs", mDocs);
                o.put("profile", mProfile);
                return o.toString();
            } catch (Throwable t) {
                return "{}";
            }
        }

        /** 插件级配置读取（plugin_data/<id>/config.json）。 */
        @JavascriptInterface
        public String getConfig() {
            try {
                File f = new File(new File(new File(mAct.getFilesDir(), "plugin_data"), mId),
                        "config.json");
                if (!f.isFile()) return "{}";
                return readText(f);
            } catch (Throwable t) {
                return "{}";
            }
        }

        /** 插件级配置保存（plugin_data/<id>/config.json）。 */
        @JavascriptInterface
        public String saveConfig(String json) {
            try {
                if (json == null || json.isEmpty()) json = "{}";
                new JSONObject(json);
                File dir = new File(new File(mAct.getFilesDir(), "plugin_data"), mId);
                if (!dir.isDirectory() && !dir.mkdirs()) return errorJson("建目录失败");
                File f = new File(dir, "config.json");
                File tmp = new File(dir, "config.json.tmp");
                FileOutputStream out = new FileOutputStream(tmp);
                try {
                    out.write(json.getBytes("UTF-8"));
                } finally {
                    out.close();
                }
                if (!tmp.renameTo(f)) {
                    f.delete();
                    tmp.renameTo(f);
                }
                try { com.sanbuff.vdesk.diagnostic.DiagMqtt.republishHello(); } catch (Throwable ignored) {
                }
                JSONObject r = new JSONObject();
                r.put("ok", true);
                return r.toString();
            } catch (Throwable t) {
                return errorJson("保存失败: " + t);
            }
        }

        /** 虚拟设备列表（设备代理插件设置页用）：默认当前设备。 */
        @JavascriptInterface
        public String getDevices() {
            try {
                JSONArray arr = new JSONArray();
                java.util.List<DeviceProfile> ps = DeviceProfileStore.get().getProfiles();
                for (DeviceProfile p : ps) {
                    if (p == null || p.id == null || p.id.isEmpty()) continue;
                    JSONObject o = new JSONObject();
                    o.put("id", p.id);
                    String label = "";
                    try { label = CloudDeviceProfiles.label(mAct, p.id); } catch (Throwable ignored) {
                    }
                    if (label == null || label.isEmpty()) label = DeviceProfileActivity.labelOf(p.id);
                    o.put("label", label);
                    o.put("active", p.id.equals(mProfile));
                    arr.put(o);
                }
                JSONObject r = new JSONObject();
                r.put("devices", arr);
                r.put("current", mProfile);
                return r.toString();
            } catch (Throwable t) {
                return errorJson("读取设备失败: " + t);
            }
        }

        @JavascriptInterface
        public String getSettings() {
            try {
                String ctx = "{\"profile\":\"" + mProfile + "\",\"scope\":\"" + mProfile + "\"}";
                String raw = com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeUiSchema("device_edit", ctx);
                JSONObject root = new JSONObject(raw == null ? "{}" : raw);
                JSONArray forms = root.optJSONArray("forms");
                for (int i = 0; forms != null && i < forms.length(); i++) {
                    JSONObject f = forms.optJSONObject(i);
                    if (f != null && mId.equals(f.optString("plugin", ""))) {
                        JSONObject values = f.optJSONObject("values");
                        return values == null ? "{}" : values.toString();
                    }
                }
                return "{}";
            } catch (Throwable t) {
                return "{}";
            }
        }

        @JavascriptInterface
        public String saveSettings(String valuesJson) {
            try {
                String r = com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeSaveSettings(mId, "device_edit",
                        mProfile, valuesJson == null || valuesJson.isEmpty() ? "{}" : valuesJson);
                if (r != null && r.contains("\"ok\":true")) {
                    try {
                        com.sanbuff.vdesk.diagnostic.DiagMqtt.republishHello();
                    } catch (Throwable ignored) {
                    }
                }
                return r == null ? "{}" : r;
            } catch (Throwable t) {
                return errorJson("保存失败: " + t);
            }
        }

        @JavascriptInterface
        public void callTool(final String cbId, final String tool, final String argsJson) {
            new Thread(() -> {
                String res;
                try {
                    if (!VdeskPluginAuth.allowedLuaTool(tool)) {
                        res = "{\"ok\":false,\"error\":{\"code\":\"auth\",\"message\":\"plugin tool permission denied\"}}";
                    } else {
                        res = com.sanbuff.sdk.plugin.runtime.LuaPluginHost.nativeCallTool(tool,
                                argsJson == null || argsJson.isEmpty() ? "{}" : argsJson);
                        if (res == null || res.isEmpty()) res = "{}";
                    }
                } catch (Throwable t) {
                    res = errorJson("调用插件工具失败: " + t);
                }
                deliver(mWeb, cbId, res);
            }, "plugin-ui-tool").start();
        }

        /** 编辑器聊天：本地 AgentLoop（宿主/插件后端）执行，模型走当前配置（本地或云端代理）。
         *  结果通过回调返回 {ok, reply}。payload: {text, context:{project_id, assets[]}} */
        @JavascriptInterface
        public void agentChat(final String cbId, final String payloadJson) {
            new Thread(() -> {
                String res;
                try {
                    res = runAgentChat(payloadJson);
                } catch (Throwable t) {
                    res = errorJson("聊天失败: " + t);
                }
                deliver(mWeb, cbId, res);
            }, "plugin-ui-chat").start();
        }

        /** 取消进行中的编辑器聊天（本地任务，TaskRuntime.cancel）。 */
        @JavascriptInterface
        public void agentCancel(final String cbId, final String taskId) {
            new Thread(() -> {
                String res;
                try {
                    if (!mChatRunning) {
                        res = errorJson("当前没有进行中的聊天任务");
                    } else {
                        try { com.sanbuff.sdk.ai.agent.TaskRuntime.cancel(); } catch (Throwable ignored) { }
                        JSONObject o = new JSONObject();
                        o.put("ok", true);
                        o.put("task_id", mChatTaskId == null ? "" : mChatTaskId);
                        res = o.toString();
                    }
                } catch (Throwable t) {
                    res = errorJson("取消失败: " + t);
                }
                deliver(mWeb, cbId, res);
            }, "plugin-ui-chat-cancel").start();
        }

        private String runAgentChat(String payloadJson) {
            try {
                JSONObject p = new JSONObject(payloadJson == null || payloadJson.isEmpty()
                        ? "{}" : payloadJson);
                String text = p.optString("text", "").trim();
                if (text.isEmpty()) return errorJson("消息为空");
                JSONObject ctx = p.optJSONObject("context");
                StringBuilder goal = new StringBuilder();
                goal.append("【编辑器】这是编辑器内的对话，当前没有虚拟目标在运行：不要调用 dump / vopen / 点击等屏幕操作，"
                        + "直接使用 mcp__plugin__ 编辑器工具完成，最后用中文简要汇报结果。\n");
                if (ctx != null) {
                    String pid = ctx.optString("project_id", "");
                    String sid = ctx.optString("script_id", "");
                    String cid = ctx.optString("character_id", "");
                    JSONArray assets = ctx.optJSONArray("assets");
                    if (!pid.isEmpty() || !sid.isEmpty() || !cid.isEmpty()
                            || (assets != null && assets.length() > 0)) {
                        goal.append("【编辑器上下文】");
                        if (!pid.isEmpty()) goal.append("当前项目 project_id=").append(pid).append("；");
                        if (!sid.isEmpty()) goal.append("当前脚本 script_id=").append(sid).append("；");
                        if (!cid.isEmpty()) goal.append("当前角色 character_id=").append(cid).append("；");
                        if (assets != null && assets.length() > 0) {
                            goal.append("已选素材：");
                            for (int i = 0; i < assets.length() && i < 20; i++) {
                                if (i > 0) goal.append("、");
                                goal.append(assets.optString(i, ""));
                            }
                            goal.append("；");
                        }
                        goal.append("\n");
                    }
                }
                goal.append(text);
                if (!LlmConfig.usable(mAct)) {
                    return errorJson(LlmConfig.cloudAgent(mAct)
                            ? "未登录账号：云端模型需要先登录"
                            : "未配置模型：请先在设置里配置模型或开启云端模型");
                }
                final String runId = "local-" + System.currentTimeMillis();
                mChatTaskId = runId;
                mChatRunning = true;
                final StringBuilder log = new StringBuilder();
                final int[] n = {0};
                com.sanbuff.sdk.ai.agent.TaskRuntime.setProgress((type, payload) -> {
                    if (type == null) return;
                    if ("stream".equals(type) || "reasoning".equals(type)
                            || "llm_wait".equals(type)) return;
                    if (n[0] >= 200) return;
                    n[0]++;
                    if (log.length() > 0) log.append('\n');
                    log.append('#').append(n[0]).append(' ').append(type);
                    String brief = payload == null ? ""
                            : payload.replace('\n', ' ').replace('\r', ' ').trim();
                    if (brief.length() > 140) brief = brief.substring(0, 140) + "…";
                    if (!brief.isEmpty()) log.append(" → ").append(brief);
                    try {
                        JSONObject pj = new JSONObject();
                        pj.put("task_id", runId);
                        pj.put("log", log.toString());
                        pj.put("steps", n[0]);
                        evalJs(mWeb,
                                "window.__vdeskPluginChatProgress&&window.__vdeskPluginChatProgress("
                                        + JSONObject.quote(pj.toString()) + ");");
                    } catch (Throwable ignored) { }
                });
                String out;
                try {
                    out = com.sanbuff.sdk.ai.agent.TaskRuntime.run(
                            new RouterTaskBackend(""), goal.toString(), null,
                            20, 600000L, null, null, null, true);
                } finally {
                    com.sanbuff.sdk.ai.agent.TaskRuntime.setProgress(null);
                    mChatRunning = false;
                    if (runId.equals(mChatTaskId)) mChatTaskId = "";
                }
                String reply = replyOfTaskOut(out);
                String lg = log.toString().trim();
                JSONObject o = new JSONObject();
                o.put("ok", true);
                String body = reply.isEmpty() ? "完成" : reply;
                o.put("reply", lg.isEmpty() ? body : (body + "\n\n" + lg));
                o.put("task_id", runId);
                return o.toString();
            } catch (Throwable t) {
                return errorJson("聊天失败: " + t);
            }
        }

        private static String replyOfTaskOut(String out) {
            if (out == null) return "";
            String str = out.trim();
            if (!str.startsWith("{")) return str;
            try {
                JSONObject o = new JSONObject(str);
                if (o.has("view")) {
                    String r = o.optString("render", "").trim();
                    if (!r.isEmpty()) return r;
                }
                String sum = o.optString("summary", "").trim();
                if (!sum.isEmpty()) return sum;
                String error = o.optString("error", "").trim();
                if (!error.isEmpty()) return error;
                JSONArray actions = o.optJSONArray("actions");
                JSONArray results = o.optJSONArray("results");
                JSONArray statuses = o.optJSONArray("taskStatus");
                if (actions != null && actions.length() > 0) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < actions.length() && i < 20; i++) {
                        sb.append(i + 1).append(". ")
                                .append(actions.optString(i, ""))
                                .append(" → ")
                                .append(results != null ? results.optString(i, "") : "")
                                .append(" [")
                                .append(statuses != null ? statuses.optString(i, "") : "")
                                .append("]\n");
                    }
                    return sb.toString().trim();
                }
                return "";
            } catch (Throwable ignored) {
                return str;
            }
        }

        /** 页面刷新后的挂接：本地任务不支持（重新发起即可）。 */
        @JavascriptInterface
        public void agentAttach(final String cbId, final String taskId) {
            new Thread(() -> deliver(mWeb, cbId,
                    errorJson("本地任务不支持挂接（请重新发起）")), "plugin-ui-chat-attach").start();
        }

        /** 打开 AI 助手页（内置浏览器/目标 App 自动化），可携带要执行的指令。 */
        @JavascriptInterface
        public void openAgentAssistant(final String prompt) {
            mAct.runOnUiThread(() -> {
                try {
                    Intent i = new Intent(mAct, AgentBrowserActivity.class);
                    i.putExtra("prompt", prompt == null ? "" : prompt);
                    mAct.startActivity(i);
                } catch (Throwable t) {
                    deliver(mWeb, null, errorJson("打开 AI 助手失败: " + t));
                }
            });
        }

        @JavascriptInterface
        public void pickFile(final String cbId, final String mime) {
            mAct.runOnUiThread(() -> {
                if (mAct instanceof PluginConfigActivity) {
                    ((PluginConfigActivity) mAct).startPickFile(cbId, mime);
                } else {
                    deliver(mWeb, cbId, errorJson("不支持文件选择"));
                }
            });
        }

        @JavascriptInterface
        public void toast(final String msg) {
            mAct.runOnUiThread(() -> Toast.makeText(mAct,
                    msg == null ? "" : msg, Toast.LENGTH_SHORT).show());
        }

        @JavascriptInterface
        public void close() {
            mAct.runOnUiThread(() -> mAct.finish());
        }

        /** 读取 files 目录内文件为 data URL（用于设置页预览图片）。 */
        @JavascriptInterface
        public String readDataUrl(String path, int maxKb) {
            try {
                if (path == null || path.isEmpty()) return "";
                File base = mAct.getFilesDir().getCanonicalFile();
                File f = new File(path).getCanonicalFile();
                if (!f.getPath().startsWith(base.getPath() + File.separator)) return "";
                if (!f.isFile()) return "";
                int cap = Math.max(1, Math.min(maxKb <= 0 ? 512 : maxKb, 4096)) * 1024;
                if (f.length() > cap) return "";
                FileInputStream in = new FileInputStream(f);
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && bo.size() < cap) {
                    bo.write(buf, 0, Math.min(n, cap - bo.size()));
                }
                in.close();
                String low = f.getName().toLowerCase();
                String mime = "image/png";
                if (low.endsWith(".jpg") || low.endsWith(".jpeg")) mime = "image/jpeg";
                else if (low.endsWith(".webp")) mime = "image/webp";
                else if (low.endsWith(".gif")) mime = "image/gif";
                return "data:" + mime + ";base64,"
                        + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
            } catch (Throwable t) {
                return "";
            }
        }

        /** 保存前端生成的 data URL 图片（裁剪结果）到 plugin_data/<id>/uploads/，返回 {ok,path,name,size}。 */
        @JavascriptInterface
        public void saveDataUrl(final String cbId, final String name, final String dataUrl) {
            new Thread(() -> {
                String res;
                try {
                    if (dataUrl == null || !dataUrl.startsWith("data:image/")) {
                        res = errorJson("仅支持 data:image/ 图片");
                    } else {
                        int comma = dataUrl.indexOf(',');
                        String head = comma > 0 ? dataUrl.substring(0, comma) : "";
                        String payload = comma > 0 ? dataUrl.substring(comma + 1) : "";
                        byte[] bytes = Base64.decode(payload, Base64.DEFAULT);
                        if (bytes == null || bytes.length == 0) {
                            res = errorJson("图片数据为空");
                        } else {
                            File dir = new File(mAct.getFilesDir(),
                                    "plugin_data/" + mId + "/uploads");
                            if (!dir.isDirectory() && !dir.mkdirs()) {
                                res = errorJson("创建上传目录失败");
                            } else {
                                String ext = head.contains("png") ? ".png"
                                        : (head.contains("webp") ? ".webp" : ".jpg");
                                String clean = name == null ? ""
                                        : name.replaceAll("[^A-Za-z0-9._-]", "_");
                                if (clean.isEmpty()) clean = "img";
                                int dot = clean.lastIndexOf('.');
                                if (dot > 0) clean = clean.substring(0, dot);
                                File dst = new File(dir, "crop_" + System.currentTimeMillis()
                                        + "_" + clean + ext);
                                FileOutputStream out = new FileOutputStream(dst);
                                out.write(bytes);
                                out.close();
                                JSONObject o = new JSONObject();
                                o.put("ok", true);
                                o.put("path", dst.getAbsolutePath());
                                o.put("name", dst.getName());
                                o.put("size", bytes.length);
                                res = o.toString();
                            }
                        }
                    }
                } catch (Throwable t) {
                    res = errorJson("保存图片失败: " + t);
                }
                deliver(mWeb, cbId, res);
            }, "plugin-ui-save-img").start();
        }
    }
}

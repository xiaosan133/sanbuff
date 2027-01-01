package com.sanbuff.vdesk.agent;

import android.content.Context;

import com.sanbuff.sdk.ai.platform.AgentHttpHandler;
import com.sanbuff.sdk.ai.platform.AgentHttpResponse;
import com.sanbuff.sdk.virtual.fingerprint.DeviceProfile;
import com.sanbuff.sdk.virtual.fingerprint.DeviceProfileStore;
import com.sanbuff.vdesk.app.AppConfigFile;
import com.sanbuff.vdesk.app.AppInfo;
import com.sanbuff.vdesk.app.AppRepository;
import com.sanbuff.vdesk.app.AppInventory;
import com.sanbuff.vdesk.cloud.AuthStore;
import com.sanbuff.vdesk.cloud.CloudAgentClient;
import com.sanbuff.vdesk.cloud.CloudDeviceProfiles;
import com.sanbuff.vdesk.cloud.PairClient;
import com.sanbuff.vdesk.cloud.PcPairStore;
import com.sanbuff.vdesk.ui.DeviceProfileActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 手机 HTTP 设置服务（宿主路由 /settings，经统一网关 token 鉴权）。
 * 模型配置 + 设备/显示模式/虚拟设备/应用 WebView 指纹/插件启用/抓包 Hook/代理与定位/清理。
 * 每个设置项独立 POST 接口，页面上各自保存。
 */
public final class VdeskSettingsHttp implements AgentHttpHandler {
    private static final String[][] PRESETS = {
            {"DeepSeek · deepseek-chat", "https://api.deepseek.com/v1", "deepseek-chat"},
            {"DeepSeek · deepseek-reasoner", "https://api.deepseek.com/v1", "deepseek-reasoner"},
            {"OpenAI · gpt-4o-mini", "https://api.openai.com/v1", "gpt-4o-mini"},
            {"Moonshot · moonshot-v1-8k", "https://api.moonshot.cn/v1", "moonshot-v1-8k"},
            {"通义千问 · qwen-plus",
                    "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus"},
    };
    private static final String HOOKS_DEFAULT =
            "{\"hooks\":["
                    + "{\"kind\":\"ssl_write\",\"enabled\":true,\"module\":\"\","
                    + "\"symbol\":\"SSL_write\",\"caller\":\"\",\"offset\":0},"
                    + "{\"kind\":\"ssl_read\",\"enabled\":true,\"module\":\"\","
                    + "\"symbol\":\"SSL_read\",\"caller\":\"\",\"offset\":0},"
                    + "{\"kind\":\"ssl_free\",\"enabled\":true,\"module\":\"\","
                    + "\"symbol\":\"SSL_free\",\"caller\":\"\",\"offset\":0},"
                    + "{\"kind\":\"aead_open\",\"enabled\":true,\"module\":\"\","
                    + "\"symbol\":\"EVP_AEAD_CTX_open\",\"caller\":\"\",\"offset\":0},"
                    + "{\"kind\":\"aead_seal\",\"enabled\":true,\"module\":\"\","
                    + "\"symbol\":\"EVP_AEAD_CTX_seal\",\"caller\":\"\",\"offset\":0}]}";

    private final Context mCtx;

    public VdeskSettingsHttp(Context ctx) {
        mCtx = ctx.getApplicationContext();
    }

    private static AgentHttpResponse json(int status, String s) {
        return AgentHttpResponse.of(status, "application/json; charset=utf-8", s);
    }

    private static String errJson(String msg) {
        try {
            return new JSONObject().put("ok", false).put("error", msg).toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"internal\"}";
        }
    }

    private byte[] readAsset(String name) {
        try (InputStream in = mCtx.getAssets().open(name)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String readText(File f) {
        if (f == null || !f.isFile()) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private static void writeTextAtomic(File f, String text) throws Exception {
        File dir = f.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IllegalStateException("建目录失败 " + dir);
        }
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(f)) {
            if (f.exists() && !f.delete()) throw new IllegalStateException("写文件失败 " + f);
            if (!tmp.renameTo(f)) throw new IllegalStateException("写文件失败 " + f);
        }
    }

    private static JSONObject readJson(File f) {
        String s = readText(f);
        if (s.isEmpty()) return null;
        try {
            return new JSONObject(s);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String sanitize(String in) {
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            for (int i = 0; i < in.length(); i++) {
                char c = in.charAt(i);
                if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') {
                    sb.append(c);
                } else {
                    sb.append('_');
                }
            }
        }
        return sb.length() == 0 ? "_" : sb.toString();
    }

    private File pluginConfig(String id) {
        return new File(new File(new File(mCtx.getFilesDir(), "plugin_data"), id),
                "config.json");
    }

    private static boolean enabledFile(File f) {
        String s = readText(f);
        return !s.isEmpty() && s.charAt(0) != '0';
    }

    private static void writeEnabledFile(File f, boolean on) throws Exception {
        writeTextAtomic(f, on ? "1" : "0");
    }

    private static boolean hasPlacement(JSONObject manifest, String placement) {
        JSONArray arr = manifest == null ? null : manifest.optJSONArray("placements");
        for (int i = 0; arr != null && i < arr.length(); i++) {
            if (placement.equals(arr.optString(i, ""))) return true;
        }
        return false;
    }

    /* ---------------- 模型配置（原有） ---------------- */

    private JSONObject modelJson() throws Exception {
        JSONObject cfg = LlmConfig.read(mCtx);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("baseUrl", LlmConfig.base(cfg));
        o.put("model", LlmConfig.model(cfg));
        o.put("apiKey", LlmConfig.key(cfg));
        o.put("cloudAgent", LlmConfig.cloudAgent(mCtx));
        o.put("logged", !AuthStore.token(mCtx).isEmpty());
        o.put("uid", AuthStore.uid(mCtx));
        JSONArray ps = new JSONArray();
        for (String[] p : PRESETS) {
            ps.put(new JSONObject().put("label", p[0]).put("baseUrl", p[1]).put("model", p[2]));
        }
        o.put("presets", ps);
        return o;
    }

    private AgentHttpResponse saveModel(byte[] body) {
        try {
            JSONObject in = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String base = in.optString("baseUrl", "").trim();
            String model = in.optString("model", "").trim();
            String key = in.optString("apiKey", "").trim();
            boolean oldCloud = LlmConfig.cloudAgent(mCtx);
            boolean wantCloud = in.has("cloudAgent") ? in.optBoolean("cloudAgent", false) : oldCloud;
            if (!base.isEmpty() || !model.isEmpty() || !key.isEmpty()) {
                String r = LlmConfig.save(mCtx, base, key, model);
                if (!"ok".equals(r)) return json(400, errJson(r));
            }
            JSONObject res = new JSONObject();
            res.put("ok", true);
            if (wantCloud != oldCloud) {
                LlmConfig.setCloudAgent(mCtx, wantCloud);
                if (wantCloud) {
                    CloudAgentClient.Res cr = CloudAgentClient.enable(mCtx);
                    res.put("cloudEnableOk", cr.ok);
                    if (!cr.ok) res.put("cloudEnableError", cr.error);
                } else {
                    res.put("cloudEnableOk", true);
                }
            } else {
                res.put("cloudEnableOk", true);
            }
            res.put("model", modelJson());
            return json(200, res.toString());
        } catch (Throwable t) {
            return json(400, errJson("ERR " + t));
        }
    }

    private AgentHttpResponse validateModel(byte[] body) {
        try {
            JSONObject in = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String r = LlmConfig.validate(in.optString("baseUrl", ""),
                    in.optString("apiKey", ""), in.optString("model", ""));
            JSONObject o = new JSONObject();
            o.put("ok", "ok".equals(r));
            o.put("result", r);
            return json(200, o.toString());
        } catch (Throwable t) {
            return json(400, errJson("ERR " + t));
        }
    }

    /* ---------------- 总览 ---------------- */

    private JSONObject deviceJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("deviceName", PcPairStore.deviceName(mCtx));
            o.put("defaultName", android.os.Build.MODEL);
            o.put("displayName", PcPairStore.displayName(mCtx));
            o.put("autoTasks", PcPairStore.autoTasks(mCtx));
            o.put("displayMode", AgentDisplayMode.get(mCtx));
            o.put("displayModeLabel", AgentDisplayMode.label(mCtx));
            o.put("floatAllowed", AgentDisplayMode.canFloat(mCtx));
        } catch (Throwable t) {
            try {
                o.put("ok", false).put("error", "ERR " + t);
            } catch (Throwable ignored) {
            }
        }
        return o;
    }

    private JSONArray profilesJson() {
        JSONArray arr = new JSONArray();
        try {
            String activeId = DeviceProfileStore.activeId();
            List<DeviceProfile> ps = DeviceProfileStore.get().getProfiles();
            for (DeviceProfile p : ps) {
                if (p == null || p.id == null || p.id.isEmpty()) continue;
                String label = "";
                try {
                    label = CloudDeviceProfiles.label(mCtx, p.id);
                } catch (Throwable ignored) {
                }
                if (label == null || label.isEmpty()) label = DeviceProfileActivity.labelOf(p.id);
                JSONObject o = new JSONObject();
                o.put("id", p.id);
                o.put("label", label);
                o.put("active", p.id.equals(activeId));
                arr.put(o);
            }
        } catch (Throwable ignored) {
        }
        return arr;
    }

    private JSONArray appsJson() {
        JSONArray arr = new JSONArray();
        try {
            List<AppInfo> apps = AppRepository.get().getApps();
            for (AppInfo a : apps) {
                if (a == null || a.packageName == null || a.packageName.isEmpty()) continue;
                JSONObject o = new JSONObject();
                o.put("pkg", a.packageName);
                o.put("label", a.label == null || a.label.isEmpty() ? a.packageName : a.label);
                o.put("webFp", a.webFpEnabled);
                arr.put(o);
            }
        } catch (Throwable ignored) {
        }
        return arr;
    }

    private JSONArray pluginsJson() {
        JSONArray out = new JSONArray();
        try {
            List<AppInfo> apps = AppRepository.get().getApps();
            File root = new File(mCtx.getFilesDir(), "plugins");
            File[] dirs = root.listFiles();
            if (dirs == null) return out;
            java.util.Arrays.sort(dirs, (a, b) -> a.getName().compareTo(b.getName()));
            for (File d : dirs) {
                if (!d.isDirectory()) continue;
                String id = d.getName();
                JSONObject m = readJson(new File(d, "plugin.json"));
                if (m == null) continue;
                JSONObject o = new JSONObject();
                o.put("id", id);
                o.put("name", m.optString("name", id));
                o.put("version", m.optString("version", ""));
                JSONArray pls = new JSONArray();
                JSONArray srcPl = m.optJSONArray("placements");
                boolean appSettings = false;
                for (int i = 0; srcPl != null && i < srcPl.length(); i++) {
                    String s = srcPl.optString(i, "");
                    if (s.isEmpty()) continue;
                    pls.put(s);
                    if ("app_settings".equals(s)) appSettings = true;
                }
                o.put("placements", pls);
                o.put("appSettings", appSettings);
                if (appSettings) {
                    JSONObject en = new JSONObject();
                    File pd = new File(new File(mCtx.getFilesDir(), "plugin_data"), id);
                    for (AppInfo a : apps) {
                        if (a == null || a.packageName == null || a.packageName.isEmpty()) continue;
                        File ef = new File(pd, "app_settings_" + sanitize(a.packageName) + ".enabled");
                        en.put(a.packageName, enabledFile(ef));
                    }
                    o.put("enabledApps", en);
                }
                out.put(o);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private JSONObject hooksObj() {
        JSONObject o = null;
        try {
            o = readJson(new File(new File(new File(mCtx.getFilesDir(), "plugin_data"),
                    "capture"), "hooks.json"));
        } catch (Throwable ignored) {
        }
        if (o == null || o.optJSONArray("hooks") == null) {
            try {
                o = new JSONObject(HOOKS_DEFAULT);
            } catch (Throwable t) {
                o = new JSONObject();
            }
        }
        return o;
    }

    private JSONObject proxyJson(String profile) {
        JSONObject o = new JSONObject();
        try {
            JSONObject cfg = readJson(pluginConfig("device_proxy"));
            if (cfg == null) cfg = new JSONObject();
            o.put("profile", profile);
            o.put("enabled", cfg.optBoolean(profile + "_proxy_enabled", false));
            o.put("host", cfg.optString(profile + "_proxy_host", ""));
            o.put("port", cfg.optInt(profile + "_proxy_port", 0));
        } catch (Throwable t) {
            // 保持空对象
        }
        return o;
    }

    private JSONObject locationJson(String profile) {
        JSONObject o = new JSONObject();
        try {
            JSONObject cfg = readJson(pluginConfig("location_target"));
            if (cfg == null) cfg = new JSONObject();
            o.put("profile", profile);
            Object lat = cfg.opt(profile + "_lat");
            Object lng = cfg.opt(profile + "_lng");
            o.put("lat", lat == null || lat == JSONObject.NULL ? "" : String.valueOf(lat));
            o.put("lng", lng == null || lng == JSONObject.NULL ? "" : String.valueOf(lng));
        } catch (Throwable ignored) {
        }
        return o;
    }

    private long dirSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        long total = 0;
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) total += dirSize(c);
        return total;
    }

    private long countFiles(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return 1;
        long n = 0;
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) n += countFiles(c);
        return n;
    }

    private JSONObject cleanJson() {
        JSONObject o = new JSONObject();
        try {
            File tmp = new File(mCtx.getFilesDir(), "tmp");
            File out = new File(mCtx.getFilesDir(), "out");
            o.put("tmpBytes", dirSize(tmp));
            o.put("outBytes", dirSize(out));
            o.put("outFiles", countFiles(out));
        } catch (Throwable ignored) {
        }
        return o;
    }

    private AgentHttpResponse overview() {
        try {
            String profile = DeviceProfileStore.activeId();
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("model", modelJson());
            o.put("device", deviceJson());
            o.put("profiles", profilesJson());
            o.put("apps", appsJson());
            o.put("plugins", pluginsJson());
            o.put("hooks", hooksObj().optJSONArray("hooks"));
            o.put("proxy", proxyJson(profile));
            o.put("location", locationJson(profile));
            o.put("clean", cleanJson());
            return json(200, o.toString());
        } catch (Throwable t) {
            return json(500, errJson("ERR " + t));
        }
    }

    /* ---------------- 独立设置项保存 ---------------- */

    private AgentHttpResponse saveDevice(byte[] body) {
        try {
            JSONObject in = new JSONObject(new String(body, StandardCharsets.UTF_8));
            if (in.has("displayMode")) {
                String mode = in.optString("displayMode", "");
                if (!AgentDisplayMode.NORMAL.equals(mode)
                        && !AgentDisplayMode.FLOAT.equals(mode)
                        && !AgentDisplayMode.WORKBENCH.equals(mode)) {
                    return json(400, errJson("不支持的显示模式"));
                }
                if (AgentDisplayMode.FLOAT.equals(mode) && !AgentDisplayMode.canFloat(mCtx)) {
                    return json(400, errJson("未授予「显示在其他应用上层」权限，请先在手机端授权"));
                }
                AgentDisplayMode.set(mCtx, mode);
            }
            if (in.has("deviceName")) {
                String name = in.optString("deviceName", "").trim();
                PcPairStore.setDeviceName(mCtx, name);
                if (PcPairStore.bound(mCtx)) {
                    new Thread(() -> {
                        try {
                            PairClient.heartbeat(mCtx, PcPairStore.deviceId(mCtx),
                                    PcPairStore.secret(mCtx), PcPairStore.displayName(mCtx),
                                    AppInventory.installed(mCtx));
                        } catch (Throwable ignored) {
                        }
                    }, "settings-name-report").start();
                }
            }
            if (in.has("autoTasks")) {
                boolean on = in.optBoolean("autoTasks", false);
                PcPairStore.setAutoTasks(mCtx, on);
                if (on) TaskWorker.start(mCtx);
            }
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("device", deviceJson());
            return json(200, res.toString());
        } catch (Throwable t) {
            return json(400, errJson("ERR " + t));
        }
    }

    private AgentHttpResponse saveProfile(byte[] body) {
        try {
            JSONObject in = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String id = in.optString("id", "").trim();
            if (id.isEmpty()) return json(400, errJson("缺少设备档案 id"));
            List<DeviceProfile> ps = DeviceProfileStore.get().getProfiles();
            DeviceProfile hit = null;
            for (DeviceProfile p : ps) {
                if (p != null && id.equals(p.id)) {
                    hit = p;
                    break;
                }
            }
            if (hit == null) return json(404, errJson("设备档案不存在: " + id));
            DeviceProfileStore.get().setActive(hit);
            String activeId = DeviceProfileStore.activeId();
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("profiles", profilesJson());
            res.put("proxy", proxyJson(activeId));
            res.put("location", locationJson(activeId));
            return json(200, res.toString());
        } catch (Throwable t) {
            return json(400, errJson("ERR " + t));
        }
    }

    private AgentHttpResponse saveApp(byte[] body) {
        try {
            JSONObject in = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String pkg = in.optString("package", "").trim();
            boolean webFp = in.optBoolean("webFp", false);
            if (pkg.isEmpty()) return json(400, errJson("缺少包名"));
            AppInfo hit = null;
            for (AppInfo a : AppRepository.get().getApps()) {
                if (a != null && pkg.equals(a.packageName)) {
                    hit = a;
                    break;
                }
            }
            if (hit == null) return json(404, errJson("应用未导入: " + pkg));
            hit.webFpEnabled = webFp;
            AppRepository.get().persist();
            AppConfigFile.write(mCtx, hit);
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("apps", appsJson());
            return json(200, res.toString());
        } catch (Throwable t) {
            return json(400, errJson("ERR " + t));
        }
    }

    private AgentHttpResponse savePluginEnabled(byte[] body) {
        try {
            JSONObject in = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String plugin = in.optString("plugin", "").trim();
            String app = in.optString("app", "").trim();
            boolean on = in.optBoolean("enabled", false);
            if (plugin.isEmpty() || app.isEmpty()) return json(400, errJson("缺少 plugin/app"));
            File dir = new File(new File(mCtx.getFilesDir(), "plugins"), plugin);
            File manifest = new File(dir, "plugin.json");
            if (!manifest.isFile()) return json(404, errJson("插件未安装: " + plugin));
            JSONObject m = readJson(manifest);
            if (!hasPlacement(m, "app_settings")) {
                return json(400, errJson("插件不支持按应用启用"));
            }
            File pd = new File(new File(mCtx.getFilesDir(), "plugin_data"), plugin);
            writeEnabledFile(new File(pd, "app_settings_" + sanitize(app) + ".enabled"), on);
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("plugins", pluginsJson());
            return json(200, res.toString());
        } catch (Throwable t) {
            return json(400, errJson("ERR " + t));
        }
    }

    private AgentHttpResponse saveHook(byte[] body) {
        try {
            JSONObject in = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String kind = in.optString("kind", "").trim();
            boolean on = in.optBoolean("enabled", false);
            JSONObject cfg = hooksObj();
            JSONArray hooks = cfg.optJSONArray("hooks");
            if (hooks == null) hooks = new JSONArray();
            boolean found = false;
            for (int i = 0; i < hooks.length(); i++) {
                JSONObject h = hooks.optJSONObject(i);
                if (h != null && kind.equals(h.optString("kind", ""))) {
                    h.put("enabled", on);
                    found = true;
                }
            }
            if (!found) return json(404, errJson("Hook 点不存在: " + kind));
            cfg.put("hooks", hooks);
            File f = new File(new File(new File(mCtx.getFilesDir(), "plugin_data"),
                    "capture"), "hooks.json");
            writeTextAtomic(f, cfg.toString());
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("hooks", hooks);
            return json(200, res.toString());
        } catch (Throwable t) {
            return json(400, errJson("ERR " + t));
        }
    }

    private AgentHttpResponse saveProxy(byte[] body) {
        try {
            JSONObject in = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String profile = in.optString("profile", "").trim();
            if (profile.isEmpty()) profile = DeviceProfileStore.activeId();
            boolean enabled = in.optBoolean("enabled", false);
            String host = in.optString("host", "").trim();
            int port = in.optInt("port", 0);
            if (port < 0 || port > 65535) return json(400, errJson("端口范围 1-65535"));
            if (enabled && (host.isEmpty() || port <= 0)) {
                return json(400, errJson("启用代理需要填写主机和端口"));
            }
            File f = pluginConfig("device_proxy");
            JSONObject cfg = readJson(f);
            if (cfg == null) cfg = new JSONObject();
            cfg.put(profile + "_proxy_enabled", enabled);
            cfg.put(profile + "_proxy_host", host);
            cfg.put(profile + "_proxy_port", port);
            writeTextAtomic(f, cfg.toString());
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("proxy", proxyJson(profile));
            return json(200, res.toString());
        } catch (Throwable t) {
            return json(400, errJson("ERR " + t));
        }
    }

    private AgentHttpResponse saveLocation(byte[] body) {
        try {
            JSONObject in = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String profile = in.optString("profile", "").trim();
            if (profile.isEmpty()) profile = DeviceProfileStore.activeId();
            String latS = in.optString("lat", "").trim();
            String lngS = in.optString("lng", "").trim();
            File f = pluginConfig("location_target");
            JSONObject cfg = readJson(f);
            if (cfg == null) cfg = new JSONObject();
            if (latS.isEmpty() && lngS.isEmpty()) {
                cfg.remove(profile + "_lat");
                cfg.remove(profile + "_lng");
            } else {
                double lat = Double.parseDouble(latS);
                double lng = Double.parseDouble(lngS);
                if (!(lat >= -90 && lat <= 90)) return json(400, errJson("纬度范围 -90 ~ 90"));
                if (!(lng >= -180 && lng <= 180)) return json(400, errJson("经度范围 -180 ~ 180"));
                cfg.put(profile + "_lat", lat);
                cfg.put(profile + "_lng", lng);
            }
            writeTextAtomic(f, cfg.toString());
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("location", locationJson(profile));
            return json(200, res.toString());
        } catch (Throwable t) {
            return json(400, errJson("ERR " + t));
        }
    }

    private static long[] clearChildren(File dir) {
        long[] out = new long[]{0, 0};
        if (dir == null || !dir.isDirectory()) return out;
        File[] fs = dir.listFiles();
        if (fs == null) return out;
        for (File c : fs) {
            long[] r = deleteTree(c);
            out[0] += r[0];
            out[1] += r[1];
        }
        return out;
    }

    private static long[] deleteTree(File f) {
        long[] out = new long[]{0, 0};
        if (f == null || !f.exists()) return out;
        if (f.isDirectory()) {
            File[] fs = f.listFiles();
            if (fs != null) {
                for (File c : fs) {
                    long[] r = deleteTree(c);
                    out[0] += r[0];
                    out[1] += r[1];
                }
            }
            f.delete();
            out[1]++;
        } else {
            long len = f.length();
            if (f.delete()) {
                out[0] += len;
                out[1]++;
            }
        }
        return out;
    }

    private AgentHttpResponse clean(byte[] body) {
        try {
            JSONObject in = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String target = in.optString("target", "").trim();
            File dir;
            if ("tmp".equals(target)) {
                dir = new File(mCtx.getFilesDir(), "tmp");
            } else if ("out".equals(target)) {
                dir = new File(mCtx.getFilesDir(), "out");
            } else {
                return json(400, errJson("target 只能是 tmp 或 out"));
            }
            long[] r = clearChildren(dir);
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("freedBytes", r[0]);
            res.put("removed", r[1]);
            res.put("clean", cleanJson());
            return json(200, res.toString());
        } catch (Throwable t) {
            return json(400, errJson("ERR " + t));
        }
    }

    @Override
    public AgentHttpResponse handle(String method, String path, String query, byte[] body) {
        try {
            if (path == null || path.isEmpty()) path = "/";
            if ("GET".equals(method) && (path.equals("/") || path.equals("/index.html"))) {
                byte[] html = readAsset("settings/index.html");
                if (html == null) return AgentHttpResponse.text(500, "settings page missing");
                AgentHttpResponse r = new AgentHttpResponse();
                r.status = 200;
                r.contentType = "text/html; charset=utf-8";
                r.body = html;
                return r;
            }
            if ("GET".equals(method) && path.equals("/api/overview")) {
                return overview();
            }
            if ("GET".equals(method) && path.equals("/api/model")) {
                return json(200, modelJson().toString());
            }
            if ("POST".equals(method) && path.equals("/api/model")) {
                return saveModel(body == null ? new byte[0] : body);
            }
            if ("POST".equals(method) && path.equals("/api/model/validate")) {
                return validateModel(body == null ? new byte[0] : body);
            }
            byte[] b = body == null ? new byte[0] : body;
            if ("POST".equals(method) && path.equals("/api/device")) return saveDevice(b);
            if ("POST".equals(method) && path.equals("/api/profile")) return saveProfile(b);
            if ("POST".equals(method) && path.equals("/api/app")) return saveApp(b);
            if ("POST".equals(method) && path.equals("/api/plugin/enabled")) {
                return savePluginEnabled(b);
            }
            if ("POST".equals(method) && path.equals("/api/capture/hooks")) return saveHook(b);
            if ("POST".equals(method) && path.equals("/api/debug/proxy")) return saveProxy(b);
            if ("POST".equals(method) && path.equals("/api/debug/location")) return saveLocation(b);
            if ("POST".equals(method) && path.equals("/api/clean")) return clean(b);
            return null;
        } catch (Throwable t) {
            return json(500, errJson("ERR " + t));
        }
    }
}

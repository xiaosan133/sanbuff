# SanBuff 插件开发文档

[English](PLUGIN-DEV.en.md) | 简体中文


本文介绍 SanBuff 插件的运行模型、目录结构、`plugin.json` 清单、四种插件形态（目标进程 Lua / 目标进程 C、宿主进程 C、宿主进程 Java DEX）的开发方式，以及打包分发与 UI 配置约定。

相关参考：

- 插件 SDK 头文件与示例：[plugins/sdk/README.md](../plugins/sdk/README.md)、`plugins/sdk/vdesk_plugin.h`、`plugins/sdk/plugin_lua.h`
- 示例插件源码：`plugins/device_proxy`、`plugins/location_target`（Lua）、`plugins/capstone`、`plugins/unicorn`、`plugins/frida`（C）、`plugins/dex`、`plugins/ecj`（Java DEX）

## 1. 插件形态

| 形态 | 运行位置 | 入口文件 | 典型用途 | 示例 |
| --- | --- | --- | --- | --- |
| Lua 插件 | 目标 App 进程（target） | `main.lua` | 拦截系统服务回包、改属性/代理、小逻辑 | `device_proxy`、`location_target` |
| 原生 C 插件 | 目标 App 进程（target） | `lib*.so`（`vdesk_plugin_entry`） | 内嵌库能力（反汇编/模拟执行）、hook/内存操作 | `capstone`、`unicorn`、`frida` |
| 原生 C 插件 | 宿主主进程（host） | `lib*.so`（`vdesk_plugin_entry`） | 主进程能力、注册 HTTP 路由、跨进程服务 | 抓包插件（单独分发） |
| Java DEX 插件 | 宿主主进程（host） | `*.dex` + `dex_class` | 工具型能力（DEX 分析、编译等）、WebView 隧道 | `dex`、`ecj`；`dsh`（单独分发） |

`runtime` 决定插件在哪些进程加载：`["target"]`、`["host"]` 或同时 `["host","target"]`（可分别用 `host_lib` / `target_lib` 提供两岸实现）。

> 说明：`capture`（抓包）、`dsh`（DSH 远端控制）、`editor`（AI 剪辑）暂不在本仓库分发；其 manifest 字段约定与本文一致。

## 2. 目录与配置约定

插件安装到应用私有目录：

```
files/
  plugins/<id>/
    plugin.json          # 插件清单（必需）
    main.lua             # Lua 插件入口
    lib<id>.so           # 原生插件库（manifest 的 lib/host_lib/target_lib）
    *.dex                # Java 插件 dex（manifest 的 dex）
    icon.png             # 桌面/插件页图标（可选）
    ui/index.html        # 自定义设置页（可选，manifest 的 ui）
    assets/...           # 插件自带静态资源（可选）
  plugin_data/<id>/
    config.json          # 插件级配置（设置页 getConfig/saveConfig）
    app_settings_<包名>.json        # 按应用保存的表单设置
    app_settings_<包名>.enabled     # 按应用启用状态（内容 "1"/"0"）
    device_edit_<设备档案id>.json   # 按设备保存的表单设置
    device_edit_<设备档案id>.enabled
```

- 安装方式：宿主「设置 → 插件 → 本地插件」导入 zip，或从插件市场下载；zip 根目录直接包含 `plugin.json` 和插件文件（不要多套一层目录）。
- 插件 id 一般取目录名（如 `device_proxy`）；启用/设置文件名中的包名、设备档案 id 会做字符清洗（非字母数字 `._-` 转 `_`）。
- `cache_dirs` 声明的目录（相对 `files/`）在卸载/清理插件时会被删除。

## 3. plugin.json 清单

通用字段：

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `name` / `version` | 是 | 显示名与版本号（`x.y.z`） |
| `runtime` | 否 | `["host"]` / `["target"]` / `["host","target"]`；缺省 `target` |
| `lib` / `host_lib` / `target_lib` | 原生 | 插件 `.so` 文件名（相对插件目录）；两岸共用可只写 `lib` |
| `main.lua`（固定文件名） | Lua | Lua 插件入口，无需在 manifest 中声明 |
| `dex` / `dex_class` | Java | DEX 文件名与实现类全名（实现 `com.sanbuff.sdk.plugin.api.ToolPlugin` 或 `WebTunnelPlugin`） |
| `dex_resources` | 否 | 附加给 `DexClassLoader` 的资源 zip 数组（如 `ecj-res.zip`） |
| `activation` | 否 | `on_demand`：无需启用开关，首次调用工具时加载；缺省按 `placements` 启用 |
| `placements` | 非 on_demand | 开启位置：`app_settings`（按应用启用）/ `device_edit`（按虚拟设备启用）/ `llm` |
| `tools` | 否 | 提供给 Agent/宿主的工具列表，见 §4 |
| `provides` | 否 | `{"lua": ["全局名"...], "tools": ["工具名"...]}`（Lua 全局/工具声明） |
| `icon` | 否 | 图标文件名（如 `icon.png`） |
| `ui` | 否 | 自定义设置页路径（如 `ui/index.html`，相对插件目录）；DEX WebTunnel 插件用于 ui 配置对象，见 §7 |
| `activity` | 否 | DEX 插件对应的宿主页面类型，目前支持 `web_tunnel` |
| `docs` | 否 | 插件说明文字（设置页/插件页展示） |
| `cache_dirs` | 否 | 卸载时一并清理的缓存目录（相对 `files/`） |

## 4. 工具声明与 Agent 调用

`tools` 中每一项：

```json
{
  "name": "dex.list",
  "expose": ["llm"],
  "auth": "dev",
  "description": "列出目标 APK 内的类；参数 package 必填。",
  "input_schema": {
    "type": "object",
    "properties": {
      "package": {"type": "string", "description": "目标包名"},
      "filter": {"type": "string"},
      "limit": {"type": "integer", "default": 200}
    },
    "required": ["package"]
  }
}
```

约定：

- `name` 在所有插件间唯一；宿主按名称路由到所属插件。
- `expose`：默认只暴露给 `lua`；要让大模型通过内置 MCP `plugin` 调用，必须显式写 `["llm"]`（或 `["llm","lua"]`）。
- `runtime`（工具级，可选）可覆盖插件级 runtime：`"host"` / `"target"`。
- `auth`：保留字段（`dev` 等），当前宿主默认不做功能鉴权。
- `input_schema` 为 JSON Schema（字符串或对象均可），供 LLM 生成参数。
- 工具返回值统一为 JSON 文本，建议格式：成功 `{"ok":true,"data":...}`，失败 `{"ok":false,"error":{"code":"...","message":"..."}}`。

## 5. 目标进程 Lua 插件

`main.lua` 在目标 App 进程启动时加载；引擎提供安全 Lua 5.4 环境（`base`/`coroutine`/`table`/`string`/`math`，无 `io`/`os`，已移除 `dofile`/`loadfile`）。

### 可用 API

| API | 说明 |
| --- | --- |
| `api.log(msg)` / `log(msg)` | 写日志 |
| `api.now_ms()` | 当前毫秒时间戳 |
| `api.json_encode(v)` / `api.json_decode(s)`（全局同名） | JSON 编解码 |
| `api.on(event, fn)` | 注册事件回调：`init`（初始化）、`bind_applied`（目标进程绑定完成/主线程可用）等 |
| `api.settings.get(placement, key)` | 读取配置：`placement="global"` 读 `plugin_data/<id>/config.json`；`"app_settings"` 读当前应用的表单设置；`"device_edit"` 读当前设备档案的表单设置 |
| `api.context` | 当前上下文：`api.context.pkg`（目标包名）、`api.context.profile`（设备档案 id） |
| `api.service.register(iface, method, opts)` | 拦截系统服务方法回包，`opts.after = function(ctx, ret, info)` 可改写返回值（`ret` 为返回的 binder/对象，返回 nil 表示不改） |
| `ctx:jstatic(cls, method, sig, ...)` / `ctx:jnew(cls, sig, ...)` / `ctx:jcall(obj, cls, method, sig, ...)` | 在回调里调用 Java 静态方法/构造对象/实例方法（签名用 JNI 描述符） |

### 示例：定位改写（location_target）

```lua
local lat, lng, enabled = 0, 0, false

api.service.register("android.location.ILocationManager", "getLastLocation", {
  after = function(ctx, ret, info)
    if not enabled then return nil end
    local loc = ret
    if type(loc) ~= "userdata" then
      loc = ctx:jnew("android.location.Location", "(Ljava/lang/String;)V", "gps")
      if not loc then return nil end
    end
    ctx:jcall(loc, "android.location.Location", "setLatitude", "(D)V", lat)
    ctx:jcall(loc, "android.location.Location", "setLongitude", "(D)V", lng)
    return loc
  end,
})

api.on("init", function(api)
  local prof = tostring(api.context.profile or "")
  if prof ~= "" then
    lat = tonumber(api.settings.get("global", prof .. "_lat")) or 0
    lng = tonumber(api.settings.get("global", prof .. "_lng")) or 0
    enabled = lat ~= 0 or lng ~= 0
  end
end)
```

要点：

- 顶层脚本只做定义与 `api.on` 注册，不要在顶层执行重逻辑。
- `api.on("bind_applied", fn)` 里可通过 `ctx:jstatic("java.lang.System","setProperty",...)` 设置进程级属性（如设备代理插件）。
- 插件在「应用设置」按应用启用后才在该应用的沙盒进程加载；配置写入后通常需重启目标应用生效。
- 完整示例见 `plugins/device_proxy/main.lua`、`plugins/location_target/main.lua`。

## 6. 原生 C 插件

原生插件编译为 arm64 `.so`，不链接引擎库，只包含 `plugins/sdk/vdesk_plugin.h`（使用 Lua API 时再编入 `plugin_lua.c` 并包含 `plugin_lua.h`）。

```c
#include "vdesk_plugin.h"
#include "plugin_lua.h"

static int my_lua_init(void* Lv, const vdesk_lua_api* api, void* ud) {
    vdesk_lua_set_api(api);
    lua_State* L = (lua_State*)Lv;
    lua_newtable(L);
    /* 注册函数/常量到表并 lua_setglobal(L, "my") */
    lua_setglobal(L, "my");
    return 0;
}

static int my_init(const vdesk_plugin_host_api* api) {
    if (!api || !api->lua_init_register) return -1;
    api->lua_init_register(my_lua_init, NULL);
    return 0;
}

static int my_call(const char* tool, const char* args_json, char* out, int cap) {
    snprintf(out, (size_t)cap, "{\"ok\":true,\"data\":\"ok\"}");
    return 0;
}

__attribute__((visibility("default")))
const vdesk_plugin_entry_t vdesk_plugin_entry = {
    VDESK_PLUGIN_ABI_VERSION, "my_plugin", "1.0.0",
    my_init, NULL, NULL, my_call
};
```

`vdesk_plugin_entry` 字段：`abi_version`（= `VDESK_PLUGIN_ABI_VERSION`）、`id`、`version`、`init(api)`、`shutdown()`、`service(iface, ver)`（结构化服务表，可选）、`call(tool, args_json, out, cap)`（工具入口，返回 0 表示已处理）。

`vdesk_plugin_host_api` 主要能力（按 `size`/`VDESK_LUA_API_HAS` 判断旧引擎是否提供）：

- `log(level, tag, msg)`、`lua`（Lua API 表）、`lua_register(name, fn, ud)`、`lua_init_register(fn, ud)`、`lua_hook_pause/resume`
- `event_register(event, fn, ud)`：注册 `init`、`dlopen`、`target`、`drop`、`bind_applied` 等事件（C 回调直达，不经 Lua）
- 路径/环境：`files_dir`、`plugin_dir`、`pkg`、`profile`
- 原语：`hook_add(target, handler)`、`find_symbols(sym, out, max)`、`module_bases(module, out, max)`、`find_symbol_at_base`、`module_ranges`
- Java 互操：`java_vm`、`jni_env`
- HTTP 路由（host 运行时）：`http_register(method, prefix, fn, ud)` / `http_unregister`，注册到宿主统一网关（约定前缀 `/plugin/<id>/...`）；回调签名见头文件 `vdesk_plugin_http_fn`，响应体由插件 `malloc`，宿主发送后释放

编译示例（NDK r26 / arm64，见 `plugins/capstone/Makefile`）：

```sh
CC=$HOME/android-sdk/ndk/26.1.10909125/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang
$CC -shared -fPIC -O2 -Wl,-z,max-page-size=16384 \
  -I../sdk -I. -Iinclude -o libcapstone_plugin.so capstone_plugin.c ../sdk/plugin_lua.c -ldl
```

要点：

- `lua_init_register` 在每个目标 Lua state 创建时调用，回调中先 `vdesk_lua_set_api(api)`；多文件插件只编入一份 `plugin_lua.c`，不要在其它文件定义 `static G`。
- 钩子回调内避免 syscall/日志等重操作。
- manifest 示例：`runtime: ["target"]`、`lib: "libxxx.so"`、`activation: "on_demand"`、`provides.lua` 声明注册的 Lua 全局名。
- 使用 hook/Lua 原语的完整范例见 `plugins/capstone`、`plugins/unicorn`、`plugins/frida`。

## 7. 宿主 Java DEX 插件

进程内 Java 插件以 DEX 形式随插件目录分发，由宿主 `InProcPluginLoader` 使用 `DexClassLoader` 加载到主进程：

```json
{
  "name": "DEX 分析",
  "version": "1.1.0",
  "runtime": ["host"],
  "activation": "on_demand",
  "dex": "DexEngine.dex",
  "dex_class": "com.sanbuff.vdesk.plugin.dex.DexEngine",
  "tools": [
    {"name": "dex.list", "expose": ["llm"], "description": "...", "input_schema": {...}}
  ]
}
```

实现工具接口 `com.sanbuff.sdk.plugin.api.ToolPlugin`：

```java
public final class MyEngine implements ToolPlugin {
    public MyEngine(Context c) { /* 可选：无参构造器也可；宿主优先用 (Context) 构造器 */ }

    @Override
    public JSONObject call(String tool, JSONObject args) throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("data", ...);
        return out;
    }
}
```

加载器会通过反射实例化：优先调用 `(Context)` 构造器，否则调用无参构造器；若实现类有 `setHost(HostApi)` 方法则自动注入宿主能力（`deviceId/deviceSecret/accountToken/sourceBase/launchUi/openRpcTunnel`）。

要点：

- `dex` 文件在 Android 14+ 必须只读，加载器会自动将其设为只读；`dex_resources` 会附加到 `DexClassLoader` 的 classpath。
- 需要 Context 的插件可由加载器通过构造器 `(Context)` 或 `setHost(HostApi)` 注入；`HostApi`（`openRpcTunnel` / `launchUi`）由宿主 `HostApiImpl` 提供。
- 工具会被合并进内置 MCP server `plugin`，LLM 以 `mcp__plugin__<tool>` 调用；同一工具名跨插件不可重复。
- 编译：用 `javac` 针对 `android.jar` 与 SDK `classes.jar` 编译，再用 `d8 --release` 生成单 dex（示例见 `plugins/dex/Makefile`、`plugins/ecj/Makefile`）。

### WebTunnel 插件（WebView 隧道）

需要宿主 WebView 薄壳 + DataChannel 隧道的插件（`dsh`）声明：

```json
{
  "activity": "web_tunnel",
  "ui": {
    "base_url": "https://dsh.local/",
    "assets": "assets/dsh",
    "start": "index.html",
    "entry_path": "/",
    "shim": "./__vdesk_shim.js",
    "theme_css": "./vdesk-theme.css",
    "force_dark": true,
    "bg_color": "#151517",
    "bridge": "VDeskDsh",
    "msg_cb": "__vdeskDshMsg"
  }
}
```

- 实现类需同时实现 `WebTunnelPlugin` 与 `RpcTunnelListener`，在 `start()` 里通过 `HostApi.openRpcTunnel(cfg, listener)` 建立隧道。
- `ui.assets` 是相对插件目录的静态资源路径（`files/plugins/<id>/<ui.assets>/`），页面 JS/CSS/字体等从插件目录读取，随插件 zip 分发，**不再放进宿主 assets**。
- 入口 HTML 由隧道从 `entry_path` 拉取后注入 shim/主题样式；其它同源 GET 优先命中插件静态资源，其次走隧道代理。

## 8. 插件 UI 与配置

- 自定义设置页：manifest `ui: "ui/index.html"`（路径相对插件目录），宿主用 WebView 加载，页面通过 `window.VDeskPlugin` JS Bridge 与宿主交互：

| JS 方法 | 说明 |
| --- | --- |
| `getInfo()` | 返回 `{id,name,version,docs,profile}` |
| `getConfig()` / `saveConfig(json)` | 读写 `plugin_data/<id>/config.json` |
| `getSettings()` / `saveSettings(valuesJson)` | 读写当前设备档案的表单设置（用于声明式表单） |
| `getDevices()` | 返回虚拟设备列表 `{devices:[{id,label,active}],current}` |
| `callTool(cbId, tool, argsJson)` | 调用插件工具，结果通过 `msg_cb(cbId, result)` 回调 |
| `agentChat(cbId, payloadJson)` / `agentCancel` / `agentAttach` / `openAgentAssistant(prompt)` | 在插件页内唤起本地 Agent 聊天 |
| `pickFile(cbId,mime)` / `readDataUrl(path,maxKb)` / `saveDataUrl(cbId,name,dataUrl)` | 文件选择与 Data URL 读写 |
| `toast(msg)` / `close()` | 提示/关闭设置页 |

- 也可在 manifest 中用声明式 `forms`（按 `placement` 的表单 schema，字段类型支持 text / number / switch / select / coordinate），由宿主 `PluginForms` 在应用设置/设备编辑页渲染。
- 配置读取（目标 Lua）：`api.settings.get("global", key)` 读 `plugin_data/<id>/config.json`；`"app_settings"` / `"device_edit"` 分别读当前应用/设备档案的设置文件。
- 启用状态写入 `<placement>_<scope>.enabled`；在「应用设置」中勾选插件并重启目标应用后生效。

## 9. 打包与分发

Lua / C 插件目录示例：

```
device_proxy/
  plugin.json
  main.lua
  icon.png
  ui/index.html
```

打包 zip（根目录直接放文件）：

```sh
# 参考 plugins/device_proxy/package.sh
python3 - <<'PY'
import zipfile
files = [('plugin.json','plugin.json'), ('main.lua','main.lua'),
         ('icon.png','icon.png'), ('ui/index.html','ui/index.html')]
with zipfile.ZipFile('device_proxy.zip','w',zipfile.ZIP_DEFLATED) as z:
    for src, arc in files:
        z.write(src, arc)
PY
```

- 本地安装：设置 → 插件 → 本地插件，导入 zip；插件安装到 `files/plugins/<id>/`。
- 插件市场/云分发：`cloud/plugins.json` 条目字段为 `id / name / desc / version / abi / size / sha256 / points / oss_key / path / format`（`format: "zip"`），zip 上传 OSS 后由服务端下发。
- 插件版本更新后重新打包并更新 `version`、`size`、`sha256`、`oss_key`；宿主 `InProcPluginLoader` 按 id 缓存实例，升级后需重启宿主/目标进程。
- 发布检查：manifest 合法 JSON、`runtime`/`placements` 正确、工具名不重复、`expose` 含 `llm`、架构 arm64、`dex` 只读、静态资源路径在插件目录内。

## 10. 示例插件索引

| 目录 | 形态 | 入口 | 说明 |
| --- | --- | --- | --- |
| `plugins/sdk/example` | 原生 C（target） | `example_plugin.c` | 最小模板：注册 Lua 全局 `example.add` + `call` |
| `plugins/device_proxy` | Lua（target） | `main.lua` | 按设备配置 HTTP 代理，拦截 ConnectivityManager 回包 + 设置进程属性 |
| `plugins/location_target` | Lua（target） | `main.lua` | 拦截 `ILocationManager.getLastLocation` 返回设定经纬度 |
| `plugins/capstone` | 原生 C（target） | `libcapstone_plugin.so` | 注册 Lua 全局 `cs`，反汇编能力 |
| `plugins/unicorn` | 原生 C（target） | `libunicorn_plugin.so` | 注册 Lua 全局 `uc`，模拟执行能力 |
| `plugins/frida` | 原生 C（target） | `libfrida_plugin.so` | 加载/控制 Frida Gadget |
| `plugins/dex` | Java DEX（host） | `DexEngine.dex` | DEX/smali 分析工具（`dex.*`） |
| `plugins/ecj` | Java DEX（host） | `EcjPlugin.dex` | 手机端 ECJ Java 编译（`ecj.compile`） |

## 11. 调试建议

- `adb logcat -s vdesk` 或按插件日志筛选；目标进程日志关键字 `plugin` / `target_plugin`、主进程 `LuaPlugin` / `InProcPlugin`。
- 常见失败：`plugin.json` 非法或缺少字段（查看 `lp_manifest_load` 日志）、`runtime`/`placements` 不匹配、`dex`/`dex_class` 缺失、插件类未实现对应接口、`ui.assets` 路径不存在、目标应用未重启导致旧插件仍在内存。
- 目标进程插件启用状态按「包名 + 设备档案」隔离，排查时确认当前虚拟设备与目标应用一致。

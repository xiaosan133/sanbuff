# SanBuff Plugin Development Guide

English | [简体中文](PLUGIN-DEV.md)

This guide covers SanBuff plugin runtime models, directory layout, the `plugin.json` manifest, the four plugin forms (target-process Lua / target-process C, host-process C, host-process Java DEX), plus UI configuration, packaging and distribution.

References:

- Plugin SDK headers and examples: [plugins/sdk/README.md](../plugins/sdk/README.md), `plugins/sdk/vdesk_plugin.h`, `plugins/sdk/plugin_lua.h`
- Sample plugin sources: `plugins/device_proxy`, `plugins/location_target` (Lua); `plugins/capstone`, `plugins/unicorn`, `plugins/frida` (C); `plugins/dex`, `plugins/ecj` (Java DEX)

## 1. Plugin forms

| Form | Runs in | Entry | Typical use | Examples |
| --- | --- | --- | --- | --- |
| Lua plugin | Target app process (target) | `main.lua` | Intercept system service replies, change properties/proxy, light logic | `device_proxy`, `location_target` |
| Native C plugin | Target app process (target) | `lib*.so` (`vdesk_plugin_entry`) | Embedded library capabilities (disassembly/emulation), hooks/memory | `capstone`, `unicorn`, `frida` |
| Native C plugin | Host main process (host) | `lib*.so` (`vdesk_plugin_entry`) | Host-process capabilities, HTTP route registration, cross-process services | Traffic-capture plugin (distributed separately) |
| Java DEX plugin | Host main process (host) | `*.dex` + `dex_class` | Tool capabilities (DEX analysis, compilation), WebView tunnels | `dex`, `ecj`; `dsh` (distributed separately) |

`runtime` selects the processes where the plugin loads: `["target"]`, `["host"]`, or `["host","target"]` (use `host_lib` / `target_lib` for per-side native implementations).

> `capture` (traffic capture), `dsh` (remote control), and `editor` (AI editing) are currently distributed separately and not included in this repository; their manifest fields follow the same conventions.

## 2. Directory and configuration conventions

Plugins are installed under the app's private directory:

```
files/
  plugins/<id>/
    plugin.json          # plugin manifest (required)
    main.lua             # Lua entry
    lib<id>.so           # native library (manifest lib/host_lib/target_lib)
    *.dex                # Java DEX plugin (manifest dex)
    icon.png             # icon (optional)
    ui/index.html        # custom settings page (optional, manifest ui)
    assets/...           # plugin-bundled static assets (optional)
  plugin_data/<id>/
    config.json          # plugin-level config (settings page getConfig/saveConfig)
    app_settings_<pkg>.json         # per-app form settings
    app_settings_<pkg>.enabled      # per-app enable flag ("1"/"0")
    device_edit_<profileId>.json    # per-device form settings
    device_edit_<profileId>.enabled
```

- Installation: import a zip via Settings → Plugins → Local plugins, or download from the plugin marketplace. The zip root directly contains `plugin.json` and plugin files (no extra top-level directory).
- Plugin id defaults to the directory name (e.g. `device_proxy`); package names and device profile ids in enable/settings filenames are sanitized (characters other than alphanumerics and `._-` become `_`).
- Directories listed in `cache_dirs` (relative to `files/`) are deleted when uninstalling/cleaning the plugin.

## 3. plugin.json manifest

Common fields:

| Field | Required | Description |
| --- | --- | --- |
| `name` / `version` | yes | Display name and version (`x.y.z`) |
| `runtime` | no | `["host"]` / `["target"]` / `["host","target"]`; defaults to `target` |
| `lib` / `host_lib` / `target_lib` | native | Plugin `.so` filename (relative to plugin dir); use `lib` when shared |
| `main.lua` (fixed name) | Lua | Lua entry; no manifest field needed |
| `dex` / `dex_class` | Java | DEX filename and implementing class (implements `com.sanbuff.sdk.plugin.api.ToolPlugin` or `WebTunnelPlugin`) |
| `dex_resources` | no | Extra resource zips for `DexClassLoader` (e.g. `ecj-res.zip`) |
| `activation` | no | `on_demand`: no enable switch, loads on first tool call; otherwise enabled by `placements` |
| `placements` | if not on_demand | Enable locations: `app_settings` (per app) / `device_edit` (per virtual device) / `llm` |
| `tools` | no | Tools exposed to Agent/host, see §4 |
| `provides` | no | `{"lua": ["global"...], "tools": ["tool"...]}` declarations |
| `icon` | no | Icon filename (e.g. `icon.png`) |
| `ui` | no | Custom settings page path (e.g. `ui/index.html`, relative to plugin dir); for DEX WebTunnel plugins, a ui config object, see §7 |
| `activity` | no | Host page type for DEX plugins; `web_tunnel` is supported |
| `docs` | no | Plugin description (shown in settings/plugin pages) |
| `cache_dirs` | no | Cache directories to clean on uninstall (relative to `files/`) |

## 4. Tool declaration and Agent invocation

Each `tools` entry:

```json
{
  "name": "dex.list",
  "expose": ["llm"],
  "auth": "dev",
  "description": "List classes in the target APK; package is required.",
  "input_schema": {
    "type": "object",
    "properties": {
      "package": {"type": "string", "description": "target package name"},
      "filter": {"type": "string"},
      "limit": {"type": "integer", "default": 200}
    },
    "required": ["package"]
  }
}
```

Conventions:

- `name` must be unique across all plugins; the host routes calls by tool name.
- `expose`: defaults to `lua` only; to expose to the LLM via the built-in MCP `plugin`, explicitly set `["llm"]` (or `["llm","lua"]`).
- Tool-level `runtime` (optional) overrides the plugin-level runtime: `"host"` / `"target"`.
- `auth`: reserved field (`dev`, etc.); the current host performs no functional authorization by default.
- `input_schema` is JSON Schema (string or object) used by the LLM to generate arguments.
- Tool results are JSON text; recommended: success `{"ok":true,"data":...}`, failure `{"ok":false,"error":{"code":"...","message":"..."}}`.

## 5. Target-process Lua plugins

`main.lua` is loaded when the target app process starts. The engine provides a safe Lua 5.4 environment (`base`/`coroutine`/`table`/`string`/`math`; no `io`/`os`; `dofile`/`loadfile` removed).

### Available APIs

| API | Description |
| --- | --- |
| `api.log(msg)` / `log(msg)` | Write logs |
| `api.now_ms()` | Current time in milliseconds |
| `api.json_encode(v)` / `api.json_decode(s)` (also global) | JSON encode/decode |
| `api.on(event, fn)` | Register event callbacks: `init`, `bind_applied` (target bound / main thread available), etc. |
| `api.settings.get(placement, key)` | Read config: `"global"` → `plugin_data/<id>/config.json`; `"app_settings"` → current app's form settings; `"device_edit"` → current device profile's form settings |
| `api.context` | Current context: `api.context.pkg` (target package), `api.context.profile` (device profile id) |
| `api.service.register(iface, method, opts)` | Intercept system service replies; `opts.after = function(ctx, ret, info)` can rewrite the return value (`ret` is the returned binder/object; return nil to keep it) |
| `ctx:jstatic(cls, method, sig, ...)` / `ctx:jnew(cls, sig, ...)` / `ctx:jcall(obj, cls, method, sig, ...)` | Call Java static methods / create objects / call instance methods inside callbacks (JNI descriptors) |

### Example: location rewriting (`location_target`)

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

Notes:

- Keep top-level script to definitions and `api.on` registration only; do not run heavy logic at top level.
- In `api.on("bind_applied", fn)` you can set process properties via `ctx:jstatic("java.lang.System","setProperty",...)` (as the device proxy plugin does).
- The plugin loads in the app's sandbox process only when enabled for that app in App Settings; restart the target app after changing settings.
- Full examples: `plugins/device_proxy/main.lua`, `plugins/location_target/main.lua`.

## 6. Native C plugins

Native plugins compile to arm64 `.so` files and do not link against engine libraries — only include `plugins/sdk/vdesk_plugin.h` (and compile `plugin_lua.c` + include `plugin_lua.h` when using Lua APIs).

```c
#include "vdesk_plugin.h"
#include "plugin_lua.h"

static int my_lua_init(void* Lv, const vdesk_lua_api* api, void* ud) {
    vdesk_lua_set_api(api);
    lua_State* L = (lua_State*)Lv;
    lua_newtable(L);
    /* register functions/constants into the table, then lua_setglobal(L, "my") */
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

`vdesk_plugin_entry` fields: `abi_version` (= `VDESK_PLUGIN_ABI_VERSION`), `id`, `version`, `init(api)`, `shutdown()`, `service(iface, ver)` (optional structured service table), `call(tool, args_json, out, cap)` (tool entry; return 0 when handled).

Main `vdesk_plugin_host_api` capabilities (check availability via `size`/`VDESK_LUA_API_HAS`):

- `log(level, tag, msg)`, `lua` (Lua API table), `lua_register(name, fn, ud)`, `lua_init_register(fn, ud)`, `lua_hook_pause/resume`
- `event_register(event, fn, ud)`: register `init`, `dlopen`, `target`, `drop`, `bind_applied` events (direct C callbacks, no Lua)
- Paths/context: `files_dir`, `plugin_dir`, `pkg`, `profile`
- Primitives: `hook_add(target, handler)`, `find_symbols(sym, out, max)`, `module_bases(module, out, max)`, `find_symbol_at_base`, `module_ranges`
- Java interop: `java_vm`, `jni_env`
- HTTP routes (host runtime): `http_register(method, prefix, fn, ud)` / `http_unregister`, registered on the unified gateway (convention prefix `/plugin/<id>/...`); callback signature `vdesk_plugin_http_fn`; response body is `malloc`-allocated by the plugin and freed by the host after sending

Build example (NDK r26 / arm64, see `plugins/capstone/Makefile`):

```sh
CC=$HOME/android-sdk/ndk/26.1.10909125/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang
$CC -shared -fPIC -O2 -Wl,-z,max-page-size=16384 \
  -I../sdk -I. -Iinclude -o libcapstone_plugin.so capstone_plugin.c ../sdk/plugin_lua.c -ldl
```

Notes:

- `lua_init_register` is called for every target Lua state; call `vdesk_lua_set_api(api)` first. Compile `plugin_lua.c` once per multi-file plugin; do not define `static G` in other files.
- Avoid syscalls/logging inside hook callbacks.
- Manifest example: `runtime: ["target"]`, `lib: "libxxx.so"`, `activation: "on_demand"`, `provides.lua` declaring registered Lua globals.
- Full examples using hooks/Lua primitives: `plugins/capstone`, `plugins/unicorn`, `plugins/frida`.

## 7. Host-process Java DEX plugins

In-process Java plugins are distributed as DEX files inside the plugin directory and loaded into the main process by host `InProcPluginLoader` via `DexClassLoader`:

```json
{
  "name": "DEX Analysis",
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

Implement the tool interface `com.sanbuff.sdk.plugin.api.ToolPlugin`:

```java
public final class MyEngine implements ToolPlugin {
    public MyEngine(Context c) { /* optional: a no-arg constructor also works; (Context) is preferred */ }

    @Override
    public JSONObject call(String tool, JSONObject args) throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("data", ...);
        return out;
    }
}
```

The loader instantiates via reflection: prefers the `(Context)` constructor, otherwise the no-arg constructor; if the class defines `setHost(HostApi)` it injects host capabilities (`deviceId/deviceSecret/accountToken/sourceBase/launchUi/openRpcTunnel`).

Notes:

- The `dex` file must be read-only on Android 14+; the loader sets it read-only automatically. `dex_resources` are appended to the `DexClassLoader` classpath.
- Tools are merged into the built-in MCP server `plugin` and called by LLMs as `mcp__plugin__<tool>`; tool names must be unique across plugins.
- Compile: `javac` against `android.jar` and the SDK `classes.jar`, then `d8 --release` to produce a single dex (examples: `plugins/dex/Makefile`, `plugins/ecj/Makefile`).

### WebTunnel plugin (WebView tunnel)

Plugins needing the host WebView shell + DataChannel tunnel (`dsh`) declare:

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

- The implementation class must implement both `WebTunnelPlugin` and `RpcTunnelListener`, and open the tunnel in `start()` via `HostApi.openRpcTunnel(cfg, listener)`.
- `ui.assets` is a static asset path relative to the plugin directory (`files/plugins/<id>/<ui.assets>/`); JS/CSS/fonts are read from the plugin directory and shipped in the plugin zip — they are **not** bundled in host assets anymore.
- The entry HTML is fetched through the tunnel from `entry_path` and injected with the shim/theme; other same-origin GETs hit plugin static assets first, then the tunnel proxy.

## 8. Plugin UI and config

- Custom settings page: manifest `ui: "ui/index.html"` (relative to plugin dir), loaded by the host in a WebView; the page interacts with the host via the `window.VDeskPlugin` JS bridge:

| JS method | Description |
| --- | --- |
| `getInfo()` | Returns `{id,name,version,docs,profile}` |
| `getConfig()` / `saveConfig(json)` | Read/write `plugin_data/<id>/config.json` |
| `getSettings()` / `saveSettings(valuesJson)` | Read/write form settings for the current device profile |
| `getDevices()` | Returns virtual devices `{devices:[{id,label,active}],current}` |
| `callTool(cbId, tool, argsJson)` | Call a plugin tool; result delivered via `msg_cb(cbId, result)` |
| `agentChat(cbId, payloadJson)` / `agentCancel` / `agentAttach` / `openAgentAssistant(prompt)` | Start local Agent chat from the plugin page |
| `pickFile(cbId,mime)` / `readDataUrl(path,maxKb)` / `saveDataUrl(cbId,name,dataUrl)` | File picking and Data URL read/write |
| `toast(msg)` / `close()` | Show a toast / close settings page |

- Manifest can also declare `forms` (placement-specific form schema; field types: text / number / switch / select / coordinate), rendered by host `PluginForms` in App Settings / device edit pages.
- Reading config (target Lua): `api.settings.get("global", key)` reads `plugin_data/<id>/config.json`; `"app_settings"` / `"device_edit"` read the current app/device profile settings files.
- Enable state is stored in `<placement>_<scope>.enabled`; check the plugin in App Settings and restart the target app to apply.

## 9. Packaging and distribution

Lua / C plugin directory example:

```
device_proxy/
  plugin.json
  main.lua
  icon.png
  ui/index.html
```

Package a zip (files at zip root):

```sh
# See plugins/device_proxy/package.sh
python3 - <<'PY'
import zipfile
files = [('plugin.json','plugin.json'), ('main.lua','main.lua'),
         ('icon.png','icon.png'), ('ui/index.html','ui/index.html')]
with zipfile.ZipFile('device_proxy.zip','w',zipfile.ZIP_DEFLATED) as z:
    for src, arc in files:
        z.write(src, arc)
PY
```

- Local install: Settings → Plugins → Local plugins, import the zip; installed to `files/plugins/<id>/`.
- Marketplace/cloud distribution: `cloud/plugins.json` entry fields: `id / name / desc / version / abi / size / sha256 / points / oss_key / path / format` (`format: "zip"`); upload the zip to OSS for server delivery.
- After updating a plugin version, repackage and update `version`, `size`, `sha256`, `oss_key`; the host `InProcPluginLoader` caches instances by id — restart the host/target process after upgrading.
- Release checklist: valid JSON manifest, correct `runtime`/`placements`, unique tool names, `expose` includes `llm`, arm64 architecture, read-only `dex`, static asset paths inside the plugin directory.

## 10. Sample plugin index

| Directory | Form | Entry | Description |
| --- | --- | --- | --- |
| `plugins/sdk/example` | Native C (target) | `example_plugin.c` | Minimal template: registers Lua global `example.add` + `call` |
| `plugins/device_proxy` | Lua (target) | `main.lua` | Per-device HTTP proxy: intercepts ConnectivityManager replies + sets process properties |
| `plugins/location_target` | Lua (target) | `main.lua` | Intercepts `ILocationManager.getLastLocation` to return configured lat/lng |
| `plugins/capstone` | Native C (target) | `libcapstone_plugin.so` | Registers Lua global `cs` for disassembly |
| `plugins/unicorn` | Native C (target) | `libunicorn_plugin.so` | Registers Lua global `uc` for emulation |
| `plugins/frida` | Native C (target) | `libfrida_plugin.so` | Loads/controls Frida Gadget |
| `plugins/dex` | Java DEX (host) | `DexEngine.dex` | DEX/smali analysis tools (`dex.*`) |
| `plugins/ecj` | Java DEX (host) | `EcjPlugin.dex` | On-device ECJ Java compiler (`ecj.compile`) |

## 11. Debugging tips

- Use `adb logcat -s vdesk` or filter plugin logs; target-process keywords: `plugin` / `target_plugin`; host process: `LuaPlugin` / `InProcPlugin`.
- Common failures: invalid/incomplete `plugin.json` (see `lp_manifest_load` logs), `runtime`/`placements` mismatch, missing `dex`/`dex_class`, plugin class not implementing the required interface, missing `ui.assets` path, target app not restarted so the old plugin is still in memory.
- Target plugin enable state is isolated per package + device profile; verify the current virtual device matches the target app.

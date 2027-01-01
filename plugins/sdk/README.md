# vdesk 插件 SDK

插件只需本目录的头文件与 `plugin_lua.c`，不链接引擎库、不依赖 `sanbuff/vdesk` 源码。

## 文件

- `vdesk_plugin.h`：唯一 ABI 头（host/target 共用，字段只追加；用 `size` 判断可用性）。
- `plugin_lua.h` / `plugin_lua.c`：Lua 5.4 C API 兼容层；每个插件把 `plugin_lua.c` 编入一次。
- `example/`：最小 target 插件模板（独立 Makefile 可直接编译）。

## 使用 Lua API

```c
#include "vdesk_plugin.h"
#include "plugin_lua.h"

static int l_foo(lua_State* L) { lua_pushinteger(L, 42); return 1; }

static int my_lua_init(void* Lv, const vdesk_lua_api* api, void* ud) {
    vdesk_lua_set_api(api);          // 多文件插件也共用同一个全局 G
    lua_State* L = (lua_State*)Lv;
    lua_newtable(L);
    lua_pushcfunction(L, l_foo);     // 直接注册 C 函数（无 trampoline）
    lua_setfield(L, -2, "foo");
    lua_setglobal(L, "my");
    return 0;
}

static int my_init(const vdesk_plugin_host_api* api) {
    return api->lua_init_register(my_lua_init, NULL);
}
```

约定：

- `lua_init_register` 每创建一个目标 Lua state 调用一次；在里面立刻 `vdesk_lua_set_api(api)`（或旧式 `G = api;`），登记 manifest `provides.lua` 声明的全局名。
- 多文件插件只编译一份 `plugin_lua.c`，不要在其他 `.c` 里自己定义 `static G`。
- 支持栈/表/userdata/metatable/pcall/error/next/ref/lauxlib 常用接口；完整字段见 `vdesk_plugin.h`，旧引擎没有的字段用 `VDESK_LUA_API_HAS(api, field)` 判断。
- host 侧 `.so` 插件通过 manifest 声明 tools + `call()` 实现（JSON 参数/字符串结果），target 侧可同时注册 Lua 全局。
- 事件回调：`api->event_register("init"/"dlopen"/"target"/"drop", cb, ud)`（C 回调直达，不经 Lua）。
- 钩子/符号原语：`api->hook_add/find_symbols/module_bases/module_ranges`；钩子回调内不要做 syscall/日志。

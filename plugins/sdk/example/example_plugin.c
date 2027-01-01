/* 最小示例插件：注册 Lua 全局 example.add(a,b) 并演示工具入口。 */
#include "vdesk_plugin.h"
#include "plugin_lua.h"

static int l_add(lua_State* L) {
    lua_Integer a = luaL_checkinteger(L, 1);
    lua_Integer b = luaL_checkinteger(L, 2);
    lua_pushinteger(L, a + b);
    return 1;
}

static const luaL_Reg kFuncs[] = {
    {"add", l_add},
    {NULL, NULL}
};

static int example_lua_init(void* Lv, const vdesk_lua_api* api, void* ud) {
    (void)ud;
    vdesk_lua_set_api(api);
    lua_State* L = (lua_State*)Lv;
    luaL_newlib(L, kFuncs);
    lua_setglobal(L, "example");
    return 0;
}

static int example_init(const vdesk_plugin_host_api* api) {
    if (!api || !api->lua_init_register) return -1;
    api->lua_init_register(example_lua_init, NULL);
    return 0;
}

static int example_call(const char* tool, const char* args, char* out, int cap) {
    (void)tool; (void)args;
    snprintf(out, (size_t)cap, "{\"ok\":true,\"data\":\"ok\"}");
    return 0;
}

__attribute__((visibility("default")))
const vdesk_plugin_entry_t vdesk_plugin_entry = {
    VDESK_PLUGIN_ABI_VERSION, "example", "1.0.0",
    example_init, NULL, NULL, example_call
};

/* plugin_lua.c — vdesk 插件 Lua SDK 的公共实现（每个插件编入一次）。 */
#include "plugin_lua.h"

const vdesk_lua_api* vdesk_lua_G;

void vdesk_lua_set_api(const vdesk_lua_api* api) {
    vdesk_lua_G = api;
}

/* 兼容老式 engine 回调协议：(L, api, ud) -> 插件 luaFn */
int vdesk_lua_dispatch(void* L, const vdesk_lua_api* api, void* ud) {
    vdesk_lua_G = api;
    luaFn fn = (luaFn)(uintptr_t)ud;
    return fn ? fn((lua_State*)L) : 0;
}

const char* vdesk_lua_pushfstring(lua_State* L, const char* fmt, ...) {
    char buf[768];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt ? fmt : "", ap);
    va_end(ap);
    if (!G) return "";
    G->push_lstr((void*)L, buf, strlen(buf));
    return G->to_str((void*)L, -1, NULL);
}

const char* vdesk_lua_optlstring(lua_State* L, int idx, const char* def, size_t* len) {
    if (!G) {
        if (len) *len = 0;
        return def;
    }
    if (G->type((void*)L, idx) <= LUA_TNIL) {
        if (len) *len = def ? strlen(def) : 0;
        return def;
    }
    return G->check_lstr((void*)L, idx, len);
}

int vdesk_lua_newmetatable(lua_State* L, const char* tname) {
    if (G->new_metatable_ret) return G->new_metatable_ret((void*)L, tname);
    G->new_metatable((void*)L, tname);
    return 1;
}

int luaL_error(lua_State* L, const char* fmt, ...) {
    char buf[768];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt ? fmt : "", ap);
    va_end(ap);
    if (!G) return 0;
    return G->error_fmt((void*)L, "%s", buf);
}

void vdesk_lua_setfuncs(lua_State* L, const luaL_Reg* l, int nup) {
    if (!G || !l) return;
    if (nup > 0) G->checkstack((void*)L, nup);
    for (; l->name; l++) {
        if (!l->func) {
            G->push_bool((void*)L, 0);
        } else {
            int i;
            for (i = 0; i < nup; i++)
                G->push_value((void*)L, -nup);
            G->push_raw_cclosure((void*)L, (int (*)(void*))(uintptr_t)l->func, nup);
        }
        G->set_field((void*)L, -(nup + 2), l->name);
    }
    if (nup > 0) {
        int top = G->get_top((void*)L);
        G->set_top((void*)L, top - nup);
    }
}

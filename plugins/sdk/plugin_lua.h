/* plugin_lua.h — vdesk 插件 Lua SDK（兼容 Lua 5.4 C API 常用接口）。
 *
 * 插件不链接 Lua、不依赖引擎库：所有 Lua 操作经 vdesk_lua_api 函数表转发。
 * 使用方式：
 *   1) 插件 lua_init 回调里先执行 `vdesk_lua_set_api(api)`（或老式的 `G = api;`）；
 *   2) 用标准 Lua C API 风格写函数（int f(lua_State* L)）并用 lua_pushcfunction 注册；
 *   3) 多文件插件：所有 .c 共用 plugin_lua.c 里的同一个 G（不要定义自己的 static G）。
 */
#ifndef VDESK_PLUGIN_LUA_H
#define VDESK_PLUGIN_LUA_H

#include "vdesk_plugin.h"
#include <stdarg.h>
#include <stdio.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

typedef void lua_State;
typedef long long lua_Integer;
typedef unsigned long long lua_Unsigned;
typedef double lua_Number;
typedef int (*lua_CFunction)(lua_State* L);
typedef int (*luaFn)(lua_State* L);

/* Lua 5.4 常量（与 jni/lua54 一致） */
#define LUA_OK              0
#define LUA_YIELD           1
#define LUA_ERRRUN          2
#define LUA_ERRSYNTAX       3
#define LUA_ERRMEM          4
#define LUA_ERRERR          5
#define LUA_TNONE           (-1)
#define LUA_TNIL            VDESK_LUA_TNIL
#define LUA_TBOOLEAN        VDESK_LUA_TBOOLEAN
#define LUA_TLIGHTUSERDATA  VDESK_LUA_TLIGHTUSERDATA
#define LUA_TNUMBER         VDESK_LUA_TNUMBER
#define LUA_TSTRING         VDESK_LUA_TSTRING
#define LUA_TTABLE          VDESK_LUA_TTABLE
#define LUA_TFUNCTION       VDESK_LUA_TFUNCTION
#define LUA_TUSERDATA       VDESK_LUA_TUSERDATA
#define LUA_TTHREAD         VDESK_LUA_TTHREAD
#define LUA_NUMTYPES        9
#define LUA_MULTRET         (-1)
#define LUA_REGISTRYINDEX   (-1001000)
#define lua_upvalueindex(i) (LUA_REGISTRYINDEX - (i))
#define LUA_MINSTACK        20
#define LUA_IDSIZE          60
#define LUA_VERSION_NUM     504

/* 全局函数表：由 plugin_lua.c 定义（每个插件仅一份） */
extern const vdesk_lua_api* vdesk_lua_G;
#define G vdesk_lua_G
#define VDESK_LUA_API_HAS(A, field) \
    ((A) && (A)->size >= offsetof(vdesk_lua_api, field) + sizeof(((vdesk_lua_api*)0)->field))
void vdesk_lua_set_api(const vdesk_lua_api* api);

/* 插件 ABI 适配：engine 以 (L, api, ud) 回调插件函数 */
int vdesk_lua_dispatch(void* L, const vdesk_lua_api* api, void* ud);

/* ---- 栈/基础 ---- */
#define lua_gettop(L)              (G->get_top((L)))
#define lua_settop(L, i)           (G->set_top((L), (i)))
#define lua_absindex(L, i)         (G->abs_index((L), (i)))
#define lua_pushvalue(L, i)        (G->push_value((L), (i)))
#define lua_rotate(L, i, n)        (G->rotate((L), (i), (n)))
#define lua_copy(L, f, t)          (G->copy((L), (f), (t)))
#define lua_checkstack(L, n)       (G->checkstack((L), (n)))
#define lua_pop(L, n)              (G->set_top((L), -(n) - 1))
#define lua_insert(L, idx)         lua_rotate(L, (idx), 1)
#define lua_remove(L, idx)         lua_rotate(L, (idx), -1)
#define lua_replace(L, idx)        (lua_copy(L, -1, (idx)), lua_pop(L, 1))

/* ---- 类型/取值 ---- */
#define lua_type(L, i)             (G->type((L), (i)))
#define lua_typename(L, t)         (G->typename((L), (t)))
#define lua_isnumber(L, i)         (G->is_number((L), (i)))
#define lua_isstring(L, i)         (G->is_str((L), (i)))
#define lua_iscfunction(L, i)      (G->is_cfunction((L), (i)))
#define lua_isfunction(L, i)       (G->is_function((L), (i)))
#define lua_isinteger(L, i)        (G->is_integer((L), (i)))
#define lua_istable(L, i)          (G->is_table((L), (i)))
#define lua_isboolean(L, i)        (G->is_boolean((L), (i)))
#define lua_isuserdata(L, i)       (G->is_userdata((L), (i)))
#define lua_isnil(L, i)            (lua_type((L), (i)) == LUA_TNIL)
#define lua_isnone(L, i)           (lua_type((L), (i)) == LUA_TNONE)
#define lua_isnoneornil(L, i)      (lua_type((L), (i)) <= LUA_TNIL)
#define lua_tostring(L, i)         (G->to_str((L), (i), NULL))
#define lua_tolstring(L, i, n)     (G->to_str((L), (i), (n)))
#define lua_tonumber(L, i)         (G->to_number((L), (i), NULL))
#define lua_tointeger(L, i)        ((lua_Integer)G->to_int_x((L), (i), NULL))
#define lua_toboolean(L, i)        (G->to_bool((L), (i)))
#define lua_touserdata(L, i)       (G->to_userdata((L), (i)))
#define lua_topointer(L, i)        (G->to_pointer((L), (i)))
#define lua_rawlen(L, i)           (G->rawlen((L), (i)))
#define lua_rawequal(L, a, b)      (G->rawequal((L), (a), (b)))
#define lua_compare(L, a, b, op)   (G->compare((L), (a), (b), (op)))
#define lua_geti(L, i, n)          (G->get_i((L), (i), (lua_Integer)(n)))
#define lua_seti(L, i, n)          (G->set_i((L), (i), (lua_Integer)(n)))

/* ---- 压栈 ---- */
#define lua_pushnil(L)             (G->push_nil((L)))
#define lua_pushboolean(L, b)      (G->push_bool((L), (b)))
#define lua_pushinteger(L, v)      (G->push_int((L), (long long)(v)))
#define lua_pushnumber(L, v)       (G->push_number((L), (double)(v)))
#define lua_pushstring(L, s)       (G->push_str((L), (s)))
#define lua_pushlstring(L, s, n)   (G->push_lstr((L), (s), (n)))
#define lua_pushlightuserdata(L, p) (G->push_lightuserdata((L), (p)))
#define lua_pushthread(L)          (G->push_thread((L)))
const char* vdesk_lua_pushfstring(lua_State* L, const char* fmt, ...);
#define lua_pushfstring(L, ...)    vdesk_lua_pushfstring((lua_State*)(L), __VA_ARGS__)

/* ---- 表/全局 ---- */
#define lua_newtable(L)            (G->new_table((L)))
#define lua_createtable(L, a, b)   (G->create_table((L), (a), (b)))
#define lua_getglobal(L, k)        (G->get_global((L), (k)))
#define lua_setglobal(L, k)        (G->set_global((L), (k)))
#define lua_getfield(L, i, k)      (G->get_field((L), (i), (k)))
#define lua_setfield(L, i, k)      (G->set_field((L), (i), (k)))
#define lua_gettable(L, i)         (G->get_table((L), (i)))
#define lua_settable(L, i)         (G->set_table((L), (i)))
#define lua_rawget(L, i)           (G->raw_get((L), (i)))
#define lua_rawset(L, i)           (G->raw_set((L), (i)))
#define lua_rawgeti(L, i, n)       (G->raw_geti((L), (i), (lua_Integer)(n)))
#define lua_rawseti(L, i, n)       (G->raw_seti((L), (i), (lua_Integer)(n)))
#define lua_rawgetp(L, i, p)       (G->raw_getp((L), (i), (p)))
#define lua_rawsetp(L, i, p)       (G->raw_setp((L), (i), (p)))
#define lua_getmetatable(L, i)     (G->get_metatable_obj((L), (i)))
#define lua_setmetatable(L, i)     (G->set_metatable_ret((L), (i)))
#define lua_getiuservalue(L, i, n) (G->get_iuservalue((L), (i), (n)))
#define lua_setiuservalue(L, i, n) (G->set_iuservalue((L), (i), (n)))
#define lua_next(L, i)             (G->next((L), (i)))
#define lua_concat(L, n)           (G->concat((L), (n)))
#define lua_len(L, i)              (G->len((L), (i)))

/* ---- 函数/调用 ---- */
#define lua_pushcfunction(L, fn)   (G->push_raw_fn((L), (int (*)(void*))(uintptr_t)(fn)))
#define lua_pushcclosure(L, fn, n) (G->push_raw_cclosure((L), (int (*)(void*))(uintptr_t)(fn), (n)))
#define lua_call(L, na, nr)        (G->call((L), (na), (nr)))
#define lua_pcall(L, na, nr, ef)   (G->pcall((L), (na), (nr), (ef)))
#define lua_error(L)               (G->error((L)))
#define lua_status(L)              (G->status((L)))

/* ---- userdata / metatable ---- */
#define lua_newuserdatauv(L, sz, nu) (G->new_userdata((L), (sz)))
#define lua_newuserdata(L, sz)     (G->new_userdata((L), (sz)))

/* ---- registry refs ---- */
#define luaL_ref(L, t)             ((long long)(G->ref((L))))
#define luaL_unref(L, t, r)        (G->unref((L), (long long)(r)))

/* ---- lauxlib 常用 ---- */
#define luaL_checkinteger(L, i)    (G->check_int((L), (i)))
#define luaL_optinteger(L, i, d)   (G->opt_int((L), (i), (long long)(d)))
#define luaL_checknumber(L, i)     (G->check_number((L), (i)))
#define luaL_optnumber(L, i, d)    (G->opt_number((L), (i), (double)(d)))
#define luaL_checklstring(L, i, n) (G->check_lstr((L), (i), (n)))
#define luaL_checkstring(L, i)     (G->check_lstr((L), (i), NULL))
#define luaL_optlstring(L, i, d, n) vdesk_lua_optlstring((lua_State*)(L), (i), (d), (n))
#define luaL_optstring(L, i, d)    vdesk_lua_optlstring((lua_State*)(L), (i), (d), NULL)
#define luaL_checktype(L, i, t)    (G->check_type((L), (i), (t)))
#define luaL_checkany(L, i)        (G->check_any((L), (i)))
#define luaL_newmetatable(L, n)    vdesk_lua_newmetatable((lua_State*)(L), (n))
#define luaL_setmetatable(L, n)    (G->set_metatable_name((L), (n)))
#define luaL_getmetatable(L, n)    (G->get_metatable((L), (n)))
#define luaL_checkudata(L, i, n)   (G->check_udata((L), (i), (n)))
#define luaL_testudata(L, i, n)    (G->test_udata((L), (i), (n)))
#define luaL_where(L, l)           (G->where((L), (l)))
#define luaL_argerror(L, i, m)     (G->argerror((L), (i), (m)))
#define luaL_typeerror(L, i, t)    (G->typeerror((L), (i), (t)))
#define luaL_tolstring(L, i, n)    (G->tolstring((L), (i), (n)))
#define luaL_getmetafield(L, i, e) (G->get_metafield((L), (i), (e)))
#define luaL_callmeta(L, i, e)     (G->call_meta((L), (i), (e)))
#define luaL_len(L, i)             (G->len_lib((L), (i)))
#define luaL_getsubtable(L, i, n)  (G->get_subtable((L), (i), (n)))
#define luaL_gsub(L, s, p, r)      (G->gsub((L), (s), (p), (r)))
#define luaL_requiref(L, n, f, g)  (G->requiref((L), (n), (int (*)(void*))(uintptr_t)(f), (g)))
#define luaL_loadstring(L, s)      (G->loadstring((L), (s)))
#define luaL_loadbufferx(L, b, sz, n, mode) (G->loadbuffer((L), (b), (sz), (n)))
#define luaL_loadbuffer(L, b, sz, n)        (G->loadbuffer((L), (b), (sz), (n)))
#define luaL_loadfilex(L, f, m)             (G->loadfilex((L), (f), (m)))
#define luaL_loadfile(L, f)                 (G->loadfilex((L), (f), NULL))
#define lua_version(L)                      (G->version((L)))
#define lua_arith(L, op)                    (G->arith((L), (op)))
#define lua_stringtonumber(L, s)            (G->stringtonumber((L), (s)))
#define lua_gc(L, what, arg)                (G->gc((L), (what), (int)(arg)))
#define luaL_checkoption(L, i, d, l)        (G->check_option((L), (i), (d), (l)))
#define luaL_traceback(L, L1, m, l)         (G->traceback((L), (L1), (m), (l)))
#define luaL_checkversion(L)                (G->check_version((L), (double)LUA_VERSION_NUM, sizeof(lua_Integer)))
int luaL_error(lua_State* L, const char* fmt, ...);

typedef struct luaL_Reg {
    const char* name;
    luaFn func;
} luaL_Reg;

void vdesk_lua_setfuncs(lua_State* L, const luaL_Reg* l, int nup);
const char* vdesk_lua_optlstring(lua_State* L, int idx, const char* def, size_t* len);
int vdesk_lua_newmetatable(lua_State* L, const char* tname);
#define luaL_setfuncs(L, l, nup) vdesk_lua_setfuncs((lua_State*)(L), (l), (nup))
#define luaL_newlibtable(L, l)   lua_createtable((L), 0, (int)(sizeof(l) / sizeof((l)[0]) - 1))
#define luaL_newlib(L, l)        (luaL_newlibtable(L, l), luaL_setfuncs((L), (l), 0))
#define luaL_argcheck(L, cond, arg, extramsg) ((void)((cond) || luaL_argerror((L), (arg), (extramsg))))
#define luaL_argexpected(L, cond, arg, tname) ((void)((cond) || luaL_typeerror((L), (arg), (tname))))

/* 兼容旧插件源码的辅助函数 */
static inline void push_cfn(lua_State* L, luaFn fn) {
    if (G && G->push_raw_fn) G->push_raw_fn((void*)L, (int (*)(void*))(uintptr_t)fn);
    else if (G && G->push_fn) G->push_fn((void*)L, vdesk_lua_dispatch, (void*)(uintptr_t)fn);
}
static inline void push_fstring(lua_State* L, const char* fmt, ...) {
    char buf[768];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    G->push_str((void*)L, buf);
}

#endif

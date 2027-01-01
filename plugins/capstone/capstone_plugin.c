/* lua_capstone.c — 目标进程 Lua 里的 Capstone 反汇编接口（全局 cs.*）。
 *
 * 插件库不随 APK：首次调用 cs.open 时 dlopen
 * /data/user/0/com.sanbuff.vdesk/files/plugins/capstone/libcapstone.so（设置→插件下载）。
 * 当前插件只编了 ARM/AArch64 两个架构。
 *
 * API：
 *   cs.open("arm64"|"arm"[, "arm"|"thumb"]) -> c | nil, err   （SVIP 开发者门禁）
 *   c:disasm(bytes[, address[, count]]) -> [{address,size,id,mnemonic,op_str,bytes}...]
 *   c:option("detail"|"syntax"[, value]) / c:option(type, value)
 *   c:reg_name(id) / c:insn_name(id) / c:group_name(id)
 *   c:close()
 *   cs.disasm(arch, bytes[, address[, mode[, count]]])  （便捷：开→反汇编→关）
 *   cs.version()
 */
#include "vdesk_plugin.h"
#include "plugin_lua.h"

#include <capstone/capstone.h>

#include <dlfcn.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <stdint.h>

static const vdesk_plugin_host_api* g_host;
static char g_lib_path[512];
#define CS_LIB g_lib_path
#define MAX_DISASM_BYTES (1024 * 1024)


static struct {
    void* h;
    int state;              /* 0=未试 1=可用 -1=失败 */
    char err[320];
    cs_err (*open)(cs_arch, cs_mode, csh*);
    cs_err (*close)(csh*);
    size_t (*disasm)(csh, const uint8_t*, size_t, uint64_t, size_t, cs_insn**);
    void (*free)(cs_insn*, size_t);
    cs_err (*option)(csh, cs_opt_type, size_t);
    cs_err (*errno_fn)(csh);
    const char* (*strerror)(cs_err);
    unsigned int (*version)(int*, int*);
    const char* (*reg_name)(csh, unsigned int);
    const char* (*insn_name)(csh, unsigned int);
    const char* (*group_name)(csh, unsigned int);
} C;

static pthread_mutex_t g_lib_mu = PTHREAD_MUTEX_INITIALIZER;

static int ensure_lib(void) {
    pthread_mutex_lock(&g_lib_mu);
    if (C.state) {
        int v = C.state == 1 ? 0 : -1;
        pthread_mutex_unlock(&g_lib_mu);
        return v;
    }
    C.h = dlopen(CS_LIB, RTLD_NOW | RTLD_LOCAL);
    if (!C.h) {
        const char* e = dlerror();
        snprintf(C.err, sizeof(C.err), "未安装 Capstone 插件（设置→插件）: %s",
                 e ? e : "dlopen failed");
        C.state = -1;
        pthread_mutex_unlock(&g_lib_mu);
        return -1;
    }
#define SYM(field, name) do { \
        *(void**)(&C.field) = dlsym(C.h, name); \
        if (!C.field) { snprintf(C.err, sizeof(C.err), "缺少符号 %s", name); \
                        dlclose(C.h); C.h = NULL; C.state = -1; \
                        pthread_mutex_unlock(&g_lib_mu); return -1; } \
    } while (0)
    SYM(open, "cs_open");
    SYM(close, "cs_close");
    SYM(disasm, "cs_disasm");
    SYM(free, "cs_free");
    SYM(option, "cs_option");
    SYM(errno_fn, "cs_errno");
    SYM(strerror, "cs_strerror");
    SYM(version, "cs_version");
    SYM(reg_name, "cs_reg_name");
    SYM(insn_name, "cs_insn_name");
    SYM(group_name, "cs_group_name");
#undef SYM
    C.state = 1;
    pthread_mutex_unlock(&g_lib_mu);
    return 0;
}

typedef struct {
    csh h;
    int arch;
    int closed;
} cse_t;

static cse_t* check_cs(lua_State* L) {
    return (cse_t*)luaL_checkudata(L, 1, "vd.capstone");
}

static int push_err(lua_State* L, const char* what, cs_err e) {
    lua_pushnil(L);
    lua_pushfstring(L, "%s: %s", what,
                    C.strerror ? C.strerror(e) : "unknown error");
    return 2;
}

static int arch_mode(const char* a, const char* m, cs_arch* arch, cs_mode* mode) {
    if (!strcasecmp(a, "arm64") || !strcasecmp(a, "aarch64")) {
        *arch = CS_ARCH_AARCH64;
        *mode = CS_MODE_ARM;
        return 0;
    }
    if (!strcasecmp(a, "arm")) {
        *arch = CS_ARCH_ARM;
        *mode = (!strcasecmp(m, "thumb") || !strcasecmp(m, "thumb2"))
                ? CS_MODE_THUMB : CS_MODE_ARM;
        return 0;
    }
    return -1;
}

static int l_open(lua_State* L) {
    if (ensure_lib() != 0) {
        lua_pushnil(L);
        lua_pushfstring(L, "ERR %s", C.err);
        return 2;
    }
    const char* a = luaL_checkstring(L, 1);
    const char* m = lua_isstring(L, 2) ? lua_tostring(L, 2) : "";
    cs_arch arch;
    cs_mode mode;
    if (arch_mode(a, m, &arch, &mode) != 0) {
        lua_pushnil(L);
        lua_pushfstring(L, "unsupported arch: %s（当前插件只含 ARM/AArch64）", a);
        return 2;
    }
    csh h = 0;
    cs_err e = C.open(arch, mode, &h);
    if (e != CS_ERR_OK) return push_err(L, "cs_open", e);
    cse_t* c = (cse_t*)lua_newuserdatauv(L, sizeof(cse_t), 0);
    memset(c, 0, sizeof(*c));
    c->h = h;
    c->arch = (int)arch;
    luaL_getmetatable(L, "vd.capstone");
    lua_setmetatable(L, -2);
    return 1;
}

/* 反汇编：把 cs_insn 数组转成 Lua 表；返回条数（0 也表示成功但无指令）。 */
static int disasm_impl(lua_State* L, cse_t* c, const char* code, size_t len,
                       uint64_t address, size_t count) {
    cs_insn* insn = NULL;
    size_t n = C.disasm(c->h, (const uint8_t*)code, len, address, count, &insn);
    if (n == 0) {
        cs_err e = C.errno_fn(c->h);
        if (insn) C.free(insn, 0);
        return push_err(L, "cs_disasm", e);
    }
    lua_createtable(L, (int)n, 0);
    for (size_t i = 0; i < n; i++) {
        cs_insn* p = &insn[i];
        lua_createtable(L, 0, 7);
        lua_pushinteger(L, (lua_Integer)p->address);
        lua_setfield(L, -2, "address");
        lua_pushinteger(L, (lua_Integer)p->size);
        lua_setfield(L, -2, "size");
        lua_pushinteger(L, (lua_Integer)p->id);
        lua_setfield(L, -2, "id");
        lua_pushstring(L, p->mnemonic);
        lua_setfield(L, -2, "mnemonic");
        lua_pushstring(L, p->op_str);
        lua_setfield(L, -2, "op_str");
        lua_pushlstring(L, (const char*)p->bytes, p->size);
        lua_setfield(L, -2, "bytes");
        lua_rawseti(L, -2, (lua_Integer)i + 1);
    }
    C.free(insn, n);
    return 1;
}

static int l_disasm(lua_State* L) {
    cse_t* c = check_cs(L);
    if (c->closed) { lua_pushnil(L); lua_pushstring(L, "handle closed"); return 2; }
    size_t len = 0;
    const char* code = luaL_checklstring(L, 2, &len);
    if (len > MAX_DISASM_BYTES) { lua_pushnil(L); lua_pushstring(L, "buffer too large"); return 2; }
    uint64_t address = (uint64_t)luaL_optinteger(L, 3, 0);
    size_t count = (size_t)luaL_optinteger(L, 4, 0);
    return disasm_impl(L, c, code, len, address, count);
}

static int l_option(lua_State* L) {
    cse_t* c = check_cs(L);
    if (c->closed) { lua_pushnil(L); lua_pushstring(L, "handle closed"); return 2; }
    cs_opt_type type;
    size_t value;
    if (lua_isnumber(L, 2)) {
        type = (cs_opt_type)lua_tointeger(L, 2);
        value = (size_t)luaL_checkinteger(L, 3);
    } else {
        const char* name = luaL_checkstring(L, 2);
        if (!strcasecmp(name, "detail")) {
            type = CS_OPT_DETAIL;
            value = lua_toboolean(L, 3) ? CS_OPT_ON : CS_OPT_OFF;
        } else if (!strcasecmp(name, "syntax")) {
            type = CS_OPT_SYNTAX;
            const char* s = luaL_checkstring(L, 3);
            if (!strcasecmp(s, "intel")) value = CS_OPT_SYNTAX_INTEL;
            else if (!strcasecmp(s, "att")) value = CS_OPT_SYNTAX_ATT;
            else return push_err(L, "option", CS_ERR_OPTION);
        } else {
            lua_pushnil(L);
            lua_pushfstring(L, "unknown option: %s", name);
            return 2;
        }
    }
    cs_err e = C.option(c->h, type, value);
    if (e != CS_ERR_OK) return push_err(L, "option", e);
    lua_pushboolean(L, 1);
    return 1;
}

static int l_reg_name(lua_State* L) {
    cse_t* c = check_cs(L);
    unsigned int id = (unsigned int)luaL_checkinteger(L, 2);
    const char* s = c->closed ? NULL : C.reg_name(c->h, id);
    if (s) lua_pushstring(L, s); else lua_pushnil(L);
    return 1;
}

static int l_insn_name(lua_State* L) {
    cse_t* c = check_cs(L);
    unsigned int id = (unsigned int)luaL_checkinteger(L, 2);
    const char* s = c->closed ? NULL : C.insn_name(c->h, id);
    if (s) lua_pushstring(L, s); else lua_pushnil(L);
    return 1;
}

static int l_group_name(lua_State* L) {
    cse_t* c = check_cs(L);
    unsigned int id = (unsigned int)luaL_checkinteger(L, 2);
    const char* s = c->closed ? NULL : C.group_name(c->h, id);
    if (s) lua_pushstring(L, s); else lua_pushnil(L);
    return 1;
}

static int l_close(lua_State* L) {
    cse_t* c = check_cs(L);
    if (!c->closed) {
        C.close(&c->h);
        c->closed = 1;
    }
    lua_pushboolean(L, 1);
    return 1;
}

static int l_gc(lua_State* L) {
    cse_t* c = check_cs(L);
    if (!c->closed) {
        C.close(&c->h);
        c->closed = 1;
    }
    return 0;
}

static int l_version(lua_State* L) {
    if (ensure_lib() != 0) {
        lua_pushnil(L);
        lua_pushfstring(L, "ERR %s", C.err);
        return 2;
    }
    int major = 0, minor = 0;
    C.version(&major, &minor);
    lua_pushfstring(L, "%d.%d", major, minor);
    return 1;
}

static int l_cs_disasm(lua_State* L) {
    if (ensure_lib() != 0) {
        lua_pushnil(L);
        lua_pushfstring(L, "ERR %s", C.err);
        return 2;
    }
    const char* a = luaL_checkstring(L, 1);
    size_t len = 0;
    const char* code = luaL_checklstring(L, 2, &len);
    if (len > MAX_DISASM_BYTES) { lua_pushnil(L); lua_pushstring(L, "buffer too large"); return 2; }
    uint64_t address = (uint64_t)luaL_optinteger(L, 3, 0);
    const char* mode = lua_isstring(L, 4) ? lua_tostring(L, 4) : "";
    cs_arch arch;
    cs_mode cmode;
    if (arch_mode(a, mode, &arch, &cmode) != 0) {
        lua_pushnil(L);
        lua_pushfstring(L, "unsupported arch: %s（当前插件只含 ARM/AArch64）", a);
        return 2;
    }
    csh h = 0;
    cs_err e = C.open(arch, cmode, &h);
    if (e != CS_ERR_OK) return push_err(L, "cs_open", e);
    cse_t tmp;
    memset(&tmp, 0, sizeof(tmp));
    tmp.h = h;
    tmp.arch = (int)arch;
    int rc = disasm_impl(L, &tmp, code, len, address,
                         (size_t)luaL_optinteger(L, 5, 0));
    C.close(&h);
    return rc;
}

static const luaL_Reg CS_METHODS[] = {
    { "disasm", l_disasm },
    { "option", l_option },
    { "reg_name", l_reg_name },
    { "insn_name", l_insn_name },
    { "group_name", l_group_name },
    { "close", l_close },
    { NULL, NULL }
};

static const luaL_Reg CS_FUNCS[] = {
    { "open", l_open },
    { "disasm", l_cs_disasm },
    { "version", l_version },
    { NULL, NULL }
};

static int cs_lua_init(void* Lv, const vdesk_lua_api* A, void* ud) {
    (void)ud;
    lua_State* L = (lua_State*)Lv;
    G = A;
    luaL_newmetatable(L, "vd.capstone");
    lua_pushcfunction(L, l_gc);
    lua_setfield(L, -2, "__gc");
    lua_newtable(L);
    luaL_setfuncs(L, CS_METHODS, 0);
    lua_setfield(L, -2, "__index");
    lua_pop(L, 1);

    lua_newtable(L);
    luaL_setfuncs(L, CS_FUNCS, 0);
    lua_pushinteger(L, CS_OPT_DETAIL); lua_setfield(L, -2, "OPT_DETAIL");
    lua_pushinteger(L, CS_OPT_SYNTAX); lua_setfield(L, -2, "OPT_SYNTAX");
    lua_pushinteger(L, CS_OPT_ON);     lua_setfield(L, -2, "OPT_ON");
    lua_pushinteger(L, CS_OPT_OFF);    lua_setfield(L, -2, "OPT_OFF");
    lua_pushinteger(L, CS_OPT_SYNTAX_INTEL); lua_setfield(L, -2, "SYNTAX_INTEL");
    lua_pushinteger(L, CS_OPT_SYNTAX_ATT);   lua_setfield(L, -2, "SYNTAX_ATT");
    lua_setglobal(L, "cs");
    return 0;
}

static void plog(int level, const char* fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    if (g_host && g_host->log) g_host->log(level, "CapstonePlugin", buf);
}

static int plugin_init(const vdesk_plugin_host_api* api) {
    if (!api || api->size < sizeof(vdesk_plugin_host_api) || !api->plugin_dir
            || !api->plugin_dir[0] || !api->lua || !api->lua_init_register) return -1;
    g_host = api;
    snprintf(g_lib_path, sizeof g_lib_path, "%s/libcapstone.so", api->plugin_dir);
    api->lua_init_register(cs_lua_init, NULL);
    plog(2, "capstone plugin init (lib=%s)", g_lib_path);
    return 0;
}

static void plugin_shutdown(void) {
    if (C.h) { dlclose(C.h); C.h = NULL; }
    C.state = 0;
}

static int plugin_call(const char* tool, const char* args_json, char* out, int out_cap) {
    (void)tool; (void)args_json;
    if (out && out_cap > 0) snprintf(out, (size_t)out_cap, "ERR capstone plugin has no tools");
    return -1;
}

__attribute__((visibility("default")))
const vdesk_plugin_entry_t vdesk_plugin_entry = {
    VDESK_PLUGIN_ABI_VERSION, "capstone", "1.2.0",
    plugin_init, plugin_shutdown, NULL, plugin_call
};

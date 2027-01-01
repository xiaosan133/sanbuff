/* lua_unicorn.c — 目标进程 Lua 里的 Unicorn 接口（全局 uc.*）。
 *
 * 插件库不随 APK：首次调用 uc.open 时 dlopen
 * /data/user/0/com.sanbuff.vdesk/files/plugins/unicorn/libunicorn.so（设置→插件下载）。
 *
 * API（arm64 为主，兼容 arm/x86）：
 *   uc.open("arm64"[, "arm"]) -> u | nil, err
 *   u:mem_map(addr, size[, "rwx"|perms]) / mem_unmap / mem_protect
 *   u:mem_write(addr, data) / mem_read(addr, size)
 *   u:reg_read("x0"|"sp"|"pc"|"lr"...) / reg_write(name, v)
 *   u:emu_start(begin[, until[, timeout_us[, count]]])
 *   u:emu_stop()
 *   u:hook("code"|"block"|"mem"|"intr", fn[, begin, end]) -> id
 *   u:unhook(id) / u:close()
 *
 * 安全约束：hook 回调里绝不 luaL_error（避免 longjmp 穿过 Unicorn 的 C 栈）；
 * 出错只记录 + uc_emu_stop，回到 emu_start 返回后由 Lua 侧抛错。回调期间暂停
 * agent 的 5s Lua 计数钩子，改用内部 deadline 检查。
 */
#include "vdesk_plugin.h"
#include "plugin_lua.h"

#include <unicorn/unicorn.h>

#include <dlfcn.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <stdint.h>
#include <time.h>


static const vdesk_plugin_host_api* g_host;
static char g_lib_path[512];
#define UC_LIB g_lib_path
#define MAX_HOOKS 32
#define MAX_MEM_READ (16 * 1024 * 1024)

static void lua_hook_pause(lua_State* L) {
    if (g_host && g_host->lua_hook_pause) g_host->lua_hook_pause((void*)L);
}
static void lua_hook_resume(lua_State* L) {
    if (g_host && g_host->lua_hook_resume) g_host->lua_hook_resume((void*)L);
}
static long long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000L;
}

/* ---- 插件库（dlopen + dlsym） ---- */
static struct {
    void* h;
    int state;              /* 0=未试 1=可用 -1=失败 */
    char err[320];
    uc_err (*open)(uc_arch, uc_mode, uc_engine**);
    uc_err (*close)(uc_engine*);
    const char* (*strerror)(uc_err);
    unsigned int (*version)(void);
    uc_err (*mem_map)(uc_engine*, uint64_t, size_t, uint32_t);
    uc_err (*mem_unmap)(uc_engine*, uint64_t, size_t);
    uc_err (*mem_protect)(uc_engine*, uint64_t, size_t, uint32_t);
    uc_err (*mem_write)(uc_engine*, uint64_t, const void*, size_t);
    uc_err (*mem_read)(uc_engine*, uint64_t, void*, size_t);
    uc_err (*reg_read)(uc_engine*, int, void*);
    uc_err (*reg_write)(uc_engine*, int, const void*);
    uc_err (*emu_start)(uc_engine*, uint64_t, uint64_t, uint64_t, size_t);
    uc_err (*emu_stop)(uc_engine*);
    uc_err (*hook_add)(uc_engine*, uc_hook*, int, void*, void*,
                       uint64_t, uint64_t, ...);
    uc_err (*hook_del)(uc_engine*, uc_hook);
} U;

static pthread_mutex_t g_lib_mu = PTHREAD_MUTEX_INITIALIZER;

static int ensure_lib(void) {
    pthread_mutex_lock(&g_lib_mu);
    if (U.state) {
        int v = U.state == 1 ? 0 : -1;
        pthread_mutex_unlock(&g_lib_mu);
        return v;
    }
    U.h = dlopen(UC_LIB, RTLD_NOW | RTLD_LOCAL);
    if (!U.h) {
        const char* e = dlerror();
        snprintf(U.err, sizeof(U.err), "未安装 Unicorn 插件（设置→插件）: %s",
                 e ? e : "dlopen failed");
        U.state = -1;
        pthread_mutex_unlock(&g_lib_mu);
        return -1;
    }
#define SYM(field, name) do { \
        *(void**)(&U.field) = dlsym(U.h, name); \
        if (!U.field) { snprintf(U.err, sizeof(U.err), "缺少符号 %s", name); \
                        dlclose(U.h); U.h = NULL; U.state = -1; \
                        pthread_mutex_unlock(&g_lib_mu); return -1; } \
    } while (0)
    SYM(open, "uc_open");
    SYM(close, "uc_close");
    SYM(strerror, "uc_strerror");
    SYM(version, "uc_version");
    SYM(mem_map, "uc_mem_map");
    SYM(mem_unmap, "uc_mem_unmap");
    SYM(mem_protect, "uc_mem_protect");
    SYM(mem_write, "uc_mem_write");
    SYM(mem_read, "uc_mem_read");
    SYM(reg_read, "uc_reg_read");
    SYM(reg_write, "uc_reg_write");
    SYM(emu_start, "uc_emu_start");
    SYM(emu_stop, "uc_emu_stop");
    SYM(hook_add, "uc_hook_add");
    SYM(hook_del, "uc_hook_del");
#undef SYM
    U.state = 1;
    pthread_mutex_unlock(&g_lib_mu);
    return 0;
}

/* ---- 引擎 userdata ---- */
typedef struct uce uce_t;
typedef struct hookent {
    uce_t* u;
    int ref;
    int kind;
    uc_hook h;
    int used;
} hookent_t;

struct uce {
    uc_engine* uc;
    int arch;
    int mode;
    lua_State* L;
    int running;
    int closed;
    long long deadline_ms;
    char err[320];
    hookent_t hooks[MAX_HOOKS];
};

enum { HK_CODE = 1, HK_BLOCK, HK_MEM, HK_INTR };

static uce_t* check_uc(lua_State* L) {
    return (uce_t*)luaL_checkudata(L, 1, "vd.unicorn");
}

static int push_err(lua_State* L, const char* what, uc_err e) {
    lua_pushnil(L);
    lua_pushfstring(L, "%s: %s", what,
                    U.strerror ? U.strerror(e) : "unknown error");
    return 2;
}

static int reg_id(const uce_t* u, const char* name) {
    if (!name) return -1;
    if (u->arch == UC_ARCH_ARM64) {
        if (!strcasecmp(name, "sp")) return UC_ARM64_REG_SP;
        if (!strcasecmp(name, "pc")) return UC_ARM64_REG_PC;
        if (!strcasecmp(name, "lr")) return UC_ARM64_REG_LR;
        if (!strcasecmp(name, "fp")) return UC_ARM64_REG_FP;
        if ((name[0] == 'x' || name[0] == 'X') && name[1]) {
            char* end = NULL;
            long n = strtol(name + 1, &end, 10);
            if (end && *end == 0) {
                if (n >= 0 && n <= 28) return UC_ARM64_REG_X0 + (int)n;
                if (n == 29) return UC_ARM64_REG_X29;
                if (n == 30) return UC_ARM64_REG_X30;
            }
        }
        return -1;
    }
    if (u->arch == UC_ARCH_ARM) {
        if (!strcasecmp(name, "sp")) return UC_ARM_REG_SP;
        if (!strcasecmp(name, "lr")) return UC_ARM_REG_LR;
        if (!strcasecmp(name, "pc")) return UC_ARM_REG_PC;
        if (!strcasecmp(name, "cpsr")) return UC_ARM_REG_CPSR;
        if ((name[0] == 'r' || name[0] == 'R') && name[1]) {
            char* end = NULL;
            long n = strtol(name + 1, &end, 10);
            if (end && *end == 0 && n >= 0 && n <= 12) {
                return UC_ARM_REG_R0 + (int)n;
            }
        }
        return -1;
    }
    if (u->arch == UC_ARCH_X86) {
        int is64 = (u->mode & UC_MODE_64) != 0;
        if (is64) {
            if (!strcasecmp(name, "rax")) return UC_X86_REG_RAX;
            if (!strcasecmp(name, "rbx")) return UC_X86_REG_RBX;
            if (!strcasecmp(name, "rcx")) return UC_X86_REG_RCX;
            if (!strcasecmp(name, "rdx")) return UC_X86_REG_RDX;
            if (!strcasecmp(name, "rsi")) return UC_X86_REG_RSI;
            if (!strcasecmp(name, "rdi")) return UC_X86_REG_RDI;
            if (!strcasecmp(name, "rbp")) return UC_X86_REG_RBP;
            if (!strcasecmp(name, "rsp")) return UC_X86_REG_RSP;
            if (!strcasecmp(name, "rip")) return UC_X86_REG_RIP;
            if (!strcasecmp(name, "rflags")) return UC_X86_REG_RFLAGS;
            if (name[0] == 'r' && name[1] >= '8' && name[1] <= '9') {
                int n = atoi(name + 1);
                if (n >= 8 && n <= 15) return UC_X86_REG_R8 + (n - 8);
            }
        } else {
            if (!strcasecmp(name, "eax")) return UC_X86_REG_EAX;
            if (!strcasecmp(name, "ebx")) return UC_X86_REG_EBX;
            if (!strcasecmp(name, "ecx")) return UC_X86_REG_ECX;
            if (!strcasecmp(name, "edx")) return UC_X86_REG_EDX;
            if (!strcasecmp(name, "esi")) return UC_X86_REG_ESI;
            if (!strcasecmp(name, "edi")) return UC_X86_REG_EDI;
            if (!strcasecmp(name, "ebp")) return UC_X86_REG_EBP;
            if (!strcasecmp(name, "esp")) return UC_X86_REG_ESP;
            if (!strcasecmp(name, "eip")) return UC_X86_REG_EIP;
            if (!strcasecmp(name, "eflags")) return UC_X86_REG_EFLAGS;
        }
        return -1;
    }
    return -1;
}

static int perms_of(lua_State* L, int idx) {
    if (lua_isnumber(L, idx)) return (int)lua_tointeger(L, idx);
    if (!lua_isstring(L, idx)) return UC_PROT_ALL;
    const char* s = lua_tostring(L, idx);
    int p = 0;
    for (; *s; s++) {
        if (*s == 'r') p |= UC_PROT_READ;
        else if (*s == 'w') p |= UC_PROT_WRITE;
        else if (*s == 'x') p |= UC_PROT_EXEC;
    }
    return p ? p : UC_PROT_ALL;
}

/* ---- 内存/寄存器 ---- */
static int l_mem_map(lua_State* L) {
    uce_t* u = check_uc(L);
    if (u->closed) { lua_pushnil(L); lua_pushstring(L, "engine closed"); return 2; }
    uint64_t addr = (uint64_t)luaL_checkinteger(L, 2);
    size_t size = (size_t)luaL_checkinteger(L, 3);
    int perms = perms_of(L, 4);
    uc_err e = U.mem_map(u->uc, addr, size, (uint32_t)perms);
    if (e != UC_ERR_OK) return push_err(L, "mem_map", e);
    lua_pushboolean(L, 1);
    return 1;
}

static int l_mem_unmap(lua_State* L) {
    uce_t* u = check_uc(L);
    uint64_t addr = (uint64_t)luaL_checkinteger(L, 2);
    size_t size = (size_t)luaL_checkinteger(L, 3);
    uc_err e = U.mem_unmap(u->uc, addr, size);
    if (e != UC_ERR_OK) return push_err(L, "mem_unmap", e);
    lua_pushboolean(L, 1);
    return 1;
}

static int l_mem_protect(lua_State* L) {
    uce_t* u = check_uc(L);
    uint64_t addr = (uint64_t)luaL_checkinteger(L, 2);
    size_t size = (size_t)luaL_checkinteger(L, 3);
    int perms = perms_of(L, 4);
    uc_err e = U.mem_protect(u->uc, addr, size, (uint32_t)perms);
    if (e != UC_ERR_OK) return push_err(L, "mem_protect", e);
    lua_pushboolean(L, 1);
    return 1;
}

static int l_mem_write(lua_State* L) {
    uce_t* u = check_uc(L);
    uint64_t addr = (uint64_t)luaL_checkinteger(L, 2);
    size_t n = 0;
    const char* data = luaL_checklstring(L, 3, &n);
    uc_err e = U.mem_write(u->uc, addr, data, n);
    if (e != UC_ERR_OK) return push_err(L, "mem_write", e);
    lua_pushboolean(L, 1);
    return 1;
}

static int l_mem_read(lua_State* L) {
    uce_t* u = check_uc(L);
    uint64_t addr = (uint64_t)luaL_checkinteger(L, 2);
    size_t n = (size_t)luaL_checkinteger(L, 3);
    if (n > MAX_MEM_READ) { lua_pushnil(L); lua_pushstring(L, "size too large"); return 2; }
    char* buf = (char*)malloc(n ? n : 1);
    if (!buf) { lua_pushnil(L); lua_pushstring(L, "oom"); return 2; }
    uc_err e = U.mem_read(u->uc, addr, buf, n);
    if (e != UC_ERR_OK) { free(buf); return push_err(L, "mem_read", e); }
    lua_pushlstring(L, buf, n);
    free(buf);
    return 1;
}

static int l_reg_read(lua_State* L) {
    uce_t* u = check_uc(L);
    const char* name = luaL_checkstring(L, 2);
    int id = reg_id(u, name);
    if (id < 0) { lua_pushnil(L); lua_pushfstring(L, "unknown register: %s", name); return 2; }
    uint64_t v = 0;
    uc_err e = U.reg_read(u->uc, id, &v);
    if (e != UC_ERR_OK) return push_err(L, "reg_read", e);
    lua_pushinteger(L, (lua_Integer)v);
    return 1;
}

static int l_reg_write(lua_State* L) {
    uce_t* u = check_uc(L);
    const char* name = luaL_checkstring(L, 2);
    int id = reg_id(u, name);
    if (id < 0) { lua_pushnil(L); lua_pushfstring(L, "unknown register: %s", name); return 2; }
    uint64_t v = (uint64_t)luaL_checkinteger(L, 3);
    uc_err e = U.reg_write(u->uc, id, &v);
    if (e != UC_ERR_OK) return push_err(L, "reg_write", e);
    lua_pushboolean(L, 1);
    return 1;
}

/* ---- hooks ---- */
static int call_code(hookent_t* hk, uint64_t address, uint32_t size) {
    lua_State* L = hk->u->L;
    lua_rawgeti(L, LUA_REGISTRYINDEX, hk->ref);
    lua_pushinteger(L, (lua_Integer)address);
    lua_pushinteger(L, (lua_Integer)size);
    if (lua_pcall(L, 2, 1, 0) != LUA_OK) goto fail;
    int stop = lua_toboolean(L, -1);
    lua_pop(L, 1);
    return stop;
fail:
    snprintf(hk->u->err, sizeof(hk->u->err), "%s",
             lua_tostring(L, -1) ? lua_tostring(L, -1) : "lua hook error");
    lua_pop(L, 1);
    U.emu_stop(hk->u->uc);
    return 1;
}

static void cb_code(uc_engine* uc, uint64_t address, uint32_t size, void* user) {
    (void)uc;
    hookent_t* hk = (hookent_t*)user;
    uce_t* u = hk->u;
    if (u->running && now_ms() > u->deadline_ms) {
        snprintf(u->err, sizeof(u->err), "emulation timeout");
        U.emu_stop(u->uc);
        return;
    }
    call_code(hk, address, size);
}

static void cb_mem(uc_engine* uc, uc_mem_type type, uint64_t address,
                   int size, int64_t value, void* user) {
    (void)uc;
    hookent_t* hk = (hookent_t*)user;
    uce_t* u = hk->u;
    lua_State* L = u->L;
    if (u->running && now_ms() > u->deadline_ms) {
        snprintf(u->err, sizeof(u->err), "emulation timeout");
        U.emu_stop(u->uc);
        return;
    }
    lua_rawgeti(L, LUA_REGISTRYINDEX, hk->ref);
    lua_pushinteger(L, (lua_Integer)type);
    lua_pushinteger(L, (lua_Integer)address);
    lua_pushinteger(L, (lua_Integer)size);
    lua_pushinteger(L, (lua_Integer)value);
    if (lua_pcall(L, 4, 1, 0) != LUA_OK) {
        snprintf(u->err, sizeof(u->err), "%s",
                 lua_tostring(L, -1) ? lua_tostring(L, -1) : "lua hook error");
        lua_pop(L, 1);
        U.emu_stop(u->uc);
        return;
    }
    int stop = lua_toboolean(L, -1);
    lua_pop(L, 1);
    if (stop) U.emu_stop(u->uc);
}

static void cb_intr(uc_engine* uc, uint32_t intno, void* user) {
    (void)uc;
    hookent_t* hk = (hookent_t*)user;
    uce_t* u = hk->u;
    lua_State* L = u->L;
    if (u->running && now_ms() > u->deadline_ms) {
        snprintf(u->err, sizeof(u->err), "emulation timeout");
        U.emu_stop(u->uc);
        return;
    }
    lua_rawgeti(L, LUA_REGISTRYINDEX, hk->ref);
    lua_pushinteger(L, (lua_Integer)intno);
    if (lua_pcall(L, 1, 1, 0) != LUA_OK) {
        snprintf(u->err, sizeof(u->err), "%s",
                 lua_tostring(L, -1) ? lua_tostring(L, -1) : "lua hook error");
        lua_pop(L, 1);
        U.emu_stop(u->uc);
        return;
    }
    int stop = lua_toboolean(L, -1);
    lua_pop(L, 1);
    if (stop) U.emu_stop(u->uc);
}

static hookent_t* alloc_hook(uce_t* u) {
    for (int i = 0; i < MAX_HOOKS; i++) {
        if (!u->hooks[i].used) {
            memset(&u->hooks[i], 0, sizeof(u->hooks[i]));
            u->hooks[i].u = u;
            u->hooks[i].used = 1;
            return &u->hooks[i];
        }
    }
    return NULL;
}

static int hook_slot_id(uce_t* u, hookent_t* hk) {
    return (int)(hk - &u->hooks[0]) + 1;
}

static int l_hook(lua_State* L) {
    uce_t* u = check_uc(L);
    if (u->closed) { lua_pushnil(L); lua_pushstring(L, "engine closed"); return 2; }
    const char* kind = luaL_checkstring(L, 2);
    luaL_checktype(L, 3, LUA_TFUNCTION);
    uint64_t begin = (uint64_t)luaL_optinteger(L, 4, 1);
    uint64_t end = (uint64_t)luaL_optinteger(L, 5, 0);
    int type = 0, hk_kind = 0;
    void* cb = NULL;
    if (!strcasecmp(kind, "code")) {
        type = UC_HOOK_CODE; hk_kind = HK_CODE; cb = (void*)cb_code;
    } else if (!strcasecmp(kind, "block")) {
        type = UC_HOOK_BLOCK; hk_kind = HK_BLOCK; cb = (void*)cb_code;
    } else if (!strcasecmp(kind, "mem")) {
        type = UC_HOOK_MEM_READ | UC_HOOK_MEM_WRITE | UC_HOOK_MEM_FETCH;
        hk_kind = HK_MEM; cb = (void*)cb_mem;
    } else if (!strcasecmp(kind, "intr")) {
        type = UC_HOOK_INTR; hk_kind = HK_INTR; cb = (void*)cb_intr;
    } else {
        lua_pushnil(L);
        lua_pushfstring(L, "unknown hook kind: %s", kind);
        return 2;
    }
    hookent_t* hk = alloc_hook(u);
    if (!hk) { lua_pushnil(L); lua_pushstring(L, "too many hooks"); return 2; }
    hk->kind = hk_kind;
    hk->ref = luaL_ref(L, LUA_REGISTRYINDEX);   /* pops function */
    uc_err e = U.hook_add(u->uc, &hk->h, type, cb, hk, begin, end);
    if (e != UC_ERR_OK) {
        luaL_unref(L, LUA_REGISTRYINDEX, hk->ref);
        memset(hk, 0, sizeof(*hk));
        return push_err(L, "hook_add", e);
    }
    lua_pushinteger(L, hook_slot_id(u, hk));
    return 1;
}

static int l_unhook(lua_State* L) {
    uce_t* u = check_uc(L);
    int id = (int)luaL_checkinteger(L, 2);
    if (id < 1 || id > MAX_HOOKS) { lua_pushboolean(L, 0); return 1; }
    hookent_t* hk = &u->hooks[id - 1];
    if (!hk->used) { lua_pushboolean(L, 0); return 1; }
    if (!u->closed) U.hook_del(u->uc, hk->h);
    luaL_unref(L, LUA_REGISTRYINDEX, hk->ref);
    memset(hk, 0, sizeof(*hk));
    lua_pushboolean(L, 1);
    return 1;
}

/* ---- 模拟 ---- */
static int l_start(lua_State* L) {
    uce_t* u = check_uc(L);
    if (u->closed) { lua_pushnil(L); lua_pushstring(L, "engine closed"); return 2; }
    if (u->running) { lua_pushnil(L); lua_pushstring(L, "already running"); return 2; }
    uint64_t begin = (uint64_t)luaL_checkinteger(L, 2);
    uint64_t until = (uint64_t)luaL_optinteger(L, 3, 0);
    uint64_t timeout = (uint64_t)luaL_optinteger(L, 4, 0);
    size_t count = (size_t)luaL_optinteger(L, 5, 0);
    /* 默认 2s：目标执行器的命令回包等待只有 3s，跑太久会丢回包。 */
    if (timeout == 0) timeout = 2000000;
    u->deadline_ms = now_ms() + (long long)(timeout / 1000);
    u->err[0] = 0;
    u->running = 1;
    lua_hook_pause(L);
    uc_err e = U.emu_start(u->uc, begin, until, timeout, count);
    lua_hook_resume(L);
    u->running = 0;
    if (u->err[0]) {
        lua_pushnil(L);
        lua_pushstring(L, u->err);
        return 2;
    }
    if (e != UC_ERR_OK) return push_err(L, "emu_start", e);
    lua_pushboolean(L, 1);
    return 1;
}

static int l_stop(lua_State* L) {
    uce_t* u = check_uc(L);
    if (u->closed) { lua_pushnil(L); lua_pushstring(L, "engine closed"); return 2; }
    uc_err e = U.emu_stop(u->uc);
    if (e != UC_ERR_OK) return push_err(L, "emu_stop", e);
    lua_pushboolean(L, 1);
    return 1;
}

static void engine_close(lua_State* L, uce_t* u) {
    if (u->closed) return;
    for (int i = 0; i < MAX_HOOKS; i++) {
        if (!u->hooks[i].used) continue;
        U.hook_del(u->uc, u->hooks[i].h);
        luaL_unref(L, LUA_REGISTRYINDEX, u->hooks[i].ref);
        memset(&u->hooks[i], 0, sizeof(u->hooks[i]));
    }
    U.close(u->uc);
    u->uc = NULL;
    u->closed = 1;
}

static int l_close(lua_State* L) {
    uce_t* u = check_uc(L);
    engine_close(L, u);
    lua_pushboolean(L, 1);
    return 1;
}

static int l_gc(lua_State* L) {
    uce_t* u = check_uc(L);
    if (u->uc) engine_close(L, u);
    return 0;
}

/* SVIP 开发者双门控：整组 Unicorn 能力都从 uc.open 进入，只拦这里即可。 */
static int l_uc_open(lua_State* L) {
    if (ensure_lib() != 0) {
        lua_pushnil(L);
        lua_pushfstring(L, "ERR %s", U.err);
        return 2;
    }
    const char* a = luaL_checkstring(L, 1);
    const char* m = lua_isstring(L, 2) ? lua_tostring(L, 2) : "";
    int arch = 0, mode = 0;
    if (!strcasecmp(a, "arm64") || !strcasecmp(a, "aarch64")) {
        arch = UC_ARCH_ARM64; mode = UC_MODE_ARM;
    } else if (!strcasecmp(a, "arm")) {
        arch = UC_ARCH_ARM;
        mode = (!strcasecmp(m, "thumb") || !strcasecmp(m, "thumb2"))
               ? UC_MODE_THUMB : UC_MODE_ARM;
    } else if (!strcasecmp(a, "x86") || !strcasecmp(a, "i386")) {
        arch = UC_ARCH_X86; mode = UC_MODE_32;
    } else if (!strcasecmp(a, "x86_64") || !strcasecmp(a, "x64")) {
        arch = UC_ARCH_X86; mode = UC_MODE_64;
    } else {
        lua_pushnil(L);
        lua_pushfstring(L, "unsupported arch: %s", a);
        return 2;
    }
    uc_engine* uc = NULL;
    uc_err e = U.open(arch, mode, &uc);
    if (e != UC_ERR_OK) return push_err(L, "uc_open", e);
    uce_t* u = (uce_t*)lua_newuserdatauv(L, sizeof(uce_t), 0);
    memset(u, 0, sizeof(*u));
    u->uc = uc;
    u->arch = arch;
    u->mode = mode;
    u->L = L;
    luaL_getmetatable(L, "vd.unicorn");
    lua_setmetatable(L, -2);
    return 1;
}

static int l_uc_version(lua_State* L) {
    if (ensure_lib() != 0) {
        lua_pushnil(L);
        lua_pushfstring(L, "ERR %s", U.err);
        return 2;
    }
    unsigned v = U.version ? U.version() : 0;
    lua_pushfstring(L, "%d.%d.%d", (int)((v >> 16) & 0xff), (int)((v >> 8) & 0xff), (int)(v & 0xff));
    return 1;
}

static const luaL_Reg UC_METHODS[] = {
    { "mem_map", l_mem_map },
    { "mem_unmap", l_mem_unmap },
    { "mem_protect", l_mem_protect },
    { "mem_write", l_mem_write },
    { "mem_read", l_mem_read },
    { "reg_read", l_reg_read },
    { "reg_write", l_reg_write },
    { "emu_start", l_start },
    { "emu_stop", l_stop },
    { "hook", l_hook },
    { "unhook", l_unhook },
    { "close", l_close },
    { NULL, NULL }
};

static const luaL_Reg UC_FUNCS[] = {
    { "open", l_uc_open },
    { "version", l_uc_version },
    { NULL, NULL }
};

static int uc_lua_init(void* Lv, const vdesk_lua_api* A, void* ud) {
    (void)ud;
    lua_State* L = (lua_State*)Lv;
    G = A;
    luaL_newmetatable(L, "vd.unicorn");
    lua_pushcfunction(L, l_gc);
    lua_setfield(L, -2, "__gc");
    lua_newtable(L);
    luaL_setfuncs(L, UC_METHODS, 0);
    lua_setfield(L, -2, "__index");
    lua_pop(L, 1);

    lua_newtable(L);
    luaL_setfuncs(L, UC_FUNCS, 0);
    lua_pushinteger(L, UC_PROT_READ);  lua_setfield(L, -2, "PROT_READ");
    lua_pushinteger(L, UC_PROT_WRITE); lua_setfield(L, -2, "PROT_WRITE");
    lua_pushinteger(L, UC_PROT_EXEC);  lua_setfield(L, -2, "PROT_EXEC");
    lua_pushinteger(L, UC_PROT_ALL);   lua_setfield(L, -2, "PROT_ALL");
    lua_pushinteger(L, UC_MEM_READ);   lua_setfield(L, -2, "MEM_READ");
    lua_pushinteger(L, UC_MEM_WRITE);  lua_setfield(L, -2, "MEM_WRITE");
    lua_pushinteger(L, UC_MEM_FETCH);  lua_setfield(L, -2, "MEM_FETCH");
    lua_setglobal(L, "uc");
    return 0;
}

static void plog(int level, const char* fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    if (g_host && g_host->log) g_host->log(level, "UnicornPlugin", buf);
}

static int plugin_init(const vdesk_plugin_host_api* api) {
    if (!api || api->size < sizeof(vdesk_plugin_host_api) || !api->plugin_dir
            || !api->plugin_dir[0] || !api->lua || !api->lua_init_register) return -1;
    g_host = api;
    snprintf(g_lib_path, sizeof g_lib_path, "%s/libunicorn.so", api->plugin_dir);
    api->lua_init_register(uc_lua_init, NULL);
    plog(2, "unicorn plugin init (lib=%s)", g_lib_path);
    return 0;
}

static void plugin_shutdown(void) {
    if (U.h) { dlclose(U.h); U.h = NULL; }
    U.state = 0;
}

static int plugin_call(const char* tool, const char* args_json, char* out, int out_cap) {
    (void)tool; (void)args_json;
    if (out && out_cap > 0) snprintf(out, (size_t)out_cap, "ERR unicorn plugin has no tools");
    return -1;
}

__attribute__((visibility("default")))
const vdesk_plugin_entry_t vdesk_plugin_entry = {
    VDESK_PLUGIN_ABI_VERSION, "unicorn", "1.2.0",
    plugin_init, plugin_shutdown, NULL, plugin_call
};

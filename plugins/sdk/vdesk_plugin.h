/* vdesk_plugin.h — vdesk 插件 SDK ABI（host/target 运行时通用入口）。
 *
 * 插件 .so 导出符号 `vdesk_plugin_entry`；核心 dlopen 后校验 abi_version -> init ->
 * service()/call() -> shutdown。host/target 两套运行时可以各自提供独立 .so。
 * 回调表只承载"降低插件编写复杂度"的通用原语，不代表安全沙箱。
 * 插件不得反向依赖引擎库：只包含本头文件，不引用 libnative/libvhost 符号。
 */
#ifndef VDESK_PLUGIN_API_H
#define VDESK_PLUGIN_API_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define VDESK_PLUGIN_ABI_VERSION 1u
#define VDESK_LUA_API_VERSION 2u
#define VDESK_PLUGIN_ENTRY_SYMBOL "vdesk_plugin_entry"

/* Lua 基础类型常量（与 Lua 5.4 lua.h 对齐；插件不包含 Lua 头文件）。 */
#define VDESK_LUA_TNIL           0
#define VDESK_LUA_TBOOLEAN       1
#define VDESK_LUA_TLIGHTUSERDATA 2
#define VDESK_LUA_TNUMBER        3
#define VDESK_LUA_TSTRING        4
#define VDESK_LUA_TTABLE         5
#define VDESK_LUA_TFUNCTION      6
#define VDESK_LUA_TUSERDATA      7
#define VDESK_LUA_TTHREAD        8

typedef struct vdesk_lua_api vdesk_lua_api;
typedef struct vdesk_plugin_host_api vdesk_plugin_host_api;

/* 插件注册给 Lua 的 C 函数：通过 lua 表操作栈，返回压栈结果数量。 */
typedef int (*vdesk_plugin_lua_fn)(void* L, const vdesk_lua_api* lua, void* ud);
/* 插件事件回调（target 运行时：init/dlopen/target；host 运行时：init 等）。 */
typedef void (*vdesk_plugin_event_fn)(void* ud, const char* arg);

/* 通用 inline hook 上下文（与引擎 HookContext 布局一致：x0..x30 + x[31]=entry/exit） */
typedef struct vdesk_hook_ctx { uint64_t x[32]; } vdesk_hook_ctx;
typedef int (*vdesk_hook_fn)(vdesk_hook_ctx* c);   /* 返回非 0 = 跳过原函数 */
typedef struct {
    void* addr;
    uint64_t size;
    char  mod[256];
} vdesk_sym_hit;

/* 供插件实现 Lua 库的 Lua C API 子集：插件不链接引擎也不依赖 Lua 头文件。
 * L 是不透明的 lua_State*；idx 语义同 Lua C API（1 起正数/-n 负下标）。 */
struct vdesk_lua_api {
    uint32_t size;
    /* ---- 基础压栈/取值 ---- */
    void (*push_nil)(void* L);
    void (*push_bool)(void* L, int b);
    void (*push_int)(void* L, long long v);
    void (*push_str)(void* L, const char* s);
    void (*push_lstr)(void* L, const char* s, size_t n);
    int  (*is_str)(void* L, int idx);
    const char* (*to_str)(void* L, int idx, size_t* len);
    long long (*to_int)(void* L, int idx, long long def);
    int  (*to_bool)(void* L, int idx);
    /* ---- v1 追加 ---- */
    int  (*type)(void* L, int idx);
    int  (*is_number)(void* L, int idx);
    int  (*is_function)(void* L, int idx);
    int  (*is_table)(void* L, int idx);
    int  (*is_boolean)(void* L, int idx);
    double (*to_number)(void* L, int idx, int* isnum);
    long long (*to_int_x)(void* L, int idx, int* isnum);
    long long (*check_int)(void* L, int idx);
    long long (*opt_int)(void* L, int idx, long long def);
    const char* (*check_lstr)(void* L, int idx, size_t* len);
    const char* (*opt_lstr)(void* L, int idx, size_t* len);
    void (*check_type)(void* L, int idx, int type);
    int  (*get_top)(void* L);
    void (*set_top)(void* L, int idx);
    int  (*abs_index)(void* L, int idx);
    /* ---- 表 / 全局 ---- */
    void (*new_table)(void* L);
    void (*create_table)(void* L, int narr, int nrec);
    void (*set_field)(void* L, int idx, const char* k);
    int  (*get_field)(void* L, int idx, const char* k);
    void (*set_global)(void* L, const char* k);
    int  (*get_global)(void* L, const char* k);
    void (*raw_seti)(void* L, int idx, long long n);
    int  (*raw_geti)(void* L, int idx, long long n);
    /* ---- registry ref / 受保护调用 ---- */
    void (*push_ref)(void* L, long long ref);
    long long (*ref)(void* L);
    void (*unref)(void* L, long long ref);
    int  (*pcall)(void* L, int nargs, int nresults, int errfunc);
    /* ---- userdata / metatable ---- */
    void* (*new_userdata)(void* L, size_t size);
    void (*new_metatable)(void* L, const char* tname);
    void (*get_metatable)(void* L, const char* tname);
    void (*set_metatable)(void* L, int objidx);
    void* (*check_udata)(void* L, int idx, const char* tname);
    /* ---- 把插件 C 函数压栈（可作全局/表字段/回调） ---- */
    void (*push_fn)(void* L, vdesk_plugin_lua_fn fn, void* ud);
    /* ---- SDK 扩展：Lua 5.4 核心/辅助 API（只追加，旧插件按 size 判断） ---- */
    void (*push_value)(void* L, int idx);
    void (*rotate)(void* L, int idx, int n);
    void (*copy)(void* L, int fromidx, int toidx);
    int  (*checkstack)(void* L, int n);
    int  (*is_cfunction)(void* L, int idx);
    int  (*is_integer)(void* L, int idx);
    int  (*is_userdata)(void* L, int idx);
    const char* (*typename)(void* L, int tp);
    unsigned long long (*rawlen)(void* L, int idx);
    void* (*to_userdata)(void* L, int idx);
    const void* (*to_pointer)(void* L, int idx);
    void (*push_number)(void* L, double n);
    int  (*push_thread)(void* L);
    int  (*get_table)(void* L, int idx);
    int  (*get_i)(void* L, int idx, long long n);
    int  (*raw_get)(void* L, int idx);
    int  (*raw_getp)(void* L, int idx, const void* p);
    void (*set_table)(void* L, int idx);
    void (*set_i)(void* L, int idx, long long n);
    void (*raw_set)(void* L, int idx);
    void (*raw_setp)(void* L, int idx, const void* p);
    int  (*get_metatable_obj)(void* L, int objidx);
    int  (*set_metatable_ret)(void* L, int objidx);
    int  (*get_iuservalue)(void* L, int idx, int n);
    int  (*set_iuservalue)(void* L, int idx, int n);
    int  (*rawequal)(void* L, int idx1, int idx2);
    int  (*compare)(void* L, int idx1, int idx2, int op);
    void (*call)(void* L, int nargs, int nresults);
    int  (*next)(void* L, int idx);
    void (*concat)(void* L, int n);
    void (*len)(void* L, int idx);
    void (*push_lightuserdata)(void* L, void* p);
    void (*push_raw_fn)(void* L, int (*fn)(void*));
    void (*push_raw_cclosure)(void* L, int (*fn)(void*), int nup);
    int  (*status)(void* L);
    int  (*error)(void* L);
    int  (*error_fmt)(void* L, const char* fmt, ...);
    int  (*new_metatable_ret)(void* L, const char* tname);
    void (*set_metatable_name)(void* L, const char* tname);
    void* (*test_udata)(void* L, int idx, const char* tname);
    double (*check_number)(void* L, int idx);
    double (*opt_number)(void* L, int idx, double def);
    void (*check_any)(void* L, int idx);
    void (*where)(void* L, int lvl);
    int  (*argerror)(void* L, int arg, const char* msg);
    int  (*typeerror)(void* L, int arg, const char* tname);
    const char* (*tolstring)(void* L, int idx, size_t* len);
    int  (*get_metafield)(void* L, int obj, const char* e);
    int  (*call_meta)(void* L, int obj, const char* e);
    long long (*len_lib)(void* L, int idx);
    int  (*get_subtable)(void* L, int idx, const char* fname);
    const char* (*gsub)(void* L, const char* s, const char* p, const char* r);
    void (*requiref)(void* L, const char* modname, int (*openf)(void*), int glb);
    int  (*loadstring)(void* L, const char* s);
    int  (*loadbuffer)(void* L, const char* buff, size_t sz, const char* name);
    double (*version)(void* L);
    void (*arith)(void* L, int op);
    size_t (*stringtonumber)(void* L, const char* s);
    int  (*gc)(void* L, int what, int arg);
    int  (*check_option)(void* L, int idx, const char* def, const char* const* lst);
    void (*traceback)(void* L, void* L1, const char* msg, int level);
    int  (*loadfilex)(void* L, const char* filename, const char* mode);
    void (*check_version)(void* L, double ver, size_t sz);
};

/* 插件 HTTP 路由（host 运行时）：注册到宿主统一网关（约定前缀 /plugin/<id>/...）。 */
typedef struct vdesk_http_resp {
    int status;                 /* 0 → 200 */
    const char* content_type;   /* NULL → text/plain; charset=utf-8 */
    const char* extra_headers;  /* 可选：完整 "X: y\r\n" 头；调用返回前有效即可 */
    unsigned char* body;        /* malloc 分配；宿主发送后 free()（可 NULL） */
    size_t body_len;
} vdesk_http_resp;
/* path = 去掉注册 prefix 后的子路径（以 '/' 开头）；query = '?' 之后原文（无则 ""）。
 * 返回 0 = 已处理（填 resp）；非 0 = 未处理（宿主 404）。 handler 在网关线程里调用。 */
typedef int (*vdesk_plugin_http_fn)(const char* method, const char* path, const char* query,
                                    const unsigned char* body, size_t body_len,
                                    vdesk_http_resp* resp, void* ud);

/* 通用宿主回调（v1；后续只追加字段，size 用于版本兼容） */
struct vdesk_plugin_host_api {
    uint32_t size;
    void (*log)(int level, const char* tag, const char* msg);
    /* ---- v1 追加字段（调用方用 size 判断是否存在） ---- */
    const vdesk_lua_api* lua;
    int  (*lua_register)(const char* name, vdesk_plugin_lua_fn fn, void* ud);
    int  (*event_register)(const char* event, vdesk_plugin_event_fn fn, void* ud);
    const char* files_dir;   /* 宿主数据目录（/data/user/0/<pkg>/files） */
    const char* plugin_dir;  /* 当前插件所在目录（plugin.json/.so 同目录） */
    /* 每个新 Lua state 创建时调用 fn(L, lua_api, ud) 建库（表/metatable 等） */
    int  (*lua_init_register)(vdesk_plugin_lua_fn fn, void* ud);
    /* 引擎钩子桥：长循环期间暂停/恢复 Lua 超时钩 */
    void (*lua_hook_pause)(void* L);
    void (*lua_hook_resume)(void* L);
    /* ---- 通用基础原语回调（target 运行时提供；插件不链接引擎库） ---- */
    int  (*hook_add)(void* target, vdesk_hook_fn handler);
    int  (*find_symbols)(const char* sym, vdesk_sym_hit* out, int max);
    int  (*module_bases)(const char* module, uintptr_t* out, int max);
    int  (*find_symbol_at_base)(uintptr_t base, const char* sym, void** out);
    int  (*module_ranges)(const char* module, uintptr_t* lo, uintptr_t* hi, int max);
    /* ---- 进程/Java 信息 ---- */
    void* java_vm;          /* JavaVM*（可 AttachCurrentThread） */
    void* jni_env;          /* 调用线程 JNIEnv*（可能为 NULL） */
    const char* pkg;        /* 目标包名（target 运行时） */
    const char* profile;    /* 设备档案 id（target 运行时） */
    /* ---- HTTP 路由（host 运行时；注册进宿主统一网关，仅回环可访问） ---- */
    int  (*http_register)(const char* method, const char* prefix, vdesk_plugin_http_fn fn, void* ud);
    void (*http_unregister)(const char* method, const char* prefix);
};

typedef struct vdesk_plugin_entry {
    uint32_t abi_version;
    const char* id;
    const char* version;
    int  (*init)(const vdesk_plugin_host_api* api);
    void (*shutdown)(void);
    /* 按接口名+版本取结构化服务表（如 vdesk.capture.decode@1） */
    const void* (*service)(const char* iface, uint32_t version);
    /* 通用 MCP 风格 tool 调用：args/out 为 JSON 文本；out 约定返回
     * {"ok":true,"data":...} 或 {"ok":false,"error":{...}}；返回 0 表示已处理 */
    int  (*call)(const char* tool, const char* args_json, char* out, int out_cap);
} vdesk_plugin_entry_t;

#ifdef __cplusplus
}
#endif

#endif

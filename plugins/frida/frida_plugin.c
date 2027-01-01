/* frida_plugin.c — vdesk target .so 插件：按需加载 Frida Gadget。
 *
 * 独立插件：只依赖 vdesk_plugin.h 的 C ABI 与标准库，不链接引擎库。
 * 开关位置（manifest placements=app_settings）：在目标应用设置里启用后，
 * 目标进程启动时引擎加载本插件，插件注册 Lua 接口并通过 call("frida", ...)
 * 响应引擎转发的 frida 命令。
 *
 * 模式（进程内只能选一次）：
 *   listen：加载 files/frida/libfrida-gadget.so + listen 配置，外部客户端连 27042。
 *   script：写 script 配置加载 bootstrap.js；frida_script 写 agent.js 热更新。
 */
#include "vdesk_plugin.h"

#include <dlfcn.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <sys/stat.h>
#include <stdarg.h>

#define TAG "FridaPlugin"
#define FRIDA_MIN_SIZE (1 << 20)
#define FRIDA_MODE_NONE   0
#define FRIDA_MODE_LISTEN 1
#define FRIDA_MODE_SCRIPT 2

static const vdesk_plugin_host_api* g_api;
static char g_dir[400];
static char P_AGENT_JS[512];
static char P_OUT_LOG[512];
static char P_BOOT_JS[512];
static char P_GADGET_SO[512];
static char P_GADGET_CFG[512];
static char P_JAVA_BRIDGE[512];
static char P_GADGET_DIR[512];
static char g_plugin_dir[512];

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_loaded;
static int g_mode;
static char g_path[512];

static void plog(int level, const char* fmt, ...) {
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    if (g_api && g_api->log) g_api->log(level, TAG, buf);
}

static int mkdir_p(const char* dir) {
    char buf[512];
    snprintf(buf, sizeof(buf), "%s", dir);
    for (char* p = buf + 1; *p; p++) {
        if (*p != '/') continue;
        *p = 0;
        mkdir(buf, 0700);
        *p = '/';
    }
    return mkdir(buf, 0700) == 0 || access(buf, F_OK) == 0 ? 0 : -1;
}

static int write_all(const char* path, const void* data, size_t len) {
    char tmp[600];
    snprintf(tmp, sizeof(tmp), "%s.tmp", path);
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd < 0) return -1;
    const char* p = (const char*)data;
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, p + off, len - off);
        if (n <= 0) { close(fd); unlink(tmp); return -1; }
        off += (size_t)n;
    }
    close(fd);
    if (rename(tmp, path) != 0) { unlink(tmp); return -1; }
    return 0;
}

static char* read_all(const char* path, size_t* out_len) {
    FILE* f = fopen(path, "rb");
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long n = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (n < 0 || n > (8 << 20)) { fclose(f); return NULL; }
    char* buf = (char*)malloc((size_t)n + 1);
    if (!buf) { fclose(f); return NULL; }
    size_t got = fread(buf, 1, (size_t)n, f);
    fclose(f);
    buf[got] = 0;
    if (out_len) *out_len = got;
    return buf;
}

static const char BOOTSTRAP_JS[] =
    "(function(){\n"
    "  var BASE=\"__FRIDA_DIR__\";\n"
    "  var last=null;\n"
    "  var origLog=console.log;\n"
    "  function out(msg){\n"
    "    try{\n"
    "      var f=new File(BASE+\"/out.log\",\"a\");\n"
    "      f.write(JSON.stringify({t:Date.now(),msg:String(msg)})+\"\\n\");\n"
    "      f.flush();f.close();\n"
    "    }catch(e){}\n"
    "  }\n"
    "  try{\n"
    "    console.log=function(){\n"
    "      var a=[];for(var i=0;i<arguments.length;i++)a.push(String(arguments[i]));\n"
    "      try{origLog.apply(console,a);}catch(e){}\n"
    "      out(a.join(\" \"));\n"
    "    };\n"
    "  }catch(e){}\n"
    "  globalThis.vd_out=out;\n"
    "  try{ var os=globalThis.send; globalThis.send=function(m,d){ try{ out(\"send: \"+(typeof m===\"string\"?m:JSON.stringify(m))); }catch(e){} try{ if(os) return os(m,d); }catch(e){} }; }catch(e){}\n"
    "  globalThis.vd_reset=function(){try{Interceptor.detachAll();}catch(e){};last=null;out(\"reset\");};\n"
    "  var bridgeLoaded=false;\n"
    "  function ensureBridge(){\n"
    "    if(bridgeLoaded)return;\n"
    "    try{\n"
    "      var bf=new File(BASE+\"/java_bridge.js\",\"r\");\n"
    "      var bs=bf.readText(4*1024*1024);bf.close();\n"
    "      if(bs.length){ (0,eval)(bs); bridgeLoaded=true; out(\"java-bridge \"+bs.length); }\n"
    "    }catch(e){ out(\"ERR java-bridge \"+e); }\n"
    "  }\n"
    "  function tick(){\n"
    "    try{\n"
    "      var f=new File(BASE+\"/agent.js\",\"r\");\n"
    "      var s=f.readText(4*1024*1024);f.close();\n"
    "      if(s!==last){\n"
    "        last=s;\n"
    "        if(s.length){ensureBridge();out(\"load \"+s.length);try{(0,eval)(s);}catch(e){out(\"ERR \"+e);}}\n"
    "      }\n"
    "    }catch(e){}\n"
    "  }\n"
    "  setInterval(tick,300);\n"
    "  tick();\n"
    "})();\n";

static const char LISTEN_CFG[] =
    "{\"interaction\":{\"type\":\"listen\",\"address\":\"127.0.0.1\","
    "\"port\":27042,\"on_load\":\"resume\"}}";

/* 把插件自带的 java_bridge.js 同步到工作目录（Frida 17 起 gadget 不再内置）。 */
static int copy_bridge(void) {
    char src[640];
    if (!g_plugin_dir[0]) return -1;
    snprintf(src, sizeof src, "%s/java_bridge.js", g_plugin_dir);
    size_t n = 0;
    char* data = read_all(src, &n);
    if (!data || n == 0) {
        free(data);
        plog(1, "java_bridge.js not found next to plugin: %s", src);
        return -1;
    }
    size_t cur_n = 0;
    char* cur = read_all(P_JAVA_BRIDGE, &cur_n);
    int same = cur && cur_n == n && memcmp(cur, data, n) == 0;
    free(cur);
    if (!same && write_all(P_JAVA_BRIDGE, data, n) != 0) {
        free(data);
        plog(0, "write %s failed", P_JAVA_BRIDGE);
        return -1;
    }
    free(data);
    return 0;
}

/* 组件是否可用：存在、够大、ELF。 */
static int component_ready(char* why, size_t cap) {
    struct stat st;
    if (stat(P_GADGET_SO, &st) != 0) {
        snprintf(why, cap, "未安装 Frida 组件（设置 → 插件 → Frida Gadget 下载/导入）");
        return 0;
    }
    if (st.st_size < FRIDA_MIN_SIZE) {
        snprintf(why, cap, "Frida 组件不完整（%ld 字节），请重新下载", (long)st.st_size);
        return 0;
    }
    int fd = open(P_GADGET_SO, O_RDONLY);
    if (fd < 0) { snprintf(why, cap, "组件不可读"); return 0; }
    unsigned char m[4] = {0};
    ssize_t n = read(fd, m, 4);
    close(fd);
    if (n != 4 || m[0] != 0x7f || m[1] != 'E' || m[2] != 'L' || m[3] != 'F') {
        snprintf(why, cap, "组件不是有效的 ELF，请重新下载");
        return 0;
    }
    return 1;
}

static int prepare_files(int mode, char* err, size_t cap) {
    if (mkdir_p(g_dir) != 0) { snprintf(err, cap, "建目录失败 %s", g_dir); return -1; }
    if (mkdir_p(P_GADGET_DIR) != 0) { snprintf(err, cap, "建目录失败 %s", P_GADGET_DIR); return -1; }
    if (!component_ready(err, cap)) return -1;
    if (mode == FRIDA_MODE_SCRIPT) {
        char cfg[700];
        snprintf(cfg, sizeof cfg,
                 "{\"interaction\":{\"type\":\"script\",\"path\":\"%s\","
                 "\"on_load\":\"resume\"}}", P_BOOT_JS);
        if (write_all(P_GADGET_CFG, cfg, strlen(cfg)) != 0) {
            snprintf(err, cap, "写 Gadget 配置失败"); return -1;
        }
        size_t tlen = sizeof(BOOTSTRAP_JS) - 1;
        char* boot = (char*)malloc(tlen + strlen(g_dir) * 8 + 64);
        if (!boot) { snprintf(err, cap, "oom"); return -1; }
        const char* tag = "__FRIDA_DIR__";
        size_t pos = 0;
        const char* p = BOOTSTRAP_JS;
        while (*p) {
            const char* q = strstr(p, tag);
            if (!q) {
                size_t r = strlen(p);
                memcpy(boot + pos, p, r);
                pos += r;
                break;
            }
            size_t pre = (size_t)(q - p);
            memcpy(boot + pos, p, pre);
            pos += pre;
            size_t dl = strlen(g_dir);
            memcpy(boot + pos, g_dir, dl);
            pos += dl;
            p = q + strlen(tag);
        }
        boot[pos] = 0;
        int wr = write_all(P_BOOT_JS, boot, pos);
        free(boot);
        if (wr != 0) { snprintf(err, cap, "写 bootstrap 失败"); return -1; }
        if (access(P_AGENT_JS, F_OK) != 0 && write_all(P_AGENT_JS, "", 0) != 0) {
            snprintf(err, cap, "建 agent.js 失败"); return -1;
        }
        write_all(P_OUT_LOG, "", 0);   /* 新进程不继承上次运行的旧输出/旧报错 */
    } else {
        if (write_all(P_GADGET_CFG, LISTEN_CFG, sizeof(LISTEN_CFG) - 1) != 0) {
            snprintf(err, cap, "写 Gadget 配置失败"); return -1;
        }
    }
    copy_bridge();
    return 0;
}

static int dlopen_gadget(char* out, size_t cap, const char* note) {
    void* h = dlopen(P_GADGET_SO, RTLD_NOW | RTLD_GLOBAL);
    if (!h) {
        const char* e = dlerror();
        snprintf(out, cap, "ERR frida gadget: %s", e ? e : "dlopen failed");
        plog(0, "dlopen(%s) failed: %s", P_GADGET_SO, e ? e : "?");
        return -1;
    }
    snprintf(out, cap, "%s", note);
    snprintf(g_path, sizeof(g_path), "%s", P_GADGET_SO);
    plog(2, "loaded %s by dlopen: %s", note, P_GADGET_SO);
    return 0;
}

static int frida_load(int mode, char* out, size_t cap) {
    if (!out || cap < 2) return -1;
    out[0] = 0;
    if (mode != FRIDA_MODE_SCRIPT) mode = FRIDA_MODE_LISTEN;
    pthread_mutex_lock(&g_mu);
    if (g_loaded) {
        if (mode == g_mode) {
            snprintf(out, cap, "ok frida gadget 已在进程内（%s 模式，%s）",
                     g_mode == FRIDA_MODE_SCRIPT ? "script" : "listen", g_path);
            pthread_mutex_unlock(&g_mu);
            return 0;
        }
        snprintf(out, cap, "ERR 已按 %s 模式加载，切换模式需重启目标进程",
                 g_mode == FRIDA_MODE_SCRIPT ? "script" : "listen");
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    char err[256] = "";
    if (prepare_files(mode, err, sizeof(err)) != 0) {
        snprintf(out, cap, "ERR frida: %s", err);
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    int rc = dlopen_gadget(out, cap,
            mode == FRIDA_MODE_SCRIPT
            ? "ok frida gadget loaded（script 模式；写 agent.js 热更新，输出 frida out）"
            : "ok frida gadget loaded（listen 模式：127.0.0.1:27042，不等待连接）");
    if (rc != 0) {
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    g_loaded = 1;
    g_mode = mode;
    pthread_mutex_unlock(&g_mu);
    return 0;
}

static int frida_write_script(const char* code, size_t len, char* out, size_t cap) {
    if (!out || cap < 2) return -1;
    pthread_mutex_lock(&g_mu);
    if (!g_loaded || g_mode != FRIDA_MODE_SCRIPT) {
        snprintf(out, cap, "ERR 需要先以 script 模式加载（frida script）");
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    if (write_all(P_AGENT_JS, code ? code : "", code ? len : 0) != 0) {
        snprintf(out, cap, "ERR 写 agent.js 失败");
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    snprintf(out, cap, "ok 已写入 agent.js（%zu 字节），bootstrap 将热加载；输出用 frida out 查看",
             code ? len : 0);
    pthread_mutex_unlock(&g_mu);
    return 0;
}

static int frida_write_script_file(const char* path, char* out, size_t cap) {
    if (!path || !path[0]) { snprintf(out, cap, "ERR 缺少脚本路径"); return -1; }
    size_t got = 0;
    char* buf = read_all(path, &got);
    if (!buf) { snprintf(out, cap, "ERR 打不开脚本 %s", path); return -1; }
    if (got == 0 || got > (4 << 20)) {
        free(buf);
        snprintf(out, cap, "ERR 脚本大小非法");
        return -1;
    }
    int rc = frida_write_script(buf, got, out, cap);
    free(buf);
    return rc;
}

static int frida_tail(int lines, char* out, size_t cap) {
    if (!out || cap < 2) return -1;
    out[0] = 0;
    if (lines <= 0) lines = 100;
    if (lines > 2000) lines = 2000;
    FILE* f = fopen(P_OUT_LOG, "rb");
    if (!f) { snprintf(out, cap, "（暂无输出：%s 不存在）", P_OUT_LOG); return 0; }
    const long maxread = 256 * 1024;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    long start = sz > maxread ? sz - maxread : 0;
    fseek(f, start, SEEK_SET);
    char* buf = (char*)malloc((size_t)(sz - start) + 1);
    if (!buf) { fclose(f); snprintf(out, cap, "ERR oom"); return -1; }
    size_t got = fread(buf, 1, (size_t)(sz - start), f);
    fclose(f);
    buf[got] = 0;
    long count = 0;
    char* p = buf + got;
    while (p > buf && count <= lines) {
        p--;
        if (*p == '\n') count++;
        if (count > lines) { p++; break; }
    }
    if (count <= lines) p = buf;
    snprintf(out, cap, "%s", p);
    free(buf);
    return (int)strlen(out);
}

/* ---- Lua 接口（引擎通过 host_api->lua 回调提供栈操作） ---- */

static int l_frida(void* L, const vdesk_lua_api* lua, void* ud) {
    (void)ud;
    const char* mode = lua->is_str(L, 1) ? lua->to_str(L, 1, NULL) : NULL;
    int m = (mode && strcmp(mode, "script") == 0) ? FRIDA_MODE_SCRIPT : FRIDA_MODE_LISTEN;
    char buf[512];
    frida_load(m, buf, sizeof buf);
    lua->push_str(L, buf);
    return 1;
}

static int l_frida_script(void* L, const vdesk_lua_api* lua, void* ud) {
    (void)ud;
    const char* code = lua->is_str(L, 1) ? lua->to_str(L, 1, NULL) : "";
    char buf[512];
    frida_write_script(code ? code : "", code ? strlen(code) : 0, buf, sizeof buf);
    lua->push_str(L, buf);
    return 1;
}

static int l_frida_out(void* L, const vdesk_lua_api* lua, void* ud) {
    (void)ud;
    int n = (int)lua->to_int(L, 1, 100);
    char* buf = (char*)malloc(65536);
    if (!buf) { lua->push_str(L, "ERR oom"); return 1; }
    frida_tail(n, buf, 65536);
    lua->push_str(L, buf);
    free(buf);
    return 1;
}

static int l_frida_loaded(void* L, const vdesk_lua_api* lua, void* ud) {
    (void)ud;
    pthread_mutex_lock(&g_mu);
    int v = g_loaded;
    pthread_mutex_unlock(&g_mu);
    lua->push_bool(L, v);
    return 1;
}

static int l_frida_mode(void* L, const vdesk_lua_api* lua, void* ud) {
    (void)ud;
    pthread_mutex_lock(&g_mu);
    int m = g_mode;
    pthread_mutex_unlock(&g_mu);
    lua->push_str(L, m == FRIDA_MODE_SCRIPT ? "script"
                    : (m == FRIDA_MODE_LISTEN ? "listen" : "none"));
    return 1;
}

/* ---- call("frida", {"cmd":"..."})：引擎 frida 命令桥 ---- */

static const char* skip_ws(const char* p) {
    while (p && (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r')) p++;
    return p;
}

static int json_get_str(const char* js, const char* key, char* out, size_t cap) {
    if (out && cap) out[0] = 0;
    if (!js || !key) return 0;
    char pat[96];
    snprintf(pat, sizeof pat, "\"%s\"", key);
    const char* p = strstr(js, pat);
    if (!p) return 0;
    p = skip_ws(p + strlen(pat));
    if (!p || *p != ':') return 0;
    p = skip_ws(p + 1);
    if (!p || *p != '"') return 0;
    p++;
    size_t o = 0;
    while (*p && *p != '"') {
        char c = *p++;
        if (c == '\\' && *p) {
            char e = *p++;
            switch (e) {
                case 'n': c = '\n'; break;
                case 'r': c = '\r'; break;
                case 't': c = '\t'; break;
                case 'b': c = '\b'; break;
                case 'f': c = '\f'; break;
                case '"': c = '"'; break;
                case '\\': c = '\\'; break;
                case '/': c = '/'; break;
                case 'u': {
                    unsigned v = 0;
                    for (int i = 0; i < 4 && *p; i++) {
                        char h = *p++;
                        v <<= 4;
                        if (h >= '0' && h <= '9') v |= (unsigned)(h - '0');
                        else if (h >= 'a' && h <= 'f') v |= (unsigned)(h - 'a' + 10);
                        else if (h >= 'A' && h <= 'F') v |= (unsigned)(h - 'A' + 10);
                    }
                    if (o + 4 < cap) {
                        if (v < 0x80) out[o++] = (char)v;
                        else if (v < 0x800) {
                            out[o++] = (char)(0xC0 | (v >> 6));
                            out[o++] = (char)(0x80 | (v & 0x3F));
                        } else {
                            out[o++] = (char)(0xE0 | (v >> 12));
                            out[o++] = (char)(0x80 | ((v >> 6) & 0x3F));
                            out[o++] = (char)(0x80 | (v & 0x3F));
                        }
                    }
                    continue;
                }
                default: c = e; break;
            }
        }
        if (o + 1 < cap) out[o++] = c;
    }
    if (cap) out[o < cap ? o : cap - 1] = 0;
    return 1;
}

static int frida_cmd(const char* arg, char* out, size_t cap) {
    const char* sub = arg ? arg : "";
    while (*sub == ' ') sub++;
    int rc = 0;
    if (strncmp(sub, "jsfile ", 7) == 0) {
        rc = frida_write_script_file(sub + 7, out, cap);
    } else if (strncmp(sub, "js ", 3) == 0) {
        rc = frida_write_script(sub + 3, strlen(sub + 3), out, cap);
    } else if (strcmp(sub, "script") == 0) {
        rc = frida_load(FRIDA_MODE_SCRIPT, out, cap);
    } else if (strcmp(sub, "status") == 0) {
        pthread_mutex_lock(&g_mu);
        int m = g_mode, ld = g_loaded;
        pthread_mutex_unlock(&g_mu);
        snprintf(out, cap, "loaded=%d mode=%s", ld,
                 m == FRIDA_MODE_SCRIPT ? "script"
                                        : (m == FRIDA_MODE_LISTEN ? "listen" : "none"));
    } else if (strncmp(sub, "out", 3) == 0) {
        frida_tail(atoi(sub + 3), out, cap);
    } else {
        rc = frida_load(FRIDA_MODE_LISTEN, out, cap);
    }
    return rc;
}

/* ---- 插件入口 ---- */

static int plugin_init(const vdesk_plugin_host_api* api) {
    if (!api || api->size < sizeof(vdesk_plugin_host_api)
            || !api->files_dir || !api->files_dir[0] || !api->lua || !api->lua_register) {
        return -1;
    }
    g_api = api;
    if (api->plugin_dir && api->plugin_dir[0])
        snprintf(g_plugin_dir, sizeof g_plugin_dir, "%s", api->plugin_dir);
    snprintf(g_dir, sizeof g_dir, "%s/frida", api->files_dir);
    snprintf(P_AGENT_JS, sizeof P_AGENT_JS, "%s/agent.js", g_dir);
    snprintf(P_OUT_LOG, sizeof P_OUT_LOG, "%s/out.log", g_dir);
    snprintf(P_BOOT_JS, sizeof P_BOOT_JS, "%s/bootstrap.js", g_dir);
    snprintf(P_JAVA_BRIDGE, sizeof P_JAVA_BRIDGE, "%s/java_bridge.js", g_dir);
    if (api->plugin_dir && api->plugin_dir[0]) {
        snprintf(P_GADGET_DIR, sizeof P_GADGET_DIR, "%s", api->plugin_dir);
    } else {
        snprintf(P_GADGET_DIR, sizeof P_GADGET_DIR, "%s", g_dir);
    }
    /* gadget 与插件同目录（配置也必须紧挨 gadget.so） */
    snprintf(P_GADGET_SO, sizeof P_GADGET_SO, "%s/libfrida-gadget.so", P_GADGET_DIR);
    snprintf(P_GADGET_CFG, sizeof P_GADGET_CFG, "%s/libfrida-gadget.config.so", P_GADGET_DIR);
    api->lua_register("frida", l_frida, NULL);
    api->lua_register("frida_script", l_frida_script, NULL);
    api->lua_register("frida_out", l_frida_out, NULL);
    api->lua_register("frida_loaded", l_frida_loaded, NULL);
    api->lua_register("frida_mode", l_frida_mode, NULL);
    plog(2, "frida plugin init (dir=%s)", g_dir);
    return 0;
}

static void plugin_shutdown(void) {
}

static int plugin_call(const char* tool, const char* args_json, char* out, int out_cap) {
    if (!out || out_cap <= 0) return -1;
    out[0] = 0;
    if (!tool || strcmp(tool, "frida") != 0) {
        snprintf(out, (size_t)out_cap, "ERR unknown tool: %s", tool ? tool : "");
        return -1;
    }
    char cmd[16384];
    if (!json_get_str(args_json, "cmd", cmd, sizeof cmd)) {
        snprintf(out, (size_t)out_cap, "ERR bad frida args");
        return -1;
    }
    return frida_cmd(cmd, out, (size_t)out_cap);
}

__attribute__((visibility("default")))
const vdesk_plugin_entry_t vdesk_plugin_entry = {
    VDESK_PLUGIN_ABI_VERSION,
    "frida",
    "1.2.1",
    plugin_init,
    plugin_shutdown,
    NULL,
    plugin_call
};
